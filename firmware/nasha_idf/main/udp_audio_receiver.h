#pragma once

#include "esp_err.h"
#include <stdint.h>

namespace nasha::udp_audio {

struct Stats {
    bool running = false;
    bool receiving = false;
    bool playing = false;
    uint32_t sampleRateHz = 24000;
    uint32_t packetsRx = 0;
    uint32_t packetsDropped = 0;
    uint32_t packetsSilent = 0;
    uint32_t underruns = 0;
    uint32_t bufferFillPct = 0;
    int64_t lastPacketMs = 0;
};

// Starts the dedicated local Wi-Fi UDP audio receiver on port 8888 (LBAU protocol, 28-byte header + CRC32).
// Matches Android LocalWifiAudioReceiverClient.kt for low-latency (<2 ms LAN), zero-break music playback.
esp_err_t start(uint16_t port = 8888);
void stop();
Stats getStats();
void clearBuffer();
void applyTuning(uint32_t rcvBufKb, uint32_t streamTimeoutMs);

}  // namespace nasha::udp_audio
