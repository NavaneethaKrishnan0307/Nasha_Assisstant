package com.lovebot.connect.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.lovebot.connect.MainActivity
import java.util.Calendar

enum class NotificationCategory(val channelId: String, val channelName: String, val prefKey: String) {
    REMINDER("lovebot_reminders", "Reminders & Alarms", "reminder_alerts"),
    GREETING("lovebot_greetings", "Greetings & Morning Alerts", "greeting_alerts"),
    LOVE_NOTE("lovebot_love_notes", "Love Notes & Surprises", "love_notes_alerts"),
    BATTERY("lovebot_status", "Battery & Hardware Status", "battery_alerts"),
    GENERAL("lovebot_general", "LoveBot Alerts", "notifications_enabled")
}

/**
 * Centralized notification & preset-tone manager that:
 *  - Respects master toggle, category toggles, quiet hours, volume, and custom tone URI.
 *  - Creates proper Android O+ notification channels.
 *  - Reuses and properly releases ToneGenerator (preventing native resource leaks).
 *  - Builds compact JSON payloads for syncing preferences to the ESP32-S3 bot.
 */
object LoveBotNotificationManager {
    private const val PREFS_NAME = "lovebot_preferences"
    private const val DEFAULT_QUIET_START_HOUR = 22
    private const val DEFAULT_QUIET_END_HOUR = 7

