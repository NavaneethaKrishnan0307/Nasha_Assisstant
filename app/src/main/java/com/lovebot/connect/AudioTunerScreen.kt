package com.lovebot.connect

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.audio.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private val TunerGreen = Color(0xFF1DB954)
private val TunerCloudOrange = Color(0xFFF38020)
private val TunerLavender = Color(0xFFC5A7F5)

private enum class AudioTunerTab(val label: String) {
    LAN("LAN"),
    VIVO("vivo 1814"),
    OTHER("Other"),
    ESP32("ESP32-S3"),
    CLOUD("Cloud")
}

@Composable
fun AudioTunerScreen(
    isDarkMode: Boolean,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        AudioTuningStore.ensureLoaded(context)
        UniversalAudioCaptureManager.syncPreferencesAndPermissions(context)
    }

    val savedCfg by AudioTuningStore.config.collectAsState()
    val txState by UniversalAudioCaptureManager.state.collectAsState()
    val lanRxState by LocalWifiPhoneReceiverManager.state.collectAsState()
    val cloudRxState by CloudflarePhoneReceiverManager.state.collectAsState()

    var selectedTab by remember {
        mutableStateOf(
            if (AudioTuningStore.isCurrentDeviceVivo()) AudioTunerTab.VIVO else AudioTunerTab.LAN
        )
    }
    var vivoIsCloud by remember { mutableStateOf(false) }
    var otherIsCloud by remember { mutableStateOf(false) }
    var selectedCustomId by remember { mutableStateOf<String?>(null) }

    // Local editable drafts so user can preview/tweak freely before tapping Save & Apply Live
    var lanDraft by remember(savedCfg.lan) { mutableStateOf(savedCfg.lan) }
    var vivoLanDraft by remember(savedCfg.vivoLan) { mutableStateOf(savedCfg.vivoLan) }
    var vivoCloudDraft by remember(savedCfg.vivoCloud) { mutableStateOf(savedCfg.vivoCloud) }
    var otherLanDraft by remember(savedCfg.otherLan) { mutableStateOf(savedCfg.otherLan) }
    var otherCloudDraft by remember(savedCfg.otherCloud) { mutableStateOf(savedCfg.otherCloud) }
    var espDraft by remember(savedCfg.esp32) { mutableStateOf(savedCfg.esp32) }
    var cloudDraft by remember(savedCfg.cloudRelay) { mutableStateOf(savedCfg.cloudRelay) }

    var isBusy by remember { mutableStateOf(false) }
    var bannerText by remember { mutableStateOf<String?>(null) }
    var bannerIsError by remember { mutableStateOf(false) }
    var showAddPhoneDialog by remember { mutableStateOf(false) }
    var newPhoneName by remember { mutableStateOf("") }
    var newPhoneModel by remember { mutableStateOf(Build.MODEL.orEmpty()) }

    val bg = if (isDarkMode) Color(0xFF171321) else Color(0xFFF5F0FF)
    val cardBg = if (isDarkMode) Color(0xFF292337) else Color.White
    val cardBorder = if (isDarkMode) Color(0xFF3D3354) else Color(0xFFE3D8F5)
    val textMain = if (isDarkMode) Color(0xFFF5EEFF) else Color(0xFF302342)
    val textSub = if (isDarkMode) Color(0xFFB8A9D4) else Color(0xFF6B5886)
    val primary = if (isDarkMode) TunerLavender else Color(0xFF8358C8)
    val tabAccent = when (selectedTab) {
        AudioTunerTab.LAN, AudioTunerTab.ESP32 -> TunerGreen
        AudioTunerTab.CLOUD -> TunerCloudOrange
        AudioTunerTab.VIVO -> if (vivoIsCloud) TunerCloudOrange else primary
        AudioTunerTab.OTHER -> if (otherIsCloud) TunerCloudOrange else primary
    }

    val liveDrop = if (txState.isStreamingActive) txState.packetsDropped else lanRxState.packetsDropped
    val liveUr = if (txState.isStreamingActive) txState.espUnderruns else lanRxState.underruns
    val isLiveActive = txState.isStreamingActive || lanRxState.receivingAudio || cloudRxState.receivingAudio

    val espIp = remember(txState.espHost) {
        txState.espHost.split(",")
            .map { it.trim().removePrefix("http://").removePrefix("https://").substringBefore('/').substringBefore(':') }
            .firstOrNull { it.isNotBlank() && it != "0.0.0.0" && !it.startsWith("192.168.135.98") }
            ?: context.getSharedPreferences("lovebot_prefs", android.content.Context.MODE_PRIVATE)
                .getString("esp_ip_address", "").orEmpty()
    }

    fun playTestChime(bufferMs: Int) {
        scope.launch(Dispatchers.IO) {
            try {
                val rate = 24000
                val freqs = doubleArrayOf(587.33, 880.0, 1174.66)
                val durMs = 110
                val samplesPerNote = (rate * durMs) / 1000
                val totalSamples = samplesPerNote * freqs.size
                val pcm = ShortArray(totalSamples)
                for (n in freqs.indices) {
                    val omega = 2.0 * PI * freqs[n] / rate
                    for (i in 0 until samplesPerNote) {
                        val p = i.toDouble() / samplesPerNote
                        val env = (if (i < 120) i / 120.0 else 1.0) * (1.0 - p) * sqrt((1.0 - p).coerceAtLeast(0.0))
                        pcm[n * samplesPerNote + i] = (sin(omega * i) * env * 14000.0).toInt().toShort()
                    }
                }
                val bytes = ByteArray(pcm.size * 2)
                for (i in pcm.indices) {
                    bytes[i * 2] = (pcm[i].toInt() and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((pcm[i].toInt() shr 8) and 0xFF).toByte()
                }
                val minBuf = AudioTrack.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val targetBuf = maxOf(minBuf * 2, (rate * 2 * bufferMs.coerceIn(120, 1000)) / 1000)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(targetBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.play()
                track.write(bytes, 0, bytes.size, AudioTrack.WRITE_BLOCKING)
                kotlinx.coroutines.delay(bufferMs.coerceAtMost(450).toLong())
                track.stop()
                track.release()
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Test sound played (${bufferMs} ms cushion)", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Test sound failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun handleSaveAndApply() {
        when (selectedTab) {
            AudioTunerTab.LAN -> {
                AudioTuningStore.update(context) { it.copy(lan = lanDraft) }
                UniversalAudioCaptureManager.applyTunedPrefs(context)
                LocalWifiPhoneReceiverManager.applyLiveTuning(context)
                bannerText = "LAN settings saved & applied live"
                bannerIsError = false
                if (espIp.isNotBlank()) {
                    scope.launch {
                        val res = AudioTuningStore.pushEsp32Tuning(espIp)
                        bannerText = if (res.ok) "LAN saved & pushed to Nasha" else "LAN saved on phone (Nasha offline)"
                        bannerIsError = false
                    }
                }
            }
            AudioTunerTab.VIVO -> {
                AudioTuningStore.update(context) {
                    if (vivoIsCloud) it.copy(vivoCloud = vivoCloudDraft) else it.copy(vivoLan = vivoLanDraft)
                }
                if (vivoIsCloud) CloudflarePhoneReceiverManager.applyLiveTuning(context)
                else LocalWifiPhoneReceiverManager.applyLiveTuning(context)
                bannerText = "vivo 1814 ${if (vivoIsCloud) "Cloud" else "LAN"} settings saved & applied"
                bannerIsError = false
            }
            AudioTunerTab.OTHER -> {
                val activeList = if (otherIsCloud) savedCfg.customPhoneCloud else savedCfg.customPhoneLan
                val matchedCustom = activeList.firstOrNull { it.id == selectedCustomId }
                if (matchedCustom != null) {
                    val draft = if (otherIsCloud) otherCloudDraft else otherLanDraft
                    AudioTuningStore.saveCustomPhone(
                        context,
                        draft.copy(id = matchedCustom.id, displayName = matchedCustom.displayName, modelMatch = matchedCustom.modelMatch),
                        isCloud = otherIsCloud
                    )
                    bannerText = "${matchedCustom.displayName} saved & applied"
                } else {
                    AudioTuningStore.update(context) {
                        if (otherIsCloud) it.copy(otherCloud = otherCloudDraft) else it.copy(otherLan = otherLanDraft)
                    }
                    bannerText = "Other Phones ${if (otherIsCloud) "Cloud" else "LAN"} settings saved"
                }
                if (otherIsCloud) CloudflarePhoneReceiverManager.applyLiveTuning(context)
                else LocalWifiPhoneReceiverManager.applyLiveTuning(context)
                bannerIsError = false
            }
            AudioTunerTab.ESP32 -> {
                AudioTuningStore.update(context) { it.copy(esp32 = espDraft) }
                if (espIp.isBlank()) {
                    bannerText = "Saved on phone — enter Nasha IP in YouTube Stream to send"
                    bannerIsError = false
                } else {
                    isBusy = true
                    scope.launch {
                        val res = AudioTuningStore.pushEsp32Tuning(espIp, esp = espDraft)
                        isBusy = false
                        bannerText = res.message
                        bannerIsError = !res.ok
                    }
                }
            }
            AudioTunerTab.CLOUD -> {
                AudioTuningStore.update(context) { it.copy(cloudRelay = cloudDraft) }
                UniversalAudioCaptureManager.applyTunedPrefs(context)
                CloudflarePhoneReceiverManager.applyLiveTuning(context)
                bannerText = "Cloud Relay settings saved & applied"
                bannerIsError = false
                if (espIp.isNotBlank()) {
                    scope.launch {
                        val res = AudioTuningStore.pushEsp32Tuning(espIp, cloud = cloudDraft)
                        if (res.ok) {
                            bannerText = "Cloud Relay saved on phone & Nasha"
                        }
                    }
                }
            }
        }
    }

    fun handleResetTab() {
        when (selectedTab) {
            AudioTunerTab.LAN -> AudioTuningStore.resetLan(context)
            AudioTunerTab.VIVO -> AudioTuningStore.resetVivo(context, isCloud = vivoIsCloud)
            AudioTunerTab.OTHER -> {
                selectedCustomId = null
                AudioTuningStore.resetOther(context, isCloud = otherIsCloud)
            }
            AudioTunerTab.ESP32 -> AudioTuningStore.resetEsp32(context)
            AudioTunerTab.CLOUD -> AudioTuningStore.resetCloud(context)
        }
        bannerText = "${selectedTab.label} reset to safe defaults"
        bannerIsError = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // ---- TOP BAR ----
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBackClick) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = textMain
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Audio Tuner",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = textMain
                )
                Text(
                    text = "Saved per-device & network settings",
                    fontSize = 12.sp,
                    color = textSub
                )
            }
            TextButton(onClick = { handleResetTab() }) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = "Reset",
                    tint = primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("Reset", color = primary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // ---- SCROLLABLE CONTENT ----
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Live status strip
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = cardBg,
                border = BorderStroke(1.dp, cardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(if (isLiveActive) TunerGreen else primary.copy(alpha = 0.65f))
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (isLiveActive) "Live · ${lanDraft.sampleRateHz / 1000} kHz"
                            else "Ready · ${Build.MODEL ?: "Phone"}",
                            color = textMain,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = tabAccent.copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = "Drop: $liveDrop · UR: $liveUr",
                            color = tabAccent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (bannerText != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (bannerIsError) Color(0xFFFF6B6B).copy(alpha = 0.18f) else tabAccent.copy(alpha = 0.16f),
                    border = BorderStroke(
                        1.dp,
                        if (bannerIsError) Color(0xFFFF6B6B).copy(alpha = 0.5f) else tabAccent.copy(alpha = 0.45f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = bannerText!!,
                        color = if (bannerIsError) Color(0xFFFF9B9B) else textMain,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            // 5-tab horizontal pill bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AudioTunerTab.entries.forEach { tab ->
                    val active = selectedTab == tab
                    val pillColor = when (tab) {
                        AudioTunerTab.LAN, AudioTunerTab.ESP32 -> TunerGreen
                        AudioTunerTab.CLOUD -> TunerCloudOrange
                        else -> primary
                    }
                    Surface(
                        shape = RoundedCornerShape(50.dp),
                        color = if (active) pillColor.copy(alpha = 0.22f) else cardBg,
                        border = BorderStroke(1.dp, if (active) pillColor else cardBorder),
                        modifier = Modifier.clickable {
                            selectedTab = tab
                            bannerText = null
                        }
                    ) {
                        Text(
                            text = tab.label,
                            color = if (active) textMain else textSub,
                            fontSize = 12.5.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }
                }
            }

            // Active Tab Content Card
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = cardBg,
                border = BorderStroke(1.dp, cardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    when (selectedTab) {
                        AudioTunerTab.LAN -> LanTabContent(
                            draft = lanDraft,
                            accent = TunerGreen,
                            textMain = textMain,
                            textSub = textSub,
                            border = cardBorder,
                            onChange = { lanDraft = it }
                        )

                        AudioTunerTab.VIVO -> PhoneTabContent(
                            title = "vivo 1814 (Android 8.1)",
                            subtitle = "Saved separately for Wi-Fi vs Internet",
                            isCloud = vivoIsCloud,
                            onModeSwitch = { vivoIsCloud = it },
                            draft = if (vivoIsCloud) vivoCloudDraft else vivoLanDraft,
                            accent = if (vivoIsCloud) TunerCloudOrange else primary,
                            textMain = textMain,
                            textSub = textSub,
                            border = cardBorder,
                            isActiveModel = AudioTuningStore.isCurrentDeviceVivo(),
                            onChange = {
                                if (vivoIsCloud) vivoCloudDraft = it else vivoLanDraft = it
                            }
                        )

                        AudioTunerTab.OTHER -> {
                            val list = if (otherIsCloud) savedCfg.customPhoneCloud else savedCfg.customPhoneLan
                            val activeCustom = list.firstOrNull { it.id == selectedCustomId }
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                // Custom phone chips + Add Phone button
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    SmallChip(
                                        label = "Default",
                                        selected = selectedCustomId == null,
                                        accent = if (otherIsCloud) TunerCloudOrange else primary,
                                        textMain = textMain,
                                        textSub = textSub,
                                        border = cardBorder
                                    ) { selectedCustomId = null }
                                    list.forEach { p ->
                                        SmallChip(
                                            label = p.displayName,
                                            selected = selectedCustomId == p.id,
                                            accent = if (otherIsCloud) TunerCloudOrange else primary,
                                            textMain = textMain,
                                            textSub = textSub,
                                            border = cardBorder
                                        ) {
                                            selectedCustomId = p.id
                                            if (otherIsCloud) otherCloudDraft = p else otherLanDraft = p
                                        }
                                    }
                                    SmallChip(
                                        label = "+ Add Phone",
                                        selected = false,
                                        accent = TunerGreen,
                                        textMain = TunerGreen,
                                        textSub = TunerGreen,
                                        border = TunerGreen.copy(alpha = 0.55f)
                                    ) {
                                        newPhoneName = ""
                                        newPhoneModel = Build.MODEL.orEmpty()
                                        showAddPhoneDialog = true
                                    }
                                }

                                PhoneTabContent(
                                    title = activeCustom?.displayName ?: "Other Phones",
                                    subtitle = activeCustom?.modelMatch?.takeIf { it.isNotBlank() }
                                        ?.let { "Matches phone model: $it" }
                                        ?: "Used for any phone without a custom profile",
                                    isCloud = otherIsCloud,
                                    onModeSwitch = {
                                        otherIsCloud = it
                                        selectedCustomId = null
                                    },
                                    draft = if (otherIsCloud) otherCloudDraft else otherLanDraft,
                                    accent = if (otherIsCloud) TunerCloudOrange else primary,
                                    textMain = textMain,
                                    textSub = textSub,
                                    border = cardBorder,
                                    isActiveModel = !AudioTuningStore.isCurrentDeviceVivo(),
                                    onChange = {
                                        if (otherIsCloud) otherCloudDraft = it else otherLanDraft = it
                                    }
                                )

                                if (activeCustom != null) {
                                    TextButton(
                                        onClick = {
                                            AudioTuningStore.deleteCustomPhone(context, activeCustom.id, isCloud = otherIsCloud)
                                            selectedCustomId = null
                                            bannerText = "Removed ${activeCustom.displayName}"
                                        },
                                        modifier = Modifier.align(Alignment.End)
                                    ) {
                                        Text("Delete profile", color = Color(0xFFFF6B6B), fontSize = 12.sp)
                                    }
                                }
                            }
                        }

                        AudioTunerTab.ESP32 -> Esp32TabContent(
                            draft = espDraft,
                            espIp = espIp,
                            accent = TunerGreen,
                            textMain = textMain,
                            textSub = textSub,
                            border = cardBorder,
                            onChange = { espDraft = it },
                            onPullFromEsp = {
                                if (espIp.isNotBlank()) {
                                    isBusy = true
                                    scope.launch {
                                        val res = AudioTuningStore.fetchEsp32Tuning(context, espIp)
                                        isBusy = false
                                        bannerText = res.message
                                        bannerIsError = !res.ok
                                    }
                                } else {
                                    bannerText = "Set Nasha IP in YouTube Stream first"
                                    bannerIsError = true
                                }
                            }
                        )

                        AudioTunerTab.CLOUD -> CloudTabContent(
                            draft = cloudDraft,
                            accent = TunerCloudOrange,
                            textMain = textMain,
                            textSub = textSub,
                            border = cardBorder,
                            onChange = { cloudDraft = it }
                        )
                    }
                }
            }

            // Saved Device Summary Peek Card
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = cardBg,
                border = BorderStroke(1.dp, cardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Saved Profiles",
                        color = textSub,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    SavedSummaryRow(
                        icon = Icons.Filled.PhoneAndroid,
                        iconTint = primary,
                        title = "vivo 1814",
                        detail = "Wi-Fi ${savedCfg.vivoLan.bufferMs} ms · Cloud ${savedCfg.vivoCloud.bufferMs} ms",
                        textMain = textMain,
                        textSub = textSub,
                        border = cardBorder
                    ) { selectedTab = AudioTunerTab.VIVO }
                    SavedSummaryRow(
                        icon = Icons.Filled.Memory,
                        iconTint = TunerGreen,
                        title = "ESP32-S3 (Nasha)",
                        detail = "Wi-Fi ${savedCfg.esp32.musicLanPrebufMs} ms · Vol ${savedCfg.esp32.volumePct}%",
                        textMain = textMain,
                        textSub = textSub,
                        border = cardBorder
                    ) { selectedTab = AudioTunerTab.ESP32 }
                    SavedSummaryRow(
                        icon = Icons.Filled.Cloud,
                        iconTint = TunerCloudOrange,
                        title = "Cloud Relay (Internet)",
                        detail = "${savedCfg.cloudRelay.sampleRateHz / 1000} kHz · ${savedCfg.cloudRelay.packetDurationMs} ms · Nasha ${savedCfg.cloudRelay.esp32WssPrebufMs / 1000}s",
                        textMain = textMain,
                        textSub = textSub,
                        border = cardBorder
                    ) { selectedTab = AudioTunerTab.CLOUD }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
        }

        // ---- STICKY BOTTOM ACTION BAR ----
        Surface(
            color = bg,
            border = BorderStroke(1.dp, cardBorder.copy(alpha = 0.6f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = { handleSaveAndApply() },
                    enabled = !isBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = tabAccent,
                        contentColor = if (tabAccent == TunerLavender) Color(0xFF1E142D) else Color.White
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = Color.White
                        )
                    } else {
                        Text(
                            text = if (selectedTab == AudioTunerTab.ESP32) "Save & Send to Nasha" else "Save & Apply Live",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                OutlinedButton(
                    onClick = {
                        val previewBuf = when (selectedTab) {
                            AudioTunerTab.VIVO -> if (vivoIsCloud) vivoCloudDraft.bufferMs else vivoLanDraft.bufferMs
                            AudioTunerTab.OTHER -> if (otherIsCloud) otherCloudDraft.bufferMs else otherLanDraft.bufferMs
                            AudioTunerTab.CLOUD -> cloudDraft.phoneBufferMs
                            AudioTunerTab.ESP32 -> espDraft.musicLanPrebufMs
                            AudioTunerTab.LAN -> 240
                        }
                        playTestChime(previewBuf)
                    },
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, cardBorder),
                    modifier = Modifier.height(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = "Test Sound",
                        tint = textMain,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Test", color = textMain, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    if (showAddPhoneDialog) {
        AlertDialog(
            onDismissRequest = { showAddPhoneDialog = false },
            containerColor = cardBg,
            title = { Text("Add Phone Profile", color = textMain, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = newPhoneName,
                        onValueChange = { newPhoneName = it },
                        label = { Text("Profile name (e.g. Moto BT)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = newPhoneModel,
                        onValueChange = { newPhoneModel = it },
                        label = { Text("Phone model to match") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val cleanName = newPhoneName.trim().ifBlank { "My Phone" }
                        val id = "custom_${System.currentTimeMillis()}"
                        val base = if (otherIsCloud) otherCloudDraft else otherLanDraft
                        val created = base.copy(
                            id = id,
                            displayName = cleanName,
                            modelMatch = newPhoneModel.trim()
                        )
                        AudioTuningStore.saveCustomPhone(context, created, isCloud = otherIsCloud)
                        selectedCustomId = id
                        if (otherIsCloud) otherCloudDraft = created else otherLanDraft = created
                        showAddPhoneDialog = false
                        bannerText = "Added $cleanName (${if (otherIsCloud) "Cloud" else "LAN"})"
                    }
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showAddPhoneDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun LanTabContent(
    draft: LanStreamProfile,
    accent: Color,
    textMain: Color,
    textSub: Color,
    border: Color,
    onChange: (LanStreamProfile) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text("Same Wi-Fi (LAN) Rules", color = textMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text("How audio leaves your phone over Wi-Fi / hotspot", color = textSub, fontSize = 11.5.sp)
        }
    }

    // Quick presets
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallChip("Fast", false, accent, textMain, textSub, border) {
            onChange(
                draft.copy(
                    chunkDurationMs = 10, maxUdpPayloadBytes = 960, interTargetPacingMs = 0,
                    txQueueCapacityChunks = 24, statusPollIntervalMs = 800, streamIdleTimeoutMs = 3000
                )
            )
        }
        SmallChip("Balanced", draft.chunkDurationMs == 20 && draft.interTargetPacingMs == 1, accent, textMain, textSub, border) {
            onChange(LanStreamProfile())
        }
        SmallChip("2+ Devices", draft.interTargetPacingMs >= 2, accent, textMain, textSub, border) {
            onChange(
                draft.copy(
                    sampleRateHz = 24000, chunkDurationMs = 20, maxUdpPayloadBytes = 1280,
                    interTargetPacingMs = 2, phoneSocketRcvBufKb = 384, esp32SocketRcvBufKb = 80,
                    txQueueCapacityChunks = 60, statusPollIntervalMs = 1800, streamIdleTimeoutMs = 5000
                )
            )
        }
    }

    ChipSelectorRow(
        label = "Sound Quality",
        hint = "Higher = clearer sound, uses more Wi-Fi speed",
        options = listOf(16000 to "16 kHz", 24000 to "24 kHz", 48000 to "48 kHz"),
        selected = draft.sampleRateHz,
        accent = accent, textMain = textMain, textSub = textSub, border = border
    ) { onChange(draft.copy(sampleRateHz = it)) }

    ChipSelectorRow(
        label = "Send Speed",
        hint = "How often audio pieces are sent",
        options = listOf(10 to "10 ms", 20 to "20 ms", 30 to "30 ms", 40 to "40 ms"),
        selected = draft.chunkDurationMs,
        accent = accent, textMain = textMain, textSub = textSub, border = border
    ) { onChange(draft.copy(chunkDurationMs = it)) }

    TunerSlider(
        label = "Max Packet Size",
        hint = "Keeps each Wi-Fi piece small so routers don't drop it",
        valueText = "${draft.maxUdpPayloadBytes} B",
        value = draft.maxUdpPayloadBytes.toFloat(),
        range = 512f..1400f,
        steps = 27,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(maxUdpPayloadBytes = it.roundToInt())) }

    TunerSlider(
        label = "Gap Between Devices",
        hint = "Tiny pause when sending to 2+ devices at once",
        valueText = "${draft.interTargetPacingMs} ms",
        value = draft.interTargetPacingMs.toFloat(),
        range = 0f..5f,
        steps = 4,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(interTargetPacingMs = it.roundToInt())) }

    TunerSlider(
        label = "Phone Safety Storage",
        hint = "Extra waiting room on phone for arriving Wi-Fi data",
        valueText = "${draft.phoneSocketRcvBufKb} KB",
        value = draft.phoneSocketRcvBufKb.toFloat(),
        range = 64f..512f,
        steps = 6,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(phoneSocketRcvBufKb = (it / 64f).roundToInt() * 64)) }

    TunerSlider(
        label = "Nasha Safety Storage",
        hint = "Extra waiting room on ESP32 for arriving Wi-Fi data",
        valueText = "${draft.esp32SocketRcvBufKb} KB",
        value = draft.esp32SocketRcvBufKb.toFloat(),
        range = 32f..96f,
        steps = 3,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(esp32SocketRcvBufKb = (it / 16f).roundToInt() * 16)) }

    TunerSlider(
        label = "Sender Waiting List",
        hint = "Audio pieces held on sending phone before leaving",
        valueText = "${draft.txQueueCapacityChunks} pcs",
        value = draft.txQueueCapacityChunks.toFloat(),
        range = 20f..80f,
        steps = 5,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(txQueueCapacityChunks = (it / 10f).roundToInt() * 10)) }

    TunerSlider(
        label = "Connection Check Speed",
        hint = "How often status updates check the speaker",
        valueText = "${"%.1f".format(draft.statusPollIntervalMs / 1000f)} s",
        value = draft.statusPollIntervalMs.toFloat(),
        range = 500f..3000f,
        steps = 9,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(statusPollIntervalMs = (it / 100f).roundToInt() * 100)) }

    TunerSlider(
        label = "Retry Sensitivity",
        hint = "Failed sends allowed before auto-reconnecting",
        valueText = "${draft.reconnectErrorThreshold} tries",
        value = draft.reconnectErrorThreshold.toFloat(),
        range = 3f..20f,
        steps = 16,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(reconnectErrorThreshold = it.roundToInt())) }

    TunerSlider(
        label = "Stop Wait Time",
        hint = "Wait time with no sound before marking stopped",
        valueText = "${"%.1f".format(draft.streamIdleTimeoutMs / 1000f)} s",
        value = draft.streamIdleTimeoutMs.toFloat(),
        range = 2000f..8000f,
        steps = 11,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(streamIdleTimeoutMs = (it / 500f).roundToInt() * 500)) }

    val kbps = (draft.sampleRateHz * 16) / 1000
    val pktPerSec = 1000 / draft.chunkDurationMs.coerceAtLeast(1)
    SummaryBadge(
        text = "${draft.sampleRateHz / 1000} kHz · ~$kbps kbps · $pktPerSec pcs/sec",
        accent = accent
    )
}

@Composable
private fun PhoneTabContent(
    title: String,
    subtitle: String,
    isCloud: Boolean,
    onModeSwitch: (Boolean) -> Unit,
    draft: PhoneReceiverProfile,
    accent: Color,
    textMain: Color,
    textSub: Color,
    border: Color,
    isActiveModel: Boolean,
    onChange: (PhoneReceiverProfile) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = textMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text(subtitle, color = textSub, fontSize = 11.5.sp)
        }
        if (isActiveModel) {
            Surface(
                shape = RoundedCornerShape(50.dp),
                color = TunerGreen.copy(alpha = 0.2f)
            ) {
                Text(
                    "THIS PHONE",
                    color = TunerGreen,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }

    // Separate Wi-Fi (LAN) vs Internet (Cloud) switch for this phone
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallChip("Wi-Fi (LAN)", !isCloud, TunerGreen, textMain, textSub, border) { onModeSwitch(false) }
        SmallChip("Internet (Cloud)", isCloud, TunerCloudOrange, textMain, textSub, border) { onModeSwitch(true) }
    }

    // Quick presets
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        SmallChip("Fast", false, accent, textMain, textSub, border) {
            onChange(
                draft.copy(
                    bufferMs = 240,
                    prebufferChunks = if (isCloud) 2 else 6,
                    pollTimeoutMs = if (isCloud) 240 else 160,
                    silentFlushMs = 600
                )
            )
        }
        SmallChip("Balanced", draft.bufferMs in 400..720 && draft.prebufferChunks <= 20, accent, textMain, textSub, border) {
            onChange(
                draft.copy(
                    bufferMs = 640,
                    prebufferChunks = if (isCloud) 3 else 10,
                    capacityChunks = if (isCloud) 64 else 56,
                    pollTimeoutMs = if (isCloud) 300 else 240,
                    silentFlushMs = 1500,
                    cacheLocalIp = true
                )
            )
        }
        if (!isCloud) {
            SmallChip("Anti-Stall (2.2s)", draft.prebufferChunks >= 90, TunerGreen, textMain, textSub, border) {
                onChange(
                    draft.copy(
                        bufferMs = 720,
                        prebufferChunks = 110,
                        capacityChunks = 140,
                        pollTimeoutMs = 300,
                        silentFlushMs = 2000,
                        cacheLocalIp = true
                    )
                )
            }
        }
    }

    TunerSlider(
        label = "Speaker Cushion",
        hint = "Main anti-break storage for speaker / Bluetooth",
        valueText = "${draft.bufferMs} ms",
        value = draft.bufferMs.toFloat(),
        range = 120f..1000f,
        steps = 21,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(bufferMs = (it / 40f).roundToInt() * 40)) }

    TunerSlider(
        label = "Start Wait",
        hint = if (isCloud) "Pieces collected before Cloud song starts"
               else "Total buffer before play (110 pcs = 2.2s anti-stall)",
        valueText = if (isCloud) "${draft.prebufferChunks} pcs"
                    else "${draft.prebufferChunks} pcs (${"%.1f".format(draft.prebufferChunks * 0.02f)}s)",
        value = draft.prebufferChunks.toFloat(),
        range = if (isCloud) 1f..10f else 2f..120f,
        steps = if (isCloud) 8 else 58,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(prebufferChunks = it.roundToInt())) }

    TunerSlider(
        label = "Max Backup Storage",
        hint = "Most audio pieces saved during Wi-Fi pauses",
        valueText = "${draft.capacityChunks} pcs",
        value = draft.capacityChunks.toFloat(),
        range = 12f..200f,
        steps = 46,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(capacityChunks = (it / 4f).roundToInt() * 4)) }

    TunerSlider(
        label = "Pause Wait",
        hint = "How long to wait for late data before re-loading",
        valueText = "${draft.pollTimeoutMs} ms",
        value = draft.pollTimeoutMs.toFloat(),
        range = if (isCloud) 120f..500f else 80f..400f,
        steps = 15,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(pollTimeoutMs = (it / 20f).roundToInt() * 20)) }

    TunerSlider(
        label = "Quiet Gap Hold",
        hint = "Keeps soft music intros/pauses from cutting off",
        valueText = "${"%.1f".format(draft.silentFlushMs / 1000f)} s",
        value = draft.silentFlushMs.toFloat(),
        range = 200f..2000f,
        steps = 17,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(silentFlushMs = (it / 100f).roundToInt() * 100)) }

    if (!isCloud) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Save Wi-Fi Address", color = textMain, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                Text("Keeps IP saved instead of re-checking every second", color = textSub, fontSize = 11.sp)
            }
            Switch(
                checked = draft.cacheLocalIp,
                onCheckedChange = { onChange(draft.copy(cacheLocalIp = it)) },
                colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = accent)
            )
        }
    }
}

