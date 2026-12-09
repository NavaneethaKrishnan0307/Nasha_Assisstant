package com.lovebot.connect.assistant.voice

import android.content.Context
import com.lovebot.connect.assistant.model.VoiceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class VoiceRegistryRepository(
    private val context: Context,
    private val httpClient: OkHttpClient = defaultClient()
) {
    fun loadBundledSnapshot(): VoiceRegistrySnapshot {
        return try {
            val raw = context.assets.open(BUNDLED_REGISTRY_ASSET)
                .bufferedReader()
                .use { it.readText() }
            VoiceRegistryParser.parseRegistryJson(raw)
        } catch (_: Exception) {
            VoiceRegistrySnapshot(
                generatedAt = "",
                scannedDirectories = emptyList(),
                detectedModels = emptyList(),
                voices = emptyList()
            )
        }
    }

    suspend fun fetchLiveRegistry(
        serverBaseUrl: String,
        rescan: Boolean = false,
        profileId: String = "",
        deviceSecret: String = ""
    ): Result<VoiceRegistrySnapshot> = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(serverBaseUrl)
        if (base.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("TTS server URL is empty."))
        }
        try {
            val url = if (rescan) "$base/voices?rescan=true" else "$base/voices"
            val builder = Request.Builder().url(url).get()
            applyAuthHeaders(builder, profileId, deviceSecret)
            httpClient.newCall(builder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("TTS server returned HTTP ${resp.code}.")
                    )
                }
                Result.success(VoiceRegistryParser.parseRegistryJson(body))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun checkHealth(serverBaseUrl: String): TtsServerHealth = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(serverBaseUrl)
        if (base.isEmpty()) {
            return@withContext TtsServerHealth(
                gatewayReachable = false,
                voiceboxConnected = false,
                errorMessage = "TTS server URL is empty."
            )
        }
        try {
            val req = Request.Builder().url("$base/health").get().build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext TtsServerHealth(
                        gatewayReachable = false,
                        voiceboxConnected = false,
                        errorMessage = "Server responded with HTTP ${resp.code}."
                    )
                }
                VoiceRegistryParser.parseHealthJson(body)
            }
        } catch (e: Exception) {
            TtsServerHealth(
                gatewayReachable = false,
                voiceboxConnected = false,
                errorMessage = e.message ?: "Unable to connect to TTS server."
            )
        }
    }

    suspend fun syncVoicePreferences(
        workerBaseUrl: String,
        settings: VoiceSettings,
        profileId: String,
        deviceSecret: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(workerBaseUrl)
        if (base.isEmpty() || profileId.isBlank() || deviceSecret.isBlank()) {
            return@withContext Result.success(Unit)
        }
        try {
            val payload = JSONObject().apply {
                put("selectedVoiceId", settings.selectedVoiceId)
                put("selectedVoiceName", settings.selectedVoiceName)
                put("selectedVoiceEngine", settings.selectedVoiceEngine)
                put("voiceEffect", settings.voiceEffect)
                put("pitch", settings.pitch.toDouble())
                put("speed", settings.speed.toDouble())
                put("languageName", settings.languageName)
            }
            val builder = Request.Builder()
                .url("$base/voice/preferences")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            applyAuthHeaders(builder, profileId, deviceSecret)
            httpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Cloud sync returned HTTP ${resp.code}.")
                    )
                }
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        const val BUNDLED_REGISTRY_ASSET = "voice_registry.json"

        internal fun applyAuthHeaders(
            builder: Request.Builder,
            profileId: String,
            deviceSecret: String
        ) {
            val pid = profileId.trim()
            val sec = deviceSecret.trim()
            if (pid.isNotEmpty()) {
                builder.header("X-LoveBot-Profile-Id", pid)
            }
            if (sec.isNotEmpty()) {
                builder.header("X-LoveBot-Device-Secret", sec)
            }
        }

        fun normalizeBaseUrl(url: String): String {
            val trimmed = url.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                "http://$trimmed"
            }
        }

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}
