package com.lovebot.connect.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Plays actual prerecorded or server-cached voice samples when the user taps Preview.
 * Never used as a fake substitute for dynamic AI response TTS.
 */
class VoiceSamplePlayer(
    context: Context,
    private val httpClient: OkHttpClient = defaultClient()
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var mediaPlayer: MediaPlayer? = null
    private var activeLoadJob: Job? = null

    fun playPreview(
        entry: VoiceEntry,
        serverBaseUrl: String,
        profileId: String = "",
        deviceSecret: String = "",
        localEngine: LocalNeuralTtsEngine? = null,
        onStart: () -> Unit,
        onComplete: () -> Unit,
        onError: (String) -> Unit
    ) {
        stop()

        val assetPath = entry.previewAssetPath
        if (!assetPath.isNullOrBlank()) {
            try {
                appContext.assets.openFd(assetPath).use { afd ->
                    val mp = MediaPlayer()
                    try {
                        mp.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                        mp.setOnCompletionListener {
                            releasePlayer()
                            mainHandler.post { onComplete() }
                        }
                        mp.setOnErrorListener { _, what, extra ->
                            releasePlayer()
                            mainHandler.post { onError("Sample playback failed ($what/$extra).") }
                            true
                        }
                        mp.prepare()
                        mp.start()
                        mediaPlayer = mp
                        onStart()
                        return
                    } catch (e: Exception) {
                        try {
                            mp.release()
                        } catch (_: Exception) {
                        }
                        throw e
                    }
                }
            } catch (_: Exception) {
                // Fallback: copy asset stream to cache so even compressed/special-named WAVs always play offline
                val cachedAsset = copyAssetToCache(assetPath, entry.id)
                if (cachedAsset != null) {
                    playWavFile(cachedAsset, onStart, onComplete, onError)
                    return
                }
            }
        }

        val isKokoro = KokoroVoiceCatalog.isKokoroVoice(entry.id, entry.engine)
        if (isKokoro && localEngine?.isReady() == true) {
            activeLoadJob = scope.launch {
                val localFileResult = withContext(Dispatchers.IO) {
                    synthesizeLocalPreviewToCache(entry, localEngine)
                }
                localFileResult.onSuccess { file ->
                    playWavFile(file, onStart, onComplete, onError)
                }.onFailure { err ->
                    onError(err.message ?: "Local Kokoro preview failed.")
                }
            }
            return
        }

        val base = VoiceRegistryRepository.normalizeBaseUrl(serverBaseUrl)
        val isDefaultCloud = base.isEmpty() ||
            base == SharedPrefsVoiceSettingsProvider.DEFAULT_TTS_SERVER_URL
        if (isKokoro && localEngine != null && !localEngine.isReady() && isDefaultCloud) {
            onError("Tap 'Download Offline Kokoro Pack' above to preview ${entry.name} offline.")
            return
        }
        if (base.isEmpty()) {
            onError("Preview unavailable offline for ${entry.name}. Connect to the TTS server to fetch its sample.")
            return
        }

        activeLoadJob = scope.launch {
            val cachedFileResult = withContext(Dispatchers.IO) {
                fetchPreviewToCache(entry.id, base, profileId, deviceSecret)
            }
            cachedFileResult.onSuccess { file ->
                playWavFile(file, onStart, onComplete, onError)
            }.onFailure { err ->
                onError(err.message ?: "Failed to load voice preview from TTS server.")
            }
        }
    }

    private fun playWavFile(
        file: File,
        onStart: () -> Unit,
        onComplete: () -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    releasePlayer()
                    mainHandler.post { onComplete() }
                }
                setOnErrorListener { _, what, extra ->
                    releasePlayer()
                    mainHandler.post { onError("Preview playback failed ($what/$extra).") }
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = mp
            onStart()
        } catch (e: Exception) {
            releasePlayer()
            onError("Could not play sample: ${e.message ?: "unknown error"}")
        }
    }

    private fun copyAssetToCache(assetPath: String, voiceId: String): File? {
        return try {
            val cacheDir = File(appContext.cacheDir, "voice_previews").apply { mkdirs() }
            val safeId = voiceId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val target = File(cacheDir, "${safeId}_asset.wav")
            if (target.exists() && target.length() > 44L) {
                return target
            }
            appContext.assets.open(assetPath).use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            target.takeIf { it.exists() && it.length() > 44L }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun synthesizeLocalPreviewToCache(
        entry: VoiceEntry,
        localEngine: LocalNeuralTtsEngine
    ): Result<File> {
        val cacheDir = File(appContext.cacheDir, "voice_previews").apply { mkdirs() }
        val target = File(cacheDir, "${entry.id}_local.wav")
        if (target.exists() && target.length() > 44L) {
            return Result.success(target)
        }
        val previewSettings = com.lovebot.connect.assistant.model.VoiceSettings(
            selectedVoiceId = entry.id,
            selectedVoiceName = entry.name,
            selectedVoiceEngine = entry.engine,
            languageName = entry.language,
            languageTag = entry.languageTag
        )
        val synthResult = localEngine.synthesize(
            text = "Hello! I am ${entry.name}, ready for LoveBot Connect.",
            settings = previewSettings
        )
        return synthResult.map { decoded ->
            target.writeBytes(WavAudioDecoder.wrapPcmAsWav(decoded))
            target
        }
    }

    private fun fetchPreviewToCache(
        voiceId: String,
        baseUrl: String,
        profileId: String,
        deviceSecret: String
    ): Result<File> {
        val cacheDir = File(appContext.cacheDir, "voice_previews").apply { mkdirs() }
        val target = File(cacheDir, "$voiceId.wav")
        if (target.exists() && target.length() > 44L) {
            return Result.success(target)
        }
        return try {
            val builder = Request.Builder().url("$baseUrl/voices/$voiceId/preview").get()
            VoiceRegistryRepository.applyAuthHeaders(builder, profileId, deviceSecret)
            httpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return Result.failure(
                        IllegalStateException("TTS server returned HTTP ${resp.code} for preview.")
                    )
                }
                val bytes = resp.body?.bytes()
                    ?: return Result.failure(IllegalStateException("Empty preview audio response."))
                if (bytes.size < 44) {
                    return Result.failure(IllegalStateException("Invalid WAV preview data."))
                }
                target.writeBytes(bytes)
                Result.success(target)
            }
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException(
                    "Unable to reach TTS server (${e.message ?: "unreachable"}) to preview ${voiceId}."
                )
            )
        }
    }

    fun stop() {
        activeLoadJob?.cancel()
        activeLoadJob = null
        releasePlayer()
    }

    fun release() {
        stop()
    }

    private fun releasePlayer() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    companion object {
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }
}
