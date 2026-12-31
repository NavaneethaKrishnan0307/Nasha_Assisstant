// =====================================================================
// Nasha Robot - Stage 4: MAX98357A I2S Speaker Verification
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

// -------- Verified MAX98357A Amp Pins (I2S TX, 5V rail, Common GND) --------
#define AMP_LRC   16
#define AMP_BCLK  17
#define AMP_DIN   18

static const uint32_t SAMPLE_RATE = 16000;
static const size_t   CHUNK_SAMPLES = 256;

Adafruit_ILI9341 tft(&SPI, TFT_DC, TFT_CS, TFT_RST);
I2SClass i2s_amp;

static int16_t outBuf[CHUNK_SAMPLES];
static float volume = 0.25f; // Start safe at 25% to prevent clipping/distortion

// Colors (RGB565)
static const uint16_t COL_BG    = 0x0000;
static const uint16_t COL_CYAN  = 0x07FF;
static const uint16_t COL_GREEN = 0x07E0;
static const uint16_t COL_RED   = 0xF800;
static const uint16_t COL_MUTED = 0x4208;
static const uint16_t COL_WHITE = 0xFFFF;

static const int SCREEN_W = 320;
static const int SCREEN_H = 240;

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
  tft.print("STAGE 4: MAX98357A AMP");
  tft.drawFastHLine(16, 38, SCREEN_W - 32, COL_MUTED);

  // Simple Nasha eyes
  tft.fillRoundRect(76, 56, 48, 56, 14, COL_CYAN);
  tft.fillRoundRect(196, 56, 48, 56, 14, COL_CYAN);

  tft.drawFastHLine(16, 204, SCREEN_W - 32, COL_MUTED);
  tft.setTextSize(1);
  tft.setTextColor(COL_WHITE, COL_BG);
  tft.setCursor(16, 214);
  tft.print("Serial: 1=Chime  2=440Hz  3=Sweep  +/-=Volume");
}

static void drawMouthLevel(float normLevel) {
  tft.fillRect(100, 134, 120, 44, COL_BG);
  for (int i = 0; i < 7; i++) {
    float weight = 1.0f - fabsf((float)i - 3.0f) * 0.18f;
    int h = 6 + (int)(normLevel * weight * 30.0f);
    if (h > 36) h = 36;
    int x = 112 + i * 14;
    tft.fillRoundRect(x, 156 - h / 2, 10, h, 4, COL_CYAN);
  }
}

static void drawStatusLine(const char* text) {
  tft.fillRect(16, 182, 288, 18, COL_BG);
  tft.setTextSize(1);
  tft.setTextColor(COL_GREEN, COL_BG);
  tft.setCursor(16, 186);
  tft.printf("%s | Volume: %.0f%%", text, volume * 100.0f);
}

static void playTone(float freqHz, uint32_t durationMs) {
  uint32_t totalSamples = (SAMPLE_RATE * durationMs) / 1000;
  float phase = 0.0f;
  float phaseStep = 2.0f * (float)M_PI * freqHz / (float)SAMPLE_RATE;
  uint32_t written = 0;

  while (written < totalSamples) {
    size_t n = CHUNK_SAMPLES;
    if (written + n > totalSamples) n = totalSamples - written;

    for (size_t i = 0; i < n; i++) {
      // Smooth fade-in/fade-out envelope (20ms) to avoid clicks/pops
      uint32_t idx = written + i;
      float env = 1.0f;
      if (idx < 320) env = (float)idx / 320.0f;
      else if (totalSamples - idx < 320) env = (float)(totalSamples - idx) / 320.0f;

      float s = sinf(phase) * env * volume * 32767.0f;
      outBuf[i] = (int16_t)s;
      phase += phaseStep;
      if (phase >= 2.0f * (float)M_PI) phase -= 2.0f * (float)M_PI;
    }

    i2s_amp.write((uint8_t*)outBuf, n * sizeof(int16_t));
    written += n;

    // Update mouth animation roughly every ~48ms
    if ((written / CHUNK_SAMPLES) % 3 == 0) {
      drawMouthLevel(fminf(volume * 1.6f, 1.0f));
    }
  }
  drawMouthLevel(0.0f);
}

