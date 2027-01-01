package com.lovebot.connect.audio

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Same Wi-Fi / Hotspot sending & network rules (LAN tab).
 * Kept completely independent from Cloud Relay and per-phone profiles.
 */
data class LanStreamProfile(
    val sampleRateHz: Int = 24000,           // 16000 / 24000 / 48000
    val chunkDurationMs: Int = 20,           // 10 / 20 / 30 / 40 ms
    val maxUdpPayloadBytes: Int = 1280,      // 512..1400 B
    val interTargetPacingMs: Int = 1,        // 0..5 ms
    val phoneSocketRcvBufKb: Int = 256,      // 64..512 KB
    val esp32SocketRcvBufKb: Int = 64,       // 32..96 KB
    val txQueueCapacityChunks: Int = 40,     // 20..80 chunks
    val statusPollIntervalMs: Int = 1200,    // 500..3000 ms
    val reconnectErrorThreshold: Int = 10,   // 3..20 tries
    val streamIdleTimeoutMs: Int = 4000      // 2000..8000 ms
)

/**
 * Per-phone speaker & Bluetooth rules (saved separately for LAN vs Cloud!).
 */
data class PhoneReceiverProfile(
    val id: String,
    val displayName: String,
    val modelMatch: String = "",             // e.g. "vivo 1814" (case-insensitive substring)
    val bufferMs: Int = 240,                 // 120..1000 ms
    val prebufferChunks: Int = 8,            // 2..120 (LAN anti-stall!) or 1..10 (Cloud)
    val capacityChunks: Int = 40,            // 12..200 chunks
    val pollTimeoutMs: Int = 200,            // 80..500 ms
    val silentFlushMs: Int = 700,            // 200..2000 ms
    val cacheLocalIp: Boolean = true
)

/**
 * Nasha ESP32-S3 speaker & memory rules (saved in Android + ESP32 NVS "nasha_tune").
 */
data class Esp32SpeakerProfile(
    val musicLanPrebufMs: Int = 450,         // 100..3000 ms (anti-stall ready!)
    val musicLanWarmResumeMs: Int = 320,     // 80..2500 ms
    val underrunGraceMs: Int = 150,          // 50..400 ms
    val silentUdpFlushMs: Int = 700,         // 200..2000 ms
    val volumePct: Int = 85                  // 0..100 %
)

/**
 * Internet / Mobile Data rules (Cloud Relay tab).
 */
data class CloudRelayProfile(
    val sampleRateHz: Int = 16000,           // 16000 / 24000 / 48000
    val packetDurationMs: Int = 200,         // 100 / 150 / 200 ms
    val phoneBufferMs: Int = 240,            // 120..1000 ms
    val phonePrebufferChunks: Int = 3,       // 1..10 chunks
    val phonePollTimeoutMs: Int = 300,       // 120..500 ms
    val esp32WssPrebufMs: Int = 10000,       // 2000..15000 ms
    val silentWssFlushMs: Int = 3000         // 1000..6000 ms
)

data class SavedAudioTuningConfig(
    val lan: LanStreamProfile = LanStreamProfile(),
    val vivoLan: PhoneReceiverProfile = AudioTuningStore.defaultVivoLan(),
    val vivoCloud: PhoneReceiverProfile = AudioTuningStore.defaultVivoCloud(),
    val otherLan: PhoneReceiverProfile = AudioTuningStore.defaultOtherLan(),
    val otherCloud: PhoneReceiverProfile = AudioTuningStore.defaultOtherCloud(),
    val customPhoneLan: List<PhoneReceiverProfile> = emptyList(),
    val customPhoneCloud: List<PhoneReceiverProfile> = emptyList(),
    val esp32: Esp32SpeakerProfile = Esp32SpeakerProfile(),
    val cloudRelay: CloudRelayProfile = CloudRelayProfile()
)

data class Esp32TuningResult(
    val ok: Boolean,
    val message: String,
    val underruns: Long = 0L,
    val packetsDropped: Long = 0L,
    val bufferFillPct: Int = 0
)

/**
 * Persistent, reactive store for all per-device and network audio adjustments.
 * Zero breaking changes: defaults match exact 035ba8d / 7ed4a25 values.
 */
object AudioTuningStore {

    private const val PREFS_NAME = "lovebot_audio_tuning"
    private const val KEY_JSON = "config_v1"

