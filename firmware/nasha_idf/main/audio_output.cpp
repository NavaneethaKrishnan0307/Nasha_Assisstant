#include "audio_output.h"
#include "display_ili9341.h"
#include "nasha_config.h"
#include "protocol.h"
#include "tone_store.h"
#include "driver/i2s_std.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "nvs.h"
#include <cmath>
#include <cstring>

namespace nasha::audio_out {

static const char* TAG = "nasha_spk";
static constexpr size_t kRingCapacityBytes     = 2 * 1024 * 1024; // ~43.7 s @ 24 kHz mono s16le in 8 MB PSRAM
static constexpr size_t kPrebufferBytes        = 38400;       // 0.8 s default cushion
static constexpr size_t kLanPrebufferBytes     = 19200;       // 0.4 s fast start for direct LAN HTTP /audio/tts
static constexpr size_t kRemoteTtsPrebufBytes  = 96000;       // 2.0 s cushion for remote HTTPS TTS downloads over hotspots
static constexpr size_t kFullUtterCapBytes     = 576000;      // 12.0 s full-utterance buffer for remote WSS (zero stops!)
static constexpr size_t kTtsRebufferBytes      = 24000;       // 0.5 s re-prebuffer after true DMA-grace underrun
static constexpr int64_t kDmaTailDrainMs       = 220;         // Wait for 10x512 I2S DMA tail to drain before marking TTS done
static constexpr size_t kFadeInSamples         = 96;          // 4 ms pop-free start ramp @ 24 kHz
static constexpr size_t kFadeOutSamples        = 96;          // 4 ms pop-free stop/tail ramp @ 24 kHz

// Runtime-adjustable tuning (loaded from NVS "nasha_tune" at boot; exact 7ed4a25 defaults).
static const char* kTuneNvsNs = "nasha_tune";
static AudioTuning s_tuning;
static volatile size_t   s_cfgMusicLanPrebufBytes     = 21600;   // 450 ms @ 24 kHz mono s16le
static volatile size_t   s_cfgMusicLanWarmResumeBytes = 15360;   // 320 ms
static volatile size_t   s_cfgMusicWssPrebufBytes     = 480000;  // 10.0 s
static volatile size_t   s_cfgMusicWssWarmResumeBytes = 480000;  // 10.0 s
static volatile int64_t  s_cfgUnderrunGraceMs         = 150;
static volatile uint32_t s_cfgSilentUdpFlushCount     = 35;      // 700 ms @ 20 ms chunks
static volatile uint32_t s_cfgSilentWssFlushCount     = 15;      // 3.0 s @ 200 ms chunks

static inline uint32_t clampU32(uint32_t v, uint32_t lo, uint32_t hi) {
    return (v < lo) ? lo : ((v > hi) ? hi : v);
}

static void applyTuningDerived(const AudioTuning& t) {
    // 24 kHz * 2 bytes/sample = 48 bytes per ms (always even-aligned).
    s_cfgMusicLanPrebufBytes     = (static_cast<size_t>(t.musicLanPrebufMs) * 48U) & ~1U;
    s_cfgMusicLanWarmResumeBytes = (static_cast<size_t>(t.musicLanWarmResumeMs) * 48U) & ~1U;
    size_t wssBytes = (static_cast<size_t>(t.musicWssPrebufMs) * 48U) & ~1U;
    if (wssBytes > kRingCapacityBytes / 2U) wssBytes = kRingCapacityBytes / 2U;
    s_cfgMusicWssPrebufBytes     = wssBytes;
    s_cfgMusicWssWarmResumeBytes = wssBytes;
    s_cfgUnderrunGraceMs         = static_cast<int64_t>(t.underrunGraceMs);
    uint32_t udpChunks = (t.silentUdpFlushMs + 10U) / 20U;
    s_cfgSilentUdpFlushCount     = clampU32(udpChunks, 5U, 150U);
    uint32_t wssChunks = (t.silentWssFlushMs + 100U) / 200U;
    s_cfgSilentWssFlushCount     = clampU32(wssChunks, 3U, 40U);
}

static void loadTuningFromNvs() {
    AudioTuning t;
    nvs_handle_t h;
    if (nvs_open(kTuneNvsNs, NVS_READONLY, &h) == ESP_OK) {
        uint32_t val = 0;
        if (nvs_get_u32(h, "lan_pre", &val) == ESP_OK) t.musicLanPrebufMs = clampU32(val, 100U, 3000U);
        if (nvs_get_u32(h, "lan_warm", &val) == ESP_OK) t.musicLanWarmResumeMs = clampU32(val, 80U, 2500U);
        if (nvs_get_u32(h, "ur_grace", &val) == ESP_OK) t.underrunGraceMs = clampU32(val, 50U, 400U);
        if (nvs_get_u32(h, "udp_sil", &val) == ESP_OK) t.silentUdpFlushMs = clampU32(val, 200U, 2000U);
        if (nvs_get_u32(h, "wss_pre", &val) == ESP_OK) t.musicWssPrebufMs = clampU32(val, 2000U, 15000U);
        if (nvs_get_u32(h, "wss_sil", &val) == ESP_OK) t.silentWssFlushMs = clampU32(val, 1000U, 6000U);
        if (nvs_get_u32(h, "udp_rbuf", &val) == ESP_OK) t.udpRcvBufKb = clampU32(val, 32U, 96U);
        if (nvs_get_u32(h, "idle_to", &val) == ESP_OK) t.streamIdleTimeoutMs = clampU32(val, 2000U, 8000U);
        if (nvs_get_u32(h, "vol_pct", &val) == ESP_OK) t.volumePct = clampU32(val, 0U, 100U);
        nvs_close(h);
    }
    s_tuning = t;
    applyTuningDerived(t);
    setVolume(static_cast<float>(t.volumePct) / 100.0f);
    ESP_LOGI(TAG, "Loaded audio tuning: lanPre=%lums warm=%lums ur=%lums udpSil=%lums wssPre=%lums rbuf=%luKB idle=%lums vol=%lu%%",
             static_cast<unsigned long>(t.musicLanPrebufMs),
             static_cast<unsigned long>(t.musicLanWarmResumeMs),
             static_cast<unsigned long>(t.underrunGraceMs),
             static_cast<unsigned long>(t.silentUdpFlushMs),
             static_cast<unsigned long>(t.musicWssPrebufMs),
             static_cast<unsigned long>(t.udpRcvBufKb),
             static_cast<unsigned long>(t.streamIdleTimeoutMs),
             static_cast<unsigned long>(t.volumePct));
}

static i2s_chan_handle_t s_txChan = nullptr;
static uint8_t* s_ringBuf = nullptr;
static volatile size_t s_head = 0;
static volatile size_t s_tail = 0;
static volatile size_t s_count = 0;
static volatile bool s_prebuffering = true;
static volatile size_t s_prebufferTarget = kPrebufferBytes;
static volatile bool s_streaming = false;
static volatile bool s_playing = false;
static volatile float s_volume = 0.85f; // Safe clean headroom on 5V MAX98357A + 1W speaker (zero rail-sag crackle)
static volatile float s_toneVolume = 0.80f; // Live notification tone volume (independent from media/TTS)
static volatile bool s_toneActive = false;
static volatile bool s_muted = false;
static volatile bool s_ducked = false;
static volatile bool s_currentStreamIsMusic = false;
static volatile bool s_ttsActive = false;
static volatile bool s_ttsEndPending = false;
static volatile bool s_fadeOutRequested = false;
static volatile int64_t s_lastAudioWriteMs = 0;
static volatile bool s_musicIsLanUdp = false;
static volatile bool s_musicPaused = false;
static volatile int64_t s_toneGuardUntilMs = 0;
static volatile int64_t s_chimeUntilMs = 0;
static volatile uint32_t s_consecutiveSilentChunks = 0;
static volatile int64_t s_emptySinceMs = 0;
static volatile float s_audioLevel = 0.0f;
static volatile uint32_t s_packetsRx = 0;
static volatile uint32_t s_packetsDropped = 0;
static volatile uint32_t s_underrunCount = 0;
static volatile size_t   s_minRingBytes = kRingCapacityBytes;
static volatile int64_t  s_lastTtsRxMs = 0;
static volatile uint32_t s_maxPacketGapMs = 0;
static volatile uint32_t s_ttsUtterPackets = 0;
static volatile uint32_t s_ttsUtterDropped = 0;
static volatile uint32_t s_ttsUtterUnderruns = 0;
static uint32_t s_utteranceBytesPlayed = 0;
static int32_t s_utterancePeak = 0;
static size_t s_fadeInLeft = kFadeInSamples;
static int16_t s_lastSample = 0;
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
            if (s_streaming && !s_currentStreamIsMusic && s_count < s_minRingBytes) {
                s_minRingBytes = s_count;
            }
        }
    }
    xSemaphoreGive(s_ringMtx);
    return popped;
}

