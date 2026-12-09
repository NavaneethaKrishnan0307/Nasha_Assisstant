package com.lovebot.connect.assistant.ui

import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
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
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedIconButton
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
import com.lovebot.connect.assistant.voice.DynamicVoiceTtsClient
import com.lovebot.connect.assistant.voice.KokoroModelManager
import com.lovebot.connect.assistant.voice.KokoroModelState
import com.lovebot.connect.assistant.voice.KokoroVoiceCatalog
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.assistant.voice.SherpaOnnxKokoroEngine
import com.lovebot.connect.assistant.voice.TtsServerHealth
import com.lovebot.connect.assistant.voice.VoiceEntry
import com.lovebot.connect.assistant.voice.VoiceRegistryRepository
import com.lovebot.connect.assistant.voice.VoiceSamplePlayer
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun VoiceStudioSettingsSection(
    preferences: SharedPreferences,
    isDark: Boolean
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val primaryPurple = Color(0xFF6745A5)
    val cardBg = if (isDark) Color(0xFF261E33) else Color.White
    val borderColor = if (isDark) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDark) Color.White else Color(0xFF302342)
    val subTextColor = textColor.copy(alpha = 0.72f)

    val settingsProvider = remember(preferences) {
        SharedPrefsVoiceSettingsProvider(preferences)
    }
    val profileId = remember(settingsProvider) { settingsProvider.getOrCreateProfileId() }
    val deviceSecret = remember(settingsProvider) { settingsProvider.getOrCreateDeviceSecret() }
    val registryRepository = remember(context) {
        VoiceRegistryRepository(context.applicationContext)
    }
    val kokoroModelManager = remember(context) {
        KokoroModelManager.getInstance(context.applicationContext)
    }
    val kokoroState by kokoroModelManager.state.collectAsState()
    val localKokoroEngine = remember(kokoroModelManager) {
        SherpaOnnxKokoroEngine(kokoroModelManager)
    }
    val samplePlayer = remember(context) {
        VoiceSamplePlayer(context.applicationContext)
    }
    val dynamicTtsClient = remember(context, profileId, deviceSecret, localKokoroEngine) {
        DynamicVoiceTtsClient(
            audioTransmitter = HttpEsp32AudioTransmitter(),
            profileId = profileId,
            deviceSecret = deviceSecret,
            localEngine = localKokoroEngine,
            context = context.applicationContext
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            samplePlayer.release()
            dynamicTtsClient.shutdown()
        }
    }

    var pitch by remember {
        mutableFloatStateOf(preferences.getFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_PITCH, 1.0f))
    }
    var speed by remember {
        mutableFloatStateOf(preferences.getFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_SPEED, 1.0f))
    }
    var language by remember {
        mutableStateOf(
            preferences.getString(
                SharedPrefsVoiceSettingsProvider.KEY_VOICE_LANGUAGE,
                SharedPrefsVoiceSettingsProvider.DEFAULT_LANGUAGE
            ) ?: SharedPrefsVoiceSettingsProvider.DEFAULT_LANGUAGE
        )
    }
    var selectedVoiceId by remember {
        mutableStateOf(
            preferences.getString(
                SharedPrefsVoiceSettingsProvider.KEY_SELECTED_VOICE_ID,
                SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_ID
            ) ?: SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_ID
        )
    }
    var voiceEffect by remember {
        mutableStateOf(
            preferences.getString(
                SharedPrefsVoiceSettingsProvider.KEY_VOICE_EFFECT,
                SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_EFFECT
            ) ?: SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_EFFECT
        )
    }
    var ttsServerUrl by remember {
        mutableStateOf(
            preferences.getString(
                SharedPrefsVoiceSettingsProvider.KEY_TTS_SERVER_URL,
                SharedPrefsVoiceSettingsProvider.DEFAULT_TTS_SERVER_URL
            ) ?: SharedPrefsVoiceSettingsProvider.DEFAULT_TTS_SERVER_URL
        )
    }
    var esp32SyncEnabled by remember {
        mutableStateOf(
            preferences.getBoolean(SharedPrefsVoiceSettingsProvider.KEY_ESP32_AUDIO_SYNC, false)
        )
    }
    var esp32Host by remember {
        mutableStateOf(
            preferences.getString(
                SharedPrefsVoiceSettingsProvider.KEY_ESP32_HOST,
                SharedPrefsVoiceSettingsProvider.DEFAULT_ESP32_HOST
            ) ?: SharedPrefsVoiceSettingsProvider.DEFAULT_ESP32_HOST
        )
    }

    var registrySnapshot by remember {
        mutableStateOf(registryRepository.loadBundledSnapshot())
    }
    var serverHealth by remember { mutableStateOf<TtsServerHealth?>(null) }
    var isCheckingServer by remember { mutableStateOf(false) }
    var voiceFilter by remember { mutableStateOf("Kokoro (Offline)") }
    var previewingVoiceId by remember { mutableStateOf<String?>(null) }
    var isSynthesizingTest by remember { mutableStateOf(false) }
    var voiceFeedbackError by remember { mutableStateOf<String?>(null) }
    var showSampleFiles by remember { mutableStateOf(true) }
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

    val languageList = listOf(
        Triple("English (US)", "🇺🇸", Locale.US),
        Triple("English (UK)", "🇬🇧", Locale.UK),
        Triple("Spanish", "🇪🇸", Locale.forLanguageTag("es-ES")),
        Triple("French", "🇫🇷", Locale.FRENCH),
        Triple("German", "🇩🇪", Locale.GERMAN),
        Triple("Japanese", "🇯🇵", Locale.JAPANESE),
        Triple("Korean", "🇰🇷", Locale.KOREAN),
        Triple("Hindi", "🇮🇳", Locale.forLanguageTag("hi-IN")),
        Triple("Tamil", "🇮🇳", Locale.forLanguageTag("ta-IN")),
        Triple("Telugu", "🇮🇳", Locale.forLanguageTag("te-IN")),
        Triple("Italian", "🇮🇹", Locale.ITALIAN),
        Triple("Portuguese", "🇧🇷", Locale.forLanguageTag("pt-BR")),
        Triple("Polish", "🇵🇱", Locale.forLanguageTag("pl-PL")),
        Triple("Russian", "🇷🇺", Locale.forLanguageTag("ru-RU")),
        Triple("Arabic", "🇸🇦", Locale.forLanguageTag("ar-SA")),
        Triple("Chinese", "🇨🇳", Locale.SIMPLIFIED_CHINESE)
    )

    fun togglePreviewSample(entry: VoiceEntry) {
        if (previewingVoiceId == entry.id) {
            samplePlayer.stop()
            previewingVoiceId = null
            return
        }
        dynamicTtsClient.stop()
        isSynthesizingTest = false
        voiceFeedbackError = null
        samplePlayer.playPreview(
            entry = entry,
            serverBaseUrl = ttsServerUrl,
            profileId = profileId,
            deviceSecret = deviceSecret,
            localEngine = localKokoroEngine,
            onStart = { previewingVoiceId = entry.id },
            onComplete = { previewingVoiceId = null },
            onError = { err ->
                previewingVoiceId = null
                voiceFeedbackError = err
            }
        )
    }

    fun testDynamicSpeech() {
        if (isSynthesizingTest) {
            dynamicTtsClient.stop()
            isSynthesizingTest = false
            return
        }
        samplePlayer.stop()
        previewingVoiceId = null
        voiceFeedbackError = null

        val entry = selectedVoiceEntry
        if (entry == null || !entry.canSynthesize) {
            voiceFeedbackError = "Select a neural TTS model voice above to test live dynamic speech synthesis."
            return
        }

        settingsProvider.saveSelectedVoice(entry)
        settingsProvider.saveVoiceEffect(voiceEffect)
        settingsProvider.saveTtsServerUrl(ttsServerUrl)
        settingsProvider.saveEsp32SyncSettings(esp32SyncEnabled, esp32Host)
        preferences.edit()
            .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_PITCH, pitch)
            .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_SPEED, speed)
            .putString(SharedPrefsVoiceSettingsProvider.KEY_VOICE_LANGUAGE, language)
            .apply()
        syncCloudPreferences()

        val currentSettings = settingsProvider.getVoiceSettings()
        val sampleLine = "Hello! I am ${entry.name}, speaking dynamically as your LoveBot companion."
        isSynthesizingTest = true
        dynamicTtsClient.speak(
            text = sampleLine,
            settings = currentSettings,
            onStart = { isSynthesizingTest = true },
            onDone = { isSynthesizingTest = false },
            onError = { err ->
                isSynthesizingTest = false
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

    fun selectVoiceEntry(entry: VoiceEntry) {
        voiceFeedbackError = null
        // Reset pitch & voiceEffect to natural (1.0x) whenever picking a voice so saved/AIbot speech
        // matches the clean voice preview without lingering metallic pitch-shift artifacts.
        fun applyNaturalDefaultsForSelection() {
            pitch = 1.0f
            voiceEffect = SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_EFFECT
            settingsProvider.saveVoiceEffect(voiceEffect)
            preferences.edit()
                .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_PITCH, 1.0f)
                .apply()
        }

        if (!entry.canSynthesize) {
            val paired = entry.pairedModelVoiceId?.let { registrySnapshot.findById(it) }
            if (paired != null) {
                selectedVoiceId = paired.id
                applyNaturalDefaultsForSelection()
                settingsProvider.saveSelectedVoice(paired)
                syncCloudPreferences()
                Toast.makeText(
                    context,
                    "Selected ${paired.name} (paired with ${entry.name})",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                voiceFeedbackError =
                    "${entry.name} is an audio sample only (.wav) without local TTS model weights. Use Preview to listen, or select a Model-Ready voice above for live AI speech."
            }
            return
        }
        selectedVoiceId = entry.id
        applyNaturalDefaultsForSelection()
        settingsProvider.saveSelectedVoice(entry)
        syncCloudPreferences()
        val msg = if (entry.engine == "qwen_custom_voice" && serverHealth?.voiceboxConnected != true) {
            "Selected ${entry.name} (requires Laptop TTS server for live speech)"
        } else {
            "Voice set to ${entry.name}"
        }
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    Spacer(Modifier.height(10.dp))

    // ------------------------------------------
    // 1. ACTIVE VOICE STUDIO CARD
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
                    imageVector = Icons.Filled.RecordVoiceOver,
                    contentDescription = null,
                    tint = primaryPurple,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "LoveBot Voice Studio",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryPurple
                )
                Spacer(Modifier.weight(1f))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = primaryPurple.copy(alpha = 0.14f)
                ) {
                    val isLocalKokoroActive = kokoroState is KokoroModelState.Ready &&
                        KokoroVoiceCatalog.isKokoroVoice(
                            selectedVoiceEntry?.id,
                            selectedVoiceEntry?.engine
                        )
                    Text(
                        text = if (isLocalKokoroActive) {
                            "Kokoro · On-Device"
                        } else {
                            selectedVoiceEntry?.engineDisplayName ?: "Kokoro-82M"
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        if (isDark) Color(0xFF352749) else Color(0xFFEDE3FD),
                        RoundedCornerShape(16.dp)
                    )
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = selectedVoiceEntry?.name ?: "Select a Voice",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "${selectedVoiceEntry?.genderDisplay ?: "Voice"} · $language · ${"%.1f".format(pitch)}x Pitch · ${"%.1f".format(speed)}x Speed",
                        fontSize = 12.sp,
                        color = textColor.copy(alpha = 0.78f)
                    )
                    val isModifiedTuning = kotlin.math.abs(pitch - 1.0f) > 0.02f ||
                        kotlin.math.abs(speed - 1.0f) > 0.02f ||
                        voiceEffect != SharedPrefsVoiceSettingsProvider.DEFAULT_VOICE_EFFECT
                    if (isModifiedTuning) {
                        Spacer(Modifier.height(6.dp))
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
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryPurple
                            )
                        }
                    }
                    if (esp32SyncEnabled) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "ESP32-S3 Audio Sync: $esp32Host (16kHz WAV)",
                            fontSize = 11.sp,
                            color = primaryPurple
                        )
                    }
                }

                IconButton(
                    onClick = { testDynamicSpeech() },
                    modifier = Modifier
                        .size(46.dp)
                        .background(primaryPurple, CircleShape)
                ) {
                    if (isSynthesizingTest) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = Color.White,
                            strokeWidth = 2.5.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = "Test dynamic AI voice",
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
                        .background(
                            if (isDark) Color(0xFF3E2335) else Color(0xFFFFEFF4),
                            RoundedCornerShape(12.dp)
                        )
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.WarningAmber,
                        contentDescription = null,
                        tint = if (isDark) Color(0xFFFFB4CC) else Color(0xFFB3265A),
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

    Spacer(Modifier.height(16.dp))

    // ------------------------------------------
    // 2. ON-DEVICE KOKORO ENGINE & REMOTE / ESP32 SYNC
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
            // 2A. Offline On-Device Kokoro-82M Engine (sherpa-onnx)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                val isOfflineReady = kokoroState is KokoroModelState.Ready
                Icon(
                    imageVector = if (isOfflineReady) Icons.Filled.OfflinePin else Icons.Filled.Download,
                    contentDescription = null,
                    tint = if (isOfflineReady) Color(0xFF20A45A) else primaryPurple,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "On-Device Kokoro-82M Engine",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    val offlineSub = when (val st = kokoroState) {
                        is KokoroModelState.Ready ->
                            "Ready offline (${"%.0f".format(kokoroModelManager.installedSizeMegabytes())} MB) · \$0 free, no laptop needed"
                        is KokoroModelState.Downloading -> {
                            val dlMb = st.downloadedBytes / (1024f * 1024f)
                            val totMb = if (st.totalBytes > 0L) st.totalBytes / (1024f * 1024f) else 132f
                            "Downloading voice pack... ${(st.progressFraction * 100).toInt()}% (${"%.1f".format(dlMb)} / ${"%.0f".format(totMb)} MB)"
                        }
                        is KokoroModelState.Extracting ->
                            "Extracting Kokoro-82M voices (${st.extractedEntries} files)..."
                        is KokoroModelState.Error ->
                            "Download error: ${st.message}"
                        KokoroModelState.NotDownloaded ->
                            "Download once (~132 MB) for unlimited offline Kokoro voices on this phone"
                    }
                    Text(
                        text = offlineSub,
                        fontSize = 11.sp,
                        color = if (kokoroState is KokoroModelState.Error) {
                            if (isDark) Color(0xFFFFB4CC) else Color(0xFFB3265A)
                        } else {
                            subTextColor
                        }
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
                            color = Color(0xFF20A45A).copy(alpha = 0.14f),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "All Kokoro-82M voices active on-device",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF20A45A)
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
                                contentDescription = "Delete offline voice pack",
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
                                "Retry Kokoro Download (~132 MB)"
                            } else {
                                "Download Offline Kokoro Pack (~132 MB)"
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

            // 2B. Advanced Remote Gateway & ESP32-S3 Sync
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
                    tint = if (serverHealth?.voiceboxConnected == true) Color(0xFF20A45A) else primaryPurple,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Remote Server & ESP32-S3 Hardware Sync",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = textColor
                    )
                    val statusLine = when {
                        isCheckingServer -> "Checking remote gateway..."
                        serverHealth?.voiceboxConnected == true ->
                            "Remote server connected (${serverHealth?.synthesizableCount ?: registrySnapshot.synthesizableVoices.size} voices)"
                        kokoroState is KokoroModelState.Ready ->
                            "Optional · On-device Kokoro handles voice generation"
                        else ->
                            "Optional for Qwen3-TTS / Laptop server / ESP32-S3"
                    }
                    Text(
                        text = statusLine,
                        fontSize = 11.sp,
                        color = subTextColor
                    )
                }
                Text(
                    text = if (showAdvancedServerSettings) "Hide" else "Show",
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
                        label = { Text("TTS Gateway URL") },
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
                            contentDescription = "Refresh remote gateway",
                            tint = primaryPurple
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "Cloud Worker" to SharedPrefsVoiceSettingsProvider.DEFAULT_TTS_SERVER_URL,
                        "USB / Laptop (127.0.0.1)" to "http://127.0.0.1:17860",
                        "Emulator (10.0.2.2)" to "http://10.0.2.2:17860"
                    ).forEach { (label, presetUrl) ->
                        FilterChip(
                            selected = ttsServerUrl.trim().trimEnd('/') == presetUrl,
                            onClick = {
                                ttsServerUrl = presetUrl
                                settingsProvider.saveTtsServerUrl(presetUrl)
                                refreshFromServer(rescan = false)
                            },
                            label = { Text(label, fontSize = 11.sp) }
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
                            text = "ESP32-S3 Synchronized Audio",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor
                        )
                        Text(
                            text = "Stream generated 16kHz WAV/PCM to LoveBot hardware",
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
                        label = { Text("LoveBot ESP32-S3 IP") },
                        placeholder = { Text("192.168.4.1") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    // ------------------------------------------
    // 3. COMPATIBLE NEURAL TTS VOICES
    // ------------------------------------------
    val modelVoices = remember(registrySnapshot, voiceFilter) {
        val base = registrySnapshot.synthesizableVoices
        when (voiceFilter) {
            "Kokoro (Offline)" -> base.filter { it.engine == "kokoro" }
            "Qwen3-TTS (Laptop)" -> base.filter { it.engine == "qwen_custom_voice" }
            "Female" -> base.filter { it.gender.equals("female", ignoreCase = true) }
            "Male" -> base.filter { it.gender.equals("male", ignoreCase = true) }
            else -> base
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
                        text = "Dynamic TTS Voices (${registrySnapshot.synthesizableVoices.size})",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Text(
                        text = "Compatible models in D:\\VoiceboxModels (Kokoro-82M & Qwen3-TTS)",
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
                listOf("Kokoro (Offline)", "All", "Qwen3-TTS (Laptop)", "Female", "Male").forEach { filterName ->
                    val active = voiceFilter == filterName
                    FilterChip(
                        selected = active,
                        onClick = { voiceFilter = filterName },
                        label = { Text(filterName, fontSize = 11.sp) }
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                modelVoices.forEach { entry ->
                    val isSelected = entry.id == selectedVoiceId
                    val isPreviewPlaying = previewingVoiceId == entry.id

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectVoiceEntry(entry) },
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) primaryPurple else borderColor
                        ),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) {
                                if (isDark) Color(0xFF382952) else Color(0xFFEDE3FD)
                            } else {
                                if (isDark) Color(0xFF211A2C) else Color(0xFFFAF8FF)
                            }
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = entry.name,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isSelected) primaryPurple else textColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (entry.engine == "qwen_custom_voice" && serverHealth?.voiceboxConnected != true) {
                                        Spacer(Modifier.width(6.dp))
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = if (isDark) Color(0xFF473558) else Color(0xFFE7DAF8)
                                        ) {
                                            Text(
                                                text = "Laptop Server Only",
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = primaryPurple
                                            )
                                        }
                                    }
                                    if (isSelected) {
                                        Spacer(Modifier.width(6.dp))
                                        Icon(
                                            imageVector = Icons.Filled.CheckCircle,
                                            contentDescription = "Selected voice",
                                            tint = primaryPurple,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = "${entry.genderDisplay} · ${entry.language} · ${entry.engineDisplayName} (${entry.format})",
                                    fontSize = 11.sp,
                                    color = subTextColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = entry.fileLocation,
                                    fontSize = 10.sp,
                                    color = subTextColor.copy(alpha = 0.7f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Spacer(Modifier.width(8.dp))

                            FilledTonalIconButton(
                                onClick = { togglePreviewSample(entry) },
                                modifier = Modifier.size(40.dp)
                            ) {
                                Icon(
                                    imageVector = if (isPreviewPlaying) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                                    contentDescription = "Preview ${entry.name}",
                                    tint = primaryPurple,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    // ------------------------------------------
    // 4. SCANNED VOICEBOX SAMPLES (D:\VoiceboxModels\voice_box)
    // ------------------------------------------
    val sampleEntries = remember(registrySnapshot) {
        registrySnapshot.audioSamplesOnly
    }
    if (sampleEntries.isNotEmpty()) {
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
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showSampleFiles = !showSampleFiles },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.FolderOpen,
                        contentDescription = null,
                        tint = primaryPurple,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Voice Samples in voice_box (${sampleEntries.size})",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = primaryPurple
                        )
                        Text(
                            text = "WAV audio samples from D:\\VoiceboxModels\\voice_box — click Play to preview",
                            fontSize = 11.sp,
                            color = subTextColor
                        )
                    }
                    Text(
                        text = if (showSampleFiles) "Hide" else "Show",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = primaryPurple
                    )
                }

                if (showSampleFiles) {
                    Spacer(Modifier.height(12.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        sampleEntries.forEach { sample ->
                            val isPreviewPlaying = previewingVoiceId == sample.id
                            val isPaired = !sample.pairedModelVoiceId.isNullOrBlank()
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { selectVoiceEntry(sample) },
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, borderColor),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isDark) Color(0xFF211A2C) else Color(0xFFFAF8FF)
                                )
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = sample.name,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = textColor,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Surface(
                                                shape = RoundedCornerShape(8.dp),
                                                color = if (isPaired) {
                                                    Color(0xFF20A45A).copy(alpha = 0.16f)
                                                } else {
                                                    primaryPurple.copy(alpha = 0.12f)
                                                }
                                            ) {
                                                Text(
                                                    text = if (isPaired) "Model Paired" else "Sample Only",
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                    fontSize = 9.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (isPaired) Color(0xFF20A45A) else primaryPurple
                                                )
                                            }
                                        }
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = "${sample.genderDisplay} · ${sample.language} · ${sample.format} · ${sample.durationSeconds}s",
                                            fontSize = 11.sp,
                                            color = subTextColor
                                        )
                                        Text(
                                            text = sample.fileLocation,
                                            fontSize = 10.sp,
                                            color = subTextColor.copy(alpha = 0.7f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    Spacer(Modifier.width(8.dp))

                                    OutlinedIconButton(
                                        onClick = { togglePreviewSample(sample) },
                                        modifier = Modifier.size(38.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (isPreviewPlaying) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                                            contentDescription = "Preview ${sample.name}",
                                            tint = primaryPurple,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }

    // ------------------------------------------
    // 5. VOICE SPEAKING LANGUAGE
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
                Text(
                    text = "Voice Speaking Language",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryPurple
                )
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
                        },
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) primaryPurple else borderColor
                        ),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) {
                                if (isDark) Color(0xFF382952) else Color(0xFFEDE3FD)
                            } else {
                                if (isDark) Color(0xFF231B2D) else Color.White
                            }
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

    Spacer(Modifier.height(16.dp))

    // ------------------------------------------
    // 6. PITCH & SPEAKING SPEED CONTROLS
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
                    text = "Pitch & Speed Adjustments",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryPurple
                )
                Spacer(Modifier.weight(1f))

                IconButton(
                    onClick = {
                        pitch = 1.0f
                        speed = 1.0f
                        preferences.edit()
                            .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_PITCH, 1.0f)
                            .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_SPEED, 1.0f)
                            .apply()
                    },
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

            Text(
                text = "Voice Changer Effect",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = textColor
            )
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
                        },
                        label = { Text(effectLabel, fontSize = 11.sp) }
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(20.dp))

    // ------------------------------------------
    // 7. TEST & SAVE ACTIONS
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
                imageVector = if (isSynthesizingTest) Icons.Filled.Stop else Icons.Filled.RecordVoiceOver,
                contentDescription = null,
                tint = primaryPurple,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (isSynthesizingTest) "Stop" else "Test Voice",
                color = primaryPurple,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
        }

        Button(
            onClick = {
                selectedVoiceEntry?.let { settingsProvider.saveSelectedVoice(it) }
                settingsProvider.saveVoiceEffect(voiceEffect)
                settingsProvider.saveTtsServerUrl(ttsServerUrl)
                settingsProvider.saveEsp32SyncSettings(esp32SyncEnabled, esp32Host)
                preferences.edit()
                    .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_PITCH, pitch)
                    .putFloat(SharedPrefsVoiceSettingsProvider.KEY_VOICE_SPEED, speed)
                    .putString(SharedPrefsVoiceSettingsProvider.KEY_VOICE_LANGUAGE, language)
                    .apply()
                syncCloudPreferences()
                Toast.makeText(context, "Voice Studio settings saved! 🎙️", Toast.LENGTH_SHORT).show()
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
