package com.lovebot.connect

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Router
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lovebot.connect.network.WifiProvisioningClient
import com.lovebot.connect.service.NashaRelayService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val LovePurple = Color(0xFF8052B8)
private val LightPurpleBack = Color(0xFFA78BFA)
private val LoveDark = Color(0xFF25183D)
private val LoveGreen = Color(0xFF20A45A)
private val InactiveGrey = Color(0xFFB8B2C1)
private val WarningAmber = Color(0xFFE69A00)

data class WifiNetworkUi(
    val ssid: String,
    val level: Int,
    val isSecured: Boolean,
    val capabilities: String = "",
    val frequencyMhz: Int = 2412
) {
    val is5Ghz: Boolean get() = frequencyMhz >= 4900
}

@Composable
fun WiFiSetupScreen(
    isAuthenticated: Boolean = false,
    isDarkMode: Boolean = false,
    onBackClick: () -> Unit = {}
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE) }
    val relayState by NashaRelayService.uiState.collectAsStateWithLifecycle()

    val wifiManager = remember {
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    }

    val screenTop = if (isDarkMode) Color(0xFF171020) else Color(0xFFF6EEFF)
    val screenMiddle = if (isDarkMode) Color(0xFF241832) else Color(0xFFF0E5FF)
    val screenBottom = if (isDarkMode) Color(0xFF1C1428) else Color(0xFFFAF7FF)
    val cardColor = if (isDarkMode) Color(0xFF30243D) else Color.White
    val primaryText = if (isDarkMode) Color(0xFFF5EDFF) else LoveDark
    val secondaryText = if (isDarkMode) Color(0xFFD0C1E0) else Color(0xFF594B70)
    val fieldBorder = if (isDarkMode) Color(0xFF665477) else Color(0xFFD7C5EF)

    // Only auto-fill a LIVE verified IP from online telemetry — NEVER a stale cached LAN IP!
    val liveTelemetryIp = relayState.telemetry.ip
        .trim()
        .takeIf { relayState.peerOnline && it.isNotBlank() && it != "0.0.0.0" }
    val autoHost = liveTelemetryIp ?: WifiProvisioningClient.DEFAULT_SOFTAP_HOST

    var userEditedHost by remember { mutableStateOf(false) }
    var botHost by remember { mutableStateOf(autoHost) }
    var hostStatusLabel by remember {
        mutableStateOf(
            if (liveTelemetryIp != null) "Live LAN: $liveTelemetryIp"
            else "Setup AP: ${WifiProvisioningClient.DEFAULT_SOFTAP_HOST} (auto-connects if offline)"
        )
    }

    LaunchedEffect(liveTelemetryIp) {
        if (liveTelemetryIp != null) {
            prefs.edit().putString("esp_ip_address", liveTelemetryIp).apply()
            if (!userEditedHost) botHost = liveTelemetryIp
            hostStatusLabel = "Live LAN: $liveTelemetryIp"
        } else {
            if (!userEditedHost) botHost = WifiProvisioningClient.DEFAULT_SOFTAP_HOST
            hostStatusLabel = "Setup AP: ${WifiProvisioningClient.DEFAULT_SOFTAP_HOST} (bot offline — auto-joins ${WifiProvisioningClient.SOFTAP_SSID})"
        }
    }

    LaunchedEffect(Unit) {
        val probeHost = liveTelemetryIp ?: WifiProvisioningClient.DEFAULT_SOFTAP_HOST
        val st = WifiProvisioningClient.getStatus(probeHost, context)
        if (st.reachable && st.ip.isNotBlank() && st.ip != "0.0.0.0") {
            prefs.edit().putString("esp_ip_address", st.ip).apply()
            if (!userEditedHost) botHost = st.ip
            hostStatusLabel = "Verified live: ${st.ip}${if (st.ssid.isNotBlank()) " (${st.ssid})" else ""}"
        } else if (st.reachable) {
            if (!userEditedHost) botHost = WifiProvisioningClient.DEFAULT_SOFTAP_HOST
            hostStatusLabel = "Verified Setup AP: ${WifiProvisioningClient.DEFAULT_SOFTAP_HOST}"
        } else if (liveTelemetryIp == null) {
            // Clear stale cached LAN IP so nothing tries to hit an old address
            prefs.edit().remove("esp_ip_address").apply()
            if (!userEditedHost) botHost = WifiProvisioningClient.DEFAULT_SOFTAP_HOST
            hostStatusLabel = "Offline — tap Connect LoveBot to auto-join ${WifiProvisioningClient.SOFTAP_SSID}"
        }
    }
    var networks by remember { mutableStateOf<List<WifiNetworkUi>>(emptyList()) }
    var selectedNetwork by remember { mutableStateOf<WifiNetworkUi?>(null) }
    var networkName by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var provisioning by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf("") }
    var scanSourceLabel by remember { mutableStateOf("") }
    var isPhoneWifiOn by remember { mutableStateOf(runCatching { wifiManager.isWifiEnabled }.getOrDefault(false)) }

    fun readPhoneScanResults() {
        try {
            @Suppress("DEPRECATION")
            val realList = wifiManager.scanResults
                .filter {
                    it.SSID.isNotBlank() &&
                        it.SSID != "<unknown ssid>" &&
                        !it.SSID.equals(WifiProvisioningClient.SOFTAP_SSID, ignoreCase = true)
                }
                .distinctBy { it.SSID }
                .map { result ->
                    val caps = result.capabilities.uppercase()
                    val isSecured = caps.contains("WPA") || caps.contains("WEP") ||
                        caps.contains("SAE") || caps.contains("EAP")
                    WifiNetworkUi(
                        ssid = result.SSID,
                        level = result.level,
                        isSecured = isSecured,
                        capabilities = result.capabilities,
                        frequencyMhz = result.frequency
                    )
                }
                .sortedWith(compareBy<WifiNetworkUi>({ it.is5Ghz }, { -it.level }))

            networks = realList
            scanSourceLabel = "Phone Wi-Fi scan"
            statusMessage = if (realList.isNotEmpty()) {
                val c24 = realList.count { !it.is5Ghz }
                "Found ${realList.size} network(s) ($c24 compatible 2.4 GHz)"
            } else {
                "No networks returned (Android may throttle scans). Enter SSID manually or scan from bot."
            }
        } catch (_: SecurityException) {
            networks = emptyList()
            statusMessage = "Location permission is required to scan nearby Wi-Fi networks."
        } finally {
            scanning = false
        }
    }

    fun startScan(preferBot: Boolean = false) {
        scanning = true
        statusMessage = if (preferBot) "Asking ESP32-S3 at $botHost to scan 2.4 GHz..." else "Scanning nearby Wi-Fi..."
        coroutineScope.launch {
            if (preferBot) {
                val botRes = WifiProvisioningClient.scanNetworks(botHost, context)
                if (botRes.isSuccess) {
                    val list = botRes.getOrDefault(emptyList()).map {
                        WifiNetworkUi(
                            ssid = it.ssid,
                            level = it.rssi,
                            isSecured = it.isSecured,
                            frequencyMhz = 2412
                        )
                    }
                    networks = list
                    scanSourceLabel = "ESP32-S3 2.4 GHz scan"
                    statusMessage = "Bot found ${list.size} compatible 2.4 GHz network(s)."
                    scanning = false
                    return@launch
                } else {
                    statusMessage = "Bot scan unreachable (${botRes.exceptionOrNull()?.message}). Trying phone scan..."
                }
            }

            val fineGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!fineGranted) {
                scanning = false
                statusMessage = "Allow Location permission to scan Wi-Fi, or type SSID manually."
                return@launch
            }
            if (!isPhoneWifiOn) {
                scanning = false
                statusMessage = "Turn on Wi-Fi on your phone to scan nearby networks."
                return@launch
            }
            try {
                @Suppress("DEPRECATION")
                wifiManager.startScan()
            } catch (_: Exception) {}
            delay(1200)
            readPhoneScanResults()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            startScan(preferBot = false)
        } else {
            scanning = false
            statusMessage = "Location permission denied. You can still type the 2.4 GHz SSID manually."
        }
    }

    DisposableEffect(wifiManager) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiManager.SCAN_RESULTS_AVAILABLE_ACTION -> readPhoneScanResults()
                    WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                        val st = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                        isPhoneWifiOn = (st == WifiManager.WIFI_STATE_ENABLED)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    LaunchedEffect(Unit) {
        val fineGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (fineGranted) {
            startScan(preferBot = true)
        } else {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        }
    }

    fun sendCredentialsToBot() {
        val ssid = networkName.trim()
        if (ssid.isEmpty()) {
            statusMessage = "Please enter a 2.4 GHz Wi-Fi network name (SSID)."
            return
        }
        if (ssid.equals(WifiProvisioningClient.SOFTAP_SSID, ignoreCase = true)) {
            statusMessage = "Select your home/hotspot Wi-Fi — not '${WifiProvisioningClient.SOFTAP_SSID}' (that's the ESP32 itself)."
            Toast.makeText(context, statusMessage, Toast.LENGTH_LONG).show()
            return
        }
        if (selectedNetwork?.is5Ghz == true) {
            statusMessage = "Warning: ESP32-S3 supports 2.4 GHz Wi-Fi only. Choose a 2.4 GHz network."
            Toast.makeText(context, statusMessage, Toast.LENGTH_LONG).show()
            return
        }
        val requiresPass = selectedNetwork?.isSecured ?: false
        if (requiresPass && password.isEmpty()) {
            statusMessage = "This network is secured — enter its Wi-Fi password."
            return
        }

        provisioning = true
        statusMessage = "Sending Wi-Fi credentials to LoveBot..."
        coroutineScope.launch {
            // 1) Try direct HTTP provisioning bound to active Wi-Fi (botHost first, then SoftAP 192.168.4.1)
            val candidateHosts = listOf(botHost, WifiProvisioningClient.DEFAULT_SOFTAP_HOST).distinct()
            for (targetHost in candidateHosts) {
                val httpRes = WifiProvisioningClient.provision(targetHost, ssid, password, context)
                if (httpRes.isSuccess) {
                    statusMessage = "Credentials sent! Checking bot connection..."
                    var finalIp = ""
                    var connected = false
                    repeat(6) {
                        delay(2000)
                        val st = WifiProvisioningClient.getStatus(targetHost, context)
                        if (st.reachable && st.connected) {
                            connected = true
                            finalIp = st.ip
                            return@repeat
                        }
                    }
                    if (connected) {
                        if (finalIp.isNotBlank()) {
                            prefs.edit().putString("esp_ip_address", finalIp).apply()
                        }
                        statusMessage = "Connected to $ssid${if (finalIp.isNotBlank()) " ($finalIp)" else ""}!"
                    } else {
                        statusMessage = "Saved on ESP32-S3. Bot is connecting to $ssid (check TFT/Dashboard)."
                    }
                    Toast.makeText(context, statusMessage, Toast.LENGTH_LONG).show()
                    provisioning = false
                    return@launch
                }
            }

            // 2) Fallback: send over active Nasha v1 Relay if bot is online remotely
            if (relayState.peerOnline &&
                relayState.telemetry.wifiSsid.isNotBlank() &&
                relayState.telemetry.wifiSsid == ssid.trim()
            ) {
                statusMessage = "ESP32-S3 is already connected to $ssid."
                Toast.makeText(context, statusMessage, Toast.LENGTH_SHORT).show()
                provisioning = false
                return@launch
            }
            if (relayState.peerOnline && NashaRelayService.sendWifiProvision(ssid, password)) {
                statusMessage = "Sent Wi-Fi update via Nasha Relay. Waiting for bot to switch to $ssid..."
                Toast.makeText(context, statusMessage, Toast.LENGTH_LONG).show()
                provisioning = false
                return@launch
            }

            // 3) Auto-connect directly to Nasha_Setup_AP from inside the app (no Chrome / Settings needed!)
            statusMessage = "Connecting to '${WifiProvisioningClient.SOFTAP_SSID}' inside app — tap Connect if prompted..."
            val apRes = WifiProvisioningClient.provisionViaSoftAp(context, ssid, password)
            if (apRes.isSuccess) {
                statusMessage = "Saved '$ssid' on ESP32-S3! Bot is connecting now."
            } else {
                statusMessage = apRes.exceptionOrNull()?.message
                    ?: "Could not reach ESP32-S3. Keep '${WifiProvisioningClient.SOFTAP_SSID}' nearby and try again."
            }
            Toast.makeText(context, statusMessage, Toast.LENGTH_LONG).show()
            provisioning = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(colors = listOf(screenTop, screenMiddle, screenBottom)))
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp)
    ) {
        // HEADER
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBackClick) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = LightPurpleBack, modifier = Modifier.size(26.dp))
                }
                Column {
                    Text("Wi-Fi Setup", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = primaryText)
                    Text("2.4 GHz provisioning for ESP32-S3", fontSize = 11.sp, color = secondaryText)
                }
            }

            Surface(
                shape = CircleShape,
                color = if (relayState.peerOnline || isAuthenticated) {
                    if (isDarkMode) Color(0xFF244632) else Color(0xFFDDF5E5)
                } else {
                    if (isDarkMode) Color(0xFF3B3045) else Color(0xFFEDE9F1)
                }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(
                        imageVector = if (relayState.peerOnline) Icons.Default.CheckCircle else Icons.Default.Settings,
                        contentDescription = null,
                        tint = if (relayState.peerOnline) LoveGreen else Color(0xFF918A9A),
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = if (relayState.peerOnline) "Bot Online" else "Setup Mode",
                        fontSize = 11.sp,
                        color = if (relayState.peerOnline) LoveGreen else secondaryText,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // BOT HOST / SOFTAP TARGET
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = cardColor,
            border = BorderStroke(1.dp, fieldBorder)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Router, contentDescription = null, tint = LovePurple, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("ESP32-S3 Address (Auto)", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = primaryText)
                    }
                    if (userEditedHost) {
                        TextButton(
                            onClick = {
                                userEditedHost = false
                                botHost = autoHost
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("Use Auto", fontSize = 11.sp, color = LovePurple, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                OutlinedTextField(
                    value = botHost,
                    onValueChange = {
                        userEditedHost = true
                        botHost = it.trim()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("192.168.4.1 (Nasha_Setup_AP)") },
                    shape = RoundedCornerShape(14.dp)
                )
                Text(
                    text = hostStatusLabel,
                    fontSize = 11.sp,
                    color = secondaryText
                )
            }
        }

        Spacer(Modifier.height(18.dp))

        // SCAN HEADER
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Nearby Networks", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = primaryText)
                if (scanSourceLabel.isNotBlank()) {
                    Text(scanSourceLabel, fontSize = 11.sp, color = secondaryText)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(enabled = !scanning, onClick = { startScan(preferBot = true) }) {
                    Text("Scan Bot", color = LovePurple, fontWeight = FontWeight.SemiBold)
                }
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = !scanning) { startScan(preferBot = false) }
                        .padding(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (scanning) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), color = LovePurple, strokeWidth = 2.dp)
                    } else {
                        Text("↻ Scan", color = LovePurple, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        if (networks.isEmpty()) {
            Surface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = cardColor) {
                Column(modifier = Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (scanning) "Searching for real nearby networks..." else "No real Wi-Fi networks scanned yet",
                        color = primaryText,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Tap 'Scan Bot' while on Nasha_Setup_AP, or type your 2.4 GHz SSID below.",
                        color = secondaryText,
                        fontSize = 12.sp
                    )
                }
            }
        } else {
            networks.forEach { network ->
                WiFiNetworkRow(
                    network = network,
                    selected = selectedNetwork?.ssid == network.ssid,
                    isDarkMode = isDarkMode,
                    onClick = {
                        selectedNetwork = network
                        networkName = network.ssid
                        statusMessage = if (network.is5Ghz) {
                            "Note: ${network.ssid} is 5 GHz — ESP32-S3 only connects to 2.4 GHz."
                        } else ""
                    }
                )
                Spacer(Modifier.height(8.dp))
            }
        }

        Spacer(Modifier.height(20.dp))

        OutlinedTextField(
            value = networkName,
            onValueChange = {
                networkName = it
                selectedNetwork = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Wi-Fi network name (2.4 GHz SSID)") },
            shape = RoundedCornerShape(18.dp),
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = primaryText,
                unfocusedTextColor = primaryText,
                focusedBorderColor = LovePurple,
                unfocusedBorderColor = fieldBorder,
                focusedContainerColor = cardColor,
                unfocusedContainerColor = cardColor
            )
        )

        Spacer(Modifier.height(12.dp))

        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Wi-Fi password (blank for open network)") },
            shape = RoundedCornerShape(18.dp),
            singleLine = true,
            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                    Icon(
                        imageVector = if (passwordVisible) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                        contentDescription = "Toggle password visibility",
                        tint = LovePurple
                    )
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = primaryText,
                unfocusedTextColor = primaryText,
                focusedBorderColor = LovePurple,
                unfocusedBorderColor = fieldBorder,
                focusedContainerColor = cardColor,
                unfocusedContainerColor = cardColor
            )
        )

        if (selectedNetwork?.isSecured == false && password.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Selected network is OPEN — clear password to connect.",
                    color = WarningAmber,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { password = "" }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                    Text("Clear", color = LovePurple, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Spacer(Modifier.height(20.dp))

        Button(
            enabled = !provisioning,
            onClick = { sendCredentialsToBot() },
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(28.dp),
            colors = ButtonDefaults.buttonColors(containerColor = LovePurple)
        ) {
            if (provisioning) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text("Provisioning LoveBot...", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
            } else {
                Text("Connect LoveBot", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
            }
        }

        if (statusMessage.isNotBlank()) {
            Spacer(Modifier.height(12.dp))
            Text(text = statusMessage, color = secondaryText, fontSize = 13.sp, modifier = Modifier.fillMaxWidth())
        }

        if (!isPhoneWifiOn) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        Intent(Settings.Panel.ACTION_WIFI)
                    } else {
                        Intent(Settings.ACTION_WIFI_SETTINGS)
                    }
                    runCatching { context.startActivity(intent) }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, LovePurple)
            ) {
                Icon(Icons.Filled.Wifi, contentDescription = null, tint = LovePurple, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Turn On Phone Wi-Fi", color = LovePurple, fontWeight = FontWeight.SemiBold)
            }
        }

        if (!relayState.wifiProvisionStatus.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Bot reported: ${relayState.wifiProvisionStatus}",
                color = LoveGreen,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun WiFiNetworkRow(
    network: WifiNetworkUi,
    selected: Boolean,
    isDarkMode: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = when {
            selected && isDarkMode -> Color(0xFF49345F)
            selected -> Color(0xFFE8D9FA)
            isDarkMode -> Color(0xFF30243D)
            else -> Color.White.copy(alpha = 0.92f)
        },
        border = if (selected) BorderStroke(1.5.dp, LovePurple) else null
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = network.ssid,
                    fontSize = 15.sp,
                    color = if (isDarkMode) Color.White else LoveDark,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = if (network.is5Ghz) {
                        "5 GHz • Not supported by ESP32-S3"
                    } else {
                        "2.4 GHz • ${network.level} dBm"
                    },
                    fontSize = 11.sp,
                    color = if (network.is5Ghz) WarningAmber else InactiveGrey
                )
            }
            Icon(
                imageVector = if (network.isSecured) Icons.Filled.WifiLock else Icons.Filled.Wifi,
                contentDescription = if (network.isSecured) "Secured" else "Open",
                tint = if (network.is5Ghz) WarningAmber else (if (isDarkMode) Color.White else LoveDark),
                modifier = Modifier.size(22.dp)
            )
        }
    }
}
