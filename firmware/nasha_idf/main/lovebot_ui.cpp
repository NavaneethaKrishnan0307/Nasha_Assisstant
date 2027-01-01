#include "lovebot_ui.h"
#include "display_ili9341.h"
#include "anim_player.h"
#include "arcade_games.h"
#include "audio_output.h"
#include "face_studio.h"
#include "gif_decoder.h"
#include "lbra_audio_receiver.h"
#include "nasha_tiny_ai.h"
#include "relay_client.h"
#include "sd_store.h"
#include "sync_store.h"
#include "telemetry_hub.h"
#include "touch_xpt2046.h"
#include "udp_audio_receiver.h"
#include "wake_word.h"
#include "wifi_manager.h"
#include "cJSON.h"
#include "esp_heap_caps.h"
#include "esp_idf_version.h"
#include "esp_jpeg_common.h"
#include "esp_jpeg_dec.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_spiffs.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "mbedtls/base64.h"
#include "nvs.h"
#include "sdkconfig.h"
#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <new>

namespace nasha::ui {

static const char* TAG = "lovebot_ui";
static const char* kNvsNs = "nasha_ui";

// ============================================================
// Cyber-Cute Palette + Drawing Primitives
// ============================================================
static inline uint16_t rgb565(uint8_t r, uint8_t g, uint8_t b) {
    return static_cast<uint16_t>(((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >> 3));
}
static inline uint16_t be565(uint16_t c) { return static_cast<uint16_t>((c >> 8) | (c << 8)); }
static inline uint16_t blend565(uint16_t dst, uint16_t src, uint8_t alpha) {
    if (alpha == 0) return dst;
    if (alpha == 255) return src;
    uint32_t sr = (src >> 11) & 0x1F, sg = (src >> 5) & 0x3F, sb = src & 0x1F;
    uint32_t dr = (dst >> 11) & 0x1F, dg = (dst >> 5) & 0x3F, db = dst & 0x1F;
    uint32_t inv = 255U - alpha;
    return static_cast<uint16_t>((((sr * alpha + dr * inv) / 255U) << 11) |
                                 (((sg * alpha + dg * inv) / 255U) << 5) |
                                 ((sb * alpha + db * inv) / 255U));
}

static const uint16_t kMidnight  = rgb565(18, 11, 36);
static const uint16_t kPlumGlass = rgb565(36, 27, 66);
static const uint16_t kLavender  = rgb565(183, 156, 237);
static const uint16_t kPearl     = rgb565(244, 242, 248);
static const uint16_t kCyan      = rgb565(91, 231, 255);
static const uint16_t kViolet    = rgb565(167, 112, 255);
static const uint16_t kRose      = rgb565(242, 155, 212);
static const uint16_t kMint      = rgb565(93, 242, 194);
static const uint16_t kAmber     = rgb565(255, 196, 86);
static const uint16_t kRed       = rgb565(255, 92, 112);
static const uint16_t kMutedText = rgb565(164, 152, 196);
static const uint16_t kSpotGreen = rgb565(29, 185, 84);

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

// State
static Config s_cfg;
static volatile Screen s_screen = Screen::HOME;
static volatile uint8_t s_page = 0;
static int s_gallerySel = 0;
static bool s_confirmDelete = false;
static bool s_mediaViewerOpen = false;
static bool s_gifPlaying = true;
static uint16_t* s_viewBuf = nullptr; // Dedicated PSRAM 320x240 buffer for full-screen Photo/GIF viewer
static char s_loadedViewName[68] = "";
// PSRAM thumbnail cache for 3x2 gallery grid (6 x 90 x 66 x 2 B ~= 71 KB)
static constexpr int kThumbW = 90;
static constexpr int kThumbH = 66;
static constexpr int kThumbSlots = 6;
static uint16_t* s_thumbBuf[kThumbSlots] = {};
static char s_thumbName[kThumbSlots][68] = {};
static bool s_thumbIsGif[kThumbSlots] = {};
static bool s_thumbOk[kThumbSlots] = {};
static uint8_t s_galleryPage = 0;

static void invalidateThumbCache() {
    for (int i = 0; i < kThumbSlots; ++i) {
        s_thumbName[i][0] = '\0';
        s_thumbOk[i] = false;
    }
}
static int s_plannerSub = -1; // -1=calendar+list, 0..7=sublist/calendar view
static int s_plannerSubPage = 0;
static int s_fsSub = -1;      // -1=Dashboard, 0=EVOLUTION, 1=GARDEN, 2=CHECK-IN, 3=BADGES, 4=FACE STYLE, 5=CELEBRATION
static int s_skyHourOverride = -1; // -1 = live IST clock, 0..23 = preview hour
static Season s_seasonOverride = Season::AUTO;

// Interactive eye reaction state, Home reaction strip, eye-poke combo, and runtime TTP223 toggle (default ON)
static bool s_touchPadsEnabled = true;
static bool s_reactionStripOpen = false;
static bool s_reactionActive = false;
static FaceExpr s_reactionExpr = FaceExpr::IDLE;
static int64_t s_reactionUntilMs = 0; // 0 = persistent (used for SLEEPING)
static char s_reactionCaption[64] = "";
static bool s_reactionShowXp = false;
static int64_t s_lastEyePokeMs = 0;
static int s_eyePokeCount = 0;
static int s_fsPreviewExpr = 0;    // 0=IDLE, 1=HAPPY, 2=SLEEPY
static uint32_t s_fsSparkleUntil = 0;
static int s_fsPrevSub = -1;
static int s_settingsSub = -1;// -1=list, 0=WIFI, 1=BT, 4=AI, 5=WAKE, 11=RELAY, 12=STORAGE, 13=ABOUT
static int s_dcSub = -1;      // -1=6-tile grid, 0=SYSTEM DETAILS
static int s_alertsPage = 0;
static int s_alertSel = -1;
static bool s_sdCacheValid = false;
static nasha::sd::SpaceInfo s_sdSpaceCache = {};
static nasha::sd::FolderStats s_sdFolderCache[6] = {};
static esp_err_t s_sdLastErr = ESP_OK;

static void refreshSdStorageCache(bool retryFirst) {
    if (retryFirst) {
        s_sdLastErr = nasha::sd::retryMount();
    }
    s_sdSpaceCache = nasha::sd::getSpaceInfo();
    static const char* kDirs[6] = {"photos", "gifs", "tones", "replies", "themes", "games"};
    if (s_sdSpaceCache.mounted) {
        s_sdLastErr = ESP_OK;
        for (int i = 0; i < 6; ++i) {
            s_sdFolderCache[i] = nasha::sd::getFolderStats(kDirs[i]);
        }
    } else {
        for (int i = 0; i < 6; ++i) s_sdFolderCache[i] = {};
    }
    s_sdCacheValid = true;
}
static uint8_t s_sleepMin = 0; // 0=ALWAYS ON, 1/5/15 min (persisted in NVS)
static int64_t s_lastInputMs = 0;
struct WifiScanRow { char ssid[33]; int rssi; bool open; };
static WifiScanRow s_wifiList[6] = {};
static int s_wifiCount = 0;
static bool s_wifiScanned = false;
static char s_toastMsg[48] = "";
static int64_t s_toastUntilMs = 0;

struct Gfx;
static void showToast(const char* msg, uint32_t durMs = 2400) {
    if (!msg) return;
    std::strncpy(s_toastMsg, msg, sizeof(s_toastMsg) - 1);
    s_toastMsg[sizeof(s_toastMsg) - 1] = '\0';
    s_toastUntilMs = (esp_timer_get_time() / 1000LL) + static_cast<int64_t>(durMs);
}

static void drawToast(const Gfx& g);

static void saveSleepMin() {
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READWRITE, &h) != ESP_OK) return;
    nvs_set_u8(h, "sleep_min", s_sleepMin);
    nvs_commit(h);
    nvs_close(h);
}

static void runWifiScanSync() {
    s_wifiCount = 0;
    s_wifiScanned = true;
    std::string js = nasha::wifi::scanNetworksJson();
    cJSON* root = cJSON_Parse(js.c_str());
    const cJSON* arr = root ? (cJSON_IsArray(root) ? root : cJSON_GetObjectItem(root, "networks")) : nullptr;
    if (cJSON_IsArray(arr)) {
        int n = cJSON_GetArraySize(arr);
        for (int i = 0; i < n && s_wifiCount < 6; ++i) {
            const cJSON* o = cJSON_GetArrayItem(arr, i);
            const cJSON* jsd = o ? cJSON_GetObjectItem(o, "ssid") : nullptr;
            const cJSON* jrs = o ? cJSON_GetObjectItem(o, "rssi") : nullptr;
            const cJSON* jau = o ? cJSON_GetObjectItem(o, "auth") : nullptr;
            const cJSON* jop = o ? cJSON_GetObjectItem(o, "open") : nullptr;
            if (!cJSON_IsString(jsd) || !jsd->valuestring[0]) continue;
            std::strncpy(s_wifiList[s_wifiCount].ssid, jsd->valuestring, 32);
            s_wifiList[s_wifiCount].ssid[32] = '\0';
            s_wifiList[s_wifiCount].rssi = cJSON_IsNumber(jrs) ? jrs->valueint : -99;
            s_wifiList[s_wifiCount].open = cJSON_IsTrue(jop) || (cJSON_IsString(jau) && std::strcmp(jau->valuestring, "OPEN") == 0);
            s_wifiCount++;
        }
    }
    if (root) cJSON_Delete(root);
}

static int daysInMonth(int year, int mon1to12) {
    static const int kDays[12] = {31,28,31,30,31,30,31,31,30,31,30,31};
    if (mon1to12 < 1 || mon1to12 > 12) return 30;
    if (mon1to12 == 2 && ((year % 4 == 0 && year % 100 != 0) || (year % 400 == 0))) return 29;
    return kDays[mon1to12 - 1];
}

static int firstWeekdayOfMonth(int year, int mon1to12) {
    struct tm t0 = {};
    t0.tm_year = year - 1900;
    t0.tm_mon = mon1to12 - 1;
    t0.tm_mday = 1;
    t0.tm_hour = 12;
    mktime(&t0);
    return t0.tm_wday; // 0=Sun..6=Sat
}
static char s_txFile[48] = "";
static uint32_t s_txDone = 0, s_txTotal = 0;
static bool s_txActive = false, s_txOk = false;
static uint16_t* s_sdWpBuf = nullptr; // Cached 320x240 photo wallpaper in PSRAM
static uint16_t* s_sceneWpBuf = nullptr; // Cached 320x240 exact JPEG scene in PSRAM
static int s_sceneWpId = -1;

// Embedded exact 320x240 JPEG scenes (6 Seasons + 5 Live Sky stages, ~84.5 KB total in flash)
extern const uint8_t _binary_spring_jpg_start[]    asm("_binary_spring_jpg_start");
extern const uint8_t _binary_spring_jpg_end[]      asm("_binary_spring_jpg_end");
extern const uint8_t _binary_summer_jpg_start[]    asm("_binary_summer_jpg_start");
extern const uint8_t _binary_summer_jpg_end[]      asm("_binary_summer_jpg_end");
extern const uint8_t _binary_monsoon_jpg_start[]   asm("_binary_monsoon_jpg_start");
extern const uint8_t _binary_monsoon_jpg_end[]     asm("_binary_monsoon_jpg_end");
extern const uint8_t _binary_autumn_jpg_start[]    asm("_binary_autumn_jpg_start");
extern const uint8_t _binary_autumn_jpg_end[]      asm("_binary_autumn_jpg_end");
extern const uint8_t _binary_prewinter_jpg_start[] asm("_binary_prewinter_jpg_start");
extern const uint8_t _binary_prewinter_jpg_end[]   asm("_binary_prewinter_jpg_end");
extern const uint8_t _binary_winter_jpg_start[]    asm("_binary_winter_jpg_start");
extern const uint8_t _binary_winter_jpg_end[]      asm("_binary_winter_jpg_end");
extern const uint8_t _binary_morning_jpg_start[]   asm("_binary_morning_jpg_start");
extern const uint8_t _binary_morning_jpg_end[]     asm("_binary_morning_jpg_end");
extern const uint8_t _binary_afternoon_jpg_start[] asm("_binary_afternoon_jpg_start");
extern const uint8_t _binary_afternoon_jpg_end[]   asm("_binary_afternoon_jpg_end");
extern const uint8_t _binary_evening_jpg_start[]   asm("_binary_evening_jpg_start");
extern const uint8_t _binary_evening_jpg_end[]     asm("_binary_evening_jpg_end");
extern const uint8_t _binary_night_jpg_start[]     asm("_binary_night_jpg_start");
extern const uint8_t _binary_night_jpg_end[]       asm("_binary_night_jpg_end");
extern const uint8_t _binary_midnight_jpg_start[]  asm("_binary_midnight_jpg_start");
extern const uint8_t _binary_midnight_jpg_end[]    asm("_binary_midnight_jpg_end");

static bool ensureSceneLoaded(int sceneId) {
    if (sceneId < 0 || sceneId > 10) return false;
    if (s_sceneWpBuf && s_sceneWpId == sceneId) return true;
    static const uint8_t* kStarts[11] = {
        _binary_spring_jpg_start, _binary_summer_jpg_start, _binary_monsoon_jpg_start,
        _binary_autumn_jpg_start, _binary_prewinter_jpg_start, _binary_winter_jpg_start,
        _binary_morning_jpg_start, _binary_afternoon_jpg_start, _binary_evening_jpg_start,
        _binary_night_jpg_start, _binary_midnight_jpg_start
    };
    static const uint8_t* kEnds[11] = {
        _binary_spring_jpg_end, _binary_summer_jpg_end, _binary_monsoon_jpg_end,
        _binary_autumn_jpg_end, _binary_prewinter_jpg_end, _binary_winter_jpg_end,
        _binary_morning_jpg_end, _binary_afternoon_jpg_end, _binary_evening_jpg_end,
        _binary_night_jpg_end, _binary_midnight_jpg_end
    };
    const uint8_t* jpg = kStarts[sceneId];
    size_t jpgLen = static_cast<size_t>(kEnds[sceneId] - kStarts[sceneId]);
    if (jpgLen < 64) return false;

    jpeg_dec_config_t decCfg = DEFAULT_JPEG_DEC_CONFIG();
    decCfg.output_type = JPEG_PIXEL_FORMAT_RGB565_BE;
    jpeg_dec_handle_t dec = nullptr;
    if (jpeg_dec_open(&decCfg, &dec) != JPEG_ERR_OK || !dec) return false;

    jpeg_dec_io_t io = {};
    io.inbuf = const_cast<uint8_t*>(jpg);
    io.inbuf_len = static_cast<int>(jpgLen);
    jpeg_dec_header_info_t info = {};
    int outLen = 0;
    jpeg_error_t err = jpeg_dec_parse_header(dec, &io, &info);
    if (err == JPEG_ERR_OK) err = jpeg_dec_get_outbuf_len(dec, &outLen);
    bool ok = (err == JPEG_ERR_OK && info.width == 320 && info.height == 240 && outLen > 0 && outLen <= 320 * 240 * 2 + 4096);
    if (ok) {
        if (!s_sceneWpBuf) {
            s_sceneWpBuf = static_cast<uint16_t*>(jpeg_calloc_align(320U * 240U * 2U + 4096U, 16));
        }
        if (s_sceneWpBuf) {
            io.outbuf = reinterpret_cast<uint8_t*>(s_sceneWpBuf);
            io.out_size = outLen;
            ok = (jpeg_dec_process(dec, &io) == JPEG_ERR_OK);
        } else {
            ok = false;
        }
    }
    jpeg_dec_close(dec);
    if (ok) {
        s_sceneWpId = sceneId;
        ESP_LOGI(TAG, "Loaded embedded scene JPEG id=%d (%u B)", sceneId, static_cast<unsigned>(jpgLen));
    } else {
        ESP_LOGW(TAG, "Failed decoding scene JPEG id=%d (err=%d %dx%d out=%d)", sceneId, static_cast<int>(err), info.width, info.height, outLen);
    }
    return ok;
}
static uint16_t* s_albumArt = nullptr; // Real 118x118 BE RGB565 album art / YouTube thumbnail in PSRAM
static bool s_hasAlbumArt = false;
static int s_artTop = 0;
static int s_artBot = 117;
static char* s_pendingArtB64 = nullptr;
static volatile bool s_hasPendingArt = false;
static bool s_localPaused = false;
static bool s_localEnded = false;
static char s_loadedWpName[68] = "";
static uint16_t s_gifFrameCount = 0;

struct Gfx {
    uint16_t* fb; int w; int h;
    inline void px(int x, int y, uint16_t c) const {
        if (x >= 0 && y >= 0 && x < w && y < h) fb[y * w + x] = be565(c);
    }
    inline void pxA(int x, int y, uint16_t c, uint8_t a) const {
        if (x < 0 || y < 0 || x >= w || y >= h) return;
        fb[y * w + x] = be565(blend565(be565(fb[y * w + x]), c, a));
    }
    void fillRect(int x, int y, int rw, int rh, uint16_t c) const {
        if (rw <= 0 || rh <= 0) return;
        if (x < 0) { rw += x; x = 0; }
        if (y < 0) { rh += y; y = 0; }
        if (x + rw > w) rw = w - x;
        if (y + rh > h) rh = h - y;
        if (rw <= 0 || rh <= 0) return;
        uint16_t be = be565(c);
        for (int yy = y; yy < y + rh; ++yy) {
            uint16_t* row = fb + yy * w + x;
            for (int xx = 0; xx < rw; ++xx) row[xx] = be;
        }
    }
    void fillRectA(int x, int y, int rw, int rh, uint16_t c, uint8_t a) const {
        if (rw <= 0 || rh <= 0 || a == 0) return;
        if (x < 0) { rw += x; x = 0; }
        if (y < 0) { rh += y; y = 0; }
        if (x + rw > w) rw = w - x;
        if (y + rh > h) rh = h - y;
        for (int yy = y; yy < y + rh; ++yy) for (int xx = x; xx < x + rw; ++xx) pxA(xx, yy, c, a);
    }
    void drawLineA(int x0, int y0, int x1, int y1, uint16_t c, uint8_t a = 255) const {
        int dx = std::abs(x1 - x0), sx = x0 < x1 ? 1 : -1;
        int dy = -std::abs(y1 - y0), sy = y0 < y1 ? 1 : -1;
        int err = dx + dy;
        while (true) {
            if (a == 255) px(x0, y0, c); else pxA(x0, y0, c, a);
            if (x0 == x1 && y0 == y1) break;
            int e2 = 2 * err;
            if (e2 >= dy) { err += dy; x0 += sx; }
            if (e2 <= dx) { err += dx; y0 += sy; }
        }
    }
    void fillCircle(int cx, int cy, int r, uint16_t c, uint8_t a = 255) const {
        int r2 = r * r;
        for (int dy = -r; dy <= r; ++dy) for (int dx = -r; dx <= r; ++dx)
            if (dx * dx + dy * dy <= r2) { if (a == 255) px(cx + dx, cy + dy, c); else pxA(cx + dx, cy + dy, c, a); }
    }
    void fillRoundRect(int x, int y, int rw, int rh, int r, uint16_t c, uint8_t a = 255) const {
        if (rw <= 0 || rh <= 0 || a == 0) return;
        if (r > rw / 2) r = rw / 2;
        if (r > rh / 2) r = rh / 2;
        for (int dy = 0; dy < rh; ++dy) {
            int inset = 0;
            if (dy < r) { int q = r - dy; inset = r - static_cast<int>(std::sqrt(static_cast<float>(r * r - q * q))); }
            else if (dy >= rh - r) { int q = dy - (rh - r - 1); inset = r - static_cast<int>(std::sqrt(static_cast<float>(r * r - q * q))); }
            if (a == 255) fillRect(x + inset, y + dy, rw - inset * 2, 1, c);
            else fillRectA(x + inset, y + dy, rw - inset * 2, 1, c, a);
        }
    }
    void strokeRoundRect(int x, int y, int rw, int rh, int r, uint16_t c, uint8_t a = 255) const {
        if (rw <= 2 || rh <= 2) return;
        if (r > rw / 2) r = rw / 2;
        if (r > rh / 2) r = rh / 2;
        for (int xx = x + r; xx < x + rw - r; ++xx) { pxA(xx, y, c, a); pxA(xx, y + rh - 1, c, a); }
        for (int yy = y + r; yy < y + rh - r; ++yy) { pxA(x, yy, c, a); pxA(x + rw - 1, yy, c, a); }
        for (int i = 0; i <= r; ++i) {
            int j = static_cast<int>(std::sqrt(static_cast<float>(r * r - i * i)));
            pxA(x + r - i, y + r - j, c, a); pxA(x + r - j, y + r - i, c, a);
            pxA(x + rw - 1 - r + i, y + r - j, c, a); pxA(x + rw - 1 - r + j, y + r - i, c, a);
            pxA(x + r - i, y + rh - 1 - r + j, c, a); pxA(x + r - j, y + rh - 1 - r + i, c, a);
            pxA(x + rw - 1 - r + i, y + rh - 1 - r + j, c, a); pxA(x + rw - 1 - r + j, y + rh - 1 - r + i, c, a);
        }
    }
    void card(int x, int y, int rw, int rh, int r, bool sel = false) const {
        fillRoundRect(x, y, rw, rh, r, kPlumGlass, 185);
        strokeRoundRect(x, y, rw, rh, r, sel ? kCyan : kLavender, sel ? 255 : 140);
        if (sel) strokeRoundRect(x - 1, y - 1, rw + 2, rh + 2, r + 1, kViolet, 160);
    }
    void drawChar(int x, int y, char ch, uint16_t c, int sc) const {
        if (ch >= 'a' && ch <= 'z') ch = static_cast<char>(ch - 32);
        if (ch < 32 || ch > 95) ch = '?';
        const uint8_t* col = kFont5x7[ch - 32];
        for (int cx = 0; cx < 5; ++cx)
            for (int cy = 0; cy < 7; ++cy)
                if (col[cx] & (1U << cy)) fillRect(x + cx * sc, y + cy * sc, sc, sc, c);
    }
    void text(int x, int y, const char* s, uint16_t c, int sc = 1, int maxW = 310) const {
        if (!s) return;
        int cur = x;
        for (const char* p = s; *p && (cur - x + 5 * sc) <= maxW; ++p) { drawChar(cur, y, *p, c, sc); cur += 6 * sc; }
    }
    void textC(int cx, int y, const char* s, uint16_t c, int sc = 1, int maxW = 310) const {
        if (!s || !s[0]) return;
        int n = static_cast<int>(std::strlen(s));
        int mc = std::max(1, maxW / (6 * sc));
        if (n > mc) n = mc;
        text(cx - (n * 6 * sc - sc) / 2, y, s, c, sc, maxW);
    }
    void textWrapped(int x, int y, const char* s, uint16_t c, int sc, int maxW, int maxLines, int lineStep) const {
        if (!s || !s[0] || maxLines <= 0) return;
        int maxCols = std::max(4, std::min(30, maxW / (6 * sc)));
        const char* p = s;
        for (int line = 0; line < maxLines && *p; ++line) {
            while (*p == ' ' || *p == '\t' || *p == '\r') ++p;
            if (!*p) break;
            int len = 0, lastSpace = -1;
            while (p[len] && p[len] != '\n' && len < maxCols) {
                if (p[len] == ' ') lastSpace = len;
                ++len;
            }
            bool hasMore = (p[len] != '\0');
            int take = (hasMore && p[len] != '\n' && p[len] != ' ' && lastSpace > 0 && line < maxLines - 1)
                ? lastSpace : len;
            char buf[32];
            std::memcpy(buf, p, static_cast<size_t>(take));
            buf[take] = '\0';
            while (take > 0 && buf[take - 1] == ' ') buf[--take] = '\0';
            p += take;
            if (*p == '\n') ++p;
            const char* peek = p;
            while (*peek == ' ' || *peek == '\t' || *peek == '\r' || *peek == '\n') ++peek;
            if (line == maxLines - 1 && *peek && maxCols >= 3) {
                int l = static_cast<int>(std::strlen(buf));
                if (l > maxCols - 3) l = maxCols - 3;
                buf[l] = '.'; buf[l + 1] = '.'; buf[l + 2] = '.'; buf[l + 3] = '\0';
            }
            text(x, y + line * lineStep, buf, c, sc, maxW);
        }
    }
    void heart(int cx, int cy, int r, uint16_t c, uint8_t a = 220) const {
        fillCircle(cx - r / 2, cy - r / 3, r / 2 + 1, c, a);
        fillCircle(cx + r / 2, cy - r / 3, r / 2 + 1, c, a);
        for (int row = 0; row <= r; ++row) fillRectA(cx - (r - row), cy + row - 1, (r - row) * 2 + 1, 1, c, a);
    }
    void wifi(int x, int y, bool wifiOk, int rssi = -55, bool internetOk = true) const {
        // Real 3-arc signal strength indicator + amber '!' when disconnected / no internet
        int bars = 0;
        if (wifiOk) {
            if (rssi >= -62) bars = 3;
            else if (rssi >= -74) bars = 2;
            else if (rssi >= -84) bars = 1;
            else bars = 0;
        }
        uint16_t dim = rgb565(92, 82, 122);
        uint16_t lit = (wifiOk && internetOk) ? kCyan : (wifiOk ? kAmber : dim);
        int cx = x + 6, cy = y + 9;
        fillCircle(cx, cy, 1, bars >= 0 && wifiOk ? lit : dim);
        // Arc 1 (inner)
        uint16_t c1 = (bars >= 1) ? lit : dim;
        for (int dx = -3; dx <= 3; ++dx) { int dy = (dx * dx) / 6; px(cx + dx, cy - 3 + dy, c1); }
        // Arc 2 (mid)
        uint16_t c2 = (bars >= 2) ? lit : dim;
        for (int dx = -5; dx <= 5; ++dx) { int dy = (dx * dx) / 9; px(cx + dx, cy - 6 + dy, c2); }
        // Arc 3 (outer)
        uint16_t c3 = (bars >= 3) ? lit : dim;
        for (int dx = -7; dx <= 7; ++dx) { int dy = (dx * dx) / 12; px(cx + dx, cy - 9 + dy, c3); }
        // '!' badge when no Wi-Fi or no internet (relay offline)
        if (!wifiOk || !internetOk) {
            fillRect(x + 14, y + 1, 2, 5, kAmber);
            fillRect(x + 14, y + 8, 2, 2, kAmber);
        }
    }
    void homeIcon(int cx, int cy, bool act) const {
        if (act) fillCircle(cx, cy, 12, kCyan, 70);
        fillCircle(cx, cy, 10, act ? kCyan : kLavender, act ? 255 : 190);
        fillRect(cx - 4, cy, 9, 5, kMidnight);
        for (int i = 0; i < 5; ++i) fillRect(cx - i, cy - 4 + i, i * 2 + 1, 1, kMidnight);
        fillRect(cx - 1, cy + 2, 3, 3, act ? kCyan : kLavender);
    }
};

// ============================================================
// NVS Persistence
// ============================================================
static void saveConfig() {
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READWRITE, &h) != ESP_OK) return;
    nvs_set_u8(h, "wp", static_cast<uint8_t>(s_cfg.wallpaper));
    nvs_set_str(h, "wp_nm", s_cfg.sdWallpaperName);
    nvs_set_u8(h, "p_wp", static_cast<uint8_t>(s_cfg.prevWallpaper));
    nvs_set_str(h, "p_nm", s_cfg.prevSdWallpaperName);
    nvs_set_u8(h, "spd", s_cfg.speedPct);
    nvs_set_u8(h, "brt", s_cfg.brightnessPct);
    nvs_set_u8(h, "loop", s_cfg.loopAnim ? 1 : 0);
    nvs_set_u8(h, "halo", s_cfg.visorHalo ? 1 : 0);
    nvs_set_u8(h, "szn", static_cast<uint8_t>(s_seasonOverride));
    nvs_set_u8(h, "tpads_v2", s_touchPadsEnabled ? 1 : 0);
    nvs_commit(h);
    nvs_close(h);
}

void init() {
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READONLY, &h) == ESP_OK) {
        uint8_t v = 0;
        if (nvs_get_u8(h, "wp", &v) == ESP_OK && v <= static_cast<uint8_t>(Wallpaper::STARWARP)) {
            s_cfg.wallpaper = static_cast<Wallpaper>(v);
        }
        size_t len = sizeof(s_cfg.sdWallpaperName);
        nvs_get_str(h, "wp_nm", s_cfg.sdWallpaperName, &len);
        if (nvs_get_u8(h, "p_wp", &v) == ESP_OK && v <= static_cast<uint8_t>(Wallpaper::STARWARP)) {
            s_cfg.prevWallpaper = static_cast<Wallpaper>(v);
        }
        size_t plen = sizeof(s_cfg.prevSdWallpaperName);
        nvs_get_str(h, "p_nm", s_cfg.prevSdWallpaperName, &plen);
        if (nvs_get_u8(h, "spd", &v) == ESP_OK && v >= 50 && v <= 200) s_cfg.speedPct = v;
        if (nvs_get_u8(h, "brt", &v) == ESP_OK && v >= 25 && v <= 100) s_cfg.brightnessPct = v;
        if (nvs_get_u8(h, "loop", &v) == ESP_OK) s_cfg.loopAnim = (v != 0);
        if (nvs_get_u8(h, "halo", &v) == ESP_OK) s_cfg.visorHalo = (v != 0);
        if (nvs_get_u8(h, "szn", &v) == ESP_OK && v <= static_cast<uint8_t>(Season::WINTER)) {
            s_seasonOverride = static_cast<Season>(v);
        }
        if (nvs_get_u8(h, "tpads_v2", &v) == ESP_OK) s_touchPadsEnabled = (v != 0);
        if (nvs_get_u8(h, "sleep_min", &v) == ESP_OK) s_sleepMin = v;
        nvs_close(h);
    }
    nasha::arcade::init();
    ESP_LOGI(TAG, "LoveBot 2.4\" UI ready: wp=%s speed=%u%% bright=%u%% halo=%d tpads=%s",
             getWallpaperName(s_cfg.wallpaper), s_cfg.speedPct, s_cfg.brightnessPct,
             s_cfg.visorHalo ? 1 : 0, s_touchPadsEnabled ? "ON" : "OFF");
}

static void sendRelayCtrl(const char* type, const char* key = nullptr, const char* val = nullptr) {
    if (!nasha::relay::isConnected()) return;
    cJSON* r = cJSON_CreateObject();
    cJSON_AddStringToObject(r, "type", type);
    if (key && val) cJSON_AddStringToObject(r, key, val);
    char* p = cJSON_PrintUnformatted(r);
    if (p) { nasha::relay::sendControlJson(p); cJSON_free(p); }
    cJSON_Delete(r);
}

// ============================================================
// Names, Getters, Navigation
// ============================================================
const char* getWallpaperName(Wallpaper wp) {
    switch (wp) {
        case Wallpaper::DEFAULT_LOVEBOT: return "Default";
        case Wallpaper::GALAXY:          return "Galaxy";
        case Wallpaper::STARS:           return "Stars";
        case Wallpaper::HEARTS:          return "Hearts";
        case Wallpaper::OCEAN:           return "Ocean";
        case Wallpaper::RAIN:            return "Rain";
        case Wallpaper::FLOWERS:         return "Flowers";
        case Wallpaper::SNOW:            return "Snow";
        case Wallpaper::WINTER:          return "Winter";
        case Wallpaper::SUMMER:          return "Summer";
        case Wallpaper::SPRING:          return "Spring";
        case Wallpaper::SUNSET:          return "Sunset";
        case Wallpaper::AUTUMN:          return "Autumn";
        case Wallpaper::AURORA:          return "Aurora";
        case Wallpaper::FIREFLIES:       return "Firefly";
        case Wallpaper::CYBER:           return "Cyber";
        case Wallpaper::SAKURA:          return "Sakura";
        case Wallpaper::NEBULA:          return "Nebula";
        case Wallpaper::SD_PHOTO:        return "SD Photo";
        case Wallpaper::SD_GIF:          return "SD GIF";
        case Wallpaper::LIVE_SKY:        return "Live Sky";
        case Wallpaper::AUTO_SEASON:     return "Seasons";
        case Wallpaper::LANTERNS:        return "Lanterns";
        case Wallpaper::BUBBLES:         return "Bubbles";
        case Wallpaper::STARWARP:        return "Starwarp";
    }
    return "Rain";
}

const char* getSeasonName(Season s) {
    switch (s) {
        case Season::SPRING:     return "SPRING";
        case Season::SUMMER:     return "SUMMER";
        case Season::MONSOON:    return "MONSOON";
        case Season::AUTUMN:     return "AUTUMN";
        case Season::PRE_WINTER: return "PRE-WIN";
        case Season::WINTER:     return "WINTER";
        default:                 return "AUTO";
    }
}

static Season getEffectiveSeason() {
    if (s_seasonOverride != Season::AUTO) return s_seasonOverride;
    time_t now = 0; time(&now);
    if (now > 1700000000) {
        struct tm ti = {}; localtime_r(&now, &ti);
        int m = ti.tm_mon + 1;
        if (m >= 3 && m <= 4) return Season::SPRING;
        if (m >= 5 && m <= 6) return Season::SUMMER;
        if (m >= 7 && m <= 9) return Season::MONSOON;
        if (m == 10)          return Season::AUTUMN;
        if (m == 11)          return Season::PRE_WINTER;
        return Season::WINTER;
    }
    return Season::SPRING;
}

static float getDayHourFloat() {
    if (s_skyHourOverride >= 0 && s_skyHourOverride <= 23) {
        return static_cast<float>(s_skyHourOverride);
    }
    time_t now = 0; time(&now);
    if (now > 1700000000) {
        struct tm ti = {}; localtime_r(&now, &ti);
        return static_cast<float>(ti.tm_hour) + static_cast<float>(ti.tm_min) / 60.0f;
    }
    return 12.5f;
}

void setSkyTimeOverride(int hour0to23OrNeg1) {
    s_skyHourOverride = (hour0to23OrNeg1 >= 0 && hour0to23OrNeg1 <= 23) ? hour0to23OrNeg1 : -1;
}

static int s_gardenStageOverride = -1; // -1 = use actual saved face_studio stage

void setGardenStageOverride(int stage0to3OrNeg1) {
    if (stage0to3OrNeg1 >= 0 && stage0to3OrNeg1 <= 3) s_gardenStageOverride = stage0to3OrNeg1;
    else s_gardenStageOverride = -1;
}

void openGardenScreen() {
    s_screen = Screen::FACE_STUDIO;
    s_fsSub = 1;
}

static inline uint8_t getEffectiveGardenStage() {
    if (s_gardenStageOverride >= 0 && s_gardenStageOverride <= 3) {
        return static_cast<uint8_t>(s_gardenStageOverride);
    }
    uint8_t gs = nasha::face_studio::getState().gardenStage;
    return (gs > 3) ? 3 : gs;
}

// ============================================================
// Dedicated 4 MB /garden SPIFFS GIF89a Player + Interactive FX
// ============================================================
struct GardenParticle {
    float x = 0, y = 0, vx = 0, vy = 0;
    uint8_t life = 0, maxLife = 1, kind = 0; // 0=spark, 1=petal, 2=rain, 3=ember, 4=firefly
    uint16_t color = 0xFFFF;
};

struct GardenRipple {
    int16_t x = 0, y = 0;
    uint8_t age = 0, maxAge = 0;
};

struct GardenButterfly {
    float x = 0, y = 0, vx = 0, vy = 0, phase = 0;
    uint16_t color = 0xFFFF;
    uint8_t active = 0;
};

struct GardenFxState {
    GardenParticle particles[28] = {};
    GardenRipple ripples[4] = {};
    GardenButterfly butterflies[3] = {};
    bool meteorActive = false;
    float meteorX = 0, meteorY = 0, meteorVx = 0, meteorVy = 0;
    uint8_t meteorLife = 0;
    uint8_t sunBoost = 0;
    uint8_t lanternBoost = 0;
    uint8_t treeBoost = 0;
    uint8_t rainTimer = 0;
    uint32_t rng = 0x9E3779B9U;
};

static GardenFxState s_gfxFx;
static bool s_gardenSpiffsMounted = false;
static uint8_t* s_gardenGifData = nullptr;
static size_t s_gardenGifLen = 0;
static uint16_t* s_gardenCanvas = nullptr; // 320x128 RGB565 in PSRAM
static nasha::gif::GifPlayer* s_gardenPlayer = nullptr;
static int s_gardenLoadedStage = -1;
static int64_t s_gardenNextFrameMs = 0;

static inline uint32_t gfxRand() {
    uint32_t x = s_gfxFx.rng;
    x ^= x << 13; x ^= x >> 17; x ^= x << 5;
    s_gfxFx.rng = x;
    return x;
}

static bool mountGardenSpiffs() {
    if (s_gardenSpiffsMounted) return true;
    esp_vfs_spiffs_conf_t conf = {};
    conf.base_path = "/garden";
    conf.partition_label = "garden";
    conf.max_files = 4;
    conf.format_if_mount_failed = false;
    esp_err_t err = esp_vfs_spiffs_register(&conf);
    if (err == ESP_OK || err == ESP_ERR_INVALID_STATE) {
        s_gardenSpiffsMounted = true;
        size_t total = 0, used = 0;
        if (esp_spiffs_info("garden", &total, &used) == ESP_OK) {
            ESP_LOGI(TAG, "Mounted /garden SPIFFS: %u/%u bytes used", static_cast<unsigned>(used), static_cast<unsigned>(total));
        }
        return true;
    }
    ESP_LOGW(TAG, "Failed to mount /garden SPIFFS: %s", esp_err_to_name(err));
    return false;
}

