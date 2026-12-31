#include <ArduinoOTA.h>

#include <Arduino_BuiltIn.h>

// =====================================================================
// Nasha Robot - Stage 5 & 6: Wi-Fi + Cloudflare Worker TLS Test
// Board: ESP32-S3 Dev Module (16MB Flash, OPI PSRAM 8MB)
// Required Libraries (Arduino Library Manager):
//   - ArduinoJson (>= 7.0)
// =====================================================================

#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <Preferences.h>
#include <ArduinoJson.h>
#include <SPI.h>
#include <Adafruit_GFX.h>
#include <Adafruit_ILI9341.h>
#include <esp_system.h>
#include <esp_mac.h>

// -------- ENTER YOUR 2.4 GHz WI-FI CREDENTIALS --------
const char* WIFI_SSID     = "YOUR_WIFI_SSID";
const char* WIFI_PASSWORD = "YOUR_WIFI_PASSWORD";

// -------- Existing Cloudflare Worker Endpoint --------
const char* WORKER_BASE   = "https://nasha-ai.navaneethakrishnan0307.workers.dev";

// -------- Verified TFT Pins (Stage 2) --------
#define TFT_CS    10
#define TFT_RST   8
#define TFT_DC    9
#define TFT_MOSI  11
#define TFT_SCK   12
#define TFT_MISO  13

static const int SCREEN_W = 320;
static const int SCREEN_H = 240;

// Colors (RGB565)
static const uint16_t COL_BG     = 0x0000;
static const uint16_t COL_CYAN   = 0x07FF;
static const uint16_t COL_GREEN  = 0x07E0;
static const uint16_t COL_THINK  = 0xFD20;
static const uint16_t COL_RED    = 0xF800;
static const uint16_t COL_MUTED  = 0x4208;
static const uint16_t COL_WHITE  = 0xFFFF;

// ISRG Root X1 CA for Cloudflare *.workers.dev TLS verification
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
Preferences prefs;

static String profileId;
static String deviceSecret;
static String serialLine;

static void initTft() {
  SPI.begin(TFT_SCK, TFT_MISO, TFT_MOSI, TFT_CS);
  tft.begin();
  tft.setRotation(3);
  uint8_t m = 0x48; // Verified landscape fix (MV=0, MX|BGR - removes vertical mirror from 0xC8)
  tft.sendCommand(ILI9341_MADCTL, &m, 1);
  tft.fillScreen(ILI9341_BLACK);
  tft.setTextWrap(false);
}

static void drawScreen(const char* header, const char* status, const char* body, uint16_t color) {
  tft.fillScreen(COL_BG);
  tft.drawRect(0, 0, SCREEN_W, SCREEN_H, COL_MUTED);
  tft.setTextSize(2);
  tft.setTextColor(color, COL_BG);
  tft.setCursor(14, 12);
  tft.print(header);
  tft.drawFastHLine(14, 34, SCREEN_W - 28, COL_MUTED);

  tft.setTextSize(1);
  tft.setTextColor(COL_WHITE, COL_BG);
  tft.setCursor(14, 44);
  tft.print(status);

  // Word-wrap body text safely within 320x240 bounds
  tft.setTextWrap(true);
  tft.setTextSize(2);
  tft.setTextColor(COL_CYAN, COL_BG);
  tft.setCursor(14, 68);
  String text = String(body);
  if (text.length() > 140) text = text.substring(0, 137) + "...";
  tft.print(text);
  tft.setTextWrap(false);

  tft.drawFastHLine(14, 206, SCREEN_W - 28, COL_MUTED);
  tft.setTextSize(1);
  tft.setTextColor(COL_MUTED, COL_BG);
  tft.setCursor(14, 216);
  tft.print("Type a message in Serial Monitor & press Enter");
}

static void ensureDeviceIdentity() {
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_WIFI_STA);
  char idBuf[40];
  snprintf(idBuf, sizeof(idBuf), "nasha-esp32-%02x%02x%02x%02x", mac[2], mac[3], mac[4], mac[5]);
  profileId = String(idBuf);

  prefs.begin("nasha", false);
  deviceSecret = prefs.getString("dev_secret", "");
  if (deviceSecret.length() < 16) {
    uint8_t rnd[16];
    esp_fill_random(rnd, sizeof(rnd));
    char secBuf[33];
    for (int i = 0; i < 16; i++) sprintf(secBuf + i * 2, "%02x", rnd[i]);
    secBuf[32] = '\0';
    deviceSecret = String(secBuf);
    prefs.putString("dev_secret", deviceSecret);
    Serial.println("[AUTH] Generated & saved new device secret in NVS");
  }
  prefs.end();
  Serial.printf("[AUTH] Profile ID: %s\n", profileId.c_str());
}

