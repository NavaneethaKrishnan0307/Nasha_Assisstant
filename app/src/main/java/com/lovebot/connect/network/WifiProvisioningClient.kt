package com.lovebot.connect.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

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
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    private fun normalizeHost(host: String): String =
        host.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')

    suspend fun getStatus(host: String): Esp32WifiStatus = withContext(Dispatchers.IO) {
        val h = normalizeHost(host)
        if (h.isEmpty()) return@withContext Esp32WifiStatus(false, lastError = "Empty host")
        try {
            val req = Request.Builder().url("http://$h/wifi/status").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Esp32WifiStatus(false, lastError = "HTTP ${resp.code}")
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

    suspend fun scanNetworks(host: String): Result<List<Esp32WifiNetwork>> = withContext(Dispatchers.IO) {
        val h = normalizeHost(host)
        if (h.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Empty host"))
        try {
            val req = Request.Builder().url("http://$h/wifi/scan").get().build()
            client.newCall(req).execute().use { resp ->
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

    suspend fun provision(host: String, ssid: String, password: String): Result<Esp32WifiStatus> =
        withContext(Dispatchers.IO) {
            val h = normalizeHost(host)
            if (h.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Empty host"))
            if (ssid.isBlank()) return@withContext Result.failure(IllegalArgumentException("SSID required"))
            try {
                val payload = JSONObject()
                    .put("ssid", ssid.trim())
                    .put("password", password)
                    .toString()
                val req = Request.Builder()
                    .url("http://$h/wifi/provision")
                    .post(payload.toRequestBody(JSON_TYPE))
                    .build()
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val msg = runCatching { JSONObject(text).optString("message", "HTTP ${resp.code}") }
                            .getOrDefault("HTTP ${resp.code}")
                        return@withContext Result.failure(IllegalStateException(msg))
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
