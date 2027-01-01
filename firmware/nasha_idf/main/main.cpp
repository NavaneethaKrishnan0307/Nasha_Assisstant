#include "audio_input.h"
#include "audio_output.h"
#include "wake_word.h"
#include "nasha_config.h"
#include "cJSON.h"
#include "driver/gpio.h"
#include "driver/usb_serial_jtag.h"
#include "protocol.h"
#include "relay_client.h"
#include "wifi_manager.h"
#include "sync_store.h"
#include "http_server.h"
#include "udp_audio_receiver.h"
#include "lbra_audio_receiver.h"
#include "display_ili9341.h"
#include "arcade_games.h"
#include "face_studio.h"
#include "lovebot_ui.h"
#include "nasha_tiny_ai.h"
#include "tiny_llama.h"
#include "sd_store.h"
#include "telemetry_hub.h"
#include "touch_xpt2046.h"
#include "tone_store.h"
#include "anim_player.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs_flash.h"
#include "sdkconfig.h"
#include <atomic>
#include <cctype>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

static const char* TAG = "nasha_main";

static std::string deriveDefaultDeviceId() {
    uint8_t mac[6] = {0};
    esp_read_mac(mac, ESP_MAC_WIFI_STA);
    char buf[40];
    snprintf(buf, sizeof(buf), "nasha-esp32-%02x%02x%02x%02x", mac[2], mac[3], mac[4], mac[5]);
    return std::string(buf);
}

static void audioPipelineTask(void*) {
    int16_t frame[320];
    bool wasMicAllowed = true;
    while (true) {
        const auto curScreen = nasha::ui::getScreen();
        const bool onHome = (curScreen == nasha::ui::Screen::HOME);
        const auto ws = nasha::wake::getState();
        const bool musicPlaying = nasha::audio_out::isPlaying() &&
                                  !nasha::audio_out::isTtsBusy() &&
                                  (ws == nasha::wake::State::LOCAL_LISTENING);
        const bool micAllowed = onHome && !musicPlaying;

        if (!micAllowed) {
            if (wasMicAllowed) {
                if (!onHome && (ws == nasha::wake::State::CAPTURING_COMMAND || ws == nasha::wake::State::WAITING_RESPONSE)) {
                    nasha::wake::cancelActiveSession("ui_away");
                }
                nasha::wake::resetDetector();
                wasMicAllowed = false;
                ESP_LOGI(TAG, "Mic/wake PAUSED (%s)", onHome ? "music_playing" : nasha::ui::getScreenName(curScreen));
            }
            vTaskDelay(pdMS_TO_TICKS(20));
            continue;
        }
        if (!wasMicAllowed) {
            // Drain any stale buffered audio frame before resetting MultiNet so sounds heard inside menus never trigger
            size_t flushGot = 0;
            nasha::audio_in::FrameStats flushStats;
            (void)nasha::audio_in::readFrame(frame, 320, flushGot, flushStats);
            nasha::wake::resetDetector();
            wasMicAllowed = true;
            ESP_LOGI(TAG, "Mic/wake RESUMED (HOME)");
        }

        size_t got = 0;
        nasha::audio_in::FrameStats stats;
        if (nasha::audio_in::readFrame(frame, 320, got, stats) == ESP_OK && got > 0) {
            nasha::wake::processMicFrame(frame, got, stats);
            vTaskDelay(pdMS_TO_TICKS(1));
        } else {
            vTaskDelay(pdMS_TO_TICKS(5));
        }
    }
}

[[maybe_unused]] static void touchInputTask(void*) {
    const gpio_num_t pins[3] = {NASHA_TOUCH_HAPPY, NASHA_TOUCH_ANGRY, NASHA_TOUCH_LOOK};
    for (int i = 0; i < 3; ++i) {
        gpio_config_t io = {};
        io.pin_bit_mask = (1ULL << pins[i]);
        io.mode = GPIO_MODE_INPUT;
        io.pull_down_en = GPIO_PULLDOWN_ENABLE;
        gpio_config(&io);
    }
    bool prev[3] = {false, false, false};
    while (true) {
        for (int i = 0; i < 3; ++i) {
            bool hi = gpio_get_level(pins[i]) == 1;
            if (hi && !prev[i]) {
                ESP_LOGI(TAG, "Touch pad GPIO %d triggered", pins[i]);
                if (i == 0) {
                    nasha::wake::triggerWake("touch_happy");
                } else if (i == 1) {
                    nasha::wake::cancelActiveSession("touch_angry");
                } else if (i == 2) {
                    auto pairRes = nasha::relay::startPairing(
                        CONFIG_NASHA_RELAY_HOST,
                        deriveDefaultDeviceId(),
                        CONFIG_NASHA_DEVICE_NAME
                    );
                    if (pairRes.ok) {
                        ESP_LOGI(TAG, ">>> NEW PAIRING CODE (TOUCH_LOOK): %s <<<", pairRes.pairingCode.c_str());
                    }
                }
            }
            prev[i] = hi;
        }
        vTaskDelay(pdMS_TO_TICKS(40));
    }
}

static std::string s_activeDeviceId;
static volatile bool s_peerOnline = false;
static std::atomic<bool> s_storyTaskRunning{false};
static char s_storyPromptBuf[96] = "Once upon a time";

static void tinyStoryTask(void*) {
    char prompt[sizeof(s_storyPromptBuf)];
    std::strncpy(prompt, s_storyPromptBuf, sizeof(prompt) - 1);
    prompt[sizeof(prompt) - 1] = '\0';
    ESP_LOGI(TAG, "[LLM] Generating offline story: prompt='%s'", prompt);
    nasha::ui::triggerReaction(nasha::ui::FaceExpr::THINKING, 15000, "Story yosikkuren...");

    struct StreamCtx {
        int64_t lastUiMs = 0;
    } ctx;

    float tokPerSec = 0.0f;
    std::string story = nasha::tiny_llama::generate(
        prompt, 96, 0.85f, 0.9f,
        [](const char*, const char* fullSoFar, void* userCtx) {
            auto* c = static_cast<StreamCtx*>(userCtx);
            int64_t nowMs = esp_timer_get_time() / 1000LL;
            if (nowMs - c->lastUiMs >= 450) {
                c->lastUiMs = nowMs;
                std::string s = fullSoFar ? fullSoFar : "";
                for (char& ch : s) if (ch == '\n' || ch == '\r') ch = ' ';
                std::string snip = (s.size() > 42) ? ("..." + s.substr(s.size() - 39)) : s;
                nasha::ui::triggerReaction(nasha::ui::FaceExpr::SPEAKING, 8000, snip.c_str());
            }
        },
        &ctx,
        &tokPerSec
    );

    if (!story.empty()) {
        std::string flat = story;
        for (char& ch : flat) if (ch == '\n' || ch == '\r') ch = ' ';
        std::string endSnip = (flat.size() > 48) ? (flat.substr(0, 45) + "...") : flat;
        nasha::ui::triggerReaction(nasha::ui::FaceExpr::HAPPY, 7000, endSnip.c_str());
        ESP_LOGI(TAG, "[LLM] Story done (%.2f tok/s, %u chars):\n%s",
                 tokPerSec, static_cast<unsigned>(story.size()), story.c_str());
    } else {
        nasha::ui::triggerReaction(nasha::ui::FaceExpr::CRY, 4000, "LLM model load aagala!");
        ESP_LOGW(TAG, "[LLM] Story generation returned empty text (model available=%d)",
                 nasha::tiny_llama::isModelAvailable() ? 1 : 0);
    }
    s_storyTaskRunning.store(false);
    vTaskDelete(nullptr);
}

static void startTinyStory(const char* prompt) {
    if (s_storyTaskRunning.exchange(true)) {
        ESP_LOGW(TAG, "[LLM] Story already generating — type 'story stop' to cancel");
        return;
    }
    const char* p = (prompt && prompt[0]) ? prompt : "Once upon a time";
    std::strncpy(s_storyPromptBuf, p, sizeof(s_storyPromptBuf) - 1);
    s_storyPromptBuf[sizeof(s_storyPromptBuf) - 1] = '\0';
    if (xTaskCreatePinnedToCore(tinyStoryTask, "nasha_llm", 8192, nullptr, 1, nullptr, 0) != pdPASS) {
        s_storyTaskRunning.store(false);
        ESP_LOGE(TAG, "[LLM] Failed to spawn nasha_llm task");
    }
}

static void executeTinyAiAction(const nasha::tiny_ai::Reply& r) {
    if (!r.action || r.action[0] == '\0') return;
    if (std::strcmp(r.action, "arcade") == 0) {
        nasha::ui::setScreen(nasha::ui::Screen::ARCADE, 0);
    } else if (std::strcmp(r.action, "garden") == 0) {
        nasha::ui::openGardenScreen();
    } else if (std::strcmp(r.action, "home") == 0) {
        nasha::ui::goHome();
    } else if (std::strcmp(r.action, "story") == 0) {
        startTinyStory("Once upon a time");
    } else if (std::strcmp(r.action, "vol_up") == 0) {
        nasha::audio_out::setVolume(std::fmin(1.0f, nasha::audio_out::getVolume() + 0.1f));
    } else if (std::strcmp(r.action, "vol_down") == 0) {
        nasha::audio_out::setVolume(std::fmax(0.1f, nasha::audio_out::getVolume() - 0.1f));
    } else if (std::strcmp(r.action, "mute") == 0) {
        nasha::audio_out::setMuted(true);
    } else if (std::strcmp(r.action, "unmute") == 0) {
        nasha::audio_out::setMuted(false);
    } else if (std::strcmp(r.action, "bri_up") == 0) {
        uint8_t b = nasha::ui::getConfig().brightnessPct;
        nasha::ui::setBrightnessPct(static_cast<uint8_t>(std::min(100, static_cast<int>(b) + 15)));
    } else if (std::strcmp(r.action, "bri_down") == 0) {
        uint8_t b = nasha::ui::getConfig().brightnessPct;
        nasha::ui::setBrightnessPct(static_cast<uint8_t>(std::max(25, static_cast<int>(b) - 15)));
    } else if (std::strcmp(r.action, "music_pause") == 0) {
        nasha::audio_out::pauseMusicStream();
        nasha::display::pauseActiveMusic();
        nasha::relay::sendControlJson("{\"type\":\"media_control\",\"action\":\"pause\"}");
    } else if (std::strcmp(r.action, "music_resume") == 0) {
        nasha::display::resumeActiveMusic();
        nasha::relay::sendControlJson("{\"type\":\"media_control\",\"action\":\"play\"}");
    } else if (std::strcmp(r.action, "music_next") == 0) {
        nasha::relay::sendControlJson("{\"type\":\"media_control\",\"action\":\"next\"}");
    }
    nasha::display::requestRedraw();
}

