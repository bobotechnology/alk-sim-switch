package com.alk.simswitch

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * Caches the WiFi [Network] reported by [ConnectivityManager.NetworkCallback]
 * so HTTP can bind to the device hotspot even when cellular is the default route.
 */
object WifiNetwork {
    @Volatile
    private var wifiNetwork: Network? = null

    fun onAvailable(network: Network) {
        wifiNetwork = network
    }

    fun onLost(network: Network) {
        if (wifiNetwork == network) wifiNetwork = null
    }

    /** Returns the cached WiFi network if still valid, otherwise the active WiFi network. */
    fun find(cm: ConnectivityManager?): Network? {
        if (cm == null) return null
        wifiNetwork?.let { cached ->
            val caps = cm.getNetworkCapabilities(cached)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                return cached
            }
            wifiNetwork = null
        }
        val active = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(active) ?: return null
        return if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) active else null
    }
}
