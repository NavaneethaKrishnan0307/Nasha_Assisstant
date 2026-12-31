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
import android.media.AudioTrack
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
    @Volatile
    private var activeAudioTrack: AudioTrack? = null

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
        bypassPolicy: Boolean = false,
        forwardToBot: Boolean = true
    ): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val allowed = bypassPolicy || shouldDeliver(prefs, category, urgent = urgent)
        if (!allowed) return false

        val catKey = categoryWireKey(category)
        val (toneName, customToneId) = if (catKey.isNotEmpty()) {
            getCategoryTone(prefs, catKey)
        } else {
            (prefs.getString("notification_tone_name", "LoveBot Chime") ?: "LoveBot Chime") to
                (prefs.getString("notification_custom_tone_id", "") ?: "")
        }
        val toneUri = if (customToneId.isNotBlank()) "" else (prefs.getString("notification_tone_uri", "") ?: "")
        val toneVolume = prefs.getFloat("notification_tone_volume", 0.85f).coerceIn(0f, 1f)
        val isSilent = toneName.equals("Silent", ignoreCase = true) || toneVolume <= 0.01f

        // Forward EVERY allowed notification to the ESP32-S3 bot speaker unless the caller
        // already triggered the bot (e.g., ESP32-originated reminder_fired or Test button).
        if (forwardToBot && !isSilent) {
            com.lovebot.connect.service.NashaRelayService.sendNotificationAlert(
                title = title,
                body = body,
                urgent = urgent,
                category = catKey
            )
        }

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

        val useCustomBuiltInSynth = !isSilent && (toneUri.isBlank() || customToneId.isNotBlank())

        val builder = NotificationCompat.Builder(context, category.channelId)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setPriority(priority)
            // Silence the channel's default sound when we play the matching built-in chime directly
            // so the user hears one crisp chime instead of two overlapping tones.
            .setSilent(isSilent || useCustomBuiltInSynth)

        if (toneUri.isNotBlank() && !isSilent) {
            runCatching { builder.setSound(Uri.parse(toneUri)) }
        }

        nm.notify(notificationId, builder.build())

        if (useCustomBuiltInSynth) {
            playTone(context, toneName, "", toneVolume, customToneId = customToneId)
        }
        return true
    }

    @Synchronized
    fun playTone(
        context: Context,
        presetName: String,
        uriStr: String,
        volume01: Float,
        customToneId: String = ""
    ) {
        stopTone()
        val clampedVol = volume01.coerceIn(0f, 1f)
        if (presetName.equals("Silent", ignoreCase = true) || clampedVol <= 0.01f) return

        // If a custom SD tone is cached locally, play the exact 24 kHz clip on the phone too.
        // Push unscaled PCM and control gain via AudioTrack.setVolume so slider drags adjust live!
        val cachedPcm = if (customToneId.isNotBlank()) CustomToneManager.loadCachedPcm(context, customToneId) else null
        if (cachedPcm != null && cachedPcm.size >= 2) {
            val track = NotificationToneSynth.createNotificationAudioTrack(cachedPcm.size)
            if (track != null) {
                activeAudioTrack = track
                runCatching { track.setVolume(clampedVol) }
                val played = runCatching {
                    track.write(cachedPcm, 0, cachedPcm.size)
                    track.play()
                    true
                }.getOrDefault(false)
                if (played) {
                    val durationMs = (cachedPcm.size.toLong() * 1000L) / (NotificationToneSynth.SAMPLE_RATE_HZ * 2L)
                    Thread {
                        try {
                            Thread.sleep(durationMs + 150L)
                        } catch (_: InterruptedException) {
                        } finally {
                            synchronized(this) {
                                if (activeAudioTrack === track) {
                                    runCatching {
                                        track.stop()
                                        track.release()
                                    }
                                    activeAudioTrack = null
                                }
                            }
                        }
                    }.apply { isDaemon = true }.start()
                    return
                } else {
                    runCatching { track.release() }
                    activeAudioTrack = null
                }
            }
        }

        // Use the exact same synthesized 24 kHz chime played on the ESP32-S3 speaker.
        if (uriStr.isBlank() && presetName in NotificationToneSynth.BUILT_IN_PRESETS) {
            val pcm = NotificationToneSynth.synthesizePcm24kLe(presetName, clampedVol)
            if (pcm.isEmpty()) return
            val track = NotificationToneSynth.createNotificationAudioTrack(pcm.size)
            if (track != null) {
                activeAudioTrack = track
                val played = runCatching {
                    track.write(pcm, 0, pcm.size)
                    track.play()
                    true
                }.getOrDefault(false)
                if (played) {
                    val durationMs = (pcm.size.toLong() * 1000L) / (NotificationToneSynth.SAMPLE_RATE_HZ * 2L)
                    Thread {
                        try {
                            Thread.sleep(durationMs + 150L)
                        } catch (_: InterruptedException) {
                        } finally {
                            synchronized(this) {
                                if (activeAudioTrack === track) {
                                    runCatching {
                                        track.stop()
                                        track.release()
                                    }
                                    activeAudioTrack = null
                                }
                            }
                        }
                    }.apply { isDaemon = true }.start()
                    return
                } else {
                    runCatching { track.release() }
                    activeAudioTrack = null
                }
            }
        }

        val vol = (clampedVol * 100f).toInt().coerceIn(5, 100)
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
    fun setActiveToneVolume(volume01: Float) {
        val v = volume01.coerceIn(0f, 1f)
        runCatching { activeAudioTrack?.setVolume(v) }
    }

    @Synchronized
    fun stopTone() {
        runCatching { activeRingtone?.stop() }
        activeRingtone = null
        runCatching {
            activeAudioTrack?.pause()
            activeAudioTrack?.flush()
            activeAudioTrack?.stop()
            activeAudioTrack?.release()
        }
        activeAudioTrack = null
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

    const val CAT_REMINDER = "reminder"
    const val CAT_WHATSAPP = "whatsapp"
    const val CAT_MISSED_CALL = "missed_call"
    const val CAT_BATTERY = "battery"

    fun categoryWireKey(category: NotificationCategory): String = when (category) {
        NotificationCategory.REMINDER -> CAT_REMINDER
        NotificationCategory.BATTERY -> CAT_BATTERY
        else -> ""
    }

    fun getCategoryTone(prefs: SharedPreferences, categoryKey: String): Pair<String, String> {
        val globalName = prefs.getString("notification_tone_name", "LoveBot Chime") ?: "LoveBot Chime"
        val globalCustom = prefs.getString("notification_custom_tone_id", "") ?: ""
        if (categoryKey.isBlank()) return globalName to globalCustom
        val nameKey = "tone_${categoryKey}_name"
        val customKey = "tone_${categoryKey}_custom_id"
        val name = prefs.getString(nameKey, null)
        val custom = prefs.getString(customKey, null)
        return if (!name.isNullOrBlank() || !custom.isNullOrBlank()) {
            (name ?: globalName) to (custom ?: "")
        } else {
            globalName to globalCustom
        }
    }

    fun setCategoryTone(
        prefs: SharedPreferences,
        categoryKey: String,
        toneName: String,
        customToneId: String
    ) {
        if (categoryKey.isBlank()) return
        prefs.edit()
            .putString("tone_${categoryKey}_name", toneName)
            .putString("tone_${categoryKey}_custom_id", customToneId)
            .apply()
    }

    fun clearCustomToneReferences(prefs: SharedPreferences, deletedId: String) {
        if (deletedId.isBlank()) return
        val ed = prefs.edit()
        if (prefs.getString("notification_custom_tone_id", "") == deletedId) {
            ed.putString("notification_tone_name", "LoveBot Chime")
                .putString("notification_tone_uri", "")
                .putString("notification_custom_tone_id", "")
        }
        listOf(CAT_REMINDER, CAT_WHATSAPP, CAT_MISSED_CALL, CAT_BATTERY).forEach { cat ->
            if (prefs.getString("tone_${cat}_custom_id", "") == deletedId) {
                ed.putString("tone_${cat}_name", "LoveBot Chime")
                    .putString("tone_${cat}_custom_id", "")
            }
        }
        ed.apply()
    }

    fun buildEsp32SyncMap(prefs: SharedPreferences): Map<String, Any?> {
        fun catMap(cat: String): Map<String, String> {
            val (t, cid) = getCategoryTone(prefs, cat)
            return mapOf("tonePreset" to t, "customToneId" to cid)
        }
        return mapOf(
            "enabled" to prefs.getBoolean("notifications_enabled", true),
            "tonePreset" to (prefs.getString("notification_tone_name", "LoveBot Chime") ?: "LoveBot Chime"),
            "customToneId" to (prefs.getString("notification_custom_tone_id", "") ?: ""),
            "volume" to (prefs.getFloat("notification_tone_volume", 0.85f) * 100f).toInt().coerceIn(0, 100),
            "greetingAlerts" to prefs.getBoolean("greeting_alerts", true),
            "reminderAlerts" to prefs.getBoolean("reminder_alerts", true),
            "loveNotesAlerts" to prefs.getBoolean("love_notes_alerts", true),
            "batteryAlerts" to prefs.getBoolean("battery_alerts", true),
            "headsUpPopup" to prefs.getBoolean("heads_up_popup", true),
            "quietHoursEnabled" to prefs.getBoolean("quiet_hours_enabled", false),
            "quietStartHour" to prefs.getInt("quiet_hours_start_hour", DEFAULT_QUIET_START_HOUR),
            "quietEndHour" to prefs.getInt("quiet_hours_end_hour", DEFAULT_QUIET_END_HOUR),
            "categoryTones" to mapOf(
                CAT_REMINDER to catMap(CAT_REMINDER),
                CAT_WHATSAPP to catMap(CAT_WHATSAPP),
                CAT_MISSED_CALL to catMap(CAT_MISSED_CALL),
                CAT_BATTERY to catMap(CAT_BATTERY)
            )
        )
    }
}
