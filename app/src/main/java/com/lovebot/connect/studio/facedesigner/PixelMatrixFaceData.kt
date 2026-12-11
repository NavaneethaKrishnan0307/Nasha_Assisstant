package com.lovebot.connect.studio.facedesigner

import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.model.AnimationFrame
import kotlin.math.*

data class MatrixPoint(val x: Int, val y: Int)

enum class FaceExpression(val label: String, val icon: String) {
    NEUTRAL("Neutral Face", "🤖"),
    BLINK("Eye Blink", "👁️"),
    LOOK_AROUND("Look L/R", "👀"),
    UP_DOWN("Look Up/Down", "↕️"),
    HAPPY("Happy Face", "😄"),
    SAD("Sad Face", "😢"),
    ANGRY("Angry Face", "😡"),
    SLEEPING("Sleeping", "😴")
}

enum class MouthType {
    NEUTRAL, SMILE, FROWN, GRIN, OPEN_HAPPY, SLEEP_O
}

enum class FaceTheme(val label: String) {
    CYAN_ON_BLACK("Cyber Cyan (Reference Image)"),
    TURQUOISE_CLASSIC("Turquoise Classic")
}

object PixelMatrixFaceData {

    // Visual Target Colors from Reference Design
    const val COLOR_ROBOT_BLACK = 0xFF000000.toInt() // Solid black background or features
    const val COLOR_CYAN_PUPIL = 0xFF00E5FF.toInt()  // Electric Cyan/Turquoise from reference image
    const val COLOR_TURQUOISE = 0xFF00E5D0.toInt()   // Vibrant Turquoise Matrix
    const val COLOR_DARK_TEAL = 0xFF006D68.toInt()   // Dark Teal Grid Accent Lines
    const val COLOR_WHITE = 0xFFFFFFFF.toInt()       // White Highlights
    const val COLOR_ACCENT_PINK = 0xFFFF0055.toInt() // LoveBot Pink
    const val COLOR_ACCENT_YELLOW = 0xFFFFD700.toInt() // Gold
    const val COLOR_DARK_BORDER = 0xFF003835.toInt() // Deep Bezel Teal

    val MATRIX_PALETTE = listOf(
        COLOR_ROBOT_BLACK,
        COLOR_CYAN_PUPIL,
        COLOR_TURQUOISE,
        COLOR_DARK_TEAL,
        COLOR_WHITE,
        COLOR_ACCENT_PINK,
        COLOR_ACCENT_YELLOW,
        0xFF0088FF.toInt(),
        0xFFFF3300.toInt(),
        0xFF1A1A1A.toInt()
    )

    // Default Canvas Size: 120 x 60 (2:1 aspect ratio)
    const val DEFAULT_CANVAS_WIDTH = 120
    const val DEFAULT_CANVAS_HEIGHT = 60

    // -----------------------------------------------------------------
    // BASIC RASTER DRAWING PRIMITIVES
    // -----------------------------------------------------------------

    fun createBlankCanvas(width: Int, height: Int, bgColor: Int = COLOR_TURQUOISE): IntArray {
        return IntArray(width * height) { bgColor }
    }

    fun setPixel(pixels: IntArray, width: Int, height: Int, x: Int, y: Int, color: Int) {
        if (x in 0 until width && y in 0 until height) {
            pixels[y * width + x] = color
        }
    }

    fun drawLine(pixels: IntArray, width: Int, height: Int, x0: Int, y0: Int, x1: Int, y1: Int, color: Int, thickness: Int = 1) {
        var currX = x0
        var currY = y0
        val dx = abs(x1 - x0)
        val dy = abs(y1 - y0)
        val sx = if (x0 < x1) 1 else -1
        val sy = if (y0 < y1) 1 else -1
        var err = dx - dy

        while (true) {
            for (tx in -(thickness / 2)..(thickness / 2)) {
                for (ty in -(thickness / 2)..(thickness / 2)) {
                    setPixel(pixels, width, height, currX + tx, currY + ty, color)
                }
            }
            if (currX == x1 && currY == y1) break
            val e2 = 2 * err
            if (e2 > -dy) {
                err -= dy
                currX += sx
            }
            if (e2 < dx) {
                err += dx
                currY += sy
            }
        }
    }

    fun drawRect(pixels: IntArray, width: Int, height: Int, x: Int, y: Int, w: Int, h: Int, color: Int, filled: Boolean) {
        val xMin = minOf(x, x + w - 1).coerceIn(0, width - 1)
        val xMax = maxOf(x, x + w - 1).coerceIn(0, width - 1)
        val yMin = minOf(y, y + h - 1).coerceIn(0, height - 1)
        val yMax = maxOf(y, y + h - 1).coerceIn(0, height - 1)

        if (filled) {
            for (cy in yMin..yMax) {
                for (cx in xMin..xMax) {
                    setPixel(pixels, width, height, cx, cy, color)
                }
            }
        } else {
            for (cx in xMin..xMax) {
                setPixel(pixels, width, height, cx, yMin, color)
                setPixel(pixels, width, height, cx, yMax, color)
            }
            for (cy in yMin..yMax) {
                setPixel(pixels, width, height, xMin, cy, color)
                setPixel(pixels, width, height, xMax, cy, color)
            }
        }
    }

