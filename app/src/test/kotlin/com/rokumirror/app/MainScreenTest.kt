package com.rokumirror.app

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import com.rokumirror.app.ui.MainScreen
import com.rokumirror.app.ui.RokuMirrorTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Renders the real Compose screen on the JVM (Robolectric) in its main states and saves screenshots. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class MainScreenTest {
    @get:Rule val rule = createComposeRule()

    private val living = SavedDevice("192.168.1.42", 8060, "Living Room TV")
    private val bedroom = SavedDevice("192.168.1.43", 8060, null)

    private var started = 0
    private var selected: SavedDevice? = null

    private fun show(ui: UiState) = rule.setContent {
        RokuMirrorTheme {
            MainScreen(
                ui = ui, onStartStop = { started++ }, onScan = {}, onSelect = { selected = it },
                onManualText = {}, onUseManual = {}, onSettings = {},
            )
        }
    }

    private fun shot(name: String) {
        val dir = File("build/ui-screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use {
            rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun idleScreenShowsPickerSettingsAndStartButton() {
        show(UiState(devices = listOf(living, bedroom), selected = living))
        rule.onNodeWithText("Start mirroring").assertIsDisplayed()
        rule.onNodeWithText("Idle").assertIsDisplayed()
        rule.onNodeWithText("Living Room TV").assertIsDisplayed()
        rule.onNodeWithText("Roku (192.168.1.43)").assertIsDisplayed()
        rule.onNodeWithText("Bitrate: 4.0 Mbps").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("720p 30fps").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("1080p 30fps").performScrollTo().assertIsDisplayed()
        shot("1-idle")
        rule.onNodeWithText("Start mirroring").performClick()
        assert(started == 1)
        rule.onNodeWithText("Roku (192.168.1.43)").performClick()
        assert(selected == bedroom)
    }

    @Test
    fun runningScreenShowsLiveStatusAndStopButton() {
        val status = MirrorStatus(
            phase = Phase.MIRRORING, message = "Mirroring to Living Room TV", deviceName = "Living Room TV",
            connected = true, bitrateKbps = 3870, delaySec = 3.8, audio = true,
        )
        show(UiState(devices = listOf(living), selected = living, status = status))
        rule.onNodeWithText("Stop mirroring").assertIsDisplayed()
        rule.onNodeWithText("Connected").assertIsDisplayed()
        rule.onNodeWithText("Bitrate: 3.9 Mbps (target 4.0)").assertIsDisplayed()
        rule.onNodeWithText("Estimated delay: ~4 s (modelled, not measured)").assertIsDisplayed()
        rule.onNodeWithText("Audio: on").assertIsDisplayed()
        shot("2-mirroring")
    }

    @Test
    fun errorStateAndHintAreVisible() {
        val status = MirrorStatus(message = "Stopped: the phone is overheating", isError = true)
        show(UiState(status = status, hint = "Pick a Roku (or enter its IP) first."))
        rule.onNodeWithText("Stopped").assertIsDisplayed()
        rule.onNodeWithText("Stopped: the phone is overheating").assertIsDisplayed()
        rule.onNodeWithText("Pick a Roku (or enter its IP) first.").assertIsDisplayed()
        shot("3-error")
    }
}
