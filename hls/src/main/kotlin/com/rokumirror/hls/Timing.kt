package com.rokumirror.hls

import kotlin.math.abs

/**
 * Maps codec timestamps onto the stream timeline (0 = session start, in µs).
 * MediaCodec surface input normally stamps frames on the same monotonic clock as System.nanoTime(); if a
 * device uses another base, the first sample anchors the mapping to "now" instead.
 */
class TimestampMapper(private val originUs: Long) {
    private var offsetUs: Long? = null

    fun map(sampleUs: Long, nowUs: Long): Long {
        val offset = offsetUs ?: (if (abs(sampleUs - nowUs) < SAME_CLOCK_WINDOW_US) 0L else sampleUs - nowUs).also { offsetUs = it }
        return (sampleUs - offset - originUs).coerceAtLeast(0)
    }

    private companion object {
        const val SAME_CLOCK_WINDOW_US = 5_000_000L
    }
}

/**
 * A *model* of glass-to-glass delay, not a measurement. A live HLS player starts about three target
 * durations behind the newest segment, a segment is only published once complete, and encode plus player
 * start-up add a roughly fixed cost. The constants are assumptions to be replaced by measurements.
 */
object DelayEstimator {
    const val PLAYER_HOLD_BACK_SEGMENTS = 3
    const val ENCODE_AND_PUBLISH_SEC = 0.3
    const val PLAYER_DECODE_SEC = 0.5

    fun estimateSeconds(segmentSec: Double): Double =
        PLAYER_HOLD_BACK_SEGMENTS * segmentSec + ENCODE_AND_PUBLISH_SEC + PLAYER_DECODE_SEC
}