    fun drawCircle(pixels: IntArray, width: Int, height: Int, cx: Int, cy: Int, radius: Int, color: Int, filled: Boolean) {
        val r2 = radius * radius
        if (filled) {
            for (y in -radius..radius) {
                for (x in -radius..radius) {
                    if (x * x + y * y <= r2) {
                        setPixel(pixels, width, height, cx + x, cy + y, color)
                    }
                }
            }
        } else {
            var x = radius
            var y = 0
            var err = 0

            while (x >= y) {
                setPixel(pixels, width, height, cx + x, cy + y, color)
                setPixel(pixels, width, height, cx + y, cy + x, color)
                setPixel(pixels, width, height, cx - y, cy + x, color)
                setPixel(pixels, width, height, cx - x, cy + y, color)
                setPixel(pixels, width, height, cx - x, cy - y, color)
                setPixel(pixels, width, height, cx - y, cy - x, color)
                setPixel(pixels, width, height, cx + y, cy - x, color)
                setPixel(pixels, width, height, cx + x, cy - y, color)

                y++
                err += 1 + 2 * y
                if (2 * (err - x) + 1 > 0) {
                    x--
                    err += 1 - 2 * x
                }
            }
        }
    }

    /**
     * Renders a filled polygon using scanline rasterization.
     */
    fun drawFilledPolygon(pixels: IntArray, width: Int, height: Int, points: List<MatrixPoint>, color: Int) {
        if (points.size < 3) return

        val minY = points.minOf { it.y }.coerceIn(0, height - 1)
        val maxY = points.maxOf { it.y }.coerceIn(0, height - 1)

        val n = points.size
        for (y in minY..maxY) {
            val nodeX = mutableListOf<Int>()
            var j = n - 1
            for (i in 0 until n) {
                val p1 = points[i]
                val p2 = points[j]
                if ((p1.y < y && p2.y >= y) || (p2.y < y && p1.y >= y)) {
                    val x = p1.x + (y - p1.y).toFloat() / (p2.y - p1.y) * (p2.x - p1.x)
                    nodeX.add(x.roundToInt())
                }
                j = i
            }
            nodeX.sort()
            for (k in 0 until nodeX.size step 2) {
                if (k + 1 < nodeX.size) {
                    val xStart = nodeX[k].coerceIn(0, width - 1)
                    val xEnd = nodeX[k + 1].coerceIn(0, width - 1)
                    for (x in xStart..xEnd) {
                        setPixel(pixels, width, height, x, y, color)
                    }
                }
            }
        }
    }

    /**
     * Standard 4-directional flood fill.
     */
    fun floodFill(pixels: IntArray, width: Int, height: Int, startX: Int, startY: Int, fillColor: Int) {
        if (startX !in 0 until width || startY !in 0 until height) return
        val targetColor = pixels[startY * width + startX]
        if (targetColor == fillColor) return

        val queue = java.util.ArrayDeque<MatrixPoint>()
        queue.add(MatrixPoint(startX, startY))

        while (queue.isNotEmpty()) {
            val pt = queue.removeFirst()
            val x = pt.x
            val y = pt.y

            if (x !in 0 until width || y !in 0 until height) continue
            if (pixels[y * width + x] != targetColor) continue

            pixels[y * width + x] = fillColor

            if (x > 0 && pixels[y * width + (x - 1)] == targetColor) queue.add(MatrixPoint(x - 1, y))
            if (x < width - 1 && pixels[y * width + (x + 1)] == targetColor) queue.add(MatrixPoint(x + 1, y))
            if (y > 0 && pixels[(y - 1) * width + x] == targetColor) queue.add(MatrixPoint(x, y - 1))
            if (y < height - 1 && pixels[(y + 1) * width + x] == targetColor) queue.add(MatrixPoint(x, y + 1))
        }
    }

    // -----------------------------------------------------------------
    // PROCEDURAL ROBOT FACE RENDERER (FAITHFUL TO REFERENCE DESIGN)
    // -----------------------------------------------------------------

