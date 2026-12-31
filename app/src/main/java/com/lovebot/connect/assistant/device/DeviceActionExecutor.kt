package com.lovebot.connect.assistant.device

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.app.SearchManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.lovebot.connect.audio.UniversalAudioCaptureManager
import com.lovebot.connect.notifications.LoveBotNotificationManager
import com.lovebot.connect.notifications.NotificationCategory
import com.lovebot.connect.reminders.ReminderRepository
import com.lovebot.connect.reminders.formatDisplayTime
import com.lovebot.connect.reminders.formatTodayDate
import com.lovebot.connect.reminders.normalizeReminderDate
import com.lovebot.connect.reminders.parseTimeToHourMinute
import com.lovebot.connect.service.NashaRelayService
import com.lovebot.connect.assistant.control.AndroidWhatsAppMessageSender
import com.lovebot.connect.assistant.control.ControlManagerRepository
import com.lovebot.connect.assistant.control.RecipientPermissionDecision
import com.lovebot.connect.assistant.control.WhatsAppMessageSender
import com.lovebot.connect.assistant.control.WhatsAppSendResult
import com.lovebot.connect.assistant.model.DeviceActionCommand
import java.util.Calendar
import java.util.Locale

sealed interface DeviceActionExecutionResult {
    data class Executed(val spokenFeedback: String? = null) : DeviceActionExecutionResult
    data class NeedsContactsPermission(val action: DeviceActionCommand) : DeviceActionExecutionResult
    data class Failed(val reason: String) : DeviceActionExecutionResult
}

fun interface DeviceActionExecutor {
    fun execute(action: DeviceActionCommand): DeviceActionExecutionResult
}

object NoOpDeviceActionExecutor : DeviceActionExecutor {
    override fun execute(action: DeviceActionCommand): DeviceActionExecutionResult =
        DeviceActionExecutionResult.Executed()
}

