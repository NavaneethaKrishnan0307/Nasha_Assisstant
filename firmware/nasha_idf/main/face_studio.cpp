#include "face_studio.h"
#include "cJSON.h"
#include "esp_log.h"
#include "nvs.h"
#include <algorithm>
#include <cstdio>
#include <cstring>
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

static void refreshDailyTasksIfNewDay() {
    int32_t tk = todayKey();
    if (tk > 0 && s_st.taskDayKey != tk) {
        s_st.taskDayKey = tk;
        s_st.dailyWater = 0;
        s_st.dailyChats = 0;
        s_st.dailyGames = 0;
        s_st.dailyTaskClaimedMask = 0;
    }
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
    nvs_set_u8(h, "seed", s_st.seeds);
    nvs_set_u8(h, "est", s_st.eyeStyle);
    nvs_set_u8(h, "ecl", s_st.eyeColor);
    nvs_set_u8(h, "blsh", s_st.blushOn ? 1 : 0);
    nvs_set_u8(h, "emsk", s_st.eyeMask);
    nvs_set_u8(h, "cmsk", s_st.colorMask);
    nvs_set_i32(h, "tdk", s_st.taskDayKey);
    nvs_set_u8(h, "dw", s_st.dailyWater);
    nvs_set_u8(h, "dc", s_st.dailyChats);
    nvs_set_u8(h, "dg", s_st.dailyGames);
    nvs_set_u8(h, "dtm", s_st.dailyTaskClaimedMask);
    nvs_set_u32(h, "hrv", s_st.harvestCount);
    uint32_t packedPlots = (static_cast<uint32_t>(s_st.plotState[0]) & 0x3U)
                         | ((static_cast<uint32_t>(s_st.plotState[1]) & 0x3U) << 2)
                         | ((static_cast<uint32_t>(s_st.plotState[2]) & 0x3U) << 4)
                         | ((static_cast<uint32_t>(s_st.plotState[3]) & 0x3U) << 6)
                         | ((static_cast<uint32_t>(s_st.plotCrop[0]) & 0x3U) << 8)
                         | ((static_cast<uint32_t>(s_st.plotCrop[1]) & 0x3U) << 10)
                         | ((static_cast<uint32_t>(s_st.plotCrop[2]) & 0x3U) << 12)
                         | ((static_cast<uint32_t>(s_st.plotCrop[3]) & 0x3U) << 14);
    nvs_set_u32(h, "plt", packedPlots);
    nvs_commit(h);
    nvs_close(h);
}

static void queueCelebration(const char* text, uint8_t equipEye = 0xFF, uint8_t equipColor = 0xFF) {
    s_st.hasPendingCelebration = true;
    snprintf(s_st.pendingUnlockText, sizeof(s_st.pendingUnlockText), "%s", text ? text : "NEW UNLOCK!");
    if (equipEye != 0xFF) s_st.pendingEquipEye = equipEye;
    if (equipColor != 0xFF) s_st.pendingEquipColor = equipColor;
}

