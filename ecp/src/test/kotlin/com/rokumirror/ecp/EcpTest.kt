package com.rokumirror.ecp

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EcpUrlsTest {
    @Test
    fun buildsExactLaunchUrl() {
        val url = EcpUrls.launchMediaPlayer("192.168.1.42", "http://192.168.1.20:8099/abc/live.m3u8")
        assertEquals(
            "http://192.168.1.42:8060/launch/2213?url=http%3A%2F%2F192.168.1.20%3A8099%2Fabc%2Flive.m3u8" +
                "&videoName=Phone&videoFormat=hls",
            url,
        )
    }

    @Test
    fun encodesSpacesAsPercent20AndReservedChars() {
        assertEquals("a%20b%26c%3Dd%2Fe", EcpUrls.encode("a b&c=d/e"))
        val url = EcpUrls.launchMediaPlayer("10.0.0.2", "http://x/y?z=1&w=2", videoName = "My Phone")
        assertTrue("url=http%3A%2F%2Fx%2Fy%3Fz%3D1%26w%3D2&videoName=My%20Phone&videoFormat=hls" in url)
        assertFalse('+' in url)
    }

    @Test
    fun buildsInputUrl() {
        assertEquals(
            "http://192.168.1.42:8060/input/15985?t=v&u=http%3A%2F%2F192.168.1.20%3A80%2Ft%2Flive.m3u8&k=(null)&videoName=Phone&videoFormat=hls",
            EcpUrls.inputMediaPlayer("192.168.1.42", "http://192.168.1.20:80/t/live.m3u8"),
        )
    }

    @Test
    fun queryUrls() {
        assertEquals("http://1.2.3.4:8060/query/device-info", EcpUrls.deviceInfo("1.2.3.4"))
        assertEquals("http://1.2.3.4:9000/query/media-player", EcpUrls.mediaPlayer("1.2.3.4", 9000))
    }
}

class EcpParsersTest {
    @Test
    fun deviceInfo() {
        val xml = "<device-info><friendly-device-name>Living &amp; Room</friendly-device-name>" +
            "<user-device-name>Living Room TV</user-device-name><model-name>Roku Ultra</model-name></device-info>"
        assertEquals(DeviceInfo("Living Room TV", "Roku Ultra"), EcpParsers.deviceInfo(xml))
        assertEquals("Living & Room", EcpParsers.deviceInfo("<d><friendly-device-name>Living &amp; Room</friendly-device-name></d>").name)
        assertEquals(DeviceInfo(null, null), EcpParsers.deviceInfo("<device-info/>"))
    }

    @Test
    fun apps() {
        val xml = "<apps><app id=\"12\" type=\"appl\" version=\"4.2\">Netflix</app>" +
            "<app id=\"2213\" type=\"appl\" version=\"5.1\">Roku Media Player</app></apps>"
        assertEquals(setOf("12", "2213"), EcpParsers.installedAppIds(xml))
    }

    @Test
    fun activeApp() {
        assertEquals(
            ActiveApp("2213", "Roku Media Player"),
            EcpParsers.activeApp("<active-app>\n<app id=\"2213\" type=\"appl\" version=\"5.1\">Roku Media Player</app>\n</active-app>"),
        )
        assertEquals(ActiveApp(null, "Roku"), EcpParsers.activeApp("<active-app><app>Roku</app></active-app>"))
        assertEquals(ActiveApp(null, null), EcpParsers.activeApp(""))
    }

    @Test
    fun playerState() {
        assertEquals(PlayerState.PLAY, EcpParsers.playerState("<player error=\"false\" state=\"play\"><plugin id=\"2213\"/></player>"))
        assertEquals(PlayerState.CLOSE, EcpParsers.playerState("<player state=\"close\"/>"))
        assertEquals(PlayerState.UNKNOWN, EcpParsers.playerState("<player state=\"weird\"/>"))
        assertEquals(PlayerState.UNKNOWN, EcpParsers.playerState("nonsense"))
    }
}