static void handleOfflineAiPhrase(const char* phrase, const char* source) {
    if (!phrase || phrase[0] == '\0') return;
    auto r = nasha::tiny_ai::respond(phrase);
    if (!r.matched) {
        ESP_LOGI(TAG, "[AI:%s] No offline match for '%s'", source, phrase);
        return;
    }
    ESP_LOGI(TAG, "[AI:%s] expr=%s action='%s' reply='%s'",
             source, nasha::tiny_ai::exprToName(r.expr), r.action ? r.action : "", r.text.c_str());
    nasha::ui::triggerReaction(r.expr, r.durationMs, r.text.c_str(), r.expr == nasha::ui::FaceExpr::LOVE);
    executeTinyAiAction(r);
}

static bool isSleepTranscript(const char* rawText) {
    if (!rawText || rawText[0] == '\0') return false;
    std::string low;
    low.reserve(std::strlen(rawText));
    for (const char* p = rawText; *p != '\0'; ++p) {
        unsigned char c = static_cast<unsigned char>(*p);
        if (std::isalnum(c) || c == ' ') {
            low.push_back(static_cast<char>(std::tolower(c)));
        }
    }
    size_t s = low.find_first_not_of(' ');
    if (s == std::string::npos) return false;
    size_t e = low.find_last_not_of(' ');
    std::string norm = low.substr(s, e - s + 1);
    return norm == "bye" || norm == "bye bye" || norm == "goodbye" ||
           norm == "good bye" || norm == "bye nasha" || norm == "goodbye nasha" ||
           norm == "stop" || norm == "stop nasha" || norm == "stop listening" ||
           norm == "go to sleep" || norm == "sleep" || norm == "thats all" ||
           norm == "that is all" || norm == "see you" || norm == "see you later" ||
           norm == "thanks" || norm == "thank you" ||
           norm == "thanks nasha" || norm == "thank you nasha" ||
           norm == "thank you so much" || norm == "thanks a lot" ||
           norm == "okay thanks" || norm == "ok thanks" ||
           norm == "okay thank you" || norm == "ok thank you" ||
           norm == "thanks bye" || norm == "thank you bye" ||
           norm == "thanks stop" || norm == "thank you stop" ||
           norm == "cancel" || norm == "never mind" || norm == "nevermind" ||
           norm == "no thanks" || norm == "no thank you" ||
           norm == "no thats all" || norm == "nothing else";
}

