// =====================================================================
// Nasha Remote Robot - ESP32-S3 + Android On-Device Kokoro-82M Bridge
// Works across COMPLETELY DIFFERENT networks (e.g. phone on mobile data,
// ESP32-S3 on home Wi-Fi) via Cloudflare Worker + Durable Object WSS.
//
// Zero local TTS on ESP32. Zero Hugging Face needed. Zero Spotify changes.
// All Kokoro-82M voice synthesis happens locally on your Android phone
// and streams back as 24 kHz 16-bit mono PCM LBRA packets.
//
// Hardware (verified):
//   TFT ILI9341 (320x240, MADCTL=0x48): CS=10, RST=8, DC=9, MOSI=11, SCK=12, MISO=13
//   Shared SPI deselected HIGH:         T_CS=14, SD_CS=15
//   INMP441 Mic (16kHz 32-bit LEFT):    WS=4, SCK=5, SD=6
//   MAX98357A Amp (24kHz 16-bit mono):  LRC=16, BCLK=17, DIN=18
//   4x TTP223 Touch (active HIGH):      HAPPY=1 (wake), ANGRY=2 (stop), CRY=7, LOOK=3
//
// Required Arduino Libraries:
//   - Adafruit GFX Library
//   - Adafruit ILI9341
//   - ArduinoJson (>= 7.0)
//   - WebSockets by Markus Sattler (Links2004/arduinoWebSockets >= 2.4.1)
// Core: ESP32 Arduino Core 3.x (<ESP_I2S.h>)
// =====================================================================

#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <Preferences.h>
#include <WebSocketsClient.h>
#include <ArduinoJson.h>
#include <SPI.h>
#include <Adafruit_GFX.h>
#include <Adafruit_ILI9341.h>
#include <ESP_I2S.h>
#include <esp_system.h>
#include <esp_mac.h>
#include <esp_rom_crc.h>
#include <math.h>
#include <string.h>

// -------- Your 2.4 GHz Wi-Fi Credentials --------
const char* WIFI_SSID     = "YOUR_WIFI_SSID";
const char* WIFI_PASSWORD = "YOUR_WIFI_PASSWORD";

// -------- Cloudflare Worker Endpoint --------
const char* RELAY_HOST    = "nasha-ai.navaneethakrishnan0307.workers.dev";
const char* WORKER_BASE   = "https://nasha-ai.navaneethakrishnan0307.workers.dev";
const uint16_t RELAY_PORT = 443;
const char* DEVICE_NAME   = "Nasha ESP32-S3";

// -------- Verified Hardware Pin Mapping --------
#define TFT_CS    10
#define TFT_RST   8
#define TFT_DC    9
#define TFT_MOSI  11
#define TFT_SCK   12
#define TFT_MISO  13
#define T_CS      14
#define SD_CS     15

#define MIC_WS    4
#define MIC_SCK   5
#define MIC_SD    6

#define AMP_LRC   16
#define AMP_BCLK  17
#define AMP_DIN   18

#define TOUCH_HAPPY 1
#define TOUCH_ANGRY 2
#define TOUCH_CRY   7
#define TOUCH_LOOK  3

// -------- Audio Rates & LBRA Protocol --------
static const uint32_t MIC_SAMPLE_RATE    = 16000;
static const uint32_t PLAY_SAMPLE_RATE   = 24000; // Kokoro-82M native 24 kHz mono PCM16
static const size_t   MAX_RECORD_SEC     = 6;
static const size_t   MAX_RECORD_SAMPLES = MIC_SAMPLE_RATE * MAX_RECORD_SEC;
static const size_t   WAV_HEADER_SIZE    = 44;
static const size_t   MIC_CHUNK_SAMPLES  = 256;
static const uint32_t SILENCE_STANDBY_MS = 700;
static const uint32_t SILENCE_LISTEN_MS  = 950;
static const uint32_t MIN_SPEECH_MS      = 320;

#define LBRA_HEADER_SIZE 24
#define LBRA_TYPE_AUDIO  1
#define LBRA_TYPE_SYNC   3
#define LBRA_TYPE_STOP   4

// 512 KB PSRAM Ring Buffer (~10.9 seconds @ 24 kHz 16-bit mono)
static const size_t   RING_CAPACITY      = 512 * 1024;
static const size_t   PREBUFFER_BYTES    = 19200; // 0.4 sec pre-buffer @ 24 kHz -> fast start + smooth playback
static float          g_volume           = 1.00f;

// -------- Colors & Screen --------
static const int SCREEN_W = 320;
static const int SCREEN_H = 240;
static const uint16_t COL_BG     = 0x0000;
static const uint16_t COL_CYAN   = 0x07FF;
static const uint16_t COL_LISTEN = 0x07E8;
static const uint16_t COL_THINK  = 0xFD20;
static const uint16_t COL_MUTED  = 0x4208;
static const uint16_t COL_WHITE  = 0xFFFF;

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

// -------- Strict 3-Mode State Machine --------
enum RobotState {
  STATE_STANDBY = 0,
  STATE_LISTENING,
  STATE_UNDERSTANDING
};

static volatile RobotState g_state = STATE_STANDBY;
static volatile bool g_stateDirty = true;
static volatile bool g_speakingMouth = false;
static volatile float g_audioLevel = 0.0f;
static volatile bool g_stopRequested = false;
static volatile bool g_forceListen = false;

static portMUX_TYPE g_captionMux = portMUX_INITIALIZER_UNLOCKED;
static char g_caption[64] = "STANDBY";
static volatile bool g_captionDirty = true;

// -------- Globals --------
Adafruit_ILI9341 tft(&SPI, TFT_DC, TFT_CS, TFT_RST);
I2SClass i2s_mic;
I2SClass i2s_amp;
WebSocketsClient webSocket;
Preferences prefs;
WiFiServer animServer(80);

// -------- Beamed Animation Studio Receiver State (PSRAM) --------
struct AnimConfig {
  uint16_t width;
  uint16_t height;
  uint8_t  fps;
  uint16_t frameCount;
  uint32_t totalBytes;
  uint32_t expectedCrc;
  uint16_t totalChunks;
  uint8_t  displayTech;   // 0 = TFT, 1 = OLED
  uint8_t  pixelFormat;   // 0 = Mono 1-bit, 3 = RGB565 (Big-Endian)
  bool     loop;
  uint16_t fgColor;       // RGB565 foreground color chosen in app
  uint16_t bgColor;       // RGB565 background color chosen in app
};

static AnimConfig g_animCfg = {0};
static uint8_t* g_animBuf = nullptr;
static volatile bool g_animReady = false;
static volatile bool g_animPlaying = false;
static portMUX_TYPE g_animMux = portMUX_INITIALIZER_UNLOCKED;

static uint32_t g_rxBytes = 0;
static uint16_t g_rxExpectedChunk = 0;
static bool g_rxActive = false;
static uint8_t g_pktStage[600];
static size_t g_pktStageLen = 0;
static String g_animStatus = "idle";
static uint16_t g_rowBuf[SCREEN_W];

