package com.rokumirror.hls

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val SPS_PPS = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0xC0.toByte(), 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())

/** A fake access unit: start code + NAL header + random bytes of the given size. */
private fun au(nalType: Int, size: Int, seed: Int = 0): ByteArray =
    byteArrayOf(0, 0, 0, 1, (0x60 or nalType).toByte()) + Random(seed).nextBytes(size).also { b ->
        for (i in b.indices) if (b[i].toInt() == 0) b[i] = 1 // avoid accidental start codes
    }

class AnnexBAdtsTest {
    @Test
    fun scansNalTypes() {
        val data = SPS_PPS + au(5, 10)
        assertEquals(listOf(7, 8, 5), AnnexB.nalTypes(data))
        assertTrue(AnnexB.containsNalType(data, 7))
        assertFalse(AnnexB.startsWithAud(data))
        assertTrue(AnnexB.startsWithAud(AnnexB.AUD + data))
    }

    @Test
    fun adtsHeaderFields() {
        val frame = ByteArray(100) { 3 }
        val w = Adts.wrap(frame, 48000, 2)
        assertEquals(107, w.size)
        assertEquals(0xFF, w[0].toInt() and 0xFF)
        assertEquals(0xF1, w[1].toInt() and 0xFF)
        assertEquals(1, (w[2].toInt() shr 6) and 3, "LC profile")
        assertEquals(3, (w[2].toInt() shr 2) and 0xF, "48 kHz index")
        val chan = ((w[2].toInt() and 1) shl 2) or ((w[3].toInt() shr 6) and 3)
        assertEquals(2, chan)
        val len = ((w[3].toInt() and 3) shl 11) or ((w[4].toInt() and 0xFF) shl 3) or ((w[5].toInt() and 0xFF) shr 5)
        assertEquals(107, len)
        assertContentEquals(frame, w.copyOfRange(7, 107))
    }
}

class TsMuxerTest {
    @Test
    fun crcMatchesKnownCheckValue() {
        assertEquals(0x0376E6E7L, TsMuxer.crc32Mpeg2("123456789".toByteArray()))
    }

    @Test
    fun tablesDeclareVideoAndAudio() {
        val out = ByteArrayOutputStream()
        TsMuxer(hasAudio = true).writeTables(out)
        val t = TsInspector(out.toByteArray())
        assertEquals(2, t.packets)
        assertEquals(mapOf(0x100 to 0x1B, 0x101 to 0x0F), t.pmtStreams)
        assertEquals(0x100, t.pcrPid)
    }

    @Test
    fun tablesWithoutAudio() {
        val out = ByteArrayOutputStream()
        TsMuxer(hasAudio = false).writeTables(out)
        assertEquals(mapOf(0x100 to 0x1B), TsInspector(out.toByteArray()).pmtStreams)
    }

    @Test
    fun videoPayloadSurvivesAtAllAwkwardSizes() {
        // Sizes around the 184-byte payload boundary exercise every stuffing path (AF of 1 byte, flags-only, PCR+stuffing).
        val sizes = listOf(1, 2, 150, 160, 161, 162, 169, 170, 171, 176, 177, 178, 183, 184, 185, 360, 361, 368, 369, 1000, 50_000)
        for (keyFrame in listOf(true, false)) {
            val mux = TsMuxer(hasAudio = false)
            val out = ByteArrayOutputStream()
            mux.writeTables(out)
            val frames = sizes.mapIndexed { i, s -> au(1, s, i) }
            frames.forEachIndexed { i, f -> mux.writeVideo(out, f, i * 33_333L, keyFrame) }
            val t = TsInspector(out.toByteArray())
            val got = t.pes.getValue(0x100)
            assertEquals(frames.size, got.size)
            frames.forEachIndexed { i, f ->
                assertContentEquals(f, got[i].payload, "frame $i (size ${f.size}, key=$keyFrame)")
                assertEquals(TsMuxer.toPts90k(i * 33_333L), got[i].pts90k)
                assertEquals(keyFrame, got[i].randomAccess)
                assertNotNull(got[i].pcr, "PCR on first packet of every video PES")
            }
        }
    }

