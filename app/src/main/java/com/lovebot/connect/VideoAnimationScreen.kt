package com.lovebot.connect

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.widget.Toast
import com.lovebot.connect.studio.engine.GifDecoder
import com.lovebot.connect.studio.engine.GifFrame
import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.model.AnimationProject
import com.lovebot.connect.studio.model.StudioPixelFormat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.*

// ============================================================
// 1. DATA MODELS & ENUMS
// ============================================================

enum class DisplayTech(
    val title: String,
    val subtitle: String,
    val icon: String
) {
    TFT_COLOR(
        title = "TFT / IPS Color",
        subtitle = "ST7789 / GC9A01 / ILI9341 · RGB565 / DMA",
        icon = "🌈"
    ),
    OLED_MONO(
        title = "OLED Monochrome",
        subtitle = "SSD1306 / SH1106 / U8g2 · Pixel Simulator",
        icon = "📟"
    )
}

enum class ColorMode(
    val id: Int,
    val title: String,
    val subtitle: String,
    val bitsPerPixel: Int,
    val description: String
) {
    MONO_1BIT(
        id = 0,
        title = "1-bit Monochrome",
        subtitle = "1 bit/pixel (8 px/byte) · Ultra light",
        bitsPerPixel = 1,
        description = "Thresholded black & white. Best for high-contrast animations and lowest ESP32 memory footprint."
    ),
    GRAY_4BIT(
        id = 1,
        title = "4-bit Grayscale",
        subtitle = "4 bits/pixel (2 px/byte) · 16 shades",
        bitsPerPixel = 4,
        description = "Packed nibble grayscale (16 levels). 50% smaller than 8-bit, ideal for smooth robot facial expressions."
    ),
    GRAY_8BIT(
        id = 2,
        title = "8-bit Grayscale",
        subtitle = "8 bits/pixel (1 px/byte) · 256 shades (Default)",
        bitsPerPixel = 8,
        description = "Full 256-level grayscale. Standard LoveBot format balancing fidelity and performance."
    ),
    RGB565_16BIT(
        id = 3,
        title = "RGB565 (16-bit Colour)",
        subtitle = "16 bits/pixel (2 bytes/px) · Hardware Native",
        bitsPerPixel = 16,
        description = "Direct hardware colour format for ST7789/GC9A01 displays. Zero conversion overhead on ESP32."
    ),
    RGB888_24BIT(
        id = 4,
        title = "RGB888 (24-bit Colour)",
        subtitle = "24 bits/pixel (3 bytes/px) · TrueColour",
        bitsPerPixel = 24,
        description = "Maximum quality 24-bit TrueColour. Highest visual quality, recommended with ESP32-S3 PSRAM."
    );

    fun calculateFrameSize(width: Int, height: Int): Int {
        val totalPixels = width.toLong() * height.toLong()
        return when (this) {
            MONO_1BIT -> ((totalPixels + 7) / 8).toInt()
            GRAY_4BIT -> ((totalPixels + 1) / 2).toInt()
            GRAY_8BIT -> totalPixels.toInt()
            RGB565_16BIT -> (totalPixels * 2).toInt()
            RGB888_24BIT -> (totalPixels * 3).toInt()
        }
    }
}

enum class OledPhosphorColor(
    val title: String,
    val onColor: Color,
    val isBiColor: Boolean = false,
    val topBandColor: Color = Color(0xFFFFD700)
) {
    CYAN_BLUE("Cyber Cyan", Color(0xFF00E5FF)),
    TURQUOISE("Turquoise Glow", Color(0xFF00E5D0)),
    PURE_WHITE("Crisp White", Color(0xFFFFFFFF)),
    AMBER_ORANGE("Warm Amber", Color(0xFFFFB300)),
    EMERALD_GREEN("Matrix Green", Color(0xFF00FF66)),
    YELLOW_BLUE("Bi-Color (Yellow/Blue)", Color(0xFF00E5FF), isBiColor = true)
}

enum class OledExportLibrary(
    val title: String,
    val badge: String,
    val description: String
) {
    ADAFRUIT_SSD1306(
        title = "Adafruit SSD1306",
        badge = "I2C / SPI",
        description = "Standard Arduino GFX library. Uses display.drawBitmap() with PROGMEM arrays."
    ),
    U8G2(
        title = "U8g2 Library",
        badge = "PageBuffer / Low RAM",
        description = "Ultra-lean page buffer mode. Perfect for Arduino Uno, Nano, and ESP8266/ESP32."
    ),
    MICROPYTHON(
        title = "MicroPython",
        badge = "ESP32 / Pi Pico",
        description = "Native Python framebuf.FrameBuffer bytearrays for MicroPython firmware."
    )
}

data class ResolutionPreset(
    val name: String,
    val width: Int,
    val height: Int,
    val target: DisplayTech
)

val TFT_RESOLUTION_PRESETS = listOf(
    ResolutionPreset("240 × 240 (GC9A01/ST7789)", 240, 240, DisplayTech.TFT_COLOR),
    ResolutionPreset("320 × 240 (ILI9341 Standard)", 320, 240, DisplayTech.TFT_COLOR),
    ResolutionPreset("160 × 80 (ST7735 Mini)", 160, 80, DisplayTech.TFT_COLOR),
    ResolutionPreset("128 × 64 (Compact TFT)", 128, 64, DisplayTech.TFT_COLOR)
)

val OLED_RESOLUTION_PRESETS = listOf(
    ResolutionPreset("128 × 64 (0.96\"/1.3\" Default)", 128, 64, DisplayTech.OLED_MONO),
    ResolutionPreset("128 × 32 (0.91\" Narrow)", 128, 32, DisplayTech.OLED_MONO),
    ResolutionPreset("72 × 40 (Micro OLED)", 72, 40, DisplayTech.OLED_MONO),
    ResolutionPreset("64 × 48 (SparkFun Micro)", 64, 48, DisplayTech.OLED_MONO),
    ResolutionPreset("96 × 16 (Slim OLED)", 96, 16, DisplayTech.OLED_MONO)
)

val RESOLUTION_PRESETS = listOf(
    ResolutionPreset("128 × 64 (Default)", 128, 64, DisplayTech.OLED_MONO),
    ResolutionPreset("160 × 80", 160, 80, DisplayTech.TFT_COLOR),
    ResolutionPreset("240 × 120", 240, 120, DisplayTech.TFT_COLOR),
    ResolutionPreset("320 × 160", 320, 160, DisplayTech.TFT_COLOR)
)

val FPS_OPTIONS = listOf(5, 10, 15, 20, 30)

data class ValidationResult(
    val isValid: Boolean,
    val message: String,
    val isWarning: Boolean = false
)

fun validateDimensions(width: Int, height: Int, colorMode: ColorMode): ValidationResult {
    if (width <= 0 || height <= 0) {
        return ValidationResult(false, "Width and Height must be positive integers (> 0).")
    }
    if (width < 16 || height < 16) {
        return ValidationResult(false, "Minimum supported resolution is 16 × 16 pixels.")
    }
    if (width > 640 || height > 480) {
        return ValidationResult(false, "Maximum limit is 640 × 480. High resolutions exceed MCU memory.")
    }

    val frameSizeLong = when (colorMode) {
        ColorMode.MONO_1BIT -> (width.toLong() * height.toLong() + 7) / 8
        ColorMode.GRAY_4BIT -> (width.toLong() * height.toLong() + 1) / 2
        ColorMode.GRAY_8BIT -> width.toLong() * height.toLong()
        ColorMode.RGB565_16BIT -> width.toLong() * height.toLong() * 2
        ColorMode.RGB888_24BIT -> width.toLong() * height.toLong() * 3
    }

    if (frameSizeLong > 100_000) {
        return ValidationResult(
            isValid = true,
            message = "⚠️ High Frame Size (${"%,d".format(frameSizeLong)} bytes). ESP32-S3 PSRAM required for smooth DMA streaming.",
            isWarning = true
        )
    }

    if (width > 320 || height > 240) {
        return ValidationResult(
            isValid = true,
            message = "⚠️ Resolution exceeds physical TFT (320x240). ESP32 playback will automatically center-crop or scale.",
            isWarning = true
        )
    }

    return ValidationResult(
        isValid = true,
        message = "✓ Valid Resolution: $width × $height · Frame Size: ${"%,d".format(frameSizeLong)} bytes"
    )
}

// ============================================================
// 2. PROCEDURAL OLED PRESET ANIMATIONS (Like oledanimationmaker.com)
// ============================================================

data class OledPreset(
    val id: String,
    val title: String,
    val icon: String,
    val frameCount: Int,
    val generator: (frameIndex: Int, width: Int, height: Int) -> BooleanArray
)