static void recomputeUnlocks(bool celebrate) {
    uint8_t prevLvl = s_st.level;
    uint8_t prevEyeMask = s_st.eyeMask;
    uint8_t prevColMask = s_st.colorMask;
    uint8_t prevGarden = s_st.gardenStage;

    uint8_t lvl = static_cast<uint8_t>(1 + (s_st.xp / 100U));
    if (lvl > 10) lvl = 10;
    s_st.level = lvl;

    // 4-stage Living Mini Garden (0=Sprouts, 1=Meadow, 2=Pond & Lanterns, 3=Crystal Grove)
    uint8_t gs = s_st.gardenStage;
    if (gs > 3) gs = 3;
    if (s_st.gardenWaterDays >= 10 || s_st.seeds >= 6) gs = std::max<uint8_t>(gs, 3);
    else if (s_st.gardenWaterDays >= 6 || s_st.seeds >= 4) gs = std::max<uint8_t>(gs, 2);
    else if (s_st.gardenWaterDays >= 3 || s_st.seeds >= 2) gs = std::max<uint8_t>(gs, 1);
    s_st.gardenStage = gs;

    // 8 Achievement Badges
    if (s_st.chatsCount >= 1)     s_st.badgeMask |= (1U << 0); // 1st Chat
    if (s_st.chatsCount >= 25)    s_st.badgeMask |= (1U << 1); // 25 Chats
    if (s_st.petCount >= 5)       s_st.badgeMask |= (1U << 2); // Best Pal
    if (s_st.gardenStage >= 2)    s_st.badgeMask |= (1U << 3); // Gardener (Pond)
    if (s_st.gamesCount >= 5)     s_st.badgeMask |= (1U << 4); // Gamer
    if (s_st.careStreak >= 3)     s_st.badgeMask |= (1U << 5); // Streak 3
    if (s_st.remindersDone >= 3)  s_st.badgeMask |= (1U << 6); // Organized
    if (s_st.level >= 5)          s_st.badgeMask |= (1U << 7); // Evolved Lv.5

    // Task-gated Eye Styles & Colors
    s_st.eyeMask |= 0x01;   // ROUND always unlocked
    s_st.colorMask |= 0x01; // CYAN always unlocked
    if (s_st.careStreak >= 7 || s_st.chatsCount >= 10) s_st.eyeMask |= (1U << 1); // ANIME
    if (s_st.gamesCount >= 3)                          s_st.eyeMask |= (1U << 2); // PIXEL
    if (s_st.level >= 5)                               s_st.eyeMask |= (1U << 3); // VISOR

    if (s_st.careStreak >= 3)                          s_st.colorMask |= (1U << 1); // MINT
    if (s_st.careStreak >= 6)                          s_st.colorMask |= (1U << 2); // AMBER
    if (s_st.gardenStage >= 1)                         s_st.colorMask |= (1U << 3); // ROSE
    if (getUnlockedBadgeCount() >= 6)                  s_st.colorMask |= (1U << 4); // VIOLET

    // Safety fallback if somehow current selection isn't unlocked
    if (!isEyeUnlocked(s_st.eyeStyle)) s_st.eyeStyle = 0;
    if (!isColorUnlocked(s_st.eyeColor)) s_st.eyeColor = 0;

    if (celebrate) {
        if ((s_st.eyeMask & (1U << 3)) && !(prevEyeMask & (1U << 3))) {
            queueCelebration("VISOR EYES UNLOCKED!", 3, 0xFF);
        } else if ((s_st.eyeMask & (1U << 2)) && !(prevEyeMask & (1U << 2))) {
            queueCelebration("PIXEL EYES UNLOCKED!", 2, 0xFF);
        } else if ((s_st.eyeMask & (1U << 1)) && !(prevEyeMask & (1U << 1))) {
            queueCelebration("ANIME EYES UNLOCKED!", 1, 0xFF);
        } else if ((s_st.colorMask & (1U << 4)) && !(prevColMask & (1U << 4))) {
            queueCelebration("VIOLET COLOR UNLOCKED!", 0xFF, 4);
        } else if ((s_st.colorMask & (1U << 3)) && !(prevColMask & (1U << 3))) {
            queueCelebration("ROSE COLOR UNLOCKED!", 0xFF, 3);
        } else if ((s_st.colorMask & (1U << 2)) && !(prevColMask & (1U << 2))) {
            queueCelebration("AMBER COLOR UNLOCKED!", 0xFF, 2);
        } else if ((s_st.colorMask & (1U << 1)) && !(prevColMask & (1U << 1))) {
            queueCelebration("MINT COLOR UNLOCKED!", 0xFF, 1);
        } else if (s_st.gardenStage > prevGarden) {
            char msg[48];
            snprintf(msg, sizeof(msg), "%s GARDEN UNLOCKED!", getGardenName(s_st.gardenStage));
            queueCelebration(msg);
        } else if (s_st.level > prevLvl) {
            char msg[48];
            snprintf(msg, sizeof(msg), "LV.%u %s!", s_st.level, getLevelTitle(s_st.level));
            queueCelebration(msg);
        }
    }
}