    @Test
    fun audioIsBatchedAndAligned() {
        val mux = TsMuxer(hasAudio = true)
        val out = ByteArrayOutputStream()
        mux.writeTables(out)
        val frames = (0 until 10).map { Adts.wrap(Random(it).nextBytes(300), 48000, 2) }
        frames.forEachIndexed { i, f -> mux.writeAudio(out, f, i * 21_333L) }
        mux.flushAudio(out)
        val audio = TsInspector(out.toByteArray()).pes.getValue(0x101)
        assertEquals(3, audio.size, "10 frames, 4 per PES => 4+4+2")
        assertContentEquals(frames.take(4).fold(ByteArray(0)) { a, b -> a + b }, audio[0].payload)
        assertEquals(TsMuxer.toPts90k(0), audio[0].pts90k)
        assertEquals(TsMuxer.toPts90k(4 * 21_333L), audio[1].pts90k)
    }

    @Test
    fun timestampsPastThe33BitWrapStayEncodable() {
        val mux = TsMuxer(false)
        val out = ByteArrayOutputStream()
        mux.writeTables(out)
        val us = (1L shl 33) * 100 / 9 + 5_000_000 // ~26.5 h
        mux.writeVideo(out, au(5, 10), us, true)
        val pts = TsInspector(out.toByteArray()).pes.getValue(0x100).single().pts90k
        assertEquals(TsMuxer.toPts90k(us) and 0x1FFFFFFFFL, pts)
    }
}

class PlaylistTest {
    @Test
    fun rendersExactLivePlaylist() {
        val text = PlaylistGenerator.render(
            listOf(PlaylistEntry("seg_5.ts", 1.0), PlaylistEntry("seg_6.ts", 1.0333), PlaylistEntry("seg_7.ts", 0.98)),
            firstSequence = 5,
        )
        assertEquals(
            "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:5\n" +
                "#EXTINF:1.000,\nseg_5.ts\n#EXTINF:1.033,\nseg_6.ts\n#EXTINF:0.980,\nseg_7.ts\n",
            text,
        )
    }

    @Test
    fun targetDurationIsRoundedNotCeiled() {
        assertTrue("TARGETDURATION:1\n" in PlaylistGenerator.render(listOf(PlaylistEntry("a.ts", 1.4)), 0))
        assertTrue("TARGETDURATION:2\n" in PlaylistGenerator.render(listOf(PlaylistEntry("a.ts", 1.6)), 0))
        assertTrue("TARGETDURATION:2\n" in PlaylistGenerator.render(listOf(PlaylistEntry("a.ts", 1.0)), 0, minTargetSec = 2))
    }

    @Test
    fun endlistOnlyWhenEnded() {
        assertFalse("ENDLIST" in PlaylistGenerator.render(listOf(PlaylistEntry("a.ts", 1.0)), 0))
        assertTrue(PlaylistGenerator.render(listOf(PlaylistEntry("a.ts", 1.0)), 0, ended = true).endsWith("#EXT-X-ENDLIST\n"))
    }
}

class SegmentStoreTest {
    @Test
    fun notReadyUntilEnoughSegmentsThenRolls() {
        val store = SegmentStore(playlistSize = 3, retainExtra = 2, minSegmentsToStart = 3)
        assertNull(store.playlist())
        repeat(2) { store.add(1.0, byteArrayOf(1), 0) }
        assertNull(store.playlist(), "2 < 3 segments")
        store.add(1.0, byteArrayOf(1), 0)
        assertTrue("#EXT-X-MEDIA-SEQUENCE:0\n" in store.playlist()!!)
        repeat(4) { store.add(1.0, byteArrayOf(1), 0) } // total 7 produced
        val pl = store.playlist()!!
        assertTrue("#EXT-X-MEDIA-SEQUENCE:4\n" in pl, pl)
        assertEquals(3, Regex("seg_\\d+\\.ts").findAll(pl).count())
        assertNotNull(store.segment("seg_2.ts"), "retained beyond the playlist window for slow fetchers")
        assertNull(store.segment("seg_1.ts"), "expired")
    }

