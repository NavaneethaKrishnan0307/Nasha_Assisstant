// =====================================================================
// Nasha Robot - Stage 3: INMP441 I2S Microphone Verification
// Board: ESP32-S3 Dev Module (16MB Flash, OPI PSRAM 8MB)
// Core:  ESP32 Arduino Core 3.x (<ESP_I2S.h>)
// Required Libraries: Adafruit GFX Library, Adafruit ILI9341
// =====================================================================

#include <SPI.h>
#include <Adafruit_GFX.h>
#include <Adafruit_ILI9341.h>
#include <ESP_I2S.h>
#include <math.h>

// -------- Verified TFT Pins (Stage 2) --------
#define TFT_CS    10
#define TFT_RST   8
#define TFT_DC    9
#define TFT_MOSI  11
#define TFT_SCK   12
#define TFT_MISO  13

// -------- Verified INMP441 Mic Pins (I2S RX, Left Channel, L/R -> GND) --------
#define MIC_WS    4
#define MIC_SCK   5
#define MIC_SD    6

static const uint32_t SAMPLE_RATE = 16000;
static const size_t   CHUNK_SAMPLES = 256; // 16 ms per chunk

Adafruit_ILI9341 tft(&SPI, TFT_DC, TFT_CS, TFT_RST);
I2SClass i2s_mic;

static int32_t rawBuf[CHUNK_SAMPLES];
static int16_t* psramTestBuf = nullptr;
static const size_t PSRAM_TEST_SAMPLES = SAMPLE_RATE * 3; // 3s @ 16kHz = 96 KB

// Colors (RGB565)
static const uint16_t COL_BG     = 0x0000;
static const uint16_t COL_CYAN   = 0x07FF;
static const uint16_t COL_GREEN  = 0x07E0;
static const uint16_t COL_AMBER  = 0xFD20;
static const uint16_t COL_RED    = 0xF800;
static const uint16_t COL_MUTED  = 0x4208;
static const uint16_t COL_WHITE  = 0xFFFF;

static const int SCREEN_W = 320;
static const int SCREEN_H = 240;

// Simple DC offset tracker & VAD threshold
static float dcOffset = 0.0f;
static float noiseFloor = 80.0f;
static float vadThreshold = 350.0f;
static unsigned long lastUiMs = 0;
static unsigned long lastSerialMs = 0;
static uint32_t maxPeak = 0;
static float latestRms = 0.0f;
static bool speechActive = false;

static void initTft() {
  SPI.begin(TFT_SCK, TFT_MISO, TFT_MOSI, TFT_CS);
  tft.begin();
  tft.setRotation(3);
  uint8_t m = 0xC8; // Verified Stage 2 landscape fix (MV=0, MX|MY|BGR)
  tft.sendCommand(ILI9341_MADCTL, &m, 1);
  tft.fillScreen(ILI9341_BLACK);
  tft.setTextWrap(false);

  tft.drawRect(0, 0, SCREEN_W, SCREEN_H, COL_MUTED);
  tft.setTextSize(2);
  tft.setTextColor(COL_CYAN, COL_BG);
  tft.setCursor(16, 14);
  tft.print("STAGE 3: INMP441 MIC");
  tft.drawFastHLine(16, 38, SCREEN_W - 32, COL_MUTED);

  // Meter frame
  tft.drawRoundRect(16, 92, 288, 36, 6, COL_WHITE);
  tft.setTextSize(1);
  tft.setTextColor(COL_MUTED, COL_BG);
  tft.setCursor(16, 134);
  tft.print("QUIET");
  tft.setCursor(256, 134);
  tft.print("LOUD");

  tft.drawFastHLine(16, 204, SCREEN_W - 32, COL_MUTED);
  tft.setCursor(16, 214);
  tft.setTextColor(COL_WHITE, COL_BG);
  tft.print("Speak near the INMP441 mic to verify input.");
}

