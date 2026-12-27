package com.lovebot.connect.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * Manages exponential backoff reconnection AND instant reconnection when Android
 * switches between Wi-Fi and mobile data.
 */
class NashaReconnectManager(
    context: Context,
    private val scope: CoroutineScope,
    private val onShouldReconnect: () -> Unit
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private var reconnectJob: Job? = null
    private var attemptCount = 0
    private var networkCallbackRegistered = false
    private var lastNetwork: Network? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val switched = lastNetwork != null && lastNetwork != network
            lastNetwork = network
            if (switched) {
                resetBackoff()
                onShouldReconnect()
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                resetBackoff()
            }
        }
    }

    fun startMonitoring() {
        if (networkCallbackRegistered) return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            connectivityManager.registerNetworkCallback(req, networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    fun stopMonitoring() {
        cancelScheduled()
        if (networkCallbackRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback)
            } catch (_: Exception) {
            }
            networkCallbackRegistered = false
        }
    }

    fun scheduleReconnect() {
        cancelScheduled()
        val delayMs = min(BASE_DELAY_MS * (1L shl min(attemptCount, 4)), MAX_DELAY_MS)
        attemptCount++
        reconnectJob = scope.launch {
            delay(delayMs)
            onShouldReconnect()
        }
    }

    fun resetBackoff() {
        attemptCount = 0
        cancelScheduled()
    }

    fun cancelScheduled() {
        reconnectJob?.cancel()
        reconnectJob = null
    }

    companion object {
        private const val BASE_DELAY_MS = 2_000L
        private const val MAX_DELAY_MS = 30_000L
    }
}
