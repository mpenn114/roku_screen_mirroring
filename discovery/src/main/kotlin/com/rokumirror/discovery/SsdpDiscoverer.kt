package com.rokumirror.discovery

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/** Minimal datagram channel so discovery logic can be tested without a network. */
interface SsdpTransport : Closeable {
    fun send(payload: ByteArray)

    /** Returns the next datagram as text, or null if nothing arrived within [timeoutMs]. */
    fun receive(timeoutMs: Int): String?
}

class UdpSsdpTransport(private val socket: DatagramSocket = DatagramSocket()) : SsdpTransport {
    private val group = InetAddress.getByName(SsdpMessages.MULTICAST_ADDRESS)
    private val buffer = ByteArray(2048)

    override fun send(payload: ByteArray) {
        socket.send(DatagramPacket(payload, payload.size, group, SsdpMessages.PORT))
    }

    override fun receive(timeoutMs: Int): String? {
        socket.soTimeout = timeoutMs.coerceAtLeast(1)
        val packet = DatagramPacket(buffer, buffer.size)
        return try {
            socket.receive(packet)
            String(packet.data, 0, packet.length, Charsets.UTF_8)
        } catch (e: SocketTimeoutException) {
            null
        }
    }

    override fun close() = socket.close()
}

class SsdpDiscoverer(
    private val openTransport: () -> SsdpTransport = { UdpSsdpTransport() },
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /**
     * Sends M-SEARCH (twice, UDP is lossy) and collects unique devices until [timeoutMs] elapses.
     * Blocking: call from a background thread.
     */
    fun discover(timeoutMs: Long = 3000, onFound: (RokuDevice) -> Unit = {}): List<RokuDevice> {
        val found = LinkedHashMap<String, RokuDevice>()
        val payload = SsdpMessages.mSearch().toByteArray(Charsets.UTF_8)
        openTransport().use { transport ->
            val start = nowMs()
            val deadline = start + timeoutMs
            transport.send(payload)
            var resent = false
            while (true) {
                val now = nowMs()
                if (now >= deadline) break
                if (!resent && now - start >= timeoutMs / 3) {
                    transport.send(payload)
                    resent = true
                }
                val raw = transport.receive(minOf(deadline - now, 250L).toInt()) ?: continue
                val device = SsdpResponseParser.parse(raw) ?: continue
                if (found.putIfAbsent(device.host, device) == null) onFound(device)
            }
        }
        return found.values.toList()
    }
}
