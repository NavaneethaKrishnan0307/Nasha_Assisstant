package com.lovebot.connect.studio.templates

import android.content.Context
import com.lovebot.connect.DisplayTech
import com.lovebot.connect.studio.facedesigner.FaceTheme
import com.lovebot.connect.studio.facedesigner.PixelMatrixFaceData
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.AnimationProject
import com.lovebot.connect.studio.model.DisplayConfig
import com.lovebot.connect.studio.model.StudioPixelFormat
import java.io.DataInputStream
import java.io.InputStream
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlin.math.*

data class StudioTemplate(
    val id: String,
    val name: String,
    val category: String,
    val icon: String,
    val description: String,
    val frameCount: Int = 8,
    val defaultFps: Int = 10,
    val nativeWidth: Int = 128,
    val nativeHeight: Int = 64,
    val isOled: Boolean = true,
    val tags: List<String> = emptyList(),
    val useNativeDimensions: Boolean = false,
    val framesProvider: ((width: Int, height: Int) -> List<AnimationFrame>)? = null,
    val frameGenerator: (frameIndex: Int, width: Int, height: Int) -> IntArray
) {
    fun matchesCategory(cat: String): Boolean {
        if (cat == "All Templates" || cat == "All") return true
        if (category.equals(cat, ignoreCase = true)) return true
        if (tags.any { it.equals(cat, ignoreCase = true) }) return true
        // Aliases
        if (cat.equals("Shop", ignoreCase = true) && (tags.contains("Ecommerce") || category.equals("Ecommerce", ignoreCase = true))) return true
        if (cat.equals("Loaders", ignoreCase = true) && (tags.contains("Loading Animations") || category.equals("Loading Animations", ignoreCase = true))) return true
        if (cat.equals("Emoji", ignoreCase = true) && (tags.contains("Expressions") || category.equals("Expressions", ignoreCase = true))) return true
        if (cat.equals("Sports", ignoreCase = true) && (tags.contains("Games") || category.equals("Games", ignoreCase = true))) return true
        return false
    }

    fun toProject(
        targetWidth: Int = nativeWidth,
        targetHeight: Int = nativeHeight,
        preferredConfig: DisplayConfig? = null
    ): AnimationProject {
        val frames = framesProvider?.invoke(targetWidth, targetHeight) ?: (0 until frameCount).map { idx ->
            val pixels = frameGenerator(idx, targetWidth, targetHeight)
            AnimationFrame(
                id = UUID.randomUUID().toString(),
                durationMs = 1000 / defaultFps,
                pixels = pixels
            )
        }
        val isOledTarget = preferredConfig?.let { it.tech == DisplayTech.OLED_MONO }
            ?: (isOled && (targetWidth == 128 && targetHeight == 64))
        return AnimationProject(
            id = UUID.randomUUID().toString(),
            name = name,
            category = category,
            config = DisplayConfig(
                driver = if (isOledTarget) "SSD1306" else "ST7789",
                displayType = if (isOledTarget) "OLED 0.96\" ${targetWidth}x${targetHeight}" else "TFT IPS",
                width = targetWidth,
                height = targetHeight,
                fps = defaultFps,
                colorMode = if (isOledTarget) "Monochrome" else (preferredConfig?.colorMode ?: "RGB565"),
                tech = if (isOledTarget) DisplayTech.OLED_MONO else DisplayTech.TFT_COLOR,
                phosphorColor = preferredConfig?.phosphorColor ?: com.lovebot.connect.OledPhosphorColor.CYAN_BLUE,
                pixelFormat = if (isOledTarget) StudioPixelFormat.MONOCHROME else (preferredConfig?.pixelFormat ?: StudioPixelFormat.RGB565),
                monoFgColor = preferredConfig?.monoFgColor ?: 0xFF00E5FF.toInt(),
                monoBgColor = preferredConfig?.monoBgColor ?: 0xFF000000.toInt()
            ),
            frames = frames
        )
    }
}

object TemplateGalleryData {

    val CATEGORIES = listOf(
        "All Templates",
        // The 11 Website Template Topics
        "UI",
        "Web",
        "Social",
        "Media",
        "Weather",
        "Shop",
        "Loaders",
        "Emoji",
        "Gestures",
        "Food",
        "Sports",
        // Additional Animation Studio Categories
        "Robot Faces",
        "Eyes",
        "Expressions",
        "Characters",
        "Loading Animations",
        "Hearts",
        "Icons",
        "Games",
        "Text Animations",
        "Effects",
        "Festivals & Culture",
        "Custom Templates"
    )

