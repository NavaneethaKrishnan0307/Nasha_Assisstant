#pragma once

#include "esp_err.h"
#include <stdint.h>

namespace nasha::touch {

enum class EventType : uint8_t {
    NONE = 0,
    TAP,
    SWIPE_UP,
    SWIPE_DOWN,
    SWIPE_LEFT,
    SWIPE_RIGHT
};

struct Event {
    EventType type = EventType::NONE;
    int x = 0;
    int y = 0;
    int rawX = 0;
    int rawY = 0;
};

struct Calibration {
    int xMin = 240;
    int xMax = 3850;
    int yMin = 240;
    int yMax = 3850;
    bool swapXY = false;
    bool invertX = true; // Matches MADCTL=0x40 on 2.4" ILI9341+XPT2046 panel (fixes L<->R!)
    bool invertY = false;
};

// Initializes XPT2046 SPI device on shared SPI2_HOST (NASHA_TOUCH_SPI_CS = GPIO 14).
// Safe even when touch panel is unconnected (filters z <= 120 or z >= 3950 noise).
esp_err_t init();
bool isReady();
bool readRaw(int& outX, int& outY, int& outZ);
void logRawDiagnostic();
bool pollEvent(Event& outEvt);

const Calibration& getCalibration();
void setCalibration(const Calibration& cal);
void startCalibrationWizard();

}  // namespace nasha::touch