    @Test
    fun statsTrackBitrateAndFetches() {
        val store = SegmentStore()
        repeat(3) { store.add(1.0, ByteArray(500_000), 0) } // 4 Mbit per 1 s
        assertEquals(4000, store.stats(0).recentBitrateKbps)
        assertNull(store.stats(0).msSinceLastFetch)
        store.noteFetch(true, 500_000, 1_000)
        val s = store.stats(3_500)
        assertEquals(2_500L, s.msSinceLastFetch)
        assertEquals(1L, s.segmentFetches)
    }

    @Test
    fun endedStoreServesEndlistEvenWhenShort() {
        val store = SegmentStore(minSegmentsToStart = 3)
        store.add(1.0, byteArrayOf(1), 0)
        store.end()
        assertTrue(store.playlist()!!.contains("#EXT-X-ENDLIST"))
    }
}

class HlsSegmenterTest {
    private fun run(
        seconds: Int, fps: Int = 30, gopFrames: Int = 30, audio: Boolean = true,
        leadingDeltaFrames: Int = 0, target: Double = 1.0, store: SegmentStore = SegmentStore(playlistSize = 10, retainExtra = 10),
    ): Pair<HlsSegmenter, SegmentStore> {
        val seg = HlsSegmenter(HlsConfig(target, audio), store, { 0L })
        seg.onCodecConfig(SPS_PPS)
        val frameUs = 1_000_000L / fps
        repeat(leadingDeltaFrames) { seg.onVideo(au(1, 100, it), -(leadingDeltaFrames - it) * frameUs, false) }
        for (i in 0 until seconds * fps) {
            val t = i * frameUs
            val key = i % gopFrames == 0
            seg.onVideo(if (key) au(5, 3000, i) else au(1, 300, i), t, key)
            if (audio && i % 2 == 0) seg.onAudio(Adts.wrap(ByteArray(200) { 5 }, 48000, 2), t)
        }
        return seg to store
    }

    @Test
    fun cutsOneSecondSegmentsOnKeyframes() {
        val (_, store) = run(seconds = 5)
        // 5 s of video with keyframes at 0,1,2,3,4 s: segments 0..3 are closed, the 5th is still open.
        assertEquals(4L, store.stats(0).segmentsProduced)
        for (n in 0..3) {
            val s = store.segment("seg_$n.ts")!!
            assertEquals(1.0, s.durationSec, 0.001)
        }
    }

    @Test
    fun everySegmentIsIndependentlyDecodableAndWellFormed() {
        val (_, store) = run(seconds = 4)
        for (n in 0..2) {
            val t = TsInspector(store.segment("seg_$n.ts")!!.data)
            assertEquals(mapOf(0x100 to 0x1B, 0x101 to 0x0F), t.pmtStreams)
            val video = t.pes.getValue(0x100)
            assertEquals(30, video.size)
            assertTrue(video.first().randomAccess, "starts on a keyframe")
            assertTrue(video.drop(1).none { it.randomAccess })
            // First access unit: AUD, SPS, PPS, IDR in that order.
            assertEquals(listOf(9, 7, 8, 5), AnnexB.nalTypes(video.first().payload))
            // Following frames carry just an AUD + slice.
            assertEquals(listOf(9, 1), AnnexB.nalTypes(video[1].payload))
            assertTrue(t.pes.getValue(0x101).isNotEmpty(), "audio present in segment $n")
        }
    }

