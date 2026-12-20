package com.rokumirror.app

import android.content.Context

enum class Resolution(val width: Int, val height: Int, val label: String, val suggestedKbps: Int) {
    P720(1280, 720, "720p", 4000),
    P1080(1920, 1080, "1080p", 8000),
}

data class MirrorSettings(
    val resolution: Resolution = Resolution.P720,
    val bitrateKbps: Int = 4000,
    /** HLS segment length in seconds (also the keyframe interval). Shorter = less delay, less margin for the Roku. */
    val segmentSec: Int = 1,
    val captureAudio: Boolean = true,
) {
    companion object {
        const val FPS = 30
        const val MIN_KBPS = 1000
        const val MAX_KBPS = 12000
    }
}

data class SavedDevice(val host: String, val port: Int, val name: String?) {
    val displayName: String get() = name ?: "Roku ($host)"
}

class SettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("rokumirror", Context.MODE_PRIVATE)

    fun load() = MirrorSettings(
        resolution = Resolution.entries.firstOrNull { it.name == prefs.getString("resolution", null) } ?: Resolution.P720,
        bitrateKbps = prefs.getInt("bitrate", 4000).coerceIn(MirrorSettings.MIN_KBPS, MirrorSettings.MAX_KBPS),
        segmentSec = prefs.getInt("segment", 1).coerceIn(1, 2),
        captureAudio = prefs.getBoolean("audio", true),
    )

    fun save(s: MirrorSettings) {
        prefs.edit()
            .putString("resolution", s.resolution.name)
            .putInt("bitrate", s.bitrateKbps)
            .putInt("segment", s.segmentSec)
            .putBoolean("audio", s.captureAudio)
            .apply()
    }

    var lastDevice: SavedDevice?
        get() = prefs.getString("host", null)?.let { SavedDevice(it, prefs.getInt("port", 8060), prefs.getString("name", null)) }
        set(v) {
            prefs.edit().apply {
                if (v == null) remove("host").remove("port").remove("name")
                else putString("host", v.host).putInt("port", v.port).putString("name", v.name)
            }.apply()
        }
}
