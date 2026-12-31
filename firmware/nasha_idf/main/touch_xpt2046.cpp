#include "touch_xpt2046.h"
#include "display_ili9341.h"
#include "nasha_config.h"
#include "driver/spi_master.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "nvs.h"
#include <algorithm>
#include <cmath>
#include <cstdlib>

namespace nasha::touch {

static const char* TAG = "nasha_touch";
static const char* kNvsNs = "nasha_tch";

static spi_device_handle_t s_spi = nullptr;
static bool s_ready = false;
static Calibration s_cal;

static bool s_pressed = false;
static int s_downX = 0, s_downY = 0;
static int s_lastX = 0, s_lastY = 0;
static int s_lastRawX = 0, s_lastRawY = 0;
static int64_t s_downMs = 0;
static int64_t s_lastEmitMs = 0;
static int s_missCount = 0;

static void loadCal() {
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READONLY, &h) != ESP_OK) return;
    uint8_t ver = 0;
    if (nvs_get_u8(h, "ver", &ver) != ESP_OK || ver < 2) {
        nvs_close(h);
        return; // Upgrade to v2 defaults (invertX=true fixes mirrored left/right taps!)
    }
    int32_t v = 0;
    if (nvs_get_i32(h, "xmin", &v) == ESP_OK) s_cal.xMin = v;
    if (nvs_get_i32(h, "xmax", &v) == ESP_OK) s_cal.xMax = v;
    if (nvs_get_i32(h, "ymin", &v) == ESP_OK) s_cal.yMin = v;
    if (nvs_get_i32(h, "ymax", &v) == ESP_OK) s_cal.yMax = v;
    uint8_t b = 0;
    if (nvs_get_u8(h, "sw", &b) == ESP_OK) s_cal.swapXY = (b != 0);
    if (nvs_get_u8(h, "ix", &b) == ESP_OK) s_cal.invertX = (b != 0);
    if (nvs_get_u8(h, "iy", &b) == ESP_OK) s_cal.invertY = (b != 0);
    nvs_close(h);
}

static void saveCal() {
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READWRITE, &h) != ESP_OK) return;
    nvs_set_u8(h, "ver", 2);
    nvs_set_i32(h, "xmin", s_cal.xMin);
    nvs_set_i32(h, "xmax", s_cal.xMax);
    nvs_set_i32(h, "ymin", s_cal.yMin);
    nvs_set_i32(h, "ymax", s_cal.yMax);
    nvs_set_u8(h, "sw", s_cal.swapXY ? 1 : 0);
    nvs_set_u8(h, "ix", s_cal.invertX ? 1 : 0);
    nvs_set_u8(h, "iy", s_cal.invertY ? 1 : 0);
    nvs_commit(h);
    nvs_close(h);
}

static uint16_t readCmdLocked(uint8_t cmd) {
    uint8_t tx[3] = {cmd, 0x00, 0x00};
    uint8_t rx[3] = {0, 0, 0};
    spi_transaction_t t = {};
    t.length = 24;
    t.tx_buffer = tx;
    t.rx_buffer = rx;
    if (spi_device_transmit(s_spi, &t) != ESP_OK) return 0;
    return static_cast<uint16_t>(((rx[1] << 8) | rx[2]) >> 3) & 0x0FFF;
}

esp_err_t init() {
    if (s_ready) return ESP_OK;
    loadCal();
    // Shared SPI2_HOST must already be initialized by display::init().
    spi_device_interface_config_t dev = {};
    dev.clock_speed_hz = 2 * 1000 * 1000; // XPT2046 max ~2.5 MHz
    dev.mode = 0;
    dev.spics_io_num = NASHA_TOUCH_SPI_CS;
    dev.queue_size = 2;
    esp_err_t err = spi_bus_add_device(SPI2_HOST, &dev, &s_spi);
    if (err != ESP_OK) {
        ESP_LOGW(TAG, "XPT2046 SPI attach failed: %s (touch disabled)", esp_err_to_name(err));
        return err;
    }
    s_ready = true;
    ESP_LOGI(TAG, "XPT2046 touch ready on GPIO %d (shared SPI2_HOST)", NASHA_TOUCH_SPI_CS);
    return ESP_OK;
}

bool isReady() { return s_ready; }

bool readRaw(int& outX, int& outY, int& outZ) {
    if (!s_ready || !s_spi) return false;
    // Generous lock wait so 320x240 DMA flushes never drop a light tap
    if (!nasha::display::lockBus(150)) return false;

    uint16_t z1 = readCmdLocked(0xB1); // Z1
    uint16_t z2 = readCmdLocked(0xC1); // Z2
    int z = static_cast<int>(z1) + 4095 - static_cast<int>(z2);
    if (z < 25 || z > 4050 || z1 < 3 || z1 >= 4092) {
        nasha::display::unlockBus();
        outZ = z;
        return false;
    }
    int x = readCmdLocked(0xD0); // Single fast X sample
    int y = readCmdLocked(0x90); // Single fast Y sample
    nasha::display::unlockBus();

    outX = x;
    outY = y;
    outZ = z;
    if (outX < 25 || outX > 4070 || outY < 25 || outY > 4070) return false;
    return true;
}

