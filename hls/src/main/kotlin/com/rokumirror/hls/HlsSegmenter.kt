package com.rokumirror.hls

import java.io.ByteArrayOutputStream

data class HlsConfig(
    val targetSegmentSec: Double = 1.0,
    val hasAudio: Boolean = true,
)

/**
 * Turns encoder output into TS segments cut on keyframes.
 *
 * Feed it H.264 access units ([onVideo], Annex-B) and ADTS audio frames ([onAudio]) with timestamps in
 * microseconds on one shared timeline. A segment is closed when a keyframe arrives and at least ~80 % of
 * the target duration has elapsed (the encoder is expected to emit a keyframe every target duration).
 * Frames before the first keyframe are dropped. Thread-safe.
 */
class HlsSegmenter(
    private val config: HlsConfig,
    private val store: SegmentStore,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) {
    private val muxer = TsMuxer(config.hasAudio)
    private var codecConfig: ByteArray? = null
    private var current: ByteArrayOutputStream? = null
    private var currentStartUs = 0L

    private val targetUs = (config.targetSegmentSec * 1_000_000).toLong()
    private val minCutUs = (targetUs * 0.8).toLong()

    /** SPS+PPS in Annex-B, from the encoder's CODEC_CONFIG buffer. */
    @Synchronized
    fun onCodecConfig(spsPps: ByteArray) {
        codecConfig = spsPps.copyOf()
    }

    @Synchronized
    fun onVideo(accessUnit: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        if (keyFrame) {
            if (current == null) {
                startSegment(ptsUs)
            } else if (ptsUs - currentStartUs >= minCutUs) {
                finishSegment(ptsUs)
                startSegment(ptsUs)
            }
        }
        val out = current ?: return // still waiting for the first keyframe
        var au = accessUnit
        val csd = codecConfig
        if (keyFrame && csd != null && !AnnexB.containsNalType(au, AnnexB.NAL_SPS)) au = csd + au
        if (!AnnexB.startsWithAud(au)) au = AnnexB.AUD + au
        muxer.writeVideo(out, au, ptsUs, keyFrame)
    }

    @Synchronized
    fun onAudio(adtsFrame: ByteArray, ptsUs: Long) {
        if (!config.hasAudio) return
        val out = current ?: return
        muxer.writeAudio(out, adtsFrame, ptsUs)
    }

    /** True when the current segment has run well past its target: ask the encoder for a sync frame. */
    @Synchronized
    fun needsKeyFrame(nowUs: Long): Boolean = current != null && nowUs - currentStartUs > targetUs * 3 / 2

    private fun startSegment(ptsUs: Long) {
        val out = ByteArrayOutputStream(256 * 1024)
        muxer.writeTables(out)
        current = out
        currentStartUs = ptsUs
    }

    private fun finishSegment(endUs: Long) {
        val out = current ?: return
        muxer.flushAudio(out)
        store.add((endUs - currentStartUs) / 1_000_000.0, out.toByteArray(), wallClockMs())
        current = null
    }
}
