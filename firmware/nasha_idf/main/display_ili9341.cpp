#include "display_ili9341.h"
#include "arcade_games.h"
#include "lovebot_ui.h"
#include "audio_output.h"
#include "relay_client.h"
#include "wake_word.h"
#include "nasha_config.h"
#include "driver/gpio.h"
#include "driver/spi_master.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include <cmath>
#include <cstdio>
#include <cstring>
#include <ctime>

namespace nasha::display {

static const char* TAG = "nasha_tft";

// Native 320x240 landscape canvas (matches verified Nasha_Voice_Assistant.ino & Stage 2/3/4/5/6).
// On this MV-inverted panel, MADCTL=0x40 (MV=0, MX=1, BGR=0) gives exact 320x240 landscape GRAM with true RGB order.
static constexpr uint16_t kWidth  = 320;
static constexpr uint16_t kHeight = 240;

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
static uint16_t* s_dmaBuf = nullptr; // Internal DMA bounce buffer (avoids 640B stack alloc & speeds flush)
static uint16_t s_dmaRows = 0;
static constexpr uint16_t kDmaChunkRows = 4;
static TaskHandle_t s_animUiTask = nullptr;
static volatile Mode s_mode = Mode::BOOT;
static volatile bool s_animActive = false;
static volatile bool s_videoActive = false;
static volatile bool s_captionDirty = false;
static char s_caption[48] = "STANDBY";
static bool s_ready = false;
static char s_botName[32] = "NASHA";
static char s_ip[20] = "0.0.0.0";
static bool s_wifiOk = false;
static bool s_relayOk = false;
static bool s_appOk = false;

// Spotify-style Now Playing state (inspired by spotifyesp32-screens 2-player-320x240.png & sample-actual-song.png)
static char s_musicTrack[48] = "";
static char s_musicArtist[36] = "";
static char s_musicAlbum[36] = "";
static bool s_musicPaused = false;
static bool s_musicEnded = false;
static uint32_t s_musicDurationSec = 0;
static uint32_t s_musicBasePosSec = 0;
static int64_t s_musicStartMs = 0;
static int64_t s_musicLastTickMs = 0;
static int64_t s_musicEndHoldUntilMs = 0;
static int64_t s_lastArtReqMs = 0;
static uint8_t s_artReqCount = 0;
static volatile bool s_musicDirty = false;
static volatile bool s_hasActiveMusic = false;
static volatile bool s_uiDirty = true;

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
    spi_device_transmit(s_spi, &t);
}