static void handleSerialLine(const std::string& rawLine) {
    size_t start = rawLine.find_first_not_of(" \t\r\n");
    if (start == std::string::npos) return;
    size_t end = rawLine.find_last_not_of(" \t\r\n");
    std::string line = rawLine.substr(start, end - start + 1);
    std::string lower = line;
    for (char& ch : lower) ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));

    ESP_LOGI(TAG, "[CLI] > %s", line.c_str());

    if (lower == "help" || lower == "?") {
        ESP_LOGI(TAG, "=== Nasha Serial Test Commands ===");
        ESP_LOGI(TAG, "  <any sentence>  -> Send text turn to Android app (AI + tools + Spotify + Kokoro TTS)");
        ESP_LOGI(TAG, "  status          -> Wi-Fi, Relay, Peer, Heap, PSRAM, Volume, Reminders, Chats");
        ESP_LOGI(TAG, "  wifi [scan|clear|set <ssid> [pass]] -> Inspect, scan, reset, or set Wi-Fi");
        ESP_LOGI(TAG, "  pair            -> Issue a fresh 6-char pairing code on TFT (Nasha Relay)");
        ESP_LOGI(TAG, "  audiopair       -> Issue a fresh 6-char code for Cloudflare Audio Relay (LBRA)");
        ESP_LOGI(TAG, "  sync            -> Request reminders + chat history sync from phone");
        ESP_LOGI(TAG, "  reminders       -> List synced reminders (ACTIVE / DONE)");
        ESP_LOGI(TAG, "  chime           -> Play speaker test chime on MAX98357A");
        ESP_LOGI(TAG, "  vol+ / vol-     -> Adjust volume +/-10%% (or + / -)");
        ESP_LOGI(TAG, "  mute / unmute   -> Toggle speaker mute");
        ESP_LOGI(TAG, "  stop / cancel   -> Cancel active reply / return to IDLE");
        ESP_LOGI(TAG, "  mic             -> Show mic gain, VAD, noise floor, continuous mode & last cmd stats");
        ESP_LOGI(TAG, "  listen / wake   -> Force voice capture now (bypass wake word -> Whisper STT)");
        ESP_LOGI(TAG, "  micmon [sec]    -> Stream live RMS/peak meter for N seconds (default 5, max 20)");
        ESP_LOGI(TAG, "  gain <10-16>    -> Set INMP441 bit-shift gain (lower=louder, default 15)");
        ESP_LOGI(TAG, "  vad <100-15000> -> Set VAD RMS threshold (default 650)");
        ESP_LOGI(TAG, "  mnthr <0.05-0.95> -> Set MultiNet wake threshold (default 0.30, higher=stricter)");
        ESP_LOGI(TAG, "  wakerms <100-10000> -> Set min speech RMS gate for wake (default 280)");
        ESP_LOGI(TAG, "  ns <off|0|1|2>  -> WebRTC noise cancellation (off, 0=mild, 1=med default, 2=aggr)");
        ESP_LOGI(TAG, "  cont on|off     -> Toggle continuous follow-up listening (default on)");
        ESP_LOGI(TAG, "  ai <text>       -> Run offline Tiny Tanglish AI intent brain");
        ESP_LOGI(TAG, "  story [prompt|stop] -> Generate offline llama2.c story (stories260K.bin)");
        ESP_LOGI(TAG, "  expr <name>     -> Trigger Home eye reaction (happy|blush|excited|angry|cry|sleep|love|wink|surprised|idle)");
        ESP_LOGI(TAG, "  addcmd <phrase>|<expr>|<reply> | cmds | delcmds -> Custom NVS commands");
        ESP_LOGI(TAG, "  lang [tanglish|en|ta] | tpads [on|off] -> Language & GPIO 1/3/7 touch toggle");
        ESP_LOGI(TAG, "  disp idle|listen|think|speak|clear -> Preview TFT modes");
        return;
    }

    if (lower == "status") {
        auto u = nasha::udp_audio::getStats();
        ESP_LOGI(TAG, "Wi-Fi=%s IP=%s | Relay=%s Peer=%s | Vol=%.0f%% Mute=%d | Rem=%d Chats=%d | Heap=%u B PSRAM=%u B",
                 nasha::wifi::isConnected() ? "OK" : "DOWN",
                 nasha::wifi::getIpAddress().c_str(),
                 nasha::relay::isConnected() ? "OK" : "DOWN",
                 s_peerOnline ? "ONLINE" : "OFFLINE",
                 nasha::audio_out::getVolume() * 100.0f,
                 nasha::audio_out::isMuted() ? 1 : 0,
                 nasha::sync::getActiveReminderCount(),
                 nasha::sync::getChatCount(),
                 static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT)),
                 static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)));
        ESP_LOGI(TAG, "UDP:8888 running=%d rx_active=%d playing=%d rate=%lu rx=%lu drop=%lu underrun=%lu fill=%lu%%",
                 u.running ? 1 : 0, u.receiving ? 1 : 0, u.playing ? 1 : 0,
                 static_cast<unsigned long>(u.sampleRateHz),
                 static_cast<unsigned long>(u.packetsRx),
                 static_cast<unsigned long>(u.packetsDropped),
                 static_cast<unsigned long>(u.underruns),
                 static_cast<unsigned long>(u.bufferFillPct));
        auto l = nasha::lbra_audio::getStats();
        ESP_LOGI(TAG, "LBRA:Cloud id=%s code=%s paired=%d ws=%d rx_active=%d playing=%d rate=%lu rx=%lu drop=%lu underrun=%lu fill=%lu%%",
                 l.deviceId, l.pairingCode, l.paired ? 1 : 0, l.wsConnected ? 1 : 0,
                 l.receiving ? 1 : 0, l.playing ? 1 : 0,
                 static_cast<unsigned long>(l.sampleRateHz),
                 static_cast<unsigned long>(l.packetsRx),
                 static_cast<unsigned long>(l.packetsDropped),
                 static_cast<unsigned long>(l.underruns),
                 static_cast<unsigned long>(l.bufferFillPct));
        return;
    }

    if (lower == "audiopair") {
        nasha::lbra_audio::requestPairingCode(true);
        ESP_LOGI(TAG, "Requested fresh 6-char code from nasha-ai Cloudflare Audio Relay");
        return;
    }

    if (lower == "audiostart") {
        nasha::lbra_audio::wakePolling();
        ESP_LOGI(TAG, "Woke LBRA Cloudflare Audio Relay polling");
        return;
    }

    if (lower == "pair") {
        auto pairRes = nasha::relay::startPairing(CONFIG_NASHA_RELAY_HOST, deriveDefaultDeviceId(), CONFIG_NASHA_DEVICE_NAME);
        if (pairRes.ok) {
            ESP_LOGI(TAG, ">>> NEW PAIRING CODE: %s <<<", pairRes.pairingCode.c_str());
            nasha::display::showPairingCode(pairRes.pairingCode.c_str(), nasha::wifi::getIpAddress().c_str());
        } else {
            ESP_LOGW(TAG, "Pairing request failed");
        }
        return;
    }

    if (lower == "reminders") {
        nasha::sync::dumpRemindersToLog();
        return;
    }

    if (lower == "replies") {
        auto nick = nasha::sync::getIdentity().userNickname;
        nasha::sd::syncPredefinedReplies(nick);
        auto list = nasha::sd::listPredefinedReplies(nick);
        ESP_LOGI(TAG, "Predefined replies (SD=%d, /sdcard/replies, nickname='%s', count=%u):",
                 nasha::sd::isMounted() ? 1 : 0, nick.c_str(), static_cast<unsigned>(list.size()));
        for (const auto& r : list) {
            ESP_LOGI(TAG, "  '%s' -> %s", r.trigger.c_str(), r.text.c_str());
        }
        return;
    }

    if (lower == "sync") {
        if (nasha::relay::isConnected()) {
            nasha::relay::sendControlJson(nasha::protocol::buildControlJson("reminders_request"));
            nasha::relay::sendControlJson(nasha::protocol::buildControlJson("chat_history_request"));
            ESP_LOGI(TAG, "Requested reminders + chat history sync");
        } else {
            ESP_LOGW(TAG, "Relay not connected");
        }
        return;
    }

    if (lower == "chime") {
        nasha::audio_out::playChime("LoveBot Chime");
        ESP_LOGI(TAG, "Played test chime");
        return;
    }

    if (lower.rfind("vol ", 0) == 0) {
        int pct = std::atoi(lower.c_str() + 4);
        if (pct < 0) pct = 0;
        if (pct > 100) pct = 100;
        nasha::audio_out::setVolume(static_cast<float>(pct) / 100.0f);
        ESP_LOGI(TAG, "Volume -> %d%%", pct);
        return;
    }

    if (lower == "vol+" || lower == "+") {
        float v = std::fmin(1.0f, nasha::audio_out::getVolume() + 0.1f);
        nasha::audio_out::setVolume(v);
        ESP_LOGI(TAG, "Volume -> %.0f%%", v * 100.0f);
        return;
    }

    if (lower == "vol-" || lower == "-") {
        float v = std::fmax(0.1f, nasha::audio_out::getVolume() - 0.1f);
        nasha::audio_out::setVolume(v);
        ESP_LOGI(TAG, "Volume -> %.0f%%", v * 100.0f);
        return;
    }

    if (lower == "mute") {
        nasha::audio_out::setMuted(true);
        ESP_LOGI(TAG, "Speaker MUTED");
        return;
    }

    if (lower == "unmute") {
        nasha::audio_out::setMuted(false);
        ESP_LOGI(TAG, "Speaker UNMUTED");
        return;
    }

    if (lower == "stop" || lower == "cancel") {
        nasha::wake::cancelActiveSession("serial_stop");
        nasha::audio_out::cancelAndClear();
        nasha::display::showMode(nasha::display::Mode::IDLE);
        if (nasha::relay::isConnected()) {
            nasha::relay::sendControlJson(nasha::protocol::buildControlJson("cancel"));
        }
        ESP_LOGI(TAG, "Stopped active session -> IDLE");
        return;
    }

    if (lower == "mic") {
        auto d = nasha::wake::getDiagnostics();
        auto c = nasha::wake::getConfig();
        auto md = nasha::audio_in::getDiagnostics();
        ESP_LOGI(TAG, "Mic diag: shift=%d vad=%.0f ns=%d mnThr=%.2f wakeRMS=%.0f rawRMS=%.0f liveRMS=%.0f peak=%d clip=%d floor=%.0f ref=%.0f",
                 nasha::audio_in::getGainShift(), nasha::audio_in::getVadThreshold(),
                 nasha::audio_in::getNsMode(), nasha::wake::getDetThreshold(),
                 nasha::wake::getMinWakeRms(),
                 md.lastFrameRawRms, md.lastFrameRms, md.lastFramePeak, md.lastFrameClipped ? 1 : 0,
                 d.noiseFloorRms, d.lastRefRms);
        ESP_LOGI(TAG, "Wake/Cont: state=%d triggers=%lu followUps=%lu echoSupp=%lu cont=%s | lastCmd=%lums rms=%.0f peak=%d gain=%.2fx",
                 static_cast<int>(nasha::wake::getState()),
                 static_cast<unsigned long>(d.triggerCount),
                 static_cast<unsigned long>(d.followUpCount),
                 static_cast<unsigned long>(d.echoSuppressedCount),
                 c.continuousListening ? "ON" : "OFF",
                 static_cast<unsigned long>(md.lastCmdDurationMs),
                 md.lastCmdRms, md.lastCmdPeak, md.lastCmdGain);
        return;
    }

    if (lower == "listen" || lower == "wake") {
        ESP_LOGI(TAG, "Manual wake triggered via serial CLI — speak your command now!");
        nasha::wake::triggerWake("serial_cli");
        return;
    }

    if (lower == "micmon" || lower.rfind("micmon ", 0) == 0) {
        int sec = (lower.size() > 7) ? std::atoi(lower.c_str() + 7) : 5;
        if (sec < 1) sec = 1;
        if (sec > 20) sec = 20;
        const int steps = sec * 5; // 200 ms cadence
        ESP_LOGI(TAG, "Live mic monitor (%ds, shift=%d, vad=%.0f, mnThr=%.2f)...",
                 sec, nasha::audio_in::getGainShift(), nasha::audio_in::getVadThreshold(),
                 nasha::wake::getDetThreshold());
        for (int i = 0; i < steps; ++i) {
            auto md = nasha::audio_in::getDiagnostics();
            auto d = nasha::wake::getDiagnostics();
            int bars = static_cast<int>(md.lastFrameRms / 200.0f);
            if (bars < 0) bars = 0;
            if (bars > 24) bars = 24;
            char bar[25];
            std::memset(bar, '#', static_cast<size_t>(bars));
            std::memset(bar + bars, ' ', static_cast<size_t>(24 - bars));
            bar[24] = '\0';
            ESP_LOGI(TAG, "[MON] raw=%5.0f ns=%5.0f Peak=%5d Floor=%5.0f %s |%s|",
                     md.lastFrameRawRms, md.lastFrameRms, md.lastFramePeak, d.noiseFloorRms,
                     md.lastFrameClipped ? "CLIP" : "    ", bar);
            vTaskDelay(pdMS_TO_TICKS(200));
        }
        return;
    }

    if (lower.rfind("mnthr ", 0) == 0) {
        float thr = static_cast<float>(std::atof(lower.c_str() + 6));
        nasha::wake::setDetThreshold(thr);
        return;
    }

    if (lower.rfind("wakerms ", 0) == 0) {
        float rms = static_cast<float>(std::atof(lower.c_str() + 8));
        nasha::wake::setMinWakeRms(rms);
        return;
    }

    if (lower == "ns" || lower.rfind("ns ", 0) == 0) {
        std::string arg = (lower.size() > 3) ? lower.substr(3) : "";
        if (arg.empty()) {
            ESP_LOGI(TAG, "WebRTC NS mode=%d (-1=off, 0=mild, 1=medium, 2=aggressive)", nasha::audio_in::getNsMode());
        } else if (arg == "off" || arg == "-1") {
            nasha::audio_in::setNsMode(-1);
        } else {
            nasha::audio_in::setNsMode(std::atoi(arg.c_str()));
        }
        return;
    }

    if (lower.rfind("gain ", 0) == 0) {
        int shift = std::atoi(lower.c_str() + 5);
        nasha::audio_in::setGainShift(shift);
        ESP_LOGI(TAG, "INMP441 gain shift -> %d (lower = louder)", nasha::audio_in::getGainShift());
        return;
    }

    if (lower.rfind("vad ", 0) == 0) {
        float thr = static_cast<float>(std::atof(lower.c_str() + 4));
        nasha::audio_in::setVadThreshold(thr);
        ESP_LOGI(TAG, "VAD RMS threshold -> %.0f", nasha::audio_in::getVadThreshold());
        return;
    }

    if (lower.rfind("cont ", 0) == 0) {
        std::string arg = lower.substr(5);
        bool en = (arg == "on" || arg == "1" || arg == "true");
        nasha::wake::setContinuousListening(en);
        return;
    }

    if (lower.rfind("ai ", 0) == 0) {
        handleOfflineAiPhrase(line.c_str() + 3, "cli");
        return;
    }

    if (lower == "story" || lower.rfind("story ", 0) == 0) {
        std::string arg = (line.size() > 6) ? line.substr(6) : "";
        std::string argLow = (lower.size() > 6) ? lower.substr(6) : "";
        if (argLow == "stop" || argLow == "cancel") {
            nasha::tiny_llama::stop();
            ESP_LOGI(TAG, "[LLM] Stop requested");
        } else {
            startTinyStory(arg.empty() ? "Once upon a time" : arg.c_str());
        }
        return;
    }

    if (lower.rfind("expr ", 0) == 0) {
        std::string name = lower.substr(5);
        nasha::ui::FaceExpr ex = nasha::ui::FaceExpr::IDLE;
        if (nasha::tiny_ai::parseExprName(name.c_str(), ex)) {
            if (ex == nasha::ui::FaceExpr::IDLE) {
                nasha::ui::clearReaction();
                ESP_LOGI(TAG, "Reaction cleared -> IDLE");
            } else {
                uint32_t dur = (ex == nasha::ui::FaceExpr::SLEEPING) ? 0 : 6000;
                nasha::ui::triggerReaction(ex, dur, "", ex == nasha::ui::FaceExpr::LOVE);
                ESP_LOGI(TAG, "Expression -> %s (dur=%lums)", nasha::tiny_ai::exprToName(ex), static_cast<unsigned long>(dur));
            }
            nasha::display::requestRedraw();
        } else {
            ESP_LOGW(TAG, "Unknown expr '%s' (happy|blush|excited|angry|cry|sleep|surprised|love|wink|idle)", name.c_str());
        }
        return;
    }

    if (lower.rfind("addcmd ", 0) == 0) {
        std::string rest = line.substr(7);
        size_t p1 = rest.find('|');
        size_t p2 = (p1 == std::string::npos) ? std::string::npos : rest.find('|', p1 + 1);
        if (p1 == std::string::npos || p2 == std::string::npos) {
            ESP_LOGW(TAG, "Usage: addcmd <phrase>|<expr>|<reply>");
        } else {
            std::string phrase = rest.substr(0, p1);
            std::string exName = rest.substr(p1 + 1, p2 - p1 - 1);
            std::string reply  = rest.substr(p2 + 1);
            bool ok = nasha::tiny_ai::addCustomCommand(phrase.c_str(), exName.c_str(), reply.c_str());
            ESP_LOGI(TAG, "addcmd %s (total=%d)", ok ? "SAVED" : "FAILED", nasha::tiny_ai::getCustomCommandCount());
        }
        return;
    }

    if (lower == "cmds") {
        ESP_LOGI(TAG, "Custom commands (%d):\n%s",
                 nasha::tiny_ai::getCustomCommandCount(),
                 nasha::tiny_ai::listCustomCommands().c_str());
        return;
    }

    if (lower == "delcmds") {
        nasha::tiny_ai::clearCustomCommands();
        ESP_LOGI(TAG, "Cleared all custom offline commands");
        return;
    }

    if (lower == "lang" || lower.rfind("lang ", 0) == 0) {
        std::string arg = (lower.size() > 5) ? lower.substr(5) : "";
        if (arg == "tanglish") nasha::tiny_ai::setLangMode(nasha::tiny_ai::LangMode::TANGLISH);
        else if (arg == "en" || arg == "english") nasha::tiny_ai::setLangMode(nasha::tiny_ai::LangMode::ENGLISH);
        else if (arg == "ta" || arg == "tamil" || arg == "roman_ta") nasha::tiny_ai::setLangMode(nasha::tiny_ai::LangMode::ROMAN_TA);
        else if (!arg.empty()) ESP_LOGW(TAG, "Usage: lang tanglish|en|ta");
        ESP_LOGI(TAG, "Tiny AI language = %s", nasha::tiny_ai::getLangModeName(nasha::tiny_ai::getLangMode()));
        return;
    }

    if (lower == "pads") {
        ESP_LOGI(TAG, "Pads live: GPIO42=%d GPIO1=%d GPIO3=%d GPIO7=%d | tpads=%s screen=%s",
                 gpio_get_level(NASHA_HOME_BTN_PIN),
                 gpio_get_level(NASHA_TOUCH_HAPPY),
                 gpio_get_level(NASHA_TOUCH_LOOK),
                 gpio_get_level(NASHA_TOUCH_CRY),
                 nasha::ui::areTouchPadsEnabled() ? "ON" : "OFF",
                 nasha::ui::getScreenName(nasha::ui::getScreen()));
        return;
    }

    if (lower == "tpads" || lower.rfind("tpads ", 0) == 0) {
        std::string arg = (lower.size() > 6) ? lower.substr(6) : "";
        if (arg == "on" || arg == "1" || arg == "true") nasha::ui::setTouchPadsEnabled(true);
        else if (arg == "off" || arg == "0" || arg == "false") nasha::ui::setTouchPadsEnabled(false);
        ESP_LOGI(TAG, "Touch pads (GPIO 1,3,7) = %s (GPIO 42 always active)",
                 nasha::ui::areTouchPadsEnabled() ? "ON" : "OFF");
        nasha::display::requestRedraw();
        return;
    }

    if (lower == "skytime" || lower.rfind("skytime ", 0) == 0) {
        std::string arg = (lower.size() > 8) ? lower.substr(8) : "auto";
        if (arg == "auto" || arg == "live") {
            nasha::ui::setSkyTimeOverride(-1);
            ESP_LOGI(TAG, "Sky time set to LIVE IST clock");
        } else {
            int hr = std::atoi(arg.c_str());
            if (hr < 0) hr = 0;
            if (hr > 23) hr = 23;
            nasha::ui::setSkyTimeOverride(hr);
            ESP_LOGI(TAG, "Sky time preview locked to %02d:00", hr);
        }
        nasha::display::requestRedraw();
        return;
    }

    if (lower == "season" || lower.rfind("season ", 0) == 0) {
        std::string arg = (lower.size() > 7) ? lower.substr(7) : "auto";
        using S = nasha::ui::Season;
        S s = S::AUTO;
        if (arg == "spring") s = S::SPRING;
        else if (arg == "summer") s = S::SUMMER;
        else if (arg == "monsoon" || arg == "rain") s = S::MONSOON;
        else if (arg == "autumn" || arg == "fall") s = S::AUTUMN;
        else if (arg == "prewinter" || arg == "pre_winter" || arg == "pre-winter") s = S::PRE_WINTER;
        else if (arg == "winter") s = S::WINTER;
        nasha::ui::setSeasonOverride(s);
        nasha::ui::setWallpaper(nasha::ui::Wallpaper::AUTO_SEASON);
        ESP_LOGI(TAG, "Season wallpaper set to %s", nasha::ui::getSeasonName(s));
        nasha::display::requestRedraw();
        return;
    }

    if (lower == "fsstatus") {
        ESP_LOGI(TAG, "Face Studio: %s", nasha::face_studio::getStatusJson().c_str());
        return;
    }

    if (lower == "fsunlock") {
        nasha::face_studio::unlockAllForDemo();
        nasha::display::requestRedraw();
        return;
    }

    if (lower == "garden" || lower.rfind("garden ", 0) == 0) {
        std::string arg = (lower.size() > 7) ? lower.substr(7) : "";
        if (arg == "auto" || arg == "real") {
            nasha::ui::setGardenStageOverride(-1);
            nasha::ui::openGardenScreen();
            ESP_LOGI(TAG, "Garden set to actual saved stage (%u)", nasha::face_studio::getState().gardenStage + 1);
        } else if (!arg.empty() && arg[0] >= '1' && arg[0] <= '4') {
            int stg = arg[0] - '1';
            nasha::ui::setGardenStageOverride(stg);
            nasha::ui::openGardenScreen();
            ESP_LOGI(TAG, "Garden preview set to stage %d (%s)", stg + 1, nasha::face_studio::getGardenName(stg));
        } else {
            nasha::ui::openGardenScreen();
            ESP_LOGI(TAG, "CLI: garden <1|2|3|4|auto>");
        }
        nasha::display::requestRedraw();
        return;
    }

    if (lower == "ui" || lower.rfind("ui ", 0) == 0) {
        std::string arg = (lower.size() > 3) ? lower.substr(3) : "";
        if (arg.empty()) {
            ESP_LOGI(TAG, "UI: %s", nasha::ui::getStatusJson().c_str());
            ESP_LOGI(TAG, "CLI: ui home|menu|media|photos|gifs|wall <rain|galaxy|stars|hearts|ocean|flowers|snow|winter|summer|spring|sunset|autumn|aurora|firefly|cyber|sakura|nebula|default>|spotify|transfer|face|arcade [1-3]|planner [1-2]|device|env [1-2]|settings [1-4]|alerts|halo on|off|speed <50-200>|bright <25-100>|loop on|off|default");
        } else if (arg == "home") nasha::ui::goHome();
        else if (arg == "menu") nasha::ui::setScreen(nasha::ui::Screen::MAIN_MENU);
        else if (arg == "media") nasha::ui::setScreen(nasha::ui::Screen::MEDIA_CENTRE);
        else if (arg == "photos") nasha::ui::setScreen(nasha::ui::Screen::PHOTO_GALLERY);
        else if (arg == "gifs") nasha::ui::setScreen(nasha::ui::Screen::GIF_GALLERY);
        else if (arg == "wallpapers" || arg == "wall") nasha::ui::setScreen(nasha::ui::Screen::WALLPAPERS);
        else if (arg.rfind("wall ", 0) == 0) {
            if (!nasha::ui::setWallpaperByName(arg.substr(5).c_str())) {
                ESP_LOGW(TAG, "Unknown wallpaper. Try: galaxy|stars|hearts|ocean|rain|flowers|default");
            }
        } else if (arg == "spotify" || arg == "music") nasha::ui::setScreen(nasha::ui::Screen::SPOTIFY);
        else if (arg == "transfer") nasha::ui::setScreen(nasha::ui::Screen::TRANSFER);
        else if (arg == "face") nasha::ui::setScreen(nasha::ui::Screen::FACE_STUDIO);
        else if (arg.rfind("arcade", 0) == 0) {
            int pg = (arg.size() > 7) ? std::max(0, std::atoi(arg.c_str() + 7) - 1) : 0;
            nasha::ui::setScreen(nasha::ui::Screen::ARCADE, static_cast<uint8_t>(pg));
        } else if (arg.rfind("planner", 0) == 0) {
            int pg = (arg.size() > 8) ? std::max(0, std::atoi(arg.c_str() + 8) - 1) : 0;
            nasha::ui::setScreen(nasha::ui::Screen::PLANNER, static_cast<uint8_t>(pg));
        } else if (arg == "device") nasha::ui::setScreen(nasha::ui::Screen::DEVICE_CENTRE);
        else if (arg.rfind("env", 0) == 0) {
            int pg = (arg.size() > 4) ? std::max(0, std::atoi(arg.c_str() + 4) - 1) : 0;
            nasha::ui::setScreen(nasha::ui::Screen::ENVIRONMENT, static_cast<uint8_t>(pg));
        } else if (arg.rfind("settings", 0) == 0) {
            int pg = (arg.size() > 9) ? std::max(0, std::atoi(arg.c_str() + 9) - 1) : 0;
            nasha::ui::setScreen(nasha::ui::Screen::SETTINGS, static_cast<uint8_t>(pg));
        } else if (arg == "alerts") nasha::ui::setScreen(nasha::ui::Screen::ALERTS);
        else if (arg == "halo on") nasha::ui::setVisorHalo(true);
        else if (arg == "halo off") nasha::ui::setVisorHalo(false);
        else if (arg == "loop on") nasha::ui::setLoopAnim(true);
        else if (arg == "loop off") nasha::ui::setLoopAnim(false);
        else if (arg == "default") nasha::ui::restoreDefaultWallpaper();
        else if (arg.rfind("speed ", 0) == 0) nasha::ui::setSpeedPct(static_cast<uint8_t>(std::atoi(arg.c_str() + 6)));
        else if (arg.rfind("bright ", 0) == 0) nasha::ui::setBrightnessPct(static_cast<uint8_t>(std::atoi(arg.c_str() + 7)));
        else ESP_LOGW(TAG, "Unknown ui arg: %s", arg.c_str());
        nasha::display::requestRedraw();
        return;
    }

    if (lower.rfind("game ", 0) == 0) {
        std::string g = lower.substr(5);
        if (g == "exit" || g == "quit") nasha::arcade::exitGame();
        else if (g == "up" || g == "u") nasha::arcade::handleInput(nasha::arcade::Input::UP);
        else if (g == "down" || g == "d") nasha::arcade::handleInput(nasha::arcade::Input::DOWN);
        else if (g == "left" || g == "l") nasha::arcade::handleInput(nasha::arcade::Input::LEFT);
        else if (g == "right" || g == "r") nasha::arcade::handleInput(nasha::arcade::Input::RIGHT);
        else if (g == "ok" || g == "fire" || g == "act") nasha::arcade::handleInput(nasha::arcade::Input::ACTION);
        else {
            int id = std::atoi(g.c_str());
            if (id >= 1 && id <= 14) nasha::arcade::launch(static_cast<nasha::arcade::GameId>(id));
            else ESP_LOGW(TAG, "Use: game <1-14|exit|up|down|left|right|ok>");
        }
        nasha::display::requestRedraw();
        return;
    }

    if (lower.rfind("face ", 0) == 0) {
        std::string f = lower.substr(5);
        if (f == "checkin") nasha::face_studio::dailyCheckIn();
        else if (f == "water") nasha::face_studio::waterGarden();
        else if (f == "pet") nasha::face_studio::petRobot();
        ESP_LOGI(TAG, "Face Studio: %s", nasha::face_studio::getStatusJson().c_str());
        nasha::display::requestRedraw();
        return;
    }

    if (lower == "wifi" || lower.rfind("wifi ", 0) == 0) {
        std::string arg = (line.size() > 5) ? line.substr(5) : "";
        std::string argLow = (lower.size() > 5) ? lower.substr(5) : "";
        if (argLow.empty() || argLow == "status") {
            ESP_LOGI(TAG, "Wi-Fi: %s", nasha::wifi::getStatusJson().c_str());
            ESP_LOGI(TAG, "CLI: wifi status | wifi scan | wifi set <ssid> [password] | wifi clear");
        } else if (argLow == "scan") {
            ESP_LOGI(TAG, "Wi-Fi scan: %s", nasha::wifi::scanNetworksJson().c_str());
        } else if (argLow == "clear" || argLow == "reset") {
            nasha::wifi::clearCredentials();
            nasha::wifi::startSoftAp();
            ESP_LOGI(TAG, "Cleared Wi-Fi credentials -> SoftAP Nasha_Setup_AP active (192.168.4.1)");
        } else if (argLow.rfind("set ", 0) == 0) {
            std::string rest = arg.substr(4);
            size_t sp = rest.find(' ');
            std::string ssid = (sp == std::string::npos) ? rest : rest.substr(0, sp);
            std::string pass = (sp == std::string::npos) ? "" : rest.substr(sp + 1);
            // If SSID uses quotes e.g. wifi set "vivo Y16" navanitha
            if (!rest.empty() && rest.front() == '"') {
                size_t closeQ = rest.find('"', 1);
                if (closeQ != std::string::npos) {
                    ssid = rest.substr(1, closeQ - 1);
                    size_t after = rest.find_first_not_of(' ', closeQ + 1);
                    pass = (after == std::string::npos) ? "" : rest.substr(after);
                }
            }
            if (!ssid.empty()) {
                ESP_LOGI(TAG, "Setting Wi-Fi SSID='%s' passLen=%u", ssid.c_str(), static_cast<unsigned>(pass.size()));
                nasha::wifi::provisionAndConnect(ssid, pass);
            } else {
                ESP_LOGW(TAG, "Usage: wifi set \"<ssid>\" [password]");
            }
        } else {
            ESP_LOGW(TAG, "Usage: wifi status | wifi scan | wifi set \"<ssid>\" [password] | wifi clear");
        }
        return;
    }

    if (lower == "sd retry") {
        nasha::sd::retryMount();
        return;
    }

    if (lower == "sd") {
        auto info = nasha::sd::getSpaceInfo();
        ESP_LOGI(TAG, "SD mounted=%d total=%lluMB used=%lluMB photos=%s gifs=%s",
                 info.mounted ? 1 : 0,
                 static_cast<unsigned long long>(info.totalBytes / (1024ULL * 1024ULL)),
                 static_cast<unsigned long long>(info.usedBytes / (1024ULL * 1024ULL)),
                 nasha::sd::buildListJson(false).c_str(),
                 nasha::sd::buildListJson(true).c_str());
        return;
    }

    if (lower == "touch raw") {
        nasha::touch::logRawDiagnostic();
        return;
    }

    if (lower == "touch cal") {
        nasha::touch::startCalibrationWizard();
        return;
    }

    if (lower.rfind("touch set ", 0) == 0) {
        nasha::touch::Calibration c = nasha::touch::getCalibration();
        int sw = 0, ix = 0, iy = 0;
        if (std::sscanf(lower.c_str() + 10, "%d %d %d %d %d %d %d", &c.xMin, &c.xMax, &c.yMin, &c.yMax, &sw, &ix, &iy) == 7) {
            c.swapXY = (sw != 0); c.invertX = (ix != 0); c.invertY = (iy != 0);
            nasha::touch::setCalibration(c);
        } else {
            ESP_LOGW(TAG, "Usage: touch set <xmin> <xmax> <ymin> <ymax> <swap01> <invX01> <invY01>");
        }
        return;
    }

    if (lower.rfind("disp ", 0) == 0) {
        std::string m = lower.substr(5);
        if (m == "idle") nasha::display::showMode(nasha::display::Mode::IDLE);
        else if (m == "listen") nasha::display::showMode(nasha::display::Mode::LISTENING);
        else if (m == "think") nasha::display::showMode(nasha::display::Mode::THINKING);
        else if (m == "speak") nasha::display::showMode(nasha::display::Mode::SPEAKING);
        else if (m == "clear") nasha::display::clearFullScreen();
        else ESP_LOGW(TAG, "Unknown disp mode: %s", m.c_str());
        return;
    }

    // Any other non-empty text -> send directly as a transcript turn to the Android app over relay!
    if (!nasha::relay::isConnected()) {
        ESP_LOGW(TAG, "Relay not connected — cannot send text turn");
        return;
    }
    if (!s_peerOnline) {
        ESP_LOGW(TAG, "Android app is OFFLINE — open app -> Nasha v1 Remote Relay first");
        return;
    }
    char sid[32];
    snprintf(sid, sizeof(sid), "cli-%lld", static_cast<long long>(esp_timer_get_time() / 1000LL));
    cJSON* root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "type", "transcript");
    cJSON_AddStringToObject(root, "sessionId", sid);
    cJSON_AddStringToObject(root, "text", line.c_str());
    char* printed = cJSON_PrintUnformatted(root);
    if (printed) {
        bool ok = nasha::relay::sendControlJson(printed);
        cJSON_free(printed);
        if (ok) {
            nasha::display::showMode(nasha::display::Mode::THINKING);
            ESP_LOGI(TAG, "Sent text turn (%s) -> waiting for Android reply + Kokoro TTS", sid);
        } else {
            ESP_LOGW(TAG, "Failed to send text turn over relay");
        }
    }
    cJSON_Delete(root);
}

