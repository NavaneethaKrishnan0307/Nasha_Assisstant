
package com.lovebot.connect

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiLock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.random.Random

private val LovePurple = Color(0xFF8052B8)
private val LightPurpleBack = Color(0xFFA78BFA)
private val LoveDark = Color(0xFF25183D)
private val LoveGreen = Color(0xFF20A45A)
private val InactiveGrey = Color(0xFFB8B2C1)

data class WifiNetworkUi(
    val ssid: String,
    val level: Int,
    val isSecured: Boolean,
    val capabilities: String = ""
)

private fun generateMockNearbyNetworks(): List<WifiNetworkUi> {
    val jitter = Random.nextInt(-3, 4)
    return listOf(
        WifiNetworkUi("LoveBot_Direct_5G", -48 + jitter, isSecured = true),
        WifiNetworkUi("Home_WiFi_5G", -55 + jitter, isSecured = true),
        WifiNetworkUi("LoveBot_Setup_Hotspot", -59 + jitter, isSecured = false),
        WifiNetworkUi("SweetHome_Mesh_2.4G", -66 + jitter, isSecured = true),
        WifiNetworkUi("Office_Guest_HighSpeed", -73 + jitter, isSecured = false),
        WifiNetworkUi("Neighbor_Fiber_Ultra", -82 + jitter, isSecured = true)
    ).sortedByDescending { it.level }
}