static void sendData(const uint8_t* data, size_t len) {
    if (len == 0) return;
    gpio_set_level(NASHA_TFT_DC_PIN, 1);
    spi_transaction_t t = {};
    t.length = len * 8;
    t.tx_buffer = data;
    spi_device_transmit(s_spi, &t);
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

// Direct native 320x240 row-major flush (matches Adafruit_ILI9341 setRotation(3) + MADCTL=0x48).
static void flushFullLocked() {
    if (!s_ready || !s_fb || !s_dmaBuf || s_dmaRows == 0) return;
    setPhysWindow(0, 0, kWidth - 1, kHeight - 1);
    gpio_set_level(NASHA_TFT_DC_PIN, 1);

    for (uint16_t y = 0; y < kHeight; y += s_dmaRows) {
        uint16_t rows = kHeight - y;
        if (rows > s_dmaRows) rows = s_dmaRows;
        size_t bytes = static_cast<size_t>(rows) * kWidth * sizeof(uint16_t);
        std::memcpy(s_dmaBuf, s_fb + y * kWidth, bytes);
        spi_transaction_t t = {};
        t.length = bytes * 8;
        t.tx_buffer = s_dmaBuf;
        // Interrupt-driven DMA transfer frees Core 0 CPU for Wi-Fi / TLS / WSS RX during TTS!
        spi_device_transmit(s_spi, &t);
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

static int wrapTextLines(const char* text, int maxCols, int maxLines, char out[][32]) {
    if (!text || maxCols <= 0 || maxLines <= 0) return 0;
    if (maxCols > 30) maxCols = 30;
    const char* p = text;
    int count = 0;
    while (*p && count < maxLines) {
        while (*p == ' ' || *p == '\t' || *p == '\r') ++p;
        if (!*p) break;
        int len = 0;
        int lastSpace = -1;
        while (p[len] && p[len] != '\n' && len < maxCols) {
            if (p[len] == ' ') lastSpace = len;
            ++len;
        }
        bool hasMore = (p[len] != '\0');
        int take = len;
        if (hasMore && p[len] == '\n') {
            take = len;
        } else if (hasMore && p[len] != ' ' && lastSpace > 0 && count < maxLines - 1) {
            take = lastSpace;
        }
        std::memcpy(out[count], p, static_cast<size_t>(take));
        out[count][take] = '\0';
        // Trim trailing spaces
        while (take > 0 && out[count][take - 1] == ' ') {
            out[count][--take] = '\0';
        }
        p += take;
        if (*p == '\n') ++p;
        ++count;
    }
    // Skip whitespace to check if text was truncated
    while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') ++p;
    if (*p && count > 0 && maxCols >= 3) {
        char* last = out[count - 1];
        int l = static_cast<int>(std::strlen(last));
        if (l > maxCols - 3) l = maxCols - 3;
        last[l] = '.'; last[l + 1] = '.'; last[l + 2] = '.'; last[l + 3] = '\0';
    }
    return count;
}

static int fbDrawTextWrappedCentered(int startY, const char* text, uint16_t fg,
                                     uint8_t scale, int maxLines, int lineStep) {
    if (!text || !text[0]) return 0;
    int maxCols = (kWidth - 20) / (6 * scale);
    if (maxCols < 4) maxCols = 4;
    char lines[6][32];
    if (maxLines > 6) maxLines = 6;
    int n = wrapTextLines(text, maxCols, maxLines, lines);
    for (int i = 0; i < n; ++i) {
        fbDrawTextCentered(startY + i * lineStep, lines[i], fg, scale);
    }
    return n;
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

static void fbDrawTextLeft(int x, int y, const char* text, uint16_t fg, uint8_t scale, int maxPx) {
    if (!text) return;
    int cx = x;
    int step = 6 * scale;
    for (size_t i = 0; text[i] != '\0' && (cx + step) <= (x + maxPx); ++i) {
        fbDrawChar(cx, y, text[i], fg, scale);
        cx += step;
    }
}

static inline uint16_t rgb565(uint8_t r, uint8_t g, uint8_t b) {
    return static_cast<uint16_t>(((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >> 3));
}

static void drawWrappedTitle(int x, int y, const char* text, uint16_t fg, uint8_t scale, int maxCharsPerLine) {
    if (!text || !text[0]) return;
    size_t len = std::strlen(text);
    char line1[32] = {0};
    char line2[32] = {0};
    if (static_cast<int>(len) <= maxCharsPerLine) {
        std::strncpy(line1, text, sizeof(line1) - 1);
    } else {
        int split = maxCharsPerLine;
        for (int i = maxCharsPerLine; i > maxCharsPerLine / 2; --i) {
            if (text[i] == ' ') { split = i; break; }
        }
        size_t n1 = static_cast<size_t>(split);
        if (n1 >= sizeof(line1)) n1 = sizeof(line1) - 1;
        std::memcpy(line1, text, n1);
        line1[n1] = '\0';
        const char* rest = text + split;
        while (*rest == ' ') ++rest;
        std::strncpy(line2, rest, sizeof(line2) - 1);
        if (std::strlen(line2) > static_cast<size_t>(maxCharsPerLine)) {
            int cap = maxCharsPerLine;
            if (cap >= 3 && cap < static_cast<int>(sizeof(line2))) {
                line2[cap - 2] = '.';
                line2[cap - 1] = '.';
                line2[cap] = '\0';
            }
        }
    }
    fbDrawTextLeft(x, y, line1, fg, scale, maxCharsPerLine * 6 * scale);
    if (line2[0]) {
        fbDrawTextLeft(x, y + 8 * scale + 3, line2, fg, scale, maxCharsPerLine * 6 * scale);
    }
}

static uint32_t hashTrack(const char* s) {
    uint32_t h = 2166136261U;
    if (!s) return h;
    for (const unsigned char* p = reinterpret_cast<const unsigned char*>(s); *p; ++p) {
        h ^= *p;
        h *= 16777619U;
    }
    return h;
}

static void drawAlbumArtLocked(int x, int y, int size, int radius, const char* track) {
    struct Palette { uint8_t r1, g1, b1; uint8_t r2, g2, b2; uint8_t sr, sg, sb; };
    static const Palette kPalettes[4] = {
        { 72,  14,  88, 255,  72,  76, 255, 224, 150}, // Purple -> Pink/Coral (exact 2-player mockup!)
        {238, 108,  26,  42,  62, 126, 255, 218, 128}, // Sunset orange -> Blue + warm sun (sample-actual-song!)
        { 18,  98, 126,  24, 186, 128, 210, 255, 220}, // Deep teal -> Spotify emerald
        {178,  34,  92, 244, 148,  48, 255, 234, 168}, // Rose -> Warm gold
    };
    uint32_t h = hashTrack(track);
    const Palette& p = kPalettes[h % 4];
    const bool showSun = (h & 4U) != 0;
    const int cx = x + size / 2;
    const int cy = y + size / 2;
    const int sunR = size * 24 / 100;
    const int sunR2 = sunR * sunR;
    const int r2 = radius * radius;
    const uint16_t sunBe = be565(rgb565(p.sr, p.sg, p.sb));

    // Outer subtle card rim (matches rounded dark border in 2-player-320x240.png)
    fbFillRoundRect(x - 3, y - 3, size + 6, size + 6, radius + 2, rgb565(50, 50, 50));

    for (int dy = 0; dy < size; ++dy) {
        uint16_t* row = s_fb + (y + dy) * kWidth + x;
        for (int dx = 0; dx < size; ++dx) {
            // Rounded corner clip
            int ox = 0;
            int oy = 0;
            if (dx < radius) ox = radius - dx;
            else if (dx >= size - radius) ox = dx - (size - radius - 1);
            if (dy < radius) oy = radius - dy;
            else if (dy >= size - radius) oy = dy - (size - radius - 1);
            if (ox > 0 && oy > 0 && (ox * ox + oy * oy) > r2) continue;

            if (showSun) {
                int sx = dx - (cx - x);
                int sy = dy - (cy - y);
                if (sx * sx + sy * sy <= sunR2) {
                    row[dx] = sunBe;
                    continue;
                }
            }
            int t = ((dx + dy) * 255) / (2 * (size - 1));
            uint8_t r = static_cast<uint8_t>(p.r1 + ((int(p.r2) - int(p.r1)) * t) / 255);
            uint8_t g = static_cast<uint8_t>(p.g1 + ((int(p.g2) - int(p.g1)) * t) / 255);
            uint8_t b = static_cast<uint8_t>(p.b1 + ((int(p.b2) - int(p.b1)) * t) / 255);
            row[dx] = be565(rgb565(r, g, b));
        }
    }
}

[[maybe_unused]] static void renderSpotifyNowPlayingLocked(unsigned long tick) {
    // Colors matching C:\Users\navan\Downloads\spotifyesp32-screens\2-player-320x240.png
    const uint16_t kHeaderBg = 0x0000;
    const uint16_t kBodyBg   = rgb565(22, 22, 22);
    const uint16_t kMagenta  = rgb565(250, 42, 210);
    const uint16_t kDateCyan = rgb565(40, 200, 255);
    const uint16_t kArtistFg = rgb565(184, 184, 184);
    const uint16_t kAlbumFg  = rgb565(132, 132, 132);
    const uint16_t kTrackBg  = rgb565(64, 64, 64);
    const uint16_t kSpotGrn  = rgb565(29, 185, 84);
    const uint16_t kPauseAmb = rgb565(255, 165, 0);

    fbFillRect(0, 0, kWidth, 24, kHeaderBg);
    fbFillRect(0, 24, kWidth, kHeight - 24, kBodyBg);

    // Top bar: left magenta title, right cyan date or source
    char headerLeft[48];
    snprintf(headerLeft, sizeof(headerLeft), "%s | v1.0", s_botName[0] ? s_botName : "NASHA");
    fbDrawTextLeft(10, 8, headerLeft, kMagenta, 1, 180);

    char headerRight[24] = "LIVE STREAM";
    time_t now = 0;
    time(&now);
    if (now > 1700000000) {
        struct tm ti = {};
        localtime_r(&now, &ti);
        static const char* kDays[7] = {"SUN","MON","TUE","WED","THU","FRI","SAT"};
        static const char* kMons[12] = {"JAN","FEB","MAR","APR","MAY","JUN","JUL","AUG","SEP","OCT","NOV","DEC"};
        snprintf(headerRight, sizeof(headerRight), "%s, %s %d", kDays[ti.tm_wday % 7], kMons[ti.tm_mon % 12], ti.tm_mday);
    }
    int rightW = static_cast<int>(std::strlen(headerRight)) * 6;
    fbDrawTextLeft(kWidth - rightW - 10, 8, headerRight, kDateCyan, 1, rightW + 4);

    // Left: rounded gradient album cover
    drawAlbumArtLocked(14, 42, 136, 8, s_musicTrack);

    // Right: track title (bold 2x), artist, album/source, status pill
    drawWrappedTitle(168, 54, s_musicTrack, kWhite, 2, 11);
    if (s_musicArtist[0]) {
        fbDrawTextLeft(168, 96, s_musicArtist, kArtistFg, 1, 142);
    }
    if (s_musicAlbum[0]) {
        fbDrawTextLeft(168, 112, s_musicAlbum, kAlbumFg, 1, 142);
    }

    // Status pill (amber "PAUSED" matching mockup, or Spotify green "PLAYING" + live mini bars)
    const int pillX = 168;
    const int pillY = 136;
    const int pillW = 76;
    const int pillH = 22;
    if (s_musicPaused) {
        fbFillRoundRect(pillX, pillY, pillW, pillH, 5, kPauseAmb);
        fbDrawTextLeft(pillX + 20, pillY + 7, "PAUSED", 0x0000, 1, pillW - 20);
    } else {
        fbFillRoundRect(pillX, pillY, pillW, pillH, 5, kSpotGrn);
        fbDrawTextLeft(pillX + 18, pillY + 7, "PLAYING", 0x0000, 1, pillW - 18);
        // Animated 3-bar mini equalizer inside left side of green pill
        for (int i = 0; i < 3; ++i) {
            int bh = 4 + static_cast<int>(6.0f * (0.5f + 0.5f * std::sin(tick * 0.8f + i * 1.4f)));
            fbFillRect(pillX + 6 + i * 3, pillY + 16 - bh, 2, bh, 0x0000);
        }
    }

    // Bottom timestamps + rounded progress bar (matches 2-player-320x240.png & sample-actual-song.png)
    uint32_t elapsed = s_musicBasePosSec;
    if (!s_musicPaused && s_musicStartMs > 0) {
        int64_t dtSec = (esp_timer_get_time() / 1000LL - s_musicStartMs) / 1000LL;
        if (dtSec > 0) elapsed += static_cast<uint32_t>(dtSec);
    }
    uint32_t total = (s_musicDurationSec > 0) ? s_musicDurationSec : 210U; // 3:30 default visual bar for live streams
    if (elapsed > total) elapsed = (s_musicDurationSec > 0) ? total : (elapsed % total);

    char leftTs[12];
    char rightTs[12];
    snprintf(leftTs, sizeof(leftTs), "%lu:%02lu", static_cast<unsigned long>(elapsed / 60), static_cast<unsigned long>(elapsed % 60));
    if (s_musicDurationSec > 0) {
        snprintf(rightTs, sizeof(rightTs), "%lu:%02lu", static_cast<unsigned long>(total / 60), static_cast<unsigned long>(total % 60));
    } else {
        std::strcpy(rightTs, "LIVE");
    }
    fbDrawTextLeft(14, 198, leftTs, kArtistFg, 1, 60);
    int rTsW = static_cast<int>(std::strlen(rightTs)) * 6;
    fbDrawTextLeft(kWidth - 14 - rTsW, 198, rightTs, kArtistFg, 1, rTsW + 4);

    constexpr int barX = 14;
    constexpr int barY = 212;
    constexpr int barW = kWidth - 28;
    constexpr int barH = 6;
    fbFillRoundRect(barX, barY, barW, barH, 3, kTrackBg);
    int fillW = static_cast<int>((static_cast<uint64_t>(elapsed) * barW) / (total > 0 ? total : 1));
    if (fillW < 6) fillW = 6;
    if (fillW > barW) fillW = barW;
    fbFillRoundRect(barX, barY, fillW, barH, 3, kWhite);
}

static void renderLoveBotUiLocked(Mode m, unsigned long tick, int drift, int blink) {
    nasha::ui::RuntimeStatus st;
    st.botName = s_botName;
    st.wifiConnected = s_wifiOk;
    st.relayConnected = s_relayOk;
    st.appOnline = s_appOk;
    st.ipStr = s_ip;
    st.micMuted = nasha::audio_out::isMuted();
    st.volumePct = static_cast<int>(nasha::audio_out::getVolume() * 100.0f + 0.5f);
    st.caption = s_caption;
    st.driftX = drift;
    st.blink = blink;
    st.tick = static_cast<uint32_t>(tick);
    if (m == Mode::LISTENING) st.expr = nasha::ui::FaceExpr::LISTENING;
    else if (m == Mode::THINKING) st.expr = nasha::ui::FaceExpr::THINKING;
    else if (m == Mode::SPEAKING) st.expr = nasha::ui::FaceExpr::SPEAKING;
    else st.expr = nasha::ui::FaceExpr::IDLE;

    st.track = s_musicTrack;
    st.artist = s_musicArtist;
    st.album = s_musicAlbum;
    st.musicPaused = s_musicPaused;
    st.musicEnded = s_musicEnded;
    uint32_t elapsed = s_hasActiveMusic ? s_musicBasePosSec : 0U;
    int64_t nowMs = esp_timer_get_time() / 1000LL;
    if (s_hasActiveMusic && !s_musicPaused && !s_musicEnded && s_musicStartMs > 0 && nasha::audio_out::isPlaying()) {
        // Freeze the clock if no 'play' tick arrived for >12 s (stops runaway ticking forever!)
        int64_t tickRefMs = (s_musicLastTickMs > 0 && (nowMs - s_musicLastTickMs) > 12000LL)
            ? (s_musicLastTickMs + 12000LL)
            : nowMs;
        int64_t dtSec = (tickRefMs - s_musicStartMs) / 1000LL;
        if (dtSec > 0) elapsed += static_cast<uint32_t>(dtSec);
    }
    // Option A: Keep full 10.0 s anti-break PSRAM cushion (kMusicWssPrebufBytes = 480000)
    // and sync the TFT progress clock to the exact second heard from the speaker:
    //   displayedPosSec = max(0, remotePosSec - ringBufferBytes / 48000 - 0.6)
    if (s_hasActiveMusic && !s_musicPaused && !s_musicEnded && !nasha::audio_out::isTtsBusy() && nasha::audio_out::isPlaying()) {
        float bufSec = static_cast<float>(nasha::audio_out::getBufferedMs()) / 1000.0f;
        float tailSec = nasha::audio_out::isMusicLanUdp() ? 0.2f : 0.6f;
        float compensated = static_cast<float>(elapsed) - bufSec - tailSec;
        elapsed = (compensated > 0.0f) ? static_cast<uint32_t>(compensated) : 0U;
    }
    if (s_musicDurationSec > 15U && elapsed >= s_musicDurationSec) {
        elapsed = s_musicDurationSec;
        // Hold screen + artwork intact during the extra drain tail (+10 s Relay / +5 s LAN if draining)
        if (!s_musicPaused && !s_musicEnded) {
            bool isLan = nasha::audio_out::isMusicLanUdp();
            int64_t holdMs = isLan ? 5000LL : 10000LL;
            if (s_musicEndHoldUntilMs == 0) {
                s_musicEndHoldUntilMs = nowMs + holdMs;
            } else if (nowMs >= s_musicEndHoldUntilMs || (isLan && !nasha::audio_out::isPlaying())) {
                s_musicEnded = true;
                nasha::ui::setMusicEndedLocal(true);
            }
        }
    } else if (s_musicDurationSec > 15U && elapsed + 2U < s_musicDurationSec) {
        s_musicEndHoldUntilMs = 0;
        if (s_musicEnded) {
            s_musicEnded = false;
            nasha::ui::setMusicEndedLocal(false);
        }
    }
    st.posSec = s_hasActiveMusic ? elapsed : 0U;
    st.durSec = s_hasActiveMusic ? s_musicDurationSec : 0U;

    nasha::ui::renderScreen(s_fb, kWidth, kHeight, st);
}

static void displayAnimTask(void*) {
    unsigned long tick = 0;
    Mode lastMode = Mode::BOOT;
    nasha::ui::Screen lastScr = nasha::ui::Screen::HOME;
    int64_t lastSpeakingMs = 0;

    while (true) {
        uint32_t delayMs = 120;
        if (s_ready && !s_animActive && !s_videoActive) {
            if (nasha::ui::processPendingAlbumArt()) {
                s_artReqCount = 0;
                s_uiDirty = true;
            }
            // Auto-retry missing song thumbnail up to 3 times (every 4 s) if a packet was missed
            if (s_hasActiveMusic && s_musicTrack[0] != '\0' && !nasha::ui::hasAlbumArt() && s_artReqCount < 3) {
                int64_t nowArtMs = esp_timer_get_time() / 1000LL;
                if (nowArtMs - s_lastArtReqMs >= 4000LL) {
                    s_lastArtReqMs = nowArtMs;
                    s_artReqCount++;
                    char esc[96] = {0};
                    size_t ei = 0;
                    for (size_t i = 0; s_musicTrack[i] != '\0' && ei + 2 < sizeof(esc); ++i) {
                        char c = s_musicTrack[i];
                        if (c == '"' || c == '\\') esc[ei++] = '\\';
                        esc[ei++] = (static_cast<unsigned char>(c) >= 32 && static_cast<unsigned char>(c) <= 126) ? c : ' ';
                    }
                    char req[160];
                    snprintf(req, sizeof(req), "{\"type\":\"media_control\",\"action\":\"request_art\",\"track\":\"%s\"}", esc);
                    nasha::relay::sendControlJson(req);
                }
            }
            Mode m = s_mode;
            // Auto-open YouTube Music player whenever LAN UDP / Cloudflare LBRA music stream starts!
            static bool s_wasMusicPlaying = false;
            bool musicNow = nasha::audio_out::isPlaying() && !nasha::audio_out::isTtsBusy() && !nasha::audio_out::isMusicPaused() && !nasha::audio_out::isToneGuardActive();
            if (m != Mode::REMINDER && musicNow && !s_wasMusicPlaying && !nasha::arcade::isActive()) {
                nasha::ui::setScreen(nasha::ui::Screen::SPOTIFY);
                nasha::ui::setMusicPausedLocal(false);
                s_uiDirty = true;
            }
            s_wasMusicPlaying = musicNow;
            // Keep middle Play/Pause square/triangle strictly synced to live playback state
            if (musicNow) {
                nasha::ui::setMusicPausedLocal(false);
            } else if (!s_musicPaused && nasha::audio_out::isMusicPaused()) {
                nasha::ui::setMusicPausedLocal(true);
            }
            // Auto-clear SPEAKING once TTS/audio playback actually finishes,
            // but NEVER drop to IDLE while wake engine is actively LISTENING or WAITING_RESPONSE!
            if (m == Mode::SPEAKING) {
                int64_t nowMs = esp_timer_get_time() / 1000LL;
                if (nasha::audio_out::isTtsBusy() || nasha::audio_out::isPlaying()) {
                    lastSpeakingMs = nowMs;
                } else if (lastSpeakingMs > 0 && (nowMs - lastSpeakingMs) > 2000LL) {
                    auto ws = nasha::wake::getState();
                    if (ws == nasha::wake::State::CAPTURING_COMMAND) {
                        s_mode = Mode::LISTENING;
                        m = Mode::LISTENING;
                        std::strcpy(s_caption, "LISTENING...");
                    } else if (ws == nasha::wake::State::WAITING_RESPONSE) {
                        s_mode = Mode::THINKING;
                        m = Mode::THINKING;
                        std::strcpy(s_caption, "UNDERSTANDING...");
                    } else {
                        s_mode = Mode::IDLE;
                        m = Mode::IDLE;
                        std::strcpy(s_caption, "STANDBY");
                    }
                    s_captionDirty = true;
                    lastSpeakingMs = 0;
                } else if (lastSpeakingMs == 0) {
                    lastSpeakingMs = nowMs;
                }
            } else if (m == Mode::THINKING && nasha::audio_out::isTtsBusy() && nasha::audio_out::isPlaying()) {
                s_mode = Mode::SPEAKING;
                m = Mode::SPEAKING;
                std::strcpy(s_caption, "SPEAKING");
                s_captionDirty = true;
                lastSpeakingMs = esp_timer_get_time() / 1000LL;
            } else {
                lastSpeakingMs = 0;
            }
            bool isAnimated = (m == Mode::IDLE || m == Mode::LISTENING || m == Mode::THINKING || m == Mode::SPEAKING || m == Mode::MUSIC);
            if (isAnimated) {
                nasha::ui::Screen scr = nasha::ui::getScreen();
                bool needDraw = (m != lastMode) || (scr != lastScr) || s_captionDirty || s_uiDirty || (m == Mode::MUSIC && s_musicDirty);
                int drift = 0;
                int blink = 0;
                if (nasha::arcade::isActive()) {
                    needDraw = true;
                    delayMs = 45; // Smooth ~22 fps Arcade games!
                } else if (scr == nasha::ui::Screen::HOME && m == Mode::IDLE) {
                    int phase = static_cast<int>(tick % 60);
                    drift = (phase > 18 && phase < 32) ? 6 : ((phase > 36 && phase < 48) ? -6 : 0);
                    blink = (phase == 54 || phase == 57) ? 1 : ((phase == 55 || phase == 56) ? 2 : 0);
                    needDraw = true;
                    delayMs = 120;
                } else if (scr == nasha::ui::Screen::SPOTIFY) {
                    needDraw = true;
                    delayMs = 1000;
                } else if (scr == nasha::ui::Screen::WALLPAPERS) {
                    needDraw = true;
                    delayMs = 180;
                } else if (scr != nasha::ui::Screen::HOME) {
                    needDraw = needDraw || ((tick % 5) == 0);
                    delayMs = 150;
                } else {
                    needDraw = true;
                    delayMs = (m == Mode::SPEAKING) ? 220 : 140;
                }

                if (needDraw && xSemaphoreTake(s_mtx, pdMS_TO_TICKS(100)) == pdTRUE) {
                    // Re-check inside lock so we never overwrite a freshly started Animation Studio / live video frame
                    if (!s_animActive && !s_videoActive && s_mode == m) {
                        s_captionDirty = false;
                        s_musicDirty = false;
                        s_uiDirty = false;
                        lastMode = m;
                        lastScr = scr;
                        renderLoveBotUiLocked(m, tick, drift, blink);
                        flushFullLocked();
                    }
                    xSemaphoreGive(s_mtx);
                }
            } else {
                lastMode = m;
            }
        }
        tick++;
        vTaskDelay(pdMS_TO_TICKS(delayMs));
    }
}

esp_err_t init() {
    if (s_ready) return ESP_OK;
    s_mtx = xSemaphoreCreateMutex();
    s_fb = static_cast<uint16_t*>(heap_caps_calloc(kWidth * kHeight, sizeof(uint16_t), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    if (!s_fb) {
        ESP_LOGE(TAG, "Failed to allocate 150 KB PSRAM framebuffer");
        return ESP_ERR_NO_MEM;
    }
    s_dmaRows = kDmaChunkRows;
    s_dmaBuf = static_cast<uint16_t*>(heap_caps_malloc(kWidth * s_dmaRows * sizeof(uint16_t), MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL));
    if (!s_dmaBuf) {
        s_dmaRows = 1;
        s_dmaBuf = static_cast<uint16_t*>(heap_caps_malloc(kWidth * sizeof(uint16_t), MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL));
    }
    if (!s_dmaBuf) {
        ESP_LOGE(TAG, "Failed to allocate TFT DMA bounce buffer");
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
    bus.max_transfer_sz = kWidth * 4 * 2;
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

    uint8_t madctl = NASHA_TFT_MADCTL; // 0x40: verified native 320x240 landscape (MV=0, MX=1, BGR=0 true RGB)
    sendCmd(0x36); sendData(&madctl, 1);

    { const uint8_t d[] = {0x55}; sendCmd(0x3A); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x00, 0x18}; sendCmd(0xB1); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x08, 0x82, 0x27}; sendCmd(0xB6); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x00}; sendCmd(0xF2); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x01}; sendCmd(0x26); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x0F, 0x31, 0x2B, 0x0C, 0x0E, 0x08, 0x4E, 0xF1, 0x37, 0x07, 0x10, 0x03, 0x0E, 0x09, 0x00}; sendCmd(0xE0); sendData(d, sizeof(d)); }
    { const uint8_t d[] = {0x00, 0x0E, 0x14, 0x03, 0x11, 0x07, 0x31, 0xC1, 0x48, 0x08, 0x0F, 0x0C, 0x31, 0x36, 0x0F}; sendCmd(0xE1); sendData(d, sizeof(d)); }

    sendCmd(0x11); vTaskDelay(pdMS_TO_TICKS(150));
    sendCmd(0x29); vTaskDelay(pdMS_TO_TICKS(20));

    // Re-apply MADCTL=0x40 right after display-on for exact RGB color order (fixes cyan<->yellow / amber<->blue swap)
    sendCmd(0x36); sendData(&madctl, 1);

    s_ready = true;
    nasha::ui::init();
    showMode(Mode::IDLE);
    if (!s_animUiTask) {
        xTaskCreatePinnedToCore(displayAnimTask, "nasha_ui", 4096, nullptr, 1, &s_animUiTask, 0);
    }
    ESP_LOGI(TAG, "ILI9341 ready: native 320x240 landscape direct flush (MADCTL=0x%02X)", NASHA_TFT_MADCTL);
    return ESP_OK;
}

bool isReady() { return s_ready; }

bool lockBus(uint32_t timeoutMs) {
    if (!s_mtx) return true;
    return xSemaphoreTake(s_mtx, pdMS_TO_TICKS(timeoutMs)) == pdTRUE;
}

void unlockBus() {
    if (s_mtx) xSemaphoreGive(s_mtx);
}

void setAnimationActive(bool active) {
    s_animActive = active;
}

void setVideoActive(bool active) {
    s_videoActive = active;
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
    // Only redraw the status caption on live modes; keep PAIRING / REMINDER / NOTIFICATION / MUSIC / WIFI_SETUP clean
    Mode cur = s_mode;
    bool allowCaption = (cur == Mode::IDLE || cur == Mode::LISTENING || cur == Mode::THINKING || cur == Mode::SPEAKING);
    if (s_ready && s_mtx && !s_animActive && !s_videoActive && allowCaption && xSemaphoreTake(s_mtx, pdMS_TO_TICKS(150)) == pdTRUE) {
        if (!s_animActive && !s_videoActive) {
            drawCaptionLocked(s_appOk ? kCyan : kSubtle);
            flushFullLocked();
        }
        xSemaphoreGive(s_mtx);
    }
}

void showMode(Mode mode, const char* line1, const char*) {
    if (!s_ready || !s_mtx || !s_fb) return;
    // Never let a stray/background IDLE request wipe active LISTENING / UNDERSTANDING / SPEAKING!
    if (mode == Mode::IDLE) {
        auto ws = nasha::wake::getState();
        if (ws == nasha::wake::State::CAPTURING_COMMAND) {
            mode = Mode::LISTENING;
            line1 = "LISTENING...";
        } else if (ws == nasha::wake::State::WAITING_RESPONSE) {
            mode = Mode::THINKING;
            line1 = "UNDERSTANDING...";
        } else if (ws == nasha::wake::State::PLAYING_RESPONSE) {
            return;
        }
    }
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

    // Non-blocking once displayAnimTask is running so WebSocket callbacks never stall ws-client lock!
    if (s_animActive || s_videoActive || s_animUiTask != nullptr) return;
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

void showReminder(const char* title, const char* timeStr, bool alarmPulse) {
    if (!s_ready || !s_mtx || !s_fb) return;
    s_mode = Mode::REMINDER;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(250)) != pdTRUE) return;
    std::memset(s_fb, 0, kWidth * kHeight * sizeof(uint16_t));

    const uint16_t accent = alarmPulse ? static_cast<uint16_t>(0xFA2A) : kAmber;
    // Glowing outer alarm frame
    fbFillRect(0, 0, kWidth, 3, accent);
    fbFillRect(0, kHeight - 3, kWidth, 3, accent);
    fbFillRect(0, 0, 3, kHeight, accent);
    fbFillRect(kWidth - 3, 0, 3, kHeight, accent);

    fbDrawTextCentered(22, "REMINDER ALARM", accent, 2);
    fbFillRect(24, 46, kWidth - 48, 1, accent);

    int titleLines = 0;
    if (title && title[0]) {
        titleLines = fbDrawTextWrappedCentered(58, title, kWhite, 2, 2, 22);
    }
    if (timeStr && timeStr[0]) {
        int timeY = (titleLines >= 2) ? 114 : 98;
        fbDrawTextCentered(timeY, timeStr, kCyan, 2);
    }

    // Prominent STOP button (tap target: x=44..276, y=152..228)
    const uint16_t btnFill = alarmPulse ? static_cast<uint16_t>(0xE127) : static_cast<uint16_t>(0xB0C5);
    const uint16_t btnRim = alarmPulse ? kWhite : static_cast<uint16_t>(0xFBB0);
    fbFillRoundRect(68, 160, 184, 48, 12, btnRim);
    fbFillRoundRect(71, 163, 178, 42, 10, btnFill);
    fbDrawTextCentered(177, "STOP", kWhite, 2);

    fbDrawTextCentered(218, "TAP STOP OR PRESS HOME", kSubtle, 1);
    flushFullLocked();
    xSemaphoreGive(s_mtx);
}

bool isReminderShowing() {
    return s_mode == Mode::REMINDER;
}

void showNotification(const char* title, const char* body) {
    if (!s_ready || !s_mtx || !s_fb) return;
    s_mode = Mode::NOTIFICATION;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(250)) != pdTRUE) return;
    std::memset(s_fb, 0, kWidth * kHeight * sizeof(uint16_t));
    const char* t = (title && title[0]) ? title : "ALERT";
    int titleLines = fbDrawTextWrappedCentered(28, t, kCyan, 2, 2, 20);
    int dividerY = 28 + titleLines * 20 + 6;
    fbFillRect(24, dividerY, kWidth - 48, 1, kMuted);
    if (body && body[0]) {
        const int maxBodyLines = (titleLines >= 2) ? 4 : 5;
        const int lineStep = 22;
        const int maxCols = (kWidth - 20) / (6 * 2);
        char lines[6][32];
        int n = wrapTextLines(body, maxCols, maxBodyLines, lines);
        int availTop = dividerY + 10;
        int availBot = 198;
        int blockH = (n > 0) ? ((n - 1) * lineStep + 14) : 0;
        int bodyY = availTop + (availBot - availTop - blockH) / 2;
        if (bodyY < availTop) bodyY = availTop;
        for (int i = 0; i < n; ++i) {
            fbDrawTextCentered(bodyY + i * lineStep, lines[i], kWhite, 2);
        }
    }
    drawCaptionLocked(kCyan, "NOTIFICATION");
    flushFullLocked();
    xSemaphoreGive(s_mtx);
}

