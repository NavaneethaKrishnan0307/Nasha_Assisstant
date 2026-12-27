package com.lovebot.connect.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.lovebot.connect.MainActivity
import com.lovebot.connect.assistant.control.ControlManagerRepository
import com.lovebot.connect.assistant.device.AndroidDeviceActionExecutor
import com.lovebot.connect.assistant.device.DeviceActionExecutionResult
import com.lovebot.connect.assistant.memory.ChatPromptHistoryStore
import com.lovebot.connect.assistant.memory.UserPromptHistoryEntry
import com.lovebot.connect.assistant.network.NashaAiApiService
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.audio.AudioStreamManager
import com.lovebot.connect.audio.KokoroTTSManager
import com.lovebot.connect.network.Esp32DeviceTelemetry
import com.lovebot.connect.network.NashaConnectionManager
import com.lovebot.connect.network.NashaConnectionState
import com.lovebot.connect.network.NashaRelayProtocol
import com.lovebot.connect.notifications.LoveBotNotificationManager
import com.lovebot.connect.notifications.NotificationCategory
import com.lovebot.connect.reminders.ReminderItem
import com.lovebot.connect.reminders.ReminderRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class NashaRelayUiState(
    val running: Boolean = false,
    val phase: Phase = Phase.DISCONNECTED,
    val peerOnline: Boolean = false,
    val kokoroReady: Boolean = false,
    val lastTranscript: String = "",
    val lastReply: String = "",
    val lastError: String? = null,
    val lastSyncMs: Long = 0L,
    val wifiProvisionStatus: String? = null,
    val telemetry: Esp32DeviceTelemetry = Esp32DeviceTelemetry()
) {
    enum class Phase { DISCONNECTED, CONNECTING, CONNECTED, LISTENING, THINKING, SPEAKING }
}

/**
 * Unified foreground hub coordinating ALL phone <-> ESP32-S3 communication over `nasha-relay`:
 *   - Voice pipeline: 16 kHz NSHR mic uplink -> STT -> Gemma + Tools -> Kokoro 24 kHz NSHR downlink
 *   - Device actions: executes reminders, alarms, WhatsApp (Control Manager gated), Spotify play/control
 *   - Bidirectional sync: Reminders, Chat History, Identity, Notification prefs, Dashboard telemetry
 *   - Remote controls: Volume, brightness, mute, test chime, Wi-Fi provisioning, media duck/resume
 */
class NashaRelayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var connectionManager: NashaConnectionManager
    private lateinit var kokoroManager: KokoroTTSManager
    private lateinit var settingsProvider: SharedPrefsVoiceSettingsProvider
    private lateinit var lovebotPrefs: SharedPreferences
    private lateinit var reminderRepo: ReminderRepository
    private lateinit var chatHistoryStore: ChatPromptHistoryStore
    private lateinit var controlManager: ControlManagerRepository
    private lateinit var deviceActionExecutor: AndroidDeviceActionExecutor

    private val streamManager = AudioStreamManager()
    private val aiApi = NashaAiApiService()
    private val sttHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private var activeTurnJob: Job? = null
    private var lastPeerOnline = false
    private var pendingMusicDuck = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        lovebotPrefs = getSharedPreferences("lovebot_preferences", Context.MODE_PRIVATE)
        connectionManager = NashaConnectionManager(applicationContext)
        kokoroManager = KokoroTTSManager(applicationContext)
        settingsProvider = SharedPrefsVoiceSettingsProvider(lovebotPrefs)
        reminderRepo = ReminderRepository.getInstance(applicationContext)
        chatHistoryStore = ChatPromptHistoryStore.getInstance(applicationContext)
        controlManager = ControlManagerRepository.getInstance(applicationContext)
        deviceActionExecutor = AndroidDeviceActionExecutor(
            context = applicationContext,
            controlManager = controlManager
        )

        createNotificationChannel()
        LoveBotNotificationManager.ensureChannels(applicationContext)

        connectionManager.onControlMessage = { json -> handleControl(json) }
        connectionManager.onAudioFrame = { frame -> streamManager.appendUplinkFrame(frame) }

        // Push local Reminder changes straight to ESP32-S3
        reminderRepo.onLocalChange = { action, item ->
            if (_uiState.value.peerOnline) {
                when (action) {
                    "delete" -> connectionManager.sendControl(
                        "reminder_delete",
                        extras = mapOf("id" to item.id, "updatedAtMs" to item.updatedAtMs)
                    )
                    "complete" -> connectionManager.sendControl(
                        "reminder_complete",
                        extras = mapOf(
                            "id" to item.id,
                            "completed" to item.completed,
                            "updatedAtMs" to item.updatedAtMs
                        )
                    )
                    else -> connectionManager.sendControl(
                        "reminder_upsert",
                        extras = mapOf("item" to item.toEsp32Json())
                    )
                }
            }
        }

        // Push local Chat History changes straight to ESP32-S3
        chatHistoryStore.onLocalChange = { action, entry ->
            if (_uiState.value.peerOnline) {
                when (action) {
                    "append" -> entry?.let {
                        connectionManager.sendControl(
                            "chat_history_append",
                            extras = mapOf("item" to entryToEsp32Json(it))
                        )
                    }
                    "delete" -> entry?.let {
                        connectionManager.sendControl(
                            "chat_history_delete",
                            extras = mapOf("id" to it.id, "updatedAtMs" to it.updatedAtMillis)
                        )
                    }
                    "clear" -> connectionManager.sendControl("chat_history_clear")
                }
            }
        }

        scope.launch {
            connectionManager.state.collect { conn ->
                val phase = when (conn.status) {
                    NashaConnectionState.Status.CONNECTED ->
                        if (_uiState.value.phase in listOf(
                                NashaRelayUiState.Phase.LISTENING,
                                NashaRelayUiState.Phase.THINKING,
                                NashaRelayUiState.Phase.SPEAKING
                            )
                        ) _uiState.value.phase else NashaRelayUiState.Phase.CONNECTED
                    NashaConnectionState.Status.CONNECTING -> NashaRelayUiState.Phase.CONNECTING
                    else -> NashaRelayUiState.Phase.DISCONNECTED
                }
                val cameOnline = conn.peerOnline && !lastPeerOnline
                lastPeerOnline = conn.peerOnline
                _uiState.value = _uiState.value.copy(
                    phase = phase,
                    peerOnline = conn.peerOnline,
                    kokoroReady = kokoroManager.isReady(),
                    lastError = conn.lastError,
                    telemetry = if (!conn.peerOnline) {
                        _uiState.value.telemetry.copy(online = false)
                    } else {
                        _uiState.value.telemetry
                    }
                )
                if (cameOnline) {
                    scope.launch {
                        delay(400L)
                        performFullSyncInternal()
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            cancelActiveTurn()
            connectionManager.disconnect()
            _uiState.value = NashaRelayUiState()
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification("Nasha Remote Relay active")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }

        _uiState.value = _uiState.value.copy(running = true)
        kokoroManager.ensureModelDownloadStarted()
        connectionManager.connect()
        return START_STICKY
    }

    override fun onDestroy() {
        cancelActiveTurn()
        reminderRepo.onLocalChange = null
        chatHistoryStore.onLocalChange = null
        connectionManager.disconnect()
        _uiState.value = NashaRelayUiState()
        if (instance === this) instance = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun handleControl(json: JSONObject) {
        val type = json.optString("type")
        val sessionId = json.optString("sessionId")
        when (type) {
            "wake_detected", "audio_start" -> {
                cancelActiveTurn()
                // Duck music on ESP32/phone during voice turn
                pendingMusicDuck = true
                connectionManager.sendControl("media_control", extras = mapOf("action" to "duck"))
                streamManager.startUplinkSession(sessionId.ifBlank { "nasha-${System.currentTimeMillis()}" })
                _uiState.value = _uiState.value.copy(phase = NashaRelayUiState.Phase.LISTENING, lastError = null)
            }
            "audio_end" -> {
                val (sid, wavBytes) = streamManager.finishUplinkToWav()
                if (wavBytes.size > 44) {
                    runConversationTurn(sid.ifBlank { sessionId }, wavBytes)
                } else {
                    resumeMusicIfDucked()
                    _uiState.value = _uiState.value.copy(phase = NashaRelayUiState.Phase.CONNECTED)
                }
            }
            "cancel" -> {
                cancelActiveTurn()
                streamManager.clearUplink()
                resumeMusicIfDucked()
                _uiState.value = _uiState.value.copy(phase = NashaRelayUiState.Phase.CONNECTED)
            }
            // ---- Serial/Terminal text turn (skips STT, runs full AI + tools + Kokoro TTS) ----
            "transcript" -> {
                val text = json.optString("text", "").trim()
                if (text.isNotBlank()) {
                    pendingMusicDuck = true
                    connectionManager.sendControl("media_control", extras = mapOf("action" to "duck"))
                    runTextConversationTurn(
                        sessionId = sessionId.ifBlank { "cli-${System.currentTimeMillis()}" },
                        transcript = text
                    )
                }
            }
            // ---- Telemetry / Dashboard ----
            "device_status" -> {
                val telemetry = Esp32DeviceTelemetry.fromJson(json)
                _uiState.value = _uiState.value.copy(telemetry = telemetry)
                if (telemetry.ip.isNotBlank() && telemetry.ip != "0.0.0.0") {
                    getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putString("esp_ip_address", telemetry.ip)
                        .apply()
                    lovebotPrefs.edit()
                        .putString("esp32_display_host", telemetry.ip)
                        .apply()
                }
            }
            // ---- Reminders Sync ----
            "reminders_request" -> pushRemindersSyncInternal()
            "reminders_sync" -> {
                val arr = json.optJSONArray("items") ?: JSONArray()
                val remote = buildList {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { ReminderItem.fromJson(it)?.let(::add) }
                    }
                }
                if (remote.isNotEmpty()) reminderRepo.mergeRemoteReminders(remote)
                _uiState.value = _uiState.value.copy(lastSyncMs = System.currentTimeMillis())
            }
            "reminder_upsert" -> {
                json.optJSONObject("item")?.let { obj ->
                    ReminderItem.fromJson(obj)?.let { reminderRepo.mergeRemoteReminders(listOf(it)) }
                }
            }
            "reminder_complete" -> {
                val id = json.optString("id", "")
                val completed = json.optBoolean("completed", true)
                val updatedAt = json.optLong("updatedAtMs", System.currentTimeMillis())
                val existing = reminderRepo.getById(id)
                if (existing != null && updatedAt >= existing.updatedAtMs) {
                    reminderRepo.mergeRemoteReminders(
                        listOf(existing.copy(completed = completed, updatedAtMs = updatedAt))
                    )
                }
            }
            "reminder_delete" -> {
                val id = json.optString("id", "")
                val updatedAt = json.optLong("updatedAtMs", System.currentTimeMillis())
                val existing = reminderRepo.getById(id)
                if (existing != null) {
                    reminderRepo.mergeRemoteReminders(
                        listOf(existing.copy(deleted = true, updatedAtMs = updatedAt))
                    )
                }
            }
            "reminder_fired" -> {
                val title = json.optString("title", "Reminder")
                val time = json.optString("time", "")
                LoveBotNotificationManager.showNotification(
                    context = applicationContext,
                    title = "LoveBot Reminder (ESP32)",
                    body = if (time.isNotBlank()) "$title ($time)" else title,
                    category = NotificationCategory.REMINDER,
                    urgent = true
                )
            }
            // ---- Chat History Sync ----
            "chat_history_request" -> pushChatHistorySyncInternal()
            "chat_history_sync" -> {
                val arr = json.optJSONArray("items") ?: JSONArray()
                val remote = buildList {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { entryFromEsp32Json(it)?.let(::add) }
                    }
                }
                if (remote.isNotEmpty()) chatHistoryStore.mergeRemoteEntries(remote)
                _uiState.value = _uiState.value.copy(lastSyncMs = System.currentTimeMillis())
            }
            "chat_history_append" -> {
                json.optJSONObject("item")?.let { obj ->
                    entryFromEsp32Json(obj)?.let { chatHistoryStore.mergeRemoteEntries(listOf(it)) }
                }
            }
            "chat_history_delete" -> {
                val id = json.optString("id", "")
                if (id.isNotBlank()) chatHistoryStore.deletePrompt(id, notifyRemote = false)
            }
            "chat_history_clear" -> {
                chatHistoryStore.clearAll(notifyRemote = false)
            }
            // ---- Wi-Fi provisioning feedback ----
            "wifi_status" -> {
                val connected = json.optBoolean("connected", false)
                val ip = json.optString("ip", "")
                val ssid = json.optString("ssid", "")
                val err = json.optString("error", "")
                val msg = when {
                    connected -> "Connected to $ssid ($ip)"
                    err.isNotBlank() -> "Wi-Fi error: $err"
                    else -> "Connecting to $ssid…"
                }
                _uiState.value = _uiState.value.copy(wifiProvisionStatus = msg)
                if (connected && ip.isNotBlank()) {
                    getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putString("esp_ip_address", ip)
                        .apply()
                }
            }
        }
    }

    private fun runConversationTurn(sessionId: String, wavBytes: ByteArray) {
        cancelActiveTurn()
        activeTurnJob = scope.launch {
            try {
                _uiState.value = _uiState.value.copy(phase = NashaRelayUiState.Phase.THINKING)
                connectionManager.sendControl("thinking", sessionId)

                val transcript = transcribeWavViaWorker(wavBytes)
                if (transcript.isBlank()) {
                    resumeMusicIfDucked()
                    _uiState.value = _uiState.value.copy(
                        phase = NashaRelayUiState.Phase.CONNECTED,
                        lastError = "STT returned empty text (check mic volume/speaking)"
                    )
                    return@launch
                }
                _uiState.value = _uiState.value.copy(lastTranscript = transcript, lastError = null)
                connectionManager.sendControl("transcript", sessionId, mapOf("text" to transcript))
                completeConversationTurn(sessionId, transcript)
            } catch (_: CancellationException) {
                connectionManager.sendControl("cancel", sessionId)
                resumeMusicIfDucked()
            } catch (e: Exception) {
                resumeMusicIfDucked()
                _uiState.value = _uiState.value.copy(
                    phase = NashaRelayUiState.Phase.CONNECTED,
                    lastError = e.message ?: "Turn failed"
                )
            }
        }
    }

    private fun runTextConversationTurn(sessionId: String, transcript: String) {
        cancelActiveTurn()
        activeTurnJob = scope.launch {
            try {
                _uiState.value = _uiState.value.copy(
                    phase = NashaRelayUiState.Phase.THINKING,
                    lastTranscript = transcript,
                    lastError = null
                )
                connectionManager.sendControl("thinking", sessionId)
                completeConversationTurn(sessionId, transcript)
            } catch (_: CancellationException) {
                connectionManager.sendControl("cancel", sessionId)
                resumeMusicIfDucked()
            } catch (e: Exception) {
                resumeMusicIfDucked()
                _uiState.value = _uiState.value.copy(
                    phase = NashaRelayUiState.Phase.CONNECTED,
                    lastError = e.message ?: "Turn failed"
                )
            }
        }
    }

    private suspend fun completeConversationTurn(sessionId: String, transcript: String) {
        val outcome = aiApi.sendMessage(
            message = transcript,
            profileId = settingsProvider.getOrCreateProfileId(),
            deviceSecret = settingsProvider.getOrCreateDeviceSecret(),
            languageTag = settingsProvider.getVoiceSettings().languageTag
        )
        val (rawReply, deviceAction) = when (outcome) {
            is NashaAiApiService.ApiOutcome.Success -> outcome.reply to outcome.deviceAction
            is NashaAiApiService.ApiOutcome.Failure -> {
                resumeMusicIfDucked()
                _uiState.value = _uiState.value.copy(
                    phase = NashaRelayUiState.Phase.CONNECTED,
                    lastError = outcome.error.toString()
                )
                return
            }
        }

        // Execute phone-side actions (Control Manager gated WhatsApp, Reminders, Spotify, Alarms, etc.)
        val finalReply = if (deviceAction != null) {
            val result = runDeviceActionFromRelay(deviceAction)
            when (result) {
                is DeviceActionExecutionResult.Executed ->
                    result.spokenFeedback?.takeIf { it.isNotBlank() } ?: rawReply
                is DeviceActionExecutionResult.Failed ->
                    result.reason
                is DeviceActionExecutionResult.NeedsContactsPermission ->
                    "Please grant Contacts permission in the LoveBot app first."
            }
        } else {
            rawReply
        }

        // Persist ESP32 voice/CLI turn in Chat History and mirror to bot
        chatHistoryStore.saveTurn(
            rawPrompt = transcript,
            rawReply = finalReply,
            source = "esp32",
            notifyRemote = true
        )

        _uiState.value = _uiState.value.copy(
            phase = NashaRelayUiState.Phase.SPEAKING,
            lastReply = finalReply
        )

        // Pre-synthesize the full reply into ONE continuous PCM24k buffer (Alexa-grade gapless speech:
        // zero mid-word breaks, zero waiting between sentences).
        val mergedPcm = java.io.ByteArrayOutputStream(64 * 1024)
        var chunkCount = 0
        kokoroManager.synthesizeStreaming(finalReply) { pcm24k, _, _ ->
            if (pcm24k.isNotEmpty()) {
                val alignedLen = pcm24k.size and 1.inv()
                if (alignedLen > 0) {
                    if (chunkCount > 0) {
                        // Subtle 40 ms natural breath between sentences (1920 bytes @ 24 kHz s16le)
                        mergedPcm.write(ByteArray(1920))
                    }
                    mergedPcm.write(pcm24k, 0, alignedLen)
                    chunkCount++
                }
            }
        }
        val dspSettings = com.lovebot.connect.audio.AudioDspSettingsStore.load(lovebotPrefs)
        val processedPcm24k = com.lovebot.connect.audio.NashaAudioDsp.processPcm24k(
            mergedPcm.toByteArray(),
            dspSettings
        )

        if (processedPcm24k.isNotEmpty()) {
            connectionManager.sendControl("tts_start", sessionId)
            connectionManager.sendAudioFrame(
                NashaRelayProtocol.encodeBinaryFrame(
                    streamType = NashaRelayProtocol.STREAM_SYNC,
                    sequenceNumber = 0,
                    sampleRateHz = NashaRelayProtocol.TTS_SAMPLE_RATE_HZ,
                    sessionId = sessionId,
                    payload = ByteArray(0),
                    flags = 0
                )
            )
            streamManager.streamDownlinkPcm24k(
                sessionId = sessionId,
                pcm24kLe = processedPcm24k,
                isLastChunkOfUtterance = true,
                sendBinary = { frame -> connectionManager.sendAudioFrame(frame) }
            )
            connectionManager.sendControl("tts_end", sessionId)
        }
        resumeMusicIfDucked()
        _uiState.value = _uiState.value.copy(phase = NashaRelayUiState.Phase.CONNECTED)
    }

    private fun runDeviceActionFromRelay(
        action: com.lovebot.connect.assistant.model.DeviceActionCommand
    ): DeviceActionExecutionResult {
        val type = action.type.lowercase()
        val settings = controlManager.getSettings()
        // If WhatsApp confirmation is enabled, do not silently trigger from headless ESP32 voice
        if (type == "send_whatsapp" && settings.requireConfirmationBeforeSending) {
            LoveBotNotificationManager.showNotification(
                context = applicationContext,
                title = "Confirm WhatsApp Message",
                body = "To ${action.contactName ?: action.phoneNumber ?: "recipient"}: \"${action.messageText.orEmpty()}\"",
                category = NotificationCategory.GENERAL,
                urgent = true
            )
            return DeviceActionExecutionResult.Failed(
                "Confirmation is required in Control Manager. Please confirm the WhatsApp message on your phone."
            )
        }
        return deviceActionExecutor.execute(action)
    }

    private fun resumeMusicIfDucked() {
        if (pendingMusicDuck) {
            pendingMusicDuck = false
            connectionManager.sendControl("media_control", extras = mapOf("action" to "resume"))
        }
    }

    private fun performFullSyncInternal() {
        pushIdentityInternal()
        pushNotificationPrefsInternal()
        pushRemindersSyncInternal()
        pushChatHistorySyncInternal()
        connectionManager.sendControl("device_status_request")
        _uiState.value = _uiState.value.copy(lastSyncMs = System.currentTimeMillis())
    }

    private fun pushIdentityInternal() {
        val botName = lovebotPrefs.getString("bot_name", "LoveBot")?.trim().orEmpty().ifBlank { "LoveBot" }
        val nickname = lovebotPrefs.getString("user_nickname", "Darling")?.trim().orEmpty().ifBlank { "Darling" }
        val greeting = lovebotPrefs.getString("bot_greeting", "Hello! How are you today?")?.trim().orEmpty()
        val tzOffsetMin = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
        connectionManager.sendControl(
            "identity_sync",
            extras = mapOf(
                "botName" to botName,
                "userNickname" to nickname,
                "greeting" to greeting.take(180),
                "tzOffsetMin" to tzOffsetMin
            )
        )
    }

    private fun pushNotificationPrefsInternal() {
        connectionManager.sendControl(
            "notification_prefs_sync",
            extras = LoveBotNotificationManager.buildEsp32SyncMap(lovebotPrefs)
        )
    }

    private fun pushRemindersSyncInternal() {
        val all = reminderRepo.getAllForSync().take(40)
        val chunkSize = 12
        val chunks = if (all.isEmpty()) listOf(emptyList()) else all.chunked(chunkSize)
        val syncId = "rem-${System.currentTimeMillis()}"
        chunks.forEachIndexed { idx, chunk ->
            val arr = JSONArray()
            chunk.forEach { arr.put(it.toEsp32Json()) }
            connectionManager.sendControl(
                "reminders_sync",
                extras = mapOf(
                    "syncId" to syncId,
                    "part" to idx,
                    "totalParts" to chunks.size,
                    "items" to arr
                )
            )
        }
        reminderRepo.markSynced(all.map { it.id })
    }

    private fun pushChatHistorySyncInternal() {
        val entries = chatHistoryStore.getAllForSync(limit = 30)
        val chunks = if (entries.isEmpty()) listOf(emptyList()) else entries.chunked(10)
        val syncId = "chat-${System.currentTimeMillis()}"
        chunks.forEachIndexed { idx, chunk ->
            val arr = JSONArray()
            chunk.forEach { arr.put(entryToEsp32Json(it)) }
            connectionManager.sendControl(
                "chat_history_sync",
                extras = mapOf(
                    "syncId" to syncId,
                    "part" to idx,
                    "totalParts" to chunks.size,
                    "items" to arr
                )
            )
        }
    }

    private fun entryToEsp32Json(entry: UserPromptHistoryEntry): JSONObject = JSONObject().apply {
        put("id", entry.id)
        put("prompt", entry.prompt.take(140))
        put("reply", entry.reply.take(240))
        put("source", entry.source)
        put("ts", entry.timestampMillis)
        put("updatedAtMs", entry.updatedAtMillis)
        if (entry.deleted) put("deleted", true)
    }

    private fun entryFromEsp32Json(obj: JSONObject): UserPromptHistoryEntry? {
        val id = obj.optString("id", "").trim()
        val prompt = obj.optString("prompt", "").trim()
        val deleted = obj.optBoolean("deleted", false)
        if (id.isEmpty() || (prompt.isEmpty() && !deleted)) return null
        val ts = obj.optLong("ts", obj.optLong("timestampMillis", System.currentTimeMillis()))
        return UserPromptHistoryEntry(
            id = id,
            prompt = prompt,
            timestampMillis = ts,
            reply = obj.optString("reply", "").trim(),
            source = obj.optString("source", "esp32").ifBlank { "esp32" },
            updatedAtMillis = obj.optLong("updatedAtMs", ts),
            deleted = deleted
        )
    }

    private fun transcribeWavViaWorker(wavBytes: ByteArray): String {
        val profileId = settingsProvider.getOrCreateProfileId()
        val deviceSecret = settingsProvider.getOrCreateDeviceSecret()
        val req = Request.Builder()
            .url("https://nasha-ai.navaneethakrishnan0307.workers.dev/esp32/stt?lang=en")
            .addHeader("X-LoveBot-Profile-Id", profileId)
            .addHeader("X-LoveBot-Device-Secret", deviceSecret)
            .post(wavBytes.toRequestBody("audio/wav".toMediaType()))
            .build()
        return sttHttp.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            Log.i("NashaRelayService", "STT HTTP ${resp.code} (${wavBytes.size} bytes) -> ${body.take(160)}")
            if (!resp.isSuccessful) {
                _uiState.value = _uiState.value.copy(lastError = "STT HTTP ${resp.code}")
                return ""
            }
            try {
                JSONObject(body).optString("text", "").trim()
            } catch (_: Exception) {
                ""
            }
        }
    }

    private fun cancelActiveTurn() {
        activeTurnJob?.cancel()
        activeTurnJob = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Nasha Remote Relay",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Nasha Remote Relay")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "nasha_relay_v1"
        private const val NOTIFICATION_ID = 4401
        private const val ACTION_STOP = "com.lovebot.connect.action.STOP_NASHA_RELAY_V1"

        @Volatile
        private var instance: NashaRelayService? = null

        private val _uiState = MutableStateFlow(NashaRelayUiState())
        val uiState: StateFlow<NashaRelayUiState> = _uiState.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, NashaRelayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, NashaRelayService::class.java).setAction(ACTION_STOP))
        }

        fun requestDeviceStatus(): Boolean =
            instance?.connectionManager?.sendControl("device_status_request") ?: false

        fun sendDeviceCommand(command: String, extras: Map<String, Any?> = emptyMap()): Boolean =
            instance?.connectionManager?.sendControl(
                "device_command",
                extras = mapOf("command" to command) + extras
            ) ?: false

        fun pushIdentity(): Boolean {
            val svc = instance ?: return false
            svc.pushIdentityInternal()
            return true
        }

        fun pushNotificationPrefs(): Boolean {
            val svc = instance ?: return false
            svc.pushNotificationPrefsInternal()
            return true
        }

        fun sendNotificationAlert(title: String, body: String, urgent: Boolean = false): Boolean =
            instance?.connectionManager?.sendControl(
                "notification_alert",
                extras = mapOf("title" to title.take(64), "body" to body.take(180), "urgent" to urgent)
            ) ?: false

        fun syncRemindersNow(): Boolean {
            val svc = instance ?: return false
            svc.pushRemindersSyncInternal()
            _uiState.value = _uiState.value.copy(lastSyncMs = System.currentTimeMillis())
            return true
        }

        fun syncChatHistoryNow(): Boolean {
            val svc = instance ?: return false
            svc.pushChatHistorySyncInternal()
            _uiState.value = _uiState.value.copy(lastSyncMs = System.currentTimeMillis())
            return true
        }

        fun sendReminderFired(id: String, title: String, time: String): Boolean =
            instance?.connectionManager?.sendControl(
                "reminder_fired",
                extras = mapOf("id" to id, "title" to title.take(80), "time" to time)
            ) ?: false

        fun sendWifiProvision(ssid: String, password: String): Boolean =
            instance?.connectionManager?.sendControl(
                "wifi_provision",
                extras = mapOf("ssid" to ssid.trim(), "password" to password)
            ) ?: false

        fun sendMediaControl(action: String, track: String = "", artist: String = ""): Boolean =
            instance?.connectionManager?.sendControl(
                "media_control",
                extras = mapOf(
                    "action" to action,
                    "track" to track.take(80),
                    "artist" to artist.take(60)
                )
            ) ?: false

        fun sendDisplayJson(payload: JSONObject): Boolean =
            instance?.connectionManager?.sendControl(
                "display",
                extras = buildMap {
                    val keys = payload.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k != "type") put(k, payload.opt(k))
                    }
                }
            ) ?: false

        fun sendMusicFrame(frame: ByteArray): Boolean =
            instance?.connectionManager?.sendAudioFrame(frame) ?: false

        /**
         * Plays a pleasant 24 kHz Alexa-style chime through the exact DSP + relay pipeline
         * to test speaker clarity, EQ tuning, and volume without needing a mic.
         */
        fun sendAudioTest(): Boolean {
            val svc = instance ?: return false
            val sid = "test-${System.currentTimeMillis()}"
            svc.scope.launch {
                val settings = com.lovebot.connect.audio.AudioDspSettingsStore.load(svc.lovebotPrefs)
                val raw = com.lovebot.connect.audio.NashaAudioDsp.generateTestChimePcm24k()
                val processed = com.lovebot.connect.audio.NashaAudioDsp.processPcm24k(raw, settings)
                svc.connectionManager.sendControl("tts_start", sid)
                svc.connectionManager.sendAudioFrame(
                    NashaRelayProtocol.encodeBinaryFrame(
                        streamType = NashaRelayProtocol.STREAM_SYNC,
                        sequenceNumber = 0,
                        sampleRateHz = NashaRelayProtocol.TTS_SAMPLE_RATE_HZ,
                        sessionId = sid,
                        payload = ByteArray(0),
                        flags = 0
                    )
                )
                svc.streamManager.streamDownlinkPcm24k(
                    sessionId = sid,
                    pcm24kLe = processed,
                    isLastChunkOfUtterance = true,
                    sendBinary = { frame -> svc.connectionManager.sendAudioFrame(frame) }
                )
                svc.connectionManager.sendControl("tts_end", sid)
            }
            return true
        }
    }
}
