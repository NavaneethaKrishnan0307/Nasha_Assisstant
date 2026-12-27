#include "display_ili9341.h"
#include "audio_output.h"
#include "nasha_config.h"
#include "driver/gpio.h"
#include "driver/spi_master.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include <cmath>
#include <cstring>

namespace nasha::display {

static const char* TAG = "nasha_tft";

// Logical 320x240 landscape canvas (matches Nasha_Remote_Robot coordinates exactly)
static constexpr uint16_t kWidth  = 320;
static constexpr uint16_t kHeight = 240;

// Physical panel GRAM is 240 wide x 320 tall (MADCTL=0x08, BGR, un-mirrored).
// Software rotation maps logical (lx, ly) onto physical (px, py) with ZERO snow & ZERO clipping.
static constexpr uint16_t kPhysW = 240;
static constexpr uint16_t kPhysH = 320;
static constexpr uint16_t kFlushRows = 8; // 3840-byte internal DMA chunk (4x-8x lower SPI overhead)

static inline uint16_t be565(uint16_t c) { return static_cast<uint16_t>((c >> 8) | (c << 8)); }

// Pure-black minimal palette matching Nasha_Remote_Robot
static constexpr uint16_t kBg     = 0x0000;
static constexpr uint16_t kCyan   = 0x07FF;
static constexpr uint16_t kListen = 0x07E8;
static constexpr uint16_t kAmber  = 0xFD20;
static constexpr uint16_t kGreen  = 0x17EC;
static constexpr uint16_t kWhite  = 0xFFFF;
static constexpr uint16_t kMuted  = 0x4208;
static constexpr uint16_t kSubtle = 0x7BEF;

static spi_device_handle_t s_spi = nullptr;
static SemaphoreHandle_t s_mtx = nullptr;
static uint16_t* s_fb = nullptr;     // Logical 320x240 big-endian RGB565 framebuffer in PSRAM (150 KB)
static uint16_t* s_dmaBuf = nullptr; // Small internal DMA chunk buffer (3.8 KB)
static TaskHandle_t s_animUiTask = nullptr;
static volatile Mode s_mode = Mode::BOOT;
static volatile bool s_animActive = false;
static volatile bool s_captionDirty = false;
static char s_caption[48] = "STANDBY";
static bool s_ready = false;
static char s_botName[32] = "NASHA";
static char s_ip[20] = "0.0.0.0";
static bool s_wifiOk = false;
static bool s_relayOk = false;
static bool s_appOk = false;

static const uint8_t kFont5x7[64][5] = {
    {0x00,0x00,0x00,0x00,0x00}, {0x00,0x00,0x5F,0x00,0x00}, {0x00,0x07,0x00,0x07,0x00}, {0x14,0x7F,0x14,0x7F,0x14},
    {0x24,0x2A,0x7F,0x2A,0x12}, {0x23,0x13,0x08,0x64,0x62}, {0x36,0x49,0x55,0x22,0x50}, {0x00,0x05,0x03,0x00,0x00},
    {0x00,0x1C,0x22,0x41,0x00}, {0x00,0x41,0x22,0x1C,0x00}, {0x14,0x08,0x3E,0x08,0x14}, {0x08,0x08,0x3E,0x08,0x08},
    {0x00,0x50,0x30,0x00,0x00}, {0x08,0x08,0x08,0x08,0x08}, {0x00,0x60,0x60,0x00,0x00}, {0x20,0x10,0x08,0x04,0x02},
    {0x3E,0x51,0x49,0x45,0x3E}, {0x00,0x42,0x7F,0x40,0x00}, {0x42,0x61,0x51,0x49,0x46}, {0x21,0x41,0x45,0x4B,0x31},
    {0x18,0x14,0x12,0x7F,0x10}, {0x27,0x45,0x45,0x45,0x39}, {0x3C,0x4A,0x49,0x49,0x30}, {0x01,0x71,0x09,0x05,0x03},
    {0x36,0x49,0x49,0x49,0x36}, {0x06,0x49,0x49,0x29,0x1E}, {0x00,0x36,0x36,0x00,0x00}, {0x00,0x56,0x36,0x00,0x00},
    {0x08,0x14,0x22,0x41,0x00}, {0x14,0x14,0x14,0x14,0x14}, {0x00,0x41,0x22,0x14,0x08}, {0x02,0x01,0x51,0x09,0x06},
    {0x32,0x49,0x79,0x41,0x3E}, {0x7E,0x11,0x11,0x11,0x7E}, {0x7F,0x49,0x49,0x49,0x36}, {0x3E,0x41,0x41,0x41,0x22},
    {0x7F,0x41,0x41,0x22,0x1C}, {0x7F,0x49,0x49,0x49,0x41}, {0x7F,0x09,0x09,0x09,0x01}, {0x3E,0x41,0x49,0x49,0x7A},
    {0x7F,0x08,0x08,0x08,0x7F}, {0x00,0x41,0x7F,0x41,0x00}, {0x20,0x40,0x41,0x3F,0x01}, {0x7F,0x08,0x14,0x22,0x41},
    {0x7F,0x40,0x40,0x40,0x40}, {0x7F,0x02,0x0C,0x02,0x7F}, {0x7F,0x04,0x08,0x10,0x7F}, {0x3E,0x41,0x41,0x41,0x3E},
    {0x7F,0x09,0x09,0x09,0x06}, {0x3E,0x41,0x51,0x21,0x5E}, {0x7F,0x09,0x19,0x29,0x46}, {0x46,0x49,0x49,0x49,0x31},
    {0x01,0x01,0x7F,0x01,0x01}, {0x3F,0x40,0x40,0x40,0x3F}, {0x1F,0x20,0x40,0x20,0x1F}, {0x3F,0x40,0x38,0x40,0x3F},
    {0x63,0x14,0x08,0x14,0x63}, {0x07,0x08,0x70,0x08,0x07}, {0x61,0x51,0x49,0x45,0x43}, {0x00,0x7F,0x41,0x41,0x00},
    {0x02,0x04,0x08,0x10,0x20}, {0x00,0x41,0x41,0x7F,0x00}, {0x04,0x02,0x01,0x02,0x04}, {0x40,0x40,0x40,0x40,0x40}
};

static void sendCmd(uint8_t cmd) {
    gpio_set_level(NASHA_TFT_DC_PIN, 0);
    spi_transaction_t t = {};
    t.length = 8;
    t.tx_buffer = &cmd;
    spi_device_polling_transmit(s_spi, &t);
}

static void sendData(const uint8_t* data, size_t len) {
    if (len == 0) return;
    gpio_set_level(NASHA_TFT_DC_PIN, 1);
    spi_transaction_t t = {};
    t.length = len * 8;
    t.tx_buffer = data;
    spi_device_polling_transmit(s_spi, &t);
}

static void setPhysWindow(uint16_t x0, uint16_t y0, uint16_t x1, uint16_t y1) {
    uint8_t buf[4];
    sendCmd(0x2A);
    buf[0] = x0 >> 8; buf[1] = x0 & 0xFF; buf[2] = x1 >> 8; buf[3] = x1 & 0xFF;
    sendData(buf, 4);
    sendCmd(0x2B);
    buf[0] = y0 >> 8; buf[1] = y0 & 0xFF; buf[2] = y1 >> 8; buf[3] = y1 & 0xFF;
    sendData(buf, 4);
    sendCmd(0x2C);
}

// Flushes the full 320x240 logical landscape canvas rotated onto physical 240x320 GRAM.
// Matches current breadboard mount: 14-pin header (J2) LEFT, 4-pin SD header (J4) RIGHT, upright.
// (To flip 180 deg for J4 LEFT / J2 RIGHT, use lx = py and ly = (kHeight - 1) - px.)
static void flushFullLocked() {
    if (!s_ready || !s_fb || !s_dmaBuf) return;
    setPhysWindow(0, 0, kPhysW - 1, kPhysH - 1);
    gpio_set_level(NASHA_TFT_DC_PIN, 1);

    for (uint16_t pyBase = 0; pyBase < kPhysH; pyBase += kFlushRows) {
        uint16_t rows = kPhysH - pyBase;
        if (rows > kFlushRows) rows = kFlushRows;
        for (uint16_t r = 0; r < rows; ++r) {
            const uint16_t py = pyBase + r;
            const uint16_t lx = (kWidth - 1) - py;
            uint16_t* dst = s_dmaBuf + r * kPhysW;
            for (uint16_t px = 0; px < kPhysW; ++px) {
                dst[px] = s_fb[px * kWidth + lx];
            }
        }
        spi_transaction_t t = {};
        t.length = static_cast<size_t>(rows) * kPhysW * 16;
        t.tx_buffer = s_dmaBuf;
        spi_device_polling_transmit(s_spi, &t);
    }
}

static void fbFillRect(int x, int y, int w, int h, uint16_t color) {
    if (!s_fb || w <= 0 || h <= 0) return;
    if (x < 0) { w += x; x = 0; }
    if (y < 0) { h += y; y = 0; }
    if (x + w > kWidth) w = kWidth - x;
    if (y + h > kHeight) h = kHeight - y;
    if (w <= 0 || h <= 0) return;
    const uint16_t be = be565(color);
    for (int row = y; row < y + h; ++row) {
        uint16_t* dst = s_fb + row * kWidth + x;
        for (int col = 0; col < w; ++col) dst[col] = be;
    }
}

static void fbFillRoundRect(int x, int y, int w, int h, int r, uint16_t color) {
    if (r < 1) { fbFillRect(x, y, w, h, color); return; }
    fbFillRect(x + r, y, w - 2 * r, h, color);
    fbFillRect(x, y + r, r, h - 2 * r, color);
    fbFillRect(x + w - r, y + r, r, h - 2 * r, color);
    for (int dy = 0; dy < r; ++dy) {
        int span = 0;
        for (int dx = 0; dx < r; ++dx) {
            int ox = r - 1 - dx;
            int oy = r - 1 - dy;
            if (ox * ox + oy * oy <= r * r) { span = r - dx; break; }
        }
        if (span > 0) {
            fbFillRect(x + r - span, y + dy, span, 1, color);
            fbFillRect(x + w - r, y + dy, span, 1, color);
            fbFillRect(x + r - span, y + h - 1 - dy, span, 1, color);
            fbFillRect(x + w - r, y + h - 1 - dy, span, 1, color);
        }
    }
}

static void fbDrawChar(int x, int y, char c, uint16_t fg, uint8_t scale) {
    if (c >= 'a' && c <= 'z') c = static_cast<char>(c - 'a' + 'A');
    if (c < 32 || c > 95) c = '?';
    const uint8_t* col = kFont5x7[c - 32];
    for (uint8_t cx = 0; cx < 5; ++cx) {
        uint8_t bits = col[cx];
        for (uint8_t cy = 0; cy < 7; ++cy) {
            if (bits & (1 << cy)) {
                fbFillRect(x + cx * scale, y + cy * scale, scale, scale, fg);
            }
        }
    }
}

static void fbDrawTextCentered(int y, const char* text, uint16_t fg, uint8_t scale) {
    if (!text) return;
    size_t len = std::strlen(text);
    if (len > 48) len = 48;
    int px = static_cast<int>(len) * 6 * scale;
    int x = (px < kWidth) ? (kWidth - px) / 2 : 6;
    for (size_t i = 0; i < len && x + 6 * scale <= kWidth; ++i) {
        fbDrawChar(x, y, text[i], fg, scale);
        x += 6 * scale;
    }
}

static void drawCaptionLocked(uint16_t accent, const char* text = nullptr) {
    fbFillRect(0, 206, kWidth, kHeight - 206, kBg);
    fbFillRect(16, 206, kWidth - 32, 1, kMuted);
    // Exact outer 1px border around full 320x240 screen
    fbFillRect(0, 0, kWidth, 1, kMuted);
    fbFillRect(0, kHeight - 1, kWidth, 1, kMuted);
    fbFillRect(0, 0, 1, kHeight, kMuted);
    fbFillRect(kWidth - 1, 0, 1, kHeight, kMuted);
    if (text && text[0]) {
        fbDrawTextCentered(218, text, accent, 1);
    } else {
        const char* status = s_appOk ? "READY  |  APP CONNECTED"
                            : (s_relayOk ? "STANDBY  |  SAY NASHA"
                            : (s_wifiOk ? s_ip : "WIFI SETUP"));
        fbDrawTextCentered(218, status, accent, 1);
    }
}

static void drawRobotEyesLocked(uint16_t col, int eyeH = 66, int eyeW = 54, int radius = 16, int driftX = 0) {
    constexpr int LX = 104;
    constexpr int RX = 216;
    constexpr int EYE_Y = 96;
    fbFillRoundRect(LX + driftX - eyeW / 2, EYE_Y - eyeH / 2, eyeW, eyeH, radius, col);
    fbFillRoundRect(RX + driftX - eyeW / 2, EYE_Y - eyeH / 2, eyeW, eyeH, radius, col);
}

static void renderModeFrameLocked(Mode mode, unsigned long tick, int drift, int blink) {
    std::memset(s_fb, 0, kWidth * kHeight * sizeof(uint16_t));
    switch (mode) {
        case Mode::LISTENING: {
            drawRobotEyesLocked(kListen, 74, 60, 18);
            fbFillRoundRect(150, 156, 20, 14, 7, kListen);
            float lvl = std::fmin(nasha::audio_out::getAudioLevel() * 1.4f, 1.0f);
            for (int i = 0; i < 4; ++i) {
                int h = 8 + static_cast<int>((0.35f + lvl * 0.65f) * 28.0f * (0.5f + 0.5f * std::sin(tick * 0.45f + i * 0.9f)));
                fbFillRoundRect(22 + i * 10, 96 - h / 2, 6, h, 3, kListen);
                fbFillRoundRect(kWidth - 28 - i * 10, 96 - h / 2, 6, h, 3, kListen);
            }
            drawCaptionLocked(kListen, s_caption[0] ? s_caption : "LISTENING...");
            break;
        }
        case Mode::THINKING: {
            drawRobotEyesLocked(kAmber, 54, 48, 14);
            fbFillRoundRect(138, 160, 44, 5, 2, kAmber);
            int active = static_cast<int>((tick / 4) % 3);
            for (int i = 0; i < 3; ++i) {
                int dx = 126 + i * 28;
                int dy = (i == active) ? 174 : 180;
                fbFillRoundRect(dx, dy, 12, 12, 6, (i == active) ? kWhite : kAmber);
            }
            drawCaptionLocked(kAmber, s_caption[0] ? s_caption : "UNDERSTANDING...");
            break;
        }
        case Mode::SPEAKING: {
            drawRobotEyesLocked(kCyan, 62, 54, 16);
            float lvl = std::fmax(0.25f, std::fmin(nasha::audio_out::getAudioLevel() * 1.8f, 1.0f));
            for (int i = 0; i < 7; ++i) {
                float w = 0.5f + 0.5f * std::sin(tick * 0.65f + i * 0.9f);
                int h = 6 + static_cast<int>(lvl * w * 32.0f);
                fbFillRoundRect(114 + i * 14, 167 - h / 2, 10, h, 4, kCyan);
            }
            drawCaptionLocked(kCyan, s_caption[0] ? s_caption : "SPEAKING");
            break;
        }
        default: {
            int h = (blink == 0) ? 66 : ((blink == 1) ? 22 : 6);
            int r = (h > 20) ? 16 : 3;
            drawRobotEyesLocked(kCyan, h, 54, r, drift);
            fbFillRect(142, 162, 36, 1, kCyan);
            drawCaptionLocked(kCyan, s_caption[0] ? s_caption : "STANDBY");
            break;
        }
    }
}

static void displayAnimTask(void*) {
    unsigned long tick = 0;
    int lastDrift = 999;
    int lastBlink = -1;
    Mode lastMode = Mode::BOOT;

    while (true) {
        if (s_ready && !s_animActive) {
            Mode m = s_mode;
            bool isAnimated = (m == Mode::IDLE || m == Mode::LISTENING || m == Mode::THINKING || m == Mode::SPEAKING);
            if (isAnimated) {
                bool needDraw = (m != lastMode) || s_captionDirty;
                int drift = 0;
                int blink = 0;
                if (m == Mode::IDLE) {
                    int phase = static_cast<int>(tick % 60);
                    drift = (phase > 18 && phase < 32) ? 6 : ((phase > 36 && phase < 48) ? -6 : 0);
                    blink = (phase == 54 || phase == 57) ? 1 : ((phase == 55 || phase == 56) ? 2 : 0);
                    if (drift != lastDrift || blink != lastBlink) needDraw = true;
                } else {
                    needDraw = true; // LISTENING/THINKING/SPEAKING animate smoothly every tick
                }

                if (needDraw && xSemaphoreTake(s_mtx, pdMS_TO_TICKS(100)) == pdTRUE) {
                    // Re-check inside lock so we never overwrite a freshly started Animation Studio frame
                    if (!s_animActive && s_mode == m) {
                        s_captionDirty = false;
                        lastMode = m;
                        lastDrift = drift;
                        lastBlink = blink;
                        renderModeFrameLocked(m, tick, drift, blink);
                        flushFullLocked();
                    }
                    xSemaphoreGive(s_mtx);
                }
            } else {
                lastMode = m;
            }
        }
        tick++;
        vTaskDelay(pdMS_TO_TICKS(80));
    }
}

esp_err_t init() {
    if (s_ready) return ESP_OK;
    s_mtx = xSemaphoreCreateMutex();
    s_fb = static_cast<uint16_t*>(heap_caps_calloc(kWidth * kHeight, sizeof(uint16_t), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    s_dmaBuf = static_cast<uint16_t*>(heap_caps_malloc(kPhysW * kFlushRows * sizeof(uint16_t), MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL));
    if (!s_fb || !s_dmaBuf) {
        ESP_LOGE(TAG, "Failed to allocate framebuffer/DMA buffer (psram=%p dma=%p)", s_fb, s_dmaBuf);
        return ESP_ERR_NO_MEM;
    }

    const gpio_num_t desel[] = {NASHA_TOUCH_SPI_CS, NASHA_SD_SPI_CS};
    for (gpio_num_t p : desel) {
        gpio_config_t io = {};
        io.pin_bit_mask = 1ULL << p;
        io.mode = GPIO_MODE_OUTPUT;
        gpio_config(&io);
        gpio_set_level(p, 1);
    }

    gpio_config_t io = {};
    io.pin_bit_mask = (1ULL << NASHA_TFT_DC_PIN) | (1ULL << NASHA_TFT_RST_PIN);
    io.mode = GPIO_MODE_OUTPUT;
    gpio_config(&io);

    spi_bus_config_t bus = {};
    bus.mosi_io_num = NASHA_TFT_MOSI_PIN;
    bus.miso_io_num = NASHA_TFT_MISO_PIN;
    bus.sclk_io_num = NASHA_TFT_SCK_PIN;
    bus.quadwp_io_num = -1;
    bus.quadhd_io_num = -1;
    bus.max_transfer_sz = kPhysW * kFlushRows * 2;
    esp_err_t err = spi_bus_initialize(SPI2_HOST, &bus, SPI_DMA_CH_AUTO);
    if (err != ESP_OK && err != ESP_ERR_INVALID_STATE) {
        ESP_LOGW(TAG, "SPI init failed (%s)", esp_err_to_name(err));
        return err;
    }

    spi_device_interface_config_t dev = {};
    dev.clock_speed_hz = 26 * 1000 * 1000;
    dev.mode = 0;
    dev.spics_io_num = NASHA_TFT_CS_PIN;
    dev.queue_size = 4;
    err = spi_bus_add_device(SPI2_HOST, &dev, &s_spi);
    if (err != ESP_OK) return err;

    gpio_set_level(NASHA_TFT_RST_PIN, 0);
    vTaskDelay(pdMS_TO_TICKS(50));
    gpio_set_level(NASHA_TFT_RST_PIN, 1);
    vTaskDelay(pdMS_TO_TICKS(120));

    sendCmd(0x01); vTaskDelay(pdMS_TO_TICKS(150));
    { const uint8_t d[] = {0x03, 0x80, 0x02}; sendCmd(0xEF); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x00, 0xC1, 0x30}; sendCmd(0xCF); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x64, 0x03, 0x12, 0x81}; sendCmd(0xED); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x85, 0x00, 0x78}; sendCmd(0xE8); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x39, 0x2C, 0x00, 0x34, 0x02}; sendCmd(0xCB); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x20}; sendCmd(0xF7); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x00, 0x00}; sendCmd(0xEA); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x23}; sendCmd(0xC0); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x10}; sendCmd(0xC1); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x3E, 0x28}; sendCmd(0xC5); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x86}; sendCmd(0xC7); sendData(d, sizeof(d)); }

    uint8_t madctl = NASHA_TFT_MADCTL; // 0x08: physical 240x320 BGR un-mirrored
    sendCmd(0x36); sendData(&madctl, 1);

    { const uint8_t d[] = {0x55}; sendCmd(0x3A); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x00, 0x18}; sendCmd(0xB1); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x08, 0x82, 0x27}; sendCmd(0xB6); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x00}; sendCmd(0xF2); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x01}; sendCmd(0x26); sendData(d, sizeof(d)); }

    sendCmd(0x11); vTaskDelay(pdMS_TO_TICKS(150));
    sendCmd(0x29); vTaskDelay(pdMS_TO_TICKS(20));

    s_ready = true;
    showMode(Mode::IDLE);
    if (!s_animUiTask) {
        xTaskCreatePinnedToCore(displayAnimTask, "nasha_ui", 4096, nullptr, 1, &s_animUiTask, 0);
    }
    ESP_LOGI(TAG, "ILI9341 ready: full-screen 320x240 landscape (rotated onto physical 240x320 GRAM, MADCTL=0x%02X)", NASHA_TFT_MADCTL);
    return ESP_OK;
}

