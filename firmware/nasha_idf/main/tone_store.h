#pragma once

#include "esp_err.h"
#include <stddef.h>
#include <stdint.h>
#include <string>

namespace nasha::tone_store {

static constexpr uint32_t kSampleRateHz  = 24000;
static constexpr uint32_t kMaxDurationMs = 10000; // 10 seconds max custom tone
static constexpr size_t   kMaxToneBytes  = (kSampleRateHz * (kMaxDurationMs / 1000U)) * 2U; // 480,000 B

struct ToneSaveResult {
    bool ok = false;
    std::string id;
    std::string name;
    size_t sizeBytes = 0;
    uint32_t durationMs = 0;
    std::string error;
};

// Mounts /sdcard on shared SPI2_HOST (CS = GPIO 15, 4 MHz). Never fails boot if no SD card.
esp_err_t init();
bool isMounted();
bool hasTone(const std::string& id);

// Returns JSON: {mounted, totalBytes, freeBytes, maxBytes, maxSeconds, tones:[{id,name,sizeBytes,durationMs}]}
std::string listTonesJson();

// Streamed save API (zero 480 KB RAM buffer required). Call under HTTP upload handler.
bool beginSave(const std::string& rawId, const std::string& displayName, std::string& outSafeId, std::string& outErr);
bool writeSaveChunk(const uint8_t* data, size_t len, std::string& outErr);
ToneSaveResult finishSave();
void abortSave();

// Deletes a tone from /sdcard/tones/ and updates index.json.
bool deleteTone(const std::string& rawId, std::string& outErr);

// Asynchronous playback from /sdcard/tones/<id>.pcm (non-blocking for WS/HTTP tasks).
// Returns false immediately if SD is unmounted or tone ID does not exist.
bool playToneAsync(const std::string& rawId, int volumePct = -1);
bool isPlaying();
void stopPlayback();
uint32_t getToneDurationMs(const std::string& rawId);

}  // namespace nasha::tone_store
