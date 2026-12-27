package com.lovebot.connect.assistant.ui

import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.assistant.hardware.HttpEsp32AudioTransmitter
import com.lovebot.connect.assistant.voice.CompositeLocalNeuralTtsEngine
import com.lovebot.connect.assistant.voice.DynamicVoiceTtsClient
import com.lovebot.connect.assistant.voice.KokoroModelManager
import com.lovebot.connect.assistant.voice.KokoroModelState
import com.lovebot.connect.assistant.voice.KokoroVoiceCatalog
import com.lovebot.connect.assistant.voice.PiperModelManager
import com.lovebot.connect.assistant.voice.PiperVoiceCatalog
import com.lovebot.connect.assistant.voice.PiperVoiceDownloadState
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.assistant.voice.SherpaOnnxKokoroEngine
import com.lovebot.connect.assistant.voice.SherpaOnnxPiperEngine
import com.lovebot.connect.assistant.voice.TtsServerHealth
import com.lovebot.connect.assistant.voice.VoiceEntry
import com.lovebot.connect.assistant.voice.VoiceRegistryRepository
import com.lovebot.connect.assistant.voice.VoiceSamplePlayer
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

@Composable
fun VoiceStudioSettingsSection(
    preferences: SharedPreferences,
    isDark: Boolean
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val primaryPurple = Color(0xFF6745A5)
    val accentGreen = Color(0xFF20A45A)
    val mutedAmberBg = if (isDark) Color(0xFF3E3024) else Color(0xFFFFF5E8)
    val mutedAmberText = if (isDark) Color(0xFFFFCC80) else Color(0xFF9A5B13)
    val errorBg = if (isDark) Color(0xFF3E2335) else Color(0xFFFFEFF4)
    val errorFg = if (isDark) Color(0xFFFFB4CC) else Color(0xFFB3265A)
    val cardBg = if (isDark) Color(0xFF261E33) else Color.White
    val subCardBg = if (isDark) Color(0xFF211A2C) else Color(0xFFFAF8FF)
    val selectedCardBg = if (isDark) Color(0xFF382952) else Color(0xFFEDE3FD)
    val borderColor = if (isDark) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDark) Color.White else Color(0xFF302342)
    val subTextColor = textColor.copy(alpha = 0.72f)

    val settingsProvider = remember(preferences) {
        SharedPrefsVoiceSettingsProvider(preferences)
    }
    val initialSettings = remember(settingsProvider) { settingsProvider.getVoiceSettings() }
    val profileId = remember(settingsProvider) { settingsProvider.getOrCreateProfileId() }
    val deviceSecret = remember(settingsProvider) { settingsProvider.getOrCreateDeviceSecret() }
    val registryRepository = remember(context) {
        VoiceRegistryRepository(context.applicationContext)
    }
    val kokoroModelManager = remember(context) {
        KokoroModelManager.getInstance(context.applicationContext)
    }
    val piperModelManager = remember(context) {
        PiperModelManager.getInstance(context.applicationContext)
    }
    val kokoroState by kokoroModelManager.state.collectAsState()
    val piperStates by piperModelManager.states.collectAsState()

    val localKokoroEngine = remember(kokoroModelManager) {
        SherpaOnnxKokoroEngine.getInstance(kokoroModelManager)
    }
    val localPiperEngine = remember(piperModelManager) {
        SherpaOnnxPiperEngine.getInstance(piperModelManager)
    }
    val compositeLocalEngine = remember(localKokoroEngine, localPiperEngine) {
        CompositeLocalNeuralTtsEngine(localKokoroEngine, localPiperEngine)
    }
    val samplePlayer = remember(context) {
        VoiceSamplePlayer(context.applicationContext)
    }
    val dynamicTtsClient = remember(context, profileId, deviceSecret, compositeLocalEngine, settingsProvider) {
        DynamicVoiceTtsClient(
            audioTransmitter = HttpEsp32AudioTransmitter(),
            profileId = profileId,
            deviceSecret = deviceSecret,
            localEngine = compositeLocalEngine,
            context = context.applicationContext,
            releaseLocalEngineOnShutdown = false,
            warmUpSettingsProvider = { settingsProvider.getVoiceSettings() }
        )
    }

    var pitch by remember { mutableFloatStateOf(initialSettings.pitch) }
    var speed by remember { mutableFloatStateOf(initialSettings.speed) }
    var language by remember { mutableStateOf(initialSettings.languageName) }
    var selectedVoiceId by remember { mutableStateOf(initialSettings.selectedVoiceId) }
    var selectedSpeakerId by remember { mutableIntStateOf(initialSettings.selectedSpeakerId) }
    var voiceEffect by remember { mutableStateOf(initialSettings.voiceEffect) }
    var ttsServerUrl by remember { mutableStateOf(initialSettings.ttsServerUrl) }
    var esp32SyncEnabled by remember { mutableStateOf(initialSettings.esp32AudioSyncEnabled) }
    var esp32Host by remember { mutableStateOf(initialSettings.esp32Host) }

    LaunchedEffect(kokoroState, selectedVoiceId, piperStates) {
        val currentSettings = settingsProvider.getVoiceSettings()
        if (compositeLocalEngine.isReadyFor(currentSettings)) {
            compositeLocalEngine.warmUpFor(currentSettings)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            samplePlayer.release()
            dynamicTtsClient.shutdown()
        }
    }

    var registrySnapshot by remember {
        mutableStateOf(registryRepository.loadBundledSnapshot())
    }
    var serverHealth by remember { mutableStateOf<TtsServerHealth?>(null) }
    var isCheckingServer by remember { mutableStateOf(false) }
    var voiceFilter by remember { mutableStateOf("All") }
    var previewingVoiceId by remember { mutableStateOf<String?>(null) }
    var previewLoadingVoiceId by remember { mutableStateOf<String?>(null) }
    var isSynthesizingTest by remember { mutableStateOf(false) }
    var isPlayingTest by remember { mutableStateOf(false) }
    var voiceFeedbackError by remember { mutableStateOf<String?>(null) }
    var showAdvancedServerSettings by remember { mutableStateOf(esp32SyncEnabled) }

    fun syncCloudPreferences() {
        val current = settingsProvider.getVoiceSettings()
        coroutineScope.launch {
            registryRepository.syncVoicePreferences(
                workerBaseUrl = com.lovebot.connect.assistant.network.NashaAiApiService.DEFAULT_ENDPOINT_URL,
                settings = current,
                profileId = profileId,
                deviceSecret = deviceSecret
            )
        }
    }

    fun refreshFromServer(rescan: Boolean = false) {
        coroutineScope.launch {
            isCheckingServer = true
            voiceFeedbackError = null
            settingsProvider.saveTtsServerUrl(ttsServerUrl)
            val health = registryRepository.checkHealth(ttsServerUrl)
            serverHealth = health
            if (health.gatewayReachable && health.voiceboxConnected) {
                registryRepository.fetchLiveRegistry(
                    serverBaseUrl = ttsServerUrl,
                    rescan = rescan,
                    profileId = profileId,
                    deviceSecret = deviceSecret
                ).onSuccess { live -> registrySnapshot = live }
            }
            isCheckingServer = false
        }
    }

    LaunchedEffect(Unit) {
        refreshFromServer(rescan = false)
    }

    val selectedVoiceEntry = remember(registrySnapshot, selectedVoiceId) {
        registrySnapshot.findById(selectedVoiceId)
            ?: registrySnapshot.synthesizableVoices.firstOrNull()
    }

    val isSelectedVoiceReady = remember(
        selectedVoiceEntry,
        kokoroState,
        piperStates,
        serverHealth
    ) {
        val entry = selectedVoiceEntry ?: return@remember false
        when {
            PiperVoiceCatalog.isPiperVoice(entry.id, entry.engine) ->
                piperStates[entry.id] is PiperVoiceDownloadState.Ready ||
                    piperModelManager.currentModelPaths(entry.id) != null
            KokoroVoiceCatalog.isKokoroVoice(entry.id, entry.engine) ->
                kokoroState is KokoroModelState.Ready || serverHealth?.voiceboxConnected == true
            else -> serverHealth?.voiceboxConnected == true
        }
    }

    val languageList = listOf(
        Triple("English (US)", "🇺🇸", Locale.US),
        Triple("English (UK)", "🇬🇧", Locale.UK),
        Triple("Spanish", "🇪🇸", Locale.forLanguageTag("es-ES")),
        Triple("French", "🇫🇷", Locale.FRANCE),
        Triple("German", "🇩🇪", Locale.GERMANY),
        Triple("Japanese", "🇯🇵", Locale.JAPAN),
        Triple("Korean", "🇰🇷", Locale.KOREA),
        Triple("Hindi", "🇮🇳", Locale.forLanguageTag("hi-IN")),
        Triple("Tamil", "🇮🇳", Locale.forLanguageTag("ta-IN")),
        Triple("Telugu", "🇮🇳", Locale.forLanguageTag("te-IN")),
        Triple("Italian", "🇮🇹", Locale.ITALY),
        Triple("Portuguese", "🇧🇷", Locale.forLanguageTag("pt-BR")),
        Triple("Polish", "🇵🇱", Locale.forLanguageTag("pl-PL")),
        Triple("Russian", "🇷🇺", Locale.forLanguageTag("ru-RU")),
        Triple("Arabic", "🇸🇦", Locale.forLanguageTag("ar-SA")),
        Triple("Chinese", "🇨🇳", Locale.SIMPLIFIED_CHINESE)
    )

    fun togglePreviewSample(entry: VoiceEntry) {
        if (previewingVoiceId == entry.id || previewLoadingVoiceId == entry.id) {
            samplePlayer.stop()
            previewingVoiceId = null
            previewLoadingVoiceId = null
            return
        }
        dynamicTtsClient.stop()
        isSynthesizingTest = false
        isPlayingTest = false
        voiceFeedbackError = null
        val activeLangTag = SharedPrefsVoiceSettingsProvider.resolveLocale(language).toLanguageTag()
        val activeSpeakerForEntry = if (entry.id == selectedVoiceId) {
            selectedSpeakerId
        } else {
            PiperVoiceCatalog.findSpec(entry.id)?.defaultSpeakerId
                ?: KokoroVoiceCatalog.resolveSpeakerId(entry.id)
        }
        samplePlayer.playPreview(
            entry = entry,
            serverBaseUrl = ttsServerUrl,
            profileId = profileId,
            deviceSecret = deviceSecret,
            localEngine = compositeLocalEngine,
            selectedLanguageName = language,
            selectedLanguageTag = activeLangTag,
            selectedSpeakerId = activeSpeakerForEntry,
            speed = speed,
            pitch = pitch,
            voiceEffect = voiceEffect,
            onLoading = {
                previewLoadingVoiceId = entry.id
                previewingVoiceId = null
            },
            onStart = {
                previewLoadingVoiceId = null
                previewingVoiceId = entry.id
            },
            onComplete = {
                previewLoadingVoiceId = null
                previewingVoiceId = null
            },
            onError = { err ->
                previewLoadingVoiceId = null
                previewingVoiceId = null
                voiceFeedbackError = err
            }
        )
    }

    fun activateVoiceEntry(
        entry: VoiceEntry,
        modelPath: String,
        speakerId: Int
    ) {
        selectedVoiceId = entry.id
        selectedSpeakerId = speakerId
        pitch = 1.0f
        voiceEffect = SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_EFFECT
        settingsProvider.saveVoiceEffect(voiceEffect)
        preferences.edit()
            .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_PITCH, 1.0f)
            .apply()
        settingsProvider.saveSelectedVoice(
            entry = entry,
            modelPath = modelPath,
            speakerId = speakerId
        )
        syncCloudPreferences()
        com.lovebot.connect.audio.NashaRelayBridgeService.syncVoicePreference(context)
        coroutineScope.launch {
            val fresh = settingsProvider.getVoiceSettings()
            if (compositeLocalEngine.isReadyFor(fresh)) {
                compositeLocalEngine.warmUpFor(fresh)
            }
        }
    }

    fun selectVoiceEntry(entry: VoiceEntry) {
        voiceFeedbackError = null
        if (PiperVoiceCatalog.isPiperVoice(entry.id, entry.engine)) {
            val spec = PiperVoiceCatalog.findSpec(entry.id)
            if (spec == null) {
                voiceFeedbackError = "${entry.name} is unavailable."
                return
            }
            val currentState = piperStates[spec.id] ?: piperModelManager.getVoiceState(spec.id)
            val existingPaths = piperModelManager.currentModelPaths(spec.id)
            if (existingPaths != null) {
                val resolvedSpeaker = if (entry.id == selectedVoiceId) {
                    PiperVoiceCatalog.resolveSpeakerId(spec.id, selectedSpeakerId)
                } else {
                    spec.defaultSpeakerId
                }
                activateVoiceEntry(
                    entry = entry,
                    modelPath = existingPaths.modelFile.absolutePath,
                    speakerId = resolvedSpeaker
                )
                Toast.makeText(context, "Voice set to ${entry.name}", Toast.LENGTH_SHORT).show()
                return
            }
            if (currentState is PiperVoiceDownloadState.Downloading ||
                currentState is PiperVoiceDownloadState.Preparing
            ) {
                Toast.makeText(context, "Downloading ${entry.name}...", Toast.LENGTH_SHORT).show()
                return
            }
            // Option 2: Download ONLY this voice on selection
            Toast.makeText(context, "Downloading ${entry.name} (~${spec.estimatedSizeMb} MB)...", Toast.LENGTH_SHORT).show()
            piperModelManager.startDownload(
                voiceId = spec.id,
                onComplete = { paths ->
                    coroutineScope.launch {
                        activateVoiceEntry(
                            entry = entry,
                            modelPath = paths.modelFile.absolutePath,
                            speakerId = spec.defaultSpeakerId
                        )
                        Toast.makeText(
                            context,
                            "${entry.name} downloaded & selected!",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                },
                onError = { err ->
                    coroutineScope.launch {
                        voiceFeedbackError = "${entry.name} download failed: $err"
                    }
                }
            )
            return
        }

        val kokoroModelPath = kokoroModelManager.currentModelPaths()?.modelFile?.absolutePath.orEmpty()
        val kokoroSpeakerId = KokoroVoiceCatalog.resolveSpeakerId(entry.id)
        activateVoiceEntry(
            entry = entry,
            modelPath = kokoroModelPath,
            speakerId = kokoroSpeakerId
        )
        Toast.makeText(context, "Voice set to ${entry.name}", Toast.LENGTH_SHORT).show()
    }

    fun testDynamicSpeech() {
        if (isSynthesizingTest || isPlayingTest) {
            dynamicTtsClient.stop()
            isSynthesizingTest = false
            isPlayingTest = false
            return
        }
        samplePlayer.stop()
        previewingVoiceId = null
        previewLoadingVoiceId = null
        voiceFeedbackError = null

        val entry = selectedVoiceEntry
        if (entry == null) {
            voiceFeedbackError = "Select a neural voice below to test live speech."
            return
        }

        val resolvedModelPath = if (PiperVoiceCatalog.isPiperVoice(entry.id, entry.engine)) {
            piperModelManager.currentModelPaths(entry.id)?.modelFile?.absolutePath.orEmpty()
        } else {
            kokoroModelManager.currentModelPaths()?.modelFile?.absolutePath.orEmpty()
        }

        settingsProvider.saveSelectedVoice(
            entry = entry,
            modelPath = resolvedModelPath,
            speakerId = selectedSpeakerId
        )
        settingsProvider.saveVoiceEffect(voiceEffect)
        settingsProvider.saveTtsServerUrl(ttsServerUrl)
        settingsProvider.saveEsp32SyncSettings(esp32SyncEnabled, esp32Host)
        preferences.edit()
            .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_PITCH, pitch)
            .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_SPEED, speed)
            .putString(SharedPrefsVoiceSettingsProvider.KEY_VOICE_LANGUAGE, language)
            .apply()
        syncCloudPreferences()
        com.lovebot.connect.audio.NashaRelayBridgeService.syncVoicePreference(context)

        val currentSettings = settingsProvider.getVoiceSettings()
        val sampleLine = VoiceSamplePlayer.localizedSamplePhrase(
            languageTag = currentSettings.languageTag,
            voiceName = entry.name
        )
        isSynthesizingTest = true
        isPlayingTest = false
        dynamicTtsClient.speak(
            text = sampleLine,
            settings = currentSettings,
            onStart = {
                isSynthesizingTest = false
                isPlayingTest = true
            },
            onDone = {
                isSynthesizingTest = false
                isPlayingTest = false
            },
            onError = { err ->
                isSynthesizingTest = false
                isPlayingTest = false
                voiceFeedbackError = err
            }
        )
    }

    fun resetVoiceToNatural(syncCloud: Boolean = true) {
        pitch = 1.0f
        speed = 1.0f
        voiceEffect = SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_EFFECT
        settingsProvider.saveVoiceEffect(voiceEffect)
        preferences.edit()
            .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_PITCH, 1.0f)
            .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_SPEED, 1.0f)
            .apply()
        if (syncCloud) syncCloudPreferences()
    }

    Spacer(Modifier.height(10.dp))

    // ------------------------------------------
    // 0A. NASHA v1 REMOTE RELAY (nasha-relay + Keystore + ESP-IDF)
    // ------------------------------------------
    val v1State by com.lovebot.connect.service.NashaRelayService.uiState.collectAsState()
    val v1ConnManager = remember(context) { com.lovebot.connect.network.NashaConnectionManager(context) }
    val v1ConnInfo by v1ConnManager.state.collectAsState()
    var v1PairCode by remember { mutableStateOf("") }
    var v1PairMsg by remember { mutableStateOf<String?>(null) }
    var v1IsPairing by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(
            1.dp,
            if (v1State.peerOnline) Color(0xFF10B981)
            else if (v1State.running) primaryPurple
            else borderColor
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = if (v1State.peerOnline) Icons.Default.CloudDone else Icons.Default.CloudOff,
                    contentDescription = null,
                    tint = if (v1State.peerOnline) Color(0xFF10B981) else primaryPurple,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Nasha v1 Remote Relay",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = textColor
                    )
                    val peerLabel = if (v1State.peerOnline) "ESP32 Online" else "Waiting for ESP32"
                    val kokoroLabel = if (v1State.kokoroReady) " • Kokoro Ready" else ""
                    Text(
                        text = "${v1State.phase.name} • $peerLabel$kokoroLabel",
                        fontSize = 12.sp,
                        color = if (v1State.peerOnline) Color(0xFF10B981) else subTextColor
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = v1PairCode,
                    onValueChange = { v1PairCode = it.uppercase().take(6) },
                    label = { Text("6-char ESP-IDF code") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    enabled = !v1IsPairing && v1PairCode.trim().length == 6,
                    onClick = {
                        v1IsPairing = true
                        v1PairMsg = "Pairing with nasha-relay…"
                        val code = v1PairCode.trim()
                        coroutineScope.launch {
                            val result = v1ConnManager.claimPairingCode(code)
                            v1IsPairing = false
                            result.onSuccess { devId ->
                                v1PairMsg = "Paired & encrypted: $devId"
                                v1PairCode = ""
                                com.lovebot.connect.service.NashaRelayService.start(context)
                            }.onFailure { err ->
                                v1PairMsg = "Pair failed: ${err.message}"
                            }
                        }
                    }
                ) {
                    Text(if (v1IsPairing) "…" else "Pair v1")
                }
            }

            if (v1ConnInfo.paired) {
                Text(
                    text = "Paired: ${v1ConnInfo.deviceName.ifBlank { "Nasha ESP32-S3" }} (${v1ConnInfo.deviceId})",
                    fontSize = 12.sp,
                    color = subTextColor
                )
            }
            if (!v1PairMsg.isNullOrBlank()) {
                Text(text = v1PairMsg!!, fontSize = 12.sp, color = subTextColor)
            }
            if (v1State.lastTranscript.isNotBlank()) {
                Text(text = "You: ${v1State.lastTranscript}", fontSize = 12.sp, color = textColor)
            }
            if (v1State.lastReply.isNotBlank()) {
                Text(text = "Nasha: ${v1State.lastReply}", fontSize = 12.sp, color = primaryPurple)
            }
            if (!v1State.lastError.isNullOrBlank()) {
                Text(text = "Error: ${v1State.lastError}", fontSize = 12.sp, color = Color(0xFFFF8A80))
            }

            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (v1State.running) {
                        com.lovebot.connect.service.NashaRelayService.stop(context)
                    } else {
                        com.lovebot.connect.service.NashaRelayService.start(context)
                    }
                }
            ) {
                Text(
                    if (v1State.running) "Stop Nasha v1 Relay" else "Start Nasha v1 Relay (nasha-relay)"
                )
            }
        }
    }

    Spacer(Modifier.height(10.dp))

    // ------------------------------------------
    // 0B. ALEXA-STYLE AUDIO EQ & DSP (Android -> ESP32-S3 24 kHz)
    // ------------------------------------------
    val dspPrefs = remember(context) {
        context.getSharedPreferences("lovebot_preferences", android.content.Context.MODE_PRIVATE)
    }
    var dspSettings by remember(dspPrefs) {
        mutableStateOf(com.lovebot.connect.audio.AudioDspSettingsStore.load(dspPrefs))
    }
    var dspTestStatus by remember { mutableStateOf<String?>(null) }

    fun updateDsp(next: com.lovebot.connect.audio.AudioDspSettings) {
        dspSettings = next
        com.lovebot.connect.audio.AudioDspSettingsStore.save(dspPrefs, next)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, if (dspSettings.enabled) primaryPurple.copy(alpha = 0.55f) else borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Filled.GraphicEq,
                    contentDescription = null,
                    tint = primaryPurple,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Alexa-Style Audio EQ & DSP",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                    Text(
                        text = "100 Hz HPF · 7-band EQ · -16 dBFS normalizer · soft limiter",
                        fontSize = 11.sp,
                        color = subTextColor
                    )
                }
                Switch(
                    checked = dspSettings.enabled,
                    onCheckedChange = { updateDsp(dspSettings.copy(enabled = it)) }
                )
            }

            // Preset chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                com.lovebot.connect.audio.AudioDspPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = dspSettings.preset == preset,
                        onClick = { updateDsp(dspSettings.copy(preset = preset)) },
                        label = { Text(preset.label, fontSize = 11.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = primaryPurple.copy(alpha = 0.2f),
                            selectedLabelColor = primaryPurple
                        )
                    )
                }
            }

            // Master Volume (synced to both DSP & ESP32-S3)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Master Volume", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = textColor)
                Text("${dspSettings.masterVolumePct}%", fontSize = 12.sp, color = primaryPurple, fontWeight = FontWeight.Bold)
            }
            Slider(
                value = dspSettings.masterVolumePct.toFloat(),
                onValueChange = {
                    val pct = it.toInt().coerceIn(10, 100)
                    updateDsp(dspSettings.copy(masterVolumePct = pct))
                },
                onValueChangeFinished = {
                    com.lovebot.connect.service.NashaRelayService.sendDeviceCommand(
                        "set_volume",
                        mapOf("volume" to dspSettings.masterVolumePct)
                    )
                },
                valueRange = 10f..100f,
                colors = SliderDefaults.colors(thumbColor = primaryPurple, activeTrackColor = primaryPurple)
            )

            // Bass trim (100/200 Hz)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Bass (100 / 200 Hz)", fontSize = 12.sp, color = textColor)
                Text("${if (dspSettings.bassDb >= 0f) "+" else ""}${"%.1f".format(dspSettings.bassDb)} dB", fontSize = 12.sp, color = subTextColor)
            }
            Slider(
                value = dspSettings.bassDb,
                onValueChange = { updateDsp(dspSettings.copy(bassDb = it)) },
                valueRange = -6f..6f,
                enabled = dspSettings.enabled,
                colors = SliderDefaults.colors(thumbColor = primaryPurple, activeTrackColor = primaryPurple)
            )

            // Speech Clarity trim (2/4 kHz)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Speech Clarity (2 / 4 kHz)", fontSize = 12.sp, color = textColor)
                Text("${if (dspSettings.clarityDb >= 0f) "+" else ""}${"%.1f".format(dspSettings.clarityDb)} dB", fontSize = 12.sp, color = subTextColor)
            }
            Slider(
                value = dspSettings.clarityDb,
                onValueChange = { updateDsp(dspSettings.copy(clarityDb = it)) },
                valueRange = -6f..6f,
                enabled = dspSettings.enabled,
                colors = SliderDefaults.colors(thumbColor = primaryPurple, activeTrackColor = primaryPurple)
            )

            // Treble trim (4/8 kHz)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Treble (4 / 8 kHz)", fontSize = 12.sp, color = textColor)
                Text("${if (dspSettings.trebleDb >= 0f) "+" else ""}${"%.1f".format(dspSettings.trebleDb)} dB", fontSize = 12.sp, color = subTextColor)
            }
            Slider(
                value = dspSettings.trebleDb,
                onValueChange = { updateDsp(dspSettings.copy(trebleDb = it)) },
                valueRange = -6f..6f,
                enabled = dspSettings.enabled,
                colors = SliderDefaults.colors(thumbColor = primaryPurple, activeTrackColor = primaryPurple)
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Loudness Normalization (-16 dBFS)",
                    fontSize = 12.sp,
                    color = textColor,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = dspSettings.normalizeEnabled,
                    onCheckedChange = { updateDsp(dspSettings.copy(normalizeEnabled = it)) },
                    enabled = dspSettings.enabled
                )
            }

            // Live streaming / playback telemetry
            val tel = v1State.telemetry
            Text(
                text = "Stream: ${v1State.phase} · RX ${tel.ttsPacketsRx} · Drop ${tel.ttsPacketsDropped} · Underrun ${tel.ttsUnderruns}",
                fontSize = 11.sp,
                color = subTextColor
            )
            dspTestStatus?.let {
                Text(text = it, fontSize = 11.sp, color = primaryPurple)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val ok = com.lovebot.connect.service.NashaRelayService.sendAudioTest()
                        dspTestStatus = if (ok) {
                            "Sent 24 kHz DSP test chime to ESP32-S3 speaker"
                        } else {
                            "Start Nasha v1 Relay first to test ESP32 speaker"
                        }
                    }
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Test Speaker", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = {
                        updateDsp(com.lovebot.connect.audio.AudioDspSettings())
                        com.lovebot.connect.service.NashaRelayService.sendDeviceCommand(
                            "set_volume",
                            mapOf("volume" to 100)
                        )
                        dspTestStatus = "Reset to Balanced Alexa (100%)"
                    }
                ) {
                    Text("Reset", fontSize = 12.sp)
                }
            }
        }
    }

    Spacer(Modifier.height(10.dp))

    // ------------------------------------------
    // 1. ACTIVE VOICE STUDIO HERO CARD
    // ------------------------------------------
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Surface(
                    shape = CircleShape,
                    color = primaryPurple.copy(alpha = 0.14f),
                    modifier = Modifier.size(36.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.RecordVoiceOver,
                            contentDescription = null,
                            tint = primaryPurple,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "LoveBot Voice",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Text(
                        text = "Active across greetings, chat, reminders & live replies",
                        fontSize = 11.sp,
                        color = subTextColor
                    )
                }

                val isSelectedPiper = PiperVoiceCatalog.isPiperVoice(
                    selectedVoiceEntry?.id,
                    selectedVoiceEntry?.engine
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (isSelectedVoiceReady) {
                        accentGreen.copy(alpha = 0.14f)
                    } else {
                        mutedAmberBg
                    }
                ) {
                    Text(
                        text = when {
                            isSelectedVoiceReady -> "On-Device Ready"
                            isSelectedPiper -> "Download Voice"
                            serverHealth?.voiceboxConnected == true -> "Cloud Ready"
                            else -> "Pack Needed"
                        },
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isSelectedVoiceReady) accentGreen else mutedAmberText
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(selectedCardBg, RoundedCornerShape(16.dp))
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = selectedVoiceEntry?.name ?: "Select a Voice",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "${selectedVoiceEntry?.genderDisplay ?: "Voice"} · ${selectedVoiceEntry?.language ?: language} · ${selectedVoiceEntry?.engineDisplayName ?: "Neural"}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = textColor.copy(alpha = 0.86f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(3.dp))
                    val speakerLabel = PiperVoiceCatalog.findSpec(selectedVoiceEntry?.id)
                        ?.takeIf { it.allowSpeakerSelection }
                        ?.speakers
                        ?.firstOrNull { it.id == selectedSpeakerId }
                        ?.let { " · Speaker: ${it.label}" }
                        .orEmpty()
                    Text(
                        text = "Speaking in $language · ${"%.2f".format(speed)}x Speed · ${"%.2f".format(pitch)}x Pitch$speakerLabel",
                        fontSize = 11.sp,
                        color = subTextColor
                    )
                    val isModifiedTuning = abs(pitch - 1.0f) > 0.02f ||
                        abs(speed - 1.0f) > 0.02f ||
                        voiceEffect != SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_EFFECT
                    if (isModifiedTuning) {
                        Spacer(Modifier.height(8.dp))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = primaryPurple.copy(alpha = 0.16f),
                            modifier = Modifier.clickable {
                                resetVoiceToNatural(syncCloud = true)
                                Toast.makeText(context, "Reset to Natural (1.0x)", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Text(
                                text = "Reset to Natural (1.0x)",
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryPurple
                            )
                        }
                    }
                    if (esp32SyncEnabled) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Hardware Sync Active ($esp32Host)",
                            fontSize = 11.sp,
                            color = primaryPurple
                        )
                    }
                }

                Spacer(Modifier.width(10.dp))

                IconButton(
                    onClick = { testDynamicSpeech() },
                    modifier = Modifier
                        .size(48.dp)
                        .background(primaryPurple, CircleShape)
                ) {
                    when {
                        isSynthesizingTest -> CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = Color.White,
                            strokeWidth = 2.5.dp
                        )
                        isPlayingTest -> Icon(
                            imageVector = Icons.Filled.Stop,
                            contentDescription = "Stop voice test",
                            tint = Color.White,
                            modifier = Modifier.size(24.dp)
                        )
                        else -> Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = "Test active voice",
                            tint = Color.White,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }
            }

            if (!voiceFeedbackError.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(errorBg, RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.WarningAmber,
                        contentDescription = null,
                        tint = errorFg,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = voiceFeedbackError ?: "",
                        fontSize = 11.sp,
                        color = if (isDark) Color(0xFFFFDCE7) else Color(0xFF6B1535)
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // ------------------------------------------
    // 2. OFFLINE NEURAL VOICE ENGINE (KOKORO + SYNC)
    // ------------------------------------------
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                val isOfflineReady = kokoroState is KokoroModelState.Ready
                Icon(
                    imageVector = if (isOfflineReady) Icons.Filled.OfflinePin else Icons.Filled.Download,
                    contentDescription = null,
                    tint = if (isOfflineReady) accentGreen else primaryPurple,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Kokoro-82M Multi-Voice Pack",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    val offlineSub = when (val st = kokoroState) {
                        is KokoroModelState.Ready ->
                            "Installed (${"%.0f".format(kokoroModelManager.installedSizeMegabytes())} MB) · Instant offline speech"
                        is KokoroModelState.Downloading -> {
                            val dlMb = st.downloadedBytes / (1024f * 1024f)
                            val totMb = if (st.totalBytes > 0L) st.totalBytes / (1024f * 1024f) else 132f
                            "Downloading Kokoro pack... ${(st.progressFraction * 100).toInt()}% (${"%.1f".format(dlMb)} / ${"%.0f".format(totMb)} MB)"
                        }
                        is KokoroModelState.Extracting ->
                            "Preparing voices (${st.extractedEntries} files)..."
                        is KokoroModelState.Error ->
                            "Download interrupted: ${st.message}"
                        KokoroModelState.NotDownloaded ->
                            "Optional (~132 MB) for 20 Kokoro voices, or download individual Piper voices below"
                    }
                    Text(
                        text = offlineSub,
                        fontSize = 11.sp,
                        color = if (kokoroState is KokoroModelState.Error) errorFg else subTextColor
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            when (val st = kokoroState) {
                is KokoroModelState.Downloading -> {
                    if (st.totalBytes > 0L) {
                        LinearProgressIndicator(
                            progress = { st.progressFraction },
                            modifier = Modifier.fillMaxWidth(),
                            color = primaryPurple
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = primaryPurple
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { kokoroModelManager.cancelDownload() },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Cancel Download", fontSize = 12.sp, color = primaryPurple)
                    }
                }
                is KokoroModelState.Extracting -> {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = primaryPurple
                    )
                }
                is KokoroModelState.Ready -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = accentGreen.copy(alpha = 0.14f),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "Kokoro-82M active on this device",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = accentGreen
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                localKokoroEngine.release()
                                kokoroModelManager.deleteModel()
                                Toast.makeText(context, "Offline Kokoro pack removed.", Toast.LENGTH_SHORT).show()
                            },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.DeleteOutline,
                                contentDescription = "Remove offline Kokoro pack",
                                tint = primaryPurple,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Remove", fontSize = 11.sp, color = primaryPurple)
                        }
                    }
                }
                is KokoroModelState.Error,
                KokoroModelState.NotDownloaded -> {
                    Button(
                        onClick = {
                            voiceFeedbackError = null
                            kokoroModelManager.startDownload {
                                kokoroModelManager.refreshState()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (st is KokoroModelState.Error) {
                                "Retry Kokoro Pack Download (~132 MB)"
                            } else {
                                "Download Kokoro-82M Pack (~132 MB)"
                            },
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = borderColor)
            Spacer(Modifier.height(10.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showAdvancedServerSettings = !showAdvancedServerSettings }
            ) {
                Icon(
                    imageVector = if (serverHealth?.voiceboxConnected == true) {
                        Icons.Filled.CloudDone
                    } else {
                        Icons.Filled.CloudOff
                    },
                    contentDescription = null,
                    tint = if (serverHealth?.voiceboxConnected == true) accentGreen else primaryPurple,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Hardware & Optional Cloud Sync",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = textColor
                    )
                    val statusLine = when {
                        isCheckingServer -> "Checking connection..."
                        serverHealth?.voiceboxConnected == true ->
                            "Cloud gateway connected (${serverHealth?.synthesizableCount ?: registrySnapshot.synthesizableVoices.size} voices)"
                        isSelectedVoiceReady ->
                            "Optional · Active voice runs offline on this phone"
                        else ->
                            "Optional ESP32-S3 audio sync & remote server"
                    }
                    Text(
                        text = statusLine,
                        fontSize = 11.sp,
                        color = subTextColor
                    )
                }
                Text(
                    text = if (showAdvancedServerSettings) "Hide" else "Configure",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = primaryPurple
                )
            }

            if (showAdvancedServerSettings) {
                Spacer(Modifier.height(10.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedTextField(
                        value = ttsServerUrl,
                        onValueChange = { ttsServerUrl = it },
                        label = { Text("Custom Voice Gateway URL") },
                        placeholder = { Text(SharedPrefsVoiceSettingsProvider.DEFAULT_TTS_SERVER_URL) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    IconButton(
                        onClick = { refreshFromServer(rescan = true) },
                        enabled = !isCheckingServer
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Refresh voice gateway",
                            tint = primaryPurple
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = borderColor)
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "LoveBot Hardware Audio Sync",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor
                        )
                        Text(
                            text = "Stream generated voice audio to your LoveBot device",
                            fontSize = 11.sp,
                            color = subTextColor
                        )
                    }
                    Switch(
                        checked = esp32SyncEnabled,
                        onCheckedChange = { enabled ->
                            esp32SyncEnabled = enabled
                            settingsProvider.saveEsp32SyncSettings(enabled, esp32Host)
                        }
                    )
                }

                if (esp32SyncEnabled) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = esp32Host,
                        onValueChange = {
                            esp32Host = it
                            settingsProvider.saveEsp32SyncSettings(esp32SyncEnabled, it)
                        },
                        label = { Text("LoveBot Hardware Address") },
                        placeholder = { Text("192.168.4.1") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // ------------------------------------------
    // 3. UNIFIED NEURAL VOICES COLLECTION
    // ------------------------------------------
    val unifiedVoices = remember(registrySnapshot) {
        registrySnapshot.voices
            .filter {
                !it.isDuplicate &&
                    !PiperVoiceCatalog.isRemovedVoice(it.id, it.name, it.engine)
            }
            .sortedWith(
                compareByDescending<VoiceEntry> { it.id == SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_ID }
                    .thenByDescending { it.engine == SharedPrefsVoiceSettingsProvider.ENGINE_PIPER }
            )
    }

    fun isEntryDownloadedOffline(entry: VoiceEntry): Boolean {
        return when {
            PiperVoiceCatalog.isPiperVoice(entry.id, entry.engine) ->
                piperStates[entry.id] is PiperVoiceDownloadState.Ready ||
                    piperModelManager.currentModelPaths(entry.id) != null
            KokoroVoiceCatalog.isKokoroVoice(entry.id, entry.engine) ->
                kokoroState is KokoroModelState.Ready
            else -> false
        }
    }

    val filteredVoices = remember(unifiedVoices, voiceFilter, kokoroState, piperStates, serverHealth) {
        when (voiceFilter) {
            "Ready Now" -> unifiedVoices.filter {
                isEntryDownloadedOffline(it) ||
                    (KokoroVoiceCatalog.isKokoroVoice(it.id, it.engine) && serverHealth?.voiceboxConnected == true)
            }
            "Downloaded" -> unifiedVoices.filter { isEntryDownloadedOffline(it) }
            "US English" -> unifiedVoices.filter { it.languageTag.equals("en-US", ignoreCase = true) }
            "UK English" -> unifiedVoices.filter { it.languageTag.equals("en-GB", ignoreCase = true) }
            "AU English" -> unifiedVoices.filter { it.languageTag.equals("en-AU", ignoreCase = true) }
            "Female" -> unifiedVoices.filter { it.gender.equals("female", ignoreCase = true) }
            "Male" -> unifiedVoices.filter { it.gender.equals("male", ignoreCase = true) }
            else -> unifiedVoices
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Memory,
                    contentDescription = null,
                    tint = primaryPurple,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Neural Voices (${unifiedVoices.size})",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Text(
                        text = "Preview, download individual Piper voices, or select a voice for LoveBot",
                        fontSize = 11.sp,
                        color = subTextColor
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("All", "Ready Now", "Downloaded", "US English", "UK English", "AU English", "Female", "Male").forEach { filterName ->
                    val active = voiceFilter == filterName
                    FilterChip(
                        selected = active,
                        onClick = { voiceFilter = filterName },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = selectedCardBg,
                            selectedLabelColor = primaryPurple
                        ),
                        label = {
                            Text(
                                text = filterName,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            if (filteredVoices.isEmpty()) {
                Text(
                    text = "No voices match this filter yet. Switch to 'All' to download or select a voice.",
                    fontSize = 12.sp,
                    color = subTextColor,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                filteredVoices.forEach { entry ->
                    val isSelected = entry.id == selectedVoiceId
                    val isPreviewPlaying = previewingVoiceId == entry.id
                    val isPreviewLoading = previewLoadingVoiceId == entry.id
                    val isPiper = PiperVoiceCatalog.isPiperVoice(entry.id, entry.engine)
                    val piperSpec = if (isPiper) PiperVoiceCatalog.findSpec(entry.id) else null
                    val piperState = if (piperSpec != null) {
                        piperStates[piperSpec.id] ?: PiperVoiceDownloadState.NotDownloaded
                    } else {
                        null
                    }
                    val isPiperReady = piperState is PiperVoiceDownloadState.Ready
                    val isPiperBusy = piperState is PiperVoiceDownloadState.Downloading ||
                        piperState is PiperVoiceDownloadState.Preparing
                    val isPiperError = piperState is PiperVoiceDownloadState.Error
                    val isKokoroReady = !isPiper &&
                        (kokoroState is KokoroModelState.Ready || serverHealth?.voiceboxConnected == true)

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectVoiceEntry(entry) },
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(
                            width = if (isSelected) 1.75.dp else 1.dp,
                            color = if (isSelected) primaryPurple else borderColor
                        ),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) selectedCardBg else subCardBg
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(13.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = entry.name,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isSelected) primaryPurple else textColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(8.dp))

                                val (statusText, statusBg, statusFg) = when {
                                    isSelected && (!isPiper || isPiperReady) ->
                                        Triple("Selected", primaryPurple, Color.White)
                                    isPiper && piperState is PiperVoiceDownloadState.Downloading -> {
                                        val pct = (piperState.progressFraction * 100).toInt()
                                        Triple("Downloading $pct%", primaryPurple.copy(alpha = 0.16f), primaryPurple)
                                    }
                                    isPiper && piperState is PiperVoiceDownloadState.Preparing ->
                                        Triple("Preparing...", primaryPurple.copy(alpha = 0.16f), primaryPurple)
                                    isPiper && isPiperError ->
                                        Triple("Error", errorBg, errorFg)
                                    isPiper && isPiperReady ->
                                        Triple("Ready Offline", accentGreen.copy(alpha = 0.14f), accentGreen)
                                    isPiper && piperSpec != null ->
                                        Triple("Download ~${piperSpec.estimatedSizeMb} MB", primaryPurple.copy(alpha = 0.12f), primaryPurple)
                                    isKokoroReady ->
                                        Triple("Ready", accentGreen.copy(alpha = 0.14f), accentGreen)
                                    else ->
                                        Triple("Pack Needed", mutedAmberBg, mutedAmberText)
                                }

                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = statusBg
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (isSelected && (!isPiper || isPiperReady)) {
                                            Icon(
                                                imageVector = Icons.Filled.CheckCircle,
                                                contentDescription = null,
                                                tint = Color.White,
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Spacer(Modifier.width(4.dp))
                                        }
                                        Text(
                                            text = statusText,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = statusFg
                                        )
                                    }
                                }
                            }

                            Spacer(Modifier.height(6.dp))

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = primaryPurple.copy(alpha = 0.12f)
                                ) {
                                    Text(
                                        text = entry.language,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = primaryPurple
                                    )
                                }
                                val engineInfo = if (isPiper && isPiperReady && piperSpec != null) {
                                    val sizeMb = piperModelManager.installedSizeMegabytes(piperSpec.id)
                                    "${entry.genderDisplay} · ${entry.engineDisplayName} (${"%.0f".format(sizeMb)} MB)"
                                } else {
                                    "${entry.genderDisplay} · ${entry.engineDisplayName}"
                                }
                                Text(
                                    text = engineInfo,
                                    fontSize = 11.sp,
                                    color = subTextColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (isPiper && isPiperReady && piperSpec != null) {
                                    IconButton(
                                        onClick = {
                                            if (isSelected) {
                                                dynamicTtsClient.stop()
                                            }
                                            piperModelManager.deleteVoice(piperSpec.id)
                                            Toast.makeText(
                                                context,
                                                "Removed ${entry.name} model files",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.DeleteOutline,
                                            contentDescription = "Remove ${entry.name} model",
                                            tint = subTextColor,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }

                            if (entry.description.isNotBlank()) {
                                Spacer(Modifier.height(5.dp))
                                Text(
                                    text = entry.description,
                                    fontSize = 11.sp,
                                    color = subTextColor.copy(alpha = 0.9f),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    lineHeight = 15.sp
                                )
                            }

                            // Per-voice download progress or error bar for Piper voices
                            if (isPiper && piperState is PiperVoiceDownloadState.Downloading) {
                                Spacer(Modifier.height(8.dp))
                                val dlMb = piperState.downloadedBytes / (1024f * 1024f)
                                val totMb = if (piperState.totalBytes > 0L) {
                                    piperState.totalBytes / (1024f * 1024f)
                                } else {
                                    (piperSpec?.estimatedSizeMb ?: 64).toFloat()
                                }
                                Text(
                                    text = "Downloading ${entry.name}: ${"%.1f".format(dlMb)} / ${"%.0f".format(totMb)} MB",
                                    fontSize = 11.sp,
                                    color = primaryPurple,
                                    fontWeight = FontWeight.Medium
                                )
                                Spacer(Modifier.height(4.dp))
                                if (piperState.totalBytes > 0L) {
                                    LinearProgressIndicator(
                                        progress = { piperState.progressFraction },
                                        modifier = Modifier.fillMaxWidth(),
                                        color = primaryPurple
                                    )
                                } else {
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth(),
                                        color = primaryPurple
                                    )
                                }
                            } else if (isPiper && piperState is PiperVoiceDownloadState.Preparing) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = piperState.message,
                                    fontSize = 11.sp,
                                    color = primaryPurple,
                                    fontWeight = FontWeight.Medium
                                )
                                Spacer(Modifier.height(4.dp))
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = primaryPurple
                                )
                            } else if (isPiper && piperState is PiperVoiceDownloadState.Error) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = piperState.message,
                                    fontSize = 11.sp,
                                    color = errorFg
                                )
                            }

                            // Speaker selector for multi-speaker Piper voices (e.g. LibriVox AU)
                            if (piperSpec != null && piperSpec.allowSpeakerSelection && (isPiperReady || isSelected)) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "Narrator Speaker",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = primaryPurple
                                )
                                Spacer(Modifier.height(4.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    piperSpec.speakers.forEach { spk ->
                                        val spkSelected = (isSelected && selectedSpeakerId == spk.id) ||
                                            (!isSelected && spk.id == piperSpec.defaultSpeakerId)
                                        FilterChip(
                                            selected = spkSelected,
                                            onClick = {
                                                selectedSpeakerId = spk.id
                                                if (isSelected) {
                                                    settingsProvider.saveSelectedSpeakerId(piperSpec.id, spk.id)
                                                } else if (isPiperReady) {
                                                    val path = piperModelManager.currentModelPaths(piperSpec.id)
                                                        ?.modelFile?.absolutePath.orEmpty()
                                                    activateVoiceEntry(entry, path, spk.id)
                                                }
                                            },
                                            colors = FilterChipDefaults.filterChipColors(
                                                selectedContainerColor = primaryPurple,
                                                selectedLabelColor = Color.White
                                            ),
                                            label = {
                                                Text(
                                                    text = "${spk.id + 1}. ${spk.label}",
                                                    fontSize = 10.sp
                                                )
                                            }
                                        )
                                    }
                                }
                            }

                            Spacer(Modifier.height(10.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { togglePreviewSample(entry) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp),
                                    shape = RoundedCornerShape(11.dp),
                                    border = BorderStroke(
                                        1.dp,
                                        if (isPreviewPlaying) primaryPurple else borderColor
                                    ),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                ) {
                                    when {
                                        isPreviewLoading -> {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(14.dp),
                                                color = primaryPurple,
                                                strokeWidth = 2.dp
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = "Loading...",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = primaryPurple
                                            )
                                        }
                                        isPreviewPlaying -> {
                                            Icon(
                                                imageVector = Icons.Filled.Stop,
                                                contentDescription = "Stop ${entry.name}",
                                                tint = primaryPurple,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(Modifier.width(5.dp))
                                            Text(
                                                text = "Stop Preview",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = primaryPurple
                                            )
                                        }
                                        else -> {
                                            Icon(
                                                imageVector = Icons.Filled.PlayArrow,
                                                contentDescription = "Preview ${entry.name}",
                                                tint = primaryPurple,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(Modifier.width(5.dp))
                                            Text(
                                                text = "Play Preview",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = primaryPurple
                                            )
                                        }
                                    }
                                }

                                if (isPiper && isPiperBusy && piperSpec != null) {
                                    OutlinedButton(
                                        onClick = { piperModelManager.cancelDownload(piperSpec.id) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(38.dp),
                                        shape = RoundedCornerShape(11.dp),
                                        border = BorderStroke(1.dp, primaryPurple),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                    ) {
                                        Text(
                                            text = "Cancel",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = primaryPurple
                                        )
                                    }
                                } else {
                                    Button(
                                        onClick = { selectVoiceEntry(entry) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(38.dp),
                                        shape = RoundedCornerShape(11.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = if (isSelected && (!isPiper || isPiperReady)) {
                                                primaryPurple
                                            } else {
                                                primaryPurple.copy(alpha = 0.14f)
                                            }
                                        ),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                    ) {
                                        if (isSelected && (!isPiper || isPiperReady)) {
                                            Icon(
                                                imageVector = Icons.Filled.Check,
                                                contentDescription = null,
                                                tint = Color.White,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Spacer(Modifier.width(5.dp))
                                        } else if (isPiper && !isPiperReady) {
                                            Icon(
                                                imageVector = Icons.Filled.Download,
                                                contentDescription = null,
                                                tint = primaryPurple,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Spacer(Modifier.width(5.dp))
                                        }
                                        val actionLabel = when {
                                            isSelected && (!isPiper || isPiperReady) -> "Selected"
                                            isPiper && isPiperError -> "Retry Download"
                                            isPiper && !isPiperReady -> "Select & Download"
                                            else -> "Select Voice"
                                        }
                                        Text(
                                            text = actionLabel,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isSelected && (!isPiper || isPiperReady)) {
                                                Color.White
                                            } else {
                                                primaryPurple
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // ------------------------------------------
    // 4. VOICE SPEAKING LANGUAGE
    // ------------------------------------------
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Language,
                    contentDescription = null,
                    tint = primaryPurple,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Speaking Language",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Text(
                        text = "LoveBot replies and speaks in $language",
                        fontSize = 11.sp,
                        color = subTextColor
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                languageList.forEach { (langName, flag, _) ->
                    val isSelected = (language == langName)
                    Card(
                        modifier = Modifier.clickable {
                            language = langName
                            preferences.edit()
                                .putString(SharedPrefsVoiceSettingsProvider.KEY_VOICE_LANGUAGE, langName)
                                .apply()
                            syncCloudPreferences()
        com.lovebot.connect.audio.NashaRelayBridgeService.syncVoicePreference(context)
                        },
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) primaryPurple else borderColor
                        ),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) selectedCardBg else if (isDark) Color(0xFF231B2D) else Color.White
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(flag, fontSize = 14.sp)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = langName,
                                fontSize = 12.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                color = if (isSelected) primaryPurple else textColor
                            )
                        }
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // ------------------------------------------
    // 5. PITCH, SPEED & VOICE STYLE
    // ------------------------------------------
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Filled.Speed,
                    contentDescription = null,
                    tint = primaryPurple,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Pitch & Speed Tuning",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryPurple
                )
                Spacer(Modifier.weight(1f))

                IconButton(
                    onClick = { resetVoiceToNatural(syncCloud = true) },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.RestartAlt,
                        contentDescription = "Reset sliders",
                        tint = primaryPurple
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            VoiceStudioLabeledSlider(
                label = "Voice Pitch",
                value = pitch,
                valueRange = 0.5f..2.0f,
                onValueChange = {
                    pitch = it
                    preferences.edit().putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_PITCH, it).apply()
                },
                textColor = textColor,
                primaryColor = primaryPurple
            )

            Spacer(Modifier.height(10.dp))

            VoiceStudioLabeledSlider(
                label = "Speaking Speed",
                value = speed,
                valueRange = 0.5f..2.0f,
                onValueChange = {
                    speed = it
                    preferences.edit().putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_SPEED, it).apply()
                },
                textColor = textColor,
                primaryColor = primaryPurple
            )

            Spacer(Modifier.height(14.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.GraphicEq,
                    contentDescription = null,
                    tint = primaryPurple,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "Voice Style",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = textColor
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    "natural" to "Natural",
                    "soft_whisper" to "Soft Whisper",
                    "cute_robot" to "Cute Robot",
                    "deep" to "Deep",
                    "high_child" to "High / Child",
                    "warm_radio" to "Warm Radio"
                ).forEach { (effectKey, effectLabel) ->
                    FilterChip(
                        selected = voiceEffect == effectKey,
                        onClick = {
                            voiceEffect = effectKey
                            settingsProvider.saveVoiceEffect(effectKey)
                            syncCloudPreferences()
        com.lovebot.connect.audio.NashaRelayBridgeService.syncVoicePreference(context)
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = selectedCardBg,
                            selectedLabelColor = primaryPurple
                        ),
                        label = { Text(effectLabel, fontSize = 11.sp) }
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(18.dp))

    // ------------------------------------------
    // 6. TEST & SAVE ACTIONS
    // ------------------------------------------
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlinedButton(
            onClick = { testDynamicSpeech() },
            modifier = Modifier
                .weight(1f)
                .height(50.dp),
            shape = RoundedCornerShape(25.dp),
            border = BorderStroke(1.5.dp, primaryPurple)
        ) {
            Icon(
                imageVector = if (isSynthesizingTest || isPlayingTest) {
                    Icons.Filled.Stop
                } else {
                    Icons.Filled.RecordVoiceOver
                },
                contentDescription = null,
                tint = primaryPurple,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = when {
                    isSynthesizingTest -> "Loading..."
                    isPlayingTest -> "Stop"
                    else -> "Test Voice"
                },
                color = primaryPurple,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
        }

        Button(
            onClick = {
                selectedVoiceEntry?.let { entry ->
                    val path = if (PiperVoiceCatalog.isPiperVoice(entry.id, entry.engine)) {
                        piperModelManager.currentModelPaths(entry.id)?.modelFile?.absolutePath.orEmpty()
                    } else {
                        kokoroModelManager.currentModelPaths()?.modelFile?.absolutePath.orEmpty()
                    }
                    settingsProvider.saveSelectedVoice(
                        entry = entry,
                        modelPath = path,
                        speakerId = selectedSpeakerId
                    )
                }
                settingsProvider.saveVoiceEffect(voiceEffect)
                settingsProvider.saveTtsServerUrl(ttsServerUrl)
                settingsProvider.saveEsp32SyncSettings(esp32SyncEnabled, esp32Host)
                preferences.edit()
                    .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_PITCH, pitch)
                    .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_SPEED, speed)
                    .putString(SharedPrefsVoiceSettingsProvider.KEY_VOICE_LANGUAGE, language)
                    .apply()
                syncCloudPreferences()
        com.lovebot.connect.audio.NashaRelayBridgeService.syncVoicePreference(context)
                Toast.makeText(context, "Voice settings saved!", Toast.LENGTH_SHORT).show()
            },
            modifier = Modifier
                .weight(1f)
                .height(50.dp),
            shape = RoundedCornerShape(25.dp),
            colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
        ) {
            Icon(
                imageVector = Icons.Filled.Save,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = "Save",
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun VoiceStudioLabeledSlider(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    textColor: Color,
    primaryColor: Color
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = label, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = textColor)
            Text(
                text = "${"%.2f".format(value)}x",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = primaryColor
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = primaryColor,
                activeTrackColor = primaryColor
            )
        )
    }
}