void init() {
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READONLY, &h) == ESP_OK) {
        uint8_t u8 = 0;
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
        nvs_get_u8(h, "seed", &s_st.seeds);
        if (nvs_get_u8(h, "est", &u8) == ESP_OK && u8 <= 3) s_st.eyeStyle = u8;
        if (nvs_get_u8(h, "ecl", &u8) == ESP_OK && u8 <= 4) s_st.eyeColor = u8;
        if (nvs_get_u8(h, "blsh", &u8) == ESP_OK) s_st.blushOn = (u8 != 0);
        if (nvs_get_u8(h, "emsk", &u8) == ESP_OK) s_st.eyeMask = static_cast<uint8_t>(u8 | 0x01);
        if (nvs_get_u8(h, "cmsk", &u8) == ESP_OK) s_st.colorMask = static_cast<uint8_t>(u8 | 0x01);
        nvs_get_i32(h, "tdk", &s_st.taskDayKey);
        nvs_get_u8(h, "dw", &s_st.dailyWater);
        nvs_get_u8(h, "dc", &s_st.dailyChats);
        nvs_get_u8(h, "dg", &s_st.dailyGames);
        nvs_get_u8(h, "dtm", &s_st.dailyTaskClaimedMask);
        nvs_get_u32(h, "hrv", &s_st.harvestCount);
        uint32_t packedPlots = 0;
        if (nvs_get_u32(h, "plt", &packedPlots) == ESP_OK) {
            for (int i = 0; i < 4; ++i) {
                s_st.plotState[i] = static_cast<uint8_t>((packedPlots >> (i * 2)) & 0x3U);
                s_st.plotCrop[i]  = static_cast<uint8_t>((packedPlots >> (8 + i * 2)) & 0x3U);
            }
        }
        nvs_close(h);
    }
    if (s_st.level == 0) s_st.level = 1;
    if (s_st.moodPct == 0) s_st.moodPct = 75;
    refreshDailyTasksIfNewDay();
    recomputeUnlocks(false); // Auto-grant unlocks already earned without popup on boot
    ESP_LOGI(TAG, "Face Studio ready: Lv.%u %s xp=%lu garden=%s seeds=%u eyes=%s col=%s badges=%d/8",
             s_st.level, getLevelTitle(s_st.level),
             static_cast<unsigned long>(s_st.xp),
             getGardenName(s_st.gardenStage),
             s_st.seeds,
             getEyeStyleName(s_st.eyeStyle),
             getEyeColorName(s_st.eyeColor),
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
    static const char* kNames[4] = {"SPROUTS", "MEADOW", "POND", "GROVE"};
    if (stage > 3) stage = 3;
    return kNames[stage];
}

const char* getNextUnlockHint() {
    if (!isColorUnlocked(1)) return "NEXT: MINT (3D STK)";
    if (!isEyeUnlocked(2))   return "NEXT: PIXEL (3 GMS)";
    if (!isColorUnlocked(3)) return "NEXT: ROSE (MEADOW)";
    if (!isColorUnlocked(2)) return "NEXT: AMBER (6D STK)";
    if (!isEyeUnlocked(1))   return "NEXT: ANIME (10 CH)";
    if (!isEyeUnlocked(3))   return "NEXT: VISOR (LV.5)";
    if (!isColorUnlocked(4)) return "NEXT: VIOLET (6 BDG)";
    if (s_st.gardenStage < 3) return "NEXT: CRYSTAL GROVE";
    return "ALL STYLES UNLOCKED";
}

const char* getEyeStyleName(uint8_t style) {
    static const char* kNames[4] = {"ROUND", "ANIME", "PIXEL", "VISOR"};
    return kNames[(style < 4) ? style : 0];
}

const char* getEyeColorName(uint8_t color) {
    static const char* kNames[5] = {"CYAN", "MINT", "AMBER", "ROSE", "VIOLET"};
    return kNames[(color < 5) ? color : 0];
}

