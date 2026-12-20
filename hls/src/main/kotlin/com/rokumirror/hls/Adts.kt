package com.rokumirror.hls

/** Wraps raw AAC-LC frames from MediaCodec in 7-byte ADTS headers (what MPEG-TS carries). */
object Adts {
    private val SAMPLE_RATES = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
    )

    const val HEADER_SIZE = 7

    fun sampleRateIndex(sampleRate: Int): Int {
        val idx = SAMPLE_RATES.indexOf(sampleRate)
        require(idx >= 0) { "Unsupported AAC sample rate $sampleRate" }
        return idx
    }

    fun wrap(frame: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        require(channels in 1..7) { "Unsupported channel count $channels" }
        val length = frame.size + HEADER_SIZE
        require(length < (1 shl 13)) { "AAC frame too large for ADTS" }
        val out = ByteArray(length)
        val profile = 1 // AAC-LC (audio object type 2) minus one
        out[0] = 0xFF.toByte()
        out[1] = 0xF1.toByte() // MPEG-4, layer 0, no CRC
        out[2] = ((profile shl 6) or (sampleRateIndex(sampleRate) shl 2) or (channels shr 2)).toByte()
        out[3] = (((channels and 3) shl 6) or (length shr 11)).toByte()
        out[4] = ((length shr 3) and 0xFF).toByte()
        out[5] = (((length and 7) shl 5) or 0x1F).toByte()
        out[6] = 0xFC.toByte()
        System.arraycopy(frame, 0, out, HEADER_SIZE, frame.size)
        return out
    }
}