    @Test
    fun dropsFramesBeforeFirstKeyframe() {
        val (_, store) = run(seconds = 3, leadingDeltaFrames = 5)
        val first = TsInspector(store.segment("seg_0.ts")!!.data).pes.getValue(0x100)
        assertEquals(30, first.size)
        assertTrue(first[0].randomAccess)
    }

    @Test
    fun earlyExtraKeyframeDoesNotProduceTinySegment() {
        val store = SegmentStore(playlistSize = 10, retainExtra = 10)
        val seg = HlsSegmenter(HlsConfig(1.0, false), store, { 0L })
        seg.onVideo(au(5, 100), 0, true)
        seg.onVideo(au(5, 100), 300_000, true) // sync-frame request landed early: must not cut at 0.3 s
        seg.onVideo(au(5, 100), 1_000_000, true)
        assertEquals(1L, store.stats(0).segmentsProduced)
        assertEquals(1.0, store.segment("seg_0.ts")!!.durationSec, 0.001)
    }

    @Test
    fun asksForKeyframeWhenSegmentOverruns() {
        val seg = HlsSegmenter(HlsConfig(1.0, false), SegmentStore(), { 0L })
        assertFalse(seg.needsKeyFrame(5_000_000), "nothing started yet")
        seg.onVideo(au(5, 100), 0, true)
        assertFalse(seg.needsKeyFrame(1_400_000))
        assertTrue(seg.needsKeyFrame(1_600_000))
    }

    @Test
    fun twoSecondSegments() {
        val (_, store) = run(seconds = 7, gopFrames = 60, target = 2.0, audio = false)
        assertEquals(3L, store.stats(0).segmentsProduced)
        assertEquals(2.0, store.segment("seg_1.ts")!!.durationSec, 0.001)
    }

    @Test
    fun videoOnlyStreamHasNoAudioPid() {
        val (_, store) = run(seconds = 3, audio = false)
        assertEquals(mapOf(0x100 to 0x1B), TsInspector(store.segment("seg_0.ts")!!.data).pmtStreams)
    }
}