// Gentle soft-knee limiter above 22000 (ceiling 28500) so MAX98357A stays loud, clean & crack-free
static inline int16_t softLimit(float x) {
    constexpr float kKnee = 22000.0f;
    constexpr float kMax  = 28500.0f;
    float ax = std::fabs(x);
    if (ax <= kKnee) return static_cast<int16_t>(x);
    float excess = (ax - kKnee) / (kMax - kKnee);
    float compressed = kKnee + (kMax - kKnee) * (excess / (1.0f + excess));
    if (compressed > kMax) compressed = kMax;
    return static_cast<int16_t>((x < 0.0f) ? -compressed : compressed);
}

static void writeFadeOutTail() {
    if (!s_txChan || s_lastSample == 0) return;
    int16_t ramp[kFadeOutSamples];
    float startVal = static_cast<float>(s_lastSample);
    for (size_t i = 0; i < kFadeOutSamples; ++i) {
        float w = 1.0f - (static_cast<float>(i + 1) / static_cast<float>(kFadeOutSamples));
        ramp[i] = static_cast<int16_t>(startVal * w);
    }
    s_lastSample = 0;
    size_t written = 0;
    i2s_channel_write(s_txChan, ramp, sizeof(ramp), &written, pdMS_TO_TICKS(50));
}

