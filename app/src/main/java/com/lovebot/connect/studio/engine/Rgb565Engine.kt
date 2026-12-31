package com.lovebot.connect.studio.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

enum class ScaleFitMode(val label: String) {
    FIT_CENTER("Fit Center (Letterbox)"),
    CENTER_CROP("Center Crop (Fill)"),
    STRETCH("Stretch to Fill")
}

enum class ImportMatrixStyle(val label: String, val fgColor: Int, val bgColor: Int) {
    CYBER_CYAN("Cyber Cyan Matrix", 0xFF00E5FF.toInt(), 0xFF000000.toInt()),
    TURQUOISE_MATRIX("Turquoise Glow", 0xFF00E5D0.toInt(), 0xFF000000.toInt()),
    FULL_COLOR("Full Color RGB565", 0, 0),
    MONOCHROME_OLED("Crisp White OLED", 0xFFFFFFFF.toInt(), 0xFF000000.toInt()),
    AMBER_OLED("Warm Amber OLED", 0xFFFFB300.toInt(), 0xFF000000.toInt()),
    HACKER_GREEN("Matrix Green", 0xFF00FF66.toInt(), 0xFF000000.toInt())
}

object Rgb565Engine {

    /**
     * Converts 32-bit ARGB Int to 16-bit RGB565 Int (0x0000..0xFFFF).
     */
    fun colorToRgb565(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return ((r and 0xF8) shl 8) or ((g and 0xFC) shl 3) or (b shr 3)
    }

    /**
     * Converts 16-bit RGB565 back to 32-bit ARGB Int for exact hardware visual simulation.
     */
    fun rgb565ToColor(rgb565: Int): Int {
        val r = ((rgb565 shr 11) and 0x1F) * 255 / 31
        val g = ((rgb565 shr 5) and 0x3F) * 255 / 63
        val b = (rgb565 and 0x1F) * 255 / 31
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /**
     * Quantizes an entire ARGB IntArray to true RGB565 and returns the quantized ARGB preview IntArray.
     */
    fun quantizePixelsToRgb565(pixels: IntArray, dither: Boolean, width: Int, height: Int): IntArray {
        val result = IntArray(pixels.size)
        if (!dither) {
            for (i in pixels.indices) {
                result[i] = rgb565ToColor(colorToRgb565(pixels[i]))
            }
            return result
        }

        // Floyd-Steinberg error-diffusion dithering for RGB565
        val rErr = FloatArray(width * height)
        val gErr = FloatArray(width * height)
        val bErr = FloatArray(width * height)

        for (i in pixels.indices) {
            val p = pixels[i]
            rErr[i] = ((p shr 16) and 0xFF).toFloat()
            gErr[i] = ((p shr 8) and 0xFF).toFloat()
            bErr[i] = (p and 0xFF).toFloat()
        }

        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * width + x
                val curR = rErr[idx].coerceIn(0f, 255f)
                val curG = gErr[idx].coerceIn(0f, 255f)
                val curB = bErr[idx].coerceIn(0f, 255f)

                // Quantize to 5-6-5 levels
                val qR = (Math.round(curR / 255f * 31f) * 255f / 31f).coerceIn(0f, 255f)
                val qG = (Math.round(curG / 255f * 63f) * 255f / 63f).coerceIn(0f, 255f)
                val qB = (Math.round(curB / 255f * 31f) * 255f / 31f).coerceIn(0f, 255f)

                result[idx] = (0xFF shl 24) or (qR.toInt() shl 16) or (qG.toInt() shl 8) or qB.toInt()

                val errR = curR - qR
                val errG = curG - qG
                val errB = curB - qB

                fun diffuse(dx: Int, dy: Int, factor: Float) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx in 0 until width && ny in 0 until height) {
                        val nIdx = ny * width + nx
                        rErr[nIdx] += errR * factor
                        gErr[nIdx] += errG * factor
                        bErr[nIdx] += errB * factor
                    }
                }

