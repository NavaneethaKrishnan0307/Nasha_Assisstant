package com.lovebot.connect.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.lang.ref.WeakReference

/**
 * User-selectable playback route for Mobile 2 receiver audio (both Same Wi-Fi LAN
 * and Cloudflare Relay streams).
 */
enum class AudioOutputRoute(val label: String) {
    AUTO("Auto"),
    BLUETOOTH("Bluetooth"),
    PHONE_SPEAKER("Speaker")
}

/**
 * Lightweight, JVM-testable descriptor for an Android audio output device.
 */
data class AudioOutputDevice(
    val id: Int,
    val name: String,
    val address: String,
    val deviceType: Int,
    val typeLabel: String,
    val isBluetooth: Boolean,
    val isSpeaker: Boolean,
    val isWiredHeadset: Boolean,
    val isScoOrBleHeadset: Boolean
) {
    val stableKey: String
        get() = if (address.isNotBlank()) "$deviceType:$address" else "$deviceType:$name:$id"

    val displayName: String
        get() = name.ifBlank { typeLabel }
}

data class AudioOutputState(
    val selectedRoute: AudioOutputRoute = AudioOutputRoute.AUTO,
    val preferredBluetoothKey: String? = null,
    val bluetoothDevices: List<AudioOutputDevice> = emptyList(),
    val activeDevice: AudioOutputDevice? = null,
    val activeLabel: String = "Phone Speaker",
    val isUsingBluetooth: Boolean = false
)

/**
 * Pure, JVM-testable selection logic for routing receiver AudioTrack playback
 * to Bluetooth earbuds/headphones/speakers (A2DP, LE Audio, or SCO) with safe
 * fallback to wired headsets or the built-in phone speaker.
 */
object AudioOutputRouteSelector {

    /**
     * Preference rank for Bluetooth devices (lower = better audio quality).
     * A2DP & LE Audio speakers/headsets come before SCO so music stays stereo
     * and full bandwidth instead of dropping into mono hands-free call quality.
     */
    fun bluetoothPriority(device: AudioOutputDevice): Int {
        return when (device.deviceType) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> 0
            AudioDeviceInfo.TYPE_BLE_HEADSET -> 1
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> 2
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> 3
            else -> 99
        }
    }

    /**
     * Groups connected Bluetooth outputs by physical device (MAC address when
     * available, otherwise name) and keeps only the highest-quality music profile
     * (A2DP / LE Audio) so a single pair of earbuds does not appear twice as both
     * "Bluetooth Audio" and "Bluetooth Hands-Free". SCO is kept only if a device
     * has no A2DP / LE Audio profile.
     */
    fun filterBluetoothMusicDevices(devices: List<AudioOutputDevice>): List<AudioOutputDevice> {
        return devices
            .filter { it.isBluetooth }
            .sortedBy { bluetoothPriority(it) }
            .groupBy { device ->
                if (device.address.isNotBlank()) {
                    "addr:${device.address.lowercase()}"
                } else {
                    "name:${device.displayName.lowercase()}"
                }
            }
            .values
            .map { group -> group.first() }
            .sortedBy { bluetoothPriority(it) }
    }

    fun selectDevice(
        availableDevices: List<AudioOutputDevice>,
        selectedRoute: AudioOutputRoute,
        preferredBluetoothKey: String? = null
    ): AudioOutputDevice? {
        val btDevices = filterBluetoothMusicDevices(availableDevices)
        val wiredDevices = availableDevices.filter { it.isWiredHeadset }
        val speaker = availableDevices.firstOrNull { it.isSpeaker }

        fun pickPreferredBt(): AudioOutputDevice? {
            if (btDevices.isEmpty()) return null
            if (!preferredBluetoothKey.isNullOrBlank()) {
                btDevices.firstOrNull { it.stableKey == preferredBluetoothKey }?.let { return it }
            }
            return btDevices.first()
        }

        return when (selectedRoute) {
            AudioOutputRoute.BLUETOOTH -> pickPreferredBt() ?: wiredDevices.firstOrNull() ?: speaker
            AudioOutputRoute.PHONE_SPEAKER -> speaker
            AudioOutputRoute.AUTO -> pickPreferredBt() ?: wiredDevices.firstOrNull() ?: speaker
        }
    }

    fun formatActiveLabel(device: AudioOutputDevice?): String {
        if (device == null) return "System Default (Speaker)"
        return if (device.isBluetooth) {
            "${device.displayName} (${device.typeLabel})"
        } else {
            device.displayName
        }
    }
}

/**
 * Coordinates live Bluetooth / Speaker audio output routing for [AndroidAudioTrackSink].
 *
 * Uses [AudioTrack.setPreferredDevice] with `USAGE_MEDIA` so A2DP / LE Audio earbuds,
 * headphones, and Bluetooth speakers play full-quality stereo music without switching
 * Android into `MODE_IN_COMMUNICATION`.
 *
 * Only activates SCO / communication-device routing when the selected output is a
 * legacy Bluetooth SCO device (no A2DP/BLE audio path available).
 */
