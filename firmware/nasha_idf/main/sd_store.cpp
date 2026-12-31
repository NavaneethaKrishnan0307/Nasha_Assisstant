#include "sd_store.h"
#include "display_ili9341.h"
#include "nasha_config.h"
#include "sync_store.h"
#include "cJSON.h"
#include "driver/sdspi_host.h"
#include "esp_heap_caps.h"
#include "esp_jpeg_common.h"
#include "esp_jpeg_dec.h"
#include "esp_log.h"
#include "esp_vfs_fat.h"
#include "sdmmc_cmd.h"
#include <algorithm>
#include <cctype>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <sys/stat.h>
#include <unistd.h>

namespace nasha::sd {

static const char* TAG = "nasha_sd";
static const char* kMount = "/sdcard";
static const char* kFavPath = "/sdcard/favs.json";
static const char* kRepliesDir = "/sdcard/replies";
static const char* kRepliesTplPath = "/sdcard/replies/templates.json";
static const char* kRepliesActivePath = "/sdcard/replies/active.json";

static uint16_t swap565(uint16_t c) { return static_cast<uint16_t>((c >> 8) | (c << 8)); }

static std::string toLowerCopy(const std::string& s) {
    std::string out = s;
    for (char& c : out) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return out;
}

static std::string replaceAll(std::string s, const std::string& from, const std::string& to) {
    if (from.empty()) return s;
    size_t pos = 0;
    while ((pos = s.find(from, pos)) != std::string::npos) {
        s.replace(pos, from.size(), to);
        pos += to.size();
    }
    return s;
}

static std::string sanitizeFileStem(const std::string& raw, const char* fallback) {
    std::string out;
    out.reserve(40);
    for (char ch : raw) {
        unsigned char c = static_cast<unsigned char>(ch);
        if (std::isalnum(c) || c == '_' || c == '-') out.push_back(static_cast<char>(std::tolower(c)));
        else if (c == ' ') out.push_back('_');
        if (out.size() >= 36) break;
    }
    while (!out.empty() && out.back() == '_') out.pop_back();
    return out.empty() ? std::string(fallback) : out;
}

static bool s_mounted = false;
static bool s_busInited = false;
static sdmmc_card_t* s_card = nullptr;

static bool safeName(const std::string& name) {
    if (name.empty() || name.size() > 64) return false;
    for (char c : name) {
        if (c == '/' || c == '\\' || c == ':' || c == '\0') return false;
    }
    return name.find("..") == std::string::npos;
}

static bool endsWithCI(const std::string& s, const char* ext) {
    size_t el = std::strlen(ext);
    if (s.size() < el) return false;
    for (size_t i = 0; i < el; ++i) {
        if (std::tolower(static_cast<unsigned char>(s[s.size() - el + i])) != std::tolower(static_cast<unsigned char>(ext[i]))) {
            return false;
        }
    }
    return true;
}

static void ensureDir(const char* p) {
    struct stat st = {};
    if (stat(p, &st) != 0) mkdir(p, 0775);
}

static std::vector<std::string> loadFavs() {
    std::vector<std::string> out;
    FILE* f = std::fopen(kFavPath, "rb");
    if (!f) return out;
    std::fseek(f, 0, SEEK_END);
    long sz = std::ftell(f);
    std::fseek(f, 0, SEEK_SET);
    if (sz > 0 && sz < 16384) {
        std::string buf(static_cast<size_t>(sz), '\0');
        std::fread(buf.data(), 1, buf.size(), f);
        cJSON* arr = cJSON_Parse(buf.c_str());
        if (cJSON_IsArray(arr)) {
            int n = cJSON_GetArraySize(arr);
            for (int i = 0; i < n; ++i) {
                const cJSON* it = cJSON_GetArrayItem(arr, i);
                if (cJSON_IsString(it) && it->valuestring) out.emplace_back(it->valuestring);
            }
        }
        if (arr) cJSON_Delete(arr);
    }
    std::fclose(f);
    return out;
}

static void saveFavs(const std::vector<std::string>& favs) {
    cJSON* arr = cJSON_CreateArray();
    for (const auto& s : favs) cJSON_AddItemToArray(arr, cJSON_CreateString(s.c_str()));
    char* p = cJSON_PrintUnformatted(arr);
    if (p) {
        FILE* f = std::fopen(kFavPath, "wb");
        if (f) {
            std::fwrite(p, 1, std::strlen(p), f);
            std::fclose(f);
        }
        cJSON_free(p);
    }
    cJSON_Delete(arr);
}

static esp_err_t tryMountOnce(uint32_t freqKhz) {
    if (!s_busInited) {
        gpio_set_pull_mode(NASHA_SD_SPI_MISO, GPIO_PULLUP_ONLY);
        gpio_set_pull_mode(NASHA_SD_SPI_CS, GPIO_PULLUP_ONLY);
        spi_bus_config_t bus = {};
        bus.mosi_io_num = NASHA_SD_SPI_MOSI;
        bus.miso_io_num = NASHA_SD_SPI_MISO;
        bus.sclk_io_num = NASHA_SD_SPI_SCK;
        bus.quadwp_io_num = -1;
        bus.quadhd_io_num = -1;
        bus.max_transfer_sz = 16 * 1024;
        esp_err_t berr = spi_bus_initialize(SPI3_HOST, &bus, SPI_DMA_CH_AUTO);
        if (berr != ESP_OK && berr != ESP_ERR_INVALID_STATE) {
            ESP_LOGW(TAG, "SPI3_HOST init failed: %s", esp_err_to_name(berr));
            return berr;
        }
        s_busInited = true;
    }

    sdmmc_host_t host = SDSPI_HOST_DEFAULT();
    host.slot = SPI3_HOST;
    host.max_freq_khz = freqKhz;

    sdspi_device_config_t slot = SDSPI_DEVICE_CONFIG_DEFAULT();
    slot.gpio_cs = NASHA_SD_SPI_CS;
    slot.host_id = SPI3_HOST;

    esp_vfs_fat_sdmmc_mount_config_t mcfg = {};
    mcfg.format_if_mount_failed = false;
    mcfg.max_files = 10;
    mcfg.allocation_unit_size = 16 * 1024;
    mcfg.disk_status_check_enable = false;
    mcfg.use_one_fat = false;

    return esp_vfs_fat_sdspi_mount(kMount, &host, &slot, &mcfg, &s_card);
}

esp_err_t retryMount() {
    if (s_mounted) return ESP_OK;
    static const uint32_t kFreqs[3] = {4000, 1000, 400};
    esp_err_t lastErr = ESP_FAIL;
    for (int i = 0; i < 3; ++i) {
        lastErr = tryMountOnce(kFreqs[i]);
        if (lastErr == ESP_OK) break;
        ESP_LOGW(TAG, "microSD try %d/3 @ %lu kHz failed: %s",
                 i + 1, static_cast<unsigned long>(kFreqs[i]), esp_err_to_name(lastErr));
        vTaskDelay(pdMS_TO_TICKS(150));
    }
    if (lastErr != ESP_OK) {
        ESP_LOGW(TAG, "microSD still not mounted (%s). Check SPI3 wiring: VCC=5V, GND, CS=%d, SCK=%d, MOSI=%d, MISO=%d, FAT32 card.",
                 esp_err_to_name(lastErr), NASHA_SD_SPI_CS, NASHA_SD_SPI_SCK, NASHA_SD_SPI_MOSI, NASHA_SD_SPI_MISO);
        return lastErr;
    }

    s_mounted = true;
    ensureDir("/sdcard/photos");
    ensureDir("/sdcard/gifs");
    ensureDir("/sdcard/replies");
    ensureDir("/sdcard/tones");
    ensureDir("/sdcard/themes");
    ensureDir("/sdcard/games");
    syncPredefinedReplies(nasha::sync::getIdentity().userNickname);
    ESP_LOGI(TAG, "microSD mounted at %s (size=%llu MB) — folders: photos, gifs, replies, tones, themes, games", kMount,
             (static_cast<unsigned long long>(s_card->csd.capacity) * s_card->csd.sector_size) / (1024ULL * 1024ULL));
    return ESP_OK;
}

esp_err_t init() {
    return retryMount();
}

bool isMounted() { return s_mounted; }
const char* getRootPath() { return kMount; }

SpaceInfo getSpaceInfo() {
    SpaceInfo info;
    if (!s_mounted || !s_card) return info;
    uint64_t total = 0, freeB = 0;
    if (esp_vfs_fat_info(kMount, &total, &freeB) == ESP_OK) {
        info.mounted = true;
        info.totalBytes = total;
        info.usedBytes = (total > freeB) ? (total - freeB) : 0;
    }
    return info;
}

std::string getMediaPath(bool isGif, const std::string& name) {
    if (!safeName(name)) return "";
    return std::string(isGif ? "/sdcard/gifs/" : "/sdcard/photos/") + name;
}

std::vector<MediaEntry> listMedia(bool isGif) {
    std::vector<MediaEntry> out;
    if (!s_mounted) return out;
    const char* dirPath = isGif ? "/sdcard/gifs" : "/sdcard/photos";
    DIR* d = opendir(dirPath);
    if (!d) return out;
    auto favs = loadFavs();
    struct dirent* e = nullptr;
    while ((e = readdir(d)) != nullptr) {
        if (e->d_name[0] == '.') continue;
        std::string nm(e->d_name);
        bool ok = isGif ? (endsWithCI(nm, ".lbg") || endsWithCI(nm, ".anim") || endsWithCI(nm, ".rgb565") || endsWithCI(nm, ".gif"))
                        : (endsWithCI(nm, ".rgb565") || endsWithCI(nm, ".jpg") || endsWithCI(nm, ".jpeg"));
        if (!ok) continue;
        std::string full = std::string(dirPath) + "/" + nm;
        struct stat st = {};
        if (stat(full.c_str(), &st) != 0) continue;
        MediaEntry m;
        m.name = nm;
        m.sizeBytes = static_cast<uint32_t>(st.st_size);
        m.isGif = isGif;
        std::string key = std::string(isGif ? "g:" : "p:") + nm;
        m.favourite = std::find(favs.begin(), favs.end(), key) != favs.end();
        out.push_back(m);
    }
    closedir(d);
    std::sort(out.begin(), out.end(), [](const MediaEntry& a, const MediaEntry& b) {
        if (a.favourite != b.favourite) return a.favourite;
        return a.name < b.name;
    });
    return out;
}

bool toggleFavourite(bool isGif, const std::string& name) {
    if (!s_mounted || !safeName(name)) return false;
    std::string key = std::string(isGif ? "g:" : "p:") + name;
    auto favs = loadFavs();
    auto it = std::find(favs.begin(), favs.end(), key);
    bool nowFav = false;
    if (it != favs.end()) favs.erase(it);
    else { favs.push_back(key); nowFav = true; }
    saveFavs(favs);
    return nowFav;
}

bool deleteMedia(bool isGif, const std::string& name) {
    if (!s_mounted || !safeName(name)) return false;
    std::string p = getMediaPath(isGif, name);
    return !p.empty() && unlink(p.c_str()) == 0;
}

bool loadPhotoToRgb565(const std::string& name, uint16_t* dstBe, uint16_t w, uint16_t h) {
    if (!s_mounted || !dstBe || !safeName(name)) return false;
    std::string p = getMediaPath(false, name);
    FILE* f = std::fopen(p.c_str(), "rb");
    if (!f) return false;
    std::fseek(f, 0, SEEK_END);
    long sz = std::ftell(f);
    std::fseek(f, 0, SEEK_SET);
    size_t wantBytes = static_cast<size_t>(w) * h * 2U;

    if (endsWithCI(name, ".rgb565") && static_cast<size_t>(sz) >= wantBytes) {
        size_t got = std::fread(dstBe, 1, wantBytes, f);
        std::fclose(f);
        return got == wantBytes;
    }

    if ((endsWithCI(name, ".jpg") || endsWithCI(name, ".jpeg")) && sz > 0 && sz < 512 * 1024) {
        uint8_t* jpg = static_cast<uint8_t*>(heap_caps_malloc(static_cast<size_t>(sz), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
        if (!jpg) { std::fclose(f); return false; }
        size_t got = std::fread(jpg, 1, static_cast<size_t>(sz), f);
        std::fclose(f);
        if (got != static_cast<size_t>(sz)) { heap_caps_free(jpg); return false; }

        jpeg_dec_config_t cfg = DEFAULT_JPEG_DEC_CONFIG();
        cfg.output_type = JPEG_PIXEL_FORMAT_RGB565_BE;
        jpeg_dec_handle_t dec = nullptr;
        if (jpeg_dec_open(&cfg, &dec) != JPEG_ERR_OK || !dec) {
            heap_caps_free(jpg);
            return false;
        }
        jpeg_dec_io_t io = {};
        io.inbuf = jpg;
        io.inbuf_len = static_cast<int>(sz);
        jpeg_dec_header_info_t hdr = {};
        bool ok = false;
        if (jpeg_dec_parse_header(dec, &io, &hdr) == JPEG_ERR_OK && hdr.width > 0 && hdr.height > 0) {
            int outLen = 0;
            jpeg_dec_get_outbuf_len(dec, &outLen);
            uint8_t* outBuf = static_cast<uint8_t*>(heap_caps_malloc(static_cast<size_t>(outLen), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
            if (outBuf) {
                io.outbuf = outBuf;
                if (jpeg_dec_process(dec, &io) == JPEG_ERR_OK) {
                    const uint16_t* src = reinterpret_cast<const uint16_t*>(outBuf);
                    for (uint16_t dy = 0; dy < h; ++dy) {
                        uint16_t sy = static_cast<uint16_t>((dy * hdr.height) / h);
                        for (uint16_t dx = 0; dx < w; ++dx) {
                            uint16_t sx = static_cast<uint16_t>((dx * hdr.width) / w);
                            dstBe[dy * w + dx] = src[sy * hdr.width + sx];
                        }
                    }
                    ok = true;
                }
                heap_caps_free(outBuf);
            }
        }
        jpeg_dec_close(dec);
        heap_caps_free(jpg);
        return ok;
    }

    std::fclose(f);
    return false;
}

bool saveAnimGif(
    const std::string& rawName,
    uint16_t width,
    uint16_t height,
    uint8_t fps,
    uint16_t frameCount,
    uint8_t pixelFormat,
    uint16_t fgColor,
    uint16_t bgColor,
    const uint8_t* rawData,
    size_t rawLen,
    std::string& outSavedName
) {
    outSavedName.clear();
    if (!s_mounted || !rawData || rawLen == 0 || width == 0 || height == 0 || frameCount == 0) return false;
    ensureDir("/sdcard/gifs");
    std::string stem = sanitizeFileStem(rawName, "expression");
    std::string fname = stem + ".lbg";
    std::string path = std::string("/sdcard/gifs/") + fname;

    FILE* f = std::fopen(path.c_str(), "wb");
    if (!f) {
        ESP_LOGW(TAG, "Failed to open %s for saving GIF", path.c_str());
        return false;
    }
    // 16-byte LBG2 header:
    // [0..3]="LBG2", [4..5]=w, [6..7]=h, [8..9]=frames, [10]=fps, [11]=pixelFormat, [12..13]=fg565LE, [14..15]=bg565LE
    uint8_t hdr[16] = {'L','B','G','2',0,0,0,0,0,0,fps ? fps : static_cast<uint8_t>(10),pixelFormat,0,0,0,0};
    hdr[4] = static_cast<uint8_t>(width & 0xFF);
    hdr[5] = static_cast<uint8_t>((width >> 8) & 0xFF);
    hdr[6] = static_cast<uint8_t>(height & 0xFF);
    hdr[7] = static_cast<uint8_t>((height >> 8) & 0xFF);
    hdr[8] = static_cast<uint8_t>(frameCount & 0xFF);
    hdr[9] = static_cast<uint8_t>((frameCount >> 8) & 0xFF);
    hdr[12] = static_cast<uint8_t>(fgColor & 0xFF);
    hdr[13] = static_cast<uint8_t>((fgColor >> 8) & 0xFF);
    hdr[14] = static_cast<uint8_t>(bgColor & 0xFF);
    hdr[15] = static_cast<uint8_t>((bgColor >> 8) & 0xFF);

    bool ok = (std::fwrite(hdr, 1, sizeof(hdr), f) == sizeof(hdr));
    if (ok) ok = (std::fwrite(rawData, 1, rawLen, f) == rawLen);
    std::fclose(f);
    if (ok) {
        outSavedName = fname;
        ESP_LOGI(TAG, "Saved shared expression GIF -> %s (%ux%u, %u frames, %u B)",
                 path.c_str(), width, height, frameCount, static_cast<unsigned>(sizeof(hdr) + rawLen));
    }
    return ok;
}

bool loadGifFrameToRgb565(const std::string& name, uint32_t frameIdx, uint16_t* dstBe, uint16_t w, uint16_t h, uint16_t& outFrameCount) {
    outFrameCount = 0;
    if (!s_mounted || !dstBe || !safeName(name)) return false;
    std::string p = getMediaPath(true, name);
    FILE* f = std::fopen(p.c_str(), "rb");
    if (!f) return false;
    std::fseek(f, 0, SEEK_END);
    long sz = std::ftell(f);
    std::fseek(f, 0, SEEK_SET);
    const size_t fullFrameBytes = static_cast<size_t>(w) * h * 2U;

    uint8_t hdr[16] = {0};
    size_t hdrRead = (sz >= 8) ? std::fread(hdr, 1, (sz >= 16) ? 16 : 8, f) : 0;

    // LBG2: compact shared Animation Studio expression (mono or BE RGB565, auto-scaled to w x h)
    if (hdrRead == 16 && std::memcmp(hdr, "LBG2", 4) == 0) {
        uint16_t aw = static_cast<uint16_t>(hdr[4] | (hdr[5] << 8));
        uint16_t ah = static_cast<uint16_t>(hdr[6] | (hdr[7] << 8));
        uint16_t frames = static_cast<uint16_t>(hdr[8] | (hdr[9] << 8));
        uint8_t pixFmt = hdr[11];
        uint16_t fgLe = static_cast<uint16_t>(hdr[12] | (hdr[13] << 8));
        uint16_t bgLe = static_cast<uint16_t>(hdr[14] | (hdr[15] << 8));
        size_t fBytes = (pixFmt == 0) ? (static_cast<size_t>((aw + 7) / 8) * ah) : (static_cast<size_t>(aw) * ah * 2U);
        if (aw == 0 || ah == 0 || frames == 0 || fBytes == 0 || static_cast<size_t>(sz) < 16U + fBytes) {
            std::fclose(f);
            return false;
        }
        outFrameCount = frames;
        uint32_t idx = frameIdx % frames;
        std::fseek(f, 16L + static_cast<long>(idx) * static_cast<long>(fBytes), SEEK_SET);
        uint8_t* raw = static_cast<uint8_t*>(heap_caps_malloc(fBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
        if (!raw) { std::fclose(f); return false; }
        size_t got = std::fread(raw, 1, fBytes, f);
        std::fclose(f);
        if (got != fBytes) { heap_caps_free(raw); return false; }

        std::memset(dstBe, 0, fullFrameBytes);
        float sx = static_cast<float>(w) / static_cast<float>(aw);
        float sy = static_cast<float>(h) / static_cast<float>(ah);
        float sc = (sx < sy) ? sx : sy;
        int drawW = std::max(1, std::min<int>(w, static_cast<int>(aw * sc + 0.5f)));
        int drawH = std::max(1, std::min<int>(h, static_cast<int>(ah * sc + 0.5f)));
        int dstX = (w - drawW) / 2;
        int dstY = (h - drawH) / 2;

        if (pixFmt == 0) {
            uint16_t fgBe = swap565(fgLe);
            uint16_t bgBe = swap565(bgLe);
            int stride = (aw + 7) / 8;
            for (int dy = 0; dy < drawH; ++dy) {
                int syIdx = (dy * ah) / drawH;
                const uint8_t* srcRow = raw + syIdx * stride;
                uint16_t* dstRow = dstBe + (dstY + dy) * w + dstX;
                for (int dx = 0; dx < drawW; ++dx) {
                    int sxIdx = (dx * aw) / drawW;
                    dstRow[dx] = ((srcRow[sxIdx >> 3] & (0x80 >> (sxIdx & 7))) != 0) ? fgBe : bgBe;
                }
            }
        } else {
            for (int dy = 0; dy < drawH; ++dy) {
                int syIdx = (dy * ah) / drawH;
                const uint8_t* srcRow = raw + (syIdx * aw) * 2;
                uint8_t* dstRow = reinterpret_cast<uint8_t*>(dstBe + (dstY + dy) * w + dstX);
                for (int dx = 0; dx < drawW; ++dx) {
                    int sxIdx = (dx * aw) / drawW;
                    dstRow[dx * 2] = srcRow[sxIdx * 2];
                    dstRow[dx * 2 + 1] = srcRow[sxIdx * 2 + 1];
                }
            }
        }
        heap_caps_free(raw);
        return true;
    }

    // Optional 8-byte header ("LBG1", uint16 frames, uint16 fps) else raw 320x240 RGB565BE frames
    long dataOff = 0;
    uint16_t frames = 0;
    if (hdrRead >= 8 && std::memcmp(hdr, "LBG1", 4) == 0) {
        frames = static_cast<uint16_t>(hdr[4] | (hdr[5] << 8));
        dataOff = 8;
    } else if (sz >= static_cast<long>(fullFrameBytes)) {
        frames = static_cast<uint16_t>(sz / static_cast<long>(fullFrameBytes));
        dataOff = 0;
    }
    if (frames == 0) { std::fclose(f); return false; }
    outFrameCount = frames;
    uint32_t idx = frameIdx % frames;
    std::fseek(f, dataOff + static_cast<long>(idx) * static_cast<long>(fullFrameBytes), SEEK_SET);
    size_t got = std::fread(dstBe, 1, fullFrameBytes, f);
    std::fclose(f);
    return got == fullFrameBytes;
}

// ============================================================
// Predefined Replies on SD Card (/sdcard/replies/)
// Dynamically substitutes {name} with Bot Identity userNickname!
// ============================================================
struct DefaultReplyTpl { const char* key; const char* trigger; const char* tpl; };
static const DefaultReplyTpl kDefaultReplies[] = {
    {"good_morning",   "good morning",   "Good morning, {name}! Have a wonderful day ahead!"},
    {"good_afternoon", "good afternoon", "Good afternoon, {name}! Hope your day is going great!"},
    {"good_evening",   "good evening",   "Good evening, {name}! Welcome back!"},
    {"good_night",     "good night",     "Good night, {name}! Sweet dreams."},
    {"hello",          "hello",          "Hello, {name}! How can I help you today?"},
    {"hi",             "hi",             "Hi {name}! I am right here for you."},
    {"how_are_you",    "how are you",    "I am doing awesome, {name}! Thanks for asking."},
    {"thank_you",      "thank you",      "You are always welcome, {name}!"},
    {"thanks",         "thanks",         "Happy to help, {name}!"},
    {"bye",            "bye",            "See you soon, {name}! Take care."},
};

static std::vector<PredefinedReply> loadReplyTemplatesFromSd() {
    std::vector<PredefinedReply> out;
    FILE* f = std::fopen(kRepliesTplPath, "rb");
    if (f) {
        std::fseek(f, 0, SEEK_END);
        long sz = std::ftell(f);
        std::fseek(f, 0, SEEK_SET);
        if (sz > 0 && sz < 16384) {
            std::string buf(static_cast<size_t>(sz), '\0');
            std::fread(buf.data(), 1, buf.size(), f);
            cJSON* arr = cJSON_Parse(buf.c_str());
            if (cJSON_IsArray(arr)) {
                int n = cJSON_GetArraySize(arr);
                for (int i = 0; i < n; ++i) {
                    const cJSON* it = cJSON_GetArrayItem(arr, i);
                    const cJSON* jk = cJSON_GetObjectItem(it, "key");
                    const cJSON* jt = cJSON_GetObjectItem(it, "trigger");
                    const cJSON* jr = cJSON_GetObjectItem(it, "template");
                    if (cJSON_IsString(jk) && cJSON_IsString(jt) && cJSON_IsString(jr)) {
                        out.push_back({jk->valuestring, jt->valuestring, jr->valuestring});
                    }
                }
            }
            if (arr) cJSON_Delete(arr);
        }
        std::fclose(f);
    }
    if (out.empty()) {
        for (const auto& d : kDefaultReplies) out.push_back({d.key, d.trigger, d.tpl});
    }
    return out;
}

bool syncPredefinedReplies(const std::string& nickname) {
    if (!s_mounted) return false;
    ensureDir(kRepliesDir);
    std::string cleanNick = nickname.empty() ? "Darling" : nickname;
    auto tpls = loadReplyTemplatesFromSd();

    // Ensure templates.json exists on SD so user can customize templates directly on the card
    struct stat st = {};
    if (stat(kRepliesTplPath, &st) != 0) {
        cJSON* tArr = cJSON_CreateArray();
        for (const auto& r : tpls) {
            cJSON* o = cJSON_CreateObject();
            cJSON_AddStringToObject(o, "key", r.key.c_str());
            cJSON_AddStringToObject(o, "trigger", r.trigger.c_str());
            cJSON_AddStringToObject(o, "template", r.text.c_str());
            cJSON_AddItemToArray(tArr, o);
        }
        if (char* p = cJSON_PrintUnformatted(tArr)) {
            if (FILE* f = std::fopen(kRepliesTplPath, "wb")) {
                std::fwrite(p, 1, std::strlen(p), f);
                std::fclose(f);
            }
            cJSON_free(p);
        }
        cJSON_Delete(tArr);
    }

    // Write rendered active.json with the live updated nickname
    cJSON* root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "nickname", cleanNick.c_str());
    cJSON* arr = cJSON_CreateArray();
    for (const auto& r : tpls) {
        cJSON* o = cJSON_CreateObject();
        cJSON_AddStringToObject(o, "key", r.key.c_str());
        cJSON_AddStringToObject(o, "trigger", r.trigger.c_str());
        cJSON_AddStringToObject(o, "reply", replaceAll(r.text, "{name}", cleanNick).c_str());
        cJSON_AddItemToArray(arr, o);
    }
    cJSON_AddItemToObject(root, "replies", arr);
    bool ok = false;
    if (char* p = cJSON_PrintUnformatted(root)) {
        if (FILE* f = std::fopen(kRepliesActivePath, "wb")) {
            std::fwrite(p, 1, std::strlen(p), f);
            std::fclose(f);
            ok = true;
        }
        cJSON_free(p);
    }
    cJSON_Delete(root);
    if (ok) ESP_LOGI(TAG, "Synced %u predefined replies to %s (name='%s')",
                     static_cast<unsigned>(tpls.size()), kRepliesActivePath, cleanNick.c_str());
    return ok;
}

std::vector<PredefinedReply> listPredefinedReplies(const std::string& nickname) {
    std::string cleanNick = nickname.empty() ? "Darling" : nickname;
    auto tpls = s_mounted ? loadReplyTemplatesFromSd() : std::vector<PredefinedReply>{};
    if (tpls.empty()) {
        for (const auto& d : kDefaultReplies) tpls.push_back({d.key, d.trigger, d.tpl});
    }
    for (auto& r : tpls) r.text = replaceAll(r.text, "{name}", cleanNick);
    return tpls;
}

bool matchPredefinedReply(const std::string& prompt, const std::string& nickname, std::string& outReply) {
    outReply.clear();
    std::string p = toLowerCopy(prompt);
    // Trim leading/trailing punctuation and whitespace
    while (!p.empty() && (std::isspace(static_cast<unsigned char>(p.front())) || p.front() == ',')) p.erase(p.begin());
    while (!p.empty() && (std::isspace(static_cast<unsigned char>(p.back())) || p.back() == '.' || p.back() == '!' || p.back() == '?')) p.pop_back();
    if (p.empty()) return false;
    auto list = listPredefinedReplies(nickname);
    for (const auto& r : list) {
        std::string trig = toLowerCopy(r.trigger);
        if (p == trig || p == ("hey nasha " + trig) || p == ("nasha " + trig) || p == ("lovebot " + trig)) {
            outReply = r.text;
            return true;
        }
    }
    return false;
}

std::string buildRepliesJson(const std::string& nickname) {
    std::string cleanNick = nickname.empty() ? "Darling" : nickname;
    auto list = listPredefinedReplies(cleanNick);
    cJSON* root = cJSON_CreateObject();
    cJSON_AddBoolToObject(root, "sdMounted", s_mounted);
    cJSON_AddStringToObject(root, "folder", kRepliesDir);
    cJSON_AddStringToObject(root, "nickname", cleanNick.c_str());
    cJSON* arr = cJSON_CreateArray();
    for (const auto& r : list) {
        cJSON* o = cJSON_CreateObject();
        cJSON_AddStringToObject(o, "key", r.key.c_str());
        cJSON_AddStringToObject(o, "trigger", r.trigger.c_str());
        cJSON_AddStringToObject(o, "reply", r.text.c_str());
        cJSON_AddItemToArray(arr, o);
    }
    cJSON_AddItemToObject(root, "replies", arr);
    char* p = cJSON_PrintUnformatted(root);
    std::string out = p ? p : "{}";
    if (p) cJSON_free(p);
    cJSON_Delete(root);
    return out;
}

std::string buildListJson(bool isGif) {
    auto list = listMedia(isGif);
    cJSON* root = cJSON_CreateObject();
    cJSON_AddBoolToObject(root, "mounted", s_mounted);
    cJSON* arr = cJSON_CreateArray();
    for (const auto& m : list) {
        cJSON* o = cJSON_CreateObject();
        cJSON_AddStringToObject(o, "name", m.name.c_str());
        cJSON_AddNumberToObject(o, "size", m.sizeBytes);
        cJSON_AddBoolToObject(o, "fav", m.favourite);
        cJSON_AddItemToArray(arr, o);
    }
    cJSON_AddItemToObject(root, "items", arr);
    char* p = cJSON_PrintUnformatted(root);
    std::string out = p ? p : "{}";
    if (p) cJSON_free(p);
    cJSON_Delete(root);
    return out;
}

FolderStats getFolderStats(const char* subFolder) {
    FolderStats out;
    if (!s_mounted || !subFolder || !subFolder[0]) return out;
    std::string dirPath = std::string(getRootPath()) + "/" + subFolder;
    DIR* dir = opendir(dirPath.c_str());
    if (!dir) return out;
    struct dirent* ent = nullptr;
    while ((ent = readdir(dir)) != nullptr) {
        if (!ent->d_name[0] || ent->d_name[0] == '.') continue;
        std::string full = dirPath + "/" + ent->d_name;
        struct stat st = {};
        if (stat(full.c_str(), &st) == 0 && S_ISREG(st.st_mode)) {
            out.fileCount++;
            out.totalBytes += static_cast<uint64_t>(st.st_size);
        }
    }
    closedir(dir);
    return out;
}

}  // namespace nasha::sd
