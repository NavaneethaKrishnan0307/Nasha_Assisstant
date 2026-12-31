package com.lovebot.connect.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class Esp32WifiNetwork(
    val ssid: String,
    val rssi: Int,
    val isSecured: Boolean,
    val channel: Int = 0
)

data class Esp32WifiStatus(
    val reachable: Boolean,
    val connected: Boolean = false,
    val mode: String = "unknown",
    val ssid: String = "",
    val ip: String = "",
    val rssi: Int = 0,
    val lastError: String = ""
)

/**
 * Direct HTTP Wi-Fi provisioning client for ESP32-S3 (`firmware/nasha_idf/main/http_server.cpp`):
 *   - GET  http://<host>/wifi/scan
 *   - GET  http://<host>/wifi/status
 *   - POST http://<host>/wifi/provision  { "ssid": "...", "password": "..." }
 *   - POST http://<host>/wifi/reset
 *
 * Works against SoftAP (`192.168.4.1`) or the bot's LAN IP reported by telemetry.
 */
object WifiProvisioningClient {
    const val DEFAULT_SOFTAP_HOST = "192.168.4.1"
    const val SOFTAP_SSID = "Nasha_Setup_AP"
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    private fun clientForNetwork(network: Network?): OkHttpClient =
        if (network == null) client else client.newBuilder().socketFactory(network.socketFactory).build()

    @Suppress("DEPRECATION")
    private fun findActiveWifiNetwork(context: Context): Network? {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        return cm.allNetworks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }

    private fun normalizeHost(host: String): String =
        host.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')

    suspend fun getStatus(host: String, context: Context? = null): Esp32WifiStatus = withContext(Dispatchers.IO) {
        val h = normalizeHost(host)
        if (h.isEmpty()) return@withContext Esp32WifiStatus(false, lastError = "Empty host")
        val http = clientForNetwork(context?.let(::findActiveWifiNetwork))
        getStatusWithClient(http, h)
    }

