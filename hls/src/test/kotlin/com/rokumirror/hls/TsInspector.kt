package com.rokumirror.hls

import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Test-side TS demuxer that checks structural validity and reassembles PES payloads. */
class TsInspector(val data: ByteArray) {
    class Pes(val pts90k: Long, val payload: ByteArray, val randomAccess: Boolean, val pcr: Long?)

    val packets = data.size / TsMuxer.PACKET
    val pmtStreams = LinkedHashMap<Int, Int>() // pid -> stream type
    val pes = HashMap<Int, MutableList<Pes>>()
    var pcrPid = -1

    init {
        assertEquals(0, data.size % TsMuxer.PACKET, "length must be a multiple of 188")
        val lastCc = HashMap<Int, Int>()
        val building = HashMap<Int, java.io.ByteArrayOutputStream>()
        val meta = HashMap<Int, Pair<Boolean, Long?>>()
        fun flush(pid: Int) {
            val buf = building.remove(pid) ?: return
            val b = buf.toByteArray()
            assertTrue(b.size >= 14 && b[0].toInt() == 0 && b[1].toInt() == 0 && b[2].toInt() == 1, "bad PES start on $pid")
            val declared = ((b[4].toInt() and 0xFF) shl 8) or (b[5].toInt() and 0xFF)
            if (declared != 0) assertEquals(declared + 6, b.size, "PES length mismatch on $pid")
            assertEquals(0x80, b[7].toInt() and 0xC0, "PTS flag expected")
            val pts = ((b[9].toLong() and 0x0E) shl 29) or ((b[10].toLong() and 0xFF) shl 22) or
                ((b[11].toLong() and 0xFE) shl 14) or ((b[12].toLong() and 0xFF) shl 7) or ((b[13].toLong() and 0xFE) shr 1)
            val (ra, pcr) = meta.getValue(pid)
            pes.getOrPut(pid) { mutableListOf() } += Pes(pts, b.copyOfRange(9 + 5, b.size), ra, pcr)
        }
        for (i in 0 until packets) {
            val o = i * TsMuxer.PACKET
            assertEquals(0x47, data[o].toInt() and 0xFF, "sync byte at packet $i")
            val pusi = data[o + 1].toInt() and 0x40 != 0
            val pid = ((data[o + 1].toInt() and 0x1F) shl 8) or (data[o + 2].toInt() and 0xFF)
            val afc = (data[o + 3].toInt() shr 4) and 3
            val cc = data[o + 3].toInt() and 0xF
            lastCc[pid]?.let { assertEquals((it + 1) and 0xF, cc, "continuity on pid $pid at packet $i") }
            lastCc[pid] = cc
            var p = o + 4
            var ra = false
            var pcr: Long? = null
            if (afc and 2 != 0) {
                val afLen = data[p].toInt() and 0xFF
                if (afLen > 0) {
                    val flags = data[p + 1].toInt()
                    ra = flags and 0x40 != 0
                    if (flags and 0x10 != 0) {
                        pcr = ((data[p + 2].toLong() and 0xFF) shl 25) or ((data[p + 3].toLong() and 0xFF) shl 17) or
                            ((data[p + 4].toLong() and 0xFF) shl 9) or ((data[p + 5].toLong() and 0xFF) shl 1) or
                            ((data[p + 6].toLong() and 0xFF) shr 7)
                    }
                }
                p += 1 + afLen
            }
            if (afc and 1 == 0) continue
            val end = o + TsMuxer.PACKET
            if (pid == TsMuxer.PID_PAT || pid == TsMuxer.PID_PMT) {
                assertTrue(pusi)
                val ptr = data[p].toInt() and 0xFF
                parseSection(pid, data, p + 1 + ptr)
            } else {
                if (pusi) {
                    flush(pid)
                    building[pid] = java.io.ByteArrayOutputStream()
                    meta[pid] = ra to pcr
                }
                building.getValue(pid).write(data, p, end - p)
            }
        }
        building.keys.toList().forEach(::flush)
    }

    private fun parseSection(pid: Int, d: ByteArray, s: Int) {
        val len = ((d[s + 1].toInt() and 0x0F) shl 8) or (d[s + 2].toInt() and 0xFF)
        val section = d.copyOfRange(s, s + 3 + len)
        assertEquals(0L, TsMuxer.crc32Mpeg2(section), "PSI CRC must verify (CRC over whole section is 0)")
        if (pid == TsMuxer.PID_PMT) {
            assertEquals(0x02, section[0].toInt())
            pcrPid = ((section[8].toInt() and 0x1F) shl 8) or (section[9].toInt() and 0xFF)
            val infoLen = ((section[10].toInt() and 0x0F) shl 8) or (section[11].toInt() and 0xFF)
            var q = 12 + infoLen
            while (q < section.size - 4) {
                val type = section[q].toInt() and 0xFF
                val epid = ((section[q + 1].toInt() and 0x1F) shl 8) or (section[q + 2].toInt() and 0xFF)
                val esLen = ((section[q + 3].toInt() and 0x0F) shl 8) or (section[q + 4].toInt() and 0xFF)
                pmtStreams[epid] = type
                q += 5 + esLen
            }
        } else {
            assertEquals(0x00, section[0].toInt())
        }
    }
}