static uint32_t animCrc32(const uint8_t* data, size_t len, uint32_t seed = 0) {
  // Standard IEEE 802.3 CRC32 — matches Java's java.util.zip.CRC32 bit-for-bit
  uint32_t crc = ~seed;
  for (size_t i = 0; i < len; i++) {
    crc ^= data[i];
    for (int b = 0; b < 8; b++) {
      crc = (crc & 1U) ? ((crc >> 1) ^ 0xEDB88320U) : (crc >> 1);
    }
  }
  return ~crc;
}

static void animResetRx(const char* reason, bool clearStage = true) {
  g_rxActive = false;
  g_rxBytes = 0;
  g_rxExpectedChunk = 0;
  if (clearStage) g_pktStageLen = 0;
  if (reason) {
    g_animStatus = String("interrupted: ") + reason;
    Serial.printf("[ANIM] RX reset: %s\n", reason);
  }
}

static bool animAllocPsram(uint32_t bytes) {
  portENTER_CRITICAL(&g_animMux);
  g_animPlaying = false;
  g_animReady = false;
  portEXIT_CRITICAL(&g_animMux);

  if (g_animBuf) {
    free(g_animBuf);
    g_animBuf = nullptr;
  }
  if (bytes == 0) return false;
  if (psramFound() && ESP.getFreePsram() >= bytes + 8192) {
    g_animBuf = (uint8_t*)ps_malloc(bytes);
    if (g_animBuf) {
      Serial.printf("[ANIM] Allocated %u bytes in PSRAM\n", bytes);
      return true;
    }
  }
  Serial.printf("[ANIM] Not enough PSRAM for %u bytes (free=%u)\n", bytes, (unsigned)ESP.getFreePsram());
  return false;
}

static void animProcessPacket(const uint8_t* pkt, size_t len) {
  if (len >= 24 && memcmp(pkt, "LBST", 4) == 0) {
    // Do NOT clear g_pktStageLen here — animFeedBytes() advances past this packet after we return!
    animResetRx(nullptr, false);
    memcpy(&g_animCfg.width, pkt + 4, 2);
    memcpy(&g_animCfg.height, pkt + 6, 2);
    g_animCfg.fps = pkt[8];
    memcpy(&g_animCfg.frameCount, pkt + 9, 2);
    memcpy(&g_animCfg.totalBytes, pkt + 11, 4);
    memcpy(&g_animCfg.expectedCrc, pkt + 15, 4);
    memcpy(&g_animCfg.totalChunks, pkt + 19, 2);
    g_animCfg.displayTech = pkt[21];
    g_animCfg.pixelFormat = pkt[22];
    g_animCfg.loop = (pkt[23] & 0x01) != 0;
    if (len >= 28 && (pkt[23] & 0x02) != 0) {
      memcpy(&g_animCfg.fgColor, pkt + 24, 2);
      memcpy(&g_animCfg.bgColor, pkt + 26, 2);
    } else {
      g_animCfg.fgColor = COL_CYAN;
      g_animCfg.bgColor = COL_BG;
    }

    if (animAllocPsram(g_animCfg.totalBytes)) {
      g_rxActive = true;
      g_animStatus = "receiving";
      Serial.printf("[ANIM] Start %ux%u %ufps %u frames (%u bytes, fmt=%u, fg=0x%04X, bg=0x%04X)\n",
                    g_animCfg.width, g_animCfg.height, g_animCfg.fps,
                    g_animCfg.frameCount, g_animCfg.totalBytes, g_animCfg.pixelFormat,
                    g_animCfg.fgColor, g_animCfg.bgColor);
    } else {
      animResetRx("out_of_psram");
    }
  } else if (g_rxActive && len >= 16 && memcmp(pkt, "LBDT", 4) == 0) {
    uint16_t chunkIdx = 0, payloadLen = 0;
    memcpy(&chunkIdx, pkt + 4, 2);
    memcpy(&payloadLen, pkt + 8, 2);
    if (len < (size_t)(12 + payloadLen + 4) || chunkIdx != g_rxExpectedChunk) {
      animResetRx("chunk_seq_error");
      return;
    }
    const uint8_t* payload = pkt + 12;
    uint32_t chunkCrc = 0;
    memcpy(&chunkCrc, pkt + 12 + payloadLen, 4);
    if (animCrc32(payload, payloadLen) != chunkCrc) {
      animResetRx("chunk_crc_mismatch");
      return;
    }
    if (g_animBuf && g_rxBytes + payloadLen <= g_animCfg.totalBytes) {
      memcpy(g_animBuf + g_rxBytes, payload, payloadLen);
    } else {
      animResetRx("buffer_overflow");
      return;
    }
    g_rxBytes += payloadLen;
    g_rxExpectedChunk++;
  } else if (g_rxActive && len >= 12 && memcmp(pkt, "LBED", 4) == 0) {
    uint32_t actualCrc = g_animBuf ? animCrc32(g_animBuf, g_rxBytes) : 0;
    if (actualCrc == g_animCfg.expectedCrc && g_rxBytes == g_animCfg.totalBytes) {
      portENTER_CRITICAL(&g_animMux);
      g_animReady = true;
      g_animPlaying = true;
      portEXIT_CRITICAL(&g_animMux);
      g_rxActive = false;
      g_stateDirty = true;
      g_animStatus = "verified";
      Serial.printf("[ANIM] VERIFIED! %u bytes, CRC=0x%08X -> Playing on ILI9341\n", g_rxBytes, actualCrc);
    } else {
      animResetRx("overall_crc_mismatch");
    }
  }
}

static void animFeedBytes(const uint8_t* data, size_t len) {
  size_t offset = 0;
  while (offset < len) {
    size_t space = sizeof(g_pktStage) - g_pktStageLen;
    size_t take = (len - offset < space) ? (len - offset) : space;
    memcpy(g_pktStage + g_pktStageLen, data + offset, take);
    g_pktStageLen += take;
    offset += take;

    while (g_pktStageLen >= 12) {
      size_t expectedLen = 0;
      if (memcmp(g_pktStage, "LBST", 4) == 0) {
        if (g_pktStageLen < 24) break;
        expectedLen = ((g_pktStage[23] & 0x02) != 0) ? 28 : 24;
      }
      else if (memcmp(g_pktStage, "LBED", 4) == 0) expectedLen = 12;
      else if (memcmp(g_pktStage, "LBDT", 4) == 0) {
        uint16_t pLen = 0;
        memcpy(&pLen, g_pktStage + 8, 2);
        expectedLen = 12 + pLen + 4;
        if (expectedLen > sizeof(g_pktStage)) {
          memmove(g_pktStage, g_pktStage + 1, g_pktStageLen - 1);
          g_pktStageLen--;
          continue;
        }
      } else {
        memmove(g_pktStage, g_pktStage + 1, g_pktStageLen - 1);
        g_pktStageLen--;
        continue;
      }
      if (g_pktStageLen < expectedLen) break;
      animProcessPacket(g_pktStage, expectedLen);
      if (g_pktStageLen >= expectedLen) {
        size_t rem = g_pktStageLen - expectedLen;
        if (rem > 0) memmove(g_pktStage, g_pktStage + expectedLen, rem);
        g_pktStageLen = rem;
      } else {
        g_pktStageLen = 0;
      }
    }
  }
}

