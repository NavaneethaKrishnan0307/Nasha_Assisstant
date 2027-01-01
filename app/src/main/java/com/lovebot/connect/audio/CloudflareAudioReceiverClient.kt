package com.lovebot.connect.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class ReceiverStatus(val label: String) {
    IDLE("Idle"),
    REGISTERING("Getting Code..."),
    WAITING_FOR_STREAM("Waiting for Mobile 1"),
    CONNECTING_WSS("Connecting WSS..."),
    CONNECTED_BUFFERING("Buffering Audio..."),
    PLAYING("Playing Audio"),
    ERROR("Error"),
    STOPPED("Stopped")
}

data class PhoneReceiverState(
    val deviceId: String = "",
    val pairingCode: String = "------",
    val pairingExpiresAtMs: Long = 0L,
    val isPaired: Boolean = false,
    val isBusy: Boolean = false,
    val isListening: Boolean = false,
    val wsConnected: Boolean = false,
    val receivingAudio: Boolean = false,
    val playingAudio: Boolean = false,
    val activeSessionId: String? = null,
    val sampleRateHz: Int = AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE,
    val bufferFillPct: Int = 0,
    val packetsRx: Long = 0L,
    val packetsDropped: Long = 0L,
    val underruns: Long = 0L,
    val status: ReceiverStatus = ReceiverStatus.IDLE,
    val statusMessage: String = "Tap Refresh Code to generate a 6-character pairing code, then pair from Mobile 1.",
    val errorMessage: String? = null
)

interface ReceiverPcmSink {
    fun configure(sampleRateHz: Int, channels: Int)
    fun writePcm(pcmBytes: ByteArray)
    fun flushSilence()
    fun release()
}