bool isReady() { return s_ready; }

void setAnimationActive(bool active) {
    s_animActive = active;
}

void clearFullScreen() {
    if (!s_ready || !s_mtx || !s_fb) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) == pdTRUE) {
        std::memset(s_fb, 0, kWidth * kHeight * sizeof(uint16_t));
        flushFullLocked();
        xSemaphoreGive(s_mtx);
    }
}

void setBotName(const char* name) {
    if (!name || !name[0]) return;
    std::strncpy(s_botName, name, sizeof(s_botName) - 1);
    s_botName[sizeof(s_botName) - 1] = '\0';
}

void setStatusInfo(bool wifiConnected, bool relayConnected, bool appOnline, const char* ipStr) {
    s_wifiOk = wifiConnected;
    s_relayOk = relayConnected;
    s_appOk = appOnline;
    if (ipStr && ipStr[0]) {
        std::strncpy(s_ip, ipStr, sizeof(s_ip) - 1);
        s_ip[sizeof(s_ip) - 1] = '\0';
    }
    if (s_ready && s_mtx && !s_animActive && xSemaphoreTake(s_mtx, pdMS_TO_TICKS(150)) == pdTRUE) {
        drawCaptionLocked(s_appOk ? kCyan : kSubtle);
        flushFullLocked();
        xSemaphoreGive(s_mtx);
    }
}

