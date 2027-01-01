package com.lovebot.connect.assistant.control

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.lovebot.connect.notifications.InAppNotificationCenter
import com.lovebot.connect.service.NashaRelayService

/**
 * Listens for WhatsApp messages (personal & Business), dialer missed-call notifications,
 * and active MediaSession playback (YouTube, local MP3 players, VLC, Spotify, etc.) to
 * mirror live song title, artist, album, play/pause state, and progress onto the ESP32-S3 TFT.
 */
class EspNotificationListenerService : NotificationListenerService() {

    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastSignature: String = ""
    private var lastArtTrack: String = ""
    private var lastArtKey: String = ""
    private var lastArtB64: String? = null
    private var lastProgressPushMs: Long = 0L
    private var lastArtResendMs: Long = 0L
    private var lastDurSec: Long = 0L
    private var hadSentTrack: Boolean = false
    private var pendingPauseRunnable: Runnable? = null
    private var pendingClearRunnable: Runnable? = null

    companion object {
        private const val TAG = "EspNotifListener"
        private const val PKG_WHATSAPP = "com.whatsapp"
        private const val PKG_WHATSAPP_BUSINESS = "com.whatsapp.w4b"
        private const val PROGRESS_TICK_MS = 1_000L
        @Volatile
        private var instance: EspNotificationListenerService? = null
        @Volatile
        private var suppressPlayTicksUntilMs: Long = 0L

        fun normalizeTrackKey(raw: String): String {
            return raw.lowercase()
                .replace(Regex("[^a-z0-9]+"), " ")
                .trim()
                .take(28)
        }

        fun hasActiveSession(): Boolean {
            val ctrl = instance?.activeController ?: return false
            val st = ctrl.playbackState?.state ?: PlaybackState.STATE_NONE
            return st == PlaybackState.STATE_PLAYING ||
                st == PlaybackState.STATE_BUFFERING ||
                st == PlaybackState.STATE_PAUSED
        }

        fun stopActivePlayback() {
            suppressPlayTicksUntilMs = System.currentTimeMillis() + 2_500L
            val svc = instance ?: return
            svc.mainHandler.post {
                svc.pendingPauseRunnable?.let { svc.mainHandler.removeCallbacks(it) }
                svc.pendingPauseRunnable = null
                svc.lastSignature = ""
                runCatching {
                    // Pause only (do NOT call stop()) so YouTube/Spotify keeps the song ready to resume!
                    svc.activeController?.transportControls?.pause()
                }
            }
        }

        fun resumeActivePlayback(): Boolean {
            suppressPlayTicksUntilMs = 0L
            val svc = instance ?: return false
            val ctrl = svc.activeController
            val st = ctrl?.playbackState?.state ?: PlaybackState.STATE_NONE
            val active = st == PlaybackState.STATE_PLAYING ||
                st == PlaybackState.STATE_BUFFERING ||
                st == PlaybackState.STATE_PAUSED
            if (ctrl == null || !active) {
                svc.mainHandler.post { svc.sendClearIfNeeded(0L) }
                return false
            }
            svc.mainHandler.post {
                svc.pendingClearRunnable?.let { svc.mainHandler.removeCallbacks(it) }
                svc.pendingClearRunnable = null
                svc.pendingPauseRunnable?.let { svc.mainHandler.removeCallbacks(it) }
                svc.pendingPauseRunnable = null
                runCatching {
                    ctrl.transportControls.play()
                }
                val lanIp = svc.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                    .getString("esp_ip_address", "")?.trim().orEmpty()
                com.lovebot.connect.audio.UniversalAudioCaptureManager.autoSwitchTransportIfNeeded(
                    svc.applicationContext,
                    lanIp.takeIf { it.isNotBlank() && it != "0.0.0.0" },
                    force = true
                )
                svc.lastSignature = ""
                svc.lastArtB64?.let { b64 ->
                    val title = svc.lastArtTrack
                    if (title.isNotBlank()) NashaRelayService.sendAlbumArtB64(title, b64)
                }
                svc.pushMediaState(force = true)
            }
            return true
        }

        fun replayActivePlayback(): Boolean {
            suppressPlayTicksUntilMs = 0L
            val svc = instance ?: return false
            val ctrl = svc.activeController
            val st = ctrl?.playbackState?.state ?: PlaybackState.STATE_NONE
            val active = st == PlaybackState.STATE_PLAYING ||
                st == PlaybackState.STATE_BUFFERING ||
                st == PlaybackState.STATE_PAUSED
            if (ctrl == null || !active) {
                svc.mainHandler.post { svc.sendClearIfNeeded(0L) }
                return false
            }
            svc.mainHandler.post {
                svc.pendingClearRunnable?.let { svc.mainHandler.removeCallbacks(it) }
                svc.pendingClearRunnable = null
                runCatching {
                    ctrl.transportControls.seekTo(0L)
                    ctrl.transportControls.play()
                }
                svc.lastSignature = ""
                svc.lastDurSec = 0L
                svc.lastArtB64?.let { b64 ->
                    val title = svc.lastArtTrack
                    if (title.isNotBlank()) NashaRelayService.sendAlbumArtB64(title, b64)
                }
                svc.pushMediaState(force = true)
            }
            return true
        }

        fun resendAlbumArt(requestedTrack: String) {
            val svc = instance ?: return
            val now = System.currentTimeMillis()
            if (now < suppressPlayTicksUntilMs) return
            if (now - svc.lastArtResendMs < 2_500L) return
            svc.lastArtResendMs = now
            val targetTitle = requestedTrack.ifBlank { svc.lastArtTrack }
            val cached = svc.lastArtB64
            if (!cached.isNullOrBlank() && targetTitle.isNotBlank() &&
                (requestedTrack.isBlank() || normalizeTrackKey(requestedTrack) == svc.lastArtKey ||
                    svc.lastArtKey.startsWith(normalizeTrackKey(requestedTrack).take(12)))
            ) {
                NashaRelayService.sendAlbumArtB64(targetTitle, cached)
                return
            }
            // Fetch thumbnail directly if missing from cache
            if (targetTitle.isNotBlank()) {
                Thread {
                    runCatching {
                        kotlinx.coroutines.runBlocking {
                            val info = com.lovebot.connect.audio.YouTubeVideoResolver.resolveVideoInfo(targetTitle)
                            val fetched = info?.thumbnailUrl?.let {
                                com.lovebot.connect.service.LoveBotDashboardSync.downloadThumbnailJpegBase64(it)
                            }
                            if (!fetched.isNullOrBlank()) {
                                svc.lastArtTrack = targetTitle
                                svc.lastArtKey = normalizeTrackKey(targetTitle)
                                svc.lastArtB64 = fetched
                                NashaRelayService.sendAlbumArtB64(targetTitle, fetched)
                            }
                        }
                    }
                }.start()
            }
        }
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            attachBestController(controllers)
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            pushMediaState(force = true)
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val code = state?.state ?: PlaybackState.STATE_NONE
            if (code == PlaybackState.STATE_STOPPED || code == PlaybackState.STATE_NONE) {
                sendClearIfNeeded(delayMs = 450L)
                return
            }
            pushMediaState(force = true)
        }

