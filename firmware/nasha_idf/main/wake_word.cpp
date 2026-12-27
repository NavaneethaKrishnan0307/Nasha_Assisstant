#include "wake_word.h"
#include "audio_output.h"
#include "protocol.h"
#include "relay_client.h"
#include "esp_log.h"
#include "esp_mn_iface.h"
#include "esp_mn_models.h"
#include "esp_mn_speech_commands.h"
#include "esp_timer.h"
#include "model_path.h"
#include <cmath>
#include <cstdio>
#include <cstring>

namespace nasha::wake {

static const char* TAG = "nasha_wake";
static Config s_cfg;
static State s_state = State::LOCAL_LISTENING;
static Diagnostics s_diag;
static char s_sessionId[48] = {0};

static int64_t s_cmdStartUs = 0;
static int64_t s_lastVoiceUs = 0;
static int64_t s_lastTriggerUs = 0;
static int64_t s_speechBurstStartUs = 0;
static bool s_inSpeechBurst = false;
static bool s_heardSpeechInCmd = false;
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
    // Higher threshold (0.45) drastically cuts false "NASHA" triggers from TV/room noise
    s_multinet->set_det_threshold(s_mnData, 0.45f);
    esp_mn_commands_alloc(s_multinet, s_mnData);
    esp_mn_commands_clear();
    // Register ONLY the wake word "nasha" (ID 1)
    esp_mn_error_t* err = nullptr;
    esp_mn_commands_add(1, "nasha");
    err = esp_mn_commands_update();
    if (err && err->num > 0) {
        ESP_LOGW(TAG, "MultiNet rejected %d phrase(s) — check pronunciation", err->num);
    }
    s_multinet->clean(s_mnData);
    s_mnAccumCount = 0;
    s_mnReady = true;
    ESP_LOGI(TAG, "ESP-SR MultiNet READY: model=%s chunk=%d phrase='nasha' (100%% local)",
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
    ESP_LOGI(TAG, "Local wake engine ready (SNR=%.1fx, minRMS=%.0f, cooldown=%lums, multinet=%s)",
             s_cfg.snrRatioTrigger, s_cfg.minTriggerRms,
             static_cast<unsigned long>(s_cfg.cooldownMs),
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

void triggerWake(const char* reason) {
    int64_t now = nowMs();
    if (now - (s_lastTriggerUs / 1000LL) < static_cast<int64_t>(s_cfg.cooldownMs)) {
        s_diag.cooldownSuppressedCount = s_diag.cooldownSuppressedCount + 1;
        return;
    }

    // Stop any current playback immediately (barge-in)
    if (nasha::audio_out::isPlaying()) {
        nasha::audio_out::cancelAndClear();
    }

    generateSessionId();
    s_lastTriggerUs = esp_timer_get_time();
    s_cmdStartUs = s_lastTriggerUs;
    s_lastVoiceUs = s_lastTriggerUs;
    s_heardSpeechInCmd = false;
    s_cmdPeakRms = 0.0f;
    s_state = State::CAPTURING_COMMAND;
    s_diag.triggerCount = s_diag.triggerCount + 1;

    ESP_LOGI(TAG, "WAKE TRIGGERED (%s) session=%s floor=%.0f lastRMS=%.0f",
             reason ? reason : "unknown", s_sessionId, s_diag.noiseFloorRms, s_diag.lastSpeechRms);

    nasha::relay::sendControlJson(nasha::protocol::buildControlJson("wake_detected", s_sessionId, "reason", reason));
    nasha::relay::sendControlJson(nasha::protocol::buildControlJson("audio_start", s_sessionId));
    nasha::audio_in::setCloudUploadActive(true, s_sessionId);
}

void cancelActiveSession(const char* reason) {
    if (s_state != State::LOCAL_LISTENING || nasha::audio_out::isPlaying()) {
        nasha::audio_in::setCloudUploadActive(false);
        nasha::audio_out::cancelAndClear();
        if (s_sessionId[0] != '\0') {
            nasha::relay::sendControlJson(nasha::protocol::buildControlJson("cancel", s_sessionId, "reason", reason));
        }
        ESP_LOGI(TAG, "Session cancelled (%s) -> LOCAL_LISTENING", reason ? reason : "cancel");
        s_state = State::LOCAL_LISTENING;
        s_sessionId[0] = '\0';
        s_inSpeechBurst = false;
    }
}

bool processMicFrame(const int16_t* pcm16, size_t samples, const nasha::audio_in::FrameStats& stats) {
    const int64_t tUs = esp_timer_get_time();
    const bool echoActive = nasha::audio_out::isPlaying() || ((tUs - s_lastRefActiveUs) < 350000LL);

    // Track ambient noise floor continuously during local listening when speaker is silent.
    // Never freeze at the initial 350 seed if the real room/mic floor is higher!
    if (s_state == State::LOCAL_LISTENING && !echoActive) {
        static uint32_t s_calibFrames = 0;
        if (s_calibFrames < 50) {
            // Fast 1-second initial calibration at boot
            if (s_calibFrames == 0) s_diag.noiseFloorRms = stats.rms;
            else s_diag.noiseFloorRms = s_diag.noiseFloorRms * 0.85f + stats.rms * 0.15f;
            s_calibFrames++;
            if (s_calibFrames == 50) {
                ESP_LOGI(TAG, "Calibrated ambient noise floor=%.0f RMS", s_diag.noiseFloorRms);
            }
        } else {
            // Slow upward drift + faster downward drift so floor tracks real room level cleanly
            float alpha = (stats.rms < s_diag.noiseFloorRms) ? 0.03f : 0.004f;
            s_diag.noiseFloorRms = s_diag.noiseFloorRms * (1.0f - alpha) + stats.rms * alpha;
        }
        if (s_diag.noiseFloorRms < 120.0f) s_diag.noiseFloorRms = 120.0f;
        if (s_diag.noiseFloorRms > 12000.0f) s_diag.noiseFloorRms = 12000.0f;
    }

    if (s_state == State::PLAYING_RESPONSE) {
        if (!nasha::audio_out::isPlaying()) {
            s_state = State::LOCAL_LISTENING;
            ESP_LOGI(TAG, "Playback complete -> LOCAL_LISTENING");
        }
        return false;
    }

    if (s_state == State::CAPTURING_COMMAND) {
        if (stats.rms > s_cmdPeakRms) s_cmdPeakRms = stats.rms;
        float endThresh = s_diag.noiseFloorRms * 1.65f;
        if (endThresh < 650.0f) endThresh = 650.0f;
        if (stats.rms >= endThresh) {
            s_lastVoiceUs = tUs;
            s_heardSpeechInCmd = true;
        }
        int64_t silenceMs = (tUs - s_lastVoiceUs) / 1000LL;
        int64_t totalMs   = (tUs - s_cmdStartUs) / 1000LL;
        bool timedOutBeforeSpeech = !s_heardSpeechInCmd && (totalMs >= 4500LL);
        bool finishedAfterSpeech  = s_heardSpeechInCmd && (silenceMs >= static_cast<int64_t>(s_cfg.endSilenceMs));
        if (timedOutBeforeSpeech || finishedAfterSpeech || totalMs >= static_cast<int64_t>(s_cfg.maxCommandMs)) {
            nasha::audio_in::setCloudUploadActive(false);
            if (s_heardSpeechInCmd) {
                nasha::relay::sendControlJson(nasha::protocol::buildControlJson("audio_end", s_sessionId));
                ESP_LOGI(TAG, "Command capture done (%lld ms, peakRMS=%.0f, floor=%.0f) -> WAITING_RESPONSE",
                         static_cast<long long>(totalMs), s_cmdPeakRms, s_diag.noiseFloorRms);
                s_state = State::WAITING_RESPONSE;
            } else {
                nasha::relay::sendControlJson(nasha::protocol::buildControlJson("cancel", s_sessionId, "reason", "no_speech"));
                ESP_LOGW(TAG, "No speech heard (peakRMS=%.0f, floor=%.0f) -> LOCAL_LISTENING",
                         s_cmdPeakRms, s_diag.noiseFloorRms);
                s_state = State::LOCAL_LISTENING;
            }
        }
        return false;
    }

    if (s_state == State::WAITING_RESPONSE) {
        if (nasha::audio_out::isPlaying()) {
            s_state = State::PLAYING_RESPONSE;
        } else if ((tUs - s_cmdStartUs) / 1000LL > 25000LL) {
            // Timeout fallback so device never stays stuck waiting
            s_state = State::LOCAL_LISTENING;
            ESP_LOGW(TAG, "Response timeout -> LOCAL_LISTENING");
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
                if (mnState == ESP_MN_STATE_DETECTED) {
                    esp_mn_results_t* res = s_multinet->get_results(s_mnData);
                    int cmdId = (res && res->num > 0) ? res->command_id[0] : 0;
                    float prob = (res && res->num > 0) ? res->prob[0] : 0.0f;
                    ESP_LOGI(TAG, "MultiNet DETECTED cmd=%d prob=%.2f text='%s'",
                             cmdId, prob, (res ? res->string : ""));
                    s_multinet->clean(s_mnData);
                    if (cmdId == 1) {
                        triggerWake("multinet_nasha");
                        return true;
                    }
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

State getState() { return s_state; }
Diagnostics getDiagnostics() { return s_diag; }
const char* getActiveSessionId() { return s_sessionId; }
void setConfig(const Config& cfg) { s_cfg = cfg; }
Config getConfig() { return s_cfg; }

}  // namespace nasha::wake
