#include <SPI.h>
#include <SD.h>

// Dedicated SPI3 pins for the external blue microSD module (matches nasha_config.h)
// Keeps SD completely separate from TFT + XPT2046 Touch on GPIO 10/11/12/13/14!
#define SD_SCK   21
#define SD_MOSI  47
#define SD_MISO  2
#define SD_CS    15

// Keep TFT & Touch deselected too
#define TFT_CS   10
#define T_CS     14

static SPIClass sdSpi(HSPI);

static void listDir(const char *path) {
  File dir = SD.open(path);
  if (!dir || !dir.isDirectory()) {
    Serial.printf("  (missing or not a folder: %s)\n", path);
    return;
  }
  Serial.printf("Contents of %s:\n", path);
  int count = 0;
  File f = dir.openNextFile();
  while (f) {
    Serial.printf("  %s  (%u B)\n", f.name(), (unsigned)f.size());
    f = dir.openNextFile();
    count++;
  }
  if (count == 0) Serial.println("  (empty)");
}

static uint8_t probeCmd0() {
  // Send 80 dummy clocks with CS HIGH, then CMD0 (GO_IDLE_STATE) at 400 kHz
  sdSpi.beginTransaction(SPISettings(400000, MSBFIRST, SPI_MODE0));
  digitalWrite(SD_CS, HIGH);
  for (int i = 0; i < 10; i++) sdSpi.transfer(0xFF);
  digitalWrite(SD_CS, LOW);
  sdSpi.transfer(0x40); // CMD0
  sdSpi.transfer(0x00);
  sdSpi.transfer(0x00);
  sdSpi.transfer(0x00);
  sdSpi.transfer(0x00);
  sdSpi.transfer(0x95); // CRC
  uint8_t r = 0xFF;
  for (int i = 0; i < 16; i++) {
    r = sdSpi.transfer(0xFF);
    if (r != 0xFF) break;
  }
  digitalWrite(SD_CS, HIGH);
  sdSpi.transfer(0xFF);
  sdSpi.endTransaction();
  return r;
}

static bool runSdTest() {
  Serial.println("\n=== ESP32-S3 MicroSD Test (Dedicated SPI3) ===");
  Serial.printf("Pins: VCC=5V (blue module), GND=GND, CS=%d, SCK=%d, MOSI=%d, MISO=%d\n",
                SD_CS, SD_SCK, SD_MOSI, SD_MISO);

  pinMode(TFT_CS, OUTPUT); digitalWrite(TFT_CS, HIGH);
  pinMode(T_CS, OUTPUT);   digitalWrite(T_CS, HIGH);
  pinMode(SD_CS, OUTPUT);  digitalWrite(SD_CS, HIGH);
  pinMode(SD_MISO, INPUT_PULLUP); // Helps breadboard jumper wires

  sdSpi.end();
  sdSpi.begin(SD_SCK, SD_MISO, SD_MOSI, -1); // Let SD library own CS pin

  uint8_t cmd0 = probeCmd0();
  Serial.printf("CMD0 raw response: 0x%02X  (%s)\n", cmd0,
                cmd0 == 0x01 ? "CARD ALIVE!" :
                (cmd0 == 0xFF ? "NO RESPONSE (check 5V power / card / wiring)" :
                 (cmd0 == 0x00 ? "MISO STUCK LOW (short or swapped VCC/GND)" : "UNEXPECTED BYTE (noise / MOSI-MISO swap)")));

  const uint32_t freqs[3] = {4000000, 1000000, 400000};
  bool ok = false;
  for (int i = 0; i < 3; i++) {
    SD.end();
    Serial.printf("Trying mount @ %lu kHz... ", (unsigned long)(freqs[i] / 1000));
    if (SD.begin(SD_CS, sdSpi, freqs[i])) {
      Serial.println("OK!");
      ok = true;
      break;
    }
    Serial.println("FAIL");
    delay(200);
  }

  if (!ok) {
    Serial.println("\n[FAIL] SD Card mount failed at 4MHz, 1MHz, and 400kHz!");
    Serial.println("Check:");
    Serial.println("  1. VCC -> 5V (blue AMS1117 module fails on 3.3V!)");
    Serial.println("  2. GND -> GND");
    Serial.println("  3. CS -> GPIO 15 | SCK -> GPIO 21 | MOSI -> GPIO 47 | MISO -> GPIO 2");
    Serial.println("  4. Card formatted as FAT32 (cards >32GB often ship as exFAT)");
    Serial.println("Press 'r' + Enter to retry without resetting.");
    return false;
  }

  uint8_t cardType = SD.cardType();
  Serial.print("Card Type: ");
  if (cardType == CARD_MMC)       Serial.println("MMC");
  else if (cardType == CARD_SD)   Serial.println("SDSC");
  else if (cardType == CARD_SDHC) Serial.println("SDHC");
  else                            Serial.println("UNKNOWN");

  uint64_t totalMB = SD.totalBytes() / (1024ULL * 1024ULL);
  uint64_t usedMB  = SD.usedBytes() / (1024ULL * 1024ULL);
  Serial.printf("Card Size: %llu MB | Used: %llu MB | Free: %llu MB\n",
                (unsigned long long)(SD.cardSize() / (1024ULL * 1024ULL)),
                (unsigned long long)usedMB,
                (unsigned long long)(totalMB > usedMB ? totalMB - usedMB : 0));

  File wf = SD.open("/test.txt", FILE_WRITE);
  if (wf) {
    wf.println("Hello from ESP32-S3 SPI3!");
    wf.close();
    Serial.println("[OK] Wrote /test.txt");
  } else {
    Serial.println("[FAIL] Could not write /test.txt");
  }

  File rf = SD.open("/test.txt");
  if (rf) {
    Serial.print("[OK] Read back: ");
    while (rf.available()) Serial.write(rf.read());
    rf.close();
  }

  listDir("/");
  listDir("/photos");
  listDir("/gifs");
  Serial.println("=== SD Test Complete (press 'r' to re-run) ===");
  return true;
}

void setup() {
  Serial.begin(115200);
  delay(800);
  runSdTest();
}

void loop() {
  while (Serial.available() > 0) {
    char c = Serial.read();
    if (c == 'r' || c == 'R') runSdTest();
  }
  delay(50);
}
