package com.lovebot.connect.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor

/**
 * Pure, JVM-testable state machine combining Android audio focus and
 * [AudioManager] call mode so a receiver pauses only its local playback during
 * a phone/VoIP call and resumes automatically when the call ends.
 */
class ReceiverCallStateTracker {
    @Volatile
    private var inCallMode: Boolean = false

    @Volatile
    private var lostAudioFocus: Boolean = false

    @Volatile
    private var paused: Boolean = false

    fun isPausedForCall(): Boolean = paused

    fun onAudioModeChanged(mode: Int): Boolean {
        inCallMode = isCallAudioMode(mode)
        return recompute()
    }

    fun onAudioFocusChanged(focusChange: Int): Boolean {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
            AudioManager.AUDIOFOCUS_LOSS -> lostAudioFocus = true
            AudioManager.AUDIOFOCUS_GAIN -> lostAudioFocus = false
        }
        return recompute()
    }

    fun reset(): Boolean {
        inCallMode = false
        lostAudioFocus = false
        return recompute()
    }

    private fun recompute(): Boolean {
        val next = inCallMode || lostAudioFocus
        val changed = next != paused
        paused = next
        return changed
    }

    companion object {
        fun isCallAudioMode(mode: Int): Boolean {
            return mode == AudioManager.MODE_RINGTONE ||
                mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION
        }
    }
}

/**
 * Tracks active cellular and VoIP calls on this receiver phone using
 * AudioFocus + AudioManager mode (no READ_PHONE_STATE permission needed).
 *
 * When a call starts on this phone:
 * - Only this receiver pauses/mutes its local song playback.
 * - The network stream (LAN UDP / Cloudflare WSS) stays alive so other receivers
 *   continue hearing the song uninterrupted.
 * - AudioOutputRouter releases Bluetooth locks so Android can auto-switch the
 *   earbuds to Hands-Free (SCO) for the call and microphone.
 *
 * When the call ends:
 * - AudioOutputRouter re-applies the preferred Bluetooth Stereo Audio (A2DP / LE Audio)
 *   route and the receiver flushes stale queued audio to resume at the live song.
 */
object ReceiverCallFocusManager {
    private const val TAG = "ReceiverCallFocus"

    private val tracker = ReceiverCallStateTracker()
    private val _isPausedForCall = MutableStateFlow(false)
    val isPausedForCall: StateFlow<Boolean> = _isPausedForCall.asStateFlow()

    private val listeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

    @Volatile
    private var active = false

    @Volatile
    private var audioManager: AudioManager? = null

    @Volatile
    private var focusRequest: AudioFocusRequest? = null

    @Volatile
    private var modeListener: Any? = null

    private val mainExecutor = Executor { runnable ->
        try {
            android.os.Handler(android.os.Looper.getMainLooper()).post(runnable)
        } catch (_: Exception) {
            runnable.run()
        }
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        // Only treat transient duck as a pause when actually in a call/ringtone mode;
        // otherwise brief notification chimes should not interrupt the song.
        val effectiveChange = if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            val mode = try {
                audioManager?.mode ?: AudioManager.MODE_NORMAL
            } catch (_: Exception) {
                AudioManager.MODE_NORMAL
            }
            if (ReceiverCallStateTracker.isCallAudioMode(mode)) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
            } else {
                return@OnAudioFocusChangeListener
            }
        } else {
            focusChange
        }
        val changed = tracker.onAudioFocusChanged(effectiveChange)
        if (changed) {
            notifyStateChanged()
        }
    }

    fun addListener(listener: (Boolean) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (Boolean) -> Unit) {
        listeners.remove(listener)
    }

    fun currentIsPaused(): Boolean = _isPausedForCall.value

    fun start(context: Context) {
        val ctx = context.applicationContext
        val mgr = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audioManager = mgr
        if (active) {
            syncCurrentMode(mgr)
            return
        }
        active = true

        // Request media audio focus so Android notifies us on cellular & VoIP calls.
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
            focusRequest = req
            val result = mgr.requestAudioFocus(req)
            if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED ||
                result == AudioManager.AUDIOFOCUS_REQUEST_FAILED
            ) {
                tracker.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            }
        } catch (e: Exception) {
            Log.w(TAG, "requestAudioFocus failed", e)
        }

        // Android 12+ instant callback for ringtone / cellular / VoIP call audio modes.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val listener = AudioManager.OnModeChangedListener { mode ->
                    if (tracker.onAudioModeChanged(mode)) {
                        notifyStateChanged()
                    }
                }
                modeListener = listener
                mgr.addOnModeChangedListener(mainExecutor, listener)
            } catch (e: Exception) {
                Log.w(TAG, "addOnModeChangedListener failed", e)
            }
        }

        syncCurrentMode(mgr)
    }

    fun stop() {
        active = false
        val mgr = audioManager
        if (mgr != null) {
            focusRequest?.let { req ->
                try {
                    mgr.abandonAudioFocusRequest(req)
                } catch (_: Exception) {}
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (modeListener as? AudioManager.OnModeChangedListener)?.let { listener ->
                    try {
                        mgr.removeOnModeChangedListener(listener)
                    } catch (_: Exception) {}
                }
            }
        }
        focusRequest = null
        modeListener = null
        val changed = tracker.reset()
        _isPausedForCall.value = false
        if (changed) {
            notifyListeners(false)
        }
    }

    /**
     * Re-checks the live AudioManager mode (useful on Android 8–11 where
     * OnModeChangedListener is unavailable).
     */
    fun pollModeIfNeeded() {
        if (!active) return
        val mgr = audioManager ?: return
        syncCurrentMode(mgr)
    }

    private fun syncCurrentMode(mgr: AudioManager) {
        val mode = try {
            mgr.mode
        } catch (_: Exception) {
            AudioManager.MODE_NORMAL
        }
        val changed = tracker.onAudioModeChanged(mode)
        if (changed) {
            notifyStateChanged()
        }
    }

    private fun notifyStateChanged() {
        val paused = tracker.isPausedForCall()
        _isPausedForCall.value = paused
        if (paused) {
            AudioOutputRouter.releaseForCall()
        } else {
            AudioOutputRouter.resumeAfterCall()
        }
        notifyListeners(paused)
    }

    private fun notifyListeners(paused: Boolean) {
        for (listener in listeners) {
            try {
                listener(paused)
            } catch (_: Exception) {}
        }
    }
}