static void sendHttpJson(WiFiClient& cli, int code, const char* statusText, const String& json) {
  cli.printf("HTTP/1.1 %d %s\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: %u\r\n\r\n",
             code, statusText, (unsigned)json.length());
  cli.print(json);
  cli.flush();
}

static void handleAnimHttpClient() {
  WiFiClient cli = animServer.accept();
  if (!cli) return;
  cli.setTimeout(5000);

  String reqLine = cli.readStringUntil('\n');
  reqLine.trim();
  if (reqLine.isEmpty()) { cli.stop(); return; }

  int sp1 = reqLine.indexOf(' ');
  int sp2 = reqLine.indexOf(' ', sp1 + 1);
  if (sp1 < 0 || sp2 < 0) { cli.stop(); return; }
  String method = reqLine.substring(0, sp1);
  String path   = reqLine.substring(sp1 + 1, sp2);

  long contentLength = -1;
  bool isChunked = false;
  while (cli.connected()) {
    String hdr = cli.readStringUntil('\n');
    hdr.trim();
    if (hdr.isEmpty()) break;
    String low = hdr;
    low.toLowerCase();
    if (low.startsWith("content-length:")) {
      contentLength = hdr.substring(15).toInt();
    } else if (low.startsWith("transfer-encoding:") && low.indexOf("chunked") >= 0) {
      isChunked = true;
    }
  }

  if (method == "GET" && path == "/status") {
    String resp = String("{\"status\":\"") + g_animStatus +
                  "\",\"device\":\"" + DEVICE_NAME +
                  "\",\"display\":\"ILI9341\",\"width\":" + SCREEN_W +
                  ",\"height\":" + SCREEN_H +
                  ",\"psram\":" + (psramFound() ? "true" : "false") +
                  ",\"animReady\":" + (g_animReady ? "true" : "false") +
                  ",\"frameCount\":" + g_animCfg.frameCount +
                  ",\"ip\":\"" + WiFi.localIP().toString() + "\"}";
    sendHttpJson(cli, 200, "OK", resp);
  } else if (method == "POST" && path == "/upload/abort") {
    animResetRx("client_aborted");
    sendHttpJson(cli, 200, "OK", "{\"status\":\"aborted\"}");
  } else if (method == "POST" && path == "/clear") {
    portENTER_CRITICAL(&g_animMux);
    g_animPlaying = false;
    g_animReady = false;
    portEXIT_CRITICAL(&g_animMux);
    g_stateDirty = true;
    g_animStatus = "cleared";
    sendHttpJson(cli, 200, "OK", "{\"status\":\"cleared\"}");
  } else if (method == "POST" && path == "/upload") {
    animResetRx(nullptr);
    uint8_t buf[1024];
    unsigned long lastDataMs = millis();

    if (contentLength > 0) {
      long remaining = contentLength;
      while (remaining > 0 && (cli.connected() || cli.available()) && (millis() - lastDataMs < 15000)) {
        int want = (remaining < (long)sizeof(buf)) ? (int)remaining : (int)sizeof(buf);
        if (cli.available() > 0) {
          int got = cli.read(buf, want);
          if (got > 0) {
            animFeedBytes(buf, got);
            remaining -= got;
            lastDataMs = millis();
          }
        } else {
          webSocket.loop();
          delay(1);
        }
      }
    } else if (isChunked) {
      while ((cli.connected() || cli.available()) && (millis() - lastDataMs < 15000)) {
        String szLine = cli.readStringUntil('\n');
        szLine.trim();
        if (szLine.isEmpty()) continue;
        long chunkSize = strtol(szLine.c_str(), nullptr, 16);
        if (chunkSize <= 0) break;
        long rem = chunkSize;
        while (rem > 0 && (millis() - lastDataMs < 15000)) {
          int want = (rem < (long)sizeof(buf)) ? (int)rem : (int)sizeof(buf);
          if (cli.available() > 0) {
            int got = cli.read(buf, want);
            if (got > 0) {
              animFeedBytes(buf, got);
              rem -= got;
              lastDataMs = millis();
            }
          } else {
            webSocket.loop();
            delay(1);
          }
        }
        // consume trailing CRLF
        cli.readStringUntil('\n');
      }
    }

    if (g_animReady) {
      String resp = String("{\"verified\":true,\"storage\":\"PSRAM\",\"crc32\":") + g_animCfg.expectedCrc +
                    ",\"frames\":" + g_animCfg.frameCount +
                    ",\"width\":" + g_animCfg.width +
                    ",\"height\":" + g_animCfg.height + "}";
      sendHttpJson(cli, 200, "OK", resp);
    } else {
      String resp = String("{\"verified\":false,\"error\":\"") + g_animStatus + "\"}";
      sendHttpJson(cli, 400, "Bad Request", resp);
    }
  } else {
    sendHttpJson(cli, 404, "Not Found", "{\"error\":\"not_found\"}");
  }
  cli.stop();
}

static String g_profileId;
static String g_deviceSecret;
static String g_deviceId;
static String g_deviceToken;
static String g_activeVoiceName = "Kokoro (Phone)";
static String g_serialLine;
static String g_pendingTextQuery;

static volatile bool g_wsConnected = false;
static volatile bool g_ttsStreaming = false;
static volatile uint32_t g_packetsRx = 0;
static volatile uint32_t g_packetsDropped = 0;
static volatile uint32_t g_lastSeq = 0;
static volatile bool g_hasLastSeq = false;
static unsigned long g_lastHeartbeatMs = 0;
static unsigned long g_lastWsJoinAttemptMs = 0;

// PSRAM Buffers
static uint8_t* g_wavBuf = nullptr;
static uint8_t* g_ringBuf = nullptr;
static volatile size_t g_ringHead = 0;
static volatile size_t g_ringTail = 0;
static volatile size_t g_ringCount = 0;
static volatile bool g_prebuffering = true;
static portMUX_TYPE g_ringMux = portMUX_INITIALIZER_UNLOCKED;

static int32_t g_micRaw[MIC_CHUNK_SAMPLES];
static int16_t g_spkOut[512];

static float g_dcOffset = 0.0f;
static float g_noiseFloor = 400.0f;
static float g_vadThresh = 1400.0f;
static bool g_prevTouch[4] = {false, false, false, false};
static unsigned long g_lastTouchMs[4] = {0, 0, 0, 0};
static const uint8_t TOUCH_PINS[4] = {TOUCH_HAPPY, TOUCH_ANGRY, TOUCH_CRY, TOUCH_LOOK};

// -------- Ring Buffer Helpers --------
static void ringClear() {
  portENTER_CRITICAL(&g_ringMux);
  g_ringHead = 0;
  g_ringTail = 0;
  g_ringCount = 0;
  g_prebuffering = true;
  portEXIT_CRITICAL(&g_ringMux);
}

