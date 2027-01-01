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

// Direct local Wi-Fi HTTP TTS API (POST /audio/tts -> 24 kHz mono s16le PSRAM ring buffer).
void startLanTts();
void startRemoteTts(size_t expectedBytes = 0);
void pushTtsPcm24k(const uint8_t* pcm24k, size_t len);
void endLanTts();

// Direct local Wi-Fi UDP music stream API (LBAU receiver -> 24 kHz mono s16le ring buffer).
// Automatically yields to Kokoro TTS voice replies so Nasha's voice is never interrupted.
void startMusicStream(bool isLanUdp = true);
void pushMusicPcm24k(const uint8_t* pcm24k, size_t len, bool isNonSilent = true, bool isLanUdp = true);
void pauseMusicStream();
void endMusicStream();

bool isPlaying();
bool isStreaming();
bool isTtsBusy();
bool isMusicPaused();
bool isMusicLanUdp();
float getAudioLevel();
uint32_t getBufferFillPct();
uint32_t getBufferedMs();
void setVolume(float vol); // 0.0 .. 1.0
float getVolume();
void setToneVolume(float vol); // Live 0.0 .. 1.0 applied during notification tones
float getToneVolume();
void setMuted(bool muted);
bool isMuted();
void setDucking(bool ducked);
void playChime(const char* presetName, int volumePct = -1);
void playWakeChime();
void playExitChime();
bool isChimePlaying();
// Streaming custom SD-card notification tone playback (24 kHz mono s16le).
void beginTonePlayback(uint32_t durationMs);
void pushTonePcm24k(const int16_t* pcm, size_t samples);
void endTonePlayback();
bool isToneGuardActive();
uint32_t getPacketsReceived();
uint32_t getPacketsDropped();
uint32_t getUnderrunCount();

// Runtime-adjustable audio buffering & silence-flush tuning (persisted in NVS "nasha_tune").
// Defaults match exact tuned 7ed4a25 values.
struct AudioTuning {
    uint32_t musicLanPrebufMs = 450;       // 100..3000 ms (anti-stall ready!)
    uint32_t musicLanWarmResumeMs = 320;   // 80..2500 ms
    uint32_t underrunGraceMs = 150;        // 50..400 ms
    uint32_t silentUdpFlushMs = 700;       // 200..2000 ms (20 ms chunks)
    uint32_t musicWssPrebufMs = 10000;     // 2000..15000 ms
    uint32_t silentWssFlushMs = 3000;      // 1000..6000 ms (200 ms chunks)
    uint32_t udpRcvBufKb = 64;             // 32..96 KB
    uint32_t streamIdleTimeoutMs = 4000;   // 2000..8000 ms
    uint32_t volumePct = 85;               // 0..100 %
};

AudioTuning getTuning();
void setTuning(const AudioTuning& t, bool persistNvs = true);

// Optional reference tap for Phase 9 AEC (called with played 16-bit mono samples).
using ReferenceCallback = void(*)(const int16_t* pcm16, size_t samples, uint32_t sampleRateHz);
void setReferenceCallback(ReferenceCallback cb);

}  // namespace nasha::audio_out