object OledPresets {
    val ALL = listOf(
        OledPreset("eyes", "Robot Eyes", "👀", 8) { frame, w, h ->
            val pixels = BooleanArray(w * h)
            val eyeW = (w * 0.28f).toInt().coerceAtLeast(10)
            val eyeH = (h * 0.55f).toInt().coerceAtLeast(10)
            val eyeY = (h - eyeH) / 2
            val leftEyeX = (w * 0.16f).toInt()
            val rightEyeX = (w * 0.56f).toInt()

            val pupilShiftX = when (frame) {
                1 -> -3
                2 -> -5
                4 -> 3
                5 -> 5
                else -> 0
            }
            val blinkHeight = when (frame) {
                6 -> 4 // Closed
                7 -> eyeH / 2 // Half open
                else -> eyeH
            }
            val curEyeY = eyeY + (eyeH - blinkHeight) / 2

            fun drawEye(ox: Int) {
                for (y in curEyeY until (curEyeY + blinkHeight)) {
                    for (x in ox until (ox + eyeW)) {
                        if (x in 0 until w && y in 0 until h) {
                            val inBorder = (x == ox || x == ox + eyeW - 1 || y == curEyeY || y == curEyeY + blinkHeight - 1)
                            val pupilX = ox + eyeW / 2 + pupilShiftX
                            val pupilY = curEyeY + blinkHeight / 2
                            val inPupil = abs(x - pupilX) <= 3 && abs(y - pupilY) <= 3
                            if (inBorder || inPupil || blinkHeight <= 4) {
                                pixels[y * w + x] = true
                            }
                        }
                    }
                }
            }
            drawEye(leftEyeX)
            drawEye(rightEyeX)
            pixels
        },
        OledPreset("heart", "Heart Pulse", "💖", 6) { frame, w, h ->
            val pixels = BooleanArray(w * h)
            val scale = listOf(1.0f, 1.35f, 1.55f, 1.25f, 1.15f, 1.0f)[frame % 6]
            val cx = w / 2f
            val cy = h / 2f - 2f
            val baseSize = min(w, h) * 0.28f * scale

            for (y in 0 until h) {
                for (x in 0 until w) {
                    val nx = (x - cx) / baseSize
                    val ny = -(y - cy) / baseSize
                    val equation = (nx * nx + ny * ny - 1f).let { it * it * it } - (nx * nx * ny * ny * ny)
                    if (equation <= 0.05f) {
                        pixels[y * w + x] = true
                    }
                }
            }
            pixels
        },
        OledPreset("radar", "Radar Scanner", "📡", 8) { frame, w, h ->
            val pixels = BooleanArray(w * h)
            val cx = w / 2f
            val cy = h / 2f
            val maxR = min(w, h) * 0.45f
            val angle = (frame * 45f) * (PI.toFloat() / 180f)

            for (y in 0 until h) {
                for (x in 0 until w) {
                    val dx = x - cx
                    val dy = y - cy
                    val dist = sqrt(dx * dx + dy * dy)
                    // Draw 3 concentric rings
                    val inRing = abs(dist - maxR * 0.35f) < 1.0f ||
                            abs(dist - maxR * 0.7f) < 1.0f ||
                            abs(dist - maxR) < 1.0f

                    // Draw sweep beam
                    val ptAngle = atan2(dy, dx)
                    val angleDiff = abs((ptAngle - angle + 3 * PI.toFloat()) % (2 * PI.toFloat()) - PI.toFloat())
                    val inBeam = dist <= maxR && angleDiff < 0.22f

                    if (inRing || inBeam || (dist < 2.5f)) {
                        pixels[y * w + x] = true
                    }
                }
            }
            pixels
        },
        OledPreset("audio", "Audio EQ", "🎵", 6) { frame, w, h ->
            val pixels = BooleanArray(w * h)
            val numBars = 9
            val barW = (w / (numBars * 1.5f)).toInt().coerceAtLeast(3)
            val spacing = (w - (numBars * barW)) / (numBars + 1)
            val pattern = listOf(
                listOf(0.3f, 0.6f, 0.9f, 0.5f, 0.8f, 0.4f, 0.7f, 0.5f, 0.2f),
                listOf(0.5f, 0.8f, 0.4f, 0.9f, 0.6f, 0.7f, 0.3f, 0.8f, 0.4f),
                listOf(0.8f, 0.4f, 0.7f, 0.3f, 0.9f, 0.5f, 0.8f, 0.4f, 0.6f),
                listOf(0.4f, 0.7f, 0.5f, 0.8f, 0.3f, 0.9f, 0.4f, 0.6f, 0.8f),
                listOf(0.6f, 0.9f, 0.3f, 0.6f, 0.5f, 0.8f, 0.9f, 0.3f, 0.5f),
                listOf(0.2f, 0.5f, 0.8f, 0.4f, 0.7f, 0.3f, 0.6f, 0.9f, 0.3f)
            )[frame % 6]

            for (i in 0 until numBars) {
                val bx = spacing + i * (barW + spacing)
                val barHeight = (h * 0.75f * pattern[i]).toInt().coerceAtLeast(2)
                val by = h - 4 - barHeight

                for (y in by until (h - 4)) {
                    for (x in bx until (bx + barW)) {
                        if (x in 0 until w && y in 0 until h) {
                            pixels[y * w + x] = true
                        }
                    }
                }
            }
            pixels
        },
        OledPreset("spinner", "Cyber Spinner", "🌀", 8) { frame, w, h ->
            val pixels = BooleanArray(w * h)
            val cx = w / 2f
            val cy = h / 2f
            val radius = min(w, h) * 0.32f
            val activeIdx = frame % 8

            for (i in 0 until 8) {
                val a = (i * 45f) * (PI.toFloat() / 180f)
                val px = cx + cos(a) * radius
                val py = cy + sin(a) * radius
                val dotR = if (i == activeIdx) 3.5f else if ((i + 1) % 8 == activeIdx) 2.5f else 1.5f

                for (y in (py - dotR).toInt()..(py + dotR).toInt()) {
                    for (x in (px - dotR).toInt()..(px + dotR).toInt()) {
                        val d = (x - px) * (x - px) + (y - py) * (y - py)
                        if (d <= dotR * dotR && x in 0 until w && y in 0 until h) {
                            pixels[y * w + x] = true
                        }
                    }
                }
            }
            pixels
        }
    )
}

// ============================================================
// 3. OLED PIXEL CONVERSION & DITHERING ENGINE
// ============================================================

object OledEngine {

    fun convertBitmapToOledPixels(
        sourceBitmap: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
        threshold: Int = 128,
        dither: Boolean = false,
        invert: Boolean = false,
        maintainAspectRatio: Boolean = true
    ): BooleanArray {
        val scaledBmp: Bitmap = if (maintainAspectRatio) {
            val srcW = sourceBitmap.width
            val srcH = sourceBitmap.height
            val srcAspect = srcW.toFloat() / srcH.toFloat()
            val targetAspect = targetWidth.toFloat() / targetHeight.toFloat()

            var drawW = targetWidth
            var drawH = targetHeight
            if (srcAspect > targetAspect) {
                drawH = (targetWidth / srcAspect).toInt().coerceAtLeast(1)
            } else {
                drawW = (targetHeight * srcAspect).toInt().coerceAtLeast(1)
            }
            val intermediate = Bitmap.createScaledBitmap(sourceBitmap, drawW, drawH, true)
            val result = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(result)
            canvas.drawColor(android.graphics.Color.BLACK)
            val left = (targetWidth - drawW) / 2f
            val top = (targetHeight - drawH) / 2f
            canvas.drawBitmap(intermediate, left, top, null)
            result
        } else {
            Bitmap.createScaledBitmap(sourceBitmap, targetWidth, targetHeight, true)
        }

        val pixels = IntArray(targetWidth * targetHeight)
        scaledBmp.getPixels(pixels, 0, targetWidth, 0, 0, targetWidth, targetHeight)
        val result = BooleanArray(targetWidth * targetHeight)

        if (!dither) {
            for (i in pixels.indices) {
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val lum = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
                val on = if (invert) lum < threshold else lum >= threshold
                result[i] = on
            }
        } else {
            val grayFloats = FloatArray(targetWidth * targetHeight)
            for (i in pixels.indices) {
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                grayFloats[i] = (0.299f * r + 0.587f * g + 0.114f * b)
            }

            for (y in 0 until targetHeight) {
                for (x in 0 until targetWidth) {
                    val idx = y * targetWidth + x
                    val oldVal = grayFloats[idx]
                    val newVal = if (oldVal >= threshold) 255f else 0f
                    val on = if (invert) newVal == 0f else newVal == 255f
                    result[idx] = on
                    val error = oldVal - newVal

                    if (x + 1 < targetWidth) {
                        grayFloats[y * targetWidth + (x + 1)] += error * 7f / 16f
                    }
                    if (x - 1 >= 0 && y + 1 < targetHeight) {
                        grayFloats[(y + 1) * targetWidth + (x - 1)] += error * 3f / 16f
                    }
                    if (y + 1 < targetHeight) {
                        grayFloats[(y + 1) * targetWidth + x] += error * 5f / 16f
                    }
                    if (x + 1 < targetWidth && y + 1 < targetHeight) {
                        grayFloats[(y + 1) * targetWidth + (x + 1)] += error * 1f / 16f
                    }
                }
            }
        }
        return result
    }

    // Adafruit SSD1306: Horizontal byte orientation, MSB first
    fun oledPixelsToAdafruitBytes(pixels: BooleanArray, width: Int, height: Int): ByteArray {
        val bytesPerRow = (width + 7) / 8
        val output = ByteArray(bytesPerRow * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val isPixelOn = pixels[y * width + x]
                if (isPixelOn) {
                    val byteIdx = y * bytesPerRow + (x / 8)
                    val bitOffset = 7 - (x % 8)
                    output[byteIdx] = (output[byteIdx].toInt() or (1 shl bitOffset)).toByte()
                }
            }
        }
        return output
    }

    // U8g2 XBM: Horizontal byte orientation, LSB first
    fun oledPixelsToU8g2XbmBytes(pixels: BooleanArray, width: Int, height: Int): ByteArray {
        val bytesPerRow = (width + 7) / 8
        val output = ByteArray(bytesPerRow * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val isPixelOn = pixels[y * width + x]
                if (isPixelOn) {
                    val byteIdx = y * bytesPerRow + (x / 8)
                    val bitOffset = x % 8
                    output[byteIdx] = (output[byteIdx].toInt() or (1 shl bitOffset)).toByte()
                }
            }
        }
        return output
    }
}

// ============================================================
// 4. MULTI-LIBRARY C++ CODE GENERATORS (OLED SSD1306 / U8G2 / MICROPYTHON)
// ============================================================

