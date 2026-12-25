package com.rokumirror.ecp

import java.net.HttpURLConnection
import java.net.URL

data class HttpResult(val code: Int, val body: String)

interface HttpTransport {
    /** Performs a request; throws java.io.IOException on connection failure. */
    fun request(method: String, url: String, timeoutMs: Int): HttpResult
}

class UrlConnectionTransport : HttpTransport {
    override fun request(method: String, url: String, timeoutMs: Int): HttpResult {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.useCaches = false
            if (method == "POST") {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(0)
                conn.outputStream.close()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return HttpResult(code, body)
        } finally {
            conn.disconnect()
        }
    }
}

sealed interface LaunchResult {
    data object Ok : LaunchResult
    /** Roku "Control by mobile apps" is set to Limited/Disabled. */
    data object Forbidden : LaunchResult
    data object MediaPlayerNotInstalled : LaunchResult
    data class Failed(val message: String) : LaunchResult
}

sealed interface PlayerCheck {
    data object Installed : PlayerCheck
    data object NotInstalled : PlayerCheck
    /** The Roku answered but with an error status (e.g. 403 when network access is Limited). */
    data class Refused(val code: Int) : PlayerCheck
    /** No answer at all: wrong IP, Roku asleep/off, different network, or blocked. */
    data class Unreachable(val detail: String) : PlayerCheck
}

class EcpClient(
    private val transport: HttpTransport = UrlConnectionTransport(),
    private val timeoutMs: Int = 4000,
) {
    private fun get(url: String): String? = try {
        transport.request("GET", url, timeoutMs).takeIf { it.code in 200..299 }?.body
    } catch (e: java.io.IOException) {
        null
    }

    fun deviceInfo(host: String, port: Int = EcpUrls.DEFAULT_PORT): DeviceInfo? =
        get(EcpUrls.deviceInfo(host, port))?.let(EcpParsers::deviceInfo)

    /** True/false if the Roku answered, null if it could not be reached. */
    fun isMediaPlayerInstalled(host: String, port: Int = EcpUrls.DEFAULT_PORT): Boolean? =
        get(EcpUrls.apps(host, port))?.let { EcpUrls.MEDIA_PLAYER_APP_ID in EcpParsers.installedAppIds(it) }

    fun checkMediaPlayer(host: String, port: Int = EcpUrls.DEFAULT_PORT): PlayerCheck = try {
        val r = transport.request("GET", EcpUrls.apps(host, port), timeoutMs)
        when {
            r.code !in 200..299 -> PlayerCheck.Refused(r.code)
            EcpUrls.MEDIA_PLAYER_APP_ID in EcpParsers.installedAppIds(r.body) -> PlayerCheck.Installed
            else -> PlayerCheck.NotInstalled
        }
    } catch (e: java.io.IOException) {
        PlayerCheck.Unreachable("${e.javaClass.simpleName}: ${e.message ?: "no details"}")
    }

    fun activeApp(host: String, port: Int = EcpUrls.DEFAULT_PORT): ActiveApp? =
        get(EcpUrls.activeApp(host, port))?.let(EcpParsers::activeApp)

    fun playerState(host: String, port: Int = EcpUrls.DEFAULT_PORT): PlayerState? =
        get(EcpUrls.mediaPlayer(host, port))?.let(EcpParsers::playerState)

    fun launchHls(host: String, playlistUrl: String, port: Int = EcpUrls.DEFAULT_PORT): LaunchResult =
        post(EcpUrls.launchMediaPlayer(host, playlistUrl, port = port), host, port)

    /** Alternate start: tells an already-open Media Player to play the URL. */
    fun playViaInput(host: String, playlistUrl: String, port: Int = EcpUrls.DEFAULT_PORT): LaunchResult =
        post(EcpUrls.inputMediaPlayer(host, playlistUrl, port = port), host, port)

    private fun post(url: String, host: String, port: Int): LaunchResult = try {
        val r = transport.request("POST", url, timeoutMs)
        when (r.code) {
            in 200..299 -> LaunchResult.Ok
            403 -> LaunchResult.Forbidden
            else -> LaunchResult.Failed("Roku answered HTTP ${r.code} to the launch request")
        }
    } catch (e: java.io.IOException) {
        LaunchResult.Failed("Could not reach the Roku at $host:$port (${e.message ?: e.javaClass.simpleName})")
    }
}
