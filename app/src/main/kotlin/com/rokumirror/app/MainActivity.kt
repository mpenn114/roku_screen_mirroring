package com.rokumirror.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import com.rokumirror.app.ui.MainScreen
import com.rokumirror.app.ui.RokuMirrorTheme

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            ContextCompat.startForegroundService(this, MirrorService.startIntent(this, result.resultCode, data))
        } else {
            vm.showHint("Screen capture permission was denied.")
        }
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Denied audio or notification permission is not fatal: mirror without sound / without a visible notification.
        launchCaptureConsent()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            RokuMirrorTheme {
                val ui by vm.ui.collectAsState()
                MainScreen(
                    ui = ui,
                    onStartStop = ::onStartStop,
                    onScan = vm::scan,
                    onSelect = vm::select,
                    onManualText = vm::setManualText,
                    onUseManual = vm::useManual,
                    onSettings = vm::updateSettings,
                )
            }
        }
        handleAutoStart(intent, savedInstanceState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAutoStart(intent, null)
    }

    /** The Quick Settings tile opens us with EXTRA_AUTO_START; consent still needs the dialog. */
    private fun handleAutoStart(intent: Intent?, savedInstanceState: Bundle?) {
        if (savedInstanceState != null) return // rotation / recreation: don't start twice
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true) {
            intent.removeExtra(EXTRA_AUTO_START)
            if (!MirrorState.status.value.running) beginStart()
        }
    }

    private fun onStartStop() {
        if (MirrorState.status.value.running) {
            startService(MirrorService.stopIntent(this))
        } else {
            beginStart()
        }
    }

    private fun beginStart() {
        if (!vm.canStart()) return
        vm.clearHint()
        val wanted = buildList {
            if (vm.ui.value.settings.captureAudio) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isEmpty()) launchCaptureConsent() else permissionLauncher.launch(wanted.toTypedArray())
    }

    private fun launchCaptureConsent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            // Android 14+: offer "entire screen" only, not the single-app picker (that would mirror one app).
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        projectionLauncher.launch(intent)
    }

    companion object {
        const val EXTRA_AUTO_START = "autoStart"
    }
}
