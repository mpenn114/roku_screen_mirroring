package com.rokumirror.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class Phase { IDLE, STARTING, LAUNCHING, MIRRORING, RECONNECTING }

data class MirrorStatus(
    val phase: Phase = Phase.IDLE,
    val message: String = "Not mirroring",
    val deviceName: String? = null,
    /** True while the Roku is actively pulling segments. */
    val connected: Boolean = false,
    val bitrateKbps: Int = 0,
    /** Modelled glass-to-glass delay (not measured). */
    val delaySec: Double? = null,
    val audio: Boolean = false,
    val isError: Boolean = false,
    /** What the Roku has actually requested from us: the first thing to read when nothing shows on the TV. */
    val diag: String? = null,
) {
    val running: Boolean get() = phase != Phase.IDLE
}

/** Process-wide status, written by the service and read by the UI and the Quick Settings tile. */
object MirrorState {
    private val _status = MutableStateFlow(MirrorStatus())
    val status: StateFlow<MirrorStatus> = _status

    fun set(status: MirrorStatus) { _status.value = status }
    fun idle(message: String = "Not mirroring", isError: Boolean = false) {
        _status.value = MirrorStatus(message = message, isError = isError)
    }
}