const char* getEyeUnlockHint(uint8_t style) {
    switch (style) {
        case 1: return "7D STREAK / 10 CHATS";
        case 2: return "PLAY 3 ARCADE GAMES";
        case 3: return "REACH EVOLUTION LV.5";
        default: return "DEFAULT UNLOCKED";
    }
}

const char* getColorUnlockHint(uint8_t color) {
    switch (color) {
        case 1: return "3-DAY CHECK-IN STREAK";
        case 2: return "6-DAY CHECK-IN STREAK";
        case 3: return "GARDEN: FLOWER MEADOW";
        case 4: return "UNLOCK 6/8 BADGES";
        default: return "DEFAULT UNLOCKED";
    }
}

int getUnlockedBadgeCount() {
    int c = 0;
    for (int i = 0; i < 8; ++i) if (s_st.badgeMask & (1U << i)) ++c;
    return c;
}

void getBadgeProgress(int idx, uint32_t& cur, uint32_t& goal) {
    switch (idx) {
        case 0: cur = s_st.chatsCount;     goal = 1;  break;
        case 1: cur = s_st.chatsCount;     goal = 25; break;
        case 2: cur = s_st.petCount;       goal = 5;  break;
        case 3: cur = s_st.gardenStage;    goal = 2;  break;
        case 4: cur = s_st.gamesCount;     goal = 5;  break;
        case 5: cur = s_st.careStreak;     goal = 3;  break;
        case 6: cur = s_st.remindersDone;  goal = 3;  break;
        default: cur = s_st.level;         goal = 5;  break;
    }
    if (cur > goal) cur = goal;
}

bool isEyeUnlocked(uint8_t style) { return style < 4 && (s_st.eyeMask & (1U << style)) != 0; }
bool isColorUnlocked(uint8_t color) { return color < 5 && (s_st.colorMask & (1U << color)) != 0; }

bool setEyeStyle(uint8_t style) {
    if (!isEyeUnlocked(style)) return false;
    s_st.eyeStyle = style;
    save();
    return true;
}

bool setEyeColor(uint8_t color) {
    if (!isColorUnlocked(color)) return false;
    s_st.eyeColor = color;
    save();
    return true;
}

void setBlushOn(bool on) {
    s_st.blushOn = on;
    save();
}

bool canCheckInToday() {
    int32_t tk = todayKey();
    return (tk == 0) || (s_st.lastCareDayKey != tk);
}

bool canWaterToday() {
    int32_t tk = todayKey();
    return (tk == 0) || (s_st.lastWaterDayKey != tk);
}

int getNextCheckInDay() {
    if (canCheckInToday()) return (s_st.careStreak % 7) + 1;
    int d = s_st.careStreak % 7;
    return (d == 0 && s_st.careStreak > 0) ? 7 : d;
}

const char* getCheckInRewardLabel(int day1to7) {
    switch (day1to7) {
        case 1: return "+20 XP";
        case 2: return "+25 XP";
        case 3: return "+30+MINT";
        case 4: return "+40+SEED";
        case 5: return "+45 XP";
        case 6: return "+50+AMBR";
        case 7: return "CHEST!";
        default: return "+20 XP";
    }
}

bool hasPendingActionDot() {
    return canCheckInToday() || canWaterToday() || s_st.hasPendingCelebration;
}

void dismissCelebration(bool equipReward) {
    if (equipReward) {
        if (s_st.pendingEquipEye != 0xFF && isEyeUnlocked(s_st.pendingEquipEye)) {
            s_st.eyeStyle = s_st.pendingEquipEye;
        }
        if (s_st.pendingEquipColor != 0xFF && isColorUnlocked(s_st.pendingEquipColor)) {
            s_st.eyeColor = s_st.pendingEquipColor;
        }
        save();
    }
    s_st.hasPendingCelebration = false;
    s_st.pendingUnlockText[0] = '\0';
    s_st.pendingEquipEye = 0xFF;
    s_st.pendingEquipColor = 0xFF;
}

