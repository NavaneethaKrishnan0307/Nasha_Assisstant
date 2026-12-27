#include "audio_output.h"
#include "nasha_config.h"
#include "protocol.h"
#include "driver/i2s_std.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include <cmath>
#include <cstring>

namespace nasha::audio_out {

static const char* TAG = "nasha_spk";
static constexpr size_t kRingCapacityBytes = 512 * 1024; // ~10.9 s @ 24 kHz mono s16le
static constexpr size_t kPrebufferBytes    = 19200;      // 0.4 s jitter cushion

static i2s_chan_handle_t s_txChan = nullptr;
static uint8_t* s_ringBuf = nullptr;
static volatile size_t s_head = 0;
static volatile size_t s_tail = 0;
static volatile size_t s_count = 0;
static volatile bool s_prebuffering = true;
static volatile bool s_streaming = false;
static volatile bool s_playing = false;
static volatile float s_volume = 1.0f;
static volatile bool s_muted = false;
static volatile bool s_ducked = false;
static volatile bool s_currentStreamIsMusic = false;
static volatile float s_audioLevel = 0.0f;
static volatile uint32_t s_packetsRx = 0;
static volatile uint32_t s_packetsDropped = 0;
static uint32_t s_utteranceBytesPlayed = 0;
static int32_t s_utterancePeak = 0;
static uint32_t s_lastSeq = 0;
static bool s_hasLastSeq = false;
static ReferenceCallback s_refCb = nullptr;
static portMUX_TYPE s_ringMux = portMUX_INITIALIZER_UNLOCKED;
static TaskHandle_t s_playTask = nullptr;

static void ringClear() {
    portENTER_CRITICAL(&s_ringMux);
    s_head = 0;
    s_tail = 0;
    s_count = 0;
    s_prebuffering = true;
    portEXIT_CRITICAL(&s_ringMux);
}

static size_t ringPush(const uint8_t* data, size_t len) {
    if (!s_ringBuf || len == 0) return 0;
    len &= ~1U;
    portENTER_CRITICAL(&s_ringMux);
    size_t space = kRingCapacityBytes - s_count;
    if (len > space) len = space;
    for (size_t i = 0; i < len; ++i) {
        s_ringBuf[s_head] = data[i];
        s_head = (s_head + 1) % kRingCapacityBytes;
    }
    s_count += len;
    if (s_prebuffering && s_count >= kPrebufferBytes) {
        s_prebuffering = false;
    }
    portEXIT_CRITICAL(&s_ringMux);
    return len;
}

static size_t ringPop(uint8_t* out, size_t maxLen) {
    if (!s_ringBuf || maxLen < 2) return 0;
    size_t popped = 0;
    portENTER_CRITICAL(&s_ringMux);
    if (!s_prebuffering || (!s_streaming && s_count > 0)) {
        size_t avail = s_count;
        if (avail > maxLen) avail = maxLen;
        avail &= ~1U;
        for (size_t i = 0; i < avail; ++i) {
            out[i] = s_ringBuf[s_tail];
            s_tail = (s_tail + 1) % kRingCapacityBytes;
        }
        s_count -= avail;
        popped = avail;
        if (s_count == 0 && s_streaming) {
            s_prebuffering = true;
        }
    }
    portEXIT_CRITICAL(&s_ringMux);
    return popped;
}

static void playbackTask(void*) {
    uint8_t chunk[1024];
    int16_t scaled[512];
    while (true) {
        size_t got = ringPop(chunk, sizeof(chunk));
        if (got >= 2 && s_txChan) {
            size_t samples = got / 2;
            const auto* src = reinterpret_cast<const int16_t*>(chunk);
            // Duck ONLY music streams — never duck Kokoro TTS voice replies or chimes!
            float vol = s_muted ? 0.0f : ((s_ducked && s_currentStreamIsMusic) ? s_volume * 0.2f : s_volume);
            if (!s_playing) {
                s_utteranceBytesPlayed = 0;
                s_utterancePeak = 0;
                ESP_LOGI(TAG, "Playback start (vol=%.0f%% mute=%d duck=%d music=%d ring=%u B)",
                         vol * 100.0f, s_muted ? 1 : 0, s_ducked ? 1 : 0,
                         s_currentStreamIsMusic ? 1 : 0, static_cast<unsigned>(s_count));
            }
            double sumSq = 0.0;
            for (size_t i = 0; i < samples; ++i) {
                int32_t v = static_cast<int32_t>(static_cast<float>(src[i]) * vol);
                if (v > 32767) v = 32767;
                else if (v < -32768) v = -32768;
                scaled[i] = static_cast<int16_t>(v);
                int32_t av = (v < 0) ? -v : v;
                if (av > s_utterancePeak) s_utterancePeak = av;
                sumSq += static_cast<double>(v) * static_cast<double>(v);
            }
            float rms = std::sqrt(static_cast<float>(sumSq / static_cast<double>(samples)));
            s_audioLevel = s_audioLevel * 0.4f + std::fmin(rms / 6500.0f, 1.0f) * 0.6f;
            s_playing = true;
            s_utteranceBytesPlayed += static_cast<uint32_t>(samples * sizeof(int16_t));

            if (s_refCb) {
                s_refCb(scaled, samples, NASHA_TTS_SAMPLE_RATE_HZ);
            }
            size_t written = 0;
            i2s_channel_write(s_txChan, scaled, samples * sizeof(int16_t), &written, pdMS_TO_TICKS(200));
        } else {
            if (!s_streaming && s_count == 0 && s_playing) {
                ESP_LOGI(TAG, "Playback done (%lu bytes, peak=%ld)",
                         static_cast<unsigned long>(s_utteranceBytesPlayed),
                         static_cast<long>(s_utterancePeak));
                s_playing = false;
                s_audioLevel = 0.0f;
            }
            vTaskDelay(pdMS_TO_TICKS(5));
        }
    }
}

esp_err_t init() {
    if (s_txChan) return ESP_OK;

    s_ringBuf = static_cast<uint8_t*>(heap_caps_malloc(kRingCapacityBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    if (!s_ringBuf) {
        ESP_LOGE(TAG, "Failed to allocate %u-byte PSRAM ring buffer", static_cast<unsigned>(kRingCapacityBytes));
        return ESP_ERR_NO_MEM;
    }

    i2s_chan_config_t chanCfg = I2S_CHANNEL_DEFAULT_CONFIG(I2S_NUM_1, I2S_ROLE_MASTER);
    chanCfg.dma_desc_num = 8;
    chanCfg.dma_frame_num = 256;
    ESP_ERROR_CHECK(i2s_new_channel(&chanCfg, &s_txChan, nullptr));

    i2s_std_config_t stdCfg = {
        .clk_cfg = I2S_STD_CLK_DEFAULT_CONFIG(NASHA_TTS_SAMPLE_RATE_HZ),
        .slot_cfg = I2S_STD_PHILIPS_SLOT_DEFAULT_CONFIG(I2S_DATA_BIT_WIDTH_16BIT, I2S_SLOT_MODE_MONO),
        .gpio_cfg = {
            .mclk = I2S_GPIO_UNUSED,
            .bclk = NASHA_AMP_BCLK_PIN,
            .ws   = NASHA_AMP_LRC_PIN,
            .dout = NASHA_AMP_DIN_PIN,
            .din  = I2S_GPIO_UNUSED,
            .invert_flags = {
                .mclk_inv = false,
                .bclk_inv = false,
                .ws_inv   = false,
            },
        },
    };
    stdCfg.slot_cfg.slot_mask = I2S_STD_SLOT_BOTH;

    ESP_ERROR_CHECK(i2s_channel_init_std_mode(s_txChan, &stdCfg));
    ESP_ERROR_CHECK(i2s_channel_enable(s_txChan));

    xTaskCreatePinnedToCore(playbackTask, "nasha_play", 6144, nullptr, 3, &s_playTask, 1);
    ESP_LOGI(TAG, "MAX98357A ready: %lu Hz mono 16-bit (LRC=%d BCLK=%d DIN=%d, ring=%u KB PSRAM)",
             static_cast<unsigned long>(NASHA_TTS_SAMPLE_RATE_HZ),
             NASHA_AMP_LRC_PIN, NASHA_AMP_BCLK_PIN, NASHA_AMP_DIN_PIN,
             static_cast<unsigned>(kRingCapacityBytes / 1024));
    return ESP_OK;
}

void deinit() {
    if (s_playTask) {
        vTaskDelete(s_playTask);
        s_playTask = nullptr;
    }
    if (s_txChan) {
        i2s_channel_disable(s_txChan);
        i2s_del_channel(s_txChan);
        s_txChan = nullptr;
    }
    if (s_ringBuf) {
        free(s_ringBuf);
        s_ringBuf = nullptr;
    }
}

void handleBinaryFrame(const uint8_t* data, size_t len) {
    nasha::protocol::BinaryHeader hdr = {};
    if (!nasha::protocol::decodeBinaryHeader(data, len, hdr)) return;

    if (hdr.streamType == nasha::protocol::kStreamSync) {
        startUtterance();
    } else if (hdr.streamType == nasha::protocol::kStreamStop) {
        cancelAndClear();
    } else if ((hdr.streamType == nasha::protocol::kStreamTtsDownlink24k ||
                hdr.streamType == nasha::protocol::kStreamMusicDownlink24k) &&
               hdr.payloadBytes > 0) {
        if (s_hasLastSeq && hdr.sequenceNumber > s_lastSeq + 1) {
            s_packetsDropped += (hdr.sequenceNumber - s_lastSeq - 1);
        }
        s_lastSeq = hdr.sequenceNumber;
        s_hasLastSeq = true;
        if (s_packetsRx == 0) {
            ESP_LOGI(TAG, "First 24kHz audio frame received (type=%u, %u bytes) -> buffering",
                     hdr.streamType, hdr.payloadBytes);
        }
        s_currentStreamIsMusic = (hdr.streamType == nasha::protocol::kStreamMusicDownlink24k);
        s_packetsRx = s_packetsRx + 1;
        ringPush(data + nasha::protocol::kBinaryHeaderSize, hdr.payloadBytes);
        if ((hdr.flags & nasha::protocol::kFlagEndOfUtterance) != 0) {
            ESP_LOGI(TAG, "TTS utterance complete (rx=%lu dropped=%lu)",
                     static_cast<unsigned long>(s_packetsRx),
                     static_cast<unsigned long>(s_packetsDropped));
            s_streaming = false;
        }
    }
}

void startUtterance() {
    ringClear();
    s_hasLastSeq = false;
    s_currentStreamIsMusic = false;
    s_streaming = true;
}

void endUtterance() {
    s_streaming = false;
}

void cancelAndClear() {
    s_streaming = false;
    s_playing = false;
    s_audioLevel = 0.0f;
    ringClear();
}

bool isPlaying() { return s_playing; }
float getAudioLevel() { return s_audioLevel; }
void setVolume(float vol) { s_volume = (vol < 0.0f) ? 0.0f : ((vol > 1.0f) ? 1.0f : vol); }
float getVolume() { return s_volume; }
void setMuted(bool muted) { s_muted = muted; }
bool isMuted() { return s_muted; }
void setDucking(bool ducked) { s_ducked = ducked; }

void playChime(const char* presetName) {
    if (s_muted || !s_ringBuf) return;
    if (presetName && std::strcmp(presetName, "Silent") == 0) return;
    float f1 = 660.0f, f2 = 880.0f;
    if (presetName && std::strcmp(presetName, "Sweet Bells") == 0) { f1 = 784.0f; f2 = 1046.5f; }
    else if (presetName && std::strcmp(presetName, "Cyber Bubble") == 0) { f1 = 523.25f; f2 = 1318.5f; }
    else if (presetName && std::strcmp(presetName, "Heartbeat Ping") == 0) { f1 = 440.0f; f2 = 440.0f; }
    else if (presetName && std::strcmp(presetName, "Gentle Whistle") == 0) { f1 = 987.77f; f2 = 1174.66f; }
    else if (presetName && std::strcmp(presetName, "Cosmic Pulse") == 0) { f1 = 587.33f; f2 = 880.0f; }

    constexpr size_t kSamplesPerTone = 2400; // 100 ms @ 24 kHz
    int16_t buf[kSamplesPerTone];
    for (int tone = 0; tone < 2; ++tone) {
        float freq = (tone == 0) ? f1 : f2;
        for (size_t i = 0; i < kSamplesPerTone; ++i) {
            float env = 1.0f - (static_cast<float>(i) / static_cast<float>(kSamplesPerTone));
            float s = std::sin(2.0f * 3.1415926f * freq * static_cast<float>(i) / 24000.0f);
            buf[i] = static_cast<int16_t>(s * env * 18000.0f);
        }
        ringPush(reinterpret_cast<const uint8_t*>(buf), sizeof(buf));
    }
    s_currentStreamIsMusic = false;
    s_streaming = false;
}
uint32_t getPacketsReceived() { return s_packetsRx; }
uint32_t getPacketsDropped() { return s_packetsDropped; }
void setReferenceCallback(ReferenceCallback cb) { s_refCb = cb; }

}  // namespace nasha::audio_out