static void serialConsoleTask(void*) {
    std::string buf;
    buf.reserve(256);

    usb_serial_jtag_driver_config_t usbCfg = USB_SERIAL_JTAG_DRIVER_CONFIG_DEFAULT();
    usbCfg.rx_buffer_size = 4096;
    usbCfg.tx_buffer_size = 256;
    bool useUsbJtag = (usb_serial_jtag_driver_install(&usbCfg) == ESP_OK);

    ESP_LOGI(TAG, "Serial test console ready (%s)! Click inside idf_monitor, type 'help' or any sentence, and press Enter.",
             useUsbJtag ? "USB-Serial-JTAG" : "UART stdin");
    uint8_t rx[256];
    bool truncated = false;
    static constexpr size_t kMaxSerialLine = 8192;
    while (true) {
        int got = 0;
        if (useUsbJtag) {
            got = usb_serial_jtag_read_bytes(rx, sizeof(rx), pdMS_TO_TICKS(50));
        } else {
            int c = std::getchar();
            if (c != EOF) {
                rx[0] = static_cast<uint8_t>(c);
                got = 1;
            } else {
                vTaskDelay(pdMS_TO_TICKS(25));
            }
        }
        if (got <= 0) continue;

        for (int i = 0; i < got; ++i) {
            uint8_t ch = rx[i];
            if (ch == '\n' || ch == '\r') {
                if (!buf.empty()) {
                    if (truncated) {
                        ESP_LOGW(TAG, "Serial line exceeded %u chars and was truncated!",
                                 static_cast<unsigned>(kMaxSerialLine));
                    }
                    handleSerialLine(buf);
                    buf.clear();
                    if (buf.capacity() > 512) buf.shrink_to_fit();
                    truncated = false;
                }
            } else if (ch == 0x08 || ch == 0x7F) { // backspace / delete
                if (!buf.empty()) buf.pop_back();
            } else if (ch >= 32 && ch < 127) {
                if (buf.size() < kMaxSerialLine) {
                    buf.push_back(static_cast<char>(ch));
                } else {
                    truncated = true;
                }
            }
        }
    }
}