object AudioOutputRouter {
    private const val TAG = "AudioOutputRouter"
    private const val PREFS_NAME = "lovebot_prefs"
    private const val KEY_ROUTE = "spotify_rx_audio_output_route"
    private const val KEY_PREFERRED_BT = "spotify_rx_preferred_bt_key"

    private val _state = MutableStateFlow(AudioOutputState())
    val state: StateFlow<AudioOutputState> = _state.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var audioManager: AudioManager? = null

    @Volatile
    private var callbackRegistered = false

    @Volatile
    private var scoActive = false

    @Volatile
    private var commDeviceActive = false

    @Volatile
    private var pausedForCall = false

    private val trackedTracksLock = Any()
    private val trackedTracks = mutableListOf<WeakReference<AudioTrack>>()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshAndApply()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshAndApply()
        }
    }

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        val mgr = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return

        if (appContext == null) {
            appContext = ctx
            audioManager = mgr
            loadPreferences(ctx)
        }

        if (!callbackRegistered) {
            synchronized(this) {
                if (!callbackRegistered) {
                    try {
                        mgr.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
                        callbackRegistered = true
                    } catch (e: Exception) {
                        Log.w(TAG, "Unable to register AudioDeviceCallback", e)
                    }
                }
            }
        }
        refreshAndApply()
    }

    fun setOutputRoute(context: Context, route: AudioOutputRoute) {
        initialize(context)
        val ctx = context.applicationContext
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ROUTE, route.name)
            .apply()
        _state.update { it.copy(selectedRoute = route) }
        refreshAndApply()
    }

    fun selectBluetoothDevice(context: Context, device: AudioOutputDevice) {
        initialize(context)
        val ctx = context.applicationContext
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ROUTE, AudioOutputRoute.BLUETOOTH.name)
            .putString(KEY_PREFERRED_BT, device.stableKey)
            .apply()
        _state.update {
            it.copy(
                selectedRoute = AudioOutputRoute.BLUETOOTH,
                preferredBluetoothKey = device.stableKey
            )
        }
        refreshAndApply()
    }

    fun refreshDevices(context: Context) {
        initialize(context)
        refreshAndApply()
    }

    /**
     * Attaches an active receiver [AudioTrack] and immediately applies the selected
     * output route. Subsequent Bluetooth connect/disconnect events re-route this
     * track live without interrupting playback.
     */
    fun attachTrack(track: AudioTrack) {
        synchronized(trackedTracksLock) {
            trackedTracks.removeAll { it.get() == null || it.get() === track }
            trackedTracks.add(WeakReference(track))
        }
        refreshAndApply()
    }

    fun detachTrack(track: AudioTrack) {
        val remaining: Int
        synchronized(trackedTracksLock) {
            trackedTracks.removeAll { it.get() == null || it.get() === track }
            remaining = trackedTracks.size
        }
        if (remaining == 0) {
            releaseLegacyScoIfNeeded()
        }
    }

    /**
     * Releases any app-held Bluetooth preferred-device or SCO/communication-device
     * lock when a cellular or VoIP call starts on this phone, allowing Android to
     * auto-switch the receiver's earbuds to Hands-Free (SCO) for the call and mic.
     */
    fun releaseForCall() {
        pausedForCall = true
        val activeTracks = synchronized(trackedTracksLock) {
            trackedTracks.removeAll { it.get() == null }
            trackedTracks.mapNotNull { it.get() }
        }
        for (track in activeTracks) {
            try {
                track.setPreferredDevice(null)
            } catch (_: Exception) {}
        }
        releaseLegacyScoIfNeeded()
    }

    /**
     * Restores preferred Bluetooth Stereo Audio (A2DP / LE Audio) routing after a
     * call ends so the earbuds automatically switch back from SCO to stereo music.
     */
    fun resumeAfterCall() {
        pausedForCall = false
        releaseLegacyScoIfNeeded()
        refreshAndApply()
    }

    private fun loadPreferences(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedRouteName = prefs.getString(KEY_ROUTE, AudioOutputRoute.AUTO.name)
        val route = AudioOutputRoute.entries.firstOrNull { it.name == savedRouteName }
            ?: AudioOutputRoute.AUTO
        val btKey = prefs.getString(KEY_PREFERRED_BT, null)
        _state.update {
            it.copy(
                selectedRoute = route,
                preferredBluetoothKey = btKey
            )
        }
    }

    private fun refreshAndApply() {
        val mgr = audioManager ?: return
        val rawInfos = try {
            mgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        } catch (e: Exception) {
            Log.w(TAG, "getDevices failed", e)
            emptyList()
        }

        val mapped = rawInfos.mapNotNull { info -> toDescriptor(info) }
        val btList = AudioOutputRouteSelector.filterBluetoothMusicDevices(mapped)

        val current = _state.value
        val selectedDescriptor = AudioOutputRouteSelector.selectDevice(
            availableDevices = mapped,
            selectedRoute = current.selectedRoute,
            preferredBluetoothKey = current.preferredBluetoothKey
        )
        val targetInfo = selectedDescriptor?.let { sel ->
            rawInfos.firstOrNull { it.id == sel.id }
        }

        _state.update {
            it.copy(
                bluetoothDevices = btList,
                activeDevice = selectedDescriptor,
                activeLabel = AudioOutputRouteSelector.formatActiveLabel(selectedDescriptor),
                isUsingBluetooth = selectedDescriptor?.isBluetooth == true
            )
        }

        val activeTracks = synchronized(trackedTracksLock) {
            trackedTracks.removeAll { it.get() == null }
            trackedTracks.mapNotNull { it.get() }
        }

        if (pausedForCall) {
            // While a call is active on this phone, never reclaim Bluetooth routing
            // so Android keeps SCO / Hands-Free exclusively for the call & mic.
            return
        }

        if (activeTracks.isNotEmpty()) {
            applySpecialBluetoothRoutingIfNeeded(mgr, targetInfo, selectedDescriptor)
        }

        for (track in activeTracks) {
            applyPreferredDevice(track, targetInfo, current.selectedRoute, selectedDescriptor)
        }
    }

    private fun applyPreferredDevice(
        track: AudioTrack,
        targetInfo: AudioDeviceInfo?,
        route: AudioOutputRoute,
        descriptor: AudioOutputDevice?
    ) {
        try {
            // In AUTO mode without explicit device override, passing the matched
            // Bluetooth/wired device ensures earbuds aren't stuck on phone speaker;
            // passing null when nothing matches restores system default routing.
            val preferred = when (route) {
                AudioOutputRoute.BLUETOOTH -> targetInfo
                AudioOutputRoute.PHONE_SPEAKER -> targetInfo
                AudioOutputRoute.AUTO -> if (descriptor?.isBluetooth == true) targetInfo else null
            }
            track.setPreferredDevice(preferred)
        } catch (e: Exception) {
            Log.w(TAG, "setPreferredDevice failed", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun applySpecialBluetoothRoutingIfNeeded(
        mgr: AudioManager,
        targetInfo: AudioDeviceInfo?,
        descriptor: AudioOutputDevice?
    ) {
        val needsScoOnly = descriptor?.deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        if (needsScoOnly && targetInfo != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val ok = mgr.setCommunicationDevice(targetInfo)
                    commDeviceActive = ok
                } catch (e: Exception) {
                    Log.w(TAG, "setCommunicationDevice failed for SCO", e)
                }
            } else {
                try {
                    if (!mgr.isBluetoothScoOn) {
                        mgr.startBluetoothSco()
                        mgr.isBluetoothScoOn = true
                        scoActive = true
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "startBluetoothSco failed", e)
                }
            }
        } else {
            releaseLegacyScoIfNeeded()
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseLegacyScoIfNeeded() {
        val mgr = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (commDeviceActive) {
                try {
                    mgr.clearCommunicationDevice()
                } catch (_: Exception) {}
                commDeviceActive = false
            }
        } else if (scoActive) {
            try {
                mgr.isBluetoothScoOn = false
                mgr.stopBluetoothSco()
            } catch (_: Exception) {}
            scoActive = false
        }
    }

    private fun toDescriptor(info: AudioDeviceInfo): AudioOutputDevice? {
        val type = info.type
        val isA2dp = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        val isSco = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        val isBleHeadset = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            type == AudioDeviceInfo.TYPE_BLE_HEADSET
        val isBleSpeaker = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER
        val isBluetooth = isA2dp || isSco || isBleHeadset || isBleSpeaker
        val isSpeaker = type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        val isWired = type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET

        if (!isBluetooth && !isSpeaker && !isWired) return null

        val typeLabel = when {
            isA2dp -> "Bluetooth Audio"
            isBleHeadset -> "LE Audio Headset"
            isBleSpeaker -> "LE Audio Speaker"
            isSco -> "Bluetooth Hands-Free"
            isSpeaker -> "Phone Speaker"
            isWired -> "Wired Headset"
            else -> "Audio Output"
        }

        val rawName = try {
            info.productName?.toString()?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
        val cleanName = when {
            isSpeaker -> "Phone Speaker"
            rawName.isNotBlank() && !rawName.equals(Build.MODEL, ignoreCase = true) -> rawName
            isWired -> "Wired Headset"
            else -> typeLabel
        }
        val address = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.address.orEmpty() else ""
        } catch (_: Exception) {
            ""
        }

        return AudioOutputDevice(
            id = info.id,
            name = cleanName,
            address = address,
            deviceType = type,
            typeLabel = typeLabel,
            isBluetooth = isBluetooth,
            isSpeaker = isSpeaker,
            isWiredHeadset = isWired,
            isScoOrBleHeadset = isSco || isBleHeadset
        )
    }
}
