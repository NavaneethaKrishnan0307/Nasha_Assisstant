package com.lovebot.connect.studio.engine

import android.content.Context
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.AnimationProject
import com.lovebot.connect.studio.model.DisplayConfig
import com.lovebot.connect.studio.model.PlaybackDirection
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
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
        val config = DisplayConfig(
            driver = cfgObj.optString("driver", "ST7789"),
            displayType = cfgObj.optString("displayType", "TFT IPS"),
            width = width,
            height = height,
            fps = cfgObj.optInt("fps", 10),
            loop = cfgObj.optBoolean("loop", true),
            colorMode = cfgObj.optString("colorMode", "RGB565"),
            playbackDirection = try {
                PlaybackDirection.valueOf(cfgObj.optString("playbackDirection", "FORWARD"))
            } catch (_: Exception) {
                PlaybackDirection.FORWARD
            }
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
     * Creates a ZIP file containing the complete Arduino IDE project ready to extract & flash.
     */
    fun exportArduinoZip(context: Context, project: AnimationProject): File {
        val generated = ArduinoCodeGenerator.generateProject(project)
        val cleanName = project.name.replace(Regex("[^a-zA-Z0-9_]"), "_").ifBlank { "LoveBot_Animation" }
        val outZip = File(context.cacheDir, "${cleanName}_Arduino_Project.zip")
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
            addFile("LoveBot_Receiver.ino", generated.receiverFirmware)
            addFile("README.md", """
# $cleanName - LoveBot ESP32-S3 Animation Project
Target Display: ST7789 TFT IPS (${project.config.width}x${project.config.height})
Color Mode: RGB565
FPS: ${project.config.fps}
Frames: ${project.frames.size}

## How to Compile:
1. Open `$cleanName.ino` in Arduino IDE.
2. Select Board: "ESP32S3 Dev Module".
3. Install `TFT_eSPI` library in Library Manager.
4. Verify your pins in `configuration.h` match your ESP32-S3 board.
5. Click Upload!
""".trimIndent())
        }

        return outZip
    }

    /**
     * Exports raw RGB565 bytes of all frames sequentially.
     */
    fun exportRawRgb565Binary(context: Context, project: AnimationProject): File {
        val cleanName = project.name.replace(Regex("[^a-zA-Z0-9_]"), "_").ifBlank { "lovebot_anim" }
        val outFile = File(context.cacheDir, "${cleanName}_${project.config.width}x${project.config.height}.bin")
        if (outFile.exists()) outFile.delete()

        FileOutputStream(outFile).use { fos ->
            for (frame in project.frames) {
                val rawBytes = Rgb565Engine.pixelsToRgb565ByteArray(
                    frame.pixels,
                    project.config.width,
                    project.config.height
                )
                fos.write(rawBytes)
            }
        }
        return outFile
    }
}
