package com.rokumirror.hls

import java.util.Locale

fun segmentName(sequence: Long) = "seg_$sequence.ts"

class HlsSegment(val sequence: Long, val durationSec: Double, val data: ByteArray, val createdAtMs: Long) {
    val name: String get() = segmentName(sequence)
}

data class PlaylistEntry(val name: String, val durationSec: Double)

object PlaylistGenerator {
    /**
     * Renders a live (sliding window) media playlist. TARGETDURATION is the largest EXTINF rounded to the
     * nearest integer (RFC 8216 §4.3.3.1) but never less than [minTargetSec]; rounding rather than ceil
     * keeps a 1.04 s segment from inflating the target to 2 s (players hold back ~3 target durations).
     */
    fun render(entries: List<PlaylistEntry>, firstSequence: Long, minTargetSec: Int = 1, ended: Boolean = false): String {
        val target = maxOf(minTargetSec, entries.maxOfOrNull { Math.round(it.durationSec).toInt() } ?: 1, 1)
        val sb = StringBuilder()
        sb.append("#EXTM3U\n#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:").append(target).append('\n')
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(firstSequence).append('\n')
        for (e in entries) {
            sb.append(String.format(Locale.US, "#EXTINF:%.3f,\n", e.durationSec)).append(e.name).append('\n')
        }
        if (ended) sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }
}

data class StoreStats(
    val segmentsProduced: Long,
    val segmentFetches: Long,
    val playlistFetches: Long,
    val bytesServed: Long,
    val recentBitrateKbps: Int,
    val msSinceLastFetch: Long?,
    val refusedRequests: Long = 0,
    val lastRefusedIp: String? = null,
)

/**
 * Rolling in-memory window of finished segments plus the live playlist. Thread-safe: the encoder
 * threads write, the HTTP server threads read.
 */
class SegmentStore(
    private val playlistSize: Int = 4,
    private val retainExtra: Int = 3,
    private val minSegmentsToStart: Int = 3,
    private val minTargetSec: Int = 1,
) {
    private val segments = ArrayDeque<HlsSegment>()
    private var nextSequence = 0L
    private var ended = false
    private var segmentFetches = 0L
    private var playlistFetches = 0L
    private var bytesServed = 0L
    private var lastFetchAtMs: Long? = null
    private var refused = 0L
    private var lastRefusedIp: String? = null

    @Synchronized
    fun add(durationSec: Double, data: ByteArray, nowMs: Long): HlsSegment {
        val seg = HlsSegment(nextSequence++, durationSec, data, nowMs)
        segments.addLast(seg)
        while (segments.size > playlistSize + retainExtra) segments.removeFirst()
        return seg
    }

    /** The playlist only appears once enough segments exist, so the Roku never starts on a 1-segment list. */
    @Synchronized
    fun isReady() = segments.size >= minSegmentsToStart || (ended && segments.isNotEmpty())

    @Synchronized
    fun playlist(): String? {
        if (!isReady()) return null
        val window = segments.toList().takeLast(playlistSize)
        return PlaylistGenerator.render(window.map { PlaylistEntry(it.name, it.durationSec) }, window.first().sequence, minTargetSec, ended)
    }

    @Synchronized
    fun segment(name: String): HlsSegment? = segments.firstOrNull { it.name == name }

    @Synchronized
    fun end() { ended = true }

    @Synchronized
    fun noteFetch(isSegment: Boolean, bytes: Long, nowMs: Long) {
        if (isSegment) segmentFetches++ else playlistFetches++
        bytesServed += bytes
        lastFetchAtMs = nowMs
    }

    @Synchronized
    fun noteRefused(ip: String) {
        refused++
        lastRefusedIp = ip
    }

    @Synchronized
    fun stats(nowMs: Long): StoreStats {
        val dur = segments.sumOf { it.durationSec }
        val bits = segments.sumOf { it.data.size.toLong() } * 8
        return StoreStats(
            segmentsProduced = nextSequence,
            segmentFetches = segmentFetches,
            playlistFetches = playlistFetches,
            bytesServed = bytesServed,
            recentBitrateKbps = if (dur > 0) (bits / dur / 1000).toInt() else 0,
            msSinceLastFetch = lastFetchAtMs?.let { nowMs - it },
            refusedRequests = refused,
            lastRefusedIp = lastRefusedIp,
        )
    }
}
