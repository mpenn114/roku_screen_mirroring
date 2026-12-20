package com.rokumirror.discovery

/** A Roku found on the LAN (or entered manually). */
data class RokuDevice(
    val host: String,
    val port: Int = 8060,
    val name: String? = null,
    val usn: String? = null,
) {
    val displayName: String get() = name ?: "Roku ($host)"
}
