#include "tone_store.h"
#include "audio_output.h"
#include "display_ili9341.h"
#include "nasha_config.h"
#include "sd_store.h"
#include "cJSON.h"
#include "driver/sdspi_host.h"
#include "esp_log.h"
#include "esp_vfs_fat.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "sdmmc_cmd.h"
#include <algorithm>
#include <cctype>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace nasha::tone_store {

static const char* TAG = "nasha_tone";
static const char* kMountPoint = "/sdcard";
static const char* kTonesDir   = "/sdcard/tones";
static const char* kIndexPath  = "/sdcard/tones/idx.jsn"; // Strict FATFS 8.3 (CONFIG_FATFS_LFN_NONE)
static const char* kTmpPath    = "/sdcard/tones/tmp.pcm"; // Strict FATFS 8.3

struct ToneMeta {
    std::string id;
    std::string name;
    size_t sizeBytes = 0;
    uint32_t durationMs = 0;
};

struct PlayRequest {
    std::string id;
    int volumePct = -1;
};

static sdmmc_card_t* s_card = nullptr;
static bool s_mounted = false;
static SemaphoreHandle_t s_mtx = nullptr;
static std::vector<ToneMeta> s_index;

// Active upload state (guarded by s_mtx)
static FILE* s_uploadFile = nullptr;
static std::string s_uploadId;
static std::string s_uploadName;
static std::string s_uploadTmpPath;
static std::string s_uploadFinalPath;
static size_t s_uploadBytes = 0;

// Async playback state
static TaskHandle_t s_playTask = nullptr;
static SemaphoreHandle_t s_playSem = nullptr;
static volatile bool s_cancelPlay = false;
static volatile bool s_isPlaying = false;
static PlayRequest s_pendingPlay;
static bool s_hasPendingPlay = false;

static std::string sanitizeId(const std::string& raw) {
    std::string out;
    out.reserve(32);
    for (char ch : raw) {
        unsigned char c = static_cast<unsigned char>(ch);
        if (std::isalnum(c) || c == '_' || c == '-') {
            out.push_back(static_cast<char>(std::tolower(c)));
        }
        if (out.size() >= 32) break;
    }
    return out;
}

static std::string sanitizeName(const std::string& raw, const std::string& fallback) {
    std::string out;
    out.reserve(48);
    for (char ch : raw) {
        unsigned char c = static_cast<unsigned char>(ch);
        if (c >= 32 && c < 127 && c != '"' && c != '\\') {
            out.push_back(ch);
        }
        if (out.size() >= 48) break;
    }
    size_t s = out.find_first_not_of(' ');
    if (s == std::string::npos) return fallback;
    size_t e = out.find_last_not_of(' ');
    return out.substr(s, e - s + 1);
}

// Maps any sanitized ID to a guaranteed strict FATFS 8.3 filename: tXXXXXXX.pcm
static std::string shortFileStem(const std::string& id) {
    uint32_t h = 2166136261u;
    for (unsigned char c : id) {
        h ^= c;
        h *= 16777619u;
    }
    char stem[12];
    snprintf(stem, sizeof(stem), "t%07lx", static_cast<unsigned long>(h & 0x0FFFFFFFu));
    return std::string(stem);
}

static std::string tonePath(const std::string& id) {
    return std::string(kTonesDir) + "/" + shortFileStem(id) + ".pcm";
}

static uint32_t bytesToDurationMs(size_t bytes) {
    return static_cast<uint32_t>((static_cast<uint64_t>(bytes) * 1000ULL) / (kSampleRateHz * 2ULL));
}

struct SpiBusGuard {
    // SD card lives on dedicated SPI3_HOST (CS=15, SCK=21, MOSI=47, MISO=2) — no SPI2 lock needed!
    SpiBusGuard() = default;
    ~SpiBusGuard() = default;
};

