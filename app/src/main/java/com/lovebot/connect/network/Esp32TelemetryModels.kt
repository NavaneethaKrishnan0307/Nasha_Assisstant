package com.lovebot.connect.network

import org.json.JSONObject

/**
 * Live hardware & runtime telemetry reported periodically by the ESP32-S3
 * via the `device_status` relay control message.
 */
data class Esp32DeviceTelemetry(
    val online: Boolean = false,
    val deviceId: String = "",
    val deviceName: String = "Nasha ESP32-S3",
    val fwVersion: String = "",
    val ip: String = "",
    val wifiSsid: String = "",
    val rssiDbm: Int = 0,
    val freeHeapBytes: Long = 0L,
    val freePsramBytes: Long = 0L,
    val uptimeSec: Long = 0L,
    val volume: Int = 80,
    val brightness: Int = 100,
    val muted: Boolean = false,
    val state: String = "idle",
    val reminderCount: Int = 0,
    val chatCount: Int = 0,
    val ttsPacketsRx: Long = 0L,
    val ttsPacketsDropped: Long = 0L,
    val ttsUnderruns: Long = 0L,
    val timeSynced: Boolean = false,
    val batteryPct: Int? = null,
    val lastUpdatedMs: Long = 0L
) {
    companion object {
        fun fromJson(json: JSONObject, nowMs: Long = System.currentTimeMillis()): Esp32DeviceTelemetry {
            return Esp32DeviceTelemetry(
                online = true,
                deviceId = json.optString("deviceId", ""),
                deviceName = json.optString("deviceName", "Nasha ESP32-S3"),
                fwVersion = json.optString("fwVersion", ""),
                ip = json.optString("ip", ""),
                wifiSsid = json.optString("wifiSsid", ""),
                rssiDbm = json.optInt("rssiDbm", 0),
                freeHeapBytes = json.optLong("freeHeapBytes", 0L),
                freePsramBytes = json.optLong("freePsramBytes", 0L),
                uptimeSec = json.optLong("uptimeSec", 0L),
                volume = json.optInt("volume", 80).coerceIn(0, 100),
                brightness = json.optInt("brightness", 100).coerceIn(0, 100),
                muted = json.optBoolean("muted", false),
                state = json.optString("state", "idle"),
                reminderCount = json.optInt("reminderCount", 0),
                chatCount = json.optInt("chatCount", 0),
                ttsPacketsRx = json.optLong("ttsPacketsRx", 0L),
                ttsPacketsDropped = json.optLong("ttsPacketsDropped", 0L),
                ttsUnderruns = json.optLong("ttsUnderruns", 0L),
                timeSynced = json.optBoolean("timeSynced", false),
                batteryPct = if (json.has("batteryPct") && !json.isNull("batteryPct")) {
                    json.optInt("batteryPct", -1).takeIf { it in 0..100 }
                } else {
                    null
                },
                lastUpdatedMs = nowMs
            )
        }
    }
}