static void heartbeatTask(void*) {
    while (true) {
        // Built-in WS ping_interval_sec=20 handles keepalive safely inside the WS task.
        // Only push device_status telemetry when idle so we never contend for ws-client lock during TTS!
        if (nasha::relay::isConnected() && s_peerOnline &&
            !nasha::audio_out::isStreaming() && !nasha::audio_out::isTtsBusy()) {
            nasha::relay::sendControlJson(
                nasha::sync::buildDeviceStatusJson(s_activeDeviceId, "idle")
            );
        }
        vTaskDelay(pdMS_TO_TICKS(15000));
    }
}

static std::atomic<bool> s_reminderAlarmActive{false};
static std::atomic<bool> s_remStartPending{false};
static portMUX_TYPE s_remAlarmMux = portMUX_INITIALIZER_UNLOCKED;
static char s_remTitle[96] = "REMINDER";
static char s_remTime[32] = "";
static char s_remPreset[48] = "";
static char s_remCustomId[48] = "";
static int s_remVolOverride = -1;
static int64_t s_remNextRingMs = 0;
static bool s_remPulse = false;

// Lightweight & non-blocking — safe to call from websocket_client task or reminderTickTask.
// Actual display, audio, and cancel work runs on nasha_rem (6 KB stack) to avoid WS stack overflow.
static void startReminderAlarm(const char* title, const char* timeStr,
                               const char* presetOverride = nullptr,
                               const char* customIdOverride = nullptr,
                               int volOverride = -1) {
    if (s_reminderAlarmActive.load()) {
        return; // Ignore duplicate reminder_fired while alarm is already ringing
    }
    auto copyStr = [](char* dst, size_t cap, const char* src) {
        size_t i = 0;
        if (src) {
            while (i + 1 < cap && src[i] != '\0') { dst[i] = src[i]; ++i; }
        }
        dst[i] = '\0';
    };
    portENTER_CRITICAL(&s_remAlarmMux);
    copyStr(s_remTitle, sizeof(s_remTitle), (title && title[0]) ? title : "REMINDER");
    copyStr(s_remTime, sizeof(s_remTime), timeStr);
    copyStr(s_remPreset, sizeof(s_remPreset), presetOverride);
    copyStr(s_remCustomId, sizeof(s_remCustomId), customIdOverride);
    s_remVolOverride = volOverride;
    s_remNextRingMs = 0;
    s_remPulse = false;
    portEXIT_CRITICAL(&s_remAlarmMux);

    s_remStartPending.store(true);
    s_reminderAlarmActive.store(true);
}

static void stopReminderAlarm(const char* reason) {
    s_remStartPending.store(false);
    if (!s_reminderAlarmActive.exchange(false) && !nasha::display::isReminderShowing()) {
        return;
    }
    nasha::tone_store::stopPlayback();
    nasha::audio_out::cancelAndClear();
    nasha::ui::goHome();
    nasha::display::showMode(nasha::display::Mode::IDLE);
    nasha::display::requestRedraw();
    ESP_LOGI(TAG, "Reminder alarm stopped (%s)", reason ? reason : "user");
}