    private val _config = MutableStateFlow(SavedAudioTuningConfig())
    val config: StateFlow<SavedAudioTuningConfig> = _config.asStateFlow()

    @Volatile
    private var loaded = false

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    fun defaultVivoLan() = PhoneReceiverProfile(
        id = "vivo_1814_lan",
        displayName = "vivo 1814",
        modelMatch = "vivo 1814",
        bufferMs = 480,
        prebufferChunks = 8,
        capacityChunks = 40,
        pollTimeoutMs = 200,
        silentFlushMs = 700,
        cacheLocalIp = true
    )

    fun defaultVivoCloud() = PhoneReceiverProfile(
        id = "vivo_1814_cloud",
        displayName = "vivo 1814",
        modelMatch = "vivo 1814",
        bufferMs = 480,
        prebufferChunks = 3,
        capacityChunks = 64,
        pollTimeoutMs = 300,
        silentFlushMs = 600,
        cacheLocalIp = true
    )

    fun defaultOtherLan() = PhoneReceiverProfile(
        id = "other_lan",
        displayName = "Other Phones",
        modelMatch = "",
        bufferMs = 240,
        prebufferChunks = 8,
        capacityChunks = 40,
        pollTimeoutMs = 200,
        silentFlushMs = 700,
        cacheLocalIp = true
    )

