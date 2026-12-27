#include "display_ili9341.h"
#include "nasha_config.h"
#include "driver/gpio.h"
#include "driver/spi_master.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include <cstring>

namespace nasha::display {

static const char* TAG = "nasha_tft";
static constexpr uint16_t kWidth  = 320;
static constexpr uint16_t kHeight = 240;

// Byte-swapped big-endian RGB565 helper for ILI9341 SPI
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

static void setWindow(uint16_t x0, uint16_t y0, uint16_t x1, uint16_t y1) {
    uint8_t buf[4];
    sendCmd(0x2A);
    buf[0] = x0 >> 8; buf[1] = x0 & 0xFF; buf[2] = x1 >> 8; buf[3] = x1 & 0xFF;
    sendData(buf, 4);
    sendCmd(0x2B);
    buf[0] = y0 >> 8; buf[1] = y0 & 0xFF; buf[2] = y1 >> 8; buf[3] = y1 & 0xFF;
    sendData(buf, 4);
    sendCmd(0x2C);
}

static void fillRectLocked(uint16_t x, uint16_t y, uint16_t w, uint16_t h, uint16_t color) {
    if (!s_ready || w == 0 || h == 0 || x >= kWidth || y >= kHeight) return;
    if (x + w > kWidth) w = kWidth - x;
    if (y + h > kHeight) h = kHeight - y;

    uint16_t line[kWidth];
    uint16_t be = be565(color);
    for (uint16_t i = 0; i < w; ++i) line[i] = be;

    setWindow(x, y, x + w - 1, y + h - 1);
    gpio_set_level(NASHA_TFT_DC_PIN, 1);
    for (uint16_t row = 0; row < h; ++row) {
        spi_transaction_t t = {};
        t.length = w * 16;
        t.tx_buffer = line;
        spi_device_polling_transmit(s_spi, &t);
    }
}

static void fillRoundRectLocked(int x, int y, int w, int h, int r, uint16_t color) {
    if (r < 1) { fillRectLocked(x, y, w, h, color); return; }
    fillRectLocked(x + r, y, w - 2 * r, h, color);
    fillRectLocked(x, y + r, r, h - 2 * r, color);
    fillRectLocked(x + w - r, y + r, r, h - 2 * r, color);
    // Corner fills
    for (int dy = 0; dy < r; ++dy) {
        int span = 0;
        for (int dx = 0; dx < r; ++dx) {
            int ox = r - 1 - dx;
            int oy = r - 1 - dy;
            if (ox * ox + oy * oy <= r * r) { span = r - dx; break; }
        }
        if (span > 0) {
            fillRectLocked(x + r - span, y + dy, span, 1, color);
            fillRectLocked(x + w - r, y + dy, span, 1, color);
            fillRectLocked(x + r - span, y + h - 1 - dy, span, 1, color);
            fillRectLocked(x + w - r, y + h - 1 - dy, span, 1, color);
        }
    }
}

static void drawCharLocked(uint16_t x, uint16_t y, char c, uint16_t fg, uint8_t scale) {
    if (c >= 'a' && c <= 'z') c = static_cast<char>(c - 'a' + 'A');
    if (c < 32 || c > 95) c = '?';
    const uint8_t* col = kFont5x7[c - 32];
    for (uint8_t cx = 0; cx < 5; ++cx) {
        uint8_t bits = col[cx];
        for (uint8_t cy = 0; cy < 7; ++cy) {
            if (bits & (1 << cy)) {
                fillRectLocked(x + cx * scale, y + cy * scale, scale, scale, fg);
            }
        }
    }
}

static void drawTextCenteredLocked(uint16_t y, const char* text, uint16_t fg, uint8_t scale) {
    if (!s_ready || !text) return;
    size_t len = std::strlen(text);
    if (len > 42) len = 42;
    size_t px = len * 6 * scale;
    uint16_t x = (px < kWidth) ? static_cast<uint16_t>((kWidth - px) / 2) : 6;
    for (size_t i = 0; i < len && x + 6 * scale <= kWidth; ++i) {
        drawCharLocked(x, y, text[i], fg, scale);
        x += 6 * scale;
    }
}

// Subtle 1-line bottom caption bar matching Nasha_Remote_Robot pixel-for-pixel
static void drawCaptionLocked(uint16_t accent, const char* text = nullptr) {
    fillRectLocked(0, 206, kWidth, kHeight - 206, kBg);
    fillRectLocked(16, 206, kWidth - 32, 1, kMuted);
    // Outer 1px frame matching tft.drawRect(0, 0, 320, 240, COL_MUTED)
    fillRectLocked(0, 0, kWidth, 1, kMuted);
    fillRectLocked(0, kHeight - 1, kWidth, 1, kMuted);
    fillRectLocked(0, 0, 1, kHeight, kMuted);
    fillRectLocked(kWidth - 1, 0, 1, kHeight, kMuted);
    if (text && text[0]) {
        drawTextCenteredLocked(218, text, accent, 1);
    } else {
        const char* status = s_appOk ? "READY  |  APP CONNECTED"
                            : (s_relayOk ? "STANDBY  |  SAY NASHA"
                            : (s_wifiOk ? s_ip : "WIFI SETUP"));
        drawTextCenteredLocked(218, status, accent, 1);
    }
}

// Exact Nasha_Remote_Robot coordinates: EYE_Y=96, LX=104, RX=216, EW=54, EH=66, ER=16
static void drawRobotEyesLocked(uint16_t col, int eyeH = 66, int eyeW = 54, int radius = 16) {
    constexpr int LX = 104;
    constexpr int RX = 216;
    constexpr int EYE_Y = 96;
    fillRoundRectLocked(LX - eyeW / 2, EYE_Y - eyeH / 2, eyeW, eyeH, radius, col);
    fillRoundRectLocked(RX - eyeW / 2, EYE_Y - eyeH / 2, eyeW, eyeH, radius, col);
}

esp_err_t init() {
    if (s_ready) return ESP_OK;
    s_mtx = xSemaphoreCreateMutex();

    // Deselect shared SPI devices (Touch & SD) so they never fight TFT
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
    bus.max_transfer_sz = kWidth * 4 * 2;
    esp_err_t err = spi_bus_initialize(SPI2_HOST, &bus, SPI_DMA_CH_AUTO);
    if (err != ESP_OK && err != ESP_ERR_INVALID_STATE) {
        ESP_LOGW(TAG, "SPI init failed (%s) — display disabled", esp_err_to_name(err));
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

    sendCmd(0x01); // SWRESET
    vTaskDelay(pdMS_TO_TICKS(150));

    // Standard ILI9341 init sequence matching Adafruit_ILI9341::begin()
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

    uint8_t madctl = NASHA_TFT_MADCTL; // 0x20 = MV=1, RGB, full 320x240 landscape
    sendCmd(0x36); sendData(&madctl, 1);

    { const uint8_t d[] = {0x55}; sendCmd(0x3A); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x00, 0x18}; sendCmd(0xB1); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x08, 0x82, 0x27}; sendCmd(0xB6); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x00}; sendCmd(0xF2); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x01}; sendCmd(0x26); sendData(d, sizeof(d)); }

    sendCmd(0x11); // SLPOUT
    vTaskDelay(pdMS_TO_TICKS(150));
    sendCmd(0x29); // DISPON
    vTaskDelay(pdMS_TO_TICKS(20));

    s_ready = true;
    clearFullScreen();
    showMode(Mode::IDLE);
    ESP_LOGI(TAG, "ILI9341 full-screen ready (320x240, pure black UI, MADCTL=0x%02X)", NASHA_TFT_MADCTL);
    return ESP_OK;
}

