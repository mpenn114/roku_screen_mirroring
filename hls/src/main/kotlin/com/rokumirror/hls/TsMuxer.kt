package com.rokumirror.hls

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Minimal MPEG-2 transport stream muxer for one H.264 video stream plus optional ADTS AAC audio.
 *
 * Timestamps are in microseconds on the caller's timeline. The muxer adds a fixed 1 s offset so the
 * PCR (which leads the video PTS slightly) can never go negative.
 */
class TsMuxer(private val hasAudio: Boolean) {
    private val continuity = IntArray(0x2000)
    private val pendingAudio = ByteArrayOutputStream()
    private var pendingAudioFrames = 0
    private var pendingAudioPts = 0L

    /** Writes PAT + PMT. Call at the start of every segment so each is independently decodable. */
    fun writeTables(out: OutputStream) {
        val pat = section(0x00, 0x0001, byteArrayOf(0x00, 0x01, (0xE0 or (PID_PMT shr 8)).toByte(), PID_PMT.toByte()))
        psiPacket(out, PID_PAT, pat)

        val pmt = ByteArrayOutputStream()
        pmt.write(0xE0 or (PID_VIDEO shr 8)); pmt.write(PID_VIDEO and 0xFF) // PCR PID
        pmt.write(0xF0); pmt.write(0x00) // no program descriptors
        elementaryStream(pmt, STREAM_TYPE_H264, PID_VIDEO)
        if (hasAudio) elementaryStream(pmt, STREAM_TYPE_AAC_ADTS, PID_AUDIO)
        psiPacket(out, PID_PMT, section(0x02, 0x0001, pmt.toByteArray()))
    }

    /** [annexB] is one complete access unit. DTS is taken equal to PTS (no B-frames). */
    fun writeVideo(out: OutputStream, annexB: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        val pts = toPts90k(ptsUs)
        val pes = pesHeader(STREAM_ID_VIDEO, pts, 0).plus(annexB)
        packetize(out, PID_VIDEO, pes, pcr = (pts - PCR_LEAD_90K).coerceAtLeast(0), randomAccess = keyFrame)
    }

    /** Buffers one ADTS frame; several frames share a PES packet to keep overhead low. */
    fun writeAudio(out: OutputStream, adtsFrame: ByteArray, ptsUs: Long) {
        check(hasAudio) { "muxer created without audio" }
        if (pendingAudioFrames == 0) pendingAudioPts = toPts90k(ptsUs)
        pendingAudio.write(adtsFrame)
        pendingAudioFrames++
        if (pendingAudioFrames >= AUDIO_FRAMES_PER_PES || pendingAudio.size() > 40_000) flushAudio(out)
    }

    fun flushAudio(out: OutputStream) {
        if (pendingAudioFrames == 0) return
        val payload = pendingAudio.toByteArray()
        pendingAudio.reset()
        pendingAudioFrames = 0
        val pes = pesHeader(STREAM_ID_AUDIO, pendingAudioPts, payload.size).plus(payload)
        packetize(out, PID_AUDIO, pes, pcr = null, randomAccess = false)
    }

    // ---- internals ----

    private fun elementaryStream(out: ByteArrayOutputStream, type: Int, pid: Int) {
        out.write(type)
        out.write(0xE0 or (pid shr 8)); out.write(pid and 0xFF)
        out.write(0xF0); out.write(0x00)
    }

    private fun section(tableId: Int, idExt: Int, content: ByteArray): ByteArray {
        val length = 5 + content.size + 4
        val b = ByteArrayOutputStream()
        b.write(tableId)
        b.write(0xB0 or (length shr 8)); b.write(length and 0xFF)
        b.write(idExt shr 8); b.write(idExt and 0xFF)
        b.write(0xC1) // version 0, current
        b.write(0); b.write(0) // section numbers
        b.write(content)
        val crc = crc32Mpeg2(b.toByteArray())
        for (shift in intArrayOf(24, 16, 8, 0)) b.write(((crc shr shift) and 0xFF).toInt())
        return b.toByteArray()
    }

    private fun psiPacket(out: OutputStream, pid: Int, section: ByteArray) {
        val pkt = ByteArray(PACKET) { 0xFF.toByte() }
        pkt[0] = SYNC
        pkt[1] = (0x40 or (pid shr 8)).toByte()
        pkt[2] = pid.toByte()
        pkt[3] = (0x10 or nextCc(pid)).toByte()
        pkt[4] = 0 // pointer_field
        System.arraycopy(section, 0, pkt, 5, section.size)
        out.write(pkt)
    }