static void reminderTickTask(void*) {
    int64_t lastPulseMs = 0;
    bool wasToneActive = false;
    while (true) {
        if (s_remStartPending.exchange(false) && s_reminderAlarmActive.load()) {
            char t[sizeof(s_remTitle)];
            char tm[sizeof(s_remTime)];
            char p[sizeof(s_remPreset)];
            char c[sizeof(s_remCustomId)];
            int v;
            portENTER_CRITICAL(&s_remAlarmMux);
            std::memcpy(t, s_remTitle, sizeof(t));
            std::memcpy(tm, s_remTime, sizeof(tm));
            std::memcpy(p, s_remPreset, sizeof(p));
            std::memcpy(c, s_remCustomId, sizeof(c));
            v = s_remVolOverride;
            portEXIT_CRITICAL(&s_remAlarmMux);

            std::string ignoreMsg;
            nasha::anim::control("stop", ignoreMsg);
            nasha::display::setAnimationActive(false);
            nasha::display::setVideoActive(false);
            nasha::wake::cancelActiveSession("reminder_alarm");
            nasha::audio_out::cancelAndClear();
            nasha::display::pauseActiveMusic();

            nasha::display::showReminder(t, tm, false);
            const auto& np = nasha::sync::getNotificationPrefs();
            if (np.enabled && np.reminderAlerts) {
                nasha::sync::playNotificationToneForCategory(
                    "reminder",
                    p[0] ? p : nullptr,
                    c[0] ? c : nullptr,
                    v
                );
            }
            int64_t nowMs = esp_timer_get_time() / 1000LL;
            lastPulseMs = nowMs;
            s_remNextRingMs = nowMs + 700;
            wasToneActive = nasha::audio_out::isToneGuardActive() || nasha::tone_store::isPlaying();
            ESP_LOGI(TAG, "Reminder alarm started (looping): '%s' (%s)", t, tm);
            vTaskDelay(pdMS_TO_TICKS(150));
            continue;
        }

        if (s_reminderAlarmActive.load()) {
            int64_t nowMs = esp_timer_get_time() / 1000LL;
            if (lastPulseMs == 0) lastPulseMs = nowMs;
            bool playingNow = nasha::audio_out::isToneGuardActive() || nasha::tone_store::isPlaying();
            if (wasToneActive && !playingNow) {
                // Tone just finished — short alarm-clock pause before repeating
                s_remNextRingMs = nowMs + 700;
            }
            wasToneActive = playingNow;

            const auto& np = nasha::sync::getNotificationPrefs();
            if (!playingNow && nowMs >= s_remNextRingMs && np.enabled && np.reminderAlerts) {
                char p[sizeof(s_remPreset)];
                char c[sizeof(s_remCustomId)];
                int v;
                portENTER_CRITICAL(&s_remAlarmMux);
                std::memcpy(p, s_remPreset, sizeof(p));
                std::memcpy(c, s_remCustomId, sizeof(c));
                v = s_remVolOverride;
                portEXIT_CRITICAL(&s_remAlarmMux);

                nasha::sync::playNotificationToneForCategory(
                    "reminder",
                    p[0] ? p : nullptr,
                    c[0] ? c : nullptr,
                    v
                );
                // Guard against Silent/zero-volume spinning
                s_remNextRingMs = nowMs + 1500;
                wasToneActive = nasha::audio_out::isToneGuardActive() || nasha::tone_store::isPlaying();
            }

            if ((nowMs - lastPulseMs) >= 650) {
                lastPulseMs = nowMs;
                s_remPulse = !s_remPulse;
                char t[sizeof(s_remTitle)];
                char tm[sizeof(s_remTime)];
                portENTER_CRITICAL(&s_remAlarmMux);
                std::memcpy(t, s_remTitle, sizeof(t));
                std::memcpy(tm, s_remTime, sizeof(tm));
                portEXIT_CRITICAL(&s_remAlarmMux);
                nasha::display::showReminder(t, tm, s_remPulse);
            }
            vTaskDelay(pdMS_TO_TICKS(150));
            continue;
        }
        wasToneActive = false;
        lastPulseMs = 0;

        std::string id, title, timeStr;
        if (nasha::sync::checkDueReminders(id, title, timeStr)) {
            ESP_LOGI(TAG, ">>> REMINDER DUE: %s (%s) <<<", title.c_str(), timeStr.c_str());
            startReminderAlarm(title.c_str(), timeStr.c_str());
            if (nasha::relay::isConnected() && s_peerOnline) {
                cJSON* root = cJSON_CreateObject();
                cJSON_AddStringToObject(root, "type", "reminder_fired");
                cJSON_AddStringToObject(root, "id", id.c_str());
                cJSON_AddStringToObject(root, "title", title.c_str());
                cJSON_AddStringToObject(root, "time", timeStr.c_str());
                char* printed = cJSON_PrintUnformatted(root);
                if (printed) {
                    nasha::relay::sendControlJson(printed);
                    cJSON_free(printed);
                }
                cJSON_Delete(root);
            }
        }
        vTaskDelay(pdMS_TO_TICKS(500));
    }
}

