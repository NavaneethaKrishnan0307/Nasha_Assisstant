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
    int bitShift = 15;            // Balanced INMP441 sensitivity (noise floor below VAD, clipping-safe; auto-gain boosts speech)
    float vadRmsThreshold = 650.0f;
    int nsMode = 1;               // WebRTC noise suppression: -1=off, 0=mild, 1=medium (best for MultiNet), 2=aggressive
};

struct Diagnostics {
    float lastFrameRms = 0.0f;
    float lastFrameRawRms = 0.0f; // Before WebRTC NS (to verify dB reduction live)
    int16_t lastFramePeak = 0;
    bool lastFrameClipped = false;
    int nsMode = 1;
    uint32_t lastCmdDurationMs = 0;
    float lastCmdRms = 0.0f;
    int16_t lastCmdPeak = 0;
    float lastCmdGain = 1.0f;
    bool uploading = false;
};

esp_err_t init(const Config& cfg = Config());
void deinit();

// Reads one frame (320 samples = 20 ms) of 16 kHz mono signed 16-bit LE PCM from INMP441.
esp_err_t readFrame(int16_t* outPcm16, size_t maxSamples, size_t& outSamples, FrameStats& outStats);

// Runtime tuning for 1 m quiet / TV / music calibration (no reflash needed).
void setGainShift(int shift);
void setVadThreshold(float rms);
void setNsMode(int mode); // -1=off, 0=mild, 1=medium, 2=aggressive
int getGainShift();
float getVadThreshold();
int getNsMode();
Diagnostics getDiagnostics();

// Strictly gate cloud upload: NEVER upload continuous mic audio when false.
// When starting, includePreRoll=true prepends the last ~400 ms so the opening syllable isn't clipped.
// When stopping, sendAudioEnd=true sends "audio_end" AFTER the async upload task finishes all chunks.
void setCloudUploadActive(bool active, const char* sessionId = nullptr, bool includePreRoll = true, bool sendAudioEnd = false);
bool isCloudUploadActive();
bool isUploadInProgress();

}  // namespace nasha::audio_in
