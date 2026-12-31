package com.lovebot.connect.studio.ui

import android.content.Context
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.DisplayTech
import com.lovebot.connect.LbaEngine
import com.lovebot.connect.OledPixelSimulator
import com.lovebot.connect.studio.engine.ArduinoCodeGenerator
import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.engine.TransferProtocol
import com.lovebot.connect.studio.model.AnimationProject
import com.lovebot.connect.studio.model.StudioPixelFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class CodeTab(val title: String, val badge: String) {
    OLED_SSD1306("LoveBot_OLED.ino", "SSD1306"),
    INO_SKETCH("LoveBot_Animation.ino", "ILI9341/ST7789"),
    FRAMES_HEADER("frames.h", "Arrays"),
    CONFIG_HEADER("configuration.h", "Pins & Res"),
    RECEIVER_INO("LoveBot_Receiver.ino", "Wi-Fi & BLE");

    companion object {
        fun availableFor(tech: DisplayTech): List<CodeTab> {
            return if (tech == DisplayTech.OLED_MONO) {
                listOf(OLED_SSD1306, FRAMES_HEADER, CONFIG_HEADER, RECEIVER_INO)
            } else {
                listOf(INO_SKETCH, FRAMES_HEADER, CONFIG_HEADER, RECEIVER_INO)
            }
        }
    }
}

