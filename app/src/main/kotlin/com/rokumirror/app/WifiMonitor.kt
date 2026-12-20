package com.rokumirror.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.rokumirror.discovery.LocalAddress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.Inet4Address

data class WifiState(val network: Network? = null, val addresses: List<LocalAddress> = emptyList()) {
    val connected: Boolean get() = network != null
}

/**
 * Tracks the Wi-Fi network and its IPv4 addresses, and binds this process to it.
 *
 * Binding matters: on a Wi-Fi network that has no internet (a common home setup for LAN-only gear)
 * Android may route ordinary sockets over mobile data, which would make the Roku unreachable.
 */
object WifiMonitor {
    private val _state = MutableStateFlow(WifiState())
    val state: StateFlow<WifiState> = _state

    private var started = false

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cm.bindProcessToNetwork(network)
                _state.value = WifiState(network, addressesOf(cm.getLinkProperties(network)))
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                _state.value = WifiState(network, addressesOf(linkProperties))
            }

            override fun onLost(network: Network) {
                if (_state.value.network == network) {
                    cm.bindProcessToNetwork(null)
                    _state.value = WifiState()
                }
            }
        })
    }

    private fun addressesOf(lp: LinkProperties?): List<LocalAddress> =
        lp?.linkAddresses.orEmpty()
            .filter { it.address is Inet4Address }
            .mapNotNull { la -> la.address.hostAddress?.let { LocalAddress(it, la.prefixLength) } }
}