    private fun getStatusWithClient(http: OkHttpClient, h: String): Esp32WifiStatus {
        return try {
            val req = Request.Builder().url("http://$h/wifi/status").get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return Esp32WifiStatus(false, lastError = "HTTP ${resp.code}")
                }
                val j = JSONObject(resp.body?.string().orEmpty())
                Esp32WifiStatus(
                    reachable = true,
                    connected = j.optBoolean("connected", false),
                    mode = j.optString("mode", "sta"),
                    ssid = j.optString("ssid", ""),
                    ip = j.optString("ip", ""),
                    rssi = j.optInt("rssi", 0),
                    lastError = j.optString("error", "")
                )
            }
        } catch (e: Exception) {
            Esp32WifiStatus(false, lastError = e.message ?: "Unreachable")
        }
    }

    suspend fun scanNetworks(host: String, context: Context? = null): Result<List<Esp32WifiNetwork>> =
        withContext(Dispatchers.IO) {
            val h = normalizeHost(host)
            if (h.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Empty host"))
            val http = clientForNetwork(context?.let(::findActiveWifiNetwork))
            try {
                val req = Request.Builder().url("http://$h/wifi/scan").get().build()
                http.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(IllegalStateException("Scan failed (HTTP ${resp.code})"))
                    }
                    val arr: JSONArray = if (body.trimStart().startsWith("[")) {
                        JSONArray(body)
                    } else {
                        JSONObject(body).optJSONArray("networks") ?: JSONArray()
                    }
                    val list = buildList {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val ssid = o.optString("ssid", "").trim()
                            if (ssid.isEmpty()) continue
                            add(
                                Esp32WifiNetwork(
                                    ssid = ssid,
                                    rssi = o.optInt("rssi", -80),
                                    isSecured = o.optBoolean("secured", true),
                                    channel = o.optInt("channel", 0)
                                )
                            )
                        }
                    }.distinctBy { it.ssid }.sortedByDescending { it.rssi }
                    Result.success(list)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun provision(
        host: String,
        ssid: String,
        password: String,
        context: Context? = null
    ): Result<Esp32WifiStatus> = withContext(Dispatchers.IO) {
        val h = normalizeHost(host)
        if (h.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Empty host"))
        if (ssid.isBlank()) return@withContext Result.failure(IllegalArgumentException("SSID required"))
        val http = clientForNetwork(context?.let(::findActiveWifiNetwork))
        provisionWithClient(http, h, ssid, password)
    }

    private fun provisionWithClient(
        http: OkHttpClient,
        h: String,
        ssid: String,
        password: String
    ): Result<Esp32WifiStatus> {
        return try {
            val payload = JSONObject()
                .put("ssid", ssid.trim())
                .put("password", password)
                .toString()
            val req = Request.Builder()
                .url("http://$h/wifi/provision")
                .post(payload.toRequestBody(JSON_TYPE))
                .build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = runCatching { JSONObject(text).optString("message", "HTTP ${resp.code}") }
                        .getOrDefault("HTTP ${resp.code}")
                    return Result.failure(IllegalStateException(msg))
                }
                val j = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
                Result.success(
                    Esp32WifiStatus(
                        reachable = true,
                        connected = j.optBoolean("connected", false),
                        mode = j.optString("mode", "sta"),
                        ssid = j.optString("ssid", ssid.trim()),
                        ip = j.optString("ip", ""),
                        rssi = j.optInt("rssi", 0),
                        lastError = j.optString("error", "")
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Connects the app directly to `Nasha_Setup_AP` (Android 10+ WifiNetworkSpecifier),
     * waits for DHCP + route table to settle, posts Wi-Fi credentials directly via
     * `network.openConnection(url)` (with `bindProcessToNetwork`), retries up to 3x,
     * and only then releases the temporary SoftAP network.
     */
    suspend fun provisionViaSoftAp(
        context: Context,
        ssid: String,
        password: String,
        timeoutMs: Long = 25_000L
    ): Result<Esp32WifiStatus> = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return@withContext provision(DEFAULT_SOFTAP_HOST, ssid, password, context)
        }
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@withContext Result.failure(IllegalStateException("ConnectivityManager unavailable"))
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm != null && !wm.isWifiEnabled) {
            return@withContext Result.failure(
                IllegalStateException("Phone Wi-Fi is OFF (turning on Hotspot turns Wi-Fi off). Turn ON Wi-Fi on this phone to connect to '$SOFTAP_SSID', or configure ESP32 from another phone.")
            )
        }

        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(SOFTAP_SSID)
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        var callback: ConnectivityManager.NetworkCallback? = null
        val previousBound = cm.boundNetworkForProcess
        try {
            val hasIpv4Deferred = CompletableDeferred<Unit>()
            val network = withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<Network?> { cont ->
                    val cb = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(net: Network) {
                            Log.i("WifiProvClient", "SoftAP onAvailable: $net")
                            if (cont.isActive) cont.resume(net)
                        }

                        override fun onLinkPropertiesChanged(net: Network, linkProperties: LinkProperties) {
                            val hasV4 = linkProperties.linkAddresses.any { it.address.hostAddress?.contains('.') == true }
                            if (hasV4) {
                                Log.i("WifiProvClient", "SoftAP IPv4 ready: ${linkProperties.linkAddresses}")
                                hasIpv4Deferred.complete(Unit)
                            }
                        }

                        override fun onUnavailable() {
                            Log.w("WifiProvClient", "SoftAP onUnavailable")
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                    callback = cb
                    try {
                        cm.requestNetwork(request, cb, timeoutMs.toInt())
                    } catch (e: Exception) {
                        Log.w("WifiProvClient", "requestNetwork threw: ${e.message}")
                        if (cont.isActive) cont.resume(null)
                    }
                }
            } ?: return@withContext Result.failure(
                IllegalStateException("Could not join '$SOFTAP_SSID'. Make sure phone Wi-Fi is ON, keep ESP32 nearby, and tap Connect in the system prompt.")
            )

            // Wait for DHCP IPv4 address (up to 4 s) instead of a blind delay
            withTimeoutOrNull(4_000L) { hasIpv4Deferred.await() }
            cm.bindProcessToNetwork(network)
            val payloadBytes = JSONObject()
                .put("ssid", ssid.trim())
                .put("password", password)
                .toString()
                .toByteArray(Charsets.UTF_8)

            var lastErr: Exception? = null
            for (attempt in 1..3) {
                delay(if (attempt == 1) 250L else 900L)
                var conn: HttpURLConnection? = null
                try {
                    val url = URL("http://$DEFAULT_SOFTAP_HOST/wifi/provision")
                    conn = (network.openConnection(url) as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 5000
                        readTimeout = 8000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        setRequestProperty("Connection", "close")
                        setFixedLengthStreamingMode(payloadBytes.size)
                    }
                    conn.outputStream.use { os ->
                        os.write(payloadBytes)
                        os.flush()
                    }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    Log.i("WifiProvClient", "SoftAP POST attempt $attempt -> HTTP $code ($text)")
                    if (code in 200..299) {
                        val j = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
                        // Small pause so ESP32 finishes flushing response before socket teardown
                        delay(300L)
                        return@withContext Result.success(
                            Esp32WifiStatus(
                                reachable = true,
                                connected = j.optBoolean("connected", false),
                                mode = j.optString("mode", "sta"),
                                ssid = j.optString("ssid", ssid.trim()),
                                ip = j.optString("ip", ""),
                                rssi = j.optInt("rssi", 0),
                                lastError = j.optString("error", "")
                            )
                        )
                    }
                    val msg = runCatching { JSONObject(text).optString("message", "HTTP $code") }
                        .getOrDefault("HTTP $code")
                    lastErr = IllegalStateException(msg)
                } catch (e: Exception) {
                    Log.w("WifiProvClient", "SoftAP POST attempt $attempt failed: ${e.javaClass.simpleName}: ${e.message}")
                    lastErr = e
                } finally {
                    conn?.disconnect()
                }
            }
            Result.failure(
                IllegalStateException("Joined '$SOFTAP_SSID', but sending Wi-Fi failed: ${lastErr?.message ?: "unknown error"}")
            )
        } finally {
            runCatching { cm.bindProcessToNetwork(previousBound) }
            callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        }
    }

    suspend fun resetWifi(host: String): Result<Unit> = withContext(Dispatchers.IO) {
        val h = normalizeHost(host)
        if (h.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Empty host"))
        try {
            val req = Request.Builder()
                .url("http://$h/wifi/reset")
                .post("{}".toRequestBody(JSON_TYPE))
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) Result.success(Unit)
                else Result.failure(IllegalStateException("HTTP ${resp.code}"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
