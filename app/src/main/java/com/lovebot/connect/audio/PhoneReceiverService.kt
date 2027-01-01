package com.lovebot.connect.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.lovebot.connect.MainActivity

/**
 * Foreground service hosting the Mobile-2 phone receiver (Cloudflare relay or
 * LAN Wi-Fi) while it is listening.
 *
 * Without this service the receiver loops live in the app process only:
 * pressing Home (or vivo/OEM background restrictions) freezes/kills the
 * process and playback stops until the app is reopened. Running as a
 * media-playback foreground service with a partial WakeLock keeps the
 * receiver alive in the background, like a music player.
 */
class PhoneReceiverService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopReceivers()
                releaseWakeLock()
                try {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {
                }
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                if (!startForegroundCompat()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                acquireWakeLock()
                AudioOutputRouter.initialize(this)
                ReceiverCallFocusManager.start(this)
                val mode = AudioTransportMode.entries.firstOrNull {
                    it.name == intent.getStringExtra(EXTRA_MODE)
                } ?: AudioTransportMode.LOCAL_WIFI_UDP
                when (mode) {
                    AudioTransportMode.CLOUDFLARE_RELAY ->
                        CloudflarePhoneReceiverManager.startListening(this)
                    AudioTransportMode.LOCAL_WIFI_UDP ->
                        LocalWifiPhoneReceiverManager.startListening(this)
                }
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopReceivers()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun stopReceivers() {
        try {
            ReceiverCallFocusManager.stop()
        } catch (_: Exception) {
        }
        try {
            CloudflarePhoneReceiverManager.stopListening()
        } catch (_: Exception) {
        }
        try {
            LocalWifiPhoneReceiverManager.stopListening()
        } catch (_: Exception) {
        }
    }

    private fun startForegroundCompat(): Boolean {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "LoveBot Phone Receiver",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Receiving streamed audio on this phone (Mobile 2 test receiver)"
        }
        manager.createNotificationChannel(channel)

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PhoneReceiverService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LoveBot Receiver")
            .setContentText("Listening for streamed audio on this phone")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop Listening", stopPendingIntent)
            .build()

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground(MEDIA_PLAYBACK) failed", e)
            false
        }
    }

    private fun acquireWakeLock() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "LoveBotConnect:PhoneReceiver"
            )
            lock.setReferenceCounted(false)
            if (!lock.isHeld) lock.acquire()
            wakeLock = lock
        } catch (_: Exception) {
        }
        // Critical on MediaTek Android 8.1 (vivo 1814): without a high-perf / low-latency WifiLock,
        // the Wi-Fi radio enters power-save sleep bursts causing 1-3 s freezes and HTTP/UDP drops.
        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager != null) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                val wLock = wifiManager.createWifiLock(mode, "LoveBotConnect:PhoneReceiverWifi")
                wLock.setReferenceCounted(false)
                if (!wLock.isHeld) wLock.acquire()
                wifiLock = wLock
                Log.i(TAG, "Acquired WifiLock (mode=$mode) for smooth LAN/Cloud reception")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire WifiLock: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        try {
            wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    companion object {
        private const val TAG = "PhoneReceiverService"
        private const val CHANNEL_ID = "lovebot_phone_receiver_channel"
        private const val NOTIFICATION_ID = 4201

        const val ACTION_START = "com.lovebot.connect.audio.PHONE_RECEIVER_START"
        const val ACTION_STOP = "com.lovebot.connect.audio.PHONE_RECEIVER_STOP"
        const val EXTRA_MODE = "extra_phone_receiver_mode"

        fun start(context: Context, mode: AudioTransportMode) {
            val intent = Intent(context, PhoneReceiverService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODE, mode.name)
            }
            try {
                AudioOutputRouter.initialize(context)
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                // Fall back to in-process listening (still works in foreground).
                Log.e(TAG, "startForegroundService failed, falling back to in-process receiver", e)
                when (mode) {
                    AudioTransportMode.CLOUDFLARE_RELAY ->
                        CloudflarePhoneReceiverManager.startListening(context)
                    AudioTransportMode.LOCAL_WIFI_UDP ->
                        LocalWifiPhoneReceiverManager.startListening(context)
                }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, PhoneReceiverService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                CloudflarePhoneReceiverManager.stopListening()
                LocalWifiPhoneReceiverManager.stopListening()
            }
        }
    }
}