class ManualAddressTest {
    @Test
    fun acceptsPlainAndPortAndUrlForms() {
        assertEquals(ManualAddress.Valid("192.168.1.50", 8060), ManualAddress.parse(" 192.168.1.50 "))
        assertEquals(ManualAddress.Valid("192.168.1.50", 9000), ManualAddress.parse("192.168.1.50:9000"))
        assertEquals(ManualAddress.Valid("10.0.0.2", 8060), ManualAddress.parse("http://10.0.0.2:8060/"))
    }

    @Test
    fun rejectsBadInput() {
        for (bad in listOf("", "roku.local", "192.168.1", "192.168.1.256", "1.2.3.4:99999", "1.2.3.4:x", "0.0.0.0", "127.0.0.1", "1.2.3.4:1:2")) {
            assertIs<ManualAddress.Invalid>(ManualAddress.parse(bad), "should reject '$bad'")
        }
    }
}

private class FakeTransport(val handler: (String, String) -> HttpResult) : HttpTransport {
    val calls = mutableListOf<Pair<String, String>>()
    override fun request(method: String, url: String, timeoutMs: Int): HttpResult {
        calls += method to url
        return handler(method, url)
    }
}

class EcpClientTest {
    @Test
    fun launchPostsExactUrl() {
        val t = FakeTransport { _, _ -> HttpResult(200, "") }
        assertEquals(LaunchResult.Ok, EcpClient(t).launchHls("192.168.1.42", "http://192.168.1.20:80/t/live.m3u8"))
        assertEquals("POST", t.calls.single().first)
        assertTrue(t.calls.single().second.startsWith("http://192.168.1.42:8060/launch/2213?url=http%3A%2F%2F"))
    }

    @Test
    fun mapsErrors() {
        assertEquals(LaunchResult.Forbidden, EcpClient(FakeTransport { _, _ -> HttpResult(403, "") }).launchHls("1.1.1.1", "u"))
        assertIs<LaunchResult.Failed>(EcpClient(FakeTransport { _, _ -> HttpResult(500, "") }).launchHls("1.1.1.1", "u"))
        assertIs<LaunchResult.Failed>(EcpClient(FakeTransport { _, _ -> throw IOException("timeout") }).launchHls("1.1.1.1", "u"))
    }

    @Test
    fun queriesReturnNullOnFailure() {
        val down = EcpClient(FakeTransport { _, _ -> throw IOException("down") })
        assertNull(down.playerState("1.1.1.1"))
        assertNull(down.activeApp("1.1.1.1"))
        assertNull(down.isMediaPlayerInstalled("1.1.1.1"))
        val ok = EcpClient(FakeTransport { _, _ -> HttpResult(200, "<apps><app id=\"1\">x</app></apps>") })
        assertEquals(false, ok.isMediaPlayerInstalled("1.1.1.1"))
    }

    @Test
    fun checkMediaPlayerDistinguishesFailures() {
        assertEquals(PlayerCheck.Installed, EcpClient(FakeTransport { _, _ -> HttpResult(200, "<apps><app id=\"2213\">x</app></apps>") }).checkMediaPlayer("h"))
        assertEquals(PlayerCheck.NotInstalled, EcpClient(FakeTransport { _, _ -> HttpResult(200, "<apps/>") }).checkMediaPlayer("h"))
        assertEquals(PlayerCheck.Refused(403), EcpClient(FakeTransport { _, _ -> HttpResult(403, "") }).checkMediaPlayer("h"))
        val u = EcpClient(FakeTransport { _, _ -> throw java.net.SocketTimeoutException("connect timed out") }).checkMediaPlayer("h")
        assertIs<PlayerCheck.Unreachable>(u)
        assertTrue("SocketTimeoutException" in u.detail)
    }

