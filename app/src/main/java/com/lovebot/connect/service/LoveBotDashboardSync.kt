package com.lovebot.connect.service

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.provider.CallLog
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.lovebot.connect.notifications.InAppNotificationCenter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import kotlin.math.floor

/**
 * Live telemetry, environment (Open-Meteo, no API key), planner sync, Find Phone,
 * Spotify media key dispatch, and 320x240 LAN media upload for the LoveBot 2.4" TFT.
 */
object LoveBotDashboardSync {
    private const val TAG = "LoveBotDashSync"
    private const val PREFS = "lovebot_planner_prefs"

    fun buildPhoneStatus(context: Context): Map<String, Any?> {
        val bm = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bm?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bm?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = bm?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val btConnected = runCatching {
            val btm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = btm?.adapter
            val hasPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
            hasPerm && adapter != null && adapter.isEnabled && adapter.bondedDevices.isNotEmpty()
        }.getOrDefault(false)

        val net = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            when {
                caps == null -> "OFFLINE"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELL"
                else -> "ONLINE"
            }
        }.getOrDefault("UNKNOWN")

        return mapOf(
            "batteryPct" to pct,
            "charging" to charging,
            "btConnected" to btConnected,
            "network" to net
        )
    }

    @SuppressLint("MissingPermission")
    suspend fun fetchOpenMeteoEnv(context: Context): Map<String, Any?>? = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var lat = prefs.getString("lat", null)?.toDoubleOrNull()
        var lon = prefs.getString("lon", null)?.toDoubleOrNull()
        var city = prefs.getString("city", "") ?: ""

        if (lat == null || lon == null) {
            val hasLoc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (hasLoc) {
                val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                val loc = lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                    ?: lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                if (loc != null) {
                    lat = loc.latitude
                    lon = loc.longitude
                }
            }
        }
        // Fallback: approximate Chennai / IST if user hasn't set coords yet (city clearly labeled)
        val useLat = lat ?: 13.0827
        val useLon = lon ?: 80.2707
        if (city.isBlank()) city = if (lat != null) "LOCAL" else "SET LOC"

        return@withContext runCatching {
            val wUrl = "https://api.open-meteo.com/v1/forecast?latitude=$useLat&longitude=$useLon" +
                "&current=temperature_2m,relative_humidity_2m,uv_index&daily=sunrise,sunset&timezone=auto&forecast_days=1"
            val wJson = JSONObject(httpGet(wUrl))
            val cur = wJson.optJSONObject("current")
            val daily = wJson.optJSONObject("daily")
            val sunriseRaw = daily?.optJSONArray("sunrise")?.optString(0, "") ?: ""
            val sunsetRaw = daily?.optJSONArray("sunset")?.optString(0, "") ?: ""
            val sr = sunriseRaw.substringAfter('T', "--").take(5)
            val ss = sunsetRaw.substringAfter('T', "--").take(5)

            var aqi = -1
            runCatching {
                val aUrl = "https://air-quality-api.open-meteo.com/v1/air-quality?latitude=$useLat&longitude=$useLon&current=us_aqi"
                val aJson = JSONObject(httpGet(aUrl))
                aqi = aJson.optJSONObject("current")?.optInt("us_aqi", -1) ?: -1
            }

            mapOf(
                "tempC" to (cur?.optDouble("temperature_2m", 0.0) ?: 0.0),
                "humidityPct" to (cur?.optInt("relative_humidity_2m", -1) ?: -1),
                "uvIndex" to (cur?.optDouble("uv_index", -1.0) ?: -1.0),
                "aqi" to aqi,
                "sunrise" to sr,
                "sunset" to ss,
                "moonPhase" to computeMoonPhase(),
                "city" to city
            )
        }.onFailure {
            Log.w(TAG, "Open-Meteo fetch failed: ${it.message}")
        }.getOrNull()
    }

    fun buildPlannerSync(context: Context): Map<String, Any?> {
        InAppNotificationCenter.ensureLoaded(context)
        val cmSettings = com.lovebot.connect.assistant.control.ControlManagerRepository
            .getInstance(context)
            .getSettings()

        val alerts = JSONArray()
        InAppNotificationCenter.items.value.forEach { n ->
            if (alerts.length() >= 12) return@forEach
            val isMissed = n.title.startsWith("Missed Call", ignoreCase = true)
            val isWa = n.title.startsWith("WhatsApp", ignoreCase = true)
            val allowed = when {
                isMissed -> {
                    val who = n.title.substringAfter(':', "").trim()
                    com.lovebot.connect.assistant.control.EspNotificationFilter.evaluate(
                        settings = cmSettings,
                        category = com.lovebot.connect.assistant.control.EspAlertCategory.MISSED_CALL,
                        senderName = who,
                        phoneNumber = who.takeIf { s -> s.count { it.isDigit() } >= 7 }
                    ).allowed
                }
                isWa -> {
                    val who = n.title.substringAfter(':', "").trim()
                    com.lovebot.connect.assistant.control.EspNotificationFilter.evaluate(
                        settings = cmSettings,
                        category = com.lovebot.connect.assistant.control.EspAlertCategory.WHATSAPP,
                        senderName = who,
                        phoneNumber = who.takeIf { s -> s.count { it.isDigit() } >= 7 }
                    ).allowed
                }
                else -> true
            }
            if (allowed) {
                alerts.put(JSONObject().put("title", n.title.take(36)).put("sub", n.message.take(44)))
            }
        }

        val missed = JSONArray()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
            runCatching {
                val proj = arrayOf(CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER, CallLog.Calls.DATE)
                val sel = "${CallLog.Calls.TYPE}=?"
                context.contentResolver.query(
                    CallLog.Calls.CONTENT_URI, proj, sel,
                    arrayOf(CallLog.Calls.MISSED_TYPE.toString()),
                    "${CallLog.Calls.DATE} DESC"
                )?.use { cur ->
                    var count = 0
                    while (cur.moveToNext() && count < 10) {
                        val rawName = cur.getString(0)?.trim().orEmpty()
                        val rawNum = cur.getString(1)?.trim().orEmpty()
                        val decision = com.lovebot.connect.assistant.control.EspNotificationFilter.evaluate(
                            settings = cmSettings,
                            category = com.lovebot.connect.assistant.control.EspAlertCategory.MISSED_CALL,
                            senderName = rawName.ifBlank { null },
                            phoneNumber = rawNum.ifBlank { null }
                        )
                        if (!decision.allowed) continue
                        val display = rawName.ifBlank { rawNum.ifBlank { decision.matchedContact?.name ?: "Unknown" } }
                        missed.put(JSONObject().put("title", display.take(28)).put("sub", "Missed call"))
                        count++
                    }
                }
            }
        }

        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        fun loadArr(key: String): JSONArray = runCatching { JSONArray(p.getString(key, "[]")) }.getOrDefault(JSONArray())

        return mapOf(
            "alerts" to alerts,
            "missedCalls" to missed,
            "birthdays" to loadArr("birthdays"),
            "anniversaries" to loadArr("anniversaries"),
            "notes" to loadArr("notes"),
            "todos" to loadArr("todos")
        )
    }

    suspend fun ringFindPhone(context: Context) {
        Log.i(TAG, "Find Phone triggered — ringing alarm for 10 seconds")
        InAppNotificationCenter.post(context, "Find Phone", "LoveBot is ringing your phone!", urgent = true)
        withContext(Dispatchers.IO) {
            runCatching {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                val ring = RingtoneManager.getRingtone(context, uri)
                if (ring != null) {
                    ring.audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        ring.isLooping = true
                    }
                    ring.play()
                    delay(10_000L)
                    ring.stop()
                } else {
                    Log.w(TAG, "No default alarm/ringtone found for Find Phone")
                }
            }.onFailure {
                Log.w(TAG, "Find Phone ring failed: ${it.message}")
            }
        }
    }

    fun dispatchMediaKey(context: Context, action: String) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val now = System.currentTimeMillis()
        if (action == "stop") {
            // Pause cleanly (keep MediaProjection capture on standby so Play resumes instantly on both LAN & Relay!)
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            return
        }
        val code = when (action) {
            "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            else -> return
        }
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }

    /**
     * Produces a crisp 118x118 ARGB_8888 square shared by both LAN and Cloud Relay:
     * - Copies HARDWARE bitmaps safely to software ARGB_8888
     * - Auto-trims solid near-black letterbox bars (e.g. YouTube 480x360 hqdefault frames)
     * - Center-crops to exact 1:1 and scales smoothly with bilinear filtering
     */
    fun cropPerfectSquare118(raw: Bitmap?): Bitmap? {
        if (raw == null || raw.width <= 0 || raw.height <= 0) return null
        return runCatching {
            val soft = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                raw.config == Bitmap.Config.HARDWARE
            ) {
                raw.copy(Bitmap.Config.ARGB_8888, false) ?: return@runCatching null
            } else if (raw.config != Bitmap.Config.ARGB_8888) {
                raw.copy(Bitmap.Config.ARGB_8888, false) ?: raw
            } else {
                raw
            }
            val w = soft.width
            val h = soft.height
            val px = IntArray(w * h)
            soft.getPixels(px, 0, w, 0, 0, w, h)

            fun rowAvgLuma(y: Int): Int {
                var sum = 0L
                val step = maxOf(1, w / 48)
                var cnt = 0
                var x = 0
                val off = y * w
                while (x < w) {
                    val c = px[off + x]
                    sum += (((c shr 16) and 0xFF) * 3 + ((c shr 8) and 0xFF) * 6 + (c and 0xFF)) / 10
                    cnt++
                    x += step
                }
                return if (cnt == 0) 255 else (sum / cnt).toInt()
            }

            fun colAvgLuma(x: Int): Int {
                var sum = 0L
                val step = maxOf(1, h / 48)
                var cnt = 0
                var y = 0
                while (y < h) {
                    val c = px[y * w + x]
                    sum += (((c shr 16) and 0xFF) * 3 + ((c shr 8) and 0xFF) * 6 + (c and 0xFF)) / 10
                    cnt++
                    y += step
                }
                return if (cnt == 0) 255 else (sum / cnt).toInt()
            }

            var top = 0
            val maxTrimY = h / 4
            while (top < maxTrimY && rowAvgLuma(top) < 14) top++
            var bot = h - 1
            while (bot > h - 1 - maxTrimY && rowAvgLuma(bot) < 14) bot--
            var left = 0
            val maxTrimX = w / 4
            while (left < maxTrimX && colAvgLuma(left) < 14) left++
            var right = w - 1
            while (right > w - 1 - maxTrimX && colAvgLuma(right) < 14) right--

            val cw = (right - left + 1).coerceAtLeast(minOf(w, 16))
            val ch = (bot - top + 1).coerceAtLeast(minOf(h, 16))
            val trimmed = Bitmap.createBitmap(soft, left, top, cw, ch)

            // Fit the FULL image inside 118x118 (contain mode, NEVER cut off wide 16:9 YouTube text/art!)
            val out = Bitmap.createBitmap(118, 118, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(out)
            // Soft edge-matched background color derived from trimmed corner/edge averages
            var rSum = 0L; var gSum = 0L; var bSum = 0L; var cCnt = 0
            val sampleStep = maxOf(1, cw / 16)
            var sx = 0
            while (sx < cw) {
                val cTop = trimmed.getPixel(sx, 0)
                val cBot = trimmed.getPixel(sx, ch - 1)
                rSum += ((cTop shr 16) and 0xFF) + ((cBot shr 16) and 0xFF)
                gSum += ((cTop shr 8) and 0xFF) + ((cBot shr 8) and 0xFF)
                bSum += (cTop and 0xFF) + (cBot and 0xFF)
                cCnt += 2
                sx += sampleStep
            }
            val bgR = if (cCnt > 0) ((rSum / cCnt) * 6 / 10).toInt().coerceIn(8, 90) else 16
            val bgG = if (cCnt > 0) ((gSum / cCnt) * 6 / 10).toInt().coerceIn(8, 90) else 16
            val bgB = if (cCnt > 0) ((bSum / cCnt) * 6 / 10).toInt().coerceIn(10, 100) else 24
            canvas.drawColor(android.graphics.Color.rgb(bgR, bgG, bgB))

            val scale = minOf(118f / cw.toFloat(), 118f / ch.toFloat())
            val drawW = (cw * scale).toInt().coerceIn(1, 118)
            val drawH = (ch * scale).toInt().coerceIn(1, 118)
            val dstLeft = (118 - drawW) / 2
            val dstTop = (118 - drawH) / 2
            val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG)
            canvas.drawBitmap(
                trimmed,
                android.graphics.Rect(0, 0, cw, ch),
                android.graphics.Rect(dstLeft, dstTop, dstLeft + drawW, dstTop + drawH),
                paint
            )
            out
        }.getOrNull()
    }

    fun encodeAlbumArtJpegBase64(raw: Bitmap?, size: Int = 118, quality: Int = 60): String? {
        val sq = cropPerfectSquare118(raw) ?: return null
        val target = if (size == 118) sq else Bitmap.createScaledBitmap(sq, size, size, true)
        return runCatching {
            val qualities = intArrayOf(quality, 48, 38, 30)
            for (q in qualities) {
                val baos = ByteArrayOutputStream(6144)
                target.compress(Bitmap.CompressFormat.JPEG, q, baos)
                val bytes = baos.toByteArray()
                if (bytes.isNotEmpty() && bytes.size <= 8500) {
                    return@runCatching android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                }
            }
            null
        }.getOrNull()
    }

    suspend fun downloadThumbnailJpegBase64(thumbnailUrl: String): String? = withContext(Dispatchers.IO) {
        if (thumbnailUrl.isBlank()) return@withContext null
        runCatching {
            val connIn = (URL(thumbnailUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                instanceFollowRedirects = true
            }
            val bytes = connIn.inputStream.use { it.readBytes() }
            connIn.disconnect()
            val raw = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            encodeAlbumArtJpegBase64(raw, size = 118, quality = 60)
        }.getOrNull()
    }

    fun uploadAlbumArtBitmap(espIp: String, raw: Bitmap): Boolean {
        if (espIp.isBlank() || espIp == "0.0.0.0") return false
        return runCatching {
            val scaled = cropPerfectSquare118(raw) ?: return@runCatching false
            val baos = ByteArrayOutputStream(118 * 118 * 2)
            val px = IntArray(118 * 118)
            scaled.getPixels(px, 0, 118, 0, 0, 118, 118)
            for (c in px) {
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val rgb565 = ((r and 0xF8) shl 8) or ((g and 0xFC) shl 3) or (b shr 3)
                baos.write((rgb565 shr 8) and 0xFF)
                baos.write(rgb565 and 0xFF)
            }
            val conn = (URL("http://$espIp/display/art").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3000
                readTimeout = 5000
                setRequestProperty("Content-Type", "application/octet-stream")
                setFixedLengthStreamingMode(baos.size())
            }
            conn.outputStream.use { it.write(baos.toByteArray()) }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        }.getOrDefault(false)
    }

    suspend fun uploadAlbumArt(espIp: String, thumbnailUrl: String): Boolean = withContext(Dispatchers.IO) {
        if (espIp.isBlank() || espIp == "0.0.0.0" || thumbnailUrl.isBlank()) return@withContext false
        runCatching {
            val connIn = (URL(thumbnailUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 6000
            }
            val bytes = connIn.inputStream.use { it.readBytes() }
            connIn.disconnect()
            val raw = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching false
            uploadAlbumArtBitmap(espIp, raw)
        }.onFailure {
            Log.w(TAG, "Album art upload failed: ${it.message}")
        }.getOrDefault(false)
    }

    suspend fun uploadPhoto320x240(espIp: String, name: String, bmp: Bitmap): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val scaled = Bitmap.createScaledBitmap(bmp, 320, 240, true)
            val baos = ByteArrayOutputStream(320 * 240 * 2)
            val px = IntArray(320 * 240)
            scaled.getPixels(px, 0, 320, 0, 0, 320, 240)
            for (c in px) {
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val rgb565 = ((r and 0xF8) shl 8) or ((g and 0xFC) shl 3) or (b shr 3)
                baos.write((rgb565 shr 8) and 0xFF)
                baos.write(rgb565 and 0xFF)
            }
            val stem = name.substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9_-]"), "_").take(28).ifBlank { "photo" }
            val safeName = "$stem.rgb565"
            val conn = (URL("http://$espIp/media/upload?kind=photo&name=$safeName").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 15000
                setRequestProperty("Content-Type", "application/octet-stream")
                setFixedLengthStreamingMode(baos.size())
            }
            conn.outputStream.use { it.write(baos.toByteArray()) }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        }.getOrDefault(false)
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 6000
        }
        return try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun computeMoonPhase(): String {
        val cal = Calendar.getInstance()
        val y = cal.get(Calendar.YEAR)
        val m = cal.get(Calendar.MONTH) + 1
        val d = cal.get(Calendar.DAY_OF_MONTH)
        val c = if (m < 3) y - 1 else y
        val e = if (m < 3) m + 12 else m
        val jd = floor(365.25 * (c + 4716)) + floor(30.6001 * (e + 1)) + d - 1524.5
        val age = ((jd - 2451550.1) % 29.53058867 + 29.53058867) % 29.53058867
        return when {
            age < 1.8 -> "NEW MOON"
            age < 5.5 -> "WAX CRESC"
            age < 9.2 -> "1ST QTR"
            age < 12.9 -> "WAX GIBB"
            age < 16.6 -> "FULL MOON"
            age < 20.3 -> "WAN GIBB"
            age < 24.0 -> "3RD QTR"
            age < 27.7 -> "WAN CRESC"
            else -> "NEW MOON"
        }
    }
}
