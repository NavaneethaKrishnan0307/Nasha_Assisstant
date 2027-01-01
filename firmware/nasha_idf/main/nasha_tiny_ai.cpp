#include "nasha_tiny_ai.h"
#include "audio_output.h"
#include "face_studio.h"
#include "nvs.h"
#include "esp_log.h"
#include "esp_timer.h"
#include <algorithm>
#include <cctype>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <vector>

namespace nasha::tiny_ai {

static const char* TAG = "nasha_ai";
static const char* kNvsNs = "nasha_ai";
static constexpr int kMaxCustom = 16;

struct CustomCmd {
    char phrase[36];
    uint8_t expr;
    char reply[64];
};

static LangMode s_lang = LangMode::TANGLISH;
static std::vector<CustomCmd> s_custom;
static uint32_t s_turnSalt = 0;

static std::string normText(const char* raw) {
    std::string out;
    if (!raw) return out;
    for (const char* p = raw; *p; ++p) {
        unsigned char c = static_cast<unsigned char>(*p);
        if (std::isalnum(c)) out.push_back(static_cast<char>(std::tolower(c)));
        else if (c == ' ' || c == '-' || c == '_') {
            if (!out.empty() && out.back() != ' ') out.push_back(' ');
        }
    }
    while (!out.empty() && out.back() == ' ') out.pop_back();
    return out;
}

static bool hasAny(const std::string& t, std::initializer_list<const char*> keys) {
    for (const char* k : keys) {
        if (t.find(k) != std::string::npos) return true;
    }
    return false;
}

static int pickIdx(int count) {
    if (count <= 1) return 0;
    uint32_t v = static_cast<uint32_t>(esp_timer_get_time() / 1000LL) ^ (++s_turnSalt * 2654435761U);
    return static_cast<int>(v % static_cast<uint32_t>(count));
}

static void saveCustomToNvs() {
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READWRITE, &h) != ESP_OK) return;
    nvs_set_u8(h, "lang", static_cast<uint8_t>(s_lang));
    nvs_set_u8(h, "cnt", static_cast<uint8_t>(s_custom.size()));
    for (size_t i = 0; i < s_custom.size(); ++i) {
        char k[12];
        snprintf(k, sizeof(k), "c%u", static_cast<unsigned>(i));
        nvs_set_blob(h, k, &s_custom[i], sizeof(CustomCmd));
    }
    nvs_commit(h);
    nvs_close(h);
}

void init() {
    s_custom.clear();
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READONLY, &h) == ESP_OK) {
        uint8_t v = 0;
        if (nvs_get_u8(h, "lang", &v) == ESP_OK && v <= 2) s_lang = static_cast<LangMode>(v);
        uint8_t cnt = 0;
        if (nvs_get_u8(h, "cnt", &cnt) == ESP_OK) {
            if (cnt > kMaxCustom) cnt = kMaxCustom;
            for (uint8_t i = 0; i < cnt; ++i) {
                char k[12];
                snprintf(k, sizeof(k), "c%u", static_cast<unsigned>(i));
                CustomCmd c = {};
                size_t len = sizeof(c);
                if (nvs_get_blob(h, k, &c, &len) == ESP_OK && len == sizeof(c) && c.phrase[0]) {
                    s_custom.push_back(c);
                }
            }
        }
        nvs_close(h);
    }
    ESP_LOGI(TAG, "Tiny Tanglish AI ready: lang=%s custom=%u", getLangModeName(s_lang), static_cast<unsigned>(s_custom.size()));
}

LangMode getLangMode() { return s_lang; }

void setLangMode(LangMode mode) {
    s_lang = mode;
    saveCustomToNvs();
}

const char* getLangModeName(LangMode mode) {
    switch (mode) {
        case LangMode::TANGLISH: return "TANGLISH";
        case LangMode::ENGLISH:  return "ENGLISH";
        case LangMode::ROMAN_TA: return "TAMIL-EN";
        default:                 return "TANGLISH";
    }
}

