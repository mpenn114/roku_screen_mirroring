package com.rokumirror.ecp

import java.net.URLEncoder

/** Builds Roku External Control Protocol URLs. This is the single place that knows the ECP shapes. */
object EcpUrls {
    const val DEFAULT_PORT = 8060

    /** Channel id of "Roku Media Player". */
    const val MEDIA_PLAYER_APP_ID = "2213"

    /** Percent-encodes for use in a query value (space becomes %20, never '+'). */
    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun base(host: String, port: Int) = "http://$host:$port"

    /**
     * POST target that makes Roku Media Player play [playlistUrl]:
     * http://host:8060/launch/2213?url=<encoded>&videoName=Phone&videoFormat=hls
     */
    fun launchMediaPlayer(
        host: String,
        playlistUrl: String,
        videoName: String = "Phone",
        videoFormat: String = "hls",
        port: Int = DEFAULT_PORT,
    ): String = "${base(host, port)}/launch/$MEDIA_PLAYER_APP_ID" +
        "?url=${encode(playlistUrl)}&videoName=${encode(videoName)}&videoFormat=${encode(videoFormat)}"

    /**
     * The older "play this URL in Media Player" form many Roku casting tools use:
     * POST /input/15985?t=v&u=<url>&k=(null)&videoName=...&videoFormat=...
     * Sent after the app is open, in case /launch ignored the url parameters.
     */
    fun inputMediaPlayer(
        host: String,
        playlistUrl: String,
        videoName: String = "Phone",
        videoFormat: String = "hls",
        port: Int = DEFAULT_PORT,
    ): String = "${base(host, port)}/input/15985" +
        "?t=v&u=${encode(playlistUrl)}&k=(null)&videoName=${encode(videoName)}&videoFormat=${encode(videoFormat)}"

    fun deviceInfo(host: String, port: Int = DEFAULT_PORT) = "${base(host, port)}/query/device-info"
    fun apps(host: String, port: Int = DEFAULT_PORT) = "${base(host, port)}/query/apps"
    fun activeApp(host: String, port: Int = DEFAULT_PORT) = "${base(host, port)}/query/active-app"
    fun mediaPlayer(host: String, port: Int = DEFAULT_PORT) = "${base(host, port)}/query/media-player"
    fun keypressHome(host: String, port: Int = DEFAULT_PORT) = "${base(host, port)}/keypress/Home"
}