static void playbackTask(void*) {
    uint8_t chunk[1024];
    int16_t scaled[512];
    while (true) {
        if (s_fadeOutRequested) {
            s_fadeOutRequested = false;
            writeFadeOutTail();
            s_playing = false;
            s_toneActive = false;
            s_toneGuardUntilMs = 0;
            s_audioLevel = 0.0f;
            vTaskDelay(pdMS_TO_TICKS(5));
            continue;
        }

        size_t got = ringPop(chunk, sizeof(chunk));
        if (got >= 2 && s_txChan) {
            size_t samples = got / 2;
            const auto* src = reinterpret_cast<const int16_t*>(chunk);
            // Apply live tone volume while a notification tone/chime is playing; duck ONLY music streams.
            float activeScale = s_toneActive ? (s_volume * s_toneVolume) : s_volume;
            float vol = s_muted ? 0.0f : ((s_ducked && s_currentStreamIsMusic && !s_toneActive) ? activeScale * 0.2f : activeScale);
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
            s_lastSample = scaled[samples - 1];
            float rms = std::sqrt(static_cast<float>(sumSq / static_cast<double>(samples)));
            s_audioLevel = s_audioLevel * 0.4f + std::fmin(rms / 6500.0f, 1.0f) * 0.6f;
            s_playing = true;
            s_lastAudioWriteMs = esp_timer_get_time() / 1000LL;
            s_utteranceBytesPlayed += static_cast<uint32_t>(samples * sizeof(int16_t));

            if (s_refCb) {
                s_refCb(scaled, samples, NASHA_TTS_SAMPLE_RATE_HZ);
            }
            size_t written = 0;
            i2s_channel_write(s_txChan, scaled, samples * sizeof(int16_t), &written, pdMS_TO_TICKS(200));
        } else {
            // While DMA holds 256 ms of audio, only treat ring-empty as a true underrun
            // if the ring buffer stays dry longer than kUnderrunGraceMs (180 ms).
            if (s_streaming && !s_prebuffering && s_count == 0) {
                if (s_currentStreamIsMusic && !s_musicPaused) {
                    int64_t nowMs = esp_timer_get_time() / 1000LL;
                    if (s_emptySinceMs == 0) {
                        s_emptySinceMs = nowMs;
                    } else if (nowMs - s_emptySinceMs >= s_cfgUnderrunGraceMs) {
                        s_emptySinceMs = 0;
                        s_underrunCount = s_underrunCount + 1;
                        size_t target = s_musicIsLanUdp ? s_cfgMusicLanPrebufBytes : s_cfgMusicWssPrebufBytes;
                        ESP_LOGW(TAG, "Music buffer underrun #%lu — rebuffering %.2f s (%s) for smooth playback",
                                 static_cast<unsigned long>(s_underrunCount),
                                 static_cast<double>(target) / 48000.0,
                                 s_musicIsLanUdp ? "LAN UDP" : "WSS");
                        s_prebufferTarget = target;
                        s_prebuffering = true;
                    }
                } else if (!s_currentStreamIsMusic && !s_toneActive) {
                    int64_t nowMs = esp_timer_get_time() / 1000LL;
                    if (s_emptySinceMs == 0) {
                        s_emptySinceMs = nowMs;
                    } else if (nowMs - s_emptySinceMs >= s_cfgUnderrunGraceMs) {
                        s_emptySinceMs = 0;
                        s_underrunCount = s_underrunCount + 1;
                        s_ttsUtterUnderruns = s_ttsUtterUnderruns + 1;
                        ESP_LOGW(TAG, "TTS buffer underrun #%lu — rebuffering %.2f s",
                                 static_cast<unsigned long>(s_ttsUtterUnderruns),
                                 static_cast<double>(kTtsRebufferBytes) / 48000.0);
                        s_prebufferTarget = kTtsRebufferBytes;
                        s_prebuffering = true;
                    }
                }
            }
            if (!s_streaming && s_count == 0 && (s_playing || s_ttsEndPending)) {
                int64_t nowMs = esp_timer_get_time() / 1000LL;
                // Keep s_playing / s_ttsActive high until the hardware I2S DMA tail actually finishes!
                if (s_lastAudioWriteMs == 0 || (nowMs - s_lastAudioWriteMs) >= kDmaTailDrainMs) {
                    if (s_lastSample != 0) {
                        writeFadeOutTail();
                    }
                    if (!s_currentStreamIsMusic && !s_toneActive) {
                        size_t minRing = (s_minRingBytes == kRingCapacityBytes) ? 0 : s_minRingBytes;
                        ESP_LOGI(TAG,
                                 "TTS done: %lu B (%.2fs) peak=%ld | rx=%lu drop=%lu ur=%lu minRing=%u B maxGap=%lums",
                                 static_cast<unsigned long>(s_utteranceBytesPlayed),
                                 static_cast<double>(s_utteranceBytesPlayed) / 48000.0,
                                 static_cast<long>(s_utterancePeak),
                                 static_cast<unsigned long>(s_ttsUtterPackets),
                                 static_cast<unsigned long>(s_ttsUtterDropped),
                                 static_cast<unsigned long>(s_ttsUtterUnderruns),
                                 static_cast<unsigned>(minRing),
                                 static_cast<unsigned long>(s_maxPacketGapMs));
                    } else {
                        ESP_LOGI(TAG, "Playback done (%lu bytes, peak=%ld)",
                                 static_cast<unsigned long>(s_utteranceBytesPlayed),
                                 static_cast<long>(s_utterancePeak));
                    }
                    const bool wasRealTts = s_ttsActive && !s_toneActive;
                    s_playing = false;
                    s_ttsActive = false;
                    s_ttsEndPending = false;
                    s_toneActive = false;
                    s_toneGuardUntilMs = 0;
                    s_audioLevel = 0.0f;
                    s_lastAudioWriteMs = 0;
                    // Restore Spotify Now Playing screen ONLY after real TTS announcements (never after wake/exit chimes or tones!)
                    if (!s_currentStreamIsMusic && wasRealTts) {
                        nasha::display::restoreMusicIfActive();
                    }
                }
            }
            vTaskDelay(pdMS_TO_TICKS(5));
        }
    }
}

