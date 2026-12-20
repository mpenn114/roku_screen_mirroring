package com.rokumirror.hls

import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Independent check of the muxer/segmenter: real x264 + AAC elementary streams (made by ffmpeg) go through
 * [HlsSegmenter]; then ffprobe/ffmpeg demux and decode the segments and the generated playlist.
 * Skipped automatically when ffmpeg is not installed.
 */
class FfmpegInteropTest {
    private fun ffmpegAvailable() = try {
        ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start().waitFor(10, TimeUnit.SECONDS)
    } catch (e: Exception) {
        false
    }

    private fun run(vararg cmd: String): Pair<Int, String> {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue(p.waitFor(120, TimeUnit.SECONDS), "timeout: ${cmd.toList()}")
        return p.exitValue() to out
    }

    /** Splits Annex-B into access units at AUD (type 9) NALs. */
    private fun splitAccessUnits(d: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 4 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                if ((d[i + 3].toInt() and 0x1F) == 9) starts += if (i > 0 && d[i - 1].toInt() == 0) i - 1 else i
                i += 3
            } else i++
        }
        return starts.mapIndexed { n, s -> d.copyOfRange(s, if (n + 1 < starts.size) starts[n + 1] else d.size) }
    }

    private fun splitAdts(d: ByteArray): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        var i = 0
        while (i + 7 <= d.size && (d[i].toInt() and 0xFF) == 0xFF) {
            val len = ((d[i + 3].toInt() and 3) shl 11) or ((d[i + 4].toInt() and 0xFF) shl 3) or ((d[i + 5].toInt() and 0xFF) shr 5)
            frames += d.copyOfRange(i, i + len)
            i += len
        }
        return frames
    }

    @Test
    fun ffmpegDemuxesAndDecodesOurSegmentsAndPlaylist() {
        assumeTrue("ffmpeg not installed", ffmpegAvailable())
        val dir = File("build/ffmpeg-interop").apply { deleteRecursively(); mkdirs() }
        val seconds = 8
        val (c1, o1) = run(
            "ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30", "-t", "$seconds",
            "-c:v", "libx264", "-profile:v", "main", "-bf", "0", "-g", "30", "-keyint_min", "30", "-sc_threshold", "0",
            "-b:v", "4M", "-bsf:v", "h264_metadata=aud=insert", "-f", "h264", File(dir, "in.h264").path,
        )
        assertEquals(0, c1, o1)
        val (c2, o2) = run(
            "ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "$seconds",
            "-ac", "2", "-c:a", "aac", "-b:a", "128k", "-f", "adts", File(dir, "in.aac").path,
        )
        assertEquals(0, c2, o2)

        val video = splitAccessUnits(File(dir, "in.h264").readBytes())
        val audio = splitAdts(File(dir, "in.aac").readBytes())
        assertEquals(seconds * 30, video.size)

        val store = SegmentStore(playlistSize = 20, retainExtra = 20)
        val seg = HlsSegmenter(HlsConfig(1.0, true), store, { 0L })
        var ai = 0
        video.forEachIndexed { i, au ->
            val t = i * 1_000_000L / 30
            val key = AnnexB.containsNalType(au, AnnexB.NAL_SLICE_IDR)
            // Interleave audio up to this video time, like two encoder threads would.
            while (ai < audio.size && ai * 1024L * 1_000_000 / 48000 <= t) {
                seg.onAudio(audio[ai], ai * 1024L * 1_000_000 / 48000); ai++
            }
            seg.onVideo(au, t, key)
        }
        val produced = store.stats(0).segmentsProduced.toInt()
        assertEquals(seconds - 1, produced, "the last (open) second is not published")

        for (n in 0 until produced) File(dir, "seg_$n.ts").writeBytes(store.segment("seg_$n.ts")!!.data)
        val playlist = store.playlist()!!
        File(dir, "live.m3u8").writeText(playlist)

        // Each segment on its own: right codecs, ~1 s, decodes with zero errors.
        for (n in 0 until produced) {
            val f = File(dir, "seg_$n.ts").path
            val (pc, probe) = run("ffprobe", "-v", "error", "-show_entries", "stream=codec_name,width,height,profile", "-of", "compact", f)
            assertEquals(0, pc, probe)
            assertTrue("codec_name=h264" in probe && "width=1280" in probe && "height=720" in probe, probe)
            assertTrue("codec_name=aac" in probe, probe)
            val (dc, decode) = run("ffmpeg", "-v", "error", "-i", f, "-f", "null", "-")
            assertEquals(0, dc, decode)
            assertEquals("", decode.trim(), "decoder complained about seg_$n: $decode")
        }

        fun framesIn(playlistFile: File): Int {
            val (pc, out) = run(
                "ffprobe", "-v", "error", "-count_frames", "-select_streams", "v:0",
                "-show_entries", "stream=nb_read_frames", "-of", "default=nw=1:nk=1", playlistFile.path,
            )
            assertEquals(0, pc, out)
            return out.lines().first { it.isNotBlank() }.trim().toInt()
        }

        // 1) Live playlist (no ENDLIST): like a real player, ffmpeg starts 3 segments from the live edge.
        assertEquals(3 * 30, framesIn(File(dir, "live.m3u8")), "live playlist is joined 3 target durations from the end")

        // 2) Same segments with ENDLIST: every frame of every published segment must demux and decode.
        store.end()
        File(dir, "ended.m3u8").writeText(store.playlist()!!)
        assertTrue(File(dir, "ended.m3u8").readText().endsWith("#EXT-X-ENDLIST\n"))
        assertEquals((seconds - 1) * 30, framesIn(File(dir, "ended.m3u8")), "all video frames decode through the playlist")
        val (ac, aout) = run("ffmpeg", "-v", "error", "-i", File(dir, "ended.m3u8").path, "-f", "null", "-")
        assertEquals(0, ac, aout)
        assertEquals("", aout.trim(), aout)
    }
}
