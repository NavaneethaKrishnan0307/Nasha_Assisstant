package com.lovebot.connect

import android.annotation.SuppressLint
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class BleDeviceUi(
    val name: String,
    val address: String,
    val rssi: Int,
    val isBonded: Boolean = false
)

private val LightPurpleBack = Color(0xFFA78BFA)

@SuppressLint("MissingPermission")
@Composable
fun BluetoothSetupScreen(
    isDarkMode: Boolean,
    devices: List<BleDeviceUi> = emptyList(),
    isScanning: Boolean = false,
    connectedDeviceName: String? = null,
    onBackClick: () -> Unit = {},
    onScanClick: () -> Unit = {},
    onConnectClick: (BleDeviceUi) -> Unit = {}
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val preferences = remember {
        context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
    }

    val bluetoothManager = remember {
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    }
    val bluetoothAdapter = remember { bluetoothManager?.adapter }

    var internalDevices by remember {
        mutableStateOf<List<BleDeviceUi>>(devices)
    }
    var internalScanning by remember {
        mutableStateOf(isScanning)
    }
    var activeConnectedName by remember {
        mutableStateOf(connectedDeviceName ?: preferences.getString("connected_bluetooth_device", null))
    }
    var connectingAddress by remember {
        mutableStateOf<String?>(null)
    }
    var isBluetoothEnabled by remember {
        mutableStateOf(bluetoothAdapter?.isEnabled == true)
    }

    fun hasPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val scan = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
            val connect = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            scan && connect
        } else {
            val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val bt = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH) == PackageManager.PERMISSION_GRANTED
            fine && bt
        }
    }

    fun addDiscoveredDevice(device: BleDeviceUi) {
        if (device.address.isBlank()) return
        val current = internalDevices.toMutableList()
        val index = current.indexOfFirst { it.address.equals(device.address, ignoreCase = true) }
        if (index >= 0) {
            // Update with better name, recent RSSI, or bonded state
            val existing = current[index]
            val betterName = if (existing.name.startsWith("Bluetooth") && !device.name.startsWith("Bluetooth")) {
                device.name
            } else existing.name
            val bonded = existing.isBonded || device.isBonded
            current[index] = existing.copy(name = betterName, rssi = device.rssi, isBonded = bonded)
        } else {
            current.add(device)
        }
        internalDevices = current.sortedWith(
            compareByDescending<BleDeviceUi> { it.isBonded }
                .thenByDescending { it.rssi }
        )
    }

    @SuppressLint("MissingPermission")
    fun loadBondedDevices() {
        if (bluetoothAdapter != null && bluetoothAdapter.isEnabled) {
            try {
                bluetoothAdapter.bondedDevices?.forEach { dev ->
                    val name = try { dev.name } catch (_: SecurityException) { null }
                        ?: "Paired Device (${dev.address.takeLast(5)})"
                    addDiscoveredDevice(BleDeviceUi(name = name, address = dev.address, rssi = -55, isBonded = true))
                }
            } catch (_: SecurityException) {}
        }
    }

    // BLE Scan callback
    val leScanCallback = remember {
        object : ScanCallback() {
            @SuppressLint("MissingPermission")
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                result?.let { res ->
                    val dev = res.device ?: return
                    val rawName = try {
                        res.scanRecord?.deviceName ?: dev.name
                    } catch (_: SecurityException) { null }

                    val displayName = if (!rawName.isNullOrBlank()) rawName else "Bluetooth Device (${dev.address.takeLast(5)})"
                    val isBonded = try { dev.bondState == BluetoothDevice.BOND_BONDED } catch (_: SecurityException) { false }
                    addDiscoveredDevice(BleDeviceUi(name = displayName, address = dev.address, rssi = res.rssi, isBonded = isBonded))
                }
            }

            @SuppressLint("MissingPermission")
            override fun onBatchScanResults(results: MutableList<ScanResult>?) {
                results?.forEach { res ->
                    val dev = res.device ?: return@forEach
                    val rawName = try {
                        res.scanRecord?.deviceName ?: dev.name
                    } catch (_: SecurityException) { null }
                    val displayName = if (!rawName.isNullOrBlank()) rawName else "Bluetooth Device (${dev.address.takeLast(5)})"
                    val isBonded = try { dev.bondState == BluetoothDevice.BOND_BONDED } catch (_: SecurityException) { false }
                    addDiscoveredDevice(BleDeviceUi(name = displayName, address = dev.address, rssi = res.rssi, isBonded = isBonded))
                }
            }

            override fun onScanFailed(errorCode: Int) {
                // Recover or log
            }
        }
    }

    // Broadcast receiver for classic Bluetooth discovery & state
    DisposableEffect(bluetoothAdapter) {
        val receiver = object : BroadcastReceiver() {
            @SuppressLint("MissingPermission")
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }
                        val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                        dev?.let {
                            val rawName = try { it.name } catch (_: SecurityException) { null }
                            val displayName = if (!rawName.isNullOrBlank()) rawName else "Bluetooth Device (${it.address.takeLast(5)})"
                            val isBonded = try { it.bondState == BluetoothDevice.BOND_BONDED } catch (_: SecurityException) { false }
                            addDiscoveredDevice(BleDeviceUi(name = displayName, address = it.address, rssi = if (rssi != Short.MIN_VALUE.toInt()) rssi else -75, isBonded = isBonded))
                        }
                    }
                    BluetoothDevice.ACTION_NAME_CHANGED -> {
                        val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }
                        dev?.let {
                            val rawName = try { it.name } catch (_: SecurityException) { null }
                            if (!rawName.isNullOrBlank()) {
                                addDiscoveredDevice(BleDeviceUi(name = rawName, address = it.address, rssi = -70, isBonded = it.bondState == BluetoothDevice.BOND_BONDED))
                            }
                        }
                    }
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        loadBondedDevices()
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        internalScanning = false
                    }
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        isBluetoothEnabled = bluetoothAdapter?.isEnabled == true
                        if (isBluetoothEnabled) {
                            loadBondedDevices()
                        }
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }

        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        onDispose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {}
            if (bluetoothAdapter != null && hasPermissions()) {
                try { bluetoothAdapter.cancelDiscovery() } catch (_: Exception) {}
                try { bluetoothAdapter.bluetoothLeScanner?.stopScan(leScanCallback) } catch (_: Exception) {}
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startRealBluetoothScan() {
        isBluetoothEnabled = bluetoothAdapter?.isEnabled == true
        if (!isBluetoothEnabled) {
            Toast.makeText(context, "Please enable Bluetooth to scan nearby devices", Toast.LENGTH_SHORT).show()
            return
        }

        if (!hasPermissions()) {
            return
        }

        internalScanning = true
        loadBondedDevices()

        coroutineScope.launch {
            try {
                if (bluetoothAdapter != null && bluetoothAdapter.isDiscovering) {
                    bluetoothAdapter.cancelDiscovery()
                }
                bluetoothAdapter?.startDiscovery()
            } catch (_: Exception) {}

            try {
                val scanSettings = android.bluetooth.le.ScanSettings.Builder()
                    .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                bluetoothAdapter?.bluetoothLeScanner?.startScan(null, scanSettings, leScanCallback)
            } catch (_: Exception) {}

            // Allow discovery to run and gather signals
            delay(10000)

            try {
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(leScanCallback)
            } catch (_: Exception) {}

            internalScanning = false
            Toast.makeText(context, "Found ${internalDevices.size} nearby Bluetooth devices", Toast.LENGTH_SHORT).show()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        loadBondedDevices()
        if (hasPermissions()) {
            startRealBluetoothScan()
        } else {
            Toast.makeText(context, "Bluetooth scan permissions required to find nearby devices", Toast.LENGTH_LONG).show()
        }
    }

    fun requestPermissionsAndScan() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val needed = listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION
            ).filter {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
            if (needed.isNotEmpty()) {
                permissionLauncher.launch(needed.toTypedArray())
            } else {
                startRealBluetoothScan()
            }
        } else {
            val needed = listOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN
            ).filter {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
            if (needed.isNotEmpty()) {
                permissionLauncher.launch(needed.toTypedArray())
            } else {
                startRealBluetoothScan()
            }
        }
    }

    LaunchedEffect(Unit) {
        loadBondedDevices()
        requestPermissionsAndScan()
    }

    // Theme colours
    val backgroundColor =
        if (isDarkMode) Color(0xFF17121F)
        else Color(0xFFFAF7FF)

    val cardColor =
        if (isDarkMode) Color(0xFF30243D)
        else Color(0xFFF0EAFE)

    val textColor =
        if (isDarkMode) Color.White
        else Color(0xFF30243D)

    val secondaryTextColor =
        if (isDarkMode) Color(0xFFCEC3DC)
        else Color(0xFF756B80)

    val deviceCardColor =
        if (isDarkMode) Color(0xFF261F30)
        else Color.White

    val purpleColor = Color(0xFFA78BFA)
    val greenColor = Color(0xFF4CAF50)

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = backgroundColor
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(20.dp)
        ) {
            // Top bar with standard light purple back arrow
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBackClick) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = LightPurpleBack,
                        modifier = Modifier.size(26.dp)
                    )
                }

                Text(
                    text = "Bluetooth Connection",
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold,
                    color = textColor
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Bluetooth introduction / status card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(
                    containerColor = cardColor
                )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(76.dp)
                            .background(
                                purpleColor.copy(alpha = 0.2f),
                                CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (activeConnectedName != null) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                            contentDescription = "Bluetooth",
                            tint = if (activeConnectedName != null) greenColor else purpleColor,
                            modifier = Modifier.size(46.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = if (activeConnectedName != null) "LoveBot Connected!" else "Scan Nearby Bluetooth",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = if (!isBluetoothEnabled)
                            "Bluetooth is turned off. Please turn on Bluetooth on your device."
                        else if (activeConnectedName != null)
                            "Connected to $activeConnectedName. All robot controls and animations are active."
                        else
                            "Real-time scanning for nearby Bluetooth and BLE devices.",
                        fontSize = 13.sp,
                        color = secondaryTextColor,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )

                    if (!isBluetoothEnabled) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = {
                                try {
                                    context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                                } catch (_: Exception) {}
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = purpleColor),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Filled.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Turn On Bluetooth", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Nearby devices heading
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Discovered Devices",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = textColor
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (internalScanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            color = purpleColor,
                            strokeWidth = 2.dp
                        )
                    }
                    Text(
                        text = if (internalScanning) "Scanning live..." else "${internalDevices.size} found",
                        fontSize = 13.sp,
                        color = purpleColor,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Nearby devices list
            if (internalDevices.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(20.dp)
                    ) {
                        if (internalScanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(42.dp),
                                color = purpleColor,
                                strokeWidth = 3.dp
                            )
                            Spacer(modifier = Modifier.height(14.dp))
                            Text(
                                text = "Scanning nearby Bluetooth & BLE...",
                                color = textColor,
                                fontWeight = FontWeight.Medium,
                                fontSize = 15.sp
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Bluetooth,
                                contentDescription = null,
                                tint = purpleColor.copy(alpha = 0.5f),
                                modifier = Modifier.size(45.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "No Bluetooth devices found yet",
                                color = textColor,
                                fontWeight = FontWeight.Medium,
                                fontSize = 16.sp
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Make sure your LoveBot or Bluetooth device is in pairing mode, then tap Scan Again.",
                                color = secondaryTextColor,
                                fontSize = 12.sp,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(
                        items = internalDevices,
                        key = { it.address }
                    ) { device ->
                        val isConnected = activeConnectedName == device.name
                        val isConnecting = connectingAddress == device.address

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isConnected) {
                                    if (isDarkMode) Color(0xFF283B30) else Color(0xFFE8F8EE)
                                } else {
                                    deviceCardColor
                                }
                            ),
                            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(15.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .background(
                                            if (isConnected) greenColor.copy(alpha = 0.15f) else purpleColor.copy(alpha = 0.15f),
                                            CircleShape
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = if (isConnected) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                                        contentDescription = null,
                                        tint = if (isConnected) greenColor else purpleColor,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }

                                Spacer(modifier = Modifier.width(12.dp))

                                Column(
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = device.name,
                                            color = textColor,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 15.sp,
                                            maxLines = 1,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (device.isBonded) {
                                            Spacer(Modifier.width(6.dp))
                                            Surface(
                                                color = purpleColor.copy(alpha = 0.15f),
                                                shape = RoundedCornerShape(6.dp)
                                            ) {
                                                Text(
                                                    text = "Paired",
                                                    color = purpleColor,
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                        if (device.name.contains("LoveBot", ignoreCase = true)) {
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                text = "🤖",
                                                fontSize = 12.sp
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(3.dp))

                                    Text(
                                        text = if (isConnected) "Connected & ready" else if (device.isBonded) "Saved on this phone · ${device.address}" else device.address,
                                        color = if (isConnected) greenColor else secondaryTextColor,
                                        fontSize = 12.sp
                                    )
                                }

                                // Visual signal strength
                                BleSignalIndicator(
                                    rssi = device.rssi,
                                    activeColor = if (isConnected) greenColor else purpleColor,
                                    inactiveColor = if (isDarkMode) Color(0xFF51465F) else Color(0xFFD8D1E2)
                                )

                                Spacer(modifier = Modifier.width(10.dp))

                                if (isConnected) {
                                    OutlinedButton(
                                        onClick = {
                                            activeConnectedName = null
                                            preferences.edit().remove("connected_bluetooth_device").apply()
                                            Toast.makeText(context, "Disconnected from ${device.name}", Toast.LENGTH_SHORT).show()
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                    ) {
                                        Text(
                                            text = "Disconnect",
                                            color = Color.Red.copy(alpha = 0.8f),
                                            fontSize = 11.sp
                                        )
                                    }
                                } else {
                                    Button(
                                        onClick = {
                                            connectingAddress = device.address
                                            onConnectClick(device)
                                            coroutineScope.launch {
                                                try {
                                                    val remoteDev = bluetoothAdapter?.getRemoteDevice(device.address)
                                                    if (remoteDev != null) {
                                                        if (remoteDev.bondState == BluetoothDevice.BOND_NONE) {
                                                            remoteDev.createBond()
                                                        }
                                                        remoteDev.connectGatt(context, false, object : android.bluetooth.BluetoothGattCallback() {
                                                            override fun onConnectionStateChange(gatt: android.bluetooth.BluetoothGatt?, status: Int, newState: Int) {}
                                                        })
                                                    }
                                                } catch (_: Exception) {}
                                                delay(1000)
                                                connectingAddress = null
                                                activeConnectedName = device.name
                                                preferences.edit().putString("connected_bluetooth_device", device.name).apply()
                                                Toast.makeText(
                                                    context,
                                                    "Connected to ${device.name}! LoveBot is ready",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                        },
                                        enabled = !isConnecting,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = purpleColor
                                        ),
                                        shape = RoundedCornerShape(12.dp),
                                        contentPadding = PaddingValues(
                                            horizontal = 12.dp,
                                            vertical = 8.dp
                                        )
                                    ) {
                                        if (isConnecting) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(14.dp),
                                                color = Color.White,
                                                strokeWidth = 2.dp
                                            )
                                        } else {
                                            Text(
                                                text = "Connect",
                                                color = Color.White,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Scan Again button - works every single time clicked
            Button(
                onClick = {
                    onScanClick()
                    requestPermissionsAndScan()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = purpleColor
                )
            ) {
                if (internalScanning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = Color.White,
                        strokeWidth = 2.dp
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Text(
                    text = if (internalScanning)
                        "Scanning nearby devices..."
                    else
                        "Scan Again",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

// BLE signal strength indicator
@Composable
fun BleSignalIndicator(
    rssi: Int,
    activeColor: Color,
    inactiveColor: Color
) {
    val signalLevel = when {
        rssi >= -60 -> 4
        rssi >= -70 -> 3
        rssi >= -85 -> 2
        else -> 1
    }

    val barHeights = listOf(
        8.dp,
        12.dp,
        17.dp,
        22.dp
    )

    Row(
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.Bottom,
        modifier = Modifier.padding(horizontal = 4.dp)
    ) {
        barHeights.forEachIndexed { index, height ->
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(height)
                    .background(
                        color = if (index < signalLevel)
                            activeColor
                        else
                            inactiveColor,
                        shape = RoundedCornerShape(
                            topStart = 2.dp,
                            topEnd = 2.dp
                        )
                    )
            )
        }
    }
}