@Composable
private fun Esp32TabContent(
    draft: Esp32SpeakerProfile,
    espIp: String,
    accent: Color,
    textMain: Color,
    textSub: Color,
    border: Color,
    onChange: (Esp32SpeakerProfile) -> Unit,
    onPullFromEsp: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Nasha ESP32-S3 Speaker", color = textMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text(
                if (espIp.isNotBlank()) "Saved on phone & Nasha ($espIp)" else "Connect Nasha Wi-Fi to sync",
                color = textSub,
                fontSize = 11.5.sp
            )
        }
        TextButton(onClick = onPullFromEsp) {
            Text("Read", color = accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }

    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        SmallChip("Fast", draft.musicLanPrebufMs <= 250, accent, textMain, textSub, border) {
            onChange(draft.copy(musicLanPrebufMs = 200, musicLanWarmResumeMs = 140, underrunGraceMs = 100, silentUdpFlushMs = 400))
        }
        SmallChip("Balanced", draft.musicLanPrebufMs in 400..600, accent, textMain, textSub, border) {
            onChange(Esp32SpeakerProfile())
        }
        SmallChip("Anti-Stall (2.5s)", draft.musicLanPrebufMs >= 2000, accent, textMain, textSub, border) {
            onChange(draft.copy(musicLanPrebufMs = 2500, musicLanWarmResumeMs = 1800, underrunGraceMs = 200, silentUdpFlushMs = 1500))
        }
    }

    TunerSlider(
        label = "Start Cushion (Wi-Fi)",
        hint = "Music saved in Nasha's memory before playing (up to 3.0s)",
        valueText = "${draft.musicLanPrebufMs} ms",
        value = draft.musicLanPrebufMs.toFloat(),
        range = 100f..3000f,
        steps = 28,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(musicLanPrebufMs = (it / 100f).roundToInt() * 100)) }

    TunerSlider(
        label = "Quick Resume",
        hint = "Cushion when continuing after a pause (up to 2.5s)",
        valueText = "${draft.musicLanWarmResumeMs} ms",
        value = draft.musicLanWarmResumeMs.toFloat(),
        range = 80f..2500f,
        steps = 23,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(musicLanWarmResumeMs = (it / 100f).roundToInt() * 100)) }

    TunerSlider(
        label = "Skip-Glitch Wait",
        hint = "Short dip ignored before reloading music",
        valueText = "${draft.underrunGraceMs} ms",
        value = draft.underrunGraceMs.toFloat(),
        range = 50f..400f,
        steps = 13,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(underrunGraceMs = (it / 25f).roundToInt() * 25)) }

    TunerSlider(
        label = "Quiet Gap Hold",
        hint = "Keeps soft vocal pauses from stopping playback",
        valueText = "${"%.1f".format(draft.silentUdpFlushMs / 1000f)} s",
        value = draft.silentUdpFlushMs.toFloat(),
        range = 200f..2000f,
        steps = 17,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(silentUdpFlushMs = (it / 100f).roundToInt() * 100)) }

    TunerSlider(
        label = "Speaker Volume",
        hint = "Nasha's loudness (85% keeps sound crisp & crack-free)",
        valueText = "${draft.volumePct}%",
        value = draft.volumePct.toFloat(),
        range = 0f..100f,
        steps = 19,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(volumePct = (it / 5f).roundToInt() * 5)) }

    SummaryBadge(text = "Saved permanently inside Nasha memory (2 MB ring)", accent = accent)
}