    /**
     * Generates a frame matching the robot face design:
     * - CYAN_ON_BLACK (Default - matches the user's reference image):
     *   Pitch black background, large circular electric cyan eyes with centered black pupils,
     *   white glint highlights, perimeter tick marks, angled cyan eyebrows, and curved smile.
     * - TURQUOISE_CLASSIC:
     *   Turquoise background with black geometric eyes and cyan pupils.
     */
    fun renderReferenceFace(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        pupilOffsetX: Int = 0,
        pupilOffsetY: Int = 0,
        eyeScaleY: Float = 1.0f,
        eyebrowTilt: Int = 0,     // 0 = neutral, >0 = angry, <0 = sad
        eyebrowOffsetY: Int = 0,
        mouthType: MouthType = MouthType.NEUTRAL,
        sleepingZ: Boolean = false,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): IntArray {
        if (theme == FaceTheme.TURQUOISE_CLASSIC) {
            val pixels = createBlankCanvas(width, height, COLOR_TURQUOISE)

            val eyeWidth = (width * 0.22f).roundToInt().coerceAtLeast(14)
            val eyeHeightFull = (height * 0.40f).roundToInt().coerceAtLeast(10)
            val eyeHeight = max(2, (eyeHeightFull * eyeScaleY).roundToInt())

            val leftEyeCenterX = (width * 0.30f).roundToInt()
            val rightEyeCenterX = (width * 0.70f).roundToInt()
            val eyeCenterY = (height * 0.48f).roundToInt()

            val leftEyePts = createGeometricEyePolygon(leftEyeCenterX, eyeCenterY, eyeWidth, eyeHeight)
            drawFilledPolygon(pixels, width, height, leftEyePts, COLOR_ROBOT_BLACK)

            val rightEyePts = createGeometricEyePolygon(rightEyeCenterX, eyeCenterY, eyeWidth, eyeHeight)
            drawFilledPolygon(pixels, width, height, rightEyePts, COLOR_ROBOT_BLACK)

            if (eyeScaleY > 0.3f) {
                val pupilRadius = (min(eyeWidth, eyeHeight) * 0.28f).roundToInt().coerceIn(2, 6)
                val leftPupilX = (leftEyeCenterX + pupilOffsetX).coerceIn(leftEyeCenterX - eyeWidth / 3, leftEyeCenterX + eyeWidth / 3)
                val leftPupilY = (eyeCenterY + pupilOffsetY).coerceIn(eyeCenterY - eyeHeight / 3, eyeCenterY + eyeHeight / 3)
                drawCircle(pixels, width, height, leftPupilX, leftPupilY, pupilRadius, COLOR_CYAN_PUPIL, filled = true)
                setPixel(pixels, width, height, leftPupilX + 1, leftPupilY - 1, COLOR_WHITE)

                val rightPupilX = (rightEyeCenterX + pupilOffsetX).coerceIn(rightEyeCenterX - eyeWidth / 3, rightEyeCenterX + eyeWidth / 3)
                val rightPupilY = (eyeCenterY + pupilOffsetY).coerceIn(eyeCenterY - eyeHeight / 3, eyeCenterY + eyeHeight / 3)
                drawCircle(pixels, width, height, rightPupilX, rightPupilY, pupilRadius, COLOR_CYAN_PUPIL, filled = true)
                setPixel(pixels, width, height, rightPupilX + 1, rightPupilY - 1, COLOR_WHITE)
            }

            val browY = (eyeCenterY - eyeHeightFull / 2 - 4 + eyebrowOffsetY).coerceIn(2, height - 10)
            val browLength = (eyeWidth * 0.95f).roundToInt()
            val browThick = max(2, (height * 0.05f).roundToInt())

            val leftInnerX = leftEyeCenterX + browLength / 2
            val leftInnerY = browY - eyebrowTilt
            val leftOuterX = leftEyeCenterX - browLength / 2
            val leftOuterY = browY + 2 + eyebrowTilt
            drawLine(pixels, width, height, leftInnerX, leftInnerY, leftOuterX, leftOuterY, COLOR_ROBOT_BLACK, browThick)

            val rightInnerX = rightEyeCenterX - browLength / 2
            val rightInnerY = browY - eyebrowTilt
            val rightOuterX = rightEyeCenterX + browLength / 2
            val rightOuterY = browY + 2 + eyebrowTilt
            drawLine(pixels, width, height, rightInnerX, rightInnerY, rightOuterX, rightOuterY, COLOR_ROBOT_BLACK, browThick)

            val mouthY = (height * 0.82f).roundToInt()
            val mouthWidth = (width * 0.20f).roundToInt()
            val mouthCenterX = width / 2
            val mouthThick = max(1, (height * 0.035f).roundToInt())

            when (mouthType) {
                MouthType.NEUTRAL -> drawLine(pixels, width, height, mouthCenterX - mouthWidth / 2, mouthY, mouthCenterX + mouthWidth / 2, mouthY, COLOR_ROBOT_BLACK, mouthThick)
                MouthType.SMILE -> {
                    val x0 = mouthCenterX - mouthWidth / 2
                    val x1 = mouthCenterX + mouthWidth / 2
                    drawLine(pixels, width, height, x0, mouthY - 2, x0 + 4, mouthY, COLOR_ROBOT_BLACK, mouthThick)
                    drawLine(pixels, width, height, x0 + 4, mouthY, x1 - 4, mouthY, COLOR_ROBOT_BLACK, mouthThick)
                    drawLine(pixels, width, height, x1 - 4, mouthY, x1, mouthY - 2, COLOR_ROBOT_BLACK, mouthThick)
                }
                MouthType.FROWN -> {
                    val x0 = mouthCenterX - mouthWidth / 2
                    val x1 = mouthCenterX + mouthWidth / 2
                    drawLine(pixels, width, height, x0, mouthY + 2, x0 + 4, mouthY, COLOR_ROBOT_BLACK, mouthThick)
                    drawLine(pixels, width, height, x0 + 4, mouthY, x1 - 4, mouthY, COLOR_ROBOT_BLACK, mouthThick)
                    drawLine(pixels, width, height, x1 - 4, mouthY, x1, mouthY + 2, COLOR_ROBOT_BLACK, mouthThick)
                }
                MouthType.OPEN_HAPPY -> {
                    drawRect(pixels, width, height, mouthCenterX - mouthWidth / 2, mouthY - 2, mouthWidth, 6, COLOR_ROBOT_BLACK, filled = true)
                    drawRect(pixels, width, height, mouthCenterX - mouthWidth / 4, mouthY + 1, mouthWidth / 2, 3, COLOR_CYAN_PUPIL, filled = true)
                }
                MouthType.GRIN -> {
                    drawRect(pixels, width, height, mouthCenterX - mouthWidth / 2, mouthY - 2, mouthWidth, 5, COLOR_ROBOT_BLACK, filled = true)
                    drawLine(pixels, width, height, mouthCenterX - mouthWidth / 2 + 2, mouthY, mouthCenterX + mouthWidth / 2 - 2, mouthY, COLOR_WHITE, 1)
                }
                MouthType.SLEEP_O -> drawCircle(pixels, width, height, mouthCenterX, mouthY, 3, COLOR_ROBOT_BLACK, filled = false)
            }

            if (sleepingZ) {
                drawSleepingZ(pixels, width, height, (width * 0.85f).roundToInt(), (height * 0.20f).roundToInt(), size = 6)
                drawSleepingZ(pixels, width, height, (width * 0.90f).roundToInt(), (height * 0.12f).roundToInt(), size = 4)
            }
            return pixels
        }

        // =========================================================================
        // PRIMARY THEME: CYAN_ON_BLACK (FAITHFUL TO USER REFERENCE IMAGE)
        // =========================================================================
        val pixels = createBlankCanvas(width, height, COLOR_ROBOT_BLACK)

        val leftEyeCenterX = (width * 0.27f).roundToInt()
        val rightEyeCenterX = (width * 0.73f).roundToInt()
        val eyeCenterY = (height * 0.48f).roundToInt()

        val eyeRadiusX = (min(width, height) * 0.28f).roundToInt().coerceAtLeast(8)
        val eyeRadiusY = max(2, (eyeRadiusX * eyeScaleY).roundToInt())

        // 1. CYAN CIRCULAR EYES WITH PERIMETER TICK MARKS
        if (eyeScaleY < 0.25f) {
            // Blinking or sleeping closed eye slit
            drawLine(pixels, width, height, leftEyeCenterX - eyeRadiusX, eyeCenterY, leftEyeCenterX + eyeRadiusX, eyeCenterY, COLOR_CYAN_PUPIL, 2)
            drawLine(pixels, width, height, rightEyeCenterX - eyeRadiusX, eyeCenterY, rightEyeCenterX + eyeRadiusX, eyeCenterY, COLOR_CYAN_PUPIL, 2)
        } else {
            // Left & Right Filled Cyan Eye Discs
            for (dy in -eyeRadiusY..eyeRadiusY) {
                val ny = dy.toFloat() / eyeRadiusY
                for (dx in -eyeRadiusX..eyeRadiusX) {
                    val nx = dx.toFloat() / eyeRadiusX
                    if (nx * nx + ny * ny <= 1.0f) {
                        setPixel(pixels, width, height, leftEyeCenterX + dx, eyeCenterY + dy, COLOR_CYAN_PUPIL)
                        setPixel(pixels, width, height, rightEyeCenterX + dx, eyeCenterY + dy, COLOR_CYAN_PUPIL)
                    }
                }
            }

            // 4 Perimeter Tick Marks around iris rim (12, 3, 6, 9 o'clock)
            setPixel(pixels, width, height, leftEyeCenterX, eyeCenterY - eyeRadiusY - 1, COLOR_CYAN_PUPIL)
            setPixel(pixels, width, height, leftEyeCenterX, eyeCenterY + eyeRadiusY + 1, COLOR_CYAN_PUPIL)
            setPixel(pixels, width, height, leftEyeCenterX - eyeRadiusX - 1, eyeCenterY, COLOR_CYAN_PUPIL)
            setPixel(pixels, width, height, leftEyeCenterX + eyeRadiusX + 1, eyeCenterY, COLOR_CYAN_PUPIL)

            setPixel(pixels, width, height, rightEyeCenterX, eyeCenterY - eyeRadiusY - 1, COLOR_CYAN_PUPIL)
            setPixel(pixels, width, height, rightEyeCenterX, eyeCenterY + eyeRadiusY + 1, COLOR_CYAN_PUPIL)
            setPixel(pixels, width, height, rightEyeCenterX - eyeRadiusX - 1, eyeCenterY, COLOR_CYAN_PUPIL)
            setPixel(pixels, width, height, rightEyeCenterX + eyeRadiusX + 1, eyeCenterY, COLOR_CYAN_PUPIL)

            // 2. CENTERED BLACK CIRCULAR PUPILS
            val pupilRadiusX = (eyeRadiusX * 0.44f).roundToInt().coerceAtLeast(3)
            val pupilRadiusY = (eyeRadiusY * 0.44f).roundToInt().coerceAtLeast(2)

            val leftPupilX = (leftEyeCenterX + pupilOffsetX).coerceIn(leftEyeCenterX - eyeRadiusX / 2, leftEyeCenterX + eyeRadiusX / 2)
            val leftPupilY = (eyeCenterY + pupilOffsetY).coerceIn(eyeCenterY - eyeRadiusY / 2, eyeCenterY + eyeRadiusY / 2)
            val rightPupilX = (rightEyeCenterX + pupilOffsetX).coerceIn(rightEyeCenterX - eyeRadiusX / 2, rightEyeCenterX + eyeRadiusX / 2)
            val rightPupilY = (eyeCenterY + pupilOffsetY).coerceIn(eyeCenterY - eyeRadiusY / 2, eyeCenterY + eyeRadiusY / 2)

            for (dy in -pupilRadiusY..pupilRadiusY) {
                val ny = dy.toFloat() / pupilRadiusY
                for (dx in -pupilRadiusX..pupilRadiusX) {
                    val nx = dx.toFloat() / pupilRadiusX
                    if (nx * nx + ny * ny <= 1.0f) {
                        setPixel(pixels, width, height, leftPupilX + dx, leftPupilY + dy, COLOR_ROBOT_BLACK)
                        setPixel(pixels, width, height, rightPupilX + dx, rightPupilY + dy, COLOR_ROBOT_BLACK)
                    }
                }
            }

            // 3. WHITE SPECULAR GLINT IN PUPIL
            setPixel(pixels, width, height, leftPupilX + 1, leftPupilY - 1, COLOR_WHITE)
            setPixel(pixels, width, height, rightPupilX + 1, rightPupilY - 1, COLOR_WHITE)
        }

        // 4. ANGLED CYAN EYEBROWS (matching reference image)
        val browY = (eyeCenterY - eyeRadiusX - 5 + eyebrowOffsetY).coerceIn(2, height - 12)
        val browLength = (eyeRadiusX * 2.1f).roundToInt()

        // Left eyebrow: angled slightly downwards toward center
        drawLine(
            pixels, width, height,
            leftEyeCenterX - browLength / 2, browY - 2 + eyebrowTilt,
            leftEyeCenterX + browLength / 2, browY + 3 - eyebrowTilt,
            COLOR_CYAN_PUPIL, 2
        )

        // Right eyebrow: angled upwards toward outer right
        drawLine(
            pixels, width, height,
            rightEyeCenterX - browLength / 2, browY + 3 - eyebrowTilt,
            rightEyeCenterX + browLength / 2, browY - 2 + eyebrowTilt,
            COLOR_CYAN_PUPIL, 2
        )

        // 5. CYAN CURVED SMILE MOUTH (bottom-center)
        val mouthY = (height * 0.84f).roundToInt()
        val mouthWidth = (width * 0.28f).roundToInt()
        val mouthCenterX = width / 2

        when (mouthType) {
            MouthType.NEUTRAL, MouthType.SMILE -> {
                // Curved upward friendly smile arc
                val xLeft = mouthCenterX - mouthWidth / 2
                val xRight = mouthCenterX + mouthWidth / 2
                val xMidLeft = mouthCenterX - mouthWidth / 4
                val xMidRight = mouthCenterX + mouthWidth / 4
                drawLine(pixels, width, height, xLeft, mouthY - 4, xMidLeft, mouthY, COLOR_CYAN_PUPIL, 2)
                drawLine(pixels, width, height, xMidLeft, mouthY, xMidRight, mouthY, COLOR_CYAN_PUPIL, 2)
                drawLine(pixels, width, height, xMidRight, mouthY, xRight, mouthY - 4, COLOR_CYAN_PUPIL, 2)
            }
            MouthType.FROWN -> {
                val xLeft = mouthCenterX - mouthWidth / 2
                val xRight = mouthCenterX + mouthWidth / 2
                val xMidLeft = mouthCenterX - mouthWidth / 4
                val xMidRight = mouthCenterX + mouthWidth / 4
                drawLine(pixels, width, height, xLeft, mouthY, xMidLeft, mouthY - 3, COLOR_CYAN_PUPIL, 2)
                drawLine(pixels, width, height, xMidLeft, mouthY - 3, xMidRight, mouthY - 3, COLOR_CYAN_PUPIL, 2)
                drawLine(pixels, width, height, xMidRight, mouthY - 3, xRight, mouthY, COLOR_CYAN_PUPIL, 2)
            }
            MouthType.OPEN_HAPPY -> {
                // Wide open beaming smile
                drawRect(pixels, width, height, mouthCenterX - mouthWidth / 2, mouthY - 3, mouthWidth, 7, COLOR_CYAN_PUPIL, filled = true)
                drawRect(pixels, width, height, mouthCenterX - mouthWidth / 3, mouthY - 1, (mouthWidth * 2) / 3, 4, COLOR_ROBOT_BLACK, filled = true)
            }
            MouthType.GRIN -> {
                drawRect(pixels, width, height, mouthCenterX - mouthWidth / 2, mouthY - 2, mouthWidth, 5, COLOR_CYAN_PUPIL, filled = false)
                drawLine(pixels, width, height, mouthCenterX - mouthWidth / 2, mouthY, mouthCenterX + mouthWidth / 2, mouthY, COLOR_CYAN_PUPIL, 1)
            }
            MouthType.SLEEP_O -> {
                drawCircle(pixels, width, height, mouthCenterX, mouthY, 3, COLOR_CYAN_PUPIL, filled = false)
            }
        }

        // 6. Lower-left accent cyan dot (exact detail from reference screenshot)
        setPixel(pixels, width, height, (width * 0.05f).roundToInt(), (height * 0.68f).roundToInt(), COLOR_CYAN_PUPIL)

        // 7. Optional Sleeping "Z"
        if (sleepingZ) {
            drawSleepingZ(pixels, width, height, (width * 0.85f).roundToInt(), (height * 0.20f).roundToInt(), size = 6)
            drawSleepingZ(pixels, width, height, (width * 0.90f).roundToInt(), (height * 0.12f).roundToInt(), size = 4)
        }

        return pixels
    }

