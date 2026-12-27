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

// RGB565 colors (byte-swapped big-endian helper for SPI)
static inline uint16_t rgb(uint16_t c) { return static_cast<uint16_t>((c >> 8) | (c << 8)); }
static constexpr uint16_t kBg       = 0x0842; // deep night purple-black
static constexpr uint16_t kHeader   = 0x20E6; // rich purple bar
static constexpr uint16_t kAccent   = 0xB4BF; // lavender
static constexpr uint16_t kCyan     = 0x07FF;
static constexpr uint16_t kGreen    = 0x17EC;
static constexpr uint16_t kAmber    = 0xFD20;
static constexpr uint16_t kPink     = 0xF8B2;
static constexpr uint16_t kWhite    = 0xFFFF;
static constexpr uint16_t kMuted    = 0x9CD3;
static constexpr uint16_t kCard     = 0x18E5;

static spi_device_handle_t s_spi = nullptr;
static SemaphoreHandle_t s_mtx = nullptr;
static bool s_ready = false;
static char s_botName[32] = "Nasha";
static char s_ip[20] = "0.0.0.0";
static bool s_wifiOk = false;
static bool s_relayOk = false;
static bool s_appOk = false;

// Minimal compact 5x7 ASCII font (chars 32..95, uppercase/digits/symbols)
static const uint8_t kFont5x7[64][5] = {
    {0x00,0x00,0x00,0x00,0x00}, // ' '
    {0x00,0x00,0x5F,0x00,0x00}, // '!'
    {0x00,0x07,0x00,0x07,0x00}, // '"'
    {0x14,0x7F,0x14,0x7F,0x14}, // '#'
    {0x24,0x2A,0x7F,0x2A,0x12}, // '$'
    {0x23,0x13,0x08,0x64,0x62}, // '%'
    {0x36,0x49,0x55,0x22,0x50}, // '&'
    {0x00,0x05,0x03,0x00,0x00}, // '\''
    {0x00,0x1C,0x22,0x41,0x00}, // '('
    {0x00,0x41,0x22,0x1C,0x00}, // ')'
    {0x14,0x08,0x3E,0x08,0x14}, // '*'
    {0x08,0x08,0x3E,0x08,0x08}, // '+'
    {0x00,0x50,0x30,0x00,0x00}, // ','
    {0x08,0x08,0x08,0x08,0x08}, // '-'
    {0x00,0x60,0x60,0x00,0x00}, // '.'
    {0x20,0x10,0x08,0x04,0x02}, // '/'
    {0x3E,0x51,0x49,0x45,0x3E}, // '0'
    {0x00,0x42,0x7F,0x40,0x00}, // '1'
    {0x42,0x61,0x51,0x49,0x46}, // '2'
    {0x21,0x41,0x45,0x4B,0x31}, // '3'
    {0x18,0x14,0x12,0x7F,0x10}, // '4'
    {0x27,0x45,0x45,0x45,0x39}, // '5'
    {0x3C,0x4A,0x49,0x49,0x30}, // '6'
    {0x01,0x71,0x09,0x05,0x03}, // '7'
    {0x36,0x49,0x49,0x49,0x36}, // '8'
    {0x06,0x49,0x49,0x29,0x1E}, // '9'
    {0x00,0x36,0x36,0x00,0x00}, // ':'
    {0x00,0x56,0x36,0x00,0x00}, // ';'
    {0x08,0x14,0x22,0x41,0x00}, // '<'
    {0x14,0x14,0x14,0x14,0x14}, // '='
    {0x00,0x41,0x22,0x14,0x08}, // '>'
    {0x02,0x01,0x51,0x09,0x06}, // '?'
    {0x32,0x49,0x79,0x41,0x3E}, // '@'
    {0x7E,0x11,0x11,0x11,0x7E}, // 'A'
    {0x7F,0x49,0x49,0x49,0x36}, // 'B'
    {0x3E,0x41,0x41,0x41,0x22}, // 'C'
    {0x7F,0x41,0x41,0x22,0x1C}, // 'D'
    {0x7F,0x49,0x49,0x49,0x41}, // 'E'
    {0x7F,0x09,0x09,0x09,0x01}, // 'F'
    {0x3E,0x41,0x49,0x49,0x7A}, // 'G'
    {0x7F,0x08,0x08,0x08,0x7F}, // 'H'
    {0x00,0x41,0x7F,0x41,0x00}, // 'I'
    {0x20,0x40,0x41,0x3F,0x01}, // 'J'
    {0x7F,0x08,0x14,0x22,0x41}, // 'K'
    {0x7F,0x40,0x40,0x40,0x40}, // 'L'
    {0x7F,0x02,0x0C,0x02,0x7F}, // 'M'
    {0x7F,0x04,0x08,0x10,0x7F}, // 'N'
    {0x3E,0x41,0x41,0x41,0x3E}, // 'O'
    {0x7F,0x09,0x09,0x09,0x06}, // 'P'
    {0x3E,0x41,0x51,0x21,0x5E}, // 'Q'
    {0x7F,0x09,0x19,0x29,0x46}, // 'R'
    {0x46,0x49,0x49,0x49,0x31}, // 'S'
    {0x01,0x01,0x7F,0x01,0x01}, // 'T'
    {0x3F,0x40,0x40,0x40,0x3F}, // 'U'
    {0x1F,0x20,0x40,0x20,0x1F}, // 'V'
    {0x3F,0x40,0x38,0x40,0x3F}, // 'W'
    {0x63,0x14,0x08,0x14,0x63}, // 'X'
    {0x07,0x08,0x70,0x08,0x07}, // 'Y'
    {0x61,0x51,0x49,0x45,0x43}, // 'Z'
    {0x00,0x7F,0x41,0x41,0x00}, // '['
    {0x02,0x04,0x08,0x10,0x20}, // '\\'
    {0x00,0x41,0x41,0x7F,0x00}, // ']'
    {0x04,0x02,0x01,0x02,0x04}, // '^'
    {0x40,0x40,0x40,0x40,0x40}  // '_'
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

static void fillRect(uint16_t x, uint16_t y, uint16_t w, uint16_t h, uint16_t color) {
    if (!s_ready || w == 0 || h == 0 || x >= kWidth || y >= kHeight) return;
    if (x + w > kWidth) w = kWidth - x;
    if (y + h > kHeight) h = kHeight - y;

    uint16_t line[kWidth];
    uint16_t be = rgb(color);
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

static void drawChar(uint16_t x, uint16_t y, char c, uint16_t fg, uint16_t bg, uint8_t scale) {
    if (c >= 'a' && c <= 'z') c = static_cast<char>(c - 'a' + 'A');
    if (c < 32 || c > 95) c = '?';
    const uint8_t* col = kFont5x7[c - 32];
    for (uint8_t cx = 0; cx < 5; ++cx) {
        uint8_t bits = col[cx];
        for (uint8_t cy = 0; cy < 7; ++cy) {
            uint16_t color = (bits & (1 << cy)) ? fg : bg;
            if (color != bg) {
                fillRect(x + cx * scale, y + cy * scale, scale, scale, color);
            }
        }
    }
}

static void drawText(uint16_t x, uint16_t y, const char* text, uint16_t fg, uint16_t bg, uint8_t scale, uint16_t maxChars = 42) {
    if (!s_ready || !text) return;
    uint16_t cx = x;
    for (uint16_t i = 0; text[i] != '\0' && i < maxChars; ++i) {
        if (cx + 6 * scale > kWidth) break;
        drawChar(cx, y, text[i], fg, bg, scale);
        cx += 6 * scale;
    }
}

static void drawTextCentered(uint16_t y, const char* text, uint16_t fg, uint16_t bg, uint8_t scale) {
    if (!text) return;
    size_t len = std::strlen(text);
    size_t px = len * 6 * scale;
    uint16_t x = (px < kWidth) ? static_cast<uint16_t>((kWidth - px) / 2) : 6;
    drawText(x, y, text, fg, bg, scale);
}

static void drawHeaderLocked() {
    fillRect(0, 0, kWidth, 32, kHeader);
    drawText(12, 9, s_botName, kWhite, kHeader, 2, 16);
    const char* badge = s_appOk ? "APP ON" : (s_relayOk ? "RELAY" : (s_wifiOk ? "WIFI" : "OFF"));
    uint16_t bCol = s_appOk ? kGreen : (s_relayOk ? kCyan : (s_wifiOk ? kAmber : kPink));
    drawText(242, 12, badge, bCol, kHeader, 1, 10);
}

static void drawEyesLocked(uint16_t eyeColor, bool wide = false) {
    uint16_t h = wide ? 56 : 44;
    uint16_t y = wide ? 78 : 84;
    fillRect(68, y, 52, h, eyeColor);
    fillRect(200, y, 52, h, eyeColor);
    // Eye sparkle
    fillRect(78, y + 8, 12, 12, kWhite);
    fillRect(210, y + 8, 12, 12, kWhite);
}

esp_err_t init() {
    if (s_ready) return ESP_OK;
    s_mtx = xSemaphoreCreateMutex();

    // Keep shared SPI chip selects HIGH so SD / Touch never contend with TFT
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
    dev.clock_speed_hz = 20 * 1000 * 1000;
    dev.mode = 0;
    dev.spics_io_num = NASHA_TFT_CS_PIN;
    dev.queue_size = 4;
    err = spi_bus_add_device(SPI2_HOST, &dev, &s_spi);
    if (err != ESP_OK) {
        ESP_LOGW(TAG, "SPI add device failed (%s)", esp_err_to_name(err));
        return err;
    }

    // Hardware reset
    gpio_set_level(NASHA_TFT_RST_PIN, 0);
    vTaskDelay(pdMS_TO_TICKS(50));
    gpio_set_level(NASHA_TFT_RST_PIN, 1);
    vTaskDelay(pdMS_TO_TICKS(120));

    sendCmd(0x01); // SWRESET
    vTaskDelay(pdMS_TO_TICKS(150));

    // Standard ILI9341 panel init sequence (matches Adafruit_ILI9341::begin())
    { const uint8_t d[] = {0x03, 0x80, 0x02}; sendCmd(0xEF); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x00, 0xC1, 0x30}; sendCmd(0xCF); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x64, 0x03, 0x12, 0x81}; sendCmd(0xED); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x85, 0x00, 0x78}; sendCmd(0xE8); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x39, 0x2C, 0x00, 0x34, 0x02}; sendCmd(0xCB); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x20}; sendCmd(0xF7); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x00, 0x00}; sendCmd(0xEA); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x23}; sendCmd(0xC0); sendData(d, sizeof(d)); }       // Power control 1
    { const uint8_t d[] = {0x10}; sendCmd(0xC1); sendData(d, sizeof(d)); }       // Power control 2
    { const uint8_t d[] = {0x3E, 0x28}; sendCmd(0xC5); sendData(d, sizeof(d)); } // VCOM control 1
    { const uint8_t d[] = {0x86}; sendCmd(0xC7); sendData(d, sizeof(d)); }       // VCOM control 2

    uint8_t madctl = NASHA_TFT_MADCTL; // 0x20 = MV=1, RGB, full 320x240 landscape
    sendCmd(0x36); sendData(&madctl, 1);

    { const uint8_t d[] = {0x55}; sendCmd(0x3A); sendData(d, sizeof(d)); }       // RGB565
    { const uint8_t d[] = {0x00, 0x18}; sendCmd(0xB1); sendData(d, sizeof(d)); } // Frame rate
    { const uint8_t d[] = {0x08, 0x82, 0x27}; sendCmd(0xB6); sendData(d, sizeof(d)); } // Display function control
    { const uint8_t d[] = {0x00}; sendCmd(0xF2); sendData(d, sizeof(d)); }       // 3Gamma disable
    { const uint8_t d[] = {0x01}; sendCmd(0x26); sendData(d, sizeof(d)); }       // Gamma curve 1

    sendCmd(0x11); // SLPOUT
    vTaskDelay(pdMS_TO_TICKS(150));
    sendCmd(0x29); // DISPON
    vTaskDelay(pdMS_TO_TICKS(20));

    s_ready = true;
    // Clear the ENTIRE 320x240 GRAM immediately so zero snow/static remains
    fillRect(0, 0, kWidth, kHeight, kBg);
    showMode(Mode::BOOT, "STARTING...", "NASHA OS");
    ESP_LOGI(TAG, "ILI9341 ready (320x240, CS=%d DC=%d RST=%d MADCTL=0x%02X)",
             NASHA_TFT_CS_PIN, NASHA_TFT_DC_PIN, NASHA_TFT_RST_PIN, NASHA_TFT_MADCTL);
    return ESP_OK;
}