        override fun onSessionDestroyed() {
            detachController()
            refreshActiveMediaSessions()
            if (activeController == null) {
                sendClearIfNeeded(delayMs = 0L)
            }
        }
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            if (activeController == null && hadSentTrack) {
                sendClearIfNeeded(delayMs = 0L)
            } else {
                pushMediaState(force = false)
            }
            mainHandler.postDelayed(this, PROGRESS_TICK_MS)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        runCatching {
            val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            mediaSessionManager = mgr
            val cn = ComponentName(this, EspNotificationListenerService::class.java)
            mgr?.addOnActiveSessionsChangedListener(sessionsChangedListener, cn, mainHandler)
            attachBestController(mgr?.getActiveSessions(cn))
        }.onFailure {
            Log.w(TAG, "MediaSessionManager unavailable: ${it.message}")
        }
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.postDelayed(progressTicker, PROGRESS_TICK_MS)
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        mainHandler.removeCallbacks(progressTicker)
        pendingPauseRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPauseRunnable = null
        pendingClearRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingClearRunnable = null
        runCatching { mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener) }
        detachController()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        mainHandler.removeCallbacks(progressTicker)
        pendingPauseRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPauseRunnable = null
        pendingClearRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingClearRunnable = null
        runCatching { mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener) }
        detachController()
        super.onDestroy()
    }

    private fun sendClearIfNeeded(delayMs: Long) {
        pendingPauseRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPauseRunnable = null
        pendingClearRunnable?.let { mainHandler.removeCallbacks(it) }
        val clearAction = Runnable {
            pendingClearRunnable = null
            val hadTrack = hadSentTrack || lastArtKey.isNotEmpty() || lastSignature.isNotEmpty()
            lastSignature = ""
            lastArtTrack = ""
            lastArtKey = ""
            lastArtB64 = null
            lastDurSec = 0L
            lastProgressPushMs = 0L
            hadSentTrack = false
            if (hadTrack) {
                NashaRelayService.sendMediaControlFull(
                    action = "clear",
                    track = "",
                    artist = "",
                    album = "",
                    positionSec = 0L,
                    durationSec = 0L
                )
            }
        }
        if (delayMs > 0L) {
            pendingClearRunnable = clearAction
            mainHandler.postDelayed(clearAction, delayMs)
        } else {
            pendingClearRunnable = null
            clearAction.run()
        }
    }

    private fun refreshActiveMediaSessions() {
        runCatching {
            val cn = ComponentName(this, EspNotificationListenerService::class.java)
            attachBestController(mediaSessionManager?.getActiveSessions(cn))
        }
    }

    private fun attachBestController(controllers: List<MediaController>?) {
        if (controllers.isNullOrEmpty()) {
            detachController()
            sendClearIfNeeded(delayMs = 0L)
            return
        }
        val currentPlaying = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING
        if (currentPlaying) {
            val stillThere = controllers.any { it.sessionToken == activeController?.sessionToken }
            if (stillThere) return
        }
        val best = controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_BUFFERING
        } ?: controllers.firstOrNull {
            it.metadata != null
        } ?: controllers.first()

        if (activeController?.sessionToken != best.sessionToken) {
            detachController()
            activeController = best
            runCatching { best.registerCallback(controllerCallback, mainHandler) }
            pushMediaState(force = true)
        }
    }

    private fun detachController() {
        activeController?.let { c ->
            runCatching { c.unregisterCallback(controllerCallback) }
        }
        activeController = null
    }

    private fun pushMediaState(force: Boolean) {
        val ctrl = activeController ?: return
        val pb = ctrl.playbackState
        val stateCode = pb?.state ?: PlaybackState.STATE_NONE
        val isPlaying = stateCode == PlaybackState.STATE_PLAYING || stateCode == PlaybackState.STATE_BUFFERING
        val isPaused = stateCode == PlaybackState.STATE_PAUSED
        if (!isPlaying && !isPaused) return
        pendingClearRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingClearRunnable = null

        val meta = ctrl.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: ""
        if (title.isBlank()) return

        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: ""
        val album = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)
            ?: friendlyAppName(ctrl.packageName)
        val durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val posMs = pb?.position ?: 0L
        val action = if (isPlaying) "play" else "pause"
        val nowMs = System.currentTimeMillis()
        // Suppress trailing YouTube 'play' ticks right after pressing Home/Stop on ESP32
        if (action == "play" && nowMs < suppressPlayTicksUntilMs) return
        val sig = "$action|$title|$artist|$album"
        if (action == "play") {
            // Cancel any transient YouTube seek/buffer pause blip so ESP32 doesn't flush its ring!
            pendingPauseRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingPauseRunnable = null
        }
        val posSec = (posMs / 1000L).coerceAtLeast(0L)
        val newDurSec = if (durationMs > 15_000L) (durationMs / 1000L) else 0L
        val durChanged = (newDurSec > 0L && newDurSec != lastDurSec)
        if (sig == lastSignature && !durChanged) {
            val minGap = if (force) 600L else PROGRESS_TICK_MS
            if ((nowMs - lastProgressPushMs) < minGap) return
        }
        val durSec = if (newDurSec > 0L) newDurSec else lastDurSec
        val trackKey = normalizeTrackKey(title)
        val isNewSong = trackKey.isNotEmpty() && trackKey != lastArtKey
        if (isNewSong) {
            lastDurSec = newDurSec
            if (isPlaying) {
                val lanIp = getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                    .getString("esp_ip_address", "")?.trim().orEmpty()
                com.lovebot.connect.audio.UniversalAudioCaptureManager.autoSwitchTransportIfNeeded(
                    applicationContext,
                    lanIp.takeIf { it.isNotBlank() && it != "0.0.0.0" }
                )
            }
        } else if (newDurSec > 0L) {
            lastDurSec = newDurSec
        }
        val artBmp = if (isNewSong && meta != null) {
            meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        } else null
        val artToSend = if (isNewSong) {
            val encoded = com.lovebot.connect.service.LoveBotDashboardSync.encodeAlbumArtJpegBase64(artBmp)
            if (encoded != null) {
                lastArtTrack = title
                lastArtKey = trackKey
                lastArtB64 = encoded
                if (artBmp != null) {
                    val lanIp = getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                        .getString("esp_ip_address", "")?.trim().orEmpty()
                    if (lanIp.isNotBlank() && lanIp != "0.0.0.0") {
                        Thread {
                            runCatching {
                                com.lovebot.connect.service.LoveBotDashboardSync.uploadAlbumArtBitmap(lanIp, artBmp)
                            }
                        }.start()
                    }
                }
                encoded
            } else if (isPlaying) {
                // Fallback for YouTube tracks that omit embedded MediaMetadata bitmaps
                lastArtTrack = title
                lastArtKey = trackKey
                lastArtB64 = null
                val fetchTitle = title
                val fetchKey = trackKey
                Thread {
                    runCatching {
                        kotlinx.coroutines.runBlocking {
                            val info = com.lovebot.connect.audio.YouTubeVideoResolver.resolveVideoInfo(fetchTitle)
                            val thumbUrl = info?.thumbnailUrl.orEmpty()
                            val fetched = thumbUrl.takeIf { it.isNotBlank() }?.let {
                                com.lovebot.connect.service.LoveBotDashboardSync.downloadThumbnailJpegBase64(it)
                            }
                            if (!fetched.isNullOrBlank() && lastArtKey == fetchKey &&
                                System.currentTimeMillis() >= suppressPlayTicksUntilMs
                            ) {
                                lastArtB64 = fetched
                                NashaRelayService.sendAlbumArtB64(fetchTitle, fetched)
                                val lanIp = getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                                    .getString("esp_ip_address", "")?.trim().orEmpty()
                                if (lanIp.isNotBlank() && lanIp != "0.0.0.0" && thumbUrl.isNotBlank()) {
                                    com.lovebot.connect.service.LoveBotDashboardSync.uploadAlbumArt(lanIp, thumbUrl)
                                }
                            }
                        }
                    }
                }.start()
                null
            } else null
        } else null
        if (action == "pause") {
            pendingPauseRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                pendingPauseRunnable = null
                lastSignature = sig
                lastProgressPushMs = System.currentTimeMillis()
                hadSentTrack = true
                NashaRelayService.sendMediaControlFull(
                    action = "pause",
                    track = title,
                    artist = artist,
                    album = album,
                    positionSec = posSec,
                    durationSec = durSec
                )
            }
            pendingPauseRunnable = r
            mainHandler.postDelayed(r, 450L)
            return
        }
        lastSignature = sig
        lastProgressPushMs = nowMs
        hadSentTrack = true
        NashaRelayService.sendMediaControlFull(
            action = action,
            track = title,
            artist = artist,
            album = album,
            positionSec = posSec,
            durationSec = durSec
        )
        if (!artToSend.isNullOrBlank()) {
            NashaRelayService.sendAlbumArtB64(title, artToSend)
        }
    }

    private fun friendlyAppName(pkg: String?): String = when {
        pkg.isNullOrBlank() -> "Media"
        pkg.contains("youtube.music", ignoreCase = true) -> "YT Music"
        pkg.contains("youtube", ignoreCase = true) -> "YouTube"
        pkg.contains("spotify", ignoreCase = true) -> "Spotify"
        pkg.contains("vlc", ignoreCase = true) -> "VLC"
        else -> "Music"
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName.orEmpty()
        val notif = sbn.notification ?: return
        if (notif.extras?.containsKey(Notification.EXTRA_MEDIA_SESSION) == true) {
            refreshActiveMediaSessions()
        }
        val isWhatsApp = (pkg == PKG_WHATSAPP || pkg == PKG_WHATSAPP_BUSINESS)
        val isSummary = (notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        // Skip grouped summary headers except WhatsApp, which places real unread messages in EXTRA_TEXT_LINES
        if (isSummary && !isWhatsApp) return

        val extras = notif.extras ?: return
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        var rawText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        if (isWhatsApp) {
            val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            val lastRealLine = textLines
                ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                ?.lastOrNull()
            if (isSummary) {
                // Only process WhatsApp summary if it actually carries unread message lines
                if (lastRealLine.isNullOrBlank()) return
                rawText = lastRealLine
            } else if (rawText.matches(Regex("^\\d+\\s+new\\s+messages?$", RegexOption.IGNORE_CASE)) &&
                !lastRealLine.isNullOrBlank()
            ) {
                rawText = lastRealLine
            }
        }

        when {
            isWhatsApp -> {
                handleWhatsApp(rawTitle, rawText, notif.flags)
            }
            isMissedCallNotification(notif.category, rawTitle, rawText) -> {
                val caller = extractCallerFromMissedCall(rawTitle, rawText)
                EspCallStateReceiver.dispatchMissedCall(
                    context = applicationContext,
                    callerName = caller,
                    callerNumber = if (caller.any { it.isDigit() } && caller.count { it.isDigit() } >= 7) caller else null
                )
            }
        }
    }

    private fun handleWhatsApp(rawTitle: String, rawText: String, flags: Int) {
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if (rawTitle.isBlank() || rawText.isBlank()) return
        val lowerTitle = rawTitle.lowercase()
        val lowerText = rawText.lowercase()
        if (lowerTitle == "whatsapp" || lowerTitle == "whatsapp business") return
        if (lowerText.contains("checking for new messages") ||
            lowerText.contains("backup in progress") ||
            lowerText.contains("incoming voice call") ||
            lowerText.contains("incoming video call") ||
            lowerText.matches(Regex("^\\d+\\s+new\\s+messages?$"))
        ) {
            return
        }

        val sender = EspNotificationFilter.cleanSenderTitle(rawTitle)
        val settings = ControlManagerRepository.getInstance(applicationContext).getSettings()
        val decision = EspNotificationFilter.evaluate(
            settings = settings,
            category = EspAlertCategory.WHATSAPP,
            senderName = sender,
            phoneNumber = if (sender.any { it.isDigit() } && sender.count { it.isDigit() } >= 7) sender else null
        )

        if (!decision.allowed) {
            Log.i(TAG, "WhatsApp notification denied: ${decision.reason}")
            EspNotificationFilter.recordOutcome(decision, EspAlertCategory.WHATSAPP, sender)
            return
        }

        if (EspNotificationFilter.isDuplicate(EspAlertCategory.WHATSAPP, sender, rawText.take(24))) {
            return
        }

        val title = "WhatsApp: $sender"
        EspNotificationFilter.recordOutcome(decision, EspAlertCategory.WHATSAPP, sender)
        InAppNotificationCenter.post(
            context = applicationContext,
            title = title,
            message = rawText,
            source = "WhatsApp",
            alsoSystemNotification = false,
            urgent = true
        )
        NashaRelayService.sendNotificationAlert(
            title = title,
            body = rawText,
            urgent = true,
            category = EspAlertCategory.WHATSAPP.wireValue
        )
        Log.i(TAG, "Forwarded WhatsApp alert to ESP32: $title")
    }

    private fun isMissedCallNotification(category: String?, title: String, text: String): Boolean {
        if (category == Notification.CATEGORY_MISSED_CALL) return true
        val t = title.lowercase()
        val b = text.lowercase()
        return t.contains("missed call") || b.contains("missed call")
    }

    private fun extractCallerFromMissedCall(title: String, text: String): String {
        val cleanTitle = title.replace(Regex("missed call(?:s)?(?:\\s+from)?[:\\s-]*", RegexOption.IGNORE_CASE), "").trim()
        return if (cleanTitle.isNotBlank() && !cleanTitle.matches(Regex("^\\d+\\s+missed.*", RegexOption.IGNORE_CASE))) {
            cleanTitle
        } else {
            text.replace(Regex("missed call(?:s)?(?:\\s+from)?[:\\s-]*", RegexOption.IGNORE_CASE), "").trim()
                .ifBlank { title }
        }
    }

}