static size_t ringPush(const uint8_t* data, size_t len) {
  size_t pushed = 0;
  portENTER_CRITICAL(&g_ringMux);
  size_t space = RING_CAPACITY - g_ringCount;
  if (len > space) len = space;
  len &= ~1U;
  for (size_t i = 0; i < len; i++) {
    g_ringBuf[g_ringHead] = data[i];
    g_ringHead = (g_ringHead + 1) % RING_CAPACITY;
  }
  g_ringCount += len;
  pushed = len;
  if (g_prebuffering && g_ringCount >= PREBUFFER_BYTES) {
    g_prebuffering = false;
  }
  portEXIT_CRITICAL(&g_ringMux);
  return pushed;
}

static size_t ringPop(uint8_t* out, size_t maxLen) {
  size_t popped = 0;
  portENTER_CRITICAL(&g_ringMux);
  if (!g_prebuffering || (!g_ttsStreaming && g_ringCount > 0)) {
    size_t avail = g_ringCount;
    if (avail > maxLen) avail = maxLen;
    avail &= ~1U;
    for (size_t i = 0; i < avail; i++) {
      out[i] = g_ringBuf[g_ringTail];
      g_ringTail = (g_ringTail + 1) % RING_CAPACITY;
    }
    g_ringCount -= avail;
    popped = avail;
    if (g_ringCount == 0 && g_ttsStreaming) {
      g_prebuffering = true;
    }
  }
  portEXIT_CRITICAL(&g_ringMux);
  return popped;
}

// -------- UI Helpers & Display Task (Core 0) --------
static void setCaption(const char* text) {
  portENTER_CRITICAL(&g_captionMux);
  strncpy(g_caption, text, sizeof(g_caption) - 1);
  g_caption[sizeof(g_caption) - 1] = '\0';
  g_captionDirty = true;
  portEXIT_CRITICAL(&g_captionMux);
}

static void setRobotState(RobotState s, const char* caption = nullptr) {
  if (g_state != s) {
    g_state = s;
    g_stateDirty = true;
  }
  if (caption) setCaption(caption);
}

static void drawCaptionBar(uint16_t color) {
  char local[64];
  portENTER_CRITICAL(&g_captionMux);
  strncpy(local, g_caption, sizeof(local));
  g_captionDirty = false;
  portEXIT_CRITICAL(&g_captionMux);

  tft.fillRect(0, 206, SCREEN_W, SCREEN_H - 206, COL_BG);
  tft.drawFastHLine(16, 206, SCREEN_W - 32, COL_MUTED);
  tft.drawRect(0, 0, SCREEN_W, SCREEN_H, COL_MUTED);
  tft.setTextWrap(false);
  tft.setTextSize(1);
  tft.setTextColor(color, COL_BG);
  int16_t x1, y1;
  uint16_t w, h;
  tft.getTextBounds(local, 0, 0, &x1, &y1, &w, &h);
  int cx = (SCREEN_W - (int)w) / 2;
  if (cx < 8) cx = 8;
  tft.setCursor(cx, 218);
  tft.print(local);
}

