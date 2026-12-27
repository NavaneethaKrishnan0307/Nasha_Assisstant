package com.lovebot.connect.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class NashaAudioDspTest {

    private fun sinePcm24k(freqHz: Double, amplitude: Double, durationSec: Double = 0.25): ByteArray {
        val count = (NashaAudioDsp.SAMPLE_RATE_HZ * durationSec).toInt()
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val s = (sin(2.0 * PI * freqHz * i / NashaAudioDsp.SAMPLE_RATE_HZ) * amplitude)
                .toInt()
                .coerceIn(-32768, 32767)
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun rms(pcm: ByteArray): Double {
        val count = pcm.size / 2
        if (count == 0) return 0.0
        var sumSq = 0.0
        for (i in 0 until count) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / count)
    }

    private fun peak(pcm: ByteArray): Int {
        var p = 0
        for (i in 0 until pcm.size / 2) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val s = abs(((hi shl 8) or lo).toShort().toInt())
            if (s > p) p = s
        }
        return p
    }

    @Test
    fun `preserves even byte length and prevents clipping on full-scale input`() {
        val input = sinePcm24k(1000.0, 32760.0)
        val output = NashaAudioDsp.processPcm24k(input, AudioDspSettings(enabled = true, normalizeEnabled = false))
        assertEquals(input.size, output.size)
        assertEquals(0, output.size % 2)
        assertTrue("Expected soft-limited peak <= 32000, got ${peak(output)}", peak(output) <= 32000)
    }

    @Test
    fun `high-pass filter attenuates 40Hz sub-bass relative to 1kHz speech`() {
        val settings = AudioDspSettings(
            enabled = true,
            preset = AudioDspPreset.FLAT,
            normalizeEnabled = false
        )
        val subBassOut = NashaAudioDsp.processPcm24k(sinePcm24k(40.0, 10000.0), settings)
        val speechOut = NashaAudioDsp.processPcm24k(sinePcm24k(1000.0, 10000.0), settings)
        assertTrue(
            "40Hz (${rms(subBassOut)}) should be strongly attenuated vs 1kHz (${rms(speechOut)})",
            rms(subBassOut) < rms(speechOut) * 0.35
        )
    }

    @Test
    fun `clear speech preset boosts 4kHz presence over flat preset`() {
        val input = sinePcm24k(4000.0, 8000.0)
        val flatOut = NashaAudioDsp.processPcm24k(input, AudioDspSettings(preset = AudioDspPreset.FLAT, normalizeEnabled = false))
        val clearOut = NashaAudioDsp.processPcm24k(input, AudioDspSettings(preset = AudioDspPreset.CLEAR_SPEECH, normalizeEnabled = false))
        assertTrue(
            "Clear speech 4kHz (${rms(clearOut)}) should exceed flat (${rms(flatOut)})",
            rms(clearOut) > rms(flatOut) * 1.2
        )
    }

    @Test
    fun `normalizer leaves near-silence quiet`() {
        val quiet = sinePcm24k(1000.0, 40.0)
        val out = NashaAudioDsp.processPcm24k(quiet, AudioDspSettings(enabled = true, normalizeEnabled = true))
        assertTrue("Quiet noise floor should not be amplified, rms=${rms(out)}", rms(out) < 100.0)
    }

    @Test
    fun `balanced alexa preset matches target gains`() {
        val gains = AudioDspPreset.BALANCED_ALEXA.bandGainsDb
        assertEquals(7, gains.size)
        assertEquals(-2f, gains[0], 0.001f)
        assertEquals(1f, gains[1], 0.001f)
        assertEquals(0f, gains[2], 0.001f)
        assertEquals(0f, gains[3], 0.001f)
        assertEquals(1f, gains[4], 0.001f)
        assertEquals(2f, gains[5], 0.001f)
        assertEquals(1f, gains[6], 0.001f)
    }
}
