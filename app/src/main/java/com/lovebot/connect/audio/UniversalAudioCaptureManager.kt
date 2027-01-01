package com.lovebot.connect.audio

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

enum class AudioTransportMode(val label: String) {
    LOCAL_WIFI_UDP("Same Wi-Fi (LAN)"),
    CLOUDFLARE_RELAY("Cloudflare Relay")
}

enum class StreamingStatus(val label: String) {
    IDLE("Idle"),
    STARTING("Connecting Relay..."),
    STREAMING("Streaming Audio"),
    RECONNECTING("Reconnecting Relay..."),
    UNSUPPORTED_APP("Source Silent / Restricted"),
    ERROR("Error"),
    STOPPED("Stopped")
}

data class AudioStreamingState(
    val transportMode: AudioTransportMode = AudioTransportMode.LOCAL_WIFI_UDP,
    val relayEndpointUrl: String = CloudflareAudioRelayClient.DEFAULT_BASE_URL,
    val pairedDevices: List<PairedLoveBotDevice> = emptyList(),
    val selectedDeviceId: String = "",
    val selectedDeviceIds: Set<String> = emptySet(),
    val pairingCodeInput: String = "",
    val isPairingBusy: Boolean = false,
    val relayConnected: Boolean = false,
    val receiverConnected: Boolean = false,
    val activeSessionId: String? = null,
    val packetDurationMs: Int = AudioStreamProtocol.DEFAULT_RELAY_PACKET_MS,
    val espHost: String = "192.168.4.1",
    val sampleRateHz: Int = AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE,
    val recordAudioGranted: Boolean = false,
    val projectionConsentGranted: Boolean = false,
    val isPlaybackCaptureSupportedOs: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
    val streamingStatus: StreamingStatus = StreamingStatus.IDLE,
    val wifiStatus: WifiConnectionStatus = WifiConnectionStatus.DISCONNECTED,
    val activeSourceApp: String = "Any compatible Android app",
    val isExternalPlaybackActive: Boolean = false,
    val loveBotReceiving: Boolean = false,
    val loveBotPlaying: Boolean = false,
    val bufferFillPct: Int = 0,
    val packetsSent: Long = 0L,
    val packetsDropped: Long = 0L,
    val espUnderruns: Long = 0L,
    val sessionElapsedSec: Long = 0L,
    val maxDurationSec: Int = 1800,
    val dailyRemainingSec: Int = 14400,
    val reconnectAttempt: Int = 0,
    val quotaExceeded: Boolean = false,
    val audioLevelNorm: Float = 0f,
    val statusMessage: String = "Same-network streaming: put phone and LoveBot on the same Wi-Fi, then Start Streaming. Cloudflare Relay is optional for different networks.",
    val errorMessage: String? = null,
    val unsupportedWarning: String? = null
) {
    val selectedDevices: List<PairedLoveBotDevice>
        get() = pairedDevices.filter { it.deviceId in selectedDeviceIds }

    val selectedDevice: PairedLoveBotDevice?
        get() = selectedDevices.firstOrNull()
            ?: pairedDevices.firstOrNull { it.deviceId == selectedDeviceId }
            ?: pairedDevices.firstOrNull()

    val isStreamingActive: Boolean
        get() = streamingStatus == StreamingStatus.STARTING ||
            streamingStatus == StreamingStatus.STREAMING ||
            streamingStatus == StreamingStatus.RECONNECTING ||
            streamingStatus == StreamingStatus.UNSUPPORTED_APP
}

/**
 * Shared state & lifecycle coordinator for universal Android AudioPlaybackCapture streaming
 * via Local Wi-Fi Direct UDP (default, same network) or Cloudflare Internet Relay (optional cross-network WSS).
 */
object UniversalAudioCaptureManager {

    private const val PREF_SELECTED_DEVICE_ID = "cloudflare_relay_selected_device_id"
    private const val PREF_SELECTED_DEVICE_IDS = "cloudflare_relay_selected_device_ids"
    private const val PREF_PAIRED_DEVICES_JSON = "cloudflare_relay_paired_devices"
    private const val PREF_PACKET_DURATION_MS = "cloudflare_relay_packet_ms"
    private const val PREF_RELAY_SAMPLE_RATE = "cloudflare_relay_sample_rate"
    private const val PREF_RECEIVER_TARGETS = "stream_receiver_targets"
    private const val PREF_TRANSPORT_MODE = "audio_stream_transport_mode"

