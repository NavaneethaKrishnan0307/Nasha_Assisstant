#pragma once

#include "lovebot_ui.h"
#include <stdint.h>
#include <string>

namespace nasha::tiny_ai {

enum class LangMode : uint8_t {
    TANGLISH = 0, // Default: warm Tamil-English mix
    ENGLISH  = 1,
    ROMAN_TA = 2, // Stronger Tamil-style Romanized phrasing
};

struct Reply {
    bool matched = false;
    nasha::ui::FaceExpr expr = nasha::ui::FaceExpr::HAPPY;
    uint32_t durationMs = 5000;
    const char* action = ""; // "", "arcade", "garden", "home", "story", "vol_up", "vol_down", "mute", "unmute", "bri_up", "bri_down", "music_pause", "music_resume", "music_next"
    std::string text;
};

void init();
LangMode getLangMode();
void setLangMode(LangMode mode);
const char* getLangModeName(LangMode mode);

// Fast (<1 ms) offline Tanglish + English intent classifier with context-aware anti-repeat replies.
Reply respond(const char* input);

// User-defined custom offline commands persisted in NVS ("nasha_ai").
bool addCustomCommand(const char* phrase, const char* exprName, const char* replyText);
int getCustomCommandCount();
void clearCustomCommands();
std::string listCustomCommands();

// Parses expression name ("angry", "blush", "cry", "excited", "love", "sleep", "surprised", "wink", "happy", "idle")
bool parseExprName(const char* name, nasha::ui::FaceExpr& out);
const char* exprToName(nasha::ui::FaceExpr expr);

}  // namespace nasha::tiny_ai
