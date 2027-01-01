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
import com.lovebot.connect.assistant.voice.LoveBotAppTts
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.audio.AudioStreamManager
import com.lovebot.connect.audio.KokoroTTSManager
import com.lovebot.connect.network.Esp32DeviceTelemetry
import com.lovebot.connect.network.NashaConnectionManager
import com.lovebot.connect.network.NashaConnectionState
import com.lovebot.connect.network.NashaRelayProtocol
import com.lovebot.connect.notifications.LoveBotNotificationManager
import com.lovebot.connect.notifications.NotificationCategory
import com.lovebot.connect.notifications.NotificationToneSynth
import com.lovebot.connect.reminders.ParsedReminderIntent
import com.lovebot.connect.reminders.ReminderCommandParser
import com.lovebot.connect.reminders.ReminderItem
import com.lovebot.connect.reminders.ReminderRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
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
    private val lanTtsHttp = OkHttpClient.Builder()
        .connectTimeout(2000, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private var activeTurnJob: Job? = null
    private var lastPeerOnline = false
    private var pendingMusicDuck = false
    private var awaitingSongQueryUntilMs = 0L
    private val pendingTtsClips = object : LinkedHashMap<String, ByteArray>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean = size > 3
    }
    private var httpsTtsSkipUntilMs = 0L
    private var delayedResumeJob: Job? = null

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
                delayedResumeJob?.cancel()
                delayedResumeJob = null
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
                delayedResumeJob?.cancel()
                delayedResumeJob = null
                streamManager.clearUplink()
                resumeMusicIfDucked()
                _uiState.value = _uiState.value.copy(phase = NashaRelayUiState.Phase.CONNECTED)
            }
            "error" -> {
                val code = json.optString("code", "")
                if (code == "TTS_DOWNLOAD_FAILED") {
                    val clip = synchronized(pendingTtsClips) { pendingTtsClips.remove(sessionId) }
                    if (clip != null && clip.isNotEmpty()) {
                        httpsTtsSkipUntilMs = System.currentTimeMillis() + 5 * 60_000L
                        Log.i("NashaRelayService", "ESP32 HTTPS TTS failed ($sessionId) -> streaming ${clip.size} B via open WSS binary frames")
                        scope.launch {
                            streamTtsOverWss(sessionId, clip)
                            scheduleMusicResume(clip.size)
                        }
                    } else {
                        Log.w("NashaRelayService", "ESP32 TTS_DOWNLOAD_FAILED for $sessionId but no cached clip found")
                    }
                }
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
            // ---- ESP32 Touchscreen actions (Find Phone, Env Refresh, Spotify Prev/Next/Toggle) ----
            "find_phone" -> {
                scope.launch { LoveBotDashboardSync.ringFindPhone(applicationContext) }
            }
            "env_request" -> {
                scope.launch {
                    LoveBotDashboardSync.fetchOpenMeteoEnv(applicationContext)?.let { env ->
                        connectionManager.sendControl("env_sync", extras = env)
                    }
                }
            }
            "media_control" -> {
                val act = json.optString("action", "")
                when (act) {
                    "stop" -> {
                        com.lovebot.connect.assistant.control.EspNotificationListenerService.stopActivePlayback()
                        LoveBotDashboardSync.dispatchMediaKey(applicationContext, "stop")
                    }
                    "replay" -> {
                        val replayed = com.lovebot.connect.assistant.control.EspNotificationListenerService.replayActivePlayback()
                        if (!replayed) {
                            sendMediaControlFull("clear", "", "", "", 0L, 0L)
                        }
                    }
                    "request_art" -> {
                        val tr = json.optString("track", "")
                        com.lovebot.connect.assistant.control.EspNotificationListenerService.resendAlbumArt(tr)
                    }
                    "play" -> {
                        val resumed = com.lovebot.connect.assistant.control.EspNotificationListenerService.resumeActivePlayback()
                        if (!resumed) {
                            sendMediaControlFull("clear", "", "", "", 0L, 0L)
                        }
                    }
                    "prev", "next", "toggle", "pause" -> {
                        if (com.lovebot.connect.assistant.control.EspNotificationListenerService.hasActiveSession()) {
                            LoveBotDashboardSync.dispatchMediaKey(applicationContext, act)
                        } else {
                            sendMediaControlFull("clear", "", "", "", 0L, 0L)
                        }
                    }
                }
            }
            // ---- Telemetry / Dashboard ----
            "device_status" -> {
                val telemetry = Esp32DeviceTelemetry.fromJson(json)
                _uiState.value = _uiState.value.copy(telemetry = telemetry)
                if (telemetry.ip.isNotBlank() && telemetry.ip != "0.0.0.0") {
                    val prevIp = getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                        .getString("esp_ip_address", "")?.trim().orEmpty()
                    getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putString("esp_ip_address", telemetry.ip)
                        .apply()
                    lovebotPrefs.edit()
                        .putString("esp32_display_host", telemetry.ip)
                        .apply()
                    if (telemetry.ip != prevIp) {
                        com.lovebot.connect.audio.UniversalAudioCaptureManager.autoSwitchTransportIfNeeded(
                            applicationContext,
                            telemetry.ip,
                            force = true
                        )
                    }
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
                val id = json.optString("id", "")
                val title = json.optString("title", "Reminder")
                val time = json.optString("time", "")
                val updatedAt = json.optLong("updatedAtMs", System.currentTimeMillis())
                if (id.isNotBlank()) {
                    val existing = reminderRepo.getById(id)
                    if (existing != null && !existing.completed) {
                        reminderRepo.mergeRemoteReminders(
                            listOf(
                                existing.copy(
                                    completed = true,
                                    updatedAtMs = maxOf(updatedAt, existing.updatedAtMs)
                                )
                            )
                        )
                    }
                }
                LoveBotNotificationManager.showNotification(
                    context = applicationContext,
                    title = "LoveBot Reminder (ESP32)",
                    body = if (time.isNotBlank()) "$title ($time)" else title,
                    category = NotificationCategory.REMINDER,
                    urgent = true,
                    forwardToBot = false
                )
                // ESP32 displays the Reminder Alarm screen with a STOP button and loops
                // the active notification tune continuously like an alarm clock (no spoken TTS).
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
            // ---- Animation Studio control/ACK events ----
            "anim_control" -> {
                _animControlEvents.tryEmit(json)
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
                    connectionManager.sendControl("cancel", sessionId, mapOf("reason" to "empty_stt"))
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
                connectionManager.sendControl("cancel", sessionId, mapOf("reason" to "turn_failed"))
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
                connectionManager.sendControl("cancel", sessionId, mapOf("reason" to "turn_failed"))
                resumeMusicIfDucked()
                _uiState.value = _uiState.value.copy(
                    phase = NashaRelayUiState.Phase.CONNECTED,
                    lastError = e.message ?: "Turn failed"
                )
            }
        }
    }

    private fun parseLocalMusicCommand(transcript: String): String? =
        Companion.parseLocalMusicCommand(transcript)

    private fun executeLocalQuickAction(action: LocalQuickAction): String {
        val listener = com.lovebot.connect.assistant.control.EspNotificationListenerService
        return when (action) {
            LocalQuickAction.Pause -> {
                if (listener.hasActiveSession()) {
                    listener.stopActivePlayback()
                    "Paused."
                } else {
                    "No song is playing right now."
                }
            }
            LocalQuickAction.Resume -> {
                if (listener.hasActiveSession()) {
                    listener.resumeActivePlayback()
                    "Resumed."
                } else {
                    "No song is playing right now."
                }
            }
            LocalQuickAction.Next -> {
                if (listener.hasActiveSession()) {
                    LoveBotDashboardSync.dispatchMediaKey(applicationContext, "next")
                    "Skipped to the next song."
                } else {
                    "No song is playing right now."
                }
            }
            LocalQuickAction.Previous -> {
                if (listener.hasActiveSession()) {
                    LoveBotDashboardSync.dispatchMediaKey(applicationContext, "prev")
                    "Playing the previous song."
                } else {
                    "No song is playing right now."
                }
            }
            LocalQuickAction.Mute -> {
                sendDeviceCommand("set_mute", mapOf("muted" to true))
                "Muted."
            }
            LocalQuickAction.Unmute -> {
                sendDeviceCommand("set_mute", mapOf("muted" to false))
                "Unmuted."
            }
            is LocalQuickAction.VolumeDelta -> {
                val cur = _uiState.value.telemetry.volume.coerceIn(0, 100)
                val target = (cur + action.delta).coerceIn(0, 100)
                if (target > 0 && _uiState.value.telemetry.muted) {
                    sendDeviceCommand("set_mute", mapOf("muted" to false))
                }
                sendDeviceCommand("set_volume", mapOf("volume" to target))
                if (action.delta > 0) "Volume up to $target percent." else "Volume down to $target percent."
            }
            is LocalQuickAction.VolumeSet -> {
                val target = action.percent.coerceIn(0, 100)
                if (target > 0 && _uiState.value.telemetry.muted) {
                    sendDeviceCommand("set_mute", mapOf("muted" to false))
                }
                sendDeviceCommand("set_volume", mapOf("volume" to target))
                "Volume set to $target percent."
            }
        }
    }

    private fun handleLocalPredefinedReply(transcript: String): String? {
        val nick = lovebotPrefs.getString("user_nickname", "Darling")?.trim().orEmpty().ifBlank { "Darling" }
        val cleaned = transcript.trim()
            .replace(Regex("^(?:hey\\s+|ok\\s+|okay\\s+)?(?:nasha|lovebot)[,\\s]+", RegexOption.IGNORE_CASE), "")
            .trim()
            .trimEnd('.', '!', '?')
            .lowercase()
        return when (cleaned) {
            "good morning" -> "Good morning, $nick! Have a wonderful day ahead!"
            "good afternoon" -> "Good afternoon, $nick! Hope your day is going great!"
            "good evening" -> "Good evening, $nick! Welcome back!"
            "good night" -> "Good night, $nick! Sweet dreams."
            "hello" -> "Hello, $nick! How can I help you today?"
            "hi" -> "Hi $nick! I am right here for you."
            "how are you" -> "I am doing awesome, $nick! Thanks for asking."
            "thank you" -> "You are always welcome, $nick!"
            "thanks" -> "Happy to help, $nick!"
            "bye" -> "See you soon, $nick! Take care."
            else -> null
        }
    }

    private suspend fun completeConversationTurn(sessionId: String, transcript: String) {
        val nowMs = System.currentTimeMillis()
        val lowerTrim = transcript.trim().lowercase()

        // Follow-up answer to "Which song, artist, or genre would you like me to play?"
        val awaitedSongQuery = if (nowMs < awaitingSongQueryUntilMs) {
            awaitingSongQueryUntilMs = 0L
            val cancelled = lowerTrim.trimEnd('.', '!', '?') in setOf(
                "cancel", "stop", "never mind", "nevermind", "no", "bye", "nothing",
                "thanks", "thank you", "no thanks", "no thank you"
            )
            if (cancelled) null else transcript.trim()
        } else null

        val localReminderReply = when (val intent = ReminderCommandParser.parse(transcript)) {
            is ParsedReminderIntent.Create -> {
                val saved = reminderRepo.addReminder(
                    title = intent.title,
                    date = intent.date,
                    time = intent.time,
                    source = "voice",
                    triggerAtEpochMs = intent.triggerAtEpochMs
                )
                val activeCount = reminderRepo.getAllVisible().count { !it.completed }
                "Reminder saved ($activeCount active): \"${saved.title}\" for ${saved.date} at ${saved.time}. It's now in your Reminders section."
            }
            ParsedReminderIntent.ListOrCount -> {
                val active = reminderRepo.getAllVisible().filterNot { it.completed }
                if (active.isEmpty()) {
                    "You have 0 active reminders right now."
                } else {
                    val preview = active.take(5).joinToString("; ") { "${it.title} (${it.date} at ${it.time})" }
                    val suffix = if (active.size > 5) ", and ${active.size - 5} more." else "."
                    "You have ${active.size} active ${if (active.size == 1) "reminder" else "reminders"}: $preview$suffix"
                }
            }
            null -> null
        }

        val localQuickAction = if (localReminderReply == null && awaitedSongQuery == null) {
            parseLocalQuickAction(transcript)
        } else null

        val localQuickActionReply = if (localQuickAction != null) {
            executeLocalQuickAction(localQuickAction)
        } else null

        val localMusicQuery = if (localReminderReply == null && localQuickActionReply == null) {
            awaitedSongQuery ?: parseLocalMusicCommand(transcript)
        } else null

        val predefinedReply = if (localReminderReply == null && localQuickActionReply == null && localMusicQuery == null) {
            handleLocalPredefinedReply(transcript)
        } else null

        var deferredPlayAction: com.lovebot.connect.assistant.model.DeviceActionCommand? = null
        val finalReply = if (localReminderReply != null) {
            localReminderReply
        } else if (localQuickActionReply != null) {
            localQuickActionReply
        } else if (predefinedReply != null) {
            predefinedReply
        } else if (localMusicQuery != null) {
            if (localMusicQuery.isEmpty()) {
                awaitingSongQueryUntilMs = nowMs + 45_000L
                "Sure! Which song, artist, or genre would you like me to play?"
            } else {
                com.lovebot.connect.audio.UniversalAudioCaptureManager.detectAndApplyBestTransport(
                    applicationContext,
                    _uiState.value.telemetry.ip
                )
                val info = com.lovebot.connect.audio.YouTubeVideoResolver.resolveVideoInfo(localMusicQuery)
                val realTitle = info?.title ?: localMusicQuery
                val realArtist = info?.artist ?: "YouTube"
                val liveIp = _uiState.value.telemetry.ip
                val artB64 = if (info != null) {
                    LoveBotDashboardSync.downloadThumbnailJpegBase64(info.thumbnailUrl)
                } else null
                markMediaPlaySent(realTitle)
                sendMediaControlFull(
                    action = "play",
                    track = realTitle,
                    artist = realArtist,
                    album = "YouTube",
                    positionSec = 0L,
                    durationSec = 0L
                )
                if (!artB64.isNullOrBlank()) {
                    sendAlbumArtB64(realTitle, artB64)
                }
                if (info != null && liveIp.isNotBlank() && liveIp != "0.0.0.0") {
                    scope.launch { LoveBotDashboardSync.uploadAlbumArt(liveIp, info.thumbnailUrl) }
                }
                deferredPlayAction = com.lovebot.connect.assistant.model.DeviceActionCommand(
                    type = "play_youtube",
                    query = realTitle,
                    title = realTitle,
                    artist = realArtist,
                    label = info?.videoId
                )
                val cleanName = cleanSpokenSongName(realTitle.ifBlank { localMusicQuery })
                "$cleanName song playing."
            }
        } else {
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

            // Execute phone-side actions (Control Manager gated WhatsApp, Reminders, YouTube, Alarms, etc.)
            if (deviceAction != null) {
                val actType = deviceAction.type.lowercase()
                val actionToRun = if (actType == "play_music" || actType == "play_song" || actType == "play_youtube") {
                    com.lovebot.connect.audio.UniversalAudioCaptureManager.detectAndApplyBestTransport(
                        applicationContext,
                        _uiState.value.telemetry.ip
                    )
                    val q = deviceAction.query?.trim().takeUnless { it.isNullOrEmpty() }
                        ?: listOfNotNull(deviceAction.title, deviceAction.artist).joinToString(" ").trim()
                    val info = if (q.isNotEmpty()) {
                        com.lovebot.connect.audio.YouTubeVideoResolver.resolveVideoInfo(q)
                    } else null
                    val liveIp = _uiState.value.telemetry.ip
                    val artB64 = if (info != null) {
                        LoveBotDashboardSync.downloadThumbnailJpegBase64(info.thumbnailUrl)
                    } else null
                    if (info != null) {
                        markMediaPlaySent(info.title)
                        sendMediaControlFull(
                            action = "play",
                            track = info.title,
                            artist = info.artist,
                            album = "YouTube",
                            positionSec = 0L,
                            durationSec = 0L
                        )
                        if (!artB64.isNullOrBlank()) {
                            sendAlbumArtB64(info.title, artB64)
                        }
                        if (liveIp.isNotBlank() && liveIp != "0.0.0.0") {
                            scope.launch { LoveBotDashboardSync.uploadAlbumArt(liveIp, info.thumbnailUrl) }
                        }
                    }
                    deviceAction.copy(
                        type = "play_youtube",
                        title = info?.title ?: deviceAction.title,
                        artist = info?.artist ?: deviceAction.artist,
                        label = info?.videoId ?: deviceAction.label
                    )
                } else {
                    deviceAction
                }
                if (actionToRun.type.equals("play_youtube", ignoreCase = true)) {
                    deferredPlayAction = actionToRun
                    val cleanName = cleanSpokenSongName(actionToRun.title ?: actionToRun.query ?: "Song")
                    "$cleanName song playing."
                } else {
                    val result = runDeviceActionFromRelay(actionToRun)
                    when (result) {
                        is DeviceActionExecutionResult.Executed ->
                            result.spokenFeedback?.takeIf { it.isNotBlank() } ?: rawReply
                        is DeviceActionExecutionResult.Failed ->
                            result.reason
                        is DeviceActionExecutionResult.NeedsContactsPermission ->
                            "Please grant Contacts permission in the LoveBot app first."
                    }
                }
            } else {
                // Fallback: if AI replied claiming it set a reminder without emitting create_reminder
                val lowerReply = rawReply.lowercase()
                if (lowerReply.contains("set a reminder") || lowerReply.contains("noted your reminder") ||
                    lowerReply.contains("reminder saved")
                ) {
                    val extracted = ReminderCommandParser.parse(transcript)
                    if (extracted is ParsedReminderIntent.Create) {
                        val saved = reminderRepo.addReminder(
                            title = extracted.title,
                            date = extracted.date,
                            time = extracted.time,
                            source = "voice",
                            triggerAtEpochMs = extracted.triggerAtEpochMs
                        )
                        "Reminder saved: \"${saved.title}\" for ${saved.date} at ${saved.time}. It's now in your Reminders section."
                    } else {
                        rawReply
                    }
                } else {
                    rawReply
                }
            }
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
                        // Subtle 80 ms natural breath ONLY between full sentences (3840 bytes @ 24 kHz s16le)
                        mergedPcm.write(ByteArray(3840))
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
            sendTtsToEsp32(sessionId, processedPcm24k)
            if (deferredPlayAction != null) {
                // Wait until the short "<song> song playing." announcement finishes before launching the song!
                val speakWaitMs = ((processedPcm24k.size.toLong() * 1000L) / 48_000L).coerceIn(1_200L, 4_500L) + 1_200L
                delay(speakWaitMs)
                deviceActionExecutor.execute(deferredPlayAction!!)
            }
            scheduleMusicResume(processedPcm24k.size)
        } else {
            deferredPlayAction?.let { deviceActionExecutor.execute(it) }
            resumeMusicIfDucked()
        }
        _uiState.value = _uiState.value.copy(phase = NashaRelayUiState.Phase.CONNECTED)
    }

    private suspend fun sendTtsToEsp32(sessionId: String, pcm24kLe: ByteArray) {
        if (trySendLanTtsPcm24k(pcm24kLe)) {
            httpsTtsSkipUntilMs = 0L
            return
        }
        // Cache clip briefly so ESP32 can request instant WSS fallback if HTTPS GET fails on its hotspot
        synchronized(pendingTtsClips) {
            pendingTtsClips[sessionId] = pcm24kLe
        }
        val skipHttps = System.currentTimeMillis() < httpsTtsSkipUntilMs
        if (!skipHttps) {
            val adpcmBytes = com.lovebot.connect.audio.AudioStreamProtocol.encodeImaAdpcm(pcm24kLe)
            val useAdpcm = adpcmBytes.isNotEmpty() && adpcmBytes.size < pcm24kLe.size
            val uploadBytes = if (useAdpcm) adpcmBytes else pcm24kLe
            val remoteUrl = connectionManager.uploadTtsClip(sessionId, uploadBytes)
            if (remoteUrl != null) {
                Log.i(
                    "NashaRelayService",
                    "Remote HTTPS TTS ready -> $remoteUrl (${uploadBytes.size} B ${if (useAdpcm) "IMA-ADPCM" else "PCM16"}, orig ${pcm24kLe.size} B)"
                )
                connectionManager.sendControl(
                    type = "tts_ready",
                    sessionId = sessionId,
                    extras = mapOf(
                        "url" to remoteUrl,
                        "bytes" to uploadBytes.size,
                        "codec" to if (useAdpcm) "ima_adpcm" else "pcm16",
                        "sampleRate" to NashaRelayProtocol.TTS_SAMPLE_RATE_HZ
                    )
                )
                return
            }
        }
        synchronized(pendingTtsClips) {
            pendingTtsClips.remove(sessionId)
        }
        Log.i(
            "NashaRelayService",
            if (skipHttps) "HTTPS TTS recently failed — streaming directly via Cloudflare WSS binary frames"
            else "LAN + HTTPS /v1/tts unavailable — falling back to Cloudflare WSS binary frames"
        )
        streamTtsOverWss(sessionId, pcm24kLe)
    }

    private suspend fun streamTtsOverWss(sessionId: String, pcm24kLe: ByteArray) {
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
            pcm24kLe = pcm24kLe,
            isLastChunkOfUtterance = true,
            sendBinary = { frame -> connectionManager.sendAudioFrame(frame) }
        )
        connectionManager.sendControl("tts_end", sessionId)
    }

    private fun scheduleMusicResume(pcmBytes: Int) {
        if (!pendingMusicDuck) return
        delayedResumeJob?.cancel()
        val durationMs = ((pcmBytes.toLong() * 1000L) / 48_000L).coerceIn(1_200L, 60_000L) + 1_500L
        delayedResumeJob = scope.launch {
            delay(durationMs)
            resumeMusicIfDucked()
        }
    }

    private fun trySendLanTtsPcm24k(pcm24kLe: ByteArray): Boolean {
        val telemetryIp = _uiState.value.telemetry.ip.trim()
        val rawIp = telemetryIp.takeIf { it.isNotBlank() && it != "0.0.0.0" }
            ?: getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                .getString("esp_ip_address", "")?.trim().orEmpty()
                .ifBlank { lovebotPrefs.getString("esp32_display_host", "")?.trim().orEmpty() }
        val cleanIp = rawIp.removePrefix("http://").removePrefix("https://").trimEnd('/')
        if (cleanIp.isEmpty() || cleanIp == "0.0.0.0") return false
        return try {
            val req = Request.Builder()
                .url("http://$cleanIp/audio/tts")
                .post(pcm24kLe.toRequestBody("application/octet-stream".toMediaType()))
                .header("X-Sample-Rate", NashaRelayProtocol.TTS_SAMPLE_RATE_HZ.toString())
                .build()
            val t0 = System.currentTimeMillis()
            lanTtsHttp.newCall(req).execute().use { resp ->
                val ok = resp.isSuccessful
                Log.i(
                    "NashaRelayService",
                    "LAN /audio/tts -> $cleanIp HTTP ${resp.code} (${pcm24kLe.size} B in ${System.currentTimeMillis() - t0} ms)"
                )
                ok
            }
        } catch (e: Exception) {
            Log.w("NashaRelayService", "LAN /audio/tts skipped ($cleanIp): ${e.message}")
            false
        }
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
        connectionManager.sendControl("phone_status", extras = LoveBotDashboardSync.buildPhoneStatus(applicationContext))
        connectionManager.sendControl("planner_sync", extras = LoveBotDashboardSync.buildPlannerSync(applicationContext))
        scope.launch {
            LoveBotDashboardSync.fetchOpenMeteoEnv(applicationContext)?.let { env ->
                connectionManager.sendControl("env_sync", extras = env)
            }
        }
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
        if (wavBytes.size > 44) {
            var sumSq = 0.0
            var peak = 0
            val samples = (wavBytes.size - 44) / 2
            var i = 44
            while (i + 1 < wavBytes.size) {
                val lo = wavBytes[i].toInt() and 0xFF
                val hi = wavBytes[i + 1].toInt()
                val s = ((hi shl 8) or lo).toShort().toInt()
                val av = kotlin.math.abs(s)
                if (av > peak) peak = av
                sumSq += s.toDouble() * s.toDouble()
                i += 2
            }
            val rms = if (samples > 0) kotlin.math.sqrt(sumSq / samples) else 0.0
            Log.i("NashaRelayService", "Pre-STT WAV: ${wavBytes.size} B (~${samples * 1000 / 16000} ms) rms=${rms.toInt()} peak=$peak")
        }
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

    private fun shouldAnnounceReminder(id: String): Boolean {
        if (id.isBlank()) return true
        val now = System.currentTimeMillis()
        val prev = recentlyAnnouncedReminders[id]
        if (prev != null && now - prev < REMINDER_DEDUPE_WINDOW_MS) return false
        recentlyAnnouncedReminders[id] = now
        // Prune expired entries opportunistically
        recentlyAnnouncedReminders.entries.removeIf { now - it.value >= REMINDER_DEDUPE_WINDOW_MS }
        return true
    }

    private fun announceReminderFiredInternal(
        id: String,
        title: String,
        time: String,
        @Suppress("UNUSED_PARAMETER") includeChime: Boolean,
        @Suppress("UNUSED_PARAMETER") leadInSilenceMs: Int = 0
    ) {
        if (!shouldAnnounceReminder(id)) return
        if (!lovebotPrefs.getBoolean("notifications_enabled", true) ||
            !lovebotPrefs.getBoolean("reminder_alerts", true)
        ) {
            return
        }
        // Trigger ESP32 reminder alarm (loops the active notification tune with a STOP button).
        // Do NOT speak the reminder text via TTS.
        if (_uiState.value.peerOnline) {
            val (toneName, customId) = LoveBotNotificationManager.getCategoryTone(
                lovebotPrefs,
                LoveBotNotificationManager.CAT_REMINDER
            )
            val volPct = (lovebotPrefs.getFloat("notification_tone_volume", 0.85f).coerceIn(0f, 1f) * 100f).toInt()
            connectionManager.sendControl(
                "reminder_fired",
                extras = mapOf(
                    "id" to id,
                    "title" to title,
                    "time" to time,
                    "tonePreset" to toneName,
                    "customToneId" to customId,
                    "volume" to volPct
                )
            )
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

        private const val REMINDER_DEDUPE_WINDOW_MS = 60_000L

        @Volatile
        private var instance: NashaRelayService? = null

        private val recentlyAnnouncedReminders = java.util.concurrent.ConcurrentHashMap<String, Long>()

        private val _uiState = MutableStateFlow(NashaRelayUiState())
        val uiState: StateFlow<NashaRelayUiState> = _uiState.asStateFlow()

        private val _animControlEvents = MutableSharedFlow<JSONObject>(extraBufferCapacity = 64)
        val animControlEvents: SharedFlow<JSONObject> = _animControlEvents.asSharedFlow()

        fun sendAnimControl(action: String, extras: Map<String, Any?> = emptyMap()): Boolean =
            instance?.connectionManager?.sendControl(
                "anim_control",
                extras = mapOf("action" to action) + extras
            ) ?: false

        fun sendAnimPacket(packet: ByteArray): Boolean =
            instance?.connectionManager?.sendRawBinary(packet) ?: false

        fun isPeerOnline(): Boolean = _uiState.value.peerOnline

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

        fun sendDeviceCommand(command: String, extras: Map<String, Any?> = emptyMap()): Boolean {
            val svc = instance
            // Optimistically update local dashboard telemetry so sliders/toggles never snap back
            when (command) {
                "set_volume" -> (extras["volume"] as? Number)?.toInt()?.coerceIn(0, 100)?.let { pct ->
                    _uiState.value = _uiState.value.copy(
                        telemetry = _uiState.value.telemetry.copy(volume = pct)
                    )
                }
                "set_mute" -> (extras["muted"] as? Boolean)?.let { muted ->
                    _uiState.value = _uiState.value.copy(
                        telemetry = _uiState.value.telemetry.copy(muted = muted)
                    )
                }
                "set_brightness" -> (extras["brightness"] as? Number)?.toInt()?.coerceIn(10, 100)?.let { pct ->
                    _uiState.value = _uiState.value.copy(
                        telemetry = _uiState.value.telemetry.copy(brightness = pct)
                    )
                }
            }

            val relaySent = svc?.connectionManager?.sendControl(
                "device_command",
                extras = mapOf("command" to command) + extras
            ) ?: false

            // Also send volume/tone-volume/mute/stop directly over LAN HTTP /control when bot IP is known
            val lanDispatched = if (command == "set_volume" || command == "set_tone_volume" || command == "set_mute" || command == "stop_audio") {
                val ip = _uiState.value.telemetry.ip.takeIf { it.isNotBlank() && it != "0.0.0.0" }
                    ?: svc?.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                        ?.getString("esp_ip_address", null)
                        ?.takeIf { it.isNotBlank() && it != "0.0.0.0" }
                if (!ip.isNullOrBlank()) {
                    val payload = JSONObject().apply {
                        when (command) {
                            "set_volume" -> (extras["volume"] as? Number)?.toInt()?.coerceIn(0, 100)?.let { put("volume", it) }
                            "set_tone_volume" -> (extras["volume"] as? Number)?.toInt()?.coerceIn(0, 100)?.let { put("toneVolume", it) }
                            "set_mute" -> (extras["muted"] as? Boolean)?.let { put("muted", it) }
                            "stop_audio" -> put("action", "stop")
                        }
                    }.toString()
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        runCatching {
                            val url = java.net.URL("http://$ip/control")
                            val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                                requestMethod = "POST"
                                connectTimeout = 1500
                                readTimeout = 1500
                                doOutput = true
                                setRequestProperty("Content-Type", "application/json")
                                setRequestProperty("Connection", "close")
                            }
                            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                            conn.responseCode
                            conn.disconnect()
                        }
                    }
                    true
                } else {
                    false
                }
            } else {
                false
            }
            return relaySent || lanDispatched
        }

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

        fun sendNotificationAlert(
            title: String,
            body: String,
            urgent: Boolean = false,
            category: String = ""
        ): Boolean {
            val svc = instance ?: return false
            val prefs = svc.lovebotPrefs
            val (toneName, customId) = LoveBotNotificationManager.getCategoryTone(prefs, category)
            return svc.connectionManager.sendControl(
                "notification_alert",
                extras = buildMap {
                    put("title", title.take(64))
                    put("body", body.take(180))
                    put("urgent", urgent)
                    if (category.isNotBlank()) put("category", category)
                    put("tonePreset", toneName)
                    put("customToneId", customId)
                    put("volume", (prefs.getFloat("notification_tone_volume", 0.85f) * 100f).toInt().coerceIn(0, 100))
                }
            )
        }

        fun syncRemindersNow(): Boolean {
            val svc = instance ?: return false
            svc.pushRemindersSyncInternal()
            _uiState.value = _uiState.value.copy(lastSyncMs = System.currentTimeMillis())
            return true
        }

        fun syncPlannerNow(): Boolean {
            val svc = instance ?: return false
            svc.scope.launch {
                svc.connectionManager.sendControl(
                    "planner_sync",
                    extras = LoveBotDashboardSync.buildPlannerSync(svc.applicationContext)
                )
            }
            return true
        }

        fun syncChatHistoryNow(): Boolean {
            val svc = instance ?: return false
            svc.pushChatHistorySyncInternal()
            _uiState.value = _uiState.value.copy(lastSyncMs = System.currentTimeMillis())
            return true
        }

        fun sendReminderFired(id: String, title: String, time: String): Boolean {
            val svc = instance ?: return false
            val prefs = svc.lovebotPrefs
            return svc.connectionManager.sendControl(
                "reminder_fired",
                extras = mapOf(
                    "id" to id,
                    "title" to title.take(80),
                    "time" to time,
                    "tonePreset" to (prefs.getString("notification_tone_name", "LoveBot Chime") ?: "LoveBot Chime"),
                    "customToneId" to (prefs.getString("notification_custom_tone_id", "") ?: ""),
                    "volume" to (prefs.getFloat("notification_tone_volume", 0.85f) * 100f).toInt().coerceIn(0, 100)
                )
            )
        }

        /**
         * Announces a finished reminder with the matching notification tone + spoken reminder:
         *  - When ESP32-S3 is online over relay: triggers bot screen + matching chime and streams
         *    spoken `"Reminder: <title>"` via Kokoro TTS to the bot speaker.
         *  - When offline: falls back to speaking on the phone speaker via [LoveBotAppTts].
         */
        fun announceReminderFired(context: Context, id: String, title: String, time: String) {
            val svc = instance
            if (svc != null && _uiState.value.peerOnline) {
                sendReminderFired(id, title, time)
                svc.announceReminderFiredInternal(
                    id = id,
                    title = title,
                    time = time,
                    includeChime = false,
                    leadInSilenceMs = 450
                )
                return
            }

            val prefs = context.getSharedPreferences("lovebot_preferences", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("notifications_enabled", true) ||
                !prefs.getBoolean("reminder_alerts", true)
            ) {
                return
            }
            val now = System.currentTimeMillis()
            if (id.isNotBlank()) {
                val prev = recentlyAnnouncedReminders[id]
                if (prev != null && now - prev < REMINDER_DEDUPE_WINDOW_MS) return
                recentlyAnnouncedReminders[id] = now
            }
            LoveBotAppTts.getInstance(context).speakWithCurrentSettings(
                text = "Reminder: $title",
                customPreferences = prefs
            )
        }

        fun sendWifiProvision(ssid: String, password: String): Boolean =
            instance?.connectionManager?.sendControl(
                "wifi_provision",
                extras = mapOf("ssid" to ssid.trim(), "password" to password)
            ) ?: false

        @Volatile
        private var lastMediaPlayTrack: String = ""
        @Volatile
        private var lastMediaPlayMs: Long = 0L

        private fun markMediaPlaySent(track: String) {
            lastMediaPlayTrack = track.trim()
            lastMediaPlayMs = System.currentTimeMillis()
        }

        fun sendMediaControl(action: String, track: String = "", artist: String = ""): Boolean {
            if (action == "play") {
                val now = System.currentTimeMillis()
                val key = track.trim()
                if (key.isNotEmpty() && key == lastMediaPlayTrack && (now - lastMediaPlayMs) < 3_000L) {
                    return true
                }
                markMediaPlaySent(key)
            }
            return instance?.connectionManager?.sendControl(
                "media_control",
                extras = mapOf(
                    "action" to action,
                    "track" to track.take(140),
                    "artist" to artist.take(60)
                )
            ) ?: false
        }

        internal sealed class LocalQuickAction {
            data object Pause : LocalQuickAction()
            data object Resume : LocalQuickAction()
            data object Next : LocalQuickAction()
            data object Previous : LocalQuickAction()
            data object Mute : LocalQuickAction()
            data object Unmute : LocalQuickAction()
            data class VolumeDelta(val delta: Int) : LocalQuickAction()
            data class VolumeSet(val percent: Int) : LocalQuickAction()
        }

        internal fun parseLocalQuickAction(transcript: String): LocalQuickAction? {
            val cleaned = transcript.trim()
                .replace(
                    Regex("^(?:(?:hey|hi|hello|ok|okay|yo|wake\\s+up)\\s+)?(?:nasha|lovebot)[,\\s]+", RegexOption.IGNORE_CASE),
                    ""
                )
                .replace(Regex("^(?:please\\s+|can\\s+you\\s+|could\\s+you\\s+)+", RegexOption.IGNORE_CASE), "")
                .trim()
                .trimEnd('.', '!', '?')
                .replace(Regex("\\s+please$", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .lowercase()

            if (cleaned.isEmpty()) return null

            if (Regex("^(?:pause(?:\\s+(?:the\\s+)?(?:song|music|track|video|youtube|audio|playback))?|play\\s+pause|stop\\s+(?:the\\s+)?(?:song|music|track|video|youtube|playback))$").matches(cleaned)) {
                return LocalQuickAction.Pause
            }
            if (Regex("^(?:resume(?:\\s+(?:the\\s+)?(?:song|music|track|video|youtube|audio|playback))?|unpause|continue(?:\\s+playing)?|keep\\s+playing|play\\s+resume)$").matches(cleaned)) {
                return LocalQuickAction.Resume
            }
            if (Regex("^(?:(?:play\\s+)?next(?:\\s+(?:song|track|music|video))?|skip(?:\\s+(?:this\\s+|the\\s+)?(?:song|track|music|video))?)$").matches(cleaned)) {
                return LocalQuickAction.Next
            }
            if (Regex("^(?:(?:play\\s+)?(?:previous|prev)(?:\\s+(?:song|track|music|video))?|last\\s+song|go\\s+back(?:\\s+(?:a\\s+)?(?:song|track))?)$").matches(cleaned)) {
                return LocalQuickAction.Previous
            }
            if (Regex("^(?:mute(?:\\s+(?:the\\s+)?(?:speaker|volume|audio|sound|bot))?|quiet|silence)$").matches(cleaned)) {
                return LocalQuickAction.Mute
            }
            if (Regex("^(?:unmute(?:\\s+(?:the\\s+)?(?:speaker|volume|audio|sound|bot))?|turn\\s+(?:on|back\\s+on)\\s+(?:the\\s+)?sound)$").matches(cleaned)) {
                return LocalQuickAction.Unmute
            }
            if (Regex("^(?:volume\\s+up|turn\\s+(?:up\\s+(?:the\\s+)?volume|(?:the\\s+)?volume\\s+up)|increase\\s+(?:the\\s+)?volume|raise\\s+(?:the\\s+)?volume|louder|make\\s+it\\s+louder)$").matches(cleaned)) {
                return LocalQuickAction.VolumeDelta(15)
            }
            if (Regex("^(?:volume\\s+down|turn\\s+(?:down\\s+(?:the\\s+)?volume|(?:the\\s+)?volume\\s+down)|decrease\\s+(?:the\\s+)?volume|lower\\s+(?:the\\s+)?volume|quieter|softer|make\\s+it\\s+quieter)$").matches(cleaned)) {
                return LocalQuickAction.VolumeDelta(-15)
            }
            if (Regex("^(?:max(?:imum)?\\s+volume|full\\s+volume|volume\\s+(?:to\\s+)?(?:max|full))$").matches(cleaned)) {
                return LocalQuickAction.VolumeSet(100)
            }
            val volPctMatch = Regex("^(?:set\\s+(?:the\\s+)?volume\\s+(?:to\\s+)?|volume\\s+(?:to\\s+)?)(\\d{1,3})(?:\\s*(?:%|percent))?$").find(cleaned)
            if (volPctMatch != null) {
                val pct = volPctMatch.groupValues[1].toIntOrNull()
                if (pct != null && pct in 0..100) {
                    return LocalQuickAction.VolumeSet(pct)
                }
            }
            return null
        }

        internal fun parseLocalMusicCommand(transcript: String): String? {
            val cleaned = transcript.trim()
                .replace(
                    Regex("^(?:(?:hey|hi|hello|ok|okay|yo|wake\\s+up)\\s+)?(?:nasha|lovebot)[,\\s]+", RegexOption.IGNORE_CASE),
                    ""
                )
                .replace(Regex("^(?:please\\s+|can\\s+you\\s+|could\\s+you\\s+)+", RegexOption.IGNORE_CASE), "")
                .trim()
                .trimEnd('.', '!', '?')
                .replace(Regex("\\s+please$", RegexOption.IGNORE_CASE), "")
                .trim()

            // Bare music requests -> return empty string sentinel to ask user which song to play
            val bareSongRegex = Regex(
                "^(?:play|put\\s+on|start)\\s+(?:a\\s+|some\\s+|any\\s+|the\\s+)?(?:song|songs|music|track|tune|something)(?:\\s+(?:on|in|from)\\s+youtube(?:\\s+music)?)?$",
                RegexOption.IGNORE_CASE
            )
            if (bareSongRegex.matches(cleaned)) {
                return ""
            }

            // Direct "play <song/artist/genre>" requests (keep exact previous YouTube auto-play flow)
            val playRegex = Regex("^(?:play|put\\s+on)\\s+(.+)$", RegexOption.IGNORE_CASE)
            val m = playRegex.find(cleaned)
            if (m != null) {
                var query = m.groupValues[1]
                    .replace(Regex("\\s+(?:on|in|from)\\s+youtube(?:\\s+music)?$", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("^(?:the\\s+)?song\\s+", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("^(?:a|an|the|some)\\s+", RegexOption.IGNORE_CASE), "")
                    .trim()
                query = query
                    .replace(Regex("\\s+(?:song|track|music|tune)$", RegexOption.IGNORE_CASE), "")
                    .trim()
                if (query.isNotEmpty() && !query.equals("pause", true) && !query.equals("resume", true)) {
                    return query
                }
            }
            return null
        }

        private fun cleanSpokenSongName(raw: String): String {
            var s = raw
                .substringBefore('|')
                .substringBefore("//")
                .replace(Regex("\\((?:official|lyrics?|audio|video|hd|4k)[^)]*\\)", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\[(?:official|lyrics?|audio|video|hd|4k)[^\\]]*\\]", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\.mp3$", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+"), " ")
                .trim(' ', '-', '_', ':')
            if (s.length > 48) s = s.substring(0, 48).trimEnd()
            return s.ifBlank { "Your" }
        }

        fun sendMediaControlFull(
            action: String,
            track: String,
            artist: String,
            album: String,
            positionSec: Long,
            durationSec: Long,
            albumArtB64: String? = null
        ): Boolean {
            if (action == "play") {
                markMediaPlaySent(track)
            }
            val extras = buildMap<String, Any> {
                put("action", action)
                put("track", track.take(140))
                put("artist", artist.take(60))
                put("album", album.take(40))
                put("positionSec", positionSec.coerceAtLeast(0L))
                put("durationSec", durationSec.coerceAtLeast(0L))
                if (!albumArtB64.isNullOrBlank()) {
                    put("albumArtB64", albumArtB64)
                }
            }
            return instance?.connectionManager?.sendControl("media_control", extras = extras) ?: false
        }

        /**
         * Sends a native 118x118 JPEG thumbnail in its own compact control frame so metadata
         * never bloats alongside base64. Retries once if the WebSocket queue was busy.
         */
        fun sendAlbumArtB64(track: String, b64: String): Boolean {
            if (b64.isBlank()) return false
            val extras = mapOf<String, Any>(
                "action" to "art",
                "track" to track.take(140),
                "albumArtB64" to b64
            )
            val svc = instance ?: return false
            if (svc.connectionManager.sendControl("media_control", extras = extras)) return true
            svc.scope.launch {
                delay(350L)
                svc.connectionManager.sendControl("media_control", extras = extras)
            }
            return false
        }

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
                svc.sendTtsToEsp32(sid, processed)
            }
            return true
        }
    }
}
