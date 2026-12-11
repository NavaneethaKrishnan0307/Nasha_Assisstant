package com.lovebot.connect.assistant.voice

import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.lovebot.connect.assistant.model.VoiceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Runs individually downloaded Piper VITS voices (including Tactical Announcer) locally on Android
 * via sherpa-onnx. Caches the active `OfflineTts` session by model path so streamed sentences and
 * repeated replies execute immediately with zero re-initialization overhead.
 */
class SherpaOnnxPiperEngine(
    private val modelManager: PiperModelManager
) : LocalNeuralTtsEngine {

    private val mutex = Mutex()

    @Volatile
    private var offlineTts: OfflineTts? = null

    @Volatile
    private var loadedModelPath: String = ""

    override fun isReady(): Boolean =
        PiperVoiceCatalog.SPECS.any { modelManager.currentModelPaths(it.id) != null }

    fun isReadyFor(voiceId: String?): Boolean =
        modelManager.currentModelPaths(voiceId) != null

    suspend fun warmUpFor(voiceId: String?): Result<Unit> = withContext(Dispatchers.IO) {
        val paths = modelManager.currentModelPaths(voiceId)
            ?: return@withContext Result.failure(
                IllegalStateException("Piper voice model is not downloaded yet.")
            )
        mutex.withLock {
            try {
                ensureInitializedLocked(paths)
                Result.success(Unit)
            } catch (e: UnsatisfiedLinkError) {
                Result.failure(
                    IllegalStateException(
                        "On-device Piper native runtime is unavailable on this ABI (${e.message ?: "UnsatisfiedLinkError"})."
                    )
                )
            } catch (e: Exception) {
                Result.failure(
                    IllegalStateException("On-device Piper warmup failed: ${e.message ?: "unknown error"}")
                )
            }
        }
    }

    override suspend fun synthesize(
        text: String,
        settings: VoiceSettings
    ): Result<DecodedWavAudio> = withContext(Dispatchers.IO) {
        val cleanText = sanitizeForPiper(text)
        if (cleanText.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Text is empty."))
        }

        val spec = PiperVoiceCatalog.findSpec(settings.selectedVoiceId)
            ?: return@withContext Result.failure(
                IllegalStateException("Voice '${settings.selectedVoiceName}' is not a Piper voice.")
            )

        val paths = modelManager.currentModelPaths(spec.id)
            ?: return@withContext Result.failure(
                IllegalStateException(
                    "${spec.displayName} is not downloaded yet. Select it in Voice Settings to download it once for offline speech."
                )
            )

        mutex.withLock {
            try {
                val tts = ensureInitializedLocked(paths)
                val speakerId = PiperVoiceCatalog.resolveSpeakerId(
                    voiceId = spec.id,
                    requestedSpeakerId = settings.selectedSpeakerId
                )
                val speed = settings.speed.coerceIn(0.5f, 2.0f)

                val generated = tts.generateWithConfig(
                    text = cleanText,
                    config = GenerationConfig(
                        sid = speakerId,
                        speed = speed
                    )
                )

                val decoded = KokoroVoiceCatalog.floatSamplesToDecodedWav(
                    samples = generated.samples,
                    sampleRateHz = generated.sampleRate,
                    voiceEffect = settings.voiceEffect
                )
                if (decoded.pcmBytes.isEmpty()) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            "On-device Piper returned empty audio for ${spec.displayName} (speaker $speakerId)."
                        )
                    )
                }
                Result.success(decoded)
            } catch (e: UnsatisfiedLinkError) {
                Result.failure(
                    IllegalStateException(
                        "On-device Piper native runtime is unavailable on this ABI (${e.message ?: "UnsatisfiedLinkError"})."
                    )
                )
            } catch (e: Exception) {
                Result.failure(
                    IllegalStateException("On-device Piper synthesis failed: ${e.message ?: "unknown error"}")
                )
            }
        }
    }

    private fun ensureInitializedLocked(paths: PiperModelPaths): OfflineTts {
        val desiredPath = paths.modelFile.absolutePath
        val existing = offlineTts
        if (existing != null && loadedModelPath == desiredPath) {
            return existing
        }

        try {
            existing?.free()
        } catch (_: Exception) {
        }
        offlineTts = null
        loadedModelPath = ""

        val cpuThreads = Runtime.getRuntime().availableProcessors()
            .coerceIn(2, 4)

        val vitsConfig = OfflineTtsVitsModelConfig(
            model = paths.modelFile.absolutePath,
            lexicon = "",
            tokens = paths.tokensFile.absolutePath,
            dataDir = paths.dataDir.absolutePath,
            dictDir = "",
            noiseScale = paths.noiseScale,
            noiseScaleW = paths.noiseScaleW,
            lengthScale = paths.lengthScale
        )

        val ttsConfig = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = vitsConfig,
                numThreads = cpuThreads,
                debug = false,
                provider = "cpu"
            ),
            maxNumSentences = 1
        )

        val created = OfflineTts(assetManager = null, config = ttsConfig)
        offlineTts = created
        loadedModelPath = desiredPath
        return created
    }

    private fun sanitizeForPiper(raw: String): String {
        return raw
            .replace("—", ", ")
            .replace("–", ", ")
            .replace("…", "...")
            .replace("“", "")
            .replace("”", "")
            .replace("\"", "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    override fun release() {
        try {
            offlineTts?.free()
        } catch (_: Exception) {
        }
        offlineTts = null
        loadedModelPath = ""
    }

    companion object {
        @Volatile
        private var instance: SherpaOnnxPiperEngine? = null

        fun getInstance(modelManager: PiperModelManager): SherpaOnnxPiperEngine {
            return instance ?: synchronized(this) {
                instance ?: SherpaOnnxPiperEngine(modelManager).also { instance = it }
            }
        }
    }
}