void unlockAllForDemo() {
    s_st.eyeMask = 0x0F;
    s_st.colorMask = 0x1F;
    s_st.gardenStage = 3;
    s_st.gardenWaterDays = std::max<uint8_t>(s_st.gardenWaterDays, 10);
    s_st.careStreak = std::max<uint16_t>(s_st.careStreak, 7);
    s_st.xp = std::max<uint32_t>(s_st.xp, 560);
    s_st.seeds = std::max<uint8_t>(s_st.seeds, 6);
    s_st.chatsCount = std::max<uint32_t>(s_st.chatsCount, 25);
    s_st.gamesCount = std::max<uint32_t>(s_st.gamesCount, 5);
    s_st.petCount = std::max<uint32_t>(s_st.petCount, 5);
    s_st.remindersDone = std::max<uint32_t>(s_st.remindersDone, 3);
    recomputeUnlocks(false);
    save();
    ESP_LOGI(TAG, "Demo unlock applied: all faces, colors, badges, and Crystal Grove unlocked");
}

void addXp(uint32_t amount) {
    s_st.xp += amount;
    recomputeUnlocks(true);
    save();
}

void recordChat() {
    refreshDailyTasksIfNewDay();
    s_st.chatsCount++;
    if (s_st.dailyChats < 3) s_st.dailyChats++;
    s_st.moodPct = static_cast<uint8_t>(std::min(100, static_cast<int>(s_st.moodPct) + 2));
    uint32_t gain = 10;
    if (s_st.dailyChats >= 3 && !(s_st.dailyTaskClaimedMask & (1U << 1))) {
        s_st.dailyTaskClaimedMask |= (1U << 1);
        gain += 30;
    }
    addXp(gain);
}

void recordGamePlayed() {
    refreshDailyTasksIfNewDay();
    s_st.gamesCount++;
    if (s_st.dailyGames < 1) s_st.dailyGames++;
    s_st.moodPct = static_cast<uint8_t>(std::min(100, static_cast<int>(s_st.moodPct) + 4));
    uint32_t gain = 15;
    if (s_st.dailyGames >= 1 && !(s_st.dailyTaskClaimedMask & (1U << 2))) {
        s_st.dailyTaskClaimedMask |= (1U << 2);
        gain += 25;
        s_st.seeds++;
    }
    addXp(gain);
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
    int day = ((s_st.careStreak - 1) % 7) + 1;
    uint32_t gain = 20;
    switch (day) {
        case 1: gain = 20; break;
        case 2: gain = 25; break;
        case 3: gain = 30; break;
        case 4: gain = 40; s_st.seeds++; break;
        case 5: gain = 45; break;
        case 6: gain = 50; break;
        case 7: gain = 80; s_st.seeds += 2; s_st.eyeMask |= (1U << 1); break;
    }
    s_st.moodPct = static_cast<uint8_t>(std::min(100, static_cast<int>(s_st.moodPct) + 12));
    addXp(gain);
    return true;
}

bool hasPlotReadyToHarvest() {
    for (int i = 0; i < 4; ++i) if (s_st.plotState[i] >= 3) return true;
    return false;
}

bool hasAnyGrowingPlot() {
    for (int i = 0; i < 4; ++i) if (s_st.plotState[i] == 1 || s_st.plotState[i] == 2) return true;
    return false;
}

int interactGardenPlot(int slot0to3) {
    if (slot0to3 < 0 || slot0to3 > 3) return 0;
    uint8_t st = s_st.plotState[slot0to3];
    if (st == 0) {
        bool allEmpty = (s_st.plotState[0] == 0 && s_st.plotState[1] == 0 &&
                         s_st.plotState[2] == 0 && s_st.plotState[3] == 0);
        if (s_st.seeds == 0 && !allEmpty) return 0; // Need seed
        if (s_st.seeds > 0) s_st.seeds--;
        s_st.plotState[slot0to3] = 1;
        s_st.plotCrop[slot0to3] = static_cast<uint8_t>((slot0to3 + s_st.harvestCount) % 4U);
        s_st.moodPct = static_cast<uint8_t>(std::min(100, static_cast<int>(s_st.moodPct) + 2));
        addXp(10);
        return 1; // Planted!
    }
    if (st >= 3) {
        s_st.plotState[slot0to3] = 0;
        s_st.harvestCount++;
        s_st.seeds++;
        s_st.moodPct = static_cast<uint8_t>(std::min(100, static_cast<int>(s_st.moodPct) + 5));
        uint32_t gain = 35;
        if ((s_st.harvestCount % 3U) == 0U) gain += 50; // Bonus harvest streak reward!
        addXp(gain);
        return 3; // Harvested!
    }
    return 2; // Growing — tap WATER to grow
}