    private fun buildFaceExpressionTemplate(
        id: String,
        name: String,
        icon: String,
        description: String,
        tags: List<String>,
        generator: (Int, Int, FaceTheme) -> List<AnimationFrame>
    ): StudioTemplate {
        val nativeW = PixelMatrixFaceData.DEFAULT_CANVAS_WIDTH
        val nativeH = PixelMatrixFaceData.DEFAULT_CANVAS_HEIGHT
        val sampleFrames = generator(nativeW, nativeH, FaceTheme.CYAN_ON_BLACK)

        return StudioTemplate(
            id = id,
            name = name,
            category = "Expressions",
            icon = icon,
            description = description,
            frameCount = sampleFrames.size,
            defaultFps = 10,
            nativeWidth = nativeW,
            nativeHeight = nativeH,
            isOled = false,
            tags = tags,
            useNativeDimensions = true,
            framesProvider = { targetW, targetH ->
                val rawFrames = generator(nativeW, nativeH, FaceTheme.CYAN_ON_BLACK)
                if (targetW == nativeW && targetH == nativeH) {
                    rawFrames
                } else {
                    rawFrames.map { f ->
                        f.copy(
                            id = UUID.randomUUID().toString(),
                            pixels = PixelMatrixFaceData.renderFaceToTarget(
                                facePixels = f.pixels,
                                faceWidth = nativeW,
                                faceHeight = nativeH,
                                targetWidth = targetW,
                                targetHeight = targetH
                            )
                        )
                    }
                }
            },
            frameGenerator = { frameIdx, targetW, targetH ->
                val rawFrames = generator(nativeW, nativeH, FaceTheme.CYAN_ON_BLACK)
                val f = rawFrames[frameIdx.coerceIn(0, rawFrames.size - 1)]
                if (targetW == nativeW && targetH == nativeH) {
                    f.pixels
                } else {
                    PixelMatrixFaceData.renderFaceToTarget(
                        facePixels = f.pixels,
                        faceWidth = nativeW,
                        faceHeight = nativeH,
                        targetWidth = targetW,
                        targetHeight = targetH
                    )
                }
            }
        )
    }

    /**
     * Migrated Face Designer Expressions (all 9 required expressions preserving original artwork, frame order & timing).
     */
    val FACE_EXPRESSION_TEMPLATES: List<StudioTemplate> = listOf(
        buildFaceExpressionTemplate(
            id = "face_blink",
            name = "Blink",
            icon = "👁️",
            description = "Original 5-frame robot eye blink cycle (300/60/80/60/400ms)",
            tags = listOf("Robot Faces", "Eyes", "Expressions", "Emoji")
        ) { w, h, t -> PixelMatrixFaceData.generateBlinkAnimation(w, h, t) },
        buildFaceExpressionTemplate(
            id = "face_look_left",
            name = "Look Left",
            icon = "👀",
            description = "Original robot look-left gaze sequence (250/200/350/250ms)",
            tags = listOf("Robot Faces", "Eyes", "Expressions", "Emoji")
        ) { w, h, t -> PixelMatrixFaceData.generateLookLeftAnimation(w, h, t) },
        buildFaceExpressionTemplate(
            id = "face_look_right",
            name = "Look Right",
            icon = "👀",
            description = "Original robot look-right gaze sequence (250/200/350/250ms)",
            tags = listOf("Robot Faces", "Eyes", "Expressions", "Emoji")
        ) { w, h, t -> PixelMatrixFaceData.generateLookRightAnimation(w, h, t) },
        buildFaceExpressionTemplate(
            id = "face_look_up",
            name = "Look Up",
            icon = "⬆️",
            description = "Original robot look-up gaze sequence (250/350/250ms)",
            tags = listOf("Robot Faces", "Eyes", "Expressions", "Emoji")
        ) { w, h, t -> PixelMatrixFaceData.generateLookUpAnimation(w, h, t) },
        buildFaceExpressionTemplate(
            id = "face_look_down",
            name = "Look Down",
            icon = "⬇️",
            description = "Original robot look-down gaze sequence (250/350/250ms)",
            tags = listOf("Robot Faces", "Eyes", "Expressions", "Emoji")
        ) { w, h, t -> PixelMatrixFaceData.generateLookDownAnimation(w, h, t) },
        buildFaceExpressionTemplate(
            id = "face_happy",
            name = "Happy",
            icon = "😄",
            description = "Original 5-frame happy beaming smile expression",
            tags = listOf("Robot Faces", "Expressions", "Emoji")
        ) { w, h, t -> PixelMatrixFaceData.generateHappyAnimation(w, h, t) },
        buildFaceExpressionTemplate(
            id = "face_sad",
            name = "Sad",
            icon = "😢",
            description = "Original 4-frame sad downward gaze expression",
            tags = listOf("Robot Faces", "Expressions", "Emoji")
        ) { w, h, t -> PixelMatrixFaceData.generateSadAnimation(w, h, t) },
        buildFaceExpressionTemplate(
            id = "face_angry",
            name = "Angry",
            icon = "😡",
            description = "Original 3-frame angry furrowed-brow expression",
            tags = listOf("Robot Faces", "Expressions", "Emoji")
        ) { w, h, t -> PixelMatrixFaceData.generateAngryAnimation(w, h, t) },
        buildFaceExpressionTemplate(
            id = "face_sleeping",
            name = "Sleeping",
            icon = "😴",
            description = "Original 3-frame peaceful sleeping Zzz expression",
            tags = listOf("Robot Faces", "Expressions", "Emoji")
        ) { w, h, t -> PixelMatrixFaceData.generateSleepingAnimation(w, h, t) }
    )

