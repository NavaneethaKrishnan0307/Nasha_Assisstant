#pragma once

#include "audio_input.h"
#include "esp_err.h"
#include <stddef.h>
#include <stdint.h>

namespace nasha::wake {

enum class State {
    LOCAL_LISTENING = 0,  // Zero cloud upload
    CAPTURING_COMMAND,    // Wake triggered -> streaming 16 kHz NSHR to Android
    WAITING_RESPONSE,     // Waiting for Android STT / Gemma / Kokoro
    PLAYING_RESPONSE,     // MAX98357A speaking (echo gate active)
};

struct Config {
    float snrRatioTrigger    = 3.5f;    // Speech RMS must exceed noiseFloor * ratio
    float minTriggerRms      = 280.0f;  // Min sustained speech RMS (post-NS) required to accept "nasha" wake
    float maxTriggerRms      = 28000.0f;
    uint32_t minSpeechMs     = 100;     // Require sustained speech (>=100 ms) so clicks/taps can't open the gate
    uint32_t endSilenceMs    = 1300;    // Natural pause tolerance before audio_end
    uint32_t followUpTimeoutMs = 7000;  // Wait window for follow-up question after TTS reply
    uint32_t maxCommandMs    = 8000;    // Match Android 8.0 s command buffer cap
    uint32_t cooldownMs      = 1500;    // Prevent double triggers
    float echoRefSuppressRms = 400.0f;  // Suppress wake while speaker outputs sound
    bool autoTriggerOnVad    = false;   // Keep false — use ESP-SR MultiNet "nasha"
    bool continuousListening = true;    // Multi-turn follow-up after each reply (say "thanks"/"stop"/"bye" or pause to exit)
    uint32_t maxFollowUpTurns = 6;      // Safety cap so background TV/noise cannot loop forever
};

struct Diagnostics {
    float noiseFloorRms = 0.0f;
    float lastSpeechRms = 0.0f;
    float lastRefRms = 0.0f;
    uint32_t triggerCount = 0;
    uint32_t followUpCount = 0;
    uint32_t echoSuppressedCount = 0;
    uint32_t cooldownSuppressedCount = 0;
};

esp_err_t init(const Config& cfg = Config());

// Feed each 20 ms 16 kHz frame from audio_input::readFrame().
// Returns true on the frame where a wake trigger transitions to CAPTURING_COMMAND.
bool processMicFrame(const int16_t* pcm16, size_t samples, const nasha::audio_in::FrameStats& stats);

// Manual trigger (e.g., TOUCH_HAPPY GPIO 1 or verified ESP-SR WakeNet/MultiNet callback).
void triggerWake(const char* reason);

// Force immediate cancel/stop (TOUCH_ANGRY GPIO 2 or cloud "cancel" message).
void cancelActiveSession(const char* reason);

// Clear accumulated wake-word / MultiNet buffers (e.g. when pausing/resuming mic outside HOME).
void resetDetector();

// Mark current turn to return to standby IDLE after Nasha finishes speaking (e.g. user said "bye").
void requestExitAfterPlayback();

// Runtime toggle for continuous follow-up listening after each reply.
void setContinuousListening(bool enabled);
bool isContinuousListening();

// Runtime tuning for ESP-SR MultiNet wake-word threshold (0.05..0.95, lower = more sensitive).
void setDetThreshold(float thr);
float getDetThreshold();

// Runtime tuning for minimum post-NS speech RMS required to accept a wake match.
void setMinWakeRms(float rms);
float getMinWakeRms();

// Feed speaker playback reference RMS for single-mic echo gating / future ESP-SR AEC.
void onSpeakerReference(const int16_t* pcm16, size_t samples, uint32_t sampleRateHz);

// Optional callback for local offline MultiNet6 commands (IDs 101..112).
using OfflineCommandCallback = void(*)(const char* phrase);
void setOfflineCommandCallback(OfflineCommandCallback cb);

State getState();
Diagnostics getDiagnostics();
const char* getActiveSessionId();
void setConfig(const Config& cfg);
Config getConfig();

}  // namespace nasha::wake
