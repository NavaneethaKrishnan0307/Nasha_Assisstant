// =====================================================================
// Nasha Robot - Speak-Only Cloud TTS Test (Kokoro-82M -> MAX98357A)
// Tests ONLY: Wi-Fi -> Cloudflare Worker (/tts) -> 16kHz PCM -> Speaker
// No mic, no VAD, no wake word, no STT.
//
// Hardware: ESP32-S3 N16R8
//   TFT (ILI9341 320x240, MADCTL=0x48): CS=10, RST=8, DC=9, MOSI=11, SCK=12, MISO=13
//   Shared SPI CS deselected HIGH:      T_CS=14, SD_CS=15
//   MAX98357A Amp (16kHz 16-bit mono):  LRC=16, BCLK=17, DIN=18
// Core: ESP32 Arduino Core 3.x (<ESP_I2S.h>)
// Libraries: Adafruit GFX Library, Adafruit ILI9341, ArduinoJson (>= 7.0)
// =====================================================================

#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <Preferences.h>
#include <ArduinoJson.h>
#include <SPI.h>
#include <Adafruit_GFX.h>
#include <Adafruit_ILI9341.h>
#include <ESP_I2S.h>
#include <esp_system.h>
#include <esp_mac.h>
#include <math.h>

// -------- Your 2.4 GHz Wi-Fi Credentials --------
const char* WIFI_SSID     = "YOUR_WIFI_SSID";
const char* WIFI_PASSWORD = "YOUR_WIFI_PASSWORD";

// -------- Existing Cloudflare Worker Endpoint --------
const char* WORKER_BASE   = "https://nasha-ai.navaneethakrishnan0307.workers.dev";
const char* VOICE_ID      = "kokoro_af_heart";

// -------- Verified Hardware Pins --------
#define TFT_CS    10
#define TFT_RST   8
#define TFT_DC    9
#define TFT_MOSI  11
#define TFT_SCK   12
#define TFT_MISO  13
#define T_CS      14
#define SD_CS     15

#define AMP_LRC   16
#define AMP_BCLK  17
#define AMP_DIN   18

static const uint32_t SAMPLE_RATE = 16000;
static const size_t   CHUNK_SAMPLES = 512;
static float speakerVolume = 1.00f; // 100%

static const int SCREEN_W = 320;
static const int SCREEN_H = 240;
static const uint16_t COL_BG    = 0x0000;
static const uint16_t COL_CYAN  = 0x07FF;
static const uint16_t COL_GREEN = 0x07E0;
static const uint16_t COL_THINK = 0xFD20;
static const uint16_t COL_RED   = 0xF800;
static const uint16_t COL_MUTED = 0x4208;
static const uint16_t COL_WHITE = 0xFFFF;