    @Test
    fun realHttpTransportPostsAndReads() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var seenMethod = ""
        var seenQuery = ""
        server.createContext("/launch/2213") { ex ->
            seenMethod = ex.requestMethod
            seenQuery = ex.requestURI.rawQuery
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        server.createContext("/query/media-player") { ex ->
            val body = "<player state=\"play\"/>".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val port = server.address.port
            val client = EcpClient()
            assertEquals(LaunchResult.Ok, client.launchHls("127.0.0.1", "http://h:1/t/live.m3u8", port))
            assertEquals("POST", seenMethod)
            assertEquals("url=http%3A%2F%2Fh%3A1%2Ft%2Flive.m3u8&videoName=Phone&videoFormat=hls", seenQuery)
            assertEquals(PlayerState.PLAY, client.playerState("127.0.0.1", port))
        } finally {
            server.stop(0)
        }
    }
}

class PlaybackMonitorTest {
    private fun sample(now: Long, app: String? = "2213", known: Boolean = true, state: PlayerState? = PlayerState.PLAY, fetchAgo: Long? = 500) =
        PlaybackSample(now, app, known, state, fetchAgo)

    @Test
    fun startingThenHealthy() {
        val m = PlaybackMonitor()
        m.onLaunch(0)
        assertEquals(Verdict.STARTING, m.evaluate(sample(2_000, app = null, known = true, state = null, fetchAgo = null)))
        assertEquals(Verdict.HEALTHY, m.evaluate(sample(4_000, fetchAgo = 300)))
    }

    @Test
    fun neverFetchedAfterGraceIsStalled() {
        val m = PlaybackMonitor()
        m.onLaunch(0)
        assertEquals(Verdict.STALLED, m.evaluate(sample(25_000, fetchAgo = null)))
    }

    @Test
    fun leavingMediaPlayerIsConfirmedOverTwoPolls() {
        val m = PlaybackMonitor()
        m.onLaunch(0)
        m.evaluate(sample(3_000))
        assertEquals(Verdict.HEALTHY, m.evaluate(sample(5_000, app = null, state = null, fetchAgo = 600)))
        assertEquals(Verdict.STOPPED_BY_USER, m.evaluate(sample(7_000, app = null, state = null, fetchAgo = 2_600)))
    }

    @Test
    fun blipDoesNotCountAsStop() {
        val m = PlaybackMonitor()
        m.onLaunch(0)
        m.evaluate(sample(3_000))
        m.evaluate(sample(5_000, app = null, state = null))
        assertEquals(Verdict.HEALTHY, m.evaluate(sample(7_000)))
        assertEquals(Verdict.HEALTHY, m.evaluate(sample(9_000, app = null, state = null)))
    }

    @Test
    fun playerClosedIsUserStop() {
        val m = PlaybackMonitor()
        m.onLaunch(0)
        m.evaluate(sample(3_000))
        m.evaluate(sample(5_000, state = PlayerState.CLOSE))
        assertEquals(Verdict.STOPPED_BY_USER, m.evaluate(sample(7_000, state = PlayerState.CLOSE)))
    }

    @Test
    fun stillOpenButNotFetchingIsStalled() {
        val m = PlaybackMonitor()
        m.onLaunch(0)
        m.evaluate(sample(3_000))
        assertEquals(Verdict.STALLED, m.evaluate(sample(20_000, fetchAgo = 12_000)))
    }

    @Test
    fun homeScreenDuringStartupIsNotAStop() {
        val m = PlaybackMonitor()
        m.onLaunch(0)
        assertEquals(Verdict.STARTING, m.evaluate(sample(2_000, app = null, state = null, fetchAgo = null)))
        assertEquals(Verdict.STARTING, m.evaluate(sample(4_000, app = null, state = null, fetchAgo = null)))
    }

    @Test
    fun relaunchResetsState() {
        val m = PlaybackMonitor()
        m.onLaunch(0)
        m.evaluate(sample(3_000))
        m.onLaunch(30_000)
        assertEquals(Verdict.STARTING, m.evaluate(sample(32_000, fetchAgo = 25_000)))
    }
}