void logRawDiagnostic() {
    if (!s_ready || !s_spi) {
        ESP_LOGW(TAG, "Touch not initialized");
        return;
    }
    if (!nasha::display::lockBus(150)) {
        ESP_LOGW(TAG, "SPI busy");
        return;
    }
    uint16_t z1 = readCmdLocked(0xB1);
    uint16_t z2 = readCmdLocked(0xC1);
    uint16_t rx = readCmdLocked(0xD0);
    uint16_t ry = readCmdLocked(0x90);
    nasha::display::unlockBus();
    int z = static_cast<int>(z1) + 4095 - static_cast<int>(z2);
    ESP_LOGI(TAG, "Touch RAW: z1=%u z2=%u z=%d x=%u y=%u (threshold: z>=25 z1>=3)",
             z1, z2, z, rx, ry);
}

static void mapToScreen(int rawX, int rawY, int& sx, int& sy) {
    int mx = s_cal.swapXY ? rawY : rawX;
    int my = s_cal.swapXY ? rawX : rawY;
    int xr = std::max(1, s_cal.xMax - s_cal.xMin);
    int yr = std::max(1, s_cal.yMax - s_cal.yMin);
    int x = ((mx - s_cal.xMin) * 320) / xr;
    int y = ((my - s_cal.yMin) * 240) / yr;
    if (s_cal.invertX) x = 319 - x;
    if (s_cal.invertY) y = 239 - y;
    sx = std::max(0, std::min(319, x));
    sy = std::max(0, std::min(239, y));
}

bool pollEvent(Event& outEvt) {
    outEvt.type = EventType::NONE;
    if (!s_ready) return false;

    int rx = 0, ry = 0, rz = 0;
    bool down = readRaw(rx, ry, rz);
    int64_t nowMs = esp_timer_get_time() / 1000LL;

    if (down) {
        s_missCount = 0;
        int sx = 0, sy = 0;
        mapToScreen(rx, ry, sx, sy);
        if (!s_pressed) {
            s_pressed = true;
            s_downX = sx;
            s_downY = sy;
            s_downMs = nowMs;
        }
        s_lastX = sx;
        s_lastY = sy;
        s_lastRawX = rx;
        s_lastRawY = ry;
        return false;
    }

    if (s_pressed) {
        if (++s_missCount < 2) return false; // Ignore brief 1-sample dip on light touch
        s_missCount = 0;
        s_pressed = false;
        if ((nowMs - s_lastEmitMs) < 90) return false;
        int dx = s_lastX - s_downX;
        int dy = s_lastY - s_downY;
        int adx = std::abs(dx);
        int ady = std::abs(dy);
        outEvt.rawX = s_lastRawX;
        outEvt.rawY = s_lastRawY;
        outEvt.x = s_downX;
        outEvt.y = s_downY;
        if (adx >= 36 || ady >= 32) {
            if (adx >= ady) outEvt.type = (dx > 0) ? EventType::SWIPE_RIGHT : EventType::SWIPE_LEFT;
            else outEvt.type = (dy > 0) ? EventType::SWIPE_DOWN : EventType::SWIPE_UP;
        } else if ((nowMs - s_downMs) >= 15) {
            outEvt.type = EventType::TAP;
        }
        if (outEvt.type != EventType::NONE) {
            s_lastEmitMs = nowMs;
            return true;
        }
    }
    return false;
}

const Calibration& getCalibration() { return s_cal; }

void setCalibration(const Calibration& cal) {
    s_cal = cal;
    saveCal();
    ESP_LOGI(TAG, "Touch cal saved: x=[%d..%d] y=[%d..%d] swap=%d inv=%d,%d",
             s_cal.xMin, s_cal.xMax, s_cal.yMin, s_cal.yMax,
             s_cal.swapXY ? 1 : 0, s_cal.invertX ? 1 : 0, s_cal.invertY ? 1 : 0);
}

void startCalibrationWizard() {
    ESP_LOGI(TAG, "Touch cal: current x=[%d..%d] y=[%d..%d] swap=%d invX=%d invY=%d",
             s_cal.xMin, s_cal.xMax, s_cal.yMin, s_cal.yMax,
             s_cal.swapXY ? 1 : 0, s_cal.invertX ? 1 : 0, s_cal.invertY ? 1 : 0);
    ESP_LOGI(TAG, "Use: touch set <xmin> <xmax> <ymin> <ymax> <swap01> <invX01> <invY01>");
}

}  // namespace nasha::touch
