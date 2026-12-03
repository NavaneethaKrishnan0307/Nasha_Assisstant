package com.lovebot.connect.studio.engine

import android.graphics.Bitmap
import com.lovebot.connect.studio.model.AnimationFrame
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin animated GIF encoder for LoveBot Connect.
 * Exports AnimationFrame lists or Bitmaps into standard GIF89a files.
 */
object GifEncoder {

    /**
     * Encodes a list of AnimationFrame into an animated GIF byte array.
     * Operates directly on the raw pixel IntArray for maximum performance and pure JVM testing capability.
     */
    fun encodeAnimationFrames(
        frames: List<AnimationFrame>,
        width: Int,
        height: Int,
        loop: Boolean = true
    ): ByteArray {
        if (frames.isEmpty() || width <= 0 || height <= 0) return ByteArray(0)
        val baos = ByteArrayOutputStream()
        encodePixelFramesToStream(frames.map { it.pixels to it.durationMs }, width, height, loop, baos)
        return baos.toByteArray()
    }

    /**
     * Encodes raw (pixels: IntArray, delayMs: Int) frames directly into an animated GIF stream.
     */
    fun encodePixelFramesToStream(
        frames: List<Pair<IntArray, Int>>,
        width: Int,
        height: Int,
        loop: Boolean = true,
        out: OutputStream
    ) {
        // 1. Header: GIF89a
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))

        // 2. Logical Screen Descriptor
        writeShort(out, width)
        writeShort(out, height)
        out.write(0x70) // No global color table, 8 bits color resolution
        out.write(0)    // Background color index
        out.write(0)    // Pixel aspect ratio

        // 3. Netscape application block for infinite looping
        if (loop) {
            out.write(0x21) // Extension block
            out.write(0xFF) // Application extension
            out.write(11)   // Block size
            out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
            out.write(3)    // Sub-block size
            out.write(1)    // Loop sub-block ID
            writeShort(out, 0) // Loop count = 0 (infinite)
            out.write(0)    // Block terminator
        }

        // 4. Encode each frame
        for ((pixels, delayMs) in frames) {
            writePixelFrame(out, pixels, width, height, delayMs)
        }

        // 5. Trailer
        out.write(0x3B)
        out.flush()
    }

    /**
     * Encodes a list of (Bitmap, delayMs) pairs into an animated GIF byte array.
     */
    fun encodeBitmaps(
        frames: List<Pair<Bitmap, Int>>,
        width: Int,
        height: Int,
        loop: Boolean = true
    ): ByteArray {
        if (frames.isEmpty() || width <= 0 || height <= 0) return ByteArray(0)
        val pixelFrames = frames.map { (bmp, delayMs) ->
            val pixels = IntArray(width * height)
            val scaled = if (bmp.width == width && bmp.height == height) {
                bmp
            } else {
                Bitmap.createScaledBitmap(bmp, width, height, true)
            }
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
            pixels to delayMs
        }
        val baos = ByteArrayOutputStream()
        encodePixelFramesToStream(pixelFrames, width, height, loop, baos)
        return baos.toByteArray()
    }

    fun encodeToStream(
        frames: List<Pair<Bitmap, Int>>,
        width: Int,
        height: Int,
        loop: Boolean = true,
        out: OutputStream
    ) {
        val pixelFrames = frames.map { (bmp, delayMs) ->
            val pixels = IntArray(width * height)
            val scaled = if (bmp.width == width && bmp.height == height) {
                bmp
            } else {
                Bitmap.createScaledBitmap(bmp, width, height, true)
            }
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
            pixels to delayMs
        }
        encodePixelFramesToStream(pixelFrames, width, height, loop, out)
    }

    private fun writePixelFrame(
        out: OutputStream,
        pixels: IntArray,
        width: Int,
        height: Int,
        delayMs: Int
    ) {
        // Build 256-color palette (quantize ARGB pixels)
        val (palette, indexedPixels) = quantizeToPalette(pixels)

        // Graphic Control Extension
        out.write(0x21) // Extension Introducer
        out.write(0xF9) // GCE label
        out.write(4)    // Block size
        out.write(0x04) // Disposal method 1 (do not dispose, overwrite)
        val delayHundredths = max(1, delayMs / 10)
        writeShort(out, delayHundredths)
        out.write(0)    // Transparent color index (unused)
        out.write(0)    // Terminator

        // Image Descriptor
        out.write(0x2C) // Image separator
        writeShort(out, 0) // Left
        writeShort(out, 0) // Top
        writeShort(out, width)
        writeShort(out, height)
        out.write(0x87) // Local Color Table flag (0x80) | 7 (256 colors)

        // Write Local Color Table (256 * 3 bytes)
        for (color in palette) {
            out.write((color shr 16) and 0xFF) // R
            out.write((color shr 8) and 0xFF)  // G
            out.write(color and 0xFF)         // B
        }

        // Write LZW-compressed raster data
        writeLzw(out, indexedPixels, 8)
    }

    private fun quantizeToPalette(pixels: IntArray): Pair<IntArray, ByteArray> {
        val palette = IntArray(256)
        val indexed = ByteArray(pixels.size)

        // Simple color frequency quantization
        val colorCounts = mutableMapOf<Int, Int>()
        for (p in pixels) {
            // Reduce to 5-5-5 for palette bucketing
            val r = (p shr 16) and 0xF8
            val g = (p shr 8) and 0xF8
            val b = p and 0xF8
            val key = (r shl 16) or (g shl 8) or b
            colorCounts[key] = (colorCounts[key] ?: 0) + 1
        }

        val sortedColors = colorCounts.entries
            .sortedByDescending { it.value }
            .take(256)
            .map { it.key }

        val paletteMap = mutableMapOf<Int, Byte>()
        for (i in 0 until 256) {
            val color = if (i < sortedColors.size) sortedColors[i] else 0
            palette[i] = color
            paletteMap[color] = i.toByte()
        }

        // Map pixels to closest palette index
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xF8
            val g = (p shr 8) and 0xF8
            val b = p and 0xF8
            val key = (r shl 16) or (g shl 8) or b
            val exact = paletteMap[key]
            if (exact != null) {
                indexed[i] = exact
            } else {
                // Find nearest color in palette
                var bestIdx = 0
                var bestDist = Int.MAX_VALUE
                val pr = (p shr 16) and 0xFF
                val pg = (p shr 8) and 0xFF
                val pb = p and 0xFF
                for (j in 0 until min(256, sortedColors.size)) {
                    val pal = palette[j]
                    val dr = pr - ((pal shr 16) and 0xFF)
                    val dg = pg - ((pal shr 8) and 0xFF)
                    val db = pb - (pal and 0xFF)
                    val dist = dr * dr + dg * dg + db * db
                    if (dist < bestDist) {
                        bestDist = dist
                        bestIdx = j
                    }
                }
                indexed[i] = bestIdx.toByte()
            }
        }

        return palette to indexed
    }

    private fun writeLzw(out: OutputStream, pixels: ByteArray, minCodeSize: Int) {
        out.write(minCodeSize)

        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1
        var codeSize = minCodeSize + 1
        var maxCode = 1 shl codeSize
        var nextCode = eoiCode + 1

        val dict = mutableMapOf<Int, Int>()
        fun resetDict() {
            dict.clear()
            codeSize = minCodeSize + 1
            maxCode = 1 shl codeSize
            nextCode = eoiCode + 1
        }

        val packet = ByteArray(254)
        var packetLen = 0
        var curBits = 0
        var bitCount = 0

        fun emitCode(code: Int) {
            curBits = curBits or (code shl bitCount)
            bitCount += codeSize

            while (bitCount >= 8) {
                packet[packetLen++] = (curBits and 0xFF).toByte()
                curBits = curBits shr 8
                bitCount -= 8

                if (packetLen == 254) {
                    out.write(254)
                    out.write(packet, 0, 254)
                    packetLen = 0
                }
            }
        }

        fun flushBits() {
            if (bitCount > 0) {
                packet[packetLen++] = (curBits and 0xFF).toByte()
                curBits = 0
                bitCount = 0
            }
            if (packetLen > 0) {
                out.write(packetLen)
                out.write(packet, 0, packetLen)
                packetLen = 0
            }
        }

        emitCode(clearCode)
        resetDict()

        var prefix = pixels[0].toInt() and 0xFF

        for (i in 1 until pixels.size) {
            val c = pixels[i].toInt() and 0xFF
            val key = (prefix shl 8) or c

            if (dict.containsKey(key)) {
                prefix = dict[key]!!
            } else {
                emitCode(prefix)

                if (nextCode < 4096) {
                    dict[key] = nextCode++
                    if (nextCode > maxCode && codeSize < 12) {
                        codeSize++
                        maxCode = 1 shl codeSize
                    }
                } else {
                    emitCode(clearCode)
                    resetDict()
                }
                prefix = c
            }
        }

        emitCode(prefix)
        emitCode(eoiCode)
        flushBits()
        out.write(0) // Block terminator
    }

    private fun writeShort(out: OutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
    }
}
