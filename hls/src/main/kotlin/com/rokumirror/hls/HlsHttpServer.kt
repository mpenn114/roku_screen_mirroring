package com.rokumirror.hls

import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.security.MessageDigest

/**
 * Serves `/<token>/live.m3u8` and `/<token>/seg_N.ts` from a [SegmentStore].
 *
 * Because this exposes the phone's screen on the LAN, requests are refused unless [isClientAllowed]
 * accepts the remote IP (the app passes "only the chosen Roku") AND the path carries the random token.
 */
class HlsHttpServer(
    private val store: SegmentStore,
    val token: String,
    private val isClientAllowed: (remoteIp: String) -> Boolean,
    port: Int = 0,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : NanoHTTPD(port) {

    fun playlistPath() = "/$token/$PLAYLIST_NAME"

    override fun serve(session: IHTTPSession): Response {
        val ip = session.remoteIpAddress ?: ""
        if (!isClientAllowed(ip)) {
            store.noteRefused(ip)
            return plain(Response.Status.FORBIDDEN, "forbidden")
        }
        if (session.method != Method.GET && session.method != Method.HEAD) {
            return plain(Response.Status.METHOD_NOT_ALLOWED, "method not allowed")
        }
        val parts = session.uri.trim('/').split('/')
        if (parts.size != 2 || !MessageDigest.isEqual(parts[0].toByteArray(), token.toByteArray())) {
            return plain(Response.Status.NOT_FOUND, "not found")
        }
        val file = parts[1]
        if (file == PLAYLIST_NAME) {
            val text = store.playlist()
                ?: return plain(Response.Status.SERVICE_UNAVAILABLE, "not ready").also { it.addHeader("Retry-After", "1") }
            val bytes = text.toByteArray(Charsets.UTF_8)
            store.noteFetch(false, bytes.size.toLong(), nowMs())
            return newFixedLengthResponse(Response.Status.OK, "application/vnd.apple.mpegurl", text).also {
                it.addHeader("Cache-Control", "no-cache, no-store")
            }
        }
        if (SEGMENT_PATTERN.matches(file)) {
            val seg = store.segment(file) ?: return plain(Response.Status.NOT_FOUND, "segment expired")
            return serveSegment(seg, session.headers["range"])
        }
        return plain(Response.Status.NOT_FOUND, "not found")
    }

    private fun serveSegment(seg: HlsSegment, rangeHeader: String?): Response {
        val total = seg.data.size
        val range = rangeHeader?.let { parseRange(it, total) }
        if (rangeHeader != null && range == null) {
            return plain(Response.Status.RANGE_NOT_SATISFIABLE, "bad range").also { it.addHeader("Content-Range", "bytes */$total") }
        }
        store.noteFetch(true, (range?.let { it.last - it.first + 1 } ?: total).toLong(), nowMs())
        val resp = if (range == null) {
            newFixedLengthResponse(Response.Status.OK, TS_MIME, ByteArrayInputStream(seg.data), total.toLong())
        } else {
            val len = range.last - range.first + 1
            newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, TS_MIME, ByteArrayInputStream(seg.data, range.first, len), len.toLong())
                .also { it.addHeader("Content-Range", "bytes ${range.first}-${range.last}/$total") }
        }
        resp.addHeader("Accept-Ranges", "bytes")
        resp.addHeader("Cache-Control", "max-age=30")
        return resp
    }

    private fun plain(status: Response.IStatus, text: String): Response =
        newFixedLengthResponse(status, "text/plain", text)

    companion object {
        const val PLAYLIST_NAME = "live.m3u8"
        private const val TS_MIME = "video/MP2T"
        private val SEGMENT_PATTERN = Regex("seg_\\d+\\.ts")

        /** Parses a single `bytes=a-b`, `bytes=a-` or `bytes=-n` range; null if invalid/unsatisfiable. */
        fun parseRange(header: String, total: Int): IntRange? {
            val m = Regex("^bytes=(\\d*)-(\\d*)$").matchEntire(header.trim()) ?: return null
            val (a, b) = m.destructured
            if (a.isEmpty() && b.isEmpty()) return null
            val (start, end) = if (a.isEmpty()) {
                val n = b.toIntOrNull() ?: return null
                (total - n).coerceAtLeast(0) to total - 1
            } else {
                val s = a.toIntOrNull() ?: return null
                s to (if (b.isEmpty()) total - 1 else minOf(b.toIntOrNull() ?: return null, total - 1))
            }
            return if (start in 0 until total && end >= start) start..end else null
        }
    }
}
