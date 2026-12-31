// =====================================================================
// Nasha Robot - Stage 2: 2.4" ILI9341 SPI TFT + 7 Animated Expressions
// Board: ESP32-S3 Dev Module (16MB Flash, OPI PSRAM 8MB)
// Required Libraries (Arduino Library Manager):
//   - Adafruit GFX Library
//   - Adafruit ILI9341
// =====================================================================

#include <SPI.h>
#include <Adafruit_GFX.h>
#include <Adafruit_ILI9341.h>

// -------- Verified Pin Mapping (Stage 1) --------
#define TFT_CS    10
#define TFT_RST   8
#define TFT_DC    9
#define TFT_MOSI  11
#define TFT_SCK   12
#define TFT_MISO  13
// TFT_LED -> 3.3V via 100-220 ohm resistor

// Optional: 4x TTP223 Capacitive Touch Sensors (active HIGH)
#define TOUCH_HAPPY 1
#define TOUCH_ANGRY 2
#define TOUCH_CRY   7
#define TOUCH_LOOK  3

Adafruit_ILI9341 tft(&SPI, TFT_DC, TFT_CS, TFT_RST);

// Screen dimensions in landscape (rotation 3 or 1)
static const int SCREEN_W = 320;
static const int SCREEN_H = 240;

// Colors (RGB565)
static const uint16_t COL_BG      = 0x0000; // Black
static const uint16_t COL_CYAN    = 0x07FF; // Bright Cyan
static const uint16_t COL_LISTEN  = 0x07E8; // Mint Green
static const uint16_t COL_THINK   = 0xFD20; // Warm Amber
static const uint16_t COL_HAPPY   = 0xFFE0; // Soft Yellow
static const uint16_t COL_PINK    = 0xF8B2; // Blush Pink
static const uint16_t COL_ERROR   = 0xF800; // Red
static const uint16_t COL_SLEEP   = 0x53FF; // Dim Soft Blue
static const uint16_t COL_MUTED   = 0x4208; // Dark Gray
static const uint16_t COL_WHITE   = 0xFFFF;

enum RobotState {
  STATE_IDLE = 0,
  STATE_LISTENING,
  STATE_THINKING,
  STATE_SPEAKING,
  STATE_HAPPY,
  STATE_ERROR,
  STATE_SLEEPING,
  STATE_COUNT
};

static const char* STATE_NAMES[STATE_COUNT] = {
  "IDLE",
  "LISTENING",
  "THINKING",
  "SPEAKING",
  "HAPPY",
  "ERROR",
  "SLEEPING"
};

static RobotState currentState = STATE_IDLE;
static bool stateChanged = true;
static bool autoCycle = true;
// Exactly ONE setRotation() call is made in setup(): setRotation(3) for logical 320x240.
// If your panel's MADCTL MV bit is inverted (wraps at 240px on a 320px line), we clear MV below.
static const uint8_t MADCTL_MODES[4] = { 0xC0, 0x00, 0x40, 0x80 }; // MV=0 (native 320x240 candidates)
static uint8_t madctlIdx = 0;
static bool madctlBgr = true; // toggled via Serial 'b' if amber looks blue

static void applyMadctl() {
  uint8_t m = MADCTL_MODES[madctlIdx] | (madctlBgr ? 0x08 : 0x00);
  tft.sendCommand(ILI9341_MADCTL, &m, 1);
  tft.fillScreen(ILI9341_BLACK);
  stateChanged = true;
  Serial.printf("[TFT] MADCTL=0x%02X (BGR=%d) | width=%d, height=%d\n",
                m, madctlBgr ? 1 : 0, tft.width(), tft.height());
}

static unsigned long lastStateSwitchMs = 0;
static unsigned long lastFrameMs = 0;
static unsigned long animTick = 0;

static const unsigned long AUTO_CYCLE_MS = 4000;
static const unsigned long FRAME_INTERVAL_MS = 50; // ~20 FPS smooth animation

// Eye center geometry
static const int EYE_Y = 96;
static const int LEFT_EYE_X = 104;
static const int RIGHT_EYE_X = 216;
static const int EYE_W = 54;
static const int EYE_H = 66;
static const int EYE_R = 16;

