#pragma once

#include "esp_err.h"
#include <stddef.h>
#include <stdint.h>

namespace nasha::audio_out {

esp_err_t init();
void deinit();

// Enqueues a decoded NSHR downlink binary frame (24 kHz mono s16le PCM, SYNC, or STOP).
void handleBinaryFrame(const uint8_t* data, size_t len);

// Marks start/end of a TTS utterance from JSON control messages (tts_start / tts_end / cancel).
void startUtterance();
void endUtterance();
void cancelAndClear();

// Direct local Wi-Fi UDP music stream API (LBAU receiver -> 24 kHz mono s16le ring buffer).
// Automatically yields to Kokoro TTS voice replies so Nasha's voice is never interrupted.
void startMusicStream(bool isLanUdp = true);
void pushMusicPcm24k(const uint8_t* pcm24k, size_t len, bool isNonSilent = true, bool isLanUdp = true);
void pauseMusicStream();
void endMusicStream();

bool isPlaying();
bool isStreaming();
bool isMusicPaused();
float getAudioLevel();
uint32_t getBufferFillPct();
void setVolume(float vol); // 0.0 .. 1.0
float getVolume();
void setMuted(bool muted);
bool isMuted();
void setDucking(bool ducked);
void playChime(const char* presetName);
uint32_t getPacketsReceived();
uint32_t getPacketsDropped();
uint32_t getUnderrunCount();

// Optional reference tap for Phase 9 AEC (called with played 16-bit mono samples).
using ReferenceCallback = void(*)(const int16_t* pcm16, size_t samples, uint32_t sampleRateHz);
void setReferenceCallback(ReferenceCallback cb);

}  // namespace nasha::audio_out