static bool isSameTrackFuzzy(const char* a, const char* b) {
    if (!a || !b || !a[0] || !b[0]) return false;
    char na[24] = {0}, nb[24] = {0};
    auto norm = [](const char* src, char* dst, size_t cap) {
        size_t o = 0;
        for (size_t i = 0; src[i] != '\0' && o + 1 < cap; ++i) {
            char c = src[i];
            if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                dst[o++] = c;
            }
        }
        dst[o] = '\0';
    };
    norm(a, na, sizeof(na));
    norm(b, nb, sizeof(nb));
    size_t la = std::strlen(na), lb = std::strlen(nb);
    size_t cmp = (la < lb) ? la : lb;
    if (cmp >= 8U) {
        return std::strncmp(na, nb, cmp < 14U ? cmp : 14U) == 0;
    }
    return std::strcmp(na, nb) == 0;
}

void showNowPlaying(
    const char* track,
    const char* artist,
    const char* album,
    bool paused,
    uint32_t positionSec,
    uint32_t durationSec
) {
    if (!s_ready || !s_mtx || !s_fb) return;
    bool trackChanged = false;
    int64_t nowMs = esp_timer_get_time() / 1000LL;
    if (track && track[0]) {
        // Fuzzy match avoids wiping real album art when YouTube sends a slightly different/truncated title
        trackChanged = (s_musicTrack[0] == '\0') || !isSameTrackFuzzy(s_musicTrack, track);
        std::strncpy(s_musicTrack, track, sizeof(s_musicTrack) - 1);
        s_musicTrack[sizeof(s_musicTrack) - 1] = '\0';
        if (trackChanged) {
            nasha::ui::clearAlbumArt();
            s_musicDurationSec = 0;
            s_musicEnded = false;
            s_musicEndHoldUntilMs = 0;
            s_artReqCount = 0;
            s_lastArtReqMs = 0;
            nasha::ui::setMusicEndedLocal(false);
        }
    }
    if (artist) {
        std::strncpy(s_musicArtist, artist, sizeof(s_musicArtist) - 1);
        s_musicArtist[sizeof(s_musicArtist) - 1] = '\0';
    }
    if (album && album[0]) {
        std::strncpy(s_musicAlbum, album, sizeof(s_musicAlbum) - 1);
        s_musicAlbum[sizeof(s_musicAlbum) - 1] = '\0';
    } else if (artist && artist[0]) {
        // Show clean fallback label matching the 3rd line in 2-player-320x240.png
        std::strncpy(s_musicAlbum, paused ? "Paused" : "Nasha Player", sizeof(s_musicAlbum) - 1);
        s_musicAlbum[sizeof(s_musicAlbum) - 1] = '\0';
    }
    s_musicPaused = paused;
    nasha::ui::setMusicPausedLocal(paused);
    if (!paused && s_musicEnded && durationSec > 15U && positionSec + 3U < durationSec) {
        s_musicEnded = false;
        s_musicEndHoldUntilMs = 0;
        nasha::ui::setMusicEndedLocal(false);
    }
    s_musicBasePosSec = positionSec;
    // Never overwrite a valid song duration with 0 or a short ad duration (fixes 0:42 / 0:42!)
    if (durationSec > 15U && (s_musicDurationSec == 0 || trackChanged || durationSec > s_musicDurationSec || durationSec >= positionSec)) {
        s_musicDurationSec = durationSec;
    }
    s_musicStartMs = nowMs;
    s_musicLastTickMs = nowMs;
    s_hasActiveMusic = true;
    // Never steal the screen away from Home or an active Arcade game on background 'pause' ticks!
    const bool stayOnCurrent = paused && (nasha::arcade::isActive() || nasha::ui::getScreen() == nasha::ui::Screen::HOME);
    if (!stayOnCurrent) {
        s_mode = Mode::MUSIC;
        nasha::ui::setScreen(nasha::ui::Screen::SPOTIFY);
    }
    s_musicDirty = true;
    s_uiDirty = true;

    if (stayOnCurrent || s_animActive || s_videoActive || s_animUiTask != nullptr) return;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(250)) != pdTRUE) return;
    renderLoveBotUiLocked(Mode::MUSIC, 0, 0, 0);
    s_musicDirty = false;
    s_uiDirty = false;
    flushFullLocked();
    xSemaphoreGive(s_mtx);
}

