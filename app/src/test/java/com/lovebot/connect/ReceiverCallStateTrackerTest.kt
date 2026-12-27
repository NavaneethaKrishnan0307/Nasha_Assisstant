package com.lovebot.connect

import android.media.AudioManager
import com.lovebot.connect.audio.ReceiverCallStateTracker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverCallStateTrackerTest {

    @Test
    fun inCallMode_pausesImmediatelyAndResumesOnNormal() {
        val tracker = ReceiverCallStateTracker()
        assertFalse(tracker.isPausedForCall())

        assertTrue(tracker.onAudioModeChanged(AudioManager.MODE_IN_CALL))
        assertTrue(tracker.isPausedForCall())

        // Duplicate update should report no change
        assertFalse(tracker.onAudioModeChanged(AudioManager.MODE_IN_CALL))
        assertTrue(tracker.isPausedForCall())

        assertTrue(tracker.onAudioModeChanged(AudioManager.MODE_NORMAL))
        assertFalse(tracker.isPausedForCall())
    }

    @Test
    fun voipAndRingtoneModes_pauseLocally() {
        val tracker = ReceiverCallStateTracker()

        assertTrue(tracker.onAudioModeChanged(AudioManager.MODE_RINGTONE))
        assertTrue(tracker.isPausedForCall())

        assertFalse(tracker.onAudioModeChanged(AudioManager.MODE_IN_COMMUNICATION))
        assertTrue(tracker.isPausedForCall())

        assertTrue(tracker.onAudioModeChanged(AudioManager.MODE_NORMAL))
        assertFalse(tracker.isPausedForCall())
    }

    @Test
    fun audioFocusLoss_staysPausedUntilBothFocusAndModeClear() {
        val tracker = ReceiverCallStateTracker()

        assertTrue(tracker.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT))
        assertTrue(tracker.isPausedForCall())

        // Call mode also becomes active
        assertFalse(tracker.onAudioModeChanged(AudioManager.MODE_IN_CALL))
        assertTrue(tracker.isPausedForCall())

        // Mode returns to normal, but focus not yet regained -> still paused
        assertFalse(tracker.onAudioModeChanged(AudioManager.MODE_NORMAL))
        assertTrue(tracker.isPausedForCall())

        // Focus regained -> resumes automatically
        assertTrue(tracker.onAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN))
        assertFalse(tracker.isPausedForCall())
    }

    @Test
    fun reset_clearsPausedState() {
        val tracker = ReceiverCallStateTracker()
        tracker.onAudioModeChanged(AudioManager.MODE_IN_CALL)
        tracker.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS)
        assertTrue(tracker.isPausedForCall())

        assertTrue(tracker.reset())
        assertFalse(tracker.isPausedForCall())
    }
}