    @Volatile
    private var activeToneGenerator: ToneGenerator? = null
    @Volatile
    private var activeRingtone: Ringtone? = null

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val defaultSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        NotificationCategory.entries.forEach { cat ->
            val importance = if (cat == NotificationCategory.REMINDER) {
                NotificationManager.IMPORTANCE_HIGH
            } else {
                NotificationManager.IMPORTANCE_DEFAULT
            }
            val ch = NotificationChannel(cat.channelId, cat.channelName, importance).apply {
                enableVibration(cat == NotificationCategory.REMINDER)
                setSound(defaultSound, audioAttrs)
            }
            nm.createNotificationChannel(ch)
        }
    }

    fun hasPostNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isInQuietHours(
        prefs: SharedPreferences,
        hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    ): Boolean {
        if (!prefs.getBoolean("quiet_hours_enabled", false)) return false
        val start = prefs.getInt("quiet_hours_start_hour", DEFAULT_QUIET_START_HOUR).coerceIn(0, 23)
        val end = prefs.getInt("quiet_hours_end_hour", DEFAULT_QUIET_END_HOUR).coerceIn(0, 23)
        return if (start <= end) {
            hourOfDay in start until end
        } else {
            hourOfDay >= start || hourOfDay < end
        }
    }

    fun shouldDeliver(
        prefs: SharedPreferences,
        category: NotificationCategory,
        urgent: Boolean = false,
        hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    ): Boolean {
        if (!prefs.getBoolean("notifications_enabled", true)) return false
        if (category != NotificationCategory.GENERAL && !prefs.getBoolean(category.prefKey, true)) {
            return false
        }
        if (!urgent && isInQuietHours(prefs, hourOfDay)) return false
        return true
    }

    fun showNotification(
        context: Context,
        title: String,
        body: String,
        category: NotificationCategory = NotificationCategory.GENERAL,
        notificationId: Int = (System.currentTimeMillis() and 0x7FFFFFFF).toInt(),
        urgent: Boolean = category == NotificationCategory.REMINDER,
        bypassPolicy: Boolean = false
    ): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!bypassPolicy && !shouldDeliver(prefs, category, urgent = urgent)) return false
        if (!hasPostNotificationPermission(context)) return false

        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        val headsUp = prefs.getBoolean("heads_up_popup", true)
        val priority = when {
            category == NotificationCategory.REMINDER || (headsUp && urgent) -> NotificationCompat.PRIORITY_HIGH
            headsUp -> NotificationCompat.PRIORITY_DEFAULT
            else -> NotificationCompat.PRIORITY_LOW
        }

        val openIntent = PendingIntent.getActivity(
            context,
            notificationId,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val toneName = prefs.getString("notification_tone_name", "LoveBot Chime") ?: "LoveBot Chime"
        val toneUri = prefs.getString("notification_tone_uri", "") ?: ""
        val toneVolume = prefs.getFloat("notification_tone_volume", 0.85f).coerceIn(0f, 1f)

        val builder = NotificationCompat.Builder(context, category.channelId)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setPriority(priority)
            .setSilent(toneName.equals("Silent", ignoreCase = true) || toneVolume <= 0.01f)

        if (toneUri.isNotBlank() && !toneName.equals("Silent", ignoreCase = true)) {
            runCatching { builder.setSound(Uri.parse(toneUri)) }
        }

        nm.notify(notificationId, builder.build())

        if (toneUri.isBlank() && !toneName.equals("Silent", ignoreCase = true) && toneVolume > 0.01f) {
            playTone(context, toneName, "", toneVolume)
        }
        return true
    }

    @Synchronized
    fun playTone(context: Context, presetName: String, uriStr: String, volume01: Float) {
        stopTone()
        val vol = (volume01 * 100f).toInt().coerceIn(5, 100)
        if (presetName.equals("Silent", ignoreCase = true)) return

        val toneType = presetToneCode(presetName)
        if (toneType != null && uriStr.isBlank()) {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, vol)
                activeToneGenerator = tg
                tg.startTone(toneType, 320)
            } catch (_: Exception) {
                stopTone()
            }
            return
        }

        try {
            val uri = if (uriStr.isNotBlank()) {
                Uri.parse(uriStr)
            } else {
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            }
            val rt = RingtoneManager.getRingtone(context, uri)
            activeRingtone = rt
            rt?.play()
        } catch (_: Exception) {
            stopTone()
        }
    }

    @Synchronized
    fun stopTone() {
        runCatching { activeRingtone?.stop() }
        activeRingtone = null
        runCatching {
            activeToneGenerator?.stopTone()
            activeToneGenerator?.release()
        }
        activeToneGenerator = null
    }

    fun presetToneCode(name: String): Int? = when (name) {
        "LoveBot Chime" -> ToneGenerator.TONE_PROP_PROMPT
        "Sweet Bells" -> ToneGenerator.TONE_PROP_BEEP2
        "Cyber Bubble" -> ToneGenerator.TONE_CDMA_KEYPAD_VOLUME_KEY_LITE
        "Heartbeat Ping" -> ToneGenerator.TONE_PROP_BEEP
        "Gentle Whistle" -> ToneGenerator.TONE_CDMA_ALERT_NETWORK_LITE
        "Cosmic Pulse" -> ToneGenerator.TONE_PROP_ACK
        else -> null
    }

    fun buildEsp32SyncMap(prefs: SharedPreferences): Map<String, Any?> = mapOf(
        "enabled" to prefs.getBoolean("notifications_enabled", true),
        "tonePreset" to (prefs.getString("notification_tone_name", "LoveBot Chime") ?: "LoveBot Chime"),
        "volume" to (prefs.getFloat("notification_tone_volume", 0.85f) * 100f).toInt().coerceIn(0, 100),
        "greetingAlerts" to prefs.getBoolean("greeting_alerts", true),
        "reminderAlerts" to prefs.getBoolean("reminder_alerts", true),
        "loveNotesAlerts" to prefs.getBoolean("love_notes_alerts", true),
        "batteryAlerts" to prefs.getBoolean("battery_alerts", true),
        "headsUpPopup" to prefs.getBoolean("heads_up_popup", true),
        "quietHoursEnabled" to prefs.getBoolean("quiet_hours_enabled", false),
        "quietStartHour" to prefs.getInt("quiet_hours_start_hour", DEFAULT_QUIET_START_HOUR),
        "quietEndHour" to prefs.getInt("quiet_hours_end_hour", DEFAULT_QUIET_END_HOUR)
    )
}
