#include "face_studio.h"
#include "cJSON.h"
#include "esp_log.h"
#include "nvs.h"
#include <algorithm>
#include <ctime>

namespace nasha::face_studio {

static const char* TAG = "nasha_face";
static const char* kNvsNs = "nasha_fs";
static State s_st;

static int32_t todayKey() {
    time_t now = 0;
    time(&now);
    if (now < 1700000000) return 0;
    struct tm ti = {};
    localtime_r(&now, &ti);
    return (ti.tm_year + 1900) * 10000 + (ti.tm_mon + 1) * 100 + ti.tm_mday;
}

static void save() {
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READWRITE, &h) != ESP_OK) return;
    nvs_set_u32(h, "xp", s_st.xp);
    nvs_set_u8(h, "lvl", s_st.level);
    nvs_set_u8(h, "gstg", s_st.gardenStage);
    nvs_set_u8(h, "gw", s_st.gardenWaterDays);
    nvs_set_i32(h, "lwk", s_st.lastWaterDayKey);
    nvs_set_u16(h, "stk", s_st.careStreak);
    nvs_set_i32(h, "lck", s_st.lastCareDayKey);
    nvs_set_u8(h, "mood", s_st.moodPct);
    nvs_set_u32(h, "pets", s_st.petCount);
    nvs_set_u32(h, "cht", s_st.chatsCount);
    nvs_set_u32(h, "gms", s_st.gamesCount);
    nvs_set_u32(h, "rmd", s_st.remindersDone);
    nvs_set_u16(h, "bdg", s_st.badgeMask);
    nvs_commit(h);
    nvs_close(h);
}

static void recomputeBadgesAndLevel() {
    uint8_t lvl = static_cast<uint8_t>(1 + (s_st.xp / 100U));
    if (lvl > 10) lvl = 10;
    s_st.level = lvl;
    if (s_st.chatsCount >= 1)     s_st.badgeMask |= (1U << 0); // First Chat
    if (s_st.chatsCount >= 25)    s_st.badgeMask |= (1U << 1); // Chatterbox
    if (s_st.petCount >= 5)       s_st.badgeMask |= (1U << 2); // Best Friend
    if (s_st.gardenStage >= 3)    s_st.badgeMask |= (1U << 3); // Gardener
    if (s_st.gamesCount >= 5)     s_st.badgeMask |= (1U << 4); // Gamer
    if (s_st.careStreak >= 3)     s_st.badgeMask |= (1U << 5); // Dedicated
    if (s_st.remindersDone >= 3)  s_st.badgeMask |= (1U << 6); // Organized
    if (s_st.level >= 5)          s_st.badgeMask |= (1U << 7); // Evolved
}

void init() {
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READONLY, &h) == ESP_OK) {
        nvs_get_u32(h, "xp", &s_st.xp);
        nvs_get_u8(h, "lvl", &s_st.level);
        nvs_get_u8(h, "gstg", &s_st.gardenStage);
        nvs_get_u8(h, "gw", &s_st.gardenWaterDays);
        nvs_get_i32(h, "lwk", &s_st.lastWaterDayKey);
        nvs_get_u16(h, "stk", &s_st.careStreak);
        nvs_get_i32(h, "lck", &s_st.lastCareDayKey);
        nvs_get_u8(h, "mood", &s_st.moodPct);
        nvs_get_u32(h, "pets", &s_st.petCount);
        nvs_get_u32(h, "cht", &s_st.chatsCount);
        nvs_get_u32(h, "gms", &s_st.gamesCount);
        nvs_get_u32(h, "rmd", &s_st.remindersDone);
        nvs_get_u16(h, "bdg", &s_st.badgeMask);
        nvs_close(h);
    }
    if (s_st.level == 0) s_st.level = 1;
    if (s_st.moodPct == 0) s_st.moodPct = 75;
    recomputeBadgesAndLevel();
    ESP_LOGI(TAG, "Face Studio ready: Lv.%u %s xp=%lu garden=%s badges=%d/8",
             s_st.level, getLevelTitle(s_st.level),
             static_cast<unsigned long>(s_st.xp),
             getGardenName(s_st.gardenStage),
             getUnlockedBadgeCount());
}

const State& getState() { return s_st; }

const char* getLevelTitle(uint8_t level) {
    static const char* kTitles[10] = {
        "STAR BUD", "PIXEL PAL", "CYBER KIT", "COMPANION", "NEON SPROUT",
        "GLOW SPRITE", "AURA MATE", "ASTRO BOT", "NOVA GUARD", "NEBULA CORE"
    };
    if (level < 1) level = 1;
    if (level > 10) level = 10;
    return kTitles[level - 1];
}

const char* getGardenName(uint8_t stage) {
    static const char* kNames[5] = {"SEED", "SPROUT", "BUD", "BLOOM", "LOTUS"};
    if (stage > 4) stage = 4;
    return kNames[stage];
}

int getUnlockedBadgeCount() {
    int c = 0;
    for (int i = 0; i < 8; ++i) if (s_st.badgeMask & (1U << i)) ++c;
    return c;
}

void addXp(uint32_t amount) {
    s_st.xp += amount;
    recomputeBadgesAndLevel();
    save();
}

void recordChat() {
    s_st.chatsCount++;
    s_st.moodPct = static_cast<uint8_t>(std::min(100, static_cast<int>(s_st.moodPct) + 2));
    addXp(10);
}

void recordGamePlayed() {
    s_st.gamesCount++;
    s_st.moodPct = static_cast<uint8_t>(std::min(100, static_cast<int>(s_st.moodPct) + 4));
    addXp(15);
}

void recordReminderDone() {
    s_st.remindersDone++;
    addXp(12);
}

void petRobot() {
    s_st.petCount++;
    s_st.moodPct = static_cast<uint8_t>(std::min(100, static_cast<int>(s_st.moodPct) + 5));
    addXp(5);
}

bool dailyCheckIn() {
    int32_t tk = todayKey();
    if (tk > 0 && s_st.lastCareDayKey == tk) return false;
    s_st.lastCareDayKey = tk;
    s_st.careStreak++;
    s_st.moodPct = static_cast<uint8_t>(std::min(100, static_cast<int>(s_st.moodPct) + 10));
    addXp(25);
    return true;
}

bool waterGarden() {
    int32_t tk = todayKey();
    if (tk > 0 && s_st.lastWaterDayKey == tk) return false;
    s_st.lastWaterDayKey = tk;
    s_st.gardenWaterDays++;
    if (s_st.gardenStage < 4) s_st.gardenStage = static_cast<uint8_t>(std::min(4, s_st.gardenWaterDays / 2 + 1));
    addXp(20);
    return true;
}

std::string getStatusJson() {
    cJSON* r = cJSON_CreateObject();
    cJSON_AddNumberToObject(r, "xp", s_st.xp);
    cJSON_AddNumberToObject(r, "level", s_st.level);
    cJSON_AddStringToObject(r, "title", getLevelTitle(s_st.level));
    cJSON_AddStringToObject(r, "garden", getGardenName(s_st.gardenStage));
    cJSON_AddNumberToObject(r, "streak", s_st.careStreak);
    cJSON_AddNumberToObject(r, "moodPct", s_st.moodPct);
    cJSON_AddNumberToObject(r, "badges", getUnlockedBadgeCount());
    char* p = cJSON_PrintUnformatted(r);
    std::string out = p ? p : "{}";
    if (p) cJSON_free(p);
    cJSON_Delete(r);
    return out;
}

}  // namespace nasha::face_studio