static void loadIndexLocked() {
    s_index.clear();
    if (!s_mounted) return;
    FILE* f = nullptr;
    {
        SpiBusGuard spi;
        f = std::fopen(kIndexPath, "rb");
        if (!f) return;
        std::fseek(f, 0, SEEK_END);
        long sz = std::ftell(f);
        std::fseek(f, 0, SEEK_SET);
        if (sz <= 0 || sz > 16384) {
            std::fclose(f);
            return;
        }
        std::string buf(static_cast<size_t>(sz), '\0');
        size_t got = std::fread(buf.data(), 1, static_cast<size_t>(sz), f);
        std::fclose(f);
        buf.resize(got);

        cJSON* arr = cJSON_Parse(buf.c_str());
        if (cJSON_IsArray(arr)) {
            const cJSON* item = nullptr;
            cJSON_ArrayForEach(item, arr) {
                const cJSON* jId = cJSON_GetObjectItem(item, "id");
                const cJSON* jName = cJSON_GetObjectItem(item, "name");
                const cJSON* jSize = cJSON_GetObjectItem(item, "sizeBytes");
                if (!cJSON_IsString(jId)) continue;
                std::string id = sanitizeId(jId->valuestring);
                if (id.empty()) continue;
                struct stat st = {};
                if (stat(tonePath(id).c_str(), &st) != 0 || st.st_size <= 0) continue;
                ToneMeta m;
                m.id = id;
                m.name = cJSON_IsString(jName) ? sanitizeName(jName->valuestring, id) : id;
                m.sizeBytes = (cJSON_IsNumber(jSize) && jSize->valuedouble > 0)
                    ? static_cast<size_t>(st.st_size)
                    : static_cast<size_t>(st.st_size);
                m.durationMs = bytesToDurationMs(m.sizeBytes);
                s_index.push_back(std::move(m));
            }
        }
        cJSON_Delete(arr);
    }
}

static bool saveIndexLocked() {
    if (!s_mounted) return false;
    cJSON* arr = cJSON_CreateArray();
    for (const auto& m : s_index) {
        cJSON* o = cJSON_CreateObject();
        cJSON_AddStringToObject(o, "id", m.id.c_str());
        cJSON_AddStringToObject(o, "name", m.name.c_str());
        cJSON_AddNumberToObject(o, "sizeBytes", static_cast<double>(m.sizeBytes));
        cJSON_AddNumberToObject(o, "durationMs", static_cast<double>(m.durationMs));
        cJSON_AddItemToArray(arr, o);
    }
    char* printed = cJSON_PrintUnformatted(arr);
    cJSON_Delete(arr);
    if (!printed) return false;

    bool ok = false;
    {
        SpiBusGuard spi;
        FILE* f = std::fopen(kIndexPath, "wb");
        if (f) {
            size_t len = std::strlen(printed);
            ok = (std::fwrite(printed, 1, len, f) == len);
            std::fclose(f);
        }
    }
    cJSON_free(printed);
    return ok;
}

static void tonePlayerTask(void*) {
    static uint8_t buf[2048];
    while (true) {
        s_isPlaying = false;
        if (xSemaphoreTake(s_playSem, portMAX_DELAY) != pdTRUE) continue;

        PlayRequest req;
        xSemaphoreTake(s_mtx, portMAX_DELAY);
        if (!s_hasPendingPlay) {
            xSemaphoreGive(s_mtx);
            continue;
        }
        s_isPlaying = true;
        req = std::move(s_pendingPlay);
        s_hasPendingPlay = false;
        s_cancelPlay = false;
        xSemaphoreGive(s_mtx);

        if (!s_mounted || req.id.empty()) continue;

        std::string path = tonePath(req.id);
        struct stat st = {};
        bool exists = false;
        {
            SpiBusGuard spi;
            exists = (stat(path.c_str(), &st) == 0 && st.st_size >= 2);
        }
        if (!exists) {
            ESP_LOGW(TAG, "Custom tone not found or SD read failed: %s -> fallback chime", path.c_str());
            nasha::audio_out::playChime("LoveBot Chime", req.volumePct);
            continue;
        }

        size_t totalBytes = static_cast<size_t>(st.st_size) & ~1U;
        if (totalBytes > kMaxToneBytes) totalBytes = kMaxToneBytes;
        uint32_t durationMs = bytesToDurationMs(totalBytes);

        if (req.volumePct >= 0) {
            nasha::audio_out::setToneVolume(static_cast<float>(std::max(0, std::min(100, req.volumePct))) / 100.0f);
        }
        if (nasha::audio_out::getToneVolume() <= 0.01f || nasha::audio_out::isMuted()) {
            continue;
        }

        FILE* f = nullptr;
        {
            SpiBusGuard spi;
            f = std::fopen(path.c_str(), "rb");
        }
        if (!f) {
            ESP_LOGW(TAG, "Failed to open SD tone: %s -> fallback chime", path.c_str());
            nasha::audio_out::playChime("LoveBot Chime", req.volumePct);
            continue;
        }

        nasha::audio_out::beginTonePlayback(durationMs);
        size_t remaining = totalBytes;
        size_t pushed = 0;
        while (remaining > 0 && !s_cancelPlay) {
            size_t toRead = std::min(remaining, sizeof(buf));
            toRead &= ~1U;
            if (toRead == 0) break;

            size_t got = 0;
            {
                SpiBusGuard spi;
                got = std::fread(buf, 1, toRead, f);
            }
            got &= ~1U;
            if (got == 0) break;

            auto* samples = reinterpret_cast<int16_t*>(buf);
            size_t count = got / 2;
            // Push unscaled PCM; playbackTask applies live s_toneVolume on every 21 ms chunk!
            nasha::audio_out::pushTonePcm24k(samples, count);
            remaining -= got;
            pushed += got;
            vTaskDelay(pdMS_TO_TICKS(2));
        }

        {
            SpiBusGuard spi;
            std::fclose(f);
        }
        if (!s_cancelPlay) {
            nasha::audio_out::endTonePlayback();
            if (pushed == 0) {
                ESP_LOGW(TAG, "SD read returned 0 B for '%s' -> fallback chime", req.id.c_str());
                nasha::audio_out::playChime("LoveBot Chime", req.volumePct);
            } else {
                ESP_LOGI(TAG, "Played SD custom tone '%s' (%u B, %lu ms, vol=%d%%)",
                         req.id.c_str(), static_cast<unsigned>(pushed),
                         static_cast<unsigned long>(bytesToDurationMs(pushed)),
                         static_cast<int>(nasha::audio_out::getToneVolume() * 100.0f + 0.5f));
            }
        } else {
            ESP_LOGI(TAG, "Stopped SD custom tone '%s' at %u B",
                     req.id.c_str(), static_cast<unsigned>(pushed));
        }
    }
}

