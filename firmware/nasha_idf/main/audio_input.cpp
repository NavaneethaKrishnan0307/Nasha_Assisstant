#include "audio_input.h"
#include "nasha_config.h"
#include "protocol.h"
#include "relay_client.h"
#include "driver/i2s_std.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include <cmath>
#include <cstring>
#include <string>

namespace nasha::audio_in {

static const char* TAG = "nasha_mic";
static i2s_chan_handle_t s_rxChan = nullptr;
static Config s_cfg;
static float s_dcOffset = 0.0f;
static bool s_uploadActive = false;
static std::string s_uploadSessionId;
static uint32_t s_uplinkSeq = 1;

// Static DMA scratch + 224 KB PSRAM command buffer (~7 seconds @ 16 kHz mono s16le).
// Buffering locally during speech and sending cleanly at audio_end eliminates ALL
// real-time TLS transport_poll_write disconnects and ws-client lock timeouts!
static int32_t s_raw32[512];
static constexpr size_t kCmdBufCapacity = 16000 * 2 * 7; // 224 KB in PSRAM
static uint8_t* s_cmdBuf = nullptr;
static size_t s_cmdLen = 0;
static constexpr size_t kSendChunkBytes = 2048; // 2 KB frames fit smoothly in TCP window
static uint8_t s_nshrFrame[nasha::protocol::kBinaryHeaderSize + kSendChunkBytes];

static void uploadBufferedCommandPaced() {
    if (!s_cmdBuf || s_cmdLen == 0 || s_uploadSessionId.empty() || !nasha::relay::isConnected()) {
        s_cmdLen = 0;
        return;
    }
    ESP_LOGI(TAG, "Uploading %u bytes (%.2f s) to nasha-relay...",
             static_cast<unsigned>(s_cmdLen),
             static_cast<float>(s_cmdLen) / 32000.0f);
    size_t offset = 0;
    while (offset < s_cmdLen && nasha::relay::isConnected()) {
        size_t rem = s_cmdLen - offset;
        size_t chunk = (rem < kSendChunkBytes) ? rem : kSendChunkBytes;
        uint16_t flags = nasha::protocol::kFlagNonSilent |
                         ((offset + chunk >= s_cmdLen) ? nasha::protocol::kFlagEndOfUtterance : 0);
        if (nasha::protocol::encodeBinaryHeader(
                s_nshrFrame,
                sizeof(s_nshrFrame),
                nasha::protocol::kStreamMicUplink16k,
                s_uplinkSeq++,
                s_cfg.sampleRateHz,
                s_uploadSessionId.c_str(),
                static_cast<uint16_t>(chunk),
                flags)) {
            std::memcpy(s_nshrFrame + nasha::protocol::kBinaryHeaderSize, s_cmdBuf + offset, chunk);
            bool ok = nasha::relay::sendBinaryFrame(s_nshrFrame, nasha::protocol::kBinaryHeaderSize + chunk);
            if (!ok) {
                // Retry once after brief pause if ws-client lock was busy
                vTaskDelay(pdMS_TO_TICKS(80));
                if (!nasha::relay::sendBinaryFrame(s_nshrFrame, nasha::protocol::kBinaryHeaderSize + chunk)) {
                    ESP_LOGW(TAG, "Aborted uplink after send failure at %u/%u",
                             static_cast<unsigned>(offset), static_cast<unsigned>(s_cmdLen));
                    break;
                }
            }
        }
        offset += chunk;
        vTaskDelay(pdMS_TO_TICKS(60)); // Smooth 16 pkt/sec pacing -> rock-solid TLS!
    }
    s_cmdLen = 0;
}

esp_err_t init(const Config& cfg) {
    if (s_rxChan) return ESP_OK;
    s_cfg = cfg;
    if (s_cfg.frameSamples > 512) s_cfg.frameSamples = 512;

    if (!s_cmdBuf) {
        s_cmdBuf = static_cast<uint8_t*>(heap_caps_malloc(kCmdBufCapacity, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
        if (!s_cmdBuf) {
            ESP_LOGE(TAG, "Failed to allocate %u-byte PSRAM command buffer", static_cast<unsigned>(kCmdBufCapacity));
            return ESP_ERR_NO_MEM;
        }
    }

    i2s_chan_config_t chanCfg = I2S_CHANNEL_DEFAULT_CONFIG(I2S_NUM_0, I2S_ROLE_MASTER);
    chanCfg.dma_desc_num = 6;
    chanCfg.dma_frame_num = 320;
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
    ESP_LOGI(TAG, "INMP441 ready: %lu Hz mono LEFT (WS=%d SCK=%d SD=%d shift=%d vad=%.0f, cmdBuf=%u KB PSRAM)",
             static_cast<unsigned long>(s_cfg.sampleRateHz),
             NASHA_MIC_WS_PIN, NASHA_MIC_SCK_PIN, NASHA_MIC_SD_PIN,
             s_cfg.bitShift, s_cfg.vadRmsThreshold,
             static_cast<unsigned>(kCmdBufCapacity / 1024));
    return ESP_OK;
}

void deinit() {
    if (s_rxChan) {
        i2s_channel_disable(s_rxChan);
        i2s_del_channel(s_rxChan);
        s_rxChan = nullptr;
    }
    if (s_cmdBuf) {
        free(s_cmdBuf);
        s_cmdBuf = nullptr;
        s_cmdLen = 0;
    }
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

    double sumSq = 0.0;
    int16_t peak = 0;
    bool clipped = false;
    const int shift = s_cfg.bitShift;

    for (size_t i = 0; i < n; ++i) {
        int32_t s = s_raw32[i] >> shift;
        if (s > 32767) { s = 32767; clipped = true; }
        else if (s < -32768) { s = -32768; clipped = true; }

        s_dcOffset = s_dcOffset * 0.995f + static_cast<float>(s) * 0.005f;
        int32_t clean = static_cast<int32_t>(static_cast<float>(s) - s_dcOffset);
        if (clean > 32767) { clean = 32767; clipped = true; }
        else if (clean < -32768) { clean = -32768; clipped = true; }

        int16_t sample16 = static_cast<int16_t>(clean);
        outPcm16[i] = sample16;

        int16_t absS = (sample16 == -32768) ? 32767 : static_cast<int16_t>(std::abs(sample16));
        if (absS > peak) peak = absS;
        sumSq += static_cast<double>(clean) * static_cast<double>(clean);
    }

    float rms = std::sqrt(static_cast<float>(sumSq / static_cast<double>(n)));
    outSamples = n;
    outStats.rms = rms;
    outStats.peak = peak;
    outStats.clipped = clipped;
    outStats.speechLikely = (rms >= s_cfg.vadRmsThreshold);

    // Record cleanly into PSRAM while command session is active (zero TLS contention!)
    if (s_uploadActive && s_cmdBuf) {
        size_t bytes = n * sizeof(int16_t);
        if (s_cmdLen + bytes <= kCmdBufCapacity) {
            std::memcpy(s_cmdBuf + s_cmdLen, outPcm16, bytes);
            s_cmdLen += bytes;
        }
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

int getGainShift() { return s_cfg.bitShift; }
float getVadThreshold() { return s_cfg.vadRmsThreshold; }

void setCloudUploadActive(bool active, const char* sessionId) {
    if (active && sessionId && sessionId[0] != '\0') {
        s_cmdLen = 0;
        s_uploadSessionId = sessionId;
        s_uplinkSeq = 1;
        s_uploadActive = true;
        ESP_LOGI(TAG, "Recording command to PSRAM (session=%s)", s_uploadSessionId.c_str());
    } else {
        s_uploadActive = false;
        uploadBufferedCommandPaced();
        s_uploadSessionId.clear();
        ESP_LOGI(TAG, "Cloud mic uplink DISABLED (local listening only)");
    }
}

bool isCloudUploadActive() {
    return s_uploadActive;
}

}  // namespace nasha::audio_in