// Track TTP223 edge state
static bool prevTouchState[4] = {false, false, false, false};
static const uint8_t TOUCH_PINS[4] = {TOUCH_HAPPY, TOUCH_ANGRY, TOUCH_CRY, TOUCH_LOOK};
static const char* TOUCH_NAMES[4] = {"HAPPY", "ANGRY", "CRY", "LOOK"};

// -------- Helper Drawing Routines --------
static void drawFooterLabel(const char* text, uint16_t color) {
  tft.fillRect(0, 206, SCREEN_W, SCREEN_H - 206, COL_BG);
  tft.drawFastHLine(24, 206, SCREEN_W - 48, COL_MUTED);
  tft.drawRect(0, 0, SCREEN_W, SCREEN_H, COL_MUTED); // 1px edge guide to verify 320x240 alignment
  tft.setTextWrap(false);
  tft.setTextSize(2);
  tft.setTextColor(color, COL_BG);
  int16_t x1, y1;
  uint16_t w, h;
  tft.getTextBounds(text, 0, 0, &x1, &y1, &w, &h);
  tft.setCursor((SCREEN_W - (int)w) / 2, 216);
  tft.print(text);
}

static void clearFaceArea() {
  tft.fillRect(0, 0, SCREEN_W, 206, COL_BG);
}

static void drawRoundedEye(int cx, int cy, int w, int h, int r, uint16_t color) {
  tft.fillRoundRect(cx - w / 2, cy - h / 2, w, h, r, color);
}

static void drawStateLabel() {
  uint16_t c = COL_CYAN;
  switch (currentState) {
    case STATE_IDLE:      c = COL_CYAN;   break;
    case STATE_LISTENING: c = COL_LISTEN; break;
    case STATE_THINKING:  c = COL_THINK;  break;
    case STATE_SPEAKING:  c = COL_CYAN;   break;
    case STATE_HAPPY:     c = COL_HAPPY;  break;
    case STATE_ERROR:     c = COL_ERROR;  break;
    case STATE_SLEEPING:  c = COL_SLEEP;  break;
    default: break;
  }
  drawFooterLabel(STATE_NAMES[currentState], c);
}

static void setState(RobotState s) {
  currentState = s;
  stateChanged = true;
  animTick = 0;
  lastStateSwitchMs = millis();
  Serial.printf("[TFT] State -> %s\n", STATE_NAMES[currentState]);
}

// -------- Per-State Frame Renderers --------
static void renderIdle(unsigned long tick) {
  // Periodic blink every ~60 ticks (3s)
  int phase = tick % 60;
  int driftX = 0;
  if (phase > 18 && phase < 32) driftX = 6;
  else if (phase > 36 && phase < 48) driftX = -6;

  static int lastDriftX = 999;
  static int lastBlink = -1;
  int blinkLevel = 0; // 0=open, 1=half, 2=closed
  if (phase == 54 || phase == 57) blinkLevel = 1;
  else if (phase == 55 || phase == 56) blinkLevel = 2;

  if (!stateChanged && driftX == lastDriftX && blinkLevel == lastBlink) return;
  lastDriftX = driftX;
  lastBlink = blinkLevel;

  clearFaceArea();
  int h = (blinkLevel == 0) ? EYE_H : (blinkLevel == 1 ? 22 : 6);
  drawRoundedEye(LEFT_EYE_X + driftX, EYE_Y, EYE_W, h, (h > 20 ? EYE_R : 3), COL_CYAN);
  drawRoundedEye(RIGHT_EYE_X + driftX, EYE_Y, EYE_W, h, (h > 20 ? EYE_R : 3), COL_CYAN);
  // Subtle neutral smile
  tft.drawFastHLine(142, 162, 36, COL_CYAN);
  tft.drawFastHLine(140, 161, 4, COL_CYAN);
  tft.drawFastHLine(176, 161, 4, COL_CYAN);
}

