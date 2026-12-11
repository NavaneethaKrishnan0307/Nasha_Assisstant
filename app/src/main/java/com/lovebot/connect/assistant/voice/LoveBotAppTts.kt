package com.lovebot.connect.assistant.voice

import android.content.Context
import android.content.SharedPreferences
import com.lovebot.connect.assistant.hardware.HttpEsp32AudioTransmitter
import com.lovebot.connect.assistant.network.NashaAiApiService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Shared app-wide speech coordinator so Home greetings, Personality auditions, Bot Identity
 * auditions, Voice Studio tests, and live Gemma/Gemini responses all use the exact same
 * persistent voice, model path, speaker ID, language, speed, pitch, and on-device engines
 * (Kokoro-82M + individually downloaded Piper VITS models).
 */
class LoveBotAppTts private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val preferences: SharedPreferences by lazy {
        appContext.getSharedPreferences(SharedPrefsVoiceSettingsProvider.PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val settingsProvider: SharedPrefsVoiceSettingsProvider by lazy {
        SharedPrefsVoiceSettingsProvider(preferences)
    }
    private val kokoroModelManager: KokoroModelManager by lazy {
        KokoroModelManager.getInstance(appContext)
    }
    private val piperModelManager: PiperModelManager by lazy {
        PiperModelManager.getInstance(appContext)
    }
    private val kokoroEngine: SherpaOnnxKokoroEngine by lazy {
        SherpaOnnxKokoroEngine.getInstance(kokoroModelManager)
    }
    private val piperEngine: SherpaOnnxPiperEngine by lazy {
        SherpaOnnxPiperEngine.getInstance(piperModelManager)
    }
    private val compositeEngine: CompositeLocalNeuralTtsEngine by lazy {
        CompositeLocalNeuralTtsEngine(kokoroEngine, piperEngine)
    }
    private val registryRepository: VoiceRegistryRepository by lazy {
        VoiceRegistryRepository(appContext)
    }
    private val ttsClient: DynamicVoiceTtsClient by lazy {
        DynamicVoiceTtsClient(
            audioTransmitter = HttpEsp32AudioTransmitter(),
            profileId = settingsProvider.getOrCreateProfileId(),
            deviceSecret = settingsProvider.getOrCreateDeviceSecret(),
            localEngine = compositeEngine,
            context = appContext,
            releaseLocalEngineOnShutdown = false,
            warmUpSettingsProvider = { settingsProvider.getVoiceSettings() }
        ).also { client ->
            client.initialize { }
        }
    }

    fun warmUpIfReady() {
        val current = settingsProvider.getVoiceSettings()
        if (compositeEngine.isReadyFor(current)) {
            scope.launch {
                compositeEngine.warmUpFor(current)
            }
        }
    }

    fun speakWithCurrentSettings(
        text: String,
        customPreferences: SharedPreferences = preferences,
        onStart: () -> Unit = {},
        onDone: () -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        val activeProvider = if (customPreferences === preferences) {
            settingsProvider
        } else {
            SharedPrefsVoiceSettingsProvider(customPreferences)
        }
        val settings = activeProvider.getVoiceSettings()
        ttsClient.speak(
            text = text,
            settings = settings,
            onStart = onStart,
            onDone = onDone,
            onError = onError
        )
    }

    fun syncCloudPreferencesAsync(customPreferences: SharedPreferences = preferences) {
        val activeProvider = if (customPreferences === preferences) {
            settingsProvider
        } else {
            SharedPrefsVoiceSettingsProvider(customPreferences)
        }
        val settings = activeProvider.getVoiceSettings()
        val profileId = activeProvider.getOrCreateProfileId()
        val deviceSecret = activeProvider.getOrCreateDeviceSecret()
        scope.launch {
            registryRepository.syncVoicePreferences(
                workerBaseUrl = NashaAiApiService.DEFAULT_ENDPOINT_URL,
                settings = settings,
                profileId = profileId,
                deviceSecret = deviceSecret
            )
        }
    }

    fun stop() {
        ttsClient.stop()
    }

    companion object {
        @Volatile
        private var instance: LoveBotAppTts? = null

        fun getInstance(context: Context): LoveBotAppTts {
            return instance ?: synchronized(this) {
                instance ?: LoveBotAppTts(context).also { instance = it }
            }
        }
    }
}
