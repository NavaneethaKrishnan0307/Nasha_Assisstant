package com.lovebot.connect.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import com.lovebot.connect.assistant.model.VoiceSettings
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Plays actual prerecorded or locally synthesized voice samples when the user taps Preview.
 * Matches live conversation voice quality, selected language, pitch, speed, and voice effect,
 * uses an atomic generation token so rapid taps never overlap, and exposes `onLoading` so UI
 * responds immediately during first-time synthesis.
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
    private val playbackGeneration = AtomicLong(0L)

    fun playPreview(
        entry: VoiceEntry,
        serverBaseUrl: String,
        profileId: String = "",
        deviceSecret: String = "",
        localEngine: LocalNeuralTtsEngine? = null,
        selectedLanguageName: String = entry.language,
        selectedLanguageTag: String = entry.languageTag,
        selectedSpeakerId: Int = 0,
        speed: Float = 1.0f,
        pitch: Float = 1.0f,
        voiceEffect: String = SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_EFFECT,
        onLoading: () -> Unit = {},
        onStart: () -> Unit,
        onComplete: () -> Unit,
        onError: (String) -> Unit
    ) {
        stop()
        val token = playbackGeneration.incrementAndGet()
        fun isCurrentToken(): Boolean = token == playbackGeneration.get()

        val isPiper = PiperVoiceCatalog.isPiperVoice(entry.id, entry.engine)
        val isKokoro = !isPiper && KokoroVoiceCatalog.isKokoroVoice(entry.id, entry.engine)
        val supportsKokoroLang = KokoroVoiceCatalog.supportsLanguageTag(selectedLanguageTag)
        val isNaturalDefaults = abs(speed - 1.0f) <= 0.02f &&
            abs(pitch - 1.0f) <= 0.02f &&
            voiceEffect.equals(SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_EFFECT, ignoreCase = true)
        val isSameBaseLanguage = selectedLanguageTag.substringBefore('-').lowercase() ==
            entry.languageTag.substringBefore('-').lowercase()

        val piperSettings = VoiceSettings(
            selectedVoiceId = entry.id,
            selectedVoiceName = entry.name,
            selectedVoiceEngine = SharedPrefsVoiceSettingsProvider.ENGINE_PIPER,
            selectedSpeakerId = PiperVoiceCatalog.resolveSpeakerId(entry.id, selectedSpeakerId),
            languageName = entry.language,
            languageTag = entry.languageTag,
            speed = speed.coerceIn(0.5f, 2.0f),
            voiceEffect = voiceEffect
        )
        val isPiperDownloaded = isPiper && when (localEngine) {
            is CompositeLocalNeuralTtsEngine -> localEngine.isReadyFor(piperSettings)
            is SherpaOnnxPiperEngine -> localEngine.isReadyFor(entry.id)
            else -> localEngine?.isReady() == true
        }

        // Once a Piper voice is downloaded, ALWAYS synthesize preview via its exact local Piper
        // model so preview matches live LoveBot speech 100% (including speaker ID, speed, & effects).
        if (isPiperDownloaded && localEngine != null) {
            val previewLangTag = if (PiperVoiceCatalog.supportsLanguageTag(selectedLanguageTag)) {
                selectedLanguageTag
            } else {
                entry.languageTag
            }
            val cachedTarget = previewCacheFile(
                voiceId = "piper_${entry.id}_spk${piperSettings.selectedSpeakerId}",
                selectedLanguageTag = previewLangTag,
                speed = speed,
                voiceEffect = voiceEffect
            )
            if (cachedTarget.exists() && cachedTarget.length() > 44L) {
                playWavFile(cachedTarget, pitch, 1.0f, token, onStart, onComplete, onError)
                return
            }

            onLoading()
            activeLoadJob = scope.launch {
                val localFileResult = withContext(Dispatchers.IO) {
                    synthesizeLocalPreviewToCache(
                        target = cachedTarget,
                        entry = entry,
                        localEngine = localEngine,
                        selectedLanguageName = entry.language,
                        selectedLanguageTag = previewLangTag,
                        selectedSpeakerId = piperSettings.selectedSpeakerId,
                        speed = speed,
                        voiceEffect = voiceEffect
                    )
                }
                if (!isCurrentToken()) return@launch
                localFileResult.onSuccess { file ->
                    playWavFile(file, pitch, 1.0f, token, onStart, onComplete, onError)
                }.onFailure { err ->
                    if (isCurrentToken()) {
                        onError(err.message ?: "Local Piper preview failed.")
                    }
                }
            }
            return
        }

        // Prefer live local Kokoro synthesis when user picked a non-English Kokoro language or custom
        // tuning, or when no bundled WAV preview exists, so Preview matches live chat voice 100%.
        val assetPath = entry.previewAssetPath
        val shouldUseBundledAsset = !assetPath.isNullOrBlank() &&
            (!isKokoro || localEngine?.isReady() != true || (isSameBaseLanguage && isNaturalDefaults))

        val assetSpeed = if (isPiper || entry.engine == "sample_only") speed else 1.0f

        if (shouldUseBundledAsset) {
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
                            mainHandler.post {
                                if (isCurrentToken()) onComplete()
                            }
                        }
                        mp.setOnErrorListener { _, what, extra ->
                            releasePlayer()
                            mainHandler.post {
                                if (isCurrentToken()) onError("Sample playback failed ($what/$extra).")
                            }
                            true
                        }
                        mp.prepare()
                        applyPlaybackParamsIfNeeded(mp, pitch, assetSpeed)
                        if (!isCurrentToken()) {
                            mp.release()
                            return
                        }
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
                val cachedAsset = copyAssetToCache(assetPath, entry.id)
                if (cachedAsset != null && isCurrentToken()) {
                    playWavFile(cachedAsset, pitch, assetSpeed, token, onStart, onComplete, onError)
                    return
                }
            }
        }

        if (isKokoro && supportsKokoroLang && localEngine?.isReady() == true) {
            val cachedTarget = previewCacheFile(
                voiceId = entry.id,
                selectedLanguageTag = selectedLanguageTag,
                speed = speed,
                voiceEffect = voiceEffect
            )
            if (cachedTarget.exists() && cachedTarget.length() > 44L) {
                playWavFile(cachedTarget, pitch, 1.0f, token, onStart, onComplete, onError)
                return
            }

            onLoading()
            activeLoadJob = scope.launch {
                val localFileResult = withContext(Dispatchers.IO) {
                    synthesizeLocalPreviewToCache(
                        target = cachedTarget,
                        entry = entry,
                        localEngine = localEngine,
                        selectedLanguageName = selectedLanguageName,
                        selectedLanguageTag = selectedLanguageTag,
                        selectedSpeakerId = selectedSpeakerId,
                        speed = speed,
                        voiceEffect = voiceEffect
                    )
                }
                if (!isCurrentToken()) return@launch
                localFileResult.onSuccess { file ->
                    playWavFile(file, pitch, 1.0f, token, onStart, onComplete, onError)
                }.onFailure { err ->
                    if (isCurrentToken()) {
                        onError(err.message ?: "Local Kokoro preview failed.")
                    }
                }
            }
            return
        }

        val base = VoiceRegistryRepository.normalizeBaseUrl(serverBaseUrl)
        val isDefaultCloud = base.isEmpty() ||
            base == SharedPrefsVoiceSettingsProvider.DEFAULT_TTS_SERVER_URL
        if (isKokoro && supportsKokoroLang && localEngine != null && !localEngine.isReady() && isDefaultCloud) {
            onError("Tap 'Download Offline Kokoro Pack' above to preview ${entry.name} offline.")
            return
        }
        if (base.isEmpty() || isDefaultCloud) {
            if (!assetPath.isNullOrBlank()) {
                val cachedAsset = copyAssetToCache(assetPath, entry.id)
                if (cachedAsset != null && isCurrentToken()) {
                    playWavFile(cachedAsset, pitch, assetSpeed, token, onStart, onComplete, onError)
                    return
                }
            }
            onError("Preview unavailable offline for ${entry.name}.")
            return
        }

        onLoading()
        activeLoadJob = scope.launch {
            val cachedFileResult = withContext(Dispatchers.IO) {
                fetchPreviewToCache(entry.id, base, profileId, deviceSecret)
            }
            if (!isCurrentToken()) return@launch
            cachedFileResult.onSuccess { file ->
                playWavFile(file, pitch, 1.0f, token, onStart, onComplete, onError)
            }.onFailure { err ->
                if (isKokoro && localEngine?.isReady() == true) {
                    val cachedTarget = previewCacheFile(
                        voiceId = entry.id,
                        selectedLanguageTag = selectedLanguageTag,
                        speed = speed,
                        voiceEffect = voiceEffect
                    )
                    val fallback = withContext(Dispatchers.IO) {
                        synthesizeLocalPreviewToCache(
                            target = cachedTarget,
                            entry = entry,
                            localEngine = localEngine,
                            selectedLanguageName = selectedLanguageName,
                            selectedLanguageTag = selectedLanguageTag,
                            speed = speed,
                            voiceEffect = voiceEffect
                        )
                    }
                    if (!isCurrentToken()) return@launch
                    fallback.onSuccess { file ->
                        playWavFile(file, pitch, 1.0f, token, onStart, onComplete, onError)
                    }.onFailure {
                        if (isCurrentToken()) {
                            onError(err.message ?: "Failed to load voice preview from TTS server.")
                        }
                    }
                } else if (isCurrentToken()) {
                    onError(err.message ?: "Failed to load voice preview from TTS server.")
                }
            }
        }
    }

    private fun applyPlaybackParamsIfNeeded(mp: MediaPlayer, pitch: Float, speed: Float) {
        val pitchChanged = abs(pitch - 1.0f) > 0.02f
        val speedChanged = abs(speed - 1.0f) > 0.02f
        if (pitchChanged || speedChanged) {
            try {
                mp.playbackParams = PlaybackParams().apply {
                    setPitch(pitch.coerceIn(0.5f, 2.0f))
                    setSpeed(speed.coerceIn(0.5f, 2.0f))
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun playWavFile(
        file: File,
        pitch: Float,
        speed: Float,
        token: Long,
        onStart: () -> Unit,
        onComplete: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (token != playbackGeneration.get()) return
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
                    mainHandler.post {
                        if (token == playbackGeneration.get()) onComplete()
                    }
                }
                setOnErrorListener { _, what, extra ->
                    releasePlayer()
                    mainHandler.post {
                        if (token == playbackGeneration.get()) {
                            onError("Preview playback failed ($what/$extra).")
                        }
                    }
                    true
                }
                prepare()
                applyPlaybackParamsIfNeeded(this, pitch, speed)
                if (token != playbackGeneration.get()) {
                    release()
                    return
                }
                start()
            }
            mediaPlayer = mp
            onStart()
        } catch (e: Exception) {
            releasePlayer()
            if (token == playbackGeneration.get()) {
                onError("Could not play sample: ${e.message ?: "unknown error"}")
            }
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

    private fun previewCacheFile(
        voiceId: String,
        selectedLanguageTag: String,
        speed: Float,
        voiceEffect: String
    ): File {
        val cacheDir = File(appContext.cacheDir, "voice_previews").apply { mkdirs() }
        val safeLang = selectedLanguageTag.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val safeEffect = voiceEffect.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val speedKey = "%.2f".format(speed.coerceIn(0.5f, 2.0f)).replace('.', '_')
        return File(cacheDir, "${voiceId}_${safeLang}_${safeEffect}_${speedKey}_v3.wav")
    }

    private suspend fun synthesizeLocalPreviewToCache(
        target: File,
        entry: VoiceEntry,
        localEngine: LocalNeuralTtsEngine,
        selectedLanguageName: String,
        selectedLanguageTag: String,
        selectedSpeakerId: Int = 0,
        speed: Float,
        voiceEffect: String
    ): Result<File> {
        if (target.exists() && target.length() > 44L) {
            return Result.success(target)
        }
        val previewSettings = VoiceSettings(
            selectedVoiceId = entry.id,
            selectedVoiceName = entry.name,
            selectedVoiceEngine = entry.engine,
            selectedSpeakerId = selectedSpeakerId,
            languageName = selectedLanguageName,
            languageTag = selectedLanguageTag,
            speed = speed.coerceIn(0.5f, 2.0f),
            voiceEffect = voiceEffect
        )
        val previewLine = localizedSamplePhrase(selectedLanguageTag, entry.name)
        val synthResult = localEngine.synthesize(
            text = previewLine,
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
                    "Unable to reach TTS server (${e.message ?: "unreachable"}) to preview $voiceId."
                )
            )
        }
    }

    fun stop() {
        playbackGeneration.incrementAndGet()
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
        internal fun cleanDisplayVoiceName(voiceName: String): String {
            return voiceName
                .replace(Regex("\\s*\\(Kokoro(?:\\s+UK)?\\)", RegexOption.IGNORE_CASE), "")
                .replace(Regex("^LoveBot\\s*-\\s*", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+AI$", RegexOption.IGNORE_CASE), "")
                .trim()
                .ifEmpty { voiceName }
        }

        fun localizedSamplePhrase(languageTag: String, voiceName: String): String {
            val lower = languageTag.lowercase()
            val cleanName = cleanDisplayVoiceName(voiceName)
            return when {
                lower.startsWith("ja") -> "こんにちは！ラブボットコネクトの準備ができました。"
                lower.startsWith("hi") -> "नमस्ते! मैं लवबॉट कनेक्ट के लिए तैयार हूँ।"
                lower.startsWith("ta") -> "வணக்கம்! நான் உங்கள் லவ்பாட் துணை."
                lower.startsWith("te") -> "నమస్కారం! నేను మీ లవ్‌బాట్ సహాయకుడిని."
                lower.startsWith("es") -> "¡Hola! Estoy listo para ayudarte en LoveBot Connect."
                lower.startsWith("fr") -> "Bonjour ! Je suis prêt pour LoveBot Connect."
                lower.startsWith("de") -> "Hallo! Ich bin bereit für LoveBot Connect."
                lower.startsWith("ko") -> "안녕하세요! 러브봇 커넥트 준비가 되었습니다."
                lower.startsWith("it") -> "Ciao! Sono pronto per LoveBot Connect."
                lower.startsWith("pt") -> "Olá! Estou pronto para o LoveBot Connect."
                lower.startsWith("pl") -> "Cześć! Jestem gotowy na LoveBot Connect."
                lower.startsWith("ru") -> "Привет! Я готов к работе в LoveBot Connect."
                lower.startsWith("ar") -> "مرحباً! أنا جاهز لمساعدتك في لاف بوت كونكت."
                lower.startsWith("zh") -> "你好！我已经准备好为你服务了。"
                else -> "Hello! I am $cleanName, ready for LoveBot Connect."
            }
        }

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }
}