    private fun createGeometricEyePolygon(cx: Int, cy: Int, w: Int, h: Int): List<MatrixPoint> {
        val hw = w / 2
        val hh = h / 2
        val chamfer = min(hw / 3, hh / 3).coerceAtLeast(2)

        return listOf(
            MatrixPoint(cx - hw + chamfer, cy - hh),
            MatrixPoint(cx + hw - chamfer, cy - hh),
            MatrixPoint(cx + hw, cy - hh + chamfer),
            MatrixPoint(cx + hw, cy + hh - chamfer),
            MatrixPoint(cx + hw - chamfer, cy + hh),
            MatrixPoint(cx - hw + chamfer, cy + hh),
            MatrixPoint(cx - hw, cy + hh - chamfer),
            MatrixPoint(cx - hw, cy - hh + chamfer)
        )
    }

    private fun drawSleepingZ(pixels: IntArray, width: Int, height: Int, x: Int, y: Int, size: Int) {
        drawLine(pixels, width, height, x, y, x + size, y, COLOR_CYAN_PUPIL, 1)
        drawLine(pixels, width, height, x + size, y, x, y + size, COLOR_CYAN_PUPIL, 1)
        drawLine(pixels, width, height, x, y + size, x + size, y + size, COLOR_CYAN_PUPIL, 1)
    }