esp_err_t init() {
    if (s_txChan) return ESP_OK;

    loadTuningFromNvs();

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
    chanCfg.dma_desc_num = 10;
    chanCfg.dma_frame_num = 512; // 213 ms hardware DMA cushion @ 24 kHz (anti-break sweet spot)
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
        // Preserve in-progress notification chime / SD custom tone so TTS appends seamlessly!
        if (isToneGuardActive()) {
            s_hasLastSeq = false;
            s_consecutiveSilentChunks = 0;
            s_musicPaused = false;
            s_streaming = false;
            return;
        }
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
            int64_t nowMs = esp_timer_get_time() / 1000LL;
            if (s_lastTtsRxMs > 0) {
                uint32_t gap = static_cast<uint32_t>(nowMs - s_lastTtsRxMs);
                if (gap > s_maxPacketGapMs) s_maxPacketGapMs = gap;
            }
            s_lastTtsRxMs = nowMs;
            if (s_hasLastSeq && hdr.sequenceNumber > s_lastSeq + 1) {
                s_ttsUtterDropped += (hdr.sequenceNumber - s_lastSeq - 1);
            }
            s_ttsUtterPackets = s_ttsUtterPackets + 1;
            s_ttsActive = true;
            s_ttsEndPending = false;
            s_currentStreamIsMusic = false;
            s_musicPaused = false;
            s_consecutiveSilentChunks = 0;
            s_streaming = true;
            ringPush(data + nasha::protocol::kBinaryHeaderSize, hdr.payloadBytes);
            if ((hdr.flags & nasha::protocol::kFlagEndOfUtterance) != 0) {
                ESP_LOGI(TAG, "TTS utterance packets complete (rx=%lu dropped=%lu ring=%u B maxGap=%lums) — draining tail",
                         static_cast<unsigned long>(s_ttsUtterPackets),
                         static_cast<unsigned long>(s_ttsUtterDropped),
                         static_cast<unsigned>(s_count),
                         static_cast<unsigned long>(s_maxPacketGapMs));
                // Stop accepting new stream chunks, but keep s_ttsActive=true until playbackTask drains ring + DMA!
                s_streaming = false;
                s_ttsEndPending = true;
            }
        }
    }
}

void startUtterance() {
    ringClear();
    // Full-utterance buffering for remote WSS: wait until endUtterance() / kFlagEndOfUtterance
    // (or 12 s safety cap) so even severe cloud/hotspot stalls NEVER stop voice mid-sentence!
    s_prebufferTarget = kFullUtterCapBytes;
    s_prebuffering = true;
    s_hasLastSeq = false;
    s_currentStreamIsMusic = false;
    s_ttsActive = true;
    s_ttsEndPending = false;
    s_streaming = true;
    s_lastAudioWriteMs = 0;
    s_lastTtsRxMs = 0;
    s_maxPacketGapMs = 0;
    s_minRingBytes = kRingCapacityBytes;
    s_ttsUtterPackets = 0;
    s_ttsUtterDropped = 0;
    s_ttsUtterUnderruns = 0;
    ESP_LOGI(TAG, "TTS utterance started (full-utterance buffering up to 12s)");
}

void startLanTts() {
    ringClear();
    s_prebufferTarget = kLanPrebufferBytes;
    s_prebuffering = true;
    s_hasLastSeq = false;
    s_currentStreamIsMusic = false;
    s_ttsActive = true;
    s_ttsEndPending = false;
    s_streaming = true;
    s_lastAudioWriteMs = 0;
    s_lastTtsRxMs = 0;
    s_maxPacketGapMs = 0;
    s_minRingBytes = kRingCapacityBytes;
    s_ttsUtterPackets = 0;
    s_ttsUtterDropped = 0;
    s_ttsUtterUnderruns = 0;
    ESP_LOGI(TAG, "LAN HTTP TTS started (0.4s fast prebuffer)");
}

