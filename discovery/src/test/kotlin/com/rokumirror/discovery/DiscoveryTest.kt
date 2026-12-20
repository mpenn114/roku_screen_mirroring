package com.rokumirror.discovery

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SsdpMessagesTest {
    @Test
    fun mSearchIsWellFormed() {
        val msg = SsdpMessages.mSearch()
        assertEquals(
            "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: roku:ecp\r\n\r\n",
            msg,
        )
    }
}

class SsdpResponseParserTest {
    private val good = "HTTP/1.1 200 OK\r\nCache-Control: max-age=3600\r\nST: roku:ecp\r\n" +
        "USN: uuid:roku:ecp:YN00AB123456\r\nExt: \r\nServer: Roku/9.4.0 UPnP/1.0\r\n" +
        "LOCATION: http://192.168.1.42:8060/\r\n\r\n"

    @Test
    fun parsesRokuResponse() {
        val d = assertNotNull(SsdpResponseParser.parse(good))
        assertEquals("192.168.1.42", d.host)
        assertEquals(8060, d.port)
        assertEquals("uuid:roku:ecp:YN00AB123456", d.usn)
    }

    @Test
    fun headerNamesAreCaseInsensitive() {
        val d = SsdpResponseParser.parse(good.replace("LOCATION", "Location").replace("ST:", "st:"))
        assertNotNull(d)
    }

    @Test
    fun ignoresOtherDevices() {
        assertNull(SsdpResponseParser.parse(good.replace("roku:ecp\r\nUSN", "upnp:rootdevice\r\nUSN")))
    }

    @Test
    fun ignoresMSearchEchoAndGarbage() {
        assertNull(SsdpResponseParser.parse(SsdpMessages.mSearch()))
        assertNull(SsdpResponseParser.parse(""))
        assertNull(SsdpResponseParser.parse("HTTP/1.1 200 OK\r\nST: roku:ecp\r\n\r\n")) // no LOCATION
        assertNull(SsdpResponseParser.parse("HTTP/1.1 200 OK\r\nST: roku:ecp\r\nLOCATION: not a url\r\n\r\n"))
    }

    @Test
    fun usesNonDefaultPort() {
        val d = SsdpResponseParser.parse(good.replace("192.168.1.42:8060", "10.0.0.5:9000"))
        assertEquals(9000, d?.port)
    }
}

private class FakeTransport(private val inbound: ArrayDeque<String?>, val sent: MutableList<String>) : SsdpTransport {
    var closed = false
    override fun send(payload: ByteArray) { sent += String(payload) }
    override fun receive(timeoutMs: Int): String? = if (inbound.isEmpty()) null else inbound.removeFirst()
    override fun close() { closed = true }
}

class SsdpDiscovererTest {
    private fun response(ip: String) =
        "HTTP/1.1 200 OK\r\nST: roku:ecp\r\nUSN: uuid:$ip\r\nLOCATION: http://$ip:8060/\r\n\r\n"

    @Test
    fun collectsUniqueDevicesAndResends() {
        var t = 0L
        val sent = mutableListOf<String>()
        val transport = FakeTransport(
            ArrayDeque(listOf(response("192.168.1.2"), null, response("192.168.1.2"), "junk", response("192.168.1.3"))),
            sent,
        )
        val seen = mutableListOf<String>()
        val result = SsdpDiscoverer({ transport }, { t.also { t += 250 } })
            .discover(timeoutMs = 3000) { seen += it.host }
        assertEquals(listOf("192.168.1.2", "192.168.1.3"), result.map { it.host })
        assertEquals(result.map { it.host }, seen)
        assertEquals(2, sent.size, "M-SEARCH should be sent once and re-sent once")
        assertTrue(sent.all { it.startsWith("M-SEARCH") })
        assertTrue(transport.closed)
    }

    @Test
    fun returnsEmptyWhenNobodyAnswers() {
        var t = 0L
        val transport = FakeTransport(ArrayDeque(), mutableListOf())
        assertEquals(emptyList(), SsdpDiscoverer({ transport }, { t.also { t += 500 } }).discover(2000))
    }
}

class LanAddressTest {
    private val cellular = LocalAddress("100.64.3.9", 24)
    private val wifi = LocalAddress("192.168.1.20", 24)
    private val other = LocalAddress("10.0.0.7", 8)

    @Test
    fun prefersAddressOnRokuSubnet() {
        assertEquals("192.168.1.20", LanAddress.chooseFor("192.168.1.42", listOf(cellular, other, wifi)))
        assertEquals("10.0.0.7", LanAddress.chooseFor("10.9.9.9", listOf(wifi, other)))
    }

    @Test
    fun fallsBackToPrivateThenAny() {
        assertEquals("192.168.1.20", LanAddress.chooseFor("172.16.0.1", listOf(cellular, wifi)))
        assertEquals("100.64.3.9", LanAddress.chooseFor("172.16.0.1", listOf(cellular)))
        assertNull(LanAddress.chooseFor("1.2.3.4", emptyList()))
    }

    @Test
    fun ipv4Helpers() {
        assertTrue(LanAddress.isPrivateIpv4("172.31.0.1"))
        assertTrue(!LanAddress.isPrivateIpv4("172.32.0.1"))
        assertNull(LanAddress.ipv4ToInt("256.1.1.1"))
        assertNull(LanAddress.ipv4ToInt("1.2.3"))
        assertTrue(LanAddress.sameSubnet("192.168.1.1", "192.168.2.1", 16))
        assertTrue(!LanAddress.sameSubnet("192.168.1.1", "192.168.2.1", 24))
    }
}