static void renderListening(unsigned long tick) {
  if (stateChanged) {
    clearFaceArea();
    drawRoundedEye(LEFT_EYE_X, EYE_Y - 4, EYE_W + 6, EYE_H + 8, 18, COL_LISTEN);
    drawRoundedEye(RIGHT_EYE_X, EYE_Y - 4, EYE_W + 6, EYE_H + 8, 18, COL_LISTEN);
    // Small attentive 'o' mouth
    tft.fillRoundRect(150, 156, 20, 14, 7, COL_LISTEN);
  }
  // Animated side audio wave bars
  int barCount = 4;
  for (int i = 0; i < barCount; i++) {
    int h = 10 + (int)(18.0f * (0.5f + 0.5f * sinf((tick * 0.45f) + i * 0.9f)));
    int lx = 24 + i * 10;
    int rx = SCREEN_W - 28 - i * 10;
    tft.fillRect(lx, 62, 6, 68, COL_BG);
    tft.fillRect(rx, 62, 6, 68, COL_BG);
    tft.fillRoundRect(lx, 96 - h / 2, 6, h, 3, COL_LISTEN);
    tft.fillRoundRect(rx, 96 - h / 2, 6, h, 3, COL_LISTEN);
  }
}

static void renderThinking(unsigned long tick) {
  if (stateChanged) {
    clearFaceArea();
    // Eyes looking up-right
    drawRoundedEye(LEFT_EYE_X + 8, EYE_Y - 10, EYE_W - 6, EYE_H - 12, 14, COL_THINK);
    drawRoundedEye(RIGHT_EYE_X + 8, EYE_Y - 10, EYE_W - 6, EYE_H - 12, 14, COL_THINK);
    // Flat thinking mouth
    tft.fillRoundRect(138, 160, 44, 5, 2, COL_THINK);
  }
  // Animated 3-dot bouncing loader above right eye
  int active = (tick / 5) % 3;
  for (int i = 0; i < 3; i++) {
    int dx = 132 + i * 28;
    int dy = 186;
    tft.fillCircle(dx, dy - 6, 7, COL_BG);
    tft.fillCircle(dx, dy, 7, COL_BG);
    int yOff = (i == active) ? -6 : 0;
    uint16_t col = (i == active) ? COL_WHITE : COL_THINK;
    tft.fillCircle(dx, dy + yOff, 6, col);
  }
}

static void renderSpeaking(unsigned long tick) {
  if (stateChanged) {
    clearFaceArea();
    drawRoundedEye(LEFT_EYE_X, EYE_Y - 6, EYE_W, EYE_H - 4, EYE_R, COL_CYAN);
    drawRoundedEye(RIGHT_EYE_X, EYE_Y - 6, EYE_W, EYE_H - 4, EYE_R, COL_CYAN);
  }
  // Simulated speech mouth equalizer (in Stage 9 this will sync with real I2S RMS)
  tft.fillRect(105, 146, 110, 44, COL_BG);
  for (int i = 0; i < 7; i++) {
    float wave = 0.5f + 0.5f * sinf(tick * 0.55f + i * 0.85f);
    int barH = 6 + (int)(wave * 28.0f);
    int x = 114 + i * 14;
    tft.fillRoundRect(x, 168 - barH / 2, 10, barH, 4, COL_CYAN);
  }
}

static void renderHappy(unsigned long tick) {
  if (stateChanged) {
    clearFaceArea();
    // Rosy cheeks
    tft.fillRoundRect(46, 122, 34, 14, 7, COL_PINK);
    tft.fillRoundRect(240, 122, 34, 14, 7, COL_PINK);
    // Happy curved arc eyes (thick chevron arcs)
    for (int i = 0; i < 5; i++) {
      tft.drawLine(LEFT_EYE_X - 28, EYE_Y + 6 + i, LEFT_EYE_X, EYE_Y - 22 + i, COL_HAPPY);
      tft.drawLine(LEFT_EYE_X, EYE_Y - 22 + i, LEFT_EYE_X + 28, EYE_Y + 6 + i, COL_HAPPY);
      tft.drawLine(RIGHT_EYE_X - 28, EYE_Y + 6 + i, RIGHT_EYE_X, EYE_Y - 22 + i, COL_HAPPY);
      tft.drawLine(RIGHT_EYE_X, EYE_Y - 22 + i, RIGHT_EYE_X + 28, EYE_Y + 6 + i, COL_HAPPY);
    }
    // Wide smile
    tft.fillRoundRect(128, 152, 64, 24, 12, COL_HAPPY);
    tft.fillRoundRect(128, 146, 64, 14, 6, COL_BG);
  }
  // Twinkle sparkle
  if (tick % 8 == 0) {
    tft.fillCircle(284, 42, 4, COL_BG);
    tft.fillCircle(38, 42, 4, COL_BG);
  } else if (tick % 8 == 4) {
    tft.fillCircle(284, 42, 3, COL_WHITE);
    tft.fillCircle(38, 42, 3, COL_WHITE);
  }
}

