package com.rokumirror.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.rokumirror.discovery.LanAddress
import com.rokumirror.ecp.EcpClient
import com.rokumirror.ecp.LaunchResult
import com.rokumirror.ecp.PlaybackMonitor
import com.rokumirror.ecp.PlaybackSample
import com.rokumirror.ecp.PlayerCheck
import com.rokumirror.ecp.Verdict
import com.rokumirror.hls.DelayEstimator
import com.rokumirror.hls.HlsConfig
import com.rokumirror.hls.HlsHttpServer
import com.rokumirror.hls.HlsSegmenter
import com.rokumirror.hls.SegmentStore
import com.rokumirror.hls.TimestampMapper
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One mirroring run: capture -> H.264/AAC -> TS segments -> HTTP server -> tell the Roku to play it,
 * then babysit it (Wi-Fi changes, Roku stalls/stops, thermal and battery limits) until it ends.
 */
class MirrorSession(
    private val context: Context,
    private val projection: MediaProjection,
    private val device: SavedDevice,
    private val settings: MirrorSettings,
    /** Called exactly once, from a background thread. */
    private val onEnded: (reason: String, isError: Boolean) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ended = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ecp = EcpClient()
    private val playbackMonitor = PlaybackMonitor()
    private val store = SegmentStore(playlistSize = 4, retainExtra = 3, minSegmentsToStart = 3)

    private val pm = context.getSystemService(PowerManager::class.java)
    private val wifiLock = context.applicationContext.getSystemService(WifiManager::class.java)
        .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "RokuMirror")

    @Volatile private var segmenter: HlsSegmenter? = null
    private var server: HlsHttpServer? = null
    private var video: VideoEncoder? = null
    private var audio: AudioCapture? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    private var originUs = 0L
    private lateinit var videoClock: TimestampMapper
    private lateinit var audioClock: TimestampMapper

    @Volatile private var thermalStatus = PowerManager.THERMAL_STATUS_NONE
    private var lanIp: String = ""

    // Loop state
    private var phase = Phase.STARTING
    private var message = "Preparing…"
    private var throttleNote: String? = null
    private var appliedBps = 0
    private var needsLaunch = true
    private var launchFailures = 0
    private var lastLaunchAttemptMs = 0L
    private var restarts = 0
    private var healthySinceMs = 0L
    private var wifiLostAtMs = 0L
    private var launchedAtMs = 0L
    private val frameCount = java.util.concurrent.atomic.AtomicLong()
    private val keyFrameCount = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var lastFrameAtMs = 0L
    private var lastPokeMs = 0L
    @Volatile private var lastVideoUs = 0L
    private var lastSyncRequestMs = 0L
    private var startedMs = 0L
    private var pokeToggle = false
    private var kicked = false

    fun start() {
        scope.launch {
            try {
                run()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                finish("Mirroring failed: ${t.message ?: t.javaClass.simpleName}", true)
            }
        }
    }

    fun stop() = finish("Stopped", false)

    private fun nowUs() = System.nanoTime() / 1000
    private fun nowMs() = System.currentTimeMillis()

    private suspend fun run() {
        publish()
        val wifi = WifiMonitor.state.value
        lanIp = LanAddress.chooseFor(device.host, wifi.addresses)
            ?: return finish("Not connected to the same Wi-Fi as the Roku", true)

        // Fail early with a useful message rather than letting the Roku show a cryptic error.
        when (val check = withContext(Dispatchers.IO) { ecp.checkMediaPlayer(device.host, device.port) }) {
            PlayerCheck.Installed -> Unit
            PlayerCheck.NotInstalled ->
                return finish("Install \"Roku Media Player\" (free, Roku Channel Store) on the Roku, then try again.", true)
            is PlayerCheck.Refused ->
                return finish(
                    "The Roku at ${device.host} answered HTTP ${check.code} and refused control. On the Roku: Settings, System, " +
                        "Advanced system settings, Control by mobile apps, Network access: set Default or Permissive.",
                    true,
                )
            is PlayerCheck.Unreachable ->
                return finish(
                    "Can't reach the Roku at ${device.host}:${device.port} (${check.detail}). Check its IP in Roku Settings > " +
                        "Network > About, that it is awake, and that the phone is on the same Wi-Fi (not a guest network).",
                    true,
                )
        }

        wifiLock.acquire()
        thermalListener = PowerManager.OnThermalStatusChangedListener { thermalStatus = it }.also {
            pm.addThermalStatusListener(Runnable::run, it)
        }
        thermalStatus = pm.currentThermalStatus

        // Android 14+: the callback must be registered before createVirtualDisplay.
        projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() = finish("Screen capture was stopped", false)
        }.also { projection.registerCallback(it, mainHandler) }

        originUs = nowUs()
        videoClock = TimestampMapper(originUs)
        audioClock = TimestampMapper(originUs)

        if (settings.captureAudio && context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            val a = AudioCapture(projection, { frame, pts -> segmenter?.onAudio(frame, audioClock.map(pts, nowUs())) }, ::nowUs)
            if (a.prepare()) audio = a
        }

        val seg = HlsSegmenter(HlsConfig(settings.segmentSec.toDouble(), hasAudio = audio != null), store)
        segmenter = seg

        val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        server = HlsHttpServer(store, token, isClientAllowed = { it == device.host }).also {
            it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        }

        appliedBps = settings.bitrateKbps * 1000
        val encoder = VideoEncoder(
            settings.resolution.width, settings.resolution.height, MirrorSettings.FPS,
            appliedBps, settings.segmentSec,
            object : VideoEncoder.Listener {
                override fun onCodecConfig(spsPps: ByteArray) = seg.onCodecConfig(spsPps)
                override fun onFrame(data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
                    frameCount.incrementAndGet()
                    if (keyFrame) keyFrameCount.incrementAndGet()
                    lastFrameAtMs = nowMs()
                    // Use arrival time on the monotonic clock rather than the codec PTS: repeated/forced frames can
                    // carry stalled or odd PTS, which would stop segments from ever reaching their duration.
                    seg.onVideo(data, (nowUs() - originUs).coerceAtLeast(lastVideoUs + 1).also { lastVideoUs = it }, keyFrame)
                }
                override fun onError(error: Throwable) = finish("Video encoder failed: ${error.message}", true)
            },
        )
        video = encoder
        encoder.start()

        // A fixed 16:9 canvas: the system fits the (possibly rotated) screen inside it with black bars,
        // so rotating the phone never needs an encoder restart.
        val dpi = context.resources.displayMetrics.densityDpi
        virtualDisplay = projection.createVirtualDisplay(
            "RokuMirror", settings.resolution.width, settings.resolution.height, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encoder.inputSurface, null, mainHandler,
        )
        audio?.start()

        lastFrameAtMs = nowMs()
        startedMs = nowMs()
        val readyDeadline = nowMs() + 30_000
        while (!store.isReady()) {
            if (nowMs() > readyDeadline) {
                return finish(
                    "No video was produced (encoder frames: ${frameCount.get()}, keyframes: ${keyFrameCount.get()}, " +
                        "segments: ${store.stats(nowMs()).segmentsProduced}). Try again with something moving on screen; " +
                        "if it repeats, tell the developer these numbers.",
                    true,
                )
            }
            requestSyncIfNeeded(seg, encoder, nowMs())
            keepFramesFlowing(nowMs())
            delay(100)
        }

        phase = Phase.LAUNCHING
        message = "Starting playback on ${device.displayName}…"
        var lastPollMs = 0L
        var lastThrottleMs = 0L
        while (scope.isActive) {
            val now = nowMs()
            requestSyncIfNeeded(seg, encoder, now)
            keepFramesFlowing(now)

            if (!checkWifi(now)) return
            if (now - lastThrottleMs >= 5_000) { lastThrottleMs = now; if (!applyThrottle()) return }

            if (needsLaunch && wifiLostAtMs == 0L && now - lastLaunchAttemptMs >= 2_000) {
                lastLaunchAttemptMs = now
                if (!tryLaunch(now)) return
            } else if (!needsLaunch && wifiLostAtMs == 0L && now - lastPollMs >= 2_000) {
                lastPollMs = now
                if (!pollRoku(now)) return
            }
            publish()
            delay(500)
        }
    }

    /** Returns false if the session ended. */
    private fun checkWifi(now: Long): Boolean {
        val wifi = WifiMonitor.state.value
        if (!wifi.connected) {
            if (wifiLostAtMs == 0L) wifiLostAtMs = now
            phase = Phase.RECONNECTING
            message = "Wi-Fi lost, waiting to reconnect…"
            if (now - wifiLostAtMs > WIFI_GRACE_MS) {
                finish("Wi-Fi connection was lost", true)
                return false
            }
            return true
        }
        val ip = LanAddress.chooseFor(device.host, wifi.addresses) ?: return true
        if (wifiLostAtMs != 0L || ip != lanIp) {
            // Back on Wi-Fi, or our address changed: the Roku's old URL is stale, so point it at the new one.
            wifiLostAtMs = 0
            lanIp = ip
            needsLaunch = true
            phase = Phase.RECONNECTING
            message = "Wi-Fi changed, reconnecting the Roku…"
        }
        return true
    }

    private suspend fun tryLaunch(now: Long): Boolean {
        val srv = server ?: return false
        val url = "http://$lanIp:${srv.listeningPort}${srv.playlistPath()}"
        when (val r = withContext(Dispatchers.IO) { ecp.launchHls(device.host, url, device.port) }) {
            LaunchResult.Ok -> {
                playbackMonitor.onLaunch(now)
                launchedAtMs = now
                kicked = false
                needsLaunch = false
                launchFailures = 0
                phase = Phase.LAUNCHING
                message = "Waiting for ${device.displayName} to start playing…"
            }
            LaunchResult.Forbidden -> {
                finish(
                    "The Roku refused control. On the Roku: Settings → System → Advanced system settings → " +
                        "Control by mobile apps → Network access → Default or Permissive.",
                    true,
                )
                return false
            }
            LaunchResult.MediaPlayerNotInstalled -> {
                finish("Roku Media Player is not installed on the Roku.", true)
                return false
            }
            is LaunchResult.Failed -> if (++launchFailures >= 5) {
                finish(r.message, true)
                return false
            } else {
                message = "Retrying Roku launch ($launchFailures/5)…"
            }
        }
        return true
    }

    private suspend fun pollRoku(now: Long): Boolean {
        val (app, state) = withContext(Dispatchers.IO) {
            ecp.activeApp(device.host, device.port) to ecp.playerState(device.host, device.port)
        }
        val sample = PlaybackSample(
            nowMs = now,
            activeAppId = app?.appId,
            activeAppKnown = app != null,
            playerState = state,
            msSinceLastFetch = store.stats(now).msSinceLastFetch,
        )
        when (playbackMonitor.evaluate(sample)) {
            Verdict.STARTING -> {
                phase = Phase.LAUNCHING
                message = "Waiting for ${device.displayName} to start playing…"
                // Media Player is open but has not asked for the playlist: /launch may have ignored the url,
                // so tell the open player to play it using the other ECP form (once per launch).
                if (!kicked && now - launchedAtMs > 6_000 && store.stats(now).playlistFetches == 0L) {
                    kicked = true
                    val srv = server
                    if (srv != null) {
                        val url = "http://$lanIp:${srv.listeningPort}${srv.playlistPath()}"
                        withContext(Dispatchers.IO) { ecp.playViaInput(device.host, url, device.port) }
                    }
                }
            }
            Verdict.HEALTHY -> {
                if (phase != Phase.MIRRORING) healthySinceMs = now
                phase = Phase.MIRRORING
                message = "Mirroring to ${device.displayName}"
                if (restarts > 0 && now - healthySinceMs > 60_000) restarts = 0
            }
            Verdict.STOPPED_BY_USER -> {
                finish("Playback was stopped on the Roku", false)
                return false
            }
            Verdict.STALLED -> {
                if (restarts >= MAX_RESTARTS) {
                    finish("The Roku keeps stalling (it requested ${store.stats(now).playlistFetches} playlists and ${store.stats(now).segmentFetches} segments). ${diagnosis(now)}", true)
                    return false
                }
                restarts++
                needsLaunch = true
                phase = Phase.RECONNECTING
                message = "Roku stopped pulling video, restarting playback ($restarts/$MAX_RESTARTS)…"
            }
        }
        return true
    }

    /** Returns false if the session ended. */
    private fun applyThrottle(): Boolean {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val decision = ThrottlePolicy.decide(
            ThrottlePolicy.Input(thermalStatus, if (level >= 0 && scale > 0) level * 100 / scale else -1, charging, pm.isPowerSaveMode),
        )
        decision.stopReason?.let { finish(it, true); return false }
        throttleNote = decision.note
        val target = (settings.bitrateKbps * 1000 * decision.bitrateFactor).toInt()
        if (target != appliedBps) {
            appliedBps = target
            video?.setBitrate(target)
        }
        return true
    }

    /**
     * A VirtualDisplay only emits frames when the screen changes, and not every encoder honours
     * "repeat previous frame". If nothing has come out for half a second, change the virtual display's
     * density by one dpi (back and forth) to force a re-render, so a static screen still yields frames,
     * keyframes and therefore segments.
     */
    /** Ask for a keyframe when the current segment has overrun, or when none has arrived yet. */
    private fun requestSyncIfNeeded(seg: HlsSegmenter, encoder: VideoEncoder, now: Long) {
        val overdue = seg.needsKeyFrame(nowUs() - originUs) || (keyFrameCount.get() == 0L && now - startedMs > 1_500)
        if (overdue && now - lastSyncRequestMs >= 500) {
            lastSyncRequestMs = now
            encoder.requestKeyFrame()
        }
    }

    private fun keepFramesFlowing(now: Long) {
        if (now - lastFrameAtMs < 500 || now - lastPokeMs < 500) return
        lastPokeMs = now
        pokeToggle = !pokeToggle
        val dpi = context.resources.displayMetrics.densityDpi + if (pokeToggle) 1 else 0
        runCatching { virtualDisplay?.resize(settings.resolution.width, settings.resolution.height, dpi) }
    }

    private fun diagnosis(now: Long): String {
        val s = store.stats(now)
        return when {
            s.refusedRequests > 0 && s.playlistFetches == 0L ->
                "Requests arrived from ${s.lastRefusedIp} but only ${device.host} is allowed, so the IP you picked is not the one the Roku uses."
            s.playlistFetches == 0L ->
                "The Roku never asked the phone for the video: it ignored the play command or cannot reach the phone (router client isolation?)."
            s.segmentFetches == 0L -> "The Roku read the playlist but fetched no video segments."
            else -> "The Roku fetched video but stopped. Try 2-second segments or a lower bitrate."
        }
    }

    private fun publish() {
        val stats = store.stats(nowMs())
        val connected = phase == Phase.MIRRORING
        MirrorState.set(
            MirrorStatus(
                phase = phase,
                message = listOfNotNull(message, throttleNote).joinToString(" · "),
                deviceName = device.displayName,
                connected = connected,
                bitrateKbps = stats.recentBitrateKbps,
                delaySec = if (connected) DelayEstimator.estimateSeconds(settings.segmentSec.toDouble()) else null,
                audio = audio != null,
                diag = if (stats.refusedRequests > 0 && stats.playlistFetches == 0L) {
                    "Blocked ${stats.refusedRequests} request(s) from ${stats.lastRefusedIp} (expected ${device.host})"
                } else {
                    "Roku requests: ${stats.playlistFetches} playlist, ${stats.segmentFetches} video segments"
                },
            ),
        )
    }

    /** Idempotent. Tears everything down on a worker thread so callers (often the main thread) never block. */
    private fun finish(reason: String, isError: Boolean) {
        if (!ended.compareAndSet(false, true)) return
        scope.cancel()
        Thread({
            thermalListener?.let { runCatching { pm.removeThermalStatusListener(it) } }
            runCatching { virtualDisplay?.release() }
            runCatching { video?.stop() }
            runCatching { audio?.stop() }
            runCatching { server?.stop() }
            store.end()
            projectionCallback?.let { runCatching { projection.unregisterCallback(it) } }
            runCatching { projection.stop() }
            runCatching { if (wifiLock.isHeld) wifiLock.release() }
            onEnded(reason, isError)
        }, "mirror-teardown").start()
    }

    private companion object {
        const val WIFI_GRACE_MS = 30_000L
        const val MAX_RESTARTS = 3
    }
}