fun generateOledFirmwareCode(
    library: OledExportLibrary,
    width: Int,
    height: Int,
    fps: Int,
    frames: List<BooleanArray>,
    animationName: String = "lovebot_oled",
    frameDelaysMs: List<Int> = emptyList()
): String {
    val cleanName = animationName.replace(Regex("[^a-zA-Z0-9_]"), "_").ifBlank { "lovebot_oled" }
    val frameDelay = if (fps > 0) 1000 / fps else 66
    val resolvedDelays = frames.indices.map { i ->
        frameDelaysMs.getOrNull(i)?.coerceIn(10, 10000) ?: frameDelay
    }
    val delaysLiteral = resolvedDelays.joinToString(", ")

    return when (library) {
        OledExportLibrary.ADAFRUIT_SSD1306 -> {
            val frameArrays = frames.mapIndexed { idx, frame ->
                val bytes = OledEngine.oledPixelsToAdafruitBytes(frame, width, height)
                val hexStr = bytes.joinToString(", ") { "0x%02X".format(it.toInt() and 0xFF) }
                "// Frame $idx (${bytes.size} bytes, ${resolvedDelays[idx]}ms)\nconst unsigned char PROGMEM ${cleanName}_frame_$idx[] = {\n    $hexStr\n};"
            }.joinToString("\n\n")

            val pointerList = frames.indices.joinToString(", ") { "${cleanName}_frame_$it" }

            """
// ============================================================
// LoveBot SSD1306 OLED Animation Player (Adafruit GFX)
// Target MCU: ESP32-S3 / ESP32 / Arduino
// Display: SSD1306 $width x $height Monochrome OLED (I2C)
// Pixel Format: 1-bit Monochrome (Horizontal MSB-first)
// Animation: $cleanName | ${frames.size} Frames @ $fps FPS
// Generated by LoveBot Connect Animation Studio
// ============================================================

#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>

#define DISPLAY_TYPE  "SSD1306"
#define PIXEL_FORMAT  "MONOCHROME_1BIT"
#define SCREEN_WIDTH  $width
#define SCREEN_HEIGHT $height
#define OLED_RESET    -1
#define SCREEN_ADDRESS 0x3C  // Default I2C Address (0x3C or 0x3D)

Adafruit_SSD1306 display(SCREEN_WIDTH, SCREEN_HEIGHT, &Wire, OLED_RESET);

$frameArrays

// Frame Pointer Array in Flash Memory (PROGMEM)
const unsigned char* const ${cleanName}_allArray[] PROGMEM = {
    $pointerList
};

// Per-frame timing metadata (ms)
const uint16_t ${cleanName}_frame_delays_ms[] PROGMEM = {
    $delaysLiteral
};

const int FRAME_COUNT = ${frames.size};
const int TARGET_FPS = $fps;
const int FRAME_DELAY_MS = $frameDelay;
int currentFrame = 0;

void setup() {
    Serial.begin(115200);
    // Wire.begin(8, 9); // Set ESP32-S3 SDA/SCL pins if using custom I2C pins

    if (!display.begin(SSD1306_SWITCHCAPVCC, SCREEN_ADDRESS)) {
        Serial.println(F("SSD1306 allocation failed! Check I2C wiring."));
        for (;;);
    }

    display.clearDisplay();
    display.display();
}

void loop() {
    display.clearDisplay();
    display.drawBitmap(
        0, 0,
        ${cleanName}_allArray[currentFrame],
        SCREEN_WIDTH, SCREEN_HEIGHT,
        SSD1306_WHITE
    );
    display.display();

    uint16_t delayMs = pgm_read_word(&${cleanName}_frame_delays_ms[currentFrame]);
    currentFrame = (currentFrame + 1) % FRAME_COUNT;
    delay(delayMs);
}
""".trimIndent()
        }

        OledExportLibrary.U8G2 -> {
            val frameArrays = frames.mapIndexed { idx, frame ->
                val bytes = OledEngine.oledPixelsToU8g2XbmBytes(frame, width, height)
                val hexStr = bytes.joinToString(", ") { "0x%02X".format(it.toInt() and 0xFF) }
                "// Frame $idx XBM (${bytes.size} bytes, ${resolvedDelays[idx]}ms)\nstatic const unsigned char ${cleanName}_xbm_$idx[] PROGMEM = {\n    $hexStr\n};"
            }.joinToString("\n\n")

            val pointerList = frames.indices.joinToString(", ") { "${cleanName}_xbm_$it" }

            """
// ============================================================
// LoveBot U8g2 OLED Animation Player (Page Buffer Mode)
// Target MCU: ESP32-S3 / ESP32 / Arduino
// Display: SSD1306 $width x $height I2C
// Pixel Format: 1-bit Monochrome (XBM LSB-first)
// Animation: $cleanName | ${frames.size} Frames @ $fps FPS
// ============================================================

#include <Arduino.h>
#include <U8g2lib.h>
#include <Wire.h>

#define DISPLAY_TYPE  "SSD1306"
#define PIXEL_FORMAT  "MONOCHROME_1BIT_XBM"
#define SCREEN_WIDTH  $width
#define SCREEN_HEIGHT $height

// U8g2 1-page buffer constructor for SSD1306 I2C
U8G2_SSD1306_128X64_NONAME_1_HW_I2C u8g2(U8G2_R0, /* reset=*/ U8X8_PIN_NONE);

$frameArrays

// XBM Array Pointers in Flash Memory
static const unsigned char* const ${cleanName}_allArray[] PROGMEM = {
    $pointerList
};

// Per-frame timing metadata (ms)
const uint16_t ${cleanName}_frame_delays_ms[] PROGMEM = {
    $delaysLiteral
};

const int FRAME_COUNT = ${frames.size};
const int TARGET_FPS = $fps;
const int FRAME_DELAY_MS = $frameDelay;
int currentFrame = 0;

void setup() {
    u8g2.begin();
}

void loop() {
    u8g2.firstPage();
    do {
        u8g2.drawXBMP(
            0, 0,
            $width, $height,
            ${cleanName}_allArray[currentFrame]
        );
    } while (u8g2.nextPage());

    uint16_t delayMs = pgm_read_word(&${cleanName}_frame_delays_ms[currentFrame]);
    currentFrame = (currentFrame + 1) % FRAME_COUNT;
    delay(delayMs);
}
""".trimIndent()
        }

        OledExportLibrary.MICROPYTHON -> {
            val framesCode = frames.mapIndexed { idx, frame ->
                val bytes = OledEngine.oledPixelsToAdafruitBytes(frame, width, height)
                val pyHex = bytes.joinToString("") { "\\x%02x".format(it.toInt() and 0xFF) }
                "    b\"$pyHex\"  # Frame $idx"
            }.joinToString("\n")

            """
# ============================================================
# LoveBot MicroPython SSD1306 Animation Player
# Target MCU: ESP32 / Raspberry Pi Pico / RP2040
# Display: SSD1306 $width x $height I2C (Monochrome)
# Animation: $cleanName | ${frames.size} Frames @ $fps FPS
# ============================================================

from machine import Pin, I2C
import ssd1306
import framebuf
import time

WIDTH = $width
HEIGHT = $height
FPS = $fps
DELAY_S = ${1.0 / fps.coerceAtLeast(1)}

# Setup I2C (ESP32: scl=22, sda=21 | Pi Pico: scl=5, sda=4)
i2c = I2C(0, scl=Pin(22), sda=Pin(21))
oled = ssd1306.SSD1306_I2C(WIDTH, HEIGHT, i2c)

frames_data = [
$framesCode
]

buffers = [
    framebuf.FrameBuffer(bytearray(data), WIDTH, HEIGHT, framebuf.MONO_HLSB)
    for data in frames_data
]

current = 0
while True:
    oled.blit(buffers[current], 0, 0)
    oled.show()
    current = (current + 1) % len(buffers)
    time.sleep(DELAY_S)
""".trimIndent()
        }
    }
}

// ============================================================
// 5. BINARY .LBA FORMAT ENGINE (FOR TFT DISPLAYS)
// ============================================================

object LbaEngine {
    const val MAGIC_0 = 'L'.code.toByte()
    const val MAGIC_1 = 'B'.code.toByte()
    const val MAGIC_2 = 'A'.code.toByte()
    const val MAGIC_VER = 0x02.toByte() // Version 2 supporting dynamic color modes

    const val HEADER_SIZE = 32

    fun buildLbaBinary(
        width: Int,
        height: Int,
        fps: Int,
        colorMode: ColorMode,
        frames: List<ByteArray>,
        maintainAspectRatio: Boolean
    ): ByteArray {
        val frameSize = colorMode.calculateFrameSize(width, height)
        val frameCount = frames.size
        val totalDataSize = frameCount.toLong() * frameSize

        val crc = CRC32()
        frames.forEach { frame ->
            crc.update(frame)
        }
        val crcVal = crc.value

        val totalBinarySize = HEADER_SIZE + (frameCount * frameSize)
        val buffer = ByteBuffer.allocate(totalBinarySize).order(ByteOrder.LITTLE_ENDIAN)

        // 0..3: Magic
        buffer.put(MAGIC_0)
        buffer.put(MAGIC_1)
        buffer.put(MAGIC_2)
        buffer.put(MAGIC_VER)

        // 4..5: Version (uint16)
        buffer.putShort(2.toShort())

        // 6..7: Width (uint16)
        buffer.putShort(width.toShort())

        // 8..9: Height (uint16)
        buffer.putShort(height.toShort())

        // 10: FPS (uint8)
        buffer.put(fps.toByte())

        // 11: Color Mode ID (uint8)
        buffer.put(colorMode.id.toByte())

        // 12: Bits per pixel (uint8)
        buffer.put(colorMode.bitsPerPixel.toByte())

        // 13: Flags (uint8) -> Bit 0: maintainAspectRatio
        val flags = if (maintainAspectRatio) 1.toByte() else 0.toByte()
        buffer.put(flags)

        // 14..17: Frame Count (uint32)
        buffer.putInt(frameCount)

        // 18..21: Frame Size in Bytes (uint32)
        buffer.putInt(frameSize)

        // 22..25: Total Data Size (uint32)
        buffer.putInt(totalDataSize.toInt())

        // 26..29: CRC32 (uint32)
        buffer.putInt(crcVal.toInt())

        // 30..31: Reserved (uint16)
        buffer.putShort(0.toShort())

        // Frame Payloads
        frames.forEach { frame ->
            if (frame.size == frameSize) {
                buffer.put(frame)
            } else {
                val padded = ByteArray(frameSize)
                System.arraycopy(frame, 0, padded, 0, minOf(frame.size, frameSize))
                buffer.put(padded)
            }
        }

        return buffer.array()
    }

    data class StudioLbaHeader(
        val version: Int,
        val width: Int,
        val height: Int,
        val fps: Int,
        val pixelFormat: StudioPixelFormat,
        val bitsPerPixel: Int,
        val isOled: Boolean,
        val loop: Boolean,
        val frameCount: Int,
        val frameSizeBytes: Int,
        val totalDataSize: Int,
        val crc32: Long,
        val monoFgRgb565: Int,
        val monoBgRgb565: Int,
        val frameDelaysMs: List<Int>
    )

    fun argbPixelsToBoolArray(pixels: IntArray, width: Int, height: Int): BooleanArray {
        val total = width * height
        return BooleanArray(total) { idx ->
            if (idx < pixels.size) {
                val p = pixels[idx]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                (0.299f * r + 0.587f * g + 0.114f * b) >= 64f
            } else false
        }
    }

    /**
     * Builds a Studio .lba binary (v3) containing full metadata:
     * dimensions, frameCount, FPS, display type (TFT/OLED), pixel format (Monochrome/RGB565),
     * configurable monochrome FG/BG colors, per-frame timing table, and CRC32.
     */
    fun buildStudioLbaBinary(project: AnimationProject): ByteArray {
        val w = project.config.width
        val h = project.config.height
        val fps = project.config.fps.coerceIn(1, 255)
        val fmt = project.config.effectivePixelFormat
        val isOled = project.config.tech == DisplayTech.OLED_MONO
        val frameSize = if (fmt == StudioPixelFormat.MONOCHROME) {
            ((w + 7) / 8) * h
        } else {
            w * h * 2
        }
        val frameCount = project.frames.size
        val totalDataSize = frameCount * frameSize
        val metaExtBytes = 6 + (frameCount * 2)

        val encodedFrames = project.frames.map { frame ->
            if (fmt == StudioPixelFormat.MONOCHROME) {
                val bools = argbPixelsToBoolArray(frame.pixels, w, h)
                OledEngine.oledPixelsToAdafruitBytes(bools, w, h)
            } else {
                Rgb565Engine.pixelsToRgb565ByteArray(frame.pixels, w, h)
            }
        }

        val crc = CRC32()
        encodedFrames.forEach { crc.update(it) }
        val crcVal = crc.value

        val buffer = ByteBuffer.allocate(HEADER_SIZE + metaExtBytes + totalDataSize)
            .order(ByteOrder.LITTLE_ENDIAN)

        // 0..3: Magic "LBA\x03"
        buffer.put(MAGIC_0)
        buffer.put(MAGIC_1)
        buffer.put(MAGIC_2)
        buffer.put(0x03.toByte())

        // 4..5: Version = 3
        buffer.putShort(3.toShort())

        // 6..7: Width, 8..9: Height
        buffer.putShort(w.toShort())
        buffer.putShort(h.toShort())

        // 10: FPS
        buffer.put(fps.toByte())

        // 11: Color Mode ID (0 = Mono 1-bit, 3 = RGB565)
        buffer.put(fmt.id.toByte())

        // 12: Bits per pixel (1 or 16)
        buffer.put(fmt.bitsPerPixel.toByte())

        // 13: Flags (bit 0 = aspect, bit 1 = isOled, bit 2 = loop, bit 3 = hasTimingTable)
        var flags = 0x01 or 0x08
        if (isOled) flags = flags or 0x02
        if (project.config.loop) flags = flags or 0x04
        buffer.put(flags.toByte())

        // 14..17: Frame Count, 18..21: Frame Size, 22..25: Total Data Size, 26..29: CRC32
        buffer.putInt(frameCount)
        buffer.putInt(frameSize)
        buffer.putInt(totalDataSize)
        buffer.putInt(crcVal.toInt())

        // 30..31: Metadata extension size in bytes
        buffer.putShort(metaExtBytes.toShort())

        // Metadata extension block:
        // [0..1] monoFgRgb565, [2..3] monoBgRgb565, [4] displayType (0=TFT, 1=OLED), [5] reserved
        buffer.putShort(Rgb565Engine.colorToRgb565(project.config.monoFgColor).toShort())
        buffer.putShort(Rgb565Engine.colorToRgb565(project.config.monoBgColor).toShort())
        buffer.put((if (isOled) 1 else 0).toByte())
        buffer.put(0.toByte())

        // Per-frame durations (uint16 ms each)
        project.frames.forEach { f ->
            buffer.putShort(f.durationMs.coerceIn(1, 65535).toShort())
        }

        // Frame Payloads
        encodedFrames.forEach { frameBytes ->
            if (frameBytes.size == frameSize) {
                buffer.put(frameBytes)
            } else {
                val padded = ByteArray(frameSize)
                System.arraycopy(frameBytes, 0, padded, 0, minOf(frameBytes.size, frameSize))
                buffer.put(padded)
            }
        }

        return buffer.array()
    }