static void displayTask(void* param) {
  const int EYE_Y = 96, LX = 104, RX = 216, EW = 54, EH = 66, ER = 16;
  unsigned long tick = 0;
  int lastDrift = 999, lastBlink = -1;
  RobotState lastState = STATE_STANDBY;
  bool lastMouth = false;
  uint16_t animCurFrame = 0;
  unsigned long animLastMs = 0;
  bool animCleared = false;

  while (true) {
    // If a beamed animation from Animation Studio is active in STANDBY, render it live on ILI9341
    if (g_animPlaying && g_animReady && g_animBuf && g_state == STATE_STANDBY && !g_speakingMouth) {
      if (!animCleared || g_stateDirty) {
        g_stateDirty = false;
        tft.fillScreen(COL_BG);
        animCleared = true;
        animCurFrame = 0;
        animLastMs = 0;
      }
      unsigned long delayMs = (g_animCfg.fps > 0) ? (1000UL / g_animCfg.fps) : 100UL;
      if (delayMs < 16UL) delayMs = 16UL;
      if (millis() - animLastMs >= delayMs) {
        animLastMs = millis();
        int aw = (int)g_animCfg.width;
        int ah = (int)g_animCfg.height;
        uint32_t frameBytes = (g_animCfg.pixelFormat == 0)
            ? (uint32_t)(((aw + 7) / 8) * ah)
            : (uint32_t)(aw * ah * 2);
        if (g_animCfg.frameCount > 0 && aw > 0 && ah > 0 &&
            (uint32_t)animCurFrame * frameBytes + frameBytes <= g_animCfg.totalBytes) {
          const uint8_t* ptr = g_animBuf + ((uint32_t)animCurFrame * frameBytes);

          // Aspect-fit nearest-neighbor scaling so smaller animations fill the 320x240 TFT cleanly
          float scaleX = (float)SCREEN_W / (float)aw;
          float scaleY = (float)SCREEN_H / (float)ah;
          float scale  = (scaleX < scaleY) ? scaleX : scaleY;
          int drawW = (int)(aw * scale + 0.5f);
          int drawH = (int)(ah * scale + 0.5f);
          if (drawW > SCREEN_W) drawW = SCREEN_W;
          if (drawH > SCREEN_H) drawH = SCREEN_H;
          if (drawW < 1) drawW = 1;
          if (drawH < 1) drawH = 1;
          int dstX = (SCREEN_W - drawW) / 2;
          int dstY = (SCREEN_H - drawH) / 2;

          if (g_animCfg.pixelFormat == 0) {
            uint16_t fg = g_animCfg.fgColor;
            uint16_t bg = g_animCfg.bgColor;
            int rowStride = (aw + 7) / 8;
            for (int dy = 0; dy < drawH; dy++) {
              int sy = (dy * ah) / drawH;
              const uint8_t* rowSrc = ptr + sy * rowStride;
              for (int dx = 0; dx < drawW; dx++) {
                int sx = (dx * aw) / drawW;
                bool on = (rowSrc[sx >> 3] & (0x80 >> (sx & 7))) != 0;
                g_rowBuf[dx] = on ? fg : bg;
              }
              tft.drawRGBBitmap(dstX, dstY + dy, g_rowBuf, drawW, 1);
            }
          } else {
            // Convert Big-Endian RGB565 bytes from Rgb565Engine into host uint16_t rows (aspect-fit scaled)
            for (int dy = 0; dy < drawH; dy++) {
              int sy = (dy * ah) / drawH;
              const uint8_t* rowSrc = ptr + (sy * aw) * 2;
              for (int dx = 0; dx < drawW; dx++) {
                int sx = (dx * aw) / drawW;
                g_rowBuf[dx] = ((uint16_t)rowSrc[sx * 2] << 8) | rowSrc[sx * 2 + 1];
              }
              tft.drawRGBBitmap(dstX, dstY + dy, g_rowBuf, drawW, 1);
            }
          }
          if (animCurFrame + 1 < g_animCfg.frameCount) {
            animCurFrame++;
          } else if (g_animCfg.loop) {
            animCurFrame = 0;
          }
        }
      }
      vTaskDelay(pdMS_TO_TICKS(10));
      continue;
    }
    animCleared = false;

    RobotState s = g_state;
    bool mouth = g_speakingMouth;
    bool fresh = g_stateDirty || (s != lastState) || (s == STATE_UNDERSTANDING && mouth != lastMouth);
    if (fresh) {
      g_stateDirty = false;
      lastState = s;
      lastMouth = mouth;
      tft.fillRect(0, 0, SCREEN_W, 206, COL_BG);
      lastDrift = 999;
      lastBlink = -1;
      g_captionDirty = true;
    }

    if (s == STATE_STANDBY) {
      int phase = tick % 60;
      int drift = (phase > 18 && phase < 32) ? 6 : ((phase > 36 && phase < 48) ? -6 : 0);
      int blink = (phase == 54 || phase == 57) ? 1 : ((phase == 55 || phase == 56) ? 2 : 0);
      if (fresh || drift != lastDrift || blink != lastBlink) {
        lastDrift = drift; lastBlink = blink;
        tft.fillRect(0, 0, SCREEN_W, 206, COL_BG);
        int h = (blink == 0) ? EH : (blink == 1 ? 22 : 6);
        int r = (h > 20) ? ER : 3;
        tft.fillRoundRect(LX + drift - EW / 2, EYE_Y - h / 2, EW, h, r, COL_CYAN);
        tft.fillRoundRect(RX + drift - EW / 2, EYE_Y - h / 2, EW, h, r, COL_CYAN);
        tft.drawFastHLine(142, 162, 36, COL_CYAN);
      }
    } else if (s == STATE_LISTENING) {
      if (fresh) {
        tft.fillRoundRect(LX - 30, EYE_Y - 41, 60, 74, 18, COL_LISTEN);
        tft.fillRoundRect(RX - 30, EYE_Y - 41, 60, 74, 18, COL_LISTEN);
        tft.fillRoundRect(150, 156, 20, 14, 7, COL_LISTEN);
      }
      float lvl = fminf(g_audioLevel * 1.4f, 1.0f);
      for (int i = 0; i < 4; i++) {
        int h = 8 + (int)((0.35f + lvl * 0.65f) * 28.0f * (0.5f + 0.5f * sinf(tick * 0.45f + i * 0.9f)));
        int lbx = 22 + i * 10, rbx = SCREEN_W - 28 - i * 10;
        tft.fillRect(lbx, 62, 6, 68, COL_BG);
        tft.fillRect(rbx, 62, 6, 68, COL_BG);
        tft.fillRoundRect(lbx, 96 - h / 2, 6, h, 3, COL_LISTEN);
        tft.fillRoundRect(rbx, 96 - h / 2, 6, h, 3, COL_LISTEN);
      }
    } else {
      if (mouth) {
        if (fresh) {
          tft.fillRoundRect(LX - EW / 2, EYE_Y - 37, EW, 62, ER, COL_CYAN);
          tft.fillRoundRect(RX - EW / 2, EYE_Y - 37, EW, 62, ER, COL_CYAN);
        }
        float lvl = fmaxf(0.10f, fminf(g_audioLevel * 1.8f, 1.0f));
        tft.fillRect(105, 144, 110, 46, COL_BG);
        for (int i = 0; i < 7; i++) {
          float w = 0.5f + 0.5f * sinf(tick * 0.65f + i * 0.9f);
          int h = 6 + (int)(lvl * w * 32.0f);
          tft.fillRoundRect(114 + i * 14, 167 - h / 2, 10, h, 4, COL_CYAN);
        }
      } else {
        if (fresh) {
          tft.fillRoundRect(LX - 16, EYE_Y - 37, 48, 54, 14, COL_THINK);
          tft.fillRoundRect(RX - 16, EYE_Y - 37, 48, 54, 14, COL_THINK);
          tft.fillRoundRect(138, 160, 44, 5, 2, COL_THINK);
        }
        int active = (tick / 4) % 3;
        for (int i = 0; i < 3; i++) {
          int dx = 132 + i * 28;
          tft.fillCircle(dx, 180, 7, COL_BG);
          tft.fillCircle(dx, 186, 7, COL_BG);
          tft.fillCircle(dx, (i == active) ? 180 : 186, 6, (i == active) ? COL_WHITE : COL_THINK);
        }
      }
    }

    if (g_captionDirty) {
      uint16_t col = (s == STATE_LISTENING) ? COL_LISTEN : ((s == STATE_UNDERSTANDING && !mouth) ? COL_THINK : COL_CYAN);
      drawCaptionBar(col);
    }
    tick++;
    vTaskDelay(pdMS_TO_TICKS(50));
  }
}

// -------- Audio Playback Task (Core 1, drains 24 kHz PSRAM Ring Buffer -> MAX98357A) --------
static void audioPlayTask(void* param) {
  uint8_t chunk[1024];
  while (true) {
    size_t got = ringPop(chunk, sizeof(chunk));
    if (got >= 2) {
      int samples = got / 2;
      int16_t* src = (int16_t*)chunk;
      double sumSq = 0.0;
      for (int i = 0; i < samples; i++) {
        int32_t v = (int32_t)((float)src[i] * g_volume);
        if (v > 32767) v = 32767;
        if (v < -32768) v = -32768;
        g_spkOut[i] = (int16_t)v;
        sumSq += (double)v * (double)v;
      }
      float rms = sqrtf((float)(sumSq / samples));
      g_audioLevel = g_audioLevel * 0.4f + fminf(rms / 6500.0f, 1.0f) * 0.6f;
      g_speakingMouth = true;
      i2s_amp.write((uint8_t*)g_spkOut, samples * 2);
    } else {
      if (!g_ttsStreaming && g_ringCount == 0 && g_speakingMouth) {
        g_speakingMouth = false;
        g_audioLevel = 0.0f;
        setRobotState(STATE_STANDBY, "STANDBY");
      }
      vTaskDelay(pdMS_TO_TICKS(5));
    }
  }
}

