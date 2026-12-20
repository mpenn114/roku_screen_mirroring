package com.rokumirror.ecp

enum class Verdict {
    /** Launched recently, Roku has not fetched anything yet. */
    STARTING,
    HEALTHY,
    /** The Roku left Media Player or closed the player: the user stopped playback. Do not fight it. */
    STOPPED_BY_USER,
    /** Media Player is open but it stopped pulling segments (network blip, buffering death). Safe to relaunch. */
    STALLED,
}

/** One observation of the Roku. Null fields mean the query failed or had no answer. */
data class PlaybackSample(
    val nowMs: Long,
    val activeAppId: String?,
    val activeAppKnown: Boolean,
    val playerState: PlayerState?,
    /** Milliseconds since the Roku last requested the playlist or a segment from us; null if it never has. */
    val msSinceLastFetch: Long?,
)

/**
 * Decides, from periodic samples, whether the Roku is still playing our stream.
 * Pure logic: call [onLaunch] whenever the launch request is (re)sent, then [evaluate] per poll.
 */
class PlaybackMonitor(
    private val startGraceMs: Long = 20_000,
    private val stallMs: Long = 10_000,
    private val confirmPolls: Int = 2,
) {
    private var launchedAtMs = 0L
    private var everFetched = false
    private var leftPolls = 0

    fun onLaunch(nowMs: Long) {
        launchedAtMs = nowMs
        everFetched = false
        leftPolls = 0
    }

    fun evaluate(s: PlaybackSample): Verdict {
        if (s.msSinceLastFetch != null && s.msSinceLastFetch < launchedAgo(s.nowMs)) everFetched = true

        val left = (s.activeAppKnown && s.activeAppId != EcpUrls.MEDIA_PLAYER_APP_ID) ||
            (everFetched && (s.playerState == PlayerState.CLOSE || s.playerState == PlayerState.STOP ||
                s.playerState == PlayerState.NONE))
        // While starting up the Roku may still be showing Home, so only believe "left" once it has fetched or grace passed.
        val believable = everFetched || launchedAgo(s.nowMs) > startGraceMs
        leftPolls = if (left && believable) leftPolls + 1 else 0
        if (leftPolls >= confirmPolls) return Verdict.STOPPED_BY_USER

        if (!everFetched) {
            return if (launchedAgo(s.nowMs) <= startGraceMs) Verdict.STARTING else Verdict.STALLED
        }
        val quiet = s.msSinceLastFetch ?: Long.MAX_VALUE
        return if (quiet > stallMs) Verdict.STALLED else Verdict.HEALTHY
    }

    private fun launchedAgo(nowMs: Long) = nowMs - launchedAtMs
}