void showMode(Mode mode, const char* line1, const char*) {
    if (!s_ready || !s_mtx || !s_fb) return;
    s_mode = mode;
    if (line1 && line1[0]) {
        std::strncpy(s_caption, line1, sizeof(s_caption) - 1);
        s_caption[sizeof(s_caption) - 1] = '\0';
    } else if (mode == Mode::LISTENING) {
        std::strncpy(s_caption, "LISTENING...", sizeof(s_caption) - 1);
    } else if (mode == Mode::THINKING) {
        std::strncpy(s_caption, "UNDERSTANDING...", sizeof(s_caption) - 1);
    } else if (mode == Mode::SPEAKING) {
        std::strncpy(s_caption, "SPEAKING", sizeof(s_caption) - 1);
    } else {
        std::strncpy(s_caption, "STANDBY", sizeof(s_caption) - 1);
    }
    s_captionDirty = true;

    if (s_animActive) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(250)) != pdTRUE) return;
    renderModeFrameLocked(mode, 0, 0, 0);
    s_captionDirty = false;
    flushFullLocked();
    xSemaphoreGive(s_mtx);
}

void showPairingCode(const char* code, const char* ipStr) {
    if (!s_ready || !s_mtx || !s_fb || !code) return;
    s_mode = Mode::PAIRING;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(250)) != pdTRUE) return;
    std::memset(s_fb, 0, kWidth * kHeight * sizeof(uint16_t));
    fbDrawTextCentered(44, s_botName, kCyan, 2);
    fbDrawTextCentered(80, "PAIRING CODE", kSubtle, 2);
    fbDrawTextCentered(120, code, kGreen, 4);
    drawCaptionLocked(kSubtle, ipStr ? ipStr : s_ip);
    flushFullLocked();
    xSemaphoreGive(s_mtx);
}

