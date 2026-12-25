package com.rokumirror.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.rokumirror.app.MirrorSettings
import com.rokumirror.app.MirrorStatus
import com.rokumirror.app.Phase
import com.rokumirror.app.Resolution
import com.rokumirror.app.SavedDevice
import com.rokumirror.app.UiState
import java.util.Locale

@Composable
fun RokuMirrorTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(), content = content)
}

@Composable
fun MainScreen(
    ui: UiState,
    onStartStop: () -> Unit,
    onScan: () -> Unit,
    onSelect: (SavedDevice) -> Unit,
    onManualText: (String) -> Unit,
    onUseManual: () -> Unit,
    onSettings: ((MirrorSettings) -> MirrorSettings) -> Unit,
) {
    Surface(Modifier.fillMaxSize()) {
        Column(
            // targetSdk 35 forces edge-to-edge: keep content clear of status bar, nav bar and cutouts.
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("RokuMirror", style = MaterialTheme.typography.headlineMedium)
            StatusCard(ui.status, ui.settings, ui.wifiConnected)
            ui.hint?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }

            val running = ui.status.running
            Button(
                onClick = onStartStop,
                modifier = Modifier.fillMaxWidth().height(80.dp),
                colors = if (running) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors(),
            ) {
                Text(if (running) "Stop mirroring" else "Start mirroring", style = MaterialTheme.typography.titleLarge)
            }

            DevicePicker(ui, enabled = !running, onScan, onSelect, onManualText, onUseManual)
            QualitySettings(ui.settings, enabled = !running, onSettings)
        }
    }
}

@Composable
private fun StatusCard(status: MirrorStatus, settings: MirrorSettings, wifiConnected: Boolean) {
    val container = when {
        status.isError -> MaterialTheme.colorScheme.errorContainer
        status.connected -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = container)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val headline = when (status.phase) {
                Phase.IDLE -> if (status.isError) "Stopped" else "Idle"
                Phase.STARTING, Phase.LAUNCHING -> "Connecting…"
                Phase.MIRRORING -> "Connected"
                Phase.RECONNECTING -> "Reconnecting…"
            }
            Text(headline, style = MaterialTheme.typography.titleMedium)
            Text(status.message, style = MaterialTheme.typography.bodyMedium)
            if (!wifiConnected && !status.running) Text("Not on Wi-Fi", style = MaterialTheme.typography.bodyMedium)
            if (status.running) {
                Spacer(Modifier.height(4.dp))
                val kbps = if (status.bitrateKbps > 0) String.format(Locale.US, "%.1f Mbps", status.bitrateKbps / 1000.0) else "…"
                Text("Bitrate: $kbps (target ${String.format(Locale.US, "%.1f", settings.bitrateKbps / 1000.0)})")
                Text(
                    status.delaySec?.let { String.format(Locale.US, "Estimated delay: ~%.0f s (modelled, not measured)", it) }
                        ?: "Estimated delay: n/a until connected",
                )
                Text(if (status.audio) "Audio: on" else "Audio: off (video only)")
                status.diag?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@Composable
private fun DevicePicker(
    ui: UiState,
    enabled: Boolean,
    onScan: () -> Unit,
    onSelect: (SavedDevice) -> Unit,
    onManualText: (String) -> Unit,
    onUseManual: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Roku", style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = onScan, enabled = enabled && !ui.scanning) { Text(if (ui.scanning) "Scanning…" else "Rescan") }
        }
        if (ui.devices.isEmpty()) {
            Text(if (ui.scanning) "Looking for Rokus on your Wi-Fi…" else "No Roku found yet.", style = MaterialTheme.typography.bodyMedium)
        }
        ui.devices.forEach { d ->
            Row(
                Modifier.fillMaxWidth().clickable(enabled = enabled) { onSelect(d) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = ui.selected?.host == d.host, onClick = { onSelect(d) }, enabled = enabled)
                Column {
                    Text(d.displayName)
                    Text(d.host, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = ui.manualText,
                onValueChange = onManualText,
                label = { Text("Roku IP address") },
                placeholder = { Text("192.168.1.50") },
                singleLine = true,
                enabled = enabled,
                isError = ui.manualError != null,
                supportingText = ui.manualError?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f),
            )
            Button(onClick = onUseManual, enabled = enabled && ui.manualText.isNotBlank(), modifier = Modifier.padding(top = 8.dp)) { Text("Use") }
        }
    }
}

@Composable
private fun QualitySettings(settings: MirrorSettings, enabled: Boolean, onSettings: ((MirrorSettings) -> MirrorSettings) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Quality", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Resolution")
            Resolution.entries.forEach { r ->
                FilterChip(
                    selected = settings.resolution == r,
                    enabled = enabled,
                    onClick = { onSettings { it.copy(resolution = r, bitrateKbps = r.suggestedKbps) } },
                    label = { Text("${r.label} 30fps") },
                )
            }
        }
        Text(String.format(Locale.US, "Bitrate: %.1f Mbps", settings.bitrateKbps / 1000.0))
        Slider(
            value = settings.bitrateKbps.toFloat(),
            onValueChange = { v -> onSettings { it.copy(bitrateKbps = (Math.round(v / 500f) * 500).coerceIn(MirrorSettings.MIN_KBPS, MirrorSettings.MAX_KBPS)) } },
            valueRange = MirrorSettings.MIN_KBPS.toFloat()..MirrorSettings.MAX_KBPS.toFloat(),
            enabled = enabled,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Segments")
            listOf(1, 2).forEach { s ->
                FilterChip(
                    selected = settings.segmentSec == s,
                    enabled = enabled,
                    onClick = { onSettings { it.copy(segmentSec = s) } },
                    label = { Text(if (s == 1) "1 s (lowest delay)" else "2 s (safer)") },
                )
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Text("Mirror phone audio")
                Text("Silence the phone itself to avoid hearing it twice.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = settings.captureAudio, enabled = enabled, onCheckedChange = { c -> onSettings { it.copy(captureAudio = c) } })
        }
        Text("Settings apply the next time you start mirroring.", style = MaterialTheme.typography.bodySmall)
    }
}