class AndroidAudioTrackSink(
    @Volatile private var bufferMs: Int = 240
) : ReceiverPcmSink {
    private var track: AudioTrack? = null
    private var configuredRate: Int = 0
    private var configuredChannels: Int = 0
    private var outputRate: Int = 48000
    private var outputChannels: Int = 2
    private var lastSamplePrev: Int = 0
    private var upsampleScratch: ByteArray = ByteArray(0)

    /**
     * Converts mono/stereo s16le PCM to native 48 kHz stereo s16le so MediaTek Android 8.1
     * AudioFlinger avoids its buggy/CPU-heavy 24k->48k mono->stereo resampler (54% HAL CPU!).
     */
    private fun toNative48kStereo(src: ByteArray, srcRate: Int, srcCh: Int): ByteArray {
        if (srcRate == 48000 && srcCh == 2) return src
        val frameBytes = srcCh * 2
        val inFrames = src.size / frameBytes
        if (inFrames <= 0) return ByteArray(0)

        fun readMono(idx: Int): Int {
            val o = idx * frameBytes
            val l = ((src[o].toInt() and 0xFF) or (src[o + 1].toInt() shl 8)).toShort().toInt()
            if (srcCh == 1) return l
            val r = ((src[o + 2].toInt() and 0xFF) or (src[o + 3].toInt() shl 8)).toShort().toInt()
            return (l + r) / 2
        }

        val outFrames: Int
        val outBytes: Int
        if (srcRate == 24000) {
            outFrames = inFrames * 2
            outBytes = outFrames * 4
            if (upsampleScratch.size < outBytes) upsampleScratch = ByteArray(outBytes)
            val dst = upsampleScratch
            var prev = lastSamplePrev
            var d = 0
            for (i in 0 until inFrames) {
                val cur = readMono(i)
                val mid = (prev + cur) / 2
                // Write midpoint (L+R)
                val ml = (mid and 0xFF).toByte()
                val mh = ((mid shr 8) and 0xFF).toByte()
                dst[d++] = ml; dst[d++] = mh; dst[d++] = ml; dst[d++] = mh
                // Write current (L+R)
                val cl = (cur and 0xFF).toByte()
                val ch = ((cur shr 8) and 0xFF).toByte()
                dst[d++] = cl; dst[d++] = ch; dst[d++] = cl; dst[d++] = ch
                prev = cur
            }
            lastSamplePrev = prev
            return dst.copyOf(outBytes)
        }
        if (srcRate == 16000) {
            outFrames = inFrames * 3
            outBytes = outFrames * 4
            if (upsampleScratch.size < outBytes) upsampleScratch = ByteArray(outBytes)
            val dst = upsampleScratch
            var prev = lastSamplePrev
            var d = 0
            for (i in 0 until inFrames) {
                val cur = readMono(i)
                val s1 = prev + (cur - prev) / 3
                val s2 = prev + ((cur - prev) * 2) / 3
                for (s in intArrayOf(s1, s2, cur)) {
                    val sl = (s and 0xFF).toByte()
                    val sh = ((s shr 8) and 0xFF).toByte()
                    dst[d++] = sl; dst[d++] = sh; dst[d++] = sl; dst[d++] = sh
                }
                prev = cur
            }
            lastSamplePrev = prev
            return dst.copyOf(outBytes)
        }
        // Fallback: duplicate mono/48k directly to L+R without resampling
        outFrames = inFrames
        outBytes = outFrames * 4
        if (upsampleScratch.size < outBytes) upsampleScratch = ByteArray(outBytes)
        val dst = upsampleScratch
        var d = 0
        for (i in 0 until inFrames) {
            val s = readMono(i)
            val sl = (s and 0xFF).toByte()
            val sh = ((s shr 8) and 0xFF).toByte()
            dst[d++] = sl; dst[d++] = sh; dst[d++] = sl; dst[d++] = sh
        }
        return dst.copyOf(outBytes)
    }

    @Synchronized
    fun updateBufferMs(newBufferMs: Int) {
        val clamped = newBufferMs.coerceIn(80, 1000)
        if (clamped == bufferMs) return
        bufferMs = clamped
        val rate = configuredRate
        val ch = configuredChannels
        if (track != null && rate > 0 && ch > 0) {
            release()
            configure(rate, ch)
        }
    }

    @Synchronized
    override fun configure(sampleRateHz: Int, channels: Int) {
        val safeRate = sampleRateHz.coerceIn(8000, 48000)
        val safeCh = if (channels == 2) 2 else 1
        if (track != null && configuredRate == safeRate && configuredChannels == safeCh) {
            return
        }
        release()
        // Use native 48 kHz stereo when input is 16 kHz / 24 kHz mono or 48 kHz mono to bypass
        // MediaTek Android 8.1's buggy resampler. Other rates pass through unchanged.
        val useNative48k = safeRate == 16000 || safeRate == 24000 || safeRate == 48000
        outputRate = if (useNative48k) 48000 else safeRate
        outputChannels = if (useNative48k) 2 else safeCh
        lastSamplePrev = 0

        val channelMask = if (outputChannels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(outputRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val safeBufMs = bufferMs.coerceIn(80, 1000)
        val targetBuf = (outputRate * outputChannels * 2 * safeBufMs) / 1000
        val bufBytes = maxOf(minBuf * 2, targetBuf)

        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(outputRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(bufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        // Attach preferred output route BEFORE play() so Android 8.1 AudioFlinger never tears
        // down and recreates the track 10 ms later (fixes duplicate AT::add tracks).
        AudioOutputRouter.attachTrack(audioTrack)
        audioTrack.play()
        track = audioTrack
        configuredRate = safeRate
        configuredChannels = safeCh
    }

    @Synchronized
    override fun writePcm(pcmBytes: ByteArray) {
        var t = track ?: return
        val outPcm = if (outputRate == 48000 && outputChannels == 2 && (configuredRate != 48000 || configuredChannels != 2)) {
            toNative48kStereo(pcmBytes, configuredRate, configuredChannels)
        } else {
            pcmBytes
        }
        if (outPcm.isEmpty()) return
        if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
            try {
                t.play()
            } catch (_: Exception) {}
        }
        var offset = 0
        var stalledSinceMs = 0L
        while (offset < outPcm.size) {
            val written = t.write(outPcm, offset, outPcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
            if (written < 0) {
                // Dead/invalid AudioTrack — recreate cleanly and continue.
                val rate = configuredRate
                val ch = configuredChannels
                release()
                if (rate > 0 && ch > 0) configure(rate, ch)
                break
            } else if (written == 0) {
                val now = System.currentTimeMillis()
                if (stalledSinceMs == 0L) {
                    stalledSinceMs = now
                } else if (now - stalledSinceMs > 1200L) {
                    // Track froze (e.g. MediaTek Server=0 deadlock) — rebuild instead of blocking forever
                    // and overflowing jitterQueue 1-for-1!
                    val rate = configuredRate
                    val ch = configuredChannels
                    release()
                    if (rate > 0 && ch > 0) configure(rate, ch)
                    break
                }
                try {
                    Thread.sleep(4L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            } else {
                stalledSinceMs = 0L
                offset += written
            }
        }
    }

    @Synchronized
    override fun flushSilence() {
        val t = track ?: return
        try {
            t.pause()
            t.flush()
            t.play()
        } catch (_: Exception) {}
    }

    @Synchronized
    override fun release() {
        val t = track ?: return
        track = null
        configuredRate = 0
        configuredChannels = 0
        AudioOutputRouter.detachTrack(t)
        try {
            t.pause()
            t.flush()
            t.stop()
            t.release()
        } catch (_: Exception) {}
    }
}

/**
 * Mobile 2 Test Receiver client for the Cloudflare Internet Audio Relay.
 *
 * Registers as a LoveBot receiver (`POST /audio/pair`), polls `POST /audio/session/join`,
 * connects over TLS-verified WSS (`/audio/connect` with `Authorization: Bearer <wsTicket>`),
 * decodes binary `LBRA` 48 kHz mono PCM packets, buffers them in a bounded jitter queue,
 * and plays them through Android's speaker (`AudioTrack`) while sending `receiver_telemetry`.
 */
class CloudflareAudioReceiverClient(
    private val baseUrl: String = CloudflareAudioRelayClient.DEFAULT_BASE_URL,
    private val httpClient: OkHttpClient = defaultOkHttpClient(),
    private val sinkFactory: () -> ReceiverPcmSink = { AndroidAudioTrackSink() },
    private val isPausedForCallProvider: () -> Boolean = { ReceiverCallFocusManager.currentIsPaused() }
) {
    private val active = AtomicBoolean(false)
    private val wsOpen = AtomicBoolean(false)
    private val receiving = AtomicBoolean(false)
    private val playing = AtomicBoolean(false)
    private val packetsRx = AtomicLong(0L)
    private val packetsDropped = AtomicLong(0L)
    private val underruns = AtomicLong(0L)
    private val activeSocketRef = AtomicReference<WebSocket?>(null)

    @Volatile
    private var listenJob: Job? = null

    @Volatile
    private var playbackJob: Job? = null

    @Volatile
    private var lastSeq: Long = -1L

    @Volatile
    private var lastPacketMs: Long = 0L

    @Volatile
    private var currentSampleRateHz: Int = AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE

    @Volatile
    private var currentChannels: Int = AudioStreamProtocol.DEFAULT_RELAY_CHANNELS

    @Volatile
    private var activeSink: ReceiverPcmSink? = null

    @Volatile
    private var cfgPrebufferChunks: Int = 3

    @Volatile
    private var cfgPollTimeoutMs: Long = 300L

    @Volatile
    private var cfgSilentFlushChunks: Int = 3

    fun applyLiveTuning(
        phone: PhoneReceiverProfile,
        cloud: CloudRelayProfile
    ) {
        cfgPrebufferChunks = phone.prebufferChunks.coerceIn(1, 10)
        cfgPollTimeoutMs = maxOf(phone.pollTimeoutMs, cloud.phonePollTimeoutMs).toLong().coerceIn(120L, 500L)
        val pktMs = cloud.packetDurationMs.coerceIn(100, 200)
        cfgSilentFlushChunks = ((phone.silentFlushMs + pktMs / 2) / pktMs).coerceIn(2, 12)
        (activeSink as? AndroidAudioTrackSink)?.updateBufferMs(phone.bufferMs)
    }

    data class RegistrationResult(
        val deviceId: String,
        val pairingCode: String,
        val pairingExpiresAtMs: Long,
        val paired: Boolean,
        val activeSessionId: String?
    )

    fun normalizeHttpBase(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        return trimmed.ifBlank { CloudflareAudioRelayClient.DEFAULT_BASE_URL }
    }

    fun buildWebSocketUrl(httpBaseUrl: String, wsPath: String): String {
        val normalized = normalizeHttpBase(httpBaseUrl)
        val wsBase = when {
            normalized.startsWith("https://", ignoreCase = true) ->
                "wss://" + normalized.substring("https://".length)
            normalized.startsWith("http://", ignoreCase = true) ->
                "ws://" + normalized.substring("http://".length)
            else -> "wss://$normalized"
        }
        val cleanPath = if (wsPath.startsWith("/")) wsPath else "/$wsPath"
        return "$wsBase$cleanPath"
    }

    fun registerForPairingCode(
        deviceId: String,
        deviceToken: String,
        deviceName: String = "LoveBot Phone Receiver",
        refreshCode: Boolean = false
    ): RelayApiResult<RegistrationResult> {
        val bodyJson = JSONObject().apply {
            put("deviceId", deviceId)
            put("deviceName", deviceName)
            put("refreshCode", refreshCode)
        }
        val req = Request.Builder()
            .url("${normalizeHttpBase(baseUrl)}/audio/pair")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $deviceToken")
            .build()

        return executeRequest(req) { json ->
            RegistrationResult(
                deviceId = json.optString("deviceId", deviceId),
                pairingCode = json.optString("pairingCode", "------"),
                pairingExpiresAtMs = json.optLong("pairingExpiresAt", 0L),
                paired = json.optBoolean("paired", false),
                activeSessionId = json.optString("activeSessionId", "").takeIf { it.isNotBlank() }
            )
        }
    }

    fun pollSessionJoin(
        deviceId: String,
        deviceToken: String
    ): RelayApiResult<RelaySessionInfo?> {
        val bodyJson = JSONObject().apply {
            put("deviceId", deviceId)
        }
        val req = Request.Builder()
            .url("${normalizeHttpBase(baseUrl)}/audio/session/join")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $deviceToken")
            .build()

        return executeRequest(req) { json ->
            if (!json.optBoolean("hasActiveSession", false)) {
                null
            } else {
                val fmt = json.optJSONObject("audioFormat")
                RelaySessionInfo(
                    sessionId = json.optString("sessionId"),
                    deviceId = json.optString("deviceId", deviceId),
                    deviceName = "LoveBot Phone Receiver",
                    wsPath = json.optString("wsPath", "/audio/connect"),
                    wsTicket = json.optString("wsTicket"),
                    ticketExpiresAtMs = json.optLong("ticketExpiresAt", System.currentTimeMillis() + 120_000L),
                    expiresAtMs = json.optLong("expiresAt", System.currentTimeMillis() + 1_800_000L),
                    maxDurationSec = json.optInt("maxDurationSec", 1800),
                    dailyRemainingSec = json.optInt("dailyRemainingSec", 14400),
                    receiverOnline = true,
                    sampleRateHz = fmt?.optInt("sampleRate", AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE)
                        ?: AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE,
                    channels = fmt?.optInt("channels", AudioStreamProtocol.DEFAULT_RELAY_CHANNELS)
                        ?: AudioStreamProtocol.DEFAULT_RELAY_CHANNELS,
                    bitsPerSample = fmt?.optInt("bitsPerSample", AudioStreamProtocol.DEFAULT_RELAY_BITS_PER_SAMPLE)
                        ?: AudioStreamProtocol.DEFAULT_RELAY_BITS_PER_SAMPLE,
                    packetMs = fmt?.optInt("packetMs", AudioStreamProtocol.DEFAULT_RELAY_PACKET_MS)
                        ?: AudioStreamProtocol.DEFAULT_RELAY_PACKET_MS
                )
            }
        }
    }

    fun startListening(
        scope: CoroutineScope,
        deviceId: String,
        deviceToken: String,
        deviceName: String = "LoveBot Phone Receiver",
        // Internet relay jitter needs a deeper buffer than LAN: 10 packets at
        // 100 ms = ~1 s prebuffer absorbs Cloudflare/mobile-network arrival
        // spikes (>600 ms) that still caused occasional underrun gaps at 6.
        // Prompt stop is handled by the source_silence flush, and warm resume
        // uses only 2 packets, so this depth costs startup/steady delay only.
        prebufferChunks: Int = 10,
        onStateUpdate: (PhoneReceiverState) -> Unit
    ) {
        stopListening()

        val phoneCfg = AudioTuningStore.activeCloudPhoneProfile()
        val cloudCfg = AudioTuningStore.current().cloudRelay
        val effPrebuf = if (phoneCfg.id == "other_cloud") {
            cloudCfg.phonePrebufferChunks
        } else {
            phoneCfg.prebufferChunks
        }.coerceIn(1, 10)
        val effBufferMs = if (phoneCfg.id == "other_cloud") {
            cloudCfg.phoneBufferMs
        } else {
            phoneCfg.bufferMs
        }.coerceIn(120, 1000)
        cfgPrebufferChunks = effPrebuf
        cfgPollTimeoutMs = maxOf(phoneCfg.pollTimeoutMs, cloudCfg.phonePollTimeoutMs).toLong().coerceIn(120L, 500L)
        val pktMs = cloudCfg.packetDurationMs.coerceIn(100, 200)
        cfgSilentFlushChunks = ((phoneCfg.silentFlushMs + pktMs / 2) / pktMs).coerceIn(2, 12)

        val jitterQueue = AudioStreamProtocol.BufferedAudioQueue(capacityChunks = phoneCfg.capacityChunks.coerceIn(12, 80))
        val sink = sinkFactory()
        (sink as? AndroidAudioTrackSink)?.updateBufferMs(effBufferMs)
        activeSink = sink
        val cleanBase = normalizeHttpBase(baseUrl)

        active.set(true)
        wsOpen.set(false)
        receiving.set(false)
        playing.set(false)
        packetsRx.set(0L)
        packetsDropped.set(0L)
        underruns.set(0L)
        lastSeq = -1L
        lastPacketMs = 0L
        currentSampleRateHz = AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE
        currentChannels = AudioStreamProtocol.DEFAULT_RELAY_CHANNELS

        var latestCode = "------"
        var latestCodeExp = 0L
        var latestPaired = false
        var latestSessionId: String? = null
        var latestStatus = ReceiverStatus.REGISTERING
        var latestMessage = "Registering test phone receiver with Cloudflare..."
        var latestError: String? = null
        val prebuffering = AtomicBoolean(true)
        // Shared with the network listener: a source_silence control frame can
        // lower the resume target immediately (warm path), while a network
        // stall (playback underrun) restores the full safety prebuffer.
        val resumePrebufferTarget = AtomicInteger(prebufferChunks.coerceAtLeast(1))

        fun emitState() {
            onStateUpdate(
                PhoneReceiverState(
                    deviceId = deviceId,
                    pairingCode = latestCode,
                    pairingExpiresAtMs = latestCodeExp,
                    isPaired = latestPaired,
                    isBusy = false,
                    isListening = active.get(),
                    wsConnected = wsOpen.get(),
                    receivingAudio = receiving.get(),
                    playingAudio = playing.get(),
                    activeSessionId = latestSessionId,
                    sampleRateHz = currentSampleRateHz,
                    bufferFillPct = jitterQueue.fillPercent(),
                    packetsRx = packetsRx.get(),
                    packetsDropped = packetsDropped.get() + jitterQueue.droppedCount(),
                    underruns = underruns.get(),
                    status = latestStatus,
                    statusMessage = latestMessage,
                    errorMessage = latestError
                )
            )
        }

        emitState()

        // Audio playback loop consuming bounded jitter queue
        playbackJob = scope.launch(Dispatchers.IO) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            } catch (_: Throwable) {}

            var consecutiveSilentChunks = 0
            var flushedForSilence = false
            var wasPausedForCall = false
            try {
                while (isActive && active.get()) {
                    if (!wsOpen.get()) {
                        playing.set(false)
                        delay(40L)
                        continue
                    }

                    ReceiverCallFocusManager.pollModeIfNeeded()
                    val pausedForCall = isPausedForCallProvider()
                    if (pausedForCall) {
                        if (!wasPausedForCall) {
                            wasPausedForCall = true
                            playing.set(false)
                            consecutiveSilentChunks = 0
                            flushedForSilence = false
                            prebuffering.set(true)
                            jitterQueue.clear()
                            sink.flushSilence()
                            latestStatus = ReceiverStatus.CONNECTED_BUFFERING
                            latestMessage = "Paused for call — will resume live song automatically when call ends."
                            emitState()
                        } else {
                            // Discard stale chunks while on a call so resume jumps straight to live audio.
                            jitterQueue.clear()
                        }
                        delay(60L)
                        continue
                    } else if (wasPausedForCall) {
                        wasPausedForCall = false
                        jitterQueue.clear()
                        sink.flushSilence()
                        prebuffering.set(true)
                        // Warm resume after hang-up so audio returns quickly.
                        resumePrebufferTarget.set(2)
                        latestStatus = ReceiverStatus.CONNECTED_BUFFERING
                        latestMessage = "Call ended — resuming live song..."
                        emitState()
                    }

                    if (receiving.get() && lastPacketMs > 0L && (System.currentTimeMillis() - lastPacketMs > 4500L)) {
                        receiving.set(false)
                        playing.set(false)
                        prebuffering.set(true)
                        jitterQueue.clear()
                        sink.flushSilence()
                        latestStatus = ReceiverStatus.CONNECTED_BUFFERING
                        latestMessage = "Stream paused/stalled. Waiting for Mobile 1 packets..."
                        emitState()
                        delay(40L)
                        continue
                    }

                    if (prebuffering.get()) {
                        if (jitterQueue.size() >= resumePrebufferTarget.get().coerceAtLeast(1)) {
                            prebuffering.set(false)
                        } else {
                            playing.set(false)
                            delay(25L)
                            continue
                        }
                    }

                    // Poll timeout must exceed the packet interval (100-200 ms):
                    // the previous 80 ms timeout declared an underrun on almost
                    // every normally-timed packet gap, causing crackle/gaps.
                    val chunk = jitterQueue.poll(timeoutMs = cfgPollTimeoutMs)
                    if (chunk != null) {
                        if (chunk.pcmBytes.isNotEmpty()) {
                            if (chunk.isSilent) {
                                // Source stopped/paused: flush buffered audio so the
                                // stop is heard promptly instead of after the whole
                                // jitter+speaker buffer drains. Silent chunks are
                                // not written to the speaker at all.
                                playing.set(false)
                                consecutiveSilentChunks++
                                if (consecutiveSilentChunks >= cfgSilentFlushChunks && !flushedForSilence) {
                                    flushedForSilence = true
                                    sink.flushSilence()
                                    jitterQueue.clear()
                                    prebuffering.set(true)
                                    // Warm path: resume quickly on next start;
                                    // a network stall (below) restores full safety.
                                    resumePrebufferTarget.set(2)
                                    latestStatus = ReceiverStatus.CONNECTED_BUFFERING
                                    latestMessage = "Source silent — waiting for playback to resume..."
                                    emitState()
                                }
                            } else {
                                consecutiveSilentChunks = 0
                                flushedForSilence = false
                                sink.configure(chunk.sampleRateHz, chunk.channels)
                                sink.writePcm(chunk.pcmBytes)
                                playing.set(true)
                                if (latestStatus != ReceiverStatus.PLAYING) {
                                    latestStatus = ReceiverStatus.PLAYING
                                    latestMessage = "Playing audio from Mobile 1 (${chunk.sampleRateHz / 1000} kHz Mono PCM)"
                                    emitState()
                                }
                            }
                        }
                    } else if (receiving.get()) {
                        if (playing.get()) {
                            underruns.incrementAndGet()
                        }
                        playing.set(false)
                        prebuffering.set(true)
                        // Network stall (not a source stop): restore full buffer.
                        resumePrebufferTarget.set(prebufferChunks.coerceAtLeast(1))
                        latestStatus = ReceiverStatus.CONNECTED_BUFFERING
                        emitState()
                    }
                }
            } catch (_: CancellationException) {
            } finally {
                playing.set(false)
                sink.release()
            }
        }

        // Network registration, session polling, WSS connection & telemetry loop
        listenJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && active.get()) {
                    if (latestCode == "------") {
                        when (val reg = registerForPairingCode(deviceId, deviceToken, deviceName, refreshCode = false)) {
                            is RelayApiResult.Success -> {
                                latestCode = reg.data.pairingCode
                                latestCodeExp = reg.data.pairingExpiresAtMs
                                latestPaired = reg.data.paired
                                latestStatus = ReceiverStatus.WAITING_FOR_STREAM
                                latestError = null
                                latestMessage = if (latestPaired) {
                                    "Paired! Waiting for Mobile 1 to tap Start Streaming..."
                                } else {
                                    "Enter pairing code $latestCode on Mobile 1 to pair."
                                }
                                emitState()
                            }
                            is RelayApiResult.Error -> {
                                latestStatus = ReceiverStatus.ERROR
                                latestError = reg.message
                                latestMessage = "Failed to register receiver: ${reg.message}"
                                emitState()
                                delay(3000L)
                                continue
                            }
                        }
                    }

                    // Poll /audio/session/join until Mobile 1 creates an active stream
                    var sessionInfo: RelaySessionInfo? = null
                    while (isActive && active.get() && sessionInfo == null) {
                        when (val polled = pollSessionJoin(deviceId, deviceToken)) {
                            is RelayApiResult.Success -> {
                                val found = polled.data
                                if (found != null && found.wsTicket.isNotBlank()) {
                                    sessionInfo = found
                                    latestPaired = true
                                    latestError = null
                                } else {
                                    latestStatus = ReceiverStatus.WAITING_FOR_STREAM
                                    emitState()
                                    delay(2500L)
                                }
                            }
                            is RelayApiResult.Error -> {
                                if (polled.code == "DEVICE_NOT_REGISTERED" || polled.httpStatus == 404) {
                                    latestCode = "------"
                                    break
                                }
                                latestError = polled.message
                                emitState()
                                delay(3000L)
                            }
                        }
                    }

                    val activeSession = sessionInfo ?: continue
                    latestSessionId = activeSession.sessionId
                    currentSampleRateHz = activeSession.sampleRateHz
                    currentChannels = activeSession.channels
                    latestStatus = ReceiverStatus.CONNECTING_WSS
                    latestMessage = "Joining Cloudflare WSS relay session..."
                    emitState()

                    val wsClosed = AtomicBoolean(false)
                    val wsUrl = buildWebSocketUrl(cleanBase, activeSession.wsPath)
                    val wsRequest = Request.Builder()
                        .url(wsUrl)
                        .header("Authorization", "Bearer ${activeSession.wsTicket}")
                        .header("X-Audio-Session-Id", activeSession.sessionId)
                        .build()

                    val listener = object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            wsOpen.set(true)
                            prebuffering.set(true)
                            lastSeq = -1L
                            packetsRx.set(0L)
                            packetsDropped.set(0L)
                            underruns.set(0L)
                            latestStatus = ReceiverStatus.CONNECTED_BUFFERING
                            latestError = null
                            latestMessage = "Connected to Cloudflare Relay! Waiting for Mobile 1 audio..."
                            emitState()
                        }

                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            val raw = bytes.toByteArray()
                            val parsed = AudioStreamProtocol.parseAndValidateRelayPacket(raw)
                            if (parsed == null) {
                                packetsDropped.incrementAndGet()
                                return
                            }
                            if (parsed.packetType == AudioStreamProtocol.RELAY_TYPE_STREAM_STOP) {
                                receiving.set(false)
                                playing.set(false)
                                prebuffering.set(true)
                                jitterQueue.clear()
                                sink.flushSilence()
                                latestStatus = ReceiverStatus.WAITING_FOR_STREAM
                                latestMessage = "Mobile 1 stopped streaming."
                                emitState()
                                return
                            }
                            if (parsed.isSync) {
                                jitterQueue.clear()
                                prebuffering.set(true)
                                lastSeq = -1L
                            }
                            if (lastSeq >= 0L && parsed.sequenceNumber < lastSeq && (lastSeq - parsed.sequenceNumber) < 500L) {
                                packetsDropped.incrementAndGet()
                                return
                            }
                            if (lastSeq >= 0L && parsed.sequenceNumber > lastSeq + 1L) {
                                packetsDropped.addAndGet(parsed.sequenceNumber - lastSeq - 1L)
                            }
                            lastSeq = parsed.sequenceNumber
                            currentSampleRateHz = parsed.sampleRateHz
                            currentChannels = parsed.channels
                            receiving.set(true)
                            lastPacketMs = System.currentTimeMillis()
                            packetsRx.incrementAndGet()

                            if (parsed.payload.isNotEmpty()) {
                                val pcmBytes = if (parsed.isNonSilent && parsed.codec == AudioStreamProtocol.RELAY_CODEC_IMA_ADPCM) {
                                    AudioStreamProtocol.decodeImaAdpcm(parsed.payload)
                                } else {
                                    parsed.payload
                                }
                                if (pcmBytes.isNotEmpty()) {
                                    jitterQueue.offer(
                                        AudioStreamProtocol.PcmChunk(
                                            pcmBytes = pcmBytes,
                                            sampleRateHz = parsed.sampleRateHz,
                                            channels = parsed.channels,
                                            timestampMs = parsed.timestampMs,
                                            isSilent = !parsed.isNonSilent,
                                            isSyncMarker = parsed.isSync
                                        )
                                    )
                                }
                            }
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val json = try { JSONObject(text) } catch (_: Exception) { null } ?: return
                            when (json.optString("type")) {
                                "format_negotiation" -> {
                                    currentSampleRateHz = json.optInt("sampleRate", 48000)
                                    currentChannels = json.optInt("channels", 1)
                                    sink.configure(currentSampleRateHz, currentChannels)
                                }
                                "stop" -> {
                                    receiving.set(false)
                                    playing.set(false)
                                    prebuffering.set(true)
                                    jitterQueue.clear()
                                    sink.flushSilence()
                                    latestMessage = json.optString("reason", "Stream stopped by Mobile 1")
                                    wsClosed.set(true)
                                }
                                "source_silence" -> {
                                    // Transmitter detected the source stopped/paused and
                                    // signalled out-of-band: flush buffered audio NOW
                                    // instead of playing through the jitter queue.
                                    playing.set(false)
                                    prebuffering.set(true)
                                    resumePrebufferTarget.set(2)
                                    jitterQueue.clear()
                                    sink.flushSilence()
                                    latestStatus = ReceiverStatus.CONNECTED_BUFFERING
                                    latestMessage = "Source paused — waiting for playback to resume..."
                                    emitState()
                                }
                                "quota_exceeded" -> {
                                    latestError = json.optString("message", "Relay quota limit reached")
                                    wsClosed.set(true)
                                }
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            wsOpen.set(false)
                            wsClosed.set(true)
                            webSocket.close(1000, null)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            wsOpen.set(false)
                            wsClosed.set(true)
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            wsOpen.set(false)
                            wsClosed.set(true)
                            latestError = t.message ?: "Relay WebSocket disconnected"
                        }
                    }

                    val socket = httpClient.newWebSocket(wsRequest, listener)
                    activeSocketRef.set(socket)

                    var lastTelemetrySentAt = 0L
                    while (isActive && active.get() && !wsClosed.get()) {
                        val now = System.currentTimeMillis()
                        if (wsOpen.get() && now - lastTelemetrySentAt >= 1200L) {
                            lastTelemetrySentAt = now
                            val telemetryJson = JSONObject().apply {
                                put("type", "receiver_telemetry")
                                put("receiving", receiving.get())
                                put("playing", playing.get())
                                put("bufferFillPct", jitterQueue.fillPercent())
                                put("underruns", underruns.get())
                                put("packetsRx", packetsRx.get())
                                put("packetsDropped", packetsDropped.get() + jitterQueue.droppedCount())
                                put("sampleRate", currentSampleRateHz)
                            }.toString()
                            socket.send(telemetryJson)
                            emitState()
                        }
                        delay(200L)
                    }

                    try {
                        socket.close(1000, "Session finished")
                    } catch (_: Exception) {}
                    if (activeSocketRef.get() === socket) {
                        activeSocketRef.set(null)
                    }
                    wsOpen.set(false)
                    receiving.set(false)
                    playing.set(false)
                    latestSessionId = null
                    jitterQueue.clear()
                    sink.flushSilence()

                    if (isActive && active.get()) {
                        latestStatus = ReceiverStatus.WAITING_FOR_STREAM
                        latestMessage = "Stream ended. Waiting for next stream from Mobile 1..."
                        emitState()
                        delay(1500L)
                    }
                }
            } catch (_: CancellationException) {
            } finally {
                wsOpen.set(false)
                receiving.set(false)
                playing.set(false)
                activeSocketRef.getAndSet(null)?.let {
                    try { it.close(1000, "Stopped") } catch (_: Exception) {}
                }
                jitterQueue.clear()
            }
        }
    }

    fun stopListening() {
        active.set(false)
        wsOpen.set(false)
        receiving.set(false)
        playing.set(false)
        activeSocketRef.getAndSet(null)?.let {
            try { it.close(1000, "Receiver stopped") } catch (_: Exception) {}
        }
        listenJob?.cancel()
        listenJob = null
        playbackJob?.cancel()
        playbackJob = null
    }

    private fun <T> executeRequest(
        request: Request,
        mapper: (JSONObject) -> T
    ): RelayApiResult<T> {
        return try {
            httpClient.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = try {
                    if (raw.startsWith("{")) JSONObject(raw) else JSONObject()
                } catch (_: Exception) {
                    JSONObject()
                }
                if (!resp.isSuccessful || !json.optBoolean("ok", resp.isSuccessful)) {
                    val code = json.optString("error", "HTTP_${resp.code}")
                    val msg = json.optString("message", "").ifBlank {
                        resp.message.ifBlank { "Request failed (${resp.code})" }
                    }
                    RelayApiResult.Error(code = code, message = msg, httpStatus = resp.code)
                } else {
                    RelayApiResult.Success(mapper(json))
                }
            }
        } catch (e: Exception) {
            RelayApiResult.Error(
                code = "NETWORK_ERROR",
                message = e.message ?: "Unable to reach Cloudflare Audio Relay"
            )
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * UI-facing coordinator for Mobile 2 Phone Receiver Test Mode.
 */
object CloudflarePhoneReceiverManager {

    private const val KEY_RX_DEVICE_ID = "cloudflare_phone_rx_device_id"
    private const val KEY_RX_DEVICE_TOKEN = "cloudflare_phone_rx_device_token"

    private val _state = MutableStateFlow(PhoneReceiverState())
    val state: StateFlow<PhoneReceiverState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeClient: CloudflareAudioReceiverClient? = null

    private fun getOrCreateDeviceCredentials(context: Context): Pair<String, String> {
        val prefs = context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
        var deviceId = prefs.getString(KEY_RX_DEVICE_ID, null)?.trim()
        if (deviceId.isNullOrBlank() || deviceId.length < 8) {
            val rnd = ByteArray(4).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }
            deviceId = "lovebot-phone-$rnd"
            prefs.edit().putString(KEY_RX_DEVICE_ID, deviceId).apply()
        }
        var token = prefs.getString(KEY_RX_DEVICE_TOKEN, null)?.trim()
        if (token.isNullOrBlank() || token.length < 24) {
            val rnd = ByteArray(24).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }
            token = rnd
            prefs.edit().putString(KEY_RX_DEVICE_TOKEN, token).apply()
        }
        return deviceId to token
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

    fun syncIdentity(context: Context) {
        val (deviceId, _) = getOrCreateDeviceCredentials(context)
        _state.update { it.copy(deviceId = deviceId) }
    }

    fun refreshPairingCode(context: Context, forceNew: Boolean = false) {
        val (deviceId, deviceToken) = getOrCreateDeviceCredentials(context)
        val endpoint = getRelayEndpoint(context)
        _state.update {
            it.copy(
                deviceId = deviceId,
                isBusy = true,
                errorMessage = null,
                status = ReceiverStatus.REGISTERING,
                statusMessage = "Requesting 6-character pairing code from Cloudflare..."
            )
        }
        scope.launch {
            val client = CloudflareAudioReceiverClient(baseUrl = endpoint)
            when (val res = client.registerForPairingCode(deviceId, deviceToken, "LoveBot Phone Receiver", refreshCode = forceNew)) {
                is RelayApiResult.Success -> {
                    val reg = res.data
                    _state.update {
                        it.copy(
                            deviceId = reg.deviceId,
                            pairingCode = reg.pairingCode,
                            pairingExpiresAtMs = reg.pairingExpiresAtMs,
                            isPaired = reg.paired,
                            isBusy = false,
                            status = if (it.isListening) it.status else ReceiverStatus.IDLE,
                            statusMessage = if (reg.paired) {
                                "Paired! Tap Start Listening, then start streaming from Mobile 1."
                            } else {
                                "Enter code ${reg.pairingCode} in Mobile 1's Spotify Connect → Pair."
                            },
                            errorMessage = null
                        )
                    }
                }
                is RelayApiResult.Error -> {
                    _state.update {
                        it.copy(
                            isBusy = false,
                            status = ReceiverStatus.ERROR,
                            errorMessage = res.message,
                            statusMessage = res.message
                        )
                    }
                }
            }
        }
    }

    fun startListening(context: Context) {
        AudioTuningStore.ensureLoaded(context)
        val (deviceId, deviceToken) = getOrCreateDeviceCredentials(context)
        val endpoint = getRelayEndpoint(context)
        activeClient?.stopListening()
        val client = CloudflareAudioReceiverClient(baseUrl = endpoint).also { activeClient = it }
        val prebuf = AudioTuningStore.activeCloudPhoneProfile().prebufferChunks.coerceIn(1, 10)
        client.startListening(
            scope = scope,
            deviceId = deviceId,
            deviceToken = deviceToken,
            deviceName = "LoveBot Phone Receiver",
            prebufferChunks = prebuf
        ) { nextState ->
            _state.value = nextState
        }
    }

    fun applyLiveTuning(context: Context) {
        AudioTuningStore.ensureLoaded(context)
        val phoneCfg = AudioTuningStore.activeCloudPhoneProfile()
        val cloudCfg = AudioTuningStore.current().cloudRelay
        val effPhone = if (phoneCfg.id == "other_cloud") {
            phoneCfg.copy(
                bufferMs = cloudCfg.phoneBufferMs,
                prebufferChunks = cloudCfg.phonePrebufferChunks,
                pollTimeoutMs = cloudCfg.phonePollTimeoutMs
            )
        } else {
            phoneCfg
        }
        activeClient?.applyLiveTuning(effPhone, cloudCfg)
    }

    fun stopListening() {
        activeClient?.stopListening()
        activeClient = null
        _state.update {
            it.copy(
                isListening = false,
                wsConnected = false,
                receivingAudio = false,
                playingAudio = false,
                bufferFillPct = 0,
                activeSessionId = null,
                status = ReceiverStatus.STOPPED,
                statusMessage = "Receiver stopped and phone speaker silenced."
            )
        }
    }
}
