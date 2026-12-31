
package com.lovebot.connect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.lovebot.connect.assistant.voice.LoveBotAppTts
import com.lovebot.connect.assistant.voice.cleanBotSpeechText

import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*

import androidx.compose.material3.*
import androidx.compose.runtime.*

import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.core.view.WindowCompat
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.lovebot.connect.BluetoothSetupScreen
import com.lovebot.connect.ChatHistoryScreen
import com.lovebot.connect.CustomizationScreen
import com.lovebot.connect.ReminderAlarmScreen
import com.lovebot.connect.WiFiSetupScreen
import com.lovebot.connect.assistant.ui.VoiceAssistantScreen
import com.lovebot.connect.audio.UniversalAudioCaptureManager
import com.lovebot.connect.notifications.InAppNotificationCenter
import com.lovebot.connect.reminders.ReminderRepository
import com.lovebot.connect.studio.ui.AnimationStudioScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

import kotlin.math.min


// --------------------------------------------------
// 1. ROBOT EXPRESSIONS
// --------------------------------------------------

enum class RobotExpression {
    IDLE,
    LISTENING,
    THINKING,
    HAPPY,
    SPEAKING,
    SLEEPING
}

// --------------------------------------------------
// 2. MAIN ACTIVITY
// --------------------------------------------------

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // Auto-connect NashaRelayService whenever saved pairing credentials exist
        runCatching {
            val credPrefs = getSharedPreferences("nasha_v1_secure_creds", Context.MODE_PRIVATE)
            if (credPrefs.contains("enc_device_id") && credPrefs.contains("enc_app_token")) {
                com.lovebot.connect.service.NashaRelayService.start(applicationContext)
            }
        }

        setContent {
            LoveBotApp()
        }
    }
}

// --------------------------------------------------
// 3. LOVE BOT APP
// --------------------------------------------------

