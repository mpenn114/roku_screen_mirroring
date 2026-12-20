package com.rokumirror.app

/**
 * Decides how hard to back off when the phone is hot or the battery is low. Pure function so it can be
 * unit tested; the thermal constants mirror android.os.PowerManager.THERMAL_STATUS_*.
 */
object ThrottlePolicy {
    const val THERMAL_MODERATE = 2
    const val THERMAL_SEVERE = 3
    const val THERMAL_CRITICAL = 4

    data class Input(
        val thermalStatus: Int,
        val batteryPercent: Int,
        val charging: Boolean,
        val powerSave: Boolean,
    )

    data class Decision(
        /** Multiply the user's chosen bitrate by this. */
        val bitrateFactor: Double,
        /** Non-null: stop mirroring and tell the user why. */
        val stopReason: String?,
        /** Short human note while throttled, null when running at full quality. */
        val note: String?,
    )

    fun decide(i: Input): Decision {
        if (i.thermalStatus >= THERMAL_CRITICAL) {
            return Decision(1.0, "Stopped: the phone is overheating", null)
        }
        if (!i.charging && i.batteryPercent in 0..4) {
            return Decision(1.0, "Stopped: battery is critically low", null)
        }
        var factor = 1.0
        var note: String? = null
        fun apply(f: Double, n: String) {
            if (f < factor) { factor = f; note = n }
        }
        when {
            i.thermalStatus >= THERMAL_SEVERE -> apply(0.5, "Phone is hot: bitrate halved")
            i.thermalStatus >= THERMAL_MODERATE -> apply(0.75, "Phone is warm: bitrate reduced")
        }
        if (!i.charging && i.batteryPercent in 5..14) apply(0.75, "Low battery: bitrate reduced")
        if (i.powerSave) apply(0.75, "Battery saver: bitrate reduced")
        return Decision(factor, null, note)
    }
}