class AndroidDeviceActionExecutor(
    private val context: Context,
    private val controlManager: ControlManagerRepository = ControlManagerRepository.getInstance(context),
    private val whatsAppSender: WhatsAppMessageSender = AndroidWhatsAppMessageSender(context)
) : DeviceActionExecutor {

    private var isTorchOn: Boolean = false
    private var torchCallbackRegistered: Boolean = false

    override fun execute(action: DeviceActionCommand): DeviceActionExecutionResult {
        return when (action.type.lowercase(Locale.US)) {
            "set_alarm" -> executeSetAlarm(action)
            "set_timer" -> executeSetTimer(action)
            "make_call" -> executeMakeCall(action)
            "send_sms" -> executeSendSms(action)
            "send_whatsapp" -> executeSendWhatsApp(action)
            "create_reminder", "set_reminder", "add_reminder", "reminder" -> executeCreateReminder(action)
            "create_calendar_event" -> executeCreateCalendarEvent(action)
            "play_spotify" -> executePlaySpotify(action)
            "play_youtube", "play_music", "play_song" -> executePlayYouTube(action)
            "media_control" -> executeMediaControl(action)
            "open_app" -> executeOpenApp(action)
            "toggle_flashlight" -> executeToggleFlashlight(action)
            "open_wifi_settings" -> executeOpenWifiSettings()
            "open_bluetooth_settings" -> executeOpenBluetoothSettings()
            else -> DeviceActionExecutionResult.Failed(
                "Device action ${action.type} is not supported on this phone."
            )
        }
    }

    private fun executeSetAlarm(action: DeviceActionCommand): DeviceActionExecutionResult {
        val hour = action.hour
        val minute = action.minute ?: 0
        if (hour == null || hour !in 0..23 || minute !in 0..59) {
            return DeviceActionExecutionResult.Failed("I couldn't determine a valid alarm time.")
        }
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, action.label ?: "LoveBot Alarm")
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchActivitySafely(intent, "No clock app is available to set an alarm.")
    }

    private fun executeSetTimer(action: DeviceActionCommand): DeviceActionExecutionResult {
        val seconds = action.durationSeconds
        if (seconds == null || seconds <= 0) {
            return DeviceActionExecutionResult.Failed("I couldn't determine a valid timer duration.")
        }
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, action.label ?: "LoveBot Timer")
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchActivitySafely(intent, "No clock app is available to start a timer.")
    }

    private fun executeMakeCall(action: DeviceActionCommand): DeviceActionExecutionResult {
        return when (val contact = resolveRecipient(action.phoneNumber, action.contactName)) {
            is RecipientResolution.ResolvedNumber -> {
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${contact.number}")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                launchActivitySafely(intent, "No phone dialer app is available on this device.")
            }
            RecipientResolution.NeedsPermission ->
                DeviceActionExecutionResult.NeedsContactsPermission(action)
            is RecipientResolution.NotFound ->
                DeviceActionExecutionResult.Failed(
                    "I couldn't find a phone number for ${contact.name} in your contacts."
                )
            RecipientResolution.Missing ->
                DeviceActionExecutionResult.Failed("Please tell me who to call or give a phone number.")
        }
    }

    private fun executeSendSms(action: DeviceActionCommand): DeviceActionExecutionResult {
        val messageText = action.messageText.orEmpty()
        val resolved = resolveRecipient(action.phoneNumber, action.contactName)
        val number = when (resolved) {
            is RecipientResolution.ResolvedNumber -> resolved.number
            RecipientResolution.NeedsPermission ->
                return DeviceActionExecutionResult.NeedsContactsPermission(action)
            is RecipientResolution.NotFound ->
                return DeviceActionExecutionResult.Failed(
                    "I couldn't find a phone number for ${resolved.name} in your contacts."
                )
            RecipientResolution.Missing -> ""
        }

        val uri = if (number.isNotEmpty()) {
            Uri.parse("smsto:${Uri.encode(number)}")
        } else {
            Uri.parse("smsto:")
        }
        val intent = Intent(Intent.ACTION_SENDTO, uri).apply {
            if (messageText.isNotEmpty()) {
                putExtra("sms_body", messageText)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchActivitySafely(intent, "No SMS messaging app is available on this device.")
    }

    private fun executeSendWhatsApp(action: DeviceActionCommand): DeviceActionExecutionResult {
        val messageText = action.messageText.orEmpty().trim()
        if (messageText.isEmpty()) {
            return DeviceActionExecutionResult.Failed(
                "Please tell me what message you want to send on WhatsApp."
            )
        }
        val settings = controlManager.getSettings()
        val decision = controlManager.evaluateRecipientPermission(
            recipientName = action.contactName,
            phoneNumber = action.phoneNumber,
            isGroup = action.isGroup == true
        )
        return when (decision) {
            RecipientPermissionDecision.DisabledGlobally -> DeviceActionExecutionResult.Failed(
                "WhatsApp messaging is currently disabled in Control Manager."
            )
            RecipientPermissionDecision.MissingRecipient -> DeviceActionExecutionResult.Failed(
                "Please tell me which authorized contact or group should receive the WhatsApp message."
            )
            is RecipientPermissionDecision.ContactDisabled -> DeviceActionExecutionResult.Failed(
                "${decision.contact.name} is currently disabled in Control Manager."
            )
            is RecipientPermissionDecision.GroupDisabled -> DeviceActionExecutionResult.Failed(
                "${decision.group.name} group is currently disabled in Control Manager."
            )
            is RecipientPermissionDecision.Unauthorized -> DeviceActionExecutionResult.Failed(
                if (decision.isGroup) {
                    "${decision.recipientName} group is not authorized in Control Manager."
                } else {
                    "${decision.recipientName} is not authorized in Control Manager."
                }
            )
            is RecipientPermissionDecision.AmbiguousContacts -> {
                val options = decision.matches.mapIndexed { idx, c ->
                    "${idx + 1}. ${c.name} (${c.phoneNumber})"
                }.joinToString(", ")
                DeviceActionExecutionResult.Failed(
                    "Multiple contacts matched ${decision.query}: $options. Please specify which contact."
                )
            }
            is RecipientPermissionDecision.AmbiguousGroups -> {
                val options = decision.matches.mapIndexed { idx, g ->
                    "${idx + 1}. ${g.name}"
                }.joinToString(", ")
                DeviceActionExecutionResult.Failed(
                    "Multiple groups matched ${decision.query}: $options. Please specify which group."
                )
            }
            is RecipientPermissionDecision.AllowedContact -> {
                when (val result = whatsAppSender.sendToContact(decision.contact, messageText, settings)) {
                    is WhatsAppSendResult.Failed -> DeviceActionExecutionResult.Failed(result.reason)
                    else -> DeviceActionExecutionResult.Executed(result.userMessage)
                }
            }
            is RecipientPermissionDecision.AllowedGroup -> {
                when (val result = whatsAppSender.sendToGroup(decision.group, messageText, settings)) {
                    is WhatsAppSendResult.Failed -> DeviceActionExecutionResult.Failed(result.reason)
                    else -> DeviceActionExecutionResult.Executed(result.userMessage)
                }
            }
        }
    }

    private fun executeCreateReminder(action: DeviceActionCommand): DeviceActionExecutionResult {
        val nowMs = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        var hasExplicitDate = false

        val rawDate = action.date?.trim().orEmpty()
        if (rawDate.isNotEmpty()) {
            val normalizedDate = normalizeReminderDate(rawDate)
            val dParts = normalizedDate.split("/").takeIf { it.size == 3 }?.mapNotNull { it.toIntOrNull() }
            if (dParts != null && dParts.size == 3) {
                cal.set(Calendar.DAY_OF_MONTH, dParts[0].coerceIn(1, 31))
                cal.set(Calendar.MONTH, (dParts[1] - 1).coerceIn(0, 11))
                cal.set(Calendar.YEAR, dParts[2])
                hasExplicitDate = true
            }
        }

        val parsedTime = action.time?.let(::parseTimeToHourMinute)
        when {
            parsedTime != null -> {
                cal.set(Calendar.HOUR_OF_DAY, parsedTime.first)
                cal.set(Calendar.MINUTE, parsedTime.second)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                if (!hasExplicitDate && cal.timeInMillis <= nowMs) {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                }
            }
            action.hour != null -> {
                cal.set(Calendar.HOUR_OF_DAY, action.hour.coerceIn(0, 23))
                cal.set(Calendar.MINUTE, (action.minute ?: 0).coerceIn(0, 59))
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                if (!hasExplicitDate && cal.timeInMillis <= nowMs) {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                }
            }
            action.durationSeconds != null && action.durationSeconds > 0 -> {
                cal.timeInMillis = nowMs + action.durationSeconds * 1000L
                if (action.durationSeconds >= 60) {
                    cal.set(Calendar.SECOND, 0)
                    cal.set(Calendar.MILLISECOND, 0)
                }
            }
            hasExplicitDate -> {
                cal.set(Calendar.HOUR_OF_DAY, 9)
                cal.set(Calendar.MINUTE, 0)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
            }
            else -> {
                cal.add(Calendar.MINUTE, 15)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
            }
        }

        val label = action.label?.trim().takeUnless { it.isNullOrEmpty() } ?: "Reminder"
        val dateStr = formatTodayDate(cal.timeInMillis)
        val timeStr = formatDisplayTime(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
        val repo = ReminderRepository.getInstance(context)
        repo.addReminder(
            title = label,
            date = dateStr,
            time = timeStr,
            source = "voice",
            triggerAtEpochMs = cal.timeInMillis
        )
        val activeCount = repo.getAllVisible().count { !it.completed }
        return DeviceActionExecutionResult.Executed(
            "Reminder saved ($activeCount active) for $dateStr at $timeStr: $label"
        )
    }

    private fun executePlayYouTube(action: DeviceActionCommand): DeviceActionExecutionResult {
        val rawQuery = action.query?.trim()
            .takeUnless { it.isNullOrEmpty() }
            ?: listOfNotNull(action.title, action.artist).joinToString(" ").trim()
        if (rawQuery.isEmpty()) {
            return DeviceActionExecutionResult.Executed(
                "Sure! Which song, artist, or genre would you like me to play?"
            )
        }

        val pm = context.packageManager
        val youtubePkg = when {
            pm.getLaunchIntentForPackage("com.google.android.youtube") != null -> "com.google.android.youtube"
            pm.getLaunchIntentForPackage("com.google.android.apps.youtube.music") != null -> "com.google.android.apps.youtube.music"
            else -> null
        }

        // action.label may carry a pre-resolved 11-char YouTube videoId from YouTubeVideoResolver
        val resolvedVideoId = action.label?.trim()?.takeIf { it.matches(Regex("^[A-Za-z0-9_-]{11}$")) }
        val playUrl = com.lovebot.connect.audio.YouTubeVideoResolver.buildPlayUrl(rawQuery, resolvedVideoId)
        val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(playUrl)).apply {
            if (youtubePkg != null) setPackage(youtubePkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val streamState = UniversalAudioCaptureManager.state.value
        val modeLabel = if (streamState.transportMode == com.lovebot.connect.audio.AudioTransportMode.LOCAL_WIFI_UDP) {
            "Local Wi-Fi"
        } else {
            "Cloudflare Relay"
        }

        // Mirror track intent onto ESP32-S3 display
        NashaRelayService.sendMediaControl(
            action = "play",
            track = action.title ?: rawQuery,
            artist = action.artist ?: "YouTube"
        )

        if (streamState.isStreamingActive) {
            val started = launchActivitySafely(viewIntent, "Unable to open YouTube.")
            if (started is DeviceActionExecutionResult.Failed) {
                return DeviceActionExecutionResult.Failed(
                    "Please allow 'Display over other apps' to auto-open YouTube."
                )
            }
            return DeviceActionExecutionResult.Executed(
                "Playing $rawQuery on YouTube through your LoveBot speaker via $modeLabel."
            )
        }

        // Audio streaming is stopped — launch our transparent one-tap MediaProjection prompt
        // which starts streaming via the auto-selected transport and then auto-plays the video!
        val promptIntent = com.lovebot.connect.audio.AudioStreamPromptActivity.createIntent(
            context = context,
            youtubeUrl = playUrl,
            youtubePackage = youtubePkg
        )
        // Always post a direct tappable notification pointing straight to AudioStreamPromptActivity
        // so Android 10–16 background launch restrictions never silently drop the prompt.
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            val chId = "lovebot_youtube_stream_prompt"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(
                        chId,
                        "YouTube Stream to LoveBot",
                        android.app.NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            val pi = android.app.PendingIntent.getActivity(
                context,
                9102,
                promptIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val notif = androidx.core.app.NotificationCompat.Builder(context, chId)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Play \"$rawQuery\" on LoveBot ($modeLabel)")
                .setContentText("Tap to allow speaker streaming & auto-play on YouTube")
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .build()
            nm.notify(9102, notif)
        }
        val canDrawOverlays = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
        if (canDrawOverlays) {
            launchActivitySafely(promptIntent, "Unable to open audio stream prompt.")
            return DeviceActionExecutionResult.Executed(
                "Tap Start now on your phone to play $rawQuery on your bot speaker via $modeLabel."
            )
        }
        // Fallback: try launching prompt (succeeds if LoveBot is foreground) or let user tap notification
        launchActivitySafely(promptIntent, "Unable to open audio stream prompt.")
        return DeviceActionExecutionResult.Executed(
            "Tap the notification on your phone to stream $rawQuery on YouTube via $modeLabel."
        )
    }

    private fun executePlaySpotify(action: DeviceActionCommand): DeviceActionExecutionResult {
        val rawQuery = action.query?.trim()
            .takeUnless { it.isNullOrEmpty() }
            ?: listOfNotNull(action.title, action.artist).joinToString(" ").trim()
        if (rawQuery.isEmpty()) {
            return DeviceActionExecutionResult.Failed("Please tell me which song to play on Spotify.")
        }

        val pm = context.packageManager
        val spotifyInstalled = pm.getLaunchIntentForPackage("com.spotify.music") != null
        if (!spotifyInstalled) {
            return DeviceActionExecutionResult.Failed("Spotify is not installed on this phone.")
        }

        // Prefer direct Spotify play-from-search intent so Spotify opens and starts playing
        val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            setPackage("com.spotify.music")
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            putExtra(SearchManager.QUERY, rawQuery)
            action.title?.let { putExtra(MediaStore.EXTRA_MEDIA_TITLE, it) }
            action.artist?.let { putExtra(MediaStore.EXTRA_MEDIA_ARTIST, it) }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val fallbackSearch = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:${Uri.encode(rawQuery)}")).apply {
            setPackage("com.spotify.music")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val target = if (canResolve(playIntent)) playIntent else fallbackSearch
        val started = launchActivitySafely(target, "Unable to open Spotify.")
        if (started is DeviceActionExecutionResult.Failed) {
            // Android 10+ background launch restriction fallback: high-priority notification tap
            LoveBotNotificationManager.showNotification(
                context = context,
                title = "Play on Spotify",
                body = "Tap to play \"$rawQuery\" on your LoveBot speaker",
                category = NotificationCategory.GENERAL,
                urgent = true
            )
            return DeviceActionExecutionResult.Failed(
                "Please allow 'Display over other apps' or tap the notification to open Spotify."
            )
        }

        // Mirror track intent onto ESP32-S3 display
        NashaRelayService.sendMediaControl(
            action = "play",
            track = action.title ?: rawQuery,
            artist = action.artist.orEmpty()
        )

        val streamActive = UniversalAudioCaptureManager.state.value.isStreamingActive
        val feedback = if (streamActive) {
            "Playing $rawQuery on Spotify through your LoveBot speaker."
        } else {
            LoveBotNotificationManager.showNotification(
                context = context,
                title = "Route Spotify to LoveBot",
                body = "Open LoveBot → Spotify and tap Start Streaming once to send sound to the bot speaker.",
                category = NotificationCategory.GENERAL,
                urgent = true
            )
            "Opened $rawQuery on Spotify. Tap Start Streaming in the Spotify screen once to route audio to the bot speaker."
        }
        return DeviceActionExecutionResult.Executed(feedback)
    }

    private fun executeMediaControl(action: DeviceActionCommand): DeviceActionExecutionResult {
        val cmd = action.mediaAction?.lowercase(Locale.US)?.trim().orEmpty()
        val keyCode = when (cmd) {
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play", "resume" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        val audioMgr = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return DeviceActionExecutionResult.Failed("Audio service unavailable.")
        val now = SystemClock.uptimeMillis()
        audioMgr.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        audioMgr.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        NashaRelayService.sendMediaControl(action = cmd.ifBlank { "toggle" })
        return DeviceActionExecutionResult.Executed("Done.")
    }

    private fun executeCreateCalendarEvent(action: DeviceActionCommand): DeviceActionExecutionResult {
        val cal = Calendar.getInstance()
        val parsedDate = action.date?.split("-")?.takeIf { it.size == 3 }?.mapNotNull { it.toIntOrNull() }
        if (parsedDate != null && parsedDate.size == 3) {
            cal.set(Calendar.YEAR, parsedDate[0])
            cal.set(Calendar.MONTH, (parsedDate[1] - 1).coerceIn(0, 11))
            cal.set(Calendar.DAY_OF_MONTH, parsedDate[2].coerceIn(1, 31))
        }
        val parsedTime = action.time?.split(":")?.takeIf { it.size >= 2 }?.mapNotNull { it.toIntOrNull() }
        if (parsedTime != null && parsedTime.size >= 2) {
            cal.set(Calendar.HOUR_OF_DAY, parsedTime[0].coerceIn(0, 23))
            cal.set(Calendar.MINUTE, parsedTime[1].coerceIn(0, 59))
            cal.set(Calendar.SECOND, 0)
        }
        val beginMillis = cal.timeInMillis
        val endMillis = beginMillis + 60 * 60 * 1000L

        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, action.label ?: "Reminder")
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginMillis)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMillis)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchActivitySafely(intent, "No calendar app is available to create a reminder.")
    }

    private fun executeOpenApp(action: DeviceActionCommand): DeviceActionExecutionResult {
        val rawName = action.appName?.trim().orEmpty()
        if (rawName.isEmpty()) {
            return DeviceActionExecutionResult.Failed("Please tell me which app to open.")
        }

        val pm = context.packageManager
        val normalized = rawName.lowercase(Locale.US)
            .removeSuffix(" app")
            .trim()

        val aliasPackage = APP_ALIASES[normalized]
        if (aliasPackage != null) {
            pm.getLaunchIntentForPackage(aliasPackage)?.let { launch ->
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                return launchActivitySafely(launch, "Unable to open $rawName.")
            }
        }

        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcherIntent, 0)
        val exactMatch = apps.firstOrNull {
            it.loadLabel(pm).toString().equals(normalized, ignoreCase = true)
        }
        val partialMatch = exactMatch ?: apps.firstOrNull {
            val label = it.loadLabel(pm).toString().lowercase(Locale.US)
            label.contains(normalized) || normalized.contains(label)
        }

        val targetPackage = partialMatch?.activityInfo?.packageName
        if (targetPackage != null) {
            pm.getLaunchIntentForPackage(targetPackage)?.let { launch ->
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                return launchActivitySafely(launch, "Unable to open $rawName.")
            }
        }

        return DeviceActionExecutionResult.Failed("I couldn't find $rawName installed on this phone.")
    }

    private fun executeToggleFlashlight(action: DeviceActionCommand): DeviceActionExecutionResult {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return DeviceActionExecutionResult.Failed("Flashlight hardware is unavailable on this device.")

        registerTorchCallbackIfNeeded(cameraManager)

        return try {
            val cameraIds = cameraManager.cameraIdList
            val targetCameraId = cameraIds.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val isBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                hasFlash && isBack
            } ?: cameraIds.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }

            if (targetCameraId == null) {
                return DeviceActionExecutionResult.Failed("This device does not have a camera flashlight.")
            }

            val nextState = action.enabled ?: !isTorchOn
            cameraManager.setTorchMode(targetCameraId, nextState)
            isTorchOn = nextState
            DeviceActionExecutionResult.Executed()
        } catch (e: Exception) {
            DeviceActionExecutionResult.Failed(
                "Unable to control the flashlight: ${e.message ?: "hardware unavailable"}"
            )
        }
    }

    private fun registerTorchCallbackIfNeeded(cameraManager: CameraManager) {
        if (torchCallbackRegistered) return
        try {
            cameraManager.registerTorchCallback(
                object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        isTorchOn = enabled
                    }
                },
                Handler(Looper.getMainLooper())
            )
            torchCallbackRegistered = true
        } catch (_: Exception) {
            // Best-effort tracking; explicit enabled/toggle still works
        }
    }

    private fun executeOpenWifiSettings(): DeviceActionExecutionResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val panelIntent = Intent(Settings.Panel.ACTION_WIFI).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (canResolve(panelIntent)) {
                return launchActivitySafely(panelIntent, "Unable to open Wi-Fi settings.")
            }
        }
        val settingsIntent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchActivitySafely(settingsIntent, "Unable to open Wi-Fi settings.")
    }

    private fun executeOpenBluetoothSettings(): DeviceActionExecutionResult {
        val settingsIntent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchActivitySafely(settingsIntent, "Unable to open Bluetooth settings.")
    }

    private sealed interface RecipientResolution {
        data class ResolvedNumber(val number: String) : RecipientResolution
        data object NeedsPermission : RecipientResolution
        data class NotFound(val name: String) : RecipientResolution
        data object Missing : RecipientResolution
    }

    private fun resolveRecipient(rawNumber: String?, rawContactName: String?): RecipientResolution {
        val numberCandidate = rawNumber?.trim().orEmpty()
        val digitsOnly = numberCandidate.filter { it.isDigit() || it == '+' }
        if (digitsOnly.count { it.isDigit() } >= 3) {
            return RecipientResolution.ResolvedNumber(digitsOnly)
        }

        // Handle cases where the LLM passes a spoken name (e.g. "Mom") in phoneNumber
        val effectiveContactName = rawContactName?.trim().orEmpty()
            .ifEmpty { numberCandidate.takeIf { it.any(Char::isLetter) }.orEmpty() }

        if (effectiveContactName.isEmpty()) {
            return RecipientResolution.Missing
        }

        val hasContactsPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasContactsPermission) {
            return RecipientResolution.NeedsPermission
        }

        val lookedUp = lookupContactPhoneNumber(effectiveContactName)
        return if (lookedUp != null) {
            RecipientResolution.ResolvedNumber(lookedUp)
        } else {
            RecipientResolution.NotFound(effectiveContactName)
        }
    }

    private fun lookupContactPhoneNumber(contactName: String): String? {
        return try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
            val selectionArgs = arrayOf("%$contactName%")
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val numberIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    if (numberIdx >= 0) {
                        cursor.getString(numberIdx)
                            ?.filter { it.isDigit() || it == '+' }
                            ?.takeIf { it.isNotEmpty() }
                    } else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun canResolve(intent: Intent): Boolean =
        intent.resolveActivity(context.packageManager) != null

    private fun launchActivitySafely(intent: Intent, fallbackError: String): DeviceActionExecutionResult {
        return try {
            context.startActivity(intent)
            DeviceActionExecutionResult.Executed()
        } catch (_: ActivityNotFoundException) {
            DeviceActionExecutionResult.Failed(fallbackError)
        } catch (e: Exception) {
            DeviceActionExecutionResult.Failed(e.message ?: fallbackError)
        }
    }

    companion object {
        private val APP_ALIASES = mapOf(
            "spotify" to "com.spotify.music",
            "whatsapp" to "com.whatsapp",
            "youtube" to "com.google.android.youtube",
            "instagram" to "com.instagram.android",
            "chrome" to "com.android.chrome",
            "gmail" to "com.google.android.gm",
            "maps" to "com.google.android.apps.maps",
            "google maps" to "com.google.android.apps.maps",
            "play store" to "com.android.vending",
            "telegram" to "org.telegram.messenger",
            "clock" to "com.google.android.deskclock",
            "calendar" to "com.google.android.calendar",
            "calculator" to "com.google.android.calculator",
            "settings" to "com.android.settings"
        )
    }
}