    fun defaultOtherCloud() = PhoneReceiverProfile(
        id = "other_cloud",
        displayName = "Other Phones",
        modelMatch = "",
        bufferMs = 240,
        prebufferChunks = 3,
        capacityChunks = 64,
        pollTimeoutMs = 300,
        silentFlushMs = 600,
        cacheLocalIp = true
    )

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_JSON, null)
            _config.value = if (raw.isNullOrBlank()) SavedAudioTuningConfig() else parseConfig(raw)
            loaded = true
        }
    }

    fun current(): SavedAudioTuningConfig = _config.value

    fun isCurrentDeviceVivo(): Boolean {
        val model = (Build.MODEL ?: "").lowercase()
        val mfr = (Build.MANUFACTURER ?: "").lowercase()
        return model.contains("vivo 1814") || (mfr.contains("vivo") && model.contains("1814"))
    }

    /** Returns the saved LAN receiver profile that matches this phone's model. */
    fun activeLanPhoneProfile(model: String = Build.MODEL.orEmpty()): PhoneReceiverProfile {
        val cfg = _config.value
        val lower = model.lowercase()
        cfg.customPhoneLan.firstOrNull {
            it.modelMatch.isNotBlank() && lower.contains(it.modelMatch.lowercase())
        }?.let { return it }
        if (lower.contains("vivo 1814") || lower.contains("1814")) return cfg.vivoLan
        return cfg.otherLan
    }

    /** Returns the saved Cloud Relay receiver profile that matches this phone's model. */
    fun activeCloudPhoneProfile(model: String = Build.MODEL.orEmpty()): PhoneReceiverProfile {
        val cfg = _config.value
        val lower = model.lowercase()
        cfg.customPhoneCloud.firstOrNull {
            it.modelMatch.isNotBlank() && lower.contains(it.modelMatch.lowercase())
        }?.let { return it }
        if (lower.contains("vivo 1814") || lower.contains("1814")) return cfg.vivoCloud
        return cfg.otherCloud
    }

    fun update(context: Context, transform: (SavedAudioTuningConfig) -> SavedAudioTuningConfig): SavedAudioTuningConfig {
        ensureLoaded(context)
        val next = clampConfig(transform(_config.value))
        _config.value = next
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, serializeConfig(next))
            .apply()
        return next
    }

    fun resetLan(context: Context) = update(context) { it.copy(lan = LanStreamProfile()) }
    fun resetVivo(context: Context, isCloud: Boolean) = update(context) {
        if (isCloud) it.copy(vivoCloud = defaultVivoCloud()) else it.copy(vivoLan = defaultVivoLan())
    }
    fun resetOther(context: Context, isCloud: Boolean) = update(context) {
        if (isCloud) it.copy(otherCloud = defaultOtherCloud()) else it.copy(otherLan = defaultOtherLan())
    }
    fun resetEsp32(context: Context) = update(context) { it.copy(esp32 = Esp32SpeakerProfile()) }
    fun resetCloud(context: Context) = update(context) { it.copy(cloudRelay = CloudRelayProfile()) }

    fun saveCustomPhone(context: Context, profile: PhoneReceiverProfile, isCloud: Boolean): SavedAudioTuningConfig {
        return update(context) { cfg ->
            if (isCloud) {
                val filtered = cfg.customPhoneCloud.filterNot { it.id == profile.id }
                cfg.copy(customPhoneCloud = filtered + profile)
            } else {
                val filtered = cfg.customPhoneLan.filterNot { it.id == profile.id }
                cfg.copy(customPhoneLan = filtered + profile)
            }
        }
    }

    fun deleteCustomPhone(context: Context, id: String, isCloud: Boolean): SavedAudioTuningConfig {
        return update(context) { cfg ->
            if (isCloud) {
                cfg.copy(customPhoneCloud = cfg.customPhoneCloud.filterNot { it.id == id })
            } else {
                cfg.copy(customPhoneLan = cfg.customPhoneLan.filterNot { it.id == id })
            }
        }
    }

    suspend fun pushEsp32Tuning(
        espHost: String,
        esp: Esp32SpeakerProfile = _config.value.esp32,
        lan: LanStreamProfile = _config.value.lan,
        cloud: CloudRelayProfile = _config.value.cloudRelay
    ): Esp32TuningResult = withContext(Dispatchers.IO) {
        val cleanHost = espHost.split(",")
            .map { it.trim().removePrefix("http://").removePrefix("https://").substringBefore('/').substringBefore(':') }
            .firstOrNull { it.isNotBlank() && it != "0.0.0.0" }
            ?: return@withContext Esp32TuningResult(false, "ESP32 IP not set")

        val body = JSONObject().apply {
            put("musicLanPrebufMs", esp.musicLanPrebufMs)
            put("musicLanWarmResumeMs", esp.musicLanWarmResumeMs)
            put("underrunGraceMs", esp.underrunGraceMs)
            put("silentUdpFlushMs", esp.silentUdpFlushMs)
            put("volumePct", esp.volumePct)
            put("udpRcvBufKb", lan.esp32SocketRcvBufKb)
            put("streamIdleTimeoutMs", lan.streamIdleTimeoutMs)
            put("musicWssPrebufMs", cloud.esp32WssPrebufMs)
            put("silentWssFlushMs", cloud.silentWssFlushMs)
        }
        val req = Request.Builder()
            .url("http://$cleanHost/audio/tuning")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()
        try {
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext Esp32TuningResult(false, "Nasha replied HTTP ${resp.code}")
                }
                val j = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
                Esp32TuningResult(
                    ok = j.optBoolean("ok", true),
                    message = "Saved to Nasha memory",
                    underruns = j.optLong("underruns", 0L),
                    packetsDropped = j.optLong("packetsDropped", 0L),
                    bufferFillPct = j.optInt("bufferFillPct", 0)
                )
            }
        } catch (e: Exception) {
            Esp32TuningResult(false, "Couldn't reach Nasha ($cleanHost): ${e.message ?: "timeout"}")
        }
    }

    suspend fun fetchEsp32Tuning(context: Context, espHost: String): Esp32TuningResult =
        withContext(Dispatchers.IO) {
            val cleanHost = espHost.split(",")
                .map { it.trim().removePrefix("http://").removePrefix("https://").substringBefore('/').substringBefore(':') }
                .firstOrNull { it.isNotBlank() && it != "0.0.0.0" }
                ?: return@withContext Esp32TuningResult(false, "ESP32 IP not set")
            val req = Request.Builder()
                .url("http://$cleanHost/audio/tuning")
                .get()
                .build()
            try {
                httpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext Esp32TuningResult(false, "Nasha replied HTTP ${resp.code}")
                    }
                    val j = JSONObject(raw)
                    update(context) { cfg ->
                        cfg.copy(
                            esp32 = cfg.esp32.copy(
                                musicLanPrebufMs = j.optInt("musicLanPrebufMs", cfg.esp32.musicLanPrebufMs),
                                musicLanWarmResumeMs = j.optInt("musicLanWarmResumeMs", cfg.esp32.musicLanWarmResumeMs),
                                underrunGraceMs = j.optInt("underrunGraceMs", cfg.esp32.underrunGraceMs),
                                silentUdpFlushMs = j.optInt("silentUdpFlushMs", cfg.esp32.silentUdpFlushMs),
                                volumePct = j.optInt("volumePct", cfg.esp32.volumePct)
                            ),
                            lan = cfg.lan.copy(
                                esp32SocketRcvBufKb = j.optInt("udpRcvBufKb", cfg.lan.esp32SocketRcvBufKb),
                                streamIdleTimeoutMs = j.optInt("streamIdleTimeoutMs", cfg.lan.streamIdleTimeoutMs)
                            ),
                            cloudRelay = cfg.cloudRelay.copy(
                                esp32WssPrebufMs = j.optInt("musicWssPrebufMs", cfg.cloudRelay.esp32WssPrebufMs),
                                silentWssFlushMs = j.optInt("silentWssFlushMs", cfg.cloudRelay.silentWssFlushMs)
                            )
                        )
                    }
                    Esp32TuningResult(
                        ok = true,
                        message = "Synced from Nasha",
                        underruns = j.optLong("underruns", 0L),
                        packetsDropped = j.optLong("packetsDropped", 0L),
                        bufferFillPct = j.optInt("bufferFillPct", 0)
                    )
                }
            } catch (e: Exception) {
                Esp32TuningResult(false, "Couldn't reach Nasha ($cleanHost)")
            }
        }

    // ---- Validation & Serialization ----

    private fun clampLan(l: LanStreamProfile) = l.copy(
        sampleRateHz = when (l.sampleRateHz) { 16000, 24000, 48000 -> l.sampleRateHz; else -> 24000 },
        chunkDurationMs = when (l.chunkDurationMs) { 10, 20, 30, 40 -> l.chunkDurationMs; else -> 20 },
        maxUdpPayloadBytes = l.maxUdpPayloadBytes.coerceIn(512, 1400),
        interTargetPacingMs = l.interTargetPacingMs.coerceIn(0, 5),
        phoneSocketRcvBufKb = l.phoneSocketRcvBufKb.coerceIn(64, 512),
        esp32SocketRcvBufKb = l.esp32SocketRcvBufKb.coerceIn(32, 96),
        txQueueCapacityChunks = l.txQueueCapacityChunks.coerceIn(20, 80),
        statusPollIntervalMs = l.statusPollIntervalMs.coerceIn(500, 3000),
        reconnectErrorThreshold = l.reconnectErrorThreshold.coerceIn(3, 20),
        streamIdleTimeoutMs = l.streamIdleTimeoutMs.coerceIn(2000, 8000)
    )

    private fun clampPhone(p: PhoneReceiverProfile, isCloud: Boolean) = p.copy(
        bufferMs = p.bufferMs.coerceIn(120, 1000),
        prebufferChunks = if (isCloud) p.prebufferChunks.coerceIn(1, 10) else p.prebufferChunks.coerceIn(2, 120),
        capacityChunks = p.capacityChunks.coerceIn(12, 200),
        pollTimeoutMs = p.pollTimeoutMs.coerceIn(80, 500),
        silentFlushMs = p.silentFlushMs.coerceIn(200, 2000)
    )

    private fun clampEsp32(e: Esp32SpeakerProfile) = e.copy(
        musicLanPrebufMs = e.musicLanPrebufMs.coerceIn(100, 3000),
        musicLanWarmResumeMs = e.musicLanWarmResumeMs.coerceIn(80, 2500),
        underrunGraceMs = e.underrunGraceMs.coerceIn(50, 400),
        silentUdpFlushMs = e.silentUdpFlushMs.coerceIn(200, 2000),
        volumePct = e.volumePct.coerceIn(0, 100)
    )

    private fun clampCloud(c: CloudRelayProfile) = c.copy(
        sampleRateHz = when (c.sampleRateHz) { 16000, 24000, 48000 -> c.sampleRateHz; else -> 16000 },
        packetDurationMs = when (c.packetDurationMs) { 100, 150, 200 -> c.packetDurationMs; else -> 200 },
        phoneBufferMs = c.phoneBufferMs.coerceIn(120, 1000),
        phonePrebufferChunks = c.phonePrebufferChunks.coerceIn(1, 10),
        phonePollTimeoutMs = c.phonePollTimeoutMs.coerceIn(120, 500),
        esp32WssPrebufMs = c.esp32WssPrebufMs.coerceIn(2000, 15000),
        silentWssFlushMs = c.silentWssFlushMs.coerceIn(1000, 6000)
    )

    private fun clampConfig(cfg: SavedAudioTuningConfig) = cfg.copy(
        lan = clampLan(cfg.lan),
        vivoLan = clampPhone(cfg.vivoLan, isCloud = false),
        vivoCloud = clampPhone(cfg.vivoCloud, isCloud = true),
        otherLan = clampPhone(cfg.otherLan, isCloud = false),
        otherCloud = clampPhone(cfg.otherCloud, isCloud = true),
        customPhoneLan = cfg.customPhoneLan.map { clampPhone(it, isCloud = false) },
        customPhoneCloud = cfg.customPhoneCloud.map { clampPhone(it, isCloud = true) },
        esp32 = clampEsp32(cfg.esp32),
        cloudRelay = clampCloud(cfg.cloudRelay)
    )

    private fun phoneToJson(p: PhoneReceiverProfile) = JSONObject().apply {
        put("id", p.id)
        put("displayName", p.displayName)
        put("modelMatch", p.modelMatch)
        put("bufferMs", p.bufferMs)
        put("prebufferChunks", p.prebufferChunks)
        put("capacityChunks", p.capacityChunks)
        put("pollTimeoutMs", p.pollTimeoutMs)
        put("silentFlushMs", p.silentFlushMs)
        put("cacheLocalIp", p.cacheLocalIp)
    }

    private fun phoneFromJson(j: JSONObject?, fallback: PhoneReceiverProfile): PhoneReceiverProfile {
        if (j == null) return fallback
        return PhoneReceiverProfile(
            id = j.optString("id", fallback.id),
            displayName = j.optString("displayName", fallback.displayName),
            modelMatch = j.optString("modelMatch", fallback.modelMatch),
            bufferMs = j.optInt("bufferMs", fallback.bufferMs),
            prebufferChunks = j.optInt("prebufferChunks", fallback.prebufferChunks),
            capacityChunks = j.optInt("capacityChunks", fallback.capacityChunks),
            pollTimeoutMs = j.optInt("pollTimeoutMs", fallback.pollTimeoutMs),
            silentFlushMs = j.optInt("silentFlushMs", fallback.silentFlushMs),
            cacheLocalIp = j.optBoolean("cacheLocalIp", fallback.cacheLocalIp)
        )
    }

    private fun serializeConfig(cfg: SavedAudioTuningConfig): String {
        val root = JSONObject()
        root.put("lan", JSONObject().apply {
            put("sampleRateHz", cfg.lan.sampleRateHz)
            put("chunkDurationMs", cfg.lan.chunkDurationMs)
            put("maxUdpPayloadBytes", cfg.lan.maxUdpPayloadBytes)
            put("interTargetPacingMs", cfg.lan.interTargetPacingMs)
            put("phoneSocketRcvBufKb", cfg.lan.phoneSocketRcvBufKb)
            put("esp32SocketRcvBufKb", cfg.lan.esp32SocketRcvBufKb)
            put("txQueueCapacityChunks", cfg.lan.txQueueCapacityChunks)
            put("statusPollIntervalMs", cfg.lan.statusPollIntervalMs)
            put("reconnectErrorThreshold", cfg.lan.reconnectErrorThreshold)
            put("streamIdleTimeoutMs", cfg.lan.streamIdleTimeoutMs)
        })
        root.put("vivoLan", phoneToJson(cfg.vivoLan))
        root.put("vivoCloud", phoneToJson(cfg.vivoCloud))
        root.put("otherLan", phoneToJson(cfg.otherLan))
        root.put("otherCloud", phoneToJson(cfg.otherCloud))
        root.put("customPhoneLan", JSONArray().apply { cfg.customPhoneLan.forEach { put(phoneToJson(it)) } })
        root.put("customPhoneCloud", JSONArray().apply { cfg.customPhoneCloud.forEach { put(phoneToJson(it)) } })
        root.put("esp32", JSONObject().apply {
            put("musicLanPrebufMs", cfg.esp32.musicLanPrebufMs)
            put("musicLanWarmResumeMs", cfg.esp32.musicLanWarmResumeMs)
            put("underrunGraceMs", cfg.esp32.underrunGraceMs)
            put("silentUdpFlushMs", cfg.esp32.silentUdpFlushMs)
            put("volumePct", cfg.esp32.volumePct)
        })
        root.put("cloudRelay", JSONObject().apply {
            put("sampleRateHz", cfg.cloudRelay.sampleRateHz)
            put("packetDurationMs", cfg.cloudRelay.packetDurationMs)
            put("phoneBufferMs", cfg.cloudRelay.phoneBufferMs)
            put("phonePrebufferChunks", cfg.cloudRelay.phonePrebufferChunks)
            put("phonePollTimeoutMs", cfg.cloudRelay.phonePollTimeoutMs)
            put("esp32WssPrebufMs", cfg.cloudRelay.esp32WssPrebufMs)
            put("silentWssFlushMs", cfg.cloudRelay.silentWssFlushMs)
        })
        return root.toString()
    }

    private fun parseConfig(raw: String): SavedAudioTuningConfig = runCatching {
        val root = JSONObject(raw)
        val lj = root.optJSONObject("lan")
        val ej = root.optJSONObject("esp32")
        val cj = root.optJSONObject("cloudRelay")
        val customLanArr = root.optJSONArray("customPhoneLan")
        val customCloudArr = root.optJSONArray("customPhoneCloud")
        val customLan = mutableListOf<PhoneReceiverProfile>()
        if (customLanArr != null) {
            for (i in 0 until customLanArr.length()) {
                val obj = customLanArr.optJSONObject(i) ?: continue
                customLan.add(phoneFromJson(obj, defaultOtherLan()))
            }
        }
        val customCloud = mutableListOf<PhoneReceiverProfile>()
        if (customCloudArr != null) {
            for (i in 0 until customCloudArr.length()) {
                val obj = customCloudArr.optJSONObject(i) ?: continue
                customCloud.add(phoneFromJson(obj, defaultOtherCloud()))
            }
        }
        clampConfig(
            SavedAudioTuningConfig(
                lan = if (lj != null) LanStreamProfile(
                    sampleRateHz = lj.optInt("sampleRateHz", 24000),
                    chunkDurationMs = lj.optInt("chunkDurationMs", 20),
                    maxUdpPayloadBytes = lj.optInt("maxUdpPayloadBytes", 1280),
                    interTargetPacingMs = lj.optInt("interTargetPacingMs", 1),
                    phoneSocketRcvBufKb = lj.optInt("phoneSocketRcvBufKb", 256),
                    esp32SocketRcvBufKb = lj.optInt("esp32SocketRcvBufKb", 64),
                    txQueueCapacityChunks = lj.optInt("txQueueCapacityChunks", 40),
                    statusPollIntervalMs = lj.optInt("statusPollIntervalMs", 1200),
                    reconnectErrorThreshold = lj.optInt("reconnectErrorThreshold", 10),
                    streamIdleTimeoutMs = lj.optInt("streamIdleTimeoutMs", 4000)
                ) else LanStreamProfile(),
                vivoLan = phoneFromJson(root.optJSONObject("vivoLan"), defaultVivoLan()),
                vivoCloud = phoneFromJson(root.optJSONObject("vivoCloud"), defaultVivoCloud()),
                otherLan = phoneFromJson(root.optJSONObject("otherLan"), defaultOtherLan()),
                otherCloud = phoneFromJson(root.optJSONObject("otherCloud"), defaultOtherCloud()),
                customPhoneLan = customLan,
                customPhoneCloud = customCloud,
                esp32 = if (ej != null) Esp32SpeakerProfile(
                    musicLanPrebufMs = ej.optInt("musicLanPrebufMs", 450),
                    musicLanWarmResumeMs = ej.optInt("musicLanWarmResumeMs", 320),
                    underrunGraceMs = ej.optInt("underrunGraceMs", 150),
                    silentUdpFlushMs = ej.optInt("silentUdpFlushMs", 700),
                    volumePct = ej.optInt("volumePct", 85)
                ) else Esp32SpeakerProfile(),
                cloudRelay = if (cj != null) CloudRelayProfile(
                    sampleRateHz = cj.optInt("sampleRateHz", 16000),
                    packetDurationMs = cj.optInt("packetDurationMs", 200),
                    phoneBufferMs = cj.optInt("phoneBufferMs", 240),
                    phonePrebufferChunks = cj.optInt("phonePrebufferChunks", 3),
                    phonePollTimeoutMs = cj.optInt("phonePollTimeoutMs", 300),
                    esp32WssPrebufMs = cj.optInt("esp32WssPrebufMs", 10000),
                    silentWssFlushMs = cj.optInt("silentWssFlushMs", 3000)
                ) else CloudRelayProfile()
            )
        )
    }.getOrDefault(SavedAudioTuningConfig())
}