    private fun nextCc(pid: Int): Int {
        val v = continuity[pid]
        continuity[pid] = (v + 1) and 0xF
        return v
    }

    /** [boundedPayload] is the payload size for the PES length field (audio); 0 means unbounded (video). */
    private fun pesHeader(streamId: Int, pts90k: Long, boundedPayload: Int): ByteArray {
        val h = ByteArray(14)
        h[0] = 0; h[1] = 0; h[2] = 1
        h[3] = streamId.toByte()
        val pesLength = if (boundedPayload == 0) 0 else 3 + 5 + boundedPayload
        require(pesLength <= 0xFFFF) { "PES too large" }
        h[4] = (pesLength shr 8).toByte(); h[5] = pesLength.toByte()
        h[6] = if (streamId == STREAM_ID_AUDIO) 0x84.toByte() else 0x80.toByte()
        h[7] = 0x80.toByte() // PTS only
        h[8] = 5
        val ts = pts90k and TS_MASK
        h[9] = (0x20 or (((ts shr 30) and 7).toInt() shl 1) or 1).toByte()
        h[10] = ((ts shr 22) and 0xFF).toByte()
        h[11] = ((((ts shr 15) and 0x7F).toInt() shl 1) or 1).toByte()
        h[12] = ((ts shr 7) and 0xFF).toByte()
        h[13] = ((((ts and 0x7F).toInt()) shl 1) or 1).toByte()
        return h
    }

    private fun packetize(out: OutputStream, pid: Int, pes: ByteArray, pcr: Long?, randomAccess: Boolean) {
        var off = 0
        var first = true
        val pkt = ByteArray(PACKET)
        while (off < pes.size) {
            val remaining = pes.size - off
            val withPcr = first && pcr != null
            val withRa = first && randomAccess
            val minAf = if (withPcr || withRa) 2 + (if (withPcr) 6 else 0) else 0
            val n = minOf(remaining, 184 - minAf)
            val afTotal = 184 - n // bytes of adaptation field including its length byte; 0 = none

            pkt[0] = SYNC
            pkt[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            pkt[2] = pid.toByte()
            pkt[3] = ((if (afTotal > 0) 0x30 else 0x10) or nextCc(pid)).toByte()
            var p = 4
            if (afTotal > 0) {
                pkt[p++] = (afTotal - 1).toByte()
                if (afTotal > 1) {
                    pkt[p++] = ((if (withRa) 0x40 else 0) or (if (withPcr) 0x10 else 0)).toByte()
                    if (withPcr) {
                        val base = pcr!! and TS_MASK
                        pkt[p++] = (base shr 25).toByte()
                        pkt[p++] = (base shr 17).toByte()
                        pkt[p++] = (base shr 9).toByte()
                        pkt[p++] = (base shr 1).toByte()
                        pkt[p++] = ((((base and 1).toInt()) shl 7) or 0x7E).toByte()
                        pkt[p++] = 0
                    }
                    while (p < 4 + afTotal) pkt[p++] = 0xFF.toByte()
                }
            }
            System.arraycopy(pes, off, pkt, p, n)
            out.write(pkt)
            off += n
            first = false
        }
    }

    companion object {
        const val PACKET = 188
        const val SYNC: Byte = 0x47
        const val PID_PAT = 0
        const val PID_PMT = 0x1000
        const val PID_VIDEO = 0x100
        const val PID_AUDIO = 0x101
        const val STREAM_TYPE_H264 = 0x1B
        const val STREAM_TYPE_AAC_ADTS = 0x0F
        private const val STREAM_ID_VIDEO = 0xE0
        private const val STREAM_ID_AUDIO = 0xC0
        private const val TS_MASK = 0x1FFFFFFFFL
        private const val BASE_OFFSET_90K = 90_000L
        private const val PCR_LEAD_90K = 18_000L
        private const val AUDIO_FRAMES_PER_PES = 4

        fun toPts90k(us: Long) = us * 9 / 100 + BASE_OFFSET_90K

        /** CRC-32/MPEG-2 (poly 0x04C11DB7, init 0xFFFFFFFF, no reflection, no final xor). */
        fun crc32Mpeg2(data: ByteArray): Long {
            var crc = 0xFFFFFFFFL
            for (b in data) {
                crc = crc xor ((b.toLong() and 0xFF) shl 24)
                repeat(8) {
                    crc = if (crc and 0x80000000L != 0L) (crc shl 1) xor 0x04C11DB7L else crc shl 1
                    crc = crc and 0xFFFFFFFFL
                }
            }
            return crc
        }
    }
}
