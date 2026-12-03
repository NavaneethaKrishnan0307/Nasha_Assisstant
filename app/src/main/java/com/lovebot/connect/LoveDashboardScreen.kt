
package com.lovebot.connect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun LoveDashboardScreen(
    isDarkMode: Boolean = false,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current

    val backgroundColor = if (isDarkMode) Color(0xFF171221) else Color(0xFFF5F0FF)
    val cardBackgroundColor = if (isDarkMode) Color(0xFF261E33) else Color.White
    val titleColor = if (isDarkMode) Color(0xFFF5EEFF) else Color(0xFF5E35B1)
    val subtitleColor = if (isDarkMode) Color(0xFFD0C2EA) else Color(0xFF33303A)
    val detailColor = if (isDarkMode) Color(0xFFAFA3C4) else Color.Gray
    val purpleAccent = if (isDarkMode) Color(0xFFB39DDB) else Color(0xFF9575CD)
    val packageTextColor = if (isDarkMode) Color(0xFFDDD2EF) else Color.DarkGray
    val trackBgColor = if (isDarkMode) Color(0xFF382C4C) else Color(0xFFE9E0F8)

    var batteryLevel by remember { mutableStateOf<Int?>(null) }
    var appStorage by remember { mutableStateOf<String?>(null) }
    var isReadingStorage by remember { mutableStateOf(true) }

    val packageName = remember {
        context.packageName
    }

    // Read actual battery information from the phone
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?
            ) {
                if (intent == null) return

                val level = intent.getIntExtra(
                    BatteryManager.EXTRA_LEVEL, -1
                )
                val scale = intent.getIntExtra(
                    BatteryManager.EXTRA_SCALE, -1
                )

                batteryLevel = if (level >= 0 && scale > 0) {
                    (level * 100) / scale
                } else {
                    null
                }
            }
        }

        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)

        @Suppress("DEPRECATION")
        context.registerReceiver(receiver, filter)

        onDispose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
                // Receiver already unregistered
            }
        }
    }

    // Read storage belonging to this LoveBot installation
    LaunchedEffect(packageName) {
        isReadingStorage = true

        appStorage = withContext(Dispatchers.IO) {
            try {
                val internalBytes = calculateFolderSize(context.dataDir)

                val externalBytes = context
                    .getExternalFilesDir(null)
                    ?.let { calculateFolderSize(it) } ?: 0L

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
                color = titleColor
            )
        }

        Spacer(modifier = Modifier.height(28.dp))

        // Battery card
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
                Icon(
                    Icons.Filled.BatteryFull,
                    contentDescription = "Battery",
                    tint = purpleAccent,
                    modifier = Modifier.size(30.dp)
                )
            },
            progress = batteryLevel?.div(100f)
        )

        Spacer(modifier = Modifier.height(20.dp))

        // LoveBot application storage card
        DashboardInfoCard(
            title = "LoveBot Storage",
            value = when {
                isReadingStorage -> "Reading..."
                appStorage != null -> appStorage!!
                else -> "Unavailable"
            },
            detail = "Storage used by this installed LoveBot app",
            cardBg = cardBackgroundColor,
            titleColor = titleColor,
            valueColor = subtitleColor,
            detailColor = detailColor,
            progressColor = purpleAccent,
            trackColor = trackBgColor,
            icon = {
                Icon(
                    Icons.Filled.Storage,
                    contentDescription = "LoveBot Storage",
                    tint = purpleAccent,
                    modifier = Modifier.size(30.dp)
                )
            },
            progress = null
        )

        Spacer(modifier = Modifier.height(20.dp))

        // Actual package name
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(
                containerColor = cardBackgroundColor
            )
        ) {
            Column(
                modifier = Modifier.padding(18.dp)
            ) {
                Text(
                    text = "Application Package",
                    fontWeight = FontWeight.SemiBold,
                    color = titleColor,
                    fontSize = 16.sp
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = packageName,
                    color = packageTextColor,
                    fontSize = 14.sp
                )
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        Text(
            text = "Made with LoveBot 💜",
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            color = titleColor,
            fontSize = 13.sp
        )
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
        colors = CardDefaults.cardColors(
            containerColor = cardBg
        ),
        elevation = CardDefaults.cardElevation(
            defaultElevation = 3.dp
        )
    ) {
        Column(
            modifier = Modifier.padding(20.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                icon()

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 14.dp)
                ) {
                    Text(
                        text = title,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = titleColor
                    )

                    Text(
                        text = value,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold,
                        color = valueColor
                    )
                }
            }

            if (progress != null) {
                Spacer(modifier = Modifier.height(18.dp))

                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(9.dp),
                    color = progressColor,
                    trackColor = trackColor
                )
            }

            Spacer(modifier = Modifier.height(9.dp))

            Text(
                text = detail,
                fontSize = 12.sp,
                color = detailColor
            )
        }
    }
}

// Calculate the actual size of a folder and its contents
private fun calculateFolderSize(folder: File): Long {
    if (!folder.exists()) return 0L

    return folder.walkTopDown()
        .filter { it.isFile }
        .sumOf { it.length() }
}

// Format actual storage bytes
private fun formatStorage(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)

    return if (mb >= 1024) {
        String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
    } else {
        String.format(java.util.Locale.US, "%.2f MB", mb)
    }
}