                diffuse(1, 0, 7f / 16f)
                diffuse(-1, 1, 3f / 16f)
                diffuse(0, 1, 5f / 16f)
                diffuse(1, 1, 1f / 16f)
            }
        }

        return result
    }

    /**
     * Converts an ARGB IntArray into a raw ByteArray of RGB565 bytes (Big-Endian for ST7789 SPI).
     */
    fun pixelsToRgb565ByteArray(pixels: IntArray, width: Int, height: Int, dither: Boolean = false): ByteArray {
        val quantized = if (dither) quantizePixelsToRgb565(pixels, true, width, height) else pixels
        val out = ByteArray(width * height * 2)
        var byteIdx = 0
        for (p in quantized) {
            val rgb565 = colorToRgb565(p)
            out[byteIdx++] = ((rgb565 shr 8) and 0xFF).toByte() // MSB
            out[byteIdx++] = (rgb565 and 0xFF).toByte()        // LSB
        }
        return out
    }

    /**
     * Applies image adjustments (brightness, contrast, saturation) to a source Bitmap and resizes it.
     */
    fun processBitmapFrame(
        source: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
        fitMode: ScaleFitMode = ScaleFitMode.FIT_CENTER,
        brightness: Float = 0f,   // -100 to 100
        contrast: Float = 1f,     // 0.5 to 2.0
        saturation: Float = 1f,   // 0.0 to 2.0
        zoomScale: Float = 1.0f   // 0.5 to 3.0 centered zoom/enlarge
    ): Bitmap {
        val result = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawColor(android.graphics.Color.BLACK)

        // Scaling matrix
        val srcW = source.width.toFloat().coerceAtLeast(1f)
        val srcH = source.height.toFloat().coerceAtLeast(1f)
        val dstW = targetWidth.toFloat()
        val dstH = targetHeight.toFloat()
        val safeZoom = zoomScale.coerceIn(0.5f, 3.0f)

        var drawW = dstW
        var drawH = dstH

        when (fitMode) {
            ScaleFitMode.FIT_CENTER -> {
                val scale = min(dstW / srcW, dstH / srcH) * safeZoom
                drawW = srcW * scale
                drawH = srcH * scale
            }
            ScaleFitMode.CENTER_CROP -> {
                val scale = max(dstW / srcW, dstH / srcH) * safeZoom
                drawW = srcW * scale
                drawH = srcH * scale
            }
            ScaleFitMode.STRETCH -> {
                drawW = dstW * safeZoom
                drawH = dstH * safeZoom
            }
        }
        val drawX = (dstW - drawW) / 2f
        val drawY = (dstH - drawH) / 2f

        // ColorMatrix for Brightness, Contrast, Saturation
        val cm = ColorMatrix()
        // Saturation
        cm.setSaturation(saturation)

        // Contrast and Brightness
        // Formula: c * (pixel) + brightness
        val c = contrast
        val b = brightness
        val cbMatrix = ColorMatrix(
            floatArrayOf(
                c, 0f, 0f, 0f, b,
                0f, c, 0f, 0f, b,
                0f, 0f, c, 0f, b,
                0f, 0f, 0f, 1f, 0f
            )
        )
        cbMatrix.preConcat(cm)

        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cbMatrix)
        }

        val scaled = Bitmap.createScaledBitmap(source, max(1, drawW.toInt()), max(1, drawH.toInt()), true)
        canvas.drawBitmap(scaled, drawX, drawY, paint)
        if (scaled !== source && !scaled.isRecycled) {
            scaled.recycle()
        }
        return result
    }

    /**
     * Converts a Bitmap directly to an IntArray of ARGB pixels.
     */
    fun bitmapToPixels(bmp: Bitmap): IntArray {
        val pixels = IntArray(bmp.width * bmp.height)
        bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return pixels
    }

    /**
     * Converts an IntArray of ARGB pixels to a Bitmap.
     */
    fun pixelsToBitmap(pixels: IntArray, width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        return bmp
    }

    /**
     * Maps pixels into a retro matrix style (such as Cyber Cyan Matrix, matching the LoveBot Robot Face reference).
     * Supports luminance thresholding, color inversion, and Floyd-Steinberg error-diffusion dithering.
     */
    fun applyMatrixPalette(
        pixels: IntArray,
        width: Int,
        height: Int,
        style: ImportMatrixStyle,
        threshold: Int = 128,
        invert: Boolean = false,
        dither: Boolean = true
    ): IntArray {
        if (style == ImportMatrixStyle.FULL_COLOR) return pixels

        val fg = style.fgColor
        val bg = style.bgColor
        val result = IntArray(pixels.size)

        if (!dither) {
            for (i in pixels.indices) {
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                var lum = (0.299f * r + 0.587f * g + 0.114f * b).toInt()
                if (invert) lum = (255 - lum).coerceIn(0, 255)
                result[i] = if (lum >= threshold) fg else bg
            }
            return result
        }

        // Floyd-Steinberg 1-bit style dithering to FG / BG
        val lumErr = FloatArray(width * height)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            var lum = 0.299f * r + 0.587f * g + 0.114f * b
            if (invert) lum = (255f - lum).coerceIn(0f, 255f)
            lumErr[i] = lum
        }

        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * width + x
                val oldVal = lumErr[idx].coerceIn(0f, 255f)
                val newVal = if (oldVal >= threshold) 255f else 0f
                result[idx] = if (newVal == 255f) fg else bg

                val err = oldVal - newVal
                fun diffuse(dx: Int, dy: Int, factor: Float) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx in 0 until width && ny in 0 until height) {
                        lumErr[ny * width + nx] += err * factor
                    }
                }
                diffuse(1, 0, 7f / 16f)
                diffuse(-1, 1, 3f / 16f)
                diffuse(0, 1, 5f / 16f)
                diffuse(1, 1, 1f / 16f)
            }
        }
        return result
    }
}