static bool ensureGardenGifLoaded(uint8_t stage) {
    if (stage > 3) stage = 3;
    if (s_gardenLoadedStage == static_cast<int>(stage) && s_gardenPlayer && s_gardenPlayer->isValid()) {
        return true;
    }
    if (!mountGardenSpiffs()) return false;

    char path[32];
    snprintf(path, sizeof(path), "/garden/garden_s%u.gif", static_cast<unsigned>(stage + 1));
    FILE* f = std::fopen(path, "rb");
    if (!f) {
        ESP_LOGW(TAG, "Garden GIF not found: %s", path);
        return false;
    }
    std::fseek(f, 0, SEEK_END);
    long sz = std::ftell(f);
    std::fseek(f, 0, SEEK_SET);
    if (sz <= 32 || sz > 1024 * 1024) {
        std::fclose(f);
        return false;
    }

    if (s_gardenGifData) { heap_caps_free(s_gardenGifData); s_gardenGifData = nullptr; }
    s_gardenGifData = static_cast<uint8_t*>(heap_caps_malloc(static_cast<size_t>(sz), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    if (!s_gardenGifData) { std::fclose(f); return false; }

    size_t got = std::fread(s_gardenGifData, 1, static_cast<size_t>(sz), f);
    std::fclose(f);
    if (got != static_cast<size_t>(sz)) {
        heap_caps_free(s_gardenGifData);
        s_gardenGifData = nullptr;
        return false;
    }
    s_gardenGifLen = got;

    if (!s_gardenCanvas) {
        s_gardenCanvas = static_cast<uint16_t*>(heap_caps_malloc(320U * 128U * sizeof(uint16_t), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    }
    if (!s_gardenPlayer) {
        void* mem = heap_caps_malloc(sizeof(nasha::gif::GifPlayer), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
        if (mem) s_gardenPlayer = new (mem) nasha::gif::GifPlayer();
    }
    if (!s_gardenCanvas || !s_gardenPlayer) return false;

    if (!s_gardenPlayer->init(s_gardenGifData, s_gardenGifLen, s_gardenCanvas, 320, 128)) {
        ESP_LOGW(TAG, "Invalid GIF header: %s", path);
        s_gardenLoadedStage = -1;
        return false;
    }
    s_gardenPlayer->decodeNextFrame();
    s_gardenLoadedStage = static_cast<int>(stage);
    s_gardenNextFrameMs = (esp_timer_get_time() / 1000LL) + static_cast<int64_t>(s_gardenPlayer->lastDelayMs());
    ESP_LOGI(TAG, "Loaded %s (%u bytes, %dx%d)", path, static_cast<unsigned>(s_gardenGifLen),
             s_gardenPlayer->width(), s_gardenPlayer->height());
    return true;
}

static void spawnGardenParticle(float x, float y, float vx, float vy, uint8_t life, uint8_t kind, uint16_t col) {
    for (int i = 0; i < 28; ++i) {
        if (s_gfxFx.particles[i].life == 0) {
            s_gfxFx.particles[i] = {x, y, vx, vy, life, life, kind, col};
            return;
        }
    }
}

static void spawnGardenRipple(int x, int y, uint8_t maxAge = 20) {
    for (int i = 0; i < 4; ++i) {
        if (s_gfxFx.ripples[i].age >= s_gfxFx.ripples[i].maxAge) {
            s_gfxFx.ripples[i] = {static_cast<int16_t>(x), static_cast<int16_t>(y), 0, maxAge};
            return;
        }
    }
    s_gfxFx.ripples[0] = {static_cast<int16_t>(x), static_cast<int16_t>(y), 0, maxAge};
}

static void triggerGardenRain() {
    s_gfxFx.rainTimer = 38;
    for (int i = 0; i < 16; ++i) {
        float rx = static_cast<float>(10 + (gfxRand() % 300));
        float ry = static_cast<float>(28 + (gfxRand() % 40));
        spawnGardenParticle(rx, ry, -0.5f, 3.6f + (gfxRand() % 18) * 0.1f, 26, 2, rgb565(132, 224, 255));
    }
}

static void handleGardenSceneTap(int x, int y, uint8_t stage) {
    bool gaveBonus = nasha::face_studio::recordGardenSceneryTap();
    auto addJoy = [&](const char* msg) {
        if (gaveBonus) {
            char buf[40];
            snprintf(buf, sizeof(buf), "%s +2 XP!", msg);
            showToast(buf, 1100);
        } else {
            showToast(msg, 900);
        }
    };

    if (stage == 0) {
        if (x >= 22 && x <= 96 && y >= 58 && y <= 130) {
            // Wooden Sign
            for (int i = 0; i < 8; ++i) {
                float vx = ((static_cast<int>(gfxRand() % 21)) - 10) * 0.22f;
                float vy = -0.8f - (gfxRand() % 12) * 0.12f;
                spawnGardenParticle(static_cast<float>(x), static_cast<float>(y), vx, vy, 20, 0, kAmber);
            }
            addJoy("TAP BED + TO PLANT");
        } else if (x >= 116 && x <= 204 && y >= 48 && y <= 128) {
            // Sunrise
            s_gfxFx.sunBoost = 32;
            for (int i = 0; i < 10; ++i) {
                float a = (i * 0.628f);
                spawnGardenParticle(160.0f, 96.0f, std::cos(a) * 2.1f, std::sin(a) * 1.4f, 22, 0, rgb565(255, 240, 145));
            }
            addJoy("WARM SUNRAYS!");
        } else {
            for (int i = 0; i < 9; ++i) {
                float vx = ((static_cast<int>(gfxRand() % 25)) - 12) * 0.18f;
                float vy = -1.0f - (gfxRand() % 10) * 0.15f;
                spawnGardenParticle(static_cast<float>(x), static_cast<float>(y), vx, vy, 22, 0, rgb565(130, 255, 165));
            }
            if (gaveBonus) showToast("MORNING DEW! +2 XP", 900);
        }
    } else if (stage == 1) {
        if (y <= 92) {
            // Sky / Butterfly flutter
            int slot = gfxRand() % 3;
            s_gfxFx.butterflies[slot].x = static_cast<float>(x);
            s_gfxFx.butterflies[slot].y = static_cast<float>(y);
            s_gfxFx.butterflies[slot].vx = ((x < 160) ? 1.8f : -1.8f) + ((gfxRand() % 7) - 3) * 0.15f;
            s_gfxFx.butterflies[slot].vy = -0.6f - (gfxRand() % 6) * 0.12f;
            s_gfxFx.butterflies[slot].phase = 0.0f;
            s_gfxFx.butterflies[slot].color = (slot == 0) ? kRose : (slot == 1 ? kAmber : kCyan);
            s_gfxFx.butterflies[slot].active = 65;
            addJoy("BUTTERFLY FLUTTER!");
        } else {
            // Meadow petal gust
            for (int i = 0; i < 12; ++i) {
                float vx = 1.1f + (gfxRand() % 16) * 0.12f;
                float vy = -0.9f - (gfxRand() % 10) * 0.1f;
                uint16_t pc = (i % 3 == 0) ? kRose : (i % 3 == 1 ? kAmber : kPearl);
                spawnGardenParticle(static_cast<float>(x - 10 + (gfxRand() % 20)), static_cast<float>(y), vx, vy, 28, 1, pc);
            }
            addJoy("PETAL BREEZE!");
        }
    } else if (stage == 2) {
        if (x >= 32 && x <= 178 && y >= 98 && y <= 148) {
            // Koi pond ripples
            spawnGardenRipple(x, y, 22);
            for (int i = 0; i < 7; ++i) {
                float vx = ((static_cast<int>(gfxRand() % 21)) - 10) * 0.16f;
                float vy = -1.2f - (gfxRand() % 10) * 0.12f;
                spawnGardenParticle(static_cast<float>(x), static_cast<float>(y), vx, vy, 18, 0, rgb565(155, 240, 255));
            }
            addJoy("KOI SPLASH!");
        } else if ((x >= 96 && x <= 142) || (x >= 236 && x <= 292)) {
            // Stone lanterns
            s_gfxFx.lanternBoost = 32;
            for (int i = 0; i < 10; ++i) {
                float vx = ((static_cast<int>(gfxRand() % 17)) - 8) * 0.14f;
                float vy = -0.8f - (gfxRand() % 12) * 0.12f;
                spawnGardenParticle(static_cast<float>(x), static_cast<float>(y), vx, vy, 26, 3, kAmber);
            }
            addJoy("LANTERN GLOW!");
        } else {
            spawnGardenRipple(96, 124, 18);
            if (gaveBonus) showToast("SUNSET PEACE! +2 XP", 900);
        }
    } else {
        if (x >= 20 && x <= 118 && y >= 32 && y <= 122) {
            // Crystal tree chime burst
            s_gfxFx.treeBoost = 34;
            for (int i = 0; i < 14; ++i) {
                float a = (i * 0.448f);
                uint16_t cc = (i % 2 == 0) ? kCyan : kPearl;
                spawnGardenParticle(70.0f, 68.0f, std::cos(a) * 2.1f, std::sin(a) * 1.8f, 24, 0, cc);
            }
            addJoy("CRYSTAL CHIME!");
        } else if (y <= 88) {
            // Aurora sky -> instant shooting star!
            s_gfxFx.meteorActive = true;
            s_gfxFx.meteorX = static_cast<float>(x);
            s_gfxFx.meteorY = static_cast<float>(y);
            s_gfxFx.meteorVx = (x < 200) ? 5.2f : -5.2f;
            s_gfxFx.meteorVy = 1.6f;
            s_gfxFx.meteorLife = 22;
            addJoy("SHOOTING STAR!");
        } else {
            // Pond ripple + firefly scatter
            spawnGardenRipple(x, std::max(106, y), 20);
            for (int i = 0; i < 10; ++i) {
                float vx = ((static_cast<int>(gfxRand() % 23)) - 11) * 0.18f;
                float vy = -0.6f - (gfxRand() % 12) * 0.1f;
                spawnGardenParticle(static_cast<float>(x), static_cast<float>(y), vx, vy, 30, 4, rgb565(255, 240, 120));
            }
            addJoy("FIREFLIES!");
        }
    }
}

void setSeasonOverride(Season s) {
    s_seasonOverride = s;
    saveConfig();
}

Season getSeasonOverride() {
    return s_seasonOverride;
}

void triggerReaction(FaceExpr expr, uint32_t durationMs, const char* caption, bool showXpBadge) {
    if (expr == FaceExpr::IDLE) {
        clearReaction();
        return;
    }
    s_reactionActive = true;
    s_reactionExpr = expr;
    s_reactionShowXp = showXpBadge;
    s_reactionUntilMs = (durationMs == 0) ? 0 : (esp_timer_get_time() / 1000LL + static_cast<int64_t>(durationMs));
    if (caption && caption[0]) snprintf(s_reactionCaption, sizeof(s_reactionCaption), "%s", caption);
    else s_reactionCaption[0] = '\0';
    nasha::display::requestRedraw();
}

void clearReaction() {
    s_reactionActive = false;
    s_reactionExpr = FaceExpr::IDLE;
    s_reactionUntilMs = 0;
    s_reactionCaption[0] = '\0';
    s_reactionShowXp = false;
    nasha::display::requestRedraw();
}

bool hasActiveReaction() {
    if (!s_reactionActive) return false;
    if (s_reactionUntilMs > 0 && (esp_timer_get_time() / 1000LL) >= s_reactionUntilMs) {
        s_reactionActive = false;
        s_reactionExpr = FaceExpr::IDLE;
        s_reactionCaption[0] = '\0';
        s_reactionShowXp = false;
        return false;
    }
    return true;
}

FaceExpr getActiveReaction() { return hasActiveReaction() ? s_reactionExpr : FaceExpr::IDLE; }
const char* getReactionCaption() { return hasActiveReaction() ? s_reactionCaption : ""; }
bool areTouchPadsEnabled() { return s_touchPadsEnabled; }
void setTouchPadsEnabled(bool en) {
    s_touchPadsEnabled = en;
    saveConfig();
}

const char* getScreenName(Screen s) {
    switch (s) {
        case Screen::HOME:          return "Home";
        case Screen::MAIN_MENU:     return "Main Menu";
        case Screen::MEDIA_CENTRE:  return "Media Centre";
        case Screen::PHOTO_GALLERY: return "Photos";
        case Screen::GIF_GALLERY:   return "GIFs";
        case Screen::WALLPAPERS:    return "Wallpapers";
        case Screen::SPOTIFY:       return "Spotify";
        case Screen::TRANSFER:      return "Transfer";
        case Screen::FACE_STUDIO:   return "Face Studio";
        case Screen::ARCADE:        return "Arcade";
        case Screen::PLANNER:       return "Planner";
        case Screen::DEVICE_CENTRE: return "Device Centre";
        case Screen::ENVIRONMENT:   return "Environment";
        case Screen::SETTINGS:      return "Settings";
        case Screen::ALERTS:        return "Alerts";
    }
    return "Home";
}

static uint8_t maxPageFor(Screen s) {
    switch (s) {
        case Screen::ARCADE:      return 2;
        case Screen::WALLPAPERS:  return 3;
        case Screen::ENVIRONMENT: return 1;
        case Screen::SETTINGS:    return 3;
        case Screen::PLANNER:     return 1;
        default:                  return 0;
    }
}

Screen getScreen() { return s_screen; }
uint8_t getPage() { return s_page; }
const Config& getConfig() { return s_cfg; }

void setScreen(Screen s, uint8_t page) {
    s_screen = s;
    uint8_t mp = maxPageFor(s);
    s_page = (page > mp) ? mp : page;
    s_confirmDelete = false;
    s_mediaViewerOpen = false;
    s_gifPlaying = true;
    s_loadedViewName[0] = '\0';
    if (s == Screen::PHOTO_GALLERY || s == Screen::GIF_GALLERY) {
        s_galleryPage = 0;
        invalidateThumbCache();
    }
    if (s != Screen::PLANNER) { s_plannerSub = -1; s_plannerSubPage = 0; }
    if (s != Screen::FACE_STUDIO) s_fsSub = -1;
    if (s != Screen::SETTINGS) s_settingsSub = -1;
    if (s != Screen::DEVICE_CENTRE) s_dcSub = -1;
    if (s != Screen::ALERTS) { s_alertSel = -1; s_alertsPage = 0; }
}

void goHome() {
    if (nasha::arcade::isActive()) nasha::arcade::exitGame();
    setScreen(Screen::HOME, 0);
}

void goBack() {
    if (nasha::arcade::isActive()) { nasha::arcade::exitGame(); return; }
    if (s_screen == Screen::PLANNER && s_plannerSub >= 0) { s_plannerSub = -1; s_plannerSubPage = 0; return; }
    if (s_screen == Screen::FACE_STUDIO && s_fsSub >= 0) { s_fsSub = -1; return; }
    if (s_screen == Screen::SETTINGS && s_settingsSub >= 0) { s_settingsSub = -1; return; }
    if (s_screen == Screen::DEVICE_CENTRE && s_dcSub >= 0) { s_dcSub = -1; return; }
    if (s_screen == Screen::ALERTS && s_alertSel >= 0) { s_alertSel = -1; return; }
    if ((s_screen == Screen::PHOTO_GALLERY || s_screen == Screen::GIF_GALLERY) && s_mediaViewerOpen) {
        s_mediaViewerOpen = false;
        s_confirmDelete = false;
        s_loadedViewName[0] = '\0';
        return;
    }
    switch (s_screen) {
        case Screen::PHOTO_GALLERY:
        case Screen::GIF_GALLERY:
        case Screen::WALLPAPERS:
        case Screen::SPOTIFY:
        case Screen::TRANSFER:
            setScreen(Screen::MEDIA_CENTRE, 0); break;
        case Screen::MAIN_MENU:
        case Screen::ALERTS:
        case Screen::HOME:
            setScreen(Screen::HOME, 0); break;
        default:
            setScreen(Screen::MAIN_MENU, 0); break;
    }
}

void nextPage() { uint8_t mp = maxPageFor(s_screen); if (mp > 0) s_page = (s_page + 1) % (mp + 1); }
void prevPage() { uint8_t mp = maxPageFor(s_screen); if (mp > 0) s_page = (s_page == 0) ? mp : (s_page - 1); }

void onSwipeUp()    { if (nasha::arcade::isActive()) nasha::arcade::handleInput(nasha::arcade::Input::UP); else setScreen(Screen::ARCADE, 0); }
void onSwipeDown()  { if (nasha::arcade::isActive()) nasha::arcade::handleInput(nasha::arcade::Input::DOWN); else setScreen(Screen::ALERTS, 0); }

void onSwipeLeft() {
    if (nasha::arcade::isActive()) { nasha::arcade::handleInput(nasha::arcade::Input::LEFT); return; }
    if ((s_screen == Screen::PHOTO_GALLERY || s_screen == Screen::GIF_GALLERY) && s_mediaViewerOpen) {
        auto list = nasha::sd::listMedia(s_screen == Screen::GIF_GALLERY);
        if (!list.empty()) {
            s_gallerySel = (s_gallerySel <= 0) ? (static_cast<int>(list.size()) - 1) : (s_gallerySel - 1);
            s_loadedViewName[0] = '\0';
            s_confirmDelete = false;
        }
        return;
    }
    if (s_screen == Screen::ALERTS && s_alertSel < 0) {
        auto alerts = nasha::hub::getAlerts();
        int pages = std::max(1, static_cast<int>((alerts.size() + 3) / 4));
        if (pages > 1) { s_alertsPage = (s_alertsPage == 0) ? pages - 1 : s_alertsPage - 1; return; }
    }
    // evt=4 -> Main Menu (from Home) / previous page or back (inside sub-screens)
    if (s_screen == Screen::HOME) { setScreen(Screen::MAIN_MENU, 0); return; }
    if (maxPageFor(s_screen) > 0 && s_page > 0) { s_page = static_cast<uint8_t>(s_page - 1); return; }
    goBack();
}

void onSwipeRight() {
    if (nasha::arcade::isActive()) { nasha::arcade::handleInput(nasha::arcade::Input::RIGHT); return; }
    if ((s_screen == Screen::PHOTO_GALLERY || s_screen == Screen::GIF_GALLERY) && s_mediaViewerOpen) {
        auto list = nasha::sd::listMedia(s_screen == Screen::GIF_GALLERY);
        if (!list.empty()) {
            s_gallerySel = (s_gallerySel + 1) % static_cast<int>(list.size());
            s_loadedViewName[0] = '\0';
            s_confirmDelete = false;
        }
        return;
    }
    if (s_screen == Screen::ALERTS && s_alertSel < 0) {
        auto alerts = nasha::hub::getAlerts();
        int pages = std::max(1, static_cast<int>((alerts.size() + 3) / 4));
        if (pages > 1) { s_alertsPage = (s_alertsPage + 1) % pages; return; }
    }
    // evt=5 -> YouTube Music (from Home) / next page or next app (inside sub-screens)
    if (s_screen == Screen::HOME) { setScreen(Screen::SPOTIFY, 0); return; }
    uint8_t mp = maxPageFor(s_screen);
    if (mp > 0 && s_page < mp) { s_page = static_cast<uint8_t>(s_page + 1); return; }
    switch (s_screen) {
        case Screen::FACE_STUDIO:   setScreen(Screen::ARCADE, 0); break;
        case Screen::ARCADE:        setScreen(Screen::MEDIA_CENTRE, 0); break;
        case Screen::MEDIA_CENTRE:  setScreen(Screen::PLANNER, 0); break;
        case Screen::PLANNER:       setScreen(Screen::DEVICE_CENTRE, 0); break;
        case Screen::DEVICE_CENTRE: setScreen(Screen::ENVIRONMENT, 0); break;
        case Screen::ENVIRONMENT:   setScreen(Screen::SETTINGS, 0); break;
        case Screen::SETTINGS:      setScreen(Screen::FACE_STUDIO, 0); break;
        case Screen::PHOTO_GALLERY: setScreen(Screen::GIF_GALLERY, 0); break;
        case Screen::GIF_GALLERY:   setScreen(Screen::WALLPAPERS, 0); break;
        case Screen::WALLPAPERS:    setScreen(Screen::SPOTIFY, 0); break;
        case Screen::SPOTIFY:       setScreen(Screen::TRANSFER, 0); break;
        case Screen::TRANSFER:      setScreen(Screen::PHOTO_GALLERY, 0); break;
        default: goHome(); break;
    }
}

void setAlbumArtRgb565(const uint16_t* pixels118Be) {
    if (!pixels118Be) { s_hasAlbumArt = false; s_artTop = 0; s_artBot = 117; return; }
    if (!s_albumArt) {
        s_albumArt = static_cast<uint16_t*>(heap_caps_malloc(118U * 118U * 2U, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    }
    if (!s_albumArt) return;
    std::memcpy(s_albumArt, pixels118Be, 118U * 118U * 2U);
    s_artTop = 0;
    s_artBot = 117; // Full-bleed 118x118 center-cropped cover from Android (LAN)
    s_hasAlbumArt = true;
}

bool hasAlbumArt() {
    return s_hasAlbumArt && s_albumArt != nullptr;
}

void setMusicEndedLocal(bool ended) {
    s_localEnded = ended;
}

bool isMusicEndedLocal() {
    return s_localEnded;
}

void clearAlbumArt() {
    s_hasAlbumArt = false;
    s_hasPendingArt = false;
    s_artTop = 0;
    s_artBot = 117;
}

void queueAlbumArtJpegBase64(const char* b64) {
    if (!b64 || b64[0] == '\0') return;
    size_t len = std::strlen(b64);
    if (len < 16 || len > 16000) {
        ESP_LOGW(TAG, "Relay album art base64 rejected (len=%u)", static_cast<unsigned>(len));
        return;
    }
    if (!s_pendingArtB64) {
        s_pendingArtB64 = static_cast<char*>(heap_caps_malloc(16004, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    }
    if (!s_pendingArtB64) return;
    std::memcpy(s_pendingArtB64, b64, len + 1);
    s_hasPendingArt = true;
}

bool processPendingAlbumArt() {
    if (!s_hasPendingArt || !s_pendingArtB64) return false;
    s_hasPendingArt = false;
    return setAlbumArtJpegBase64(s_pendingArtB64);
}

bool setAlbumArtJpegBase64(const char* b64) {
    if (!b64 || b64[0] == '\0') return false;
    size_t b64Len = std::strlen(b64);
    if (b64Len < 16 || b64Len > 16000) {
        ESP_LOGW(TAG, "Album art b64 invalid len=%u", static_cast<unsigned>(b64Len));
        return false;
    }
    size_t maxBin = (b64Len * 3U) / 4U + 4U;
    uint8_t* jpg = static_cast<uint8_t*>(heap_caps_malloc(maxBin, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    if (!jpg) return false;
    size_t jpgLen = 0;
    int rc = mbedtls_base64_decode(jpg, maxBin, &jpgLen, reinterpret_cast<const unsigned char*>(b64), b64Len);
    if (rc != 0 || jpgLen < 16) {
        ESP_LOGW(TAG, "Album art base64 decode failed (rc=%d len=%u)", rc, static_cast<unsigned>(jpgLen));
        heap_caps_free(jpg);
        return false;
    }

    jpeg_dec_config_t decCfg = DEFAULT_JPEG_DEC_CONFIG();
    decCfg.output_type = JPEG_PIXEL_FORMAT_RGB565_BE;
    jpeg_dec_handle_t dec = nullptr;
    if (jpeg_dec_open(&decCfg, &dec) != JPEG_ERR_OK || !dec) {
        ESP_LOGW(TAG, "Album art jpeg_dec_open failed");
        heap_caps_free(jpg);
        return false;
    }
    jpeg_dec_io_t io = {};
    io.inbuf = jpg;
    io.inbuf_len = static_cast<int>(jpgLen);
    jpeg_dec_header_info_t info = {};
    int outLen = 0;
    jpeg_error_t hdrErr = jpeg_dec_parse_header(dec, &io, &info);
    jpeg_error_t lenErr = (hdrErr == JPEG_ERR_OK) ? jpeg_dec_get_outbuf_len(dec, &outLen) : hdrErr;
    bool ok = (hdrErr == JPEG_ERR_OK && lenErr == JPEG_ERR_OK &&
               info.width > 0 && info.height > 0 && outLen > 0 && outLen <= 128 * 128 * 2 + 8192);
    if (!ok) {
        ESP_LOGW(TAG, "Album art JPEG header rejected (%dx%d out=%d hdrErr=%d lenErr=%d)",
                 info.width, info.height, outLen, static_cast<int>(hdrErr), static_cast<int>(lenErr));
    }
    uint8_t* rgb = ok ? static_cast<uint8_t*>(jpeg_calloc_align(static_cast<size_t>(outLen), 16)) : nullptr;
    if (ok && rgb) {
        io.outbuf = rgb;
        io.out_size = outLen;
        jpeg_error_t pErr = jpeg_dec_process(dec, &io);
        ok = (pErr == JPEG_ERR_OK);
        if (!ok) ESP_LOGW(TAG, "Album art jpeg_dec_process failed (%d)", static_cast<int>(pErr));
    } else {
        ok = false;
    }
    jpeg_dec_close(dec);
    heap_caps_free(jpg);

    if (ok && rgb) {
        if (!s_albumArt) {
            s_albumArt = static_cast<uint16_t*>(heap_caps_malloc(118U * 118U * 2U, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
        }
        if (s_albumArt) {
            const uint16_t* src = reinterpret_cast<const uint16_t*>(rgb);
            int sw = info.width;
            int sh = info.height;
            if (sw == 118 && sh == 118) {
                std::memcpy(s_albumArt, src, 118U * 118U * 2U);
            } else {
                for (int dy = 0; dy < 118; ++dy) {
                    int sy = (dy * sh) / 118;
                    for (int dx = 0; dx < 118; ++dx) {
                        int sx = (dx * sw) / 118;
                        s_albumArt[dy * 118 + dx] = src[sy * sw + sx];
                    }
                }
            }
            s_artTop = 0;
            s_artBot = 117; // Full-bleed 118x118 center-cropped cover from Android (Cloud Relay)
            s_hasAlbumArt = true;
            ESP_LOGI(TAG, "Decoded relay album art JPEG (%dx%d, %u B, rows %d..%d)",
                     sw, sh, static_cast<unsigned>(jpgLen), s_artTop, s_artBot);
        } else {
            ok = false;
        }
    }
    if (rgb) jpeg_free_align(rgb);
    return ok;
}

void setMusicPausedLocal(bool paused) { s_localPaused = paused; }
bool isMusicPausedLocal() { return s_localPaused; }

void setTransferProgress(const char* fileName, uint32_t bytesDone, uint32_t totalBytes, bool active, bool ok) {
    if (fileName) {
        std::strncpy(s_txFile, fileName, sizeof(s_txFile) - 1);
        s_txFile[sizeof(s_txFile) - 1] = '\0';
    }
    s_txDone = bytesDone;
    s_txTotal = totalBytes;
    s_txActive = active;
    s_txOk = ok;
}

void setWallpaper(Wallpaper wp) { s_cfg.wallpaper = wp; saveConfig(); }

void setSdWallpaper(bool isGif, const std::string& name) {
    Wallpaper target = isGif ? Wallpaper::SD_GIF : Wallpaper::SD_PHOTO;
    bool alreadySame = (s_cfg.wallpaper == target && std::strcmp(s_cfg.sdWallpaperName, name.c_str()) == 0);
    if (!alreadySame) {
        // Remember the previous wallpaper so deleting this photo restores it instead of always Rain!
        s_cfg.prevWallpaper = s_cfg.wallpaper;
        std::strncpy(s_cfg.prevSdWallpaperName, s_cfg.sdWallpaperName, sizeof(s_cfg.prevSdWallpaperName) - 1);
        s_cfg.prevSdWallpaperName[sizeof(s_cfg.prevSdWallpaperName) - 1] = '\0';
    }
    s_cfg.wallpaper = target;
    std::strncpy(s_cfg.sdWallpaperName, name.c_str(), sizeof(s_cfg.sdWallpaperName) - 1);
    s_cfg.sdWallpaperName[sizeof(s_cfg.sdWallpaperName) - 1] = '\0';
    s_loadedWpName[0] = '\0';
    saveConfig();
}

static void restorePreviousWallpaperAfterDelete(const std::string& deletedName) {
    bool prevWasSameDeleted =
        (s_cfg.prevWallpaper == Wallpaper::SD_PHOTO || s_cfg.prevWallpaper == Wallpaper::SD_GIF) &&
        std::strcmp(s_cfg.prevSdWallpaperName, deletedName.c_str()) == 0;
    if (!prevWasSameDeleted && s_cfg.prevWallpaper <= Wallpaper::SD_GIF) {
        s_cfg.wallpaper = s_cfg.prevWallpaper;
        std::strncpy(s_cfg.sdWallpaperName, s_cfg.prevSdWallpaperName, sizeof(s_cfg.sdWallpaperName) - 1);
        s_cfg.sdWallpaperName[sizeof(s_cfg.sdWallpaperName) - 1] = '\0';
    } else {
        s_cfg.wallpaper = Wallpaper::RAIN;
        s_cfg.sdWallpaperName[0] = '\0';
    }
    s_loadedWpName[0] = '\0';
    saveConfig();
}

bool setWallpaperByName(const char* name) {
    if (!name || !name[0]) return false;
    std::string n(name);
    for (char& c : n) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    if (n == "default" || n == "lovebot") { setWallpaper(Wallpaper::DEFAULT_LOVEBOT); return true; }
    if (n == "galaxy")  { setWallpaper(Wallpaper::GALAXY); return true; }
    if (n == "stars" || n == "star") { setWallpaper(Wallpaper::STARS); return true; }
    if (n == "hearts" || n == "heart") { setWallpaper(Wallpaper::HEARTS); return true; }
    if (n == "ocean" || n == "waves") { setWallpaper(Wallpaper::OCEAN); return true; }
    if (n == "rain")    { setWallpaper(Wallpaper::RAIN); return true; }
    if (n == "flowers" || n == "flower") { setWallpaper(Wallpaper::FLOWERS); return true; }
    if (n == "snow" || n == "snowfall")  { setWallpaper(Wallpaper::SNOW); return true; }
    if (n == "winter" || n == "frost")   { setWallpaper(Wallpaper::WINTER); return true; }
    if (n == "summer" || n == "sun")     { setWallpaper(Wallpaper::SUMMER); return true; }
    if (n == "spring" || n == "blossom") { setWallpaper(Wallpaper::SPRING); return true; }
    if (n == "sunset" || n == "dusk")    { setWallpaper(Wallpaper::SUNSET); return true; }
    if (n == "autumn" || n == "fall" || n == "atnum") { setWallpaper(Wallpaper::AUTUMN); return true; }
    if (n == "aurora" || n == "lights")  { setWallpaper(Wallpaper::AURORA); return true; }
    if (n == "firefly" || n == "fireflies") { setWallpaper(Wallpaper::FIREFLIES); return true; }
    if (n == "cyber" || n == "synthwave" || n == "neon") { setWallpaper(Wallpaper::CYBER); return true; }
    if (n == "sakura" || n == "cherry")  { setWallpaper(Wallpaper::SAKURA); return true; }
    if (n == "nebula" || n == "cosmos")  { setWallpaper(Wallpaper::NEBULA); return true; }
    if (n == "live_sky" || n == "livesky" || n == "sky" || n == "live") { setWallpaper(Wallpaper::LIVE_SKY); return true; }
    if (n == "auto_season" || n == "season" || n == "seasons") { setWallpaper(Wallpaper::AUTO_SEASON); return true; }
    if (n == "lanterns" || n == "lantern") { setWallpaper(Wallpaper::LANTERNS); return true; }
    if (n == "bubbles" || n == "bubble") { setWallpaper(Wallpaper::BUBBLES); return true; }
    if (n == "starwarp" || n == "warp") { setWallpaper(Wallpaper::STARWARP); return true; }
    return false;
}

void setSpeedPct(uint8_t pct) { s_cfg.speedPct = std::max<uint8_t>(50, std::min<uint8_t>(200, pct)); saveConfig(); }
void setBrightnessPct(uint8_t pct) {
    s_cfg.brightnessPct = std::max<uint8_t>(25, std::min<uint8_t>(100, pct));
    nasha::sync::setBrightness(s_cfg.brightnessPct);
    saveConfig();
}
void setLoopAnim(bool en) { s_cfg.loopAnim = en; saveConfig(); }
void setVisorHalo(bool en) { s_cfg.visorHalo = en; saveConfig(); }
void restoreDefaultWallpaper() {
    s_cfg.wallpaper = Wallpaper::RAIN;
    s_cfg.sdWallpaperName[0] = '\0';
    s_cfg.speedPct = 100; s_cfg.loopAnim = true; s_cfg.visorHalo = true;
    saveConfig();
}

std::string getStatusJson() {
    cJSON* r = cJSON_CreateObject();
    cJSON_AddStringToObject(r, "screen", getScreenName(s_screen));
    cJSON_AddNumberToObject(r, "page", s_page);
    cJSON_AddStringToObject(r, "wallpaper", getWallpaperName(s_cfg.wallpaper));
    cJSON_AddNumberToObject(r, "speedPct", s_cfg.speedPct);
    cJSON_AddNumberToObject(r, "brightnessPct", s_cfg.brightnessPct);
    cJSON_AddBoolToObject(r, "loop", s_cfg.loopAnim);
    cJSON_AddBoolToObject(r, "visorHalo", s_cfg.visorHalo);
    cJSON_AddBoolToObject(r, "sdMounted", nasha::sd::isMounted());
    cJSON_AddBoolToObject(r, "touchReady", nasha::touch::isReady());
    if (nasha::arcade::isActive()) cJSON_AddStringToObject(r, "game", nasha::arcade::getGameName(nasha::arcade::getActiveGame()));
    char* p = cJSON_PrintUnformatted(r);
    std::string out = p ? p : "{}";
    if (p) cJSON_free(p);
    cJSON_Delete(r);
    return out;
}

// ============================================================
// Interactive Touch Hit-Testing (All 15 Screens!)
// ============================================================
static void triggerRelayPairFromUi();
static void triggerAudioPairFromUi();

bool handleTap(int x, int y) {
    s_lastInputMs = esp_timer_get_time() / 1000LL;
    if (nasha::arcade::isActive()) {
        nasha::arcade::handleTap(x, y);
        return true;
    }
    if (y >= 208 && x >= 130 && x <= 190) {
        nasha::wake::cancelActiveSession("ui_home");
        if (s_screen == Screen::SPOTIFY || nasha::display::hasActiveMusic() || nasha::audio_out::isPlaying() || !s_localPaused) {
            nasha::audio_out::cancelAndClear();
            nasha::display::pauseActiveMusic();
            sendRelayCtrl("media_control", "action", "stop");
        }
        goHome();
        nasha::display::showMode(nasha::display::Mode::IDLE);
        return true;
    }
    if (s_screen != Screen::HOME && y <= 36 && x <= 44) { goBack(); return true; }
    if (maxPageFor(s_screen) > 0 && y >= 208) {
        if (x < 100) { prevPage(); return true; }
        if (x > 220) { nextPage(); return true; }
    }

    switch (s_screen) {
        case Screen::HOME: {
            // Wake from SLEEPING on any touch
            if (hasActiveReaction() && s_reactionExpr == FaceExpr::SLEEPING && y < 208) {
                triggerReaction(FaceExpr::HAPPY, 3500, "");
                return true;
            }
            // Tiny bottom-right smiley pill toggles the 1-tap Reaction Strip (never overlaps battery icon!)
            if (y >= 208 && x >= 274) {
                s_reactionStripOpen = !s_reactionStripOpen;
                nasha::display::requestRedraw();
                return true;
            }
            // 1-tap Reaction Strip above footer (8 quick buttons, zero Tanglish text)
            if (s_reactionStripOpen && y >= 178 && y <= 207) {
                static const FaceExpr kStripExprs[8] = {
                    FaceExpr::HAPPY, FaceExpr::BLUSH, FaceExpr::EXCITED, FaceExpr::ANGRY,
                    FaceExpr::CRY, FaceExpr::SLEEPING, FaceExpr::LOVE, FaceExpr::WINK
                };
                int idx = std::min(7, std::max(0, x / 40));
                FaceExpr chosen = kStripExprs[idx];
                if (chosen == FaceExpr::LOVE) nasha::face_studio::petRobot();
                triggerReaction(chosen, (chosen == FaceExpr::SLEEPING) ? 0 : 5000, "", chosen == FaceExpr::LOVE);
                s_reactionStripOpen = false;
                return true;
            }
            // Interactive petting zones on Home (zero conflict with swipes or Home icon!)
            if (y >= 48 && y <= 88 && x >= 60 && x <= 260) {
                nasha::face_studio::petRobot();
                triggerReaction(FaceExpr::LOVE, 5000, "", true);
                return true;
            }
            if (y >= 88 && y <= 165 && (x < 92 || x > 228)) {
                triggerReaction(FaceExpr::BLUSH, 4500, "");
                return true;
            }
            if (y >= 88 && y <= 148 && x >= 92 && x <= 228) {
                int64_t nowMs = esp_timer_get_time() / 1000LL;
                if (nowMs - s_lastEyePokeMs <= 1600) ++s_eyePokeCount;
                else s_eyePokeCount = 1;
                s_lastEyePokeMs = nowMs;
                if (s_eyePokeCount >= 3) {
                    s_eyePokeCount = 0;
                    triggerReaction(FaceExpr::ANGRY, 5000, "");
                } else {
                    nasha::face_studio::petRobot();
                    triggerReaction(FaceExpr::SURPRISED, 2500, "");
                }
                return true;
            }
            if (y > 148 && y <= 185 && x >= 92 && x <= 228) {
                nasha::face_studio::petRobot();
                triggerReaction(FaceExpr::EXCITED, 4500, "", true);
                return true;
            }
            break;
        }
        case Screen::MAIN_MENU:
            if (y >= 46 && y <= 118) {
                int c = x / 80;
                setScreen(c == 0 ? Screen::FACE_STUDIO : (c == 1 ? Screen::ARCADE : (c == 2 ? Screen::MEDIA_CENTRE : Screen::PLANNER)));
                return true;
            }
            if (y >= 126 && y <= 198) {
                int c = (x - 40) / 80;
                if (c >= 0 && c <= 2) setScreen(c == 0 ? Screen::DEVICE_CENTRE : (c == 1 ? Screen::ENVIRONMENT : Screen::SETTINGS));
                return true;
            }
            break;
        case Screen::MEDIA_CENTRE:
            if (y >= 46 && y <= 118) {
                setScreen(x < 107 ? Screen::PHOTO_GALLERY : (x < 214 ? Screen::GIF_GALLERY : Screen::WALLPAPERS));
                return true;
            }
            if (y >= 126 && y <= 198) { setScreen(x < 160 ? Screen::SPOTIFY : Screen::TRANSFER); return true; }
            break;
        case Screen::PHOTO_GALLERY:
        case Screen::GIF_GALLERY: {
            bool isGif = (s_screen == Screen::GIF_GALLERY);
            auto list = nasha::sd::listMedia(isGif);
            if (list.empty()) { s_mediaViewerOpen = false; break; }
            if (s_gallerySel >= static_cast<int>(list.size())) s_gallerySel = 0;

            if (s_confirmDelete) {
                if (y >= 110 && y <= 165) {
                    if (x < 160) {
                        std::string delName = list[s_gallerySel].name;
                        nasha::sd::deleteMedia(isGif, delName);
                        if ((s_cfg.wallpaper == Wallpaper::SD_PHOTO || s_cfg.wallpaper == Wallpaper::SD_GIF) &&
                            std::strcmp(s_cfg.sdWallpaperName, delName.c_str()) == 0) {
                            restorePreviousWallpaperAfterDelete(delName);
                        }
                        s_gallerySel = 0;
                        s_mediaViewerOpen = false;
                        s_loadedViewName[0] = '\0';
                        invalidateThumbCache();
                    }
                    s_confirmDelete = false;
                }
                return true;
            }

            if (s_mediaViewerOpen) {
                if (y >= 198) {
                    if (isGif) {
                        // GIF Player: 3 buttons only — BACK | PLAY/PAUSE | DELETE (no SET WP!)
                        if (x < 110) {
                            s_mediaViewerOpen = false;
                            s_loadedViewName[0] = '\0';
                        } else if (x < 210) {
                            s_gifPlaying = !s_gifPlaying;
                        } else {
                            s_confirmDelete = true;
                        }
                    } else {
                        // Photo Viewer: 4 buttons — BACK | FAV | SET WP | DELETE
                        if (x < 80) {
                            s_mediaViewerOpen = false;
                            s_loadedViewName[0] = '\0';
                        } else if (x < 160) {
                            nasha::sd::toggleFavourite(false, list[s_gallerySel].name);
                        } else if (x < 240) {
                            setSdWallpaper(false, list[s_gallerySel].name);
                            goHome();
                        } else {
                            s_confirmDelete = true;
                        }
                    }
                    return true;
                }
                if (isGif) { s_gifPlaying = !s_gifPlaying; return true; }
                return true;
            }

            // Grid view footer paging if > 6 items
            uint8_t totalPages = static_cast<uint8_t>((list.size() + 5) / 6);
            if (totalPages > 1 && y >= 208) {
                if (x < 100) {
                    s_galleryPage = (s_galleryPage == 0) ? (totalPages - 1) : static_cast<uint8_t>(s_galleryPage - 1);
                    invalidateThumbCache();
                    return true;
                }
                if (x > 220) {
                    s_galleryPage = static_cast<uint8_t>((s_galleryPage + 1) % totalPages);
                    invalidateThumbCache();
                    return true;
                }
            }

            // Full-height 3x2 thumbnail grid (no bottom button bar!)
            if (y >= 42 && y <= 200) {
                int col = std::min(2, x / 107);
                int row = (y >= 122) ? 1 : 0;
                int idx = s_galleryPage * 6 + row * 3 + col;
                if (idx < static_cast<int>(list.size())) {
                    s_gallerySel = idx;
                    s_mediaViewerOpen = true;
                    s_gifPlaying = true;
                    s_loadedViewName[0] = '\0';
                    return true;
                }
            }
            break;
        }
        case Screen::WALLPAPERS: {
            static const Wallpaper kWpAll[23] = {
                Wallpaper::LIVE_SKY,  Wallpaper::AUTO_SEASON,
                Wallpaper::LANTERNS,  Wallpaper::BUBBLES,
                Wallpaper::STARWARP,  Wallpaper::RAIN,
                Wallpaper::GALAXY,    Wallpaper::STARS,
                Wallpaper::HEARTS,    Wallpaper::OCEAN,
                Wallpaper::FLOWERS,   Wallpaper::SNOW,
                Wallpaper::WINTER,    Wallpaper::SUMMER,
                Wallpaper::SPRING,    Wallpaper::SUNSET,
                Wallpaper::AUTUMN,    Wallpaper::AURORA,
                Wallpaper::FIREFLIES, Wallpaper::CYBER,
                Wallpaper::SAKURA,    Wallpaper::NEBULA,
                Wallpaper::DEFAULT_LOVEBOT
            };
            if (x >= 160 && y >= 42 && y <= 160) {
                int col = (x - 160) / 76;
                int row = (y - 42) / 38;
                if (col >= 0 && col <= 1 && row >= 0 && row <= 2) {
                    int idx = s_page * 6 + row * 2 + col;
                    if (idx >= 0 && idx < 23) { setWallpaper(kWpAll[idx]); return true; }
                }
            }
            if (y >= 166 && y <= 200) {
                if (x < 108) setVisorHalo(!s_cfg.visorHalo);
                else if (x < 210) {
                    if (s_cfg.wallpaper == Wallpaper::AUTO_SEASON) {
                        uint8_t nextS = (static_cast<uint8_t>(s_seasonOverride) + 1) % 7;
                        setSeasonOverride(static_cast<Season>(nextS));
                    } else {
                        setSpeedPct(s_cfg.speedPct >= 200 ? 50 : s_cfg.speedPct + 50);
                    }
                } else {
                    // Tapping active badge resets preview to next quick preset or stays clear
                    if (s_cfg.wallpaper != Wallpaper::LIVE_SKY) setWallpaper(Wallpaper::LIVE_SKY);
                    else restoreDefaultWallpaper();
                }
                return true;
            }
            break;
        }
        case Screen::SPOTIFY:
            if (y >= 115 && y <= 162) {
                if (!nasha::display::hasActiveMusic()) {
                    // No active song (YouTube closed / streaming stopped): ignore Prev, Play/Replay, and Next
                    s_localPaused = true;
                    s_localEnded = false;
                    return true;
                }
                if (x >= 140 && x < 194) { sendRelayCtrl("media_control", "action", "prev"); return true; }
                if (x >= 194 && x < 262) {
                    if (s_localEnded) {
                        // Play Again: replay current track from 0:00 while keeping its artwork!
                        s_localEnded = false;
                        s_localPaused = false;
                        nasha::display::resumeActiveMusic();
                        if (!nasha::udp_audio::getStats().receiving) nasha::lbra_audio::wakePolling();
                        sendRelayCtrl("media_control", "action", "replay");
                        return true;
                    }
                    // Single toggle: square (playing) -> pause & freeze; triangle (paused/after Home/after Game) -> resume!
                    bool nowPaused = !s_localPaused;
                    if (nowPaused) {
                        nasha::display::pauseActiveMusic();
                        sendRelayCtrl("media_control", "action", "pause");
                    } else {
                        nasha::display::resumeActiveMusic();
                        if (!nasha::udp_audio::getStats().receiving) nasha::lbra_audio::wakePolling();
                        sendRelayCtrl("media_control", "action", "play");
                    }
                    return true;
                }
                if (x >= 262 && x <= 314) { sendRelayCtrl("media_control", "action", "next"); return true; }
            }
            if (y >= 208 && x > 220) {
                float v = nasha::audio_out::getVolume();
                nasha::audio_out::setVolume(v >= 0.95f ? 0.3f : v + 0.15f);
                return true;
            }
            break;
        case Screen::FACE_STUDIO: {
            // Celebration popup (auto-shown after any unlock / level-up!)
            if (s_fsSub == 5) {
                if (y >= 160 && y <= 202) {
                    if (x < 168) {
                        nasha::face_studio::dismissCelebration(true);
                        showToast("EQUIPPED!");
                    } else {
                        nasha::face_studio::dismissCelebration(false);
                    }
                    s_fsSub = (s_fsPrevSub >= 0 && s_fsPrevSub < 5) ? s_fsPrevSub : -1;
                }
                return true;
            }
            // Evolution screen (tasks + pet)
            if (s_fsSub == 0) {
                if (y >= 168 && y <= 204 && x >= 68 && x <= 252) {
                    nasha::face_studio::petRobot();
                    s_fsSparkleUntil = 25;
                    if (nasha::face_studio::getState().hasPendingCelebration) {
                        s_fsPrevSub = 0;
                        s_fsSub = 5;
                    } else {
                        showToast("PETTED! +5 XP");
                    }
                }
                return true;
            }
            // Interactive Animated GIF Garden (background hotspots y=26..138, 4 wooden beds y=139..183, WATER ALL y=184..207)
            if (s_fsSub == 1) {
                uint8_t effStage = getEffectiveGardenStage();
                if (y >= 26 && y <= 138) {
                    handleGardenSceneTap(x, y, effStage);
                    return true;
                }
                if (y >= 139 && y <= 178 && x >= 4 && x <= 316) {
                    int slot = std::min(3, std::max(0, (x - 4) / 78));
                    int res = nasha::face_studio::interactGardenPlot(slot);
                    if (res == 3) {
                        for (int i = 0; i < 10; ++i) {
                            float vx = ((static_cast<int>(gfxRand() % 21)) - 10) * 0.18f;
                            float vy = -1.2f - (gfxRand() % 10) * 0.12f;
                            spawnGardenParticle(static_cast<float>(43 + slot * 78), 148.0f, vx, vy, 22, 0, kAmber);
                        }
                        if (nasha::face_studio::getState().hasPendingCelebration) {
                            s_fsPrevSub = 1;
                            s_fsSub = 5;
                        } else {
                            showToast("HARVESTED! +35XP +1SEED");
                        }
                    } else if (res == 1) {
                        showToast("PLANTED! +10 XP");
                    } else if (res == 2) {
                        showToast("TAP WATER TO GROW!");
                    } else {
                        showToast("NO SEEDS! CHECK-IN");
                    }
                    return true;
                }
                if (y >= 179 && y <= 207 && x >= 56 && x <= 264) {
                    bool ok = nasha::face_studio::waterGarden();
                    if (ok) triggerGardenRain();
                    if (ok && nasha::face_studio::getState().hasPendingCelebration) {
                        s_fsPrevSub = 1;
                        s_fsSub = 5;
                    } else {
                        showToast(ok ? "WATERED! PLANTS GREW" : "PLANT A SEED FIRST");
                    }
                }
                return true;
            }
            // Daily Check-In 7-day ladder
            if (s_fsSub == 2) {
                if (y >= 160 && y <= 204 && x >= 52 && x <= 268) {
                    bool ok = nasha::face_studio::dailyCheckIn();
                    if (ok && nasha::face_studio::getState().hasPendingCelebration) {
                        s_fsPrevSub = 2;
                        s_fsSub = 5;
                    } else {
                        showToast(ok ? "REWARD CLAIMED!" : "COME BACK TOMORROW");
                    }
                }
                return true;
            }
            // Badges grid (read-only view)
            if (s_fsSub == 3) return true;
            // Face Style Customizer
            if (s_fsSub == 4) {
                // Eye style pills (4 pills at x=126..310, y=54..80)
                if (x >= 124 && x <= 312 && y >= 50 && y <= 82) {
                    uint8_t idx = static_cast<uint8_t>(std::min(3, std::max(0, (x - 124) / 47)));
                    if (!nasha::face_studio::setEyeStyle(idx)) {
                        showToast(nasha::face_studio::getEyeUnlockHint(idx));
                    } else {
                        s_fsSparkleUntil = 18;
                    }
                    return true;
                }
                // Color swatches (5 circles at x=132..306, y=100..132)
                if (x >= 124 && x <= 312 && y >= 98 && y <= 134) {
                    uint8_t idx = static_cast<uint8_t>(std::min(4, std::max(0, (x - 126) / 36)));
                    if (!nasha::face_studio::setEyeColor(idx)) {
                        showToast(nasha::face_studio::getColorUnlockHint(idx));
                    } else {
                        s_fsSparkleUntil = 18;
                    }
                    return true;
                }
                // HALO / BLUSH toggles (y=138..164)
                if (y >= 136 && y <= 165 && x >= 124) {
                    if (x < 216) {
                        setVisorHalo(!s_cfg.visorHalo);
                    } else {
                        nasha::face_studio::setBlushOn(!nasha::face_studio::getState().blushOn);
                    }
                    return true;
                }
                // TEST / APPLY buttons (y=168..202)
                if (y >= 166 && y <= 204 && x >= 124) {
                    if (x < 216) {
                        s_fsPreviewExpr = (s_fsPreviewExpr + 1) % 3;
                    } else {
                        showToast("STYLE APPLIED!");
                        s_fsSub = -1;
                    }
                    return true;
                }
                return true;
            }
            // Dashboard (s_fsSub == -1): Left preview pets Nasha; Right 2x2 tiles + Check-In pill
            if (x < 138 && y >= 42 && y <= 200) {
                nasha::face_studio::petRobot();
                s_fsSparkleUntil = 25;
                if (nasha::face_studio::getState().hasPendingCelebration) {
                    s_fsPrevSub = -1;
                    s_fsSub = 5;
                } else {
                    showToast("PETTED! +5 XP");
                }
                return true;
            }
            if (x >= 140 && y >= 42 && y < 104) {
                s_fsSub = (x < 228) ? 4 : 0; // FACES / EVOLVE
                return true;
            }
            if (x >= 140 && y >= 104 && y < 164) {
                s_fsSub = (x < 228) ? 1 : 3; // GARDEN / BADGES
                return true;
            }
            if (x >= 140 && y >= 164 && y <= 204) {
                s_fsSub = 2; // DAILY CHECK-IN ladder
                return true;
            }
            break;
        }
        case Screen::ARCADE: {
            if (y >= 44 && y <= 196) {
                int col = std::min(2, x / 107);
                int row = (y >= 122) ? 1 : 0;
                int idx = s_page * 6 + row * 3 + col + 1;
                if (idx >= 1 && idx <= 14) {
                    nasha::arcade::launch(static_cast<nasha::arcade::GameId>(idx));
                    return true;
                }
            }
            break;
        }
        case Screen::PLANNER:
            if (s_plannerSub < 0 && x >= 166 && y >= 44 && y <= 198) {
                s_plannerSub = s_page * 4 + (y - 44) / 38;
                s_plannerSubPage = 0;
                return true;
            }
            if (s_plannerSub == 0 && y >= 44 && y <= 196) {
                auto rems = nasha::sync::listActiveReminders();
                size_t idx = static_cast<size_t>(s_plannerSubPage * 4 + (y - 44) / 39);
                if (idx < rems.size() && nasha::sync::markReminderCompleted(rems[idx].id)) {
                    nasha::face_studio::recordReminderDone();
                    showToast("REMINDER DONE! +12 XP");
                }
                return true;
            }
            if (s_plannerSub >= 0 && s_plannerSub < 7 && y >= 208) {
                size_t count = (s_plannerSub == 0) ? nasha::sync::listActiveReminders().size()
                    : (s_plannerSub == 1) ? nasha::hub::getAlerts().size()
                    : (s_plannerSub == 2) ? nasha::hub::getMissedCalls().size()
                    : (s_plannerSub == 3) ? nasha::hub::getBirthdays().size()
                    : (s_plannerSub == 4) ? nasha::hub::getAnniversaries().size()
                    : (s_plannerSub == 5) ? nasha::hub::getNotes().size()
                    : nasha::hub::getTodos().size();
                int pages = std::max(1, static_cast<int>((count + 3) / 4));
                if (x < 100 && pages > 1) s_plannerSubPage = (s_plannerSubPage == 0) ? pages - 1 : s_plannerSubPage - 1;
                else if (x > 220 && pages > 1) s_plannerSubPage = (s_plannerSubPage + 1) % pages;
                return true;
            }
            break;
        case Screen::DEVICE_CENTRE:
            if (s_dcSub < 0 && y >= 44 && y <= 196) { s_dcSub = 0; return true; }
            if (y >= 208 && x > 220) {
                sendRelayCtrl("find_phone");
                showToast("RINGING PHONE...");
                return true;
            }
            break;
        case Screen::ENVIRONMENT:
            if (y >= 208 && x >= 110 && x <= 210) {
                sendRelayCtrl("env_request");
                showToast("REFRESHING ENV...");
                return true;
            }
            break;
        case Screen::SETTINGS: {
            if (s_settingsSub == 0) {
                if (y >= 166 && y <= 200) {
                    if (x < 160) {
                        showToast("SCANNING WIFI...", 4000);
                        runWifiScanSync();
                        showToast(s_wifiCount > 0 ? "SCAN COMPLETE" : "NO NETWORKS");
                    } else {
                        nasha::wifi::startSoftAp();
                        showToast("AP: NASHA_SETUP_AP");
                    }
                    return true;
                }
                return true;
            }
            if (s_settingsSub == 11) {
                if (y >= 162 && y <= 202) {
                    if (x < 160) triggerRelayPairFromUi();
                    else triggerAudioPairFromUi();
                }
                return true;
            }
            if (s_settingsSub == 12) {
                if (y >= 170 && y <= 202 && x >= 80 && x <= 240) {
                    refreshSdStorageCache(true);
                    showToast(s_sdSpaceCache.mounted ? "SD MOUNTED" : "NO SD CARD");
                }
                return true;
            }
            if (s_settingsSub >= 0) return true;
            if (y >= 42 && y <= 200) {
                int idx = s_page * 4 + (y - 42) / 39;
                if (idx == 0) { s_settingsSub = 0; if (!s_wifiScanned) runWifiScanSync(); }
                else if (idx == 1) s_settingsSub = 1;
                else if (idx == 2) setBrightnessPct(s_cfg.brightnessPct >= 100 ? 40 : s_cfg.brightnessPct + 15);
                else if (idx == 3) {
                    float v = nasha::audio_out::getVolume();
                    nasha::audio_out::setVolume(v >= 0.95f ? 0.25f : v + 0.15f);
                } else if (idx == 4) s_settingsSub = 4;
                else if (idx == 5) s_settingsSub = 5;
                else if (idx == 6) {
                    nasha::wake::setContinuousListening(!nasha::wake::getConfig().continuousListening);
                } else if (idx == 7) {
                    auto m = nasha::tiny_ai::getLangMode();
                    auto next = (m == nasha::tiny_ai::LangMode::TANGLISH) ? nasha::tiny_ai::LangMode::ENGLISH
                              : (m == nasha::tiny_ai::LangMode::ENGLISH) ? nasha::tiny_ai::LangMode::ROMAN_TA
                              : nasha::tiny_ai::LangMode::TANGLISH;
                    nasha::tiny_ai::setLangMode(next);
                    char lb[32]; snprintf(lb, sizeof(lb), "LANG: %s", nasha::tiny_ai::getLangModeName(next));
                    showToast(lb);
                } else if (idx == 8) {
                    setScreen(Screen::WALLPAPERS);
                } else if (idx == 9) {
                    s_sleepMin = (s_sleepMin == 0) ? 1 : (s_sleepMin == 1) ? 5 : (s_sleepMin == 5) ? 15 : 0;
                    saveSleepMin();
                    char b[28];
                    if (s_sleepMin == 0) std::strcpy(b, "SLEEP: ALWAYS ON");
                    else snprintf(b, sizeof(b), "SLEEP: %u MIN", s_sleepMin);
                    showToast(b);
                } else if (idx == 10) {
                    nasha::touch::startCalibrationWizard();
                } else if (idx == 11) {
                    s_settingsSub = 11;
                } else if (idx == 12) {
                    s_settingsSub = 12;
                    refreshSdStorageCache(false);
                } else if (idx == 13) {
                    s_settingsSub = 13;
                } else if (idx == 14) {
                    setTouchPadsEnabled(!s_touchPadsEnabled);
                    showToast(s_touchPadsEnabled ? "TOUCH PADS: ON" : "TOUCH PADS: OFF");
                }
                return true;
            }
            break;
        }
        case Screen::ALERTS: {
            auto alerts = nasha::hub::getAlerts();
            if (s_alertSel >= 0) {
                if (y >= 158 && y <= 198 && x >= 80 && x <= 240) {
                    nasha::hub::dismissAlertAt(static_cast<size_t>(s_alertSel));
                    s_alertSel = -1;
                    showToast("DISMISSED");
                }
                return true;
            }
            // Top-right header X button -> Clear ALL alerts (never collides with Home!)
            if (!alerts.empty() && y <= 38 && x >= 260) {
                nasha::hub::clearAlerts();
                s_alertsPage = 0;
                showToast("ALERTS CLEARED");
                return true;
            }
            // Footer < and > paging arrows flanking the Home icon (x=54..116 and x=204..266)
            if (y >= 208) {
                int pages = std::max(1, static_cast<int>((alerts.size() + 3) / 4));
                if (x >= 50 && x < 120 && pages > 1) s_alertsPage = (s_alertsPage == 0) ? pages - 1 : s_alertsPage - 1;
                else if (x > 200 && x <= 270 && pages > 1) s_alertsPage = (s_alertsPage + 1) % pages;
                return true;
            }
            if (!alerts.empty() && y >= 44 && y <= 198) {
                int idx = s_alertsPage * 4 + (y - 44) / 39;
                if (idx >= 0 && static_cast<size_t>(idx) < alerts.size()) {
                    // Row-right X dismiss button
                    if (x >= 264) {
                        nasha::hub::dismissAlertAt(static_cast<size_t>(idx));
                        int newPages = std::max(1, static_cast<int>((nasha::hub::getAlerts().size() + 3) / 4));
                        if (s_alertsPage >= newPages) s_alertsPage = newPages - 1;
                        showToast("DISMISSED");
                    } else {
                        s_alertSel = idx;
                    }
                    return true;
                }
            }
            break;
        }
        default: break;
    }
    return false;
}

// ============================================================
// Built-In + SD Wallpaper Renderer
// ============================================================
void renderWallpaper(uint16_t* fb, uint16_t w, uint16_t h, Wallpaper wp, uint32_t animTick, bool loop) {
    if ((wp == Wallpaper::SD_PHOTO || wp == Wallpaper::SD_GIF) && s_cfg.sdWallpaperName[0] && nasha::sd::isMounted()) {
        if (!s_sdWpBuf) {
            s_sdWpBuf = static_cast<uint16_t*>(heap_caps_malloc(static_cast<size_t>(w) * h * 2U, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
        }
        if (s_sdWpBuf) {
            if (wp == Wallpaper::SD_PHOTO) {
                if (std::strcmp(s_loadedWpName, s_cfg.sdWallpaperName) != 0) {
                    if (nasha::sd::loadPhotoToRgb565(s_cfg.sdWallpaperName, s_sdWpBuf, w, h)) {
                        std::strncpy(s_loadedWpName, s_cfg.sdWallpaperName, sizeof(s_loadedWpName) - 1);
                    }
                }
                if (s_loadedWpName[0]) { std::memcpy(fb, s_sdWpBuf, static_cast<size_t>(w) * h * 2U); return; }
            } else if (nasha::sd::loadGifFrameToRgb565(s_cfg.sdWallpaperName, loop ? animTick : 0, s_sdWpBuf, w, h, s_gifFrameCount)) {
                std::memcpy(fb, s_sdWpBuf, static_cast<size_t>(w) * h * 2U);
                return;
            }
        }
        wp = Wallpaper::GALAXY;
    }

    const Gfx g{fb, w, h};
    uint32_t t = loop ? animTick : 0;
    uint8_t r0 = 18, g0 = 11, b0 = 36, r1 = 42, g1 = 22, b1 = 76;
    if (wp == Wallpaper::OCEAN)   { r0 = 8;  g0 = 26; b0 = 56;  r1 = 14; g1 = 68; b1 = 98; }
    if (wp == Wallpaper::STARS)   { r0 = 10; g0 = 10; b0 = 30;  r1 = 26; g1 = 18; b1 = 64; }
    if (wp == Wallpaper::HEARTS)  { r0 = 36; g0 = 14; b0 = 54;  r1 = 68; g1 = 26; b1 = 84; }
    if (wp == Wallpaper::RAIN)    { r0 = 12; g0 = 18; b0 = 38;  r1 = 28; g1 = 36; b1 = 68; }
    if (wp == Wallpaper::FLOWERS)   { r0 = 36; g0 = 18; b0 = 52;  r1 = 96;  g1 = 42;  b1 = 88; }
    if (wp == Wallpaper::GALAXY)    { r0 = 14; g0 = 8;  b0 = 34;  r1 = 54;  g1 = 22;  b1 = 96; }
    if (wp == Wallpaper::SNOW)      { r0 = 24; g0 = 34; b0 = 62;  r1 = 68;  g1 = 92;  b1 = 132; }
    if (wp == Wallpaper::WINTER)    { r0 = 14; g0 = 42; b0 = 78;  r1 = 52;  g1 = 118; b1 = 162; }
    if (wp == Wallpaper::SUMMER)    { r0 = 20; g0 = 96; b0 = 178; r1 = 116; g1 = 196; b1 = 226; }
    if (wp == Wallpaper::SPRING)    { r0 = 52; g0 = 128; b0 = 168; r1 = 94; g1 = 174; b1 = 122; }
    if (wp == Wallpaper::SUNSET)    { r0 = 56; g0 = 24; b0 = 58;  r1 = 214; g1 = 98;  b1 = 44; }
    if (wp == Wallpaper::AUTUMN)    { r0 = 248; g0 = 236; b0 = 222; r1 = 232; g1 = 194; b1 = 158; }
    if (wp == Wallpaper::AURORA)    { r0 = 6;  g0 = 12; b0 = 30;  r1 = 16;  g1 = 44;  b1 = 66; }
    if (wp == Wallpaper::FIREFLIES) { r0 = 8;  g0 = 18; b0 = 32;  r1 = 18;  g1 = 46;  b1 = 44; }
    if (wp == Wallpaper::CYBER)     { r0 = 18; g0 = 8;  b0 = 44;  r1 = 112; g1 = 24;  b1 = 98; }
    if (wp == Wallpaper::SAKURA)    { r0 = 132; g0 = 172; b0 = 238; r1 = 238; g1 = 242; b1 = 252; }
    if (wp == Wallpaper::NEBULA)    { r0 = 10; g0 = 8;  b0 = 30;  r1 = 46;  g1 = 18;  b1 = 76; }

    for (int y = 0; y < h; ++y) {
        uint16_t be = be565(rgb565(r0 + ((r1 - r0) * y) / h, g0 + ((g1 - g0) * y) / h, b0 + ((b1 - b0) * y) / h));
        uint16_t* row = fb + y * w;
        for (int x = 0; x < w; ++x) row[x] = be;
    }

    if (wp == Wallpaper::GALAXY) {
        g.fillCircle(72 + static_cast<int>(12 * std::sin(t * 0.05f)), 92, 62, rgb565(120, 62, 198), 75);
        g.fillCircle(244 - static_cast<int>(14 * std::sin(t * 0.04f)), 138, 70, rgb565(34, 154, 210), 65);
        g.fillCircle(168, 60, 46, rgb565(214, 96, 186), 45);
        for (int i = 0; i < 30; ++i) {
            uint8_t a = static_cast<uint8_t>(110 + 130 * (0.5f + 0.5f * std::sin(t * 0.25f + i)));
            g.fillCircle((i * 97 + 19) % w, (i * 53 + 11) % h, (i % 5 == 0) ? 2 : 1, (i % 3 == 0) ? kCyan : kPearl, a);
        }
    } else if (wp == Wallpaper::STARS) {
        for (int i = 0; i < 42; ++i) {
            uint8_t a = static_cast<uint8_t>(90 + 150 * (0.5f + 0.5f * std::sin(t * 0.22f + i * 0.9f)));
            g.fillCircle((i * 71 + 13) % w, (i * 47 + 23) % h, (i % 7 == 0) ? 2 : 1, (i % 4 == 0) ? kCyan : kPearl, a);
        }
        int mx = static_cast<int>((t * 5) % (w + 120)) - 60, my = 38 + (mx / 4);
        for (int i = 0; i < 10; ++i) g.fillCircle(mx - i * 4, my - i, (i < 2) ? 2 : 1, kCyan, static_cast<uint8_t>(220 - i * 20));
    } else if (wp == Wallpaper::HEARTS) {
        for (int i = 0; i < 9; ++i) {
            g.heart((i * 43 + 22) % (w - 20) + 10, h - static_cast<int>((t * 2 + i * 32) % (h + 24)), (i % 2 == 0) ? 6 : 8, (i % 3 == 0) ? kViolet : kRose, 135);
        }
    } else if (wp == Wallpaper::OCEAN) {
        for (int band = 0; band < 3; ++band) {
            int baseY = 148 + band * 28;
            uint16_t col = (band == 0) ? rgb565(32, 168, 210) : (band == 1 ? rgb565(22, 128, 178) : rgb565(18, 92, 148));
            for (int x = 0; x < w; x += 2) {
                int wy = baseY + static_cast<int>(8.0f * std::sin(x * 0.045f + t * 0.14f + band * 1.4f));
                g.fillRectA(x, wy, 2, h - wy, col, static_cast<uint8_t>(110 + band * 35));
            }
        }
    } else if (wp == Wallpaper::RAIN) {
        for (int i = 0; i < 28; ++i) {
            int rx = (i * 37 + static_cast<int>(t)) % w, ry = static_cast<int>((t * 8 + i * 29) % (h + 30)) - 15;
            for (int s = 0; s < 10; ++s) g.pxA(rx - s / 3, ry + s, kCyan, static_cast<uint8_t>(160 - s * 12));
        }
    } else if (wp == Wallpaper::FLOWERS) {
        g.fillCircle(260, 48, 42, kRose, 70);
        for (int i = 0; i < 16; ++i) {
            g.fillCircle(static_cast<int>((i * 41 + t * 2) % (w + 20)) - 10, static_cast<int>((i * 37 + t * 3) % (h + 20)) - 10, (i % 3 == 0) ? 4 : 3, (i % 2 == 0) ? kRose : kPearl, 145);
        }
    } else if (wp == Wallpaper::SNOW) {
        // Soft snowy rolling ground
        for (int x = 0; x < w; x += 2) {
            int gy = 204 + static_cast<int>(6.0f * std::sin(x * 0.025f));
            g.fillRectA(x, gy, 2, h - gy, kPearl, 165);
        }
        // Gently drifting multi-size snowflakes
        for (int i = 0; i < 34; ++i) {
            int sx = (i * 53 + static_cast<int>(t * 0.8f + 10.0f * std::sin(t * 0.08f + i))) % w;
            if (sx < 0) sx += w;
            int sy = static_cast<int>((t * (2 + (i % 3)) + i * 23) % (h + 10)) - 5;
            g.fillCircle(sx, sy, (i % 5 == 0) ? 3 : ((i % 2 == 0) ? 2 : 1), kPearl, (i % 4 == 0) ? 235 : 175);
        }
    } else if (wp == Wallpaper::WINTER) {
        // Frosty pine silhouettes + moon glow + crystalline snow
        g.fillCircle(256, 46, 26, kCyan, 75);
        g.fillCircle(256, 46, 16, kPearl, 185);
        for (int p = 0; p < 5; ++p) {
            int px = 28 + p * 68;
            for (int row = 0; row < 44; ++row) {
                int half = (row * 16) / 44 + 2;
                g.fillRectA(px - half, 174 + row, half * 2, 1, rgb565(18, 52, 86), 210);
            }
            g.fillRectA(px - 2, 172, 4, 2, kPearl, 190);
        }
        for (int i = 0; i < 28; ++i) {
            int sx = (i * 61 + static_cast<int>(t * 1.2f + 8.0f * std::cos(t * 0.1f + i))) % w;
            if (sx < 0) sx += w;
            int sy = static_cast<int>((t * 3 + i * 27) % h);
            g.fillCircle(sx, sy, (i % 6 == 0) ? 2 : 1, (i % 3 == 0) ? kCyan : kPearl, 210);
        }
        for (int i = 0; i < 10; ++i) {
            uint8_t a = static_cast<uint8_t>(100 + 140 * (0.5f + 0.5f * std::sin(t * 0.35f + i)));
            g.fillCircle((i * 83 + 17) % w, (i * 31 + 19) % 140, 2, kCyan, a);
        }
    } else if (wp == Wallpaper::SUMMER) {
        // Realistic tropical beach day: sun tucked cleanly in upper-right (NEVER merges with eyes!)
        const int sunX = 274, sunY = 48;
        int sunR = 16 + static_cast<int>(1.5f * std::sin(t * 0.12f));
        g.fillCircle(sunX, sunY, sunR + 24, rgb565(255, 224, 132), 45);
        g.fillCircle(sunX, sunY, sunR + 12, rgb565(255, 236, 168), 90);
        g.fillCircle(sunX, sunY, sunR, rgb565(255, 250, 214), 245);
        // Subtle drifting sunlit wispy clouds (upper band, clear of eyes)
        for (int c = 0; c < 3; ++c) {
            int cx = ((c * 118 + static_cast<int>(t * (1 + (c % 2)))) % (w + 90)) - 45;
            int cy = 44 + c * 14;
            g.fillRoundRect(cx, cy, 46, 10, 5, kPearl, 115);
            g.fillRoundRect(cx + 8, cy - 5, 28, 10, 5, kPearl, 125);
        }
        // Calm warm horizon haze band
        g.fillRectA(0, 164, w, 16, rgb565(222, 238, 240), 70);
        // Deep-turquoise to shallow-aqua ocean
        for (int y = 178; y < h; ++y) {
            int p = y - 178;
            uint16_t oc = rgb565(
                static_cast<uint8_t>(14 + (p * 18) / 62),
                static_cast<uint8_t>(118 + (p * 42) / 62),
                static_cast<uint8_t>(168 + (p * 12) / 62)
            );
            g.fillRect(0, y, w, 1, oc);
        }
        // Shimmering sun reflection ripples directly under upper-right sun
        for (int r = 0; r < 10; ++r) {
            int ry = 182 + r * 5;
            int rw = 10 + r * 3 + static_cast<int>(5.0f * std::sin(t * 0.25f + r * 1.3f));
            g.fillRectA(sunX - rw / 2, ry, rw, 2, rgb565(255, 242, 184), static_cast<uint8_t>(185 - r * 12));
        }
        // Gentle moving ocean wave lines + sandy beach edge
        for (int x = 0; x < w; x += 2) {
            int wy = 216 + static_cast<int>(3.0f * std::sin(x * 0.045f + t * 0.2f));
            g.fillRectA(x, wy, 2, 2, kPearl, 155);
            g.fillRect(x, wy + 2, 2, h - (wy + 2), rgb565(224, 196, 142));
        }
        // Distant palm silhouette on far-left edge (clear of LoveBot eyes)
        for (int i = 0; i < 42; ++i) {
            int tx = 14 + (i * i) / 140;
            g.fillRect(tx, 218 - i, 4, 2, rgb565(18, 52, 38));
        }
        for (int a = 0; a < 5; ++a) {
            int dir = (a - 2);
            for (int l = 0; l < 22; ++l) {
                g.fillRect(26 + l * (dir >= 0 ? 1 : -1) * ((std::abs(dir) + 1) / 2 + 1) / 2,
                           176 - (dir == 0 ? l / 4 : -l / 4) + (l * l) / 70, 3, 2, rgb565(22, 82, 52));
            }
        }
    } else if (wp == Wallpaper::SPRING) {
        // Bright sunny hills + falling cherry/spring petals
        g.fillCircle(58, 46, 22, kAmber, 115);
        g.fillCircle(58, 46, 14, kPearl, 190);
        for (int x = 0; x < w; x += 2) {
            int hy1 = 186 + static_cast<int>(12.0f * std::sin(x * 0.018f + 0.8f));
            int hy2 = 202 + static_cast<int>(9.0f * std::sin(x * 0.024f + 2.4f));
            g.fillRectA(x, hy1, 2, h - hy1, rgb565(64, 168, 108), 195);
            g.fillRectA(x, hy2, 2, h - hy2, rgb565(46, 142, 92), 215);
        }
        for (int i = 0; i < 20; ++i) {
            int px = (static_cast<int>(i * 43 + t * 2 + 10.0f * std::sin(t * 0.14f + i)) % (w + 16));
            if (px < 0) px += (w + 16);
            px -= 8;
            int py = static_cast<int>((i * 29 + t * 2) % (h + 16)) - 8;
            uint16_t col = (i % 3 == 0) ? kRose : ((i % 3 == 1) ? kPearl : kMint);
            g.fillCircle(px, py, (i % 4 == 0) ? 4 : 3, col, 175);
        }
    } else if (wp == Wallpaper::SUNSET) {
        // Renamed from old Autumn: dramatic glowing sunset resting low on ocean horizon (below eyes!)
        const int sunX = 160, sunY = 178;
        g.fillCircle(sunX, sunY, 56, rgb565(255, 132, 62), 55);
        g.fillCircle(sunX, sunY, 36, rgb565(255, 174, 82), 115);
        g.fillCircle(sunX, sunY, 22, rgb565(255, 226, 138), 235);
        // Backlit drifting dusk clouds
        for (int c = 0; c < 3; ++c) {
            int cx = ((c * 112 + static_cast<int>(t)) % (w + 100)) - 50;
            int cy = 44 + c * 18;
            g.fillRoundRect(cx, cy, 56, 8, 4, rgb565(128, 48, 72), 130);
            g.fillRectA(cx + 4, cy + 7, 48, 2, rgb565(255, 168, 92), 140);
        }
        // Calm dark twilight water + golden reflection column
        for (int y = 180; y < h; ++y) {
            uint16_t wc = rgb565(
                static_cast<uint8_t>(42 - ((y - 180) * 20) / 60),
                static_cast<uint8_t>(22 - ((y - 180) * 8) / 60),
                static_cast<uint8_t>(56 - ((y - 180) * 16) / 60)
            );
            g.fillRect(0, y, w, 1, wc);
        }
        for (int r = 0; r < 11; ++r) {
            int ry = 182 + r * 5;
            int rw = 36 - r * 2 + static_cast<int>(7.0f * std::sin(t * 0.2f + r * 1.4f));
            g.fillRectA(sunX - rw / 2, ry, rw, 2, rgb565(255, 198, 108), static_cast<uint8_t>(210 - r * 14));
        }
        for (int i = 0; i < 14; ++i) {
            int lx = (static_cast<int>(i * 47 + t) % w);
            int ly = 24 + (i * 19) % 140;
            g.fillCircle(lx, ly, 1, rgb565(255, 224, 152), static_cast<uint8_t>(90 + 100 * (0.5f + 0.5f * std::sin(t * 0.25f + i))));
        }
    } else if (wp == Wallpaper::AUTUMN) {
        // Inspired by golden autumn park: misty peach sky, rich framing amber/crimson trees on sides, clear center, falling leaves!
        // Distant misty horizon forest silhouettes (soft crimson & peach-orange)
        for (int i = 0; i < 6; ++i) {
            int dx = 112 + i * 22;
            uint16_t dc = (i % 2 == 0) ? rgb565(228, 158, 134) : rgb565(234, 184, 148);
            g.fillCircle(dx, 174 + (i % 3) * 4, 18 + (i % 2) * 5, dc, 145);
        }
        g.fillCircle(164, 178, 16, rgb565(214, 78, 68), 165);
        g.fillCircle(196, 176, 18, rgb565(226, 92, 74), 160);
        // Warm golden leaf-carpeted ground path
        for (int y = 186; y < h; ++y) {
            int p = y - 186;
            uint16_t gc = rgb565(
                static_cast<uint8_t>(238 - (p * 34) / 54),
                static_cast<uint8_t>(168 - (p * 52) / 54),
                static_cast<uint8_t>(88 - (p * 42) / 54)
            );
            g.fillRect(0, y, w, 1, gc);
        }
        // Subtle darker leaf-pile shadows under left & right framing trees
        g.fillRoundRect(-10, 198, 118, 42, 16, rgb565(178, 88, 34), 130);
        g.fillRoundRect(214, 196, 118, 44, 16, rgb565(168, 76, 28), 135);
        // Scattered fallen leaf flecks on golden ground
        for (int i = 0; i < 36; ++i) {
            int gx = (i * 59 + 11) % w;
            int gy = 192 + (i * 17) % 44;
            uint16_t fc = (i % 3 == 0) ? rgb565(186, 54, 34) : ((i % 2 == 0) ? rgb565(242, 134, 42) : rgb565(126, 54, 24));
            g.fillRectA(gx, gy, 4, 2, fc, 165);
        }
        // Left tree trunk + crimson/orange/gold layered canopy framing left edge
        g.fillRect(28, 128, 8, 74, rgb565(68, 34, 20));
        g.fillRect(62, 144, 6, 54, rgb565(78, 40, 22));
        g.fillCircle(12, 86, 38, rgb565(142, 54, 26), 210);
        g.fillCircle(34, 112, 34, rgb565(222, 108, 32), 220);
        g.fillCircle(66, 132, 26, rgb565(204, 62, 42), 205);
        g.fillCircle(24, 128, 28, rgb565(246, 154, 48), 220);
        g.fillCircle(48, 92, 24, rgb565(242, 168, 64), 185);
        // Right overhanging rich amber & copper canopy framing right edge
        g.fillRect(286, 126, 9, 86, rgb565(56, 28, 16));
        g.fillCircle(306, 56, 46, rgb565(194, 86, 24), 225);
        g.fillCircle(280, 96, 42, rgb565(232, 126, 36), 220);
        g.fillCircle(300, 124, 36, rgb565(184, 72, 22), 225);
        g.fillCircle(256, 62, 26, rgb565(248, 174, 66), 190);
        g.fillCircle(272, 134, 28, rgb565(214, 96, 28), 210);
        // Gently drifting & tumbling maple leaves falling across misty center
        for (int i = 0; i < 18; ++i) {
            int sway = static_cast<int>(14.0f * std::sin(t * 0.14f + i * 1.3f));
            int lx = (static_cast<int>(i * 43 + t * 1.5f) + sway) % (w + 16);
            if (lx < 0) lx += (w + 16);
            lx -= 8;
            int ly = static_cast<int>((i * 29 + t * (1 + (i % 2))) % (h + 16)) - 8;
            uint16_t lc = (i % 4 == 0) ? rgb565(118, 48, 28) :
                          ((i % 4 == 1) ? rgb565(204, 58, 38) :
                          ((i % 4 == 2) ? rgb565(238, 132, 38) : rgb565(250, 186, 66)));
            int lw = 4 + ((i + static_cast<int>(t / 3)) % 3);
            int lh = 3 + ((i + static_cast<int>(t / 4)) % 2);
            g.fillRoundRect(lx, ly, lw, lh, 1, lc, 220);
        }
    } else if (wp == Wallpaper::AURORA) {
        // Twinkling arctic stars
        for (int i = 0; i < 28; ++i) {
            uint8_t a = static_cast<uint8_t>(90 + 140 * (0.5f + 0.5f * std::sin(t * 0.22f + i)));
            g.fillCircle((i * 73 + 17) % w, (i * 37 + 9) % 130, (i % 6 == 0) ? 2 : 1, kPearl, a);
        }
        // Flowing shimmering emerald/cyan/violet northern lights ribbons
        for (int x = 0; x < w; x += 2) {
            int y1 = 62 + static_cast<int>(16.0f * std::sin(x * 0.024f + t * 0.12f));
            int y2 = 88 + static_cast<int>(14.0f * std::cos(x * 0.02f + t * 0.09f));
            g.fillRectA(x, y1, 2, 28, rgb565(56, 242, 178), 75);
            g.fillRectA(x, y1 + 12, 2, 16, rgb565(91, 231, 255), 55);
            g.fillRectA(x, y2, 2, 22, rgb565(167, 112, 255), 55);
        }
        // Dark snowy mountain silhouette ridge
        for (int x = 0; x < w; x += 2) {
            int my = 192 + static_cast<int>(18.0f * std::sin(x * 0.022f)) + static_cast<int>(8.0f * std::cos(x * 0.055f));
            g.fillRect(x, my, 2, h - my, rgb565(10, 18, 34));
            g.fillRectA(x, my, 2, 2, rgb565(168, 226, 242), 140);
        }
    } else if (wp == Wallpaper::FIREFLIES) {
        // Dreamy twilight meadow hills + side pines + glowing golden-green fireflies
        for (int p = 0; p < 4; ++p) {
            int px = (p < 2) ? (18 + p * 32) : (268 + (p - 2) * 32);
            for (int r = 0; r < 52; ++r) {
                int half = (r * 16) / 52 + 2;
                g.fillRect(px - half, 152 + r, half * 2, 1, rgb565(8, 20, 22));
            }
        }
        for (int x = 0; x < w; x += 2) {
            int gy = 198 + static_cast<int>(7.0f * std::sin(x * 0.02f));
            g.fillRect(x, gy, 2, h - gy, rgb565(12, 28, 24));
        }
        for (int i = 0; i < 22; ++i) {
            int fx = (i * 53 + static_cast<int>(14.0f * std::sin(t * 0.08f + i * 1.1f))) % w;
            if (fx < 0) fx += w;
            int fy = 36 + (i * 37 + static_cast<int>(10.0f * std::cos(t * 0.07f + i * 0.9f))) % 180;
            float pulse = 0.5f + 0.5f * std::sin(t * 0.28f + i * 1.7f);
            g.fillCircle(fx, fy, 6, rgb565(188, 255, 112), static_cast<uint8_t>(25 + 65 * pulse));
            g.fillCircle(fx, fy, 2, rgb565(250, 255, 188), static_cast<uint8_t>(110 + 140 * pulse));
        }
    } else if (wp == Wallpaper::CYBER) {
        // Retro synthwave segmented dusk sun low on horizon (below eyes) + scrolling perspective grid
        const int sx = 160, sy = 164;
        for (int dy = -26; dy <= 10; ++dy) {
            if (dy > -8 && ((dy + 26) % 6 < 2)) continue;
            int hw = static_cast<int>(std::sqrt(std::max(0.0f, 676.0f - dy * dy)));
            uint16_t sc = rgb565(255, static_cast<uint8_t>(188 - (dy + 26) * 3), static_cast<uint8_t>(92 + (dy + 26) * 2));
            g.fillRectA(sx - hw, sy + dy, hw * 2, 1, sc, 210);
        }
        g.fillRect(0, 174, w, h - 174, rgb565(18, 10, 38));
        g.fillRect(0, 174, w, 2, kRose);
        // Scrolling horizontal grid lines
        for (int i = 0; i < 8; ++i) {
            float p = std::fmod((i * 0.14f + t * 0.025f), 1.0f);
            int gy = 176 + static_cast<int>(p * p * 64.0f);
            g.fillRectA(0, gy, w, 1, kCyan, static_cast<uint8_t>(70 + 150 * p));
        }
        // Perspective radial lines
        for (int i = -6; i <= 6; ++i) {
            for (int y = 176; y < h; y += 2) {
                int gx = 160 + (i * (y - 170) * 3) / 8;
                g.pxA(gx, y, kViolet, 175);
            }
        }
    } else if (wp == Wallpaper::SAKURA) {
        // Dreamy daytime spring Sakura hill: soft blue-to-white sky, gnarled left-side cherry tree
        // arching across top edge (keeping LoveBot's center visor bright & clear!), pink petal hill & drifting petals
        const uint16_t kBarkDark  = rgb565(64, 34, 46);
        const uint16_t kBarkMid   = rgb565(98, 56, 66);
        const uint16_t kBarkLight = rgb565(138, 92, 98);
        const uint16_t kSkDeep    = rgb565(214, 98, 158);
        const uint16_t kSkMid     = rgb565(246, 154, 206);
        const uint16_t kSkSoft    = rgb565(255, 208, 234);
        const uint16_t kSkGlow    = rgb565(255, 238, 248);

        // Soft warm sky glow behind tree crown
        g.fillCircle(96, 52, 84, rgb565(255, 236, 246), 75);
        g.fillCircle(198, 38, 66, rgb565(248, 244, 255), 55);

        // Far soft sunlit meadow grass peeking subtly along right horizon
        for (int x = 0; x < w; x += 2) {
            int gy = 178 + static_cast<int>(5.0f * std::sin(x * 0.014f + 0.5f));
            if (x > 160) {
                g.fillRectA(x, gy, 2, 14, rgb565(184, 218, 134), 140);
            }
            // Rolling blush-pink petal-carpeted hill
            int p = h - gy;
            for (int y = gy; y < h; ++y) {
                int dy = y - gy;
                uint8_t r = static_cast<uint8_t>(252 - (dy * 14) / std::max(1, p));
                uint8_t gr = static_cast<uint8_t>(214 - (dy * 52) / std::max(1, p));
                uint8_t b = static_cast<uint8_t>(236 - (dy * 26) / std::max(1, p));
                g.px(x, y, rgb565(r, gr, b));
                g.px(x + 1, y, rgb565(r, gr, b));
            }
        }
        // Subtle green-grass flecks + dappled fallen blossom patches on lower hill
        for (int i = 0; i < 42; ++i) {
            int mx = (i * 53 + 17) % w;
            int my = 186 + (i * 19) % 50;
            uint16_t fc = (i % 5 == 0) ? rgb565(168, 208, 118) : ((i % 2 == 0) ? kSkGlow : kSkMid);
            g.fillRoundRect(mx, my, 5 + (i % 4), 2, 1, fc, 145);
        }
        // Soft shadow under tree roots
        g.fillRoundRect(26, 179, 98, 14, 7, rgb565(174, 118, 146), 125);

        // Ancient gnarled cherry trunk (left side x ~ 68) with spreading roots
        // Left & right flared roots
        for (int i = 0; i < 36; ++i) {
            int rxL = 62 - i;
            int ryL = 166 + (i * 18) / 36 + static_cast<int>(2.0f * std::sin(i * 0.2f));
            g.fillCircle(rxL, ryL, std::max(2, 7 - i / 6), kBarkDark);
            int rxR = 76 + i + i / 5;
            int ryR = 168 + (i * 16) / 36;
            g.fillCircle(rxR, ryR, std::max(2, 7 - i / 6), kBarkDark);
        }
        // Twisted sculptural trunk column
        for (int y = 78; y <= 180; ++y) {
            int sway = static_cast<int>(4.0f * std::sin((y - 80) * 0.06f));
            int half = 8 + ((y - 78) * 10) / 102;
            int tx = 68 + sway;
            g.fillRect(tx - half, y, half * 2, 1, kBarkDark);
            g.fillRect(tx - half + 2, y, std::max(2, half - 2), 1, kBarkMid);
            if (y > 96 && ((y % 7) < 3)) {
                g.fillRect(tx + 2, y, std::max(1, half / 3), 1, kBarkLight);
            }
        }
        // Dramatic sweeping branches arching across upper sky (clear above center eyes!)
        for (int i = 0; i < 72; ++i) {
            int bx1 = 64 - (i * 3) / 4;
            int by1 = 84 - (i * 2) / 3 + static_cast<int>(4.0f * std::sin(i * 0.1f));
            if (bx1 >= 0) g.fillCircle(bx1, by1, std::max(1, 5 - i / 16), kBarkDark);
        }
        for (int i = 0; i < 190; ++i) {
            int bx2 = 72 + i;
            int by2 = 74 - static_cast<int>(18.0f * std::sin(i * 0.02f)) - (i * 14) / 190;
            g.fillCircle(bx2, by2, std::max(1, 5 - i / 42), kBarkDark);
            if (i > 24 && i < 150 && (i % 34 == 0)) {
                for (int tw = 0; tw < 18; ++tw) {
                    g.px(bx2 + tw, by2 - tw / 2, kBarkMid);
                    g.px(bx2 + tw, by2 - tw / 2 + 1, kBarkDark);
                }
            }
        }
        for (int i = 0; i < 110; ++i) {
            int bx3 = 68 + i;
            int by3 = 90 - (i * 42) / 110 + static_cast<int>(5.0f * std::cos(i * 0.07f));
            g.fillCircle(bx3, by3, std::max(1, 4 - i / 30), kBarkDark);
        }

        // Layered sunlit cherry blossom canopy (deep shadow -> vibrant pink -> luminous white crown)
        static const int kDeepClusters[10][3] = {
            {18,52,26},{52,66,24},{96,60,26},{138,52,22},{186,44,20},
            {232,38,20},{276,28,22},{8,28,26},{154,24,24},{214,22,22}
        };
        for (int i = 0; i < 10; ++i) g.fillCircle(kDeepClusters[i][0], kDeepClusters[i][1], kDeepClusters[i][2], kSkDeep, 195);

        static const int kMidClusters[12][3] = {
            {26,38,28},{68,42,30},{114,44,28},{158,36,26},{202,32,24},
            {248,26,22},{292,16,24},{12,18,26},{84,22,28},{128,18,26},
            {184,14,24},{236,12,24}
        };
        for (int i = 0; i < 12; ++i) g.fillCircle(kMidClusters[i][0], kMidClusters[i][1], kMidClusters[i][2], kSkMid, 215);

        static const int kSoftClusters[10][3] = {
            {34,26,22},{76,28,24},{122,28,22},{166,22,20},{210,18,18},
            {256,14,18},{18,8,20},{96,10,22},{148,10,20},{198,8,18}
        };
        for (int i = 0; i < 10; ++i) g.fillCircle(kSoftClusters[i][0], kSoftClusters[i][1], kSoftClusters[i][2], kSkSoft, 215);

        static const int kGlowClusters[6][3] = {{52,18,16},{98,16,18},{142,16,14},{188,12,14},{24,18,14},{240,10,14}};
        for (int i = 0; i < 6; ++i) g.fillCircle(kGlowClusters[i][0], kGlowClusters[i][1], kGlowClusters[i][2], kSkGlow, 225);

        // Delicate floating sakura petals drifting diagonally across the blue sky & petal hill
        for (int i = 0; i < 28; ++i) {
            int sway = static_cast<int>(12.0f * std::sin(t * 0.14f + i * 1.1f));
            int px = (static_cast<int>(i * 47 + t * 2.2f) + sway) % (w + 18);
            if (px < 0) px += (w + 18);
            px -= 9;
            int py = static_cast<int>((i * 29 + t * (1 + (i % 2))) % (h + 18)) - 9;
            uint16_t pc = (i % 4 == 0) ? kSkDeep : ((i % 2 == 0) ? kSkMid : kSkGlow);
            int pw = 4 + ((i + static_cast<int>(t / 3)) % 2);
            int ph = 2 + ((i + static_cast<int>(t / 4)) % 2);
            g.fillRoundRect(px, py, pw, ph, 1, pc, 215);
        }
    } else if (wp == Wallpaper::NEBULA) {
        // Rich swirling cosmic dust clouds + pulsing pulsar stars
        g.fillCircle(64 + static_cast<int>(10 * std::sin(t * 0.04f)), 88, 66, rgb565(178, 52, 168), 65);
        g.fillCircle(248 - static_cast<int>(12 * std::cos(t * 0.05f)), 138, 72, rgb565(32, 152, 206), 60);
        g.fillCircle(148, 174, 58, rgb565(214, 96, 138), 45);
        g.fillCircle(216, 62, 46, rgb565(108, 68, 214), 55);
        for (int i = 0; i < 38; ++i) {
            uint8_t a = static_cast<uint8_t>(95 + 150 * (0.5f + 0.5f * std::sin(t * 0.28f + i * 1.1f)));
            int sx = (i * 89 + 13) % w, sy = (i * 43 + 7) % h;
            uint16_t sc = (i % 5 == 0) ? kCyan : ((i % 3 == 0) ? kRose : kPearl);
            g.fillCircle(sx, sy, (i % 8 == 0) ? 2 : 1, sc, a);
        }
    } else {
        g.fillCircle(90, 120, 68, kViolet, 45);
        g.fillCircle(230, 115, 62, kCyan, 30);
        for (int i = 0; i < 18; ++i) g.fillCircle((i * 67 + 15) % w, h - static_cast<int>((t + i * 23) % h), 1, (i % 2 == 0) ? kLavender : kCyan, 120);
    }
    if (wp == Wallpaper::LIVE_SKY || wp == Wallpaper::AUTO_SEASON) {
        const float hr = getDayHourFloat();
        const Season szn = getEffectiveSeason();
        const bool isSeason = (wp == Wallpaper::AUTO_SEASON);
        int sceneId = 0;
        if (isSeason) {
            switch (szn) {
                case Season::SPRING:     sceneId = 0; break;
                case Season::SUMMER:     sceneId = 1; break;
                case Season::MONSOON:    sceneId = 2; break;
                case Season::AUTUMN:     sceneId = 3; break;
                case Season::PRE_WINTER: sceneId = 4; break;
                case Season::WINTER:     sceneId = 5; break;
                default:                 sceneId = 0; break;
            }
        } else {
            if (hr >= 5.5f && hr < 11.5f)       sceneId = 6;  // Morning
            else if (hr >= 11.5f && hr < 16.5f) sceneId = 7;  // Afternoon
            else if (hr >= 16.5f && hr < 19.0f) sceneId = 8;  // Evening
            else if (hr >= 19.0f && hr < 23.0f) sceneId = 9;  // Night
            else                                sceneId = 10; // Midnight
        }

        // Blit exact embedded 320x240 JPEG background straight from PSRAM (< 1 ms per frame!)
        if (ensureSceneLoaded(sceneId) && w == 320 && h == 240) {
            std::memcpy(fb, s_sceneWpBuf, 320U * 240U * sizeof(uint16_t));
        } else if (ensureSceneLoaded(sceneId)) {
            for (int y = 0; y < h; ++y) {
                int sy = (y * 240) / h;
                for (int x = 0; x < w; ++x) fb[y * w + x] = s_sceneWpBuf[sy * 320 + (x * 320) / w];
            }
        }

        // Live procedural animation layers right on top of the exact artwork!
        if (sceneId == 0) {
            // SPRING: drifting pink/white petals + 3 fluttering butterflies
            for (int i = 0; i < 16; ++i) {
                int px = (static_cast<int>(i * 43 + t * 2.0f + 8 * std::sin(t * 0.14f + i))) % (w + 12) - 6;
                int py = (static_cast<int>(i * 29 + t * (1 + i % 2))) % h;
                g.fillRoundRect(px, py, 5, 3, 1, (i % 2 == 0) ? rgb565(255, 184, 214) : kPearl, 215);
            }
            for (int i = 0; i < 3; ++i) {
                int bx = (static_cast<int>(70 + i * 86 + t * (1.8f + i * 0.35f))) % (w + 16) - 8;
                int by = 148 + (i % 2) * 26 + static_cast<int>(8.0f * std::sin(t * 0.38f + i * 2.1f));
                uint16_t bc = (i == 0) ? kRose : (i == 1 ? kAmber : kViolet);
                int flap = (static_cast<int>(t) + i) % 2 == 0 ? 3 : 2;
                g.fillCircle(bx - flap, by, flap, bc, 230);
                g.fillCircle(bx + flap, by, flap, bc, 230);
            }
        } else if (sceneId == 1) {
            // SUMMER: pulsing warm sunbeams + soaring bird silhouettes
            for (int r = 0; r < 4; ++r) {
                uint8_t a = static_cast<uint8_t>(22 + 18 * std::sin(t * 0.15f + r));
                int rx = 200 + r * 20;
                g.fillRectA(rx, 46, 8, 128, rgb565(255, 244, 178), a);
            }
            for (int i = 0; i < 3; ++i) {
                int bx = (static_cast<int>(i * 96 + t * 2.2f)) % (w + 20) - 10;
                int by = 48 + i * 16 + static_cast<int>(4.0f * std::sin(t * 0.28f + i));
                g.px(bx - 4, by - 2, kMidnight); g.px(bx - 2, by - 1, kMidnight); g.px(bx, by, kMidnight);
                g.px(bx + 2, by - 1, kMidnight); g.px(bx + 4, by - 2, kMidnight);
            }
        } else if (sceneId == 2) {
            // MONSOON: crisp slanted raindrops + puddle ripples + soft distant lightning flash
            if ((t % 64U) == 10U || (t % 64U) == 12U) {
                g.fillRectA(0, 0, w, h, kPearl, 50);
                int lx = 248;
                for (int i = 0; i < 6; ++i) {
                    int nx = lx + ((i % 2 == 0) ? -9 : 11);
                    g.fillRect(std::min(lx, nx), 32 + i * 17, std::abs(nx - lx) + 2, 19, kPearl);
                    lx = nx;
                }
            }
            for (int i = 0; i < 44; ++i) {
                int rx = (static_cast<int>(i * 29 + t * 6)) % w;
                int ry = (static_cast<int>(i * 43 + t * 10)) % h;
                for (int k = 0; k < 7; ++k) g.pxA(rx - k / 2, ry + k, rgb565(192, 236, 248), 185);
            }
            for (int i = 0; i < 4; ++i) {
                int rpx = 104 + i * 54;
                int rw = 6 + static_cast<int>((t + i * 7) % 14U);
                g.strokeRoundRect(rpx - rw / 2, 208 + (i % 2) * 12, rw, 3, 1, kCyan, 125);
            }
        } else if (sceneId == 3) {
            // AUTUMN: swirling crimson, orange & gold falling leaves
            for (int i = 0; i < 20; ++i) {
                int sway = static_cast<int>(10.0f * std::sin(t * 0.14f + i * 1.1f));
                int lx = (static_cast<int>(i * 41 + t * 2.0f) + sway) % (w + 12) - 6;
                if (lx < -6) lx += w + 12;
                int ly = (static_cast<int>(i * 31 + t * (1 + i % 2))) % h;
                uint16_t lc = (i % 3 == 0) ? rgb565(228, 78, 38) : ((i % 2 == 0) ? rgb565(252, 162, 46) : rgb565(178, 52, 42));
                g.fillRoundRect(lx, ly, 6, 4, 2, lc, 230);
            }
        } else if (sceneId == 4) {
            // PRE-WINTER: drifting translucent cool mist bands + sparse falling breeze leaves
            for (int m = 0; m < 3; ++m) {
                int mx = (static_cast<int>(m * 118 + t * (0.9f + m * 0.3f))) % (w + 96) - 48;
                g.fillRoundRect(mx, 156 + m * 18, 128, 14, 7, kPearl, 62);
            }
            for (int i = 0; i < 8; ++i) {
                int lx = (static_cast<int>(i * 53 + t * 2.2f)) % w;
                int ly = (static_cast<int>(i * 37 + t * 1.4f)) % h;
                g.fillRoundRect(lx, ly, 5, 3, 1, rgb565(168, 132, 96), 200);
            }
        } else if (sceneId == 5) {
            // WINTER: gently falling snowflakes + sparkling shimmer
            for (int i = 0; i < 34; ++i) {
                int sx = (static_cast<int>(i * 31 + 6 * std::sin(t * 0.1f + i))) % w;
                int sy = (static_cast<int>(i * 23 + t * (1 + i % 2))) % h;
                g.fillCircle(sx, sy, (i % 5 == 0) ? 2 : 1, kPearl, 225);
            }
        } else if (sceneId == 6) {
            // MORNING: gentle sunrise glow pulse + drifting mist band
            uint8_t ga = static_cast<uint8_t>(26 + 18 * std::sin(t * 0.14f));
            g.fillCircle(62, 168, 36, rgb565(255, 224, 150), ga);
            int mx = (static_cast<int>(t * 0.9f)) % (w + 90) - 45;
            g.fillRoundRect(mx, 174, 136, 12, 6, kPearl, 58);
        } else if (sceneId == 7) {
            // AFTERNOON: subtle pulsing radial sunbeams
            uint8_t sa = static_cast<uint8_t>(20 + 16 * std::sin(t * 0.16f));
            for (int r = 0; r < 4; ++r) {
                g.fillRectA(124 + r * 22, 46, 7, 90, rgb565(255, 250, 200), sa);
            }
        } else if (sceneId == 8) {
            // EVENING: soaring dusk birds + warm horizon glow pulse
            uint8_t ea = static_cast<uint8_t>(24 + 18 * std::sin(t * 0.14f));
            g.fillCircle(262, 168, 32, rgb565(255, 168, 92), ea);
            for (int i = 0; i < 3; ++i) {
                int bx = (static_cast<int>(i * 92 + t * 2.1f)) % (w + 20) - 10;
                int by = 48 + i * 15 + static_cast<int>(4.0f * std::sin(t * 0.25f + i));
                g.px(bx - 3, by - 2, kMidnight); g.px(bx - 1, by - 1, kMidnight); g.px(bx, by, kMidnight);
                g.px(bx + 1, by - 1, kMidnight); g.px(bx + 3, by - 2, kMidnight);
            }
        } else if (sceneId == 9) {
            // NIGHT: twinkling stars + glowing fireflies over hills
            for (int i = 0; i < 16; ++i) {
                int sx = (i * 61 + 19) % w;
                int sy = (i * 31 + 11) % 120;
                uint8_t a = static_cast<uint8_t>(80 + 165 * (0.5f + 0.5f * std::sin(t * 0.3f + i * 1.4f)));
                g.fillCircle(sx, sy, 1, kPearl, a);
            }
            for (int i = 0; i < 10; ++i) {
                int fx = (static_cast<int>(i * 37 + 10 * std::sin(t * 0.16f + i))) % w;
                int fy = 172 + (i * 19) % 52;
                uint8_t a = static_cast<uint8_t>(110 + 140 * std::sin(t * 0.34f + i * 1.5f));
                g.fillCircle(fx, fy, 2, kAmber, a);
            }
        } else if (sceneId == 10) {
            // MIDNIGHT: denser twinkling stars + periodic diagonal shooting star!
            for (int i = 0; i < 24; ++i) {
                int sx = (i * 53 + 13) % w;
                int sy = (i * 29 + 9) % 150;
                uint8_t a = static_cast<uint8_t>(75 + 175 * (0.5f + 0.5f * std::sin(t * 0.32f + i * 1.3f)));
                g.fillCircle(sx, sy, (i % 7 == 0) ? 2 : 1, kPearl, a);
            }
            int shPhase = static_cast<int>(t % 36U);
            if (shPhase < 14) {
                int sx = 286 - shPhase * 16;
                int sy = 20 + shPhase * 6;
                for (int k = 0; k < 8; ++k) g.fillCircle(sx + k * 4, sy - k * 2, (k < 2) ? 2 : 1, kPearl, static_cast<uint8_t>(240 - k * 28));
            }
        }
    } else if (wp == Wallpaper::LANTERNS) {
        // Warm glowing paper sky lanterns rising over a reflective twilight lake
        for (int y = 0; y < h; ++y) {
            uint16_t bg = blend565(rgb565(14, 16, 48), rgb565(68, 36, 72), static_cast<uint8_t>((y * 255) / h));
            g.fillRect(0, y, w, 1, bg);
        }
        g.fillRect(0, 188, w, h - 188, rgb565(16, 22, 52));
        for (int i = 0; i < 12; ++i) {
            int lx = (i * 53 + 18 + static_cast<int>(6.0f * std::sin(t * 0.1f + i))) % (w - 20) + 10;
            int ly = 186 - (static_cast<int>(t * (1.2f + (i % 3) * 0.45f) + i * 27) % 210);
            int sz = (i % 3 == 0) ? 9 : 6;
            g.fillCircle(lx, ly, sz + 8, kAmber, 48);
            g.fillRoundRect(lx - sz / 2, ly - sz, sz, sz + 4, 2, rgb565(255, 198, 92));
            g.fillCircle(lx, ly - sz / 2, 2, kPearl, 210);
            if (ly > 90) g.fillRoundRect(lx - sz / 2, 192 + (186 - ly) / 3, sz, 2, 1, kAmber, 95);
        }
    } else if (wp == Wallpaper::BUBBLES) {
        // Translucent iridescent rising bubbles over a dreamy plum-teal gradient
        for (int y = 0; y < h; ++y) {
            uint16_t bg = blend565(rgb565(24, 16, 56), rgb565(20, 74, 98), static_cast<uint8_t>((y * 255) / h));
            g.fillRect(0, y, w, 1, bg);
        }
        for (int i = 0; i < 14; ++i) {
            int r = 7 + (i % 4) * 5;
            int bx = (i * 47 + 20 + static_cast<int>(9.0f * std::sin(t * 0.12f + i))) % (w - 16) + 8;
            int by = h + 16 - (static_cast<int>(t * (1.4f + (i % 3) * 0.5f) + i * 31) % (h + 36));
            uint16_t bc = (i % 3 == 0) ? kCyan : ((i % 2 == 0) ? kRose : kViolet);
            g.fillCircle(bx, by, r, bc, 42);
            g.strokeRoundRect(bx - r, by - r, r * 2, r * 2, r, bc, 185);
            g.fillCircle(bx - r / 3, by - r / 3, std::max(1, r / 4), kPearl, 220);
        }
    } else if (wp == Wallpaper::STARWARP) {
        // Smooth radial depth starfield matched to the user's chosen eye color!
        uint16_t wc = kCyan;
        switch (nasha::face_studio::getState().eyeColor) {
            case 1: wc = kMint; break;
            case 2: wc = kAmber; break;
            case 3: wc = kRose; break;
            case 4: wc = kViolet; break;
            default: wc = kCyan; break;
        }
        g.fillRect(0, 0, w, h, rgb565(6, 6, 18));
        for (int i = 0; i < 36; ++i) {
            float ang = i * 0.628318f + (i / 10) * 0.21f;
            float dist = static_cast<float>((static_cast<int>(t * 4) + i * 19) % 190);
            int sx = 160 + static_cast<int>(std::cos(ang) * dist);
            int sy = 120 + static_cast<int>(std::sin(ang) * dist * 0.78f);
            int px = 160 + static_cast<int>(std::cos(ang) * (dist + 7));
            int py = 120 + static_cast<int>(std::sin(ang) * (dist + 7) * 0.78f);
            uint16_t sc = (i % 4 == 0) ? wc : kPearl;
            g.fillCircle(sx, sy, (dist > 110) ? 2 : 1, sc, static_cast<uint8_t>(std::min(255, 80 + static_cast<int>(dist))));
            g.pxA(px, py, sc, 150);
        }
    }
}

// ============================================================
// Header & Footer
// ============================================================
static void formatTimeDate(char* timeBuf, size_t timeLen, char* dateBuf, size_t dateLen) {
    time_t now = 0; time(&now);
    if (now > 1700000000) {
        struct tm ti = {}; localtime_r(&now, &ti);
        int hr = ti.tm_hour % 12; if (hr == 0) hr = 12;
        snprintf(timeBuf, timeLen, "%d:%02d %s", hr, ti.tm_min, ti.tm_hour >= 12 ? "PM" : "AM");
        static const char* kD[7] = {"SUN","MON","TUE","WED","THU","FRI","SAT"};
        static const char* kM[12] = {"JAN","FEB","MAR","APR","MAY","JUN","JUL","AUG","SEP","OCT","NOV","DEC"};
        snprintf(dateBuf, dateLen, "%s, %s %d", kD[ti.tm_wday % 7], kM[ti.tm_mon % 12], ti.tm_mday);
    } else {
        snprintf(timeBuf, timeLen, "--:--"); snprintf(dateBuf, dateLen, "SYNCING...");
    }
}

static void drawHeader(const Gfx& g, const char* title, bool showBack, const RuntimeStatus& st) {
    g.fillRectA(0, 0, g.w, 32, kMidnight, 175);
    int tx = 10;
    if (showBack) { g.text(10, 9, "<", kCyan, 2, 20); tx = 28; }
    g.text(tx, 11, title, kPearl, 1, 155);
    char tb[20], db[24]; formatTimeDate(tb, sizeof(tb), db, sizeof(db));
    int tw = static_cast<int>(std::strlen(tb)) * 6;
    g.wifi(g.w - tw - 34, 10, st.wifiConnected, nasha::wifi::getRssi(), st.relayConnected);
    g.text(g.w - tw - 10, 11, tb, kPearl, 1, tw + 4);
}

static void drawFooter(const Gfx& g, const RuntimeStatus& st, const char* rightText, uint8_t pageIdx, uint8_t pageCount) {
    if (s_screen != Screen::HOME) {
        g.fillRectA(0, 208, g.w, 32, kMidnight, 185);
    }
    g.strokeRoundRect(10, 219, 18, 10, 2, kLavender, 210);
    g.fillRect(28, 222, 2, 4, kLavender);
    const auto& ph = nasha::hub::getPhoneInfo();
    if (ph.valid && ph.batteryPct >= 0) {
        char batt[16];
        snprintf(batt, sizeof(batt), "%d%%", ph.batteryPct);
        g.text(35, 221, batt, kMidnight, 1, 44);
        g.text(34, 220, batt, kMint, 1, 44);
    }

    if (pageCount > 1) {
        int startX = 128 - (pageCount * 5);
        for (uint8_t i = 0; i < pageCount; ++i) g.fillCircle(startX + i * 10, 224, (i == pageIdx) ? 3 : 2, (i == pageIdx) ? kCyan : kLavender, 220);
    }
    g.homeIcon(160, 224, s_screen == Screen::HOME);
    const char* rt = rightText ? rightText : "";
    if (rt[0]) {
        int rw = static_cast<int>(std::strlen(rt)) * 6;
        g.text(g.w - rw - 10, 220, rt, st.micMuted ? kAmber : kCyan, 1, 96);
    }
}

// ============================================================
// Screen Renderers (All 15 Live!)
// ============================================================
static uint16_t getCustomEyeColor(FaceExpr /*expr*/) {
    // Always keep the user's chosen eye color locked & synced across IDLE, LISTENING, THINKING & SPEAKING
    const auto& fs = nasha::face_studio::getState();
    switch (fs.eyeColor) {
        case 1: return kMint;
        case 2: return kAmber;
        case 3: return kRose;
        case 4: return kViolet;
        default: return kCyan;
    }
}

static void drawCustomEyes(const Gfx& g, int cx, int eyeY, int eyeW, int eyeH, uint16_t eyeCol, uint8_t style, bool blush) {
    if (blush) {
        g.fillRoundRect(cx - eyeW - 52, eyeY + eyeH / 2 + 1, 22, 10, 5, kRose, 130);
        g.fillRoundRect(cx + eyeW + 30, eyeY + eyeH / 2 + 1, 22, 10, 5, kRose, 130);
    }
    const int lx = cx - eyeW - 18;
    const int rx = cx + 18;
    if (style == 2 && eyeH >= 14) {
        int sz = std::max(6, eyeW / 5);
        for (int r = 0; r < 4; ++r) {
            for (int c = 0; c < 4; ++c) {
                if ((r == 0 && (c == 0 || c == 3)) || (r == 3 && (c == 0 || c == 3))) continue;
                int dy = eyeY - (2 * sz) + r * sz;
                g.fillRect(lx + 6 + c * sz, dy, sz - 1, sz - 1, eyeCol);
                g.fillRect(rx + 6 + c * sz, dy, sz - 1, sz - 1, eyeCol);
            }
        }
        return;
    }
    if (style == 3) {
        int vh = std::max(6, (eyeH * 3) / 5);
        g.fillRoundRect(lx - 4, eyeY - vh / 2 - 3, eyeW + 8, vh + 6, vh / 2 + 2, eyeCol, 65);
        g.fillRoundRect(rx - 4, eyeY - vh / 2 - 3, eyeW + 8, vh + 6, vh / 2 + 2, eyeCol, 65);
        g.fillRoundRect(lx, eyeY - vh / 2, eyeW, vh, vh / 2, eyeCol);
        g.fillRoundRect(rx, eyeY - vh / 2, eyeW, vh, vh / 2, eyeCol);
        g.fillRectA(lx + 8, eyeY - vh / 4, eyeW - 16, 2, kPearl, 180);
        g.fillRectA(rx + 8, eyeY - vh / 4, eyeW - 16, 2, kPearl, 180);
        return;
    }
    int rad = (eyeH < 16) ? 3 : ((style == 1) ? (eyeW / 2) : 16);
    g.fillRoundRect(lx - 4, eyeY - eyeH / 2 - 4, eyeW + 8, eyeH + 8, rad + 2, eyeCol, 60);
    g.fillRoundRect(rx - 4, eyeY - eyeH / 2 - 4, eyeW + 8, eyeH + 8, rad + 2, eyeCol, 60);
    g.fillRoundRect(lx, eyeY - eyeH / 2, eyeW, eyeH, rad, eyeCol);
    g.fillRoundRect(rx, eyeY - eyeH / 2, eyeW, eyeH, rad, eyeCol);
    if (eyeH >= 24) {
        if (style == 1) {
            g.fillCircle(lx + eyeW / 2 - 6, eyeY - eyeH / 4, std::max(4, eyeW / 8), kPearl, 240);
            g.fillCircle(rx + eyeW / 2 - 6, eyeY - eyeH / 4, std::max(4, eyeW / 8), kPearl, 240);
            g.fillCircle(lx + eyeW / 2 + 7, eyeY + eyeH / 5, std::max(2, eyeW / 14), kPearl, 210);
            g.fillCircle(rx + eyeW / 2 + 7, eyeY + eyeH / 5, std::max(2, eyeW / 14), kPearl, 210);
            g.fillRoundRect(lx - 2, eyeY - eyeH / 2 - 2, eyeW + 4, 4, 2, kMidnight, 180);
            g.fillRoundRect(rx - 2, eyeY - eyeH / 2 - 2, eyeW + 4, 4, 2, kMidnight, 180);
        } else {
            g.fillCircle(lx + 16, eyeY - 12, std::max(3, eyeW / 9), kPearl, 220);
            g.fillCircle(rx + 16, eyeY - 12, std::max(3, eyeW / 9), kPearl, 220);
        }
    }
}

static uint16_t mix565(uint16_t a, uint16_t b, uint8_t t) {
    int ar = (a >> 11) & 31, ag = (a >> 5) & 63, ab = a & 31;
    int br = (b >> 11) & 31, bg = (b >> 5) & 63, bb = b & 31;
    int rr = ar + ((br - ar) * t) / 255;
    int rg = ag + ((bg - ag) * t) / 255;
    int rb = ab + ((bb - ab) * t) / 255;
    return static_cast<uint16_t>((rr << 11) | (rg << 5) | rb);
}

static void fillStar4(const Gfx& g, int cx, int cy, int rx, int ry, uint16_t col, uint8_t a = 255) {
    if (rx <= 0 || ry <= 0) return;
    float irx = 1.0f / static_cast<float>(rx);
    float iry = 1.0f / static_cast<float>(ry);
    for (int dy = -ry; dy <= ry; ++dy) {
        float sv = std::sqrt(std::fabs(static_cast<float>(dy)) * iry);
        for (int dx = -rx; dx <= rx; ++dx) {
            float su = std::sqrt(std::fabs(static_cast<float>(dx)) * irx);
            if (su + sv <= 1.06f) {
                if (a == 255) g.px(cx + dx, cy + dy, col);
                else g.pxA(cx + dx, cy + dy, col, a);
            }
        }
    }
}

static void fillHeart(const Gfx& g, int cx, int cy, int size, uint16_t col, uint8_t a = 255) {
    if (size <= 2) return;
    float sc = static_cast<float>(size) * 0.80f;
    int span = size + 4;
    for (int dy = -span; dy <= span; ++dy) {
        float y = -static_cast<float>(dy) / sc + 0.14f;
        float y2 = y * y;
        float y3 = y2 * y;
        for (int dx = -span; dx <= span; ++dx) {
            float x = static_cast<float>(dx) / sc;
            float x2 = x * x;
            float q = x2 + y2 - 1.0f;
            if (q * q * q - x2 * y3 <= 0.0f) {
                if (a == 255) g.px(cx + dx, cy + dy, col);
                else g.pxA(cx + dx, cy + dy, col, a);
            }
        }
    }
}

static void fillTeardrop(const Gfx& g, int cx, int cy, int s, uint16_t col, uint8_t a = 230) {
    for (int dy = -s; dy <= s; ++dy) {
        float t = static_cast<float>(dy + s) / static_cast<float>(2 * s); // 0=top tip, 1=bottom
        float hw = (t < 0.65f) ? (static_cast<float>(s) * 0.62f * (t / 0.65f))
                               : (static_cast<float>(s) * 0.62f * std::sqrt(std::max(0.0f, 1.0f - ((t - 0.65f) / 0.35f) * ((t - 0.65f) / 0.35f))));
        int ihw = static_cast<int>(hw + 0.5f);
        for (int dx = -ihw; dx <= ihw; ++dx) {
            g.pxA(cx + dx, cy + dy, col, a);
        }
    }
}

static void drawThickArc(const Gfx& g, int cx, int cy, int rx, int ry, int thick, bool archUp, uint16_t col, uint16_t glowCol, uint8_t glowA = 65) {
    if (rx <= 1 || ry <= 1) return;
    int prevX = cx - rx, prevY = cy;
    bool first = true;
    for (int dx = -rx; dx <= rx; ++dx) {
        float nx = static_cast<float>(dx) / static_cast<float>(rx);
        int dy = static_cast<int>(std::round(static_cast<float>(ry) * std::sqrt(std::max(0.0f, 1.0f - nx * nx))));
        int px = cx + dx;
        int py = archUp ? (cy - dy) : (cy + dy);
        if (!first) {
            // Fill small vertical gap on steep arc ends so curve is solid & silky-smooth
            int y0 = std::min(prevY, py), y1 = std::max(prevY, py);
            for (int y = y0; y <= y1; ++y) {
                if (glowA > 0) g.fillCircle(px, y, thick + 3, glowCol, glowA);
                g.fillCircle(px, y, thick, col);
            }
            (void)prevX;
        } else {
            if (glowA > 0) g.fillCircle(px, py, thick + 3, glowCol, glowA);
            g.fillCircle(px, py, thick, col);
            first = false;
        }
        prevX = px; prevY = py;
    }
}

static void drawClippedEye(const Gfx& g, int ecX, int ecY, int rx, int ry, float lidSlope, float lidShiftY,
                           uint16_t fillCol, uint16_t rimCol, bool outlineOnly, int rimPx = 3) {
    float irx2 = 1.0f / static_cast<float>(rx * rx);
    float iry2 = 1.0f / static_cast<float>(ry * ry);
    float frx = static_cast<float>(rx);
    // Soft outer halo first (follows exact clipped silhouette, zero black boxes!)
    for (int dy = -ry - 3; dy <= ry + 3; ++dy) {
        for (int dx = -rx - 3; dx <= rx + 3; ++dx) {
            float lidY = lidShiftY + lidSlope * (static_cast<float>(dx) / frx);
            if (static_cast<float>(dy) < lidY - 3.0f) continue;
            float nd = (dx * dx) / static_cast<float>((rx + 3) * (rx + 3)) + (dy * dy) / static_cast<float>((ry + 3) * (ry + 3));
            if (nd <= 1.0f) g.pxA(ecX + dx, ecY + dy, rimCol, 52);
        }
    }
    // Solid silhouette clipped cleanly at the angled eyelid line
    float rimThresh = 1.0f - static_cast<float>(rimPx * 2) / static_cast<float>(std::min(rx, ry));
    for (int dy = -ry; dy <= ry; ++dy) {
        for (int dx = -rx; dx <= rx; ++dx) {
            float lidY = lidShiftY + lidSlope * (static_cast<float>(dx) / frx);
            float aboveLid = static_cast<float>(dy) - lidY;
            if (aboveLid < 0.0f) continue;
            float nd = dx * dx * irx2 + dy * dy * iry2;
            if (nd > 1.0f) continue;
            bool onRim = (nd >= rimThresh) || (aboveLid <= static_cast<float>(rimPx));
            if (onRim) g.px(ecX + dx, ecY + dy, rimCol);
            else if (!outlineOnly) g.px(ecX + dx, ecY + dy, fillCol);
        }
    }
}

static void drawHomeDashboard(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, (st.tick * s_cfg.speedPct) / 100U, s_cfg.loopAnim);
    if (s_cfg.visorHalo) {
        g.fillRoundRect(34, 52, 252, 134, 34, kMidnight, 135);
        g.strokeRoundRect(34, 52, 252, 134, 34, kLavender, 80);
    }
    char tb[20], db[24]; formatTimeDate(tb, sizeof(tb), db, sizeof(db));
    // Edge-to-edge wallpaper: NO dark top bar! Subtle 1px drop shadow keeps floating text crisp on bright skies.
    g.text(13, 9, st.botName, kMidnight, 1, 100);
    g.text(12, 8, st.botName, kPearl, 1, 100);
    if (s_cfg.wallpaper == Wallpaper::SD_GIF) {
        g.text(69, 9, "GIF", kMidnight, 1, 30);
        g.text(68, 8, "GIF", kRose, 1, 30);
    }
    g.text(13, 21, db, kMidnight, 1, 120);
    g.text(12, 20, db, kLavender, 1, 120);
    int tw = static_cast<int>(std::strlen(tb)) * 12;
    // Dynamic spacing so Wi-Fi + '!' never overlaps 4-digit or 5-digit clock times!
    g.wifi(g.w - tw - 36, 12, st.wifiConnected, nasha::wifi::getRssi(), st.relayConnected);
    g.text(g.w - tw - 9, 11, tb, kMidnight, 2, tw + 6);
    g.text(g.w - tw - 10, 10, tb, kPearl, 2, tw + 6);

    const auto& fs = nasha::face_studio::getState();
    const int cx = 160 + st.driftX, eyeY = 104, eyeW = 54;
    const bool reactionOn = hasActiveReaction() && (st.expr == FaceExpr::IDLE || s_reactionExpr == FaceExpr::SLEEPING);
    const FaceExpr drawExpr = reactionOn ? s_reactionExpr : st.expr;
    int eyeH = (st.blink == 2) ? 6 : (st.blink == 1 ? 24 : 52);
    if (drawExpr == FaceExpr::SLEEPY) eyeH = 12;

    // Always follow the user's Face Studio eye color across every expression!
    const uint16_t eyeCol    = getCustomEyeColor(drawExpr);
    const uint16_t eyeBright = mix565(eyeCol, kPearl, 145);
    const uint16_t eyeCore   = mix565(eyeCol, kPearl, 205);
    const uint16_t eyeDeep   = mix565(eyeCol, kMidnight, 195);
    const uint16_t cheekCol  = kRose;
    const uint16_t cheekLine = mix565(kRose, kPearl, 150);

    const int lx = cx - eyeW - 18, rx = cx + 18;
    const int lcx = lx + eyeW / 2, rcx = rx + eyeW / 2;

    if (drawExpr == FaceExpr::HAPPY) {
        // img-4 panel 1: silky glowing upward crescent arcs, soft blush ovals, happy smile
        drawThickArc(g, lcx, eyeY + 12, 24, 18, 4, true, eyeCol, eyeCol, 60);
        drawThickArc(g, rcx, eyeY + 12, 24, 18, 4, true, eyeCol, eyeCol, 60);
        drawThickArc(g, lcx, eyeY + 11, 22, 16, 1, true, eyeBright, eyeCol, 0);
        drawThickArc(g, rcx, eyeY + 11, 22, 16, 1, true, eyeBright, eyeCol, 0);
        g.fillRoundRect(lcx - 32, eyeY + 24, 26, 11, 5, cheekCol, 155);
        g.fillRoundRect(rcx + 6, eyeY + 24, 26, 11, 5, cheekCol, 155);
        drawThickArc(g, cx, 148, 16, 11, 2, false, eyeCol, eyeCol, 55);
    } else if (drawExpr == FaceExpr::BLUSH) {
        // img-4 panel 2: shy tilted-top luminous rounded eyes (zero black bars!), blush stripes, tiny heart
        drawClippedEye(g, lcx, eyeY + 4, 24, 23, -6.5f, -15.0f, eyeBright, eyeCol, false, 2);
        drawClippedEye(g, rcx, eyeY + 4, 24, 23,  6.5f, -15.0f, eyeBright, eyeCol, false, 2);
        g.fillCircle(lcx - 7, eyeY - 3, 4, kPearl, 225);
        g.fillCircle(rcx - 7, eyeY - 3, 4, kPearl, 225);
        g.fillRoundRect(lcx - 34, eyeY + 25, 30, 12, 6, cheekCol, 175);
        g.fillRoundRect(rcx + 4, eyeY + 25, 30, 12, 6, cheekCol, 175);
        for (int k = 0; k < 3; ++k) {
            g.drawLineA(lcx - 27 + k * 8, eyeY + 28, lcx - 31 + k * 8, eyeY + 34, cheekLine, 210);
            g.drawLineA(rcx + 11 + k * 8, eyeY + 28, rcx + 7 + k * 8, eyeY + 34, cheekLine, 210);
        }
        int hy = 68 - static_cast<int>(st.tick % 16);
        fillHeart(g, rcx + 38, hy, 9, cheekCol, 220);
        fillHeart(g, rcx + 38, hy, 9, cheekLine, 70);
        drawThickArc(g, cx, 149, 11, 7, 2, false, eyeCol, eyeCol, 45);
    } else if (drawExpr == FaceExpr::EXCITED) {
        // img-4 panel 3: glowing oval eyes with tapered 4-point sparkle stars (✦) + D-shaped open mouth
        for (int ex : {lcx, rcx}) {
            g.fillCircle(ex, eyeY, 29, eyeCol, 55);
            g.fillCircle(ex, eyeY, 26, eyeCol);
            g.fillCircle(ex, eyeY, 22, eyeDeep);
            int sp = 18 + static_cast<int>(2.0f * std::sin(st.tick * 0.55f));
            fillStar4(g, ex, eyeY, sp, sp, eyeBright, 255);
            fillStar4(g, ex, eyeY, sp / 2 + 2, sp / 2 + 2, kPearl, 240);
            g.fillCircle(ex + 9, eyeY - 9, 2, kPearl, 210);
        }
        // Twinkling ambient 4-point sparkle stars around face
        int tw1 = 7 + static_cast<int>(2.0f * std::sin(st.tick * 0.45f));
        int tw2 = 6 + static_cast<int>(2.0f * std::cos(st.tick * 0.5f));
        fillStar4(g, cx - 86, 76, tw1, tw1 + 2, eyeBright, 230);
        fillStar4(g, cx + 88, 66, tw2 + 2, tw2 + 3, eyeBright, 235);
        fillStar4(g, cx - 80, 146, tw2, tw2, eyeCol, 210);
        fillStar4(g, cx + 82, 138, tw1 - 1, tw1, eyeCol, 215);
        // Cute open D-shaped happy mouth
        for (int dy = 0; dy <= 17; ++dy) {
            float ny = static_cast<float>(dy) / 17.0f;
            int hw = static_cast<int>(16.0f * std::sqrt(std::max(0.0f, 1.0f - ny * ny)));
            if (dy <= 2 || dy >= 15) g.fillRect(cx - hw, 147 + dy, hw * 2 + 1, 1, eyeCol);
            else {
                g.fillRect(cx - hw, 147 + dy, 3, 1, eyeCol);
                g.fillRect(cx + hw - 2, 147 + dy, 3, 1, eyeCol);
                if (hw > 3) g.fillRect(cx - hw + 3, 147 + dy, (hw - 3) * 2 + 1, 1, eyeDeep);
            }
        }
    } else if (drawExpr == FaceExpr::ANGRY) {
        // img-4 panel 4: scanline-clipped fierce eyes (ZERO black cut-out bars!), glowing brows, anger vein & zigzag mouth
        drawClippedEye(g, lcx, eyeY + 6, 25, 22, 10.5f, -10.0f, eyeDeep, eyeCol, false, 3);
        drawClippedEye(g, rcx, eyeY + 6, 25, 22, -10.5f, -10.0f, eyeDeep, eyeCol, false, 3);
        // Fierce round pupils tucked cleanly under angled lid
        g.fillCircle(lcx + 3, eyeY + 5, 7, eyeBright, 240);
        g.fillCircle(rcx - 3, eyeY + 5, 7, eyeBright, 240);
        g.fillCircle(lcx + 1, eyeY + 3, 2, kPearl, 220);
        g.fillCircle(rcx - 5, eyeY + 3, 2, kPearl, 220);
        // Glowing angled eyebrow lines (\ /)
        for (int t = -1; t <= 1; ++t) {
            g.drawLineA(lcx - 24, eyeY - 22 + t, lcx + 22, eyeY - 4 + t, eyeCol, 245);
            g.drawLineA(rcx + 24, eyeY - 22 + t, rcx - 22, eyeY - 4 + t, eyeCol, 245);
        }
        // Pulsing 4-corner anime anger vein symbol
        int vx = cx + 88, vy = 62, p = (st.tick % 6 < 3) ? 1 : 0;
        drawThickArc(g, vx - 7 - p, vy - 7 - p, 6, 6, 1, false, eyeCol, eyeCol, 40);
        drawThickArc(g, vx + 7 + p, vy - 7 - p, 6, 6, 1, false, eyeCol, eyeCol, 40);
        drawThickArc(g, vx - 7 - p, vy + 7 + p, 6, 6, 1, true, eyeCol, eyeCol, 40);
        drawThickArc(g, vx + 7 + p, vy + 7 + p, 6, 6, 1, true, eyeCol, eyeCol, 40);
        // Crisp zigzag mouth (\/\/\)
        for (int i = 0; i < 4; ++i) {
            int x0 = cx - 20 + i * 10, y0 = 154 + (i % 2) * 7;
            int x1 = cx - 10 + i * 10, y1 = 154 + ((i + 1) % 2) * 7;
            for (int t = -1; t <= 1; ++t) g.drawLineA(x0, y0 + t, x1, y1 + t, eyeCol, 245);
        }
    } else if (drawExpr == FaceExpr::CRY) {
        // img-4 panel 5: scanline-clipped sad eyes, sad brows, glossy tear streams, falling teardrops & wobbly frown
        drawClippedEye(g, lcx, eyeY + 4, 24, 22, -9.0f, -11.0f, eyeDeep, eyeCol, false, 3);
        drawClippedEye(g, rcx, eyeY + 4, 24, 22,  9.0f, -11.0f, eyeDeep, eyeCol, false, 3);
        // Big shimmering teary highlights inside eyes
        g.fillCircle(lcx - 6, eyeY + 2, 7, eyeBright, 240);
        g.fillCircle(rcx + 6, eyeY + 2, 7, eyeBright, 240);
        g.fillCircle(lcx + 8, eyeY + 12, 3, kPearl, 225);
        g.fillCircle(rcx - 8, eyeY + 12, 3, kPearl, 225);
        // Sad eyebrow arcs (/ \)
        for (int t = -1; t <= 1; ++t) {
            g.drawLineA(lcx - 22, eyeY - 12 + t, lcx + 18, eyeY - 24 + t, eyeCol, 235);
            g.drawLineA(rcx + 22, eyeY - 12 + t, rcx - 18, eyeY - 24 + t, eyeCol, 235);
        }
        // Wavy flowing tear streams curving down from outer corners
        for (int row = 0; row < 48; ++row) {
            int sway = static_cast<int>(3.0f * std::sin((row + st.tick * 3) * 0.22f));
            int w = 4 + (row / 16);
            g.fillRoundRect(lcx - 16 - (row / 10) + sway, eyeY + 20 + row, w * 2, 3, 2, eyeBright, 175);
            g.fillRoundRect(rcx + 10 + (row / 10) - sway, eyeY + 20 + row, w * 2, 3, 2, eyeBright, 175);
        }
        // Falling teardrop droplets
        int d1 = static_cast<int>((st.tick * 2) % 60);
        int d2 = static_cast<int>((st.tick * 2 + 28) % 60);
        fillTeardrop(g, cx - 90, 62 + d1, 5, eyeBright, 215);
        fillTeardrop(g, cx + 92, 58 + d2, 5, eyeBright, 215);
        // Wobbly frown mouth
        drawThickArc(g, cx, 162, 16, 8, 2, true, eyeCol, eyeCol, 55);
    } else if (drawExpr == FaceExpr::SLEEPING) {
        // img-4 panel 6: peaceful downward closed-eye arcs, gentle breathing smile, floating Z / z
        int by = static_cast<int>(2.0f * std::sin(st.tick * 0.12f));
        drawThickArc(g, lcx, eyeY + by + 2, 23, 12, 3, false, eyeCol, eyeCol, 55);
        drawThickArc(g, rcx, eyeY + by + 2, 23, 12, 3, false, eyeCol, eyeCol, 55);
        int zy = 76 - static_cast<int>(st.tick % 22);
        g.text(cx + 75, zy + 1, "Z", kMidnight, 2, 20);
        g.text(cx + 74, zy, "Z", eyeBright, 2, 20);
        g.text(cx + 95, zy - 11, "z", kMidnight, 1, 14);
        g.text(cx + 94, zy - 12, "z", eyeCore, 1, 14);
        drawThickArc(g, cx, 150 + by, 10, 6, 2, false, eyeCol, eyeCol, 45);
    } else if (drawExpr == FaceExpr::SURPRISED) {
        // img-4 panel 7: crisp tall glowing oval eyes, vertical oval dark pupils, hollow O mouth, bouncing '!'
        for (int ex : {lcx, rcx}) {
            // Soft outer aura
            for (int dy = -32; dy <= 32; ++dy) {
                float ny = static_cast<float>(dy) / 32.0f;
                int hw = static_cast<int>(26.0f * std::sqrt(std::max(0.0f, 1.0f - ny * ny)));
                g.fillRectA(ex - hw, eyeY + dy, hw * 2 + 1, 1, eyeCol, 55);
            }
            // Crisp eye body in eyeBright with eyeCol outline
            for (int dy = -28; dy <= 28; ++dy) {
                float ny = static_cast<float>(dy) / 28.0f;
                int hw = static_cast<int>(22.0f * std::sqrt(std::max(0.0f, 1.0f - ny * ny)));
                g.fillRect(ex - hw, eyeY + dy, hw * 2 + 1, 1, (std::abs(dy) >= 25) ? eyeCol : eyeBright);
                if (hw > 2 && std::abs(dy) < 25) {
                    g.fillRect(ex - hw, eyeY + dy, 3, 1, eyeCol);
                    g.fillRect(ex + hw - 2, eyeY + dy, 3, 1, eyeCol);
                }
            }
            // Centered vertical oval dark pupil + crisp specular dot
            for (int dy = -10; dy <= 10; ++dy) {
                float ny = static_cast<float>(dy) / 10.0f;
                int hw = static_cast<int>(7.0f * std::sqrt(std::max(0.0f, 1.0f - ny * ny)));
                g.fillRect(ex - hw, eyeY + dy, hw * 2 + 1, 1, eyeDeep);
            }
            g.fillCircle(ex - 3, eyeY - 4, 2, kPearl, 240);
        }
        // Bouncing bold '!' badge
        int py = static_cast<int>(3.0f * std::sin(st.tick * 0.65f));
        g.fillRoundRect(cx + 87, 56 + py, 8, 22, 4, kMidnight, 110);
        g.fillRoundRect(cx + 86, 55 + py, 8, 22, 4, eyeBright);
        g.fillCircle(cx + 90, 86 + py, 4, kMidnight, 110);
        g.fillCircle(cx + 89, 85 + py, 4, eyeBright);
        // Hollow vertically-oval 'O' mouth
        for (int dy = -10; dy <= 10; ++dy) {
            float ny = static_cast<float>(dy) / 10.0f;
            int hw = static_cast<int>(8.0f * std::sqrt(std::max(0.0f, 1.0f - ny * ny)));
            if (std::abs(dy) >= 8) g.fillRect(cx - hw, 156 + dy, hw * 2 + 1, 1, eyeCol);
            else {
                g.fillRect(cx - hw, 156 + dy, 3, 1, eyeCol);
                g.fillRect(cx + hw - 2, 156 + dy, 3, 1, eyeCol);
                if (hw > 3) g.fillRect(cx - hw + 3, 156 + dy, (hw - 3) * 2 + 1, 1, eyeDeep);
            }
        }
    } else if (drawExpr == FaceExpr::LOVE) {
        // img-4 panel 8: smooth plump parametric heart eyes in active eyeCol, cat-smile ω, floating mini hearts
        int pulse = (st.tick % 8 < 4) ? 2 : 0;
        for (int ex : {lcx, rcx}) {
            fillHeart(g, ex, eyeY + 2, 27 + pulse, eyeCol, 60);
            fillHeart(g, ex, eyeY + 2, 23 + pulse, eyeCol, 255);
            g.fillCircle(ex - 9, eyeY - 7, 4, eyeBright, 220);
            g.fillCircle(ex - 11, eyeY - 9, 2, kPearl, 220);
        }
        g.fillRoundRect(lcx - 32, eyeY + 26, 26, 11, 5, cheekCol, 155);
        g.fillRoundRect(rcx + 6, eyeY + 26, 26, 11, 5, cheekCol, 155);
        int hy1 = 68 - static_cast<int>(st.tick % 18);
        int hy2 = 76 - static_cast<int>((st.tick + 9) % 18);
        fillHeart(g, cx - 88, hy1, 8, eyeCol, 220);
        fillHeart(g, cx + 88, hy2, 7, eyeBright, 215);
        if (s_reactionShowXp) {
            g.card(244, 42, 66, 20, 8, true);
            g.textC(277, 48, "+10 XP", kMint, 1, 58);
        }
        // Cute cat-smile (ω) mouth matching img-4 panel 8
        drawThickArc(g, cx - 8, 150, 8, 7, 2, false, eyeCol, eyeCol, 45);
        drawThickArc(g, cx + 8, 150, 8, 7, 2, false, eyeCol, eyeCol, 45);
    } else if (drawExpr == FaceExpr::WINK) {
        // Playful wink: left smooth arc + right eye matching active Face Studio style in eyeCol
        drawThickArc(g, lcx, eyeY + 10, 22, 16, 4, true, eyeCol, eyeCol, 60);
        g.fillRoundRect(rx - 4, eyeY - 26 - 4, eyeW + 8, 52 + 8, 18, eyeCol, 60);
        g.fillRoundRect(rx, eyeY - 26, eyeW, 52, (fs.eyeStyle == 1) ? (eyeW / 2) : 16, eyeCol);
        g.fillCircle(rx + 16, eyeY - 12, std::max(3, eyeW / 9), kPearl, 220);
        drawThickArc(g, cx + 3, 148, 14, 10, 2, false, eyeCol, eyeCol, 50);
    } else {
        drawCustomEyes(g, cx, eyeY, eyeW, eyeH, eyeCol, fs.eyeStyle, fs.blushOn);
        if (drawExpr == FaceExpr::SPEAKING) {
            for (int i = 0; i < 7; ++i) { int bh = 5 + static_cast<int>(16.0f * (0.5f + 0.5f * std::sin(st.tick * 0.7f + i * 1.1f))); g.fillRoundRect(132 + i * 9, 160 - bh / 2, 5, bh, 2, eyeCol); }
        } else if (drawExpr == FaceExpr::LISTENING) {
            int r = 10 + static_cast<int>(4.0f * std::sin(st.tick * 0.45f)); g.fillRoundRect(160 - r, 152, r * 2, 12, 6, eyeCol);
        } else if (drawExpr == FaceExpr::THINKING) {
            for (int i = 0; i < 3; ++i) g.fillCircle(146 + i * 14, 158, 4, kAmber, ((st.tick / 3) % 3 == static_cast<uint32_t>(i)) ? 255 : 90);
        } else {
            for (int i = -14; i <= 14; ++i) g.fillCircle(160 + i, 158 - (i * i) / 28, 2, eyeCol, 230);
        }
    }

    const char* activeCap = reactionOn && s_reactionCaption[0] ? s_reactionCaption : st.caption;
    if (activeCap && activeCap[0] && drawExpr != FaceExpr::IDLE) {
        g.textC(161, 179, activeCap, kMidnight, 1, 280);
        g.textC(160, 178, activeCap, kPearl, 1, 280);
    }

    if (s_reactionStripOpen) {
        g.fillRoundRect(4, 180, 312, 24, 8, kMidnight, 215);
        static const char* kShort[8] = {"HPY","BLU","EXC","ANG","CRY","SLP","LUV","WNK"};
        for (int i = 0; i < 8; ++i) {
            int bx = 6 + i * 38;
            bool sel = (reactionOn &&
                        ((i == 0 && drawExpr == FaceExpr::HAPPY) || (i == 1 && drawExpr == FaceExpr::BLUSH) ||
                         (i == 2 && drawExpr == FaceExpr::EXCITED) || (i == 3 && drawExpr == FaceExpr::ANGRY) ||
                         (i == 4 && drawExpr == FaceExpr::CRY) || (i == 5 && drawExpr == FaceExpr::SLEEPING) ||
                         (i == 6 && drawExpr == FaceExpr::LOVE) || (i == 7 && drawExpr == FaceExpr::WINK)));
            g.fillRoundRect(bx, 183, 35, 18, 6, sel ? eyeCol : kPlumGlass, sel ? 220 : 185);
            g.textC(bx + 17, 188, kShort[i], sel ? kMidnight : kPearl, 1, 32);
        }
    }
    drawFooter(g, st, "", 0, 0);
    // Tiny unobtrusive smiley pill in bottom-right (keeps battery icon completely clear!)
    g.fillRoundRect(286, 212, 24, 22, 7, s_reactionStripOpen ? eyeCol : kPlumGlass, 210);
    g.strokeRoundRect(291, 216, 14, 14, 7, s_reactionStripOpen ? kMidnight : kPearl, 220);
    g.fillCircle(295, 221, 1, s_reactionStripOpen ? kMidnight : kPearl);
    g.fillCircle(301, 221, 1, s_reactionStripOpen ? kMidnight : kPearl);
    g.drawLineA(295, 225, 301, 225, s_reactionStripOpen ? kMidnight : kPearl, 220);
}

static void drawMenuIcon(const Gfx& g, int cx, int cy, int idx) {
    switch (idx) {
        case 0: // Face Studio — cute robot head w/ antenna & glowing cyan eyes
            g.fillRect(cx - 1, cy - 17, 2, 6, kLavender);
            g.fillCircle(cx, cy - 18, 2, kCyan);
            g.fillRoundRect(cx - 14, cy - 10, 28, 22, 6, kPearl);
            g.fillRoundRect(cx - 11, cy - 7, 22, 16, 4, kMidnight);
            g.fillRoundRect(cx - 8, cy - 3, 6, 6, 2, kCyan);
            g.fillRoundRect(cx + 2, cy - 3, 6, 6, 2, kCyan);
            g.fillRect(cx - 4, cy + 5, 8, 2, kRose);
            break;
        case 1: // Arcade — colorful gamepad controller
            g.fillRoundRect(cx - 16, cy - 9, 32, 18, 7, kViolet);
            g.fillCircle(cx - 10, cy + 2, 7, kViolet);
            g.fillCircle(cx + 10, cy + 2, 7, kViolet);
            g.fillRect(cx - 12, cy - 2, 8, 3, kPearl);
            g.fillRect(cx - 9, cy - 5, 3, 9, kPearl);
            g.fillCircle(cx + 7, cy - 3, 2, kCyan);
            g.fillCircle(cx + 11, cy + 1, 2, kRose);
            g.fillCircle(cx + 7, cy + 4, 2, kMint);
            break;
        case 2: // Media Centre — stacked photo & play card
            g.fillRoundRect(cx - 14, cy - 11, 24, 18, 4, kViolet);
            g.fillRoundRect(cx - 10, cy - 7, 24, 18, 4, kCyan);
            g.fillRoundRect(cx - 8, cy - 5, 20, 14, 3, kMidnight);
            for (int i = 0; i < 6; ++i) g.fillRect(cx - 1 + i, cy - 1 + i / 2, 1, 7 - i, kPearl);
            break;
        case 3: // Planner — calendar page w/ colored header
            g.fillRoundRect(cx - 12, cy - 11, 24, 24, 4, kPearl);
            g.fillRoundRect(cx - 12, cy - 11, 24, 8, 3, kMint);
            g.fillRect(cx - 7, cy - 14, 3, 5, kLavender);
            g.fillRect(cx + 4, cy - 14, 3, 5, kLavender);
            for (int r = 0; r < 2; ++r) for (int c = 0; c < 3; ++c)
                g.fillRect(cx - 8 + c * 6, cy + r * 5, 4, 3, (r == 0 && c == 1) ? kCyan : kPlumGlass);
            break;
        case 4: // Device Centre — microchip CPU die w/ pins
            for (int i = -7; i <= 7; i += 7) {
                g.fillRect(cx + i - 1, cy - 15, 2, 30, kLavender);
                g.fillRect(cx - 15, cy + i - 1, 30, 2, kLavender);
            }
            g.fillRoundRect(cx - 11, cy - 11, 22, 22, 4, kPlumGlass);
            g.strokeRoundRect(cx - 11, cy - 11, 22, 22, 4, kCyan);
            g.fillRoundRect(cx - 5, cy - 5, 10, 10, 2, kCyan);
            break;
        case 5: // Environment — golden sun behind fluffy cloud
            g.fillCircle(cx + 5, cy - 6, 8, kAmber);
            g.fillCircle(cx - 6, cy + 2, 7, kPearl);
            g.fillCircle(cx + 2, cy + 1, 8, kPearl);
            g.fillCircle(cx + 9, cy + 4, 5, kPearl);
            g.fillRect(cx - 8, cy + 4, 18, 6, kPearl);
            break;
        default: // Settings — 8-tooth precision gear
            g.fillCircle(cx, cy, 10, kLavender);
            for (int i = 0; i < 8; ++i) {
                float a = i * 0.785398f;
                g.fillCircle(cx + static_cast<int>(11.0f * std::cos(a)), cy + static_cast<int>(11.0f * std::sin(a)), 3, kLavender);
            }
            g.fillCircle(cx, cy, 5, kMidnight);
            g.fillCircle(cx, cy, 2, kCyan);
            break;
    }
}

static void drawMainMenu(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 160);
    drawHeader(g, "MAIN MENU", true, st);
    static const char* kLbl[7] = {"FACE","ARCADE","MEDIA","PLANNER","DEVICE","ENVIRON","SETTING"};
    for (int i = 0; i < 4; ++i) {
        int x = 8 + i * 78;
        g.card(x, 48, 70, 68, 12, i == 2);
        drawMenuIcon(g, x + 35, 76, i);
        g.textC(x + 35, 99, kLbl[i], kPearl, 1, 64);
    }
    for (int i = 0; i < 3; ++i) {
        int x = 47 + i * 78;
        g.card(x, 128, 70, 68, 12, false);
        drawMenuIcon(g, x + 35, 156, 4 + i);
        g.textC(x + 35, 179, kLbl[4 + i], kPearl, 1, 64);
    }
    drawFooter(g, st, "7 APPS", 0, 0);
}

static void drawMediaIcon(const Gfx& g, int cx, int cy, int idx) {
    switch (idx) {
        case 0: { // Photos — realistic glass landscape photo frame (gradient sky, glowing sun, snow peaks, lake reflection)
            const int fx = cx - 18, fy = cy - 13, fw = 36, fh = 26;
            // Subtle drop shadow + sleek pearl outer frame
            g.fillRoundRect(fx + 1, fy + 2, fw, fh, 5, kMidnight, 180);
            g.fillRoundRect(fx, fy, fw, fh, 5, kPearl);
            // Sky gradient inside frame
            for (int r = 0; r < 14; ++r) {
                uint16_t sky = rgb565(static_cast<uint8_t>(26 + r * 6), static_cast<uint8_t>(92 + r * 7), static_cast<uint8_t>(186 + r * 3));
                g.fillRect(fx + 2, fy + 2 + r, fw - 4, 1, sky);
            }
            // Glowing sun + soft halo
            g.fillCircle(fx + 27, fy + 8, 5, rgb565(255, 212, 108), 110);
            g.fillCircle(fx + 27, fy + 8, 3, rgb565(255, 244, 186));
            // Snow-capped far mountain (right)
            for (int r = 0; r < 11; ++r) {
                uint16_t mc = (r < 4) ? kPearl : rgb565(74, 88, 128);
                g.fillRect(fx + 23 - r, fy + 6 + r, r * 2 + 1, 1, mc);
            }
            // Layered alpine peak (left) with sunlit ridge + snow cap
            for (int r = 0; r < 12; ++r) {
                int lx = fx + 13 - r;
                if (lx < fx + 2) lx = fx + 2;
                int lw = r * 2 + 1;
                if (lx + lw > fx + fw - 2) lw = fx + fw - 2 - lx;
                uint16_t leftC = (r < 4) ? kPearl : rgb565(34, 108, 92);
                uint16_t rightC = (r < 4) ? rgb565(222, 232, 246) : rgb565(24, 78, 72);
                int half = lw / 2;
                g.fillRect(lx, fy + 5 + r, half, 1, leftC);
                g.fillRect(lx + half, fy + 5 + r, lw - half, 1, rightC);
            }
            // Shimmering lake water strip + sun reflection
            for (int r = 0; r < 7; ++r) {
                uint16_t wc = rgb565(static_cast<uint8_t>(22 + r * 2), static_cast<uint8_t>(112 - r * 8), static_cast<uint8_t>(168 - r * 10));
                g.fillRect(fx + 2, fy + 17 + r, fw - 4, 1, wc);
            }
            g.fillRect(fx + 24, fy + 18, 6, 1, rgb565(255, 224, 140));
            g.fillRect(fx + 25, fy + 20, 4, 1, rgb565(255, 212, 120));
            // Glossy frame border highlight
            g.strokeRoundRect(fx, fy, fw, fh, 5, kCyan, 200);
            break;
        }
        case 1: // GIFs — sparkle film badge
            g.fillRoundRect(cx - 16, cy - 11, 32, 22, 5, kViolet);
            g.strokeRoundRect(cx - 16, cy - 11, 32, 22, 5, kRose);
            g.textC(cx, cy - 3, "GIF", kPearl, 1, 28);
            g.fillCircle(cx - 12, cy - 7, 1, kCyan);
            g.fillCircle(cx + 12, cy + 7, 1, kAmber);
            break;
        case 2: // Wallpapers — layered gradient swatch + star
            g.fillRoundRect(cx - 16, cy - 11, 32, 22, 5, rgb565(68, 30, 128));
            g.fillRoundRect(cx - 16, cy - 1, 32, 12, 4, rgb565(22, 118, 168));
            g.strokeRoundRect(cx - 16, cy - 11, 32, 22, 5, kLavender);
            g.fillCircle(cx + 7, cy - 5, 4, kRose);
            g.fillCircle(cx - 7, cy - 5, 2, kPearl);
            g.fillRect(cx - 8, cy + 2, 16, 2, kCyan);
            break;
        case 3: // YouTube Music — sleek red rounded play button
            g.fillRoundRect(cx - 18, cy - 12, 36, 24, 7, kRed);
            g.strokeRoundRect(cx - 18, cy - 12, 36, 24, 7, kRose);
            for (int i = 0; i < 12; ++i) {
                int len = (i < 6) ? (i + 1) : (12 - i);
                g.fillRect(cx - 3, cy - 6 + i, len, 1, kPearl);
            }
            break;
        default: // Wireless Transfer — cyan upload wave + arrow
            g.fillCircle(cx, cy, 14, rgb565(28, 72, 108));
            g.strokeRoundRect(cx - 14, cy - 14, 28, 28, 14, kCyan);
            g.fillRect(cx - 1, cy - 7, 3, 14, kPearl);
            for (int i = 0; i < 5; ++i) g.fillRect(cx - i, cy - 8 + i, i * 2 + 1, 1, kCyan);
            break;
    }
}

static void drawMediaCentre(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 165);
    drawHeader(g, "MEDIA CENTRE", true, st);
    static const char* kT[3] = {"PHOTOS","GIFS","WALLPAPERS"};
    for (int i = 0; i < 3; ++i) {
        int x = 10 + i * 102;
        g.card(x, 48, 96, 68, 12, i == 2);
        drawMediaIcon(g, x + 48, 74, i);
        g.textC(x + 48, 98, kT[i], kPearl, 1, 90);
    }
    g.card(10, 128, 146, 68, 12, false);
    drawMediaIcon(g, 42, 162, 3);
    g.textC(104, 150, "YOUTUBE", kPearl, 1, 86);
    g.textC(104, 166, "MUSIC", kRose, 1, 86);

    g.card(164, 128, 146, 68, 12, false);
    drawMediaIcon(g, 196, 162, 4);
    g.textC(256, 150, "WIRELESS", kPearl, 1, 86);
    g.textC(256, 166, "TRANSFER", kCyan, 1, 86);
    drawFooter(g, st, nasha::sd::isMounted() ? "SD OK" : "NO SD", 0, 0);
}

static void drawGallery(const Gfx& g, const RuntimeStatus& st, bool isGif) {
    if (!nasha::sd::isMounted()) {
        renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
        g.fillRectA(0, 0, g.w, g.h, kMidnight, 175);
        drawHeader(g, isGif ? "GIF GALLERY" : "PHOTO GALLERY", true, st);
        g.card(40, 74, 240, 88, 12, false);
        g.textC(160, 100, "NO MICROSD CARD", kAmber, 1, 210);
        g.textC(160, 122, "INSERT CARD ON GPIO 15", kMutedText, 1, 210);
        drawFooter(g, st, "NO SD", 0, 0);
        return;
    }
    auto list = nasha::sd::listMedia(isGif);
    if (list.empty()) {
        renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
        g.fillRectA(0, 0, g.w, g.h, kMidnight, 175);
        drawHeader(g, isGif ? "GIF GALLERY" : "PHOTO GALLERY", true, st);
        g.card(36, 74, 248, 88, 12, false);
        g.textC(160, 100, isGif ? "NO GIFS YET" : "NO PHOTOS YET", kCyan, 1, 220);
        g.textC(160, 122, isGif ? "SHARE EXPRESSION FROM APP" : "SEND PHOTO FROM APP", kMutedText, 1, 220);
        drawFooter(g, st, "0 FILES", 0, 0);
        return;
    }
    if (s_gallerySel >= static_cast<int>(list.size())) s_gallerySel = 0;

    // Full-screen Photo Viewer or Live GIF Player when user clicks/taps an item!
    if (s_mediaViewerOpen) {
        const auto& cur = list[s_gallerySel];
        if (!s_viewBuf) {
            s_viewBuf = static_cast<uint16_t*>(heap_caps_malloc(static_cast<size_t>(g.w) * g.h * 2U, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
        }
        bool loaded = false;
        if (s_viewBuf) {
            if (isGif) {
                static uint32_t s_gifFrame = 0;
                if (s_gifPlaying) s_gifFrame++;
                if (std::strcmp(s_loadedViewName, cur.name.c_str()) != 0) {
                    s_gifFrame = 0;
                    std::strncpy(s_loadedViewName, cur.name.c_str(), sizeof(s_loadedViewName) - 1);
                }
                uint16_t fc = 0;
                loaded = nasha::sd::loadGifFrameToRgb565(cur.name, s_gifFrame, s_viewBuf, g.w, g.h, fc);
            } else {
                if (std::strcmp(s_loadedViewName, cur.name.c_str()) != 0) {
                    if (nasha::sd::loadPhotoToRgb565(cur.name, s_viewBuf, g.w, g.h)) {
                        std::strncpy(s_loadedViewName, cur.name.c_str(), sizeof(s_loadedViewName) - 1);
                    }
                }
                loaded = (s_loadedViewName[0] != '\0');
            }
        }
        if (loaded) {
            std::memcpy(g.fb, s_viewBuf, static_cast<size_t>(g.w) * g.h * 2U);
        } else {
            g.fillRect(0, 0, g.w, g.h, kMidnight);
            g.textC(160, 108, isGif ? "CANNOT PLAY GIF" : "CANNOT OPEN PHOTO", kAmber, 1, 260);
            g.textC(160, 128, cur.name.c_str(), kMutedText, 1, 260);
        }
        // Subtle top filename pill
        g.fillRectA(0, 0, g.w, 24, kMidnight, 165);
        g.text(10, 8, cur.name.c_str(), kPearl, 1, 220);
        if (cur.favourite) g.heart(298, 12, 4, kRose, 245);
        char idxBuf[16]; snprintf(idxBuf, sizeof(idxBuf), "%d/%u", s_gallerySel + 1, static_cast<unsigned>(list.size()));
        g.text(248, 8, idxBuf, kCyan, 1, 44);

        if (s_confirmDelete) {
            g.fillRoundRect(48, 86, 224, 78, 12, kMidnight, 245);
            g.strokeRoundRect(48, 86, 224, 78, 12, kRed, 255);
            g.textC(160, 98, isGif ? "DELETE GIF?" : "DELETE PHOTO?", kAmber, 1, 200);
            g.card(62, 122, 86, 30, 8, true); g.textC(105, 133, "DELETE", kRed, 1, 76);
            g.card(172, 122, 86, 30, 8, false); g.textC(215, 133, "CANCEL", kPearl, 1, 76);
        } else {
            // Translucent bottom action bar
            g.fillRectA(0, 200, g.w, 40, kMidnight, 205);
            if (isGif) {
                // GIF Player: BACK | PLAY/PAUSE | DELETE (no SET WP!)
                g.card(10, 206, 94, 28, 8, false);       g.textC(57, 216, "BACK", kPearl, 1, 84);
                g.card(112, 206, 96, 28, 8, s_gifPlaying); g.textC(160, 216, s_gifPlaying ? "PAUSE" : "PLAY", s_gifPlaying ? kCyan : kMint, 1, 86);
                g.card(216, 206, 94, 28, 8, false);      g.textC(263, 216, "DELETE", kAmber, 1, 84);
            } else {
                // Photo Viewer: BACK | FAV | SET WP | DELETE
                g.card(6, 206, 70, 28, 8, false);         g.textC(41, 216, "BACK", kPearl, 1, 62);
                g.card(84, 206, 72, 28, 8, cur.favourite); g.textC(120, 216, cur.favourite ? "FAVED" : "FAV", kRose, 1, 64);
                g.card(164, 206, 72, 28, 8, true);        g.textC(200, 216, "SET WP", kCyan, 1, 64);
                g.card(244, 206, 70, 28, 8, false);       g.textC(279, 216, "DELETE", kAmber, 1, 62);
            }
        }
        return;
    }

    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 175);
    uint8_t totalPages = static_cast<uint8_t>((list.size() + 5) / 6);
    if (s_galleryPage >= totalPages) s_galleryPage = 0;
    char hdr[32];
    if (totalPages > 1) snprintf(hdr, sizeof(hdr), "%s (%u/%u)", isGif ? "GIF GALLERY" : "PHOTOS", s_galleryPage + 1, totalPages);
    else snprintf(hdr, sizeof(hdr), "%s", isGif ? "GIF GALLERY" : "PHOTO GALLERY");
    drawHeader(g, hdr, true, st);

    // Lazily allocate reusable 320x240 decode buffer for thumbnail extraction
    if (!s_viewBuf) {
        s_viewBuf = static_cast<uint16_t*>(heap_caps_malloc(static_cast<size_t>(g.w) * g.h * 2U, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    }

    int startIdx = s_galleryPage * 6;
    for (int slot = 0; slot < kThumbSlots && (startIdx + slot) < static_cast<int>(list.size()); ++slot) {
        const auto& item = list[startIdx + slot];
        int x = 10 + (slot % 3) * 102;
        int y = 44 + (slot / 3) * 78;

        // Decode & cache 90x66 real thumbnail once per slot
        if (!s_thumbBuf[slot]) {
            s_thumbBuf[slot] = static_cast<uint16_t*>(heap_caps_malloc(kThumbW * kThumbH * 2U, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
        }
        if (s_thumbBuf[slot] && s_viewBuf &&
            (s_thumbIsGif[slot] != isGif || std::strcmp(s_thumbName[slot], item.name.c_str()) != 0)) {
            bool ok = false;
            if (isGif) {
                uint16_t fc = 0;
                ok = nasha::sd::loadGifFrameToRgb565(item.name, 0, s_viewBuf, g.w, g.h, fc);
            } else {
                ok = nasha::sd::loadPhotoToRgb565(item.name, s_viewBuf, g.w, g.h);
            }
            if (ok) {
                for (int ty = 0; ty < kThumbH; ++ty) {
                    int sy = (ty * g.h) / kThumbH;
                    for (int tx = 0; tx < kThumbW; ++tx) {
                        s_thumbBuf[slot][ty * kThumbW + tx] = s_viewBuf[sy * g.w + (tx * g.w) / kThumbW];
                    }
                }
            }
            s_thumbIsGif[slot] = isGif;
            std::strncpy(s_thumbName[slot], item.name.c_str(), sizeof(s_thumbName[slot]) - 1);
            s_thumbName[slot][sizeof(s_thumbName[slot]) - 1] = '\0';
            s_thumbOk[slot] = ok;
        }

        // Draw rounded preview card with REAL photo / GIF thumbnail!
        g.card(x, y, 96, 72, 10, (startIdx + slot) == s_gallerySel);
        if (s_thumbBuf[slot] && s_thumbOk[slot]) {
            for (int ty = 0; ty < kThumbH; ++ty) {
                std::memcpy(g.fb + (y + 3 + ty) * g.w + (x + 3), s_thumbBuf[slot] + ty * kThumbW, kThumbW * sizeof(uint16_t));
            }
            // Small dark translucent filename pill at bottom of thumbnail
            g.fillRectA(x + 3, y + 54, kThumbW, 15, kMidnight, 185);
            g.textC(x + 48, y + 58, item.name.c_str(), kPearl, 1, 86);
        } else {
            g.textC(x + 48, y + 28, isGif ? "GIF" : "IMG", isGif ? kRose : kCyan, 1, 40);
            g.textC(x + 48, y + 48, item.name.c_str(), kPearl, 1, 86);
        }
        if (isGif) {
            g.fillRoundRect(x + 6, y + 6, 24, 12, 3, kMidnight, 200);
            g.text(x + 9, y + 8, "GIF", kRose, 1, 20);
        }
        if (item.favourite) {
            g.heart(x + 84, y + 12, 4, kRose, 245);
        }
    }
    char cnt[20]; snprintf(cnt, sizeof(cnt), "%u ITEMS", static_cast<unsigned>(list.size()));
    drawFooter(g, st, cnt, s_galleryPage, totalPages);
}

static void drawWallpapers(const Gfx& g, const RuntimeStatus& st) {
    static uint16_t* s_wpPrev = nullptr;
    if (!s_wpPrev) {
        s_wpPrev = static_cast<uint16_t*>(heap_caps_malloc(128U * 98U * 2U, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    }
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, (st.tick * s_cfg.speedPct) / 100U, s_cfg.loopAnim);
    // Snapshot clean wallpaper BEFORE drawing overlay/header/cards (eliminates ghost header/border in preview!)
    if (s_wpPrev) {
        for (int y = 0; y < 98; ++y) {
            int sy = (y * g.h) / 98;
            for (int x = 0; x < 128; ++x) {
                s_wpPrev[y * 128 + x] = g.fb[sy * g.w + ((x * g.w) / 128)];
            }
        }
    }
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 155);
    char hdr[32]; snprintf(hdr, sizeof(hdr), "WALLPAPERS (%u/4)", s_page + 1);
    drawHeader(g, hdr, true, st);
    g.card(10, 44, 142, 114, 12, true);
    if (s_wpPrev) {
        for (int y = 0; y < 98; ++y) {
            std::memcpy(g.fb + (y + 52) * g.w + 17, s_wpPrev + y * 128, 128 * sizeof(uint16_t));
        }
    }
    // Symmetric preview visor halo & eyes centered at x=81 (clear room below for active wallpaper name!)
    if (s_cfg.visorHalo) {
        g.fillRoundRect(32, 66, 98, 52, 16, kMidnight, 145);
        g.strokeRoundRect(32, 66, 98, 52, 16, kLavender, 90);
    }
    uint16_t pvCol = getCustomEyeColor(FaceExpr::IDLE);
    g.fillRoundRect(52, 81, 20, 20, 7, pvCol, 230);
    g.fillRoundRect(90, 81, 20, 20, 7, pvCol, 230);
    g.fillCircle(58, 87, 2, kPearl, 220);
    g.fillCircle(96, 87, 2, kPearl, 220);
    g.textC(81, 142, getWallpaperName(s_cfg.wallpaper), kPearl, 1, 122);
    static const Wallpaper kWpAll[23] = {
        Wallpaper::LIVE_SKY,  Wallpaper::AUTO_SEASON,
        Wallpaper::LANTERNS,  Wallpaper::BUBBLES,
        Wallpaper::STARWARP,  Wallpaper::RAIN,
        Wallpaper::GALAXY,    Wallpaper::STARS,
        Wallpaper::HEARTS,    Wallpaper::OCEAN,
        Wallpaper::FLOWERS,   Wallpaper::SNOW,
        Wallpaper::WINTER,    Wallpaper::SUMMER,
        Wallpaper::SPRING,    Wallpaper::SUNSET,
        Wallpaper::AUTUMN,    Wallpaper::AURORA,
        Wallpaper::FIREFLIES, Wallpaper::CYBER,
        Wallpaper::SAKURA,    Wallpaper::NEBULA,
        Wallpaper::DEFAULT_LOVEBOT
    };
    int start = s_page * 6;
    for (int i = 0; i < 6 && (start + i) < 23; ++i) {
        int x = 160 + (i % 2) * 76, y = 44 + (i / 2) * 38;
        bool sel = (s_cfg.wallpaper == kWpAll[start + i]);
        g.card(x, y, 70, 32, 8, sel);
        g.textC(x + 35, y + 12, getWallpaperName(kWpAll[start + i]), sel ? kCyan : kPearl, 1, 64);
    }
    char b1[24], b2[24], b3[28];
    snprintf(b1, sizeof(b1), "HALO:%s", s_cfg.visorHalo ? "ON" : "OFF");
    if (s_cfg.wallpaper == Wallpaper::AUTO_SEASON) {
        snprintf(b2, sizeof(b2), "SZN:%s", getSeasonName(s_seasonOverride));
    } else {
        snprintf(b2, sizeof(b2), "SPD:%u%%", s_cfg.speedPct);
    }
    snprintf(b3, sizeof(b3), "%s", getWallpaperName(s_cfg.wallpaper));
    g.card(10, 166, 94, 30, 8, s_cfg.visorHalo); g.textC(57, 177, b1, kPearl, 1, 86);
    g.card(112, 166, 94, 30, 8, s_cfg.wallpaper == Wallpaper::AUTO_SEASON); g.textC(159, 177, b2, kCyan, 1, 86);
    g.card(214, 166, 96, 30, 8, true); g.textC(262, 177, b3, kMint, 1, 88);
    drawFooter(g, st, s_cfg.loopAnim ? "LOOP ON" : "LOOP OFF", s_page, 4);
}

static uint32_t hashSong(const char* s) {
    uint32_t h = 2166136261U;
    for (const unsigned char* p = reinterpret_cast<const unsigned char*>(s ? s : ""); *p; ++p) { h ^= *p; h *= 16777619U; }
    return h;
}

static void drawAlbumCover(const Gfx& g, int x, int y, int size, int rad, const char* track) {
    struct Pal { uint8_t r1, g1, b1, r2, g2, b2, sr, sg, sb; };
    static const Pal kP[4] = {
        { 72,  14,  88, 255,  72,  76, 255, 224, 150},
        {238, 108,  26,  42,  62, 126, 255, 218, 128},
        { 18,  98, 126,  24, 186, 128, 210, 255, 220},
        {178,  34,  92, 244, 148,  48, 255, 234, 168},
    };
    uint32_t h = hashSong(track);
    const Pal& p = kP[h % 4];
    bool sun = (h & 4U) != 0;
    int cx = x + size / 2, cy = y + size / 2, sunR2 = (size * 24 / 100) * (size * 24 / 100), r2 = rad * rad;
    uint16_t sunBe = be565(rgb565(p.sr, p.sg, p.sb));
    g.fillRoundRect(x - 2, y - 2, size + 4, size + 4, rad + 2, rgb565(64, 54, 96));
    for (int dy = 0; dy < size; ++dy) {
        uint16_t* row = g.fb + (y + dy) * g.w + x;
        for (int dx = 0; dx < size; ++dx) {
            int ox = (dx < rad) ? rad - dx : (dx >= size - rad ? dx - (size - rad - 1) : 0);
            int oy = (dy < rad) ? rad - dy : (dy >= size - rad ? dy - (size - rad - 1) : 0);
            if (ox > 0 && oy > 0 && ox * ox + oy * oy > r2) continue;
            if (sun && (dx - (cx - x)) * (dx - (cx - x)) + (dy - (cy - y)) * (dy - (cy - y)) <= sunR2) { row[dx] = sunBe; continue; }
            int t = ((dx + dy) * 255) / (2 * (size - 1));
            row[dx] = be565(rgb565(
                static_cast<uint8_t>(p.r1 + ((int(p.r2) - int(p.r1)) * t) / 255),
                static_cast<uint8_t>(p.g1 + ((int(p.g2) - int(p.g1)) * t) / 255),
                static_cast<uint8_t>(p.b1 + ((int(p.b2) - int(p.b1)) * t) / 255)));
        }
    }
}

static void drawPlayTri(const Gfx& g, int cx, int cy, int h, uint16_t c, bool left) {
    int half = h / 2;
    for (int i = 0; i < h; ++i) {
        int len = (i < half) ? (i + 1) : (h - i);
        if (left) g.fillRect(cx + half / 2 - len, cy - half + i, len, 1, c);
        else g.fillRect(cx - half / 2, cy - half + i, len, 1, c);
    }
}

static void sanitizeTrackLabel(const char* src, char* dst, size_t cap) {
    if (!dst || cap == 0) return;
    if (!src) { dst[0] = '\0'; return; }
    size_t j = 0;
    bool prevSpace = true;
    for (size_t i = 0; src[i] != '\0' && j + 1 < cap; ++i) {
        unsigned char c = static_cast<unsigned char>(src[i]);
        char out = 0;
        if (c == '|' || c == '/' || c == '\\' || c == '_') {
            out = ' ';
        } else if (c >= 0x20 && c <= 0x7E) {
            out = static_cast<char>(c);
        } else if (c >= 0x80) {
            // Skip multi-byte UTF-8 punctuation/emojis so bitmap font never renders '?'
            out = ' ';
        }
        if (out == ' ') {
            if (prevSpace) continue;
            prevSpace = true;
        } else {
            prevSpace = false;
        }
        dst[j++] = out;
    }
    while (j > 0 && dst[j - 1] == ' ') --j;
    dst[j] = '\0';
}

static void drawSpotify(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 3, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 185);
    drawHeader(g, "YOUTUBE MUSIC", true, st);
    const bool hasSong = (st.track && st.track[0] != '\0');
    char cleanTr[80] = {0};
    char cleanAr[48] = {0};
    sanitizeTrackLabel(hasSong ? st.track : "NO SONG", cleanTr, sizeof(cleanTr));
    sanitizeTrackLabel((st.artist && st.artist[0]) ? st.artist : (hasSong ? "YOUTUBE" : "SAY PLAY A SONG"), cleanAr, sizeof(cleanAr));
    const char* tr = cleanTr[0] ? cleanTr : "NO SONG";
    const char* ar = cleanAr[0] ? cleanAr : "YOUTUBE";
    if (hasSong && s_hasAlbumArt && s_albumArt) {
        // Aspect-tight rounded rim hugging actual image content (zero empty top/bottom bars, zero cropped text)
        const int artH = std::max(54, std::min(118, s_artBot - s_artTop + 1));
        const int artY = 44 + (118 - artH) / 2;
        const int rad = (artH < 80) ? 8 : 9;
        const int r2 = rad * rad;
        g.fillRoundRect(13, artY - 1, 120, artH + 2, rad + 1, rgb565(96, 80, 148));
        for (int dy = 0; dy < artH; ++dy) {
            const int sy = s_artTop + dy;
            for (int dx = 0; dx < 118; ++dx) {
                int ox = (dx < rad) ? rad - dx : (dx >= 118 - rad ? dx - (117 - rad) : 0);
                int oy = (dy < rad) ? rad - dy : (dy >= artH - rad ? dy - (artH - 1 - rad) : 0);
                if (ox > 0 && oy > 0 && ox * ox + oy * oy > r2) continue;
                g.fb[(artY + dy) * g.w + (14 + dx)] = s_albumArt[sy * 118 + dx];
            }
        }
    } else {
        drawAlbumCover(g, 14, 44, 118, 9, tr);
    }

    // Wrap sanitized song title cleanly across up to 2 lines (no '?' glyphs)
    {
        char line1[32] = {0}, line2[32] = {0};
        size_t tlen = std::strlen(tr);
        if (tlen <= 26) {
            std::strncpy(line1, tr, 30);
        } else {
            size_t split = 26;
            for (size_t i = 26; i > 10; --i) {
                if (tr[i] == ' ' || tr[i] == '-') { split = i; break; }
            }
            std::strncpy(line1, tr, std::min<size_t>(split, 30));
            const char* rest = tr + split;
            while (*rest == ' ' || *rest == '-') ++rest;
            std::strncpy(line2, rest, 30);
        }
        g.text(146, 50, line1, kPearl, 1, 164);
        if (line2[0]) g.text(146, 63, line2, kPearl, 1, 164);
    }
    g.text(146, 80, ar, kLavender, 1, 164);
    if (st.album && st.album[0]) g.text(146, 96, st.album, kMutedText, 1, 164);

    // 3 crisp vector buttons: Prev | SINGLE coral-red Square (Playing) <-> green Triangle (Paused) | Next
    const uint16_t skipCol = hasSong ? kPearl : kMutedText;
    g.card(146, 120, 44, 36, 10, false); // Prev
    g.fillRect(160, 131, 3, 14, skipCol);
    drawPlayTri(g, 172, 138, 14, skipCol, true);

    bool ended = st.musicEnded || s_localEnded;
    bool paused = st.musicPaused || s_localPaused || !hasSong;
    g.card(198, 120, 58, 36, 10, hasSong);  // Single Play/Pause/Replay toggle
    if (!hasSong) {
        drawPlayTri(g, 227, 138, 18, kMutedText, false); // Dimmed when no song is active
    } else if (ended) {
        // Crisp circular Replay arrow ("Play Again")
        g.fillCircle(227, 138, 10, kSpotGreen);
        g.fillCircle(227, 138, 7, kPlumGlass);
        g.fillRect(227, 128, 7, 7, kPlumGlass);
        drawPlayTri(g, 232, 131, 6, kSpotGreen, false);
    } else if (paused) {
        drawPlayTri(g, 227, 138, 18, kSpotGreen, false); // Green triangle -> resume
    } else {
        g.fillRoundRect(219, 130, 16, 16, 3, rgb565(255, 86, 98)); // Coral-red square -> pause/stop
    }

    g.card(264, 120, 44, 36, 10, false); // Next
    drawPlayTri(g, 280, 138, 14, skipCol, false);
    g.fillRect(291, 131, 3, 14, skipCol);

    bool validDur = (hasSong && st.durSec > 15U && st.durSec >= st.posSec);
    uint32_t total = validDur ? st.durSec : std::max<uint32_t>(st.posSec + 1U, 210U);
    uint32_t el = hasSong ? std::min(st.posSec, total) : 0U;
    char lts[16], rts[16];
    snprintf(lts, sizeof(lts), "%lu:%02lu", static_cast<unsigned long>(el / 60), static_cast<unsigned long>(el % 60));
    if (validDur) snprintf(rts, sizeof(rts), "%lu:%02lu", static_cast<unsigned long>(total / 60), static_cast<unsigned long>(total % 60));
    else snprintf(rts, sizeof(rts), hasSong ? "LIVE" : "--:--");
    g.text(14, 174, lts, kLavender, 1, 56);
    if (ended && hasSong) {
        g.text(118, 174, "PLAY AGAIN", kSpotGreen, 1, 88);
    }
    g.text(276, 174, rts, kLavender, 1, 40);
    g.fillRoundRect(14, 188, 292, 6, 3, kPlumGlass);
    if (hasSong) {
        g.fillRoundRect(14, 188, std::max(8, static_cast<int>((static_cast<uint64_t>(el) * 292U) / total)), 6, 3, kSpotGreen);
    }
    char vol[20]; snprintf(vol, sizeof(vol), "VOL %d%%+", st.volumePct);
    drawFooter(g, st, vol, 0, 0);
}

static void drawTransfer(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 175);
    drawHeader(g, "WIRELESS TRANSFER", true, st);
    auto a = nasha::anim::getStatus();
    g.card(12, 46, 296, 66, 12, st.wifiConnected);
    g.text(24, 58, st.wifiConnected ? "WIFI READY" : "WIFI OFFLINE", st.wifiConnected ? kMint : kAmber, 1, 200);
    char ipLine[56]; snprintf(ipLine, sizeof(ipLine), "HTTP://%s/MEDIA/UPLOAD", st.ipStr);
    g.text(24, 76, ipLine, kCyan, 1, 270);
    g.text(24, 92, nasha::sd::isMounted() ? "DEST: /SDCARD/PHOTOS & GIFS" : "SD MISSING (PSRAM ONLY)", kMutedText, 1, 270);
    g.card(12, 124, 296, 70, 12, s_txActive || a.rxActive);
    char stLine[64]; int pct = 0;
    if (s_txActive && s_txTotal > 0) { pct = static_cast<int>((s_txDone * 100ULL) / s_txTotal); snprintf(stLine, sizeof(stLine), "RX %s %d%%", s_txFile, pct); }
    else if (s_txOk && s_txFile[0]) { pct = 100; snprintf(stLine, sizeof(stLine), "SAVED: %s", s_txFile); }
    else if (a.rxActive && a.totalBytes > 0) { pct = static_cast<int>((a.rxBytes * 100ULL) / a.totalBytes); snprintf(stLine, sizeof(stLine), "ANIM RX %d%%", pct); }
    else snprintf(stLine, sizeof(stLine), "WAITING FOR TRANSFER...");
    g.text(24, 138, stLine, s_txOk ? kMint : kPearl, 1, 270);
    g.fillRoundRect(24, 158, 272, 10, 5, kMidnight);
    g.fillRoundRect(24, 158, std::max(10, (pct * 272) / 100), 10, 5, s_txOk ? kMint : kCyan);
    g.text(24, 176, "320X240 PRE-RESIZED ON PHONE", kMutedText, 1, 270);
    drawFooter(g, st, s_txActive ? "RX LIVE" : "READY", 0, 0);
}

static void drawMiniFaceCard(const Gfx& g, int x, int y, int w, int h, uint32_t tick, int previewExpr, bool showSparkle) {
    const auto& fs = nasha::face_studio::getState();
    const uint16_t eyeCol = getCustomEyeColor(FaceExpr::IDLE);
    const bool compact = (h <= 64);
    if (compact) {
        // Clean compact Evolution avatar — NO double box, crown sits cleanly ABOVE visor with generous padding!
        int cx = x + w / 2;
        int visorY = y + 14;
        int visorH = 32;
        int cy = visorY + visorH / 2;
        if (fs.level >= 7) {
            g.fillRect(cx - 9, y + 6, 18, 4, kAmber);
            g.fillCircle(cx - 8, y + 5, 2, kAmber);
            g.fillCircle(cx, y + 3, 2, kAmber);
            g.fillCircle(cx + 8, y + 5, 2, kAmber);
        } else if (fs.level >= 3) {
            g.fillRect(cx - 1, y + 6, 2, 6, kMint);
            g.fillCircle(cx - 4, y + 4, 3, kMint);
            g.fillCircle(cx + 4, y + 4, 3, kMint);
        } else {
            g.fillRect(cx - 1, y + 6, 2, 6, kLavender);
            g.fillCircle(cx, y + 4, 2, eyeCol);
        }
        g.fillRoundRect(cx - 28, visorY, 56, visorH, 10, kMidnight, 200);
        g.strokeRoundRect(cx - 28, visorY, 56, visorH, 10, eyeCol, 190);
        if (fs.eyeStyle == 2) {
            for (int r = 0; r < 3; ++r) {
                for (int c = 0; c < 3; ++c) {
                    g.fillRect(cx - 18 + c * 4, cy - 8 + r * 4, 3, 3, eyeCol);
                    g.fillRect(cx + 7 + c * 4, cy - 8 + r * 4, 3, 3, eyeCol);
                }
            }
        } else if (fs.eyeStyle == 3) {
            g.fillRoundRect(cx - 20, cy - 6, 16, 7, 3, eyeCol);
            g.fillRoundRect(cx + 4, cy - 6, 16, 7, 3, eyeCol);
        } else {
            int rad = (fs.eyeStyle == 1) ? 6 : 4;
            g.fillRoundRect(cx - 18, cy - 9, 12, 12, rad, eyeCol);
            g.fillRoundRect(cx + 6, cy - 9, 12, 12, rad, eyeCol);
            g.fillCircle(cx - 14, cy - 5, 2, kPearl, 230);
            g.fillCircle(cx + 10, cy - 5, 2, kPearl, 230);
        }
        if (fs.blushOn) {
            g.fillRoundRect(cx - 22, cy + 4, 7, 3, 1, kRose, 175);
            g.fillRoundRect(cx + 15, cy + 4, 7, 3, 1, kRose, 175);
        }
        for (int i = -6; i <= 6; ++i) g.fillCircle(cx + i, cy + 9 - (i * i) / 12, 1, eyeCol, 225);
        return;
    }
    g.card(x, y, w, h, 14, true);
    int cx = x + w / 2;
    int cy = y + h / 2 - 8;
    if (s_cfg.visorHalo) {
        g.fillRoundRect(cx - 44, cy - 26, 88, 52, 16, kMidnight, 185);
        g.strokeRoundRect(cx - 44, cy - 26, 88, 52, 16, eyeCol, 150);
    }
    if (fs.level >= 7) {
        g.fillRect(cx - 12, cy - 35, 24, 5, kAmber);
        g.fillCircle(cx - 10, cy - 37, 3, kAmber);
        g.fillCircle(cx, cy - 40, 3, kAmber);
        g.fillCircle(cx + 10, cy - 37, 3, kAmber);
    } else if (fs.level >= 3) {
        g.fillRect(cx - 1, cy - 35, 2, 9, kMint);
        g.fillCircle(cx - 5, cy - 36, 4, kMint);
        g.fillCircle(cx + 5, cy - 36, 4, kMint);
    } else {
        g.fillRect(cx - 1, cy - 33, 2, 7, kLavender);
        g.fillCircle(cx, cy - 35, 3, eyeCol);
    }
    int eyeH = (previewExpr == 2) ? 6 : 22;
    int eyeW = 20;
    if (fs.blushOn) {
        g.fillRoundRect(cx - 34, cy + 8, 12, 6, 3, kRose, 175);
        g.fillRoundRect(cx + 22, cy + 8, 12, 6, 3, kRose, 175);
    }
    if (fs.eyeStyle == 2 && eyeH >= 14) {
        for (int r = 0; r < 3; ++r) {
            for (int c = 0; c < 3; ++c) {
                g.fillRect(cx - 26 + c * 5, cy - 9 + r * 5, 4, 4, eyeCol);
                g.fillRect(cx + 12 + c * 5, cy - 9 + r * 5, 4, 4, eyeCol);
            }
        }
    } else if (fs.eyeStyle == 3) {
        g.fillRoundRect(cx - 30, cy - 6, 22, 10, 5, eyeCol);
        g.fillRoundRect(cx + 8, cy - 6, 22, 10, 5, eyeCol);
    } else {
        int rad = (eyeH < 10) ? 3 : ((fs.eyeStyle == 1) ? 10 : 7);
        g.fillRoundRect(cx - 30, cy - eyeH / 2 - 2, eyeW, eyeH, rad, eyeCol);
        g.fillRoundRect(cx + 10, cy - eyeH / 2 - 2, eyeW, eyeH, rad, eyeCol);
        if (eyeH >= 16) {
            g.fillCircle(cx - 24, cy - 6, (fs.eyeStyle == 1) ? 3 : 2, kPearl, 230);
            g.fillCircle(cx + 16, cy - 6, (fs.eyeStyle == 1) ? 3 : 2, kPearl, 230);
        }
    }
    if (previewExpr == 1) {
        for (int i = -9; i <= 9; ++i) g.fillCircle(cx + i, cy + 16 - (i * i) / 14, 1, kMint, 240);
    } else if (previewExpr == 2) {
        g.fillRect(cx - 7, cy + 14, 14, 2, kLavender);
    } else {
        for (int i = -7; i <= 7; ++i) g.fillCircle(cx + i, cy + 14 - (i * i) / 16, 1, eyeCol, 220);
    }
    if (showSparkle) {
        int sp = static_cast<int>(3.0f * std::sin(tick * 0.6f));
        g.fillCircle(cx + 38, cy - 28 + sp, 3, kAmber);
        g.fillCircle(cx - 38, cy - 20 - sp, 2, kCyan);
    }
}

static void drawFaceStudioTileIcon(const Gfx& g, int cx, int cy, int idx) {
    // Crisp glowing vector icons matching user's exact reference (img-3): Eye, 5-Point Star, Leaf, Trophy
    switch (idx) {
        case 0: { // Cyan almond Eye with dark iris ring & solid cyan pupil
            g.fillCircle(cx, cy, 15, kCyan, 28);
            for (int dx = -14; dx <= 14; ++dx) {
                float u = static_cast<float>(dx) / 14.0f;
                int half = static_cast<int>(8.5f * (1.0f - u * u));
                if (half > 0) g.fillRect(cx + dx, cy - half, 1, half * 2, kCyan);
            }
            g.fillCircle(cx, cy, 5, kPlumGlass);
            g.fillCircle(cx, cy, 3, kCyan);
            break;
        }
        case 1: { // Mint 5-point rounded Star
            const uint16_t sc = rgb565(98, 226, 158);
            g.fillCircle(cx, cy, 14, sc, 28);
            for (int y = -12; y <= 12; ++y) {
                for (int x = -13; x <= 13; ++x) {
                    float a = std::atan2(static_cast<float>(y), static_cast<float>(x)) + 1.570796f;
                    float r = std::sqrt(static_cast<float>(x * x + y * y));
                    float sector = std::cos(5.0f * a);
                    float maxR = 8.4f + 4.4f * sector;
                    if (r <= maxR) g.px(cx + x, cy + y, sc);
                }
            }
            break;
        }
        case 2: { // Green tilted Leaf with dark central vein & stem
            const uint16_t lc = rgb565(94, 206, 108);
            g.fillCircle(cx, cy, 14, lc, 28);
            for (int i = -9; i <= 9; ++i) {
                float u = static_cast<float>(i) / 9.0f;
                int half = static_cast<int>(7.0f * std::sqrt(std::max(0.0f, 1.0f - u * u)));
                for (int d = -half; d <= half; ++d) {
                    int px = cx + i - d / 2;
                    int py = cy - i - d / 2;
                    g.px(px, py, lc);
                }
            }
            // Curved dark center vein & stem
            for (int i = -10; i <= 5; ++i) {
                int vx = cx + i;
                int vy = cy - i + (i < 0 ? 1 : 0);
                g.fillRect(vx, vy, 2, 2, (i < -7) ? lc : kPlumGlass);
            }
            g.fillRect(cx - 10, cy + 9, 2, 3, lc);
            break;
        }
        default: { // Amber/Gold Trophy Cup with curved handles, stem & flat base
            const uint16_t tc = rgb565(242, 178, 72);
            g.fillCircle(cx, cy, 14, tc, 28);
            // Side handles
            g.strokeRoundRect(cx - 13, cy - 9, 7, 9, 3, tc, 245);
            g.strokeRoundRect(cx + 6, cy - 9, 7, 9, 3, tc, 245);
            // Cup bowl
            g.fillRoundRect(cx - 8, cy - 11, 16, 11, 3, tc);
            g.fillRoundRect(cx - 6, cy - 3, 12, 6, 4, tc);
            // Stem & wide base
            g.fillRect(cx - 2, cy + 2, 4, 6, tc);
            g.fillRoundRect(cx - 7, cy + 7, 14, 3, 1, tc);
            break;
        }
    }
}

static void drawEllipseRingA(const Gfx& g, int cx, int cy, int rx, int ry, uint16_t col, uint8_t a) {
    if (rx <= 0 || ry <= 0 || a == 0) return;
    int steps = std::max(16, (rx + ry) * 2);
    for (int i = 0; i < steps; ++i) {
        float ang = (6.283185f * i) / steps;
        int px = cx + static_cast<int>(rx * std::cos(ang));
        int py = cy + static_cast<int>(ry * std::sin(ang));
        if (px >= 0 && px < g.w && py >= 26 && py < 154) {
            g.fb[py * g.w + px] = be565(blend565(be565(g.fb[py * g.w + px]), col, a));
        }
    }
}

static void drawLineA(const Gfx& g, int x0, int y0, int x1, int y1, uint16_t col, uint8_t a) {
    int dx = std::abs(x1 - x0), sx = (x0 < x1) ? 1 : -1;
    int dy = -std::abs(y1 - y0), sy = (y0 < y1) ? 1 : -1;
    int err = dx + dy;
    for (int step = 0; step < 360; ++step) {
        if (x0 >= 0 && x0 < g.w && y0 >= 26 && y0 < 154) {
            g.fb[y0 * g.w + x0] = be565(blend565(be565(g.fb[y0 * g.w + x0]), col, a));
        }
        if (x0 == x1 && y0 == y1) break;
        int e2 = err * 2;
        if (e2 >= dy) { err += dy; x0 += sx; }
        if (e2 <= dx) { err += dx; y0 += sy; }
    }
}

static char s_relayPairCode[16] = "";
static bool s_relayPairBusy = false;
static bool s_audioPairBusy = false;

static void relayPairTaskFn(void*) {
    uint8_t mac[6] = {0};
    esp_read_mac(mac, ESP_MAC_WIFI_STA);
    char devId[40];
    snprintf(devId, sizeof(devId), "nasha-esp32-%02x%02x%02x%02x", mac[2], mac[3], mac[4], mac[5]);
#ifdef CONFIG_NASHA_RELAY_HOST
    const char* host = CONFIG_NASHA_RELAY_HOST;
#else
    const char* host = "nasha-ai.navaneethakrishnan0307.workers.dev";
#endif
#ifdef CONFIG_NASHA_DEVICE_NAME
    const char* name = CONFIG_NASHA_DEVICE_NAME;
#else
    const char* name = "Nasha";
#endif
    auto res = nasha::relay::startPairing(host, devId, name);
    if (res.ok && !res.pairingCode.empty()) {
        std::strncpy(s_relayPairCode, res.pairingCode.c_str(), sizeof(s_relayPairCode) - 1);
        s_relayPairCode[sizeof(s_relayPairCode) - 1] = '\0';
        ESP_LOGI(TAG, ">>> NEW PAIRING CODE (SETTINGS UI): %s <<<", s_relayPairCode);
        showToast("PAIR CODE READY!", 1600);
    } else {
        ESP_LOGW(TAG, "Settings UI pairing request failed");
        showToast("PAIR FAILED (CHECK WIFI)", 1800);
    }
    s_relayPairBusy = false;
    nasha::display::requestRedraw();
    vTaskDelete(nullptr);
}

static void audioPairTaskFn(void*) {
    bool ok = nasha::lbra_audio::requestPairingCode(true);
    if (ok) {
        auto ls = nasha::lbra_audio::getStats();
        ESP_LOGI(TAG, ">>> NEW AUDIO PAIR CODE (SETTINGS UI): %s <<<", ls.pairingCode);
        showToast("AUDIO CODE READY!", 1600);
    } else {
        showToast("AUDIO PAIR FAILED", 1800);
    }
    s_audioPairBusy = false;
    nasha::display::requestRedraw();
    vTaskDelete(nullptr);
}

static void triggerRelayPairFromUi() {
    if (!nasha::wifi::isConnected()) { showToast("CONNECT WIFI FIRST", 1600); return; }
    if (s_relayPairBusy) { showToast("GENERATING...", 1000); return; }
    s_relayPairBusy = true;
    showToast("GENERATING PAIR CODE...", 2500);
    if (xTaskCreate(relayPairTaskFn, "ui_pair", 6144, nullptr, 3, nullptr) != pdPASS) {
        s_relayPairBusy = false;
        showToast("PAIR TASK ERROR", 1500);
    }
}

static void triggerAudioPairFromUi() {
    if (!nasha::wifi::isConnected()) { showToast("CONNECT WIFI FIRST", 1600); return; }
    if (s_audioPairBusy) { showToast("GENERATING...", 1000); return; }
    s_audioPairBusy = true;
    showToast("GENERATING AUDIO CODE...", 2500);
    if (xTaskCreate(audioPairTaskFn, "ui_apair", 6144, nullptr, 3, nullptr) != pdPASS) {
        s_audioPairBusy = false;
        showToast("AUDIO TASK ERROR", 1500);
    }
}

static void drawLivingGardenScene(const Gfx& g, uint8_t stage, uint32_t tick) {
    const auto& fs = nasha::face_studio::getState();
    const int64_t nowMs = esp_timer_get_time() / 1000LL;

    // Layer 1: Real animated GIF89a background edge-to-edge (0..320, y=26..154)
    if (ensureGardenGifLoaded(stage) && s_gardenCanvas) {
        if (nowMs >= s_gardenNextFrameMs) {
            s_gardenPlayer->decodeNextFrame();
            uint32_t dms = s_gardenPlayer->lastDelayMs();
            s_gardenNextFrameMs = nowMs + static_cast<int64_t>(std::max<uint32_t>(50U, dms));
        }
        const int gw = std::min(320, s_gardenPlayer->width());
        const int gh = std::min(128, s_gardenPlayer->height());
        for (int y = 0; y < gh; ++y) {
            std::memcpy(g.fb + (26 + y) * g.w, s_gardenCanvas + y * s_gardenPlayer->width(),
                        static_cast<size_t>(gw) * sizeof(uint16_t));
        }
    } else {
        // Fallback sky gradient only if /garden partition isn't flashed yet
        for (int y = 0; y < 128; ++y) {
            g.fillRect(0, 26 + y, g.w, 1, blend565(rgb565(42, 74, 138), rgb565(120, 188, 212), static_cast<uint8_t>((y * 255) / 128)));
        }
    }

    // Layer 2: Interactive FX overlays (boost glows, ripples, butterflies, meteor, rain, particles)
    if (s_gfxFx.sunBoost > 0) {
        uint8_t a = static_cast<uint8_t>(std::min(180, s_gfxFx.sunBoost * 5));
        g.fillCircle(160, 96, 26 + (32 - s_gfxFx.sunBoost), rgb565(255, 240, 150), a / 2);
        for (int k = 0; k < 6; ++k) {
            float ra = -2.8f + k * 0.45f;
            drawLineA(g, 160 + static_cast<int>(20 * std::cos(ra)), 96 + static_cast<int>(20 * std::sin(ra)),
                      160 + static_cast<int>((52 + (32 - s_gfxFx.sunBoost)) * std::cos(ra)),
                      96 + static_cast<int>((46 + (32 - s_gfxFx.sunBoost)) * std::sin(ra)), rgb565(255, 245, 175), a);
        }
        s_gfxFx.sunBoost--;
    }
    if (s_gfxFx.lanternBoost > 0) {
        uint8_t a = static_cast<uint8_t>(std::min(170, s_gfxFx.lanternBoost * 5));
        g.fillCircle(119, 98, 18 + (32 - s_gfxFx.lanternBoost) / 2, kAmber, a / 2);
        g.fillCircle(263, 96, 20 + (32 - s_gfxFx.lanternBoost) / 2, kAmber, a / 2);
        s_gfxFx.lanternBoost--;
    }
    if (s_gfxFx.treeBoost > 0) {
        uint8_t a = static_cast<uint8_t>(std::min(170, s_gfxFx.treeBoost * 5));
        g.fillCircle(70, 68, 28 + (34 - s_gfxFx.treeBoost) / 2, kCyan, a / 2);
        s_gfxFx.treeBoost--;
    }

    // Expanding pond ripples
    for (int i = 0; i < 4; ++i) {
        auto& rp = s_gfxFx.ripples[i];
        if (rp.age < rp.maxAge) {
            uint8_t a = static_cast<uint8_t>((220U * (rp.maxAge - rp.age)) / rp.maxAge);
            int rx = 4 + rp.age * 2;
            int ry = 2 + (rp.age * 2) / 3;
            drawEllipseRingA(g, rp.x, rp.y, rx, ry, rgb565(190, 248, 255), a);
            rp.age++;
        }
    }

    // Extra spawned fluttering butterflies (Stage 2)
    for (int i = 0; i < 3; ++i) {
        auto& bf = s_gfxFx.butterflies[i];
        if (bf.active > 0) {
            bf.x += bf.vx;
            bf.y += bf.vy + 0.55f * std::sin(bf.phase);
            bf.phase += 0.55f;
            if (bf.x < 6) { bf.x = 6; bf.vx = std::fabs(bf.vx); }
            if (bf.x > 314) { bf.x = 314; bf.vx = -std::fabs(bf.vx); }
            if (bf.y < 32) { bf.y = 32; bf.vy = 0.4f; }
            if (bf.y > 136) { bf.y = 136; bf.vy = -0.5f; }
            int wing = 2 + static_cast<int>(2.0f * std::fabs(std::sin(bf.phase * 1.4f)));
            int ix = static_cast<int>(bf.x), iy = static_cast<int>(bf.y);
            g.fillCircle(ix - wing, iy, 3, bf.color, 235);
            g.fillCircle(ix + wing, iy, 3, bf.color, 235);
            bf.active--;
        }
    }

    // Shooting star meteor (Stage 4 tap sky)
    if (s_gfxFx.meteorActive) {
        int mx = static_cast<int>(s_gfxFx.meteorX);
        int my = static_cast<int>(s_gfxFx.meteorY);
        int tx = mx - static_cast<int>(s_gfxFx.meteorVx * 5.0f);
        int ty = my - static_cast<int>(s_gfxFx.meteorVy * 5.0f);
        drawLineA(g, mx, my, tx, ty, rgb565(200, 248, 255), 220);
        g.fillCircle(mx, my, 2, kPearl, 255);
        s_gfxFx.meteorX += s_gfxFx.meteorVx;
        s_gfxFx.meteorY += s_gfxFx.meteorVy;
        if (s_gfxFx.meteorLife == 0 || s_gfxFx.meteorX < -20 || s_gfxFx.meteorX > 340 || s_gfxFx.meteorY > 150) {
            s_gfxFx.meteorActive = false;
        } else {
            s_gfxFx.meteorLife--;
        }
    }

    // Continuous watering rain-shower while rainTimer > 0
    if (s_gfxFx.rainTimer > 0) {
        if ((s_gfxFx.rainTimer % 2) == 0) {
            spawnGardenParticle(static_cast<float>(12 + (gfxRand() % 296)), 28.0f, -0.5f, 4.4f, 24, 2, rgb565(132, 224, 255));
            spawnGardenParticle(static_cast<float>(12 + (gfxRand() % 296)), 32.0f, -0.5f, 4.1f, 24, 2, rgb565(175, 238, 255));
        }
        s_gfxFx.rainTimer--;
    }

    // Fixed-pool particles (sparkles, petals, rain, embers, fireflies)
    for (int i = 0; i < 28; ++i) {
        auto& p = s_gfxFx.particles[i];
        if (p.life == 0) continue;
        uint8_t a = static_cast<uint8_t>((245U * p.life) / std::max<uint8_t>(1, p.maxLife));
        int px = static_cast<int>(p.x), py = static_cast<int>(p.y);
        if (p.kind == 2) {
            drawLineA(g, px, py, px - 1, py + 5, p.color, a);
        } else if (p.kind == 1) {
            g.fillRoundRect(px, py, 4, 3, 1, p.color, a);
        } else if (p.kind == 4) {
            g.fillCircle(px, py, 3, p.color, a / 2);
            g.fillCircle(px, py, 1, kPearl, a);
        } else {
            g.fillCircle(px, py, (p.life > p.maxLife / 2) ? 2 : 1, p.color, a);
        }
        p.x += p.vx;
        p.y += p.vy;
        if (p.kind == 0 || p.kind == 1) p.vy += 0.04f;
        p.life--;
    }

    // Layer 3: Dedicated unobstructed dark-soil raised wooden planter deck (y = 154..208)
    g.fillRect(0, 152, g.w, 4, rgb565(58, 92, 46));
    g.fillRect(0, 154, g.w, 54, rgb565(44, 29, 20));
    g.fillRect(0, 152, g.w, 1, rgb565(82, 126, 62));

    const uint16_t woodDark = rgb565(72, 42, 24);
    const uint16_t woodMid  = rgb565(118, 72, 42);
    const uint16_t woodEdge = rgb565(156, 98, 58);
    const uint16_t soilCol  = rgb565(60, 38, 24);
    const uint16_t soilFur  = rgb565(42, 26, 16);
    static const uint16_t kCropMain[4] = {rgb565(255, 78, 124), rgb565(255, 208, 48), rgb565(198, 108, 255), kCyan};
    static const uint16_t kCropMid[4]  = {rgb565(255, 215, 100), rgb565(92, 52, 26), rgb565(245, 220, 255), kPearl};

    for (int i = 0; i < 4; ++i) {
        int bx = 10 + i * 78;
        int by = 158;
        int bw = 66;
        int bh = 18;
        g.fillRect(bx, by + 2, bw, bh + 1, woodDark);
        g.fillRect(bx, by, bw, bh, woodMid);
        g.strokeRoundRect(bx, by, bw, bh, 2, woodEdge, 220);
        g.fillRect(bx + 3, by + 3, bw - 6, bh - 6, soilCol);
        g.fillRect(bx + 5, by + 6, bw - 10, 2, soilFur);
        g.fillRect(bx + 5, by + 11, bw - 10, 2, soilFur);

        uint8_t pst = fs.plotState[i];
        uint8_t crop = fs.plotCrop[i] & 3U;
        int pcx = bx + bw / 2;
        int baseY = by + 8;
        int sway = static_cast<int>(1.2f * std::sin(tick * 0.22f + i * 1.4f));

        if (pst == 0) {
            g.fillRect(pcx - 3, baseY + 1, 7, 2, kLavender);
            g.fillRect(pcx - 1, baseY - 2, 2, 7, kLavender);
        } else if (pst == 1) {
            g.fillRect(pcx - 1, baseY - 7, 2, 10, rgb565(68, 210, 96));
            g.fillRoundRect(pcx - 7 + sway, baseY - 10, 6, 4, 2, rgb565(92, 232, 118));
            g.fillRoundRect(pcx + 1 + sway, baseY - 10, 6, 4, 2, rgb565(92, 232, 118));
        } else if (pst == 2) {
            g.fillRect(pcx - 1, baseY - 11, 2, 14, rgb565(60, 194, 88));
            g.fillRoundRect(pcx - 8, baseY - 6, 7, 4, 2, rgb565(88, 224, 112));
            g.fillRoundRect(pcx + 1, baseY - 6, 7, 4, 2, rgb565(88, 224, 112));
            g.fillCircle(pcx + sway, baseY - 13, 4, kCropMain[crop]);
        } else {
            g.fillRect(pcx - 1, baseY - 14, 3, 17, rgb565(56, 186, 84));
            g.fillRoundRect(pcx - 8, baseY - 7, 7, 4, 2, rgb565(88, 224, 112));
            g.fillRoundRect(pcx + 2, baseY - 7, 7, 4, 2, rgb565(88, 224, 112));
            int fx = pcx + sway;
            int fy = baseY - 17;
            uint8_t ga = static_cast<uint8_t>(60 + 40 * std::sin(tick * 0.35f + i));
            g.fillCircle(fx, fy, 11, (crop == 3) ? kCyan : kCropMain[crop], ga);
            g.fillCircle(fx, fy, 7, kCropMain[crop]);
            g.fillCircle(fx, fy, 3, kCropMid[crop]);
        }
    }
}

static void drawFaceStudio(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 175);
    const auto& fs = nasha::face_studio::getState();
    const bool spark = (s_fsSparkleUntil > 0);
    if (s_fsSparkleUntil > 0) --s_fsSparkleUntil;

    if (s_fsSub == 5) {
        drawHeader(g, "EVOLVED!", false, st);
        g.card(24, 42, 272, 114, 14, true);
        drawMiniFaceCard(g, 110, 48, 100, 72, st.tick, 1, true);
        char lv[40]; snprintf(lv, sizeof(lv), "LV.%u %s", fs.level, nasha::face_studio::getLevelTitle(fs.level));
        g.textC(160, 126, lv, kAmber, 1, 240);
        g.textC(160, 140, fs.pendingUnlockText, kMint, 1, 250);
        g.card(44, 166, 116, 32, 10, true);  g.textC(102, 178, "EQUIP NOW", kMint, 1, 108);
        g.card(172, 166, 104, 32, 10, false); g.textC(224, 178, "LATER", kLavender, 1, 96);
        drawFooter(g, st, "REWARD!", 0, 0);
        return;
    }

    if (s_fsSub == 0) {
        drawHeader(g, "EVOLUTION", true, st);
        g.card(10, 38, 300, 56, 12, true);
        drawMiniFaceCard(g, 16, 42, 72, 48, st.tick, spark ? 1 : 0, spark);
        char lv[36]; snprintf(lv, sizeof(lv), "LV.%u %s", fs.level, nasha::face_studio::getLevelTitle(fs.level));
        g.text(98, 46, lv, kCyan, 1, 200);
        uint32_t inLvl = fs.xp % 100U;
        char xpl[36]; snprintf(xpl, sizeof(xpl), "%lu XP (%lu/100)", static_cast<unsigned long>(fs.xp), static_cast<unsigned long>(inLvl));
        g.text(98, 59, xpl, kPearl, 1, 198);
        g.fillRoundRect(98, 71, 198, 6, 3, kMidnight);
        g.fillRoundRect(98, 71, std::max(6, static_cast<int>((inLvl * 198U) / 100U)), 6, 3, kMint);
        g.text(98, 81, nasha::face_studio::getNextUnlockHint(), kAmber, 1, 200);

        const char* tNames[3] = {"WATER GARDEN", "CHAT WITH NASHA", "PLAY 1 GAME"};
        const char* tRew[3]   = {"+20 XP", "+30 XP", "+25+SEED"};
        uint32_t tCur[3]      = {fs.dailyWater, fs.dailyChats, fs.dailyGames};
        uint32_t tGoal[3]     = {1, 3, 1};
        const uint16_t tCol[3]= {kMint, kCyan, kAmber};
        for (int i = 0; i < 3; ++i) {
            int y = 98 + i * 23;
            bool done = tCur[i] >= tGoal[i];
            g.card(10, y, 300, 20, 6, done);
            g.fillCircle(22, y + 10, 4, done ? kMint : tCol[i]);
            g.text(32, y + 6, tNames[i], done ? kMint : kPearl, 1, 118);
            g.fillRoundRect(154, y + 8, 66, 5, 2, kMidnight);
            uint32_t fill = (std::min(tCur[i], tGoal[i]) * 66U) / tGoal[i];
            if (fill > 0) g.fillRoundRect(154, y + 8, static_cast<int>(fill), 5, 2, done ? kMint : tCol[i]);
            g.text(228, y + 6, done ? "DONE" : tRew[i], done ? kMint : kAmber, 1, 76);
        }
        g.card(70, 170, 180, 30, 10, true);
        g.textC(160, 181, "PET NASHA (+5 XP)", kMint, 1, 168);
        drawFooter(g, st, "TASKS", 0, 0);
        return;
    }

    if (s_fsSub == 1) {
        uint8_t effStage = getEffectiveGardenStage();
        static const char* kStageTitles[4] = {"FIRST SPROUTS", "FLOWER MEADOW", "POND & LANTERNS", "CRYSTAL GROVE"};
        // Compact 26px glass top bar matching Face Studio style so the 320x128 GIF fills y=26..154 edge-to-edge
        g.fillRectA(0, 0, g.w, 26, kMidnight, 185);
        g.text(10, 6, "<", kCyan, 2, 18);
        g.text(28, 9, kStageTitles[effStage], kPearl, 1, 180);
        char tb[20], db[24]; formatTimeDate(tb, sizeof(tb), db, sizeof(db));
        int tw = static_cast<int>(std::strlen(tb)) * 6;
        g.wifi(g.w - tw - 34, 7, st.wifiConnected, nasha::wifi::getRssi(), st.relayConnected);
        g.text(g.w - tw - 10, 9, tb, kPearl, 1, tw + 4);

        drawLivingGardenScene(g, effStage, st.tick);

        // Glass pill button matching EVOLUTION / CHECK-IN / BADGES exactly
        bool canW = nasha::face_studio::canWaterToday() || nasha::face_studio::hasAnyGrowingPlot();
        g.card(58, 180, 204, 25, 10, canW);
        const char* wLbl = nasha::face_studio::hasPlotReadyToHarvest()
            ? "TAP BLOOM: HARVEST!"
            : (nasha::face_studio::hasAnyGrowingPlot() ? "WATER ALL (+GROW)" : "TAP EMPTY BED TO PLANT");
        g.textC(160, 189, wLbl, canW ? kMint : kAmber, 1, 192);

        // Exact native Nasha footer (battery+% left, vector Home icon center, S/H stats right, MAX on Stage 4 only, no NEXT)
        drawFooter(g, st, effStage >= 3 ? "MAX" : "", 0, 0);
        char wd[24];
        snprintf(wd, sizeof(wd), "S:%u H:%lu", fs.seeds, static_cast<unsigned long>(fs.harvestCount));
        g.text(188, 220, wd, kLavender, 1, 90);
        return;
    }

    if (s_fsSub == 2) {
        drawHeader(g, "DAILY CHECK-IN", true, st);
        char sBanner[40];
        snprintf(sBanner, sizeof(sBanner), "STREAK: %u DAYS  |  SEEDS: %u", fs.careStreak, fs.seeds);
        g.card(10, 38, 300, 24, 8, true);
        g.textC(160, 46, sBanner, kAmber, 1, 288);
        bool canClaim = nasha::face_studio::canCheckInToday();
        int todayD = nasha::face_studio::getNextCheckInDay();
        for (int d = 1; d <= 7; ++d) {
            int col = (d <= 4) ? (d - 1) : (d - 5);
            int row = (d <= 4) ? 0 : 1;
            int w = (d <= 4) ? 71 : (d == 7 ? 116 : 88);
            int x = (d <= 4) ? (10 + col * 76) : (10 + (col == 0 ? 0 : (col == 1 ? 92 : 184)));
            int y = 68 + row * 44;
            bool claimed = (d < todayD) || (!canClaim && d == todayD);
            bool isToday = canClaim && (d == todayD);
            g.card(x, y, w, 38, 8, isToday);
            if (isToday) g.strokeRoundRect(x, y, w, 38, 8, kAmber, 220);
            char dl[12]; snprintf(dl, sizeof(dl), "DAY %d", d);
            g.textC(x + w / 2, y + 8, dl, isToday ? kAmber : (claimed ? kMint : kPearl), 1, w - 6);
            g.textC(x + w / 2, y + 22, claimed ? "CLAIMED" : nasha::face_studio::getCheckInRewardLabel(d),
                    claimed ? kMint : (isToday ? kCyan : kLavender), 1, w - 6);
        }
        g.card(54, 162, 212, 34, 10, canClaim);
        char cbtn[32]; snprintf(cbtn, sizeof(cbtn), "CLAIM DAY %d REWARD", todayD);
        g.textC(160, 175, canClaim ? cbtn : "COME BACK TOMORROW", canClaim ? kMint : kMutedText, 1, 200);
        drawFooter(g, st, "STREAK", 0, 0);
        return;
    }

    if (s_fsSub == 3) {
        drawHeader(g, "BADGES & REWARDS", true, st);
        static const char* kB[8] = {"1ST CHAT", "25 CHATS", "BEST PAL", "GARDENER", "GAMER", "STREAK 3", "ORGANIZED", "EVOLVED"};
        const uint16_t kBC[8] = {kAmber, kCyan, kRose, kMint, kViolet, kAmber, kCyan, kMint};
        for (int i = 0; i < 8; ++i) {
            bool on = (fs.badgeMask & (1U << i)) != 0;
            int x = 10 + (i % 2) * 154, y = 40 + (i / 2) * 40;
            g.card(x, y, 146, 35, 8, on);
            g.fillCircle(x + 17, y + 17, 7, on ? kBC[i] : kMutedText, on ? 255 : 90);
            g.text(x + 30, y + 7, kB[i], on ? kPearl : kMutedText, 1, 108);
            uint32_t cur = 0, goal = 1;
            nasha::face_studio::getBadgeProgress(i, cur, goal);
            g.fillRoundRect(x + 30, y + 21, 74, 5, 2, kMidnight);
            uint32_t fw = (cur * 74U) / goal;
            if (fw > 0) g.fillRoundRect(x + 30, y + 21, static_cast<int>(fw), 5, 2, on ? kBC[i] : kLavender);
            char pg[16]; snprintf(pg, sizeof(pg), "%lu/%lu", static_cast<unsigned long>(cur), static_cast<unsigned long>(goal));
            g.text(x + 108, y + 19, pg, on ? kMint : kMutedText, 1, 34);
        }
        char bc[24]; snprintf(bc, sizeof(bc), "%d/8 UNLOCKED", nasha::face_studio::getUnlockedBadgeCount());
        drawFooter(g, st, bc, 0, 0);
        return;
    }

    if (s_fsSub == 4) {
        drawHeader(g, "FACE STYLE", true, st);
        drawMiniFaceCard(g, 10, 42, 106, 154, st.tick, s_fsPreviewExpr, spark);
        g.textC(63, 174, nasha::face_studio::getEyeStyleName(fs.eyeStyle), kCyan, 1, 96);

        g.text(126, 42, "EYES", kLavender, 1, 40);
        for (int i = 0; i < 4; ++i) {
            int px = 124 + i * 47;
            bool unl = nasha::face_studio::isEyeUnlocked(i);
            bool sel = (fs.eyeStyle == i);
            g.card(px, 54, 44, 26, 7, sel);
            g.textC(px + 22, 63, nasha::face_studio::getEyeStyleName(i), sel ? kCyan : (unl ? kPearl : kMutedText), 1, 40);
            if (!unl) g.fillRect(px + 37, 57, 4, 4, kAmber);
        }

        g.text(126, 88, "COLOR", kLavender, 1, 44);
        static const uint16_t kSw[5] = {kCyan, kMint, kAmber, kRose, kViolet};
        for (int i = 0; i < 5; ++i) {
            int cx = 144 + i * 36;
            bool unl = nasha::face_studio::isColorUnlocked(i);
            bool sel = (fs.eyeColor == i);
            if (sel) g.fillCircle(cx, 114, 14, kPearl);
            g.fillCircle(cx, 114, 11, unl ? kSw[i] : kMutedText, unl ? 255 : 95);
            if (!unl) g.fillRect(cx - 2, 112, 4, 4, kMidnight);
        }

        g.card(124, 138, 90, 26, 8, s_cfg.visorHalo);
        g.textC(169, 147, s_cfg.visorHalo ? "HALO: ON" : "HALO: OFF", kPearl, 1, 82);
        g.card(220, 138, 90, 26, 8, fs.blushOn);
        g.textC(265, 147, fs.blushOn ? "BLUSH: ON" : "BLUSH: OFF", kRose, 1, 82);

        g.card(124, 170, 90, 28, 8, false);
        g.textC(169, 180, s_fsPreviewExpr == 1 ? "HAPPY" : (s_fsPreviewExpr == 2 ? "SLEEPY" : "TEST"), kCyan, 1, 82);
        g.card(220, 170, 90, 28, 8, true);
        g.textC(265, 180, "APPLY", kMint, 1, 82);
        drawFooter(g, st, "CUSTOMIZE", 0, 0);
        return;
    }

    drawHeader(g, "FACE STUDIO", true, st);
    drawMiniFaceCard(g, 10, 42, 122, 158, st.tick, spark ? 1 : 0, spark);
    char lv[32]; snprintf(lv, sizeof(lv), "LV.%u %s", fs.level, nasha::face_studio::getLevelTitle(fs.level));
    g.textC(71, 166, lv, kCyan, 1, 112);
    g.fillRoundRect(24, 182, 94, 6, 3, kMidnight);
    g.fillRoundRect(24, 182, std::max(5, static_cast<int>(((fs.xp % 100U) * 94U) / 100U)), 6, 3, kMint);

    const char* kT[4] = {"FACES", "EVOLVE", "GARDEN", "BADGES"};
    for (int i = 0; i < 4; ++i) {
        int x = 140 + (i % 2) * 88;
        int y = 42 + (i / 2) * 62;
        g.card(x, y, 82, 56, 10, i == 0);
        drawFaceStudioTileIcon(g, x + 41, y + 20, i);
        g.textC(x + 41, y + 40, kT[i], kPearl, 1, 76);
        if (i == 1 && nasha::face_studio::hasPendingActionDot()) {
            g.fillCircle(x + 74, y + 8, 4, kRed);
        }
    }
    bool canC = nasha::face_studio::canCheckInToday();
    g.card(140, 168, 170, 32, 10, canC);
    if (canC) g.strokeRoundRect(140, 168, 170, 32, 10, kAmber, 220);
    char ciLbl[36];
    snprintf(ciLbl, sizeof(ciLbl), canC ? "CHECK-IN DAY %d!" : "CHECKED IN (D%u)", canC ? nasha::face_studio::getNextCheckInDay() : fs.careStreak);
    g.textC(225, 180, ciLbl, canC ? kAmber : kMint, 1, 158);
    drawFooter(g, st, nasha::face_studio::getLevelTitle(fs.level), 0, 0);
}

static void drawGameIcon(const Gfx& g, int cx, int cy, nasha::arcade::GameId gid) {
    using G = nasha::arcade::GameId;
    switch (gid) {
        case G::SNAKE:
            g.fillRoundRect(cx - 12, cy - 6, 14, 5, 2, kMint);
            g.fillRoundRect(cx - 2, cy - 6, 5, 13, 2, kMint);
            g.fillRoundRect(cx - 12, cy + 3, 15, 5, 2, kCyan);
            g.fillCircle(cx + 9, cy - 2, 4, kRed);
            break;
        case G::TETRIS:
            g.fillRect(cx - 10, cy - 8, 7, 7, kCyan);
            g.fillRect(cx - 3, cy - 8, 7, 7, kCyan);
            g.fillRect(cx + 4, cy - 8, 7, 7, kAmber);
            g.fillRect(cx - 3, cy - 1, 7, 7, kViolet);
            g.fillRect(cx + 4, cy - 1, 7, 7, kAmber);
            g.fillRect(cx - 10, cy + 1, 7, 7, kRose);
            break;
        case G::FLAPPY:
            g.fillRect(cx + 5, cy - 9, 6, 18, kMint);
            g.fillCircle(cx - 4, cy, 7, kAmber);
            g.fillRect(cx + 1, cy - 1, 5, 3, kRed);
            g.fillCircle(cx - 1, cy - 2, 1, kMidnight);
            break;
        case G::GAME_2048:
            g.fillRoundRect(cx - 11, cy - 9, 10, 9, 2, kViolet);
            g.fillRoundRect(cx + 1, cy - 9, 10, 9, 2, kCyan);
            g.fillRoundRect(cx - 11, cy + 1, 10, 9, 2, kRose);
            g.fillRoundRect(cx + 1, cy + 1, 10, 9, 2, kAmber);
            break;
        case G::BREAKER:
            g.fillRect(cx - 12, cy - 8, 7, 4, kRose);
            g.fillRect(cx - 4, cy - 8, 7, 4, kAmber);
            g.fillRect(cx + 4, cy - 8, 7, 4, kCyan);
            g.fillCircle(cx, cy, 3, kPearl);
            g.fillRoundRect(cx - 10, cy + 6, 20, 4, 2, kMint);
            break;
        case G::INVADERS:
            g.fillRect(cx - 8, cy - 5, 16, 8, kRose);
            g.fillRect(cx - 5, cy - 8, 3, 3, kRose);
            g.fillRect(cx + 2, cy - 8, 3, 3, kRose);
            g.fillRect(cx - 5, cy - 3, 3, 3, kMidnight);
            g.fillRect(cx + 2, cy - 3, 3, 3, kMidnight);
            g.fillRect(cx - 1, cy + 5, 2, 5, kAmber);
            break;
        case G::MEMORY:
            g.fillRoundRect(cx - 11, cy - 8, 10, 16, 2, kViolet);
            g.fillRoundRect(cx + 1, cy - 8, 10, 16, 2, kCyan);
            g.heart(cx - 6, cy, 2, kRose, 255);
            g.fillCircle(cx + 6, cy, 2, kAmber);
            break;
        case G::TICTACTOE:
            g.fillRect(cx - 10, cy - 3, 20, 1, kLavender);
            g.fillRect(cx - 10, cy + 3, 20, 1, kLavender);
            g.fillRect(cx - 3, cy - 9, 1, 18, kLavender);
            g.fillRect(cx + 3, cy - 9, 1, 18, kLavender);
            g.fillCircle(cx - 7, cy - 6, 2, kCyan);
            g.fillCircle(cx + 7, cy + 6, 2, kRose);
            break;
        case G::RUNNER:
            g.fillRect(cx - 13, cy + 7, 26, 2, kLavender);
            g.fillCircle(cx - 4, cy - 5, 3, kCyan);
            g.fillRect(cx - 6, cy - 1, 5, 7, kCyan);
            g.fillRect(cx + 4, cy + 1, 6, 6, kRose);
            break;
        case G::RHYTHM:
            g.fillRect(cx - 10, cy + 2, 4, 6, kCyan);
            g.fillRect(cx - 4, cy - 4, 4, 12, kViolet);
            g.fillRect(cx + 2, cy - 7, 4, 15, kRose);
            g.fillRect(cx + 8, cy - 1, 4, 9, kMint);
            break;
        case G::SIMON:
            g.fillRoundRect(cx - 10, cy - 8, 9, 8, 3, kCyan);
            g.fillRoundRect(cx + 1, cy - 8, 9, 8, 3, kAmber);
            g.fillRoundRect(cx - 10, cy + 1, 9, 8, 3, kMint);
            g.fillRoundRect(cx + 1, cy + 1, 9, 8, 3, kRose);
            break;
        case G::RACING:
            g.fillRect(cx - 10, cy - 9, 20, 18, kPlumGlass);
            g.fillRect(cx - 1, cy - 7, 2, 5, kPearl);
            g.fillRect(cx - 1, cy + 2, 2, 5, kPearl);
            g.fillRoundRect(cx - 5, cy - 5, 10, 12, 3, kCyan);
            g.fillRect(cx - 3, cy - 2, 6, 3, kMidnight);
            break;
        case G::CHESS:
            g.fillRect(cx - 8, cy + 5, 16, 4, kAmber);
            g.fillRect(cx - 6, cy - 2, 12, 7, kPearl);
            g.fillRect(cx - 8, cy - 7, 3, 5, kAmber);
            g.fillRect(cx - 1, cy - 9, 3, 7, kAmber);
            g.fillRect(cx + 5, cy - 7, 3, 5, kAmber);
            break;
        case G::SUDOKU:
        default:
            g.strokeRoundRect(cx - 10, cy - 9, 20, 18, 2, kPearl);
            g.fillRect(cx - 3, cy - 9, 1, 18, kCyan);
            g.fillRect(cx + 3, cy - 9, 1, 18, kCyan);
            g.fillRect(cx - 10, cy - 3, 20, 1, kCyan);
            g.fillRect(cx - 10, cy + 3, 20, 1, kCyan);
            break;
    }
}

static void drawArcade(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 175);
    char hdr[32]; snprintf(hdr, sizeof(hdr), "ARCADE (%u/3)", s_page + 1);
    drawHeader(g, hdr, true, st);
    int start = s_page * 6;
    for (int i = 0; i < 6 && (start + i) < 14; ++i) {
        auto gid = static_cast<nasha::arcade::GameId>(start + i + 1);
        int x = 10 + (i % 3) * 102, y = 46 + (i / 3) * 78;
        g.card(x, y, 96, 68, 12, i == 0);
        drawGameIcon(g, x + 48, y + 22, gid);
        g.textC(x + 48, y + 40, nasha::arcade::getGameName(gid), kPearl, 1, 88);
        char hi[20]; snprintf(hi, sizeof(hi), "HI:%lu", static_cast<unsigned long>(nasha::arcade::getHighScore(gid)));
        g.textC(x + 48, y + 54, hi, kMutedText, 1, 88);
    }
    drawFooter(g, st, "14 GAMES", s_page, 3);
}

static void drawMonthCalendarGrid(const Gfx& g, int x, int y, int cellW, int cellH, bool showDow) {
    time_t now = 0; time(&now);
    if (now <= 1700000000) {
        g.textC(x + cellW * 3 + cellW / 2, y + 48, "SYNCING DATE...", kMutedText, 1, 128);
        return;
    }
    struct tm ti = {}; localtime_r(&now, &ti);
    int year = ti.tm_year + 1900;
    int mon = ti.tm_mon + 1;
    int today = ti.tm_mday;
    int dim = daysInMonth(year, mon);
    int firstCol = firstWeekdayOfMonth(year, mon);
    static const char* kM[12] = {"JAN","FEB","MAR","APR","MAY","JUN","JUL","AUG","SEP","OCT","NOV","DEC"};
    char mh[24]; snprintf(mh, sizeof(mh), "%s %d", kM[ti.tm_mon % 12], year);
    g.textC(x + (cellW * 7) / 2, y, mh, kCyan, 1, cellW * 7);
    int gridY = y + 14;
    if (showDow) {
        static const char* kD[7] = {"S","M","T","W","T","F","S"};
        for (int c = 0; c < 7; ++c) g.text(x + c * cellW + 4, gridY, kD[c], kLavender, 1, cellW);
        gridY += 14;
    }
    for (int d = 1; d <= dim; ++d) {
        int slot = firstCol + (d - 1);
        int col = slot % 7, row = slot / 7;
        int dx = x + col * cellW, dy = gridY + row * cellH;
        if (d == today) g.fillRoundRect(dx - 1, dy - 2, cellW - 2, cellH - 3, 4, kCyan, 230);
        char ds[12]; snprintf(ds, sizeof(ds), "%d", d);
        g.text(dx + (d < 10 ? 4 : 1), dy + 1, ds, d == today ? kMidnight : kPearl, 1, cellW);
    }
}

static void drawPlannerSubList(const Gfx& g, const RuntimeStatus& st) {
    if (s_plannerSub == 7) {
        drawHeader(g, "CALENDAR", true, st);
        g.card(18, 44, 284, 156, 12, true);
        drawMonthCalendarGrid(g, 36, 52, 36, 20, true);
        drawFooter(g, st, "BACK", 0, 0);
        return;
    }
    if (s_plannerSub == 0) {
        auto rems = nasha::sync::listActiveReminders();
        int pages = std::max(1, static_cast<int>((rems.size() + 3) / 4));
        if (s_plannerSubPage >= pages) s_plannerSubPage = pages - 1;
        drawHeader(g, "REMINDERS (TAP=DONE)", true, st);
        if (rems.empty()) {
            g.card(28, 70, 264, 78, 12, false);
            g.textC(160, 102, "NO ACTIVE REMINDERS", kMint, 1, 240);
        } else {
            int start = s_plannerSubPage * 4;
            for (int i = 0; i < 4 && (start + i) < static_cast<int>(rems.size()); ++i) {
                const auto& r = rems[start + i];
                int y = 44 + i * 39;
                g.card(12, y, 296, 33, 8, i == 0);
                g.fillCircle(26, y + 16, 5, kCyan, 210);
                g.text(38, y + 7, r.title.c_str(), kPearl, 1, 254);
                char dt[48]; snprintf(dt, sizeof(dt), "%s %s", r.date.c_str(), r.timeStr.c_str());
                g.text(38, y + 19, dt, kLavender, 1, 254);
            }
        }
        drawFooter(g, st, "TAP DONE", s_plannerSubPage, pages);
        return;
    }
    std::vector<nasha::hub::PlannerItem> items;
    const char* title = "LIST";
    if (s_plannerSub == 1) { title = "ALERTS"; items = nasha::hub::getAlerts(); }
    else if (s_plannerSub == 2) { title = "MISSED CALLS"; items = nasha::hub::getMissedCalls(); }
    else if (s_plannerSub == 3) { title = "BIRTHDAYS"; items = nasha::hub::getBirthdays(); }
    else if (s_plannerSub == 4) { title = "ANNIVERSARY"; items = nasha::hub::getAnniversaries(); }
    else if (s_plannerSub == 5) { title = "NOTES"; items = nasha::hub::getNotes(); }
    else if (s_plannerSub == 6) { title = "TO-DO LIST"; items = nasha::hub::getTodos(); }
    int pages = std::max(1, static_cast<int>((items.size() + 3) / 4));
    if (s_plannerSubPage >= pages) s_plannerSubPage = pages - 1;
    drawHeader(g, title, true, st);
    if (items.empty()) {
        g.card(28, 70, 264, 78, 12, false);
        g.textC(160, 102, "NO SYNCED ITEMS YET", kMutedText, 1, 240);
    } else {
        int start = s_plannerSubPage * 4;
        for (int i = 0; i < 4 && (start + i) < static_cast<int>(items.size()); ++i) {
            const auto& it = items[start + i];
            int y = 44 + i * 39;
            g.card(12, y, 296, 33, 8, i == 0);
            g.text(24, y + 7, it.title.c_str(), kPearl, 1, 268);
            if (!it.sub.empty()) g.text(24, y + 19, it.sub.c_str(), kCyan, 1, 268);
        }
    }
    drawFooter(g, st, "BACK", s_plannerSubPage, pages);
}

static void drawPlanner(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 175);
    if (s_plannerSub >= 0) { drawPlannerSubList(g, st); return; }
    drawHeader(g, "PLANNER", true, st);
    g.card(10, 46, 148, 150, 12, true);
    drawMonthCalendarGrid(g, 18, 54, 19, 17, true);
    static const char* kR0[4] = {"REMINDERS", "ALERTS", "MISSED CALLS", "BIRTHDAYS"};
    static const char* kR1[4] = {"ANNIVERSARY", "NOTES", "TO-DO LIST", "CALENDAR"};
    const char* const* rows = (s_page == 0) ? kR0 : kR1;
    for (int i = 0; i < 4; ++i) {
        int y = 46 + i * 38;
        g.card(168, y, 142, 32, 8, false);
        g.text(180, y + 12, rows[i], kPearl, 1, 120);
    }
    drawFooter(g, st, "TAP ROW", s_page, 2);
}

static void drawDeviceCentre(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 175);
    if (s_dcSub == 0) {
        drawHeader(g, "SYSTEM DETAILS", true, st);
        uint8_t mac[6] = {}; esp_read_mac(mac, ESP_MAC_WIFI_STA);
        char l1[48], l2[48], l3[48], l4[48];
        uint32_t up = static_cast<uint32_t>(esp_timer_get_time() / 1000000LL);
        snprintf(l1, sizeof(l1), "MAC %02X:%02X:%02X:%02X:%02X:%02X", mac[0],mac[1],mac[2],mac[3],mac[4],mac[5]);
        snprintf(l2, sizeof(l2), "IP %s  (%ddBm)", st.wifiConnected ? st.ipStr : "OFF", nasha::wifi::getRssi());
        snprintf(l3, sizeof(l3), "UP %luh %lum %lus", static_cast<unsigned long>(up / 3600), static_cast<unsigned long>((up % 3600) / 60), static_cast<unsigned long>(up % 60));
        snprintf(l4, sizeof(l4), "INT:%uKB DMA:%uKB PS:%uKB",
                 static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT) / 1024U),
                 static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL) / 1024U),
                 static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) / 1024U));
        g.card(12, 46, 296, 150, 12, true);
        g.text(24, 62, l1, kCyan, 1, 272);
        g.text(24, 86, l2, kPearl, 1, 272);
        std::string ssid = nasha::wifi::getSsid();
        char lssid[48]; snprintf(lssid, sizeof(lssid), "SSID: %s", ssid.empty() ? "--" : ssid.c_str());
        g.text(24, 110, lssid, kLavender, 1, 272);
        g.text(24, 134, l3, kMint, 1, 272);
        g.text(24, 158, l4, kAmber, 1, 272);
        drawFooter(g, st, "FIND PHN", 0, 0);
        return;
    }
    drawHeader(g, "DEVICE CENTRE", true, st);
    const auto& ph = nasha::hub::getPhoneInfo();
    auto sd = nasha::sd::getSpaceInfo();
    float chipT = 0; bool hasT = nasha::hub::getChipTempC(chipT);
    char phBatt[24], sdStr[24], tStr[24], rssi[24], psram[24];
    if (ph.valid && ph.batteryPct >= 0) snprintf(phBatt, sizeof(phBatt), "%d%%%s", ph.batteryPct, ph.charging ? "+" : "");
    else snprintf(phBatt, sizeof(phBatt), "--");
    if (sd.mounted) snprintf(sdStr, sizeof(sdStr), "%lluMB", static_cast<unsigned long long>((sd.totalBytes - sd.usedBytes) / (1024ULL * 1024ULL)));
    else snprintf(sdStr, sizeof(sdStr), "NO SD");
    if (hasT) snprintf(tStr, sizeof(tStr), "%.1fC", chipT);
    else snprintf(tStr, sizeof(tStr), "N/A");
    snprintf(rssi, sizeof(rssi), st.wifiConnected ? "%ddBm" : "OFF", nasha::wifi::getRssi());
    snprintf(psram, sizeof(psram), "%.1fMB", heap_caps_get_free_size(MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) / (1024.0f * 1024.0f));
    const char* labels[6] = {"PHONE BATT", "CHIP TEMP", "WIFI RSSI", "SD FREE", "PSRAM FREE", "RELAY"};
    const char* vals[6] = {phBatt, tStr, rssi, sdStr, psram, st.relayConnected ? "ONLINE" : "OFFLINE"};
    uint16_t cols[6] = {ph.valid ? kMint : kMutedText, hasT ? kCyan : kMutedText, st.wifiConnected ? kCyan : kAmber, sd.mounted ? kMint : kAmber, kLavender, st.relayConnected ? kMint : kAmber};
    for (int i = 0; i < 6; ++i) {
        int x = 10 + (i % 3) * 102, y = 46 + (i / 3) * 76;
        g.card(x, y, 96, 68, 12, false);
        g.textC(x + 48, y + 18, labels[i], kLavender, 1, 88);
        g.textC(x + 48, y + 38, vals[i], cols[i], 1, 88);
    }
    drawFooter(g, st, "FIND PHN", 0, 0);
}

static void drawEnvironment(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 175);
    const auto& env = nasha::hub::getEnvInfo();
    char hdr[36];
    if (env.valid && !env.city.empty()) snprintf(hdr, sizeof(hdr), "ENV: %s (%u/2)", env.city.c_str(), s_page + 1);
    else snprintf(hdr, sizeof(hdr), "ENVIRONMENT (%u/2)", s_page + 1);
    drawHeader(g, hdr, true, st);
    char vTemp[24], vHum[24], vSun[32], vMoon[24], vUv[24], vAqi[24];
    if (env.valid) {
        snprintf(vTemp, sizeof(vTemp), "%.1f C", env.tempC);
        snprintf(vHum, sizeof(vHum), "%d%%", env.humidityPct);
        snprintf(vSun, sizeof(vSun), "%s/%s", env.sunrise.empty() ? "--" : env.sunrise.c_str(), env.sunset.empty() ? "--" : env.sunset.c_str());
        snprintf(vMoon, sizeof(vMoon), "%s", env.moonPhase.empty() ? "--" : env.moonPhase.c_str());
        if (env.uvIndex >= 0) snprintf(vUv, sizeof(vUv), "UV %.1f", env.uvIndex); else snprintf(vUv, sizeof(vUv), "--");
        if (env.aqi >= 0) snprintf(vAqi, sizeof(vAqi), "AQI %d", env.aqi); else snprintf(vAqi, sizeof(vAqi), "--");
    } else {
        std::strcpy(vTemp, "--"); std::strcpy(vHum, "--"); std::strcpy(vSun, "--");
        std::strcpy(vMoon, "--"); std::strcpy(vUv, "--"); std::strcpy(vAqi, "--");
    }
    const char* labels[8] = {"TEMP (OUT)", "HUMIDITY", "LIGHT SENS", "MOTION", "SUNRISE/SET", "MOON PHASE", "UV INDEX", "AIR QUALITY"};
    const char* vals[8] = {vTemp, vHum, "NO SENSOR", "NO SENSOR", vSun, vMoon, vUv, vAqi};
    int start = s_page * 4;
    for (int i = 0; i < 4; ++i) {
        int idx = start + i, x = 10 + (i % 2) * 154, y = 46 + (i / 2) * 78;
        g.card(x, y, 146, 70, 12, false);
        g.textC(x + 73, y + 18, labels[idx], kLavender, 1, 134);
        bool live = env.valid && idx != 2 && idx != 3;
        g.textC(x + 73, y + 38, vals[idx], live ? kMint : kMutedText, 1, 134);
    }
    drawFooter(g, st, "REFRESH", s_page, 2);
}

static void drawSettingsSub(const Gfx& g, const RuntimeStatus& st) {
    if (s_settingsSub == 0) {
        drawHeader(g, "WIFI & SCAN", true, st);
        std::string ssid = nasha::wifi::getSsid();
        char cur[56]; snprintf(cur, sizeof(cur), "%s | %s (%ddBm)", ssid.empty() ? "OFFLINE" : ssid.c_str(), st.wifiConnected ? st.ipStr : "NO IP", nasha::wifi::getRssi());
        g.card(12, 44, 296, 28, 8, st.wifiConnected);
        g.text(22, 54, cur, st.wifiConnected ? kMint : kAmber, 1, 276);
        if (s_wifiCount == 0) {
            g.card(12, 78, 296, 82, 10, false);
            g.textC(160, 114, s_wifiScanned ? "NO 2.4GHZ NETWORKS FOUND" : "TAP SCAN BELOW", kMutedText, 1, 270);
        } else {
            for (int i = 0; i < s_wifiCount && i < 4; ++i) {
                int y = 78 + i * 21;
                g.card(12, y, 296, 19, 5, false);
                g.text(22, y + 6, s_wifiList[i].ssid, kPearl, 1, 188);
                char sig[24]; snprintf(sig, sizeof(sig), "%ddBm %s", s_wifiList[i].rssi, s_wifiList[i].open ? "OPEN" : "SEC");
                g.text(214, y + 6, sig, s_wifiList[i].rssi > -68 ? kMint : kAmber, 1, 88);
            }
        }
        g.card(12, 168, 142, 30, 8, true); g.textC(83, 179, "SCAN WIFI", kCyan, 1, 128);
        g.card(166, 168, 142, 30, 8, false); g.textC(237, 179, "START AP MODE", kAmber, 1, 128);
        drawFooter(g, st, "BACK", 0, 0);
        return;
    }
    if (s_settingsSub == 1) {
        drawHeader(g, "BLUETOOTH", true, st);
        const auto& ph = nasha::hub::getPhoneInfo();
        g.card(14, 56, 292, 118, 12, ph.valid && ph.btConnected);
        g.textC(160, 80, (ph.valid && ph.btConnected) ? "PHONE BT: CONNECTED" : "PHONE BT: NOT LINKED", (ph.valid && ph.btConnected) ? kMint : kMutedText, 1, 260);
        g.textC(160, 108, ph.btName.empty() ? "NO DEVICE NAME" : ph.btName.c_str(), kCyan, 1, 260);
        g.textC(160, 136, "ESP32 USES WIFI + RELAY", kLavender, 1, 260);
        drawFooter(g, st, "BACK", 0, 0);
        return;
    }
    if (s_settingsSub == 4) {
        drawHeader(g, "AI BACKEND", true, st);
        g.card(14, 56, 292, 118, 12, st.relayConnected);
        g.textC(160, 80, "TRANSPORT: CLOUDFLARE WSS", kCyan, 1, 260);
        g.textC(160, 106, st.relayConnected ? "STATUS: CONNECTED" : "STATUS: RECONNECTING", st.relayConnected ? kMint : kAmber, 1, 260);
        g.textC(160, 134, "TTS: KOKORO ADPCM 4:1", kLavender, 1, 260);
        drawFooter(g, st, "BACK", 0, 0);
        return;
    }
    if (s_settingsSub == 5) {
        drawHeader(g, "WAKE WORD", true, st);
        auto d = nasha::wake::getDiagnostics();
        auto c = nasha::wake::getConfig();
        char l1[48], l2[48], l3[48];
        snprintf(l1, sizeof(l1), "PHRASE: \"NASHA\" (MULTINET6)");
        snprintf(l2, sizeof(l2), "TRIGGERS: %lu   CONT: %s", static_cast<unsigned long>(d.triggerCount), c.continuousListening ? "ON" : "OFF");
        snprintf(l3, sizeof(l3), "NOISE: %.0f  MIN RMS: %.0f", d.noiseFloorRms, c.minTriggerRms);
        g.card(14, 56, 292, 118, 12, true);
        g.textC(160, 82, l1, kCyan, 1, 268);
        g.textC(160, 110, l2, kMint, 1, 268);
        g.textC(160, 138, l3, kLavender, 1, 268);
        drawFooter(g, st, "BACK", 0, 0);
        return;
    }
    if (s_settingsSub == 11) {
        drawHeader(g, "RELAY & PAIRING", true, st);
        g.card(12, 38, 296, 62, 10, st.relayConnected);
        g.textC(160, 48, st.relayConnected ? "NASHA RELAY: ONLINE" : "NASHA RELAY: OFFLINE", st.relayConnected ? kMint : kAmber, 1, 276);
        g.textC(160, 65, st.appOnline ? "PHONE APP: ONLINE" : "PHONE APP: STANDBY", st.appOnline ? kCyan : kMutedText, 1, 276);
        g.textC(160, 82, "AUTO LAN <-> RELAY ENABLED", kLavender, 1, 276);

        // Live 6-character pairing codes card (for connecting new phones without GPIO pins!)
        auto ls = nasha::lbra_audio::getStats();
        g.card(12, 106, 296, 52, 10, s_relayPairCode[0] != '\0');
        char pcLine[40];
        if (s_relayPairBusy) snprintf(pcLine, sizeof(pcLine), "PAIR: GENERATING...");
        else if (s_relayPairCode[0]) snprintf(pcLine, sizeof(pcLine), "PAIR: %s", s_relayPairCode);
        else snprintf(pcLine, sizeof(pcLine), "PAIR: TAP BUTTON BELOW");
        g.textC(160, (!s_relayPairBusy && s_relayPairCode[0]) ? 114 : 118, pcLine,
                (!s_relayPairBusy && s_relayPairCode[0]) ? kAmber : kPearl,
                (!s_relayPairBusy && s_relayPairCode[0]) ? 2 : 1, 280);

        char acLine[40];
        if (s_audioPairBusy) snprintf(acLine, sizeof(acLine), "AUDIO: GENERATING...");
        else if (ls.pairingCode[0]) snprintf(acLine, sizeof(acLine), "AUDIO: %s (%s)", ls.pairingCode, ls.paired ? "PAIRED" : "NEW");
        else snprintf(acLine, sizeof(acLine), "AUDIO: TAP RIGHT FOR STREAM");
        g.textC(160, 138, acLine, ls.pairingCode[0] ? kCyan : kMutedText, 1, 280);

        // Two matching glass pill buttons (no GPIO pins needed!)
        g.card(12, 166, 144, 34, 10, !s_relayPairBusy);
        g.textC(84, 179, s_relayPairBusy ? "WAIT..." : "NEW PAIR CODE", kMint, 1, 132);
        g.card(164, 166, 144, 34, 10, !s_audioPairBusy);
        g.textC(236, 179, s_audioPairBusy ? "WAIT..." : "AUDIO CODE", kCyan, 1, 132);

        drawFooter(g, st, "BACK", 0, 0);
        return;
    }
    if (s_settingsSub == 12) {
        drawHeader(g, "SD STORAGE", true, st);
        if (!s_sdCacheValid) refreshSdStorageCache(false);
        const auto& sd = s_sdSpaceCache;
        if (!sd.mounted) {
            g.card(14, 52, 292, 108, 12, false);
            g.textC(160, 74, "NO MICROSD CARD MOUNTED", kAmber, 1, 260);
            char eb[48]; snprintf(eb, sizeof(eb), "ERR: %s", esp_err_to_name(s_sdLastErr));
            g.textC(160, 98, eb, kRed, 1, 260);
            g.textC(160, 122, "SPI3: CS15 SCK21 MOSI47 MISO2", kLavender, 1, 268);
        } else {
            uint64_t freeMb = (sd.totalBytes > sd.usedBytes) ? (sd.totalBytes - sd.usedBytes) / (1024ULL * 1024ULL) : 0;
            uint64_t totMb = sd.totalBytes / (1024ULL * 1024ULL);
            uint64_t usedMb = sd.usedBytes / (1024ULL * 1024ULL);
            char sum[72]; snprintf(sum, sizeof(sum), "FREE %lluMB / %lluMB (USED %lluMB)",
                                   static_cast<unsigned long long>(freeMb), static_cast<unsigned long long>(totMb), static_cast<unsigned long long>(usedMb));
            g.card(12, 44, 296, 28, 8, true);
            g.textC(160, 54, sum, kMint, 1, 280);
            static const char* kDirs[6] = {"photos", "gifs", "tones", "replies", "themes", "games"};
            for (int i = 0; i < 6; ++i) {
                const auto& fs = s_sdFolderCache[i];
                int x = 12 + (i % 2) * 151, y = 78 + (i / 2) * 29;
                char row[36];
                uint64_t kb = fs.totalBytes / 1024ULL;
                if (kb >= 1024) snprintf(row, sizeof(row), "%s:%lu (%.1fM)", kDirs[i], static_cast<unsigned long>(fs.fileCount), kb / 1024.0f);
                else snprintf(row, sizeof(row), "%s:%lu (%lluK)", kDirs[i], static_cast<unsigned long>(fs.fileCount), static_cast<unsigned long long>(kb));
                g.card(x, y, 145, 25, 6, false);
                g.text(x + 8, y + 9, row, kPearl, 1, 130);
            }
        }
        g.card(80, 170, 160, 30, 8, true);
        g.textC(160, 181, "RESCAN SD CARD", kCyan, 1, 146);
        drawFooter(g, st, "BACK", 0, 0);
        return;
    }
    drawHeader(g, "ABOUT LOVEBOT", true, st);
    uint8_t mac[6] = {}; esp_read_mac(mac, ESP_MAC_WIFI_STA);
    const auto& id = nasha::sync::getIdentity();
    char lm[48], lf[48], lb[48], lp[48];
    snprintf(lm, sizeof(lm), "MAC %02X:%02X:%02X:%02X:%02X:%02X", mac[0],mac[1],mac[2],mac[3],mac[4],mac[5]);
    snprintf(lf, sizeof(lf), "ESP-IDF %s", IDF_VER);
    snprintf(lb, sizeof(lb), "BOT: %s  USER: %s", id.botName.c_str(), id.userNickname.c_str());
    snprintf(lp, sizeof(lp), "FW BUILD: %s", __DATE__);
    g.card(12, 46, 296, 148, 12, true);
    g.text(24, 64, "LOVEBOT ESP32-S3 N16R8", kCyan, 1, 272);
    g.text(24, 88, lf, kPearl, 1, 272);
    g.text(24, 112, lp, kLavender, 1, 272);
    g.text(24, 136, lm, kMint, 1, 272);
    g.text(24, 160, lb, kAmber, 1, 272);
    drawFooter(g, st, "BACK", 0, 0);
}

static void drawSettings(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 175);
    if (s_settingsSub >= 0) { drawSettingsSub(g, st); return; }
    char hdr[32]; snprintf(hdr, sizeof(hdr), "SETTINGS (%u/4)", s_page + 1);
    drawHeader(g, hdr, true, st);
    const auto& ph = nasha::hub::getPhoneInfo();
    auto sd = nasha::sd::getSpaceInfo();
    char vWifi[40], vBt[24], vVol[24], vBrt[24], vCont[24], vSlp[20], vSd[24];
    snprintf(vWifi, sizeof(vWifi), "%s", st.wifiConnected ? st.ipStr : "OFFLINE");
    snprintf(vBt, sizeof(vBt), "%s", (ph.valid && ph.btConnected) ? "PHONE BT" : "N/A");
    snprintf(vVol, sizeof(vVol), "%d%%", st.volumePct);
    snprintf(vBrt, sizeof(vBrt), "%u%%", s_cfg.brightnessPct);
    snprintf(vCont, sizeof(vCont), "%s", nasha::wake::getConfig().continuousListening ? "ON" : "OFF");
    if (s_sleepMin == 0) std::strcpy(vSlp, "ALWAYS ON");
    else snprintf(vSlp, sizeof(vSlp), "%u MIN", s_sleepMin);
    if (sd.mounted) {
        uint64_t freeMb = (sd.totalBytes > sd.usedBytes) ? (sd.totalBytes - sd.usedBytes) / (1024ULL * 1024ULL) : 0;
        if (freeMb >= 1024) snprintf(vSd, sizeof(vSd), "%.1f GB FREE", freeMb / 1024.0f);
        else snprintf(vSd, sizeof(vSd), "%llu MB FREE", static_cast<unsigned long long>(freeMb));
    } else snprintf(vSd, sizeof(vSd), "NO SD (TAP)");
    const char* keys[15] = {"WIFI","BLUETOOTH","BRIGHTNESS","AUDIO VOL","AI BACKEND","WAKE WORD","CONT LISTEN","LANGUAGE","THEMES","SLEEP MODE","TOUCH CAL","RELAY","STORAGE","ABOUT","TOUCH PADS"};
    const char* vals[15] = {vWifi, vBt, vBrt, vVol, "TINY+CLOUD", "NASHA", vCont, nasha::tiny_ai::getLangModeName(nasha::tiny_ai::getLangMode()), getWallpaperName(s_cfg.wallpaper), vSlp, nasha::touch::isReady() ? "TAP CAL" : "NO TOUCH", st.relayConnected ? "ONLINE" : "OFFLINE", vSd, "INFO >", s_touchPadsEnabled ? "ON" : "OFF"};
    int start = s_page * 4;
    for (int i = 0; i < 4 && (start + i) < 15; ++i) {
        int y = 44 + i * 39;
        g.card(12, y, 296, 33, 8, false);
        g.text(24, y + 13, keys[start + i], kPearl, 1, 140);
        int vw = static_cast<int>(std::strlen(vals[start + i])) * 6;
        g.text(296 - vw, y + 13, vals[start + i], kCyan, 1, 130);
    }
    drawFooter(g, st, "TAP ROW", s_page, 4);
}

static void drawAlerts(const Gfx& g, const RuntimeStatus& st) {
    renderWallpaper(g.fb, g.w, g.h, s_cfg.wallpaper, st.tick / 2, s_cfg.loopAnim);
    g.fillRectA(0, 0, g.w, g.h, kMidnight, 175);
    auto alerts = nasha::hub::getAlerts();
    if (s_alertSel >= 0 && static_cast<size_t>(s_alertSel) < alerts.size()) {
        const auto& a = alerts[s_alertSel];
        drawHeader(g, "ALERT DETAIL", true, st);
        g.card(12, 46, 296, 104, 12, true);
        g.text(24, 56, a.title.c_str(), kCyan, 1, 272);
        g.fillRectA(24, 70, 272, 1, kCyan, 90);
        g.textWrapped(24, 78, a.sub.c_str(), kPearl, 2, 272, 3, 21);
        g.card(80, 160, 160, 34, 10, true);
        g.textC(160, 173, "DISMISS ALERT", kRed, 1, 146);
        drawFooter(g, st, "BACK", 0, 0);
        return;
    }
    drawHeader(g, "ALERTS", true, st);
    if (!alerts.empty()) {
        // Dedicated top-right X Clear-All pill (never collides with center Home button!)
        g.fillRoundRect(272, 7, 38, 22, 6, rgb565(92, 26, 42), 230);
        g.strokeRoundRect(272, 7, 38, 22, 6, kRed, 220);
        g.textC(291, 14, "X", kRed, 1, 20);
    }
    if (alerts.empty()) {
        char rem[40]; snprintf(rem, sizeof(rem), "ACTIVE REMINDERS: %d", nasha::sync::getActiveReminderCount());
        g.card(12, 48, 296, 56, 12, true);
        g.text(24, 62, rem, kCyan, 1, 270);
        g.text(24, 82, "FILTERED BY CONTROL MANAGER", kLavender, 1, 270);
        g.card(12, 118, 296, 56, 12, false);
        g.text(24, 132, st.relayConnected ? "RELAY: CONNECTED" : "RELAY: OFFLINE", kPearl, 1, 270);
        g.text(24, 152, "SWIPE HOME ANYTIME", kMutedText, 1, 270);
        drawFooter(g, st, "0/0", 0, 0);
    } else {
        int pages = std::max(1, static_cast<int>((alerts.size() + 3) / 4));
        if (s_alertsPage >= pages) s_alertsPage = pages - 1;
        int start = s_alertsPage * 4;
        for (int i = 0; i < 4 && (start + i) < static_cast<int>(alerts.size()); ++i) {
            const auto& a = alerts[start + i];
            int y = 44 + i * 39;
            uint16_t tCol = kCyan;
            if (a.title.rfind("Missed Call", 0) == 0) tCol = kAmber;
            else if (a.title.rfind("WhatsApp", 0) == 0) tCol = kMint;
            g.card(12, y, 296, 33, 8, i == 0);
            g.text(24, y + 7, a.title.c_str(), tCol, 1, 232);
            g.text(24, y + 19, a.sub.c_str(), kPearl, 1, 232);
            // Crisp per-row X dismiss pill
            g.fillRoundRect(272, y + 6, 26, 21, 5, kMidnight, 210);
            g.strokeRoundRect(272, y + 6, 26, 21, 5, kRed, 160);
            g.textC(285, y + 13, "X", kRed, 1, 16);
        }
        char pg[24]; snprintf(pg, sizeof(pg), "%d/%d", s_alertsPage + 1, pages);
        drawFooter(g, st, pg, s_alertsPage, pages);
        if (pages > 1) {
            // Visible < and > paging arrows flanking the Home icon
            g.fillRoundRect(68, 213, 38, 22, 6, kPlumGlass, 230);
            g.textC(87, 220, "<", kCyan, 1, 20);
            g.fillRoundRect(214, 213, 38, 22, 6, kPlumGlass, 230);
            g.textC(233, 220, ">", kCyan, 1, 20);
        }
    }
}

static void drawToast(const Gfx& g) {
    if (!s_toastMsg[0]) return;
    if ((esp_timer_get_time() / 1000LL) >= s_toastUntilMs) { s_toastMsg[0] = '\0'; return; }
    int tw = std::min(280, static_cast<int>(std::strlen(s_toastMsg)) * 6 + 24);
    int tx = (g.w - tw) / 2;
    g.fillRoundRect(tx, 174, tw, 24, 8, kMidnight, 235);
    g.strokeRoundRect(tx, 174, tw, 24, 8, kCyan, 220);
    g.textC(g.w / 2, 182, s_toastMsg, kCyan, 1, tw - 12);
}

void renderScreen(uint16_t* fb, uint16_t w, uint16_t h, const RuntimeStatus& st) {
    if (!fb) return;
    if (nasha::arcade::isActive()) {
        nasha::arcade::tickAndRender(fb, w, h, static_cast<uint32_t>(esp_timer_get_time() / 1000LL));
        return;
    }
    const Gfx g{fb, w, h};
    switch (s_screen) {
        case Screen::HOME:          drawHomeDashboard(g, st); break;
        case Screen::MAIN_MENU:     drawMainMenu(g, st); break;
        case Screen::MEDIA_CENTRE:  drawMediaCentre(g, st); break;
        case Screen::PHOTO_GALLERY: drawGallery(g, st, false); break;
        case Screen::GIF_GALLERY:   drawGallery(g, st, true); break;
        case Screen::WALLPAPERS:    drawWallpapers(g, st); break;
        case Screen::SPOTIFY:       drawSpotify(g, st); break;
        case Screen::TRANSFER:      drawTransfer(g, st); break;
        case Screen::FACE_STUDIO:   drawFaceStudio(g, st); break;
        case Screen::ARCADE:        drawArcade(g, st); break;
        case Screen::PLANNER:       drawPlanner(g, st); break;
        case Screen::DEVICE_CENTRE: drawDeviceCentre(g, st); break;
        case Screen::ENVIRONMENT:   drawEnvironment(g, st); break;
        case Screen::SETTINGS:      drawSettings(g, st); break;
        case Screen::ALERTS:        drawAlerts(g, st); break;
    }
    drawToast(g);
    uint32_t effBrt = s_cfg.brightnessPct;
    if (s_sleepMin > 0 && s_lastInputMs > 0 && !nasha::arcade::isActive() && s_screen != Screen::SPOTIFY) {
        int64_t idleMs = (esp_timer_get_time() / 1000LL) - s_lastInputMs;
        if (idleMs > static_cast<int64_t>(s_sleepMin) * 60000LL) {
            effBrt = 12;
        }
    }
    if (effBrt < 100) {
        uint32_t sc = effBrt;
        size_t n = static_cast<size_t>(w) * h;
        for (size_t i = 0; i < n; ++i) {
            uint16_t c = be565(fb[i]);
            fb[i] = be565(static_cast<uint16_t>(((((c >> 11) & 0x1F) * sc) / 100U << 11) |
                                                ((((c >> 5) & 0x3F) * sc) / 100U << 5) |
                                                (((c & 0x1F) * sc) / 100U)));
        }
    }
}

}  // namespace nasha::ui
