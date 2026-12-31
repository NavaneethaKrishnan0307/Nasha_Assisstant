package com.lovebot.connect

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.lovebot.connect.audio.AudioOutputDevice
import com.lovebot.connect.audio.AudioOutputRoute
import com.lovebot.connect.audio.AudioOutputRouter
import com.lovebot.connect.audio.AudioOutputState
import com.lovebot.connect.audio.AudioTransportMode
import com.lovebot.connect.audio.CloudflarePhoneReceiverManager
import com.lovebot.connect.audio.Esp32AudioReceiverFirmware
import com.lovebot.connect.audio.LocalWifiPhoneReceiverManager
import com.lovebot.connect.audio.PhoneReceiverService
import com.lovebot.connect.audio.ReceiverStatus
import com.lovebot.connect.audio.StreamingStatus
import com.lovebot.connect.audio.UniversalAudioCaptureManager
import com.lovebot.connect.audio.WifiConnectionStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private val LightPurpleBack = Color(0xFFA78BFA)
private val StreamGreen = Color(0xFF1DB954)
private val WarningAmber = Color(0xFFFFB74D)
private val ErrorRed = Color(0xFFFF6B6B)
private val CloudflareOrange = Color(0xFFF38020)

@Composable
fun SpotifyScreen(
    isDarkMode: Boolean,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val state by UniversalAudioCaptureManager.state.collectAsState()
    val receiverState by CloudflarePhoneReceiverManager.state.collectAsState()
    val localRxState by LocalWifiPhoneReceiverManager.state.collectAsState()
    val audioOutputState by AudioOutputRouter.state.collectAsState()
    val anyReceiverListening = receiverState.isListening || localRxState.isListening

    var isReceiverTestMode by remember { mutableStateOf(false) }
    var receiverTransportMode by remember { mutableStateOf(AudioTransportMode.LOCAL_WIFI_UDP) }
    var showFirmwareDialog by remember { mutableStateOf(false) }
    var firmwareTabCloudflare by remember { mutableStateOf(true) }
    var idlePlaybackDetected by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        UniversalAudioCaptureManager.syncPreferencesAndPermissions(context)
    }

    LaunchedEffect(isReceiverTestMode, receiverTransportMode) {
        if (isReceiverTestMode) {
            AudioOutputRouter.initialize(context)
            if (receiverTransportMode == AudioTransportMode.CLOUDFLARE_RELAY) {
                CloudflarePhoneReceiverManager.syncIdentity(context)
                if (receiverState.pairingCode == "------" && !receiverState.isBusy) {
                    CloudflarePhoneReceiverManager.refreshPairingCode(context)
                }
            } else {
                LocalWifiPhoneReceiverManager.refreshLocalIp()
            }
        }
    }

    LaunchedEffect(state.isStreamingActive) {
        val audioMgr = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        while (isActive) {
            idlePlaybackDetected = audioMgr?.isMusicActive == true
            delay(1000L)
        }
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        android.util.Log.i("SpotifyScreen", "MediaProjection result: code=${result.resultCode} hasData=${data != null}")
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            UniversalAudioCaptureManager.startStreamingWithProjection(
                context = context,
                resultCode = result.resultCode,
                data = data
            )
        } else {
            Toast.makeText(
                context,
                "Audio capture permission was cancelled.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun launchProjectionConsent() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(
                context,
                "System audio capture requires Android 10 (API 29) or higher.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val projectionManager =
            context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (projectionManager == null) {
            Toast.makeText(
                context,
                "MediaProjection service is unavailable on this device.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projectionManager.createScreenCaptureIntent(
                android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()
            )
        } else {
            projectionManager.createScreenCaptureIntent()
        }
        mediaProjectionLauncher.launch(captureIntent)
    }

    val notificationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        launchProjectionConsent()
    }

    val recordAudioPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        UniversalAudioCaptureManager.setRecordAudioGranted(granted)
        if (granted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                launchProjectionConsent()
            }
        } else {
            Toast.makeText(
                context,
                "Audio permission (RECORD_AUDIO) is required for Android AudioPlaybackCapture.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun onStartStreamingClick() {
        if (state.transportMode == AudioTransportMode.CLOUDFLARE_RELAY &&
            state.selectedDevice == null &&
            state.selectedDeviceId.isBlank()
        ) {
            Toast.makeText(
                context,
                "Pair LoveBot first using the 6-character code on LoveBot's screen.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val hasRecordPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        UniversalAudioCaptureManager.setRecordAudioGranted(hasRecordPerm)

        if (!hasRecordPerm) {
            recordAudioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchProjectionConsent()
        }
    }

    // Theme colors matching existing LoveBot Connect palette
    val backgroundColor = if (isDarkMode) Color(0xFF171221) else Color(0xFFFAF7FF)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val innerCardBg = if (isDarkMode) Color(0xFF332746) else Color(0xFFF3EBFC)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)
    val subtitleColor = if (isDarkMode) Color(0xFFC5B8D8) else Color(0xFF6B5C80)
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val primaryPurple = Color(0xFF6745A5)

    val activeSourceDisplay = if (state.isStreamingActive) {
        state.activeSourceApp
    } else if (idlePlaybackDetected) {
        val prefs = context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
        val spPlaying = prefs.getBoolean("spotify_is_playing", false)
        val spTrack = prefs.getString("spotify_current_track", null)
        if (spPlaying && !spTrack.isNullOrBlank() && spTrack != "No track playing") {
            "Spotify · $spTrack (Playing on phone)"
        } else {
            "Android Media Playback detected on phone"
        }
    } else {
        "Any compatible Android app (Spotify, Brave, Chrome, YouTube Music, Apple Music, local players)"
    }

    val isRelayMode = state.transportMode == AudioTransportMode.CLOUDFLARE_RELAY
    val canStartStream = !state.isStreamingActive &&
        state.isPlaybackCaptureSupportedOs &&
        (!isRelayMode || state.selectedDevices.isNotEmpty() || state.selectedDeviceId.isNotBlank())

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        // Top bar with existing Spotify screen name & navigation
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            IconButton(onClick = onBackClick) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = LightPurpleBack,
                    modifier = Modifier.size(26.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Spotify Connect",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = textColor
                )
                Text(
                    text = if (isReceiverTestMode) {
                        if (receiverTransportMode == AudioTransportMode.CLOUDFLARE_RELAY) {
                            "Mobile 2 Test Receiver · Cloudflare Relay → Phone Speaker"
                        } else {
                            "Mobile 2 Test Receiver · Same Wi-Fi (LAN) → Phone Speaker"
                        }
                    } else {
                        "Universal Android audio → Cloudflare / Wi-Fi → LoveBot"
                    },
                    fontSize = 12.sp,
                    color = subtitleColor
                )
            }

            IconButton(onClick = { showFirmwareDialog = true }) {
                Icon(
                    imageVector = Icons.Filled.Code,
                    contentDescription = "ESP32-S3 Receiver Firmware",
                    tint = primaryPurple
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Role Switcher: Mobile 1 (Transmitter) vs Mobile 2 (Phone Receiver Test Mode)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = !isReceiverTestMode,
                enabled = !anyReceiverListening,
                onClick = { isReceiverTestMode = false },
                label = {
                    Text(
                        text = "Mobile 1 · Transmitter",
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Mic,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                },
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = isReceiverTestMode,
                enabled = !state.isStreamingActive,
                onClick = { isReceiverTestMode = true },
                label = {
                    Text(
                        text = "Mobile 2 · Receiver (Test)",
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Speaker,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                },
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(14.dp))

        if (!isReceiverTestMode) {
        // ------------------------------------------------------------------
        // SECTION 0: VOICE SPOTIFY -> BOT SPEAKER READINESS
        // ------------------------------------------------------------------
        val spotifyInstalled = remember(context) {
            context.packageManager.getLaunchIntentForPackage("com.spotify.music") != null
        }
        val canDrawOverlays = remember {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
        }
        Card(
            modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(
                1.dp,
                if (spotifyInstalled && state.isStreamingActive) StreamGreen else borderColor
            )
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Voice Spotify → Bot Speaker",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = textColor
                )
                Text(
                    text = "Say \"Nasha, play <song> on Spotify\". Spotify opens & plays on your phone while audio streams to the ESP32-S3 speaker.",
                    fontSize = 11.sp,
                    color = subtitleColor,
                    lineHeight = 15.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    AssistChip(
                        onClick = {},
                        label = { Text(if (spotifyInstalled) "Spotify ✓" else "Install Spotify", fontSize = 10.sp) }
                    )
                    AssistChip(
                        onClick = { if (!state.isStreamingActive) onStartStreamingClick() },
                        label = { Text(if (state.isStreamingActive) "Audio Armed ✓" else "Arm Audio", fontSize = 10.sp) }
                    )
                    if (!canDrawOverlays && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        AssistChip(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                    )
                                }
                            },
                            label = { Text("Allow BG Launch", fontSize = 10.sp) }
                        )
                    }
                }
            }
        }

        // ------------------------------------------------------------------
        // SECTION 1: AUDIO SOURCE
        // ------------------------------------------------------------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(StreamGreen.copy(alpha = 0.16f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Filled.GraphicEq,
                            contentDescription = null,
                            tint = StreamGreen,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Audio Source",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = textColor
                        )
                        Text(
                            text = "Universal Android AudioPlaybackCapture (No Bluetooth)",
                            fontSize = 11.sp,
                            color = subtitleColor
                        )
                    }
                    Surface(
                        color = if (state.isExternalPlaybackActive || idlePlaybackDetected) {
                            StreamGreen.copy(alpha = 0.16f)
                        } else {
                            Color.Gray.copy(alpha = 0.15f)
                        },
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = if (state.isExternalPlaybackActive || idlePlaybackDetected) "Audio Active" else "Standby",
                            color = if (state.isExternalPlaybackActive || idlePlaybackDetected) StreamGreen else subtitleColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = innerCardBg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "DETECTED SOURCE",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = primaryPurple,
                            letterSpacing = 0.8.sp
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = activeSourceDisplay,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Supports Spotify, Brave Browser & YouTube, Chrome, YouTube Music, Apple Music (where permitted), local audio players, and other compatible Android apps.",
                            fontSize = 11.sp,
                            color = subtitleColor,
                            lineHeight = 15.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (state.unsupportedWarning != null) {
                        ErrorRed.copy(alpha = 0.14f)
                    } else {
                        WarningAmber.copy(alpha = 0.12f)
                    },
                    border = BorderStroke(
                        1.dp,
                        if (state.unsupportedWarning != null) ErrorRed.copy(alpha = 0.6f)
                        else WarningAmber.copy(alpha = 0.4f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = if (state.unsupportedWarning != null) Icons.Filled.Warning else Icons.Filled.Info,
                            contentDescription = null,
                            tint = if (state.unsupportedWarning != null) ErrorRed else WarningAmber,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = state.unsupportedWarning
                                ?: "Note: Android allows individual apps to opt out of AudioPlaybackCapture, and DRM-protected streams cannot be captured. Switch to a compatible app or track if audio captures as silence.",
                            fontSize = 11.sp,
                            color = textColor.copy(alpha = 0.9f),
                            lineHeight = 15.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedButton(
                    onClick = {
                        try {
                            val spotifyIntent = context.packageManager.getLaunchIntentForPackage("com.spotify.music")
                            if (spotifyIntent != null) {
                                context.startActivity(spotifyIntent)
                            } else {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://open.spotify.com")))
                            }
                        } catch (_: Exception) {
                            Toast.makeText(context, "Unable to launch Spotify app", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp),
                    shape = RoundedCornerShape(21.dp),
                    border = BorderStroke(1.dp, StreamGreen)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        tint = StreamGreen,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Open Spotify App (or play from any app)",
                        color = StreamGreen,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ------------------------------------------------------------------
        // SECTION 2: AUDIO STREAMING (SAME WI-FI LAN DEFAULT / CLOUDFLARE RELAY OPTIONAL)
        // ------------------------------------------------------------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (isRelayMode) Icons.Filled.Cloud else Icons.Filled.Wifi,
                        contentDescription = null,
                        tint = if (isRelayMode) CloudflareOrange else primaryPurple,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Audio Streaming",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor,
                        modifier = Modifier.weight(1f)
                    )
                    StatusPill(
                        label = state.streamingStatus.label,
                        color = when (state.streamingStatus) {
                            StreamingStatus.STREAMING -> StreamGreen
                            StreamingStatus.STARTING, StreamingStatus.RECONNECTING -> WarningAmber
                            StreamingStatus.UNSUPPORTED_APP, StreamingStatus.ERROR -> ErrorRed
                            StreamingStatus.IDLE, StreamingStatus.STOPPED -> subtitleColor
                        }
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Transport Mode Selector (Same Wi-Fi LAN default vs Cloudflare Internet Relay for different networks)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AudioTransportMode.entries.forEach { mode ->
                        FilterChip(
                            selected = state.transportMode == mode,
                            enabled = !state.isStreamingActive,
                            onClick = { UniversalAudioCaptureManager.updateTransportMode(context, mode) },
                            label = { Text(mode.label, fontSize = 11.sp) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                if (isRelayMode) {
                    // Cross-Network Pairing & Paired LoveBot Device Picker
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = innerCardBg,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "CLOUDFLARE RELAY PAIRING",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = CloudflareOrange,
                                    letterSpacing = 0.8.sp
                                )
                                TextButton(
                                    onClick = { UniversalAudioCaptureManager.refreshPairedDevices(context) },
                                    enabled = !state.isPairingBusy,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text("Refresh", fontSize = 11.sp)
                                }
                            }

                            Text(
                                text = "Stream across completely different Wi-Fi or mobile data networks via nasha-ai Cloudflare Relay (no local IP needed).",
                                fontSize = 11.sp,
                                color = subtitleColor,
                                lineHeight = 15.sp
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = state.pairingCodeInput,
                                    onValueChange = { UniversalAudioCaptureManager.updatePairingCodeInput(it) },
                                    enabled = !state.isPairingBusy && !state.isStreamingActive,
                                    label = { Text("6-Char Code") },
                                    placeholder = { Text("ABC234") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                )
                                Button(
                                    onClick = {
                                        UniversalAudioCaptureManager.pairDevice(context, state.pairingCodeInput) { _, msg ->
                                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    enabled = !state.isPairingBusy && state.pairingCodeInput.length == 6 && !state.isStreamingActive,
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = CloudflareOrange),
                                    modifier = Modifier.height(52.dp)
                                ) {
                                    Text(if (state.isPairingBusy) "..." else "Pair", color = Color.White, fontWeight = FontWeight.Bold)
                                }
                            }

                            if (state.pairedDevices.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    state.pairedDevices.forEach { dev ->
                                        val selected = if (state.selectedDeviceIds.isEmpty()) {
                                            state.selectedDeviceId == dev.deviceId
                                        } else {
                                            dev.deviceId in state.selectedDeviceIds
                                        }
                                        FilterChip(
                                            selected = selected,
                                            enabled = !state.isStreamingActive,
                                            onClick = { UniversalAudioCaptureManager.toggleDeviceSelection(context, dev.deviceId) },
                                            label = {
                                                Text(
                                                    text = "${dev.deviceName} (${if (dev.receiverOnline) "Online" else "Idle"})",
                                                    fontSize = 11.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        )
                                    }
                                    if (!state.isStreamingActive && state.selectedDevice != null) {
                                        IconButton(
                                            onClick = { UniversalAudioCaptureManager.unpairSelectedDevice(context) },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.LinkOff,
                                                contentDescription = "Unpair Device",
                                                tint = subtitleColor,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = if (state.selectedDevices.size > 1) {
                                        "Streaming to ${state.selectedDevices.size} devices (group session)"
                                    } else {
                                        "Tap devices to stream to multiple receivers at once"
                                    },
                                    fontSize = 11.sp,
                                    color = subtitleColor
                                )
                            } else {
                                Text(
                                    text = "No paired LoveBot yet. Power on ESP32-S3 to read the 6-character pairing code from its ST7789 screen or Serial Monitor.",
                                    fontSize = 11.sp,
                                    color = WarningAmber
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Packet Duration Selector (100 - 200 ms) + Audio Format Badge
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Packet:",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = subtitleColor
                        )
                        listOf(100, 150, 200).forEach { ms ->
                            FilterChip(
                                selected = state.packetDurationMs == ms,
                                enabled = !state.isStreamingActive,
                                onClick = { UniversalAudioCaptureManager.updatePacketDurationMs(context, ms) },
                                label = { Text("${ms}ms", fontSize = 11.sp) }
                            )
                        }
                    }

                    Text(
                        text = "Format: ${state.sampleRateHz / 1000} kHz · 16-bit Signed Mono PCM · 768 kbps (Binary WSS)",
                        fontSize = 11.sp,
                        color = subtitleColor
                    )
                } else {
                    // Optional Local Wi-Fi Direct IP Input
                    OutlinedTextField(
                        value = state.espHost,
                        onValueChange = { UniversalAudioCaptureManager.updateEspHost(context, it) },
                        enabled = !state.isStreamingActive,
                        label = { Text("Receiver IP(s) — ESP32 / Mobile 2, comma-separate for multiple") },
                        placeholder = { Text("192.168.4.1, 192.168.1.42:8889") },
                        leadingIcon = { Icon(Icons.Filled.Router, contentDescription = null, tint = primaryPurple) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("PCM Rate:", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = subtitleColor)
                        listOf(24000 to "24 kHz", 44100 to "44.1 kHz", 48000 to "48 kHz").forEach { (rate, label) ->
                            FilterChip(
                                selected = state.sampleRateHz == rate,
                                enabled = !state.isStreamingActive,
                                onClick = { UniversalAudioCaptureManager.updateSampleRate(context, rate) },
                                label = { Text(label, fontSize = 11.sp) }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Status grid
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = innerCardBg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatusRow(
                            title = if (isRelayMode) "Cloudflare Relay WSS" else "Wi-Fi Connection",
                            value = when {
                                isRelayMode && state.relayConnected -> "Connected (TLS/WSS)"
                                else -> state.wifiStatus.label
                            },
                            valueColor = when {
                                isRelayMode && state.relayConnected -> StreamGreen
                                state.wifiStatus == WifiConnectionStatus.CONNECTED -> StreamGreen
                                state.wifiStatus == WifiConnectionStatus.CONNECTING || state.wifiStatus == WifiConnectionStatus.RECONNECTING -> WarningAmber
                                state.wifiStatus == WifiConnectionStatus.ERROR -> ErrorRed
                                else -> subtitleColor
                            },
                            textColor = textColor
                        )
                        if (isRelayMode) {
                            StatusRow(
                                title = "LoveBot Receiver",
                                value = when {
                                    state.receiverConnected -> "Connected & Ready"
                                    state.selectedDevice?.receiverOnline == true -> "Online (Waiting for stream)"
                                    state.selectedDevice != null -> "Standby / Polling"
                                    else -> "Not Paired"
                                },
                                valueColor = if (state.receiverConnected || state.selectedDevice?.receiverOnline == true) {
                                    StreamGreen
                                } else {
                                    subtitleColor
                                },
                                textColor = textColor
                            )
                        }
                        StatusRow(
                            title = "Audio Capture Permission",
                            value = when {
                                !state.isPlaybackCaptureSupportedOs -> "Requires Android 10+"
                                !state.recordAudioGranted -> "RECORD_AUDIO Required"
                                state.projectionConsentGranted -> "Granted & Active"
                                else -> "Ready (Consent Prompt on Start)"
                            },
                            valueColor = when {
                                !state.isPlaybackCaptureSupportedOs -> ErrorRed
                                !state.recordAudioGranted -> WarningAmber
                                state.projectionConsentGranted -> StreamGreen
                                else -> primaryPurple
                            },
                            textColor = textColor
                        )
                        if (isRelayMode && (state.isStreamingActive || state.sessionElapsedSec > 0)) {
                            StatusRow(
                                title = "Free-Plan Session Timer",
                                value = "${formatSeconds(state.sessionElapsedSec)} / ${formatSeconds(state.maxDurationSec.toLong())}",
                                valueColor = textColor,
                                textColor = textColor
                            )
                        }
                        if (state.reconnectAttempt > 0 && state.streamingStatus == StreamingStatus.RECONNECTING) {
                            StatusRow(
                                title = "Reconnection",
                                value = "Attempt #${state.reconnectAttempt}",
                                valueColor = WarningAmber,
                                textColor = textColor
                            )
                        }

                        if (state.isStreamingActive) {
                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text("Captured Audio Level", fontSize = 11.sp, color = subtitleColor)
                                    Text(
                                        "${(state.audioLevelNorm * 100).toInt()}%",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = StreamGreen
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                LinearProgressIndicator(
                                    progress = { state.audioLevelNorm },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp)),
                                    color = if (state.unsupportedWarning != null) WarningAmber else StreamGreen
                                )
                            }
                        }

                        Text(
                            text = state.statusMessage,
                            fontSize = 11.sp,
                            color = subtitleColor,
                            lineHeight = 15.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Start Streaming / Stop Streaming controls
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = { onStartStreamingClick() },
                        enabled = canStartStream,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = StreamGreen)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Start Streaming",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Button(
                        onClick = { UniversalAudioCaptureManager.stopStreaming(context) },
                        enabled = state.isStreamingActive,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ErrorRed,
                            disabledContainerColor = ErrorRed.copy(alpha = 0.28f)
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Stop,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Stop Streaming",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ------------------------------------------------------------------
        // SECTION 3: LOVEBOT AUDIO OUTPUT
        // ------------------------------------------------------------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.Speaker,
                        contentDescription = null,
                        tint = primaryPurple,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "LoveBot Audio Output",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "ESP32-S3 N16R8 · MAX98357A I2S Amplifier · 8Ω 1W Speaker",
                    fontSize = 11.sp,
                    color = subtitleColor
                )

                Spacer(modifier = Modifier.height(12.dp))

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = innerCardBg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatusRow(
                            title = "Receiving Audio",
                            value = if (state.loveBotReceiving) "Yes (Receiving PCM)" else "No",
                            valueColor = if (state.loveBotReceiving) StreamGreen else subtitleColor,
                            textColor = textColor
                        )
                        StatusRow(
                            title = "Speaker Playback",
                            value = if (state.loveBotPlaying) "Playing ▶" else if (state.loveBotReceiving) "Buffering..." else "Stopped",
                            valueColor = if (state.loveBotPlaying) StreamGreen else subtitleColor,
                            textColor = textColor
                        )
                        StatusRow(
                            title = "ESP32 PSRAM Buffer",
                            value = "${state.bufferFillPct}%",
                            valueColor = textColor,
                            textColor = textColor
                        )
                        StatusRow(
                            title = "Packets (Sent / Drop / Underrun)",
                            value = "${state.packetsSent} / ${state.packetsDropped} / ${state.espUnderruns}",
                            valueColor = textColor,
                            textColor = textColor
                        )
                    }
                }

                if (!state.errorMessage.isNullOrBlank() && state.errorMessage != "null") {
                    Spacer(modifier = Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = ErrorRed.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, ErrorRed.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ErrorOutline,
                                contentDescription = null,
                                tint = ErrorRed,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = state.errorMessage ?: "",
                                fontSize = 11.sp,
                                color = ErrorRed,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedButton(
                    onClick = { showFirmwareDialog = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp),
                    shape = RoundedCornerShape(21.dp),
                    border = BorderStroke(1.dp, primaryPurple)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Memory,
                        contentDescription = null,
                        tint = primaryPurple,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "View ESP32-S3 Cloudflare Receiver Firmware",
                        color = primaryPurple,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp
                    )
                }
            }
        }
        } else {
        // Receiver Transport Mode Switcher: Same Wi-Fi LAN (default) vs Cloudflare Internet Relay
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AudioTransportMode.entries.forEach { mode ->
                FilterChip(
                    selected = receiverTransportMode == mode,
                    enabled = !anyReceiverListening,
                    onClick = { receiverTransportMode = mode },
                    label = {
                        Text(
                            text = mode.label,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        AudioOutputRouteCard(
            outputState = audioOutputState,
            cardBg = cardBg,
            innerCardBg = innerCardBg,
            borderColor = borderColor,
            textColor = textColor,
            subtitleColor = subtitleColor,
            primaryPurple = primaryPurple,
            onSelectRoute = { route -> AudioOutputRouter.setOutputRoute(context, route) },
            onSelectBluetoothDevice = { dev -> AudioOutputRouter.selectBluetoothDevice(context, dev) },
            onRefresh = { AudioOutputRouter.refreshDevices(context) },
            onOpenBluetoothSettings = {
                try {
                    context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(context, "Unable to open Bluetooth settings.", Toast.LENGTH_SHORT).show()
                }
            }
        )

        Spacer(modifier = Modifier.height(12.dp))

        if (receiverTransportMode == AudioTransportMode.CLOUDFLARE_RELAY) {
        // ------------------------------------------------------------------
        // MOBILE 2 RECEIVER TEST MODE · CARD 1: PAIRING CODE
        // ------------------------------------------------------------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(CloudflareOrange.copy(alpha = 0.16f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PhoneAndroid,
                            contentDescription = null,
                            tint = CloudflareOrange,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Phone Receiver Pairing",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = textColor
                        )
                        Text(
                            text = "Emulates ESP32-S3 LoveBot speaker on Mobile 2",
                            fontSize = 11.sp,
                            color = subtitleColor
                        )
                    }
                    StatusPill(
                        label = if (receiverState.isPaired) "Paired" else "Unpaired",
                        color = if (receiverState.isPaired) StreamGreen else WarningAmber
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = innerCardBg,
                    border = BorderStroke(1.dp, CloudflareOrange.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "6-CHARACTER PAIRING CODE",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = CloudflareOrange,
                            letterSpacing = 0.9.sp
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = receiverState.pairingCode,
                                fontSize = 30.sp,
                                fontWeight = FontWeight.ExtraBold,
                                fontFamily = FontFamily.Monospace,
                                letterSpacing = 6.sp,
                                color = textColor
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            IconButton(
                                onClick = {
                                    if (receiverState.pairingCode != "------") {
                                        @Suppress("DEPRECATION")
                                        clipboardManager.setText(AnnotatedString(receiverState.pairingCode))
                                        Toast.makeText(context, "Copied pairing code!", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                enabled = receiverState.pairingCode != "------"
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.ContentCopy,
                                    contentDescription = "Copy Pairing Code",
                                    tint = primaryPurple,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Device ID: ${receiverState.deviceId.ifBlank { "Initializing..." }}",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = subtitleColor
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        OutlinedButton(
                            onClick = {
                                CloudflarePhoneReceiverManager.refreshPairingCode(context, forceNew = true)
                            },
                            enabled = !receiverState.isBusy && !receiverState.isListening,
                            shape = RoundedCornerShape(20.dp),
                            border = BorderStroke(1.dp, CloudflareOrange)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = null,
                                tint = CloudflareOrange,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (receiverState.isBusy) "Requesting..." else "Refresh Code",
                                color = CloudflareOrange,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = primaryPurple.copy(alpha = 0.10f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "How to test across 2 phones:\n" +
                            "1. Keep Mobile 2 on Wi-Fi (or another internet connection) and tap Start Listening below.\n" +
                            "2. Put Mobile 1 on Mobile Data / different Wi-Fi, open Spotify Connect → enter the 6-char code → Pair.\n" +
                            "3. Play Spotify/Brave/YouTube on Mobile 1 and tap Start Streaming to hear live audio on Mobile 2.",
                        fontSize = 11.sp,
                        color = subtitleColor,
                        lineHeight = 16.sp,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ------------------------------------------------------------------
        // MOBILE 2 RECEIVER TEST MODE · CARD 2: PLAYBACK & TELEMETRY
        // ------------------------------------------------------------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.Speaker,
                        contentDescription = null,
                        tint = primaryPurple,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Speaker Playback & Telemetry",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor,
                        modifier = Modifier.weight(1f)
                    )
                    StatusPill(
                        label = receiverState.status.label,
                        color = when (receiverState.status) {
                            ReceiverStatus.PLAYING -> StreamGreen
                            ReceiverStatus.REGISTERING,
                            ReceiverStatus.WAITING_FOR_STREAM,
                            ReceiverStatus.CONNECTING_WSS,
                            ReceiverStatus.CONNECTED_BUFFERING -> WarningAmber
                            ReceiverStatus.ERROR -> ErrorRed
                            ReceiverStatus.IDLE, ReceiverStatus.STOPPED -> subtitleColor
                        }
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = innerCardBg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatusRow(
                            title = "Cloudflare WSS",
                            value = if (receiverState.wsConnected) "Connected (TLS/WSS)" else "Standby",
                            valueColor = if (receiverState.wsConnected) StreamGreen else subtitleColor,
                            textColor = textColor
                        )
                        StatusRow(
                            title = "Speaker Playback",
                            value = when {
                                receiverState.playingAudio -> "Playing ▶"
                                receiverState.receivingAudio -> "Buffering..."
                                else -> "Standby"
                            },
                            valueColor = when {
                                receiverState.playingAudio -> StreamGreen
                                receiverState.receivingAudio -> WarningAmber
                                else -> subtitleColor
                            },
                            textColor = textColor
                        )
                        StatusRow(
                            title = "Audio Format",
                            value = "${receiverState.sampleRateHz / 1000} kHz · 16-bit Mono PCM",
                            valueColor = textColor,
                            textColor = textColor
                        )
                        StatusRow(
                            title = "Jitter Buffer Fill",
                            value = "${receiverState.bufferFillPct}%",
                            valueColor = textColor,
                            textColor = textColor
                        )
                        StatusRow(
                            title = "Packets (RX / Drop / Underrun)",
                            value = "${receiverState.packetsRx} / ${receiverState.packetsDropped} / ${receiverState.underruns}",
                            valueColor = textColor,
                            textColor = textColor
                        )
                        Text(
                            text = receiverState.statusMessage,
                            fontSize = 11.sp,
                            color = subtitleColor,
                            lineHeight = 15.sp
                        )
                    }
                }

                if (!receiverState.errorMessage.isNullOrBlank() && receiverState.errorMessage != "null") {
                    Spacer(modifier = Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = ErrorRed.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, ErrorRed.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ErrorOutline,
                                contentDescription = null,
                                tint = ErrorRed,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = receiverState.errorMessage ?: "",
                                fontSize = 11.sp,
                                color = ErrorRed,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = { PhoneReceiverService.start(context, AudioTransportMode.CLOUDFLARE_RELAY) },
                        enabled = !receiverState.isListening && !receiverState.isBusy,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = StreamGreen)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Start Listening",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Button(
                        onClick = { PhoneReceiverService.stop(context) },
                        enabled = receiverState.isListening,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ErrorRed,
                            disabledContainerColor = ErrorRed.copy(alpha = 0.28f)
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Stop,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Stop Listening",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
        } else {
        // ------------------------------------------------------------------
        // MOBILE 2 LOCAL WI-FI DIRECT · CARD 1: ENDPOINT & INSTRUCTIONS
        // ------------------------------------------------------------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(primaryPurple.copy(alpha = 0.16f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Wifi,
                            contentDescription = null,
                            tint = primaryPurple,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Local Wi-Fi Receiver Endpoint",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = textColor
                        )
                        Text(
                            text = "HTTP :${localRxState.httpPort} + UDP :${localRxState.udpPort} (No Internet Needed)",
                            fontSize = 11.sp,
                            color = subtitleColor
                        )
                    }
                    StatusPill(
                        label = if (localRxState.isListening) "Listening" else "Standby",
                        color = if (localRxState.isListening) StreamGreen else subtitleColor
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = innerCardBg,
                    border = BorderStroke(1.dp, primaryPurple.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "ENTER THIS IN MOBILE 1 → LOCAL WI-FI DIRECT",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = primaryPurple,
                            letterSpacing = 0.8.sp
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = localRxState.primaryEndpoint.ifBlank { "No Wi-Fi / Hotspot IP" },
                                fontSize = 20.sp,
                                fontWeight = FontWeight.ExtraBold,
                                fontFamily = FontFamily.Monospace,
                                color = textColor
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            IconButton(
                                onClick = {
                                    if (localRxState.primaryEndpoint.isNotBlank()) {
                                        @Suppress("DEPRECATION")
                                        clipboardManager.setText(AnnotatedString(localRxState.primaryEndpoint))
                                        Toast.makeText(context, "Copied endpoint ${localRxState.primaryEndpoint}", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                enabled = localRxState.primaryEndpoint.isNotBlank()
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.ContentCopy,
                                    contentDescription = "Copy Local Endpoint",
                                    tint = primaryPurple,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        if (localRxState.localIpAddresses.size > 1) {
                            Text(
                                text = "Other IPs: ${localRxState.localIpAddresses.drop(1).joinToString { "$it:${localRxState.httpPort}" }}",
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = subtitleColor
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        OutlinedButton(
                            onClick = { LocalWifiPhoneReceiverManager.refreshLocalIp() },
                            shape = RoundedCornerShape(20.dp),
                            border = BorderStroke(1.dp, primaryPurple)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = null,
                                tint = primaryPurple,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Refresh Local IP",
                                color = primaryPurple,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = primaryPurple.copy(alpha = 0.10f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "How to test Same Wi-Fi (LAN) with 2 phones:\n" +
                            "1. Put both phones on the same Wi-Fi router (or turn on Mobile Hotspot on Mobile 2 and connect Mobile 1 to it).\n" +
                            "2. Tap Start Listening below on Mobile 2.\n" +
                            "3. On Mobile 1 (Transmitter), choose Same Wi-Fi (LAN), enter ${localRxState.primaryEndpoint.ifBlank { "<Mobile2-IP>:8889" }}, play music, and tap Start Streaming.",
                        fontSize = 11.sp,
                        color = subtitleColor,
                        lineHeight = 16.sp,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ------------------------------------------------------------------
        // MOBILE 2 LOCAL WI-FI DIRECT · CARD 2: PLAYBACK & TELEMETRY
        // ------------------------------------------------------------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.Speaker,
                        contentDescription = null,
                        tint = primaryPurple,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Speaker Playback & Telemetry",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor,
                        modifier = Modifier.weight(1f)
                    )
                    StatusPill(
                        label = localRxState.status.label,
                        color = when (localRxState.status) {
                            ReceiverStatus.PLAYING -> StreamGreen
                            ReceiverStatus.REGISTERING,
                            ReceiverStatus.WAITING_FOR_STREAM,
                            ReceiverStatus.CONNECTING_WSS,
                            ReceiverStatus.CONNECTED_BUFFERING -> WarningAmber
                            ReceiverStatus.ERROR -> ErrorRed
                            ReceiverStatus.IDLE, ReceiverStatus.STOPPED -> subtitleColor
                        }
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = innerCardBg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatusRow(
                            title = "Local HTTP + UDP",
                            value = if (localRxState.isListening) {
                                "Listening (:${localRxState.httpPort} / UDP :${localRxState.udpPort})"
                            } else {
                                "Stopped"
                            },
                            valueColor = if (localRxState.isListening) StreamGreen else subtitleColor,
                            textColor = textColor
                        )
                        StatusRow(
                            title = "Speaker Playback",
                            value = when {
                                localRxState.playingAudio -> "Playing ▶"
                                localRxState.receivingAudio -> "Buffering..."
                                else -> "Standby"
                            },
                            valueColor = when {
                                localRxState.playingAudio -> StreamGreen
                                localRxState.receivingAudio -> WarningAmber
                                else -> subtitleColor
                            },
                            textColor = textColor
                        )
                        StatusRow(
                            title = "Input Signal",
                            value = when {
                                !localRxState.receivingAudio -> "—"
                                localRxState.inputSilent -> "Silent — source blocked"
                                localRxState.packetsRx > 0L -> "Audio detected"
                                else -> "—"
                            },
                            valueColor = when {
                                localRxState.receivingAudio && localRxState.inputSilent -> ErrorRed
                                localRxState.packetsRx > 0L && !localRxState.inputSilent -> StreamGreen
                                else -> subtitleColor
                            },
                            textColor = textColor
                        )
                        StatusRow(
                            title = "Audio Format",
                            value = "${localRxState.sampleRateHz / 1000} kHz · 16-bit Mono PCM",
                            valueColor = textColor,
                            textColor = textColor
                        )
                        StatusRow(
                            title = "Jitter Buffer Fill",
                            value = "${localRxState.bufferFillPct}%",
                            valueColor = textColor,
                            textColor = textColor
                        )
                        StatusRow(
                            title = "Packets (RX / Silent / Drop / Underrun)",
                            value = "${localRxState.packetsRx} / ${localRxState.packetsSilent} / ${localRxState.packetsDropped} / ${localRxState.underruns}",
                            valueColor = textColor,
                            textColor = textColor
                        )
                        Text(
                            text = localRxState.statusMessage,
                            fontSize = 11.sp,
                            color = subtitleColor,
                            lineHeight = 15.sp
                        )
                    }
                }

                if (!localRxState.errorMessage.isNullOrBlank() && localRxState.errorMessage != "null") {
                    Spacer(modifier = Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = ErrorRed.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, ErrorRed.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ErrorOutline,
                                contentDescription = null,
                                tint = ErrorRed,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = localRxState.errorMessage ?: "",
                                fontSize = 11.sp,
                                color = ErrorRed,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = { PhoneReceiverService.start(context, AudioTransportMode.LOCAL_WIFI_UDP) },
                        enabled = !localRxState.isListening,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = StreamGreen)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Start Listening",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Button(
                        onClick = { PhoneReceiverService.stop(context) },
                        enabled = localRxState.isListening,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ErrorRed,
                            disabledContainerColor = ErrorRed.copy(alpha = 0.28f)
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Stop,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Stop Listening",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
        }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }

    if (showFirmwareDialog) {
        val activeSketch = if (firmwareTabCloudflare) {
            Esp32AudioReceiverFirmware.CLOUDFLARE_RELAY_INO
        } else {
            Esp32AudioReceiverFirmware.ARDUINO_INO
        }
        val activeFilename = if (firmwareTabCloudflare) {
            "LoveBot_Cloudflare_Audio_Receiver.ino"
        } else {
            "LoveBot_WiFi_Audio_Receiver.ino"
        }

        AlertDialog(
            onDismissRequest = { showFirmwareDialog = false },
            title = {
                Text(
                    text = activeFilename,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = firmwareTabCloudflare,
                            onClick = { firmwareTabCloudflare = true },
                            label = { Text("Cloudflare WSS", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = !firmwareTabCloudflare,
                            onClick = { firmwareTabCloudflare = false },
                            label = { Text("Local Wi-Fi UDP", fontSize = 11.sp) }
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "ESP32-S3 N16R8 · MAX98357A (BCLK=15, LRC=16, DOUT=7) · ST7789 (CS=10, DC=4, RST=5, MOSI=11, SCLK=12, BL=6)",
                        fontSize = 11.sp,
                        color = subtitleColor
                    )
                    Spacer(Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp)
                            .background(Color(0xFF130F1D), RoundedCornerShape(10.dp))
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp)
                    ) {
                        Text(
                            text = activeSketch,
                            color = Color(0xFFD6CCEC),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        @Suppress("DEPRECATION")
                        clipboardManager.setText(AnnotatedString(activeSketch))
                        Toast.makeText(context, "Copied $activeFilename!", Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text("Copy Sketch")
                }
            },
            dismissButton = {
                TextButton(onClick = { showFirmwareDialog = false }) {
                    Text("Close")
                }
            }
        )
    }
}

private fun formatSeconds(sec: Long): String {
    val safe = sec.coerceAtLeast(0L)
    val mins = safe / 60L
    val rem = safe % 60L
    return "%d:%02d".format(mins, rem)
}

@Composable
private fun StatusPill(label: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.16f),
        shape = RoundedCornerShape(8.dp)
    ) {
        Text(
            text = label,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun StatusRow(
    title: String,
    value: String,
    valueColor: Color,
    textColor: Color
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title,
            fontSize = 12.sp,
            color = textColor.copy(alpha = 0.78f)
        )
        Text(
            text = value,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun AudioOutputRouteCard(
    outputState: AudioOutputState,
    cardBg: Color,
    innerCardBg: Color,
    borderColor: Color,
    textColor: Color,
    subtitleColor: Color,
    primaryPurple: Color,
    onSelectRoute: (AudioOutputRoute) -> Unit,
    onSelectBluetoothDevice: (AudioOutputDevice) -> Unit,
    onRefresh: () -> Unit,
    onOpenBluetoothSettings: () -> Unit
) {
    val activeColor = if (outputState.isUsingBluetooth) StreamGreen else primaryPurple
    val headerIcon = when {
        outputState.isUsingBluetooth -> Icons.Filled.Headphones
        outputState.selectedRoute == AudioOutputRoute.BLUETOOTH -> Icons.Filled.Bluetooth
        else -> Icons.Filled.Speaker
    }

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
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(activeColor.copy(alpha = 0.16f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = headerIcon,
                        contentDescription = null,
                        tint = activeColor,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Audio Output (Bluetooth / Speaker)",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                    Text(
                        text = outputState.activeLabel,
                        fontSize = 11.sp,
                        color = subtitleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                StatusPill(
                    label = if (outputState.isUsingBluetooth) "Bluetooth" else "Speaker",
                    color = activeColor
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AudioOutputRoute.entries.forEach { route ->
                    FilterChip(
                        selected = outputState.selectedRoute == route,
                        onClick = { onSelectRoute(route) },
                        label = {
                            Text(
                                text = route.label,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = when (route) {
                                    AudioOutputRoute.AUTO -> Icons.Filled.AutoAwesome
                                    AudioOutputRoute.BLUETOOTH -> Icons.Filled.Bluetooth
                                    AudioOutputRoute.PHONE_SPEAKER -> Icons.Filled.Speaker
                                },
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            if (outputState.bluetoothDevices.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = innerCardBg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "CONNECTED BLUETOOTH DEVICES",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = primaryPurple,
                            letterSpacing = 0.8.sp
                        )
                        outputState.bluetoothDevices.forEach { device ->
                            val isSelected = outputState.activeDevice?.stableKey == device.stableKey
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) StreamGreen.copy(alpha = 0.14f) else cardBg,
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) StreamGreen.copy(alpha = 0.6f) else borderColor
                                ),
                                onClick = { onSelectBluetoothDevice(device) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.BluetoothConnected,
                                        contentDescription = null,
                                        tint = if (isSelected) StreamGreen else primaryPurple,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = device.displayName,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = textColor,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = device.typeLabel,
                                            fontSize = 10.sp,
                                            color = subtitleColor
                                        )
                                    }
                                    if (isSelected) {
                                        Text(
                                            text = "Active",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = StreamGreen
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Pair earbuds, headphones, or a Bluetooth speaker to hear audio wirelessly.",
                        fontSize = 10.sp,
                        color = subtitleColor,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = onOpenBluetoothSettings,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text("BT Settings", fontSize = 11.sp, color = primaryPurple)
                    }
                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Refresh Bluetooth outputs",
                            tint = primaryPurple,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
    }
}