// Exact verified ISRG Root X1 CA cert
static const char* CLOUDFLARE_ROOT_CA =
"-----BEGIN CERTIFICATE-----\n"
"MIIFazCCA1OgAwIBAgIRAIIQz7DSQONZRGPgu2OCiwAwDQYJKoZIhvcNAQELBQAw\n"
"TzELMAkGA1UEBhMCVVMxKTAnBgNVBAoTIEludGVybmV0IFNlY3VyaXR5IFJlc2Vh\n"
"cmNoIEdyb3VwMRUwEwYDVQQDEwxJU1JHIFJvb3QgWDEwHhcNMTUwNjA0MTEwNDM4\n"
"WhcNMzUwNjA0MTEwNDM4WjBPMQswCQYDVQQGEwJVUzEpMCcGA1UEChMgSW50ZXJu\n"
"ZXQgU2VjdXJpdHkgUmVzZWFyY2ggR3JvdXAxFTATBgNVBAMTDElTUkcgUm9vdCBY\n"
"MTCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBAK3oJHP0FDfzm54rVygc\n"
"h77ct984kIxuPOZXoHj3dcKi/vVqbvYATyjb3miGbESTtrFj/RQSa78f0uoxmyF+\n"
"0TM8ukj13Xnfs7j/EvEhmkvBioZxaUpmZmyPfjxwv60pIgbz5MDmgK7iS4+3mX6U\n"
"A5/TR5d8mUgjU+g4rk8Kb4Mu0UlXjIB0ttov0DiNewNwIRt18jA8+o+u3dpjq+sW\n"
"T8KOEUt+zwvo/7V3LvSye0rgTBIlDHCNAymg4VMk7BPZ7hm/ELNKjD+Jo2FR3qyH\n"
"B5T0Y3HsLuJvW5iB4YlcNHlsdu87kGJ55tukmi8mxdAQ4Q7e2RCOFvu396j3x+UC\n"
"B5iPNgiV5+I3lg02dZ77DnKxHZu8A/lJBdiB3QW0KtZB6awBdpUKD9jf1b0SHzUv\n"
"KBds0pjBqAlkd25HN7rOrFleaJ1/ctaJxQZBKT5ZPt0m9STJEadao0xAH0ahmbWn\n"
"OlFuhjuefXKnEgV4We0+UXgVCwOPjdAvBbI+e0ocS3MFEvzG6uBQE3xDk3SzynTn\n"
"jh8BCNAw1FtxNrQHusEwMFxIt4I7mKZ9YIqioymCzLq9gwQbooMDQaHWBfEbwrbw\n"
"qHyGO0aoSCqI3Haadr8faqU9GY/rOPNk3sgrDQoo//fb4hVC1CLQJ13hef4Y53CI\n"
"rU7m2Ys6xt0nUW7/vGT1M0NPAgMBAAGjQjBAMA4GA1UdDwEB/wQEAwIBBjAPBgNV\n"
"HRMBAf8EBTADAQH/MB0GA1UdDgQWBBR5tFnme7bl5AFzgAiIyBpY9umbbjANBgkq\n"
"hkiG9w0BAQsFAAOCAgEAVR9YqbyyqFDQDLHYGmkgJykIrGF1XIpu+ILlaS/V9lZL\n"
"ubhzEFnTIZd+50xx+7LSYK05qAvqFyFWhfFQDlnrzuBZ6brJFe+GnY+EgPbk6ZGQ\n"
"3BebYhtF8GaV0nxvwuo77x/Py9auJ/GpsMiu/X1+mvoiBOv/2X/qkSsisRcOj/KK\n"
"NFtY2PwByVS5uCbMiogziUwthDyC3+6WVwW6LLv3xLfHTjuCvjHIInNzktHCgKQ5\n"
"ORAzI4JMPJ+GslWYHb4phowim57iaztXOoJwTdwJx4nLCgdNbOhdjsnvzqvHu7Ur\n"
"TkXWStAmzOVyyghqpZXjFaH3pO3JLF+l+/+sKAIuvtd7u+Nxe5AW0wdeRlN8NwdC\n"
"jNPElpzVmbUq4JUagEiuTDkHzsxHpFKVK7q4+63SM1N95R1NbdWhscdCb+ZAJzVc\n"
"oyi3B43njTOQ5yOf+1CceWxG1bQVs5ZufpsMljq4Ui0/1lvh+wjChP4kqKOJ2qxq\n"
"4RgqsahDYVvTH9w7jXbyLeiNdd8XM2w9U/t7y0Ff/9yi0GE44Za4rF2LN9d11TPA\n"
"mRGunUHBcnWEvgJBQl9nJEiU0Zsnvgc/ubhPgXRR4Xq37Z0j4r7g1SgEEzwxA57d\n"
"emyPxgcYxn/eR44/KJ4EBs+lVDR3veyJm+kXQ99b21/+jh5Xos1AnX5iItreGCc=\n"
"-----END CERTIFICATE-----\n";

Adafruit_ILI9341 tft(&SPI, TFT_DC, TFT_CS, TFT_RST);
I2SClass i2s_amp;
Preferences prefs;

static String g_profileId;
static String g_deviceSecret;
static String g_serialLine;
static int16_t g_spkBuf[CHUNK_SAMPLES];