void showReminder(const char* title, const char* timeStr) {
    if (!s_ready || !s_mtx || !s_fb) return;
    s_mode = Mode::REMINDER;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(250)) != pdTRUE) return;
    std::memset(s_fb, 0, kWidth * kHeight * sizeof(uint16_t));
    fbDrawTextCentered(48, "REMINDER", kAmber, 2);
    if (title) fbDrawTextCentered(100, title, kWhite, 2);
    if (timeStr) fbDrawTextCentered(148, timeStr, kCyan, 2);
    drawCaptionLocked(kAmber, "TAP TO DISMISS");
    flushFullLocked();
    xSemaphoreGive(s_mtx);
}

void showNotification(const char* title, const char* body) {
    if (!s_ready || !s_mtx || !s_fb) return;
    s_mode = Mode::NOTIFICATION;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(250)) != pdTRUE) return;
    std::memset(s_fb, 0, kWidth * kHeight * sizeof(uint16_t));
    fbDrawTextCentered(64, title ? title : "ALERT", kCyan, 2);
    if (body) fbDrawTextCentered(116, body, kWhite, 1);
    drawCaptionLocked(kCyan, "NOTIFICATION");
    flushFullLocked();
    xSemaphoreGive(s_mtx);
}

void showNowPlaying(const char* track, const char* artist) {
    if (!s_ready || !s_mtx || !s_fb) return;
    s_mode = Mode::MUSIC;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(250)) != pdTRUE) return;
    std::memset(s_fb, 0, kWidth * kHeight * sizeof(uint16_t));
    fbDrawTextCentered(50, "NOW PLAYING", kListen, 2);
    if (track) fbDrawTextCentered(102, track, kWhite, 2);
    if (artist && artist[0]) fbDrawTextCentered(146, artist, kSubtle, 1);
    drawCaptionLocked(kListen, "SPOTIFY");
    flushFullLocked();
    xSemaphoreGive(s_mtx);
}

