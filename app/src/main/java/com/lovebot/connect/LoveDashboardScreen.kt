package com.lovebot.connect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lovebot.connect.assistant.memory.ChatPromptHistoryStore
import com.lovebot.connect.reminders.ReminderRepository
import com.lovebot.connect.service.NashaRelayService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@Composable
fun LoveDashboardScreen(
    isDarkMode: Boolean = false,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    val relayState by NashaRelayService.uiState.collectAsStateWithLifecycle()
    val bot = relayState.telemetry
    val reminders by remember(context) { ReminderRepository.getInstance(context) }.reminders.collectAsStateWithLifecycle()
    val chatEntries by remember(context) { ChatPromptHistoryStore.getInstance(context) }.prompts.collectAsStateWithLifecycle()

    val backgroundColor = if (isDarkMode) Color(0xFF171221) else Color(0xFFF5F0FF)
    val cardBackgroundColor = if (isDarkMode) Color(0xFF261E33) else Color.White
    val titleColor = if (isDarkMode) Color(0xFFF5EEFF) else Color(0xFF5E35B1)
    val subtitleColor = if (isDarkMode) Color(0xFFD0C2EA) else Color(0xFF33303A)
    val detailColor = if (isDarkMode) Color(0xFFAFA3C4) else Color.Gray
    val purpleAccent = if (isDarkMode) Color(0xFFB39DDB) else Color(0xFF9575CD)
    val trackBgColor = if (isDarkMode) Color(0xFF382C4C) else Color(0xFFE9E0F8)
    val greenOk = Color(0xFF10B981)

    var batteryLevel by remember { mutableStateOf<Int?>(null) }
    var appStorage by remember { mutableStateOf<String?>(null) }
    var isReadingStorage by remember { mutableStateOf(true) }
    var botVolume by remember { mutableFloatStateOf(bot.volume.toFloat()) }
    var isDraggingVolume by remember { mutableStateOf(false) }
    var lastVolumeSendMs by remember { mutableLongStateOf(0L) }
    var botBrightness by remember(bot.brightness) { mutableFloatStateOf(bot.brightness.toFloat()) }
    var confirmReboot by remember { mutableStateOf(false) }
    val savedEspIp = remember {
        context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
            .getString("esp_ip_address", "")
            .orEmpty()
    }
    val audioControlEnabled = relayState.peerOnline ||
        (bot.ip.isNotBlank() && bot.ip != "0.0.0.0") ||
        (savedEspIp.isNotBlank() && savedEspIp != "0.0.0.0")

    LaunchedEffect(bot.volume, isDraggingVolume) {
        if (!isDraggingVolume) {
            botVolume = bot.volume.toFloat()
        }
    }

    val packageName = remember { context.packageName }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent == null) return
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                batteryLevel = if (level >= 0 && scale > 0) (level * 100) / scale else null
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        @Suppress("DEPRECATION")
        context.registerReceiver(receiver, filter)
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    LaunchedEffect(Unit) {
        NashaRelayService.requestDeviceStatus()
    }

    LaunchedEffect(packageName) {
        isReadingStorage = true
        appStorage = withContext(Dispatchers.IO) {
            try {
                val internalBytes = calculateFolderSize(context.dataDir)
                val externalBytes = context.getExternalFilesDir(null)?.let { calculateFolderSize(it) } ?: 0L
                formatStorage(internalBytes + externalBytes)
            } catch (_: Exception) {
                null
            }
        }
        isReadingStorage = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        // Header
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            IconButton(onClick = onBackClick) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = Color(0xFFA78BFA),
                    modifier = Modifier.size(26.dp)
                )
            }
            Text(
                text = "LoveBot Dashboard",
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = titleColor,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = {
                    val sent = NashaRelayService.requestDeviceStatus()
                    Toast.makeText(
                        context,
                        if (sent) "Refreshing ESP32-S3 status…" else "Start Nasha v1 Relay to connect bot.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = purpleAccent)
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // ESP32-S3 LIVE BOT CARD
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBackgroundColor),
            border = BorderStroke(
                1.5.dp,
                if (relayState.peerOnline) greenOk else purpleAccent.copy(alpha = 0.35f)
            )
        ) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Icon(
                        imageVector = if (relayState.peerOnline) Icons.Default.CloudDone else Icons.Default.CloudOff,
                        contentDescription = null,
                        tint = if (relayState.peerOnline) greenOk else detailColor,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = bot.deviceName.ifBlank { "Nasha ESP32-S3" },
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = titleColor
                        )
                        Text(
                            text = if (relayState.peerOnline) {
                                "Online · ${bot.state.replaceFirstChar { it.uppercase() }}${if (bot.fwVersion.isNotBlank()) " · v${bot.fwVersion}" else ""}"
                            } else {
                                "Offline · Start Nasha v1 Relay to sync"
                            },
                            fontSize = 12.sp,
                            color = if (relayState.peerOnline) greenOk else detailColor
                        )
                    }
                    if (!relayState.running) {
                        TextButton(onClick = { NashaRelayService.start(context) }) {
                            Text("Connect", fontWeight = FontWeight.Bold, color = purpleAccent)
                        }
                    }
                }

                // Telemetry Grid
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MiniStatTile(
                        label = "Wi-Fi",
                        value = if (bot.wifiSsid.isNotBlank()) "${bot.rssiDbm} dBm" else "—",
                        sub = bot.wifiSsid.ifBlank { "Not reported" },
                        bg = trackBgColor.copy(alpha = 0.45f),
                        titleColor = titleColor,
                        detailColor = detailColor,
                        modifier = Modifier.weight(1f)
                    )
                    MiniStatTile(
                        label = "IP Address",
                        value = bot.ip.ifBlank { "—" },
                        sub = if (bot.timeSynced) "Clock synced" else "Clock unsynced",
                        bg = trackBgColor.copy(alpha = 0.45f),
                        titleColor = titleColor,
                        detailColor = detailColor,
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MiniStatTile(
                        label = "Free Heap / PSRAM",
                        value = if (bot.freeHeapBytes > 0) "${bot.freeHeapBytes / 1024} KB" else "—",
                        sub = if (bot.freePsramBytes > 0) "PSRAM ${bot.freePsramBytes / (1024 * 1024)} MB" else "PSRAM —",
                        bg = trackBgColor.copy(alpha = 0.45f),
                        titleColor = titleColor,
                        detailColor = detailColor,
                        modifier = Modifier.weight(1f)
                    )
                    MiniStatTile(
                        label = "Uptime & Audio",
                        value = if (bot.uptimeSec > 0) formatUptime(bot.uptimeSec) else "—",
                        sub = "RX ${bot.ttsPacketsRx} / Drop ${bot.ttsPacketsDropped}",
                        bg = trackBgColor.copy(alpha = 0.45f),
                        titleColor = titleColor,
                        detailColor = detailColor,
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MiniStatTile(
                        label = "Reminders",
                        value = "${reminders.count { !it.completed }} active",
                        sub = "Bot: ${bot.reminderCount}",
                        bg = trackBgColor.copy(alpha = 0.45f),
                        titleColor = titleColor,
                        detailColor = detailColor,
                        modifier = Modifier.weight(1f)
                    )
                    MiniStatTile(
                        label = "Chat History",
                        value = "${chatEntries.size} turns",
                        sub = "Bot: ${bot.chatCount}",
                        bg = trackBgColor.copy(alpha = 0.45f),
                        titleColor = titleColor,
                        detailColor = detailColor,
                        modifier = Modifier.weight(1f)
                    )
                }

                HorizontalDivider(color = trackBgColor)

                // Remote Controls
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Icon(
                        imageVector = if (bot.muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                        contentDescription = null,
                        tint = purpleAccent,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Bot Volume: ${kotlin.math.round(botVolume).toInt()}%", fontSize = 13.sp, color = subtitleColor, modifier = Modifier.weight(1f))
                    TextButton(
                        enabled = audioControlEnabled,
                        onClick = { NashaRelayService.sendDeviceCommand("set_mute", mapOf("muted" to !bot.muted)) }
                    ) {
                        Text(if (bot.muted) "Unmute" else "Mute", color = purpleAccent)
                    }
                }
                Slider(
                    value = botVolume,
                    onValueChange = { next ->
                        isDraggingVolume = true
                        botVolume = next
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastVolumeSendMs >= 120L) {
                            lastVolumeSendMs = now
                            NashaRelayService.sendDeviceCommand(
                                "set_volume",
                                mapOf("volume" to kotlin.math.round(next).toInt().coerceIn(0, 100))
                            )
                        }
                    },
                    onValueChangeFinished = {
                        isDraggingVolume = false
                        val pct = kotlin.math.round(botVolume).toInt().coerceIn(0, 100)
                        NashaRelayService.sendDeviceCommand("set_volume", mapOf("volume" to pct))
                    },
                    valueRange = 0f..100f,
                    enabled = audioControlEnabled
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Brightness6, contentDescription = null, tint = purpleAccent, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Display Brightness: ${botBrightness.toInt()}%", fontSize = 13.sp, color = subtitleColor)
                }
                Slider(
                    value = botBrightness,
                    onValueChange = { botBrightness = it },
                    onValueChangeFinished = {
                        NashaRelayService.sendDeviceCommand("set_brightness", mapOf("brightness" to botBrightness.toInt()))
                    },
                    valueRange = 10f..100f,
                    enabled = relayState.peerOnline
                )

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = relayState.peerOnline,
                        onClick = { NashaRelayService.sendDeviceCommand("test_chime") },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.NotificationsActive, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Chime", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        enabled = audioControlEnabled,
                        onClick = {
                            com.lovebot.connect.notifications.LoveBotNotificationManager.stopTone()
                            NashaRelayService.sendDeviceCommand("stop_audio")
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Stop", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        enabled = relayState.peerOnline,
                        onClick = { confirmReboot = true },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Reboot", fontSize = 12.sp)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        // Phone Section
        Text("Phone Health", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = titleColor)
        Spacer(modifier = Modifier.height(10.dp))

        DashboardInfoCard(
            title = "Phone Battery",
            value = batteryLevel?.let { "$it%" } ?: "Unavailable",
            detail = "Live battery level from your phone",
            cardBg = cardBackgroundColor,
            titleColor = titleColor,
            valueColor = subtitleColor,
            detailColor = detailColor,
            progressColor = purpleAccent,
            trackColor = trackBgColor,
            icon = {
                Icon(Icons.Filled.BatteryFull, contentDescription = "Battery", tint = purpleAccent, modifier = Modifier.size(28.dp))
            },
            progress = batteryLevel?.div(100f)
        )

        Spacer(modifier = Modifier.height(14.dp))

        DashboardInfoCard(
            title = "LoveBot Storage",
            value = when {
                isReadingStorage -> "Reading..."
                appStorage != null -> appStorage!!
                else -> "Unavailable"
            },
            detail = "Storage used by this installed LoveBot app ($packageName)",
            cardBg = cardBackgroundColor,
            titleColor = titleColor,
            valueColor = subtitleColor,
            detailColor = detailColor,
            progressColor = purpleAccent,
            trackColor = trackBgColor,
            icon = {
                Icon(Icons.Filled.Storage, contentDescription = "LoveBot Storage", tint = purpleAccent, modifier = Modifier.size(28.dp))
            },
            progress = null
        )

        Spacer(modifier = Modifier.height(18.dp))
        Text(
            text = "Made with LoveBot 💜",
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            color = titleColor,
            fontSize = 13.sp
        )
    }

    if (confirmReboot) {
        AlertDialog(
            onDismissRequest = { confirmReboot = false },
            title = { Text("Reboot ESP32-S3?") },
            text = { Text("The robot will restart and reconnect to Wi-Fi and Relay in a few seconds.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        NashaRelayService.sendDeviceCommand("reboot")
                        confirmReboot = false
                        Toast.makeText(context, "Reboot command sent", Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text("Reboot", color = Color(0xFFE57373), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReboot = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun MiniStatTile(
    label: String,
    value: String,
    sub: String,
    bg: Color,
    titleColor: Color,
    detailColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(modifier = modifier, shape = RoundedCornerShape(14.dp), color = bg) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(label, fontSize = 10.sp, color = detailColor, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(2.dp))
            Text(value, fontSize = 14.sp, color = titleColor, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(sub, fontSize = 10.sp, color = detailColor, maxLines = 1)
        }
    }
}

@Composable
private fun DashboardInfoCard(
    title: String,
    value: String,
    detail: String,
    cardBg: Color,
    titleColor: Color,
    valueColor: Color,
    detailColor: Color,
    progressColor: Color,
    trackColor: Color,
    icon: @Composable () -> Unit,
    progress: Float?
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                icon()
                Column(modifier = Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(text = title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = titleColor)
                    Text(text = value, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = valueColor)
                }
            }
            if (progress != null) {
                Spacer(modifier = Modifier.height(14.dp))
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(8.dp),
                    color = progressColor,
                    trackColor = trackColor
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(text = detail, fontSize = 12.sp, color = detailColor)
        }
    }
}

private fun formatUptime(sec: Long): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    return if (h > 0) "${h}h ${m}m" else "${m}m ${sec % 60}s"
}

private fun calculateFolderSize(folder: File): Long {
    if (!folder.exists()) return 0L
    return folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

private fun formatStorage(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024) {
        String.format(Locale.US, "%.2f GB", mb / 1024.0)
    } else {
        String.format(Locale.US, "%.2f MB", mb)
    }
}
