package com.lovebot.connect.studio.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.lovebot.connect.studio.engine.ArduinoCodeGenerator
import com.lovebot.connect.studio.engine.GifEncoder
import com.lovebot.connect.studio.engine.ProjectRepository
import com.lovebot.connect.studio.engine.TransferProtocol
import com.lovebot.connect.studio.model.AnimationProject
import kotlinx.coroutines.launch
import java.io.File

enum class CodeTab(val title: String, val badge: String) {
    OLED_SSD1306("Adafruit_SSD1306.ino", "OLED 1-bit"),
    OLED_U8G2("U8g2.ino", "OLED XBM"),
    INO_SKETCH("LoveBot_Animation.ino", "TFT Main"),
    FRAMES_HEADER("frames.h", "RGB565"),
    CONFIG_HEADER("configuration.h", "Pins & Res"),
    RECEIVER_INO("LoveBot_Receiver.ino", "Wi-Fi & BLE")
}

@Composable
fun ExportTransferView(
    project: AnimationProject,
    modifier: Modifier = Modifier,
    isDarkMode: Boolean = true
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current

    val primaryPurple = Color(0xFF6745A5)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)

    var selectedCodeTab by remember(project.config.tech) {
        mutableStateOf(
            if (project.config.tech == com.lovebot.connect.DisplayTech.OLED_MONO)
                CodeTab.OLED_SSD1306
            else
                CodeTab.INO_SKETCH
        )
    }
    var espIpAddress by remember { mutableStateOf("192.168.4.1") }

    // Wi-Fi Transfer state
    var isWifiTransferring by remember { mutableStateOf(false) }
    var wifiProgress by remember { mutableFloatStateOf(0f) }
    var wifiStatusText by remember { mutableStateOf("") }

    // Generated Arduino multi-file project for TFT
    val generated = remember(project.id, project.updatedAt, project.config.width, project.config.height, project.config.fps, project.frames.size) {
        ArduinoCodeGenerator.generateProject(project)
    }

    // Generated OLED Monochrome firmware code (Adafruit SSD1306 & U8g2)
    val oledFrames = remember(project.frames, project.config.width, project.config.height) {
        project.frames.map { f ->
            val total = project.config.width * project.config.height
            val px = f.pixels
            BooleanArray(total) { idx ->
                if (idx < px.size) {
                    val p = px[idx]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    (0.299f * r + 0.587f * g + 0.114f * b) >= 64f
                } else false
            }
        }
    }

    val oledAdafruitCode = remember(oledFrames, project.config.width, project.config.height, project.config.fps, project.name) {
        com.lovebot.connect.generateOledFirmwareCode(
            library = com.lovebot.connect.OledExportLibrary.ADAFRUIT_SSD1306,
            width = project.config.width,
            height = project.config.height,
            fps = project.config.fps,
            frames = oledFrames,
            animationName = project.name
        )
    }

    val oledU8g2Code = remember(oledFrames, project.config.width, project.config.height, project.config.fps, project.name) {
        com.lovebot.connect.generateOledFirmwareCode(
            library = com.lovebot.connect.OledExportLibrary.U8G2,
            width = project.config.width,
            height = project.config.height,
            fps = project.config.fps,
            frames = oledFrames,
            animationName = project.name
        )
    }

    val currentCodeText = when (selectedCodeTab) {
        CodeTab.OLED_SSD1306 -> oledAdafruitCode
        CodeTab.OLED_U8G2 -> oledU8g2Code
        CodeTab.INO_SKETCH -> generated.inoSource
        CodeTab.FRAMES_HEADER -> generated.framesHeader
        CodeTab.CONFIG_HEADER -> generated.configHeader
        CodeTab.RECEIVER_INO -> generated.receiverFirmware
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            // Header
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .background(primaryPurple.copy(alpha = 0.15f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text("⚡", fontSize = 16.sp)
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Export & Transfer Studio",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Text(
                        text = "Arduino IDE C++ Project (TFT_eSPI) · Wi-Fi & BLE Beam",
                        fontSize = 11.sp,
                        color = textColor.copy(alpha = 0.7f)
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // Wi-Fi & BLE Transfer Section
            Text(
                text = "1. Beam Animation to LoveBot (Wi-Fi / BLE)",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = primaryPurple
            )
            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                value = espIpAddress,
                onValueChange = { espIpAddress = it },
                label = { Text("LoveBot ESP32-S3 IP Address") },
                placeholder = { Text("192.168.4.1 (SoftAP default)") },
                leadingIcon = { Icon(Icons.Filled.Wifi, contentDescription = null, tint = primaryPurple) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(12.dp)
            )

            Spacer(Modifier.height(10.dp))

            if (isWifiTransferring) {
                LinearProgressIndicator(
                    progress = { wifiProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                    color = primaryPurple
                )
                Spacer(Modifier.height(6.dp))
                Text(wifiStatusText, fontSize = 11.sp, color = primaryPurple, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(10.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Wi-Fi Beam
                Button(
                    onClick = {
                        isWifiTransferring = true
                        wifiProgress = 0.05f
                        wifiStatusText = "Connecting..."
                        coroutineScope.launch {
                            val success = TransferProtocol.transferOverWifi(
                                espIp = espIpAddress,
                                project = project,
                                onProgress = { p, status ->
                                    wifiProgress = p
                                    wifiStatusText = status
                                }
                            )
                            isWifiTransferring = false
                            if (success) {
                                Toast.makeText(context, "Animation streamed to LoveBot TFT! 🚀", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    modifier = Modifier
                        .weight(1.2f)
                        .height(44.dp),
                    shape = RoundedCornerShape(22.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Beam Wi-Fi", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }

                // BLE Beam
                OutlinedButton(
                    onClick = {
                        Toast.makeText(context, "Connecting to LoveBot-TFT-Display via BLE...", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.5.dp, primaryPurple)
                ) {
                    Icon(Icons.Filled.Bluetooth, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Beam BLE", fontSize = 12.sp, color = primaryPurple, fontWeight = FontWeight.Bold)
                }
            }

            Spacer(Modifier.height(18.dp))

            // File Export Section (ZIP and Raw RGB565)
            Text(
                text = "2. Project Files Export",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = primaryPurple
            )
            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Export Arduino ZIP
                OutlinedButton(
                    onClick = {
                        try {
                            val zipFile = ProjectRepository.exportArduinoZip(context, project)
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", zipFile)
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "application/zip"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(sendIntent, "Share Arduino IDE Project ZIP"))
                        } catch (e: Exception) {
                            Toast.makeText(context, "Export ZIP error: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Icon(Icons.Filled.Archive, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Export ZIP", fontSize = 11.sp, color = textColor, fontWeight = FontWeight.Bold)
                }

                // Export Raw RGB565 BIN
                OutlinedButton(
                    onClick = {
                        try {
                            val binFile = ProjectRepository.exportRawRgb565Binary(context, project)
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", binFile)
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "application/octet-stream"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(sendIntent, "Share RGB565 Binary File"))
                        } catch (e: Exception) {
                            Toast.makeText(context, "Export BIN error: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Icon(Icons.Filled.DataArray, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Raw BIN", fontSize = 11.sp, color = textColor, fontWeight = FontWeight.Bold)
                }

                // Export Animated GIF (.gif)
                OutlinedButton(
                    onClick = {
                        try {
                            val gifBytes = GifEncoder.encodeAnimationFrames(
                                frames = project.frames,
                                width = project.config.width,
                                height = project.config.height,
                                loop = project.config.loop
                            )
                            val cacheFile = File(context.cacheDir, "${project.name.ifBlank { "lovebot_animation" }}.gif")
                            cacheFile.writeBytes(gifBytes)
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", cacheFile)
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "image/gif"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(sendIntent, "Share Animated GIF"))
                        } catch (e: Exception) {
                            Toast.makeText(context, "Export GIF error: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, Color(0xFF00E5FF))
                ) {
                    Icon(Icons.Filled.Gif, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Export GIF", fontSize = 11.sp, color = textColor, fontWeight = FontWeight.Bold)
                }
            }

            Spacer(Modifier.height(18.dp))

            // Code Preview Section with Tabs
            Text(
                text = "3. Arduino C++ Firmware Code",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = primaryPurple
            )
            Spacer(Modifier.height(8.dp))

            // Tabs
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CodeTab.entries.forEach { tab ->
                    val isSel = selectedCodeTab == tab
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                        border = if (isSel) null else BorderStroke(1.dp, borderColor),
                        modifier = Modifier.clickable { selectedCodeTab = tab }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = tab.title,
                                fontSize = 11.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                color = if (isSel) Color.White else textColor
                            )
                            Spacer(Modifier.width(4.dp))
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = if (isSel) Color.White.copy(alpha = 0.25f) else primaryPurple.copy(alpha = 0.2f)
                            ) {
                                Text(
                                    text = tab.badge,
                                    fontSize = 9.sp,
                                    color = if (isSel) Color.White else primaryPurple,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Code Box
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(240.dp)
                    .background(Color(0xFF140F20), RoundedCornerShape(14.dp))
                    .border(1.dp, Color(0xFF3B2D54), RoundedCornerShape(14.dp))
                    .padding(12.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState())
                ) {
                    Text(
                        text = currentCodeText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFF80FFEA),
                        lineHeight = 16.sp
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            // 1-Click Copy Code
            Button(
                onClick = {
                    clipboardManager.setText(AnnotatedString(currentCodeText))
                    Toast.makeText(context, "${selectedCodeTab.title} copied to clipboard! 📋", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
            ) {
                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text("Copy Active Tab Code (1-Click)", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