void showWifiSetup(const char* apSsid, const char* apIp) {
    if (!s_ready || !s_mtx || !s_fb) return;
    s_mode = Mode::WIFI_SETUP;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(250)) != pdTRUE) return;
    std::memset(s_fb, 0, kWidth * kHeight * sizeof(uint16_t));
    fbDrawTextCentered(48, "WIFI SETUP", kAmber, 2);
    fbDrawTextCentered(100, apSsid ? apSsid : "NASHA_SETUP_AP", kWhite, 2);
    fbDrawTextCentered(146, apIp ? apIp : "192.168.4.1", kCyan, 2);
    drawCaptionLocked(kAmber, "OPEN APP -> WIFI SETUP");
    flushFullLocked();
    xSemaphoreGive(s_mtx);
}

void blitRgb565(uint16_t x, uint16_t y, uint16_t w, uint16_t h, const uint16_t* pixels) {
    if (!s_ready || !s_fb || !pixels || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(250)) != pdTRUE) return;
    for (uint16_t dy = 0; dy < h && (y + dy) < kHeight; ++dy) {
        for (uint16_t dx = 0; dx < w && (x + dx) < kWidth; ++dx) {
            s_fb[(y + dy) * kWidth + (x + dx)] = be565(pixels[dy * w + dx]);
        }
    }
    flushFullLocked();
    xSemaphoreGive(s_mtx);
}

