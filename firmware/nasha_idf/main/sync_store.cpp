#include "sync_store.h"
#include "audio_output.h"
#include "sd_store.h"
#include "tone_store.h"
#include "wifi_manager.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_sntp.h"
#include "esp_timer.h"
#include "nvs.h"
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <vector>

namespace nasha::sync {

static const char* TAG = "nasha_sync";
static const char* kSyncNs = "nasha_sync";

struct ReminderRec {
    std::string id;
    std::string title;
    std::string date;
    std::string timeStr;
    int64_t triggerAtSec = 0;
    int64_t updatedAtMs = 0;
    bool completed = false;
    bool deleted = false;
    bool fired = false;
};

struct ChatRec {
    std::string id;
    std::string prompt;
    std::string reply;
    std::string source;
    int64_t tsMs = 0;
    int64_t updatedAtMs = 0;
};

static Identity s_identity;
static NotificationPrefs s_notif;
static std::vector<ReminderRec> s_reminders;
static std::vector<ChatRec> s_chats;
static uint8_t s_brightness = 100;
static bool s_sntpStarted = false;

static void loadNvsStr(nvs_handle_t h, const char* key, std::string& dst) {
    size_t len = 0;
    if (nvs_get_str(h, key, nullptr, &len) == ESP_OK && len > 1) {
        std::string tmp(len, '\0');
        if (nvs_get_str(h, key, tmp.data(), &len) == ESP_OK) {
            tmp.resize(len - 1);
            dst = std::move(tmp);
        }
    }
}

static void persistIdentity() {
    nvs_handle_t h;
    if (nvs_open(kSyncNs, NVS_READWRITE, &h) != ESP_OK) return;
    nvs_set_str(h, "bot_name", s_identity.botName.c_str());
    nvs_set_str(h, "nickname", s_identity.userNickname.c_str());
    nvs_set_str(h, "greeting", s_identity.greeting.c_str());
    nvs_set_i32(h, "tz_min", s_identity.tzOffsetMin);
    nvs_commit(h);
    nvs_close(h);
}

static void persistNotif() {
    nvs_handle_t h;
    if (nvs_open(kSyncNs, NVS_READWRITE, &h) != ESP_OK) return;
    nvs_set_u8(h, "ntf_en", s_notif.enabled ? 1 : 0);
    nvs_set_str(h, "ntf_tone", s_notif.tonePreset.c_str());
    nvs_set_str(h, "ntf_ctid", s_notif.customToneId.c_str());
    nvs_set_u8(h, "ntf_vol", static_cast<uint8_t>(std::max(0, std::min(100, s_notif.volumePct))));
    nvs_set_u8(h, "ntf_rem", s_notif.reminderAlerts ? 1 : 0);
    nvs_set_u8(h, "ntf_qh", s_notif.quietHoursEnabled ? 1 : 0);
    nvs_set_u8(h, "ntf_qhs", static_cast<uint8_t>(s_notif.quietStartHour));
    nvs_set_u8(h, "ntf_qhe", static_cast<uint8_t>(s_notif.quietEndHour));
    nvs_set_str(h, "ntf_r_t", s_notif.reminderTone.tonePreset.c_str());
    nvs_set_str(h, "ntf_r_c", s_notif.reminderTone.customToneId.c_str());
    nvs_set_str(h, "ntf_w_t", s_notif.whatsappTone.tonePreset.c_str());
    nvs_set_str(h, "ntf_w_c", s_notif.whatsappTone.customToneId.c_str());
    nvs_set_str(h, "ntf_m_t", s_notif.missedCallTone.tonePreset.c_str());
    nvs_set_str(h, "ntf_m_c", s_notif.missedCallTone.customToneId.c_str());
    nvs_set_str(h, "ntf_b_t", s_notif.batteryTone.tonePreset.c_str());
    nvs_set_str(h, "ntf_b_c", s_notif.batteryTone.customToneId.c_str());
    nvs_commit(h);
    nvs_close(h);
}

static void persistReminders() {
    cJSON* arr = cJSON_CreateArray();
    for (const auto& r : s_reminders) {
        if (r.deleted) continue;
        cJSON* o = cJSON_CreateObject();
        cJSON_AddStringToObject(o, "id", r.id.c_str());
        cJSON_AddStringToObject(o, "title", r.title.c_str());
        cJSON_AddStringToObject(o, "date", r.date.c_str());
        cJSON_AddStringToObject(o, "time", r.timeStr.c_str());
        cJSON_AddNumberToObject(o, "triggerAtSec", static_cast<double>(r.triggerAtSec));
        cJSON_AddNumberToObject(o, "updatedAtMs", static_cast<double>(r.updatedAtMs));
        cJSON_AddBoolToObject(o, "completed", r.completed);
        cJSON_AddItemToArray(arr, o);
    }
    char* printed = cJSON_PrintUnformatted(arr);
    if (printed) {
        nvs_handle_t h;
        if (nvs_open(kSyncNs, NVS_READWRITE, &h) == ESP_OK) {
            nvs_set_str(h, "rems_json", printed);
            nvs_commit(h);
            nvs_close(h);
        }
        cJSON_free(printed);
    }
    cJSON_Delete(arr);
}

static void upsertReminderJson(const cJSON* o) {
    if (!cJSON_IsObject(o)) return;
    const cJSON* jId = cJSON_GetObjectItem(o, "id");
    if (!cJSON_IsString(jId)) return;

    ReminderRec r;
    r.id = jId->valuestring;
    if (const cJSON* j = cJSON_GetObjectItem(o, "title"); cJSON_IsString(j)) r.title = j->valuestring;
    if (const cJSON* j = cJSON_GetObjectItem(o, "date"); cJSON_IsString(j)) r.date = j->valuestring;
    if (const cJSON* j = cJSON_GetObjectItem(o, "time"); cJSON_IsString(j)) r.timeStr = j->valuestring;
    if (const cJSON* j = cJSON_GetObjectItem(o, "triggerAtSec"); cJSON_IsNumber(j)) r.triggerAtSec = static_cast<int64_t>(j->valuedouble);
    if (const cJSON* j = cJSON_GetObjectItem(o, "updatedAtMs"); cJSON_IsNumber(j)) r.updatedAtMs = static_cast<int64_t>(j->valuedouble);
    if (const cJSON* j = cJSON_GetObjectItem(o, "completed"); cJSON_IsBool(j)) r.completed = cJSON_IsTrue(j);
    if (const cJSON* j = cJSON_GetObjectItem(o, "deleted"); cJSON_IsBool(j)) r.deleted = cJSON_IsTrue(j);

    auto it = std::find_if(s_reminders.begin(), s_reminders.end(), [&](const ReminderRec& x) { return x.id == r.id; });
    if (it != s_reminders.end()) {
        if (r.updatedAtMs >= it->updatedAtMs) {
            r.fired = (r.triggerAtSec == it->triggerAtSec) ? it->fired : false;
            *it = r;
        }
    } else if (s_reminders.size() < 40) {
        s_reminders.push_back(r);
    }
}

static void upsertChatJson(const cJSON* o) {
    if (!cJSON_IsObject(o)) return;
    const cJSON* jId = cJSON_GetObjectItem(o, "id");
    if (!cJSON_IsString(jId)) return;

    const cJSON* jDel = cJSON_GetObjectItem(o, "deleted");
    if (cJSON_IsBool(jDel) && cJSON_IsTrue(jDel)) {
        std::string delId = jId->valuestring;
        s_chats.erase(std::remove_if(s_chats.begin(), s_chats.end(), [&](const ChatRec& c) { return c.id == delId; }), s_chats.end());
        return;
    }

    ChatRec c;
    c.id = jId->valuestring;
    if (const cJSON* j = cJSON_GetObjectItem(o, "prompt"); cJSON_IsString(j)) c.prompt = j->valuestring;
    if (const cJSON* j = cJSON_GetObjectItem(o, "reply"); cJSON_IsString(j)) c.reply = j->valuestring;
    if (const cJSON* j = cJSON_GetObjectItem(o, "source"); cJSON_IsString(j)) c.source = j->valuestring;
    if (const cJSON* j = cJSON_GetObjectItem(o, "ts"); cJSON_IsNumber(j)) c.tsMs = static_cast<int64_t>(j->valuedouble);
    if (const cJSON* j = cJSON_GetObjectItem(o, "updatedAtMs"); cJSON_IsNumber(j)) c.updatedAtMs = static_cast<int64_t>(j->valuedouble);

    auto it = std::find_if(s_chats.begin(), s_chats.end(), [&](const ChatRec& x) { return x.id == c.id; });
    if (it != s_chats.end()) {
        if (c.updatedAtMs >= it->updatedAtMs) *it = c;
    } else {
        s_chats.insert(s_chats.begin(), c);
        if (s_chats.size() > 30) s_chats.resize(30);
    }
}

static void applySystemTimezone(int tzOffsetMin) {
    // POSIX TZ offset sign is inverted from ISO-8601 (UTC+5:30 -> "UTC-5:30")
    int clamped = std::max(-720, std::min(840, tzOffsetMin));
    char sign = (clamped >= 0) ? '-' : '+';
    int absMin = std::abs(clamped);
    int hr = absMin / 60;
    int mn = absMin % 60;
    char tzStr[24];
    snprintf(tzStr, sizeof(tzStr), "UTC%c%d:%02d", sign, hr, mn);
    setenv("TZ", tzStr, 1);
    tzset();
    ESP_LOGI(TAG, "System TZ applied: %s (tzOffsetMin=%d)", tzStr, clamped);
}

void init() {
    nvs_handle_t h;
    if (nvs_open(kSyncNs, NVS_READONLY, &h) == ESP_OK) {
        loadNvsStr(h, "bot_name", s_identity.botName);
        loadNvsStr(h, "nickname", s_identity.userNickname);
        loadNvsStr(h, "greeting", s_identity.greeting);
        int32_t tz = s_identity.tzOffsetMin;
        if (nvs_get_i32(h, "tz_min", &tz) == ESP_OK) s_identity.tzOffsetMin = tz;

        uint8_t u8 = 0;
        if (nvs_get_u8(h, "ntf_en", &u8) == ESP_OK) s_notif.enabled = u8 != 0;
        loadNvsStr(h, "ntf_tone", s_notif.tonePreset);
        loadNvsStr(h, "ntf_ctid", s_notif.customToneId);
        if (nvs_get_u8(h, "ntf_vol", &u8) == ESP_OK) {
            s_notif.volumePct = std::min<int>(u8, 100);
            nasha::audio_out::setToneVolume(static_cast<float>(s_notif.volumePct) / 100.0f);
        }
        if (nvs_get_u8(h, "ntf_rem", &u8) == ESP_OK) s_notif.reminderAlerts = u8 != 0;
        if (nvs_get_u8(h, "ntf_qh", &u8) == ESP_OK) s_notif.quietHoursEnabled = u8 != 0;
        if (nvs_get_u8(h, "ntf_qhs", &u8) == ESP_OK) s_notif.quietStartHour = u8;
        if (nvs_get_u8(h, "ntf_qhe", &u8) == ESP_OK) s_notif.quietEndHour = u8;
        loadNvsStr(h, "ntf_r_t", s_notif.reminderTone.tonePreset);
        loadNvsStr(h, "ntf_r_c", s_notif.reminderTone.customToneId);
        loadNvsStr(h, "ntf_w_t", s_notif.whatsappTone.tonePreset);
        loadNvsStr(h, "ntf_w_c", s_notif.whatsappTone.customToneId);
        loadNvsStr(h, "ntf_m_t", s_notif.missedCallTone.tonePreset);
        loadNvsStr(h, "ntf_m_c", s_notif.missedCallTone.customToneId);
        loadNvsStr(h, "ntf_b_t", s_notif.batteryTone.tonePreset);
        loadNvsStr(h, "ntf_b_c", s_notif.batteryTone.customToneId);
        if (nvs_get_u8(h, "bright", &u8) == ESP_OK) s_brightness = u8;
        if (nvs_get_u8(h, "vol", &u8) == ESP_OK) {
            uint8_t clamped = std::min<uint8_t>(u8, 100);
            nasha::audio_out::setVolume(static_cast<float>(clamped) / 100.0f);
        }

        std::string remsJson;
        loadNvsStr(h, "rems_json", remsJson);
        if (!remsJson.empty()) {
            cJSON* arr = cJSON_Parse(remsJson.c_str());
            if (cJSON_IsArray(arr)) {
                const cJSON* item = nullptr;
                cJSON_ArrayForEach(item, arr) upsertReminderJson(item);
            }
            cJSON_Delete(arr);
        }
        nvs_close(h);
    }
    ESP_LOGI(TAG, "Sync store ready: bot='%s' nick='%s' rems=%u ntf_en=%d vol=%d%% rem='%s' wa='%s' call='%s' bat='%s'",
             s_identity.botName.c_str(), s_identity.userNickname.c_str(),
             static_cast<unsigned>(s_reminders.size()),
             s_notif.enabled ? 1 : 0, s_notif.volumePct,
             s_notif.reminderTone.tonePreset.c_str(),
             s_notif.whatsappTone.tonePreset.c_str(),
             s_notif.missedCallTone.tonePreset.c_str(),
             s_notif.batteryTone.tonePreset.c_str());
}

void startSntp() {
    if (s_sntpStarted) return;
    s_sntpStarted = true;
    applySystemTimezone(s_identity.tzOffsetMin);
    esp_sntp_setoperatingmode(SNTP_OPMODE_POLL);
    esp_sntp_setservername(0, "pool.ntp.org");
    esp_sntp_init();
}

bool isTimeSynced() {
    time_t now = 0;
    time(&now);
    return now > 1700000000;
}

static bool isQuietHourNow() {
    if (!s_notif.quietHoursEnabled || !isTimeSynced()) return false;
    time_t now = 0;
    time(&now);
    now += s_identity.tzOffsetMin * 60;
    struct tm tmLocal = {};
    gmtime_r(&now, &tmLocal);
    int hr = tmLocal.tm_hour;
    if (s_notif.quietStartHour <= s_notif.quietEndHour) {
        return hr >= s_notif.quietStartHour && hr < s_notif.quietEndHour;
    }
    return hr >= s_notif.quietStartHour || hr < s_notif.quietEndHour;
}

bool handleControlMessage(const char* type, const cJSON* doc, std::string& outReplyAction) {
    outReplyAction.clear();
    if (!type || !doc) return false;

    if (std::strcmp(type, "identity_sync") == 0) {
        if (const cJSON* j = cJSON_GetObjectItem(doc, "botName"); cJSON_IsString(j)) s_identity.botName = j->valuestring;
        if (const cJSON* j = cJSON_GetObjectItem(doc, "userNickname"); cJSON_IsString(j)) s_identity.userNickname = j->valuestring;
        if (const cJSON* j = cJSON_GetObjectItem(doc, "greeting"); cJSON_IsString(j)) s_identity.greeting = j->valuestring;
        if (const cJSON* j = cJSON_GetObjectItem(doc, "tzOffsetMin"); cJSON_IsNumber(j)) s_identity.tzOffsetMin = j->valueint;
        applySystemTimezone(s_identity.tzOffsetMin);
        persistIdentity();
        nasha::sd::syncPredefinedReplies(s_identity.userNickname);
        ESP_LOGI(TAG, "Identity updated -> bot='%s' nick='%s' (SD replies synced)", s_identity.botName.c_str(), s_identity.userNickname.c_str());
        return true;
    }

    if (std::strcmp(type, "notification_prefs_sync") == 0) {
        if (const cJSON* j = cJSON_GetObjectItem(doc, "enabled"); cJSON_IsBool(j)) s_notif.enabled = cJSON_IsTrue(j);
        if (const cJSON* j = cJSON_GetObjectItem(doc, "tonePreset"); cJSON_IsString(j)) s_notif.tonePreset = j->valuestring;
        if (const cJSON* j = cJSON_GetObjectItem(doc, "customToneId"); cJSON_IsString(j)) s_notif.customToneId = j->valuestring;
        if (const cJSON* j = cJSON_GetObjectItem(doc, "volume"); cJSON_IsNumber(j)) {
            int v = static_cast<int>(j->valuedouble + 0.5);
            s_notif.volumePct = std::max(0, std::min(100, v));
            nasha::audio_out::setToneVolume(static_cast<float>(s_notif.volumePct) / 100.0f);
        }
        if (const cJSON* j = cJSON_GetObjectItem(doc, "reminderAlerts"); cJSON_IsBool(j)) s_notif.reminderAlerts = cJSON_IsTrue(j);
        if (const cJSON* j = cJSON_GetObjectItem(doc, "quietHoursEnabled"); cJSON_IsBool(j)) s_notif.quietHoursEnabled = cJSON_IsTrue(j);
        if (const cJSON* j = cJSON_GetObjectItem(doc, "quietStartHour"); cJSON_IsNumber(j)) s_notif.quietStartHour = j->valueint;
        if (const cJSON* j = cJSON_GetObjectItem(doc, "quietEndHour"); cJSON_IsNumber(j)) s_notif.quietEndHour = j->valueint;
        if (const cJSON* jCats = cJSON_GetObjectItem(doc, "categoryTones"); cJSON_IsObject(jCats)) {
            auto loadCat = [&](const char* key, CategoryTone& dst) {
                const cJSON* jc = cJSON_GetObjectItem(jCats, key);
                if (!cJSON_IsObject(jc)) return;
                if (const cJSON* jt = cJSON_GetObjectItem(jc, "tonePreset"); cJSON_IsString(jt)) dst.tonePreset = jt->valuestring;
                if (const cJSON* jid = cJSON_GetObjectItem(jc, "customToneId"); cJSON_IsString(jid)) dst.customToneId = jid->valuestring;
            };
            loadCat("reminder", s_notif.reminderTone);
            loadCat("whatsapp", s_notif.whatsappTone);
            loadCat("missed_call", s_notif.missedCallTone);
            loadCat("battery", s_notif.batteryTone);
        }
        persistNotif();
        ESP_LOGI(TAG, "Notif prefs synced: en=%d vol=%d%% rem='%s' wa='%s' call='%s' bat='%s'",
                 s_notif.enabled ? 1 : 0, s_notif.volumePct,
                 s_notif.reminderTone.tonePreset.empty() ? s_notif.tonePreset.c_str() : s_notif.reminderTone.tonePreset.c_str(),
                 s_notif.whatsappTone.tonePreset.empty() ? s_notif.tonePreset.c_str() : s_notif.whatsappTone.tonePreset.c_str(),
                 s_notif.missedCallTone.tonePreset.empty() ? s_notif.tonePreset.c_str() : s_notif.missedCallTone.tonePreset.c_str(),
                 s_notif.batteryTone.tonePreset.empty() ? s_notif.tonePreset.c_str() : s_notif.batteryTone.tonePreset.c_str());
        return true;
    }

    if (std::strcmp(type, "notification_alert") == 0) {
        bool urgent = cJSON_IsTrue(cJSON_GetObjectItem(doc, "urgent"));
        const cJSON* jCat = cJSON_GetObjectItem(doc, "category");
        const cJSON* jPreset = cJSON_GetObjectItem(doc, "tonePreset");
        const cJSON* jCustom = cJSON_GetObjectItem(doc, "customToneId");
        const cJSON* jVol = cJSON_GetObjectItem(doc, "volume");
        const char* catStr = cJSON_IsString(jCat) ? jCat->valuestring : "";
        const char* presetStr = cJSON_IsString(jPreset) ? jPreset->valuestring : nullptr;
        const char* customStr = cJSON_IsString(jCustom) ? jCustom->valuestring : nullptr;
        int vol = cJSON_IsNumber(jVol) ? static_cast<int>(jVol->valuedouble + 0.5) : -1;
        bool quietSkip = (!urgent && isQuietHourNow());
        ESP_LOGI(TAG, "Alert tone req: cat='%s' preset='%s' custom='%s' vol=%d en=%d quietSkip=%d muted=%d",
                 catStr, presetStr ? presetStr : "", customStr ? customStr : "",
                 vol, s_notif.enabled ? 1 : 0, quietSkip ? 1 : 0,
                 nasha::audio_out::isMuted() ? 1 : 0);
        if (s_notif.enabled && !quietSkip) {
            playNotificationToneForCategory(catStr, presetStr, customStr, vol);
        }
        return true;
    }

    if (std::strcmp(type, "reminders_sync") == 0) {
        const cJSON* arr = cJSON_GetObjectItem(doc, "items");
        if (cJSON_IsArray(arr)) {
            const cJSON* item = nullptr;
            cJSON_ArrayForEach(item, arr) upsertReminderJson(item);
            persistReminders();
        }
        return true;
    }

    if (std::strcmp(type, "reminder_upsert") == 0) {
        upsertReminderJson(cJSON_GetObjectItem(doc, "item"));
        persistReminders();
        return true;
    }

    if (std::strcmp(type, "reminder_complete") == 0) {
        const cJSON* jId = cJSON_GetObjectItem(doc, "id");
        if (cJSON_IsString(jId)) {
            std::string id = jId->valuestring;
            bool done = cJSON_IsTrue(cJSON_GetObjectItem(doc, "completed"));
            int64_t updatedAt = 0;
            if (const cJSON* ju = cJSON_GetObjectItem(doc, "updatedAtMs"); cJSON_IsNumber(ju)) {
                updatedAt = static_cast<int64_t>(ju->valuedouble);
            }
            for (auto& r : s_reminders) {
                if (r.id == id) {
                    if (updatedAt <= 0 || updatedAt >= r.updatedAtMs) {
                        r.completed = done;
                        if (done) r.fired = true;
                        else r.fired = false;
                        if (updatedAt > 0) r.updatedAtMs = updatedAt;
                    }
                    break;
                }
            }
            persistReminders();
        }
        return true;
    }

    if (std::strcmp(type, "reminder_delete") == 0) {
        const cJSON* jId = cJSON_GetObjectItem(doc, "id");
        if (cJSON_IsString(jId)) {
            std::string id = jId->valuestring;
            s_reminders.erase(std::remove_if(s_reminders.begin(), s_reminders.end(), [&](const ReminderRec& r) { return r.id == id; }), s_reminders.end());
            persistReminders();
        }
        return true;
    }

    if (std::strcmp(type, "reminder_fired") == 0) {
        const cJSON* jId = cJSON_GetObjectItem(doc, "id");
        bool alreadyFired = false;
        time_t now = 0;
        time(&now);
        if (cJSON_IsString(jId)) {
            std::string id = jId->valuestring;
            for (auto& r : s_reminders) {
                if (r.id == id) {
                    alreadyFired = r.fired;
                    r.fired = true;
                    r.completed = true;
                    if (now > 1700000000) r.updatedAtMs = static_cast<int64_t>(now) * 1000LL;
                    break;
                }
            }
            persistReminders();
        }
        if (!alreadyFired) {
            outReplyAction = "reminder_fired_alert";
        }
        return true;
    }

    if (std::strcmp(type, "chat_history_sync") == 0) {
        const cJSON* arr = cJSON_GetObjectItem(doc, "items");
        if (cJSON_IsArray(arr)) {
            const cJSON* item = nullptr;
            cJSON_ArrayForEach(item, arr) upsertChatJson(item);
        }
        return true;
    }

    if (std::strcmp(type, "chat_history_append") == 0) {
        upsertChatJson(cJSON_GetObjectItem(doc, "item"));
        return true;
    }

    if (std::strcmp(type, "chat_history_delete") == 0) {
        const cJSON* jId = cJSON_GetObjectItem(doc, "id");
        if (cJSON_IsString(jId)) {
            std::string id = jId->valuestring;
            s_chats.erase(std::remove_if(s_chats.begin(), s_chats.end(), [&](const ChatRec& c) { return c.id == id; }), s_chats.end());
        }
        return true;
    }

    if (std::strcmp(type, "chat_history_clear") == 0) {
        s_chats.clear();
        return true;
    }

    if (std::strcmp(type, "device_status_request") == 0) {
        outReplyAction = "send_status";
        return true;
    }

    if (std::strcmp(type, "device_command") == 0) {
        const cJSON* jCmd = cJSON_GetObjectItem(doc, "command");
        if (!cJSON_IsString(jCmd)) return true;
        const char* cmd = jCmd->valuestring;
        if (std::strcmp(cmd, "set_volume") == 0) {
            if (const cJSON* jv = cJSON_GetObjectItem(doc, "volume"); cJSON_IsNumber(jv)) {
                int pct = static_cast<int>(jv->valuedouble + 0.5);
                if (pct < 0) pct = 0;
                if (pct > 100) pct = 100;
                nasha::audio_out::setVolume(static_cast<float>(pct) / 100.0f);
                nvs_handle_t h;
                if (nvs_open(kSyncNs, NVS_READWRITE, &h) == ESP_OK) {
                    nvs_set_u8(h, "vol", static_cast<uint8_t>(pct));
                    nvs_commit(h);
                    nvs_close(h);
                }
                ESP_LOGI(TAG, "Volume -> %d%%", pct);
                outReplyAction = "send_status";
            }
        } else if (std::strcmp(cmd, "set_tone_volume") == 0) {
            if (const cJSON* jv = cJSON_GetObjectItem(doc, "volume"); cJSON_IsNumber(jv)) {
                setToneVolumePct(static_cast<int>(jv->valuedouble + 0.5));
            }
        } else if (std::strcmp(cmd, "set_mute") == 0) {
            bool muted = cJSON_IsTrue(cJSON_GetObjectItem(doc, "muted"));
            nasha::audio_out::setMuted(muted);
            ESP_LOGI(TAG, "Muted -> %d", muted ? 1 : 0);
            outReplyAction = "send_status";
        } else if (std::strcmp(cmd, "set_brightness") == 0) {
            if (const cJSON* jb = cJSON_GetObjectItem(doc, "brightness"); cJSON_IsNumber(jb)) {
                setBrightness(static_cast<uint8_t>(std::max(10, std::min(100, jb->valueint))));
                outReplyAction = "send_status";
            }
        } else if (std::strcmp(cmd, "test_chime") == 0) {
            playActiveNotificationTone();
        } else if (std::strcmp(cmd, "preview_tone") == 0) {
            const cJSON* jPreset = cJSON_GetObjectItem(doc, "tonePreset");
            const cJSON* jCustom = cJSON_GetObjectItem(doc, "customToneId");
            const cJSON* jVol = cJSON_GetObjectItem(doc, "volume");
            playActiveNotificationTone(
                cJSON_IsString(jPreset) ? jPreset->valuestring : nullptr,
                cJSON_IsString(jCustom) ? jCustom->valuestring : nullptr,
                cJSON_IsNumber(jVol) ? static_cast<int>(jVol->valuedouble + 0.5) : -1
            );
        } else if (std::strcmp(cmd, "delete_tone") == 0) {
            if (const cJSON* jId = cJSON_GetObjectItem(doc, "id"); cJSON_IsString(jId)) {
                std::string err;
                nasha::tone_store::deleteTone(jId->valuestring, err);
                onCustomToneDeleted(jId->valuestring);
            }
        } else if (std::strcmp(cmd, "stop_audio") == 0) {
            nasha::tone_store::stopPlayback();
            nasha::audio_out::cancelAndClear();
        } else if (std::strcmp(cmd, "reboot") == 0) {
            outReplyAction = "reboot";
        }
        return true;
    }

    if (std::strcmp(type, "media_control") == 0) {
        const cJSON* ja = cJSON_GetObjectItem(doc, "action");
        if (cJSON_IsString(ja)) {
            if (std::strcmp(ja->valuestring, "duck") == 0) nasha::audio_out::setDucking(true);
            else if (std::strcmp(ja->valuestring, "resume") == 0) nasha::audio_out::setDucking(false);
            else if (std::strcmp(ja->valuestring, "pause") == 0) {
                // Do not flush the music ring buffer on remote metadata pause ticks (YouTube seek/buffer blips);
                // true pauses already flush via LBRA source_silence, and local TFT Pause still flushes immediately.
            }
            else if (std::strcmp(ja->valuestring, "play") == 0) nasha::audio_out::setDucking(false);
            else if (std::strcmp(ja->valuestring, "stop") == 0) {
                nasha::tone_store::stopPlayback();
                nasha::audio_out::cancelAndClear();
            }
        }
        return true;
    }

    if (std::strcmp(type, "wifi_provision") == 0) {
        const cJSON* jSsid = cJSON_GetObjectItem(doc, "ssid");
        const cJSON* jPass = cJSON_GetObjectItem(doc, "password");
        if (cJSON_IsString(jSsid)) {
            std::string pass = cJSON_IsString(jPass) ? jPass->valuestring : "";
            nasha::wifi::provisionAndConnect(jSsid->valuestring, pass);
            outReplyAction = "wifi_status";
        }
        return true;
    }

    return false;
}

bool checkDueReminders(std::string& outId, std::string& outTitle, std::string& outTime) {
    if (!isTimeSynced()) return false;
    time_t now = 0;
    time(&now);
    bool expiredAny = false;
    for (auto& r : s_reminders) {
        if (r.deleted || r.completed || r.triggerAtSec <= 0) continue;
        if (now >= r.triggerAtSec) {
            if (!r.fired && (now - r.triggerAtSec) < 120) {
                r.fired = true;
                r.completed = true;
                r.updatedAtMs = static_cast<int64_t>(now) * 1000LL;
                outId = r.id;
                outTitle = r.title;
                outTime = r.timeStr;
                persistReminders();
                return true;
            } else {
                // Past due (>120s overdue, e.g. offline/rebooted): auto-complete silently
                r.fired = true;
                r.completed = true;
                r.updatedAtMs = static_cast<int64_t>(now) * 1000LL;
                expiredAny = true;
                ESP_LOGI(TAG, "Auto-completed overdue reminder: '%s' (%s)", r.title.c_str(), r.timeStr.c_str());
            }
        }
    }
    if (expiredAny) persistReminders();
    return false;
}

const Identity& getIdentity() { return s_identity; }
const NotificationPrefs& getNotificationPrefs() { return s_notif; }

int getActiveReminderCount() {
    int c = 0;
    for (const auto& r : s_reminders) {
        if (!r.deleted && !r.completed) ++c;
    }
    return c;
}

int getChatCount() { return static_cast<int>(s_chats.size()); }
uint8_t getBrightness() { return s_brightness; }

void setBrightness(uint8_t pct) {
    s_brightness = pct;
    nvs_handle_t h;
    if (nvs_open(kSyncNs, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_u8(h, "bright", s_brightness);
        nvs_commit(h);
        nvs_close(h);
    }
}

void setToneVolumePct(int pct) {
    int clamped = std::max(0, std::min(100, pct));
    s_notif.volumePct = clamped;
    nasha::audio_out::setToneVolume(static_cast<float>(clamped) / 100.0f);
    persistNotif();
    ESP_LOGI(TAG, "Tone volume -> %d%%", clamped);
}

void dumpRemindersToLog() {
    int active = 0, done = 0;
    for (const auto& r : s_reminders) {
        if (r.deleted) continue;
        if (r.completed) done++; else active++;
        ESP_LOGI(TAG, "  [%s] %s %s — %s",
                 r.completed ? "DONE" : "ACTIVE",
                 r.date.c_str(), r.timeStr.c_str(), r.title.c_str());
    }
    ESP_LOGI(TAG, "Reminders total: %d active, %d completed", active, done);
}

std::vector<ReminderSummary> listActiveReminders() {
    std::vector<ReminderSummary> out;
    for (const auto& r : s_reminders) {
        if (r.deleted || r.completed) continue;
        out.push_back(ReminderSummary{r.id, r.title, r.date, r.timeStr});
    }
    return out;
}

bool markReminderCompleted(const std::string& id) {
    for (auto& r : s_reminders) {
        if (!r.deleted && r.id == id) {
            r.completed = true;
            r.updatedAtMs = esp_timer_get_time() / 1000LL;
            persistReminders();
            return true;
        }
    }
    return false;
}

void onCustomToneDeleted(const std::string& id) {
    if (id.empty()) return;
    bool changed = false;
    auto clearIfMatch = [&](std::string& preset, std::string& cid) {
        if (cid == id) {
            cid.clear();
            preset = "LoveBot Chime";
            changed = true;
        }
    };
    clearIfMatch(s_notif.tonePreset, s_notif.customToneId);
    clearIfMatch(s_notif.reminderTone.tonePreset, s_notif.reminderTone.customToneId);
    clearIfMatch(s_notif.whatsappTone.tonePreset, s_notif.whatsappTone.customToneId);
    clearIfMatch(s_notif.missedCallTone.tonePreset, s_notif.missedCallTone.customToneId);
    clearIfMatch(s_notif.batteryTone.tonePreset, s_notif.batteryTone.customToneId);
    if (changed) {
        persistNotif();
        ESP_LOGI(TAG, "Active custom tone '%s' deleted -> fallback to 'LoveBot Chime'", id.c_str());
    }
}

void playActiveNotificationTone(const char* presetOverride, const char* customIdOverride, int volumeOverride) {
    int vol = (volumeOverride >= 0) ? std::max(0, std::min(100, volumeOverride)) : s_notif.volumePct;
    const char* preset = (presetOverride && presetOverride[0] != '\0') ? presetOverride : s_notif.tonePreset.c_str();
    const char* customId = customIdOverride ? customIdOverride : s_notif.customToneId.c_str();

    if (preset && std::strcmp(preset, "Silent") == 0 && (!customId || customId[0] == '\0')) {
        ESP_LOGI(TAG, "Alert tone skipped (Silent)");
        return;
    }
    if (customId && customId[0] != '\0') {
        if (nasha::tone_store::playToneAsync(customId, vol)) {
            ESP_LOGI(TAG, "Playing custom SD tone '%s' vol=%d%%", customId, vol);
            return;
        }
        ESP_LOGW(TAG, "Custom SD tone '%s' not found on SD (mounted=%d) -> fallback to preset '%s'",
                 customId, nasha::tone_store::isMounted() ? 1 : 0, preset ? preset : "");
    }
    nasha::audio_out::playChime(preset, vol);
}

void playNotificationToneForCategory(const char* category, const char* presetOverride, const char* customIdOverride, int volumeOverride) {
    // 1. Prefer explicit tune sent inside the live alert message (always fresh from Android)
    const bool hasExplicit = (presetOverride && presetOverride[0] != '\0') ||
                             (customIdOverride && customIdOverride[0] != '\0');
    if (hasExplicit) {
        playActiveNotificationTone(presetOverride, customIdOverride, volumeOverride);
        return;
    }
    // 2. Otherwise use the synced per-category tune stored in ESP32 NVS (e.g. on-device reminder alarm)
    const CategoryTone* ct = nullptr;
    if (category && category[0] != '\0') {
        if (std::strcmp(category, "reminder") == 0) ct = &s_notif.reminderTone;
        else if (std::strcmp(category, "whatsapp") == 0) ct = &s_notif.whatsappTone;
        else if (std::strcmp(category, "missed_call") == 0) ct = &s_notif.missedCallTone;
        else if (std::strcmp(category, "battery") == 0) ct = &s_notif.batteryTone;
    }
    if (ct && (!ct->tonePreset.empty() || !ct->customToneId.empty())) {
        playActiveNotificationTone(
            ct->tonePreset.empty() ? "LoveBot Chime" : ct->tonePreset.c_str(),
            ct->customToneId.c_str(),
            volumeOverride
        );
        return;
    }
    // 3. Global fallback
    playActiveNotificationTone(nullptr, nullptr, volumeOverride);
}

std::string buildDeviceStatusJson(const std::string& deviceId, const std::string& stateName) {
    cJSON* root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "type", "device_status");
    cJSON_AddStringToObject(root, "deviceId", deviceId.c_str());
    cJSON_AddStringToObject(root, "deviceName", s_identity.botName.c_str());
    cJSON_AddStringToObject(root, "fwVersion", "1.1.0");
    cJSON_AddStringToObject(root, "ip", nasha::wifi::getIpAddress().c_str());
    cJSON_AddStringToObject(root, "wifiSsid", nasha::wifi::getSsid().c_str());
    cJSON_AddNumberToObject(root, "rssiDbm", nasha::wifi::getRssi());
    cJSON_AddNumberToObject(root, "freeHeapBytes", static_cast<double>(esp_get_free_heap_size()));
    cJSON_AddNumberToObject(root, "freePsramBytes", static_cast<double>(heap_caps_get_free_size(MALLOC_CAP_SPIRAM)));
    cJSON_AddNumberToObject(root, "uptimeSec", static_cast<double>(esp_timer_get_time() / 1000000LL));
    cJSON_AddNumberToObject(root, "volume", static_cast<int>(nasha::audio_out::getVolume() * 100.0f + 0.5f));
    cJSON_AddNumberToObject(root, "brightness", s_brightness);
    cJSON_AddBoolToObject(root, "muted", nasha::audio_out::isMuted());
    cJSON_AddStringToObject(root, "state", stateName.c_str());
    cJSON_AddNumberToObject(root, "reminderCount", getActiveReminderCount());
    cJSON_AddNumberToObject(root, "chatCount", getChatCount());
    cJSON_AddNumberToObject(root, "ttsPacketsRx", static_cast<double>(nasha::audio_out::getPacketsReceived()));
    cJSON_AddNumberToObject(root, "ttsPacketsDropped", static_cast<double>(nasha::audio_out::getPacketsDropped()));
    cJSON_AddNumberToObject(root, "ttsUnderruns", static_cast<double>(nasha::audio_out::getUnderrunCount()));
    cJSON_AddBoolToObject(root, "timeSynced", isTimeSynced());

    char* printed = cJSON_PrintUnformatted(root);
    std::string out = printed ? printed : "{}";
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return out;
}

}  // namespace nasha::sync