// -------- WebSocket Event Handler (Binary LBRA + Control JSON) --------
static void onWsEvent(WStype_t type, uint8_t* payload, size_t length) {
  switch (type) {
    case WStype_CONNECTED:
      g_wsConnected = true;
      Serial.println("[WSS] Connected to Cloudflare AudioRelay DO!");
      break;
    case WStype_DISCONNECTED:
      g_wsConnected = false;
      g_ttsStreaming = false;
      Serial.println("[WSS] Disconnected");
      break;
    case WStype_TEXT: {
      JsonDocument doc;
      if (deserializeJson(doc, payload, length) != DeserializationError::Ok) break;
      const char* msgType = doc["type"] | "";
      if (strcmp(msgType, "voice_sync") == 0) {
        g_activeVoiceName = String(doc["voiceName"] | doc["voiceId"] | "Kokoro");
        Serial.printf("[VOICE] Synced from phone -> %s\n", g_activeVoiceName.c_str());
      } else if (strcmp(msgType, "tts_start") == 0) {
        g_ttsStreaming = true;
        g_speakingMouth = true;
        ringClear();
        setRobotState(STATE_UNDERSTANDING, g_activeVoiceName.c_str());
        Serial.println("[TTS] Phone started Kokoro stream");
      } else if (strcmp(msgType, "tts_end") == 0) {
        g_ttsStreaming = false;
        Serial.println("[TTS] Phone finished Kokoro stream");
      } else if (strcmp(msgType, "tts_error") == 0) {
        g_ttsStreaming = false;
        g_speakingMouth = false;
        Serial.printf("[TTS] Phone error: %s\n", doc["error"] | "unknown");
        setRobotState(STATE_STANDBY, "STANDBY");
      }
      break;
    }
    case WStype_BIN: {
      if (length < LBRA_HEADER_SIZE) break;
      if (payload[0] != 'L' || payload[1] != 'B' || payload[2] != 'R' || payload[3] != 'A') break;
      uint8_t pktType = payload[5];
      uint32_t seq = (uint32_t)payload[8] | ((uint32_t)payload[9] << 8) |
                     ((uint32_t)payload[10] << 16) | ((uint32_t)payload[11] << 24);
      if (pktType == LBRA_TYPE_SYNC) {
        ringClear();
        g_hasLastSeq = false;
        g_ttsStreaming = true;
      } else if (pktType == LBRA_TYPE_STOP) {
        g_ttsStreaming = false;
        ringClear();
      } else if (pktType == LBRA_TYPE_AUDIO && length > LBRA_HEADER_SIZE) {
        if (g_hasLastSeq && seq > g_lastSeq + 1) g_packetsDropped += (seq - g_lastSeq - 1);
        g_lastSeq = seq;
        g_hasLastSeq = true;
        g_packetsRx++;
        ringPush(payload + LBRA_HEADER_SIZE, length - LBRA_HEADER_SIZE);
      }
      break;
    }
    default: break;
  }
}

// -------- Identity, Pairing & Relay Join --------
static void ensureIdentity() {
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_WIFI_STA);
  char idBuf[40];
  snprintf(idBuf, sizeof(idBuf), "nasha-esp32-%02x%02x%02x%02x", mac[2], mac[3], mac[4], mac[5]);
  g_profileId = String(idBuf);

  // Reuse the "nasha" NVS namespace so dev_secret matches the existing Cloudflare KV profile
  prefs.begin("nasha", false);
  g_deviceSecret = prefs.getString("dev_secret", "");
  if (g_deviceSecret.length() < 16) {
    uint8_t rnd[16]; esp_fill_random(rnd, sizeof(rnd));
    char secBuf[33];
    for (int i = 0; i < 16; i++) sprintf(secBuf + i * 2, "%02x", rnd[i]);
    secBuf[32] = '\0';
    g_deviceSecret = String(secBuf);
    prefs.putString("dev_secret", g_deviceSecret);
  }
  prefs.end();

  prefs.begin("nasha_remote", false);
  g_deviceId = prefs.getString("device_id", "");
  g_deviceToken = prefs.getString("device_token", "");
  prefs.end();
}

static bool registerAndPrintPairingCode(bool refreshCode = false) {
  if (g_deviceId.isEmpty()) {
    uint8_t mac[6]; esp_read_mac(mac, ESP_MAC_WIFI_STA);
    char dBuf[40];
    snprintf(dBuf, sizeof(dBuf), "nasha-esp32-%02x%02x%02x%02x", mac[2], mac[3], mac[4], mac[5]);
    g_deviceId = String(dBuf);
  }
  if (g_deviceToken.length() < 16) {
    uint8_t rnd[16]; esp_fill_random(rnd, sizeof(rnd));
    char tBuf[33];
    for (int i = 0; i < 16; i++) sprintf(tBuf + i * 2, "%02x", rnd[i]);
    tBuf[32] = '\0';
    g_deviceToken = String(tBuf);
    prefs.begin("nasha_remote", false);
    prefs.putString("device_id", g_deviceId);
    prefs.putString("device_token", g_deviceToken);
    prefs.end();
  }

  WiFiClientSecure client; client.setCACert(CLOUDFLARE_ROOT_CA);
  HTTPClient http;
  if (!http.begin(client, String(WORKER_BASE) + "/audio/pair")) return false;
  http.addHeader("Content-Type", "application/json");
  http.addHeader("X-LoveBot-Device-Id", g_deviceId);
  http.addHeader("X-LoveBot-Device-Token", g_deviceToken);
  JsonDocument req;
  req["deviceId"] = g_deviceId;
  req["deviceToken"] = g_deviceToken;
  req["deviceName"] = DEVICE_NAME;
  req["refreshCode"] = refreshCode;
  String body; serializeJson(req, body);
  int code = http.POST(body);
  String resp = http.getString();
  http.end();
  Serial.printf("[PAIR] register HTTP %d -> %s\n", code, resp.c_str());
  if (code == 200) {
    JsonDocument doc;
    if (deserializeJson(doc, resp) == DeserializationError::Ok) {
      String pcode = String(doc["pairingCode"] | "");
      if (pcode.length() == 6) {
        String label = "PAIR CODE: " + pcode;
        setCaption(label.c_str());
        Serial.printf("\n>>> ENTER THIS CODE IN APP VOICE SETTINGS: %s <<<\n\n", pcode.c_str());
        return true;
      }
      if (doc["paired"] | false) {
        Serial.println("[PAIR] Already paired!");
        return true;
      }
    }
  }
  return false;
}

static bool joinRelaySession() {
  if (g_deviceId.isEmpty() || g_deviceToken.isEmpty()) {
    registerAndPrintPairingCode(true);
    return false;
  }
  WiFiClientSecure client; client.setCACert(CLOUDFLARE_ROOT_CA);
  HTTPClient http;
  if (!http.begin(client, String(WORKER_BASE) + "/audio/session/join")) return false;
  http.addHeader("Content-Type", "application/json");
  http.addHeader("X-LoveBot-Device-Id", g_deviceId);
  http.addHeader("X-LoveBot-Device-Token", g_deviceToken);
  int code = http.POST("{}");
  String body = http.getString();
  http.end();
  Serial.printf("[WSS] join HTTP %d -> %s\n", code, body.c_str());
  if (code != 200) {
    if (body.indexOf("NOT_PAIRED") >= 0 || body.indexOf("DEVICE_NOT_FOUND") >= 0 ||
        body.indexOf("UNPAIRED") >= 0 || code == 401 || code == 403 || code == 404) {
      registerAndPrintPairingCode(false);
    }
    return false;
  }
  JsonDocument doc;
  if (deserializeJson(doc, body) != DeserializationError::Ok) return false;
  String wsPath = String(doc["wsPath"] | "");
  String wsTicket = String(doc["wsTicket"] | "");
  if (wsPath.isEmpty() || wsTicket.isEmpty()) {
    Serial.println("[WSS] No active phone bridge session yet — tap 'Start Remote Bridge' in app Voice Settings");
    return false;
  }

  static String g_authHeader;
  g_authHeader = "Authorization: Bearer " + wsTicket;
  // Links2004 WebSocketsClient: use beginSslWithCA (beginSSL expects a SHA-1 fingerprint, not a PEM CA!)
  webSocket.beginSslWithCA(RELAY_HOST, RELAY_PORT, wsPath.c_str(), CLOUDFLARE_ROOT_CA, "");
  webSocket.setExtraHeaders(g_authHeader.c_str());
  webSocket.onEvent(onWsEvent);
  webSocket.setReconnectInterval(5000);
  Serial.printf("[WSS] Joining session path=%s (beginSslWithCA)\n", wsPath.c_str());
  return true;
}