/**
 * Unified local neural engine routing Kokoro-82M voices to [kokoroEngine] and individually
 * downloaded Piper VITS voices (including Tactical Announcer) to [piperEngine].
 */
class CompositeLocalNeuralTtsEngine(
    private val kokoroEngine: LocalNeuralTtsEngine,
    private val piperEngine: LocalNeuralTtsEngine
) : LocalNeuralTtsEngine {

    override fun isReady(): Boolean = kokoroEngine.isReady() || piperEngine.isReady()

    fun isReadyFor(settings: VoiceSettings): Boolean {
        return if (PiperVoiceCatalog.isPiperVoice(settings.selectedVoiceId, settings.selectedVoiceEngine)) {
            val piper = piperEngine
            if (piper is SherpaOnnxPiperEngine) {
                piper.isReadyFor(settings.selectedVoiceId)
            } else {
                piper.isReady()
            }
        } else {
            kokoroEngine.isReady()
        }
    }

    suspend fun warmUpFor(settings: VoiceSettings): Result<Unit> {
        return if (PiperVoiceCatalog.isPiperVoice(settings.selectedVoiceId, settings.selectedVoiceEngine)) {
            val piper = piperEngine
            if (piper is SherpaOnnxPiperEngine) {
                piper.warmUpFor(settings.selectedVoiceId)
            } else {
                piper.warmUp()
            }
        } else {
            kokoroEngine.warmUp()
        }
    }

    override suspend fun warmUp(): Result<Unit> {
        if (kokoroEngine.isReady()) {
            kokoroEngine.warmUp()
        }
        return Result.success(Unit)
    }

    override suspend fun synthesize(
        text: String,
        settings: VoiceSettings
    ): Result<DecodedWavAudio> {
        return if (PiperVoiceCatalog.isPiperVoice(settings.selectedVoiceId, settings.selectedVoiceEngine)) {
            piperEngine.synthesize(text, settings)
        } else {
            kokoroEngine.synthesize(text, settings)
        }
    }

    override fun release() {
        kokoroEngine.release()
        piperEngine.release()
    }
}