    private val _state = MutableStateFlow(AudioStreamingState())
    val state: StateFlow<AudioStreamingState> = _state.asStateFlow()

    private val managerScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
            // A background relay task must never crash the app as an uncaught
            // coroutine exception. Surface the failure in the UI state instead.
            _state.update {
                it.copy(
                    isPairingBusy = false,
                    errorMessage = throwable.message ?: "Relay request failed"
                )
            }
        }
    )

    private const val TAG = "UniversalAudioCaptureMgr"

    // Consent result stored here; the service creates the MediaProjection
    // token AFTER entering foreground with type MEDIA_PROJECTION (Android
    // 16 requires a running media-projection FGS for getMediaProjection()).
    @Volatile
    private var pendingResultCode: Int? = null

    @Volatile
    private var pendingProjectionData: Intent? = null

    private fun getAuthCredentials(context: Context): Pair<String, String> {
        val voicePrefs = context.getSharedPreferences(
            SharedPrefsVoiceSettingsProvider.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        val provider = SharedPrefsVoiceSettingsProvider(voicePrefs)
        return provider.getOrCreateProfileId() to provider.getOrCreateDeviceSecret()
    }

    private fun getRelayEndpoint(context: Context): String {
        val voicePrefs = context.getSharedPreferences(
            SharedPrefsVoiceSettingsProvider.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        val configured = voicePrefs.getString(
            SharedPrefsVoiceSettingsProvider.KEY_TTS_SERVER_URL,
            CloudflareAudioRelayClient.DEFAULT_BASE_URL
        )
        // Never send relay calls to a local/LAN TTS gateway (e.g. emulator
        // 10.0.2.2:17860) — see CloudflareAudioRelayClient.resolveRelayEndpoint.
        return CloudflareAudioRelayClient.resolveRelayEndpoint(configured)
    }

    fun syncPreferencesAndPermissions(context: Context) {
        AudioTuningStore.ensureLoaded(context)
        val prefs = context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
        val savedHost = prefs.getString(PREF_RECEIVER_TARGETS, null)
            ?.takeIf { it.isNotBlank() }
            ?: prefs.getString("esp_ip_address", null)
            ?: context.getSharedPreferences(
                SharedPrefsVoiceSettingsProvider.PREFS_NAME,
                Context.MODE_PRIVATE
            ).getString("esp32_host", "192.168.4.1")
            ?: "192.168.4.1"

        val modeName = prefs.getString(PREF_TRANSPORT_MODE, AudioTransportMode.LOCAL_WIFI_UDP.name)
        val transportMode = AudioTransportMode.entries.firstOrNull { it.name == modeName }
            ?: AudioTransportMode.LOCAL_WIFI_UDP

        // One-time migration to 16 kHz / 200 ms + 4:1 IMA-ADPCM (~64 kbps wire) so even
        // 85 kbps mobile hotspots stream smoothly without draining the 5s PSRAM buffer!
        if (!prefs.getBoolean("relay_audio_v3_16k_200ms", false)) {
            prefs.edit()
                .putInt(PREF_RELAY_SAMPLE_RATE, AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE)
                .putInt(PREF_PACKET_DURATION_MS, AudioStreamProtocol.DEFAULT_RELAY_PACKET_MS)
                .putBoolean("relay_audio_v3_16k_200ms", true)
                .apply()
        }
        // One-time migration to 24 kHz for LAN: fits each 20 ms chunk in 1 single UDP packet (960 B),
        // cutting multi-device hotspot load in half and matching ESP32-S3 native I2S rate (0 resampling!).
        if (!prefs.getBoolean("lan_audio_v1_24k", false)) {
            prefs.edit()
                .putInt(PREF_RELAY_SAMPLE_RATE, 24000)
                .putBoolean("lan_audio_v1_24k", true)
                .apply()
        }
        val savedRate = prefs.getInt(
            PREF_RELAY_SAMPLE_RATE,
            24000
        )
        val savedPacketMs = prefs.getInt(
            PREF_PACKET_DURATION_MS,
            AudioStreamProtocol.DEFAULT_RELAY_PACKET_MS
        ).coerceIn(AudioStreamProtocol.MIN_RELAY_PACKET_MS, AudioStreamProtocol.MAX_RELAY_PACKET_MS)
        val savedSelectedId = prefs.getString(PREF_SELECTED_DEVICE_ID, "") ?: ""
        val cachedDevices = loadCachedPairedDevices(prefs.getString(PREF_PAIRED_DEVICES_JSON, null))

        val hasRecordPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val endpoint = getRelayEndpoint(context)
        val savedSelectedIds = prefs.getStringSet(PREF_SELECTED_DEVICE_IDS, null)?.toSet() ?: emptySet()
        val validDeviceIds = cachedDevices.map { it.deviceId }.toSet()
        var effectiveSelectedIds = (savedSelectedIds intersect validDeviceIds) +
            (if (savedSelectedId in validDeviceIds) setOf(savedSelectedId) else emptySet())
        if (effectiveSelectedIds.isEmpty() && cachedDevices.isNotEmpty()) {
            effectiveSelectedIds = setOf(cachedDevices.first().deviceId)
        }
        val effectiveSelectedId =
            cachedDevices.firstOrNull { it.deviceId in effectiveSelectedIds }?.deviceId
                ?: when {
                    savedSelectedId.isNotBlank() && cachedDevices.any { it.deviceId == savedSelectedId } -> savedSelectedId
                    cachedDevices.isNotEmpty() -> cachedDevices.first().deviceId
                    else -> savedSelectedId
                }

        _state.update {
            it.copy(
                transportMode = transportMode,
                relayEndpointUrl = endpoint,
                pairedDevices = cachedDevices,
                selectedDeviceId = effectiveSelectedId,
                selectedDeviceIds = effectiveSelectedIds,
                packetDurationMs = savedPacketMs,
                espHost = savedHost,
                sampleRateHz = savedRate,
                recordAudioGranted = hasRecordPerm,
                isPlaybackCaptureSupportedOs = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            )
        }

        if (transportMode == AudioTransportMode.CLOUDFLARE_RELAY) {
            refreshPairedDevices(context, silent = true)
        }
    }

    fun updatePairingCodeInput(rawCode: String) {
        val clean = rawCode.uppercase().replace(Regex("[^A-Z0-9]"), "").take(6)
        _state.update { it.copy(pairingCodeInput = clean) }
    }

    fun updateTransportMode(context: Context, mode: AudioTransportMode) {
        context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_TRANSPORT_MODE, mode.name)
            .apply()
        _state.update {
            if (it.isStreamingActive) {
                it.copy(transportMode = mode, errorMessage = null)
            } else {
                it.copy(
                    transportMode = mode,
                    streamingStatus = StreamingStatus.IDLE,
                    wifiStatus = WifiConnectionStatus.DISCONNECTED,
                    quotaExceeded = false,
                    errorMessage = null,
                    statusMessage = if (mode == AudioTransportMode.LOCAL_WIFI_UDP) {
                        "Ready for Same Wi-Fi (LAN). Enter receiver IP (use :8889 for Mobile 2) and tap Start Streaming."
                    } else {
                        "Ready for Cloudflare Audio Relay."
                    }
                )
            }
        }
        if (mode == AudioTransportMode.CLOUDFLARE_RELAY) {
            refreshPairedDevices(context, silent = true)
        }
    }

    @Volatile
    private var lastAutoProbeMs: Long = 0L

    private val autoProbeInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }

    /**
     * Auto-detects whether the ESP32-S3 is reachable directly on the same LAN or phone hotspot
     * (`GET http://<ip>/status`) vs only across networks, selects `LOCAL_WIFI_UDP` or
     * `CLOUDFLARE_RELAY`, and hot-swaps the active streaming service without re-prompting.
     */
    suspend fun detectAndApplyBestTransport(
        context: Context,
        liveIp: String? = null
    ): AudioTransportMode = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
        val rawTargets = prefs.getString(PREF_RECEIVER_TARGETS, null)?.trim()
            ?.takeIf { it.isNotBlank() && it != "0.0.0.0" && it != "192.168.4.1" }
            ?: liveIp?.trim()?.takeIf { it.isNotBlank() && it != "0.0.0.0" && it != "192.168.4.1" }
            ?: prefs.getString("esp_ip_address", null)?.trim()
                ?.takeIf { it.isNotBlank() && it != "0.0.0.0" && it != "192.168.4.1" }
        val targetList = rawTargets
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() && it != "0.0.0.0" && it != "192.168.4.1" }
            .orEmpty()

        fun splitHostPort(target: String): Pair<String, Int> {
            val clean = target.removePrefix("http://").removePrefix("https://").substringBefore('/').trim()
            val idx = clean.lastIndexOf(':')
            return if (idx > 0) {
                val p = clean.substring(idx + 1).toIntOrNull() ?: AudioStreamProtocol.DEFAULT_HTTP_PORT
                clean.substring(0, idx).trim() to p
            } else {
                clean to AudioStreamProtocol.DEFAULT_HTTP_PORT
            }
        }

        fun probeTarget(target: String, net: android.net.Network?): Boolean {
            return try {
                val (host, port) = splitHostPort(target)
                if (host.isBlank()) return false
                val path = if (port == 8889) "/audio/stream/status" else "/status"
                val url = java.net.URL("http://$host:$port$path")
                val conn = (if (net != null) net.openConnection(url) else url.openConnection())
                    as java.net.HttpURLConnection
                conn.connectTimeout = 1200
                conn.readTimeout = 1200
                conn.requestMethod = "GET"
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            } catch (_: Exception) {
                false
            }
        }

        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager
        @Suppress("DEPRECATION")
        val wifiNet = cm?.allNetworks?.firstOrNull { net ->
            cm.getNetworkCapabilities(net)
                ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        }

        val lanReachable = targetList.any { target ->
            val (host, _) = splitHostPort(target)
            when {
                wifiNet != null && probeTarget(target, wifiNet) -> true
                // Fallback for mobile-hotspot mode where the phone itself is the AP (no TRANSPORT_WIFI network).
                isPrivateIpv4(host) && probeTarget(target, null) -> true
                else -> false
            }
        }

        val prevMode = _state.value.transportMode
        // Never overwrite the user's editable Transmitter Receiver IP(s) field from background probes.
        val mode = if (lanReachable) {
            AudioTransportMode.LOCAL_WIFI_UDP
        } else {
            AudioTransportMode.CLOUDFLARE_RELAY
        }
        val cur = _state.value
        val serviceActive = cur.streamingStatus == StreamingStatus.STARTING ||
            cur.streamingStatus == StreamingStatus.STREAMING ||
            cur.streamingStatus == StreamingStatus.RECONNECTING ||
            cur.streamingStatus == StreamingStatus.UNSUPPORTED_APP
        // Never overwrite an active multi-target/Mobile-2 LAN session with Cloudflare automatically
        if (serviceActive && prevMode == AudioTransportMode.LOCAL_WIFI_UDP && mode == AudioTransportMode.CLOUDFLARE_RELAY &&
            targetList.any { it.contains(":8889") }
        ) {
            Log.i(TAG, "Auto transport: keeping LOCAL_WIFI_UDP for Mobile 2 target(s)=$rawTargets")
            return@withContext AudioTransportMode.LOCAL_WIFI_UDP
        }
        if (!serviceActive || mode != prevMode) {
            updateTransportMode(context, mode)
        }
        Log.i(TAG, "Auto transport -> ${mode.name} (prev=${prevMode.name}, targets=${rawTargets ?: "none"}, lan=$lanReachable)")
        if (serviceActive && mode != prevMode) {
            dispatchSwitchTransport(context.applicationContext, mode, rawTargets ?: cur.espHost)
        }
        mode
    }

    fun autoSwitchTransportIfNeeded(
        context: Context,
        liveIp: String? = null,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastAutoProbeMs) < 10_000L) return
        if (!autoProbeInFlight.compareAndSet(false, true)) return
        lastAutoProbeMs = now
        val appCtx = context.applicationContext
        managerScope.launch {
            try {
                detectAndApplyBestTransport(appCtx, liveIp)
            } finally {
                autoProbeInFlight.set(false)
            }
        }
    }

    private fun dispatchSwitchTransport(
        context: Context,
        mode: AudioTransportMode,
        localHost: String
    ) {
        val intent = Intent(context, UniversalAudioCaptureService::class.java).apply {
            action = UniversalAudioCaptureService.ACTION_SWITCH_TRANSPORT
            putExtra(UniversalAudioCaptureService.EXTRA_TRANSPORT_MODE, mode.name)
            putExtra(UniversalAudioCaptureService.EXTRA_HOST, localHost)
        }
        try {
            context.startService(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Hot-switch transport dispatch failed: ${e.message}")
        }
    }

    fun updateEspHost(context: Context, host: String) {
        // Store the Transmitter's editable Receiver IP(s) list separately from Nasha's auto-detected
        // esp_ip_address so telemetry ticks never erase a typed Mobile 2 (vivo) IP.
        context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_RECEIVER_TARGETS, host)
            .apply()
        _state.update { it.copy(espHost = host) }
    }

    fun updateSampleRate(context: Context, sampleRateHz: Int) {
        context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
            .edit()
            .putInt(PREF_RELAY_SAMPLE_RATE, sampleRateHz)
            .apply()
        _state.update { it.copy(sampleRateHz = sampleRateHz) }
    }

    fun updatePacketDurationMs(context: Context, packetMs: Int) {
        val clamped = packetMs.coerceIn(
            AudioStreamProtocol.MIN_RELAY_PACKET_MS,
            AudioStreamProtocol.MAX_RELAY_PACKET_MS
        )
        context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
            .edit()
            .putInt(PREF_PACKET_DURATION_MS, clamped)
            .apply()
        _state.update { it.copy(packetDurationMs = clamped) }
    }

    fun selectDevice(context: Context, deviceId: String) {
        persistDeviceSelection(context, setOf(deviceId))
        _state.update {
            it.copy(
                selectedDeviceId = deviceId,
                selectedDeviceIds = setOf(deviceId),
                errorMessage = null
            )
        }
    }

    /** Multi-select toggle for group streaming (keeps at least one device). */
    fun toggleDeviceSelection(context: Context, deviceId: String) {
        val current = _state.value.selectedDeviceIds
        val next = if (deviceId in current) {
            if (current.size <= 1) current else current - deviceId
        } else {
            current + deviceId
        }
        persistDeviceSelection(context, next)
        _state.update {
            val primary = it.pairedDevices.firstOrNull { d -> d.deviceId in next }?.deviceId
                ?: it.selectedDeviceId
            it.copy(
                selectedDeviceIds = next,
                selectedDeviceId = primary,
                errorMessage = null
            )
        }
    }

    private fun persistDeviceSelection(context: Context, selectedIds: Set<String>) {
        context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
            .edit()
            .putStringSet(PREF_SELECTED_DEVICE_IDS, selectedIds)
            .putString(PREF_SELECTED_DEVICE_ID, selectedIds.firstOrNull() ?: "")
            .apply()
    }

    fun pairDevice(context: Context, code: String, onDone: (Boolean, String) -> Unit = { _, _ -> }) {
        val cleanCode = code.uppercase().replace(Regex("[^A-Z0-9]"), "").trim()
        if (cleanCode.length != 6) {
            val msg = "Enter the 6-character pairing code displayed on LoveBot."
            _state.update { it.copy(errorMessage = msg) }
            onDone(false, msg)
            return
        }

        _state.update { it.copy(isPairingBusy = true, errorMessage = null) }
        val (profileId, deviceSecret) = getAuthCredentials(context)
        val endpoint = getRelayEndpoint(context)
        val client = CloudflareAudioRelayClient(baseUrl = endpoint)

        managerScope.launch {
            when (val res = client.pairWithCode(profileId, deviceSecret, cleanCode)) {
                is RelayApiResult.Success -> {
                    val paired = res.data
                    val updatedList = buildList {
                        add(paired)
                        addAll(_state.value.pairedDevices.filterNot { it.deviceId == paired.deviceId })
                    }
                    val nextSelectedIds = _state.value.selectedDeviceIds + paired.deviceId
                    persistPairedDevices(context, updatedList, paired.deviceId, nextSelectedIds)
                    _state.update {
                        it.copy(
                            isPairingBusy = false,
                            pairedDevices = updatedList,
                            selectedDeviceId = paired.deviceId,
                            selectedDeviceIds = nextSelectedIds,
                            pairingCodeInput = "",
                            receiverConnected = paired.receiverOnline,
                            statusMessage = "Paired with ${paired.deviceName}! Ready to stream from any network.",
                            errorMessage = null
                        )
                    }
                    // UI callbacks (Toast) MUST run on the main thread: calling
                    // them from Dispatchers.IO throws (no Looper) and, as an
                    // uncaught coroutine exception, closed the whole app.
                    withContext(Dispatchers.Main) { onDone(true, "Paired with ${paired.deviceName}") }
                }
                is RelayApiResult.Error -> {
                    _state.update {
                        it.copy(
                            isPairingBusy = false,
                            errorMessage = res.message
                        )
                    }
                    withContext(Dispatchers.Main) { onDone(false, res.message) }
                }
            }
        }
    }

    fun refreshPairedDevices(context: Context, silent: Boolean = false) {
        if (!silent) {
            _state.update { it.copy(isPairingBusy = true, errorMessage = null) }
        }
        val (profileId, deviceSecret) = getAuthCredentials(context)
        val endpoint = getRelayEndpoint(context)
        val client = CloudflareAudioRelayClient(baseUrl = endpoint)

        managerScope.launch {
            when (val res = client.listPairedDevices(profileId, deviceSecret)) {
                is RelayApiResult.Success -> {
                    val devices = res.data
                    val currentSelected = _state.value.selectedDeviceId
                    val nextSelected = when {
                        currentSelected.isNotBlank() && devices.any { it.deviceId == currentSelected } -> currentSelected
                        devices.isNotEmpty() -> devices.first().deviceId
                        else -> ""
                    }
                    var nextSelectedIds = _state.value.selectedDeviceIds
                        .intersect(devices.map { it.deviceId }.toSet())
                    if (nextSelectedIds.isEmpty() && nextSelected.isNotBlank()) {
                        nextSelectedIds = setOf(nextSelected)
                    }
                    persistPairedDevices(context, devices, nextSelected, nextSelectedIds)
                    _state.update {
                        val selectedDev = devices.firstOrNull { d -> d.deviceId == nextSelected }
                        it.copy(
                            isPairingBusy = false,
                            pairedDevices = devices,
                            selectedDeviceId = nextSelected,
                            selectedDeviceIds = nextSelectedIds,
                            receiverConnected = if (it.isStreamingActive) it.receiverConnected else (selectedDev?.receiverOnline == true),
                            errorMessage = if (silent) it.errorMessage else null
                        )
                    }
                }
                is RelayApiResult.Error -> {
                    if (!silent) {
                        _state.update {
                            it.copy(
                                isPairingBusy = false,
                                errorMessage = res.message
                            )
                        }
                    } else {
                        _state.update { it.copy(isPairingBusy = false) }
                    }
                }
            }
        }
    }

    fun unpairSelectedDevice(context: Context) {
        val targetId = _state.value.selectedDevice?.deviceId ?: return
        if (_state.value.isStreamingActive) {
            stopStreaming(context)
        }
        _state.update { it.copy(isPairingBusy = true, errorMessage = null) }
        val (profileId, deviceSecret) = getAuthCredentials(context)
        val endpoint = getRelayEndpoint(context)
        val client = CloudflareAudioRelayClient(baseUrl = endpoint)

        managerScope.launch {
            when (val res = client.unpairDevice(profileId, deviceSecret, targetId)) {
                is RelayApiResult.Success -> {
                    val remaining = _state.value.pairedDevices.filterNot { it.deviceId == targetId }
                    val nextId = remaining.firstOrNull()?.deviceId ?: ""
                    var nextSelectedIds = (_state.value.selectedDeviceIds - targetId)
                        .intersect(remaining.map { it.deviceId }.toSet())
                    if (nextSelectedIds.isEmpty() && nextId.isNotBlank()) {
                        nextSelectedIds = setOf(nextId)
                    }
                    persistPairedDevices(context, remaining, nextId, nextSelectedIds)
                    _state.update {
                        it.copy(
                            isPairingBusy = false,
                            pairedDevices = remaining,
                            selectedDeviceId = nextId,
                            selectedDeviceIds = nextSelectedIds,
                            receiverConnected = false,
                            statusMessage = "Unpaired LoveBot device."
                        )
                    }
                }
                is RelayApiResult.Error -> {
                    _state.update { it.copy(isPairingBusy = false, errorMessage = res.message) }
                }
            }
        }
    }

    fun setRecordAudioGranted(granted: Boolean) {
        _state.update { it.copy(recordAudioGranted = granted) }
    }

    fun startStreamingWithProjection(context: Context, resultCode: Int, data: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            _state.update {
                it.copy(
                    streamingStatus = StreamingStatus.ERROR,
                    errorMessage = "Android AudioPlaybackCapture requires Android 10 (API 29) or higher.",
                    statusMessage = "Unsupported Android version for system audio capture."
                )
            }
            return
        }

        val current = _state.value
        val deviceId = current.selectedDevice?.deviceId ?: current.selectedDeviceId
        val nashaRelayOnline = com.lovebot.connect.service.NashaRelayService.uiState.value.peerOnline
        if (current.transportMode == AudioTransportMode.CLOUDFLARE_RELAY && deviceId.isBlank() && !nashaRelayOnline) {
            _state.update {
                it.copy(
                    streamingStatus = StreamingStatus.ERROR,
                    errorMessage = "Pair your LoveBot ESP32-S3 with its 6-character code before streaming.",
                    statusMessage = "No paired LoveBot device selected."
                )
            }
            return
        }

        // Store the consent result only. The service enters foreground with
        // type MEDIA_PROJECTION first (Android 16: getMediaProjection()
        // requires a running media-projection FGS, and startForegroundService
        // has a ~5s watchdog), then creates the token there.
        pendingResultCode = resultCode
        pendingProjectionData = data

        val (profileId, deviceSecret) = getAuthCredentials(context)
        val endpoint = getRelayEndpoint(context)

        _state.update {
            it.copy(
                projectionConsentGranted = true,
                streamingStatus = StreamingStatus.STARTING,
                wifiStatus = WifiConnectionStatus.CONNECTING,
                relayConnected = false,
                quotaExceeded = false,
                errorMessage = null,
                unsupportedWarning = null,
                statusMessage = if (current.transportMode == AudioTransportMode.CLOUDFLARE_RELAY) {
                    "Connecting to Cloudflare Audio Relay..."
                } else {
                    "Initializing Android audio capture & Local Wi-Fi stream..."
                }
            )
        }

        val serviceIntent = Intent(context, UniversalAudioCaptureService::class.java).apply {
            action = UniversalAudioCaptureService.ACTION_START
            putExtra(UniversalAudioCaptureService.EXTRA_TRANSPORT_MODE, current.transportMode.name)
            putExtra(UniversalAudioCaptureService.EXTRA_RELAY_URL, endpoint)
            putExtra(UniversalAudioCaptureService.EXTRA_PROFILE_ID, profileId)
            putExtra(UniversalAudioCaptureService.EXTRA_DEVICE_SECRET, deviceSecret)
            putExtra(UniversalAudioCaptureService.EXTRA_DEVICE_ID, deviceId)
            putExtra(
                UniversalAudioCaptureService.EXTRA_DEVICE_IDS,
                ArrayList(
                    current.selectedDevices.map { it.deviceId }.ifEmpty { listOf(deviceId) }
                )
            )
            putExtra(UniversalAudioCaptureService.EXTRA_PACKET_MS, current.packetDurationMs)
            putExtra(UniversalAudioCaptureService.EXTRA_HOST, current.espHost)
            putExtra(UniversalAudioCaptureService.EXTRA_SAMPLE_RATE, current.sampleRateHz)
        }
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
            autoSwitchTransportIfNeeded(context, current.espHost, force = true)
        } catch (e: Exception) {
            // e.g. ForegroundServiceStartNotAllowedException on strict OEMs:
            // surface as a UI error instead of crashing from the consent callback.
            clearPendingProjection()
            Log.e(TAG, "startForegroundService failed", e)
            _state.update {
                it.copy(
                    projectionConsentGranted = false,
                    streamingStatus = StreamingStatus.ERROR,
                    wifiStatus = WifiConnectionStatus.DISCONNECTED,
                    errorMessage = e.message ?: "Could not start audio capture service",
                    statusMessage = "Could not start audio capture service."
                )
            }
        }
    }

    fun consumePendingProjection(): Pair<Int, Intent>? {
        val code = pendingResultCode ?: return null
        val intent = pendingProjectionData ?: return null
        pendingResultCode = null
        pendingProjectionData = null
        return code to intent
    }

    fun clearPendingProjection() {
        pendingResultCode = null
        pendingProjectionData = null
    }

    fun stopStreaming(context: Context) {
        clearPendingProjection()
        val cur = _state.value
        val stopIntent = Intent(context, UniversalAudioCaptureService::class.java).apply {
            action = UniversalAudioCaptureService.ACTION_STOP
        }
        try {
            context.startService(stopIntent)
        } catch (_: Exception) {
            // Service may not be running
        }

        if (cur.transportMode == AudioTransportMode.CLOUDFLARE_RELAY && !cur.activeSessionId.isNullOrBlank()) {
            val (profileId, deviceSecret) = getAuthCredentials(context)
            val endpoint = getRelayEndpoint(context)
            val sid = cur.activeSessionId
            managerScope.launch {
                CloudflareAudioRelayClient(baseUrl = endpoint)
                    .stopSessionRemote(profileId, deviceSecret, sid)
            }
        } else if (cur.transportMode == AudioTransportMode.LOCAL_WIFI_UDP) {
            managerScope.launch {
                WifiAudioStreamer().sendStopControlSync(cur.espHost, AudioStreamProtocol.DEFAULT_HTTP_PORT)
            }
        }

        _state.update {
            it.copy(
                projectionConsentGranted = false,
                streamingStatus = StreamingStatus.STOPPED,
                wifiStatus = WifiConnectionStatus.DISCONNECTED,
                relayConnected = false,
                activeSessionId = null,
                loveBotReceiving = false,
                loveBotPlaying = false,
                bufferFillPct = 0,
                audioLevelNorm = 0f,
                statusMessage = "Streaming stopped. Buffers cleared and LoveBot speaker silenced.",
                errorMessage = null,
                unsupportedWarning = null
            )
        }
    }

    private fun persistPairedDevices(
        context: Context,
        devices: List<PairedLoveBotDevice>,
        selectedId: String,
        selectedIds: Set<String>
    ) {
        val arr = JSONArray()
        for (d in devices) {
            arr.put(JSONObject().apply {
                put("deviceId", d.deviceId)
                put("deviceName", d.deviceName)
                put("pairedAtMs", d.pairedAtMs)
                put("lastSeenAtMs", d.lastSeenAtMs)
                put("receiverOnline", d.receiverOnline)
            })
        }
        context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_PAIRED_DEVICES_JSON, arr.toString())
            .putString(PREF_SELECTED_DEVICE_ID, selectedId)
            .putStringSet(
                PREF_SELECTED_DEVICE_IDS,
                selectedIds.intersect(devices.map { it.deviceId }.toSet())
            )
            .apply()
    }

    private fun loadCachedPairedDevices(rawJson: String?): List<PairedLoveBotDevice> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(rawJson)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("deviceId")
                    if (id.isBlank()) continue
                    add(
                        PairedLoveBotDevice(
                            deviceId = id,
                            deviceName = obj.optString("deviceName", "LoveBot ESP32-S3"),
                            pairedAtMs = obj.optLong("pairedAtMs", 0L),
                            lastSeenAtMs = obj.optLong("lastSeenAtMs", 0L),
                            receiverOnline = obj.optBoolean("receiverOnline", false)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun applyTunedPrefs(context: Context) {
        AudioTuningStore.ensureLoaded(context)
        val cfg = AudioTuningStore.current()
        val isCloud = _state.value.transportMode == AudioTransportMode.CLOUDFLARE_RELAY
        val effRate = if (isCloud) cfg.cloudRelay.sampleRateHz else cfg.lan.sampleRateHz
        val effPacketMs = cfg.cloudRelay.packetDurationMs
        context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
            .edit()
            .putInt(PREF_RELAY_SAMPLE_RATE, effRate)
            .putInt(PREF_PACKET_DURATION_MS, effPacketMs)
            .putBoolean("lan_audio_v1_24k", true)
            .putBoolean("relay_audio_v3_16k_200ms", true)
            .apply()
        _state.update { it.copy(sampleRateHz = effRate, packetDurationMs = effPacketMs) }
    }

    internal fun updateState(transform: (AudioStreamingState) -> AudioStreamingState) {
        _state.update(transform)
    }
}
