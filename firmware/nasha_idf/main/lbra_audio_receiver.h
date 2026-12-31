#pragma once

#include "esp_err.h"
#include <stdint.h>

namespace nasha::lbra_audio {

struct Stats {
    bool running = false;
    bool paired = false;
    bool wsConnected = false;
    bool receiving = false;
    bool playing = false;
    uint32_t sampleRateHz = 48000;
    uint32_t bufferFillPct = 0;
    uint32_t packetsRx = 0;
    uint32_t packetsDropped = 0;
    uint32_t underruns = 0;
    char deviceId[40] = {0};
    char pairingCode[12] = {0};
};

// Starts the dedicated Cloudflare Worker LBRA audio receiver task (exact match to
// Android Mobile-2 CloudflareAudioReceiverClient.kt: nasha-ai /audio/pair,
// /audio/session/join, WSS /audio/connect, LBRA 24-byte header, source_silence,
// stop, and live receiver_telemetry).
esp_err_t start(const char* baseHost = "nasha-ai.navaneethakrishnan0307.workers.dev");
void stop();

// Requests a fresh 6-character pairing code from nasha-ai (prints to log + TFT).
bool requestPairingCode(bool forceRefresh = true);

// Wakes the paused LBRA poller on demand (e.g. when media_control "play" arrives)
// without enabling noisy polling at boot.
void wakePolling();

// Notifies LBRA of Wi-Fi link changes so it pauses TLS polling cleanly during reconnects.
void onWifiStateChanged(bool up);

Stats getStats();

}  // namespace nasha::lbra_audio
