package com.lovebot.connect

import android.content.SharedPreferences
import com.lovebot.connect.assistant.hardware.HttpEsp32AudioTransmitter
import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.VoiceSettings
import com.lovebot.connect.assistant.repository.AssistantRepository
import com.lovebot.connect.assistant.repository.NashaAiResult
import com.lovebot.connect.assistant.viewmodel.VoiceAssistantViewModel
import com.lovebot.connect.assistant.voice.CompositeLocalNeuralTtsEngine
import com.lovebot.connect.assistant.voice.DecodedWavAudio
import com.lovebot.connect.assistant.voice.DynamicVoiceTtsClient
import com.lovebot.connect.assistant.voice.KokoroModelManager
import com.lovebot.connect.assistant.voice.KokoroVoiceCatalog
import com.lovebot.connect.assistant.voice.LocalNeuralTtsEngine
import com.lovebot.connect.assistant.voice.OnnxMetadataPatcher
import com.lovebot.connect.assistant.voice.PiperModelManager
import com.lovebot.connect.assistant.voice.PiperOnnxMetadata
import com.lovebot.connect.assistant.voice.PiperVoiceCatalog
import com.lovebot.connect.assistant.voice.PiperVoiceDownloadState
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.assistant.voice.SpeechCallbacks
import com.lovebot.connect.assistant.voice.SpeechClient
import com.lovebot.connect.assistant.voice.StreamingAudioSink
import com.lovebot.connect.assistant.voice.TtsClient
import com.lovebot.connect.assistant.voice.VoiceEntry
import com.lovebot.connect.assistant.voice.VoiceEntryKind
import com.lovebot.connect.assistant.voice.VoiceRegistryParser
import com.lovebot.connect.assistant.voice.VoiceSamplePlayer
import com.lovebot.connect.assistant.voice.WavAudioDecoder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

        val rawJson = registryFile!!.readText(Charsets.UTF_8)
        val snapshot = VoiceRegistryParser.parseRegistryJson(rawJson)

        assertEquals(2, snapshot.detectedModels.size)
        assertTrue(snapshot.detectedModels.all { it.ready })
        assertEquals(30, snapshot.voices.size)
        assertEquals(30, snapshot.synthesizableVoices.size)
        assertEquals(0, snapshot.audioSamplesOnly.size)
        assertTrue(snapshot.voices.none { it.engine == "qwen_custom_voice" })
        assertTrue(snapshot.voices.none { it.isDuplicate })
        assertTrue(snapshot.voices.none { it.name.contains("Duplicate", ignoreCase = true) })
        assertNull(snapshot.findById("sample_jarvis"))
        assertNull(snapshot.findById("sample_jessica"))
        assertNull(snapshot.findById("sample_itsrealfortune_english_en_multi_high_sp0"))
        assertNull(snapshot.findById("sample_16speakers_english_en_medium_sp0"))
        assertTrue(snapshot.voices.none {
            it.name.equals("Fortune", ignoreCase = true) ||
                it.name.equals("Studio Ensemble", ignoreCase = true)
        })
        assertTrue(snapshot.voices.all { it.fileLocation.isBlank() })
        assertFalse(rawJson.contains("VoiceboxModels", ignoreCase = true))

        val jarvis = snapshot.findById("kokoro_bm_george_jarvis")
        assertNotNull(jarvis)
        assertTrue(jarvis!!.canSynthesize)
        assertEquals(VoiceEntryKind.TTS_MODEL_VOICE, jarvis.kind)
        assertEquals("kokoro", jarvis.engine)
        assertEquals("voice_samples/voice_box/jarvis.wav", jarvis.previewAssetPath)

        val jessica = snapshot.findById("kokoro_af_jessica")
        assertNotNull(jessica)
        assertTrue(jessica!!.canSynthesize)
        assertEquals("voice_samples/voice_box/jessica.wav", jessica.previewAssetPath)

        val expectedPiperIds = listOf(
            "piper_alba_en_gb_medium",
            "piper_cori_en_gb_high",
            "piper_elisa_en_us_medium",
            "piper_clara_en_us_medium",
            "piper_evelyn_en_us_high",
            "piper_mei_en_us_high",
            "piper_yua_en_us_medium",
            "piper_librivox_en_au_medium",
            "piper_sydney_custom_en_au_medium",
            "piper_tactical_announcer_en"
        )
        expectedPiperIds.forEach { piperId ->
            val entry = snapshot.findById(piperId)
            assertNotNull("Expected Piper voice $piperId in bundled registry", entry)
            assertTrue("Expected $piperId to be synthesizable", entry!!.canSynthesize)
            assertEquals(VoiceEntryKind.TTS_MODEL_VOICE, entry.kind)
            assertEquals("piper", entry.engine)
            assertFalse("Must not label $piperId as Preview only", entry.notes.contains("Preview only", ignoreCase = true))
            assertFalse(entry.previewAssetPath.isNullOrBlank())
        }
    }

    @Test
    fun registryParser_filtersOutRemovedQwenAndDuplicateEntries() {
        val raw = """
            {
              "detectedModels": [
                {"id":"kokoro-82m","name":"Kokoro 82M","engine":"kokoro","format":"ONNX","location":"","ready":true},
                {"id":"qwen-custom-voice-0.6b","name":"Qwen3-TTS","engine":"qwen_custom_voice","format":"Safetensors","location":"","ready":true}
              ],
              "voices": [
                {"id":"kokoro_af_heart","name":"Heart","gender":"female","language":"English (US)","languageTag":"en-US","format":"ONNX","kind":"tts_model_voice","engine":"kokoro","canSynthesize":true,"fileLocation":""},
                {"id":"qwen_lovebot_men","name":"LoveBot Men","gender":"male","language":"English (US)","languageTag":"en-US","format":"Safetensors","kind":"tts_model_voice","engine":"qwen_custom_voice","canSynthesize":true,"fileLocation":""},
                {"id":"sample_dup","name":"Dup","gender":"unknown","language":"English","languageTag":"en","format":"WAV","kind":"audio_sample_only","engine":"sample_only","canSynthesize":false,"fileLocation":"","isDuplicate":true}
              ]
            }
        """.trimIndent()
        val parsed = VoiceRegistryParser.parseRegistryJson(raw)
        assertEquals(1, parsed.detectedModels.size)
        assertEquals(1, parsed.voices.size)
        assertEquals("kokoro_af_heart", parsed.voices.single().id)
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

        // User picks UK Alice (Kokoro) and configures ESP32-S3 sync
        val aliceUk = VoiceEntry(
            id = "kokoro_bf_alice",
            name = "Alice (Kokoro UK)",
            gender = "female",
            language = "English (UK)",
            languageTag = "en-GB",
            format = "Kokoro-82M Neural",
            kind = VoiceEntryKind.TTS_MODEL_VOICE,
            engine = "kokoro",
            canSynthesize = true,
            fileLocation = ""
        )
        provider1.saveSelectedVoice(aliceUk)
        provider1.saveVoiceEffect("cute_robot")
        provider1.saveTtsServerUrl("http://192.168.1.45:17860/")
        provider1.saveEsp32SyncSettings(enabled = true, host = "192.168.4.25")

        // Simulate app restart with a fresh SharedPreferences/Provider reading the same persisted map
        val prefs2 = InMemorySharedPreferences(backingMap)
        val provider2 = SharedPrefsVoiceSettingsProvider(prefs2)
        val restored = provider2.getVoiceSettings()

        assertEquals("kokoro_bf_alice", restored.selectedVoiceId)
        assertEquals("Alice (Kokoro UK)", restored.selectedVoiceName)
        assertEquals("kokoro", restored.selectedVoiceEngine)
        assertEquals("Female", restored.persona)
        assertEquals("cute_robot", restored.voiceEffect)
        assertEquals("http://192.168.1.45:17860", restored.ttsServerUrl)
        assertTrue(restored.esp32AudioSyncEnabled)
        assertEquals("192.168.4.25", restored.esp32Host)
    }

    @Test
    fun settingsProvider_migratesRemovedQwenSelectionToDefaultKokoroVoice() {
        val backingMap = mutableMapOf<String, Any?>(
            SharedPrefsVoiceSettingsProvider.KEY_SELECTED_VOICE_ID to "qwen_lovebot_men",
            SharedPrefsVoiceSettingsProvider.KEY_SELECTED_VOICE_NAME to "LoveBot Men",
            SharedPrefsVoiceSettingsProvider.KEY_SELECTED_VOICE_ENGINE to "qwen_custom_voice"
        )
        val provider = SharedPrefsVoiceSettingsProvider(InMemorySharedPreferences(backingMap))
        val settings = provider.getVoiceSettings()
        assertEquals(SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_ID, settings.selectedVoiceId)
        assertEquals(SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_NAME, settings.selectedVoiceName)
        assertEquals(SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_ENGINE, settings.selectedVoiceEngine)
    }

    @Test
    fun settingsProvider_syncsPersonalitySelectionAndPreservesVoiceAcrossIdentitySave() {
        val backingMap = mutableMapOf<String, Any?>(
            SharedPrefsVoiceSettingsProvider.KEY_VOICE_LANGUAGE to "Japanese",
            SharedPrefsVoiceSettingsProvider.KEY_VOICE_SPEED to 1.2f
        )
        val provider = SharedPrefsVoiceSettingsProvider(InMemorySharedPreferences(backingMap))

        val fatherPreset = provider.savePersonalitySelection(
            personalityName = "Father",
            greeting = "I'm proud of you!"
        )
        assertEquals("kokoro_am_michael", fatherPreset.voiceId)
        assertEquals("Male", fatherPreset.personaLabel)

        val afterPersonality = provider.getVoiceSettings()
        assertEquals("kokoro_am_michael", afterPersonality.selectedVoiceId)
        assertEquals("Male", afterPersonality.persona)
        // Personality must be exposed so chat requests can send it to the Worker
        // and get a reply tone matching the selected character.
        assertEquals("Father", afterPersonality.personality)
        assertEquals("Japanese", afterPersonality.languageName)
        assertEquals(1.2f, afterPersonality.speed, 0.001f)
        assertEquals(1.0f, afterPersonality.pitch, 0.001f)

        provider.saveIdentitySettings(
            botName = "Atlas",
            userNickname = "Captain",
            botGreeting = "Welcome back Captain!"
        )

        val afterIdentity = provider.getVoiceSettings()
        assertEquals("Father", afterIdentity.personality)
        assertEquals("Atlas", afterIdentity.botName)
        assertEquals("Captain", afterIdentity.userNickname)
        assertEquals("kokoro_am_michael", afterIdentity.selectedVoiceId)
        assertEquals("Male", afterIdentity.persona)
        assertEquals("Japanese", afterIdentity.languageName)
        assertEquals(1.2f, afterIdentity.speed, 0.001f)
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
                selectedVoiceId = "sample_custom_unlisted",
                selectedVoiceEngine = "sample_only",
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

        // espeak-ng voice identifier mapping (must match files in espeak-ng-data/lang/)
        assertEquals("en", KokoroVoiceCatalog.resolveEspeakVoiceId("en-gb"))
        assertEquals("fr", KokoroVoiceCatalog.resolveEspeakVoiceId("fr-fr"))
        assertEquals("cmn", KokoroVoiceCatalog.resolveEspeakVoiceId("zh"))
        assertEquals("en-us", KokoroVoiceCatalog.resolveEspeakVoiceId("en-us"))
        assertEquals("ja", KokoroVoiceCatalog.resolveEspeakVoiceId("ja"))

        // Verify all 7 British UK voices map to valid Kokoro speaker IDs & espeak "en"
        val ukVoices = listOf(
            "kokoro_bf_alice" to 20,
            "kokoro_bf_emma" to 21,
            "kokoro_bf_isabella" to 22,
            "kokoro_bf_lily" to 23,
            "kokoro_bm_daniel" to 24,
            "kokoro_bm_george_jarvis" to 26,
            "kokoro_bm_lewis" to 27
        )
        ukVoices.forEach { (voiceId, expectedSid) ->
            assertEquals(expectedSid, KokoroVoiceCatalog.resolveSpeakerId(voiceId))
            val lang = KokoroVoiceCatalog.resolveKokoroLangCode(voiceId, "en-US")
            assertEquals("en-gb", lang)
            assertEquals("en", KokoroVoiceCatalog.resolveEspeakVoiceId(lang))
        }

        // Preview phrase cleans technical suffixes cleanly
        assertEquals(
            "Hello! I am Alice, ready for LoveBot Connect.",
            VoiceSamplePlayer.localizedSamplePhrase("en-GB", "Alice (Kokoro UK)")
        )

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
    fun dynamicVoiceTtsClient_warmsUpSharedEngineOnInitializeAndPreservesItOnShutdown() = runTest {
        var warmUpCalled = 0
        var releaseCalled = 0
        val sharedEngine = object : LocalNeuralTtsEngine {
            override fun isReady(): Boolean = true
            override suspend fun warmUp(): Result<Unit> {
                warmUpCalled++
                return Result.success(Unit)
            }
            override suspend fun synthesize(text: String, settings: VoiceSettings): Result<DecodedWavAudio> =
                Result.failure(IllegalStateException("unused"))
            override fun release() {
                releaseCalled++
            }
        }
        val client = DynamicVoiceTtsClient(
            localEngine = sharedEngine,
            releaseLocalEngineOnShutdown = false
        )
        client.initialize { }
        val deadline = System.currentTimeMillis() + 2000L
        while (warmUpCalled == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
        assertTrue(warmUpCalled >= 1)
        client.shutdown()
        assertEquals(0, releaseCalled)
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

    @Test
    fun languageSupport_mapsAll16LanguagesAndRoutesKokoroVsSystemTtsProperly() = runTest {
        val kokoroSupported = listOf(
            "English (US)" to "en-us",
            "English (UK)" to "en-gb",
            "Spanish" to "es",
            "French" to "fr-fr",
            "Japanese" to "ja",
            "Hindi" to "hi",
            "Italian" to "it",
            "Portuguese" to "pt-br",
            "Chinese" to "zh"
        )
        kokoroSupported.forEach { (langName, expectedKokoroLang) ->
            val tag = SharedPrefsVoiceSettingsProvider.resolveLocale(langName).toLanguageTag()
            assertTrue("Expected $langName ($tag) to be supported by Kokoro", KokoroVoiceCatalog.supportsLanguageTag(tag))
            assertEquals(expectedKokoroLang, KokoroVoiceCatalog.resolveKokoroLangCode("kokoro_af_heart", tag))
        }

        val nonKokoroLanguages = listOf("German", "Korean", "Tamil", "Telugu", "Polish", "Russian", "Arabic")
        nonKokoroLanguages.forEach { langName ->
            val tag = SharedPrefsVoiceSettingsProvider.resolveLocale(langName).toLanguageTag()
            assertFalse("Expected $langName ($tag) to NOT use Kokoro", KokoroVoiceCatalog.supportsLanguageTag(tag))
        }

        // Gender-aware speaker switching when non-English language is selected
        assertEquals(37, KokoroVoiceCatalog.resolveSpeakerForLanguage("kokoro_af_heart", isMalePersona = false, languageTag = "ja-JP"))
        assertEquals(41, KokoroVoiceCatalog.resolveSpeakerForLanguage("kokoro_am_adam", isMalePersona = true, languageTag = "ja-JP"))
        assertEquals(31, KokoroVoiceCatalog.resolveSpeakerForLanguage("kokoro_af_heart", isMalePersona = false, languageTag = "hi-IN"))
        // Keep chosen UK Jarvis voice when speaking English
        assertEquals(26, KokoroVoiceCatalog.resolveSpeakerForLanguage("kokoro_bm_george_jarvis", isMalePersona = true, languageTag = "en-US"))

        // Non-Kokoro language (Tamil) must route through fallbackTtsClient with ta-IN instead of English Kokoro
        var fallbackSpokenLang = ""
        var fallbackSpokenText = ""
        val fakeFallbackTts = object : TtsClient {
            override fun initialize(onReady: (Boolean) -> Unit) = onReady(true)
            override fun speak(
                text: String,
                settings: VoiceSettings,
                onStart: () -> Unit,
                onDone: () -> Unit,
                onError: (String) -> Unit
            ) {
                fallbackSpokenLang = settings.languageTag
                fallbackSpokenText = text
                onStart()
                onDone()
            }
            override fun stop() = Unit
            override fun shutdown() = Unit
        }

        val client = DynamicVoiceTtsClient(fallbackTtsClient = fakeFallbackTts)
        var done = false
        val session = client.startStreamingSession(
            settings = VoiceSettings(
                selectedVoiceId = "kokoro_af_heart",
                selectedVoiceEngine = "kokoro",
                languageName = "Tamil",
                languageTag = "ta-IN"
            ),
            onStart = {},
            onDone = { done = true },
            onError = {}
        )
        session.enqueueChunk("வணக்கம்!")
        session.finishInput()
        advanceUntilIdle()
        assertTrue(done)
        assertEquals("ta-IN", fallbackSpokenLang)
        assertEquals("வணக்கம்!", fallbackSpokenText)
    }

    @Test
    fun kokoroCatalog_removesDcOffsetAndAppliesSmoothEdgeRamps() {
        // Constant +0.4f DC bias should be removed and edges ramped near zero to avoid clicks
        val samples = FloatArray(1000) { 0.4f }
        val decoded = KokoroVoiceCatalog.floatSamplesToDecodedWav(samples, 24000, "natural")
        val buf = ByteBuffer.wrap(decoded.pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val firstSample = buf.getShort(0).toInt()
        val midSample = buf.getShort(500 * 2).toInt()
        val lastSample = buf.getShort(999 * 2).toInt()
        assertEquals(0, firstSample)
        assertTrue("DC bias should be removed in middle of buffer", kotlin.math.abs(midSample) <= 2)
        assertTrue("Tail sample should ramp smoothly near zero", kotlin.math.abs(lastSample) <= 10)
    }

    @Test
    fun dynamicVoiceTtsClient_streamsChunksConcurrentlyInFifoOrderOverSingleSink() = runTest {
        val synthesizedOrder = mutableListOf<String>()
        val firstChunkWritten = CompletableDeferred<Unit>()
        var openCount = 0
        var writtenBytesTotal = 0
        var openedSpeed = -1f
        var started = false
        var finished = false

        val fakeLocal = object : LocalNeuralTtsEngine {
            override fun isReady(): Boolean = true
            override suspend fun synthesize(text: String, settings: VoiceSettings): Result<DecodedWavAudio> {
                synthesizedOrder.add(text)
                val marker = (synthesizedOrder.size and 0x7F).toByte()
                return Result.success(
                    DecodedWavAudio(
                        sampleRateHz = 24000,
                        channels = 1,
                        bitsPerSample = 16,
                        pcmBytes = ByteArray(1000) { marker }
                    )
                )
            }
            override fun release() = Unit
        }

        val fakeSink = object : StreamingAudioSink {
            override fun open(sampleRateHz: Int, channels: Int, pitch: Float, speed: Float) {
                openCount++
                openedSpeed = speed
            }
            override fun write(pcmBytes: ByteArray, offset: Int, length: Int, isCancelled: () -> Boolean): Int {
                writtenBytesTotal += length
                if (!firstChunkWritten.isCompleted) {
                    firstChunkWritten.complete(Unit)
                }
                return length
            }
            override fun drainAndClose(totalWrittenFrames: Long, sampleRateHz: Int, speed: Float, isCancelled: () -> Boolean) = Unit
            override fun stopAndRelease() = Unit
        }

        val client = DynamicVoiceTtsClient(
            localEngine = fakeLocal,
            audioSinkFactory = { fakeSink }
        )

        val session = client.startStreamingSession(
            settings = VoiceSettings(
                selectedVoiceId = "kokoro_af_heart",
                selectedVoiceEngine = "kokoro",
                languageName = "English (US)",
                languageTag = "en-US",
                speed = 1.25f,
                pitch = 1.0f
            ),
            onStart = { started = true },
            onDone = { finished = true },
            onError = { error -> throw AssertionError("Unexpected error: $error") }
        )

        // Chunk 1 arrives while remaining LLM text is still generating
        session.enqueueChunk("First chunk starts speaking now.")
        firstChunkWritten.await()
        assertTrue("Playback must start before finishInput() is called", started)
        assertFalse(finished)

        // Chunk 2 arrives later and uses the SAME open AudioTrack sink without reopening
        session.enqueueChunk("Second chunk continues seamlessly.")
        session.finishInput()

        // Wait briefly for IO pipeline completion
        val deadline = System.currentTimeMillis() + 3000L
        while (!finished && System.currentTimeMillis() < deadline) {
            Thread.sleep(15L)
        }

        assertTrue(finished)
        assertEquals(1, openCount)
        assertEquals(1.0f, openedSpeed, 0.001f)
        assertEquals(2000, writtenBytesTotal)
        assertEquals(
            listOf("First chunk starts speaking now.", "Second chunk continues seamlessly."),
            synthesizedOrder
        )
    }

    // ------------------------------------------------------------
    // 8. Option 2: Piper Voices, Tactical Announcer, Removal & Shared Config
    // ------------------------------------------------------------

    @Test
    fun registryParser_excludesFortuneAndStudioEnsembleAndUpgradesLegacyPiperIds() {
        val raw = """
            {
              "detectedModels": [
                {"id":"kokoro-82m","name":"Kokoro 82M","engine":"kokoro","format":"ONNX","location":"","ready":true}
              ],
              "voices": [
                {"id":"sample_itsrealfortune_english_en_multi_high_sp0","name":"Fortune","gender":"unknown","language":"English","languageTag":"en","format":"Reference Audio","kind":"audio_sample_only","engine":"sample_only","canSynthesize":false,"fileLocation":""},
                {"id":"sample_16speakers_english_en_medium_sp0","name":"Studio Ensemble","gender":"multi","language":"English","languageTag":"en","format":"Reference Audio","kind":"audio_sample_only","engine":"sample_only","canSynthesize":false,"fileLocation":""},
                {"id":"sample_annonceur_counter_strike_source_english_en","name":"Tactical Announcer","gender":"male","language":"English","languageTag":"en","format":"Reference Audio","kind":"audio_sample_only","engine":"sample_only","canSynthesize":false,"fileLocation":""}
              ]
            }
        """.trimIndent()
        val parsed = VoiceRegistryParser.parseRegistryJson(raw)
        assertEquals(1, parsed.voices.size)
        val tactical = parsed.voices.single()
        assertEquals("piper_tactical_announcer_en", tactical.id)
        assertEquals("piper", tactical.engine)
        assertEquals(VoiceEntryKind.TTS_MODEL_VOICE, tactical.kind)
        assertTrue(tactical.canSynthesize)
    }

    @Test
    fun settingsProvider_migratesRemovedVoicesAndPersistsModelPathAndSpeakerId() {
        // Removed Fortune & Studio Ensemble must never remain selectable
        listOf(
            "sample_itsrealfortune_english_en_multi_high_sp0" to "Fortune",
            "sample_16speakers_english_en_medium_sp0" to "Studio Ensemble"
        ).forEach { (badId, badName) ->
            val prefs = InMemorySharedPreferences(
                mutableMapOf(
                    SharedPrefsVoiceSettingsProvider.KEY_SELECTED_VOICE_ID to badId,
                    SharedPrefsVoiceSettingsProvider.KEY_SELECTED_VOICE_NAME to badName,
                    SharedPrefsVoiceSettingsProvider.KEY_SELECTED_VOICE_ENGINE to "sample_only",
                    SharedPrefsVoiceSettingsProvider.KEY_SELECTED_VOICE_MODEL_PATH to "/stale/path.onnx",
                    SharedPrefsVoiceSettingsProvider.KEY_SELECTED_SPEAKER_ID to 5
                )
            )
            val migrated = SharedPrefsVoiceSettingsProvider(prefs).getVoiceSettings()
            assertEquals(SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_ID, migrated.selectedVoiceId)
            assertEquals(SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_NAME, migrated.selectedVoiceName)
            assertEquals("", migrated.selectedVoiceModelPath)
            assertEquals(3, migrated.selectedSpeakerId)
        }

        // Legacy Tactical Announcer ID upgrades seamlessly to Piper
        val legacyPrefs = InMemorySharedPreferences(
            mutableMapOf(
                SharedPrefsVoiceSettingsProvider.KEY_SELECTED_VOICE_ID to "sample_annonceur_counter_strike_source_english_en",
                SharedPrefsVoiceSettingsProvider.KEY_SELECTED_VOICE_NAME to "Tactical Announcer",
                SharedPrefsVoiceSettingsProvider.KEY_SELECTED_VOICE_ENGINE to "sample_only"
            )
        )
        val upgraded = SharedPrefsVoiceSettingsProvider(legacyPrefs).getVoiceSettings()
        assertEquals("piper_tactical_announcer_en", upgraded.selectedVoiceId)
        assertEquals("piper", upgraded.selectedVoiceEngine)
        assertEquals(0, upgraded.selectedSpeakerId)

        // Persisting LibriVox AU with speaker 4 and modelPath survives restart
        val store = mutableMapOf<String, Any?>()
        val provider1 = SharedPrefsVoiceSettingsProvider(InMemorySharedPreferences(store))
        val librivoxEntry = VoiceEntry(
            id = "piper_librivox_en_au_medium",
            name = "LibriVox AU",
            gender = "multi",
            language = "English (AU)",
            languageTag = "en-AU",
            format = "Piper VITS Neural",
            kind = VoiceEntryKind.TTS_MODEL_VOICE,
            engine = "piper",
            canSynthesize = true,
            fileLocation = ""
        )
        provider1.saveSelectedVoice(
            entry = librivoxEntry,
            modelPath = "/data/user/0/com.lovebot.connect/files/piper_tts/piper_librivox_en_au_medium/model.onnx",
            speakerId = 4
        )
        provider1.saveSelectedSpeakerId("piper_librivox_en_au_medium", 7)

        val provider2 = SharedPrefsVoiceSettingsProvider(InMemorySharedPreferences(store))
        val restored = provider2.getVoiceSettings()
        assertEquals("piper_librivox_en_au_medium", restored.selectedVoiceId)
        assertEquals("piper", restored.selectedVoiceEngine)
        assertEquals("/data/user/0/com.lovebot.connect/files/piper_tts/piper_librivox_en_au_medium/model.onnx", restored.selectedVoiceModelPath)
        assertEquals(7, restored.selectedSpeakerId)
    }

    @Test
    fun piperVoiceCatalog_buildsTokensSkippingDiphthongsAndValidatesAll10Specs() {
        assertEquals(10, PiperVoiceCatalog.SPECS.size)
        val names = PiperVoiceCatalog.SPECS.map { it.displayName }.toSet()
        listOf(
            "Alba", "Cori", "Elisa", "Clara", "Evelyn",
            "Mei", "Yua", "LibriVox AU", "Sydney Custom", "Tactical Announcer"
        ).forEach { expected ->
            assertTrue("Missing $expected in PiperVoiceCatalog", expected in names)
        }

        // Speaker clamping for LibriVox AU (10 speakers) & Tactical Announcer (locked to 0)
        assertEquals(9, PiperVoiceCatalog.resolveSpeakerId("piper_librivox_en_au_medium", 99))
        assertEquals(3, PiperVoiceCatalog.resolveSpeakerId("piper_librivox_en_au_medium", 3))
        assertEquals(0, PiperVoiceCatalog.resolveSpeakerId("piper_tactical_announcer_en", 5))

        // Token generation must skip \n and multi-codepoint diphthongs like aɪ / oʊ
        val sampleJson = """
            {
              "audio": {"sample_rate": 22500},
              "espeak": {"voice": "en-gb-x-rp"},
              "num_speakers": 10,
              "inference": {"noise_scale": 0.667, "length_scale": 1.0, "noise_w": 0.8},
              "phoneme_id_map": {
                "_": [0],
                "^": [1],
                "$": [2],
                " ": [3],
                "\n": [99],
                "a": [14],
                "aɪ": [158],
                "oʊ": [162]
              }
            }
        """.trimIndent()
        val meta = PiperVoiceCatalog.extractConfigMetadata(
            sampleJson,
            PiperVoiceCatalog.findSpec("piper_librivox_en_au_medium")!!
        )
        assertEquals(22050, meta.sampleRateHz)
        assertEquals(10, meta.numSpeakers)
        assertEquals("en-gb-x-rp", meta.espeakVoice)

        val tokens = PiperVoiceCatalog.buildTokensTxtFromOnnxJson(sampleJson)
        val lines = tokens.lines().filter { it.isNotEmpty() }
        assertEquals(listOf("_ 0", "^ 1", "$ 2", "  3", "a 14"), lines)
        assertFalse(tokens.contains("aɪ"))
        assertFalse(tokens.contains("oʊ"))
        assertFalse(tokens.contains("99"))
    }

    @Test
    fun onnxMetadataPatcher_appendsRequiredPiperPropsIdempotently() {
        val tempFile = kotlin.io.path.createTempFile("piper_test", ".onnx").toFile()
        try {
            // Minimal valid protobuf ModelProto: field 1 (ir_version=8), field 2 (producer_name="pytorch")
            val protoOut = ByteArrayOutputStream()
            // field 1 varint = 8 -> 0x08 0x08
            protoOut.write(byteArrayOf(0x08, 0x08))
            // field 2 length-delimited "pytorch" -> 0x12 0x07 ...
            val prod = "pytorch".toByteArray(Charsets.UTF_8)
            protoOut.write(byteArrayOf(0x12, prod.size.toByte()))
            protoOut.write(prod)
            tempFile.writeBytes(protoOut.toByteArray())

            assertTrue(OnnxMetadataPatcher.readMetadataProps(tempFile).isEmpty())

            val meta = PiperOnnxMetadata(
                sampleRateHz = 32000,
                numSpeakers = 1,
                espeakVoice = "en-us",
                noiseScale = 1.0f,
                lengthScale = 1.0f,
                noiseScaleW = 0.5f
            )
            OnnxMetadataPatcher.ensurePiperMetadata(tempFile, meta, "English")

            val readBack = OnnxMetadataPatcher.readMetadataProps(tempFile)
            assertEquals("piper", readBack["comment"])
            assertEquals("32000", readBack["sample_rate"])
            assertEquals("1", readBack["n_speakers"])
            assertEquals("English", readBack["language"])
            assertEquals("en-us", readBack["voice"])
            assertEquals("1", readBack["has_espeak"])
            assertEquals("vits", readBack["model_type"])

            val sizeAfterFirstPatch = tempFile.length()
            // Re-running must be a no-op (idempotent)
            OnnxMetadataPatcher.ensurePiperMetadata(tempFile, meta, "English")
            assertEquals(sizeAfterFirstPatch, tempFile.length())
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun piperModelManager_downloadsSingleVoiceReusesLocalAndHandlesErrors() {
        val tempRoot = kotlin.io.path.createTempDirectory("piper_mgr_test").toFile()
        val filesDir = File(tempRoot, "files").apply { mkdirs() }
        val cacheDir = File(tempRoot, "cache").apply { mkdirs() }
        val kokoroDir = File(filesDir, "kokoro_tts").apply { mkdirs() }

        // Build a valid tiny espeak-ng-data.tar.bz2 in memory
        val espeakArchiveBytes = buildTestTarBz2(
            mapOf(
                "espeak-ng-data/phontab" to byteArrayOf(1, 2, 3),
                "espeak-ng-data/phonindex" to byteArrayOf(1, 2, 3),
                "espeak-ng-data/phondata" to byteArrayOf(1, 2, 3),
                "espeak-ng-data/intonations" to byteArrayOf(1, 2, 3),
                "espeak-ng-data/lang/gmw/en-GB-x-rp" to "name english-rp\n".toByteArray()
            )
        )

        // Valid minimal protobuf ONNX (> 1MB so size validation passes)
        val graphPayload = ByteArray(1_100_000) { 0x41 }
        val onnxStream = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x08, 0x08))
            // field 7 wire type 2 => (7<<3)|2 = 0x3A
            write(0x3A)
            var v = graphPayload.size
            while ((v and 0x7F.inv()) != 0) {
                write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            write(v and 0x7F)
            write(graphPayload)
        }.toByteArray()

        val elisaJson = """
            {
              "audio": {"sample_rate": 22050},
              "espeak": {"voice": "en-us"},
              "num_speakers": 1,
              "inference": {"noise_scale": 0.667, "length_scale": 1.0, "noise_w": 0.8},
              "phoneme_id_map": {"_": [0], " ": [3], "a": [14]}
            }
        """.trimIndent()

        val server = MockWebServer()
        val requestCounter = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestCounter.incrementAndGet()
                return when (request.path) {
                    "/espeak-ng-data.tar.bz2" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(espeakArchiveBytes))
                    "/elisa.onnx.json" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(elisaJson)
                    "/elisa.onnx" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(onnxStream))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        try {
            // Rewrite spec URLs? Test PiperModelManager with a mock server interceptor pointing HF/GitHub requests to MockWebServer
            val routingClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val orig = chain.request()
                    val urlStr = orig.url.toString()
                    val mappedPath = when {
                        urlStr.endsWith("espeak-ng-data.tar.bz2") -> "/espeak-ng-data.tar.bz2"
                        urlStr.endsWith("en_US-elisa-medium.onnx.json") -> "/elisa.onnx.json"
                        urlStr.endsWith("en_US-elisa-medium.onnx") -> "/elisa.onnx"
                        else -> "/missing"
                    }
                    val redirected = orig.newBuilder()
                        .url(server.url(mappedPath))
                        .build()
                    chain.proceed(redirected)
                }
                .build()

            val manager = PiperModelManager(
                filesRootDir = filesDir,
                cacheRootDir = cacheDir,
                kokoroBaseDir = kokoroDir,
                httpClient = routingClient,
                espeakArchiveUrl = server.url("/espeak-ng-data.tar.bz2").toString()
            )

            // 1. Download ONLY Elisa
            val done = CompletableDeferred<Result<Unit>>()
            manager.startDownload(
                voiceId = "piper_elisa_en_us_medium",
                onComplete = { done.complete(Result.success(Unit)) },
                onError = { err -> done.complete(Result.failure(IllegalStateException(err))) }
            )
            val outcome = kotlinx.coroutines.runBlocking { done.await() }
            assertTrue(outcome.isSuccess)
            assertTrue(manager.getVoiceState("piper_elisa_en_us_medium") is PiperVoiceDownloadState.Ready)
            // Other voices remain NotDownloaded
            assertTrue(manager.getVoiceState("piper_cori_en_gb_high") is PiperVoiceDownloadState.NotDownloaded)
            assertTrue(manager.getVoiceState("piper_tactical_announcer_en") is PiperVoiceDownloadState.NotDownloaded)

            // Patched metadata and tokens.txt exist in Elisa folder
            val elisaPaths = manager.currentModelPaths("piper_elisa_en_us_medium")!!
            val patchedProps = OnnxMetadataPatcher.readMetadataProps(elisaPaths.modelFile)
            assertEquals("piper", patchedProps["comment"])
            assertEquals("22050", patchedProps["sample_rate"])
            assertTrue(elisaPaths.tokensFile.readText().contains("a 14"))

            // 2. Reuse existing files without any network calls
            val callsBeforeReuse = requestCounter.get()
            val reuseDone = CompletableDeferred<Boolean>()
            manager.startDownload(
                voiceId = "piper_elisa_en_us_medium",
                onComplete = { reuseDone.complete(true) }
            )
            assertTrue(kotlinx.coroutines.runBlocking { reuseDone.await() })
            assertEquals(callsBeforeReuse, requestCounter.get())

            // 3. Error state when another voice URL returns HTTP 404
            val errDone = CompletableDeferred<String>()
            manager.startDownload(
                voiceId = "piper_mei_en_us_high",
                onError = { msg -> errDone.complete(msg) }
            )
            val errMsg = kotlinx.coroutines.runBlocking { errDone.await() }
            assertTrue(errMsg.contains("404"))
            assertTrue(manager.getVoiceState("piper_mei_en_us_high") is PiperVoiceDownloadState.Error)
        } finally {
            server.shutdown()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun compositeEngine_routesTacticalAnnouncerAndPiperVoicesOffline() = runTest {
        val piperAudio = DecodedWavAudio(
            sampleRateHz = 22050,
            channels = 1,
            bitsPerSample = 16,
            pcmBytes = ByteArray(1200) { 0x11 }
        )
        var capturedPiperVoice = ""
        var capturedSpeaker = -1
        val fakeKokoro = object : LocalNeuralTtsEngine {
            override fun isReady(): Boolean = false
            override suspend fun synthesize(text: String, settings: VoiceSettings): Result<DecodedWavAudio> =
                Result.failure(IllegalStateException("Kokoro should not be called for Piper"))
            override fun release() = Unit
        }
        val fakePiper = object : LocalNeuralTtsEngine {
            override fun isReady(): Boolean = true
            override suspend fun synthesize(text: String, settings: VoiceSettings): Result<DecodedWavAudio> {
                capturedPiperVoice = settings.selectedVoiceId
                capturedSpeaker = settings.selectedSpeakerId
                return Result.success(piperAudio)
            }
            override fun release() = Unit
        }

        val composite = CompositeLocalNeuralTtsEngine(fakeKokoro, fakePiper)
        val client = DynamicVoiceTtsClient(localEngine = composite)
        val tacticalSettings = VoiceSettings(
            selectedVoiceId = "piper_tactical_announcer_en",
            selectedVoiceName = "Tactical Announcer",
            selectedVoiceEngine = "piper",
            selectedSpeakerId = 0,
            languageName = "English",
            languageTag = "en-US"
        )
        val result = client.synthesizeWavBytes("Objective secured.", tacticalSettings)
        assertTrue(result.isSuccess)
        assertEquals("piper_tactical_announcer_en", capturedPiperVoice)
        assertEquals(0, capturedSpeaker)
        assertEquals(1200, result.getOrThrow().pcmBytes.size)
    }

    private fun buildTestTarBz2(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        BZip2CompressorOutputStream(out).use { bzOut ->
            TarArchiveOutputStream(bzOut).use { tarOut ->
                tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                for ((name, bytes) in entries) {
                    val entry = TarArchiveEntry(name)
                    entry.size = bytes.size.toLong()
                    tarOut.putArchiveEntry(entry)
                    tarOut.write(bytes)
                    tarOut.closeArchiveEntry()
                }
            }
        }
        return out.toByteArray()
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
