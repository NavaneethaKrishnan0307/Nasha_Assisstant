package com.lovebot.connect.assistant.display

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Sends standard display-protocol JSON to the physical LoveBot ESP32-S3 over
 * local Wi-Fi HTTP: POST http://<host>/display (firmware WebServer route).
 *
 * Fire-and-forget by design: short timeouts, all failures swallowed to
 * `false` so robot-unreachable never delays or breaks the conversation.
 * The payload contains only display fields (names/prices/times/speech) —
 * never cookies, credentials or session tokens (those stay on phone/PC).
 *
 * Remote (internet) path: the same JSON can be forwarded by the Cloudflare
 * audio-relay Durable Object as a `{"type":"display", ...}` text frame from
 * the transmitter socket to the ESP32 receiver (see audioRelayDO.js).
 */
class Esp32DisplayClient(
    private val hostProvider: () -> String = { DEFAULT_HOST },
    private val enabledProvider: () -> Boolean = { true },
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    suspend fun send(displayJson: JSONObject): Boolean = withContext(Dispatchers.IO) {
        if (!enabledProvider()) return@withContext false
        runCatching {
            val host = hostProvider().trim()
                .removePrefix("https://")
                .removePrefix("http://")
                .trimEnd('/')
            if (host.isEmpty()) return@runCatching false
            val request = Request.Builder()
                .url("http://$host/display")
                .post(displayJson.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(request).execute().use { response -> response.isSuccessful }
        }.getOrDefault(false)
    }

    companion object {
        const val DEFAULT_HOST = "192.168.4.1"
        const val PREF_ENABLED = "esp32_display_enabled"
        const val PREF_HOST = "esp32_display_host"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .build()
    }
}
