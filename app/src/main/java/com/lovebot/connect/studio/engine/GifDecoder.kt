package com.lovebot.connect.studio.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Movie
import android.graphics.Paint
import kotlin.math.max

data class DecodedGifFrame(
    val width: Int,
    val height: Int,
    val pixels: IntArray,
    val durationMs: Int
)

data class GifFrame(
    val bitmap: Bitmap,
    val durationMs: Int
)

object GifDecoder {

    /**
     * Decodes all frames from a GIF byte array into Android Bitmaps.
     * Returns a list of GifFrame with bitmap and frame delay (ms).
     */
    fun decode(bytes: ByteArray): List<GifFrame> {
        if (bytes.size < 6) return emptyList()

        val header = String(bytes, 0, 6)
        if (!header.startsWith("GIF87a") && !header.startsWith("GIF89a")) {
            return emptyList()
        }

        // Try custom LZW frame extractor first
        val rawFrames = decodeToFrames(bytes)
        if (rawFrames.isNotEmpty()) {
            return try {
                rawFrames.map { frame ->
                    val bmp = Bitmap.createBitmap(frame.pixels, frame.width, frame.height, Bitmap.Config.ARGB_8888)
                    GifFrame(bmp, frame.durationMs)
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        // Fallback to android.graphics.Movie
        val movieFrames = decodeWithMovie(bytes)
        if (movieFrames.isNotEmpty()) {
            return movieFrames
        }

        return emptyList()
    }

    /**
     * Decodes GIF frames into raw pixel arrays (IntArray ARGB).
     * Has zero dependency on Android Bitmap classes, suitable for JVM unit testing.
     */
    fun decodeToFrames(bytes: ByteArray): List<DecodedGifFrame> {
        val frames = mutableListOf<DecodedGifFrame>()
        try {
            if (bytes.size < 13) return emptyList()

            var pos = 6 // skip "GIF87a" or "GIF89a"
            val screenWidth = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8)
            val screenHeight = (bytes[pos + 2].toInt() and 0xFF) or ((bytes[pos + 3].toInt() and 0xFF) shl 8)
            pos += 4

            if (screenWidth <= 0 || screenHeight <= 0 || screenWidth > 4096 || screenHeight > 4096) {
                return emptyList()
            }

            val packed = bytes[pos++].toInt() and 0xFF
            val gctFlag = (packed and 0x80) != 0
            val gctSize = 1 shl ((packed and 0x07) + 1)
            pos += 2 // skip bg color index and aspect ratio

            val globalColorTable = if (gctFlag) {
                val table = IntArray(gctSize)
                for (i in 0 until gctSize) {
                    if (pos + 2 >= bytes.size) break
                    val r = bytes[pos++].toInt() and 0xFF
                    val g = bytes[pos++].toInt() and 0xFF
                    val b = bytes[pos++].toInt() and 0xFF
                    table[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
                table
            } else {
                IntArray(0)
            }

            var gceDelay = 100
            var gceTransIndex = -1
            var gceDisposal = 0

            val canvasPixels = IntArray(screenWidth * screenHeight)
            var previousCanvasPixels: IntArray? = null

            while (pos < bytes.size) {
                val blockType = bytes[pos++].toInt() and 0xFF
                if (blockType == 0x3B) {
                    // Trailer - end of GIF
                    break
                } else if (blockType == 0x21) {
                    // Extension block
                    if (pos >= bytes.size) break
                    val label = bytes[pos++].toInt() and 0xFF
                    if (label == 0xF9) {
                        // Graphic Control Extension
                        val blockSize = bytes[pos++].toInt() and 0xFF
                        if (blockSize >= 4 && pos + blockSize <= bytes.size) {
                            val gcePacked = bytes[pos++].toInt() and 0xFF
                            gceDisposal = (gcePacked shr 2) and 0x07
                            val hasTrans = (gcePacked and 0x01) != 0
                            val delay = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8)
                            pos += 2
                            gceDelay = if (delay > 0) delay * 10 else 100
                            val transColor = bytes[pos++].toInt() and 0xFF
                            gceTransIndex = if (hasTrans) transColor else -1
                            pos++ // block terminator (0x00)
                        } else {
                            pos += blockSize
                            if (pos < bytes.size && bytes[pos].toInt() == 0) pos++
                        }
                    } else {
                        // Skip sub-blocks
                        while (pos < bytes.size) {
                            val subBlockSize = bytes[pos++].toInt() and 0xFF
                            if (subBlockSize == 0) break
                            pos += subBlockSize
                        }
                    }
                } else if (blockType == 0x2C) {
                    // Image Descriptor
                    if (pos + 9 > bytes.size) break
                    val imgLeft = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8)
                    val imgTop = (bytes[pos + 2].toInt() and 0xFF) or ((bytes[pos + 3].toInt() and 0xFF) shl 8)
                    val imgWidth = (bytes[pos + 4].toInt() and 0xFF) or ((bytes[pos + 5].toInt() and 0xFF) shl 8)
                    val imgHeight = (bytes[pos + 6].toInt() and 0xFF) or ((bytes[pos + 7].toInt() and 0xFF) shl 8)
                    pos += 8

                    val imgPacked = bytes[pos++].toInt() and 0xFF
                    val lctFlag = (imgPacked and 0x80) != 0
                    val interlace = (imgPacked and 0x40) != 0
                    val lctSize = if (lctFlag) 1 shl ((imgPacked and 0x07) + 1) else 0

                    val activePalette = if (lctFlag) {
                        val table = IntArray(lctSize)
                        for (i in 0 until lctSize) {
                            if (pos + 2 >= bytes.size) break
                            val r = bytes[pos++].toInt() and 0xFF
                            val g = bytes[pos++].toInt() and 0xFF
                            val b = bytes[pos++].toInt() and 0xFF
                            table[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                        table
                    } else {
                        globalColorTable
                    }

                    if (pos >= bytes.size) break
                    val minCodeSize = bytes[pos++].toInt() and 0xFF
                    val pixelCount = imgWidth * imgHeight
                    val pixelIndices = ByteArray(pixelCount)

                    val clearCode = 1 shl minCodeSize
                    val endCode = clearCode + 1
                    var available = endCode + 1
                    var codeSize = minCodeSize + 1
                    var codeMask = (1 shl codeSize) - 1

                    val prefix = IntArray(4096)
                    val suffix = IntArray(4096)
                    val pixelStack = IntArray(4097)

                    for (i in 0 until clearCode) {
                        prefix[i] = 0
                        suffix[i] = i
                    }

                    var datum = 0
                    var bits = 0
                    var top = 0
                    var count = 0
                    var bi = 0
                    var pi = 0
                    var oldCode = -1
                    var first = 0
                    val blockBuf = ByteArray(256)

                    while (pi < pixelCount) {
                        if (top == 0) {
                            if (bits < codeSize) {
                                if (count == 0) {
                                    if (pos >= bytes.size) break
                                    val subSize = bytes[pos++].toInt() and 0xFF
                                    if (subSize == 0) break
                                    val toRead = minOf(subSize, bytes.size - pos)
                                    System.arraycopy(bytes, pos, blockBuf, 0, toRead)
                                    pos += toRead
                                    count = toRead
                                    bi = 0
                                }
                                datum = datum or ((blockBuf[bi++].toInt() and 0xFF) shl bits)
                                bits += 8
                                count--
                                continue
                            }

                            val code = datum and codeMask
                            datum = datum shr codeSize
                            bits -= codeSize

                            if (code == clearCode) {
                                codeSize = minCodeSize + 1
                                codeMask = (1 shl codeSize) - 1
                                available = endCode + 1
                                oldCode = -1
                                continue
                            }
                            if (code == endCode) {
                                break
                            }
                            if (oldCode == -1) {
                                pixelStack[top++] = suffix[code]
                                oldCode = code
                                first = code
                                continue
                            }

                            var inCode = code
                            if (code >= available) {
                                pixelStack[top++] = first
                                inCode = oldCode
                            }
                            while (inCode >= clearCode) {
                                pixelStack[top++] = suffix[inCode]
                                inCode = prefix[inCode]
                            }
                            first = suffix[inCode]
                            pixelStack[top++] = first

                            if (available < 4096) {
                                prefix[available] = oldCode
                                suffix[available] = first
                                available++
                                if (available == (1 shl codeSize) && codeSize < 12) {
                                    codeSize++
                                    codeMask = (1 shl codeSize) - 1
                                }
                            }
                            oldCode = code
                        }

                        top--
                        pixelIndices[pi++] = pixelStack[top].toByte()
                    }

                    // Skip any unconsumed sub-blocks for this image
                    while (pos < bytes.size) {
                        val subSize = bytes[pos++].toInt() and 0xFF
                        if (subSize == 0) break
                        pos += subSize
                    }

                    // Render decoded pixels onto canvas
                    val frameSnapshot = canvasPixels.clone()

                    var curY = 0
                    var pass = 1
                    var inc = 8

                    for (y in 0 until imgHeight) {
                        val line = if (interlace) {
                            val l = curY
                            curY += inc
                            if (curY >= imgHeight) {
                                pass++
                                when (pass) {
                                    2 -> { curY = 4; inc = 8 }
                                    3 -> { curY = 2; inc = 4 }
                                    4 -> { curY = 1; inc = 2 }
                                }
                            }
                            l
                        } else y

                        val screenY = imgTop + line
                        if (screenY in 0 until screenHeight) {
                            for (x in 0 until imgWidth) {
                                val screenX = imgLeft + x
                                if (screenX in 0 until screenWidth) {
                                    val idx = (pixelIndices[y * imgWidth + x].toInt() and 0xFF)
                                    if (idx != gceTransIndex && idx in activePalette.indices) {
                                        frameSnapshot[screenY * screenWidth + screenX] = activePalette[idx]
                                    }
                                }
                            }
                        }
                    }

                    frames.add(DecodedGifFrame(screenWidth, screenHeight, frameSnapshot, gceDelay))

                    // Handle disposal method for next frame's base canvas
                    when (gceDisposal) {
                        2 -> {
                            // Restore background (clear the image rect)
                            for (y in 0 until imgHeight) {
                                val sy = imgTop + y
                                if (sy in 0 until screenHeight) {
                                    for (x in 0 until imgWidth) {
                                        val sx = imgLeft + x
                                        if (sx in 0 until screenWidth) {
                                            canvasPixels[sy * screenWidth + sx] = 0
                                        }
                                    }
                                }
                            }
                        }
                        3 -> {
                            // Restore to previous canvas state
                            if (previousCanvasPixels != null) {
                                System.arraycopy(previousCanvasPixels, 0, canvasPixels, 0, canvasPixels.size)
                            }
                        }
                        else -> {
                            // Leave frame snapshot as current base
                            previousCanvasPixels = canvasPixels.clone()
                            System.arraycopy(frameSnapshot, 0, canvasPixels, 0, canvasPixels.size)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Return whatever valid frames were successfully parsed
        }

        return frames
    }

    private fun decodeWithMovie(bytes: ByteArray): List<GifFrame> {
        return try {
            val movie = Movie.decodeByteArray(bytes, 0, bytes.size) ?: return emptyList()
            val dur = movie.duration()
            val totalDuration = if (dur > 0) dur else 1000
            val w = max(movie.width(), 16)
            val h = max(movie.height(), 16)

            val frameInterval = 100
            val frameCount = (totalDuration / frameInterval).coerceIn(2, 60)
            val frames = mutableListOf<GifFrame>()

            val paint = Paint()
            for (i in 0 until frameCount) {
                val t = (i * frameInterval) % totalDuration
                movie.setTime(t)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                movie.draw(canvas, 0f, 0f, paint)
                frames.add(GifFrame(bmp, frameInterval))
            }
            frames
        } catch (_: Exception) {
            emptyList()
        }
    }
}