esp_err_t init() {
    if (!s_mtx) s_mtx = xSemaphoreCreateMutex();
    if (!s_playSem) s_playSem = xSemaphoreCreateBinary();
    if (!s_mtx || !s_playSem) return ESP_ERR_NO_MEM;
    if (s_mounted) return ESP_OK;

    // Reuse the single dedicated SPI3_HOST /sdcard mount owned by nasha::sd
    // (mounting /sdcard a second time on SPI2_HOST with the same CS=15 broke SD reads with 0x107!).
    if (!nasha::sd::isMounted()) {
        nasha::sd::retryMount();
    }
    if (!nasha::sd::isMounted()) {
        s_mounted = false;
        s_card = nullptr;
        ESP_LOGW(TAG, "SD card not mounted — built-in chimes still active");
        return ESP_ERR_NOT_FOUND;
    }

    s_mounted = true;
    struct stat st = {};
    if (stat(kTonesDir, &st) != 0) {
        if (mkdir(kTonesDir, 0775) != 0) {
            ESP_LOGW(TAG, "mkdir(%s) failed: errno=%d (%s)", kTonesDir, errno, std::strerror(errno));
        }
    }
    loadIndexLocked();

    if (!s_playTask) {
        xTaskCreatePinnedToCore(tonePlayerTask, "nasha_tone", 6144, nullptr, 3, &s_playTask, 0);
    }

    auto sp = nasha::sd::getSpaceInfo();
    ESP_LOGI(TAG, "Tone store sharing SPI3_HOST /sdcard (%llu MB total, %u custom tones)",
             static_cast<unsigned long long>(sp.totalBytes / (1024ULL * 1024ULL)),
             static_cast<unsigned>(s_index.size()));
    return ESP_OK;
}

bool isMounted() {
    return s_mounted;
}

bool hasTone(const std::string& rawId) {
    if (!s_mounted || !s_mtx) return false;
    std::string id = sanitizeId(rawId);
    if (id.empty()) return false;
    xSemaphoreTake(s_mtx, portMAX_DELAY);
    bool found = false;
    for (const auto& m : s_index) {
        if (m.id == id) {
            found = true;
            break;
        }
    }
    xSemaphoreGive(s_mtx);
    return found;
}

uint32_t getToneDurationMs(const std::string& rawId) {
    if (!s_mounted || !s_mtx) return 0;
    std::string id = sanitizeId(rawId);
    if (id.empty()) return 0;
    xSemaphoreTake(s_mtx, portMAX_DELAY);
    uint32_t dur = 0;
    for (const auto& m : s_index) {
        if (m.id == id) {
            dur = m.durationMs;
            break;
        }
    }
    xSemaphoreGive(s_mtx);
    return dur;
}