bool isReady() { return s_ready; }

void clearFullScreen() {
    if (!s_ready || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) == pdTRUE) {
        fillRectLocked(0, 0, kWidth, kHeight, kBg);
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
    if (s_ready && s_mtx && xSemaphoreTake(s_mtx, pdMS_TO_TICKS(100)) == pdTRUE) {
        drawCaptionLocked(s_appOk ? kCyan : kSubtle);
        xSemaphoreGive(s_mtx);
    }
}

void showMode(Mode mode, const char* line1, const char*) {
    if (!s_ready || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;

    fillRectLocked(0, 0, kWidth, kHeight, kBg);
    switch (mode) {
        case Mode::LISTENING:
            drawRobotEyesLocked(kListen, 74, 60, 18);
            fillRoundRectLocked(150, 156, 20, 14, 7, kListen);
            for (int i = 0; i < 4; ++i) {
                int h = 14 + (i % 2) * 14;
                fillRoundRectLocked(22 + i * 10, 96 - h / 2, 6, h, 3, kListen);
                fillRoundRectLocked(kWidth - 28 - i * 10, 96 - h / 2, 6, h, 3, kListen);
            }
            drawCaptionLocked(kListen, "LISTENING...");
            break;
        case Mode::THINKING:
            drawRobotEyesLocked(kAmber, 54, 48, 14);
            fillRoundRectLocked(138, 160, 44, 5, 2, kAmber);
            fillRoundRectLocked(126, 174, 12, 12, 6, kWhite);
            fillRoundRectLocked(154, 180, 12, 12, 6, kAmber);
            fillRoundRectLocked(182, 180, 12, 12, 6, kAmber);
            drawCaptionLocked(kAmber, "UNDERSTANDING...");
            break;
        case Mode::SPEAKING:
            drawRobotEyesLocked(kCyan, 62, 54, 16);
            for (int i = 0; i < 7; ++i) {
                int h = 10 + ((i % 2 == 0) ? 20 : 10);
                fillRoundRectLocked(114 + i * 14, 167 - h / 2, 10, h, 4, kCyan);
            }
            drawCaptionLocked(kCyan, line1 ? line1 : "SPEAKING");
            break;
        default: // IDLE / BOOT (exact Nasha_Remote_Robot STANDBY)
            drawRobotEyesLocked(kCyan, 66, 54, 16);
            fillRectLocked(142, 162, 36, 1, kCyan);
            drawCaptionLocked(kCyan, line1 ? line1 : "STANDBY");
            break;
    }
    xSemaphoreGive(s_mtx);
}

void showPairingCode(const char* code, const char* ipStr) {
    if (!s_ready || !s_mtx || !code) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;
    fillRectLocked(0, 0, kWidth, kHeight, kBg);
    drawTextCenteredLocked(48, s_botName, kCyan, 2);
    drawTextCenteredLocked(82, "PAIRING CODE", kSubtle, 2);
    drawTextCenteredLocked(120, code, kGreen, 4);
    drawCaptionLocked(kSubtle, ipStr ? ipStr : s_ip);
    xSemaphoreGive(s_mtx);
}

void showReminder(const char* title, const char* timeStr) {
    if (!s_ready || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;
    fillRectLocked(0, 0, kWidth, kHeight, kBg);
    drawTextCenteredLocked(52, "REMINDER", kAmber, 2);
    if (title) drawTextCenteredLocked(102, title, kWhite, 2);
    if (timeStr) drawTextCenteredLocked(150, timeStr, kCyan, 2);
    drawCaptionLocked(kAmber, "TAP TO DISMISS");
    xSemaphoreGive(s_mtx);
}

void showNotification(const char* title, const char* body) {
    if (!s_ready || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;
    fillRectLocked(0, 0, kWidth, kHeight, kBg);
    drawTextCenteredLocked(68, title ? title : "ALERT", kCyan, 2);
    if (body) drawTextCenteredLocked(118, body, kWhite, 1);
    drawCaptionLocked(kCyan, "NOTIFICATION");
    xSemaphoreGive(s_mtx);
}

void showNowPlaying(const char* track, const char* artist) {
    if (!s_ready || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;
    fillRectLocked(0, 0, kWidth, kHeight, kBg);
    drawTextCenteredLocked(54, "NOW PLAYING", kListen, 2);
    if (track) drawTextCenteredLocked(104, track, kWhite, 2);
    if (artist && artist[0]) drawTextCenteredLocked(146, artist, kSubtle, 1);
    drawCaptionLocked(kListen, "SPOTIFY");
    xSemaphoreGive(s_mtx);
}

void showWifiSetup(const char* apSsid, const char* apIp) {
    if (!s_ready || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;
    fillRectLocked(0, 0, kWidth, kHeight, kBg);
    drawTextCenteredLocked(52, "WIFI SETUP", kAmber, 2);
    drawTextCenteredLocked(102, apSsid ? apSsid : "NASHA_SETUP_AP", kWhite, 2);
    drawTextCenteredLocked(146, apIp ? apIp : "192.168.4.1", kCyan, 2);
    drawCaptionLocked(kAmber, "OPEN APP -> WIFI SETUP");
    xSemaphoreGive(s_mtx);
}

void blitRgb565(uint16_t x, uint16_t y, uint16_t w, uint16_t h, const uint16_t* pixels) {
    if (!s_ready || !pixels || w == 0 || h == 0 || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;
    setWindow(x, y, x + w - 1, y + h - 1);
    gpio_set_level(NASHA_TFT_DC_PIN, 1);
    size_t remaining = static_cast<size_t>(w) * h;
    const uint8_t* ptr = reinterpret_cast<const uint8_t*>(pixels);
    while (remaining > 0) {
        size_t chunk = remaining > 512 ? 512 : remaining;
        spi_transaction_t t = {};
        t.length = chunk * 16;
        t.tx_buffer = ptr;
        spi_device_polling_transmit(s_spi, &t);
        ptr += chunk * 2;
        remaining -= chunk;
    }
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
    if (!s_ready || !framePtr || aw == 0 || ah == 0 || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(150)) != pdTRUE) return;

    float sx = static_cast<float>(kWidth) / static_cast<float>(aw);
    float sy = static_cast<float>(kHeight) / static_cast<float>(ah);
    float scale = (sx < sy) ? sx : sy;
    int drawW = static_cast<int>(aw * scale + 0.5f);
    int drawH = static_cast<int>(ah * scale + 0.5f);
    if (drawW > kWidth) drawW = kWidth;
    if (drawH > kHeight) drawH = kHeight;
    if (drawW < 1) drawW = 1;
    if (drawH < 1) drawH = 1;
    uint16_t dstX = static_cast<uint16_t>((kWidth - drawW) / 2);
    uint16_t dstY = static_cast<uint16_t>((kHeight - drawH) / 2);

    uint16_t rowBe[kWidth];
    uint16_t fgBe = be565(monoFgRgb565);
    uint16_t bgBe = be565(monoBgRgb565);

    setWindow(dstX, dstY, dstX + drawW - 1, dstY + drawH - 1);
    gpio_set_level(NASHA_TFT_DC_PIN, 1);

    if (pixelFormat == 0) {
        int stride = (aw + 7) / 8;
        for (int dy = 0; dy < drawH; ++dy) {
            int syIdx = (dy * ah) / drawH;
            const uint8_t* src = framePtr + syIdx * stride;
            for (int dx = 0; dx < drawW; ++dx) {
                int sxIdx = (dx * aw) / drawW;
                bool on = (src[sxIdx >> 3] & (0x80 >> (sxIdx & 7))) != 0;
                rowBe[dx] = on ? fgBe : bgBe;
            }
            spi_transaction_t t = {};
            t.length = drawW * 16;
            t.tx_buffer = rowBe;
            spi_device_polling_transmit(s_spi, &t);
        }
    } else {
        // Input from Rgb565Engine is already Big-Endian RGB565 bytes — send straight out!
        for (int dy = 0; dy < drawH; ++dy) {
            int syIdx = (dy * ah) / drawH;
            const uint8_t* src = framePtr + (syIdx * aw) * 2;
            uint8_t* dst = reinterpret_cast<uint8_t*>(rowBe);
            for (int dx = 0; dx < drawW; ++dx) {
                int sxIdx = (dx * aw) / drawW;
                dst[dx * 2] = src[sxIdx * 2];
                dst[dx * 2 + 1] = src[sxIdx * 2 + 1];
            }
            spi_transaction_t t = {};
            t.length = drawW * 16;
            t.tx_buffer = rowBe;
            spi_device_polling_transmit(s_spi, &t);
        }
    }

    xSemaphoreGive(s_mtx);
}

}  // namespace nasha::display