@Composable
private fun CloudTabContent(
    draft: CloudRelayProfile,
    accent: Color,
    textMain: Color,
    textSub: Color,
    border: Color,
    onChange: (CloudRelayProfile) -> Unit
) {
    Column {
        Text("Cloud Relay (Internet Rules)", color = textMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text("Compressed audio for different networks & mobile data", color = textSub, fontSize = 11.5.sp)
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallChip("Fast Start", draft.packetDurationMs == 100, accent, textMain, textSub, border) {
            onChange(draft.copy(packetDurationMs = 100, phonePrebufferChunks = 2, esp32WssPrebufMs = 5000))
        }
        SmallChip("Balanced", draft.sampleRateHz == 16000 && draft.packetDurationMs == 200, accent, textMain, textSub, border) {
            onChange(CloudRelayProfile())
        }
        SmallChip("Low Data", draft.sampleRateHz == 16000 && draft.esp32WssPrebufMs >= 12000, accent, textMain, textSub, border) {
            onChange(draft.copy(sampleRateHz = 16000, packetDurationMs = 200, esp32WssPrebufMs = 12000, silentWssFlushMs = 4000))
        }
    }

    ChipSelectorRow(
        label = "Sound Quality",
        hint = "Lower = saves mobile data & avoids stalls",
        options = listOf(16000 to "16 kHz", 24000 to "24 kHz", 48000 to "48 kHz"),
        selected = draft.sampleRateHz,
        accent = accent, textMain = textMain, textSub = textSub, border = border
    ) { onChange(draft.copy(sampleRateHz = it)) }

    ChipSelectorRow(
        label = "Piece Size",
        hint = "Bigger pieces = fewer internet requests (Free-plan safe)",
        options = listOf(100 to "100 ms", 150 to "150 ms", 200 to "200 ms"),
        selected = draft.packetDurationMs,
        accent = accent, textMain = textMain, textSub = textSub, border = border
    ) { onChange(draft.copy(packetDurationMs = it)) }

    TunerSlider(
        label = "Phone Speaker Cushion",
        hint = "Default anti-break cushion for Cloud songs",
        valueText = "${draft.phoneBufferMs} ms",
        value = draft.phoneBufferMs.toFloat(),
        range = 120f..1000f,
        steps = 21,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(phoneBufferMs = (it / 40f).roundToInt() * 40)) }

    TunerSlider(
        label = "Phone Start Wait",
        hint = "Pieces collected before Cloud song starts",
        valueText = "${draft.phonePrebufferChunks} pcs",
        value = draft.phonePrebufferChunks.toFloat(),
        range = 1f..10f,
        steps = 8,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(phonePrebufferChunks = it.roundToInt())) }

    TunerSlider(
        label = "Phone Pause Wait",
        hint = "Keep higher than Piece Size so sound stays smooth",
        valueText = "${draft.phonePollTimeoutMs} ms",
        value = draft.phonePollTimeoutMs.toFloat(),
        range = 120f..500f,
        steps = 18,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(phonePollTimeoutMs = (it / 20f).roundToInt() * 20)) }

    TunerSlider(
        label = "Nasha Internet Cushion",
        hint = "Deep memory cushion for slow mobile data drops",
        valueText = "${"%.1f".format(draft.esp32WssPrebufMs / 1000f)} s",
        value = draft.esp32WssPrebufMs.toFloat(),
        range = 2000f..15000f,
        steps = 12,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(esp32WssPrebufMs = (it / 1000f).roundToInt() * 1000)) }

    TunerSlider(
        label = "Quiet Gap Hold (Cloud)",
        hint = "Wait time on silence over internet before clearing",
        valueText = "${"%.1f".format(draft.silentWssFlushMs / 1000f)} s",
        value = draft.silentWssFlushMs.toFloat(),
        range = 1000f..6000f,
        steps = 9,
        accent = accent, textMain = textMain, textSub = textSub
    ) { onChange(draft.copy(silentWssFlushMs = (it / 500f).roundToInt() * 500)) }

    val kbps = (draft.sampleRateHz * 4) / 1000
    SummaryBadge(text = "${draft.sampleRateHz / 1000} kHz · ~$kbps kbps · 4× compressed (low data)", accent = accent)
}