std::string listTonesJson() {
    cJSON* root = cJSON_CreateObject();
    cJSON_AddBoolToObject(root, "mounted", s_mounted);
    cJSON_AddNumberToObject(root, "maxBytes", static_cast<double>(kMaxToneBytes));
    cJSON_AddNumberToObject(root, "maxSeconds", static_cast<double>(kMaxDurationMs / 1000U));

    uint64_t totalBytes = 0;
    uint64_t freeBytes = 0;
    if (nasha::sd::isMounted()) {
        auto sp = nasha::sd::getSpaceInfo();
        totalBytes = sp.totalBytes;
        freeBytes = (sp.totalBytes > sp.usedBytes) ? (sp.totalBytes - sp.usedBytes) : 0;
    }
    cJSON_AddNumberToObject(root, "totalBytes", static_cast<double>(totalBytes));
    cJSON_AddNumberToObject(root, "freeBytes", static_cast<double>(freeBytes));

    cJSON* arr = cJSON_CreateArray();
    if (s_mtx) {
        xSemaphoreTake(s_mtx, portMAX_DELAY);
        for (const auto& m : s_index) {
            cJSON* o = cJSON_CreateObject();
            cJSON_AddStringToObject(o, "id", m.id.c_str());
            cJSON_AddStringToObject(o, "name", m.name.c_str());
            cJSON_AddNumberToObject(o, "sizeBytes", static_cast<double>(m.sizeBytes));
            cJSON_AddNumberToObject(o, "durationMs", static_cast<double>(m.durationMs));
            cJSON_AddItemToArray(arr, o);
        }
        xSemaphoreGive(s_mtx);
    }
    cJSON_AddItemToObject(root, "tones", arr);

    char* printed = cJSON_PrintUnformatted(root);
    std::string out = printed ? printed : "{\"mounted\":false,\"tones\":[]}";
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return out;
}

bool beginSave(const std::string& rawId, const std::string& displayName, std::string& outSafeId, std::string& outErr) {
    if (!s_mounted || !s_mtx) {
        outErr = "SD card not mounted";
        return false;
    }
    std::string id = sanitizeId(rawId);
    if (id.empty()) {
        outErr = "Invalid tone ID";
        return false;
    }

    xSemaphoreTake(s_mtx, portMAX_DELAY);
    if (s_uploadFile) {
        SpiBusGuard spi;
        std::fclose(s_uploadFile);
        s_uploadFile = nullptr;
        if (!s_uploadTmpPath.empty()) unlink(s_uploadTmpPath.c_str());
    }

    s_uploadId = id;
    s_uploadName = sanitizeName(displayName, id);
    s_uploadTmpPath = kTmpPath;
    s_uploadFinalPath = tonePath(id);
    s_uploadBytes = 0;

    {
        SpiBusGuard spi;
        s_uploadFile = std::fopen(s_uploadTmpPath.c_str(), "wb");
        if (!s_uploadFile) {
            int e = errno;
            ESP_LOGE(TAG, "fopen(%s) failed: errno=%d (%s)", s_uploadTmpPath.c_str(), e, std::strerror(e));
        }
    }
    if (!s_uploadFile) {
        xSemaphoreGive(s_mtx);
        outErr = "Failed to open SD file for writing";
        return false;
    }
    xSemaphoreGive(s_mtx);
    outSafeId = id;
    return true;
}

bool writeSaveChunk(const uint8_t* data, size_t len, std::string& outErr) {
    if (!s_mtx || !data || len == 0) return true;
    xSemaphoreTake(s_mtx, portMAX_DELAY);
    if (!s_uploadFile) {
        xSemaphoreGive(s_mtx);
        outErr = "No active upload";
        return false;
    }
    if (s_uploadBytes + len > kMaxToneBytes) {
        xSemaphoreGive(s_mtx);
        outErr = "Custom tone exceeds 10 s limit (480 KB)";
        return false;
    }
    size_t written = 0;
    {
        SpiBusGuard spi;
        written = std::fwrite(data, 1, len, s_uploadFile);
    }
    if (written != len) {
        xSemaphoreGive(s_mtx);
        outErr = "SD write error";
        return false;
    }
    s_uploadBytes += written;
    xSemaphoreGive(s_mtx);
    return true;
}

