#pragma once

#include "esp_err.h"
#include <stdint.h>

namespace nasha::display {

enum class Mode {
    BOOT,
    PAIRING,
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    REMINDER,
    MUSIC,
    NOTIFICATION,
    WIFI_SETUP
};

esp_err_t init();
bool isReady();

void setBotName(const char* name);
void setStatusInfo(bool wifiConnected, bool relayConnected, bool appOnline, const char* ipStr);
void showMode(Mode mode, const char* line1 = nullptr, const char* line2 = nullptr);
void showPairingCode(const char* code, const char* ipStr);
void showReminder(const char* title, const char* timeStr);
void showNotification(const char* title, const char* body);
void showNowPlaying(const char* track, const char* artist);
void showWifiSetup(const char* apSsid, const char* apIp);
void blitRgb565(uint16_t x, uint16_t y, uint16_t w, uint16_t h, const uint16_t* pixels);

// Full-screen Animation Studio rendering (aspect-fit centered on pure black 320x240)
void setAnimationActive(bool active);
void clearFullScreen();
void renderAnimationFrame(
    const uint8_t* framePtr,
    uint16_t aw,
    uint16_t ah,
    uint8_t pixelFormat,
    uint16_t monoFgRgb565,
    uint16_t monoBgRgb565
);

}  // namespace nasha::display
