package com.rokumirror.hls

/** Helpers for H.264 Annex-B byte streams (start-code delimited NAL units). */
object AnnexB {
    const val NAL_SLICE_IDR = 5
    const val NAL_SPS = 7
    const val NAL_PPS = 8
    const val NAL_AUD = 9

    /** Access unit delimiter: start code + NAL type 9 + "primary_pic_type = any". */
    val AUD = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())

    /** NAL unit types found in [data], in order. */
    fun nalTypes(data: ByteArray): List<Int> {
        val types = ArrayList<Int>()
        var i = 0
        while (i + 3 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                types += data[i + 3].toInt() and 0x1F
                i += 3
            } else {
                i++
            }
        }
        return types
    }

    fun containsNalType(data: ByteArray, type: Int) = nalTypes(data).contains(type)

    fun startsWithAud(data: ByteArray) = nalTypes(data).firstOrNull() == NAL_AUD
}