extern "C" void app_main(void) {
    ESP_LOGI(TAG, "=== Nasha Remote Robot (ESP-IDF 5.x, Phase 4 WSS Client) ===");

    esp_err_t nvsErr = nvs_flash_init();
    if (nvsErr == ESP_ERR_NVS_NO_FREE_PAGES || nvsErr == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        nvsErr = nvs_flash_init();
    }
    ESP_ERROR_CHECK(nvsErr);

    ESP_ERROR_CHECK(nasha::audio_in::init());
    ESP_ERROR_CHECK(nasha::audio_out::init());
    ESP_ERROR_CHECK(nasha::wake::init());
    nasha::sync::init();
    nasha::display::init();
    nasha::face_studio::init();
    nasha::tiny_ai::init();
    nasha::tiny_llama::init();
    nasha::wake::setOfflineCommandCallback([](const char* phrase) {
        handleOfflineAiPhrase(phrase, "voice");
    });
    nasha::hub::init();
    nasha::touch::init();
    nasha::sd::init();
    nasha::tone_store::init();
    nasha::anim::init();
    nasha::anim::setRelayEventCallback([](const std::string& json) {
        nasha::relay::sendControlJson(json);
    });
    nasha::display::setBotName(nasha::sync::getIdentity().botName.c_str());

    const std::string ssid      = CONFIG_NASHA_WIFI_SSID;
    const std::string password  = CONFIG_NASHA_WIFI_PASSWORD;
    const std::string relayHost = CONFIG_NASHA_RELAY_HOST;
    const std::string devName   = CONFIG_NASHA_DEVICE_NAME;

    if (nasha::wifi::start(ssid, password) != ESP_OK) {
        ESP_LOGW(TAG, "Starting SoftAP provisioning fallback...");
        nasha::wifi::startSoftAp();
        nasha::display::showWifiSetup("Nasha_Setup_AP", "192.168.4.1");
    }
    // Always start local HTTP provisioning & Animation Studio server (192.168.4.1 or LAN IP)
    nasha::http::startServer();

    if (!nasha::wifi::waitForConnection(25000)) {
        nasha::display::showWifiSetup("Nasha_Setup_AP", "192.168.4.1");
        ESP_LOGW(TAG, "Waiting for Wi-Fi connection (join Nasha_Setup_AP -> 192.168.4.1 to provision)...");
        while (!nasha::wifi::isConnected()) {
            vTaskDelay(pdMS_TO_TICKS(1000));
        }
    }
    nasha::sync::startSntp();
    nasha::udp_audio::start(8888);
    nasha::lbra_audio::start();
    nasha::display::setStatusInfo(true, false, false, nasha::wifi::getIpAddress().c_str());

    std::string deviceId = deriveDefaultDeviceId();
    s_activeDeviceId = deviceId;
    std::string deviceToken;
    // Fast reconnect: reuse saved NVS credentials immediately (~3 s boot).
    // Only request a new pairing code on boot if no credentials exist yet
    // (press GPIO 3 or type 'pair' in serial monitor anytime to re-pair).
    if (!nasha::relay::loadCredentialsFromNvs(deviceId, deviceToken)) {
        auto pairRes = nasha::relay::startPairing(relayHost, deviceId, devName);
        if (pairRes.ok) {
            ESP_LOGI(TAG, ">>> ENTER THIS 6-CHAR CODE IN APP (Nasha v1 Remote Relay): %s <<<", pairRes.pairingCode.c_str());
            nasha::display::showPairingCode(pairRes.pairingCode.c_str(), nasha::wifi::getIpAddress().c_str());
        }
        if (!nasha::relay::loadCredentialsFromNvs(deviceId, deviceToken)) {
            ESP_LOGE(TAG, "Could not load device credentials from NVS");
            return;
        }
    } else {
        ESP_LOGI(TAG, "Loaded saved relay credentials from NVS (fast WSS reconnect; type 'pair' to re-pair)");
    }

    nasha::relay::Callbacks cbs;
    cbs.onConnectionChanged = [](bool connected) {
        if (!connected) s_peerOnline = false;
        nasha::display::setStatusInfo(nasha::wifi::isConnected(), connected, s_peerOnline, nasha::wifi::getIpAddress().c_str());
        ESP_LOGI(TAG, "Relay state -> %s", connected ? "CONNECTED" : "DISCONNECTED");
    };
    cbs.onControlMessage = [](const char* json, size_t len) {
        ESP_LOGI(TAG, "[RX CTRL] %.*s", static_cast<int>(len), json);
        cJSON* doc = cJSON_ParseWithLength(json, len);
        if (!doc) return;
        const cJSON* jType = cJSON_GetObjectItem(doc, "type");
        if (cJSON_IsString(jType)) {
            const char* t = jType->valuestring;
            if (std::strcmp(t, "ready") == 0) {
                bool po = cJSON_IsTrue(cJSON_GetObjectItem(doc, "peerOnline"));
                s_peerOnline = po;
                nasha::display::setStatusInfo(nasha::wifi::isConnected(), true, po, nasha::wifi::getIpAddress().c_str());
                if (po && nasha::wake::getState() == nasha::wake::State::LOCAL_LISTENING) {
                    nasha::display::showMode(nasha::display::Mode::IDLE);
                }
            } else if (std::strcmp(t, "disconnect") == 0) {
                const cJSON* jRole = cJSON_GetObjectItem(doc, "role");
                if (cJSON_IsString(jRole) && std::strcmp(jRole->valuestring, "app") == 0) {
                    s_peerOnline = false;
                    nasha::display::setStatusInfo(nasha::wifi::isConnected(), true, false, nasha::wifi::getIpAddress().c_str());
                }
            } else if (std::strcmp(t, "transcript") == 0) {
                const cJSON* jText = cJSON_GetObjectItem(doc, "text");
                if (cJSON_IsString(jText) && isSleepTranscript(jText->valuestring)) {
                    nasha::wake::requestExitAfterPlayback();
                }
            } else if (std::strcmp(t, "thinking") == 0) {
                nasha::display::showMode(nasha::display::Mode::THINKING);
            } else if (std::strcmp(t, "tts_start") == 0) {
                nasha::audio_out::startUtterance();
                // Keep UNDERSTANDING... until audio actually starts playing (wake_word transitions to SPEAKING)
                if (nasha::audio_out::isPlaying()) {
                    nasha::display::showMode(nasha::display::Mode::SPEAKING);
                }
            } else if (std::strcmp(t, "tts_ready") == 0) {
                const cJSON* jUrl = cJSON_GetObjectItem(doc, "url");
                const cJSON* jSid = cJSON_GetObjectItem(doc, "sessionId");
                const cJSON* jCodec = cJSON_GetObjectItem(doc, "codec");
                if (cJSON_IsString(jUrl) && jUrl->valuestring[0] != '\0') {
                    // Stay on UNDERSTANDING... while downloading the TTS clip; flip to SPEAKING once playback starts
                    nasha::relay::downloadTtsClip(
                        jUrl->valuestring,
                        cJSON_IsString(jSid) ? jSid->valuestring : "",
                        cJSON_IsString(jCodec) ? jCodec->valuestring : ""
                    );
                }
            } else if (std::strcmp(t, "tts_end") == 0) {
                // Keep SPEAKING/TTS active until audio_out drains ring buffer + I2S DMA tail;
                // wake_word will smoothly transition to continuous LISTENING (or IDLE on "bye").
                nasha::audio_out::endUtterance();
            } else if (std::strcmp(t, "cancel") == 0) {
                const cJSON* jSid = cJSON_GetObjectItem(doc, "sessionId");
                const char* activeSid = nasha::wake::getActiveSessionId();
                // Ignore stale cancels from an older session so a new "Nasha" wake isn't killed!
                if (!cJSON_IsString(jSid) || activeSid[0] == '\0' || std::strcmp(jSid->valuestring, activeSid) == 0) {
                    nasha::wake::cancelActiveSession("cloud_cancel");
                    nasha::display::showMode(nasha::display::Mode::IDLE);
                } else {
                    ESP_LOGI(TAG, "Ignoring stale cancel for session=%s (active=%s)", jSid->valuestring, activeSid);
                }
            } else if (std::strcmp(t, "anim_control") == 0) {
                const cJSON* jAct = cJSON_GetObjectItem(doc, "action");
                const cJSON* jNm = cJSON_GetObjectItem(doc, "name");
                if (cJSON_IsString(jAct) && std::strcmp(jAct->valuestring, "set_name") == 0 && cJSON_IsString(jNm)) {
                    nasha::anim::setPendingName(jNm->valuestring);
                } else if (cJSON_IsString(jAct)) {
                    std::string msg;
                    nasha::anim::control(jAct->valuestring, msg);
                } else {
                    nasha::relay::sendControlJson(nasha::anim::buildStatusJson("status"));
                }
            } else if (nasha::hub::handleControlMessage(t, doc)) {
                nasha::display::requestRedraw();
            } else {
                std::string followUp;
                if (nasha::sync::handleControlMessage(t, doc, followUp)) {
                    if (std::strcmp(t, "identity_sync") == 0) {
                        nasha::display::setBotName(nasha::sync::getIdentity().botName.c_str());
                    } else if (std::strcmp(t, "notification_alert") == 0) {
                        const cJSON* jt = cJSON_GetObjectItem(doc, "title");
                        const cJSON* jb = cJSON_GetObjectItem(doc, "body");
                        nasha::display::showNotification(
                            cJSON_IsString(jt) ? jt->valuestring : "ALERT",
                            cJSON_IsString(jb) ? jb->valuestring : ""
                        );
                    } else if (std::strcmp(t, "media_control") == 0) {
                        const cJSON* ja = cJSON_GetObjectItem(doc, "action");
                        const char* act = cJSON_IsString(ja) ? ja->valuestring : "";
                        const cJSON* jTrack = cJSON_GetObjectItem(doc, "track");
                        const cJSON* jArtist = cJSON_GetObjectItem(doc, "artist");
                        const cJSON* jAlbum = cJSON_GetObjectItem(doc, "album");
                        const cJSON* jDur = cJSON_GetObjectItem(doc, "durationSec");
                        const cJSON* jPos = cJSON_GetObjectItem(doc, "positionSec");
                        const cJSON* jArt = cJSON_GetObjectItem(doc, "albumArtB64");
                        const char* trackStr = cJSON_IsString(jTrack) ? jTrack->valuestring : "";
                        const char* artistStr = cJSON_IsString(jArtist) ? jArtist->valuestring : "";
                        const char* albumStr = cJSON_IsString(jAlbum) ? jAlbum->valuestring : "";
                        uint32_t durSec = cJSON_IsNumber(jDur) ? static_cast<uint32_t>(jDur->valuedouble) : 0;
                        uint32_t posSec = cJSON_IsNumber(jPos) ? static_cast<uint32_t>(jPos->valuedouble) : 0;
                        if (std::strcmp(act, "clear") == 0 || std::strcmp(act, "stop") == 0) {
                            nasha::audio_out::cancelAndClear();
                            nasha::display::clearActiveMusic(/*goHome=*/false);
                        } else if (std::strcmp(act, "wake_lbra") == 0) {
                            if (!nasha::udp_audio::getStats().receiving) {
                                nasha::lbra_audio::wakePolling();
                            }
                        } else if (std::strcmp(act, "art") == 0) {
                            if (nasha::display::hasActiveMusic() && cJSON_IsString(jArt) && jArt->valuestring[0] != '\0') {
                                nasha::ui::queueAlbumArtJpegBase64(jArt->valuestring);
                                nasha::display::requestRedraw();
                            }
                        } else if (std::strcmp(act, "pause") == 0) {
                            nasha::display::showNowPlaying(
                                trackStr[0] ? trackStr : nullptr,
                                artistStr[0] ? artistStr : nullptr,
                                albumStr[0] ? albumStr : nullptr,
                                /*paused=*/true,
                                posSec,
                                durSec
                            );
                        } else if (std::strcmp(act, "duck") != 0 && trackStr[0] != '\0') {
                            if (std::strcmp(act, "play") == 0) {
                                auto ws = nasha::wake::getState();
                                if (ws == nasha::wake::State::WAITING_RESPONSE || ws == nasha::wake::State::PLAYING_RESPONSE) {
                                    // Don't reopen follow-up mic into the intro of the song we just launched!
                                    nasha::wake::requestExitAfterPlayback();
                                }
                                if (!nasha::udp_audio::getStats().receiving) {
                                    nasha::lbra_audio::wakePolling();
                                }
                            }
                            nasha::display::showNowPlaying(
                                trackStr,
                                artistStr,
                                albumStr,
                                /*paused=*/false,
                                posSec,
                                durSec
                            );
                        }
                        if (std::strcmp(act, "art") != 0 && cJSON_IsString(jArt) && jArt->valuestring[0] != '\0') {
                            nasha::ui::queueAlbumArtJpegBase64(jArt->valuestring);
                            nasha::display::requestRedraw();
                        }
                    }
                    if (followUp == "send_status") {
                        const char* st = nasha::audio_out::isPlaying()
                            ? "playing"
                            : (nasha::audio_out::isStreaming() ? "streaming" : "idle");
                        nasha::relay::sendControlJson(
                            nasha::sync::buildDeviceStatusJson(s_activeDeviceId, st)
                        );
                    } else if (followUp == "wifi_status") {
                        std::string raw = nasha::wifi::getStatusJson();
                        cJSON* ws = cJSON_Parse(raw.c_str());
                        if (ws) {
                            cJSON_AddStringToObject(ws, "type", "wifi_status");
                            char* out = cJSON_PrintUnformatted(ws);
                            if (out) {
                                nasha::relay::sendControlJson(out);
                                cJSON_free(out);
                            }
                            cJSON_Delete(ws);
                        }
                    } else if (followUp == "reminder_fired_alert") {
                        const cJSON* jt = cJSON_GetObjectItem(doc, "title");
                        const cJSON* jtm = cJSON_GetObjectItem(doc, "time");
                        const cJSON* jPreset = cJSON_GetObjectItem(doc, "tonePreset");
                        const cJSON* jCustom = cJSON_GetObjectItem(doc, "customToneId");
                        const cJSON* jVol = cJSON_GetObjectItem(doc, "volume");
                        startReminderAlarm(
                            cJSON_IsString(jt) ? jt->valuestring : "REMINDER",
                            cJSON_IsString(jtm) ? jtm->valuestring : "",
                            cJSON_IsString(jPreset) ? jPreset->valuestring : nullptr,
                            cJSON_IsString(jCustom) ? jCustom->valuestring : nullptr,
                            cJSON_IsNumber(jVol) ? static_cast<int>(jVol->valuedouble + 0.5) : -1
                        );
                    } else if (followUp == "reboot") {
                        vTaskDelay(pdMS_TO_TICKS(300));
                        esp_restart();
                    }
                }
            }
        }
        cJSON_Delete(doc);
    };
    cbs.onBinaryFrame = [](const uint8_t* data, size_t len) {
        if (nasha::anim::isAnimPacket(data, len)) {
            nasha::anim::handlePacket(data, len, /*fromRelay=*/true);
        } else {
            nasha::audio_out::handleBinaryFrame(data, len);
        }
    };

    nasha::relay::startWebSocket(relayHost, deviceId, deviceToken, cbs);
    // Priority 3 (below nasha_play prio 5) + 8 KB stack for MultiNet6 CTC decoder bursts
    xTaskCreatePinnedToCore(audioPipelineTask, "nasha_aud", 8192, nullptr, 3, nullptr, 1);
    if constexpr (NASHA_ENABLE_TOUCH_PADS) {
        xTaskCreatePinnedToCore(touchInputTask, "nasha_tch", 4096, nullptr, 2, nullptr, 0);
    } else {
        ESP_LOGI(TAG, "Touch pads enabled via nasha_tpol (GPIO 42, 1, 3, 7)");
    }
    xTaskCreatePinnedToCore(heartbeatTask, "nasha_hb", 3584, nullptr, 1, nullptr, 0);
    xTaskCreatePinnedToCore(reminderTickTask, "nasha_rem", 6144, nullptr, 2, nullptr, 0);
    xTaskCreatePinnedToCore(serialConsoleTask, "nasha_cli", 4608, nullptr, 1, nullptr, 0);
    xTaskCreatePinnedToCore([](void*) {
        // 4-pad gesture setup: GPIO 42 (locked Home/Stop outside HOME, gentle Pet on idle HOME)
        // plus GPIO 1, 3, 7 (active only when Settings -> Touch Pads is ON and on HOME).
        static constexpr gpio_num_t kPadPins[4] = {NASHA_HOME_BTN_PIN, NASHA_TOUCH_HAPPY, NASHA_TOUCH_LOOK, NASHA_TOUCH_CRY};
        for (int i = 0; i < 4; ++i) {
            gpio_reset_pin(kPadPins[i]);
            gpio_config_t hc = {};
            hc.pin_bit_mask = (1ULL << kPadPins[i]);
            hc.mode = GPIO_MODE_INPUT;
            hc.pull_up_en = GPIO_PULLUP_DISABLE;
            hc.pull_down_en = GPIO_PULLDOWN_ENABLE;
            gpio_config(&hc);
        }
        ESP_LOGI("nasha_touch", "Pad init levels: GPIO42=%d GPIO1=%d GPIO3=%d GPIO7=%d",
                 gpio_get_level(kPadPins[0]), gpio_get_level(kPadPins[1]),
                 gpio_get_level(kPadPins[2]), gpio_get_level(kPadPins[3]));

        struct PadState {
            bool prevHi = false;
            bool pressOnHome = false;
            bool hardHomeFired = false;
            bool holdFired = false;
            int64_t downMs = 0;
            int64_t pendingTapMs = 0;
            int64_t cooldownUntilMs = 0;
            uint8_t tapCount = 0;
        } pads[4];
        int64_t lastHardHomeMs = 0;

        auto firePadReaction = [](int idx, int kind) {
            // kind: 0 = single tap, 1 = double tap, 2 = long hold (>=1200ms)
            // Pure visual eye expressions (no Tanglish captions).
            using nasha::ui::FaceExpr;
            if (idx == 0) { // GPIO 42 when idle on HOME
                if (kind == 0) {
                    if (nasha::ui::hasActiveReaction() && nasha::ui::getActiveReaction() == FaceExpr::SLEEPING) {
                        nasha::ui::triggerReaction(FaceExpr::HAPPY, 3500, "");
                    } else {
                        nasha::face_studio::petRobot();
                        nasha::ui::triggerReaction(FaceExpr::LOVE, 4500, "", true);
                    }
                } else if (kind == 1) {
                    nasha::ui::triggerReaction(FaceExpr::EXCITED, 4500, "", true);
                } else {
                    nasha::ui::triggerReaction(FaceExpr::SLEEPING, 0, "");
                }
            } else if (idx == 1) { // GPIO 1
                if (kind == 0) {
                    nasha::face_studio::petRobot();
                    nasha::ui::triggerReaction(FaceExpr::LOVE, 5000, "", true);
                } else if (kind == 1) {
                    nasha::ui::triggerReaction(FaceExpr::EXCITED, 4500, "");
                } else {
                    nasha::ui::triggerReaction(FaceExpr::WINK, 4000, "");
                }
            } else if (idx == 2) { // GPIO 3
                if (kind == 0) {
                    nasha::ui::triggerReaction(FaceExpr::SURPRISED, 3000, "");
                } else if (kind == 1) {
                    nasha::ui::triggerReaction(FaceExpr::WINK, 4000, "");
                } else {
                    nasha::ui::triggerReaction(FaceExpr::BLUSH, 4500, "");
                }
            } else if (idx == 3) { // GPIO 7
                if (kind == 0) {
                    nasha::ui::triggerReaction(FaceExpr::CRY, 4500, "");
                } else if (kind == 1) {
                    nasha::ui::triggerReaction(FaceExpr::ANGRY, 5000, "");
                } else {
                    nasha::ui::triggerReaction(FaceExpr::SLEEPING, 0, "");
                }
            }
            ESP_LOGI("nasha_touch", "Pad GPIO %d gesture=%d", static_cast<int>(kPadPins[idx]), kind);
            nasha::display::requestRedraw();
        };

        while (true) {
            int64_t nowMs = esp_timer_get_time() / 1000LL;
            const bool isIdleOnHome =
                (nasha::ui::getScreen() == nasha::ui::Screen::HOME) &&
                !nasha::display::hasActiveMusic() &&
                !nasha::audio_out::isPlaying() &&
                !nasha::display::isReminderShowing() &&
                !s_reminderAlarmActive.load() &&
                (nasha::wake::getState() == nasha::wake::State::LOCAL_LISTENING) &&
                !nasha::display::isVideoActive() &&
                !nasha::display::isAnimationActive() &&
                !nasha::anim::getStatus().playing;

            const bool auxPadsAllowed =
                nasha::ui::areTouchPadsEnabled() &&
                (nasha::ui::getScreen() == nasha::ui::Screen::HOME) &&
                !nasha::display::isReminderShowing() &&
                !s_reminderAlarmActive.load() &&
                !nasha::display::isVideoActive() &&
                !nasha::display::isAnimationActive();

            for (int i = 0; i < 4; ++i) {
                bool hi = (gpio_get_level(kPadPins[i]) == 1);
                auto& p = pads[i];

                // Rising edge
                if (hi && !p.prevHi) {
                    p.downMs = nowMs;
                    p.holdFired = false;
                    p.hardHomeFired = false;
                    p.pressOnHome = (i == 0) ? isIdleOnHome : auxPadsAllowed;
                }

                // While held
                if (hi) {
                    int64_t heldMs = nowMs - p.downMs;
                    if (i == 0 && !p.pressOnHome) {
                        // Locked hard HOME/STOP: zero delay on any sub-screen/music/game/alarm!
                        if (!p.hardHomeFired && heldMs >= 50 && (nowMs - lastHardHomeMs) >= 400) {
                            p.hardHomeFired = true;
                            p.tapCount = 0;
                            p.pendingTapMs = 0;
                            lastHardHomeMs = nowMs;
                            stopReminderAlarm("home_btn");
                            std::string ignoreMsg;
                            nasha::anim::control("stop", ignoreMsg);
                            nasha::display::setAnimationActive(false);
                            nasha::display::setVideoActive(false);
                            nasha::arcade::exitGame();
                            nasha::wake::cancelActiveSession("home_btn");
                            nasha::audio_out::cancelAndClear();
                            nasha::display::pauseActiveMusic();
                            nasha::relay::sendControlJson("{\"type\":\"media_control\",\"action\":\"stop\"}");
                            nasha::ui::goHome();
                            nasha::display::showMode(nasha::display::Mode::IDLE);
                            nasha::display::requestRedraw();
                            ESP_LOGI("nasha_touch", "GPIO 42 HOME pressed -> stopped song on ESP+mobile & returned Home");
                        }
                    } else if (p.pressOnHome && !p.holdFired && heldMs >= 1000 && nowMs >= p.cooldownUntilMs) {
                        p.holdFired = true;
                        p.tapCount = 0;
                        p.pendingTapMs = 0;
                        p.cooldownUntilMs = nowMs + 400;
                        firePadReaction(i, 2);
                    }
                }

                // Falling edge
                if (!hi && p.prevHi) {
                    int64_t heldMs = nowMs - p.downMs;
                    bool allowedNow = (i == 0) ? isIdleOnHome : auxPadsAllowed;
                    if (p.pressOnHome && allowedNow && !p.holdFired && !p.hardHomeFired &&
                        heldMs >= 45 && heldMs < 1000 && nowMs >= p.cooldownUntilMs) {
                        if (p.tapCount == 1 && (nowMs - p.pendingTapMs) <= 450) {
                            p.tapCount = 0;
                            p.pendingTapMs = 0;
                            p.cooldownUntilMs = nowMs + 400;
                            firePadReaction(i, 1);
                        } else {
                            p.tapCount = 1;
                            p.pendingTapMs = nowMs;
                        }
                    } else if (!p.holdFired && !p.hardHomeFired) {
                        ESP_LOGI("nasha_touch", "GPIO %d release ignored: held=%lldms pressOnHome=%d allowed=%d cdLeft=%lldms",
                                 static_cast<int>(kPadPins[i]), static_cast<long long>(heldMs),
                                 p.pressOnHome ? 1 : 0, allowedNow ? 1 : 0,
                                 static_cast<long long>(std::max<int64_t>(0, p.cooldownUntilMs - nowMs)));
                    }
                }

                // Single-tap timeout flush
                if (!hi && p.tapCount == 1 && (nowMs - p.pendingTapMs) > 450) {
                    p.tapCount = 0;
                    p.pendingTapMs = 0;
                    bool allowedNow = (i == 0) ? isIdleOnHome : auxPadsAllowed;
                    if (allowedNow && nowMs >= p.cooldownUntilMs) {
                        p.cooldownUntilMs = nowMs + 400;
                        firePadReaction(i, 0);
                    }
                }

                p.prevHi = hi;
            }

            nasha::touch::Event ev;
            if (nasha::touch::pollEvent(ev)) {
                if (nasha::display::isReminderShowing() || s_reminderAlarmActive.load()) {
                    if (ev.type == nasha::touch::EventType::TAP &&
                        ev.x >= 44 && ev.x <= 276 && ev.y >= 152 && ev.y <= 228) {
                        stopReminderAlarm("tft_stop_btn");
                    }
                    continue;
                }
                switch (ev.type) {
                    case nasha::touch::EventType::TAP:         nasha::ui::handleTap(ev.x, ev.y); break;
                    case nasha::touch::EventType::SWIPE_UP:    nasha::ui::onSwipeUp(); break;
                    case nasha::touch::EventType::SWIPE_DOWN:  nasha::ui::onSwipeDown(); break;
                    case nasha::touch::EventType::SWIPE_LEFT:  nasha::ui::onSwipeLeft(); break;
                    case nasha::touch::EventType::SWIPE_RIGHT: nasha::ui::onSwipeRight(); break;
                    default: break;
                }
                ESP_LOGI("nasha_touch", "evt=%d screen=(%d,%d) raw=(%d,%d)",
                         static_cast<int>(ev.type), ev.x, ev.y, ev.rawX, ev.rawY);
                nasha::display::requestRedraw();
            }
            vTaskDelay(pdMS_TO_TICKS(15));
        }
    }, "nasha_tpol", 4096, nullptr, 2, nullptr, 0);
}
