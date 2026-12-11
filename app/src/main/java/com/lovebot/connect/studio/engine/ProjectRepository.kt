package com.lovebot.connect.studio.engine

import android.content.Context
import com.lovebot.connect.DisplayTech
import com.lovebot.connect.LbaEngine
import com.lovebot.connect.OledEngine
import com.lovebot.connect.OledPhosphorColor
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.AnimationProject
import com.lovebot.connect.studio.model.DisplayConfig
import com.lovebot.connect.studio.model.PlaybackDirection
import com.lovebot.connect.studio.model.StudioPixelFormat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ProjectRepository {

    private fun getProjectsDir(context: Context): File {
        val dir = File(context.filesDir, "animation_studio_projects")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun listProjects(context: Context): List<AnimationProject> {
        val dir = getProjectsDir(context)
        val projectDirs = dir.listFiles { f -> f.isDirectory } ?: return emptyList()
        val list = mutableListOf<AnimationProject>()

        for (pDir in projectDirs) {
            val metaFile = File(pDir, "project.json")
            if (metaFile.exists()) {
                try {
                    val jsonStr = metaFile.readText()
                    val proj = parseProjectFromJson(jsonStr, pDir)
                    list.add(proj)
                } catch (_: Exception) {}
            }
        }

        return list.sortedByDescending { it.updatedAt }
    }

    fun saveProject(context: Context, project: AnimationProject): Boolean {
        return try {
            val pDir = File(getProjectsDir(context), project.id)
            if (!pDir.exists()) pDir.mkdirs()

            val json = JSONObject().apply {
                put("id", project.id)
                put("name", project.name)
                put("createdAt", project.createdAt)
                put("updatedAt", System.currentTimeMillis())
                put("category", project.category)

                val cfgObj = JSONObject().apply {
                    put("driver", project.config.driver)
                    put("displayType", project.config.displayType)
                    put("width", project.config.width)
                    put("height", project.config.height)
                    put("fps", project.config.fps)
                    put("loop", project.config.loop)
                    put("colorMode", project.config.colorMode)
                    put("playbackDirection", project.config.playbackDirection.name)
                    put("tech", project.config.tech.name)
                    put("phosphorColor", project.config.phosphorColor.name)
                    put("pixelFormat", project.config.pixelFormat.name)
                    put("monoFgColor", project.config.monoFgColor)
                    put("monoBgColor", project.config.monoBgColor)
                }
                put("config", cfgObj)

                val framesArr = JSONArray()
                project.frames.forEachIndexed { idx, frame ->
                    val frameObj = JSONObject().apply {
                        put("id", frame.id)
                        put("durationMs", frame.durationMs)
                        put("file", "frame_$idx.raw")
                    }
                    framesArr.put(frameObj)

                    // Write binary pixel buffer
                    val frameFile = File(pDir, "frame_$idx.raw")
                    val byteBuf = ByteBuffer.allocate(frame.pixels.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                    frame.pixels.forEach { byteBuf.putInt(it) }
                    FileOutputStream(frameFile).use { it.write(byteBuf.array()) }
                }
                put("frames", framesArr)
            }

            File(pDir, "project.json").writeText(json.toString(2))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun deleteProject(context: Context, projectId: String): Boolean {
        val pDir = File(getProjectsDir(context), projectId)
        return pDir.deleteRecursively()
    }

    fun duplicateProject(context: Context, original: AnimationProject): AnimationProject {
        val newProj = original.copy(
            id = UUID.randomUUID().toString(),
            name = "${original.name} (Copy)",
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
            frames = original.frames.map { it.clone() }
        )
        saveProject(context, newProj)
        return newProj
    }

    private fun parseProjectFromJson(jsonStr: String, projectDir: File): AnimationProject {
        val obj = JSONObject(jsonStr)
        val id = obj.getString("id")
        val name = obj.getString("name")
        val createdAt = obj.optLong("createdAt", System.currentTimeMillis())
        val updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
        val category = obj.optString("category", "Custom Templates")

        val cfgObj = obj.getJSONObject("config")
        val width = cfgObj.getInt("width")
        val height = cfgObj.getInt("height")
        val driver = cfgObj.optString("driver", "ST7789")
        val tech = try {
            DisplayTech.valueOf(cfgObj.optString("tech", if (driver.contains("SSD1306", true)) "OLED_MONO" else "TFT_COLOR"))
        } catch (_: Exception) {
            if (driver.contains("SSD1306", true)) DisplayTech.OLED_MONO else DisplayTech.TFT_COLOR
        }
        val phosphorColor = try {
            OledPhosphorColor.valueOf(cfgObj.optString("phosphorColor", "CYAN_BLUE"))
        } catch (_: Exception) {
            OledPhosphorColor.CYAN_BLUE
        }
        val pixelFormat = try {
            StudioPixelFormat.valueOf(cfgObj.optString("pixelFormat", if (tech == DisplayTech.OLED_MONO) "MONOCHROME" else "RGB565"))
        } catch (_: Exception) {
            if (tech == DisplayTech.OLED_MONO) StudioPixelFormat.MONOCHROME else StudioPixelFormat.RGB565
        }
        val config = DisplayConfig(
            driver = driver,
            displayType = cfgObj.optString("displayType", if (tech == DisplayTech.OLED_MONO) "OLED" else "TFT IPS"),
            width = width,
            height = height,
            fps = cfgObj.optInt("fps", 10),
            loop = cfgObj.optBoolean("loop", true),
            colorMode = cfgObj.optString("colorMode", pixelFormat.label),
            playbackDirection = try {
                PlaybackDirection.valueOf(cfgObj.optString("playbackDirection", "FORWARD"))
            } catch (_: Exception) {
                PlaybackDirection.FORWARD
            },
            tech = tech,
            phosphorColor = phosphorColor,
            pixelFormat = pixelFormat,
            monoFgColor = cfgObj.optInt("monoFgColor", 0xFF00E5FF.toInt()),
            monoBgColor = cfgObj.optInt("monoBgColor", 0xFF000000.toInt())
        )

        val framesList = mutableListOf<AnimationFrame>()
        val framesArr = obj.getJSONArray("frames")
        val pixelCount = width * height

        for (i in 0 until framesArr.length()) {
            val fObj = framesArr.getJSONObject(i)
            val fId = fObj.getString("id")
            val fDur = fObj.optInt("durationMs", 100)
            val fFile = fObj.optString("file", "frame_$i.raw")
            val rawFile = File(projectDir, fFile)

            val pixels = IntArray(pixelCount)
            if (rawFile.exists()) {
                val bytes = rawFile.readBytes()
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val intsToRead = minOf(pixels.size, bytes.size / 4)
                for (p in 0 until intsToRead) {
                    pixels[p] = buf.int
                }
            }
            framesList.add(AnimationFrame(id = fId, durationMs = fDur, pixels = pixels))
        }

        return AnimationProject(
            id = id,
            name = name,
            createdAt = createdAt,
            updatedAt = updatedAt,
            config = config,
            frames = if (framesList.isNotEmpty()) framesList else listOf(AnimationFrame(pixels = IntArray(width * height))),
            category = category
        )
    }

    /**
     * Creates a display-specific ZIP file containing the complete Arduino IDE project ready to extract & flash.
     */
    fun exportArduinoZip(context: Context, project: AnimationProject): File {
        val generated = ArduinoCodeGenerator.generateProject(project)
        val cleanName = project.name.replace(Regex("[^a-zA-Z0-9_]"), "_").ifBlank { "LoveBot_Animation" }
        val isOled = project.config.tech == DisplayTech.OLED_MONO
        val suffix = if (isOled) "OLED_SSD1306" else "TFT_ST7789"
        val outZip = File(context.cacheDir, "${cleanName}_${suffix}_Arduino.zip")
        if (outZip.exists()) outZip.delete()

        ZipOutputStream(FileOutputStream(outZip)).use { zos ->
            fun addFile(fileName: String, content: String) {
                val entry = ZipEntry("$cleanName/$fileName")
                zos.putNextEntry(entry)
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            addFile("$cleanName.ino", generated.inoSource)
            addFile("frames.h", generated.framesHeader)
            addFile("configuration.h", generated.configHeader)

            if (isOled) {
                if (generated.u8g2Source.isNotBlank()) {
                    addFile("${cleanName}_U8g2.ino", generated.u8g2Source)
                }
                addFile("LoveBot_OLED_Receiver.ino", generated.receiverFirmware)
                addFile("README.md", """
# $cleanName - LoveBot ESP32-S3 SSD1306 OLED Project
Target Display: SSD1306 Monochrome OLED (${project.config.width}x${project.config.height})
Pixel Format: 1-bit Monochrome
FPS: ${project.config.fps}
Frames: ${project.frames.size}

## How to Compile:
1. Open `$cleanName.ino` (Adafruit_SSD1306) or `${cleanName}_U8g2.ino` (U8g2) in Arduino IDE.
2. Select Board: "ESP32S3 Dev Module".
3. Install `Adafruit SSD1306` & `Adafruit GFX` (or `U8g2`) in Library Manager.
4. Verify your I2C pins (`OLED_SDA`, `OLED_SCL`) in `configuration.h`.
5. Click Upload!
""".trimIndent())
            } else {
                addFile("LoveBot_Receiver.ino", generated.receiverFirmware)
                addFile("README.md", """
# $cleanName - LoveBot ESP32-S3 ST7789 TFT Project
Target Display: ST7789 TFT IPS (${project.config.width}x${project.config.height})
Pixel Format: ${project.config.effectivePixelFormat.label}
FPS: ${project.config.fps}
Frames: ${project.frames.size}

## How to Compile:
1. Open `$cleanName.ino` in Arduino IDE.
2. Select Board: "ESP32S3 Dev Module".
3. Install `TFT_eSPI` library in Library Manager.
4. Verify your SPI pins in `configuration.h` match your ESP32-S3 board.
5. Click Upload!
""".trimIndent())
            }
        }

        return outZip
    }

    /**
     * Exports standalone Arduino C++ header file (.h) containing frame arrays and timing metadata.
     */
    fun exportHeaderFile(context: Context, project: AnimationProject): File {
        val generated = ArduinoCodeGenerator.generateProject(project)
        val cleanName = project.name.replace(Regex("[^a-zA-Z0-9_]"), "_").ifBlank { "lovebot_anim" }
        val displayTag = if (project.config.tech == DisplayTech.OLED_MONO) "ssd1306" else "st7789"
        val outFile = File(context.cacheDir, "${cleanName}_${displayTag}_frames.h")
        if (outFile.exists()) outFile.delete()
        outFile.writeText(generated.framesHeader, Charsets.UTF_8)
        return outFile
    }

    /**
     * Exports LoveBot Animation binary (.lba) with display, pixel format, and per-frame timing metadata.
     */
    fun exportLbaFile(context: Context, project: AnimationProject): File {
        val cleanName = project.name.replace(Regex("[^a-zA-Z0-9_]"), "_").ifBlank { "lovebot_anim" }
        val outFile = File(context.cacheDir, "${cleanName}_${project.config.width}x${project.config.height}.lba")
        if (outFile.exists()) outFile.delete()
        val lbaBytes = LbaEngine.buildStudioLbaBinary(project)
        outFile.writeBytes(lbaBytes)
        return outFile
    }

    /**
     * Exports raw frame bytes sequentially matching the active pixel format (1-bit Monochrome or 16-bit RGB565).
     */
    fun exportRawRgb565Binary(context: Context, project: AnimationProject): File {
        val cleanName = project.name.replace(Regex("[^a-zA-Z0-9_]"), "_").ifBlank { "lovebot_anim" }
        val outFile = File(context.cacheDir, "${cleanName}_${project.config.width}x${project.config.height}.bin")
        if (outFile.exists()) outFile.delete()

        val isMono = project.config.effectivePixelFormat == StudioPixelFormat.MONOCHROME
        FileOutputStream(outFile).use { fos ->
            for (frame in project.frames) {
                val rawBytes = if (isMono) {
                    val bools = LbaEngine.argbPixelsToBoolArray(frame.pixels, project.config.width, project.config.height)
                    OledEngine.oledPixelsToAdafruitBytes(bools, project.config.width, project.config.height)
                } else {
                    Rgb565Engine.pixelsToRgb565ByteArray(
                        frame.pixels,
                        project.config.width,
                        project.config.height
                    )
                }
                fos.write(rawBytes)
            }
        }
        return outFile
    }
}