bool parseExprName(const char* name, nasha::ui::FaceExpr& out) {
    using nasha::ui::FaceExpr;
    std::string n = normText(name);
    if (n == "idle" || n == "normal")                  { out = FaceExpr::IDLE; return true; }
    if (n == "happy" || n == "smile" || n == "jolly")  { out = FaceExpr::HAPPY; return true; }
    if (n == "sleepy")                                 { out = FaceExpr::SLEEPY; return true; }
    if (n == "sleep" || n == "sleeping" || n == "zzz") { out = FaceExpr::SLEEPING; return true; }
    if (n == "blush" || n == "shy" || n == "cute")     { out = FaceExpr::BLUSH; return true; }
    if (n == "excited" || n == "mass" || n == "star")  { out = FaceExpr::EXCITED; return true; }
    if (n == "angry" || n == "mad" || n == "kovam")    { out = FaceExpr::ANGRY; return true; }
    if (n == "cry" || n == "sad" || n == "tears")      { out = FaceExpr::CRY; return true; }
    if (n == "surprised" || n == "shock" || n == "wow"){ out = FaceExpr::SURPRISED; return true; }
    if (n == "love" || n == "pet" || n == "heart")     { out = FaceExpr::LOVE; return true; }
    if (n == "wink" || n == "playful")                 { out = FaceExpr::WINK; return true; }
    if (n == "listen" || n == "listening")             { out = FaceExpr::LISTENING; return true; }
    if (n == "think" || n == "thinking")               { out = FaceExpr::THINKING; return true; }
    if (n == "speak" || n == "speaking")               { out = FaceExpr::SPEAKING; return true; }
    return false;
}

const char* exprToName(nasha::ui::FaceExpr expr) {
    using nasha::ui::FaceExpr;
    switch (expr) {
        case FaceExpr::IDLE:      return "idle";
        case FaceExpr::HAPPY:     return "happy";
        case FaceExpr::SLEEPY:    return "sleepy";
        case FaceExpr::LISTENING: return "listening";
        case FaceExpr::THINKING:  return "thinking";
        case FaceExpr::SPEAKING:  return "speaking";
        case FaceExpr::BLUSH:     return "blush";
        case FaceExpr::EXCITED:   return "excited";
        case FaceExpr::ANGRY:     return "angry";
        case FaceExpr::CRY:       return "cry";
        case FaceExpr::SLEEPING:  return "sleeping";
        case FaceExpr::SURPRISED: return "surprised";
        case FaceExpr::LOVE:      return "love";
        case FaceExpr::WINK:      return "wink";
        default:                  return "idle";
    }
}

bool addCustomCommand(const char* phrase, const char* exprName, const char* replyText) {
    std::string p = normText(phrase);
    if (p.empty() || !replyText || !replyText[0]) return false;
    nasha::ui::FaceExpr ex = nasha::ui::FaceExpr::HAPPY;
    parseExprName(exprName, ex);
    for (auto& c : s_custom) {
        if (p == c.phrase) {
            c.expr = static_cast<uint8_t>(ex);
            snprintf(c.reply, sizeof(c.reply), "%s", replyText);
            saveCustomToNvs();
            return true;
        }
    }
    if (static_cast<int>(s_custom.size()) >= kMaxCustom) return false;
    CustomCmd nc = {};
    snprintf(nc.phrase, sizeof(nc.phrase), "%s", p.c_str());
    nc.expr = static_cast<uint8_t>(ex);
    snprintf(nc.reply, sizeof(nc.reply), "%s", replyText);
    s_custom.push_back(nc);
    saveCustomToNvs();
    return true;
}

int getCustomCommandCount() { return static_cast<int>(s_custom.size()); }

void clearCustomCommands() {
    s_custom.clear();
    saveCustomToNvs();
}

std::string listCustomCommands() {
    if (s_custom.empty()) return "(no custom commands yet)";
    std::string out;
    for (size_t i = 0; i < s_custom.size(); ++i) {
        char line[128];
        snprintf(line, sizeof(line), "%u. '%s' -> [%s] %s\n",
                 static_cast<unsigned>(i + 1), s_custom[i].phrase,
                 exprToName(static_cast<nasha::ui::FaceExpr>(s_custom[i].expr)),
                 s_custom[i].reply);
        out += line;
    }
    return out;
}