ToneSaveResult finishSave() {
    ToneSaveResult res;
    if (!s_mtx) {
        res.error = "Tone store not initialized";
        return res;
    }
    xSemaphoreTake(s_mtx, portMAX_DELAY);
    if (!s_uploadFile) {
        xSemaphoreGive(s_mtx);
        res.error = "No active upload";
        return res;
    }
    {
        SpiBusGuard spi;
        std::fclose(s_uploadFile);
        s_uploadFile = nullptr;
        if (s_uploadBytes < 2) {
            unlink(s_uploadTmpPath.c_str());
            xSemaphoreGive(s_mtx);
            res.error = "Uploaded tone is empty";
            return res;
        }
        unlink(s_uploadFinalPath.c_str());
        if (std::rename(s_uploadTmpPath.c_str(), s_uploadFinalPath.c_str()) != 0) {
            int e = errno;
            ESP_LOGE(TAG, "rename(%s -> %s) failed: errno=%d (%s)",
                     s_uploadTmpPath.c_str(), s_uploadFinalPath.c_str(), e, std::strerror(e));
            unlink(s_uploadTmpPath.c_str());
            xSemaphoreGive(s_mtx);
            res.error = "Failed to finalize SD file";
            return res;
        }
    }

    size_t finalBytes = s_uploadBytes & ~1U;
    ToneMeta meta;
    meta.id = s_uploadId;
    meta.name = s_uploadName;
    meta.sizeBytes = finalBytes;
    meta.durationMs = bytesToDurationMs(finalBytes);

    bool updated = false;
    for (auto& m : s_index) {
        if (m.id == meta.id) {
            m = meta;
            updated = true;
            break;
        }
    }
    if (!updated) s_index.push_back(meta);
    saveIndexLocked();

    res.ok = true;
    res.id = meta.id;
    res.name = meta.name;
    res.sizeBytes = meta.sizeBytes;
    res.durationMs = meta.durationMs;
    xSemaphoreGive(s_mtx);

    ESP_LOGI(TAG, "Saved custom tone '%s' (id=%s, %u B, %lu ms)",
             res.name.c_str(), res.id.c_str(),
             static_cast<unsigned>(res.sizeBytes),
             static_cast<unsigned long>(res.durationMs));
    return res;
}

void abortSave() {
    if (!s_mtx) return;
    xSemaphoreTake(s_mtx, portMAX_DELAY);
    if (s_uploadFile) {
        SpiBusGuard spi;
        std::fclose(s_uploadFile);
        s_uploadFile = nullptr;
        if (!s_uploadTmpPath.empty()) unlink(s_uploadTmpPath.c_str());
    }
    s_uploadBytes = 0;
    xSemaphoreGive(s_mtx);
}

bool deleteTone(const std::string& rawId, std::string& outErr) {
    if (!s_mounted || !s_mtx) {
        outErr = "SD card not mounted";
        return false;
    }
    std::string id = sanitizeId(rawId);
    if (id.empty()) {
        outErr = "Invalid tone ID";
        return false;
    }

    xSemaphoreTake(s_mtx, portMAX_DELAY);
    {
        SpiBusGuard spi;
        unlink(tonePath(id).c_str());
    }
    auto it = std::remove_if(s_index.begin(), s_index.end(), [&](const ToneMeta& m) {
        return m.id == id;
    });
    bool erased = (it != s_index.end());
    if (erased) s_index.erase(it, s_index.end());
    saveIndexLocked();
    xSemaphoreGive(s_mtx);

    ESP_LOGI(TAG, "Deleted custom tone id=%s (found=%d)", id.c_str(), erased ? 1 : 0);
    return true;
}

bool playToneAsync(const std::string& rawId, int volumePct) {
    if (!s_mounted || !s_mtx || !s_playSem || !s_playTask) return false;
    std::string id = sanitizeId(rawId);
    if (id.empty() || !hasTone(id)) return false;

    s_cancelPlay = true;
    xSemaphoreTake(s_mtx, portMAX_DELAY);
    s_pendingPlay.id = id;
    s_pendingPlay.volumePct = volumePct;
    s_hasPendingPlay = true;
    s_isPlaying = true;
    xSemaphoreGive(s_mtx);
    xSemaphoreGive(s_playSem);
    return true;
}

bool isPlaying() {
    return s_isPlaying;
}

void stopPlayback() {
    s_cancelPlay = true;
}

}  // namespace nasha::tone_store
