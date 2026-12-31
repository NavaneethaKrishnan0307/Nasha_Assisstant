#include "telemetry_hub.h"
#include "driver/temperature_sensor.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "nvs.h"
#include <algorithm>
#include <cstdio>
#include <cstring>

namespace nasha::hub {

static const char* TAG = "nasha_hub";
static const char* kHubNs = "nasha_hub";
static constexpr size_t kMaxDismissed = 48;

static temperature_sensor_handle_t s_temp = nullptr;
static PhoneInfo s_phone;
static EnvInfo s_env;
static std::vector<PlannerItem> s_alerts;
static std::vector<PlannerItem> s_calls;
static std::vector<PlannerItem> s_birthdays;
static std::vector<PlannerItem> s_anniv;
static std::vector<PlannerItem> s_notes;
static std::vector<PlannerItem> s_todos;
static std::vector<std::string> s_dismissedAlertKeys;
static std::vector<std::string> s_dismissedCallKeys;

static std::string makeItemKey(const std::string& title, const std::string& sub) {
    uint64_t h = 1469598103934665603ULL; // FNV-1a 64-bit
    auto mix = [&](const std::string& s) {
        for (unsigned char c : s) { h ^= c; h *= 1099511628211ULL; }
    };
    mix(title);
    h ^= 0x7CULL; h *= 1099511628211ULL;
    mix(sub);
    char buf[20];
    snprintf(buf, sizeof(buf), "%016llx", static_cast<unsigned long long>(h));
    return std::string(buf);
}

static void saveDismissed(const char* nvsKey, const std::vector<std::string>& keys) {
    std::string joined;
    joined.reserve(keys.size() * 17);
    for (const auto& k : keys) {
        if (!joined.empty()) joined.push_back(',');
        joined += k;
    }
    nvs_handle_t h;
    if (nvs_open(kHubNs, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_str(h, nvsKey, joined.c_str());
        nvs_commit(h);
        nvs_close(h);
    }
}

static void loadDismissed(const char* nvsKey, std::vector<std::string>& out) {
    out.clear();
    nvs_handle_t h;
    if (nvs_open(kHubNs, NVS_READONLY, &h) != ESP_OK) return;
    size_t len = 0;
    if (nvs_get_str(h, nvsKey, nullptr, &len) == ESP_OK && len > 1) {
        std::string raw(len, '\0');
        if (nvs_get_str(h, nvsKey, raw.data(), &len) == ESP_OK) {
            raw.resize(len - 1);
            size_t pos = 0;
            while (pos < raw.size() && out.size() < kMaxDismissed) {
                size_t comma = raw.find(',', pos);
                std::string tok = (comma == std::string::npos) ? raw.substr(pos) : raw.substr(pos, comma - pos);
                if (!tok.empty()) out.push_back(std::move(tok));
                if (comma == std::string::npos) break;
                pos = comma + 1;
            }
        }
    }
    nvs_close(h);
}

static bool isDismissed(const std::vector<std::string>& keys, const std::string& key) {
    return std::find(keys.begin(), keys.end(), key) != keys.end();
}

static void markDismissed(const char* nvsKey, std::vector<std::string>& keys, const std::string& key) {
    if (key.empty() || isDismissed(keys, key)) return;
    keys.push_back(key);
    while (keys.size() > kMaxDismissed) keys.erase(keys.begin());
    saveDismissed(nvsKey, keys);
}

void init() {
    loadDismissed("dis_alerts", s_dismissedAlertKeys);
    loadDismissed("dis_calls", s_dismissedCallKeys);
    temperature_sensor_config_t cfg = TEMPERATURE_SENSOR_CONFIG_DEFAULT(-10, 80);
    if (temperature_sensor_install(&cfg, &s_temp) == ESP_OK) {
        temperature_sensor_enable(s_temp);
        float t = 0;
        if (temperature_sensor_get_celsius(s_temp, &t) == ESP_OK) {
            ESP_LOGI(TAG, "ESP32-S3 chip temp sensor ready (%.1f C)", t);
        }
    } else {
        s_temp = nullptr;
        ESP_LOGW(TAG, "Internal temp sensor unavailable");
    }
}

bool getChipTempC(float& outTempC) {
    if (!s_temp) return false;
    return temperature_sensor_get_celsius(s_temp, &outTempC) == ESP_OK;
}

const PhoneInfo& getPhoneInfo() { return s_phone; }
const EnvInfo& getEnvInfo() { return s_env; }
std::vector<PlannerItem> getAlerts() { return s_alerts; }
std::vector<PlannerItem> getMissedCalls() { return s_calls; }
std::vector<PlannerItem> getBirthdays() { return s_birthdays; }
std::vector<PlannerItem> getAnniversaries() { return s_anniv; }
std::vector<PlannerItem> getNotes() { return s_notes; }
std::vector<PlannerItem> getTodos() { return s_todos; }

void clearAlerts() {
    for (const auto& a : s_alerts) {
        std::string k = makeItemKey(a.title, a.sub);
        if (!isDismissed(s_dismissedAlertKeys, k)) {
            s_dismissedAlertKeys.push_back(std::move(k));
        }
    }
    while (s_dismissedAlertKeys.size() > kMaxDismissed) {
        s_dismissedAlertKeys.erase(s_dismissedAlertKeys.begin());
    }
    saveDismissed("dis_alerts", s_dismissedAlertKeys);
    s_alerts.clear();
}

void dismissAlertAt(size_t idx) {
    if (idx < s_alerts.size()) {
        std::string k = makeItemKey(s_alerts[idx].title, s_alerts[idx].sub);
        markDismissed("dis_alerts", s_dismissedAlertKeys, k);
        s_alerts.erase(s_alerts.begin() + static_cast<ptrdiff_t>(idx));
    }
}

void clearMissedCalls() {
    for (const auto& c : s_calls) {
        std::string k = makeItemKey(c.title, c.sub);
        if (!isDismissed(s_dismissedCallKeys, k)) {
            s_dismissedCallKeys.push_back(std::move(k));
        }
    }
    while (s_dismissedCallKeys.size() > kMaxDismissed) {
        s_dismissedCallKeys.erase(s_dismissedCallKeys.begin());
    }
    saveDismissed("dis_calls", s_dismissedCallKeys);
    s_calls.clear();
}

static void parseList(const cJSON* arr, std::vector<PlannerItem>& dst,
                      const std::vector<std::string>* dismissed = nullptr,
                      size_t maxItems = 12) {
    if (!cJSON_IsArray(arr)) return;
    dst.clear();
    int n = cJSON_GetArraySize(arr);
    // Input array from Android is already newest-first; keep stack order (index 0 = newest at top, oldest at bottom)
    for (int i = 0; i < n && dst.size() < maxItems; ++i) {
        const cJSON* o = cJSON_GetArrayItem(arr, i);
        if (!cJSON_IsObject(o)) continue;
        const cJSON* jt = cJSON_GetObjectItem(o, "title");
        const cJSON* js = cJSON_GetObjectItem(o, "sub");
        PlannerItem it;
        it.title = cJSON_IsString(jt) ? jt->valuestring : "";
        it.sub = cJSON_IsString(js) ? js->valuestring : "";
        it.done = cJSON_IsTrue(cJSON_GetObjectItem(o, "done"));
        if (it.title.empty()) continue;
        if (dismissed && isDismissed(*dismissed, makeItemKey(it.title, it.sub))) continue;
        dst.push_back(std::move(it));
    }
}

bool handleControlMessage(const char* type, const cJSON* doc) {
    if (!type || !doc) return false;
    int64_t nowMs = esp_timer_get_time() / 1000LL;

    if (std::strcmp(type, "phone_status") == 0) {
        s_phone.valid = true;
        s_phone.updatedMs = nowMs;
        const cJSON* jb = cJSON_GetObjectItem(doc, "batteryPct");
        if (cJSON_IsNumber(jb)) s_phone.batteryPct = jb->valueint;
        s_phone.charging = cJSON_IsTrue(cJSON_GetObjectItem(doc, "charging"));
        s_phone.btConnected = cJSON_IsTrue(cJSON_GetObjectItem(doc, "btConnected"));
        const cJSON* jn = cJSON_GetObjectItem(doc, "btName");
        if (cJSON_IsString(jn)) s_phone.btName = jn->valuestring;
        const cJSON* jnet = cJSON_GetObjectItem(doc, "network");
        if (cJSON_IsString(jnet)) s_phone.network = jnet->valuestring;
        return true;
    }

    if (std::strcmp(type, "env_sync") == 0) {
        s_env.valid = true;
        s_env.updatedMs = nowMs;
        const cJSON* jt = cJSON_GetObjectItem(doc, "tempC");
        if (cJSON_IsNumber(jt)) s_env.tempC = static_cast<float>(jt->valuedouble);
        const cJSON* jh = cJSON_GetObjectItem(doc, "humidityPct");
        if (cJSON_IsNumber(jh)) s_env.humidityPct = jh->valueint;
        const cJSON* ju = cJSON_GetObjectItem(doc, "uvIndex");
        if (cJSON_IsNumber(ju)) s_env.uvIndex = static_cast<float>(ju->valuedouble);
        const cJSON* ja = cJSON_GetObjectItem(doc, "aqi");
        if (cJSON_IsNumber(ja)) s_env.aqi = ja->valueint;
        const cJSON* jsr = cJSON_GetObjectItem(doc, "sunrise");
        if (cJSON_IsString(jsr)) s_env.sunrise = jsr->valuestring;
        const cJSON* jss = cJSON_GetObjectItem(doc, "sunset");
        if (cJSON_IsString(jss)) s_env.sunset = jss->valuestring;
        const cJSON* jm = cJSON_GetObjectItem(doc, "moonPhase");
        if (cJSON_IsString(jm)) s_env.moonPhase = jm->valuestring;
        const cJSON* jc = cJSON_GetObjectItem(doc, "city");
        if (cJSON_IsString(jc)) s_env.city = jc->valuestring;
        return true;
    }

    if (std::strcmp(type, "planner_sync") == 0) {
        parseList(cJSON_GetObjectItem(doc, "alerts"), s_alerts, &s_dismissedAlertKeys);
        parseList(cJSON_GetObjectItem(doc, "missedCalls"), s_calls, &s_dismissedCallKeys);
        parseList(cJSON_GetObjectItem(doc, "birthdays"), s_birthdays);
        parseList(cJSON_GetObjectItem(doc, "anniversaries"), s_anniv);
        parseList(cJSON_GetObjectItem(doc, "notes"), s_notes);
        parseList(cJSON_GetObjectItem(doc, "todos"), s_todos);
        return true;
    }

    if (std::strcmp(type, "notification_alert") == 0) {
        const cJSON* jt = cJSON_GetObjectItem(doc, "title");
        const cJSON* jb = cJSON_GetObjectItem(doc, "body");
        const cJSON* jc = cJSON_GetObjectItem(doc, "category");
        if (cJSON_IsString(jt) && jt->valuestring[0]) {
            PlannerItem it;
            it.title = jt->valuestring;
            it.sub = cJSON_IsString(jb) ? jb->valuestring : "";
            // Stack order: always insert new notification at top (index 0), oldest pushed to bottom
            s_alerts.insert(s_alerts.begin(), it);
            if (s_alerts.size() > 12) s_alerts.pop_back();
            if (cJSON_IsString(jc) && std::strcmp(jc->valuestring, "missed_call") == 0) {
                s_calls.insert(s_calls.begin(), it);
                if (s_calls.size() > 12) s_calls.pop_back();
            }
        }
        return false; // Let normal notification_alert handling play the category-specific tune!
    }

    return false;
}

}  // namespace nasha::hub