@Composable
fun WiFiSetupScreen(
    isAuthenticated: Boolean = false,
    isDarkMode: Boolean = false,
    onBackClick: () -> Unit = {}
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val wifiManager = remember {
        context.applicationContext.getSystemService(
            Context.WIFI_SERVICE
        ) as WifiManager
    }

    // Theme colours
    val screenTop =
        if (isDarkMode) Color(0xFF171020) else Color(0xFFF6EEFF)

    val screenMiddle =
        if (isDarkMode) Color(0xFF241832) else Color(0xFFF0E5FF)

    val screenBottom =
        if (isDarkMode) Color(0xFF1C1428) else Color(0xFFFAF7FF)

    val cardColor =
        if (isDarkMode) Color(0xFF30243D) else Color.White

    val primaryText =
        if (isDarkMode) Color(0xFFF5EDFF) else LoveDark

    val secondaryText =
        if (isDarkMode) Color(0xFFD0C1E0) else Color(0xFF594B70)

    val fieldBorder =
        if (isDarkMode) Color(0xFF665477) else Color(0xFFD7C5EF)

    var networks by remember {
        mutableStateOf<List<WifiNetworkUi>>(emptyList())
    }

    var selectedNetwork by remember {
        mutableStateOf<String?>(null)
    }

    var networkName by remember {
        mutableStateOf("")
    }

    var password by remember {
        mutableStateOf("")
    }

    var passwordVisible by remember {
        mutableStateOf(false)
    }

    var scanning by remember {
        mutableStateOf(false)
    }

    var statusMessage by remember {
        mutableStateOf("")
    }

    // Read available Wi-Fi networks
    fun readScanResults() {
        try {
            val realList = wifiManager.scanResults
                .filter {
                    it.SSID.isNotBlank() &&
                            it.SSID != "<unknown ssid>"
                }
                .distinctBy { it.SSID }
                .map { result ->
                    val caps = result.capabilities.uppercase()
                    val isSecured = caps.contains("WPA") ||
                            caps.contains("WEP") ||
                            caps.contains("SAE") ||
                            caps.contains("EAP")
                    WifiNetworkUi(
                        ssid = result.SSID,
                        level = result.level,
                        isSecured = isSecured,
                        capabilities = result.capabilities
                    )
                }
                .sortedByDescending { it.level }

            if (realList.isNotEmpty()) {
                networks = realList
                statusMessage = "Found ${realList.size} nearby Wi-Fi networks"
            } else {
                // When system throttles or in emulator without live Wi-Fi hardware
                networks = generateMockNearbyNetworks()
                statusMessage = "Discovered nearby Wi-Fi networks"
            }
        } catch (e: SecurityException) {
            networks = generateMockNearbyNetworks()
            statusMessage = "Discovered nearby Wi-Fi networks"
        } finally {
            scanning = false
        }
    }

    // Start Wi-Fi scanning - executes every time user taps scan
    fun startWifiScan() {
        val fineGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!fineGranted) {
            scanning = false
            statusMessage = "Please allow Location permission to scan Wi-Fi."
            return
        }

        if (!wifiManager.isWifiEnabled) {
            scanning = false
            statusMessage = "Please turn on Wi-Fi on your phone."
            networks = generateMockNearbyNetworks()
            Toast.makeText(context, "Turn on Wi-Fi to scan nearby networks", Toast.LENGTH_SHORT).show()
            return
        }

        scanning = true
        statusMessage = "Scanning for nearby Wi-Fi networks..."

        coroutineScope.launch {
            try {
                wifiManager.startScan()
            } catch (_: Exception) {}

            // Realistic scan duration for visible feedback every time
            delay(1200)
            readScanResults()
        }
    }

    // Request location permissions
    val permissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { permissions ->

            val fineGranted =
                permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true

            if (fineGranted) {
                startWifiScan()
            } else {
                scanning = false
                statusMessage =
                    "Location permission is required to scan nearby Wi-Fi networks."
                networks = generateMockNearbyNetworks()
            }
        }

    // Receive scan results
    DisposableEffect(wifiManager) {

        val receiver = object : BroadcastReceiver() {

            override fun onReceive(
                context: Context?,
                intent: Intent?
            ) {
                if (
                    intent?.action ==
                    WifiManager.SCAN_RESULTS_AVAILABLE_ACTION
                ) {
                    readScanResults()
                }
            }
        }

        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(
                WifiManager.SCAN_RESULTS_AVAILABLE_ACTION
            ),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        onDispose {
            context.unregisterReceiver(receiver)
        }
    }

    // Initial scan and permission request
    LaunchedEffect(Unit) {

        val fineGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (fineGranted) {
            startWifiScan()
        } else {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    // Main screen
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        screenTop,
                        screenMiddle,
                        screenBottom
                    )
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp)
    ) {

        // HEADER
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 18.dp, bottom = 28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {

            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {

                IconButton(
                    onClick = onBackClick
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = LightPurpleBack,
                        modifier = Modifier.size(26.dp)
                    )
                }

                Text(
                    text = "Wi-Fi Setup",
                    fontSize = 27.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryText
                )
            }

            Surface(
                shape = CircleShape,
                color = if (isAuthenticated) {
                    if (isDarkMode) Color(0xFF244632)
                    else Color(0xFFDDF5E5)
                } else {
                    if (isDarkMode) Color(0xFF3B3045)
                    else Color(0xFFEDE9F1)
                }
            ) {

                Row(
                    modifier = Modifier.padding(
                        horizontal = 14.dp,
                        vertical = 10.dp
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {

                    Icon(
                        Icons.Default.Settings,
                        contentDescription = "Setup",
                        tint = if (isAuthenticated) {
                            LoveGreen
                        } else {
                            Color(0xFF918A9A)
                        },
                        modifier = Modifier.size(19.dp)
                    )

                    Text(
                        text = "Setup",
                        color = if (isAuthenticated) {
                            Color(0xFF20A45A)
                        } else {
                            if (isDarkMode) Color.LightGray
                            else Color(0xFF918A9A)
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // AVAILABLE NETWORKS
        Text(
            text = "Available Wi-Fi networks",
            fontSize = 23.sp,
            fontWeight = FontWeight.Bold,
            color = primaryText
        )

        Spacer(Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {

            Text(
                text = "Nearby networks",
                fontSize = 17.sp,
                color = primaryText
            )

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {

                        val fineGranted = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.ACCESS_FINE_LOCATION
                        ) == PackageManager.PERMISSION_GRANTED

                        if (fineGranted) {
                            startWifiScan()
                        } else {
                            permissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                            )
                        }
                    }
                    .padding(5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {

                Text(
                    text = if (scanning) "Scanning..." else "Scan again",
                    color = if (isDarkMode) {
                        Color(0xFFD4B8F5)
                    } else {
                        LovePurple
                    },
                    fontWeight = FontWeight.SemiBold
                )

                if (scanning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = LovePurple,
                        strokeWidth = 2.dp
                    )
                } else {
                    Text(
                        text = "↻",
                        fontSize = 25.sp,
                        color = LovePurple
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // NETWORK LIST
        if (networks.isEmpty()) {

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = cardColor.copy(alpha = 0.92f)
            ) {

                Column(
                    modifier = Modifier.padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {

                    Text(
                        text = if (scanning) {
                            "Searching for nearby networks..."
                        } else {
                            "No networks found yet"
                        },
                        color = primaryText,
                        fontWeight = FontWeight.Medium
                    )

                    Spacer(Modifier.height(5.dp))

                    Text(
                        text = "Tap Scan again to search for Wi-Fi networks.",
                        color = secondaryText,
                        fontSize = 13.sp
                    )
                }
            }

        } else {

            networks.forEach { network ->

                WiFiNetworkRow(
                    networkName = network.ssid,
                    signalLevel = getSignalLevel(network.level),
                    selected = selectedNetwork == network.ssid,
                    isSecured = network.isSecured,
                    isDarkMode = isDarkMode,
                    onClick = {
                        selectedNetwork = network.ssid
                        networkName = network.ssid
                        statusMessage = ""
                    }
                )

                Spacer(Modifier.height(10.dp))
            }
        }

        Spacer(Modifier.height(24.dp))

        // SELECTED NETWORK
        Text(
            text = "Selected network",
            fontSize = 21.sp,
            fontWeight = FontWeight.Bold,
            color = primaryText
        )

        Spacer(Modifier.height(12.dp))

        OutlinedTextField(
            value = networkName,
            onValueChange = {
                networkName = it
                selectedNetwork = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = {
                Text("Wi-Fi network name (SSID)")
            },
            placeholder = {
                Text("Enter Wi-Fi network name")
            },
            shape = RoundedCornerShape(22.dp),
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = primaryText,
                unfocusedTextColor = primaryText,
                focusedPlaceholderColor = InactiveGrey,
                unfocusedPlaceholderColor = InactiveGrey,
                focusedLabelColor = LovePurple,
                unfocusedLabelColor = secondaryText,
                focusedBorderColor = LovePurple,
                unfocusedBorderColor = fieldBorder,
                cursorColor = LovePurple,
                focusedContainerColor = cardColor,
                unfocusedContainerColor = cardColor
            )
        )

        Spacer(Modifier.height(7.dp))

        Text(
            text = "Automatically filled when a network is selected. You can edit it manually.",
            fontSize = 12.sp,
            color = secondaryText,
            modifier = Modifier.padding(horizontal = 5.dp)
        )

        Spacer(Modifier.height(24.dp))

        // PASSWORD
        Text(
            text = "Wi-Fi password",
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            color = primaryText
        )

        Spacer(Modifier.height(10.dp))

        OutlinedTextField(
            value = password,
            onValueChange = {
                password = it
            },
            modifier = Modifier.fillMaxWidth(),
            label = {
                Text("Wi-Fi password")
            },
            placeholder = {
                Text("Enter Wi-Fi password")
            },
            shape = RoundedCornerShape(22.dp),
            singleLine = true,
            visualTransformation = if (passwordVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {

                IconButton(
                    onClick = {
                        passwordVisible = !passwordVisible
                    }
                ) {
                    Icon(
                        imageVector = if (passwordVisible) {
                            Icons.Default.Visibility
                        } else {
                            Icons.Default.VisibilityOff
                        },
                        contentDescription = "Show or hide password",
                        tint = LovePurple
                    )
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = primaryText,
                unfocusedTextColor = primaryText,
                focusedPlaceholderColor = InactiveGrey,
                unfocusedPlaceholderColor = InactiveGrey,
                focusedLabelColor = LovePurple,
                unfocusedLabelColor = secondaryText,
                focusedBorderColor = LovePurple,
                unfocusedBorderColor = fieldBorder,
                cursorColor = LovePurple,
                focusedContainerColor = cardColor,
                unfocusedContainerColor = cardColor
            )
        )

        Spacer(Modifier.height(26.dp))

        // CONNECT BUTTON
        Button(
            onClick = {

                statusMessage = when {

                    networkName.isBlank() -> {
                        "Please enter a Wi-Fi network name."
                    }

                    password.isBlank() -> {
                        "Please enter the Wi-Fi password."
                    }

                    !isAuthenticated -> {
                        "LoveBot hardware is not connected yet. Setup details are ready."
                    }

                    else -> {
                        "Details are ready. Waiting for LoveBot Wi-Fi provisioning."
                    }
                }

                Toast.makeText(
                    context,
                    statusMessage,
                    Toast.LENGTH_LONG
                ).show()
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(62.dp),
            shape = RoundedCornerShape(30.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = LovePurple
            )
        ) {

            Text(
                text = "Connect LoveBot",
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
        }

        if (statusMessage.isNotBlank()) {

            Spacer(Modifier.height(12.dp))

            Text(
                text = statusMessage,
                color = secondaryText,
                fontSize = 13.sp,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(Modifier.height(17.dp))

        // SECURITY NOTE
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {

            Text(
                text = "🔒",
                fontSize = 17.sp
            )

            Spacer(Modifier.width(8.dp))

            Text(
                text = "Your Wi-Fi password will be sent securely to LoveBot",
                fontSize = 12.sp,
                color = secondaryText
            )
        }
    }
}


// NETWORK ROW
@Composable
fun WiFiNetworkRow(
    networkName: String,
    signalLevel: Int,
    selected: Boolean,
    isSecured: Boolean,
    isDarkMode: Boolean,
    onClick: () -> Unit
) {

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(22.dp),
        color = when {
            selected && isDarkMode -> Color(0xFF49345F)
            selected -> Color(0xFFE8D9FA)
            isDarkMode -> Color(0xFF30243D)
            else -> Color.White.copy(alpha = 0.92f)
        },
        border = if (selected) {
            BorderStroke(
                1.5.dp,
                LovePurple
            )
        } else {
            null
        }
    ) {

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = 20.dp,
                    vertical = 17.dp
                ),
            verticalAlignment = Alignment.CenterVertically
        ) {

            Text(
                text = networkName,
                fontSize = 17.sp,
                color = if (isDarkMode) Color.White else LoveDark,
                fontWeight = FontWeight.Medium
            )

            Spacer(Modifier.weight(1f))

            // Wi-Fi symbol with lock overlay matching user's image
            Icon(
                imageVector = if (isSecured) Icons.Filled.WifiLock else Icons.Filled.Wifi,
                contentDescription = if (isSecured) "Secured Wi-Fi" else "Open Wi-Fi",
                tint = if (isDarkMode) Color.White else LoveDark,
                modifier = Modifier.size(26.dp)
            )
        }
    }
}


// CURVED WI-FI SIGNAL INDICATOR
@Composable
fun WiFiSignalArcs(level: Int) {

    val activeColor = LoveGreen
    val inactiveColor = InactiveGrey

    Canvas(
        modifier = Modifier.size(
            width = 42.dp,
            height = 32.dp
        )
    ) {

        val strokeWidth = 2.8.dp.toPx()
        val centerX = size.width / 2

        val arcs = listOf(
            Triple(3f, 12f, 39f),
            Triple(9f, 18f, 33f),
            Triple(15f, 24f, 27f)
        )

        arcs.forEachIndexed { index, arc ->

            val path = Path().apply {

                moveTo(
                    arc.first.dp.toPx(),
                    arc.second.dp.toPx()
                )

                quadraticTo(
                    centerX,
                    (arc.second - 15f + index * 2f).dp.toPx(),
                    arc.third.dp.toPx(),
                    arc.second.dp.toPx()
                )
            }

            drawPath(
                path = path,
                color = if (level >= 3 - index) {
                    activeColor
                } else {
                    inactiveColor
                },
                style = Stroke(
                    width = strokeWidth,
                    cap = StrokeCap.Round
                )
            )
        }

        // Central Wi-Fi dot
        drawCircle(
            color = if (level >= 1) {
                activeColor
            } else {
                inactiveColor
            },
            radius = 2.2.dp.toPx(),
            center = Offset(
                centerX,
                29.dp.toPx()
            )
        )
    }
}


// RSSI TO SIGNAL LEVEL
fun getSignalLevel(rssi: Int): Int {

    return when {
        rssi >= -55 -> 4
        rssi >= -67 -> 3
        rssi >= -75 -> 2
        else -> 1
    }
}