static void playStartupChime() {
  Serial.println("[SPK] Playing startup chime (C5-E5-G5-C6)...");
  drawStatusLine("Playing chime...");
  playTone(523.25f, 140);
  playTone(659.25f, 140);
  playTone(783.99f, 140);
  playTone(1046.50f, 240);
  drawStatusLine("Ready");
}

static void playSweep() {
  Serial.println("[SPK] Playing frequency sweep (200Hz -> 2000Hz)...");
  drawStatusLine("Playing sweep...");
  uint32_t totalSamples = SAMPLE_RATE * 2;
  float phase = 0.0f;
  uint32_t written = 0;

  while (written < totalSamples) {
    size_t n = CHUNK_SAMPLES;
    if (written + n > totalSamples) n = totalSamples - written;

    for (size_t i = 0; i < n; i++) {
      float t = (float)(written + i) / (float)totalSamples;
      float freq = 200.0f + 1800.0f * t;
      phase += 2.0f * (float)M_PI * freq / (float)SAMPLE_RATE;
      if (phase >= 2.0f * (float)M_PI) phase -= 2.0f * (float)M_PI;
      outBuf[i] = (int16_t)(sinf(phase) * volume * 32767.0f);
    }

    i2s_amp.write((uint8_t*)outBuf, n * sizeof(int16_t));
    written += n;
    if ((written / CHUNK_SAMPLES) % 3 == 0) {
      drawMouthLevel(fminf(volume * 1.5f, 1.0f));
    }
  }
  drawMouthLevel(0.0f);
  drawStatusLine("Ready");
}

void setup() {
  Serial.begin(115200);
  delay(600);

  Serial.println();
  Serial.println("=== Nasha Robot - Stage 4: MAX98357A Speaker Test ===");
  initTft();

  // Initialize MAX98357A I2S TX (Core 3.x ESP_I2S API)
  i2s_amp.setPins(AMP_BCLK, AMP_LRC, AMP_DIN, -1);
  if (!i2s_amp.begin(I2S_MODE_STD,
                     SAMPLE_RATE,
                     I2S_DATA_BIT_WIDTH_16BIT,
                     I2S_SLOT_MODE_MONO,
                     I2S_STD_SLOT_BOTH)) {
    Serial.println("[ERROR] MAX98357A I2S init failed!");
    tft.setTextSize(2);
    tft.setTextColor(COL_RED, COL_BG);
    tft.setCursor(16, 150);
    tft.print("AMP INIT FAILED!");
    while (true) delay(100);
  }

  Serial.println("[OK] MAX98357A Amp initialized (LRC=16, BCLK=17, DIN=18, 16kHz 16-bit mono)");
  Serial.println("Commands: 1=Chime | 2=440Hz | 3=Sweep | +=Vol Up | -=Vol Down");
  drawMouthLevel(0.0f);
  playStartupChime();
}

void loop() {
  while (Serial.available()) {
    char c = Serial.read();
    if (c == '1') {
      playStartupChime();
    } else if (c == '2') {
      Serial.println("[SPK] Playing 440Hz tone (1s)...");
      drawStatusLine("Playing 440Hz...");
      playTone(440.0f, 1000);
      drawStatusLine("Ready");
    } else if (c == '3') {
      playSweep();
    } else if (c == '+' || c == '=') {
      volume = fminf(volume + 0.05f, 0.80f);
      Serial.printf("[SPK] Volume -> %.0f%%\n", volume * 100.0f);
      drawStatusLine("Volume updated");
    } else if (c == '-' || c == '_') {
      volume = fmaxf(volume - 0.05f, 0.05f);
      Serial.printf("[SPK] Volume -> %.0f%%\n", volume * 100.0f);
      drawStatusLine("Volume updated");
    }
  }
  delay(10);
}
