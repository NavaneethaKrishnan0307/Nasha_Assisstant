package com.lovebot.connect

import android.content.SharedPreferences
import com.lovebot.connect.assistant.hardware.HttpEsp32AudioTransmitter
import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.VoiceSettings
import com.lovebot.connect.assistant.repository.AssistantRepository
import com.lovebot.connect.assistant.repository.NashaAiResult
import com.lovebot.connect.assistant.viewmodel.VoiceAssistantViewModel
import com.lovebot.connect.assistant.voice.DecodedWavAudio
import com.lovebot.connect.assistant.voice.DynamicVoiceTtsClient
import com.lovebot.connect.assistant.voice.KokoroModelManager
import com.lovebot.connect.assistant.voice.KokoroVoiceCatalog
import com.lovebot.connect.assistant.voice.LocalNeuralTtsEngine
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.assistant.voice.SpeechCallbacks
import com.lovebot.connect.assistant.voice.SpeechClient
import com.lovebot.connect.assistant.voice.TtsClient
import com.lovebot.connect.assistant.voice.VoiceEntry
import com.lovebot.connect.assistant.voice.VoiceEntryKind
import com.lovebot.connect.assistant.voice.VoiceRegistryParser
import com.lovebot.connect.assistant.voice.WavAudioDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceStudioTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ------------------------------------------------------------
    // 1. VoiceRegistryParser & bundled voice_registry.json
    // ------------------------------------------------------------

    @Test
    fun bundledVoiceRegistryJson_parsesModelsAndSamplesAccurately() {
        val registryFile = listOf(
            File("app/src/main/assets/voice_registry.json"),
            File("src/main/assets/voice_registry.json")
        ).firstOrNull { it.exists() }
        assertNotNull("Expected bundled voice_registry.json to exist in assets", registryFile)

        val snapshot = VoiceRegistryParser.parseRegistryJson(registryFile!!.readText(Charsets.UTF_8))

        assertEquals(2, snapshot.detectedModels.size)
        assertTrue(snapshot.detectedModels.all { it.ready })
        assertEquals(44, snapshot.voices.size)
        assertEquals(29, snapshot.synthesizableVoices.size)
        assertEquals(15, snapshot.audioSamplesOnly.size)

        val jarvis = snapshot.findById("kokoro_bm_george_jarvis")
        assertNotNull(jarvis)
        assertTrue(jarvis!!.canSynthesize)
        assertEquals(VoiceEntryKind.TTS_MODEL_VOICE, jarvis.kind)
        assertEquals("kokoro", jarvis.engine)

        val albaSample = snapshot.findById("sample_alba_english_gb_medium")
        assertNotNull(albaSample)
        assertFalse(albaSample!!.canSynthesize)
        assertEquals(VoiceEntryKind.AUDIO_SAMPLE_ONLY, albaSample.kind)
        assertEquals("sample_only", albaSample.engine)
        assertFalse(albaSample.previewAssetPath.isNullOrBlank())

        val jarvisSample = snapshot.findById("sample_jarvis")
        assertNotNull(jarvisSample)
        assertFalse(jarvisSample!!.canSynthesize)
        assertEquals("kokoro_bm_george_jarvis", jarvisSample.pairedModelVoiceId)
    }

    @Test
    fun healthParser_extractsGatewayAndVoiceboxStatus() {
        val json = """
            {
              "ok": true,
              "voiceboxConnected": true,
              "downloadedModels": ["qwen-custom-voice-0.6B", "kokoro"],
              "summary": {
                "totalVoices": 44,
                "synthesizableVoices": 29,
                "audioSamplesOnly": 15
              },
              "voiceboxError": null
            }
        """.trimIndent()

        val health = VoiceRegistryParser.parseHealthJson(json)
        assertTrue(health.gatewayReachable)
        assertTrue(health.voiceboxConnected)
        assertEquals(listOf("qwen-custom-voice-0.6B", "kokoro"), health.downloadedModels)
        assertEquals(29, health.synthesizableCount)
        assertEquals(15, health.sampleOnlyCount)
        assertNull(health.errorMessage)
        assertFalse(health.cloudConfigured)
        assertFalse(health.wakingUp)

        val cloudHealth = VoiceRegistryParser.parseHealthJson(
            """{"ok":true,"voiceboxConnected":false,"cloudConfigured":true,"wakingUp":true,"voiceboxError":"Waking up"}"""
        )
        assertTrue(cloudHealth.cloudConfigured)
        assertTrue(cloudHealth.wakingUp)
        assertEquals("Waking up", cloudHealth.errorMessage)
    }

    // ------------------------------------------------------------
    // 2. SharedPrefsVoiceSettingsProvider persistence & voice switching
    // ------------------------------------------------------------

    @Test
    fun settingsProvider_persistsAndRestoresSelectedVoiceAndEsp32Config() {
        val backingMap = mutableMapOf<String, Any?>()
        val prefs1 = InMemorySharedPreferences(backingMap)
        val provider1 = SharedPrefsVoiceSettingsProvider(prefs1)

        // Default initial voice
        val initial = provider1.getVoiceSettings()
        assertEquals(SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_ID, initial.selectedVoiceId)
        assertFalse(initial.esp32AudioSyncEnabled)

        // User picks Qwen3-TTS Ryan and configures ESP32-S3 sync
        val qwenRyan = VoiceEntry(
            id = "qwen_ryan",
            name = "Ryan (Qwen3-TTS)",
            gender = "male",
            language = "English (US)",
            languageTag = "en-US",
            format = "Safetensors (.safetensors)",
            kind = VoiceEntryKind.TTS_MODEL_VOICE,
            engine = "qwen_custom_voice",
            canSynthesize = true,
            fileLocation = "D:\\VoiceboxModels\\huggingface\\hub\\models--Qwen--Qwen3-TTS-12Hz-0.6B-CustomVoice"
        )
        provider1.saveSelectedVoice(qwenRyan)
        provider1.saveVoiceEffect("cute_robot")
        provider1.saveTtsServerUrl("http://192.168.1.45:17860/")
        provider1.saveEsp32SyncSettings(enabled = true, host = "192.168.4.25")

        // Simulate app restart with a fresh SharedPreferences/Provider reading the same persisted map
        val prefs2 = InMemorySharedPreferences(backingMap)
        val provider2 = SharedPrefsVoiceSettingsProvider(prefs2)
        val restored = provider2.getVoiceSettings()

        assertEquals("qwen_ryan", restored.selectedVoiceId)
        assertEquals("Ryan (Qwen3-TTS)", restored.selectedVoiceName)
        assertEquals("qwen_custom_voice", restored.selectedVoiceEngine)
        assertEquals("Male", restored.persona)
        assertEquals("cute_robot", restored.voiceEffect)
        assertEquals("http://192.168.1.45:17860", restored.ttsServerUrl)
        assertTrue(restored.esp32AudioSyncEnabled)
        assertEquals("192.168.4.25", restored.esp32Host)
    }

    // ------------------------------------------------------------
    // 3. WavAudioDecoder & ESP32 16kHz mono PCM conversion
    // ------------------------------------------------------------

    @Test
    fun wavDecoder_parsesResamplesStereo24kHzToMono16kHzAndWrapsRoundTrip() {
        val sampleRate = 24000
        val frames = 240 // 10ms
        val stereoBuf = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val left = (i * 100).toShort()
            val right = (i * 50).toShort()
            stereoBuf.putShort(left)
            stereoBuf.putShort(right)
        }
        val inputAudio = DecodedWavAudio(
            sampleRateHz = sampleRate,
            channels = 2,
            bitsPerSample = 16,
            pcmBytes = stereoBuf.array()
        )

        val wavBytes = WavAudioDecoder.wrapPcmAsWav(inputAudio)
        val parsed = WavAudioDecoder.parseWav(wavBytes)
        assertEquals(24000, parsed.sampleRateHz)
        assertEquals(2, parsed.channels)
        assertEquals(16, parsed.bitsPerSample)
        assertEquals(frames * 4, parsed.pcmBytes.size)

        val mono16k = WavAudioDecoder.toMono16BitPcm(parsed, targetSampleRateHz = 16000)
        assertEquals(16000, mono16k.sampleRateHz)
        assertEquals(1, mono16k.channels)
        assertEquals(16, mono16k.bitsPerSample)
        // 10ms at 16kHz = 160 samples = 320 bytes
        assertEquals(320, mono16k.pcmBytes.size)

        val roundTripped = WavAudioDecoder.parseWav(WavAudioDecoder.wrapPcmAsWav(mono16k))
        assertEquals(mono16k, roundTripped)
    }

    @Test(expected = IllegalArgumentException::class)
    fun wavDecoder_rejectsInvalidContainer() {
        WavAudioDecoder.parseWav("NOT_A_WAV_FILE_PADDING_TO_EXCEED_44_BYTES_1234567890".toByteArray())
    }

    // ------------------------------------------------------------
    // 4. DynamicVoiceTtsClient + MockWebServer
    // ------------------------------------------------------------

    @Test
    fun dynamicVoiceTtsClient_synthesizesWavAndSendsSelectedVoiceId() = runTest {
        val server = MockWebServer()
        val fakePcm = ByteArray(4800) { (it % 120).toByte() } // 100ms @ 24kHz 16-bit mono
        val fakeWav = WavAudioDecoder.wrapPcmAsWav(
            DecodedWavAudio(sampleRateHz = 24000, channels = 1, bitsPerSample = 16, pcmBytes = fakePcm)
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/wav")
                .setBody(Buffer().write(fakeWav))
        )
        server.start()

        try {
            val client = DynamicVoiceTtsClient(
                httpClient = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build(),
                profileId = "profile-abc",
                deviceSecret = "device-secret-xyz-1234"
            )
            val settings = VoiceSettings(
                selectedVoiceId = "kokoro_af_jessica",
                selectedVoiceName = "Jessica (Kokoro)",
                selectedVoiceEngine = "kokoro",
                voiceEffect = "warm_radio",
                pitch = 1.15f,
                speed = 0.95f,
                languageTag = "en-US",
                ttsServerUrl = server.url("/").toString()
            )

            val result = client.synthesizeWavBytes("Hello Captain, ready to assist.", settings)
            assertTrue(result.isSuccess)
            val decoded = result.getOrThrow()
            assertEquals(24000, decoded.sampleRateHz)
            assertEquals(1, decoded.channels)
            assertEquals(4800, decoded.pcmBytes.size)

            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/tts", recorded.path)
            assertEquals("profile-abc", recorded.getHeader("X-LoveBot-Profile-Id"))
            assertEquals("device-secret-xyz-1234", recorded.getHeader("X-LoveBot-Device-Secret"))
            val sent = JSONObject(recorded.body.readUtf8())
            assertEquals("Hello Captain, ready to assist.", sent.getString("text"))
            assertEquals("kokoro_af_jessica", sent.getString("voiceId"))
            assertEquals("warm_radio", sent.getString("voiceEffect"))
            assertEquals("en-US", sent.getString("language"))
            assertEquals("wav", sent.getString("format"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun dynamicVoiceTtsClient_reportsSampleOnlyErrorExplicitlyWithoutFallback() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"audio_sample_only","detail":"Selected voice is an audio sample only without a compatible TTS model."}""")
        )
        server.start()

        try {
            val client = DynamicVoiceTtsClient()
            val settings = VoiceSettings(
                selectedVoiceId = "sample_alba_english_gb_medium",
                ttsServerUrl = server.url("/").toString()
            )
            val result = client.synthesizeWavBytes("Test sample only", settings)
            assertTrue(result.isFailure)
            assertTrue(
                result.exceptionOrNull()?.message?.contains("audio sample only", ignoreCase = true) == true
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun dynamicVoiceTtsClient_reportsServerOfflineExplicitly() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .setBody("""{"detail":"Voicebox local inference engine is offline."}""")
        )
        server.start()

        try {
            val client = DynamicVoiceTtsClient()
            val settings = VoiceSettings(
                selectedVoiceId = "kokoro_af_heart",
                ttsServerUrl = server.url("/").toString()
            )
            val result = client.synthesizeWavBytes("Hello", settings)
            assertTrue(result.isFailure)
            assertTrue(
                result.exceptionOrNull()?.message?.contains("offline", ignoreCase = true) == true
            )
        } finally {
            server.shutdown()
        }
    }

    // ------------------------------------------------------------
    // 5. HttpEsp32AudioTransmitter + MockWebServer
    // ------------------------------------------------------------

    @Test
    fun esp32AudioTransmitter_downsamplesTo16kHzWavAndPostsToPlayAndStop() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("OK"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("STOPPED"))
        server.start()

        try {
            val transmitter = HttpEsp32AudioTransmitter(
                httpClient = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
            )
            val sourceAudio = DecodedWavAudio(
                sampleRateHz = 24000,
                channels = 1,
                bitsPerSample = 16,
                pcmBytes = ByteArray(9600) { (it % 64).toByte() } // 200ms @ 24kHz
            )

            var syncStarted = false
            val result = transmitter.sendSpeechAudio(
                wavAudio = sourceAudio,
                host = server.hostName,
                port = server.port,
                onSyncStart = { syncStarted = true }
            )

            assertTrue(syncStarted)
            assertTrue(result.sentToHardware)
            assertTrue(result.bytesTransferred > 44)

            val playReq = server.takeRequest()
            assertEquals("POST", playReq.method)
            assertEquals("/audio/play", playReq.path)
            assertEquals("16000", playReq.getHeader("X-Sample-Rate"))
            assertEquals("1", playReq.getHeader("X-Channels"))
            assertEquals("16", playReq.getHeader("X-Bits-Per-Sample"))
            val transmittedWav = WavAudioDecoder.parseWav(playReq.body.readByteArray())
            assertEquals(16000, transmittedWav.sampleRateHz)
            assertEquals(1, transmittedWav.channels)

            transmitter.sendStopSignal(host = server.hostName, port = server.port)
            val stopReq = server.takeRequest()
            assertEquals("POST", stopReq.method)
            assertEquals("/audio/stop", stopReq.path)
        } finally {
            server.shutdown()
        }
    }

    // ------------------------------------------------------------
    // 6. VoiceAssistantViewModel switches voices dynamically between turns
    // ------------------------------------------------------------

    @Test
    fun viewModel_usesNewlySelectedVoiceOnSubsequentGemmaReplies() = runTest {
        val prefs = InMemorySharedPreferences()
        val settingsProvider = SharedPrefsVoiceSettingsProvider(prefs)
        val fakeTts = FakeTtsClient()
        val fakeRepo = FakeAssistantRepository { prompt, _ ->
            NashaAiResult.Success("Reply to: $prompt")
        }

        val viewModel = VoiceAssistantViewModel(
            repository = fakeRepo,
            voiceSettingsProvider = settingsProvider,
            speechClient = FakeSpeechClient(),
            ttsClient = fakeTts,
            happyResetDelayMs = 0L
        )

        // First reply uses default Kokoro Heart voice
        viewModel.submitUserPrompt("Hi LoveBot")
        advanceUntilIdle()
        assertEquals("kokoro_af_heart", fakeTts.lastSettings?.selectedVoiceId)

        // User switches voice in Settings to Jarvis (Kokoro BM George)
        settingsProvider.saveSelectedVoice(
            VoiceEntry(
                id = "kokoro_bm_george_jarvis",
                name = "LoveBot - JARVIS AI",
                gender = "male",
                language = "English (UK)",
                languageTag = "en-GB",
                format = "PyTorch (.pth + .pt)",
                kind = VoiceEntryKind.TTS_MODEL_VOICE,
                engine = "kokoro",
                canSynthesize = true,
                fileLocation = "D:\\LoveBotVoices\\jarvis"
            )
        )

        // Next Gemma 3 reply must immediately use the newly selected voice
        viewModel.submitUserPrompt("What time is it?")
        advanceUntilIdle()
        assertEquals("kokoro_bm_george_jarvis", fakeTts.lastSettings?.selectedVoiceId)
        assertEquals("LoveBot - JARVIS AI", viewModel.uiState.value.voiceSettings.selectedVoiceName)
    }

    // ------------------------------------------------------------
    // 7. Option 2: On-Device Kokoro-82M Catalog, Model Discovery & Local Routing
    // ------------------------------------------------------------

    @Test
    fun kokoroVoiceCatalog_resolvesSpeakerIdsEffectsAndLanguageCodes() {
        assertEquals(3, KokoroVoiceCatalog.resolveSpeakerId("kokoro_af_heart"))
        assertEquals(2, KokoroVoiceCatalog.resolveSpeakerId("kokoro_af_bella"))
        assertEquals(4, KokoroVoiceCatalog.resolveSpeakerId("kokoro_af_jessica"))
        assertEquals(11, KokoroVoiceCatalog.resolveSpeakerId("kokoro_am_adam"))
        assertEquals(26, KokoroVoiceCatalog.resolveSpeakerId("kokoro_bm_george_jarvis"))
        assertEquals(26, KokoroVoiceCatalog.resolveSpeakerId("bm_george"))
        assertTrue(KokoroVoiceCatalog.isKokoroVoice("kokoro_af_heart", "kokoro"))
        assertTrue(KokoroVoiceCatalog.isKokoroVoice("bm_george", null))
        assertFalse(KokoroVoiceCatalog.isKokoroVoice("qwen_ryan", "qwen_custom_voice"))

        assertEquals("en-us", KokoroVoiceCatalog.resolveKokoroLangCode("kokoro_af_heart"))
        assertEquals("en-gb", KokoroVoiceCatalog.resolveKokoroLangCode("kokoro_bm_george_jarvis"))
        assertEquals("hi", KokoroVoiceCatalog.resolveKokoroLangCode("hf_alpha"))

        val decoded = KokoroVoiceCatalog.floatSamplesToDecodedWav(
            samples = floatArrayOf(0.5f, Float.NaN, -0.5f, 1.4f),
            sampleRateHz = 24000,
            voiceEffect = "warm_radio"
        )
        assertEquals(24000, decoded.sampleRateHz)
        assertEquals(1, decoded.channels)
        assertEquals(16, decoded.bitsPerSample)
        assertEquals(8, decoded.pcmBytes.size)
    }

    @Test
    fun dynamicVoiceTtsClient_prefersLocalKokoroWhenReadyWithoutNetworkCalls() = runTest {
        val localAudio = DecodedWavAudio(
            sampleRateHz = 24000,
            channels = 1,
            bitsPerSample = 16,
            pcmBytes = ByteArray(1600) { (it % 80).toByte() }
        )
        var capturedVoiceId = ""
        val readyLocalEngine = object : LocalNeuralTtsEngine {
            override fun isReady(): Boolean = true
            override suspend fun synthesize(text: String, settings: VoiceSettings): Result<DecodedWavAudio> {
                capturedVoiceId = settings.selectedVoiceId
                return Result.success(localAudio)
            }
            override fun release() = Unit
        }

        val client = DynamicVoiceTtsClient(localEngine = readyLocalEngine)
        val settings = VoiceSettings(
            selectedVoiceId = "kokoro_bm_george_jarvis",
            selectedVoiceEngine = "kokoro",
            ttsServerUrl = SharedPrefsVoiceSettingsProvider.DEFAULT_TTS_SERVER_URL
        )

        val result = client.synthesizeWavBytes("Offline speech check", settings)
        assertTrue(result.isSuccess)
        assertEquals("kokoro_bm_george_jarvis", capturedVoiceId)
        assertEquals(1600, result.getOrThrow().pcmBytes.size)
    }

    @Test
    fun dynamicVoiceTtsClient_promptsDownloadWhenLocalKokoroNotReadyAndUsingDefaultCloudUrl() = runTest {
        val notReadyEngine = object : LocalNeuralTtsEngine {
            override fun isReady(): Boolean = false
            override suspend fun synthesize(text: String, settings: VoiceSettings): Result<DecodedWavAudio> =
                Result.failure(IllegalStateException("not ready"))
            override fun release() = Unit
        }

        val client = DynamicVoiceTtsClient(localEngine = notReadyEngine)
        val settings = VoiceSettings(
            selectedVoiceId = "kokoro_af_heart",
            selectedVoiceEngine = "kokoro",
            ttsServerUrl = SharedPrefsVoiceSettingsProvider.DEFAULT_TTS_SERVER_URL
        )

        val result = client.synthesizeWavBytes("Hello", settings)
        assertTrue(result.isFailure)
        assertTrue(
            result.exceptionOrNull()?.message?.contains("Download Offline Kokoro Pack", ignoreCase = true) == true
        )
    }

    @Test
    fun kokoroModelManager_verifiesExtractedModelDirectory() {
        val tempRoot = kotlin.io.path.createTempDirectory("kokoro_model_test").toFile()
        try {
            val modelDir = File(tempRoot, KokoroModelManager.MODEL_FOLDER_NAME).apply { mkdirs() }
            File(modelDir, "model.int8.onnx").writeBytes(ByteArray(2 * 1024 * 1024))
            File(modelDir, "voices.bin").writeBytes(ByteArray(2048))
            File(modelDir, "tokens.txt").writeText("a 1\n")
            File(modelDir, "lexicon-us-en.txt").writeText("hello h ə l oʊ\n")
            File(modelDir, "espeak-ng-data").mkdirs()

            val resolved = KokoroModelManager.resolveModelPaths(tempRoot)
            assertNotNull(resolved)
            assertEquals("model.int8.onnx", resolved!!.modelFile.name)
            assertTrue(resolved.lexiconArg.contains("lexicon-us-en.txt"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun dynamicVoiceTtsClient_splitsParagraphsIntoSentencesAndLongClauses() {
        val paragraph = "Stars are huge glowing spheres of hot plasma held together by gravity! " +
            "They shine because nuclear fusion turns hydrogen into helium inside their cores.\n" +
            "Can we see them clearly tonight? Yes, look up after sunset."
        val sentences = DynamicVoiceTtsClient.splitIntoSpeechSentences(paragraph)
        assertTrue("Expected multiple sentences for pipelined synthesis", sentences.size >= 3)
        assertTrue(sentences.first().startsWith("Stars are huge glowing spheres"))
        assertTrue(sentences.last().contains("sunset"))

        val longClause = List(45) { "word$it" }.joinToString(" ")
        val splitClause = DynamicVoiceTtsClient.splitIntoSpeechSentences(longClause)
        assertTrue("Expected oversized clause to split into <= 220 char chunks", splitClause.size >= 2)
        assertTrue(splitClause.all { it.length <= 220 })
        assertEquals(longClause, splitClause.joinToString(" "))
    }

    // ------------------------------------------------------------
    // Test fakes
    // ------------------------------------------------------------

    private class FakeAssistantRepository(
        private val handler: suspend (String, List<AssistantMessage>) -> NashaAiResult
    ) : AssistantRepository {
        override suspend fun sendMessage(
            message: String,
            sessionHistory: List<AssistantMessage>
        ): NashaAiResult = handler(message, sessionHistory)
    }

    private class FakeSpeechClient : SpeechClient {
        override fun isRecognitionAvailable(): Boolean = true
        override fun startListening(languageTag: String, callbacks: SpeechCallbacks) = Unit
        override fun cancelListening() = Unit
        override fun destroy() = Unit
    }

    private class FakeTtsClient : TtsClient {
        var lastSettings: VoiceSettings? = null

        override fun initialize(onReady: (Boolean) -> Unit) = onReady(true)

        override fun speak(
            text: String,
            settings: VoiceSettings,
            onStart: () -> Unit,
            onDone: () -> Unit,
            onError: (String) -> Unit
        ) {
            lastSettings = settings
            onStart()
            onDone()
        }

        override fun stop() = Unit
        override fun shutdown() = Unit
    }

    private class InMemorySharedPreferences(
        private val values: MutableMap<String, Any?> = mutableMapOf()
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (values[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            defValues
        override fun getInt(key: String?, defValue: Int): Int = (values[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (values[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (values[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (values[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) values.clear()
                values.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
