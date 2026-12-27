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
    float snrRatioTrigger    = 3.0f;    // Speech RMS must exceed noiseFloor * ratio
    float minTriggerRms      = 850.0f;  // Absolute floor for quiet rooms (1 m)
    float maxTriggerRms      = 28000.0f;
    uint32_t minSpeechMs     = 260;     // Ignore brief pops / clicks
    uint32_t endSilenceMs    = 900;     // Silence hangover before audio_end
    uint32_t maxCommandMs    = 6000;    // Safety cap per command
    uint32_t cooldownMs      = 1800;    // Prevent double triggers
    float echoRefSuppressRms = 400.0f;  // Suppress wake while speaker outputs sound
    bool autoTriggerOnVad    = false;   // Keep false until custom "Hello Nasha" model is loaded
};

struct Diagnostics {
    float noiseFloorRms = 0.0f;
    float lastSpeechRms = 0.0f;
    float lastRefRms = 0.0f;
    uint32_t triggerCount = 0;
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

// Feed speaker playback reference RMS for single-mic echo gating / future ESP-SR AEC.
void onSpeakerReference(const int16_t* pcm16, size_t samples, uint32_t sampleRateHz);

State getState();
Diagnostics getDiagnostics();
const char* getActiveSessionId();
void setConfig(const Config& cfg);
Config getConfig();

}  // namespace nasha::wake
