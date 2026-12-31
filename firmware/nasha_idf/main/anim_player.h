#pragma once

#include <stddef.h>
#include <stdint.h>
#include <string>

namespace nasha::anim {

using EventCallback = void (*)(const std::string& json);

struct Status {
    bool ready = false;
    bool playing = false;
    bool rxActive = false;
    uint16_t width = 0;
    uint16_t height = 0;
    uint8_t fps = 10;
    uint16_t frameCount = 0;
    uint32_t totalBytes = 0;
    uint32_t rxBytes = 0;
    uint32_t crc32 = 0;
    uint32_t freePsramBytes = 0;
    uint32_t maxAllocBytes = 0;
    char lastError[64] = "";
};

// Initialize mutex + background full-screen playback task (safe to call multiple times).
void init();

// Optional callback for async JSON anim_control events (e.g. forwarded over nasha-relay).
void setRelayEventCallback(EventCallback cb);

// Returns true if the packet starts with LBST, LBDT, or LBED.
bool isAnimPacket(const uint8_t* data, size_t len);

// Process one complete packet (used directly by WSS binary frames).
// When fromRelay=true, emits JSON anim_control ACKs (start_ok, progress, verified, error).
bool handlePacket(const uint8_t* pkt, size_t len, bool fromRelay = false);

// Stream arbitrary byte chunks (used by HTTP POST /upload).
void resetHttpStaging();
void setPendingName(const char* name);
void feedBytes(const uint8_t* data, size_t len);

// Cancel any in-progress transfer and free its buffer cleanly.
void abortRx(bool notifyRelay = false);

// Playback control: "play", "pause", "stop", "clear", "abort", "status".
// Returns false only for an unknown action.
bool control(const char* action, std::string& outMessage);

// Snapshot current player/PSRAM state.
Status getStatus();
std::string buildStatusJson(const char* eventName = nullptr);

}  // namespace nasha::anim