static void renderError(unsigned long tick) {
  if (stateChanged) {
    clearFaceArea();
    // Draw thick X eyes
    for (int d = -4; d <= 4; d++) {
      tft.drawLine(LEFT_EYE_X - 22 + d, EYE_Y - 22, LEFT_EYE_X + 22 + d, EYE_Y + 22, COL_ERROR);
      tft.drawLine(LEFT_EYE_X + 22 + d, EYE_Y - 22, LEFT_EYE_X - 22 + d, EYE_Y + 22, COL_ERROR);
      tft.drawLine(RIGHT_EYE_X - 22 + d, EYE_Y - 22, RIGHT_EYE_X + 22 + d, EYE_Y + 22, COL_ERROR);
      tft.drawLine(RIGHT_EYE_X + 22 + d, EYE_Y - 22, RIGHT_EYE_X - 22 + d, EYE_Y + 22, COL_ERROR);
    }
    // Frown mouth
    tft.fillRoundRect(128, 156, 64, 22, 11, COL_ERROR);
    tft.fillRoundRect(128, 166, 64, 16, 6, COL_BG);
  }
  // Subtle pulsing alert border
  bool on = ((tick / 6) % 2) == 0;
  uint16_t border = on ? COL_ERROR : COL_BG;
  tft.drawRect(2, 2, SCREEN_W - 4, 200, border);
  tft.drawRect(3, 3, SCREEN_W - 6, 198, border);
}

static void renderSleeping(unsigned long tick) {
  if (stateChanged) {
    clearFaceArea();
    // Closed peaceful eyes
    tft.fillRoundRect(LEFT_EYE_X - 28, EYE_Y + 6, 56, 7, 3, COL_SLEEP);
    tft.fillRoundRect(RIGHT_EYE_X - 28, EYE_Y + 6, 56, 7, 3, COL_SLEEP);
    // Tiny sleeping mouth
    tft.fillCircle(160, 156, 6, COL_SLEEP);
  }
  // Floating Z z animation
  if (tick % 6 == 0) {
    int step = (tick / 6) % 3;
    tft.fillRect(230, 12, 80, 62, COL_BG);
    tft.setTextColor(COL_SLEEP, COL_BG);
    tft.setTextSize(1);
    tft.setCursor(240, 56 - step * 4);
    tft.print("z");
    if (step >= 1) {
      tft.setTextSize(2);
      tft.setCursor(256, 40 - step * 4);
      tft.print("z");
    }
    if (step >= 2) {
      tft.setTextSize(3);
      tft.setCursor(278, 18);
      tft.print("Z");
    }
  }
}

// -------- Serial & Touch Input Handlers --------
static void handleSerial() {
  while (Serial.available()) {
    char c = Serial.read();
    if (c >= '1' && c <= '7') {
      autoCycle = false;
      setState((RobotState)(c - '1'));
    } else if (c == 'a' || c == 'A') {
      autoCycle = !autoCycle;
      Serial.printf("[TFT] Auto-cycle: %s\n", autoCycle ? "ON" : "OFF");
    } else if (c == 'm' || c == 'M') {
      madctlIdx = (madctlIdx + 1) % 4;
      applyMadctl();
    } else if (c == 'b' || c == 'B') {
      madctlBgr = !madctlBgr;
      applyMadctl();
    }
  }
}

