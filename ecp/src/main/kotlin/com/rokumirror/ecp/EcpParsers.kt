package com.rokumirror.ecp

data class DeviceInfo(val name: String?, val model: String?)

enum class PlayerState { NONE, STARTUP, OPEN, BUFFER, PLAY, PAUSE, STOP, CLOSE, UNKNOWN }

/** What /query/active-app says. [appId] is null on the Roku home screen / screensaver. */
data class ActiveApp(val appId: String?, val name: String?)

/** Tiny regex readers: ECP replies are small flat XML and the platform XML parsers differ between JVM and Android. */
object EcpParsers {
    private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    private fun tag(xml: String, name: String): String? =
        Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.isNotEmpty() }?.let(::unescape)

    fun deviceInfo(xml: String): DeviceInfo {
        val name = tag(xml, "user-device-name") ?: tag(xml, "friendly-device-name") ?: tag(xml, "friendly-model-name")
        return DeviceInfo(name, tag(xml, "model-name"))
    }

    fun installedAppIds(xml: String): Set<String> =
        Regex("<app\\s[^>]*?id=\"([^\"]+)\"").findAll(xml).map { it.groupValues[1] }.toSet()

    fun activeApp(xml: String): ActiveApp {
        val m = Regex("<app(\\s[^>]*)?>(.*?)</app>", RegexOption.DOT_MATCHES_ALL).find(xml)
            ?: return ActiveApp(null, null)
        val id = Regex("id=\"([^\"]+)\"").find(m.groupValues[1])?.groupValues?.get(1)
        return ActiveApp(id, unescape(m.groupValues[2].trim()).ifEmpty { null })
    }

    fun playerState(xml: String): PlayerState {
        val state = Regex("<player\\s[^>]*?state=\"([^\"]+)\"").find(xml)?.groupValues?.get(1)?.lowercase()
            ?: return PlayerState.UNKNOWN
        return when (state) {
            "none" -> PlayerState.NONE
            "startup" -> PlayerState.STARTUP
            "open" -> PlayerState.OPEN
            "buffer" -> PlayerState.BUFFER
            "play" -> PlayerState.PLAY
            "pause" -> PlayerState.PAUSE
            "stop" -> PlayerState.STOP
            "close" -> PlayerState.CLOSE
            else -> PlayerState.UNKNOWN
        }
    }
}

/** Result of parsing the "Add device by IP" text field. */
sealed interface ManualAddress {
    data class Valid(val host: String, val port: Int) : ManualAddress
    data class Invalid(val reason: String) : ManualAddress

    companion object {
        fun parse(input: String): ManualAddress {
            val text = input.trim().removePrefix("http://").trimEnd('/')
            if (text.isEmpty()) return Invalid("Enter the Roku's IP address")
            val parts = text.split(':')
            if (parts.size > 2) return Invalid("Use the form 192.168.1.50")
            val octets = parts[0].split('.')
            val valid = octets.size == 4 && octets.all { o -> o.isNotEmpty() && o.length <= 3 && o.all(Char::isDigit) && o.toInt() in 0..255 }
            if (!valid) return Invalid("'${parts[0]}' is not a valid IPv4 address")
            if (parts[0] == "0.0.0.0" || parts[0].startsWith("127.") || parts[0] == "255.255.255.255") {
                return Invalid("That address cannot be a Roku on your network")
            }
            val port = if (parts.size == 2) parts[1].toIntOrNull()?.takeIf { it in 1..65535 }
                ?: return Invalid("Invalid port '${parts[1]}'") else EcpUrls.DEFAULT_PORT
            return Valid(parts[0], port)
        }
    }
}
