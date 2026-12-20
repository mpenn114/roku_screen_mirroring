package com.rokumirror.discovery

/** An IPv4 address on a local interface with its prefix length. */
data class LocalAddress(val address: String, val prefixLength: Int)

object LanAddress {
    fun ipv4ToInt(ip: String): Int? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        var result = 0
        for (p in parts) {
            val n = p.toIntOrNull() ?: return null
            if (n !in 0..255 || p.length > 3) return null
            result = (result shl 8) or n
        }
        return result
    }

    fun isPrivateIpv4(ip: String): Boolean {
        val v = ipv4ToInt(ip) ?: return false
        val a = v ushr 24
        val b = (v ushr 16) and 0xFF
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    fun sameSubnet(a: String, b: String, prefixLength: Int): Boolean {
        val x = ipv4ToInt(a) ?: return false
        val y = ipv4ToInt(b) ?: return false
        if (prefixLength !in 0..32) return false
        if (prefixLength == 0) return true
        val mask = -1 shl (32 - prefixLength)
        return (x and mask) == (y and mask)
    }

    /**
     * Picks which of the phone's addresses the Roku should use to reach us: the one on the Roku's
     * subnet, else the first private one, else the first one. Null if there are no candidates.
     */
    fun chooseFor(rokuHost: String, candidates: List<LocalAddress>): String? {
        val v4 = candidates.filter { ipv4ToInt(it.address) != null }
        return v4.firstOrNull { sameSubnet(it.address, rokuHost, it.prefixLength) }?.address
            ?: v4.firstOrNull { isPrivateIpv4(it.address) }?.address
            ?: v4.firstOrNull()?.address
    }
}