void startRemoteTts(size_t expectedBytes) {
    ringClear();
    // Wait for the whole clip (up to 12 s) when Content-Length is known so slow mobile hotspots
    // NEVER underrun mid-sentence; otherwise fall back to a 2.0 s prebuffer.
    if (expectedBytes > 0 && expectedBytes <= kFullUtterCapBytes) {
        s_prebufferTarget = expectedBytes;
    } else if (expectedBytes > kFullUtterCapBytes) {
        s_prebufferTarget = kFullUtterCapBytes;
    } else {
        s_prebufferTarget = kRemoteTtsPrebufBytes;
    }
    s_prebuffering = true;
    s_hasLastSeq = false;
    s_currentStreamIsMusic = false;
    s_ttsActive = true;
    s_ttsEndPending = false;
    s_streaming = true;
    s_lastAudioWriteMs = 0;
    s_lastTtsRxMs = 0;
    s_maxPacketGapMs = 0;
    s_minRingBytes = kRingCapacityBytes;
    s_ttsUtterPackets = 0;
    s_ttsUtterDropped = 0;
    s_ttsUtterUnderruns = 0;
    ESP_LOGI(TAG, "Remote HTTPS TTS started (prebuffer=%u B / %.2fs)",
             static_cast<unsigned>(s_prebufferTarget),
             static_cast<double>(s_prebufferTarget) / 48000.0);
}

void pushTtsPcm24k(const uint8_t* pcm24k, size_t len) {
    if (!pcm24k || len < 2) return;
    s_ttsActive = true;
    s_ttsEndPending = false;
    s_currentStreamIsMusic = false;
    s_musicPaused = false;
    s_consecutiveSilentChunks = 0;
    s_streaming = true;
    s_ttsUtterPackets = s_ttsUtterPackets + 1;

    // Backpressure loop so long replies (>43s) wait for playback drain instead of dropping audio.
    size_t offset = 0;
    int64_t waitStartMs = esp_timer_get_time() / 1000LL;
    while (offset + 2 <= len && s_ttsActive) {
        size_t pushed = ringPush(pcm24k + offset, len - offset);
        if (pushed > 0) {
            offset += pushed;
            waitStartMs = esp_timer_get_time() / 1000LL;
        } else {
            if ((esp_timer_get_time() / 1000LL) - waitStartMs > 5000) {
                ESP_LOGW(TAG, "TTS ring push timed out after 5s — dropped %u B",
                         static_cast<unsigned>(len - offset));
                s_ttsUtterDropped = s_ttsUtterDropped + 1;
                break;
            }
            vTaskDelay(pdMS_TO_TICKS(10));
        }
    }
}

void endLanTts() {
    endUtterance();
}

void endUtterance() {
    // Allow queued ring buffer + DMA tail to play out smoothly before clearing s_ttsActive.
    s_streaming = false;
    if (s_ttsActive || s_count > 0 || s_playing) {
        s_ttsEndPending = true;
    }
}

void cancelAndClear() {
    s_streaming = false;
    s_ttsActive = false;
    s_ttsEndPending = false;
    s_playing = false;
    s_toneActive = false;
    s_toneGuardUntilMs = 0;
    s_chimeUntilMs = 0;
    s_audioLevel = 0.0f;
    s_fadeOutRequested = (s_lastSample != 0);
    nasha::tone_store::stopPlayback();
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
    s_prebufferTarget = isLanUdp ? s_cfgMusicLanPrebufBytes : s_cfgMusicWssPrebufBytes;
    s_streaming = true;
}