static void handleTouchPads() {
  for (int i = 0; i < 4; i++) {
    bool high = digitalRead(TOUCH_PINS[i]) == HIGH;
    if (high && !prevTouchState[i]) {
      Serial.printf("[TOUCH] %s pad (GPIO %u) pressed\n", TOUCH_NAMES[i], TOUCH_PINS[i]);
      if (i == 0) {
        autoCycle = false;
        setState(STATE_HAPPY);
      } else if (i == 1) {
        autoCycle = false;
        setState(STATE_ERROR);
      } else if (i == 2) {
        autoCycle = false;
        setState(STATE_SLEEPING);
      } else if (i == 3) {
        autoCycle = true;
        setState((RobotState)((currentState + 1) % STATE_COUNT));
      }
    }
    prevTouchState[i] = high;
  }
}

// -------- Setup & Loop --------
void setup() {
  Serial.begin(115200);
  delay(600);

  Serial.println();
  Serial.println("=== Nasha Robot - Stage 2: ILI9341 TFT Test ===");
  Serial.printf("PSRAM Size: %u bytes (Free: %u)\n", ESP.getPsramSize(), ESP.getFreePsram());
  Serial.printf("Free Heap : %u bytes\n", ESP.getFreeHeap());

  // Initialize TTP223 touch inputs
  for (int i = 0; i < 4; i++) {
    pinMode(TOUCH_PINS[i], INPUT_PULLDOWN);
  }

  // Initialize hardware SPI with verified ESP32-S3 pins
  SPI.begin(TFT_SCK, TFT_MISO, TFT_MOSI, TFT_CS);
  tft.begin();
  tft.setRotation(3);                  // ONLY setRotation() call: logical 320x240 landscape
  // Override MADCTL to clear MV bit for panels whose native X=320, Y=240 (e.g. ILI9342 / MV-inverted clones)
  applyMadctl();
  tft.fillScreen(ILI9341_BLACK);       // Immediately clear all uninitialized video memory
  tft.setTextWrap(false);              // Prevent label wrapping across lines

  // Read panel ID registers over MISO (GPIO 13) to identify exact controller chip
  uint8_t idDA = tft.readcommand8(0xDA);
  uint8_t idDB = tft.readcommand8(0xDB);
  uint8_t idDC = tft.readcommand8(0xDC);
  uint8_t id04 = tft.readcommand8(0x04);
  uint8_t idD3 = tft.readcommand8(0xD3);
  Serial.printf("[TFT] Panel ID -> 0x04=%02X, 0xD3=%02X, DA=%02X, DB=%02X, DC=%02X\n",
                id04, idD3, idDA, idDB, idDC);
  Serial.printf("[OK] ILI9341 TFT initialized | width=%d, height=%d (rotation=3)\n",
                tft.width(), tft.height());
  Serial.println("Commands: 1-7 state | a auto-cycle | m cycle MADCTL orientation | b toggle RGB/BGR");

  lastStateSwitchMs = millis();
  stateChanged = true;
}

void loop() {
  handleSerial();
  handleTouchPads();

  unsigned long now = millis();

  if (autoCycle && (now - lastStateSwitchMs >= AUTO_CYCLE_MS)) {
    setState((RobotState)((currentState + 1) % STATE_COUNT));
  }

  if (now - lastFrameMs >= FRAME_INTERVAL_MS) {
    lastFrameMs = now;

    switch (currentState) {
      case STATE_IDLE:      renderIdle(animTick);      break;
      case STATE_LISTENING: renderListening(animTick); break;
      case STATE_THINKING:  renderThinking(animTick);  break;
      case STATE_SPEAKING:  renderSpeaking(animTick);  break;
      case STATE_HAPPY:     renderHappy(animTick);     break;
      case STATE_ERROR:     renderError(animTick);     break;
      case STATE_SLEEPING:  renderSleeping(animTick);  break;
      default: break;
    }

    if (stateChanged) {
      drawStateLabel();
      stateChanged = false;
    }

    animTick++;
  }
}