static bool connectWiFi(uint32_t timeoutMs = 20000) {
  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  Serial.printf("[WIFI] Connecting to %s", WIFI_SSID);
  drawScreen("STAGE 5: WI-FI", "Connecting...", WIFI_SSID, COL_THINK);

  unsigned long start = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - start < timeoutMs) {
    delay(350);
    Serial.print(".");
  }
  Serial.println();

  if (WiFi.status() != WL_CONNECTED) {
    Serial.println("[ERROR] Wi-Fi connection failed!");
    drawScreen("STAGE 5: WI-FI", "FAILED", "Check SSID/password (2.4GHz only).", COL_RED);
    return false;
  }

  Serial.printf("[OK] Wi-Fi connected | IP=%s | RSSI=%d dBm\n",
                WiFi.localIP().toString().c_str(), WiFi.RSSI());
  char ipInfo[64];
  snprintf(ipInfo, sizeof(ipInfo), "IP: %s  RSSI: %d dBm",
           WiFi.localIP().toString().c_str(), WiFi.RSSI());
  drawScreen("STAGE 5: WI-FI OK", ipInfo, "Checking Cloudflare Worker...", COL_GREEN);
  return true;
}

static void checkWorkerHealth() {
  WiFiClientSecure client;
  client.setCACert(CLOUDFLARE_ROOT_CA);

  HTTPClient http;
  String url = String(WORKER_BASE) + "/health";
  Serial.printf("[CLOUD] GET %s\n", url.c_str());

  if (!http.begin(client, url)) {
    drawScreen("STAGE 6: ERROR", "HTTP begin failed", "Check URL/TLS.", COL_RED);
    return;
  }
  http.setTimeout(15000);
  int code = http.GET();
  String payload = http.getString();
  http.end();

  Serial.printf("[CLOUD] HTTP %d | %s\n", code, payload.c_str());
  if (code == 200) {
    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, payload);
    bool cloudTts = !err && (doc["cloudConfigured"] | false);
    const char* msg = cloudTts
      ? "Worker OK! Cloud TTS configured."
      : "Worker OK! (Cloud TTS pending)";
    drawScreen("STAGE 6: CLOUD OK", "GET /health -> 200 OK", msg, COL_GREEN);
  } else {
    char errBuf[64];
    snprintf(errBuf, sizeof(errBuf), "HTTP %d", code);
    drawScreen("STAGE 6: ERROR", errBuf, payload.c_str(), COL_RED);
  }
}

static void askNasha(const String& message) {
  if (WiFi.status() != WL_CONNECTED) {
    if (!connectWiFi(10000)) return;
  }

  Serial.printf("\n[YOU] %s\n", message.c_str());
  drawScreen("THINKING...", "POST /esp32/talk", message.c_str(), COL_THINK);

  WiFiClientSecure client;
  client.setCACert(CLOUDFLARE_ROOT_CA);

  HTTPClient http;
  String url = String(WORKER_BASE) + "/esp32/talk";
  if (!http.begin(client, url)) {
    Serial.println("[ERROR] HTTP begin failed");
    drawScreen("ERROR", "HTTP begin failed", "Retry message.", COL_RED);
    return;
  }

  http.setTimeout(28000);
  http.addHeader("Content-Type", "application/json");
  http.addHeader("X-LoveBot-Profile-Id", profileId);
  http.addHeader("X-LoveBot-Device-Secret", deviceSecret);

  JsonDocument reqDoc;
  reqDoc["message"] = message;
  reqDoc["format"] = "json";
  reqDoc["languageTag"] = "en-US";
  String reqBody;
  serializeJson(reqDoc, reqBody);

  unsigned long t0 = millis();
  int code = http.POST(reqBody);
  unsigned long dt = millis() - t0;
  String respBody = http.getString();
  http.end();

  Serial.printf("[CLOUD] HTTP %d (%lu ms) | %s\n", code, dt, respBody.c_str());
  if (code == 200) {
    JsonDocument respDoc;
    if (deserializeJson(respDoc, respBody) == DeserializationError::Ok) {
      const char* reply = respDoc["reply"] | "(empty)";
      const char* expr  = respDoc["expression"] | "speaking";
      char statusBuf[64];
      snprintf(statusBuf, sizeof(statusBuf), "HTTP 200 | %lu ms | expr=%s", dt, expr);
      Serial.printf("[NASHA] %s\n", reply);
      drawScreen("NASHA REPLIED", statusBuf, reply, COL_GREEN);
    } else {
      drawScreen("ERROR", "Invalid JSON reply", respBody.c_str(), COL_RED);
    }
  } else {
    char statusBuf[64];
    snprintf(statusBuf, sizeof(statusBuf), "HTTP %d (%lu ms)", code, dt);
    drawScreen("CLOUD ERROR", statusBuf, respBody.c_str(), COL_RED);
  }
}

void setup() {
  Serial.begin(115200);
  delay(600);

  Serial.println();
  Serial.println("=== Nasha Robot - Stage 5 & 6: Wi-Fi + Cloudflare Worker Test ===");
  initTft();
  ensureDeviceIdentity();

  if (connectWiFi()) {
    checkWorkerHealth();
    Serial.println("\nReady! Type any message (e.g. 'Hello Nasha, how are you?') and press Enter.");
  }
}

void loop() {
  while (Serial.available()) {
    char c = Serial.read();
    if (c == '\n' || c == '\r') {
      serialLine.trim();
      if (serialLine.length() > 0) {
        askNasha(serialLine);
        serialLine = "";
      }
    } else {
      serialLine += c;
    }
  }
  delay(10);
}
