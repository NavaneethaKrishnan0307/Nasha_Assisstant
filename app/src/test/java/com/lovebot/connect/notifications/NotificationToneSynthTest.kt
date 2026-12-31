package com.lovebot.connect.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class NotificationToneSynthTest {

    @Test
    fun synthesizePcm_allBuiltInPresetsProduceNonSilentEvenBytePcm() {
        for (preset in NotificationToneSynth.BUILT_IN_PRESETS) {
            val pcm = NotificationToneSynth.synthesizePcm24kLe(preset, volume01 = 0.85f)
            assertTrue("$preset should not be empty", pcm.isNotEmpty())
            assertEquals("$preset PCM must be 16-bit aligned", 0, pcm.size % 2)

            var peak = 0
            for (i in 0 until pcm.size step 2) {
                val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
                val a = abs(sample)
                if (a > peak) peak = a
            }
            assertTrue("$preset should be clearly audible (peak=$peak)", peak > 5_000)
            assertTrue("$preset should not clip (peak=$peak)", peak <= Short.MAX_VALUE)
        }
    }

    @Test
    fun synthesizePcm_silentAndZeroVolumeProduceEmpty() {
        assertEquals(0, NotificationToneSynth.synthesizePcm24kLe("Silent", volume01 = 1.0f).size)
        assertEquals(0, NotificationToneSynth.synthesizePcm24kLe("LoveBot Chime", volume01 = 0.0f).size)
    }

    @Test
    fun synthesizePcm_volumeScalingWorksAndFallbackMatchesLoveBotChime() {
        val full = NotificationToneSynth.synthesizePcm24kLe("LoveBot Chime", volume01 = 1.0f)
        val half = NotificationToneSynth.synthesizePcm24kLe("LoveBot Chime", volume01 = 0.5f)
        val fallback = NotificationToneSynth.synthesizePcm24kLe("Phone Default Tone", volume01 = 1.0f)

        assertEquals(full.size, half.size)
        assertEquals(full.size, fallback.size)
        assertTrue(full.contentEquals(fallback))

        var peakFull = 0
        var peakHalf = 0
        for (i in 0 until full.size step 2) {
            val sf = abs(((full[i + 1].toInt() shl 8) or (full[i].toInt() and 0xFF)).toShort().toInt())
            val sh = abs(((half[i + 1].toInt() shl 8) or (half[i].toInt() and 0xFF)).toShort().toInt())
            if (sf > peakFull) peakFull = sf
            if (sh > peakHalf) peakHalf = sh
        }
        assertTrue("Half volume peak ($peakHalf) should be less than full ($peakFull)", peakHalf < peakFull)
    }
}
