package com.lovebot.connect

import androidx.compose.ui.graphics.Color
import com.lovebot.connect.studio.engine.ArduinoCodeGenerator
import com.lovebot.connect.studio.engine.GifDecoder
import com.lovebot.connect.studio.engine.GifEncoder
import com.lovebot.connect.studio.engine.ImportMatrixStyle
import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.facedesigner.FaceTheme
import com.lovebot.connect.studio.facedesigner.MatrixPoint
import com.lovebot.connect.studio.facedesigner.PixelMatrixFaceData
import com.lovebot.connect.studio.engine.TransferProtocol
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.AnimationProject
import com.lovebot.connect.studio.model.DisplayConfig
import com.lovebot.connect.studio.templates.TemplateGalleryData
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LoveBotLogicTest {

    @Test
    fun testCleanTextForSpeech_stripsHeartsAndEmojis() {
        val input = "Hello Darling! ❤️ I love you 💖💕 Let's talk 💜"
        val cleaned = cleanTextForSpeech(input)
        assertFalse(cleaned.contains("❤️"))
        assertFalse(cleaned.contains("💖"))
        assertFalse(cleaned.contains("💕"))
        assertFalse(cleaned.contains("💜"))
        assertEquals("Hello Darling!  I love you  Let's talk", cleaned)
    }

    @Test
    fun testColorToRgb565_convertsAccurately() {
        val pureRed = colorToRgb565(Color.Red)
        assertEquals("0xF800", pureRed)

        val pureBlue = colorToRgb565(Color.Blue)
        assertEquals("0x001F", pureBlue)

        val pureWhite = colorToRgb565(Color.White)
        assertEquals("0xFFFF", pureWhite)

        val pureBlack = colorToRgb565(Color.Black)
        assertEquals("0x0000", pureBlack)
    }

    @Test
    fun testGenerateEsp32S3Code_containsRequiredHardwareDrivers() {
        val code = generateEsp32S3Code(
            mediaName = "happy_face.gif",
            color = Color(0xFF51DFFF),
            brightness = 1.0f
        )

        assertTrue(code.contains("#include <TFT_eSPI.h>"))
        assertTrue(code.contains("#include <AnimatedGIF.h>"))
        assertTrue(code.contains("#define TFT_CS   10"))
        assertTrue(code.contains("#define TFT_MOSI 11"))
        assertTrue(code.contains("#define TFT_SCLK 12"))
        assertTrue(code.contains("#define ANIM_COLOR"))
        assertTrue(code.contains("void GIFDraw(GIFDRAW *pDraw)"))
    }

    @Test
    fun testLbaEngine_buildsValid32ByteHeader() {
        val width = 128
        val height = 64
        val fps = 20
        val colorMode = ColorMode.RGB565_16BIT
        val frameSize = colorMode.calculateFrameSize(width, height)
        val dummyFrame = ByteArray(frameSize) { 0x55.toByte() }

        val lbaBytes = LbaEngine.buildLbaBinary(
            width = width,
            height = height,
            fps = fps,
            colorMode = colorMode,
            frames = listOf(dummyFrame),
            maintainAspectRatio = true
        )

        assertTrue("Binary size must be at least header size", lbaBytes.size >= LbaEngine.HEADER_SIZE)
        assertEquals(LbaEngine.HEADER_SIZE + frameSize, lbaBytes.size)

        val buf = ByteBuffer.wrap(lbaBytes).order(ByteOrder.LITTLE_ENDIAN)

        // 0..3: Magic "LBA\x02"
        assertEquals('L'.code.toByte(), buf.get())
        assertEquals('B'.code.toByte(), buf.get())
        assertEquals('A'.code.toByte(), buf.get())
        assertEquals(0x02.toByte(), buf.get())

        // 4..5: Version = 2
        assertEquals(2.toShort(), buf.short)

        // 6..7: Width = 128
        assertEquals(128.toShort(), buf.short)

        // 8..9: Height = 64
        assertEquals(64.toShort(), buf.short)

        // 10: FPS = 20
        assertEquals(20.toByte(), buf.get())

        // 11: Color Mode ID (RGB565 = 3)
        assertEquals(colorMode.id.toByte(), buf.get())

        // 12: Bits per pixel (16)
        assertEquals(16.toByte(), buf.get())

        // 13: Flags (maintain aspect ratio = 1)
        assertEquals(1.toByte(), buf.get())

        // 14..17: Frame count = 1
        assertEquals(1, buf.int)

        // 18..21: Frame size in bytes
        assertEquals(frameSize, buf.int)
    }

    @Test
    fun testValidateDimensions_validatesCorrectly() {
        val valid = validateDimensions(128, 64, ColorMode.RGB565_16BIT)
        assertTrue(valid.isValid)

        val invalidNegative = validateDimensions(-10, 64, ColorMode.RGB565_16BIT)
        assertFalse(invalidNegative.isValid)

        val invalidZero = validateDimensions(128, 0, ColorMode.RGB565_16BIT)
        assertFalse(invalidZero.isValid)
    }

    @Test
    fun testOledEngine_adafruitBytePacking_isMsbFirst() {
        val width = 8
        val height = 1
        // Pixel 0 is ON (bit 7), pixel 7 is ON (bit 0) -> 10000001 = 0x81
        val pixels = booleanArrayOf(true, false, false, false, false, false, false, true)
        val bytes = OledEngine.oledPixelsToAdafruitBytes(pixels, width, height)

        assertEquals(1, bytes.size)
        assertEquals(0x81.toByte(), bytes[0])
    }

    @Test
    fun testOledEngine_u8g2BytePacking_isLsbFirst() {
        val width = 8
        val height = 1
        // Pixel 0 is ON (bit 0), pixel 1 is ON (bit 1) -> 00000011 = 0x03
        val pixels = booleanArrayOf(true, true, false, false, false, false, false, false)
        val bytes = OledEngine.oledPixelsToU8g2XbmBytes(pixels, width, height)

        assertEquals(1, bytes.size)
        assertEquals(0x03.toByte(), bytes[0])
    }

    @Test
    fun testGenerateOledFirmwareCode_adafruitSSD1306() {
        val width = 128
        val height = 64
        val dummyFrame = BooleanArray(width * height) { it % 2 == 0 }
        val code = generateOledFirmwareCode(
            library = OledExportLibrary.ADAFRUIT_SSD1306,
            width = width,
            height = height,
            fps = 15,
            frames = listOf(dummyFrame),
            animationName = "robot_eyes"
        )

        assertTrue(code.contains("#include <Adafruit_SSD1306.h>"))
        assertTrue(code.contains("#include <Adafruit_GFX.h>"))
        assertTrue(code.contains("#define SCREEN_WIDTH  128"))
        assertTrue(code.contains("#define SCREEN_HEIGHT 64"))
        assertTrue(code.contains("display.drawBitmap("))
        assertTrue(code.contains("const unsigned char PROGMEM robot_eyes_frame_0[]"))
        assertTrue(code.contains("const unsigned char* const robot_eyes_allArray[] PROGMEM"))
    }

    @Test
    fun testGenerateOledFirmwareCode_u8g2() {
        val width = 128
        val height = 64
        val dummyFrame = BooleanArray(width * height) { false }
        val code = generateOledFirmwareCode(
            library = OledExportLibrary.U8G2,
            width = width,
            height = height,
            fps = 10,
            frames = listOf(dummyFrame),
            animationName = "pulse_heart"
        )

        assertTrue(code.contains("#include <U8g2lib.h>"))
        assertTrue(code.contains("U8G2_SSD1306_128X64_NONAME_1_HW_I2C u8g2"))
        assertTrue(code.contains("u8g2.drawXBMP("))
        assertTrue(code.contains("u8g2.firstPage()"))
        assertTrue(code.contains("u8g2.nextPage()"))
    }

    @Test
    fun testOledPresets_generateCorrectFrameSize() {
        val w = 128
        val h = 64
        OledPresets.ALL.forEach { preset ->
            assertTrue(preset.frameCount > 0)
            for (f in 0 until preset.frameCount) {
                val framePixels = preset.generator(f, w, h)
                assertEquals("Preset ${preset.id} frame $f size mismatch", w * h, framePixels.size)
            }
        }
    }

    // ============================================================
    // ANIMATION MAKER STUDIO UNIT TESTS
    // ============================================================

    @Test
    fun testRgb565Engine_convertsAndRestoresColors() {
        val redRgb565 = Rgb565Engine.colorToRgb565(0xFFFF0000.toInt())
        assertEquals(0xF800, redRgb565)

        val greenRgb565 = Rgb565Engine.colorToRgb565(0xFF00FF00.toInt())
        assertEquals(0x07E0, greenRgb565)

        val blueRgb565 = Rgb565Engine.colorToRgb565(0xFF0000FF.toInt())
        assertEquals(0x001F, blueRgb565)

        val whiteRgb565 = Rgb565Engine.colorToRgb565(0xFFFFFFFF.toInt())
        assertEquals(0xFFFF, whiteRgb565)

        val blackRgb565 = Rgb565Engine.colorToRgb565(0xFF000000.toInt())
        assertEquals(0x0000, blackRgb565)

        // Test restoring to 32-bit ARGB
        val restoredRed = Rgb565Engine.rgb565ToColor(redRgb565)
        assertEquals(0xFFFF0000.toInt(), restoredRed)
    }

    @Test
    fun testRgb565Engine_pixelsToByteArray_bigEndian() {
        val width = 2
        val height = 1
        // Red (0xF800), Green (0x07E0)
        val pixels = intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt())
        val bytes = Rgb565Engine.pixelsToRgb565ByteArray(pixels, width, height)

        assertEquals(4, bytes.size)
        // Red MSB=0xF8, LSB=0x00
        assertEquals(0xF8.toByte(), bytes[0])
        assertEquals(0x00.toByte(), bytes[1])
        // Green MSB=0x07, LSB=0xE0
        assertEquals(0x07.toByte(), bytes[2])
        assertEquals(0xE0.toByte(), bytes[3])
    }

    @Test
    fun testArduinoCodeGenerator_createsCompleteProject() {
        val project = AnimationProject(
            name = "Test_Robot_Smile",
            config = DisplayConfig(width = 320, height = 240, fps = 15, loop = true),
            frames = listOf(
                AnimationFrame(pixels = IntArray(320 * 240) { 0xFFFF0000.toInt() }),
                AnimationFrame(pixels = IntArray(320 * 240) { 0xFF00FF00.toInt() })
            )
        )

        val generated = ArduinoCodeGenerator.generateProject(project)

        // 1. configuration.h
        assertTrue(generated.configHeader.contains("#define DISPLAY_WIDTH   320"))
        assertTrue(generated.configHeader.contains("#define DISPLAY_HEIGHT  240"))
        assertTrue(generated.configHeader.contains("#define FRAME_COUNT     2"))
        assertTrue(generated.configHeader.contains("#define TARGET_FPS      15"))
        assertTrue(generated.configHeader.contains("#define TFT_CS   10"))
        assertTrue(generated.configHeader.contains("#define TFT_MOSI 11"))

        // 2. frames.h
        assertTrue(generated.framesHeader.contains("const uint16_t Test_Robot_Smile_frame_0[] PROGMEM"))
        assertTrue(generated.framesHeader.contains("const uint16_t Test_Robot_Smile_frame_1[] PROGMEM"))
        assertTrue(generated.framesHeader.contains("const uint16_t* const animation_frames[] PROGMEM"))

        // 3. LoveBot_Animation.ino
        assertTrue(generated.inoSource.contains("#include <TFT_eSPI.h>"))
        assertTrue(generated.inoSource.contains("tft.init()"))
        assertTrue(generated.inoSource.contains("tft.initDMA()"))
        assertTrue(generated.inoSource.contains("tft.pushImage("))

        // 4. LoveBot_Receiver.ino
        assertTrue(generated.receiverFirmware.contains("LoveBot ESP32-S3 Universal Wi-Fi & BLE Animation Receiver"))
        assertTrue(generated.receiverFirmware.contains("WiFi.softAP(\"LoveBot_Studio_AP\""))
        assertTrue(generated.receiverFirmware.contains("BLEDevice::init(\"LoveBot-TFT-Display\")"))
    }

    @Test
    fun testTransferProtocol_buildPacketStream_validStructure() {
        val width = 16
        val height = 16
        val project = AnimationProject(
            name = "Mini",
            config = DisplayConfig(width = width, height = height, fps = 10),
            frames = listOf(AnimationFrame(pixels = IntArray(width * height) { 0xFF00FFCC.toInt() }))
        )

        val packets = TransferProtocol.buildPacketStream(project)
        assertTrue("Packets must have start, data, and end", packets.size >= 3)

        // First packet must be START (LBST)
        val pStart = packets.first()
        assertEquals('L'.code.toByte(), pStart[0])
        assertEquals('B'.code.toByte(), pStart[1])
        assertEquals('S'.code.toByte(), pStart[2])
        assertEquals('T'.code.toByte(), pStart[3])

        // Middle packets must be CHUNKS (LBDT)
        val pChunk = packets[1]
        assertEquals('L'.code.toByte(), pChunk[0])
        assertEquals('B'.code.toByte(), pChunk[1])
        assertEquals('D'.code.toByte(), pChunk[2])
        assertEquals('T'.code.toByte(), pChunk[3])

        // Last packet must be END (LBED)
        val pEnd = packets.last()
        assertEquals('L'.code.toByte(), pEnd[0])
        assertEquals('B'.code.toByte(), pEnd[1])
        assertEquals('E'.code.toByte(), pEnd[2])
        assertEquals('D'.code.toByte(), pEnd[3])
    }

    @Test
    fun testTemplateGallery_allCategoriesAndCustomResolutions() {
        val categories = TemplateGalleryData.CATEGORIES
        assertEquals(24, categories.size)
        assertTrue(categories.contains("Robot Faces"))
        assertTrue(categories.contains("Eyes"))
        assertTrue(categories.contains("Expressions"))
        assertTrue(categories.contains("Loading Animations"))
        assertTrue(categories.contains("Hearts"))
        assertTrue(categories.contains("Weather"))
        assertTrue(categories.contains("Games"))
        assertTrue(categories.contains("Festivals & Culture"))
        assertTrue(categories.contains("Custom Templates"))

        val allTemplates = TemplateGalleryData.TEMPLATES
        assertTrue("Expected at least 304 templates from oledanimationmaker, found ${allTemplates.size}", allTemplates.size >= 304)
        val oledCount = allTemplates.count { it.isOled }
        assertEquals(304, oledCount)

        // Verify all 11 requested website topics are present and have matching templates
        val websiteTopics = listOf("UI", "Web", "Social", "Media", "Weather", "Shop", "Loaders", "Emoji", "Gestures", "Food", "Sports")
        websiteTopics.forEach { topic ->
            assertTrue("Categories should contain topic $topic", categories.contains(topic))
            val matchingCount = allTemplates.count { it.matchesCategory(topic) }
            assertTrue("Topic $topic should have matching templates, found $matchingCount", matchingCount > 0)
        }

        // Test custom resolutions (e.g. 160x128 and 240x240)
        allTemplates.take(20).forEach { tmpl ->
            val proj160 = tmpl.toProject(160, 128)
            assertEquals(160, proj160.config.width)
            assertEquals(128, proj160.config.height)
            assertEquals(tmpl.frameCount, proj160.frames.size)
            assertEquals(160 * 128, proj160.frames[0].pixels.size)
        }
    }

    @Test
    fun testGifDecoder_rejectsInvalidOrEmpty() {
        val emptyResult = GifDecoder.decodeToFrames(ByteArray(0))
        assertTrue(emptyResult.isEmpty())

        val notGif = "NOT_A_GIF".toByteArray()
        val notGifResult = GifDecoder.decodeToFrames(notGif)
        assertTrue(notGifResult.isEmpty())
    }

    @Test
    fun testGifDecoder_parsesMultiFrameGif() {
        // Minimal valid 2-frame 2x2 GIF89a
        val gifBytes = byteArrayOf(
            // Header
            0x47, 0x49, 0x46, 0x38, 0x39, 0x61, // "GIF89a"
            // Logical Screen Descriptor (2x2)
            0x02, 0x00, 0x02, 0x00,
            0x80.toByte(), // GCT flag=1, size=2
            0x00, 0x00,
            // Global Color Table (Black, Red)
            0x00, 0x00, 0x00,
            0xFF.toByte(), 0x00, 0x00,
            // Frame 1 GCE (delay 10 = 100ms)
            0x21, 0xF9.toByte(), 0x04, 0x00, 0x0A, 0x00, 0x00, 0x00,
            // Frame 1 Image Descriptor (0,0 to 2,2)
            0x2C, 0x00, 0x00, 0x00, 0x00, 0x02, 0x00, 0x02, 0x00, 0x00,
            // Frame 1 Image Data
            0x02, // min code size
            0x02, 0x44, 0x01, // LZW data sub-block
            0x00, // block terminator
            // Frame 2 GCE (delay 20 = 200ms)
            0x21, 0xF9.toByte(), 0x04, 0x00, 0x14, 0x00, 0x00, 0x00,
            // Frame 2 Image Descriptor
            0x2C, 0x00, 0x00, 0x00, 0x00, 0x02, 0x00, 0x02, 0x00, 0x00,
            // Frame 2 Image Data
            0x02, // min code size
            0x02, 0x44, 0x01, // LZW data sub-block
            0x00, // block terminator
            // Trailer
            0x3B
        )

        val frames = GifDecoder.decodeToFrames(gifBytes)
        assertEquals(2, frames.size)

        // Verify Frame 1
        val frame1 = frames[0]
        assertEquals(2, frame1.width)
        assertEquals(2, frame1.height)
        assertEquals(4, frame1.pixels.size)
        assertEquals(100, frame1.durationMs)

        // Verify Frame 2
        val frame2 = frames[1]
        assertEquals(2, frame2.width)
        assertEquals(2, frame2.height)
        assertEquals(4, frame2.pixels.size)
        assertEquals(200, frame2.durationMs)
    }

    // ============================================================
    // PIXEL MATRIX FACE DESIGNER UNIT TESTS
    // ============================================================

    @Test
    fun testPixelMatrixFaceData_createsReferenceFace_colorsAndDimensions() {
        val w = 120
        val h = 60
        // Cyber Cyan (Primary / default theme matching user's shared image)
        val cyberPixels = PixelMatrixFaceData.renderReferenceFace(w, h, theme = FaceTheme.CYAN_ON_BLACK)
        assertEquals("Pixel count must equal width * height", w * h, cyberPixels.size)
        assertTrue(cyberPixels.contains(PixelMatrixFaceData.COLOR_ROBOT_BLACK))
        assertTrue(cyberPixels.contains(PixelMatrixFaceData.COLOR_CYAN_PUPIL))
        assertTrue(cyberPixels.contains(PixelMatrixFaceData.COLOR_WHITE))

        // Turquoise Classic theme
        val turqPixels = PixelMatrixFaceData.renderReferenceFace(w, h, theme = FaceTheme.TURQUOISE_CLASSIC)
        assertEquals("Pixel count must equal width * height", w * h, turqPixels.size)
        assertTrue(turqPixels.contains(PixelMatrixFaceData.COLOR_TURQUOISE))
        assertTrue(turqPixels.contains(PixelMatrixFaceData.COLOR_ROBOT_BLACK))
        assertTrue(turqPixels.contains(PixelMatrixFaceData.COLOR_CYAN_PUPIL))
    }

    @Test
    fun testRgb565Engine_applyMatrixPalette_cyberCyanTransform() {
        val w = 10
        val h = 10
        val pixels = IntArray(w * h) { 0xFFFFFFFF.toInt() } // All white
        val cyanPixels = Rgb565Engine.applyMatrixPalette(
            pixels = pixels,
            width = w,
            height = h,
            style = ImportMatrixStyle.CYBER_CYAN,
            threshold = 128,
            invert = false,
            dither = false
        )
        // White should map to bright electric cyan (0xFF00E5FF)
        assertEquals(0xFF00E5FF.toInt(), cyanPixels[0])

        // When inverted, white should map to pitch black (0xFF000000)
        val invertedPixels = Rgb565Engine.applyMatrixPalette(
            pixels = pixels,
            width = w,
            height = h,
            style = ImportMatrixStyle.CYBER_CYAN,
            threshold = 128,
            invert = true,
            dither = false
        )
        assertEquals(0xFF000000.toInt(), invertedPixels[0])
    }

    @Test
    fun testGifEncoder_encodesAnimatedFramesCorrectly() {
        val w = 16
        val h = 16
        val f1 = AnimationFrame(pixels = IntArray(w * h) { 0xFF000000.toInt() }, durationMs = 100)
        val f2 = AnimationFrame(pixels = IntArray(w * h) { 0xFF00E5FF.toInt() }, durationMs = 100)
        val gifBytes = GifEncoder.encodeAnimationFrames(listOf(f1, f2), w, h, loop = true)

        assertTrue("GIF byte array must not be empty", gifBytes.isNotEmpty())
        val header = String(gifBytes.copyOfRange(0, 6), Charsets.US_ASCII)
        assertEquals("Header must be GIF89a", "GIF89a", header)
    }

    @Test
    fun testPixelMatrixFaceData_drawFilledPolygon_rasterizesAccurately() {
        val w = 20
        val h = 20
        val pixels = PixelMatrixFaceData.createBlankCanvas(w, h, 0x000000)
        val poly = listOf(
            MatrixPoint(5, 5),
            MatrixPoint(15, 5),
            MatrixPoint(15, 15),
            MatrixPoint(5, 15)
        )
        PixelMatrixFaceData.drawFilledPolygon(pixels, w, h, poly, 0xFF00FF)

        // Center must be filled
        assertEquals(0xFF00FF, pixels[10 * w + 10])
        // Outside must be background
        assertEquals(0x000000, pixels[0])
    }

    @Test
    fun testPixelMatrixFaceData_generatesAllExpressionAnimations() {
        val w = 120
        val h = 60

        val blink = PixelMatrixFaceData.generateBlinkAnimation(w, h)
        assertEquals("Blink has 5 keyframes", 5, blink.size)
        blink.forEach { assertEquals(w * h, it.pixels.size) }

        val lookAround = PixelMatrixFaceData.generateLookAroundAnimation(w, h)
        assertEquals("Look around has 7 keyframes", 7, lookAround.size)

        val happy = PixelMatrixFaceData.generateHappyAnimation(w, h)
        assertEquals("Happy has 5 keyframes", 5, happy.size)

        val sad = PixelMatrixFaceData.generateSadAnimation(w, h)
        assertEquals("Sad has 4 keyframes", 4, sad.size)

        val angry = PixelMatrixFaceData.generateAngryAnimation(w, h)
        assertEquals("Angry has 3 keyframes", 3, angry.size)

        val sleeping = PixelMatrixFaceData.generateSleepingAnimation(w, h)
        assertEquals("Sleeping has 3 keyframes", 3, sleeping.size)
    }

    @Test
    fun testPixelMatrixFaceData_renderFaceToTft240_centersVertically() {
        val w = 120
        val h = 60
        val facePixels = IntArray(w * h) { PixelMatrixFaceData.COLOR_TURQUOISE }
        val tft240 = PixelMatrixFaceData.renderFaceToTft240(facePixels, w, h, targetSize = 240)

        assertEquals(240 * 240, tft240.size)

        // 120x60 scaled 2x is 240x120. Centered vertically:
        // Top 60 lines should be bezel background
        assertEquals(0xFF001513.toInt(), tft240[0])
        assertEquals(0xFF001513.toInt(), tft240[59 * 240 + 120])

        // Middle line (y = 120) must be turquoise face
        assertEquals(PixelMatrixFaceData.COLOR_TURQUOISE, tft240[120 * 240 + 120])

        // Bottom lines (y = 200) should be bezel background
        assertEquals(0xFF001513.toInt(), tft240[200 * 240 + 120])
    }

    @Test
    fun testPixelMatrixFaceData_generatesArduinoFirmware() {
        val frames = PixelMatrixFaceData.generateBlinkAnimation(120, 60)
        val code = PixelMatrixFaceData.generateArduinoFirmware(
            frames = frames,
            faceWidth = 120,
            faceHeight = 60,
            targetWidth = 240,
            targetHeight = 240,
            fps = 10,
            loop = true
        )

        assertTrue(code.contains("#include <TFT_eSPI.h>"))
        assertTrue(code.contains("#define DISPLAY_WIDTH   240"))
        assertTrue(code.contains("#define DISPLAY_HEIGHT  240"))
        assertTrue(code.contains("#define FRAME_COUNT     5"))
        assertTrue(code.contains("tft.pushImageDMA("))
        assertTrue(code.contains("lovebot_face_frame_0[] PROGMEM"))
    }
}


