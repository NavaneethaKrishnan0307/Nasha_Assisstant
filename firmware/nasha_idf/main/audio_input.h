#pragma once

#include "esp_err.h"
#include <stddef.h>
#include <stdint.h>

namespace nasha::audio_in {

struct FrameStats {
    float rms = 0.0f;
    int16_t peak = 0;
    bool clipped = false;
    bool speechLikely = false;
};

struct Config {
    uint32_t sampleRateHz = 16000;
    size_t frameSamples = 320;    // 20 ms @ 16 kHz (batched 5x = 100 ms / 10 pkt/sec over WSS)
    int bitShift = 14;            // Verified clean INMP441 shift (matches Arduino; zero clipping)
    float vadRmsThreshold = 900.0f;
};

esp_err_t init(const Config& cfg = Config());
void deinit();

// Reads one frame (320 samples = 20 ms) of 16 kHz mono signed 16-bit LE PCM from INMP441.
esp_err_t readFrame(int16_t* outPcm16, size_t maxSamples, size_t& outSamples, FrameStats& outStats);

// Runtime tuning for 1 m quiet / TV / music calibration (no reflash needed).
void setGainShift(int shift);
void setVadThreshold(float rms);
int getGainShift();
float getVadThreshold();

// Strictly gate cloud upload: NEVER upload continuous mic audio when false.
void setCloudUploadActive(bool active, const char* sessionId = nullptr);
bool isCloudUploadActive();

}  // namespace nasha::audio_in