void renderAnimationFrame(
    const uint8_t* framePtr,
    uint16_t aw,
    uint16_t ah,
    uint8_t pixelFormat,
    uint16_t monoFgRgb565,
    uint16_t monoBgRgb565
) {
    if (!s_ready || !s_fb || !framePtr || aw == 0 || ah == 0 || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;

    std::memset(s_fb, 0, kWidth * kHeight * sizeof(uint16_t));
    float sx = static_cast<float>(kWidth) / static_cast<float>(aw);
    float sy = static_cast<float>(kHeight) / static_cast<float>(ah);
    float scale = (sx < sy) ? sx : sy;
    int drawW = static_cast<int>(aw * scale + 0.5f);
    int drawH = static_cast<int>(ah * scale + 0.5f);
    if (drawW > kWidth) drawW = kWidth;
    if (drawH > kHeight) drawH = kHeight;
    if (drawW < 1) drawW = 1;
    if (drawH < 1) drawH = 1;
    int dstX = (kWidth - drawW) / 2;
    int dstY = (kHeight - drawH) / 2;

    if (pixelFormat == 0) {
        const uint16_t fgBe = be565(monoFgRgb565);
        const uint16_t bgBe = be565(monoBgRgb565);
        int stride = (aw + 7) / 8;
        for (int dy = 0; dy < drawH; ++dy) {
            int syIdx = (dy * ah) / drawH;
            const uint8_t* src = framePtr + syIdx * stride;
            uint16_t* dst = s_fb + (dstY + dy) * kWidth + dstX;
            for (int dx = 0; dx < drawW; ++dx) {
                int sxIdx = (dx * aw) / drawW;
                bool on = (src[sxIdx >> 3] & (0x80 >> (sxIdx & 7))) != 0;
                dst[dx] = on ? fgBe : bgBe;
            }
        }
    } else {
        // Rgb565Engine sends Big-Endian RGB565 bytes — copy straight into s_fb
        for (int dy = 0; dy < drawH; ++dy) {
            int syIdx = (dy * ah) / drawH;
            const uint8_t* src = framePtr + (syIdx * aw) * 2;
            uint8_t* dst = reinterpret_cast<uint8_t*>(s_fb + (dstY + dy) * kWidth + dstX);
            for (int dx = 0; dx < drawW; ++dx) {
                int sxIdx = (dx * aw) / drawW;
                dst[dx * 2] = src[sxIdx * 2];
                dst[dx * 2 + 1] = src[sxIdx * 2 + 1];
            }
        }
    }

    flushFullLocked();
    xSemaphoreGive(s_mtx);
}

}  // namespace nasha::display