static void pairWithCode(const String& code6) {
  WiFiClientSecure client; client.setCACert(CLOUDFLARE_ROOT_CA);
  HTTPClient http;
  if (!http.begin(client, String(WORKER_BASE) + "/audio/pair")) return;
  http.addHeader("Content-Type", "application/json");
  JsonDocument req;
  req["pairingCode"] = code6;
  req["deviceName"] = DEVICE_NAME;
  String body; serializeJson(req, body);
  int code = http.POST(body);
  String resp = http.getString();
  http.end();
  Serial.printf("[PAIR] HTTP %d -> %s\n", code, resp.c_str());
  if (code == 200) {
    JsonDocument doc;
    if (deserializeJson(doc, resp) == DeserializationError::Ok) {
      g_deviceId = String(doc["deviceId"] | "");
      g_deviceToken = String(doc["deviceToken"] | "");
      prefs.begin("nasha_remote", false);
      prefs.putString("device_id", g_deviceId);
      prefs.putString("device_token", g_deviceToken);
      prefs.end();
      Serial.printf("[PAIR] SUCCESS! deviceId=%s\n", g_deviceId.c_str());
      joinRelaySession();
    }
  }
}

// -------- Ask Gemma via /esp32/talk (JSON) -> Request Local Kokoro on Android --------
static void sendTtsRequestToPhone(const String& text) {
  if (!g_wsConnected) {
    Serial.println("[TTS] Android phone bridge offline — cannot stream Kokoro voice");
    setRobotState(STATE_STANDBY, "Phone offline");
    return;
  }
  JsonDocument req;
  req["type"] = "tts_request";
  req["requestId"] = String(millis());
  req["text"] = text;
  req["sampleRate"] = PLAY_SAMPLE_RATE;
  String out; serializeJson(req, out);
  webSocket.sendTXT(out);
  Serial.printf("[TTS] Sent tts_request to Android phone (%u chars)\n", (unsigned)text.length());
}

static void talkViaAndroidKokoro(const String& userMessage) {
  setRobotState(STATE_UNDERSTANDING, "UNDERSTANDING...");
  Serial.printf("[USER] %s\n", userMessage.c_str());

  WiFiClientSecure client; client.setCACert(CLOUDFLARE_ROOT_CA);
  HTTPClient http;
  if (!http.begin(client, String(WORKER_BASE) + "/esp32/talk")) return;
  http.setTimeout(25000);
  http.addHeader("Content-Type", "application/json");
  http.addHeader("X-LoveBot-Profile-Id", g_profileId);
  http.addHeader("X-LoveBot-Device-Secret", g_deviceSecret);

  JsonDocument req;
  req["message"] = userMessage;
  req["format"] = "json"; // Get reply text ONLY; Android phone generates Kokoro-82M!
  req["languageTag"] = "en-US";
  String body; serializeJson(req, body);

  int code = http.POST(body);
  String resp = http.getString();
  http.end();
  if (code != 200) {
    Serial.printf("[AI] HTTP %d -> %s\n", code, resp.c_str());
    setRobotState(STATE_STANDBY, "STANDBY");
    return;
  }
  JsonDocument doc;
  if (deserializeJson(doc, resp) == DeserializationError::Ok) {
    String reply = String(doc["reply"] | "");
    if (reply.length() > 0) {
      Serial.printf("[NASHA] %s\n", reply.c_str());
      setCaption(reply.substring(0, 48).c_str());
      sendTtsRequestToPhone(reply);
    }
  }
}

// -------- Mic Capture & Serial/Touch --------
static void writeWavHeader(uint8_t* hdr, uint32_t dataBytes, uint32_t sr) {
  uint32_t chunkSize = 36 + dataBytes, byteRate = sr * 2, sub1 = 16;
  uint16_t align = 2, bits = 16, fmt = 1, ch = 1;
  memcpy(hdr, "RIFF", 4); memcpy(hdr + 4, &chunkSize, 4); memcpy(hdr + 8, "WAVEfmt ", 8);
  memcpy(hdr + 16, &sub1, 4); memcpy(hdr + 20, &fmt, 2); memcpy(hdr + 22, &ch, 2);
  memcpy(hdr + 24, &sr, 4); memcpy(hdr + 28, &byteRate, 4); memcpy(hdr + 32, &align, 2);
  memcpy(hdr + 34, &bits, 2); memcpy(hdr + 36, "data", 4); memcpy(hdr + 40, &dataBytes, 4);
}

static float readMicChunk(int16_t* out, int* outN) {
  size_t b = i2s_mic.readBytes((char*)g_micRaw, sizeof(g_micRaw));
  int n = b / 4;
  if (n <= 0) { *outN = 0; return 0.0f; }
  double sq = 0.0;
  for (int i = 0; i < n; i++) {
    int32_t s = g_micRaw[i] >> 14;
    if (s > 32767) s = 32767; else if (s < -32768) s = -32768;
    g_dcOffset = g_dcOffset * 0.995f + (float)s * 0.005f;
    float c = (float)s - g_dcOffset;
    out[i] = (int16_t)c;
    sq += c * c;
  }
  *outN = n;
  return sqrtf((float)(sq / n));
}