void pauseActiveMusic() {
    nasha::audio_out::pauseMusicStream();
    if (s_hasActiveMusic) {
        int64_t nowMs = esp_timer_get_time() / 1000LL;
        if (!s_musicPaused && !s_musicEnded && s_musicStartMs > 0) {
            int64_t dtSec = (nowMs - s_musicStartMs) / 1000LL;
            if (dtSec > 0) {
                uint32_t el = s_musicBasePosSec + static_cast<uint32_t>(dtSec);
                if (s_musicDurationSec > 15U && el > s_musicDurationSec) el = s_musicDurationSec;
                s_musicBasePosSec = el;
            }
        }
        s_musicPaused = true;
        s_musicStartMs = 0;
        s_musicLastTickMs = nowMs;
        s_musicDirty = true;
    }
    nasha::ui::setMusicPausedLocal(true);
    s_uiDirty = true;
}

void resumeActiveMusic() {
    if (!s_hasActiveMusic) return;
    int64_t nowMs = esp_timer_get_time() / 1000LL;
    s_musicPaused = false;
    s_musicEnded = false;
    s_musicEndHoldUntilMs = 0;
    // Do NOT tick optimistically on local tap — wait for confirmed 'play' metadata from Android
    s_musicStartMs = 0;
    s_musicLastTickMs = nowMs;
    nasha::ui::setMusicPausedLocal(false);
    nasha::ui::setMusicEndedLocal(false);
    s_musicDirty = true;
    s_uiDirty = true;
}

