#include "audio_output.h"
#include "nasha_config.h"
#include "protocol.h"
#include "driver/i2s_std.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include <cmath>
#include <cstring>

namespace nasha::audio_out {

static const char* TAG = "nasha_spk";
static constexpr size_t kRingCapacityBytes     = 1024 * 1024; // ~21.8 s @ 24 kHz mono s16le in 8 MB PSRAM
static constexpr size_t kPrebufferBytes        = 24000;       // 0.5 s initial cushion for fast TTS voice start
static constexpr size_t kMusicLanPrebufBytes   = 28800;       // 0.6 s cushion (>2x the 12 KB I2S DMA -> zero false underruns)
static constexpr size_t kMusicWssPrebufBytes   = 72000;       // 1.5 s cushion for dedicated nasha-ai LBRA WSS (matches Mobile-2)
static constexpr size_t kMusicWarmResumeBytes  = 19200;       // 0.4 s warm resume (>12 KB DMA -> never drains dry in 10 ms)
static constexpr int64_t kUnderrunGraceMs      = 180;         // DMA still holds 256 ms; ignore brief ring-empty dips
static constexpr uint32_t kSilentWssFlushCount = 3;           // ~300 ms silence @ 100 ms packets -> immediate stop/flush
static constexpr uint32_t kSilentUdpFlushCount = 15;          // ~300 ms silence @ 20 ms packets -> exact SILENT_CHUNKS_TO_REPORT
static constexpr size_t kFadeInSamples         = 64;          // ~2.6 ms pop-free start ramp

static i2s_chan_handle_t s_txChan = nullptr;
static uint8_t* s_ringBuf = nullptr;
static volatile size_t s_head = 0;
static volatile size_t s_tail = 0;
static volatile size_t s_count = 0;
static volatile bool s_prebuffering = true;
static volatile size_t s_prebufferTarget = kPrebufferBytes;
static volatile bool s_streaming = false;
static volatile bool s_playing = false;
static volatile float s_volume = 1.00f; // 100% volume with soft-knee limiter above 26000
static volatile bool s_muted = false;
static volatile bool s_ducked = false;
static volatile bool s_currentStreamIsMusic = false;
static volatile bool s_ttsActive = false;
static volatile bool s_musicIsLanUdp = false;
static volatile bool s_musicPaused = false;
static volatile uint32_t s_consecutiveSilentChunks = 0;
static volatile int64_t s_emptySinceMs = 0;
static volatile float s_audioLevel = 0.0f;
static volatile uint32_t s_packetsRx = 0;
static volatile uint32_t s_packetsDropped = 0;
static volatile uint32_t s_underrunCount = 0;
static uint32_t s_utteranceBytesPlayed = 0;
static int32_t s_utterancePeak = 0;
static size_t s_fadeInLeft = kFadeInSamples;
static uint32_t s_lastSeq = 0;
static bool s_hasLastSeq = false;
static ReferenceCallback s_refCb = nullptr;
// Use a FreeRTOS mutex instead of a critical-section spinlock so copying 9.6 KB into PSRAM
// NEVER disables interrupts or starves the I2S DMA ISR (eliminates static cracks & pops!).
static SemaphoreHandle_t s_ringMtx = nullptr;
static TaskHandle_t s_playTask = nullptr;

static void ringClear() {
    if (!s_ringMtx) return;
    xSemaphoreTake(s_ringMtx, portMAX_DELAY);
    s_head = 0;
    s_tail = 0;
    s_count = 0;
    s_prebuffering = true;
    s_prebufferTarget = kPrebufferBytes;
    s_emptySinceMs = 0;
    xSemaphoreGive(s_ringMtx);
}

static size_t ringPush(const uint8_t* data, size_t len) {
    if (!s_ringBuf || !s_ringMtx || len < 2) return 0;
    len &= ~1U;
    if (xSemaphoreTake(s_ringMtx, pdMS_TO_TICKS(25)) != pdTRUE) return 0;
    size_t space = kRingCapacityBytes - s_count;
    if (len > space) len = space;
    len &= ~1U;
    if (len > 0) {
        size_t first = kRingCapacityBytes - s_head;
        if (first > len) first = len;
        std::memcpy(s_ringBuf + s_head, data, first);
        size_t second = len - first;
        if (second > 0) {
            std::memcpy(s_ringBuf, data + first, second);
        }
        s_head = (s_head + len) % kRingCapacityBytes;
        s_count += len;
        if (s_prebuffering && s_count >= s_prebufferTarget) {
            s_prebuffering = false;
        }
    }
    xSemaphoreGive(s_ringMtx);
    return len;
}

static size_t ringPop(uint8_t* out, size_t maxLen) {
    if (!s_ringBuf || !s_ringMtx || maxLen < 2) return 0;
    size_t popped = 0;
    xSemaphoreTake(s_ringMtx, portMAX_DELAY);
    if (!s_prebuffering || (!s_streaming && s_count > 0)) {
        size_t avail = s_count;
        if (avail > maxLen) avail = maxLen;
        avail &= ~1U;
        if (avail > 0) {
            size_t first = kRingCapacityBytes - s_tail;
            if (first > avail) first = avail;
            std::memcpy(out, s_ringBuf + s_tail, first);
            size_t second = avail - first;
            if (second > 0) {
                std::memcpy(out + first, s_ringBuf, second);
            }
            s_tail = (s_tail + avail) % kRingCapacityBytes;
            s_count -= avail;
            popped = avail;
            if (avail > 0) {
                s_emptySinceMs = 0;
            }
            if (s_count == 0 && s_streaming && !s_currentStreamIsMusic) {
                s_underrunCount = s_underrunCount + 1;
            }
        }
    }
    xSemaphoreGive(s_ringMtx);
    return popped;
}

// Gentle soft-knee limiter above 26000 so 100% volume stays loud, clean & crack-free
static inline int16_t softLimit(float x) {
    constexpr float kKnee = 26000.0f;
    constexpr float kMax  = 32000.0f;
    float ax = std::fabs(x);
    if (ax <= kKnee) return static_cast<int16_t>(x);
    float excess = (ax - kKnee) / (kMax - kKnee);
    float compressed = kKnee + (kMax - kKnee) * (excess / (1.0f + excess));
    if (compressed > kMax) compressed = kMax;
    return static_cast<int16_t>((x < 0.0f) ? -compressed : compressed);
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
                s_fadeInLeft = kFadeInSamples;
                ESP_LOGI(TAG, "Playback start (vol=%.0f%% mute=%d duck=%d music=%d ring=%u B)",
                         vol * 100.0f, s_muted ? 1 : 0, s_ducked ? 1 : 0,
                         s_currentStreamIsMusic ? 1 : 0, static_cast<unsigned>(s_count));
            }
            double sumSq = 0.0;
            for (size_t i = 0; i < samples; ++i) {
                float gain = vol;
                if (s_fadeInLeft > 0) {
                    gain *= static_cast<float>(kFadeInSamples - s_fadeInLeft) / static_cast<float>(kFadeInSamples);
                    s_fadeInLeft--;
                }
                int16_t v = softLimit(static_cast<float>(src[i]) * gain);
                scaled[i] = v;
                int32_t av = (v < 0) ? -static_cast<int32_t>(v) : static_cast<int32_t>(v);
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
            // While DMA holds 256 ms of audio, only treat ring-empty as a true underrun
            // if the ring buffer stays dry longer than kUnderrunGraceMs (180 ms).
            if (s_streaming && s_currentStreamIsMusic && !s_musicPaused && !s_prebuffering && s_count == 0) {
                int64_t nowMs = esp_timer_get_time() / 1000LL;
                if (s_emptySinceMs == 0) {
                    s_emptySinceMs = nowMs;
                } else if (nowMs - s_emptySinceMs >= kUnderrunGraceMs) {
                    s_emptySinceMs = 0;
                    s_underrunCount = s_underrunCount + 1;
                    size_t target = s_musicIsLanUdp ? kMusicLanPrebufBytes : kMusicWssPrebufBytes;
                    ESP_LOGW(TAG, "Music buffer underrun #%lu — rebuffering %.1f s (%s) for smooth playback",
                             static_cast<unsigned long>(s_underrunCount),
                             static_cast<double>(target) / 48000.0,
                             s_musicIsLanUdp ? "LAN UDP" : "WSS");
                    s_prebufferTarget = target;
                    s_prebuffering = true;
                }
            }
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

    if (!s_ringMtx) {
        s_ringMtx = xSemaphoreCreateMutex();
        if (!s_ringMtx) return ESP_ERR_NO_MEM;
    }

    s_ringBuf = static_cast<uint8_t*>(heap_caps_malloc(kRingCapacityBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    if (!s_ringBuf) {
        ESP_LOGE(TAG, "Failed to allocate %u-byte PSRAM ring buffer", static_cast<unsigned>(kRingCapacityBytes));
        return ESP_ERR_NO_MEM;
    }

    i2s_chan_config_t chanCfg = I2S_CHANNEL_DEFAULT_CONFIG(I2S_NUM_1, I2S_ROLE_MASTER);
    chanCfg.dma_desc_num = 12;
    chanCfg.dma_frame_num = 512; // 256 ms hardware DMA cushion @ 24 kHz
    chanCfg.auto_clear = true;   // Emit clean silence instead of repeating stale samples on pause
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

    xTaskCreatePinnedToCore(playbackTask, "nasha_play", 6144, nullptr, 5, &s_playTask, 1);
    ESP_LOGI(TAG, "MAX98357A ready: %lu Hz mono 16-bit (LRC=%d BCLK=%d DIN=%d, ring=%u KB PSRAM, DMA=12x512 auto_clear)",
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
    if (s_ringMtx) {
        vSemaphoreDelete(s_ringMtx);
        s_ringMtx = nullptr;
    }
}

void handleBinaryFrame(const uint8_t* data, size_t len) {
    nasha::protocol::BinaryHeader hdr = {};
    if (!nasha::protocol::decodeBinaryHeader(data, len, hdr)) return;

    if (hdr.streamType == nasha::protocol::kStreamSync) {
        // Yield if a real Kokoro TTS voice utterance is actively playing
        if (s_ttsActive) return;
        // Clear buffer and wait for the next frame (type=2 TTS or type=5 Music) to select mode.
        // Never leave s_streaming=true with s_currentStreamIsMusic=false, or type=5 gets dropped!
        ringClear();
        s_hasLastSeq = false;
        s_consecutiveSilentChunks = 0;
        s_musicPaused = false;
        s_streaming = false;
    } else if (hdr.streamType == nasha::protocol::kStreamStop) {
        if (s_currentStreamIsMusic && !s_ttsActive) {
            pauseMusicStream();
        } else {
            cancelAndClear();
        }
    } else if ((hdr.streamType == nasha::protocol::kStreamTtsDownlink24k ||
                hdr.streamType == nasha::protocol::kStreamMusicDownlink24k) &&
               hdr.payloadBytes > 0) {
        if (s_hasLastSeq && hdr.sequenceNumber > s_lastSeq + 1) {
            s_packetsDropped += (hdr.sequenceNumber - s_lastSeq - 1);
        }
        s_lastSeq = hdr.sequenceNumber;
        s_hasLastSeq = true;
        bool isMusic = (hdr.streamType == nasha::protocol::kStreamMusicDownlink24k);
        bool isNonSilent = (hdr.flags & nasha::protocol::kFlagNonSilent) != 0;
        if (s_packetsRx == 0) {
            ESP_LOGI(TAG, "First 24kHz audio frame received (type=%u, %u bytes) -> buffering",
                     hdr.streamType, hdr.payloadBytes);
        }
        s_packetsRx = s_packetsRx + 1;
        if (isMusic) {
            // Yield cleanly ONLY while real Kokoro TTS voice is actively speaking
            if (s_ttsActive) return;
            pushMusicPcm24k(
                data + nasha::protocol::kBinaryHeaderSize,
                hdr.payloadBytes,
                isNonSilent,
                /*isLanUdp=*/false
            );
        } else {
            s_ttsActive = true;
            s_currentStreamIsMusic = false;
            s_musicPaused = false;
            s_consecutiveSilentChunks = 0;
            s_streaming = true;
            ringPush(data + nasha::protocol::kBinaryHeaderSize, hdr.payloadBytes);
            if ((hdr.flags & nasha::protocol::kFlagEndOfUtterance) != 0) {
                ESP_LOGI(TAG, "TTS utterance complete (rx=%lu dropped=%lu)",
                         static_cast<unsigned long>(s_packetsRx),
                         static_cast<unsigned long>(s_packetsDropped));
                s_streaming = false;
                s_ttsActive = false;
            }
        }
    }
}

void startUtterance() {
    ringClear();
    s_hasLastSeq = false;
    s_currentStreamIsMusic = false;
    s_ttsActive = true;
    s_streaming = true;
}

void endUtterance() {
    s_streaming = false;
    s_ttsActive = false;
}

void cancelAndClear() {
    s_streaming = false;
    s_ttsActive = false;
    s_playing = false;
    s_audioLevel = 0.0f;
    ringClear();
}

void startMusicStream(bool isLanUdp) {
    // Do not interrupt an active Kokoro TTS voice reply!
    if (s_ttsActive) return;
    ringClear();
    s_currentStreamIsMusic = true;
    s_musicIsLanUdp = isLanUdp;
    s_musicPaused = false;
    s_consecutiveSilentChunks = 0;
    s_prebufferTarget = isLanUdp ? kMusicLanPrebufBytes : kMusicWssPrebufBytes;
    s_streaming = true;
}

void pushMusicPcm24k(const uint8_t* pcm24k, size_t len, bool isNonSilent, bool isLanUdp) {
    if (!pcm24k || len < 2) return;
    // Yield cleanly ONLY while real Kokoro TTS voice is actively speaking
    if (s_ttsActive) return;

    if (!isNonSilent) {
        // Exact Mobile-2 receiver behavior: never push silent music chunks into the ring buffer.
        // After ~300 ms of silence, flush immediately so pausing/stopping stops sound right away.
        uint32_t threshold = isLanUdp ? kSilentUdpFlushCount : kSilentWssFlushCount;
        uint32_t streak = s_consecutiveSilentChunks + 1;
        s_consecutiveSilentChunks = streak;
        if (streak >= threshold && !s_musicPaused) {
            pauseMusicStream();
        }
        return;
    }

    s_consecutiveSilentChunks = 0;
    if (!s_currentStreamIsMusic || !s_streaming || s_musicPaused) {
        bool warmResume = s_musicPaused;
        s_currentStreamIsMusic = true;
        s_musicIsLanUdp = isLanUdp;
        s_musicPaused = false;
        s_prebufferTarget = warmResume
            ? kMusicWarmResumeBytes
            : (isLanUdp ? kMusicLanPrebufBytes : kMusicWssPrebufBytes);
        s_prebuffering = true;
        s_streaming = true;
        if (warmResume) {
            ESP_LOGI(TAG, "Music resumed (%s, warm prebuffer=%.2f s)",
                     isLanUdp ? "LAN UDP" : "WSS",
                     static_cast<double>(s_prebufferTarget) / 48000.0);
        }
    }
    ringPush(pcm24k, len);
}

void pauseMusicStream() {
    if (!s_currentStreamIsMusic) return;
    if (!s_musicPaused) {
        ESP_LOGI(TAG, "Music paused/silent -> flushed buffer immediately (warm resume ready)");
    }
    s_musicPaused = true;
    s_playing = false;
    s_audioLevel = 0.0f;
    s_consecutiveSilentChunks = 0;
    if (s_ringMtx) {
        xSemaphoreTake(s_ringMtx, portMAX_DELAY);
        s_head = 0;
        s_tail = 0;
        s_count = 0;
        s_prebuffering = true;
        s_prebufferTarget = kMusicWarmResumeBytes;
        s_emptySinceMs = 0;
        xSemaphoreGive(s_ringMtx);
    }
}

void endMusicStream() {
    if (s_currentStreamIsMusic) {
        s_streaming = false;
        s_musicPaused = false;
        s_consecutiveSilentChunks = 0;
    }
}

bool isPlaying() { return s_playing; }
bool isStreaming() { return s_streaming; }
bool isMusicPaused() { return s_musicPaused; }
float getAudioLevel() { return s_audioLevel; }
uint32_t getBufferFillPct() {
    size_t c = s_count;
    size_t pct = (c * 100U) / kRingCapacityBytes;
    return static_cast<uint32_t>((pct > 100U) ? 100U : pct);
}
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
uint32_t getUnderrunCount() { return s_underrunCount; }
void setReferenceCallback(ReferenceCallback cb) { s_refCb = cb; }

}  // namespace nasha::audio_out
