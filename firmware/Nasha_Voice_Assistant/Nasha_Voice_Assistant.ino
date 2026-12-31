#include <SPI.h>
#include <SD.h>
#include <Adafruit_GFX.h>
#include <Adafruit_ILI9341.h>
#include <XPT2046_Touchscreen.h>

// Shared SPI Bus
#define SPI_MOSI 11
#define SPI_SCK  12
#define SPI_MISO 13

// ILI9341 TFT
#define TFT_CS   10
#define TFT_RST  8
#define TFT_DC   9

// XPT2046 Touch
#define T_CS     14

// MicroSD Card
#define SD_CS    15

// 4x TTP223 Capacitive Touch
#define TOUCH_HAPPY 1
#define TOUCH_ANGRY 2
#define TOUCH_CRY   7
#define TOUCH_LOOK  3

SPIClass sharedSPI(FSPI);
Adafruit_ILI9341 tft = Adafruit_ILI9341(&sharedSPI, TFT_DC, TFT_CS, TFT_RST);
XPT2046_Touchscreen ts(T_CS);

unsigned long lastDiag = 0;

void setup() {
  Serial.begin(115200);
  delay(1000);
  Serial.println("\n=== ESP32-S3 (N16R8) Hardware Check ===");

  // 1. Force all SPI CS pins HIGH first
  pinMode(TFT_CS, OUTPUT); digitalWrite(TFT_CS, HIGH);
  pinMode(T_CS,   OUTPUT); digitalWrite(T_CS,   HIGH);
  pinMode(SD_CS,  OUTPUT); digitalWrite(SD_CS,  HIGH);

  // 2. Start shared SPI bus
  sharedSPI.begin(SPI_SCK, SPI_MISO, SPI_MOSI, -1);

  // 3. Test ILI9341 TFT
  tft.begin();
  tft.setRotation(1);
  tft.fillScreen(ILI9341_BLACK);
  tft.setTextColor(ILI9341_GREEN);
  tft.setTextSize(2);
  tft.setCursor(10, 10);
  tft.println("ESP32-S3 OK");
  Serial.println("[TFT] Initialized (should show green text on black).");

  // 4. Test MicroSD Card
  if (!SD.begin(SD_CS, sharedSPI)) {
    Serial.println("[SD]  FAILED to mount! (Check 5V/3.3V, FAT32, wiring)");
    tft.setTextColor(ILI9341_RED);
    tft.setCursor(10, 40);
    tft.println("SD: FAIL");
  } else {
    uint64_t sizeMB = SD.cardSize() / (1024 * 1024);
    Serial.printf("[SD]  OK! Size: %llu MB\n", sizeMB);
    tft.setTextColor(ILI9341_CYAN);
    tft.setCursor(10, 40);
    tft.printf("SD: OK (%llu MB)", sizeMB);
  }

  // 5. Test XPT2046 Touchscreen
  ts.begin(sharedSPI);
  ts.setRotation(1);
  Serial.println("[TOUCH] XPT2046 ready.");

  // 6. Configure TTP223 sensors
  pinMode(TOUCH_HAPPY, INPUT);
  pinMode(TOUCH_ANGRY, INPUT);
  pinMode(TOUCH_CRY,   INPUT);
  pinMode(TOUCH_LOOK,  INPUT);
  Serial.println("[TTP223] Ready.\n");
}

void loop() {
  // Check XPT2046
  TS_Point p = ts.getPoint();
  if (p.x >= 8190 && p.y >= 8190 && p.z >= 4090) {
    if (millis() - lastDiag > 2500) {
      Serial.println("[DIAG] XPT2046 reading all 1s (8191/4095) -> MISO (13) stuck HIGH or T_DO/T_CS issue.");
      lastDiag = millis();
    }
  } else if (p.z > 200 && p.z < 3900) {
    Serial.printf("[TFT TOUCH] X:%4d Y:%4d Z:%4d\n", p.x, p.y, p.z);
    delay(100);
  }

  // Check TTP223 sensors
  if (digitalRead(TOUCH_HAPPY) == HIGH) { Serial.println("[TTP223] HAPPY"); delay(200); }
  if (digitalRead(TOUCH_ANGRY) == HIGH) { Serial.println("[TTP223] ANGRY"); delay(200); }
  if (digitalRead(TOUCH_CRY)   == HIGH) { Serial.println("[TTP223] CRY");   delay(200); }
  if (digitalRead(TOUCH_LOOK)  == HIGH) { Serial.println("[TTP223] LOOK");  delay(200); }
}