void pushMusicPcm24k(const uint8_t* pcm24k, size_t len, bool isNonSilent, bool isLanUdp) {
    if (!pcm24k || len < 2) return;
    // Yield cleanly while a Kokoro TTS voice reply or notification tone is playing
    if (s_ttsActive || isToneGuardActive()) return;

    if (!isNonSilent) {
        // Exact Mobile-2 receiver behavior: never push silent music chunks into the ring buffer.
        // After sustained silence, flush immediately so pausing/stopping stops sound promptly.
        uint32_t threshold = isLanUdp ? s_cfgSilentUdpFlushCount : s_cfgSilentWssFlushCount;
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
        s_prebufferTarget = isLanUdp
            ? (warmResume ? s_cfgMusicLanWarmResumeBytes : s_cfgMusicLanPrebufBytes)
            : (warmResume ? s_cfgMusicWssWarmResumeBytes : s_cfgMusicWssPrebufBytes);
        s_prebuffering = true;
        s_streaming = true;
        if (warmResume) {
            ESP_LOGI(TAG, "Music resumed (%s, warm prebuffer=%.2f s)",
                     isLanUdp ? "LAN UDP" : "WSS",
                     static_cast<double>(s_prebufferTarget) / 48000.0);
        }
        // Always bring Spotify Now Playing screen back whenever live music audio starts/resumes!
        nasha::display::restoreMusicIfActive();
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
        s_prebufferTarget = s_musicIsLanUdp ? s_cfgMusicLanWarmResumeBytes : s_cfgMusicWssWarmResumeBytes;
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
bool isTtsBusy() {
    return s_ttsActive || s_ttsEndPending || s_toneActive ||
           (!s_currentStreamIsMusic && (s_playing || s_count > 0));
}
bool isMusicPaused() { return s_musicPaused; }
bool isMusicLanUdp() { return s_currentStreamIsMusic && s_musicIsLanUdp; }
float getAudioLevel() { return s_audioLevel; }
uint32_t getBufferFillPct() {
    size_t c = s_count;
    size_t pct = (c * 100U) / kRingCapacityBytes;
    return static_cast<uint32_t>((pct > 100U) ? 100U : pct);
}
uint32_t getBufferedMs() {
    size_t c = s_count;
    return static_cast<uint32_t>((static_cast<uint64_t>(c) * 1000ULL) / 48000ULL);
}
void setVolume(float vol) { s_volume = (vol < 0.0f) ? 0.0f : ((vol > 1.0f) ? 1.0f : vol); }
float getVolume() { return s_volume; }
void setToneVolume(float vol) { s_toneVolume = (vol < 0.0f) ? 0.0f : ((vol > 1.0f) ? 1.0f : vol); }
float getToneVolume() { return s_toneVolume; }
void setMuted(bool muted) { s_muted = muted; }
bool isMuted() { return s_muted; }
void setDucking(bool ducked) { s_ducked = ducked; }

void beginTonePlayback(uint32_t durationMs) {
    if (!s_ringBuf) return;
    int64_t nowMs = esp_timer_get_time() / 1000LL;
    uint32_t guardMs = (durationMs > 0 ? durationMs : 800U) + 350U;
    if (guardMs > 12000U) guardMs = 12000U;
    s_toneGuardUntilMs = nowMs + static_cast<int64_t>(guardMs);
    if (!s_ttsActive) {
        ringClear();
        s_currentStreamIsMusic = false;
        s_musicPaused = false;
        s_consecutiveSilentChunks = 0;
    }
    s_toneActive = true;
    // Prebuffer cleanly before starting DMA playback so short 128-sample chunks never stutter!
    s_prebufferTarget = kPrebufferBytes;
    s_prebuffering = true;
    s_streaming = true;
}

void pushTonePcm24k(const int16_t* pcm, size_t samples) {
    if (!s_ringBuf || !pcm || samples == 0) return;
    ringPush(reinterpret_cast<const uint8_t*>(pcm), samples * sizeof(int16_t));
}

void endTonePlayback() {
    s_streaming = false;
    s_prebuffering = false;
}

bool isToneGuardActive() {
    int64_t nowMs = esp_timer_get_time() / 1000LL;
    return s_toneGuardUntilMs > nowMs;
}

void playChime(const char* presetName, int volumePct) {
    if (s_muted || !s_ringBuf) {
        ESP_LOGW(TAG, "Chime '%s' skipped (muted=%d ring=%d)",
                 presetName ? presetName : "", s_muted ? 1 : 0, s_ringBuf ? 1 : 0);
        return;
    }
    if (presetName && std::strcmp(presetName, "Silent") == 0) return;

    float vol = (volumePct >= 0)
        ? (static_cast<float>(volumePct) / 100.0f)
        : 1.0f;
    if (vol < 0.0f) vol = 0.0f;
    if (vol > 1.0f) vol = 1.0f;
    if (vol <= 0.01f) {
        ESP_LOGW(TAG, "Chime '%s' skipped (vol=0)", presetName ? presetName : "");
        return;
    }

    // Exact note recipes matching Android NotificationToneSynth.kt (24 kHz mono s16le).
    struct ChimeNote {
        float freqHz;
        uint16_t durationMs;
        uint16_t gapAfterMs;
        float amplitude;
    };
    static const ChimeNote kLoveBotChime[] = {
        {587.33f, 140, 40, 0.85f},
        {880.00f, 180, 40, 0.90f},
        {1174.66f, 260, 0, 0.85f},
    };
    static const ChimeNote kSweetBells[] = {
        {783.99f, 150, 35, 0.85f},
        {1046.50f, 150, 35, 0.90f},
        {1318.51f, 280, 0, 0.85f},
    };
    static const ChimeNote kCyberBubble[] = {
        {523.25f, 90, 25, 0.80f},
        {783.99f, 90, 25, 0.85f},
        {1318.51f, 130, 0, 0.90f},
    };
    static const ChimeNote kHeartbeatPing[] = {
        {440.00f, 110, 90, 0.90f},
        {440.00f, 140, 220, 0.70f},
        {440.00f, 110, 90, 0.90f},
        {440.00f, 140, 0, 0.70f},
    };
    static const ChimeNote kGentleWhistle[] = {
        {987.77f, 160, 45, 0.75f},
        {1174.66f, 220, 50, 0.80f},
        {1318.51f, 280, 0, 0.75f},
    };
    static const ChimeNote kCosmicPulse[] = {
        {392.00f, 180, 40, 0.80f},
        {587.33f, 180, 40, 0.85f},
        {880.00f, 220, 40, 0.85f},
        {1174.66f, 300, 0, 0.80f},
    };

    const ChimeNote* notes = kLoveBotChime;
    size_t noteCount = sizeof(kLoveBotChime) / sizeof(kLoveBotChime[0]);
    if (presetName) {
        if (std::strcmp(presetName, "Sweet Bells") == 0) {
            notes = kSweetBells;
            noteCount = sizeof(kSweetBells) / sizeof(kSweetBells[0]);
        } else if (std::strcmp(presetName, "Cyber Bubble") == 0) {
            notes = kCyberBubble;
            noteCount = sizeof(kCyberBubble) / sizeof(kCyberBubble[0]);
        } else if (std::strcmp(presetName, "Heartbeat Ping") == 0) {
            notes = kHeartbeatPing;
            noteCount = sizeof(kHeartbeatPing) / sizeof(kHeartbeatPing[0]);
        } else if (std::strcmp(presetName, "Gentle Whistle") == 0) {
            notes = kGentleWhistle;
            noteCount = sizeof(kGentleWhistle) / sizeof(kGentleWhistle[0]);
        } else if (std::strcmp(presetName, "Cosmic Pulse") == 0) {
            notes = kCosmicPulse;
            noteCount = sizeof(kCosmicPulse) / sizeof(kCosmicPulse[0]);
        }
    }

    constexpr size_t kChunkSamples = 128; // 256 B stack buffer (safe for small tasks)
    constexpr size_t kAttackSamples = (NASHA_TTS_SAMPLE_RATE_HZ * 8U) / 1000U;
    setToneVolume(vol);
    const float peakScale = 22000.0f;
    int16_t buf[kChunkSamples];

    uint32_t totalDurMs = 0;
    for (size_t n = 0; n < noteCount; ++n) {
        totalDurMs += notes[n].durationMs + notes[n].gapAfterMs;
    }
    beginTonePlayback(totalDurMs);
    for (size_t n = 0; n < noteCount; ++n) {
        const ChimeNote& note = notes[n];
        const size_t noteSamples = (static_cast<size_t>(NASHA_TTS_SAMPLE_RATE_HZ) * note.durationMs) / 1000U;
        const size_t gapSamples = (static_cast<size_t>(NASHA_TTS_SAMPLE_RATE_HZ) * note.gapAfterMs) / 1000U;
        const float omega = 2.0f * 3.14159265f * note.freqHz / static_cast<float>(NASHA_TTS_SAMPLE_RATE_HZ);

        for (size_t base = 0; base < noteSamples; base += kChunkSamples) {
            size_t count = noteSamples - base;
            if (count > kChunkSamples) count = kChunkSamples;
            for (size_t j = 0; j < count; ++j) {
                size_t i = base + j;
                float attack = (i < kAttackSamples) ? (static_cast<float>(i) / static_cast<float>(kAttackSamples)) : 1.0f;
                float progress = static_cast<float>(i) / static_cast<float>(noteSamples ? noteSamples : 1U);
                float remain = 1.0f - progress;
                if (remain < 0.0f) remain = 0.0f;
                float decay = remain * std::sqrt(remain); // (1 - t)^1.5 matching Kotlin
                float env = attack * decay;
                float phase = omega * static_cast<float>(i);
                float wave = 0.82f * std::sin(phase) + 0.18f * std::sin(phase * 2.0f);
                float sampleF = wave * env * note.amplitude * peakScale;
                if (sampleF > 32767.0f) sampleF = 32767.0f;
                if (sampleF < -32768.0f) sampleF = -32768.0f;
                buf[j] = static_cast<int16_t>(sampleF);
            }
            ringPush(reinterpret_cast<const uint8_t*>(buf), count * sizeof(int16_t));
        }

        if (gapSamples > 0) {
            std::memset(buf, 0, sizeof(buf));
            for (size_t rem = gapSamples; rem > 0; ) {
                size_t count = (rem > kChunkSamples) ? kChunkSamples : rem;
                ringPush(reinterpret_cast<const uint8_t*>(buf), count * sizeof(int16_t));
                rem -= count;
            }
        }
    }

    endTonePlayback();
    ESP_LOGI(TAG, "Chime played: '%s' vol=%d%%", presetName ? presetName : "LoveBot Chime",
             static_cast<int>(vol * 100.0f + 0.5f));
}

static void playSimpleBeep(const float* freqs, const uint16_t* dursMs, size_t count, float peakScale) {
    if (s_muted || !s_ringBuf || s_ttsActive) return;
    constexpr size_t kChunkSamples = 128;
    constexpr size_t kAttackSamples = (NASHA_TTS_SAMPLE_RATE_HZ * 5U) / 1000U;
    int16_t buf[kChunkSamples];

    uint32_t totalDurMs = 0;
    for (size_t n = 0; n < count; ++n) totalDurMs += dursMs[n];

    int64_t nowMs = esp_timer_get_time() / 1000LL;
    s_chimeUntilMs = nowMs + static_cast<int64_t>(totalDurMs) + 220LL;
    beginTonePlayback(totalDurMs);
    // Short low-latency prebuffer for crisp wake beep
    s_prebufferTarget = 1920; // 40 ms @ 24 kHz

    for (size_t n = 0; n < count; ++n) {
        const size_t noteSamples = (static_cast<size_t>(NASHA_TTS_SAMPLE_RATE_HZ) * dursMs[n]) / 1000U;
        const float omega = 2.0f * 3.14159265f * freqs[n] / static_cast<float>(NASHA_TTS_SAMPLE_RATE_HZ);
        for (size_t base = 0; base < noteSamples; base += kChunkSamples) {
            size_t cnt = noteSamples - base;
            if (cnt > kChunkSamples) cnt = kChunkSamples;
            for (size_t j = 0; j < cnt; ++j) {
                size_t i = base + j;
                float attack = (i < kAttackSamples) ? (static_cast<float>(i) / static_cast<float>(kAttackSamples)) : 1.0f;
                float rem = 1.0f - (static_cast<float>(i) / static_cast<float>(noteSamples ? noteSamples : 1U));
                if (rem < 0.0f) rem = 0.0f;
                float env = attack * rem * std::sqrt(rem);
                float sampleF = std::sin(omega * static_cast<float>(i)) * env * peakScale;
                buf[j] = static_cast<int16_t>(sampleF);
            }
            ringPush(reinterpret_cast<const uint8_t*>(buf), cnt * sizeof(int16_t));
        }
    }
    endTonePlayback();
}

void playWakeChime() {
    static const float kFreqs[] = {659.25f, 987.77f}; // Crisp E5 -> B5 rising ping
    static const uint16_t kDurs[] = {65, 85};
    setToneVolume(0.75f);
    playSimpleBeep(kFreqs, kDurs, 2, 16000.0f);
}

void playExitChime() {
    static const float kFreqs[] = {783.99f, 523.25f}; // Gentle G5 -> C5 falling cue
    static const uint16_t kDurs[] = {60, 90};
    setToneVolume(0.60f);
    playSimpleBeep(kFreqs, kDurs, 2, 12000.0f);
}

bool isChimePlaying() {
    int64_t nowMs = esp_timer_get_time() / 1000LL;
    return s_chimeUntilMs > nowMs;
}
uint32_t getPacketsReceived() { return s_packetsRx; }
uint32_t getPacketsDropped() { return s_packetsDropped; }
uint32_t getUnderrunCount() { return s_underrunCount; }

AudioTuning getTuning() {
    AudioTuning copy = s_tuning;
    copy.volumePct = static_cast<uint32_t>(s_volume * 100.0f + 0.5f);
    return copy;
}

void setTuning(const AudioTuning& raw, bool persistNvs) {
    AudioTuning t;
    t.musicLanPrebufMs     = clampU32(raw.musicLanPrebufMs, 100U, 3000U);
    t.musicLanWarmResumeMs = clampU32(raw.musicLanWarmResumeMs, 80U, 2500U);
    t.underrunGraceMs      = clampU32(raw.underrunGraceMs, 50U, 400U);
    t.silentUdpFlushMs     = clampU32(raw.silentUdpFlushMs, 200U, 2000U);
    t.musicWssPrebufMs     = clampU32(raw.musicWssPrebufMs, 2000U, 15000U);
    t.silentWssFlushMs     = clampU32(raw.silentWssFlushMs, 1000U, 6000U);
    t.udpRcvBufKb          = clampU32(raw.udpRcvBufKb, 32U, 96U);
    t.streamIdleTimeoutMs  = clampU32(raw.streamIdleTimeoutMs, 2000U, 8000U);
    t.volumePct            = clampU32(raw.volumePct, 0U, 100U);

    s_tuning = t;
    applyTuningDerived(t);
    setVolume(static_cast<float>(t.volumePct) / 100.0f);

    if (persistNvs) {
        nvs_handle_t h;
        if (nvs_open(kTuneNvsNs, NVS_READWRITE, &h) == ESP_OK) {
            nvs_set_u32(h, "lan_pre", t.musicLanPrebufMs);
            nvs_set_u32(h, "lan_warm", t.musicLanWarmResumeMs);
            nvs_set_u32(h, "ur_grace", t.underrunGraceMs);
            nvs_set_u32(h, "udp_sil", t.silentUdpFlushMs);
            nvs_set_u32(h, "wss_pre", t.musicWssPrebufMs);
            nvs_set_u32(h, "wss_sil", t.silentWssFlushMs);
            nvs_set_u32(h, "udp_rbuf", t.udpRcvBufKb);
            nvs_set_u32(h, "idle_to", t.streamIdleTimeoutMs);
            nvs_set_u32(h, "vol_pct", t.volumePct);
            nvs_commit(h);
            nvs_close(h);
        }
    }
    ESP_LOGI(TAG, "Applied audio tuning (nvs=%d): lanPre=%lums warm=%lums ur=%lums udpSil=%lums wssPre=%lums rbuf=%luKB idle=%lums vol=%lu%%",
             persistNvs ? 1 : 0,
             static_cast<unsigned long>(t.musicLanPrebufMs),
             static_cast<unsigned long>(t.musicLanWarmResumeMs),
             static_cast<unsigned long>(t.underrunGraceMs),
             static_cast<unsigned long>(t.silentUdpFlushMs),
             static_cast<unsigned long>(t.musicWssPrebufMs),
             static_cast<unsigned long>(t.udpRcvBufKb),
             static_cast<unsigned long>(t.streamIdleTimeoutMs),
             static_cast<unsigned long>(t.volumePct));
}

void setReferenceCallback(ReferenceCallback cb) { s_refCb = cb; }

}  // namespace nasha::audio_out
