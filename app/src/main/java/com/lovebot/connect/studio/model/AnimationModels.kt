package com.lovebot.connect.studio.model

import com.lovebot.connect.DisplayTech
import com.lovebot.connect.OledPhosphorColor
import java.util.UUID

enum class PlaybackDirection(val label: String) {
    FORWARD("Forward ▶"),
    REVERSE("Reverse ◀"),
    PING_PONG("Ping-Pong ⮀")
}

enum class StudioPixelFormat(val id: Int, val label: String, val bitsPerPixel: Int) {
    MONOCHROME(0, "Monochrome", 1),
    RGB565(3, "RGB565", 16)
}

data class DisplayConfig(
    val driver: String = "ST7789",
    val displayType: String = "TFT IPS",
    val width: Int = 240,
    val height: Int = 240,
    val fps: Int = 10,
    val loop: Boolean = true,
    val colorMode: String = "RGB565",
    val playbackDirection: PlaybackDirection = PlaybackDirection.FORWARD,
    val tech: DisplayTech = DisplayTech.TFT_COLOR,
    val phosphorColor: OledPhosphorColor = OledPhosphorColor.CYAN_BLUE,
    val pixelFormat: StudioPixelFormat = StudioPixelFormat.RGB565,
    val monoFgColor: Int = 0xFF00E5FF.toInt(),
    val monoBgColor: Int = 0xFF000000.toInt()
) {
    val effectivePixelFormat: StudioPixelFormat
        get() = if (tech == DisplayTech.OLED_MONO) StudioPixelFormat.MONOCHROME else pixelFormat

    val displayLabel: String
        get() = if (tech == DisplayTech.OLED_MONO) "OLED" else "TFT"

    val totalFrameTimeMs: Int
        get() = if (fps > 0) 1000 / fps else 100

    val frameSizeBytes: Int
        get() = if (effectivePixelFormat == StudioPixelFormat.MONOCHROME) {
            ((width + 7) / 8) * height
        } else {
            width * height * 2
        }
}

data class AnimationFrame(
    val id: String = UUID.randomUUID().toString(),
    val durationMs: Int = 100,
    // Storing pixels as 32-bit ARGB IntArray (size = width * height)
    // for seamless Compose canvas drawing and instant RGB565 quantization
    val pixels: IntArray = IntArray(240 * 240) { 0xFF000000.toInt() }
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as AnimationFrame
        return id == other.id && durationMs == other.durationMs && pixels.contentEquals(other.pixels)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + durationMs
        result = 31 * result + pixels.contentHashCode()
        return result
    }

    fun clone(newId: String = UUID.randomUUID().toString()): AnimationFrame {
        return AnimationFrame(
            id = newId,
            durationMs = this.durationMs,
            pixels = this.pixels.clone()
        )
    }
}

data class AnimationProject(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "My Animation",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val config: DisplayConfig = DisplayConfig(),
    val frames: List<AnimationFrame> = listOf(AnimationFrame(pixels = IntArray(240 * 240) { 0xFF000000.toInt() })),
    val category: String = "Custom Templates"
) {
    val totalDurationMs: Int
        get() = frames.sumOf { it.durationMs }

    val frameCount: Int
        get() = frames.size

    fun withSelectedFrames(selectedFrameIds: Set<String>): AnimationProject {
        val selected = frames.filter { it.id in selectedFrameIds }
        return copy(frames = selected)
    }
}

data class ResolutionPreset(
    val name: String,
    val width: Int,
    val height: Int,
    val description: String
)

val TFT_STUDIO_RESOLUTIONS = listOf(
    ResolutionPreset("240 × 240", 240, 240, "Default LoveBot / ST7789 & GC9A01 Round/Square"),
    ResolutionPreset("320 × 240", 320, 240, "Standard 2.4\" / 2.8\" ILI9341 / ST7789 TFT"),
    ResolutionPreset("160 × 128", 160, 128, "Compact 1.8\" ST7735 TFT"),
    ResolutionPreset("128 × 128", 128, 128, "Square 1.44\" ST7735 Mini TFT"),
    ResolutionPreset("240 × 135", 240, 135, "TTGO T-Display ESP32-S3 TFT"),
    ResolutionPreset("280 × 240", 280, 240, "1.69\" Rounded Rectangle IPS")
)

val OLED_STUDIO_RESOLUTIONS = listOf(
    ResolutionPreset("128 × 64", 128, 64, "Default 0.96\" / 1.3\" SSD1306 / SH1106 OLED"),
    ResolutionPreset("128 × 32", 128, 32, "Narrow 0.91\" SSD1306 OLED"),
    ResolutionPreset("72 × 40", 72, 40, "Micro 0.42\" OLED"),
    ResolutionPreset("64 × 48", 64, 48, "SparkFun Micro 0.66\" OLED"),
    ResolutionPreset("96 × 16", 96, 16, "Slim 0.69\" Bar OLED")
)

val FPS_PRESETS = listOf(5, 10, 15, 20, 24, 30, 60)