static void drawStatus(const char* title, const char* msg, uint16_t col) {
  tft.fillScreen(COL_BG);
  tft.drawRect(0, 0, SCREEN_W, SCREEN_H, COL_MUTED);
  tft.fillRoundRect(76, 48, 48, 56, 14, col);
  tft.fillRoundRect(196, 48, 48, 56, 14, col);
  tft.setTextSize(2);
  tft.setTextColor(col, COL_BG);
  tft.setCursor(16, 14);
  tft.print(title);
  tft.setTextSize(1);
  tft.setTextColor(COL_WHITE, COL_BG);
  tft.setCursor(16, 188);
  tft.print(msg);
  tft.drawFastHLine(16, 206, SCREEN_W - 32, COL_MUTED);
  tft.setCursor(16, 218);
  tft.setTextColor(COL_MUTED, COL_BG);
  tft.print("Serial: type any text + Enter | r=replay | +/-=vol");
}

static void drawMouthLevel(float norm) {
  tft.fillRect(104, 126, 112, 46, COL_BG);
  for (int i = 0; i < 7; i++) {
    float weight = 1.0f - fabsf((float)i - 3.0f) * 0.16f;
    int h = 6 + (int)(fminf(norm * 1.6f, 1.0f) * weight * 32.0f);
    tft.fillRoundRect(114 + i * 14, 149 - h / 2, 10, h, 4, COL_CYAN);
  }
}

static void playChime() {
  const float freqs[3] = { 523.25f, 659.25f, 783.99f };
  for (int f = 0; f < 3; f++) {
    uint32_t total = SAMPLE_RATE * 100 / 1000;
    float phase = 0.0f;
    float step = 2.0f * (float)M_PI * freqs[f] / (float)SAMPLE_RATE;
    uint32_t written = 0;
    while (written < total) {
      size_t n = (total - written < CHUNK_SAMPLES) ? (total - written) : CHUNK_SAMPLES;
      for (size_t i = 0; i < n; i++) {
        g_spkBuf[i] = (int16_t)(sinf(phase) * 0.35f * 32767.0f);
        phase += step;
        if (phase >= 2.0f * (float)M_PI) phase -= 2.0f * (float)M_PI;
      }
      i2s_amp.write((uint8_t*)g_spkBuf, n * 2);
      written += n;
    }
  }
}

static void ensureDeviceIdentity() {
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_WIFI_STA);
  char idBuf[40];
  snprintf(idBuf, sizeof(idBuf), "nasha-esp32-%02x%02x%02x%02x", mac[2], mac[3], mac[4], mac[5]);
  g_profileId = String(idBuf);

  prefs.begin("nasha", false);
  g_deviceSecret = prefs.getString("dev_secret", "");
  if (g_deviceSecret.length() < 16) {
    uint8_t rnd[16];
    esp_fill_random(rnd, sizeof(rnd));
    char secBuf[33];
    for (int i = 0; i < 16; i++) sprintf(secBuf + i * 2, "%02x", rnd[i]);
    secBuf[32] = '\0';
    g_deviceSecret = String(secBuf);
    prefs.putString("dev_secret", g_deviceSecret);
  }
  prefs.end();
  Serial.printf("[AUTH] Profile: %s\n", g_profileId.c_str());
}

static bool connectWiFi() {
  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  Serial.print("[WIFI] Connecting");
  drawStatus("CONNECTING WI-FI", WIFI_SSID, COL_THINK);
  unsigned long start = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - start < 20000) {
    delay(300);
    Serial.print(".");
  }
  Serial.println();
  if (WiFi.status() != WL_CONNECTED) {
    Serial.println("[WIFI] FAILED");
    drawStatus("WIFI FAILED", "Check SSID/password", COL_RED);
    return false;
  }
  Serial.printf("[WIFI] Connected IP=%s\n", WiFi.localIP().toString().c_str());
  return true;
}

