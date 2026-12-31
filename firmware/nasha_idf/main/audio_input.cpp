#include "audio_input.h"
#include "audio_output.h"
#include "nasha_config.h"
#include "protocol.h"
#include "relay_client.h"
#include "driver/i2s_std.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_ns.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include <cmath>
#include <cstring>
#include <string>

namespace nasha::audio_in {

static const char* TAG = "nasha_mic";
static i2s_chan_handle_t s_rxChan = nullptr;
static Config s_cfg;
static Diagnostics s_diag;

// 1st-order IIR high-pass filter (~91 Hz cutoff @ 16 kHz) removes DC offset + fan/desk rumble
// while preserving crisp human speech formants for MultiNet & Whisper.
static constexpr float kHpfAlpha = 0.965f;
static float s_hpfPrevX = 0.0f;
static float s_hpfPrevY = 0.0f;

// WebRTC Noise Suppression (ns_pro, 10 ms frames = 160 samples @ 16 kHz).
// Runs in-line before both MultiNet wake word and PSRAM Whisper STT capture.
static constexpr size_t kNsFrameSamples = 160;
static ns_handle_t s_nsHandle = nullptr;
static SemaphoreHandle_t s_nsMtx = nullptr;
static int16_t s_nsOut[kNsFrameSamples];

static volatile bool s_uploadActive = false;
static volatile bool s_uploadBusy = false;
static std::string s_captureSessionId;
static uint32_t s_uplinkSeq = 1;

// Static DMA scratch + 400 ms PSRAM pre-roll + 8.0 s PSRAM capture & async upload buffers.
// Separating capture from upload lets audioPipelineTask keep reading I2S RX DMA every 20 ms
// with ZERO stalls or overflows!
static int32_t s_raw32[512];
static constexpr size_t kPreRollBytes   = 16000 * 2 * 400 / 1000; // 12.8 KB (400 ms @ 16 kHz mono s16le)
static constexpr size_t kCmdBufCapacity = 16000 * 2 * 8;          // 256 KB (8.0 s matching Android cap)
static constexpr size_t kSendChunkBytes = 2048;                   // 2 KB frames fit smoothly in TCP window
static constexpr float  kTargetSpeechRms = 3800.0f;               // ~-18.7 dBFS sweet spot for Whisper STT
static constexpr float  kMaxAutoGain     = 4.0f;                  // Prevent boosting pure room hiss
static constexpr float  kSafePeakCeiling = 29000.0f;              // Peak-safe headroom (zero clipping)

static uint8_t* s_preRollBuf = nullptr;
static size_t s_preRollHead = 0;
static bool s_preRollFull = false;

static uint8_t* s_cmdBuf = nullptr;
static size_t s_cmdLen = 0;

static uint8_t* s_uploadBuf = nullptr;
static size_t s_uploadLen = 0;
static std::string s_uploadSessionId;
static bool s_uploadSendAudioEnd = false;
static SemaphoreHandle_t s_uploadSem = nullptr;
static TaskHandle_t s_uploadTask = nullptr;

static uint8_t s_nshrFrame[nasha::protocol::kBinaryHeaderSize + kSendChunkBytes];

static void preRollClear() {
    s_preRollHead = 0;
    s_preRollFull = false;
}

static void preRollPush(const uint8_t* data, size_t len) {
    if (!s_preRollBuf || len == 0) return;
    if (len >= kPreRollBytes) {
        std::memcpy(s_preRollBuf, data + (len - kPreRollBytes), kPreRollBytes);
        s_preRollHead = 0;
        s_preRollFull = true;
        return;
    }
    size_t first = kPreRollBytes - s_preRollHead;
    if (first > len) first = len;
    std::memcpy(s_preRollBuf + s_preRollHead, data, first);
    size_t second = len - first;
    if (second > 0) {
        std::memcpy(s_preRollBuf, data + first, second);
    }
    if (s_preRollHead + len >= kPreRollBytes) {
        s_preRollFull = true;
    }
    s_preRollHead = (s_preRollHead + len) % kPreRollBytes;
}

static size_t preRollCopyTo(uint8_t* dst, size_t maxBytes) {
    if (!s_preRollBuf || !dst || maxBytes == 0) return 0;
    size_t avail = s_preRollFull ? kPreRollBytes : s_preRollHead;
    avail &= ~1U;
    if (avail == 0) return 0;
    size_t toCopy = (avail < maxBytes) ? avail : maxBytes;
    toCopy &= ~1U;
    if (!s_preRollFull) {
        size_t start = avail - toCopy;
        std::memcpy(dst, s_preRollBuf + start, toCopy);
    } else {
        size_t start = (s_preRollHead + kPreRollBytes - toCopy) % kPreRollBytes;
        size_t first = kPreRollBytes - start;
        if (first > toCopy) first = toCopy;
        std::memcpy(dst, s_preRollBuf + start, first);
        size_t second = toCopy - first;
        if (second > 0) {
            std::memcpy(dst + first, s_preRollBuf, second);
        }
    }
    return toCopy;
}

static void normalizeUploadBuffer() {
    if (!s_uploadBuf || s_uploadLen < 2) return;
    size_t samples = s_uploadLen / 2;
    auto* pcm = reinterpret_cast<int16_t*>(s_uploadBuf);
    double sumSq = 0.0;
    int32_t peak = 0;
    for (size_t i = 0; i < samples; ++i) {
        int32_t v = pcm[i];
        int32_t av = (v < 0) ? -v : v;
        if (av > peak) peak = av;
        sumSq += static_cast<double>(v) * static_cast<double>(v);
    }
    float rms = std::sqrt(static_cast<float>(sumSq / static_cast<double>(samples)));
    float gain = 1.0f;
    if (rms > 150.0f && peak > 200) {
        gain = kTargetSpeechRms / rms;
        if (gain > kMaxAutoGain) gain = kMaxAutoGain;
        float peakCap = kSafePeakCeiling / static_cast<float>(peak);
        if (gain > peakCap) gain = peakCap;
        if (gain < 1.0f) gain = peakCap < 1.0f ? peakCap : 1.0f;
    }
    if (gain > 1.05f || gain < 0.95f) {
        for (size_t i = 0; i < samples; ++i) {
            float scaled = static_cast<float>(pcm[i]) * gain;
            if (scaled > 32767.0f) scaled = 32767.0f;
            else if (scaled < -32768.0f) scaled = -32768.0f;
            pcm[i] = static_cast<int16_t>(scaled);
        }
    }
    s_diag.lastCmdDurationMs = static_cast<uint32_t>((s_uploadLen * 1000UL) / 32000UL);
    s_diag.lastCmdRms = rms;
    s_diag.lastCmdPeak = static_cast<int16_t>((peak > 32767) ? 32767 : peak);
    s_diag.lastCmdGain = gain;
    ESP_LOGI(TAG, "Prepared STT audio: %.2f s, rawRMS=%.0f, rawPeak=%ld, autoGain=%.2fx",
             static_cast<float>(s_uploadLen) / 32000.0f, rms, static_cast<long>(peak), gain);
}

static void uploadTask(void*) {
    while (true) {
        if (xSemaphoreTake(s_uploadSem, portMAX_DELAY) != pdTRUE) continue;
        if (!s_uploadBuf || s_uploadLen == 0 || s_uploadSessionId.empty() || !nasha::relay::isConnected()) {
            s_uploadLen = 0;
            s_uploadSessionId.clear();
            s_uploadBusy = false;
            s_diag.uploading = false;
            continue;
        }

        normalizeUploadBuffer();
        const size_t total = s_uploadLen;
        const std::string sid = s_uploadSessionId;
        const bool sendEnd = s_uploadSendAudioEnd;
        uint32_t seq = 1;
        bool aborted = false;

        ESP_LOGI(TAG, "Async uplink start: %u bytes (%.2f s) session=%s",
                 static_cast<unsigned>(total), static_cast<float>(total) / 32000.0f, sid.c_str());

        size_t offset = 0;
        while (offset < total && nasha::relay::isConnected()) {
            size_t rem = total - offset;
            size_t chunk = (rem < kSendChunkBytes) ? rem : kSendChunkBytes;
            uint16_t flags = nasha::protocol::kFlagNonSilent |
                             ((offset + chunk >= total) ? nasha::protocol::kFlagEndOfUtterance : 0);
            if (nasha::protocol::encodeBinaryHeader(
                    s_nshrFrame,
                    sizeof(s_nshrFrame),
                    nasha::protocol::kStreamMicUplink16k,
                    seq++,
                    s_cfg.sampleRateHz,
                    sid.c_str(),
                    static_cast<uint16_t>(chunk),
                    flags)) {
                std::memcpy(s_nshrFrame + nasha::protocol::kBinaryHeaderSize, s_uploadBuf + offset, chunk);
                bool ok = nasha::relay::sendBinaryFrame(s_nshrFrame, nasha::protocol::kBinaryHeaderSize + chunk);
                if (!ok) {
                    vTaskDelay(pdMS_TO_TICKS(60));
                    if (!nasha::relay::sendBinaryFrame(s_nshrFrame, nasha::protocol::kBinaryHeaderSize + chunk)) {
                        ESP_LOGW(TAG, "Aborted uplink after send failure at %u/%u",
                                 static_cast<unsigned>(offset), static_cast<unsigned>(total));
                        aborted = true;
                        break;
                    }
                }
            }
            offset += chunk;
            if (offset < total) {
                vTaskDelay(pdMS_TO_TICKS(40)); // Smooth 25 pkt/s pacing (well under 120/s limit)
            }
        }

        // CRITICAL: emit audio_end ONLY after all binary PCM frames have been sent!
        if (!aborted && sendEnd && nasha::relay::isConnected()) {
            nasha::relay::sendControlJson(nasha::protocol::buildControlJson("audio_end", sid.c_str()));
            ESP_LOGI(TAG, "Async uplink complete (%u B) -> sent audio_end", static_cast<unsigned>(total));
        } else if (aborted && nasha::relay::isConnected()) {
            nasha::relay::sendControlJson(nasha::protocol::buildControlJson("cancel", sid.c_str(), "reason", "upload_failed"));
        }

        s_uploadLen = 0;
        s_uploadSessionId.clear();
        s_uploadBusy = false;
        s_diag.uploading = false;
    }
}

static void recreateNsLocked(int mode) {
    if (s_nsHandle) {
        ns_destroy(s_nsHandle);
        s_nsHandle = nullptr;
    }
    if (mode < -1) mode = -1;
    if (mode > 2) mode = 2;
    s_cfg.nsMode = mode;
    s_diag.nsMode = mode;
    if (mode >= 0) {
        s_nsHandle = ns_pro_create(10, mode, static_cast<int>(s_cfg.sampleRateHz));
        if (!s_nsHandle) {
            ESP_LOGW(TAG, "WebRTC ns_pro_create(mode=%d) failed — continuing with HPF only", mode);
            s_cfg.nsMode = -1;
            s_diag.nsMode = -1;
        }
    }
}

esp_err_t init(const Config& cfg) {
    if (s_rxChan) return ESP_OK;
    s_cfg = cfg;
    if (s_cfg.frameSamples > 512) s_cfg.frameSamples = 512;

    if (!s_nsMtx) {
        s_nsMtx = xSemaphoreCreateMutex();
    }
    if (s_nsMtx && xSemaphoreTake(s_nsMtx, pdMS_TO_TICKS(100)) == pdTRUE) {
        recreateNsLocked(s_cfg.nsMode);
        xSemaphoreGive(s_nsMtx);
    }

    if (!s_preRollBuf) {
        s_preRollBuf = static_cast<uint8_t*>(heap_caps_malloc(kPreRollBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    }
    if (!s_cmdBuf) {
        s_cmdBuf = static_cast<uint8_t*>(heap_caps_malloc(kCmdBufCapacity, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    }
    if (!s_uploadBuf) {
        s_uploadBuf = static_cast<uint8_t*>(heap_caps_malloc(kCmdBufCapacity, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    }
    if (!s_preRollBuf || !s_cmdBuf || !s_uploadBuf) {
        ESP_LOGE(TAG, "Failed to allocate PSRAM mic buffers");
        return ESP_ERR_NO_MEM;
    }
    if (!s_uploadSem) {
        s_uploadSem = xSemaphoreCreateBinary();
    }
    if (!s_uploadTask && s_uploadSem) {
        xTaskCreatePinnedToCore(uploadTask, "nasha_upl", 4096, nullptr, 2, &s_uploadTask, 0);
    }

    i2s_chan_config_t chanCfg = I2S_CHANNEL_DEFAULT_CONFIG(I2S_NUM_0, I2S_ROLE_MASTER);
    chanCfg.dma_desc_num = 8;
    chanCfg.dma_frame_num = 320; // 160 ms RX DMA cushion @ 16 kHz
    ESP_ERROR_CHECK(i2s_new_channel(&chanCfg, nullptr, &s_rxChan));

    i2s_std_config_t stdCfg = {
        .clk_cfg = I2S_STD_CLK_DEFAULT_CONFIG(s_cfg.sampleRateHz),
        .slot_cfg = I2S_STD_PHILIPS_SLOT_DEFAULT_CONFIG(I2S_DATA_BIT_WIDTH_32BIT, I2S_SLOT_MODE_MONO),
        .gpio_cfg = {
            .mclk = I2S_GPIO_UNUSED,
            .bclk = NASHA_MIC_SCK_PIN,
            .ws   = NASHA_MIC_WS_PIN,
            .dout = I2S_GPIO_UNUSED,
            .din  = NASHA_MIC_SD_PIN,
            .invert_flags = {
                .mclk_inv = false,
                .bclk_inv = false,
                .ws_inv   = false,
            },
        },
    };
    // INMP441 L/R tied to GND -> LEFT slot
    stdCfg.slot_cfg.slot_mask = I2S_STD_SLOT_LEFT;

    ESP_ERROR_CHECK(i2s_channel_init_std_mode(s_rxChan, &stdCfg));
    ESP_ERROR_CHECK(i2s_channel_enable(s_rxChan));
    ESP_LOGI(TAG, "INMP441 ready: %lu Hz mono LEFT (WS=%d SCK=%d SD=%d shift=%d vad=%.0f HPF=91Hz NS=%d preRoll=400ms cmdBuf=%u KB)",
             static_cast<unsigned long>(s_cfg.sampleRateHz),
             NASHA_MIC_WS_PIN, NASHA_MIC_SCK_PIN, NASHA_MIC_SD_PIN,
             s_cfg.bitShift, s_cfg.vadRmsThreshold, s_cfg.nsMode,
             static_cast<unsigned>(kCmdBufCapacity / 1024));
    return ESP_OK;
}

void deinit() {
    if (s_nsMtx && xSemaphoreTake(s_nsMtx, pdMS_TO_TICKS(200)) == pdTRUE) {
        if (s_nsHandle) {
            ns_destroy(s_nsHandle);
            s_nsHandle = nullptr;
        }
        xSemaphoreGive(s_nsMtx);
    }
    if (s_nsMtx) {
        vSemaphoreDelete(s_nsMtx);
        s_nsMtx = nullptr;
    }
    if (s_uploadTask) {
        vTaskDelete(s_uploadTask);
        s_uploadTask = nullptr;
    }
    if (s_uploadSem) {
        vSemaphoreDelete(s_uploadSem);
        s_uploadSem = nullptr;
    }
    if (s_rxChan) {
        i2s_channel_disable(s_rxChan);
        i2s_del_channel(s_rxChan);
        s_rxChan = nullptr;
    }
    if (s_preRollBuf) { free(s_preRollBuf); s_preRollBuf = nullptr; }
    if (s_cmdBuf)     { free(s_cmdBuf);     s_cmdBuf = nullptr;     s_cmdLen = 0; }
    if (s_uploadBuf)  { free(s_uploadBuf);  s_uploadBuf = nullptr;  s_uploadLen = 0; }
}

esp_err_t readFrame(int16_t* outPcm16, size_t maxSamples, size_t& outSamples, FrameStats& outStats) {
    outSamples = 0;
    outStats = FrameStats{};
    if (!s_rxChan || !outPcm16 || maxSamples == 0) return ESP_ERR_INVALID_STATE;

    size_t want = (maxSamples < s_cfg.frameSamples) ? maxSamples : s_cfg.frameSamples;
    if (want > 512) want = 512;

    size_t bytesRead = 0;
    esp_err_t err = i2s_channel_read(s_rxChan, s_raw32, want * sizeof(int32_t), &bytesRead, pdMS_TO_TICKS(200));
    if (err != ESP_OK) return err;

    size_t n = bytesRead / sizeof(int32_t);
    if (n == 0) return ESP_OK;

    double rawSumSq = 0.0;
    bool clipped = false;
    const int shift = s_cfg.bitShift;

    for (size_t i = 0; i < n; ++i) {
        float x = static_cast<float>(s_raw32[i] >> shift);
        // 1st-order ~91 Hz HPF removes DC offset and low-frequency desk/fan rumble cleanly
        float y = kHpfAlpha * (s_hpfPrevY + x - s_hpfPrevX);
        s_hpfPrevX = x;
        s_hpfPrevY = y;

        int32_t clean = static_cast<int32_t>(y);
        if (clean > 32767) { clean = 32767; clipped = true; }
        else if (clean < -32768) { clean = -32768; clipped = true; }

        outPcm16[i] = static_cast<int16_t>(clean);
        rawSumSq += static_cast<double>(clean) * static_cast<double>(clean);
    }
    const float rawRms = std::sqrt(static_cast<float>(rawSumSq / static_cast<double>(n)));

    // Apply WebRTC Noise Suppression (10 ms = 160-sample subframes) in-line
    if (s_nsMtx && n >= kNsFrameSamples && (n % kNsFrameSamples) == 0 &&
        xSemaphoreTake(s_nsMtx, pdMS_TO_TICKS(10)) == pdTRUE) {
        if (s_nsHandle) {
            for (size_t off = 0; off + kNsFrameSamples <= n; off += kNsFrameSamples) {
                ns_process(s_nsHandle, outPcm16 + off, s_nsOut);
                std::memcpy(outPcm16 + off, s_nsOut, kNsFrameSamples * sizeof(int16_t));
            }
        }
        xSemaphoreGive(s_nsMtx);
    }

    double sumSq = 0.0;
    int16_t peak = 0;
    for (size_t i = 0; i < n; ++i) {
        int16_t sample16 = outPcm16[i];
        int16_t absS = (sample16 == -32768) ? 32767 : static_cast<int16_t>(std::abs(sample16));
        if (absS > peak) peak = absS;
        sumSq += static_cast<double>(sample16) * static_cast<double>(sample16);
    }

    float rms = std::sqrt(static_cast<float>(sumSq / static_cast<double>(n)));
    outSamples = n;
    outStats.rms = rms;
    outStats.peak = peak;
    outStats.clipped = clipped;
    outStats.speechLikely = (rms >= s_cfg.vadRmsThreshold);

    s_diag.lastFrameRawRms = rawRms;
    s_diag.lastFrameRms = rms;
    s_diag.lastFramePeak = peak;
    s_diag.lastFrameClipped = clipped;

    const size_t bytes = n * sizeof(int16_t);
    const bool chimeEcho = nasha::audio_out::isChimePlaying();
    if (s_uploadActive && s_cmdBuf) {
        // Never record the wake chime ping into the command sent to Whisper STT!
        if (!chimeEcho && s_cmdLen + bytes <= kCmdBufCapacity) {
            std::memcpy(s_cmdBuf + s_cmdLen, outPcm16, bytes);
            s_cmdLen += bytes;
        }
    } else if (!nasha::audio_out::isTtsBusy() && !chimeEcho) {
        // Continuously refresh the 400 ms pre-roll ring while speaker is quiet
        preRollPush(reinterpret_cast<const uint8_t*>(outPcm16), bytes);
    }

    return ESP_OK;
}

void setGainShift(int shift) {
    if (shift < 10) shift = 10;
    if (shift > 16) shift = 16;
    s_cfg.bitShift = shift;
}

void setVadThreshold(float rms) {
    if (rms < 100.0f) rms = 100.0f;
    if (rms > 15000.0f) rms = 15000.0f;
    s_cfg.vadRmsThreshold = rms;
}

void setNsMode(int mode) {
    if (s_nsMtx && xSemaphoreTake(s_nsMtx, pdMS_TO_TICKS(200)) == pdTRUE) {
        recreateNsLocked(mode);
        xSemaphoreGive(s_nsMtx);
    }
    ESP_LOGI(TAG, "WebRTC NS mode -> %d (-1=off, 0=mild, 1=medium, 2=aggressive)", s_cfg.nsMode);
}

int getGainShift() { return s_cfg.bitShift; }
float getVadThreshold() { return s_cfg.vadRmsThreshold; }
int getNsMode() { return s_cfg.nsMode; }
Diagnostics getDiagnostics() { return s_diag; }

void setCloudUploadActive(bool active, const char* sessionId, bool includePreRoll, bool sendAudioEnd) {
    if (active && sessionId && sessionId[0] != '\0') {
        s_cmdLen = 0;
        if (includePreRoll && s_cmdBuf) {
            s_cmdLen = preRollCopyTo(s_cmdBuf, kPreRollBytes);
        }
        preRollClear();
        s_captureSessionId = sessionId;
        s_uplinkSeq = 1;
        s_uploadActive = true;
        ESP_LOGI(TAG, "Recording command to PSRAM (session=%s, preRoll=%u B)",
                 s_captureSessionId.c_str(), static_cast<unsigned>(s_cmdLen));
    } else {
        s_uploadActive = false;
        if (sendAudioEnd && s_cmdLen > 0 && s_uploadBuf && !s_uploadBusy && s_uploadSem) {
            std::memcpy(s_uploadBuf, s_cmdBuf, s_cmdLen);
            s_uploadLen = s_cmdLen;
            s_uploadSessionId = s_captureSessionId;
            s_uploadSendAudioEnd = true;
            s_uploadBusy = true;
            s_diag.uploading = true;
            xSemaphoreGive(s_uploadSem);
        } else if (sendAudioEnd && s_uploadBusy) {
            ESP_LOGW(TAG, "Previous upload still busy — dropping overlapping command");
        }
        s_cmdLen = 0;
        s_captureSessionId.clear();
        ESP_LOGI(TAG, "Cloud mic capture stopped (asyncUpload=%d)", sendAudioEnd ? 1 : 0);
    }
}

bool isCloudUploadActive() {
    return s_uploadActive;
}

bool isUploadInProgress() {
    return s_uploadBusy;
}

}  // namespace nasha::audio_in
