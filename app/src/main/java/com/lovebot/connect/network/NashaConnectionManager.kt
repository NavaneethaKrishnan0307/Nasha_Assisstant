package com.lovebot.connect.network

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class NashaConnectionState(
    val status: Status = Status.DISCONNECTED,
    val paired: Boolean = false,
    val deviceId: String = "",
    val deviceName: String = "",
    val peerOnline: Boolean = false,
    val lastError: String? = null
) {
    enum class Status { DISCONNECTED, CONNECTING, CONNECTED, ERROR }
}

/**
 * Coordinates:
 *  1. Android Keystore (AES-256-GCM) encrypted storage for appToken & deviceId.
 *  2. Pairing (`POST /v1/pair/claim`) and unpairing/revocation (`POST /v1/pair/revoke`).
 *  3. Authenticated WSS connection + auto-reconnect via NashaWebSocketClient & NashaReconnectManager.
 */
class NashaConnectionManager(
    context: Context,
    private val relayBaseUrl: String = NashaRelayProtocol.DEFAULT_RELAY_BASE_URL,
    private val relayHost: String = NashaRelayProtocol.DEFAULT_RELAY_HOST
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val wsClient = NashaWebSocketClient(relayHost = relayHost)
    private var desiredConnected = false

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<NashaConnectionState> = _state.asStateFlow()

    var onControlMessage: ((JSONObject) -> Unit)? = null
    var onAudioFrame: ((NashaRelayProtocol.DecodedAudioFrame) -> Unit)? = null

    private val reconnectManager = NashaReconnectManager(
        context = appContext,
        scope = scope,
        onShouldReconnect = {
            if (desiredConnected && !wsClient.isConnectedOrConnecting()) {
                connectInternal()
            }
        }
    )

    private fun loadInitialState(): NashaConnectionState {
        val devId = decryptOrNull(KEY_DEVICE_ID) ?: ""
        val devName = prefs.getString(KEY_DEVICE_NAME, "") ?: ""
        val tok = decryptOrNull(KEY_APP_TOKEN) ?: ""
        return NashaConnectionState(
            paired = devId.isNotBlank() && tok.isNotBlank(),
            deviceId = devId,
            deviceName = devName
        )
    }

    suspend fun claimPairingCode(pairingCode: String, appLabel: String = "Nasha Android"): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val cleanCode = pairingCode.trim().uppercase().replace(Regex("[^A-Z0-9]"), "")
                val bodyJson = JSONObject()
                    .put("pairingCode", cleanCode)
                    .put("appLabel", appLabel)
                    .toString()

                val req = Request.Builder()
                    .url("$relayBaseUrl/v1/pair/claim")
                    .post(bodyJson.toRequestBody("application/json".toMediaType()))
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    val respText = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val err = try {
                            JSONObject(respText).optString("message", "HTTP ${resp.code}")
                        } catch (_: Exception) {
                            "HTTP ${resp.code}"
                        }
                        return@withContext Result.failure(IllegalStateException(err))
                    }
                    val json = JSONObject(respText)
                    val deviceId = json.getString("deviceId")
                    val deviceName = json.optString("deviceName", "Nasha ESP32-S3")
                    val appToken = json.getString("appToken")

                    saveEncrypted(KEY_DEVICE_ID, deviceId)
                    saveEncrypted(KEY_APP_TOKEN, appToken)
                    prefs.edit().putString(KEY_DEVICE_NAME, deviceName).apply()

                    _state.value = _state.value.copy(
                        paired = true,
                        deviceId = deviceId,
                        deviceName = deviceName,
                        lastError = null
                    )
                    Result.success(deviceId)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun revokeAndUnpair(): Result<Unit> = withContext(Dispatchers.IO) {
        val devId = decryptOrNull(KEY_DEVICE_ID)
        val tok = decryptOrNull(KEY_APP_TOKEN)
        disconnect()
        if (!devId.isNullOrBlank() && !tok.isNullOrBlank()) {
            try {
                val body = JSONObject().put("deviceId", devId).toString()
                val req = Request.Builder()
                    .url("$relayBaseUrl/v1/pair/revoke")
                    .addHeader("Authorization", "Bearer $tok")
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(req).execute().close()
            } catch (_: Exception) {
            }
        }
        prefs.edit().remove(KEY_DEVICE_ID).remove(KEY_APP_TOKEN).remove(KEY_DEVICE_NAME).apply()
        _state.value = NashaConnectionState()
        Result.success(Unit)
    }

    fun connect() {
        desiredConnected = true
        reconnectManager.startMonitoring()
        connectInternal()
    }

    fun disconnect() {
        desiredConnected = false
        reconnectManager.stopMonitoring()
        wsClient.disconnect()
        _state.value = _state.value.copy(
            status = NashaConnectionState.Status.DISCONNECTED,
            peerOnline = false
        )
    }

    fun sendControl(type: String, sessionId: String? = null, extras: Map<String, Any?> = emptyMap()): Boolean {
        return wsClient.sendText(NashaRelayProtocol.buildControlJson(type, sessionId, extras))
    }

    fun sendAudioFrame(frame: ByteArray): Boolean = wsClient.sendBinary(frame)

    fun sendRawBinary(bytes: ByteArray): Boolean = wsClient.sendBinary(bytes)

    /**
     * Uploads a complete 24 kHz mono s16le PCM TTS clip to the ephemeral Worker endpoint
     * (`PUT /v1/tts/{deviceId}/{clipId}`) so the ESP32 can download it in one reliable HTTPS GET
     * across different networks instead of streaming dozens of fragile WSS binary frames.
     * Returns the fetch URL on success, or null to fall back to WSS binary frames.
     */
    suspend fun uploadTtsClip(sessionId: String, pcm24kLe: ByteArray): String? = withContext(Dispatchers.IO) {
        if (pcm24kLe.isEmpty() || pcm24kLe.size > 3_000_000) return@withContext null
        val devId = decryptOrNull(KEY_DEVICE_ID) ?: return@withContext null
        val tok = decryptOrNull(KEY_APP_TOKEN) ?: return@withContext null
        val safeClip = (sessionId.ifBlank { "tts-${System.currentTimeMillis()}" })
            .replace(Regex("[^a-zA-Z0-9_-]"), "_")
            .take(40)
            .let { "${it}_${System.currentTimeMillis() % 100000}" }
            .take(64)
        val url = "$relayBaseUrl/v1/tts/$devId/$safeClip"
        try {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $tok")
                .put(pcm24kLe.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            val t0 = System.currentTimeMillis()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    android.util.Log.i(
                        "NashaConnMgr",
                        "Uploaded TTS clip $safeClip (${pcm24kLe.size} B) in ${System.currentTimeMillis() - t0} ms"
                    )
                    url
                } else {
                    android.util.Log.w("NashaConnMgr", "PUT /v1/tts HTTP ${resp.code} — will fall back to WSS")
                    null
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("NashaConnMgr", "PUT /v1/tts failed: ${e.message}")
            null
        }
    }

    private fun connectInternal() {
        val devId = decryptOrNull(KEY_DEVICE_ID)
        val tok = decryptOrNull(KEY_APP_TOKEN)
        if (devId.isNullOrBlank() || tok.isNullOrBlank()) {
            _state.value = _state.value.copy(
                status = NashaConnectionState.Status.ERROR,
                paired = false,
                lastError = "Device not paired. Enter the 6-char ESP32 code."
            )
            return
        }

        _state.value = _state.value.copy(
            status = NashaConnectionState.Status.CONNECTING,
            lastError = null
        )

        wsClient.connect(devId, tok, object : NashaWebSocketClient.Listener {
            override fun onConnected() {
                reconnectManager.resetBackoff()
                _state.value = _state.value.copy(
                    status = NashaConnectionState.Status.CONNECTED,
                    lastError = null
                )
            }

            override fun onTextMessage(text: String) {
                try {
                    val json = JSONObject(text)
                    when (json.optString("type")) {
                        "ready" -> {
                            _state.value = _state.value.copy(
                                status = NashaConnectionState.Status.CONNECTED,
                                peerOnline = json.optBoolean("peerOnline", false)
                            )
                        }
                        "disconnect" -> {
                            if (json.optString("role") == "device") {
                                _state.value = _state.value.copy(peerOnline = false)
                            }
                        }
                    }
                    onControlMessage?.invoke(json)
                } catch (_: Exception) {
                }
            }

            override fun onBinaryMessage(bytes: ByteArray) {
                NashaRelayProtocol.decodeBinaryFrame(bytes)?.let { frame ->
                    onAudioFrame?.invoke(frame)
                }
            }

            override fun onDisconnected(code: Int, reason: String) {
                _state.value = _state.value.copy(
                    status = NashaConnectionState.Status.DISCONNECTED,
                    peerOnline = false
                )
                if (desiredConnected && code != 4003) {
                    reconnectManager.scheduleReconnect()
                }
            }

            override fun onFailure(error: Throwable) {
                _state.value = _state.value.copy(
                    status = NashaConnectionState.Status.ERROR,
                    peerOnline = false,
                    lastError = error.message ?: "Connection failed"
                )
                if (desiredConnected) {
                    reconnectManager.scheduleReconnect()
                }
            }
        })
    }

    // -------- Android Keystore AES-256-GCM Encryption --------
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(KEYSTORE_ALIAS, null)
        if (existing is SecretKey) return existing

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }

    private fun saveEncrypted(prefKey: String, plaintext: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val encoded = Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ct, Base64.NO_WRAP)
        prefs.edit().putString(prefKey, encoded).apply()
    }

    private fun decryptOrNull(prefKey: String): String? {
        val stored = prefs.getString(prefKey, null) ?: return null
        val parts = stored.split(":")
        if (parts.size != 2) return null
        return try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val PREFS_NAME = "nasha_v1_secure_creds"
        private const val KEYSTORE_ALIAS = "nasha_relay_v1_key"
        private const val KEY_DEVICE_ID = "enc_device_id"
        private const val KEY_APP_TOKEN = "enc_app_token"
        private const val KEY_DEVICE_NAME = "device_name"
    }
}