    // -----------------------------------------------------------------
    // ANIMATION EXPRESSION GENERATORS (FRAME BY FRAME)
    // -----------------------------------------------------------------

    /**
     * Eye Blinking animation: Open -> Half-closed -> Thin Slit -> Half-open -> Open
     */
    fun generateBlinkAnimation(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): List<AnimationFrame> {
        return listOf(
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 1.0f, theme = theme), durationMs = 300),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.6f, theme = theme), durationMs = 60),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.15f, theme = theme), durationMs = 80),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.6f, theme = theme), durationMs = 60),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 1.0f, theme = theme), durationMs = 400)
        )
    }

    /**
     * Eye Look Around animation: Center -> Left -> Center -> Right -> Center
     */
    fun generateLookAroundAnimation(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): List<AnimationFrame> {
        return listOf(
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, theme = theme), durationMs = 250),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = -5, pupilOffsetY = 0, theme = theme), durationMs = 200),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = -8, pupilOffsetY = 0, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, theme = theme), durationMs = 200),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 5, pupilOffsetY = 0, theme = theme), durationMs = 200),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 8, pupilOffsetY = 0, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, theme = theme), durationMs = 250)
        )
    }

    /**
     * Eye Look Left animation: Center -> Half-Left -> Full Left -> Center
     */
    fun generateLookLeftAnimation(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): List<AnimationFrame> {
        return listOf(
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, theme = theme), durationMs = 250),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = -5, pupilOffsetY = 0, theme = theme), durationMs = 200),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = -8, pupilOffsetY = 0, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, theme = theme), durationMs = 250)
        )
    }

    /**
     * Eye Look Right animation: Center -> Half-Right -> Full Right -> Center
     */
    fun generateLookRightAnimation(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): List<AnimationFrame> {
        return listOf(
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, theme = theme), durationMs = 250),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 5, pupilOffsetY = 0, theme = theme), durationMs = 200),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 8, pupilOffsetY = 0, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, theme = theme), durationMs = 250)
        )
    }

    /**
     * Eye Look Up animation: Center -> Up -> Center
     */
    fun generateLookUpAnimation(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): List<AnimationFrame> {
        return listOf(
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, eyebrowOffsetY = 0, theme = theme), durationMs = 250),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = -5, eyebrowOffsetY = -2, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, eyebrowOffsetY = 0, theme = theme), durationMs = 250)
        )
    }

    /**
     * Eye Look Down animation: Center -> Down -> Center
     */
    fun generateLookDownAnimation(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): List<AnimationFrame> {
        return listOf(
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, eyebrowOffsetY = 0, theme = theme), durationMs = 250),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 5, eyebrowOffsetY = 1, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, eyebrowOffsetY = 0, theme = theme), durationMs = 250)
        )
    }

    /**
     * Eye Look Up & Down animation
     */
    fun generateUpDownAnimation(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): List<AnimationFrame> {
        return listOf(
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, eyebrowOffsetY = 0, theme = theme), durationMs = 250),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = -5, eyebrowOffsetY = -2, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, eyebrowOffsetY = 0, theme = theme), durationMs = 200),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 5, eyebrowOffsetY = 1, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 0, eyebrowOffsetY = 0, theme = theme), durationMs = 250)
        )
    }

    /**
     * Happy Expression animation: wide smile, arched eyebrows, cheerful blinking
     */
    fun generateHappyAnimation(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): List<AnimationFrame> {
        return listOf(
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 1.0f, eyebrowOffsetY = -3, mouthType = MouthType.SMILE, theme = theme), durationMs = 250),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.85f, eyebrowOffsetY = -4, mouthType = MouthType.OPEN_HAPPY, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.5f, eyebrowOffsetY = -3, mouthType = MouthType.OPEN_HAPPY, theme = theme), durationMs = 120),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.9f, eyebrowOffsetY = -4, mouthType = MouthType.OPEN_HAPPY, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 1.0f, eyebrowOffsetY = -3, mouthType = MouthType.SMILE, theme = theme), durationMs = 300)
        )
    }

    /**
     * Sad Expression animation: downward gaze, drooping eyebrows, frown
     */
    fun generateSadAnimation(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): List<AnimationFrame> {
        return listOf(
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 2, eyebrowTilt = -4, eyebrowOffsetY = 2, mouthType = MouthType.FROWN, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = -2, pupilOffsetY = 4, eyeScaleY = 0.8f, eyebrowTilt = -5, eyebrowOffsetY = 3, mouthType = MouthType.FROWN, theme = theme), durationMs = 400),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 2, pupilOffsetY = 4, eyeScaleY = 0.8f, eyebrowTilt = -5, eyebrowOffsetY = 3, mouthType = MouthType.FROWN, theme = theme), durationMs = 400),
            AnimationFrame(pixels = renderReferenceFace(width, height, pupilOffsetX = 0, pupilOffsetY = 2, eyebrowTilt = -4, eyebrowOffsetY = 2, mouthType = MouthType.FROWN, theme = theme), durationMs = 350)
        )
    }

    /**
     * Angry Expression animation: furrowed V-eyebrows, narrowed eyes, clenched grimace
     */
    fun generateAngryAnimation(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): List<AnimationFrame> {
        return listOf(
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.85f, eyebrowTilt = 5, eyebrowOffsetY = -1, mouthType = MouthType.GRIN, theme = theme), durationMs = 250),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.70f, eyebrowTilt = 7, eyebrowOffsetY = 1, mouthType = MouthType.GRIN, theme = theme), durationMs = 350),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.75f, eyebrowTilt = 6, eyebrowOffsetY = 0, mouthType = MouthType.GRIN, theme = theme), durationMs = 300)
        )
    }

    /**
     * Sleeping Expression animation: peaceful closed eyes, 'o' mouth, floating "Z z"
     */
    fun generateSleepingAnimation(
        width: Int = DEFAULT_CANVAS_WIDTH,
        height: Int = DEFAULT_CANVAS_HEIGHT,
        theme: FaceTheme = FaceTheme.CYAN_ON_BLACK
    ): List<AnimationFrame> {
        return listOf(
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.15f, eyebrowOffsetY = 2, mouthType = MouthType.SLEEP_O, sleepingZ = false, theme = theme), durationMs = 450),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.15f, eyebrowOffsetY = 2, mouthType = MouthType.SLEEP_O, sleepingZ = true, theme = theme), durationMs = 450),
            AnimationFrame(pixels = renderReferenceFace(width, height, eyeScaleY = 0.12f, eyebrowOffsetY = 3, mouthType = MouthType.SLEEP_O, sleepingZ = true, theme = theme), durationMs = 450)
        )
    }

    // -----------------------------------------------------------------
    // TFT 240×240 RENDERING & CENTERING
    // -----------------------------------------------------------------

    /**
     * Renders a 120×60 (or custom W×H) face canvas centered vertically onto a 240×240 ST7789 TFT display.
     * Preserves the reference 2:1 aspect ratio!
     */
    fun renderFaceToTft240(
        facePixels: IntArray,
        faceWidth: Int,
        faceHeight: Int,
        targetSize: Int = 240,
        backgroundColor: Int = 0xFF001513.toInt() // Deep black-teal bezel background
    ): IntArray {
        val tftPixels = IntArray(targetSize * targetSize) { backgroundColor }

        // Compute integer scale (for 120x60 -> scale = 2 -> 240x120)
        val scale = min(targetSize / faceWidth, targetSize / faceHeight).coerceAtLeast(1)
        val scaledW = faceWidth * scale
        val scaledH = faceHeight * scale

        val offsetX = (targetSize - scaledW) / 2
        val offsetY = (targetSize - scaledH) / 2 // Centered vertically!

        for (fy in 0 until faceHeight) {
            for (fx in 0 until faceWidth) {
                val color = facePixels[fy * faceWidth + fx]
                for (sy in 0 until scale) {
                    val ty = offsetY + fy * scale + sy
                    if (ty in 0 until targetSize) {
                        for (sx in 0 until scale) {
                            val tx = offsetX + fx * scale + sx
                            if (tx in 0 until targetSize) {
                                tftPixels[ty * targetSize + tx] = color
                            }
                        }
                    }
                }
            }
        }

        return tftPixels
    }

    /**
     * Renders a face frame (e.g. 120x60) onto any target width x height while preserving aspect ratio
     * and crisp pixel art scaling.
     */
    fun renderFaceToTarget(
        facePixels: IntArray,
        faceWidth: Int,
        faceHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
        backgroundColor: Int = COLOR_ROBOT_BLACK
    ): IntArray {
        if (faceWidth == targetWidth && faceHeight == targetHeight) {
            return facePixels.clone()
        }
        val out = IntArray(targetWidth * targetHeight) { backgroundColor }
        val scale = min(targetWidth.toFloat() / faceWidth.toFloat(), targetHeight.toFloat() / faceHeight.toFloat())
        val renderW = (faceWidth * scale).roundToInt().coerceAtLeast(1)
        val renderH = (faceHeight * scale).roundToInt().coerceAtLeast(1)
        val offsetX = (targetWidth - renderW) / 2
        val offsetY = (targetHeight - renderH) / 2

        for (ty in 0 until renderH) {
            val sy = (ty * faceHeight) / renderH
            val py = offsetY + ty
            if (py !in 0 until targetHeight) continue
            for (tx in 0 until renderW) {
                val sx = (tx * faceWidth) / renderW
                val px = offsetX + tx
                if (px in 0 until targetWidth) {
                    out[py * targetWidth + px] = facePixels[sy * faceWidth + sx]
                }
            }
        }
        return out
    }

    // -----------------------------------------------------------------
    // ARDUINO C++ FIRMWARE CODE GENERATOR (ESP32-S3 + ST7789)
    // -----------------------------------------------------------------

    fun generateArduinoFirmware(
        frames: List<AnimationFrame>,
        faceWidth: Int,
        faceHeight: Int,
        targetWidth: Int = 240,
        targetHeight: Int = 240,
        fps: Int = 10,
        loop: Boolean = true
    ): String {
        val sb = StringBuilder()
        val frameCount = frames.size
        val frameDelayMs = (1000.0 / fps.coerceAtLeast(1)).toInt()
        val totalPixels = targetWidth * targetHeight

        // ================================================================
        // HEADER COMMENT  (matches reference OLED Animator style)
        // ================================================================
        sb.appendLine("""
/*
 * Generated by LoveBot Connect — Pixel Matrix Face Designer
 * Board  : ESP32-S3 (WROOM-1 / DevKitC-1)
 * SPI    : MOSI=11, SCLK=12, CS=10, DC=9, RST=8, BL=13
 * Display: ST7789 TFT IPS ${targetWidth}×${targetHeight} @ SPI DMA
 * Library: TFT_eSPI (configure User_Setup.h to match pins above)
 * Canvas : ${faceWidth}×${faceHeight} → scaled and centred to ${targetWidth}×${targetHeight}
 * Frames : $frameCount | FPS: $fps | Loop: $loop
 */""".trimIndent())
        sb.appendLine()
        sb.appendLine("#include <Arduino.h>")
        sb.appendLine("#include <SPI.h>")
        sb.appendLine("#include <TFT_eSPI.h>")
        sb.appendLine()
        sb.appendLine("#define DISPLAY_WIDTH   $targetWidth")
        sb.appendLine("#define DISPLAY_HEIGHT  $targetHeight")
        sb.appendLine("#define SCREEN_WIDTH    DISPLAY_WIDTH")
        sb.appendLine("#define SCREEN_HEIGHT   DISPLAY_HEIGHT")
        sb.appendLine("#define FRAME_COUNT     $frameCount")
        sb.appendLine("#define FRAME_DELAY_MS  $frameDelayMs")
        sb.appendLine("#define TFT_BL         13   // Backlight — adjust to your board")
        sb.appendLine()
        sb.appendLine("TFT_eSPI tft = TFT_eSPI();")
        sb.appendLine()

        // ================================================================
        // PER-FRAME  uint16_t PROGMEM  RGB565 ARRAYS
        // 16 values per line, matching the reference OLED Animator layout
        // ================================================================
        for ((idx, frame) in frames.withIndex()) {
            val centeredPixels = renderFaceToTft240(frame.pixels, faceWidth, faceHeight, targetWidth)
            val rgb565Array = Rgb565Engine.quantizePixelsToRgb565(centeredPixels, dither = false, targetWidth, targetHeight)

            sb.appendLine("const uint16_t lovebot_face_frame_${idx}[] PROGMEM = {")
            val hexList = (0 until totalPixels).map { p -> "0x%04X".format(rgb565Array[p] and 0xFFFF) }
            for (chunk in hexList.chunked(16)) {
                sb.append("  ")
                sb.append(chunk.joinToString(", "))
                sb.appendLine(",")
            }
            sb.appendLine("};")
            sb.appendLine()
        }

        // ================================================================
        // MASTER FRAME POINTER TABLE
        // ================================================================
        sb.appendLine("const uint16_t* const frames[FRAME_COUNT] = {")
        for (i in 0 until frameCount) {
            sb.append("  lovebot_face_frame_$i")
            if (i < frameCount - 1) sb.append(",")
            sb.appendLine()
        }
        sb.appendLine("};")
        sb.appendLine()

        // ================================================================
        // SETUP
        // ================================================================
        sb.appendLine("void setup() {")
        sb.appendLine("  Serial.begin(115200);")
        sb.appendLine("  Wire.begin();  // remove if unused")
        sb.appendLine("  delay(100);")
        sb.appendLine()
        sb.appendLine("  pinMode(TFT_BL, OUTPUT);")
        sb.appendLine("  digitalWrite(TFT_BL, HIGH);")
        sb.appendLine()
        sb.appendLine("  tft.init();")
        sb.appendLine("  tft.setRotation(0);")
        sb.appendLine("  tft.fillScreen(TFT_BLACK);")
        sb.appendLine("  tft.initDMA();")
        sb.appendLine("  tft.startWrite();")
        sb.appendLine("}")
        sb.appendLine()

        // ================================================================
        // LOOP  — same pattern as reference OLED animator
        // ================================================================
        sb.appendLine("void loop() {")
        sb.appendLine("  static uint16_t frameIdx = 0;")
        sb.appendLine("  static unsigned long lastMs = 0;")
        sb.appendLine()
        sb.appendLine("  if (millis() - lastMs >= FRAME_DELAY_MS) {")
        sb.appendLine("    lastMs = millis();")
        sb.appendLine("    tft.pushImageDMA(0, 0, SCREEN_WIDTH, SCREEN_HEIGHT,")
        sb.appendLine("                     (uint16_t*)frames[frameIdx]);")
        if (loop) {
            sb.appendLine("    frameIdx = (frameIdx + 1) % FRAME_COUNT;")
        } else {
            sb.appendLine("    if (frameIdx < FRAME_COUNT - 1) frameIdx++;")
        }
        sb.appendLine("  }")
        sb.appendLine("}")

        return sb.toString()
    }
}