    fun parseStudioLbaHeader(bytes: ByteArray): StudioLbaHeader? {
        if (bytes.size < HEADER_SIZE) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.get() != MAGIC_0 || buf.get() != MAGIC_1 || buf.get() != MAGIC_2) return null
        val magicVer = buf.get().toInt() and 0xFF
        val version = buf.short.toInt() and 0xFFFF
        val width = buf.short.toInt() and 0xFFFF
        val height = buf.short.toInt() and 0xFFFF
        val fps = buf.get().toInt() and 0xFF
        val modeId = buf.get().toInt() and 0xFF
        val bpp = buf.get().toInt() and 0xFF
        val flags = buf.get().toInt() and 0xFF
        val frameCount = buf.int
        val frameSize = buf.int
        val totalData = buf.int
        val crc32 = buf.int.toLong() and 0xFFFFFFFFL
        val metaExtBytes = buf.short.toInt() and 0xFFFF

        val isOled = (flags and 0x02) != 0
        val loop = (flags and 0x04) != 0
        val fmt = if (modeId == StudioPixelFormat.MONOCHROME.id) StudioPixelFormat.MONOCHROME else StudioPixelFormat.RGB565

        var fg565 = 0x07FF
        var bg565 = 0x0000
        val delays = mutableListOf<Int>()
        if (magicVer >= 3 && metaExtBytes >= 6 && bytes.size >= HEADER_SIZE + metaExtBytes) {
            fg565 = buf.short.toInt() and 0xFFFF
            bg565 = buf.short.toInt() and 0xFFFF
            buf.get() // displayType
            buf.get() // reserved
            val delayEntries = minOf(frameCount, (metaExtBytes - 6) / 2)
            for (i in 0 until delayEntries) {
                delays.add(buf.short.toInt() and 0xFFFF)
            }
        }