    private var cachedTemplates: List<StudioTemplate>? = null

    fun getTemplates(context: Context? = null): List<StudioTemplate> {
        cachedTemplates?.let { return it }
        val loaded = loadOledTemplates(context)
        val combined = FACE_EXPRESSION_TEMPLATES + loaded + BUILT_IN_FALLBACK
        cachedTemplates = combined
        return combined
    }

    val TEMPLATES: List<StudioTemplate>
        get() = getTemplates(null)

    fun determineTopics(id: String, name: String, desc: String, primaryCat: String): List<String> {
        val text = "$id $name $desc $primaryCat".lowercase()
        val tags = mutableListOf<String>()

        if (Regex("ui|button|check|cross|toggle|switch|slider|battery|signal|wifi|vol|meter|gauge|menu|search|mail|clock|watch|dash|monitor|sys-monitor|hud|terminal|padlock").containsMatchIn(text)) {
            tags.add("UI")
        }
        if (Regex("web|wifi|net|connect|cloud|download|upload|matrix|terminal|cyber|qr|link|code|ip|online|social|network").containsMatchIn(text)) {
            tags.add("Web")
        }
        if (Regex("social|fb|facebook|yt|youtube|insta|instagram|wa|whatsapp|tw|twitter|sp|spotify|ap|apple|gh|github|heart|share|like|chat|badge|avatar|oled-animator").containsMatchIn(text)) {
            tags.add("Social")
        }
        if (Regex("media|audio|music|equalizer|sound|speaker|volume|wave|cassette|radio|play|record|stream|video|tv|noise|spectrum").containsMatchIn(text)) {
            tags.add("Media")
        }
        if (Regex("weather|rain|snow|storm|sun|cloud|wind|lightning|temp|cold|hot|fall|moon|star|planet|astronomy").containsMatchIn(text)) {
            tags.add("Weather")
        }
        if (Regex("shop|store|buy|coin|money|card|gift|box|sweet|mithai|sale|tag|diamond|order|delivery").containsMatchIn(text)) {
            tags.add("Shop")
        }
        if (Regex("load|spin|spinner|progress|bar|ring|hourglass|sand|count|wait|radar|scan|spiral|sync|refresh|pulse|ekg").containsMatchIn(text)) {
            tags.add("Loaders")
        }
        if (Regex("emoji|face|smile|sad|angry|happy|wink|dizzy|crying|laugh|shy|surprised|scared|confused|thinking|tired|love|heart-eyes|star-eyes|ghost|alien|kawaii|worried|furious").containsMatchIn(text)) {
            tags.add("Emoji")
        }
        if (Regex("wave|waving|hand|high-five|hug|pointing|tap|peace|clap|hold|touch|shake|drag").containsMatchIn(text)) {
            tags.add("Gestures")
        }
        if (Regex("food|eat|eating|coffee|tea|drink|ice cream|bamboo|carrot|sweets|mithai|fruit|cake").containsMatchIn(text)) {
            tags.add("Food")
        }
        if (Regex("sport|ball|bounce|jump|bike|bicycle|skateboard|skate|run|race|game|pacman|tetris|pong|dino|target|compass").containsMatchIn(text)) {
            tags.add("Sports")
        }

        if (primaryCat.isNotEmpty()) {
            tags.add(primaryCat)
        }
        return tags
    }

