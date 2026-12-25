package com.example.musicapp.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.musicapp.data.settings.SettingsManager

/**
 * Single source of truth for whether the app should touch the network.
 * Returns false both when the user enabled manual Offline Mode AND when the device
 * currently has no active internet transport (airplane mode, Wi-Fi/data off).
 */
object NetworkStatus {
    @Volatile
    internal var overrideForTest: Boolean? = null

    fun isOnline(context: Context): Boolean {
        if (SettingsManager.getInstance(context).offlineMode.value) return false
        overrideForTest?.let { return it }
        return hasActiveInternet(context)
    }

    fun hasActiveInternet(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)
}