static uint8_t* g_pcmBuf = nullptr;
static const size_t MAX_PCM_BYTES = 512 * 1024; // 16 sec @ 16kHz 16-bit mono in PSRAM

static void speakText(const String& text) {
  if (WiFi.status() != WL_CONNECTED && !connectWiFi()) return;
  if (!g_pcmBuf) {
    g_pcmBuf = (uint8_t*)ps_malloc(MAX_PCM_BYTES);
    if (!g_pcmBuf) {
      Serial.println("[FATAL] PSRAM alloc failed (enable OPI PSRAM)");
      return;
    }
  }

  Serial.printf("\n[TTS] Requesting: \"%s\"\n", text.c_str());
  drawStatus("GENERATING VOICE...", text.substring(0, 46).c_str(), COL_THINK);

  WiFiClientSecure client;
  client.setCACert(CLOUDFLARE_ROOT_CA);

  HTTPClient http;
  if (!http.begin(client, String(WORKER_BASE) + "/tts")) {
    Serial.println("[TTS] HTTP begin failed");
    drawStatus("ERROR", "HTTP begin failed", COL_RED);
    return;
  }

  http.useHTTP10(true);
  http.setTimeout(50000);
  http.addHeader("Content-Type", "application/json");
  http.addHeader("X-LoveBot-Profile-Id", g_profileId);
  http.addHeader("X-LoveBot-Device-Secret", g_deviceSecret);

  JsonDocument req;
  req["text"] = text;
  req["voiceId"] = VOICE_ID;
  req["format"] = "pcm";
  req["targetSampleRate"] = SAMPLE_RATE;
  req["normalize"] = true;
  String body;
  serializeJson(req, body);

  unsigned long t0 = millis();
  int code = http.POST(body);
  unsigned long dt = millis() - t0;

  if (code != 200) {
    Serial.printf("[TTS] HTTP %d (%lu ms) -> %s\n", code, dt, http.getString().c_str());
    http.end();
    drawStatus("TTS ERROR", "Check Serial Monitor", COL_RED);
    return;
  }

  int contentLen = http.getSize();
  Serial.printf("[SPK] HTTP 200 (%lu ms) | contentLen=%d bytes | downloading to PSRAM...\n",
                dt, contentLen);

  // 1. Download entire PCM into PSRAM first (no network/TFT stalls during I2S output)
  WiFiClient* stream = http.getStreamPtr();
  size_t downloaded = 0;
  unsigned long lastDataMs = millis();
  while ((http.connected() || stream->available() > 0) &&
         (contentLen == -1 || downloaded < (size_t)contentLen) &&
         downloaded < MAX_PCM_BYTES) {
    int avail = stream->available();
    if (avail > 0) {
      size_t space = MAX_PCM_BYTES - downloaded;
      if (contentLen > 0 && (size_t)contentLen - downloaded < space) {
        space = (size_t)contentLen - downloaded;
      }
      size_t toRead = (size_t)avail < space ? (size_t)avail : space;
      int got = stream->read(g_pcmBuf + downloaded, toRead);
      if (got > 0) {
        downloaded += (size_t)got;
        lastDataMs = millis();
      }
    } else {
      if (millis() - lastDataMs > 4000) break;
      delay(5);
    }
  }
  http.end();
  downloaded &= ~1U; // align to 16-bit sample

  int16_t* pcm = (int16_t*)g_pcmBuf;
  size_t totalSamples = downloaded / 2;
  int32_t maxPeak = 0;
  for (size_t i = 0; i < totalSamples; i++) {
    int32_t a = abs((int32_t)pcm[i]);
    if (a > maxPeak) maxPeak = a;
  }
  Serial.printf("[SPK] Downloaded %u bytes (%.2f sec) | peak=%ld / 32767\n",
                (unsigned)downloaded, downloaded / 32000.0f, (long)maxPeak);

  if (downloaded == 0) {
    drawStatus("EMPTY AUDIO", "0 bytes downloaded", COL_RED);
    return;
  }

  // 2. Play cleanly from PSRAM -> MAX98357A I2S TX
  drawStatus("SPEAKING...", text.substring(0, 46).c_str(), COL_CYAN);
  size_t offset = 0;
  size_t chunkIdx = 0;
  while (offset < totalSamples) {
    size_t n = (totalSamples - offset < CHUNK_SAMPLES) ? (totalSamples - offset) : CHUNK_SAMPLES;
    double sumSq = 0.0;
    for (size_t i = 0; i < n; i++) {
      int32_t v = (int32_t)((float)pcm[offset + i] * speakerVolume);
      if (v > 32767) v = 32767;
      if (v < -32768) v = -32768;
      g_spkBuf[i] = (int16_t)v;
      sumSq += (double)v * (double)v;
    }
    i2s_amp.write((uint8_t*)g_spkBuf, n * 2);
    offset += n;
    chunkIdx++;
    if (chunkIdx % 3 == 0) {
      float rms = sqrtf((float)(sumSq / n));
      drawMouthLevel(rms / 6500.0f);
    }
  }

  drawMouthLevel(0.0f);
  Serial.printf("[SPK] DONE | played=%u bytes (%.2f sec) @ %.0f%%\n",
                (unsigned)(offset * 2), (offset * 2) / 32000.0f, speakerVolume * 100.0f);
  drawStatus("READY", "Type any sentence in Serial Monitor", COL_GREEN);
}

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println("\n=== Nasha Speak-Only Cloud TTS Test ===");

  // Deselect all shared-SPI Chip Select lines before starting SPI
  pinMode(TFT_CS, OUTPUT); digitalWrite(TFT_CS, HIGH);
  pinMode(T_CS, OUTPUT);   digitalWrite(T_CS, HIGH);
  pinMode(SD_CS, OUTPUT);  digitalWrite(SD_CS, HIGH);

  SPI.begin(TFT_SCK, TFT_MISO, TFT_MOSI, TFT_CS);
  tft.begin();
  tft.setRotation(3);
  uint8_t m = 0x48;
  tft.sendCommand(ILI9341_MADCTL, &m, 1);
  tft.fillScreen(ILI9341_BLACK);
  tft.setTextWrap(false);

  // Initialize MAX98357A I2S TX
  i2s_amp.setPins(AMP_BCLK, AMP_LRC, AMP_DIN, -1);
  if (!i2s_amp.begin(I2S_MODE_STD, SAMPLE_RATE, I2S_DATA_BIT_WIDTH_16BIT,
                     I2S_SLOT_MODE_MONO, I2S_STD_SLOT_BOTH)) {
    Serial.println("[FATAL] MAX98357A init failed");
    drawStatus("AMP FAILED", "Check pins 16, 17, 18", COL_RED);
    while (true) delay(500);
  }
  Serial.println("[OK] MAX98357A initialized (playing boot chime...)");
  playChime();

  ensureDeviceIdentity();
  if (connectWiFi()) {
    speakText("Hello! I am Nasha. Can you hear my voice clearly now?");
  }
}

void loop() {
  while (Serial.available()) {
    char c = Serial.read();
    if (c == '\n' || c == '\r') {
      g_serialLine.trim();
      if (g_serialLine == "r" || g_serialLine == "R") {
        speakText("Hello! I am Nasha. Can you hear my voice clearly now?");
      } else if (g_serialLine == "+") {
        speakerVolume = fminf(speakerVolume + 0.10f, 1.00f);
        Serial.printf("[SPK] Volume -> %.0f%%\n", speakerVolume * 100.0f);
      } else if (g_serialLine == "-") {
        speakerVolume = fmaxf(speakerVolume - 0.10f, 0.10f);
        Serial.printf("[SPK] Volume -> %.0f%%\n", speakerVolume * 100.0f);
      } else if (g_serialLine.length() > 0) {
        speakText(g_serialLine);
      }
      g_serialLine = "";
    } else {
      g_serialLine += c;
    }
  }
  delay(10);
}