bool isReady() { return s_ready; }

void setBotName(const char* name) {
    if (!name || !name[0]) return;
    if (s_mtx && xSemaphoreTake(s_mtx, pdMS_TO_TICKS(100)) == pdTRUE) {
        std::strncpy(s_botName, name, sizeof(s_botName) - 1);
        s_botName[sizeof(s_botName) - 1] = '\0';
        drawHeaderLocked();
        xSemaphoreGive(s_mtx);
    }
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
        drawHeaderLocked();
        xSemaphoreGive(s_mtx);
    }
}

void showMode(Mode mode, const char* line1, const char* line2) {
    if (!s_ready || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;

    fillRect(0, 30, kWidth, kHeight - 30, kBg);
    drawHeaderLocked();

    switch (mode) {
        case Mode::IDLE:
            drawEyesLocked(kAccent, false);
            drawTextCentered(168, line1 ? line1 : "SAY 'NASHA'", kMuted, kBg, 2);
            drawTextCentered(205, s_ip, kMuted, kBg, 1);
            break;
        case Mode::LISTENING:
            drawEyesLocked(kGreen, true);
            drawTextCentered(168, "LISTENING...", kGreen, kBg, 2);
            break;
        case Mode::THINKING:
            drawEyesLocked(kAmber, false);
            drawTextCentered(168, "THINKING...", kAmber, kBg, 2);
            break;
        case Mode::SPEAKING:
            drawEyesLocked(kCyan, true);
            drawTextCentered(168, "SPEAKING", kCyan, kBg, 2);
            if (line1) drawTextCentered(200, line1, kWhite, kBg, 1);
            break;
        default:
            drawEyesLocked(kAccent, false);
            if (line1) drawTextCentered(165, line1, kWhite, kBg, 2);
            if (line2) drawTextCentered(198, line2, kMuted, kBg, 1);
            break;
    }

    xSemaphoreGive(s_mtx);
}

void showPairingCode(const char* code, const char* ipStr) {
    if (!s_ready || !s_mtx || !code) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;
    fillRect(0, 0, kWidth, kHeight, kBg);
    drawHeaderLocked();
    fillRect(26, 56, kWidth - 52, 126, kCard);
    drawTextCentered(72, "PAIRING CODE", kAccent, kCard, 2);
    drawTextCentered(114, code, kGreen, kCard, 4);
    drawTextCentered(196, ipStr ? ipStr : s_ip, kMuted, kBg, 1);
    drawTextCentered(214, "ENTER IN NASHA APP", kMuted, kBg, 1);
    xSemaphoreGive(s_mtx);
}

void showReminder(const char* title, const char* timeStr) {
    if (!s_ready || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;
    fillRect(0, 30, kWidth, kHeight - 30, kBg);
    drawHeaderLocked();
    fillRect(20, 56, kWidth - 40, 148, kCard);
    drawTextCentered(72, "REMINDER!", kAmber, kCard, 2);
    if (title) drawTextCentered(118, title, kWhite, kCard, 2);
    if (timeStr) drawTextCentered(162, timeStr, kCyan, kCard, 2);
    xSemaphoreGive(s_mtx);
}

void showNotification(const char* title, const char* body) {
    if (!s_ready || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;
    fillRect(16, 152, kWidth - 32, 74, kCard);
    drawText(28, 162, title ? title : "ALERT", kAccent, kCard, 2, 18);
    if (body) drawText(28, 192, body, kWhite, kCard, 1, 40);
    xSemaphoreGive(s_mtx);
}

void showNowPlaying(const char* track, const char* artist) {
    if (!s_ready || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;
    fillRect(0, 30, kWidth, kHeight - 30, kBg);
    drawHeaderLocked();
    fillRect(20, 62, kWidth - 40, 128, kCard);
    drawTextCentered(78, "NOW PLAYING", kGreen, kCard, 2);
    if (track) drawTextCentered(118, track, kWhite, kCard, 2);
    if (artist && artist[0]) drawTextCentered(156, artist, kMuted, kCard, 1);
    xSemaphoreGive(s_mtx);
}

void showWifiSetup(const char* apSsid, const char* apIp) {
    if (!s_ready || !s_mtx) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(200)) != pdTRUE) return;
    fillRect(0, 30, kWidth, kHeight - 30, kBg);
    drawHeaderLocked();
    drawTextCentered(74, "WIFI SETUP MODE", kAmber, kBg, 2);
    drawTextCentered(116, apSsid ? apSsid : "NASHA_SETUP_AP", kWhite, kBg, 2);
    drawTextCentered(156, apIp ? apIp : "192.168.4.1", kCyan, kBg, 2);
    drawTextCentered(198, "OPEN APP -> WIFI SETUP", kMuted, kBg, 1);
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

}  // namespace nasha::display
