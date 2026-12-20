package com.rokumirror.app

import android.app.Application
import android.net.wifi.WifiManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rokumirror.discovery.RokuDevice
import com.rokumirror.discovery.SsdpDiscoverer
import com.rokumirror.ecp.EcpClient
import com.rokumirror.ecp.ManualAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class UiState(
    val devices: List<SavedDevice> = emptyList(),
    val scanning: Boolean = false,
    val selected: SavedDevice? = null,
    val manualText: String = "",
    val manualError: String? = null,
    val settings: MirrorSettings = MirrorSettings(),
    val status: MirrorStatus = MirrorStatus(),
    val wifiConnected: Boolean = true,
    val hint: String? = null,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SettingsStore(app)
    private val ecp = EcpClient()
    private var scanJob: Job? = null

    private val _ui = MutableStateFlow(
        UiState(
            settings = store.load(),
            selected = store.lastDevice,
            devices = listOfNotNull(store.lastDevice),
        ),
    )
    val ui: StateFlow<UiState> = _ui

    init {
        viewModelScope.launch { MirrorState.status.collect { s -> _ui.update { it.copy(status = s) } } }
        viewModelScope.launch {
            WifiMonitor.state.collect { w ->
                val wasDown = !_ui.value.wifiConnected
                _ui.update { it.copy(wifiConnected = w.connected) }
                if (w.connected && wasDown) scan()
            }
        }
        scan()
    }

    fun scan() {
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            _ui.update { it.copy(scanning = true, hint = null) }
            val wifi = getApplication<Application>().getSystemService(WifiManager::class.java)
            // Some phones drop inbound multicast/broadcast frames unless a MulticastLock is held.
            val lock = wifi.createMulticastLock("rokumirror-ssdp").apply { setReferenceCounted(false); acquire() }
            try {
                val found = withContext(Dispatchers.IO) { SsdpDiscoverer().discover(3500) }
                val named = withContext(Dispatchers.IO) { found.map { it.toSaved() } }
                _ui.update { s -> s.copy(devices = merge(s.devices, named, s.selected), hint = if (named.isEmpty()) NO_DEVICES_HINT else null) }
            } catch (e: Exception) {
                _ui.update { it.copy(hint = "Scan failed: ${e.message}") }
            } finally {
                runCatching { lock.release() }
                _ui.update { it.copy(scanning = false) }
            }
        }
    }

    private fun RokuDevice.toSaved() = SavedDevice(host, port, ecp.deviceInfo(host, port)?.name)

    /** Newly found devices first, keeping the selected / last-used one visible even if it didn't answer. */
    private fun merge(old: List<SavedDevice>, found: List<SavedDevice>, selected: SavedDevice?): List<SavedDevice> {
        val result = LinkedHashMap<String, SavedDevice>()
        found.forEach { result[it.host] = it }
        selected?.let { result.putIfAbsent(it.host, it) }
        old.forEach { result.putIfAbsent(it.host, it) }
        return result.values.toList()
    }

    fun select(device: SavedDevice) {
        _ui.update { it.copy(selected = device) }
        store.lastDevice = device
    }

    fun setManualText(text: String) = _ui.update { it.copy(manualText = text, manualError = null) }

    fun useManual() {
        when (val parsed = ManualAddress.parse(_ui.value.manualText)) {
            is ManualAddress.Invalid -> _ui.update { it.copy(manualError = parsed.reason) }
            is ManualAddress.Valid -> viewModelScope.launch {
                val name = withContext(Dispatchers.IO) { ecp.deviceInfo(parsed.host, parsed.port)?.name }
                val device = SavedDevice(parsed.host, parsed.port, name)
                _ui.update { s -> s.copy(devices = merge(s.devices, listOf(device), device), manualText = "", manualError = null) }
                select(device)
                if (name == null) _ui.update { it.copy(hint = "Added ${device.host}, but it didn't answer yet. Check the IP and that the Roku is on.") }
            }
        }
    }

    fun updateSettings(transform: (MirrorSettings) -> MirrorSettings) {
        val next = transform(_ui.value.settings)
        store.save(next)
        _ui.update { it.copy(settings = next) }
    }

    /** True when a start can proceed. Otherwise shows why. */
    fun canStart(): Boolean {
        val s = _ui.value
        return when {
            s.selected == null -> { _ui.update { it.copy(hint = "Pick a Roku (or enter its IP) first.") }; false }
            !s.wifiConnected -> { _ui.update { it.copy(hint = "Connect to the same Wi-Fi as the Roku first.") }; false }
            else -> { store.lastDevice = s.selected; true }
        }
    }

    fun clearHint() = _ui.update { it.copy(hint = null) }
    fun showHint(text: String) = _ui.update { it.copy(hint = text) }

    private companion object {
        const val NO_DEVICES_HINT = "No Roku answered. Make sure the phone and Roku are on the same Wi-Fi (not a guest network), or enter the Roku's IP below."
    }
}
