#pragma once

#include <stdint.h>
#include "driver/gpio.h"

// ============================================================
// Nasha ESP32-S3 N16R8 Verified Hardware Pin Assignments
// Zero conflicts across I2S RX, I2S TX, shared SPI, and Touch.
// ============================================================

// INMP441 I2S Microphone (I2S RX, 3.3V, L/R -> GND = Left channel)
constexpr gpio_num_t NASHA_MIC_WS_PIN   = GPIO_NUM_4;
constexpr gpio_num_t NASHA_MIC_SCK_PIN  = GPIO_NUM_5;
constexpr gpio_num_t NASHA_MIC_SD_PIN   = GPIO_NUM_6;

// MAX98357A I2S Amplifier (I2S TX, 5V rail, common GND)
constexpr gpio_num_t NASHA_AMP_LRC_PIN  = GPIO_NUM_16;
constexpr gpio_num_t NASHA_AMP_BCLK_PIN = GPIO_NUM_17;
constexpr gpio_num_t NASHA_AMP_DIN_PIN  = GPIO_NUM_18;

// 2.4" ILI9341 SPI TFT Display (320x240 landscape, software-rotated onto physical 240x320 GRAM)
constexpr gpio_num_t NASHA_TFT_CS_PIN   = GPIO_NUM_10;
constexpr gpio_num_t NASHA_TFT_DC_PIN   = GPIO_NUM_9;
constexpr gpio_num_t NASHA_TFT_MOSI_PIN = GPIO_NUM_11;
constexpr gpio_num_t NASHA_TFT_SCK_PIN  = GPIO_NUM_12;
constexpr gpio_num_t NASHA_TFT_MISO_PIN = GPIO_NUM_13;
constexpr gpio_num_t NASHA_TFT_RST_PIN  = GPIO_NUM_8;
constexpr uint8_t    NASHA_TFT_MADCTL   = 0x48; // Verified native 320x240 landscape (MV=0, MX=1, BGR=1) matching Nasha_Voice_Assistant.ino & Stage 3/4/5/6

// Shared SPI chip selects kept HIGH when unused
constexpr gpio_num_t NASHA_TOUCH_SPI_CS = GPIO_NUM_14;
constexpr gpio_num_t NASHA_SD_SPI_CS    = GPIO_NUM_15;

// 4x TTP223 Capacitive Touch Pads (active HIGH)
constexpr gpio_num_t NASHA_TOUCH_HAPPY  = GPIO_NUM_1;
constexpr gpio_num_t NASHA_TOUCH_ANGRY  = GPIO_NUM_2;
constexpr gpio_num_t NASHA_TOUCH_CRY    = GPIO_NUM_7;
constexpr gpio_num_t NASHA_TOUCH_LOOK   = GPIO_NUM_3;

// Audio formats matching shared NSHR protocol v1
constexpr uint32_t NASHA_MIC_SAMPLE_RATE_HZ = 16000;
constexpr uint32_t NASHA_TTS_SAMPLE_RATE_HZ = 24000;

// Network & Relay Defaults (values come from menuconfig / NVS — no hardcoded secrets)
constexpr uint16_t NASHA_RELAY_PORT         = 443;
constexpr uint32_t NASHA_HEARTBEAT_MS       = 20000;
constexpr uint32_t NASHA_RECONNECT_BASE_MS  = 2000;
constexpr uint32_t NASHA_RECONNECT_MAX_MS   = 30000;
constexpr const char* NASHA_NVS_NAMESPACE   = "nasha_v1";
