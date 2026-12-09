package com.lovebot.connect.assistant.hardware

import com.lovebot.connect.assistant.voice.DecodedWavAudio
import com.lovebot.connect.assistant.voice.WavAudioDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

data class AudioTransferResult(
    val sentToHardware: Boolean,
    val bytesTransferred: Int = 0,
    val statusMessage: String = ""
)

/**
 * Hardware abstraction for streaming generated speech WAV/PCM audio to the LoveBot ESP32-S3.
 */
interface LoveBotAudioTransmitter {
    suspend fun sendSpeechAudio(
        wavAudio: DecodedWavAudio,
        host: String,
        port: Int = 80,
        onSyncStart: () -> Unit = {}
    ): AudioTransferResult

    suspend fun sendStopSignal(host: String, port: Int = 80)
}

object NoOpLoveBotAudioTransmitter : LoveBotAudioTransmitter {
    override suspend fun sendSpeechAudio(
        wavAudio: DecodedWavAudio,
        host: String,
        port: Int,
        onSyncStart: () -> Unit
    ): AudioTransferResult {
        onSyncStart()
        return AudioTransferResult(sentToHardware = false, statusMessage = "Hardware sync disabled")
    }

    override suspend fun sendStopSignal(host: String, port: Int) = Unit
}

/**
 * Streams 16kHz 16-bit mono PCM WAV audio to ESP32-S3 over local Wi-Fi HTTP (/audio/play),
 * invoking [onSyncStart] right as hardware acknowledges receipt so Android and LoveBot stay synced.
 */
class HttpEsp32AudioTransmitter(
    private val httpClient: OkHttpClient = defaultClient()
) : LoveBotAudioTransmitter {

    override suspend fun sendSpeechAudio(
        wavAudio: DecodedWavAudio,
        host: String,
        port: Int,
        onSyncStart: () -> Unit
    ): AudioTransferResult = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
        if (cleanHost.isEmpty()) {
            onSyncStart()
            return@withContext AudioTransferResult(
                sentToHardware = false,
                statusMessage = "ESP32-S3 IP address is not configured."
            )
        }

        try {
            // Convert to ESP32-friendly 16kHz 16-bit mono PCM WAV
            val espPcm = WavAudioDecoder.toMono16BitPcm(wavAudio, targetSampleRateHz = ESP32_TARGET_SAMPLE_RATE)
            val espWavBytes = WavAudioDecoder.wrapPcmAsWav(espPcm)

            val url = "http://$cleanHost:$port/audio/play"
            val req = Request.Builder()
                .url(url)
                .post(espWavBytes.toRequestBody("audio/wav".toMediaType()))
                .header("X-Audio-Format", "wav")
                .header("X-Sample-Rate", espPcm.sampleRateHz.toString())
                .header("X-Channels", espPcm.channels.toString())
                .header("X-Bits-Per-Sample", espPcm.bitsPerSample.toString())
                .build()

            httpClient.newCall(req).execute().use { resp ->
                onSyncStart()
                if (resp.isSuccessful) {
                    AudioTransferResult(
                        sentToHardware = true,
                        bytesTransferred = espWavBytes.size,
                        statusMessage = "Synced ${espWavBytes.size / 1024} KB WAV to LoveBot ESP32-S3"
                    )
                } else {
                    AudioTransferResult(
                        sentToHardware = false,
                        statusMessage = "ESP32-S3 audio endpoint returned HTTP ${resp.code}"
                    )
                }
            }
        } catch (e: Exception) {
            onSyncStart()
            AudioTransferResult(
                sentToHardware = false,
                statusMessage = "LoveBot ESP32-S3 not reachable (${e.message ?: "offline"})"
            )
        }
    }

    override suspend fun sendStopSignal(host: String, port: Int) = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
        if (cleanHost.isEmpty()) return@withContext
        try {
            val req = Request.Builder()
                .url("http://$cleanHost:$port/audio/stop")
                .post(ByteArray(0).toRequestBody(null))
                .build()
            httpClient.newCall(req).execute().close()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val ESP32_TARGET_SAMPLE_RATE = 16000

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }
}