@Composable
private fun TunerSlider(
    label: String,
    hint: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    accent: Color,
    textMain: Color,
    textSub: Color,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, color = textMain, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                Text(hint, color = textSub, fontSize = 11.sp)
            }
            Spacer(modifier = Modifier.width(8.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = accent.copy(alpha = 0.16f)
            ) {
                Text(
                    text = valueText,
                    color = accent,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                )
            }
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            steps = steps,
            colors = SliderDefaults.colors(
                thumbColor = accent,
                activeTrackColor = accent,
                inactiveTrackColor = textSub.copy(alpha = 0.25f)
            ),
            modifier = Modifier.height(28.dp)
        )
    }
}

@Composable
private fun ChipSelectorRow(
    label: String,
    hint: String,
    options: List<Pair<Int, String>>,
    selected: Int,
    accent: Color,
    textMain: Color,
    textSub: Color,
    border: Color,
    onSelect: (Int) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Column {
            Text(label, color = textMain, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            Text(hint, color = textSub, fontSize = 11.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (value, text) ->
                SmallChip(text, selected == value, accent, textMain, textSub, border) { onSelect(value) }
            }
        }
    }
}

@Composable
private fun SmallChip(
    label: String,
    selected: Boolean,
    accent: Color,
    textMain: Color,
    textSub: Color,
    border: Color,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(50.dp),
        color = if (selected) accent.copy(alpha = 0.22f) else Color.Transparent,
        border = BorderStroke(1.dp, if (selected) accent else border),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            color = if (selected) textMain else textSub,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun SummaryBadge(text: String, accent: Color) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = accent.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = text,
            color = accent,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        )
    }
}

@Composable
private fun SavedSummaryRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: Color,
    title: String,
    detail: String,
    textMain: Color,
    textSub: Color,
    border: Color,
    onOpen: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = textMain, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(detail, color = textSub, fontSize = 11.sp)
        }
        Surface(
            shape = RoundedCornerShape(50.dp),
            border = BorderStroke(1.dp, border),
            modifier = Modifier.clickable(onClick = onOpen)
        ) {
            Text(
                "Edit",
                color = textMain,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
            )
        }
    }
}