@Composable
fun ExportTransferView(
    project: AnimationProject,
    modifier: Modifier = Modifier,
    isDarkMode: Boolean = true,
    availableAnimations: List<AnimationProject> = listOf(project),
    onSelectAnimation: ((AnimationProject) -> Unit)? = null,
    onBackToAnimate: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val prefs = remember { context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE) }

    val primaryPurple = Color(0xFF6745A5)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)

    val isOled = project.config.tech == DisplayTech.OLED_MONO
    val effectiveFormat = project.config.effectivePixelFormat
    val hasFrames = project.frames.isNotEmpty()
    val availableTabs = remember(project.config.tech) { CodeTab.availableFor(project.config.tech) }

    var selectedCodeTab by remember(project.config.tech) {
        mutableStateOf(availableTabs.first())
    }
    LaunchedEffect(project.config.tech) {
        if (selectedCodeTab !in availableTabs) {
            selectedCodeTab = availableTabs.first()
        }
    }

    val relayState by com.lovebot.connect.service.NashaRelayService.uiState.collectAsState()
    val liveTelemetryIp = relayState.telemetry.ip.takeIf { it.isNotBlank() && it != "0.0.0.0" }
    val initialEspIp = liveTelemetryIp
        ?: prefs.getString("esp_ip_address", "192.168.4.1")
        ?: "192.168.4.1"
    var espIpAddress by remember {
        mutableStateOf(initialEspIp)
    }
    var userEditedIp by remember { mutableStateOf(false) }
    LaunchedEffect(liveTelemetryIp) {
        if (!userEditedIp && !liveTelemetryIp.isNullOrBlank()) {
            espIpAddress = liveTelemetryIp
        }
    }
    var selectedTransport by remember {
        mutableStateOf(TransferProtocol.TransferTransport.AUTO)
    }
    var isProbingDevice by remember { mutableStateOf(false) }
    var probeStatusText by remember { mutableStateOf("") }
    var probeSuccess by remember { mutableStateOf<Boolean?>(null) }
    var animControlStatus by remember { mutableStateOf("") }

    // Transfer state (shared for Wi-Fi and BLE with immediate cancellation / retry)
    val transferController = remember { TransferProtocol.TransferController() }
    var transferToken by remember { mutableLongStateOf(0L) }
    var activeTransferJob by remember { mutableStateOf<Job?>(null) }
    var isTransferring by remember { mutableStateOf(false) }
    var transferProgress by remember { mutableFloatStateOf(0f) }
    var transferStatusText by remember { mutableStateOf("") }
    var lastTransferResult by remember { mutableStateOf<TransferProtocol.TransferResult?>(null) }
    var lastTransferMode by remember { mutableStateOf("Wi-Fi") }

    DisposableEffect(Unit) {
        onDispose {
            transferController.cancel()
            activeTransferJob?.cancel(CancellationException("Left export screen"))
        }
    }

    // Selector dropdown & export status
    var showAnimDropdown by remember { mutableStateOf(false) }
    var exportStatusLabel by remember(project.id, project.updatedAt, project.config.tech, effectiveFormat, project.frames.size) {
        mutableStateOf(
            if (!hasFrames) "⚠ Select ≥1 Frame"
            else if (isOled) "✓ LoveBot_OLED.ino Ready"
            else "✓ ST7789 C++ Ready"
        )
    }

    // Live thumbnail preview frame ticker (cycles ONLY selected frames)
    var previewFrameIdx by remember(project.id, project.frames.size) { mutableIntStateOf(0) }
    LaunchedEffect(project.id, project.frames.size, project.config.fps) {
        if (project.frames.size > 1) {
            var idx = 0
            while (isActive) {
                val dur = project.frames.getOrNull(idx)?.durationMs?.toLong()?.coerceIn(40L, 2000L)
                    ?: (1000L / project.config.fps.coerceAtLeast(1))
                delay(dur)
                idx = (idx + 1) % project.frames.size
                previewFrameIdx = idx
            }
        }
    }

    val previewFrame = project.frames.getOrNull(previewFrameIdx.coerceIn(0, (project.frames.size - 1).coerceAtLeast(0)))
    val tftThumbBitmap = remember(
        previewFrame,
        project.config.width,
        project.config.height,
        isOled,
        effectiveFormat,
        project.config.monoFgColor,
        project.config.monoBgColor
    ) {
        if (!isOled && previewFrame != null && project.config.width > 0 && project.config.height > 0) {
            if (effectiveFormat == StudioPixelFormat.MONOCHROME) {
                val bools = LbaEngine.argbPixelsToBoolArray(previewFrame.pixels, project.config.width, project.config.height)
                val monoPixels = IntArray(bools.size) { i ->
                    if (bools[i]) project.config.monoFgColor else project.config.monoBgColor
                }
                Rgb565Engine.pixelsToBitmap(monoPixels, project.config.width, project.config.height)
            } else {
                val q = Rgb565Engine.quantizePixelsToRgb565(previewFrame.pixels, false, project.config.width, project.config.height)
                Rgb565Engine.pixelsToBitmap(q, project.config.width, project.config.height)
            }
        } else null
    }

    val oledThumbBools = remember(previewFrame, project.config.width, project.config.height, isOled) {
        if (isOled && previewFrame != null && project.config.width > 0 && project.config.height > 0) {
            LbaEngine.argbPixelsToBoolArray(previewFrame.pixels, project.config.width, project.config.height)
        } else BooleanArray(0)
    }

    // Regenerate display-specific Arduino C++ firmware ONLY for selected frames
    val generated = remember(
        project.id,
        project.name,
        project.updatedAt,
        project.config.tech,
        project.config.effectivePixelFormat,
        project.config.monoFgColor,
        project.config.monoBgColor,
        project.config.width,
        project.config.height,
        project.config.fps,
        project.config.loop,
        project.frames
    ) {
        if (hasFrames) ArduinoCodeGenerator.generateProject(project) else null
    }

    val currentCodeText = if (generated == null) {
        "// No frames selected. Please select at least one frame in Animate."
    } else {
        when (selectedCodeTab) {
            CodeTab.OLED_SSD1306 -> generated.inoSource
            CodeTab.INO_SKETCH -> generated.inoSource
            CodeTab.FRAMES_HEADER -> generated.framesHeader
            CodeTab.CONFIG_HEADER -> generated.configHeader
            CodeTab.RECEIVER_INO -> generated.receiverFirmware
        }
    }

    fun cancelActiveTransfer() {
        val cancelledMode = lastTransferMode
        transferToken++
        transferController.cancel()
        activeTransferJob?.cancel(CancellationException("Transfer cancelled by user"))
        activeTransferJob = null
        isTransferring = false
        transferProgress = 0f
        transferStatusText = "$cancelledMode Transfer cancelled."
        lastTransferResult = TransferProtocol.TransferResult(
            success = false,
            wasInterrupted = true,
            message = "$cancelledMode Transfer cancelled by user"
        )
        exportStatusLabel = "⚠ $cancelledMode Cancelled"
        Toast.makeText(context, "$cancelledMode transfer cancelled", Toast.LENGTH_SHORT).show()
    }

    fun startPrimaryTransfer(transport: TransferProtocol.TransferTransport = selectedTransport) {
        if (!hasFrames) {
            Toast.makeText(context, "Select at least one frame before transferring!", Toast.LENGTH_SHORT).show()
            return
        }
        transferController.cancel()
        activeTransferJob?.cancel()
        transferController.reset()
        val myToken = ++transferToken
        lastTransferMode = when (transport) {
            TransferProtocol.TransferTransport.AUTO -> "Auto"
            TransferProtocol.TransferTransport.WIFI_LAN -> "Wi-Fi"
            TransferProtocol.TransferTransport.CLOUD_RELAY -> "Cloud Relay"
        }
        isTransferring = true
        transferProgress = 0.04f
        transferStatusText = when (transport) {
            TransferProtocol.TransferTransport.AUTO -> "Auto-detecting Wi-Fi LAN / Cloud Relay..."
            TransferProtocol.TransferTransport.WIFI_LAN -> "Connecting to $espIpAddress..."
            TransferProtocol.TransferTransport.CLOUD_RELAY -> "Connecting via Cloud Relay..."
        }
        lastTransferResult = null
        activeTransferJob = coroutineScope.launch {
            try {
                val res = when (transport) {
                    TransferProtocol.TransferTransport.AUTO -> TransferProtocol.transferAutoDetailed(
                        espIp = espIpAddress,
                        project = project,
                        controller = transferController,
                        onProgress = { p, status ->
                            if (transferToken == myToken) {
                                transferProgress = p
                                transferStatusText = status
                            }
                        }
                    )
                    TransferProtocol.TransferTransport.WIFI_LAN -> TransferProtocol.transferOverWifiDetailed(
                        espIp = espIpAddress,
                        project = project,
                        controller = transferController,
                        onProgress = { p, status ->
                            if (transferToken == myToken) {
                                transferProgress = p
                                transferStatusText = status
                            }
                        }
                    )
                    TransferProtocol.TransferTransport.CLOUD_RELAY -> TransferProtocol.transferOverRelayDetailed(
                        project = project,
                        controller = transferController,
                        onProgress = { p, status ->
                            if (transferToken == myToken) {
                                transferProgress = p
                                transferStatusText = status
                            }
                        }
                    )
                }
                if (transferToken == myToken) {
                    lastTransferResult = res
                    transferStatusText = res.message
                    if (res.success) {
                        exportStatusLabel = "✓ Verified on ${project.config.displayLabel}"
                        Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                    } else {
                        exportStatusLabel = if (res.wasInterrupted) "⚠ $lastTransferMode Cancelled" else "⚠ $lastTransferMode Failed"
                    }
                }
            } catch (_: CancellationException) {
                if (transferToken == myToken) {
                    transferStatusText = "$lastTransferMode Transfer cancelled."
                    exportStatusLabel = "⚠ $lastTransferMode Cancelled"
                }
            } finally {
                if (transferToken == myToken) {
                    isTransferring = false
                    activeTransferJob = null
                }
            }
        }
    }

    fun sendPlaybackAction(action: String) {
        animControlStatus = "Sending '$action'..."
        coroutineScope.launch {
            val res = TransferProtocol.sendAnimControl(
                espIp = espIpAddress,
                action = action,
                transport = selectedTransport
            )
            animControlStatus = res.getOrElse { "Control failed: ${it.message}" }
        }
    }

    fun startBleTransfer() {
        if (!hasFrames) {
            Toast.makeText(context, "Select at least one frame before transferring!", Toast.LENGTH_SHORT).show()
            return
        }
        transferController.cancel()
        activeTransferJob?.cancel()
        transferController.reset()
        val myToken = ++transferToken
        lastTransferMode = "BLE"
        isTransferring = true
        transferProgress = 0.04f
        val pairedName = prefs.getString("connected_bluetooth_device", null)
        transferStatusText = "Preparing BLE GATT transfer..."
        lastTransferResult = null
        activeTransferJob = coroutineScope.launch {
            try {
                val res = TransferProtocol.connectAndTransferOverBle(
                    context = context,
                    project = project,
                    preferredDeviceName = pairedName,
                    controller = transferController,
                    onProgress = { p, status ->
                        if (transferToken == myToken) {
                            transferProgress = p
                            transferStatusText = status
                        }
                    }
                )
                if (transferToken == myToken) {
                    lastTransferResult = res
                    transferStatusText = res.message
                    if (res.success) {
                        exportStatusLabel = "✓ BLE Verified (${project.config.displayLabel})"
                        Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                    } else {
                        exportStatusLabel = if (res.wasInterrupted) "⚠ BLE Cancelled" else "⚠ BLE Not Sent"
                    }
                }
            } catch (_: CancellationException) {
                if (transferToken == myToken) {
                    transferStatusText = "BLE Transfer cancelled."
                    exportStatusLabel = "⚠ BLE Cancelled"
                }
            } finally {
                if (transferToken == myToken) {
                    isTransferring = false
                    activeTransferJob = null
                }
            }
        }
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
            // ------------------------------------------------------------------
            // TOP HEADER: Thunder symbol + Branding (left) + Animation Selection & Preview Area (right)
            // ------------------------------------------------------------------
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Existing Thunder Symbol & Export & Transfer Studio Branding (left)
                Row(
                    modifier = Modifier.weight(0.95f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .background(primaryPurple.copy(alpha = 0.18f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("⚡", fontSize = 17.sp)
                    }
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text(
                            text = "Export & Transfer Studio",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = primaryPurple,
                            lineHeight = 17.sp
                        )
                        Text(
                            text = if (isOled) "SSD1306 OLED · Arduino C++" else "ILI9341 / ST7789 TFT · Arduino C++",
                            fontSize = 10.sp,
                            color = textColor.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(Modifier.width(8.dp))

                // Animation Selection & Preview Area (positioned to the RIGHT of the thunder symbol)
                Box(modifier = Modifier.weight(1.25f)) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (isDarkMode) Color(0xFF161022) else Color(0xFFF6F1FF),
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (isOled) project.config.phosphorColor.onColor.copy(alpha = 0.7f) else primaryPurple.copy(alpha = 0.6f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showAnimDropdown = true }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Live Animation Thumbnail
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color.Black)
                                    .border(
                                        width = 1.dp,
                                        color = if (isOled) project.config.phosphorColor.onColor else Color(0xFF483A5D),
                                        shape = RoundedCornerShape(8.dp)
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                if (isOled && oledThumbBools.isNotEmpty()) {
                                    OledPixelSimulator(
                                        pixels = oledThumbBools,
                                        width = project.config.width,
                                        height = project.config.height,
                                        phosphorColor = project.config.phosphorColor,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else if (tftThumbBitmap != null) {
                                    Image(
                                        bitmap = tftThumbBitmap.asImageBitmap(),
                                        contentDescription = "Selected animation preview",
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Text("🎬", fontSize = 18.sp)
                                }
                            }

                            Spacer(Modifier.width(8.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                // Selected template / animation name + selector arrow
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = project.name,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = textColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Icon(
                                        imageVector = Icons.Filled.ArrowDropDown,
                                        contentDescription = "Select animation",
                                        tint = primaryPurple,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }

                                // Display type & Pixel format
                                Text(
                                    text = "${project.config.displayLabel} · ${effectiveFormat.label}",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (isOled) project.config.phosphorColor.onColor else Color(0xFF4EFA9D),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )

                                // Frame count & FPS
                                Text(
                                    text = "${project.frames.size} frames · ${project.config.fps} FPS (${project.config.width}×${project.config.height})",
                                    fontSize = 9.sp,
                                    color = textColor.copy(alpha = 0.75f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )

                                // Generated code / export status
                                Text(
                                    text = exportStatusLabel,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (hasFrames) primaryPurple else Color(0xFFFF8A80),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    DropdownMenu(
                        expanded = showAnimDropdown,
                        onDismissRequest = { showAnimDropdown = false }
                    ) {
                        val candidates = availableAnimations.ifEmpty { listOf(project) }
                        candidates.forEach { item ->
                            val isCurrent = item.id == project.id
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(
                                            text = if (isCurrent) "✓ ${item.name}" else item.name,
                                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                            fontSize = 13.sp
                                        )
                                        Text(
                                            text = "${item.config.displayLabel} · ${item.config.effectivePixelFormat.label} · ${item.frames.size}f @ ${item.config.fps} FPS",
                                            fontSize = 10.sp,
                                            color = Color.Gray
                                        )
                                    }
                                },
                                onClick = {
                                    showAnimDropdown = false
                                    onSelectAnimation?.invoke(item)
                                }
                            )
                        }
                    }
                }
            }

            if (!hasFrames) {
                Spacer(Modifier.height(14.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF3A1D24),
                    border = BorderStroke(1.dp, Color(0xFFFF8A80)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = "No frames selected for code generation",
                            color = Color(0xFFFF8A80),
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Select at least one frame in the Animate timeline before generating Arduino C++ firmware or beaming to LoveBot.",
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 11.sp
                        )
                        if (onBackToAnimate != null) {
                            Spacer(Modifier.height(10.dp))
                            Button(
                                onClick = onBackToAnimate,
                                colors = ButtonDefaults.buttonColors(containerColor = primaryPurple),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text("Return to Animate & Select Frames", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // ------------------------------------------------------------------
            // 1. BEAM ANIMATION TO LOVEBOT (LAN Wi-Fi / Cross-Network Relay / BLE)
            // ------------------------------------------------------------------
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "1. Beam Animation to LoveBot",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryPurple
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (relayState.peerOnline) Color(0xFF173A2C) else Color(0xFF3A1D24),
                    border = BorderStroke(1.dp, if (relayState.peerOnline) Color(0xFF4EFA9D) else Color(0xFFFF8A80).copy(alpha = 0.6f))
                ) {
                    Text(
                        text = if (relayState.peerOnline) "● Relay Online" else "○ Relay Offline",
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (relayState.peerOnline) Color(0xFF4EFA9D) else Color(0xFFFF8A80),
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }
            }
            Spacer(Modifier.height(8.dp))

            // Transport mode selector: Auto / Wi-Fi LAN / Cloud Relay
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TransferProtocol.TransferTransport.entries.forEach { mode ->
                    val isSel = selectedTransport == mode
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                        border = if (isSel) null else BorderStroke(1.dp, borderColor),
                        modifier = Modifier
                            .weight(1f)
                            .clickable(enabled = !isTransferring) { selectedTransport = mode }
                    ) {
                        Text(
                            text = mode.label,
                            fontSize = 11.sp,
                            fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                            color = if (isSel) Color.White else textColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = espIpAddress,
                    onValueChange = {
                        userEditedIp = true
                        espIpAddress = it
                        prefs.edit().putString("esp_ip_address", it.trim()).apply()
                    },
                    label = { Text("LoveBot ESP32-S3 IP Address") },
                    placeholder = { Text("192.168.4.1 (or live bot IP from Dashboard)") },
                    leadingIcon = { Icon(Icons.Filled.Wifi, contentDescription = null, tint = primaryPurple) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp)
                )
                OutlinedButton(
                    onClick = {
                        isProbingDevice = true
                        probeStatusText = "Checking $espIpAddress..."
                        probeSuccess = null
                        coroutineScope.launch {
                            val st = TransferProtocol.probeDeviceStatus(espIpAddress)
                            probeSuccess = st.reachable
                            probeStatusText = st.message
                            isProbingDevice = false
                        }
                    },
                    enabled = !isProbingDevice && espIpAddress.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, primaryPurple),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                    modifier = Modifier.height(52.dp)
                ) {
                    Text(if (isProbingDevice) "..." else "Check", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
                }
            }
            if (!liveTelemetryIp.isNullOrBlank() && liveTelemetryIp != espIpAddress.trim()) {
                Spacer(Modifier.height(4.dp))
                TextButton(
                    onClick = {
                        espIpAddress = liveTelemetryIp
                        userEditedIp = false
                        prefs.edit().putString("esp_ip_address", liveTelemetryIp).apply()
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) {
                    Text(
                        text = "Use live ESP32 IP: $liveTelemetryIp",
                        fontSize = 11.sp,
                        color = Color(0xFF4EFA9D),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            if (probeStatusText.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = probeStatusText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = when (probeSuccess) {
                        true -> Color(0xFF4EFA9D)
                        false -> Color(0xFFFF8A80)
                        null -> textColor.copy(alpha = 0.75f)
                    }
                )
            }

            Spacer(Modifier.height(10.dp))

            if (isTransferring || transferStatusText.isNotBlank()) {
                if (isTransferring) {
                    LinearProgressIndicator(
                        progress = { transferProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp),
                        color = primaryPurple
                    )
                    Spacer(Modifier.height(6.dp))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = transferStatusText,
                        fontSize = 11.sp,
                        color = if (lastTransferResult?.success == false) Color(0xFFFF8A80) else primaryPurple,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    if (isTransferring) {
                        OutlinedButton(
                            onClick = { cancelActiveTransfer() },
                            border = BorderStroke(1.dp, Color(0xFFFF6B6B)),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = "Cancel Transfer",
                                tint = Color(0xFFFF6B6B),
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "Cancel",
                                fontSize = 11.sp,
                                color = Color(0xFFFF6B6B),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else if (lastTransferResult?.success == false) {
                        TextButton(
                            onClick = {
                                if (lastTransferMode == "BLE") startBleTransfer() else startPrimaryTransfer(selectedTransport)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Retry", fontSize = 11.sp, color = primaryPurple, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val beamLabel = when (selectedTransport) {
                    TransferProtocol.TransferTransport.AUTO -> "Beam (Auto)"
                    TransferProtocol.TransferTransport.WIFI_LAN -> "Beam Wi-Fi"
                    TransferProtocol.TransferTransport.CLOUD_RELAY -> "Beam Relay"
                }
                Button(
                    onClick = { startPrimaryTransfer(selectedTransport) },
                    enabled = !isTransferring && hasFrames,
                    modifier = Modifier
                        .weight(1.25f)
                        .height(44.dp),
                    shape = RoundedCornerShape(22.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(beamLabel, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }

                OutlinedButton(
                    onClick = { startBleTransfer() },
                    enabled = !isTransferring && hasFrames,
                    modifier = Modifier
                        .weight(0.95f)
                        .height(44.dp),
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.5.dp, primaryPurple)
                ) {
                    Icon(Icons.Filled.Bluetooth, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Beam BLE", fontSize = 12.sp, color = primaryPurple, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Auto uses LAN HTTP on the same Wi-Fi and falls back to Cloud Relay cross-network. BLE requires the Arduino receiver sketch (not nasha_idf).",
                fontSize = 10.sp,
                color = textColor.copy(alpha = 0.65f),
                lineHeight = 13.sp
            )

            Spacer(Modifier.height(10.dp))
            // Playback controls on ESP32-S3 (works on both LAN HTTP and Cloud Relay)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("play" to "Play", "pause" to "Pause", "stop" to "Stop", "clear" to "Clear").forEach { (act, lbl) ->
                    OutlinedButton(
                        onClick = { sendPlaybackAction(act) },
                        enabled = !isTransferring,
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, borderColor),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                    ) {
                        Text(lbl, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = textColor, maxLines = 1)
                    }
                }
            }
            if (animControlStatus.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = animControlStatus,
                    fontSize = 10.sp,
                    color = primaryPurple
                )
            }

            Spacer(Modifier.height(18.dp))

            // ------------------------------------------------------------------
            // 2. ARDUINO C++ FIRMWARE CODE (ONLY ST7789 TFT or LoveBot_OLED.ino SSD1306)
            // ------------------------------------------------------------------
            Text(
                text = if (isOled)
                    "2. LoveBot_OLED.ino (SSD1306 · Arduino C++)"
                else
                    "2. Arduino C++ Firmware Code (ILI9341 / ST7789 TFT)",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = primaryPurple
            )
            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                availableTabs.forEach { tab ->
                    val isSel = selectedCodeTab == tab
                    val dynamicBadge = if (tab == CodeTab.FRAMES_HEADER) effectiveFormat.label else tab.badge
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
                                    text = dynamicBadge,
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

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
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
                        color = if (isOled) project.config.phosphorColor.onColor else Color(0xFF80FFEA),
                        lineHeight = 16.sp
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            Button(
                onClick = {
                    if (!hasFrames) {
                        Toast.makeText(context, "Select at least one frame first!", Toast.LENGTH_SHORT).show()
                        return@Button
                    }
                    clipboardManager.setText(AnnotatedString(currentCodeText))
                    exportStatusLabel = "✓ Copied ${selectedCodeTab.title}"
                    Toast.makeText(context, "${selectedCodeTab.title} copied to clipboard! 📋", Toast.LENGTH_SHORT).show()
                },
                enabled = hasFrames,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
            ) {
                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text("Copy ${selectedCodeTab.title} (Arduino C++)", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
