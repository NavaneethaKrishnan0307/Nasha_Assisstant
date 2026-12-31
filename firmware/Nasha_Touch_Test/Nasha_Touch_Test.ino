// =====================================================================
// Nasha Robot - Simple Touch Color Change Test (2.4" ILI9341 + XPT2046)
// Every touch changes the full screen color!
// Board: ESP32-S3 Dev Module (16MB Flash, OPI PSRAM 8MB)
// Libraries: Adafruit GFX Library + Adafruit ILI9341
// =====================================================================

#include <SPI.h>
#include <Adafruit_GFX.h>
#include <Adafruit_ILI9341.h>

// -------- Verified Pin Mapping (matches nasha_config.h) --------
#define TFT_CS    10
#define TFT_RST   8
#define TFT_DC    9
#define TFT_MOSI  11
#define TFT_SCK   12
#define TFT_MISO  13
#define TOUCH_CS  14   // T_CS on TFT
#define SD_CS     15   // Kept HIGH so microSD does not interfere

Adafruit_ILI9341 tft(&SPI, TFT_DC, TFT_CS, TFT_RST);
SPISettings touchSpiCfg(2000000, MSBFIRST, SPI_MODE0);

struct ColorItem {
  const char* name;
  uint16_t color;
  uint16_t textColor;
};

static const ColorItem COLORS[] = {
  {"MIDNIGHT", 0x1044, 0xFFFF},
  {"CYAN",     0x07FF, 0x0000},
  {"GREEN",    0x07E0, 0x0000},
  {"PINK",     0xF8B2, 0x0000},
  {"AMBER",    0xFD20, 0x0000},
  {"VIOLET",   0xA39F, 0xFFFF},
  {"RED",      0xF800, 0xFFFF},
  {"WHITE",    0xFFFF, 0x0000}
};
static const int NUM_COLORS = sizeof(COLORS) / sizeof(COLORS[0]);

static int colorIdx = 0;
static int tapCount = 0;
static bool wasDown = false;
static unsigned long lastTapMs = 0;

static uint16_t xptReadCmd(uint8_t cmd) {
  SPI.beginTransaction(touchSpiCfg);
  digitalWrite(TFT_CS, HIGH);
  digitalWrite(SD_CS, HIGH);
  digitalWrite(TOUCH_CS, LOW);

  SPI.transfer(cmd);
  uint8_t hi = SPI.transfer(0x00);
  uint8_t lo = SPI.transfer(0x00);

  digitalWrite(TOUCH_CS, HIGH);
  SPI.endTransaction();
  return (uint16_t)(((hi << 8) | lo) >> 3) & 0x0FFF;
}

static bool isTouched(int &rawX, int &rawY, int &z1, int &z) {
  z1 = xptReadCmd(0xB1);
  int z2 = xptReadCmd(0xC1);
  z = z1 + 4095 - z2;
  if (z < 25 || z > 4050 || z1 < 3 || z1 >= 4092) return false;
  rawX = xptReadCmd(0xD0);
  rawY = xptReadCmd(0x90);
  return (rawX > 25 && rawX < 4070 && rawY > 25 && rawY < 4070);
}

static void showColorScreen() {
  tft.fillScreen(COLORS[colorIdx].color);
  tft.setTextColor(COLORS[colorIdx].textColor);

  tft.setTextSize(3);
  tft.setCursor(70, 82);
  tft.print(COLORS[colorIdx].name);

  tft.setTextSize(2);
  tft.setCursor(78, 128);
  tft.printf("TAPS: %d", tapCount);

  tft.setTextSize(1);
  tft.setCursor(82, 170);
  tft.print("Tap anywhere to change");
}

void setup() {
  Serial.begin(115200);
  delay(400);
  Serial.println("\n=== Touch Color Change Test ===");
  Serial.printf("TFT_CS=%d DC=%d RST=%d MOSI=%d MISO=%d SCK=%d T_CS=%d\n",
                TFT_CS, TFT_DC, TFT_RST, TFT_MOSI, TFT_MISO, TFT_SCK, TOUCH_CS);

  pinMode(TFT_CS, OUTPUT);   digitalWrite(TFT_CS, HIGH);
  pinMode(TOUCH_CS, OUTPUT); digitalWrite(TOUCH_CS, HIGH);
  pinMode(SD_CS, OUTPUT);    digitalWrite(SD_CS, HIGH);

  SPI.begin(TFT_SCK, TFT_MISO, TFT_MOSI, TFT_CS);
  tft.begin(26000000);
  tft.setRotation(3);
  showColorScreen();

  int z1 = xptReadCmd(0xB1);
  int z2 = xptReadCmd(0xC1);
  Serial.printf("Boot idle: z1=%d z2=%d z=%d\n", z1, z2, z1 + 4095 - z2);
}

void loop() {
  int rx = 0, ry = 0, z1 = 0, z = 0;
  bool down = isTouched(rx, ry, z1, z);
  unsigned long now = millis();

  if (down && !wasDown && (now - lastTapMs) > 150) {
    lastTapMs = now;
    tapCount++;
    colorIdx = (colorIdx + 1) % NUM_COLORS;
    showColorScreen();
    Serial.printf("TAP #%d -> %s  raw=(%d,%d) z1=%d z=%d\n",
                  tapCount, COLORS[colorIdx].name, rx, ry, z1, z);
  }
  wasDown = down;
  delay(15);
}
