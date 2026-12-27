package com.lovebot.connect

import android.media.AudioDeviceInfo
import com.lovebot.connect.audio.AudioOutputDevice
import com.lovebot.connect.audio.AudioOutputRoute
import com.lovebot.connect.audio.AudioOutputRouteSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioOutputRouteSelectorTest {

    private val phoneSpeaker = AudioOutputDevice(
        id = 1,
        name = "Phone Speaker",
        address = "",
        deviceType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        typeLabel = "Phone Speaker",
        isBluetooth = false,
        isSpeaker = true,
        isWiredHeadset = false,
        isScoOrBleHeadset = false
    )

    private val wiredHeadset = AudioOutputDevice(
        id = 2,
        name = "Wired Headset",
        address = "",
        deviceType = AudioDeviceInfo.TYPE_WIRED_HEADSET,
        typeLabel = "Wired Headset",
        isBluetooth = false,
        isSpeaker = false,
        isWiredHeadset = true,
        isScoOrBleHeadset = false
    )

    private val btSco = AudioOutputDevice(
        id = 3,
        name = "Buds HFP",
        address = "AA:BB:CC:DD:EE:01",
        deviceType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        typeLabel = "Bluetooth Hands-Free",
        isBluetooth = true,
        isSpeaker = false,
        isWiredHeadset = false,
        isScoOrBleHeadset = true
    )

    private val btA2dp = AudioOutputDevice(
        id = 4,
        name = "Earbuds Pro",
        address = "AA:BB:CC:DD:EE:01",
        deviceType = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        typeLabel = "Bluetooth Audio",
        isBluetooth = true,
        isSpeaker = false,
        isWiredHeadset = false,
        isScoOrBleHeadset = false
    )

    private val btSpeaker = AudioOutputDevice(
        id = 5,
        name = "Living Room BT",
        address = "AA:BB:CC:DD:EE:02",
        deviceType = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        typeLabel = "Bluetooth Audio",
        isBluetooth = true,
        isSpeaker = false,
        isWiredHeadset = false,
        isScoOrBleHeadset = false
    )

    @Test
    fun autoMode_prefersA2dpOverScoWiredAndSpeaker() {
        val devices = listOf(phoneSpeaker, wiredHeadset, btSco, btA2dp)
        val selected = AudioOutputRouteSelector.selectDevice(devices, AudioOutputRoute.AUTO)
        assertEquals(btA2dp, selected)
    }

    @Test
    fun autoMode_fallsBackToWiredThenSpeakerWhenNoBluetooth() {
        assertEquals(
            wiredHeadset,
            AudioOutputRouteSelector.selectDevice(listOf(phoneSpeaker, wiredHeadset), AudioOutputRoute.AUTO)
        )
        assertEquals(
            phoneSpeaker,
            AudioOutputRouteSelector.selectDevice(listOf(phoneSpeaker), AudioOutputRoute.AUTO)
        )
    }

    @Test
    fun bluetoothMode_honorsPreferredBluetoothDeviceKey() {
        val devices = listOf(phoneSpeaker, btA2dp, btSpeaker)
        val selected = AudioOutputRouteSelector.selectDevice(
            availableDevices = devices,
            selectedRoute = AudioOutputRoute.BLUETOOTH,
            preferredBluetoothKey = btSpeaker.stableKey
        )
        assertEquals(btSpeaker, selected)
    }

    @Test
    fun bluetoothMode_fallsBackToSpeakerWhenNoBluetoothConnected() {
        val selected = AudioOutputRouteSelector.selectDevice(
            availableDevices = listOf(phoneSpeaker),
            selectedRoute = AudioOutputRoute.BLUETOOTH
        )
        assertEquals(phoneSpeaker, selected)
    }

    @Test
    fun speakerMode_alwaysSelectsPhoneSpeakerEvenWithBluetoothConnected() {
        val devices = listOf(phoneSpeaker, btA2dp, btSpeaker)
        val selected = AudioOutputRouteSelector.selectDevice(devices, AudioOutputRoute.PHONE_SPEAKER)
        assertEquals(phoneSpeaker, selected)
    }

    @Test
    fun emptyDeviceList_returnsNullAndDefaultLabel() {
        val selected = AudioOutputRouteSelector.selectDevice(emptyList(), AudioOutputRoute.AUTO)
        assertNull(selected)
        assertEquals("System Default (Speaker)", AudioOutputRouteSelector.formatActiveLabel(null))
    }

    @Test
    fun formatActiveLabel_includesBluetoothTypeLabel() {
        assertEquals("Earbuds Pro (Bluetooth Audio)", AudioOutputRouteSelector.formatActiveLabel(btA2dp))
        assertEquals("Phone Speaker", AudioOutputRouteSelector.formatActiveLabel(phoneSpeaker))
    }

    @Test
    fun filterBluetoothMusicDevices_hidesDuplicateScoForSamePhysicalDevice() {
        val scoOnlyHeadset = AudioOutputDevice(
            id = 6,
            name = "Mono Earpiece",
            address = "11:22:33:44:55:66",
            deviceType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            typeLabel = "Bluetooth Hands-Free",
            isBluetooth = true,
            isSpeaker = false,
            isWiredHeadset = false,
            isScoOrBleHeadset = true
        )
        val result = AudioOutputRouteSelector.filterBluetoothMusicDevices(
            listOf(phoneSpeaker, btSco, btA2dp, scoOnlyHeadset)
        )
        assertEquals(listOf(btA2dp, scoOnlyHeadset), result)
    }
}