@Composable
fun LoveBotApp() {

    val context = LocalContext.current

    val preferences = remember {
        context.getSharedPreferences(
            "lovebot_preferences",
            android.content.Context.MODE_PRIVATE
        )
    }
    var showWiFiSetup by remember {
        mutableStateOf(false)
    }
    var showBluetoothSetup by remember {
        mutableStateOf(false)
    }
    var showReminderScreen by remember {
        mutableStateOf(false)
    }
    var showCustomization by remember {
        mutableStateOf(false)
    }
    var openControlManagerDirect by remember {
        mutableStateOf(false)
    }
    var showDashboard by remember {
        mutableStateOf(false)
    }
    var showChatHistory by remember {
        mutableStateOf(false)
    }
    var showAnimationStudio by remember {
        mutableStateOf(false)
    }
    var showVoiceAssistant by remember {
        mutableStateOf(false)
    }
    var showNotificationsSheet by remember {
        mutableStateOf(false)
    }

    LaunchedEffect(context) {
        InAppNotificationCenter.ensureLoaded(context)
    }
    val inAppNotifications by InAppNotificationCenter.items.collectAsStateWithLifecycle()
    val unreadNotifCount by InAppNotificationCenter.unreadCount.collectAsStateWithLifecycle()

    var isDarkMode by remember {
        mutableStateOf(
            preferences.getBoolean("dark_mode", false)
        )
    }

    var expression by remember {
        mutableStateOf(RobotExpression.IDLE)
    }

    val reminderRepo = remember(context) { ReminderRepository.getInstance(context) }
    val allReminders by reminderRepo.reminders.collectAsStateWithLifecycle()
    val activeRemindersCount = remember(allReminders) { allReminders.count { !it.completed } }

    // Clear any stale legacy photo counter so the Photos card never shows "(2)"
    LaunchedEffect(Unit) {
        preferences.edit().remove("sent_photos_count").apply()
    }

    val photoScope = rememberCoroutineScope()
    var isUploadingPhotos by remember { mutableStateOf(false) }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty() && !isUploadingPhotos) {
            isUploadingPhotos = true
            Toast.makeText(context, "Sending ${uris.size} photo(s) to ESP32 SD card...", Toast.LENGTH_SHORT).show()
            photoScope.launch {
                val liveIp = com.lovebot.connect.service.NashaRelayService.uiState.value.telemetry.ip
                    .takeIf { it.isNotBlank() && it != "0.0.0.0" }
                    ?: preferences.getString("esp_ip_address", "")?.trim().orEmpty()
                if (liveIp.isBlank() || liveIp == "0.0.0.0") {
                    isUploadingPhotos = false
                    Toast.makeText(context, "ESP32 IP not detected. Connect phone & LoveBot to the same Wi-Fi.", Toast.LENGTH_LONG).show()
                    return@launch
                }
                var uploaded = 0
                for ((idx, uri) in uris.withIndex()) {
                    val bmp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openInputStream(uri)?.use { stream ->
                                android.graphics.BitmapFactory.decodeStream(stream)
                            }
                        }.getOrNull()
                    } ?: continue
                    val rawName = runCatching {
                        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        }
                    }.getOrNull().orEmpty().ifBlank { "photo_${System.currentTimeMillis() % 100000}_$idx" }
                    val ok = com.lovebot.connect.service.LoveBotDashboardSync.uploadPhoto320x240(liveIp, rawName, bmp)
                    if (!bmp.isRecycled) bmp.recycle()
                    if (ok) uploaded++
                }
                isUploadingPhotos = false
                if (uploaded > 0) {
                    Toast.makeText(
                        context,
                        "$uploaded/${uris.size} photo(s) saved to ESP32 /sdcard/photos/",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        context,
                        "Photo upload failed ($liveIp). Check ESP32 Wi-Fi & microSD card.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    // Persisted so reopening the app (e.g. after the process was killed
    // during a streaming test) returns to Spotify instead of Home.
    var showSpotifyScreen by remember {
        mutableStateOf(preferences.getBoolean("nav_show_spotify", false))
    }
    LaunchedEffect(showSpotifyScreen) {
        preferences.edit().putBoolean("nav_show_spotify", showSpotifyScreen).apply()
    }
    val audioStreamingState by UniversalAudioCaptureManager.state.collectAsState()
    var isSpotifyPlaying by remember {
        mutableStateOf(preferences.getBoolean("spotify_is_playing", false))
    }

    // Optional lightweight Spotify metadata listener (universal AudioPlaybackCapture does not depend on this)
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val appPrefs = context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                when (intent?.action) {
                    "com.spotify.music.metadatachanged" -> {
                        val track = intent.getStringExtra("track") ?: ""
                        val artist = intent.getStringExtra("artist") ?: ""
                        if (track.isNotBlank()) {
                            appPrefs.edit()
                                .putString("spotify_current_track", track)
                                .putString("spotify_current_artist", artist)
                                .apply()
                        }
                    }
                    "com.spotify.music.playbackstatechanged" -> {
                        val playing = intent.getBooleanExtra("playing", false)
                        isSpotifyPlaying = playing
                        appPrefs.edit().putBoolean("spotify_is_playing", playing).apply()
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction("com.spotify.music.metadatachanged")
            addAction("com.spotify.music.playbackstatechanged")
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {}
        }
    }

    val lightPurple = Color(0xFFF5F0FF)
    val darkBackground = Color(0xFF171321)

    val lightScheme = lightColorScheme(
        primary = Color(0xFF9870D8),
        onPrimary = Color.White,
        secondary = Color(0xFFB99AEF),
        background = lightPurple,
        surface = Color.White,
        onBackground = Color(0xFF302342),
        onSurface = Color(0xFF302342)
    )

    val darkScheme = darkColorScheme(
        primary = Color(0xFFC5A7F5),
        onPrimary = Color(0xFF241934),
        secondary = Color(0xFFB99AEF),
        background = darkBackground,
        surface = Color(0xFF292337),
        onBackground = Color(0xFFF5EEFF),
        onSurface = Color(0xFFF5EEFF)
    )

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            preferences.edit()
                .putBoolean("dark_mode", isDarkMode)
                .apply()

            val window = (context as? android.app.Activity)?.window
            if (window != null) {
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !isDarkMode
                controller.isAppearanceLightNavigationBars = !isDarkMode
            }
        }
    }

    MaterialTheme(
        colorScheme = if (isDarkMode) darkScheme else lightScheme
    ) {
         if (showChatHistory) {
             ChatHistoryScreen(
                 isDarkMode = isDarkMode,
                 onBack = {
                     showChatHistory = false
                 }
             )
         }
        else if (showDashboard) {
            LoveDashboardScreen(
                isDarkMode = isDarkMode,
                onBackClick = { showDashboard = false }
            )
        }
        else if (showReminderScreen) {

            ReminderAlarmScreen(
                onBackClick = {
                    showReminderScreen = false
                },
                onNotificationClick = {
                    // Connect the Notifications screen later.
                }
            )

        }

        else if (showWiFiSetup) {

            WiFiSetupScreen(
                isAuthenticated = false,
                isDarkMode = isDarkMode,
                onBackClick = {
                    showWiFiSetup = false
                }
            )

        } else if (showBluetoothSetup) {

            BluetoothSetupScreen(
                isDarkMode = isDarkMode,
                onBackClick = {
                    showBluetoothSetup = false
                }
            )

        }
        else if (showCustomization) {
            CustomizationScreen(
                preferences = preferences,
                expression = expression,
                onExpressionChange = { expression = it },
                openControlManager = openControlManagerDirect,
                onBackClick = {
                    showCustomization = false
                    openControlManagerDirect = false
                }
            )
        }
        else if (showSpotifyScreen) {
            SpotifyScreen(
                isDarkMode = isDarkMode,
                onBackClick = {
                    showSpotifyScreen = false
                }
            )
        }
        else if (showAnimationStudio) {
            AnimationStudioScreen(
                isDarkMode = isDarkMode,
                onBackClick = {
                    showAnimationStudio = false
                }
            )
        }
        else if (showVoiceAssistant) {
            VoiceAssistantScreen(
                isDarkMode = isDarkMode,
                onBackClick = {
                    showVoiceAssistant = false
                }
            )
        }



        else {

            val background = MaterialTheme.colorScheme.background
            val textColor = MaterialTheme.colorScheme.onBackground
            val primary = MaterialTheme.colorScheme.primary

            val appTts = remember(context) { LoveBotAppTts.getInstance(context) }
            LaunchedEffect(appTts) {
                appTts.warmUpIfReady()
            }
            DisposableEffect(appTts) {
                onDispose {
                    appTts.stop()
                }
            }

            val botName = preferences.getString("bot_name", "LoveBot") ?: "LoveBot"
            val userNickname = preferences.getString("user_nickname", "Darling") ?: "Darling"
            val relationshipRole = preferences.getString("relationship_role", "Your little companion") ?: "Your little companion"
            val botGreeting = preferences.getString("bot_greeting", "Hello $userNickname! How are you today? I'm always here for you ")
                ?: "Hello $userNickname! "
            val connectedBtDevice = preferences.getString("connected_bluetooth_device", null)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(background)
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 18.dp)
            ) {

                // ------------------------------------------
                // HEADER
                // ------------------------------------------

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {

                    Column {
                        Text(
                            text = "$botName ",
                            fontSize = 27.sp,
                            fontWeight = FontWeight.Bold,
                            color = textColor
                        )

                        Text(
                            text = "For $userNickname · $relationshipRole",
                            fontSize = 13.sp,
                            color = primary
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = {
                                showNotificationsSheet = true
                                InAppNotificationCenter.markAllRead(context)
                            }
                        ) {
                            BadgedBox(
                                badge = {
                                    if (unreadNotifCount > 0) {
                                        Badge {
                                            Text(
                                                text = if (unreadNotifCount > 9) "9+" else "$unreadNotifCount",
                                                fontSize = 9.sp
                                            )
                                        }
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Notifications,
                                    contentDescription = "Notifications",
                                    tint = primary
                                )
                            }
                        }

                        IconButton(
                            onClick = {
                                isDarkMode = !isDarkMode
                            }
                        ) {
                            Icon(
                                imageVector = if (isDarkMode) {
                                    Icons.Filled.LightMode
                                } else {
                                    Icons.Filled.DarkMode
                                },
                                contentDescription = "Change theme",
                                tint = primary
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(15.dp))

                // ------------------------------------------
                // CONNECTION STATUS
                // ------------------------------------------

                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {

                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(RoundedCornerShape(50))
                            .background(if (connectedBtDevice != null) Color(0xFF4CAF50) else Color(0xFFFFB74D))
                    )

                    Spacer(modifier = Modifier.width(8.dp))

                    Text(
                        text = if (connectedBtDevice != null) "Connected: $connectedBtDevice" else "Not connected",
                        fontSize = 12.sp,
                        color = textColor.copy(alpha = 0.7f)
                    )
                }

                Spacer(modifier = Modifier.height(18.dp))

                // ------------------------------------------
                // ROBOT CARD
                // ------------------------------------------

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            expression = when (expression) {
                                RobotExpression.IDLE ->
                                    RobotExpression.LISTENING

                                RobotExpression.LISTENING ->
                                    RobotExpression.THINKING

                                RobotExpression.THINKING ->
                                    RobotExpression.HAPPY

                                RobotExpression.HAPPY ->
                                    RobotExpression.SPEAKING

                                RobotExpression.SPEAKING ->
                                    RobotExpression.SLEEPING

                                RobotExpression.SLEEPING ->
                                    RobotExpression.IDLE
                            }
                            appTts.speakWithCurrentSettings(
                                text = cleanBotSpeechText("Hello $userNickname! I'm $botName."),
                                customPreferences = preferences
                            )
                        },
                    shape = RoundedCornerShape(28.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isDarkMode) {
                            Color(0xFF352A48)
                        } else {
                            Color(0xFFE9DDFF)
                        }
                    )
                ) {

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {

                        LoveBot(
                            expression = expression,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(285.dp)
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = when (expression) {
                                RobotExpression.IDLE -> "Just chilling"
                                RobotExpression.LISTENING -> "Listening to you"
                                RobotExpression.THINKING -> "Let me think..."
                                RobotExpression.HAPPY -> "I'm happy!"
                                RobotExpression.SPEAKING -> "Talking to you"
                                RobotExpression.SLEEPING -> "Taking a little nap"
                            },
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor
                        )

                        Spacer(modifier = Modifier.height(5.dp))

                        Text(
                            text = "ESP32-S3 · $relationshipRole",
                            fontSize = 12.sp,
                            color = textColor.copy(alpha = 0.65f)
                        )

                        Spacer(modifier = Modifier.height(5.dp))

                        Text(
                            text = "Tap LoveBot to change expression & hear greeting",
                            fontSize = 11.sp,
                            color = primary
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // ------------------------------------------
                // LIVE SPEECH BUBBLE
                // ------------------------------------------
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            appTts.speakWithCurrentSettings(
                                text = cleanBotSpeechText(botGreeting),
                                customPreferences = preferences
                            )
                            Toast.makeText(context, "$botName: \"$botGreeting\"", Toast.LENGTH_SHORT).show()
                        },
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isDarkMode) Color(0xFF2E223E) else Color(0xFFF3EBFC)
                    ),
                    border = androidx.compose.foundation.BorderStroke(1.dp, primary.copy(alpha = 0.35f))
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .background(primary, androidx.compose.foundation.shape.CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.RecordVoiceOver,
                                contentDescription = "Voice",
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Spacer(Modifier.width(12.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "$botName calling $userNickname:",
                                fontSize = 11.sp,
                                color = primary,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "\"$botGreeting\"",
                                fontSize = 13.sp,
                                color = textColor,
                                fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                                lineHeight = 18.sp
                            )
                        }

                        Spacer(Modifier.width(8.dp))

                        Icon(
                            imageVector = Icons.Filled.VolumeUp,
                            contentDescription = "Tap to listen",
                            tint = primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // ------------------------------------------
                // VOICE ASSISTANT LAUNCH CARD
                // ------------------------------------------
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showVoiceAssistant = true },
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = primary
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(androidx.compose.foundation.shape.CircleShape)
                                .background(
                                    if (isDarkMode) Color(0xFF241934).copy(alpha = 0.22f)
                                    else Color.White.copy(alpha = 0.22f)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Mic,
                                contentDescription = "Voice Assistant",
                                tint = if (isDarkMode) Color(0xFF241934) else Color.White,
                                modifier = Modifier.size(24.dp)
                            )
                        }

                        Spacer(modifier = Modifier.width(14.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Talk to $botName",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (isDarkMode) Color(0xFF241934) else Color.White
                            )
                            Text(
                                text = "Voice & text AI assistant · speak or type",
                                fontSize = 12.sp,
                                color = (if (isDarkMode) Color(0xFF241934) else Color.White).copy(alpha = 0.85f)
                            )
                        }

                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = "Open Voice Assistant",
                            tint = if (isDarkMode) Color(0xFF241934) else Color.White,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(22.dp))

                // ------------------------------------------
                // FEATURE CARDS
                // ------------------------------------------

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {

                    FeatureCard(
                        title = "Wi-Fi Setup",
                        icon = {
                            Icon(
                                Icons.Filled.Wifi,
                                contentDescription = null
                            )
                        },
                        modifier = Modifier.weight(1f),
                        isDarkMode = isDarkMode
                    ) {
                        showWiFiSetup = true
                    }

                    FeatureCard(
                        title = "Spotify",
                        icon = {
                            Icon(
                                Icons.Filled.MusicNote,
                                contentDescription = "Spotify",
                                tint = if (audioStreamingState.isStreamingActive || isSpotifyPlaying) Color(0xFF1DB954) else (if (isDarkMode) Color(0xFFD4B9FF) else Color(0xFF9065CF))
                            )
                        },
                        modifier = Modifier.weight(1f),
                        isDarkMode = isDarkMode
                    ) {
                        showSpotifyScreen = true
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {

                    FeatureCard(
                        title = "Photos",
                        icon = {
                            Icon(
                                Icons.Filled.PhotoLibrary,
                                contentDescription = "Photos"
                            )
                        },
                        modifier = Modifier.weight(1f),
                        isDarkMode = isDarkMode
                    ) {
                        photoPicker.launch("image/*")
                    }

                    FeatureCard(
                        title = if (activeRemindersCount > 0) "Reminders ($activeRemindersCount)" else "Reminders",
                        icon = {
                            Icon(
                                imageVector = Icons.Filled.CalendarMonth,
                                contentDescription = "Reminders"
                            )
                        },
                        modifier = Modifier.weight(1f),
                        isDarkMode = isDarkMode
                    ) {
                        showReminderScreen = true
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Control Manager and Bluetooth
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    FeatureCard(
                        title = "Control Manager",
                        icon = {
                            Icon(
                                imageVector = Icons.Filled.Shield,
                                contentDescription = "Control Manager",
                                tint = if (isDarkMode) Color(0xFFD4B9FF)
                                else Color(0xFF9065CF),
                                modifier = Modifier.size(30.dp)
                            )
                        },
                        modifier = Modifier.weight(1f),
                        isDarkMode = isDarkMode
                    ) {
                        openControlManagerDirect = true
                        showCustomization = true
                    }

                    FeatureCard(
                        title = "Bluetooth",
                        icon = {
                            Icon(
                                imageVector = Icons.Filled.Bluetooth,
                                contentDescription = "Bluetooth",
                                tint = if (isDarkMode) Color(0xFFD4B9FF)
                                else Color(0xFF9065CF),
                                modifier = Modifier.size(30.dp)
                            )
                        },
                        modifier = Modifier.weight(1f),
                        isDarkMode = isDarkMode
                    ) {
                        showBluetoothSetup = true
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Customization and Chat History
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    FeatureCard(
                        title = "Customization",
                        icon = {
                            Icon(
                                imageVector = Icons.Filled.Settings,
                                contentDescription = "Customization",
                                modifier = Modifier.size(30.dp)
                            )
                        },
                        modifier = Modifier.weight(1f),
                        isDarkMode = isDarkMode
                    ) {
                        openControlManagerDirect = false
                        showCustomization = true
                    }

                    FeatureCard(
                        title = "Chat History",
                        icon = {
                            Icon(
                                imageVector = Icons.Default.ChatBubbleOutline,
                                contentDescription = "Chat History",
                                modifier = Modifier.size(30.dp)
                            )
                        },
                        modifier = Modifier.weight(1f),
                        isDarkMode = isDarkMode
                    ) {
                        showChatHistory = true
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Dashboard & Video Animation
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    FeatureCard(
                        title = "Dashboard",
                        icon = {
                            Icon(
                                imageVector = Icons.Filled.Dashboard,
                                contentDescription = "Dashboard",
                                modifier = Modifier.size(30.dp)
                            )
                        },
                        modifier = Modifier.weight(1f),
                        isDarkMode = isDarkMode
                    ) {
                        showDashboard = true
                    }

                    FeatureCard(
                        title = "Animation Studio",
                        icon = {
                            Icon(
                                imageVector = Icons.Filled.AutoAwesome,
                                contentDescription = "Animation Studio",
                                tint = if (isDarkMode) Color(0xFF4EFA9D) else Color(0xFF1B8A50),
                                modifier = Modifier.size(30.dp)
                            )
                        },
                        modifier = Modifier.weight(1f),
                        isDarkMode = isDarkMode
                    ) {
                        showAnimationStudio = true
                    }
                }

                if (showNotificationsSheet) {
                    AlertDialog(
                        onDismissRequest = { showNotificationsSheet = false },
                        title = { Text("Notifications", fontWeight = FontWeight.Bold) },
                        text = {
                            if (inAppNotifications.isEmpty()) {
                                Text("No notifications yet. Order alerts and updates appear here.")
                            } else {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 320.dp)
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    inAppNotifications.forEach { n ->
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Column(modifier = Modifier.padding(10.dp)) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween
                                                ) {
                                                    Text(n.title, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                                    Text(n.source, fontSize = 10.sp, color = primary)
                                                }
                                                if (n.message.isNotBlank()) {
                                                    Spacer(Modifier.height(2.dp))
                                                    Text(n.message, fontSize = 12.sp)
                                                }
                                                Spacer(Modifier.height(2.dp))
                                                Text(n.formattedTime(), fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        }
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { showNotificationsSheet = false }) {
                                Text("Close")
                            }
                        },
                        dismissButton = {
                            Row {
                                if (inAppNotifications.isNotEmpty()) {
                                    TextButton(onClick = { InAppNotificationCenter.clearAll(context) }) {
                                        Text("Clear")
                                    }
                                }
                                TextButton(onClick = {
                                    showNotificationsSheet = false
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                                    }
                                }) {
                                    Text("Settings")
                                }
                            }
                        }
                    )
                }

// Footer
                Spacer(modifier = Modifier.height(22.dp))

                Text(
                    text = "Made with ❤️ for LoveBot",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    fontSize = 12.sp,
                    color = primary
                )

                Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }


// --------------------------------------------------
// 4. FEATURE CARD COMPONENT
// --------------------------------------------------

    @Composable
    fun FeatureCard(
        title: String,
        icon: @Composable () -> Unit,
        modifier: Modifier = Modifier,
        isDarkMode: Boolean,
        onClick: () -> Unit
    ) {

        val iconColor = if (isDarkMode) {
            Color(0xFFD4B9FF)
        } else {
            Color(0xFF9065CF)
        }

        Card(
            modifier = modifier
                .height(112.dp)
                .clickable(onClick = onClick),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (isDarkMode) {
                    Color(0xFF292337)
                } else {
                    Color.White
                }
            ),
            elevation = CardDefaults.cardElevation(
                defaultElevation = 2.dp
            )
        ) {

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {

                CompositionLocalProvider(
                    LocalContentColor provides iconColor
                ) {
                    Box(
                        modifier = Modifier.size(35.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        icon()
                    }
                }

                Spacer(modifier = Modifier.height(9.dp))

                Text(
                    text = title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }

// --------------------------------------------------
// 5. FIXED LOVE BOT ROBOT
// --------------------------------------------------

    @Composable
    fun LoveBot(
        expression: RobotExpression,
        modifier: Modifier = Modifier
    ) {

        val transition = rememberInfiniteTransition(
            label = "robot"
        )

        // Gentle floating movement
        val floating by transition.animateFloat(
            initialValue = -2f,
            targetValue = 2f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = 1800,
                    easing = FastOutSlowInEasing
                ),
                repeatMode = RepeatMode.Reverse
            ),
            label = "floating"
        )

        // Speaking mouth animation
        val speakingMouth by transition.animateFloat(
            initialValue = 0.15f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(220),
                repeatMode = RepeatMode.Reverse
            ),
            label = "speaking"
        )

        // Idle blinking animation
        val blink by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.08f,
            animationSpec = infiniteRepeatable(
                animation = keyframes {
                    durationMillis = 3500
                    1f at 0
                    1f at 3000
                    0.08f at 3150
                    1f at 3300
                }
            ),
            label = "blink"
        )

        val eyeHeightTarget = when (expression) {
            RobotExpression.SLEEPING -> 0.05f
            RobotExpression.HAPPY -> 0.55f
            RobotExpression.LISTENING -> 1.2f
            else -> 1f
        }

        val eyeHeight by animateFloatAsState(
            targetValue = eyeHeightTarget,
            animationSpec = tween(350),
            label = "eyeHeight"
        )

        Canvas(modifier = modifier) {

            val unit = min(
                size.width / 300f,
                size.height / 360f
            )

            val left = (size.width - 300f * unit) / 2f
            val top = (size.height - 360f * unit) / 2f

            val lavender = Color(0xFFC5A7F5)
            val lightPurple = Color(0xFFE3D4FF)
            val pearlWhite = Color(0xFFFFFBFF)
            val darkFace = Color(0xFF171421)
            val blue = Color(0xFF51DFFF)

            translate(
                left = left,
                top = top + floating
            ) {
                scale(
                    scaleX = unit,
                    scaleY = unit,
                    pivot = Offset.Zero
                ) {

                    // --------------------------------
                    // ANTENNA
                    // --------------------------------

                    drawRoundRect(
                        brush = Brush.verticalGradient(
                            listOf(lightPurple, lavender)
                        ),
                        topLeft = Offset(146f, 9f),
                        size = Size(8f, 28f),
                        cornerRadius = CornerRadius(4f, 4f)
                    )

                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color.White,
                                lavender
                            ),
                            center = Offset(150f, 9f),
                            radius = 13f
                        ),
                        radius = 11f,
                        center = Offset(150f, 9f)
                    )

                    // --------------------------------
                    // HEAD SHADOW
                    // --------------------------------

                    drawRoundRect(
                        color = Color(0x332D1C48),
                        topLeft = Offset(42f, 43f),
                        size = Size(216f, 169f),
                        cornerRadius = CornerRadius(49f, 49f)
                    )

                    // --------------------------------
                    // HEAD
                    // --------------------------------

                    drawRoundRect(
                        brush = Brush.linearGradient(
                            colors = listOf(
                                pearlWhite,
                                lightPurple,
                                lavender
                            ),
                            start = Offset(45f, 40f),
                            end = Offset(255f, 210f)
                        ),
                        topLeft = Offset(40f, 38f),
                        size = Size(220f, 170f),
                        cornerRadius = CornerRadius(48f, 48f)
                    )

                    // Head highlight
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.35f),
                        topLeft = Offset(58f, 49f),
                        size = Size(184f, 8f),
                        cornerRadius = CornerRadius(4f, 4f)
                    )

                    // --------------------------------
                    // SIDE MODULES
                    // --------------------------------

                    drawRoundRect(
                        brush = Brush.verticalGradient(
                            listOf(pearlWhite, lavender)
                        ),
                        topLeft = Offset(24f, 105f),
                        size = Size(23f, 55f),
                        cornerRadius = CornerRadius(11f, 11f)
                    )

                    drawRoundRect(
                        brush = Brush.verticalGradient(
                            listOf(pearlWhite, lavender)
                        ),
                        topLeft = Offset(253f, 105f),
                        size = Size(23f, 55f),
                        cornerRadius = CornerRadius(11f, 11f)
                    )

                    drawCircle(
                        blue,
                        radius = 4f,
                        center = Offset(35f, 132f)
                    )

                    drawCircle(
                        blue,
                        radius = 4f,
                        center = Offset(265f, 132f)
                    )

                    // --------------------------------
                    // BLACK FACE SCREEN
                    // --------------------------------

                    drawRoundRect(
                        color = Color(0xFF0B0912),
                        topLeft = Offset(57f, 67f),
                        size = Size(186f, 122f),
                        cornerRadius = CornerRadius(34f, 34f)
                    )

                    drawRoundRect(
                        brush = Brush.linearGradient(
                            colors = listOf(
                                Color(0xFF292537),
                                darkFace,
                                Color(0xFF11101B)
                            ),
                            start = Offset(60f, 68f),
                            end = Offset(240f, 190f)
                        ),
                        topLeft = Offset(61f, 71f),
                        size = Size(178f, 114f),
                        cornerRadius = CornerRadius(30f, 30f)
                    )

                    // Glass reflection
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.07f),
                        topLeft = Offset(77f, 78f),
                        size = Size(146f, 3f),
                        cornerRadius = CornerRadius(2f, 2f)
                    )

                    // --------------------------------
                    // EYES
                    // --------------------------------

                    val eyeY = 116f
                    val leftEyeX = 98f
                    val rightEyeX = 177f

                    val eyeWidth = 26f

                    val actualEyeHeight = when (expression) {
                        RobotExpression.IDLE -> eyeHeight * blink
                        else -> eyeHeight
                    }

                    val eyeH = 30f * actualEyeHeight

                    val thinkingOffset =
                        if (expression == RobotExpression.THINKING) {
                            -7f
                        } else {
                            0f
                        }

                    if (expression == RobotExpression.SLEEPING) {

                        // Closed sleeping eyes
                        drawLine(
                            blue,
                            Offset(leftEyeX - 5f, eyeY),
                            Offset(leftEyeX + 23f, eyeY),
                            strokeWidth = 4f,
                            cap = StrokeCap.Round
                        )

                        drawLine(
                            blue,
                            Offset(rightEyeX - 5f, eyeY),
                            Offset(rightEyeX + 23f, eyeY),
                            strokeWidth = 4f,
                            cap = StrokeCap.Round
                        )

                    } else if (expression == RobotExpression.HAPPY) {

                        // Happy curved eyes
                        val leftEye = Path().apply {
                            moveTo(leftEyeX - 5f, eyeY)
                            quadraticTo(
                                leftEyeX + 9f,
                                eyeY - 18f,
                                leftEyeX + 23f,
                                eyeY
                            )
                        }

                        val rightEye = Path().apply {
                            moveTo(rightEyeX - 5f, eyeY)
                            quadraticTo(
                                rightEyeX + 9f,
                                eyeY - 18f,
                                rightEyeX + 23f,
                                eyeY
                            )
                        }

                        drawPath(
                            leftEye,
                            blue,
                            style = Stroke(
                                width = 5f,
                                cap = StrokeCap.Round
                            )
                        )

                        drawPath(
                            rightEye,
                            blue,
                            style = Stroke(
                                width = 5f,
                                cap = StrokeCap.Round
                            )
                        )

                    } else {

                        // Normal digital eyes
                        drawRoundRect(
                            color = blue,
                            topLeft = Offset(
                                leftEyeX,
                                eyeY - eyeH / 2f + thinkingOffset
                            ),
                            size = Size(eyeWidth, eyeH),
                            cornerRadius = CornerRadius(12f, 12f)
                        )

                        drawRoundRect(
                            color = blue,
                            topLeft = Offset(
                                rightEyeX,
                                eyeY - eyeH / 2f + thinkingOffset
                            ),
                            size = Size(eyeWidth, eyeH),
                            cornerRadius = CornerRadius(12f, 12f)
                        )

                        // Eye reflections
                        drawCircle(
                            Color.White.copy(alpha = 0.8f),
                            radius = 3f,
                            center = Offset(
                                leftEyeX + 7f,
                                eyeY - 5f + thinkingOffset
                            )
                        )

                        drawCircle(
                            Color.White.copy(alpha = 0.8f),
                            radius = 3f,
                            center = Offset(
                                rightEyeX + 7f,
                                eyeY - 5f + thinkingOffset
                            )
                        )
                    }

                    // --------------------------------
                    // MOUTH
                    // --------------------------------

                    val mouthY = 160f

                    when (expression) {

                        RobotExpression.HAPPY -> {

                            val smile = Path().apply {
                                moveTo(124f, mouthY - 3f)
                                quadraticTo(
                                    150f,
                                    mouthY + 22f,
                                    176f,
                                    mouthY - 3f
                                )
                            }

                            drawPath(
                                smile,
                                blue,
                                style = Stroke(
                                    width = 4f,
                                    cap = StrokeCap.Round
                                )
                            )
                        }

                        RobotExpression.SPEAKING -> {

                            drawRoundRect(
                                color = blue,
                                topLeft = Offset(
                                    126f,
                                    mouthY - 7f
                                ),
                                size = Size(
                                    48f,
                                    7f + speakingMouth * 19f
                                ),
                                cornerRadius = CornerRadius(12f, 12f)
                            )
                        }

                        RobotExpression.SLEEPING -> {

                            drawLine(
                                blue,
                                Offset(137f, mouthY),
                                Offset(163f, mouthY),
                                strokeWidth = 3f,
                                cap = StrokeCap.Round
                            )
                        }

                        else -> {

                            drawLine(
                                blue,
                                Offset(135f, mouthY),
                                Offset(165f, mouthY),
                                strokeWidth = 3f,
                                cap = StrokeCap.Round
                            )
                        }
                    }

                    // --------------------------------
                    // NECK
                    // --------------------------------

                    drawRoundRect(
                        brush = Brush.verticalGradient(
                            listOf(lavender, pearlWhite)
                        ),
                        topLeft = Offset(119f, 204f),
                        size = Size(62f, 23f),
                        cornerRadius = CornerRadius(10f, 10f)
                    )

                    // --------------------------------
                    // BODY SHADOW
                    // --------------------------------

                    drawRoundRect(
                        color = Color(0x332D1C48),
                        topLeft = Offset(67f, 231f),
                        size = Size(166f, 119f),
                        cornerRadius = CornerRadius(37f, 37f)
                    )

                    // --------------------------------
                    // BODY
                    // --------------------------------

                    drawRoundRect(
                        brush = Brush.linearGradient(
                            colors = listOf(
                                pearlWhite,
                                lightPurple,
                                lavender
                            ),
                            start = Offset(65f, 225f),
                            end = Offset(240f, 350f)
                        ),
                        topLeft = Offset(65f, 227f),
                        size = Size(170f, 120f),
                        cornerRadius = CornerRadius(37f, 37f)
                    )

                    // Chest panel
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.65f),
                        topLeft = Offset(100f, 250f),
                        size = Size(100f, 60f),
                        cornerRadius = CornerRadius(18f, 18f)
                    )

                    // Chest lights
                    drawCircle(
                        blue,
                        radius = 5f,
                        center = Offset(126f, 280f)
                    )

                    drawCircle(
                        lavender,
                        radius = 5f,
                        center = Offset(150f, 280f)
                    )

                    drawCircle(
                        blue,
                        radius = 5f,
                        center = Offset(174f, 280f)
                    )

                    // Bottom body detail
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.5f),
                        topLeft = Offset(120f, 326f),
                        size = Size(60f, 5f),
                        cornerRadius = CornerRadius(3f, 3f)
                    )
                }
            }
        }
    }