static void drawMeter(float rms, uint32_t peak, bool speaking) {
  // Status badge
  tft.fillRect(16, 50, 288, 30, COL_BG);
  tft.setTextSize(2);
  if (speaking) {
    tft.setTextColor(COL_GREEN, COL_BG);
    tft.setCursor(16, 54);
    tft.print("STATUS: SPEECH DETECTED");
  } else {
    tft.setTextColor(COL_CYAN, COL_BG);
    tft.setCursor(16, 54);
    tft.print("STATUS: LISTENING...   ");
  }

  // RMS horizontal meter (0..4000 mapped to 0..280 px)
  int barW = (int)(fminf(rms / 4000.0f, 1.0f) * 280.0f);
  uint16_t barCol = (barW > 220) ? COL_RED : (barW > 120 ? COL_AMBER : COL_GREEN);
  tft.fillRect(20, 96, 280, 28, COL_BG);
  if (barW > 0) {
    tft.fillRoundRect(20, 96, barW, 28, 4, barCol);
  }

  // Numeric telemetry
  tft.fillRect(16, 152, 288, 44, COL_BG);
  tft.setTextSize(2);
  tft.setTextColor(COL_WHITE, COL_BG);
  tft.setCursor(16, 156);
  tft.printf("RMS : %5.0f   PEAK: %5u", rms, peak);
  tft.setCursor(16, 178);
  tft.setTextSize(1);
  tft.setTextColor(COL_CYAN, COL_BG);
  tft.printf("Noise Floor: %.0f | VAD Thresh: %.0f | DC: %.0f",
             noiseFloor, vadThreshold, dcOffset);
}

void setup() {
  Serial.begin(115200);
  delay(600);

  Serial.println();
  Serial.println("=== Nasha Robot - Stage 3: INMP441 Mic Test ===");
  initTft();

  if (ESP.getPsramSize() > 0) {
    psramTestBuf = (int16_t*)ps_malloc(PSRAM_TEST_SAMPLES * sizeof(int16_t));
    Serial.printf("[PSRAM] %u bytes total | Audio buffer alloc: %s\n",
                  ESP.getPsramSize(), psramTestBuf ? "OK (96 KB)" : "FAILED");
  }

  // Initialize INMP441 I2S RX (Core 3.x ESP_I2S API)
  i2s_mic.setPins(MIC_SCK, MIC_WS, -1, MIC_SD);
  if (!i2s_mic.begin(I2S_MODE_STD,
                     SAMPLE_RATE,
                     I2S_DATA_BIT_WIDTH_32BIT,
                     I2S_SLOT_MODE_MONO,
                     I2S_STD_SLOT_LEFT)) {
    Serial.println("[ERROR] INMP441 I2S init failed!");
    tft.setTextSize(2);
    tft.setTextColor(COL_RED, COL_BG);
    tft.setCursor(16, 54);
    tft.print("MIC INIT FAILED!");
    while (true) delay(100);
  }

  Serial.println("[OK] INMP441 Mic initialized (WS=4, SCK=5, SD=6, 16kHz 32-bit mono LEFT)");
}

void loop() {
  size_t bytesRead = i2s_mic.readBytes((char*)rawBuf, sizeof(rawBuf));
  int samples = bytesRead / sizeof(int32_t);
  if (samples <= 0) return;

  double sumSq = 0.0;
  uint32_t peak = 0;

  for (int i = 0; i < samples; i++) {
    // INMP441 outputs 24-bit signed audio left-aligned in a 32-bit word.
    // Right-shift by 14 for clean speech headroom without clipping.
    int32_t s = rawBuf[i] >> 14;
    if (s > 32767) s = 32767;
    if (s < -32768) s = -32768;

    // Track and remove DC offset
    dcOffset = dcOffset * 0.995f + (float)s * 0.005f;
    float centered = (float)s - dcOffset;
    sumSq += centered * centered;

    uint32_t mag = (uint32_t)fabsf(centered);
    if (mag > peak) peak = mag;
  }

  float rms = sqrtf((float)(sumSq / samples));
  latestRms = latestRms * 0.6f + rms * 0.4f;
  if (peak > maxPeak) maxPeak = peak;

  // Slowly adapt noise floor when quiet
  if (!speechActive && latestRms < vadThreshold) {
    noiseFloor = noiseFloor * 0.98f + latestRms * 0.02f;
    vadThreshold = fmaxf(300.0f, noiseFloor * 3.2f);
  }
  speechActive = (latestRms > vadThreshold);

  unsigned long now = millis();
  if (now - lastUiMs >= 60) {
    lastUiMs = now;
    drawMeter(latestRms, maxPeak, speechActive);
    maxPeak = 0;
  }
  if (now - lastSerialMs >= 250) {
    lastSerialMs = now;
    Serial.printf("[MIC] RMS=%6.1f | Floor=%5.1f | Thresh=%5.1f | DC=%6.1f | %s\n",
                  latestRms, noiseFloor, vadThreshold, dcOffset,
                  speechActive ? "SPEECH" : "quiet");
  }
}
