#include "wake_word.h"
#include "audio_output.h"
#include "display_ili9341.h"
#include "protocol.h"
#include "relay_client.h"
#include "esp_log.h"
#include "esp_mn_iface.h"
#include "esp_mn_models.h"
#include "esp_mn_speech_commands.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "model_path.h"
#include <cmath>
#include <cstdio>
#include <cstring>

namespace nasha::wake {

static const char* TAG = "nasha_wake";
static constexpr int64_t kPostTtsSettleMs = 220;

static Config s_cfg;
static State s_state = State::LOCAL_LISTENING;
static Diagnostics s_diag;
static char s_sessionId[48] = {0};

static int64_t s_cmdStartUs = 0;
static int64_t s_lastVoiceUs = 0;
static int64_t s_lastTriggerUs = 0;
static int64_t s_waitStartUs = 0;
static int64_t s_ttsDoneUs = 0;
static int64_t s_speechBurstStartUs = 0;
static bool s_inSpeechBurst = false;
static bool s_heardSpeechInCmd = false;
static bool s_isFollowUp = false;
static bool s_exitAfterPlayback = false;
static uint32_t s_followUpTurnStreak = 0;
static float s_cmdPeakRms = 0.0f;
static volatile float s_refRms = 0.0f;
static volatile int64_t s_lastRefActiveUs = 0;

// ESP-SR MultiNet 6 English local wake-word ("nasha")
static srmodel_list_t* s_models = nullptr;
static esp_mn_iface_t* s_multinet = nullptr;
static model_iface_data_t* s_mnData = nullptr;
static int s_mnChunkSize = 0;
static int16_t s_mnAccumBuf[1024];
static int s_mnAccumCount = 0;
static bool s_mnReady = false;
static float s_mnDetThreshold = 0.30f;
static int64_t s_lastLoudVoiceUs = 0;
static float s_recentPeakRms = 0.0f;
static uint32_t s_loudRunFrames = 0;
static uint32_t s_quietRejectedCount = 0;
static OfflineCommandCallback s_offlineCmdCb = nullptr;
static int64_t s_lastOfflineCmdMs = 0;

static const char* offlinePhraseForId(int cmdId) {
    switch (cmdId) {
        case 101: return "good morning";
        case 102: return "good night";
        case 103: return "tell a story";
        case 104: return "love you";
        case 105: return "sleep mode";
        case 106: return "open garden";
        case 107: return "open games";
        case 108: return "volume up";
        case 109: return "volume down";
        case 110: return "mute speaker";
        case 111: return "unmute speaker";
        case 112: return "go home";
        default:  return nullptr;
    }
}

static void initMultiNetNasha() {
    s_models = esp_srmodel_init("model");
    if (!s_models) {
        ESP_LOGW(TAG, "No ESP-SR 'model' partition found — touch wake only");
        return;
    }
    char* mnName = esp_srmodel_filter(s_models, ESP_MN_PREFIX, ESP_MN_ENGLISH);
    if (!mnName) {
        ESP_LOGW(TAG, "No English MultiNet model in 'model' partition — touch wake only");
        return;
    }
    s_multinet = esp_mn_handle_from_name(mnName);
    if (!s_multinet) {
        ESP_LOGW(TAG, "esp_mn_handle_from_name failed for %s", mnName);
        return;
    }
    s_mnData = s_multinet->create(mnName, 6000);
    if (!s_mnData) {
        ESP_LOGW(TAG, "MultiNet create() failed for %s", mnName);
        return;
    }
    s_mnChunkSize = s_multinet->get_samp_chunksize(s_mnData);
    if (s_mnChunkSize <= 0 || s_mnChunkSize > 1024) {
        ESP_LOGW(TAG, "Unexpected MultiNet chunksize: %d", s_mnChunkSize);
        return;
    }
    // Balanced threshold (0.30) + 100 ms sustained speech-energy gate blocks noise/clicks while catching "Nasha"
    s_multinet->set_det_threshold(s_mnData, s_mnDetThreshold);
    esp_mn_commands_alloc(s_multinet, s_mnData);
    esp_mn_commands_clear();
    // Register wake phrases for Nasha (IDs 1..8 all wake the assistant)
    esp_mn_error_t* err = nullptr;
    esp_mn_commands_add(1, "nasha");
    esp_mn_commands_add(2, "hey nasha");
    esp_mn_commands_add(3, "hi nasha");
    esp_mn_commands_add(4, "hello nasha");
    esp_mn_commands_add(5, "okay nasha");
    esp_mn_commands_add(6, "ok nasha");
    esp_mn_commands_add(7, "yo nasha");
    esp_mn_commands_add(8, "wake up nasha");
    // Offline local commands (IDs 101..112 -> multi-syllable to prevent ambient false triggers)
    esp_mn_commands_add(101, "good morning nasha");
    esp_mn_commands_add(102, "good night nasha");
    esp_mn_commands_add(103, "tell me a story");
    esp_mn_commands_add(104, "i love you nasha");
    esp_mn_commands_add(105, "go to sleep nasha");
    esp_mn_commands_add(106, "open the garden");
    esp_mn_commands_add(107, "open arcade games");
    esp_mn_commands_add(108, "volume up please");
    esp_mn_commands_add(109, "volume down please");
    esp_mn_commands_add(110, "mute the speaker");
    esp_mn_commands_add(111, "unmute the speaker");
    esp_mn_commands_add(112, "go back home");
    err = esp_mn_commands_update();
    if (err && err->num > 0) {
        ESP_LOGW(TAG, "MultiNet rejected %d phrase(s) — check pronunciation", err->num);
    }
    s_multinet->clean(s_mnData);
    s_mnAccumCount = 0;
    s_mnReady = true;
    ESP_LOGI(TAG, "ESP-SR MultiNet READY: model=%s chunk=%d phrases='nasha + 7 wake + 12 offline' (100%% local)",
             mnName, s_mnChunkSize);
}

static inline int64_t nowMs() {
    return esp_timer_get_time() / 1000LL;
}

static void generateSessionId() {
    snprintf(s_sessionId, sizeof(s_sessionId), "nasha-%lld", static_cast<long long>(nowMs()));
}

static float computeZcr(const int16_t* pcm, size_t n) {
    if (!pcm || n < 2) return 0.0f;
    size_t crossings = 0;
    for (size_t i = 1; i < n; ++i) {
        if ((pcm[i] >= 0 && pcm[i - 1] < 0) || (pcm[i] < 0 && pcm[i - 1] >= 0)) {
            ++crossings;
        }
    }
    return static_cast<float>(crossings) / static_cast<float>(n - 1);
}

esp_err_t init(const Config& cfg) {
    s_cfg = cfg;
    s_state = State::LOCAL_LISTENING;
    s_diag = Diagnostics{};
    s_diag.noiseFloorRms = 350.0f;
    nasha::audio_out::setReferenceCallback(onSpeakerReference);
    initMultiNetNasha();
    ESP_LOGI(TAG, "Local wake engine ready (SNR=%.1fx, minRMS=%.0f, cooldown=%lums, cont=%s, multinet=%s)",
             s_cfg.snrRatioTrigger, s_cfg.minTriggerRms,
             static_cast<unsigned long>(s_cfg.cooldownMs),
             s_cfg.continuousListening ? "ON" : "OFF",
             s_mnReady ? "ON ('nasha')" : "OFF");
    return ESP_OK;
}

void onSpeakerReference(const int16_t* pcm16, size_t samples, uint32_t) {
    if (!pcm16 || samples == 0) return;
    double sumSq = 0.0;
    for (size_t i = 0; i < samples; ++i) {
        double v = static_cast<double>(pcm16[i]);
        sumSq += v * v;
    }
    float rms = std::sqrt(static_cast<float>(sumSq / static_cast<double>(samples)));
    s_refRms = s_refRms * 0.5f + rms * 0.5f;
    s_diag.lastRefRms = s_refRms;
    if (rms >= s_cfg.echoRefSuppressRms) {
        s_lastRefActiveUs = esp_timer_get_time();
    }
}

static void startCaptureSession(const char* reason, bool isFollowUp) {
    generateSessionId();
    const int64_t tUs = esp_timer_get_time();
    s_lastTriggerUs = tUs;
    s_cmdStartUs = tUs;
    s_lastVoiceUs = tUs;
    s_ttsDoneUs = 0;
    s_heardSpeechInCmd = false;
    s_isFollowUp = isFollowUp;
    s_exitAfterPlayback = false;
    s_cmdPeakRms = 0.0f;
    s_mnAccumCount = 0;
    s_state = State::CAPTURING_COMMAND;

    if (isFollowUp) {
        s_followUpTurnStreak++;
        s_diag.followUpCount = s_diag.followUpCount + 1;
        ESP_LOGI(TAG, "FOLLOW-UP LISTENING (%s, turn=%lu/%lu) session=%s floor=%.0f",
                 reason ? reason : "continuous",
                 static_cast<unsigned long>(s_followUpTurnStreak),
                 static_cast<unsigned long>(s_cfg.maxFollowUpTurns),
                 s_sessionId, s_diag.noiseFloorRms);
    } else {
        s_followUpTurnStreak = 0;
        s_diag.triggerCount = s_diag.triggerCount + 1;
        ESP_LOGI(TAG, "WAKE TRIGGERED (%s) session=%s floor=%.0f lastRMS=%.0f",
                 reason ? reason : "unknown", s_sessionId, s_diag.noiseFloorRms, s_diag.lastSpeechRms);
    }

    // Play crisp listening chime (echo automatically excluded from STT buffer in audio_input.cpp)
    nasha::audio_out::playWakeChime();
    nasha::display::showMode(nasha::display::Mode::LISTENING);

    if (!isFollowUp) {
        nasha::relay::sendControlJson(nasha::protocol::buildControlJson("wake_detected", s_sessionId, "reason", reason));
    }
    nasha::relay::sendControlJson(nasha::protocol::buildControlJson("audio_start", s_sessionId));
    // Include 400 ms pre-roll ONLY on wake trigger (not follow-up after TTS so zero echo tail leaks in!)
    nasha::audio_in::setCloudUploadActive(true, s_sessionId, /*includePreRoll=*/!isFollowUp, false);
}

void triggerWake(const char* reason) {
    int64_t now = nowMs();
    if (now - (s_lastTriggerUs / 1000LL) < static_cast<int64_t>(s_cfg.cooldownMs)) {
        s_diag.cooldownSuppressedCount = s_diag.cooldownSuppressedCount + 1;
        return;
    }

    // Stop any current playback immediately (barge-in)
    if (nasha::audio_out::isTtsBusy() || nasha::audio_out::isPlaying()) {
        nasha::audio_out::cancelAndClear();
    }

    startCaptureSession(reason, /*isFollowUp=*/false);
}

void cancelActiveSession(const char* reason) {
    if (s_state != State::LOCAL_LISTENING || nasha::audio_out::isTtsBusy() || nasha::audio_out::isPlaying()) {
        nasha::audio_in::setCloudUploadActive(false, nullptr, false, /*sendAudioEnd=*/false);
        nasha::audio_out::cancelAndClear();
        if (s_sessionId[0] != '\0') {
            nasha::relay::sendControlJson(nasha::protocol::buildControlJson("cancel", s_sessionId, "reason", reason));
        }
        ESP_LOGI(TAG, "Session cancelled (%s) -> LOCAL_LISTENING", reason ? reason : "cancel");
        s_state = State::LOCAL_LISTENING;
        s_sessionId[0] = '\0';
        s_inSpeechBurst = false;
        s_loudRunFrames = 0;
        s_lastLoudVoiceUs = 0;
        s_isFollowUp = false;
        s_exitAfterPlayback = false;
        s_followUpTurnStreak = 0;
        s_ttsDoneUs = 0;
        s_mnAccumCount = 0;
    }
}

void requestExitAfterPlayback() {
    s_exitAfterPlayback = true;
    ESP_LOGI(TAG, "Exit requested -> will return to IDLE standby after current reply");
}

void setContinuousListening(bool enabled) {
    s_cfg.continuousListening = enabled;
    ESP_LOGI(TAG, "Continuous listening -> %s", enabled ? "ON" : "OFF");
}

bool isContinuousListening() {
    return s_cfg.continuousListening;
}

void setDetThreshold(float thr) {
    if (thr < 0.05f) thr = 0.05f;
    if (thr > 0.95f) thr = 0.95f;
    s_mnDetThreshold = thr;
    if (s_multinet && s_mnData) {
        s_multinet->set_det_threshold(s_mnData, s_mnDetThreshold);
    }
    ESP_LOGI(TAG, "MultiNet det_threshold -> %.2f (lower = more sensitive)", s_mnDetThreshold);
}

float getDetThreshold() {
    return s_mnDetThreshold;
}

void setMinWakeRms(float rms) {
    if (rms < 100.0f) rms = 100.0f;
    if (rms > 10000.0f) rms = 10000.0f;
    s_cfg.minTriggerRms = rms;
    ESP_LOGI(TAG, "Wake min speech RMS gate -> %.0f", s_cfg.minTriggerRms);
}

float getMinWakeRms() {
    return s_cfg.minTriggerRms;
}

bool processMicFrame(const int16_t* pcm16, size_t samples, const nasha::audio_in::FrameStats& stats) {
    const int64_t tUs = esp_timer_get_time();
    const bool chimeActive = nasha::audio_out::isChimePlaying();
    const bool ttsBusy = nasha::audio_out::isTtsBusy();
    const bool echoActive = ttsBusy || nasha::audio_out::isPlaying() || chimeActive ||
                            ((tUs - s_lastRefActiveUs) < 250000LL);

    // Track ambient noise floor continuously during local listening when speaker is silent.
    if (s_state == State::LOCAL_LISTENING && !echoActive) {
        static uint32_t s_calibFrames = 0;
        if (s_calibFrames < 50) {
            if (s_calibFrames == 0) s_diag.noiseFloorRms = stats.rms;
            else s_diag.noiseFloorRms = s_diag.noiseFloorRms * 0.85f + stats.rms * 0.15f;
            s_calibFrames++;
            if (s_calibFrames == 50) {
                ESP_LOGI(TAG, "Calibrated ambient noise floor=%.0f RMS", s_diag.noiseFloorRms);
            }
        } else {
            float alpha = (stats.rms < s_diag.noiseFloorRms) ? 0.03f : 0.004f;
            s_diag.noiseFloorRms = s_diag.noiseFloorRms * (1.0f - alpha) + stats.rms * alpha;
        }
        if (s_diag.noiseFloorRms < 100.0f) s_diag.noiseFloorRms = 100.0f;
        if (s_diag.noiseFloorRms > 12000.0f) s_diag.noiseFloorRms = 12000.0f;
    }

    if (s_state == State::PLAYING_RESPONSE) {
        if (ttsBusy || nasha::audio_out::isPlaying()) {
            s_ttsDoneUs = 0;
            return false;
        }
        if (s_ttsDoneUs == 0) {
            s_ttsDoneUs = tUs;
            return false;
        }
        // Brief settle period after speaker DMA tail finishes so echo dies down cleanly
        if ((tUs - s_ttsDoneUs) / 1000LL < kPostTtsSettleMs) {
            return false;
        }
        s_ttsDoneUs = 0;
        const bool underCap = (s_cfg.maxFollowUpTurns == 0) || (s_followUpTurnStreak < s_cfg.maxFollowUpTurns);
        if (s_cfg.continuousListening && !s_exitAfterPlayback && underCap && nasha::relay::isConnected()) {
            startCaptureSession("continuous_followup", /*isFollowUp=*/true);
            return false;
        }
        const char* doneReason = s_exitAfterPlayback ? "exit_phrase"
                               : (!underCap ? "max_followup_turns" : "standby");
        ESP_LOGI(TAG, "Playback complete (%s) -> LOCAL_LISTENING (IDLE standby)", doneReason);
        if (s_exitAfterPlayback || !underCap) {
            nasha::audio_out::playExitChime();
        }
        s_exitAfterPlayback = false;
        s_isFollowUp = false;
        s_followUpTurnStreak = 0;
        s_sessionId[0] = '\0';
        s_mnAccumCount = 0;
        s_state = State::LOCAL_LISTENING;
        nasha::display::showMode(nasha::display::Mode::IDLE);
        return false;
    }

    if (s_state == State::CAPTURING_COMMAND) {
        // Don't let the crisp wake beep trigger VAD or consume the pre-speech timeout
        if (chimeActive) {
            s_lastVoiceUs = tUs;
            return false;
        }

        if (stats.rms > s_cmdPeakRms) s_cmdPeakRms = stats.rms;
        float endThresh = s_diag.noiseFloorRms * 1.55f;
        if (endThresh < 520.0f) endThresh = 520.0f;
        if (stats.rms >= endThresh) {
            s_lastVoiceUs = tUs;
            s_heardSpeechInCmd = true;
        }
        int64_t silenceMs = (tUs - s_lastVoiceUs) / 1000LL;
        int64_t totalMs   = (tUs - s_cmdStartUs) / 1000LL;
        int64_t waitBeforeSpeechMs = s_isFollowUp ? static_cast<int64_t>(s_cfg.followUpTimeoutMs) : 6000LL;
        bool timedOutBeforeSpeech = !s_heardSpeechInCmd && (totalMs >= waitBeforeSpeechMs);
        bool finishedAfterSpeech  = s_heardSpeechInCmd && (silenceMs >= static_cast<int64_t>(s_cfg.endSilenceMs));
        if (timedOutBeforeSpeech || finishedAfterSpeech || totalMs >= static_cast<int64_t>(s_cfg.maxCommandMs)) {
            if (s_heardSpeechInCmd) {
                // Async upload task sends ALL PCM frames + "audio_end" AFTER finishing (zero DMA stall!)
                nasha::audio_in::setCloudUploadActive(false, nullptr, false, /*sendAudioEnd=*/true);
                s_waitStartUs = tUs;
                s_state = State::WAITING_RESPONSE;
                nasha::display::showMode(nasha::display::Mode::THINKING);
                ESP_LOGI(TAG, "Command capture done (%lld ms, peakRMS=%.0f, floor=%.0f, followUp=%d) -> WAITING_RESPONSE",
                         static_cast<long long>(totalMs), s_cmdPeakRms, s_diag.noiseFloorRms, s_isFollowUp ? 1 : 0);
            } else {
                nasha::audio_in::setCloudUploadActive(false, nullptr, false, /*sendAudioEnd=*/false);
                const char* cancelReason = s_isFollowUp ? "followup_timeout" : "no_speech";
                nasha::relay::sendControlJson(nasha::protocol::buildControlJson("cancel", s_sessionId, "reason", cancelReason));
                ESP_LOGI(TAG, "Listening ended (%s, peakRMS=%.0f, floor=%.0f) -> LOCAL_LISTENING",
                         cancelReason, s_cmdPeakRms, s_diag.noiseFloorRms);
                if (s_isFollowUp) {
                    nasha::audio_out::playExitChime();
                }
                s_state = State::LOCAL_LISTENING;
                s_isFollowUp = false;
                s_exitAfterPlayback = false;
                s_followUpTurnStreak = 0;
                s_sessionId[0] = '\0';
                s_mnAccumCount = 0;
                nasha::display::showMode(nasha::display::Mode::IDLE);
            }
        }
        return false;
    }

    if (s_state == State::WAITING_RESPONSE) {
        if (ttsBusy || nasha::audio_out::isPlaying()) {
            s_ttsDoneUs = 0;
            s_state = State::PLAYING_RESPONSE;
            nasha::display::showMode(nasha::display::Mode::SPEAKING);
        } else if (nasha::audio_in::isUploadInProgress()) {
            // Keep timeout anchored until the async upload finishes sending audio_end
            s_waitStartUs = tUs;
        } else if ((tUs - s_waitStartUs) / 1000LL > 60000LL) {
            // Generous 60 s timeout for Whisper STT + LLM + cold Kokoro TTS replies
            s_state = State::LOCAL_LISTENING;
            s_isFollowUp = false;
            s_exitAfterPlayback = false;
            s_followUpTurnStreak = 0;
            s_sessionId[0] = '\0';
            s_mnAccumCount = 0;
            nasha::display::showMode(nasha::display::Mode::IDLE);
            ESP_LOGW(TAG, "Response timeout (60s) -> LOCAL_LISTENING");
        }
        return false;
    }

    // LOCAL_LISTENING: reject self-echo while Nasha speaks
    if (echoActive) {
        s_diag.echoSuppressedCount = s_diag.echoSuppressedCount + 1;
        s_inSpeechBurst = false;
        s_mnAccumCount = 0;
        return false;
    }

    // Track sustained post-NS voice energy (>= minSpeechMs, default 100 ms / 5 frames)
    // so faint room noise, taps, coughs, and clicks can NEVER unlock MultiNet "NASHA".
    const float wakeGate = std::fmax(s_diag.noiseFloorRms * s_cfg.snrRatioTrigger, s_cfg.minTriggerRms);
    const uint32_t needFrames = (s_cfg.minSpeechMs + 19U) / 20U; // 20 ms per frame
    if (s_state == State::LOCAL_LISTENING && !echoActive) {
        if (stats.rms >= wakeGate && stats.rms <= s_cfg.maxTriggerRms) {
            s_loudRunFrames++;
            if (stats.rms > s_recentPeakRms) s_recentPeakRms = stats.rms;
            if (s_loudRunFrames >= needFrames) {
                s_lastLoudVoiceUs = tUs;
                s_diag.lastSpeechRms = stats.rms;
            }
        } else {
            s_loudRunFrames = 0;
            if ((tUs - s_lastLoudVoiceUs) > 900000LL) {
                s_recentPeakRms = stats.rms;
            }
        }
    }

    // 1. Primary: ESP-SR MultiNet 6 local wake-word ("nasha")
    if (s_mnReady && s_multinet && s_mnData && pcm16 && samples > 0) {
        size_t pos = 0;
        while (pos < samples) {
            int need = s_mnChunkSize - s_mnAccumCount;
            int avail = static_cast<int>(samples - pos);
            int take = (avail < need) ? avail : need;
            std::memcpy(s_mnAccumBuf + s_mnAccumCount, pcm16 + pos, static_cast<size_t>(take) * sizeof(int16_t));
            s_mnAccumCount += take;
            pos += static_cast<size_t>(take);

            if (s_mnAccumCount >= s_mnChunkSize) {
                s_mnAccumCount = 0;
                esp_mn_state_t mnState = s_multinet->detect(s_mnData, s_mnAccumBuf);
                // Yield briefly so IDLE1 resets task_wdt and audio/network tasks stay responsive
                vTaskDelay(pdMS_TO_TICKS(2));
                if (mnState == ESP_MN_STATE_DETECTED) {
                    esp_mn_results_t* res = s_multinet->get_results(s_mnData);
                    int cmdId = (res && res->num > 0) ? res->command_id[0] : 0;
                    float prob = (res && res->num > 0) ? res->prob[0] : 0.0f;
                    const bool hadSpeechEnergy = (s_lastLoudVoiceUs > 0 && (tUs - s_lastLoudVoiceUs) <= 900000LL);
                    s_multinet->clean(s_mnData);
                    if (cmdId >= 1 && cmdId <= 8 && hadSpeechEnergy) {
                        ESP_LOGI(TAG, "MultiNet ACCEPTED cmd=%d prob=%.2f peakRMS=%.0f gate=%.0f text='%s'",
                                 cmdId, prob, s_recentPeakRms, wakeGate, (res ? res->string : ""));
                        s_lastLoudVoiceUs = 0;
                        s_loudRunFrames = 0;
                        s_recentPeakRms = 0.0f;
                        triggerWake("multinet_nasha");
                        return true;
                    }
                    if (cmdId >= 101 && cmdId <= 112 && hadSpeechEnergy && prob >= 0.62f) {
                        int64_t nowMsVal = tUs / 1000LL;
                        const char* phrase = offlinePhraseForId(cmdId);
                        if (phrase && s_offlineCmdCb && (nowMsVal - s_lastOfflineCmdMs) >= static_cast<int64_t>(s_cfg.cooldownMs)) {
                            s_lastOfflineCmdMs = nowMsVal;
                            s_lastLoudVoiceUs = 0;
                            s_loudRunFrames = 0;
                            s_recentPeakRms = 0.0f;
                            ESP_LOGI(TAG, "MultiNet OFFLINE cmd=%d prob=%.2f phrase='%s'", cmdId, prob, phrase);
                            s_offlineCmdCb(phrase);
                            return false;
                        }
                    }
                    s_quietRejectedCount++;
                    ESP_LOGI(TAG, "MultiNet IGNORED (cmd=%d prob=%.2f, noise/transient: peakRMS=%.0f gate=%.0f, rej=%lu)",
                             cmdId, prob, s_recentPeakRms, wakeGate,
                             static_cast<unsigned long>(s_quietRejectedCount));
                } else if (mnState == ESP_MN_STATE_TIMEOUT) {
                    s_multinet->clean(s_mnData);
                }
            }
        }
        return false;
    }

    // 2. Optional fallback VAD-assisted wake trigger
    if (!s_cfg.autoTriggerOnVad) return false;

    float triggerThresh = s_diag.noiseFloorRms * s_cfg.snrRatioTrigger;
    if (triggerThresh < s_cfg.minTriggerRms) triggerThresh = s_cfg.minTriggerRms;
    float zcr = computeZcr(pcm16, samples);
    // Human speech typically stays in 0.02..0.38 ZCR (rejects DC bumps & sharp hiss)
    bool speechShape = (stats.rms >= triggerThresh && stats.rms <= s_cfg.maxTriggerRms && zcr >= 0.02f && zcr <= 0.38f);

    if (speechShape) {
        s_diag.lastSpeechRms = stats.rms;
        if (!s_inSpeechBurst) {
            s_inSpeechBurst = true;
            s_speechBurstStartUs = tUs;
        } else if ((tUs - s_speechBurstStartUs) / 1000LL >= static_cast<int64_t>(s_cfg.minSpeechMs)) {
            s_inSpeechBurst = false;
            triggerWake("local_vad");
            return true;
        }
    } else {
        s_inSpeechBurst = false;
    }
    return false;
}

void resetDetector() {
    s_mnAccumCount = 0;
    s_loudRunFrames = 0;
    s_lastLoudVoiceUs = 0;
    s_recentPeakRms = 0.0f;
    s_inSpeechBurst = false;
    s_speechBurstStartUs = 0;
    if (s_mnReady && s_multinet && s_mnData) {
        s_multinet->clean(s_mnData);
    }
}

void setOfflineCommandCallback(OfflineCommandCallback cb) { s_offlineCmdCb = cb; }

State getState() { return s_state; }
Diagnostics getDiagnostics() { return s_diag; }
const char* getActiveSessionId() { return s_sessionId; }
void setConfig(const Config& cfg) { s_cfg = cfg; }
Config getConfig() { return s_cfg; }

}  // namespace nasha::wake