bool waterGarden() {
    refreshDailyTasksIfNewDay();
    bool grewAny = false;
    for (int i = 0; i < 4; ++i) {
        if (s_st.plotState[i] == 1 || s_st.plotState[i] == 2) {
            s_st.plotState[i]++;
            grewAny = true;
        }
    }
    int32_t tk = todayKey();
    bool firstToday = (tk == 0) || (s_st.lastWaterDayKey != tk);
    if (!firstToday && !grewAny) return false;
    if (firstToday) {
        s_st.lastWaterDayKey = tk;
        s_st.gardenWaterDays++;
        s_st.dailyWater = 1;
        s_st.dailyTaskClaimedMask |= (1U << 0);
        s_st.moodPct = static_cast<uint8_t>(std::min(100, static_cast<int>(s_st.moodPct) + 6));
        addXp(s_st.gardenStage >= 3 ? 25U : 20U);
        if (s_st.gardenStage >= 3 && (s_st.gardenWaterDays % 2U) == 0U) {
            s_st.seeds++;
            save();
        }
    } else {
        s_st.moodPct = static_cast<uint8_t>(std::min(100, static_cast<int>(s_st.moodPct) + 2));
        addXp(5);
    }
    return true;
}

static int32_t s_sceneryTapDayKey = 0;
static uint8_t s_sceneryTapCount = 0;

bool recordGardenSceneryTap() {
    int32_t tk = todayKey();
    if (tk > 0 && tk != s_sceneryTapDayKey) {
        s_sceneryTapDayKey = tk;
        s_sceneryTapCount = 0;
    }
    if (s_sceneryTapCount >= 5) return false;
    s_sceneryTapCount++;
    addXp(2);
    return true;
}

void setGardenStageForDemo(uint8_t stage0to3) {
    if (stage0to3 > 3) stage0to3 = 3;
    s_st.gardenStage = stage0to3;
    save();
}

std::string getStatusJson() {
    cJSON* r = cJSON_CreateObject();
    cJSON_AddNumberToObject(r, "xp", s_st.xp);
    cJSON_AddNumberToObject(r, "level", s_st.level);
    cJSON_AddStringToObject(r, "title", getLevelTitle(s_st.level));
    cJSON_AddStringToObject(r, "garden", getGardenName(s_st.gardenStage));
    cJSON_AddNumberToObject(r, "gardenStage", s_st.gardenStage);
    cJSON_AddNumberToObject(r, "seeds", s_st.seeds);
    cJSON_AddNumberToObject(r, "streak", s_st.careStreak);
    cJSON_AddNumberToObject(r, "moodPct", s_st.moodPct);
    cJSON_AddNumberToObject(r, "badges", getUnlockedBadgeCount());
    cJSON_AddStringToObject(r, "eyeStyle", getEyeStyleName(s_st.eyeStyle));
    cJSON_AddStringToObject(r, "eyeColor", getEyeColorName(s_st.eyeColor));
    cJSON_AddBoolToObject(r, "blushOn", s_st.blushOn);
    cJSON_AddNumberToObject(r, "eyeMask", s_st.eyeMask);
    cJSON_AddNumberToObject(r, "colorMask", s_st.colorMask);
    char* p = cJSON_PrintUnformatted(r);
    std::string out = p ? p : "{}";
    if (p) cJSON_free(p);
    cJSON_Delete(r);
    return out;
}

}  // namespace nasha::face_studio