    private fun loadOledTemplates(context: Context?): List<StudioTemplate> {
        var stream: InputStream? = TemplateGalleryData::class.java.getResourceAsStream("/templates/oled_templates.bin.gz")
        if (stream == null) {
            stream = TemplateGalleryData::class.java.classLoader?.getResourceAsStream("templates/oled_templates.bin.gz")
        }
        if (stream == null) {
            stream = Thread.currentThread().contextClassLoader?.getResourceAsStream("templates/oled_templates.bin.gz")
        }
        if (stream == null && context != null) {
            try {
                stream = context.assets.open("templates/oled_templates.bin.gz")
            } catch (_: Exception) {}
        }
        if (stream == null) return emptyList()

        val templates = mutableListOf<StudioTemplate>()
        try {
            stream.use { rawIn ->
                GZIPInputStream(rawIn).use { gz ->
                    DataInputStream(gz).use { dis ->
                        val magic = ByteArray(4)
                        dis.readFully(magic)
                        if (String(magic, Charsets.US_ASCII) != "OTPL") return emptyList()
                        val _version = dis.readUnsignedShort()
                        val count = dis.readUnsignedShort()

                        for (idx in 0 until count) {
                            val id = readUtfString(dis)
                            val name = readUtfString(dis)
                            val category = readUtfString(dis)
                            val icon = readUtfString(dis)
                            val desc = readUtfString(dis)
                            val fps = dis.readUnsignedShort()
                            val frameCount = dis.readUnsignedShort()

                            val rawFrames = Array(frameCount) {
                                val frameBytes = ByteArray(1024)
                                dis.readFully(frameBytes)
                                frameBytes
                            }

                            val tags = determineTopics(id, name, desc, category)

                            templates.add(
                                StudioTemplate(
                                    id = id,
                                    name = name,
                                    category = category,
                                    icon = icon,
                                    description = desc,
                                    frameCount = frameCount,
                                    defaultFps = fps.coerceIn(1, 30),
                                    nativeWidth = 128,
                                    nativeHeight = 64,
                                    isOled = true,
                                    tags = tags
                                ) { fIdx, w, h ->
                                    generateOledFrame(rawFrames, fIdx, w, h)
                                }
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return templates
    }

    private fun readUtfString(dis: DataInputStream): String {
        val len = dis.readUnsignedShort()
        val bytes = ByteArray(len)
        dis.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun generateOledFrame(frames: Array<ByteArray>, frameIndex: Int, targetWidth: Int, targetHeight: Int): IntArray {
        val fIdx = frameIndex.coerceIn(0, frames.size - 1)
        val frameBytes = frames[fIdx]
        val px = IntArray(targetWidth * targetHeight) { 0xFF000000.toInt() }

        if (targetWidth == 128 && targetHeight == 64) {
            for (i in 0 until (128 * 64)) {
                val b = frameBytes[i shr 3].toInt() and 0xFF
                val bit = (b ushr (7 - (i and 7))) and 1
                if (bit == 1) {
                    px[i] = 0xFF00E5FF.toInt()
                }
            }
            return px
        }

        // Maintain aspect ratio and center on arbitrary target (e.g., 240x240, 160x128)
        val scale = minOf(targetWidth.toFloat() / 128f, targetHeight.toFloat() / 64f)
        val renderW = (128f * scale).toInt().coerceAtLeast(1)
        val renderH = (64f * scale).toInt().coerceAtLeast(1)
        val offX = (targetWidth - renderW) / 2
        val offY = (targetHeight - renderH) / 2

        for (ty in 0 until renderH) {
            val sy = (ty * 64) / renderH
            val py = offY + ty
            if (py !in 0 until targetHeight) continue
            val rowOffset = py * targetWidth

            for (tx in 0 until renderW) {
                val sx = (tx * 128) / renderW
                val bitIdx = sy * 128 + sx
                val b = frameBytes[bitIdx shr 3].toInt() and 0xFF
                val bit = (b ushr (7 - (bitIdx and 7))) and 1
                if (bit == 1) {
                    val pxX = offX + tx
                    if (pxX in 0 until targetWidth) {
                        px[rowOffset + pxX] = 0xFF00E5FF.toInt()
                    }
                }
            }
        }
        return px
    }

    val BUILT_IN_FALLBACK: List<StudioTemplate> = listOf(
        // 1. Robot Faces
        StudioTemplate("rf_cyber", "Cyber Visor", "Robot Faces", "🤖", "Futuristic cyberpunk scanning visor", 8, 12, 240, 240, false, listOf("Robot Faces", "UI", "Web")) { f, w, h ->
            val px = IntArray(w * h) { 0xFF0A0714.toInt() }
            val scanY = ((f.toFloat() / 8f) * h).toInt()
            val visorTop = (h * 0.35f).toInt()
            val visorBottom = (h * 0.65f).toInt()
            val visorLeft = (w * 0.15f).toInt()
            val visorRight = (w * 0.85f).toInt()

            for (y in visorTop..visorBottom) {
                for (x in visorLeft..visorRight) {
                    if (y in 0 until h && x in 0 until w) {
                        val isBorder = (y == visorTop || y == visorBottom || x == visorLeft || x == visorRight)
                        val isScan = abs(y - scanY) <= 3
                        px[y * w + x] = when {
                            isBorder -> 0xFF8B5CF6.toInt()
                            isScan -> 0xFF00E5FF.toInt()
                            else -> 0xFF1C1335.toInt()
                        }
                    }
                }
            }
            px
        },

        // 2. Eyes
        StudioTemplate("eyes_blinking", "Anime Blink", "Eyes", "👀", "Smooth anime-style blinking robot eyes", 10, 12, 240, 240, false, listOf("Eyes", "Emoji")) { f, w, h ->
            val px = IntArray(w * h) { 0xFF000000.toInt() }
            val eyeW = (w * 0.28f).toInt()
            val eyeH = (h * 0.50f).toInt()
            val leftX = (w * 0.16f).toInt()
            val rightX = (w * 0.56f).toInt()
            val centerY = h / 2

            val scaleY = when (f) {
                6 -> 0.15f
                7 -> 0.05f
                8 -> 0.5f
                else -> 1.0f
            }
            val curH = (eyeH * scaleY).toInt().coerceAtLeast(4)
            val topY = centerY - curH / 2

            fun drawEye(ox: Int) {
                for (y in 0 until curH) {
                    val py = topY + y
                    if (py !in 0 until h) continue
                    for (x in 0 until eyeW) {
                        val pxX = ox + x
                        if (pxX !in 0 until w) continue
                        val isPupil = (scaleY > 0.4f) && abs(x - eyeW / 2) < eyeW / 4 && abs(y - curH / 2) < curH / 3
                        px[py * w + pxX] = if (isPupil) 0xFF000000.toInt() else 0xFF00E5FF.toInt()
                    }
                }
            }
            drawEye(leftX)
            drawEye(rightX)
            px
        },

        // 3. Expressions
        StudioTemplate("exp_love", "Heart Eyes", "Expressions", "😍", "Romantic pulsing heart eyes", 8, 10, 240, 240, false, listOf("Expressions", "Emoji", "Social")) { f, w, h ->
            val px = IntArray(w * h) { 0xFF100518.toInt() }
            val pulse = 1.0f + 0.15f * sin((f.toFloat() / 8f) * 2f * Math.PI.toFloat())
            val size = (w * 0.18f * pulse).toInt()
            val leftCX = (w * 0.32f).toInt()
            val rightCX = (w * 0.68f).toInt()
            val cy = h / 2

            fun drawHeart(cx: Int) {
                for (y in -size..size) {
                    val py = cy + y
                    if (py !in 0 until h) continue
                    for (x in -size..size) {
                        val pxX = cx + x
                        if (pxX !in 0 until w) continue
                        val nx = x.toFloat() / size
                        val ny = -y.toFloat() / size
                        val equation = (nx * nx + ny * ny - 1f).let { it * it * it } - (nx * nx * ny * ny * ny)
                        if (equation <= 0f) {
                            px[py * w + pxX] = 0xFFFF1493.toInt()
                        }
                    }
                }
            }
            drawHeart(leftCX)
            drawHeart(rightCX)
            px
        },

        // 4. Characters
        StudioTemplate("char_cat", "Cyber Kitty", "Characters", "🐱", "Whimsical cybernetic kitten", 6, 8, 240, 240, false, listOf("Characters", "Food", "Gestures")) { f, w, h ->
            val px = IntArray(w * h) { 0xFF0D0B18.toInt() }
            val cx = w / 2
            val cy = (h * 0.55f).toInt()
            val headR = (min(w, h) * 0.32f).toInt()

            for (y in 0 until h) {
                for (x in 0 until w) {
                    val dx = x - cx
                    val dy = y - cy
                    if (dx * dx + dy * dy <= headR * headR) {
                        val isEye = (abs(dx) in (headR * 0.3f).toInt()..(headR * 0.55f).toInt()) && (dy in -(headR * 0.2f).toInt()..0)
                        px[y * w + x] = if (isEye) 0xFF00FFCC.toInt() else 0xFF2D1E4B.toInt()
                    }
                }
            }
            px
        },

        // 5. Loading Animations
        StudioTemplate("load_radar", "Sonar Radar", "Loading Animations", "📡", "360-degree tactical sonar sweep", 12, 12, 240, 240, false, listOf("Loading Animations", "Loaders", "UI")) { f, w, h ->
            val px = IntArray(w * h) { 0xFF030D08.toInt() }
            val cx = w / 2
            val cy = h / 2
            val maxR = min(w, h) * 0.45f
            val sweepAngle = (f.toFloat() / 12f) * 2f * Math.PI.toFloat()

            for (y in 0 until h) {
                for (x in 0 until w) {
                    val dx = (x - cx).toFloat()
                    val dy = (y - cy).toFloat()
                    val dist = sqrt(dx * dx + dy * dy)
                    if (dist <= maxR) {
                        var angle = atan2(dy, dx)
                        if (angle < 0) angle += (2 * Math.PI.toFloat())
                        var diff = sweepAngle - angle
                        while (diff < 0) diff += (2 * Math.PI.toFloat())
                        while (diff >= 2 * Math.PI.toFloat()) diff -= (2 * Math.PI.toFloat())

                        if (diff < 0.6f) {
                            val alpha = 1f - (diff / 0.6f)
                            val green = (alpha * 255).toInt().coerceIn(0, 255)
                            px[y * w + x] = (0xFF shl 24) or (green shl 8)
                        } else if (abs(dist - maxR) < 2f || abs(dist - maxR * 0.66f) < 1.5f || abs(dist - maxR * 0.33f) < 1.5f) {
                            px[y * w + x] = 0xFF005522.toInt()
                        }
                    }
                }
            }
            px
        },

        // 6. Hearts
        StudioTemplate("hrt_beat", "Neon Pulse Heart", "Hearts", "💓", "Vibrant rhythm heart monitor pulse", 8, 10, 240, 240, false, listOf("Hearts", "Social", "Loaders")) { f, w, h ->
            val px = IntArray(w * h) { 0xFF0A0205.toInt() }
            val scale = when (f) {
                1 -> 1.25f
                2 -> 1.40f
                3 -> 1.15f
                4 -> 1.30f
                else -> 1.0f
            }
            val size = (min(w, h) * 0.32f * scale).toInt()
            val cx = w / 2
            val cy = (h * 0.48f).toInt()

            for (y in -size..size) {
                val py = cy + y
                if (py !in 0 until h) continue
                for (x in -size..size) {
                    val pxX = cx + x
                    if (pxX !in 0 until w) continue
                    val nx = x.toFloat() / size
                    val ny = -y.toFloat() / size
                    val eq = (nx * nx + ny * ny - 1f).let { it * it * it } - (nx * nx * ny * ny * ny)
                    if (eq <= 0f) {
                        val isEdge = eq > -0.15f
                        px[py * w + pxX] = if (isEdge) 0xFFFF0055.toInt() else 0xFF880022.toInt()
                    }
                }
            }
            px
        },

        // 7. Icons
        StudioTemplate("ico_battery", "Power Gauge", "Icons", "🔋", "Cyber battery charging gauge level", 8, 6, 240, 240, false, listOf("Icons", "UI", "Loaders")) { f, w, h ->
            val px = IntArray(w * h) { 0xFF000000.toInt() }
            val bw = (w * 0.65f).toInt()
            val bh = (h * 0.32f).toInt()
            val bx = (w - bw) / 2
            val by = (h - bh) / 2
            val fillRatio = ((f % 8) + 1) / 8f
            val fillW = (bw * fillRatio).toInt()

            for (y in by until (by + bh)) {
                for (x in bx until (bx + bw)) {
                    val isBorder = (x == bx || x == bx + bw - 1 || y == by || y == by + bh - 1)
                    val isFill = (x < bx + fillW)
                    px[y * w + x] = when {
                        isBorder -> 0xFF00FF66.toInt()
                        isFill -> 0xFF00CC44.toInt()
                        else -> 0xFF002211.toInt()
                    }
                }
            }
            px
        },

        // 8. Weather
        StudioTemplate("wth_rain", "Cyber Rain", "Weather", "🌧️", "Electric neon rainfall in night city", 8, 15, 240, 240, false, listOf("Weather", "Media")) { f, w, h ->
            val px = IntArray(w * h) { 0xFF03071E.toInt() }
            for (col in 0 until 12) {
                val dropX = ((col * w / 12) + (f * 7)) % w
                val dropY = ((col * 31 + f * 24) % h)
                for (len in 0 until 14) {
                    val py = (dropY + len) % h
                    if (py in 0 until h && dropX in 0 until w) {
                        px[py * w + dropX] = 0xFF00BFFF.toInt()
                    }
                }
            }
            px
        },

        // 9. Games
        StudioTemplate("game_invader", "Pixel Invader", "Games", "👾", "Retro arcade space invader marching", 4, 6, 240, 240, false, listOf("Games", "Sports")) { f, w, h ->
            val px = IntArray(w * h) { 0xFF000000.toInt() }
            val legSpread = if (f % 2 == 0) 1 else 0
            val size = (min(w, h) * 0.06f).toInt().coerceAtLeast(3)
            val cx = w / 2
            val cy = h / 2

            val sprite = listOf(
                "  #     #  ",
                "   #   #   ",
                "  #######  ",
                " ## ### ## ",
                "###########",
                "# ####### #",
                "# #     # #",
                if (legSpread == 1) "   ## ##   " else "  ##   ##  "
            )

            val startY = cy - (sprite.size * size) / 2
            for ((sy, row) in sprite.withIndex()) {
                val startX = cx - (row.length * size) / 2
                for ((sx, ch) in row.withIndex()) {
                    if (ch == '#') {
                        for (dy in 0 until size) {
                            for (dx in 0 until size) {
                                val py = startY + sy * size + dy
                                val pxx = startX + sx * size + dx
                                if (py in 0 until h && pxx in 0 until w) {
                                    px[py * w + pxx] = 0xFF39FF14.toInt()
                                }
                            }
                        }
                    }
                }
            }
            px
        },

        // 10. Text Animations
        StudioTemplate("txt_love", "LoveBot Type", "Text Animations", "💬", "Dynamic glowing text marquee", 8, 8, 240, 240, false, listOf("Text Animations", "Social")) { f, w, h ->
            val px = IntArray(w * h) { 0xFF140727.toInt() }
            val colors = listOf(0xFFFF007F.toInt(), 0xFF00E5FF.toInt(), 0xFFFFD700.toInt(), 0xFF7B2CBF.toInt())
            val curColor = colors[f % colors.size]

            val barW = (w * 0.7f).toInt()
            val barH = (h * 0.25f).toInt()
            val bx = (w - barW) / 2
            val by = (h - barH) / 2

            for (y in by until (by + barH)) {
                for (x in bx until (bx + barW)) {
                    val border = (x == bx || x == bx + barW - 1 || y == by || y == by + barH - 1)
                    if (border) px[y * w + x] = curColor
                }
            }
            px
        },

        // 11. Effects
        StudioTemplate("fx_portal", "Hyper Warp", "Effects", "🌀", "Hypnotic vortex light tunnels", 12, 15, 240, 240, false, listOf("Effects", "Loaders")) { f, w, h ->
            val px = IntArray(w * h) { 0xFF000000.toInt() }
            val cx = w / 2f
            val cy = h / 2f
            val maxR = min(w, h) * 0.48f

            for (y in 0 until h step 2) {
                for (x in 0 until w step 2) {
                    val dist = sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy))
                    val wave = sin((dist / 12f) - (f * 0.6f))
                    if (wave > 0.4f && dist <= maxR) {
                        val color = if (wave > 0.8f) 0xFF00FFFF.toInt() else 0xFF9900EF.toInt()
                        px[y * w + x] = color
                        if (x + 1 < w) px[y * w + (x + 1)] = color
                        if (y + 1 < h) px[(y + 1) * w + x] = color
                    }
                }
            }
            px
        }
    )
}