        return StudioLbaHeader(
            version = version,
            width = width,
            height = height,
            fps = fps,
            pixelFormat = fmt,
            bitsPerPixel = bpp,
            isOled = isOled,
            loop = loop,
            frameCount = frameCount,
            frameSizeBytes = frameSize,
            totalDataSize = totalData,
            crc32 = crc32,
            monoFgRgb565 = fg565,
            monoBgRgb565 = bg565,
            frameDelaysMs = delays
        )
    }

    fun convertBitmapToPixelBuffer(
        sourceBitmap: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
        colorMode: ColorMode,
        maintainAspectRatio: Boolean
    ): ByteArray {
        val scaledBmp: Bitmap = if (maintainAspectRatio) {
            val srcW = sourceBitmap.width
            val srcH = sourceBitmap.height
            val srcAspect = srcW.toFloat() / srcH.toFloat()
            val targetAspect = targetWidth.toFloat() / targetHeight.toFloat()

            var drawW = targetWidth
            var drawH = targetHeight
            if (srcAspect > targetAspect) {
                drawH = (targetWidth / srcAspect).toInt().coerceAtLeast(1)
            } else {
                drawW = (targetHeight * srcAspect).toInt().coerceAtLeast(1)
            }
            val intermediate = Bitmap.createScaledBitmap(sourceBitmap, drawW, drawH, true)
            val result = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(result)
            canvas.drawColor(android.graphics.Color.BLACK)
            val left = (targetWidth - drawW) / 2f
            val top = (targetHeight - drawH) / 2f
            canvas.drawBitmap(intermediate, left, top, null)
            result
        } else {
            Bitmap.createScaledBitmap(sourceBitmap, targetWidth, targetHeight, true)
        }

        val pixels = IntArray(targetWidth * targetHeight)
        scaledBmp.getPixels(pixels, 0, targetWidth, 0, 0, targetWidth, targetHeight)

        val frameSize = colorMode.calculateFrameSize(targetWidth, targetHeight)
        val outBytes = ByteArray(frameSize)

        when (colorMode) {
            ColorMode.MONO_1BIT -> {
                var byteIdx = 0
                var currentByte = 0
                var bitIdx = 0
                for (p in pixels) {
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val lum = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
                    val bit = if (lum >= 128) 1 else 0
                    currentByte = currentByte or (bit shl (7 - bitIdx))
                    bitIdx++
                    if (bitIdx == 8) {
                        if (byteIdx < outBytes.size) {
                            outBytes[byteIdx++] = currentByte.toByte()
                        }
                        currentByte = 0
                        bitIdx = 0
                    }
                }
                if (bitIdx > 0 && byteIdx < outBytes.size) {
                    outBytes[byteIdx] = currentByte.toByte()
                }
            }
            ColorMode.GRAY_4BIT -> {
                var byteIdx = 0
                var i = 0
                while (i < pixels.size) {
                    val p1 = pixels[i]
                    val lum1 = (((p1 shr 16) and 0xFF) * 299 + ((p1 shr 8) and 0xFF) * 587 + (p1 and 0xFF) * 114) / 1000
                    val n1 = (lum1 shr 4) and 0x0F

                    val n2 = if (i + 1 < pixels.size) {
                        val p2 = pixels[i + 1]
                        val lum2 = (((p2 shr 16) and 0xFF) * 299 + ((p2 shr 8) and 0xFF) * 587 + (p2 and 0xFF) * 114) / 1000
                        (lum2 shr 4) and 0x0F
                    } else 0

                    val packed = (n1 shl 4) or n2
                    if (byteIdx < outBytes.size) {
                        outBytes[byteIdx++] = packed.toByte()
                    }
                    i += 2
                }
            }
            ColorMode.GRAY_8BIT -> {
                for (i in pixels.indices) {
                    val p = pixels[i]
                    val lum = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                    outBytes[i] = lum.coerceIn(0, 255).toByte()
                }
            }
            ColorMode.RGB565_16BIT -> {
                var byteIdx = 0
                for (p in pixels) {
                    val r = ((p shr 16) and 0xFF) shr 3
                    val g = ((p shr 8) and 0xFF) shr 2
                    val b = (p and 0xFF) shr 3
                    val rgb565 = (r shl 11) or (g shl 5) or b
                    outBytes[byteIdx++] = ((rgb565 shr 8) and 0xFF).toByte()
                    outBytes[byteIdx++] = (rgb565 and 0xFF).toByte()
                }
            }
            ColorMode.RGB888_24BIT -> {
                var byteIdx = 0
                for (p in pixels) {
                    outBytes[byteIdx++] = ((p shr 16) and 0xFF).toByte()
                    outBytes[byteIdx++] = ((p shr 8) and 0xFF).toByte()
                    outBytes[byteIdx++] = (p and 0xFF).toByte()
                }
            }
        }

        return outBytes
    }

    fun createQuantizedPreviewBitmap(
        sourceBitmap: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
        colorMode: ColorMode,
        maintainAspectRatio: Boolean
    ): Bitmap {
        val bytes = convertBitmapToPixelBuffer(sourceBitmap, targetWidth, targetHeight, colorMode, maintainAspectRatio)
        val result = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(targetWidth * targetHeight)

        when (colorMode) {
            ColorMode.MONO_1BIT -> {
                for (i in pixels.indices) {
                    val byteVal = bytes[i / 8].toInt() and 0xFF
                    val bit = (byteVal shr (7 - (i % 8))) and 0x01
                    val c = if (bit == 1) 0xFF51DFFF.toInt() else 0xFF000000.toInt()
                    pixels[i] = c
                }
            }
            ColorMode.GRAY_4BIT -> {
                for (i in pixels.indices) {
                    val byteVal = bytes[i / 2].toInt() and 0xFF
                    val nibble = if (i % 2 == 0) (byteVal shr 4) and 0x0F else byteVal and 0x0F
                    val gray = nibble * 17
                    pixels[i] = (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
                }
            }
            ColorMode.GRAY_8BIT -> {
                for (i in pixels.indices) {
                    val gray = bytes[i].toInt() and 0xFF
                    pixels[i] = (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
                }
            }
            ColorMode.RGB565_16BIT -> {
                for (i in pixels.indices) {
                    val b1 = bytes[i * 2].toInt() and 0xFF
                    val b2 = bytes[i * 2 + 1].toInt() and 0xFF
                    val rgb565 = (b1 shl 8) or b2
                    val r = ((rgb565 shr 11) and 0x1F) * 255 / 31
                    val g = ((rgb565 shr 5) and 0x3F) * 255 / 63
                    val b = (rgb565 and 0x1F) * 255 / 31
                    pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            ColorMode.RGB888_24BIT -> {
                for (i in pixels.indices) {
                    val r = bytes[i * 3].toInt() and 0xFF
                    val g = bytes[i * 3 + 1].toInt() and 0xFF
                    val b = bytes[i * 3 + 2].toInt() and 0xFF
                    pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        result.setPixels(pixels, 0, targetWidth, 0, 0, targetWidth, targetHeight)
        return result
    }
}

// ============================================================
// 6. DYNAMIC ESP32-S3 TFT PLAYBACK FIRMWARE GENERATOR
// ============================================================

fun generateUniversalEsp32S3PlaybackCode(
    width: Int,
    height: Int,
    fps: Int,
    colorMode: ColorMode
): String {
    val frameSize = colorMode.calculateFrameSize(width, height)

    return """
// ============================================================
// LoveBot ESP32-S3 Universal .lba Animation Player Firmware
// Single Source of Truth: Reads resolution & color mode from .lba header
// Target MCU: ESP32-S3-WROOM-1 / DevKitC-1
// Display: ST7789 / GC9A01 IPS (240x240 / 320x240) SPI DMA
// Active Config: ${width}x${height} @ $fps FPS | ${colorMode.title} (${frameSize} bytes/frame)
// ============================================================

#include <Arduino.h>
#include <SPI.h>
#include <FS.h>
#include <SD.h>       // or LittleFS / SPIFFS
#include <TFT_eSPI.h> // Hardware SPI driver with DMA

#define DISPLAY_WIDTH  240
#define DISPLAY_HEIGHT 240

// 32-Byte Packed LBA Header Structure
#pragma pack(push, 1)
struct LbaHeader {
    char     magic[4];       // "LBA\x02"
    uint16_t version;        // Format version (2)
    uint16_t width;          // Dynamic animation width
    uint16_t height;         // Dynamic animation height
    uint8_t  fps;            // Configured FPS
    uint8_t  colorMode;      // 0=1-bit, 1=4-bit, 2=8-bit, 3=RGB565, 4=RGB888
    uint8_t  bitsPerPixel;   // 1, 4, 8, 16, 24
    uint8_t  flags;          // Bit 0: Maintain aspect ratio
    uint32_t frameCount;     // Total frames
    uint32_t frameSizeBytes; // Exact size per frame
    uint32_t totalDataSize;  // frameCount * frameSizeBytes
    uint32_t crc32;          // Checksum
    uint16_t reserved;       // Padding
};
#pragma pack(pop)

TFT_eSPI tft = TFT_eSPI();
LbaHeader header;
File animFile;
uint8_t* frameBuffer = nullptr;
uint16_t* lineBuffer = nullptr;
unsigned long frameDelayMs = 66;

bool loadLbaAnimation(const char* path) {
    animFile = SD.open(path, FILE_READ);
    if (!animFile) {
        Serial.printf("Error: Could not open %s\n", path);
        return false;
    }

    if (animFile.read((uint8_t*)&header, sizeof(LbaHeader)) != sizeof(LbaHeader)) {
        Serial.println("Error reading .lba header!");
        animFile.close();
        return false;
    }

    if (strncmp(header.magic, "LBA", 3) != 0) {
        Serial.println("Invalid magic: Not a valid LoveBot Animation file!");
        animFile.close();
        return false;
    }

    Serial.println("========================================");
    Serial.println("   LoveBot Dynamic .lba Header Loaded   ");
    Serial.println("========================================");
    Serial.printf("Resolution: %u x %u (Frame Size: %u B)\n", header.width, header.height, header.frameSizeBytes);
    Serial.printf("Color Mode: %u (%u-bit) | FPS: %u | Frames: %u\n", header.colorMode, header.bitsPerPixel, header.fps, header.frameCount);

    frameDelayMs = (header.fps > 0) ? (1000 / header.fps) : 66;

    if (frameBuffer) free(frameBuffer);
    frameBuffer = (uint8_t*)malloc(header.frameSizeBytes);
    if (!frameBuffer) {
        Serial.println("FATAL: Out of memory for frameBuffer!");
        animFile.close();
        return false;
    }

    if (!lineBuffer) {
        lineBuffer = (uint16_t*)malloc(DISPLAY_WIDTH * sizeof(uint16_t));
    }

    tft.fillScreen(TFT_BLACK);
    return true;
}

void renderCurrentFrame() {
    int animW = header.width;
    int animH = header.height;
    int startX = (DISPLAY_WIDTH - animW) / 2;
    int startY = (DISPLAY_HEIGHT - animH) / 2;
    int renderW = min(animW, DISPLAY_WIDTH);
    int renderH = min(animH, DISPLAY_HEIGHT);

    for (int y = 0; y < renderH; y++) {
        int screenY = startY + y;
        if (screenY < 0 || screenY >= DISPLAY_HEIGHT) continue;

        for (int x = 0; x < renderW; x++) {
            int pixelIdx = y * animW + x;
            uint16_t color = 0;

            switch (header.colorMode) {
                case 0: { // 1-bit Monochrome
                    uint8_t byteVal = frameBuffer[pixelIdx / 8];
                    uint8_t bit = (byteVal >> (7 - (pixelIdx % 8))) & 0x01;
                    color = bit ? 0x56FF : TFT_BLACK; // Electric Cyan
                    break;
                }
                case 1: { // 4-bit Grayscale
                    uint8_t byteVal = frameBuffer[pixelIdx / 2];
                    uint8_t nibble = (pixelIdx % 2 == 0) ? (byteVal >> 4) & 0x0F : byteVal & 0x0F;
                    uint8_t gray = nibble * 17;
                    color = tft.color565(gray, gray, gray);
                    break;
                }
                case 2: { // 8-bit Grayscale
                    uint8_t gray = frameBuffer[pixelIdx];
                    color = tft.color565(gray, gray, gray);
                    break;
                }
                case 3: { // RGB565 (16-bit)
                    int off = pixelIdx * 2;
                    color = (frameBuffer[off] << 8) | frameBuffer[off + 1];
                    break;
                }
                case 4: { // RGB888 (24-bit)
                    int off = pixelIdx * 3;
                    color = tft.color565(frameBuffer[off], frameBuffer[off + 1], frameBuffer[off + 2]);
                    break;
                }
            }
            lineBuffer[x] = color;
        }

        int screenX = max(0, startX);
        tft.pushImage(screenX, screenY, renderW, 1, lineBuffer);
    }
}

void setup() {
    Serial.begin(115200);
    Serial.println("LoveBot ESP32-S3 Starting...");

    tft.init();
    tft.setRotation(0);
    tft.fillScreen(TFT_BLACK);
    tft.initDMA();

    // Mount SD or SPIFFS
    if (!SD.begin(5)) { // CS pin 5
        Serial.println("SD card mount failed! Checking SPIFFS...");
    }

    loadLbaAnimation("/lovebot/anim.lba");
}

void loop() {
    static unsigned long lastTime = 0;
    if (!animFile || !frameBuffer) return;

    if (millis() - lastTime >= frameDelayMs) {
        lastTime = millis();

        if (animFile.read(frameBuffer, header.frameSizeBytes) != header.frameSizeBytes) {
            animFile.seek(sizeof(LbaHeader)); // Loop animation
            animFile.read(frameBuffer, header.frameSizeBytes);
        }

        renderCurrentFrame();
    }
}
""".trimIndent()
}

// ============================================================
// 7. AUTHENTIC OLED PIXEL SIMULATOR COMPONENT
// ============================================================

@Composable
fun OledPixelSimulator(
    pixels: BooleanArray,
    width: Int,
    height: Int,
    phosphorColor: OledPhosphorColor,
    modifier: Modifier = Modifier
) {
    val glowAccent = phosphorColor.onColor
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(200.dp)
            .background(Color(0xFF070B11), RoundedCornerShape(16.dp))
            .border(2.dp, glowAccent.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
            .padding(12.dp),
        contentAlignment = Alignment.Center
    ) {
        val safeW = width.coerceAtLeast(1).toFloat()
        val safeH = height.coerceAtLeast(1).toFloat()
        val aspect = safeW / safeH
        val availW = maxWidth * 0.96f
        val availH = maxHeight * 0.92f
        val (targetW, targetH) = if (availW / availH > aspect) {
            (availH * aspect) to availH
        } else {
            availW to (availW / aspect)
        }

        Canvas(
            modifier = Modifier
                .size(targetW, targetH)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xFF030508))
        ) {
            val canvasW = size.width
            val canvasH = size.height
            val pixelW = canvasW / width
            val pixelH = canvasH / height
            val yellowRows = (height * 0.25f).toInt()

            // Subtle phosphor ambient screen glow
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(glowAccent.copy(alpha = 0.08f), Color.Transparent),
                    center = Offset(canvasW / 2f, canvasH / 2f),
                    radius = max(canvasW, canvasH) * 0.7f
                )
            )

            // Draw inactive background pixel grid dots for authentic OLED hardware matrix look
            val inactiveColor = Color(0x10, 0x1A, 0x26)
            for (y in 0 until height step 2) {
                for (x in 0 until width step 2) {
                    val px = x * pixelW
                    val py = y * pixelH
                    drawRect(
                        color = inactiveColor,
                        topLeft = Offset(px, py),
                        size = Size(pixelW * 0.8f, pixelH * 0.8f)
                    )
                }
            }

            // Draw active glowing phosphor pixels
            for (y in 0 until height) {
                val isYellowBand = phosphorColor.isBiColor && (y < yellowRows)
                val activeColor = if (isYellowBand) phosphorColor.topBandColor else phosphorColor.onColor

                for (x in 0 until width) {
                    val idx = y * width + x
                    if (idx < pixels.size && pixels[idx]) {
                        val px = x * pixelW
                        val py = y * pixelH
                        val pSizeW = max(pixelW * 0.88f, 1.2f)
                        val pSizeH = max(pixelH * 0.88f, 1.2f)

                        // Wide soft phosphor halo
                        drawRoundRect(
                            color = activeColor.copy(alpha = 0.14f),
                            topLeft = Offset(px - 1.5f, py - 1.5f),
                            size = Size(pSizeW + 3f, pSizeH + 3f),
                            cornerRadius = CornerRadius(2.5f, 2.5f)
                        )

                        // Inner bloom glow
                        drawRoundRect(
                            color = activeColor.copy(alpha = 0.30f),
                            topLeft = Offset(px - 0.5f, py - 0.5f),
                            size = Size(pSizeW + 1f, pSizeH + 1f),
                            cornerRadius = CornerRadius(1.5f, 1.5f)
                        )

                        // Core bright pixel
                        drawRoundRect(
                            color = activeColor,
                            topLeft = Offset(px, py),
                            size = Size(pSizeW, pSizeH),
                            cornerRadius = CornerRadius(1f, 1f)
                        )
                    }
                }
            }
        }
    }
}

// ============================================================
// 8. MAIN VIDEO & OLED ANIMATION SCREEN COMPOSE UI
// ============================================================

fun copyUriToTempFile(context: Context, uri: Uri, suffix: String = ".tmp"): File {
    val tempFile = File.createTempFile("lovebot_media_", suffix, context.cacheDir)
    context.contentResolver.openInputStream(uri)?.use { input ->
        tempFile.outputStream().use { output ->
            input.copyTo(output)
        }
    }
    return tempFile
}

fun isVideoMedia(displayName: String, mimeType: String?): Boolean {
    val mime = mimeType?.lowercase() ?: ""
    val name = displayName.lowercase()
    return mime.startsWith("video/") ||
            name.endsWith(".mp4") ||
            name.endsWith(".mkv") ||
            name.endsWith(".webm") ||
            name.endsWith(".avi") ||
            name.endsWith(".mov") ||
            name.endsWith(".3gp") ||
            name.endsWith(".flv")
}

fun isGifMedia(displayName: String, mimeType: String?): Boolean {
    val mime = mimeType?.lowercase() ?: ""
    val name = displayName.lowercase()
    return mime == "image/gif" || name.endsWith(".gif")
}

@Composable
fun VideoAnimationScreen(
    isDarkMode: Boolean,
    onBackClick: () -> Unit
) {
    BackHandler { onBackClick() }

    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current

    val primaryPurple = Color(0xFF6745A5)
    val lightPurpleBackArrow = Color(0xFFA78BFA)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)

    // DISPLAY TECH SWITCHER: TFT Color vs OLED Monochrome
    var selectedTech by remember { mutableStateOf(DisplayTech.OLED_MONO) }

    // Common Dimensions State
    var widthInput by remember { mutableStateOf("128") }
    var heightInput by remember { mutableStateOf("64") }
    var maintainAspectRatio by remember { mutableStateOf(true) }
    var selectedPresetName by remember { mutableStateOf("128 × 64 (0.96\"/1.3\" Default)") }
    var selectedFps by remember { mutableIntStateOf(10) }

    // TFT Specific States
    var selectedColorMode by remember { mutableStateOf(ColorMode.RGB565_16BIT) }

    // OLED Specific States
    var selectedPhosphorColor by remember { mutableStateOf(OledPhosphorColor.CYAN_BLUE) }
    var oledThreshold by remember { mutableFloatStateOf(128f) }
    var oledDither by remember { mutableStateOf(false) }
    var oledInvert by remember { mutableStateOf(false) }
    var selectedOledPresetId by remember { mutableStateOf("eyes") }
    var selectedOledLibrary by remember { mutableStateOf(OledExportLibrary.ADAFRUIT_SSD1306) }

    // Media & Playback States
    var selectedMediaUri by remember { mutableStateOf<Uri?>(null) }
    var selectedMediaName by remember { mutableStateOf("") }
    var rawPreviewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var uploadedGifFrames by remember { mutableStateOf<List<GifFrame>>(emptyList()) }
    var isConverting by remember { mutableStateOf(false) }
    var conversionProgress by remember { mutableFloatStateOf(0f) }
    var conversionStatusText by remember { mutableStateOf("") }
    var generatedLbaFile by remember { mutableStateOf<File?>(null) }

    // Multi-frame playback scrubber state
    var isPlaying by remember { mutableStateOf(true) }
    var activeFrameIndex by remember { mutableIntStateOf(0) }
    var customOledFrames by remember { mutableStateOf<List<BooleanArray>>(emptyList()) }
    var customTftBitmaps by remember { mutableStateOf<List<Bitmap>>(emptyList()) }

    // Parsed dimensions
    val parsedWidth = widthInput.toIntOrNull() ?: 128
    val parsedHeight = heightInput.toIntOrNull() ?: 64

    // Validation
    val validation = remember(parsedWidth, parsedHeight, selectedColorMode) {
        validateDimensions(parsedWidth, parsedHeight, selectedColorMode)
    }

    // Media picker launcher
    val mediaPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            selectedMediaUri = uri
            uploadedGifFrames = emptyList()
            var displayName = "animation_source"
            try {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIdx != -1 && cursor.moveToFirst()) {
                        displayName = cursor.getString(nameIdx)
                    }
                }
            } catch (_: Exception) {}
            selectedMediaName = displayName
            val mimeType = try { context.contentResolver.getType(uri) } catch (_: Exception) { null }

            coroutineScope.launch(Dispatchers.IO) {
                try {
                    if (isVideoMedia(displayName, mimeType)) {
                        val tempFile = copyUriToTempFile(context, uri, ".mp4")
                        try {
                            val retriever = MediaMetadataRetriever()
                            retriever.setDataSource(tempFile.absolutePath)
                            val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                            val durMs = durStr?.toLongOrNull() ?: 2000L
                            val totalF = 24
                            val intervalUs = (durMs * 1000L) / totalF
                            val extractedBitmaps = mutableListOf<Bitmap>()
                            val extractedOled = mutableListOf<BooleanArray>()

                            for (i in 0 until totalF) {
                                val timeUs = i * intervalUs
                                val frame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                                    ?: retriever.getFrameAtTime(timeUs)
                                if (frame != null) {
                                    extractedBitmaps.add(frame)
                                    extractedOled.add(
                                        OledEngine.convertBitmapToOledPixels(
                                            sourceBitmap = frame,
                                            targetWidth = parsedWidth.coerceIn(16, 256),
                                            targetHeight = parsedHeight.coerceIn(16, 256),
                                            threshold = oledThreshold.toInt(),
                                            dither = oledDither,
                                            invert = oledInvert,
                                            maintainAspectRatio = maintainAspectRatio
                                        )
                                    )
                                }
                            }
                            retriever.release()
                            withContext(Dispatchers.Main) {
                                uploadedGifFrames = emptyList()
                                customTftBitmaps = extractedBitmaps
                                customOledFrames = extractedOled
                                rawPreviewBitmap = extractedBitmaps.firstOrNull()
                                activeFrameIndex = 0
                                isPlaying = true
                            }
                        } finally {
                            tempFile.delete()
                        }
                    } else if (isGifMedia(displayName, mimeType)) {
                        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                        val decoded = GifDecoder.decode(bytes)
                        withContext(Dispatchers.Main) {
                            if (decoded.isNotEmpty()) {
                                uploadedGifFrames = decoded
                                val extractedBitmaps = decoded.map { it.bitmap }
                                val extractedOled = extractedBitmaps.map { bmp ->
                                    OledEngine.convertBitmapToOledPixels(
                                        sourceBitmap = bmp,
                                        targetWidth = parsedWidth.coerceIn(16, 256),
                                        targetHeight = parsedHeight.coerceIn(16, 256),
                                        threshold = oledThreshold.toInt(),
                                        dither = oledDither,
                                        invert = oledInvert,
                                        maintainAspectRatio = maintainAspectRatio
                                    )
                                }
                                customTftBitmaps = extractedBitmaps
                                customOledFrames = extractedOled
                                rawPreviewBitmap = decoded[0].bitmap
                                activeFrameIndex = 0
                                isPlaying = true
                            } else {
                                uploadedGifFrames = emptyList()
                                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                rawPreviewBitmap = bmp
                                if (bmp != null) {
                                    customTftBitmaps = listOf(bmp)
                                    customOledFrames = listOf(
                                        OledEngine.convertBitmapToOledPixels(
                                            sourceBitmap = bmp,
                                            targetWidth = parsedWidth.coerceIn(16, 256),
                                            targetHeight = parsedHeight.coerceIn(16, 256),
                                            threshold = oledThreshold.toInt(),
                                            dither = oledDither,
                                            invert = oledInvert,
                                            maintainAspectRatio = maintainAspectRatio
                                        )
                                    )
                                }
                                activeFrameIndex = 0
                            }
                        }
                    } else {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            val bmp = BitmapFactory.decodeStream(stream)
                            withContext(Dispatchers.Main) {
                                uploadedGifFrames = emptyList()
                                rawPreviewBitmap = bmp
                                if (bmp != null) {
                                    customTftBitmaps = listOf(bmp)
                                    customOledFrames = listOf(
                                        OledEngine.convertBitmapToOledPixels(
                                            sourceBitmap = bmp,
                                            targetWidth = parsedWidth.coerceIn(16, 256),
                                            targetHeight = parsedHeight.coerceIn(16, 256),
                                            threshold = oledThreshold.toInt(),
                                            dither = oledDither,
                                            invert = oledInvert,
                                            maintainAspectRatio = maintainAspectRatio
                                        )
                                    )
                                }
                                activeFrameIndex = 0
                            }
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, "Could not load media preview: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    // Active OLED Preset Animation Generator
    val activeOledPreset = remember(selectedOledPresetId) {
        OledPresets.ALL.find { it.id == selectedOledPresetId } ?: OledPresets.ALL.first()
    }

    // Determine current frames to render for OLED
    val activeOledFrames: List<BooleanArray> = remember(
        selectedTech,
        customOledFrames,
        selectedOledPresetId,
        rawPreviewBitmap,
        parsedWidth,
        parsedHeight,
        oledThreshold,
        oledDither,
        oledInvert,
        maintainAspectRatio
    ) {
        if (customOledFrames.isNotEmpty()) {
            customOledFrames
        } else if (rawPreviewBitmap != null) {
            listOf(
                OledEngine.convertBitmapToOledPixels(
                    sourceBitmap = rawPreviewBitmap!!,
                    targetWidth = parsedWidth.coerceIn(16, 256),
                    targetHeight = parsedHeight.coerceIn(16, 256),
                    threshold = oledThreshold.toInt(),
                    dither = oledDither,
                    invert = oledInvert,
                    maintainAspectRatio = maintainAspectRatio
                )
            )
        } else {
            (0 until activeOledPreset.frameCount).map { f ->
                activeOledPreset.generator(f, parsedWidth.coerceIn(16, 256), parsedHeight.coerceIn(16, 256))
            }
        }
    }

    val totalFrameCount = if (selectedTech == DisplayTech.OLED_MONO) {
        activeOledFrames.size
    } else {
        if (customTftBitmaps.isNotEmpty()) customTftBitmaps.size else if (rawPreviewBitmap != null) 1 else 0
    }

    // Automatic playback animation timer
    LaunchedEffect(isPlaying, totalFrameCount, selectedFps) {
        if (isPlaying && totalFrameCount > 1) {
            val frameDelay = if (selectedFps > 0) (1000L / selectedFps) else 100L
            while (isActive) {
                delay(frameDelay)
                activeFrameIndex = (activeFrameIndex + 1) % totalFrameCount
            }
        }
    }

    // Currently visible single frame pixels
    val currentOledPixels = remember(activeOledFrames, activeFrameIndex) {
        if (activeOledFrames.isNotEmpty()) {
            val idx = activeFrameIndex.coerceIn(0, activeOledFrames.size - 1)
            activeOledFrames[idx]
        } else BooleanArray(parsedWidth * parsedHeight)
    }

    val currentTftBitmap = remember(customTftBitmaps, rawPreviewBitmap, activeFrameIndex) {
        if (customTftBitmaps.isNotEmpty()) {
            val idx = activeFrameIndex.coerceIn(0, customTftBitmaps.size - 1)
            customTftBitmaps[idx]
        } else {
            rawPreviewBitmap
        }
    }

    // TFT Quantized Preview Bitmap
    val quantizedPreviewBitmap = remember(currentTftBitmap, parsedWidth, parsedHeight, selectedColorMode, maintainAspectRatio) {
        if (currentTftBitmap != null && parsedWidth > 0 && parsedHeight > 0) {
            try {
                LbaEngine.createQuantizedPreviewBitmap(
                    sourceBitmap = currentTftBitmap,
                    targetWidth = parsedWidth.coerceIn(16, 480),
                    targetHeight = parsedHeight.coerceIn(16, 480),
                    colorMode = selectedColorMode,
                    maintainAspectRatio = maintainAspectRatio
                )
            } catch (_: Exception) {
                null
            }
        } else null
    }

    // Dynamic Firmware Code (TFT or OLED)
    val generatedCode = remember(
        selectedTech,
        selectedOledLibrary,
        parsedWidth,
        parsedHeight,
        selectedFps,
        selectedColorMode,
        activeOledFrames
    ) {
        if (selectedTech == DisplayTech.OLED_MONO) {
            val framesToExport = if (activeOledFrames.isNotEmpty()) activeOledFrames.take(48) else listOf(BooleanArray(parsedWidth * parsedHeight))
            generateOledFirmwareCode(
                library = selectedOledLibrary,
                width = parsedWidth,
                height = parsedHeight,
                fps = selectedFps,
                frames = framesToExport,
                animationName = selectedMediaName.ifBlank { activeOledPreset.id }
            )
        } else {
            generateUniversalEsp32S3PlaybackCode(
                width = parsedWidth,
                height = parsedHeight,
                fps = selectedFps,
                colorMode = selectedColorMode
            )
        }
    }

    Scaffold(
        containerColor = if (isDarkMode) Color(0xFF171321) else Color(0xFFF5F0FF)
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            // ----------------------------------------------------
            // 1. TOP HEADER WITH BACK ARROW
            // ----------------------------------------------------
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onBackClick,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = lightPurpleBackArrow,
                        modifier = Modifier.size(24.dp)
                    )
                }

                Spacer(Modifier.width(8.dp))

                Column {
                    Text(
                        text = "Display Animation Studio",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                    Text(
                        text = "TFT (Color SPI DMA) & OLED (Monochrome SSD1306 / U8g2)",
                        fontSize = 12.sp,
                        color = textColor.copy(alpha = 0.7f)
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            // ----------------------------------------------------
            // 2. DISPLAY TECH SWITCHER (TFT vs OLED)
            // ----------------------------------------------------
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = cardBg),
                border = BorderStroke(1.5.dp, primaryPurple)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp)
                ) {
                    Text(
                        text = "Select Target Display Hardware",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Spacer(Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        DisplayTech.entries.forEach { tech ->
                            val isSelected = selectedTech == tech
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (isSelected) primaryPurple else (if (isDarkMode) Color(0xFF2C223D) else Color(0xFFEDE3FD)),
                                border = if (isSelected) null else BorderStroke(1.dp, borderColor),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        selectedTech = tech
                                        if (tech == DisplayTech.OLED_MONO) {
                                            widthInput = "128"
                                            heightInput = "64"
                                            selectedPresetName = "128 × 64 (0.96\"/1.3\" Default)"
                                            selectedColorMode = ColorMode.MONO_1BIT
                                        } else {
                                            widthInput = "240"
                                            heightInput = "240"
                                            selectedPresetName = "240 × 240 (GC9A01/ST7789)"
                                            selectedColorMode = ColorMode.RGB565_16BIT
                                        }
                                    }
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(tech.icon, fontSize = 22.sp)
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = tech.title,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = if (isSelected) Color.White else textColor
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = tech.subtitle,
                                        fontSize = 10.sp,
                                        textAlign = TextAlign.Center,
                                        color = if (isSelected) Color.White.copy(alpha = 0.8f) else textColor.copy(alpha = 0.65f),
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // ----------------------------------------------------
            // 3. LIVE SIMULATOR (AUTHENTIC OLED MATRIX OR TFT VISOR)
            // ----------------------------------------------------
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isDarkMode) Color(0xFF1D1728) else Color(0xFF282038)
                ),
                border = BorderStroke(1.5.dp, primaryPurple)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Header Bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .background(Color(0xFF4EFA9D), CircleShape)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (selectedTech == DisplayTech.OLED_MONO) "SSD1306 / SH1106 OLED Simulator" else "ST7789 / GC9A01 TFT Visor",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.weight(1f))
                        Surface(
                            color = primaryPurple.copy(alpha = 0.35f),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "${parsedWidth}x${parsedHeight} · $selectedFps FPS",
                                color = Color(0xFFD4BBFF),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    // Screen Display Canvas
                    if (selectedTech == DisplayTech.OLED_MONO) {
                        OledPixelSimulator(
                            pixels = currentOledPixels,
                            width = parsedWidth.coerceIn(16, 256),
                            height = parsedHeight.coerceIn(16, 256),
                            phosphorColor = selectedPhosphorColor
                        )
                    } else {
                        // TFT Visor
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(200.dp)
                                .background(Color(0xFF0F0B18), RoundedCornerShape(20.dp))
                                .border(1.5.dp, primaryPurple.copy(alpha = 0.6f), RoundedCornerShape(20.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            if (quantizedPreviewBitmap != null) {
                                Image(
                                    bitmap = quantizedPreviewBitmap.asImageBitmap(),
                                    contentDescription = "Quantized Preview",
                                    modifier = Modifier
                                        .fillMaxHeight(0.85f)
                                        .aspectRatio(parsedWidth.toFloat() / parsedHeight.toFloat().coerceAtLeast(1f))
                                )
                            } else {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("🤖", fontSize = 48.sp)
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        text = "LoveBot TFT Color Screen (240x240)",
                                        color = Color.White,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp
                                    )
                                    Text(
                                        text = "Upload GIF / Video to render color frames",
                                        color = Color(0xFFA78BFA),
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    // Scrubber & Playback Controls Bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = {
                                if (!isPlaying && totalFrameCount > 1 && activeFrameIndex >= totalFrameCount - 1) {
                                    activeFrameIndex = 0
                                }
                                isPlaying = !isPlaying
                            },
                            modifier = Modifier
                                .size(36.dp)
                                .background(primaryPurple, CircleShape)
                        ) {
                            Icon(
                                imageVector = if (isPlaying && totalFrameCount > 1) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = "Play/Pause",
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Spacer(Modifier.width(12.dp))

                        if (totalFrameCount > 1) {
                            Text(
                                text = "Frame ${activeFrameIndex + 1} / $totalFrameCount",
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.width(8.dp))
                            Slider(
                                value = activeFrameIndex.toFloat(),
                                onValueChange = {
                                    isPlaying = false
                                    activeFrameIndex = it.toInt().coerceIn(0, totalFrameCount - 1)
                                },
                                valueRange = 0f..(totalFrameCount - 1).toFloat(),
                                modifier = Modifier.weight(1f),
                                colors = SliderDefaults.colors(
                                    thumbColor = Color(0xFF4EFA9D),
                                    activeTrackColor = Color(0xFF4EFA9D),
                                    inactiveTrackColor = Color.White.copy(alpha = 0.2f)
                                )
                            )
                        } else {
                            Text(
                                text = selectedMediaName.ifBlank { "Ready for Playback" },
                                color = Color.White.copy(alpha = 0.8f),
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    // Media Picker Button
                    OutlinedButton(
                        onClick = { mediaPickerLauncher.launch("*/*") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        shape = RoundedCornerShape(22.dp),
                        border = BorderStroke(1.dp, Color(0xFFD4BBFF).copy(alpha = 0.6f))
                    ) {
                        Icon(
                            imageVector = Icons.Filled.UploadFile,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (selectedMediaName.isNotBlank()) "Change Media (${selectedMediaName.take(18)}...)" else "Upload GIF / Video / Image",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // ----------------------------------------------------
            // 4. OLED BUILT-IN ANIMATION PRESETS (oledanimationmaker.com style)
            // ----------------------------------------------------
            if (selectedTech == DisplayTech.OLED_MONO) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        Text(
                            text = "Preset Robot Animations",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = primaryPurple
                        )
                        Text(
                            text = "Instant 1-click animations like oledanimationmaker.com",
                            fontSize = 11.sp,
                            color = textColor.copy(alpha = 0.7f)
                        )

                        Spacer(Modifier.height(12.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OledPresets.ALL.forEach { preset ->
                                val isSelected = selectedOledPresetId == preset.id && customOledFrames.isEmpty()
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isSelected) primaryPurple else (if (isDarkMode) Color(0xFF2C223D) else Color(0xFFEDE3FD)),
                                    border = if (isSelected) null else BorderStroke(1.dp, borderColor),
                                    modifier = Modifier.clickable {
                                        selectedOledPresetId = preset.id
                                        customOledFrames = emptyList() // clear custom to show preset
                                        activeFrameIndex = 0
                                        isPlaying = true
                                    }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(preset.icon, fontSize = 16.sp)
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = preset.title,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            fontSize = 12.sp,
                                            color = if (isSelected) Color.White else textColor
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(14.dp))

                        // OLED Phosphor Color Selector
                        Text(
                            text = "OLED Phosphor Glow Theme",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = textColor
                        )
                        Spacer(Modifier.height(8.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OledPhosphorColor.entries.forEach { phosphor ->
                                val isSelected = selectedPhosphorColor == phosphor
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (isSelected) primaryPurple.copy(alpha = 0.2f) else Color.Transparent,
                                    border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, if (isSelected) phosphor.onColor else borderColor),
                                    modifier = Modifier
                                        .widthIn(min = 58.dp)
                                        .clickable { selectedPhosphorColor = phosphor }
                                ) {
                                    Column(
                                        modifier = Modifier.padding(vertical = 8.dp, horizontal = 8.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(16.dp)
                                                .background(phosphor.onColor, CircleShape)
                                                .border(1.dp, Color.White.copy(alpha = 0.5f), CircleShape)
                                        )
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            text = phosphor.title.split(" ").first(),
                                            fontSize = 10.sp,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                            color = textColor,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(14.dp))

                        // Threshold & Dithering Controls
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Binarize Threshold: ${oledThreshold.toInt()}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = textColor,
                                modifier = Modifier.weight(1f)
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Invert", fontSize = 11.sp, color = textColor)
                                Switch(
                                    checked = oledInvert,
                                    onCheckedChange = { oledInvert = it },
                                    modifier = Modifier.scale(0.75f)
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Dither", fontSize = 11.sp, color = textColor)
                                Switch(
                                    checked = oledDither,
                                    onCheckedChange = { oledDither = it },
                                    modifier = Modifier.scale(0.75f)
                                )
                            }
                        }

                        Slider(
                            value = oledThreshold,
                            onValueChange = { oledThreshold = it },
                            valueRange = 0f..255f,
                            colors = SliderDefaults.colors(
                                thumbColor = primaryPurple,
                                activeTrackColor = primaryPurple
                            )
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))
            }

            // ----------------------------------------------------
            // 5. RESOLUTION & CONFIGURATION CARD
            // ----------------------------------------------------
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = cardBg),
                border = BorderStroke(1.dp, borderColor)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                ) {
                    Text(
                        text = "Resolution Presets & Custom Geometry",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Spacer(Modifier.height(10.dp))

                    val presetsToShow = if (selectedTech == DisplayTech.OLED_MONO) OLED_RESOLUTION_PRESETS else TFT_RESOLUTION_PRESETS

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        presetsToShow.forEach { preset ->
                            val isSelected = selectedPresetName == preset.name
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (isSelected) primaryPurple else (if (isDarkMode) Color(0xFF2C223D) else Color(0xFFEDE3FD)),
                                border = if (isSelected) null else BorderStroke(1.dp, borderColor),
                                modifier = Modifier.clickable {
                                    selectedPresetName = preset.name
                                    widthInput = preset.width.toString()
                                    heightInput = preset.height.toString()
                                }
                            ) {
                                Text(
                                    text = preset.name,
                                    fontSize = 12.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSelected) Color.White else textColor,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    // Custom Width & Height Inputs
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedTextField(
                            value = widthInput,
                            onValueChange = {
                                widthInput = it.filter { c: Char -> c.isDigit() }.take(4)
                                selectedPresetName = ""
                            },
                            label = { Text("Width (px)") },
                            modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            shape = RoundedCornerShape(12.dp)
                        )
                        OutlinedTextField(
                            value = heightInput,
                            onValueChange = {
                                heightInput = it.filter { c: Char -> c.isDigit() }.take(4)
                                selectedPresetName = ""
                            },
                            label = { Text("Height (px)") },
                            modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            shape = RoundedCornerShape(12.dp)
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    // FPS Selection Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Frame Rate:",
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = textColor
                        )
                        Spacer(Modifier.width(10.dp))
                        FPS_OPTIONS.forEach { fps ->
                            val isSelected = selectedFps == fps
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (isSelected) primaryPurple else Color.Transparent,
                                border = BorderStroke(1.dp, if (isSelected) primaryPurple else borderColor),
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .clickable { selectedFps = fps }
                            ) {
                                Text(
                                    text = "$fps",
                                    fontSize = 12.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    color = if (isSelected) Color.White else textColor,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // ----------------------------------------------------
            // 6. TFT-SPECIFIC COLOR MODE (IF IN TFT MODE)
            // ----------------------------------------------------
            if (selectedTech == DisplayTech.TFT_COLOR) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        Text(
                            text = "TFT Hardware Color Depth",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = primaryPurple
                        )
                        Text(
                            text = "Native ST7789/GC9A01 format with zero MCU overhead",
                            fontSize = 11.sp,
                            color = textColor.copy(alpha = 0.7f)
                        )

                        Spacer(Modifier.height(12.dp))

                        ColorMode.entries.forEach { mode ->
                            val isSelected = selectedColorMode == mode
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (isSelected) primaryPurple.copy(alpha = 0.15f) else Color.Transparent,
                                border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, if (isSelected) primaryPurple else borderColor),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .clickable { selectedColorMode = mode }
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = isSelected,
                                        onClick = { selectedColorMode = mode },
                                        colors = RadioButtonDefaults.colors(selectedColor = primaryPurple)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text(
                                            text = mode.title,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp,
                                            color = textColor
                                        )
                                        Text(
                                            text = mode.description,
                                            fontSize = 11.sp,
                                            color = textColor.copy(alpha = 0.7f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
            }

            // ----------------------------------------------------
            // 7. TFT BINARY BUILDER (.lba)
            // ----------------------------------------------------
            if (selectedTech == DisplayTech.TFT_COLOR) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .background(primaryPurple.copy(alpha = 0.15f), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("⚙️", fontSize = 16.sp)
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Build .lba Binary File",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryPurple
                                )
                                Text(
                                    text = "Compiles 32-byte header with CRC32 for SD card / SPIFFS",
                                    fontSize = 11.sp,
                                    color = textColor.copy(alpha = 0.7f)
                                )
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        if (isConverting) {
                            LinearProgressIndicator(
                                progress = { conversionProgress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(8.dp),
                                color = primaryPurple,
                                trackColor = primaryPurple.copy(alpha = 0.2f),
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = conversionStatusText,
                                fontSize = 12.sp,
                                color = primaryPurple,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.height(12.dp))
                        }

                        Button(
                            onClick = {
                                if (!validation.isValid) {
                                    Toast.makeText(context, "Please fix resolution errors first", Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                isConverting = true
                                conversionProgress = 0.1f
                                conversionStatusText = "Initializing media decoder..."

                                coroutineScope.launch(Dispatchers.IO) {
                                    try {
                                        val frames = mutableListOf<ByteArray>()
                                        if (selectedMediaUri != null) {
                                            val uri = selectedMediaUri!!
                                            val mimeType = try { context.contentResolver.getType(uri) } catch (_: Exception) { null }
                                            val isVideo = isVideoMedia(selectedMediaName, mimeType)
                                            val isGif = isGifMedia(selectedMediaName, mimeType)

                                            if (isVideo) {
                                                withContext(Dispatchers.Main) {
                                                    conversionStatusText = "Buffering video to cache..."
                                                }
                                                val tempFile = copyUriToTempFile(context, uri, ".mp4")
                                                try {
                                                    val retriever = MediaMetadataRetriever()
                                                    retriever.setDataSource(tempFile.absolutePath)
                                                    val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                                    val durationMs = durStr?.toLongOrNull() ?: 2000L
                                                    val totalFrames = ((durationMs / 1000f) * selectedFps).toInt().coerceIn(1, 150)

                                                    for (i in 0 until totalFrames) {
                                                        val timeUs = (i * 1_000_000L) / selectedFps
                                                        val bmp = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                                                            ?: retriever.getFrameAtTime(timeUs)
                                                            ?: rawPreviewBitmap

                                                        if (bmp != null) {
                                                            val frameBytes = LbaEngine.convertBitmapToPixelBuffer(
                                                                sourceBitmap = bmp,
                                                                targetWidth = parsedWidth,
                                                                targetHeight = parsedHeight,
                                                                colorMode = selectedColorMode,
                                                                maintainAspectRatio = maintainAspectRatio
                                                            )
                                                            frames.add(frameBytes)
                                                        }
                                                        withContext(Dispatchers.Main) {
                                                            conversionProgress = (i + 1).toFloat() / totalFrames
                                                            conversionStatusText = "Encoding frame ${i + 1}/$totalFrames..."
                                                        }
                                                    }
                                                    retriever.release()
                                                } finally {
                                                    tempFile.delete()
                                                }
                                            } else if (isGif) {
                                                val sourceFrames = uploadedGifFrames.ifEmpty {
                                                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                                                    GifDecoder.decode(bytes)
                                                }

                                                if (sourceFrames.isNotEmpty()) {
                                                    val maxAllowed = 120
                                                    val framesToProcess = if (sourceFrames.size <= maxAllowed) {
                                                        sourceFrames
                                                    } else {
                                                        val step = sourceFrames.size.toFloat() / maxAllowed
                                                        (0 until maxAllowed).map { i ->
                                                            val idx = (i * step).toInt().coerceIn(0, sourceFrames.size - 1)
                                                            sourceFrames[idx]
                                                        }
                                                    }
                                                    val totalF = framesToProcess.size
                                                    for ((i, gf) in framesToProcess.withIndex()) {
                                                        val frameBytes = LbaEngine.convertBitmapToPixelBuffer(
                                                            sourceBitmap = gf.bitmap,
                                                            targetWidth = parsedWidth,
                                                            targetHeight = parsedHeight,
                                                            colorMode = selectedColorMode,
                                                            maintainAspectRatio = maintainAspectRatio
                                                        )
                                                        frames.add(frameBytes)
                                                        withContext(Dispatchers.Main) {
                                                            conversionProgress = (i + 1).toFloat() / totalF
                                                            conversionStatusText = "Encoding GIF frame ${i + 1}/$totalF..."
                                                        }
                                                    }
                                                } else if (rawPreviewBitmap != null) {
                                                    val pBytes = LbaEngine.convertBitmapToPixelBuffer(
                                                        sourceBitmap = rawPreviewBitmap!!,
                                                        targetWidth = parsedWidth,
                                                        targetHeight = parsedHeight,
                                                        colorMode = selectedColorMode,
                                                        maintainAspectRatio = maintainAspectRatio
                                                    )
                                                    frames.add(pBytes)
                                                }
                                            } else {
                                                // Single Image
                                                if (rawPreviewBitmap != null) {
                                                    val pBytes = LbaEngine.convertBitmapToPixelBuffer(
                                                        sourceBitmap = rawPreviewBitmap!!,
                                                        targetWidth = parsedWidth,
                                                        targetHeight = parsedHeight,
                                                        colorMode = selectedColorMode,
                                                        maintainAspectRatio = maintainAspectRatio
                                                    )
                                                    frames.add(pBytes)
                                                }
                                            }
                                        } else {
                                            // Fallback dummy frame
                                            val frameSize = selectedColorMode.calculateFrameSize(parsedWidth, parsedHeight)
                                            frames.add(ByteArray(frameSize) { 0x55.toByte() })
                                        }

                                        withContext(Dispatchers.Main) {
                                            conversionStatusText = "Writing .lba binary with CRC32..."
                                            conversionProgress = 0.95f
                                        }

                                        val lbaBytes = LbaEngine.buildLbaBinary(
                                            width = parsedWidth,
                                            height = parsedHeight,
                                            fps = selectedFps,
                                            colorMode = selectedColorMode,
                                            frames = frames,
                                            maintainAspectRatio = maintainAspectRatio
                                        )

                                        val outDir = context.getExternalFilesDir(null) ?: context.filesDir
                                        val animName = selectedMediaName.substringBeforeLast(".").ifBlank { "lovebot_anim" }
                                        val lbaFile = File(outDir, "${animName}_${parsedWidth}x${parsedHeight}.lba")
                                        FileOutputStream(lbaFile).use { it.write(lbaBytes) }

                                        withContext(Dispatchers.Main) {
                                            generatedLbaFile = lbaFile
                                            isConverting = false
                                            conversionProgress = 1.0f
                                            Toast.makeText(context, "Saved ${lbaFile.name} (${"%,d".format(lbaBytes.size)} bytes) 🎉", Toast.LENGTH_LONG).show()
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            isConverting = false
                                            Toast.makeText(context, "Conversion failed: ${e.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp),
                            shape = RoundedCornerShape(22.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                        ) {
                            Text("⚡ Build .lba Binary", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }

                        if (generatedLbaFile != null) {
                            Spacer(Modifier.height(10.dp))
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Color(0xFF1B8A50).copy(alpha = 0.12f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.CheckCircle,
                                        contentDescription = null,
                                        tint = Color(0xFF1B8A50),
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "${generatedLbaFile!!.name} · ${"%,d".format(generatedLbaFile!!.length())} bytes ready for SD card",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF1B8A50)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
            }

            // ----------------------------------------------------
            // 8. C++ FIRMWARE CODE GENERATOR (SSD1306 / U8G2 / TFT_eSPI)
            // ----------------------------------------------------
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = cardBg),
                border = BorderStroke(1.dp, borderColor)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .background(primaryPurple.copy(alpha = 0.15f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("⚡", fontSize = 16.sp)
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (selectedTech == DisplayTech.OLED_MONO) "OLED C++ / INO Code Generator" else "Universal ESP32-S3 TFT Firmware",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryPurple
                            )
                            Text(
                                text = if (selectedTech == DisplayTech.OLED_MONO) "Compilable Arduino PROGMEM bitmaps" else "Hardware SPI + DMA playback code",
                                fontSize = 11.sp,
                                color = textColor.copy(alpha = 0.7f)
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    // OLED Library Target Tabs
                    if (selectedTech == DisplayTech.OLED_MONO) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OledExportLibrary.entries.forEach { lib ->
                                val isSelected = selectedOledLibrary == lib
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (isSelected) primaryPurple else (if (isDarkMode) Color(0xFF2C223D) else Color(0xFFEDE3FD)),
                                    border = if (isSelected) null else BorderStroke(1.dp, borderColor),
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable { selectedOledLibrary = lib }
                                ) {
                                    Column(
                                        modifier = Modifier.padding(vertical = 8.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        Text(
                                            text = lib.title.split(" ").first(),
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            fontSize = 12.sp,
                                            color = if (isSelected) Color.White else textColor
                                        )
                                        Text(
                                            text = lib.badge,
                                            fontSize = 9.sp,
                                            color = if (isSelected) Color.White.copy(alpha = 0.8f) else textColor.copy(alpha = 0.6f)
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                    }

                    // Code Viewer Box
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp)
                            .background(Color(0xFF140F20), RoundedCornerShape(14.dp))
                            .border(1.dp, Color(0xFF3B2D54), RoundedCornerShape(14.dp))
                            .padding(12.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .horizontalScroll(rememberScrollState())
                        ) {
                            Text(
                                text = generatedCode,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = Color(0xFF80FFEA),
                                lineHeight = 16.sp
                            )
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    // Copy & Send Buttons
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(generatedCode))
                                Toast.makeText(context, "Arduino code copied to clipboard! 📋", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp),
                            shape = RoundedCornerShape(23.dp),
                            border = BorderStroke(1.5.dp, primaryPurple)
                        ) {
                            Text("📋 Copy Code", color = primaryPurple, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }

                        Button(
                            onClick = {
                                Toast.makeText(
                                    context,
                                    "Beaming animation (${parsedWidth}x${parsedHeight}) to LoveBot! 🚀 🤖",
                                    Toast.LENGTH_LONG
                                ).show()
                            },
                            modifier = Modifier
                                .weight(1.2f)
                                .height(46.dp),
                            shape = RoundedCornerShape(23.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Send to LoveBot 🚀", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun Modifier.scale(scale: Float): Modifier = this.then(
    Modifier.size((48 * scale).dp)
)