void clearActiveMusic(bool goHome) {
    s_hasActiveMusic = false;
    s_musicPaused = false;
    s_musicEnded = false;
    s_musicTrack[0] = '\0';
    s_musicArtist[0] = '\0';
    s_musicAlbum[0] = '\0';
    s_musicBasePosSec = 0;
    s_musicDurationSec = 0;
    s_musicStartMs = 0;
    s_musicLastTickMs = 0;
    s_musicEndHoldUntilMs = 0;
    s_artReqCount = 0;
    s_lastArtReqMs = 0;
    s_musicDirty = false;
    nasha::ui::clearAlbumArt();
    nasha::ui::setMusicPausedLocal(true);
    nasha::ui::setMusicEndedLocal(false);
    if (goHome && nasha::ui::getScreen() == nasha::ui::Screen::SPOTIFY) {
        nasha::ui::goHome();
    }
    s_uiDirty = true;
}

void requestRedraw() {
    s_uiDirty = true;
}

bool hasActiveMusic() {
    return s_hasActiveMusic;
}

void restoreMusicIfActive() {
    if (!s_ready || !s_hasActiveMusic || s_musicPaused || s_animActive || s_videoActive) return;
    if (nasha::wake::getState() != nasha::wake::State::LOCAL_LISTENING) return;
    if (s_mode != Mode::MUSIC) {
        s_mode = Mode::MUSIC;
        nasha::ui::setScreen(nasha::ui::Screen::SPOTIFY);
        s_musicDirty = true;
        s_uiDirty = true;
    }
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
