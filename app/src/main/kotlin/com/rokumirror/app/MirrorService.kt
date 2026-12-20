package com.rokumirror.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service (type mediaProjection) that owns the [MirrorSession].
 *
 * Android 14+ rules honoured here: the manifest declares foregroundServiceType="mediaProjection" plus
 * FOREGROUND_SERVICE_MEDIA_PROJECTION; startForeground() is called with that type BEFORE
 * getMediaProjection(); and the service is only started from the activity's result callback while the
 * app is in the foreground. The consent token is single use, so every start needs a fresh consent.
 */
class MirrorService : Service() {
    private var session: MirrorSession? = null
    private var destroyed = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var nm: NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_MIRRORING, getString(R.string.channel_mirroring), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERTS, getString(R.string.channel_alerts), NotificationManager.IMPORTANCE_DEFAULT))
        scope.launch {
            MirrorState.status.collect { s ->
                if (s.running && session != null) nm.notify(NOTIFICATION_ID, buildNotification(s))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val s = session
                if (s != null) s.stop() else stopSelf()
            }
            ACTION_START -> startMirroring(intent)
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startMirroring(intent: Intent) {
        // Must be called within seconds of startForegroundService(), and before getMediaProjection().
        val initial = MirrorStatus(Phase.STARTING, "Starting…", SettingsStore(this).lastDevice?.displayName)
        try {
            startForeground(NOTIFICATION_ID, buildNotification(initial), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (e: Exception) {
            failToStart("Android refused to start the mirroring service: ${e.message}")
            return
        }
        if (session != null) return

        val store = SettingsStore(this)
        val device = store.lastDevice ?: return failToStart("No Roku selected")
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
            ?: return failToStart("Screen capture permission was not granted")

        val projection: MediaProjection = try {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            return failToStart("Screen capture permission is no longer valid, please try again")
        } ?: return failToStart("Could not start screen capture")

        MirrorState.set(initial)
        session = MirrorSession(applicationContext, projection, device, store.load()) { reason, isError ->
            mainHandler.post { onSessionEnded(reason, isError) }
        }.also { it.start() }
    }

    private fun failToStart(reason: String) {
        MirrorState.idle(reason, isError = true)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun onSessionEnded(reason: String, isError: Boolean) {
        session = null
        MirrorState.idle(reason, isError)
        if (destroyed) return // service already gone (e.g. system stopped it); nothing left to tear down
        if (isError) {
            nm.notify(ALERT_ID, Notification.Builder(this, CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_cast)
                .setContentTitle("Mirroring stopped")
                .setContentText(reason)
                .setStyle(Notification.BigTextStyle().bigText(reason))
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .build())
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun openAppIntent() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun buildNotification(s: MirrorStatus): Notification {
        val stop = PendingIntent.getService(this, 1, stopIntent(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = Notification.Builder(this, CHANNEL_MIRRORING)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("Mirroring to ${s.deviceName ?: "Roku"}")
            .setContentText(s.message)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_cast), "Stop", stop).build())
        // API 31+: show the notification immediately instead of after the 10 s foreground-service delay.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    override fun onDestroy() {
        destroyed = true
        scope.cancel()
        session?.stop()
        session = null
        if (MirrorState.status.value.running) MirrorState.idle()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.rokumirror.action.START"
        const val ACTION_STOP = "com.rokumirror.action.STOP"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"
        private const val CHANNEL_MIRRORING = "mirroring"
        private const val CHANNEL_ALERTS = "alerts"
        private const val NOTIFICATION_ID = 1
        private const val ALERT_ID = 2

        fun startIntent(context: Context, resultCode: Int, data: Intent) =
            Intent(context, MirrorService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode).putExtra(EXTRA_RESULT_DATA, data)

        fun stopIntent(context: Context) = Intent(context, MirrorService::class.java).setAction(ACTION_STOP)
    }
}