static void pollInputs() {
  unsigned long now = millis();
  for (int i = 0; i < 4; i++) {
    bool hi = digitalRead(TOUCH_PINS[i]) == HIGH;
    if (hi && !g_prevTouch[i] && (now - g_lastTouchMs[i] >= 400)) {
      g_lastTouchMs[i] = now;
      if (i == 0) g_forceListen = true;
      else if (i == 1) {
        g_stopRequested = true;
        g_ttsStreaming = false;
        g_animPlaying = false;
        g_stateDirty = true;
        ringClear();
        if (g_wsConnected) webSocket.sendTXT("{\"type\":\"tts_cancel\",\"reason\":\"touch_stop\"}");
      }
    }
    g_prevTouch[i] = hi;
  }
  while (Serial.available()) {
    char c = Serial.read();
    if (c == '\n' || c == '\r') {
      g_serialLine.trim();
      if (g_serialLine.startsWith("pair ")) {
        pairWithCode(g_serialLine.substring(5));
      } else if (g_serialLine == "code") {
        registerAndPrintPairingCode(true);
      } else if (g_serialLine == "w") g_forceListen = true;
      else if (g_serialLine == "anim off") {
        g_animPlaying = false;
        g_stateDirty = true;
        Serial.println("[ANIM] Stopped -> returning to Nasha face");
      }
      else if (g_serialLine == "s") {
        g_stopRequested = true; g_ttsStreaming = false; g_animPlaying = false; g_stateDirty = true; ringClear();
        if (g_wsConnected) webSocket.sendTXT("{\"type\":\"tts_cancel\",\"reason\":\"serial_stop\"}");
      } else if (g_serialLine == "+") g_volume = fminf(g_volume + 0.1f, 1.0f);
      else if (g_serialLine == "-") g_volume = fmaxf(g_volume - 0.1f, 0.1f);
      else if (g_serialLine.length() > 0) g_pendingTextQuery = g_serialLine;
      g_serialLine = "";
    } else if (g_serialLine.length() < 240) g_serialLine += c;
  }
}

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println("\n=== Nasha Remote Robot (Android Kokoro-82M Bridge) ===");

  for (int i = 0; i < 4; i++) pinMode(TOUCH_PINS[i], INPUT_PULLDOWN);
  pinMode(TFT_CS, OUTPUT); digitalWrite(TFT_CS, HIGH);
  pinMode(T_CS, OUTPUT);   digitalWrite(T_CS, HIGH);
  pinMode(SD_CS, OUTPUT);  digitalWrite(SD_CS, HIGH);

  SPI.begin(TFT_SCK, TFT_MISO, TFT_MOSI, TFT_CS);
  tft.begin();
  // Landscape 320x240 with J4 (4-pin SD) on LEFT and J2 (14-pin header) on RIGHT:
  // setRotation(1) sets MV=1 (MADCTL=0x28 BGR). Use 0x20 ONLY to clear BGR if Red/Blue are swapped.
  // Do NOT write 0x40 after setRotation(3) — 0x40 clears MV (back to 240x320 portrait) and sets MX (mirror).
  tft.setRotation(1);
  uint8_t m = 0x20; // MV=1 (320x240 landscape), MX=0 (no mirror), RGB order
  tft.sendCommand(ILI9341_MADCTL, &m, 1);
  tft.fillScreen(ILI9341_BLACK);
  tft.setTextWrap(false);

  xTaskCreatePinnedToCore(displayTask, "NashaDisp", 6144, nullptr, 1, nullptr, 0);

  g_wavBuf = (uint8_t*)ps_malloc(WAV_HEADER_SIZE + MAX_RECORD_SAMPLES * 2);
  g_ringBuf = (uint8_t*)ps_malloc(RING_CAPACITY);
  if (!g_wavBuf || !g_ringBuf) {
    Serial.println("[FATAL] PSRAM alloc failed (enable OPI PSRAM)");
    while (true) delay(500);
  }

  i2s_mic.setPins(MIC_SCK, MIC_WS, -1, MIC_SD);
  i2s_mic.begin(I2S_MODE_STD, MIC_SAMPLE_RATE, I2S_DATA_BIT_WIDTH_32BIT, I2S_SLOT_MODE_MONO, I2S_STD_SLOT_LEFT);

  i2s_amp.setPins(AMP_BCLK, AMP_LRC, AMP_DIN, -1);
  i2s_amp.begin(I2S_MODE_STD, PLAY_SAMPLE_RATE, I2S_DATA_BIT_WIDTH_16BIT, I2S_SLOT_MODE_MONO, I2S_STD_SLOT_BOTH);

  xTaskCreatePinnedToCore(audioPlayTask, "NashaPlay", 6144, nullptr, 2, nullptr, 1);

  ensureIdentity();
  WiFi.mode(WIFI_STA); WiFi.setSleep(false); WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  unsigned long st = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - st < 20000) delay(300);
  Serial.printf("[WIFI] %s IP=%s\n", WiFi.status() == WL_CONNECTED ? "OK" : "FAIL", WiFi.localIP().toString().c_str());

  if (WiFi.status() == WL_CONNECTED) {
    joinRelaySession();
    animServer.begin();
    Serial.printf("[ANIM] Beam Wi-Fi receiver listening at http://%s/upload\n", WiFi.localIP().toString().c_str());
  }
  setRobotState(STATE_STANDBY, "STANDBY");
  Serial.println("[READY] Commands: pair <CODE> | type any sentence | w=wake | s=stop | anim off | +/-=vol");
}

void loop() {
  pollInputs();
  webSocket.loop();
  if (WiFi.status() == WL_CONNECTED) handleAnimHttpClient();

  unsigned long now = millis();
  if (WiFi.status() == WL_CONNECTED && !g_wsConnected && !g_deviceId.isEmpty() && now - g_lastWsJoinAttemptMs > 10000) {
    g_lastWsJoinAttemptMs = now;
    joinRelaySession();
  }
  if (g_wsConnected && now - g_lastHeartbeatMs > 20000) {
    g_lastHeartbeatMs = now;
    String hb = String("{\"type\":\"receiver_telemetry\",\"receiving\":") + (g_ttsStreaming ? "true" : "false") +
                ",\"playing\":" + (g_speakingMouth ? "true" : "false") +
                ",\"packetsRx\":" + g_packetsRx + ",\"packetsDropped\":" + g_packetsDropped +
                ",\"sampleRate\":" + PLAY_SAMPLE_RATE + "}";
    webSocket.sendTXT(hb);
  }

  if (g_pendingTextQuery.length() > 0) {
    String q = g_pendingTextQuery; g_pendingTextQuery = "";
    talkViaAndroidKokoro(q);
    return;
  }

  if (g_forceListen) {
    g_forceListen = false;
    setRobotState(STATE_LISTENING, "LISTENING...");
    int16_t* pcm = (int16_t*)(g_wavBuf + WAV_HEADER_SIZE);
    size_t rec = 0; bool started = false;
    unsigned long t0 = millis(), tLast = millis();
    int16_t ch[MIC_CHUNK_SAMPLES];
    while (rec + MIC_CHUNK_SAMPLES <= MAX_RECORD_SAMPLES) {
      pollInputs(); webSocket.loop();
      int n = 0; float rms = readMicChunk(ch, &n);
      if (n <= 0) continue;
      g_audioLevel = fminf(rms / 2800.0f, 1.0f);
      bool voice = rms > g_vadThresh;
      if (!started) {
        if (voice) { started = true; tLast = millis(); }
        else if (millis() - t0 > 7000) break;
        else continue;
      }
      memcpy(pcm + rec, ch, n * 2); rec += n;
      if (voice) tLast = millis();
      if (millis() - tLast >= SILENCE_LISTEN_MS) break;
    }
    g_audioLevel = 0.0f;
    if (rec >= (MIC_SAMPLE_RATE * MIN_SPEECH_MS) / 1000) {
      setRobotState(STATE_UNDERSTANDING, "UNDERSTANDING...");
      writeWavHeader(g_wavBuf, rec * 2, MIC_SAMPLE_RATE);
      WiFiClientSecure cli; cli.setCACert(CLOUDFLARE_ROOT_CA);
      HTTPClient http;
      if (http.begin(cli, String(WORKER_BASE) + "/esp32/stt")) {
        http.addHeader("Content-Type", "audio/wav");
        http.addHeader("X-LoveBot-Profile-Id", g_profileId);
        http.addHeader("X-LoveBot-Device-Secret", g_deviceSecret);
        int c = http.POST(g_wavBuf, WAV_HEADER_SIZE + rec * 2);
        String b = http.getString(); http.end();
        JsonDocument d;
        if (c == 200 && deserializeJson(d, b) == DeserializationError::Ok) {
          String txt = String(d["text"] | ""); txt.trim();
          if (txt.length() > 0) { talkViaAndroidKokoro(txt); return; }
        }
      }
    }
    setRobotState(STATE_STANDBY, "STANDBY");
  }
}