class HlsHttpServerTest {
    private fun get(url: String, headers: Map<String, String> = emptyMap(), method: String = "GET"): Triple<Int, ByteArray, Map<String, List<String>>> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        val code = c.responseCode
        val body = (if (code < 400) c.inputStream else c.errorStream)?.readBytes() ?: ByteArray(0)
        return Triple(code, body, c.headerFields)
    }

    private fun withServer(allow: (String) -> Boolean = { it == "127.0.0.1" }, block: (HlsHttpServer, SegmentStore, String) -> Unit) {
        val store = SegmentStore(playlistSize = 3, retainExtra = 1, minSegmentsToStart = 2)
        val server = HlsHttpServer(store, "tok3n", allow)
        server.start(2000, false)
        try {
            block(server, store, "http://127.0.0.1:${server.listeningPort}")
        } finally {
            server.stop()
        }
    }

    @Test
    fun servesPlaylistAndSegmentsWithCorrectTypes() = withServer { server, store, base ->
        assertEquals(503, get("$base/tok3n/live.m3u8").first, "not ready yet")
        val bytes = ByteArray(1000) { it.toByte() }
        store.add(1.0, bytes, 0); store.add(1.0, bytes, 0)
        val (code, body, headers) = get("$base${server.playlistPath()}")
        assertEquals(200, code)
        assertTrue(String(body).startsWith("#EXTM3U"))
        assertEquals("application/vnd.apple.mpegurl", headers["Content-Type"]!!.first())
        val (c2, b2, h2) = get("$base/tok3n/seg_1.ts")
        assertEquals(200, c2)
        assertContentEquals(bytes, b2)
        assertEquals("video/MP2T", h2["Content-Type"]!!.first())
        assertEquals(1L, store.stats(0).segmentFetches)
        assertEquals(1L, store.stats(0).playlistFetches)
    }

    @Test
    fun refusesWrongTokenWrongPathAndWrongMethod() = withServer { _, store, base ->
        store.add(1.0, byteArrayOf(1), 0); store.add(1.0, byteArrayOf(1), 0)
        assertEquals(404, get("$base/wrong/live.m3u8").first)
        assertEquals(404, get("$base/live.m3u8").first)
        assertEquals(404, get("$base/tok3n/seg_99.ts").first, "expired/unknown segment")
        assertEquals(404, get("$base/tok3n/../etc/passwd").first)
        assertEquals(404, get("$base/tok3n/seg_1.ts.bak").first)
        assertEquals(405, get("$base/tok3n/live.m3u8", method = "POST").first)
    }

    @Test
    fun refusesClientsThatAreNotTheRoku() = withServer(allow = { it == "192.168.1.42" }) { _, store, base ->
        store.add(1.0, byteArrayOf(1), 0); store.add(1.0, byteArrayOf(1), 0)
        assertEquals(403, get("$base/tok3n/live.m3u8").first)
        assertEquals(403, get("$base/tok3n/seg_0.ts").first)
        assertEquals(0L, store.stats(0).segmentFetches, "refused requests must not count as Roku activity")
        assertEquals(2L, store.stats(0).refusedRequests)
        assertEquals("127.0.0.1", store.stats(0).lastRefusedIp)
    }

    @Test
    fun supportsRangeRequests() = withServer { _, store, base ->
        val bytes = ByteArray(1000) { (it % 251).toByte() }
        store.add(1.0, bytes, 0); store.add(1.0, bytes, 0)
        val (code, body, h) = get("$base/tok3n/seg_0.ts", mapOf("Range" to "bytes=100-199"))
        assertEquals(206, code)
        assertContentEquals(bytes.copyOfRange(100, 200), body)
        assertEquals("bytes 100-199/1000", h["Content-Range"]!!.first())
        assertContentEquals(bytes.copyOfRange(900, 1000), get("$base/tok3n/seg_0.ts", mapOf("Range" to "bytes=-100")).second)
        assertEquals(416, get("$base/tok3n/seg_0.ts", mapOf("Range" to "bytes=5000-")).first)
    }

    @Test
    fun parseRange() {
        assertEquals(0..9, HlsHttpServer.parseRange("bytes=0-9", 100))
        assertEquals(90..99, HlsHttpServer.parseRange("bytes=90-", 100))
        assertEquals(0..99, HlsHttpServer.parseRange("bytes=0-5000", 100))
        assertNull(HlsHttpServer.parseRange("bytes=-", 100))
        assertNull(HlsHttpServer.parseRange("items=1-2", 100))
        assertNull(HlsHttpServer.parseRange("bytes=50-10", 100))
    }
}

class TimingTest {
    @Test
    fun sameClockPassesThroughRelativeToOrigin() {
        val m = TimestampMapper(originUs = 1_000_000)
        assertEquals(500_000, m.map(1_500_000, nowUs = 1_510_000))
        assertEquals(2_000_000, m.map(3_000_000, nowUs = 3_010_000))
    }

    @Test
    fun foreignClockIsAnchoredAtFirstSample() {
        val m = TimestampMapper(originUs = 1_000_000)
        // codec clock is 10^12 µs away from the monotonic clock; first sample arrives "now" = 2_000_000
        assertEquals(1_000_000, m.map(1_000_000_000_000, nowUs = 2_000_000))
        assertEquals(1_033_333, m.map(1_000_000_033_333, nowUs = 2_040_000))
    }

    @Test
    fun neverNegative() {
        assertEquals(0, TimestampMapper(5_000_000).map(4_000_000, 4_000_000))
    }

    @Test
    fun delayModelScalesWithSegmentLength() {
        assertEquals(3.8, DelayEstimator.estimateSeconds(1.0), 1e-9)
        assertEquals(6.8, DelayEstimator.estimateSeconds(2.0), 1e-9)
    }
}