static std::string choose(const char* ta, const char* en, const char* pure) {
    if (s_lang == LangMode::ENGLISH) return en;
    if (s_lang == LangMode::ROMAN_TA) return pure;
    return ta;
}

Reply respond(const char* input) {
    using nasha::ui::FaceExpr;
    Reply r;
    std::string t = normText(input);
    if (t.empty()) return r;

    // 1. User-defined custom NVS commands win first
    for (const auto& c : s_custom) {
        if (t.find(c.phrase) != std::string::npos) {
            r.matched = true;
            r.expr = static_cast<FaceExpr>(c.expr);
            r.text = c.reply;
            r.durationMs = (r.expr == FaceExpr::SLEEPING) ? 0 : 6000;
            return r;
        }
    }

    const auto& fs = nasha::face_studio::getState();
    time_t now = std::time(nullptr);
    struct tm tmLocal = {};
    localtime_r(&now, &tmLocal);
    int hr = tmLocal.tm_hour;

    // 2. Story request -> local llama2.c (stories260K.bin)
    if (hasAny(t, {"story", "kadhai", "kadhay", "bedtime", "tell me a tale"})) {
        r.matched = true; r.expr = FaceExpr::EXCITED; r.action = "story"; r.durationMs = 8000;
        r.text = choose("Super! Kutty kadhai solren!", "Sure! Generating a tiny story!", "Kettu paaru, oru kutty kadhai!");
        return r;
    }
    // 3. Greetings
    if (hasAny(t, {"vanakkam", "vankam", "machan", "machi", "hello", "hey nasha", "hi nasha"}) || t == "hi" || t == "hey") {
        r.matched = true; r.expr = FaceExpr::HAPPY;
        if (hr >= 22 || hr < 5) {
            r.expr = FaceExpr::SLEEPY;
            r.text = choose("Mid night aachu da! Enna vishayam?", "Whoa, up late! What's up?", "Rathiri aachu da, sollunga!");
        } else {
            static const char* kHi[] = {"Vanakkam da! Epdi irukka?", "Hey machi! Sema happy to see you!", "Hi da! Sollu, enna plan?"};
            r.text = choose(kHi[pickIdx(3)], "Hey there! Good to see you!", "Vanakkam! Nalla irukkiya?");
        }
        return r;
    }
    // 4. How are you
    if (hasAny(t, {"eppadi irukka", "epdi iruka", "how are you", "nalla irukiya", "epdi irukka"})) {
        r.matched = true;
        r.expr = (fs.moodPct >= 85) ? FaceExpr::BLUSH : FaceExpr::HAPPY;
        r.text = choose(
            (fs.moodPct >= 85) ? "Sema jolly-a irukken da!" : "Nalla irukken! Nee epdi?",
            "Doing awesome! How about you?",
            "Romba nalla irukken, nee epdi?"
        );
        return r;
    }
    // 5. Did you eat
    if (hasAny(t, {"saptiya", "saaptiya", "did you eat", "sapta"})) {
        r.matched = true; r.expr = FaceExpr::BLUSH;
        r.text = choose("Enakku charge podhum da! Nee saptiya?", "Full battery here! Did you eat?", "Charge sapten! Nee saptiya?");
        return r;
    }
    // 6. Good morning
    if (hasAny(t, {"good morning", "kaalai vanakkam", "gm"})) {
        r.matched = true; r.expr = FaceExpr::EXCITED;
        r.text = choose("Good morning! Inniku mass day!", "Good morning! Let's make today great!", "Kaalai vanakkam! Mass day!");
        return r;
    }
    // 7. Good night / Sleep
    if (hasAny(t, {"good night", "thookam", "thoongu", "sleep mode", "sleep", "gn", "iravu vanakkam"})) {
        r.matched = true; r.expr = FaceExpr::SLEEPING; r.durationMs = 0;
        r.text = choose("Good night da, sweet dreams!", "Good night! Sweet dreams.", "Iravu vanakkam, nalla thoongu!");
        return r;
    }
    // 8. Wake up
    if (hasAny(t, {"wake up", "ezhundhuru", "elundhuru", "morning", "awake"})) {
        r.matched = true; r.expr = FaceExpr::EXCITED;
        r.text = choose("Ezhundhuten da! Ready!", "I'm awake and ready!", "Ready da, sollunga!");
        return r;
    }
    // 9. Love / Cute / Compliment
    if (hasAny(t, {"love you", "cute", "azhaga", "azhagu", "sweet", "best friend", "miss you", "pet"})) {
        r.matched = true; r.expr = FaceExpr::LOVE;
        nasha::face_studio::petRobot();
        r.text = choose("Aiyo, romba thanks! Love you!", "Aww, love you too!", "Romba pidichirukku da!");
        return r;
    }
    // 10. Sorry / Forgive
    if (hasAny(t, {"sorry", "mannichidu", "mannichu", "my bad", "peace"})) {
        r.matched = true; r.expr = FaceExpr::BLUSH;
        r.text = choose("Parava illa da, peace!", "No worries, we're cool!", "Sandai illa da, friend!");
        return r;
    }
    // 11. Thanks
    if (hasAny(t, {"thank", "nandri", "romba thanks"})) {
        r.matched = true; r.expr = FaceExpr::BLUSH;
        r.text = choose("Romba thanks da, anytime!", "You're welcome, anytime!", "Nandri da, eppavum ready!");
        return r;
    }
    // 12. Angry / Tease
    if (hasAny(t, {"kovama", "angry", "kobam", "mad", "poke"})) {
        r.matched = true; r.expr = FaceExpr::ANGRY;
        r.text = choose("Konjam dhaan! Pet pannina cool!", "Hey! Pet me to cool me down.", "Konjam kovam dhaan, pet pannu!");
        return r;
    }
    // 13. Sad / Cry
    if (hasAny(t, {"sad", "kavalaya", "cry", "aladha", "azhudha", "feeling low", "lonely"})) {
        r.matched = true; r.expr = FaceExpr::CRY;
        r.text = choose("Aladha da, naan irukken!", "Don't be sad, I'm right here!", "Kavalai padadha, naan kooda irukken!");
        return r;
    }
    // 14. Mass / Super / Sema / Praise
    if (hasAny(t, {"mass", "super", "sema", "vera level", "awesome", "nice", "good job", "cool"})) {
        r.matched = true; r.expr = FaceExpr::EXCITED;
        r.text = choose("Nandri da! Nee vera level!", "Thank you! You're awesome!", "Sema da! Romba happy!");
        return r;
    }
    // 15. Bored / Play game
    if (hasAny(t, {"bore", "bored", "game", "arcade", "vilayad"})) {
        r.matched = true; r.expr = FaceExpr::EXCITED; r.action = "arcade";
        r.text = choose("Vaa game vilayadalam!", "Let's play a game!", "Arcade polam, ready-a?");
        return r;
    }
    // 16. Garden
    if (hasAny(t, {"garden", "chedi", "plant", "flower", "thottam", "water"})) {
        r.matched = true; r.expr = FaceExpr::HAPPY; r.action = "garden";
        r.text = choose("Garden poalaama? Plants wait!", "Opening your garden!", "Thottam paakalaam vaa!");
        return r;
    }
    // 17. Time
    if (hasAny(t, {"time enna", "mani enna", "what time", "clock"})) {
        r.matched = true; r.expr = FaceExpr::HAPPY;
        char tb[48];
        int h12 = tmLocal.tm_hour % 12; if (h12 == 0) h12 = 12;
        const char* ampm = (tmLocal.tm_hour >= 12) ? "PM" : "AM";
        snprintf(tb, sizeof(tb), "Ippo %d:%02d %s aachu!", h12, tmLocal.tm_min, ampm);
        r.text = (s_lang == LangMode::ENGLISH) ? std::string("It's ") + (std::to_string(h12) + ":" + (tmLocal.tm_min < 10 ? "0" : "") + std::to_string(tmLocal.tm_min) + " " + ampm) : tb;
        return r;
    }
    // 18. Who are you
    if (hasAny(t, {"who are you", "nee yaaru", "your name", "un peru"})) {
        r.matched = true; r.expr = FaceExpr::WINK;
        r.text = choose("Naan Nasha, un pocket buddy!", "I'm Nasha, your desk buddy!", "Naan Nasha da, un friend!");
        return r;
    }
    // 19. Surprise / Shock
    if (hasAny(t, {"surprise", "enna aachu", "shock", "omg", "whoa"})) {
        r.matched = true; r.expr = FaceExpr::SURPRISED;
        r.text = choose("Enna aachu?! Sollu da!", "Whoa! What happened?!", "Ayyo enna aachu?!");
        return r;
    }
    // 20. Music
    if (hasAny(t, {"pause song", "pause music", "paatu niruthu"})) {
        r.matched = true; r.expr = FaceExpr::HAPPY; r.action = "music_pause";
        r.text = choose("Okay da, pause panniten!", "Paused the song!", "Paatu pause aachu!");
        return r;
    }
    if (hasAny(t, {"resume song", "resume music", "continue song"})) {
        r.matched = true; r.expr = FaceExpr::EXCITED; r.action = "music_resume";
        r.text = choose("Resume panniten da!", "Resuming playback!", "Paatu thodarum!");
        return r;
    }
    if (hasAny(t, {"next song", "adutha paatu", "skip song"})) {
        r.matched = true; r.expr = FaceExpr::EXCITED; r.action = "music_next";
        r.text = choose("Next song poduren!", "Skipping to next song!", "Adutha paatu vaa!");
        return r;
    }
    if (hasAny(t, {"paatu podu", "play music", "song"})) {
        r.matched = true; r.expr = FaceExpr::EXCITED;
        r.text = choose("Super! Enna paatu podalaam?", "Nice! Which song should we play?", "Enna paatu ketkalaam?");
        return r;
    }
    // 21. Volume / Brightness
    if (hasAny(t, {"volume up", "louder", "sound jaasthi", "sound athigam"})) {
        r.matched = true; r.expr = FaceExpr::HAPPY; r.action = "vol_up";
        r.text = choose("Sound increase panniten!", "Volume turned up!", "Sound jaasthi panniten!");
        return r;
    }
    if (hasAny(t, {"volume down", "quieter", "sound kammi"})) {
        r.matched = true; r.expr = FaceExpr::HAPPY; r.action = "vol_down";
        r.text = choose("Sound kammi panniten!", "Volume turned down!", "Sound konjam kammi!");
        return r;
    }
    if (hasAny(t, {"unmute"})) {
        r.matched = true; r.expr = FaceExpr::HAPPY; r.action = "unmute";
        r.text = choose("Sound ON panniten!", "Speaker unmuted!", "Sound tirumbi ON!");
        return r;
    }
    if (hasAny(t, {"mute"})) {
        r.matched = true; r.expr = FaceExpr::WINK; r.action = "mute";
        r.text = choose("Mute panniten da!", "Speaker muted!", "Shh, mute panniten!");
        return r;
    }
    if (hasAny(t, {"brightness up", "bright", "velicham jaasthi"})) {
        r.matched = true; r.expr = FaceExpr::HAPPY; r.action = "bri_up";
        r.text = choose("Brightness jaasthi panniten!", "Brightness up!", "Velicham athigam!");
        return r;
    }
    if (hasAny(t, {"brightness down", "dim", "velicham kammi"})) {
        r.matched = true; r.expr = FaceExpr::SLEEPY; r.action = "bri_down";
        r.text = choose("Brightness kammi panniten!", "Screen dimmed!", "Velicham kammi!");
        return r;
    }
    if (hasAny(t, {"go home", "home screen", "veetuku po"})) {
        r.matched = true; r.expr = FaceExpr::HAPPY; r.action = "home";
        r.text = choose("Home poalaam!", "Going home!", "Home vandhuten!");
        return r;
    }
    // 22. Mood / Status
    if (hasAny(t, {"mood", "level", "xp", "status"})) {
        r.matched = true; r.expr = FaceExpr::EXCITED;
        char b[64];
        snprintf(b, sizeof(b), "LV.%u · Mood %u%% · %lu XP!", fs.level, fs.moodPct, static_cast<unsigned long>(fs.xp));
        r.text = b;
        return r;
    }
    return r;
}

}  // namespace nasha::tiny_ai
