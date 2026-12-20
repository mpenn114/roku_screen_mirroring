package com.rokumirror.discovery

import java.net.URI

object SsdpResponseParser {
    /**
     * Parses one SSDP datagram. Returns a device only for a "200 OK" search response (or NOTIFY)
     * whose ST/NT is roku:ecp and whose LOCATION carries a host.
     */
    fun parse(raw: String): RokuDevice? {
        val lines = raw.split("\r\n", "\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val first = lines[0].trim()
        val isResponse = first.startsWith("HTTP/1.1 200") || first.startsWith("HTTP/1.0 200")
        val isNotify = first.startsWith("NOTIFY")
        if (!isResponse && !isNotify) return null

        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        val target = headers["st"] ?: headers["nt"] ?: return null
        if (!target.equals(SsdpMessages.ROKU_SEARCH_TARGET, ignoreCase = true)) return null

        val location = headers["location"] ?: return null
        val uri = try {
            URI(location)
        } catch (e: Exception) {
            return null
        }
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = if (uri.port > 0) uri.port else 8060
        return RokuDevice(host = host, port = port, usn = headers["usn"])
    }
}
