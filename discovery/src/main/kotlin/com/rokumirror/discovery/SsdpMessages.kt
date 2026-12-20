package com.rokumirror.discovery

object SsdpMessages {
    const val MULTICAST_ADDRESS = "239.255.255.250"
    const val PORT = 1900
    const val ROKU_SEARCH_TARGET = "roku:ecp"

    /** The M-SEARCH datagram payload. Lines are CRLF terminated and the message ends with a blank line. */
    fun mSearch(searchTarget: String = ROKU_SEARCH_TARGET, mx: Int = 2): String =
        "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: $MULTICAST_ADDRESS:$PORT\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: $mx\r\n" +
            "ST: $searchTarget\r\n" +
            "\r\n"
}
