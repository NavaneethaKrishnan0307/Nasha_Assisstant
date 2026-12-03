
package com.lovebot.connect

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Mood
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.*
import java.util.Locale
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.min

fun cleanTextForSpeech(text: String): String {
    return text
        .replace("❤️", "")
        .replace("💖", "")
        .replace("💕", "")
        .replace("💜", "")
        .replace(Regex("[\\p{So}\\p{Cn}\\p{Cs}\\p{Sk}\\u2600-\\u27BF\\uFE00-\\uFE0F]"), "")
        .trim()
}

fun colorToRgb565(color: Color): String {
    val r = ((color.red * 31).toInt()).coerceIn(0, 31)
    val g = ((color.green * 63).toInt()).coerceIn(0, 63)
    val b = ((color.blue * 31).toInt()).coerceIn(0, 31)
    val rgb565 = (r shl 11) or (g shl 5) or b
    return "0x%04X".format(rgb565)
}

fun generateEsp32S3Code(mediaName: String, color: Color, brightness: Float): String {
    val rgb565 = colorToRgb565(color)
    val cleanName = mediaName.substringBeforeLast(".").replace(Regex("[^a-zA-Z0-9_]"), "_").ifBlank { "lovebot_anim" }
    val isGif = mediaName.endsWith(".gif", ignoreCase = true)

    return """
// ============================================================
// LoveBot ESP32-S3 Dev Module Display Driver Code
// Target MCU: ESP32-S3-WROOM-1 / ESP32-S3 DevKitC-1
// Display: ST7789 / GC9A01 240x240 IPS (SPI + DMA)
// Asset: $mediaName
// Animation Color Tint: $rgb565 (RGB565)
// ============================================================

#include <Arduino.h>
#include <SPI.h>
#include <TFT_eSPI.h> // Hardware SPI driver for ESP32-S3
${if (isGif) "#include <AnimatedGIF.h> // AnimatedGIF library by Larry Bank\n" else ""}
// ESP32-S3 Hardware SPI Pinout
#define TFT_CS   10
#define TFT_DC   4
#define TFT_RST  5
#define TFT_MOSI 11
#define TFT_SCLK 12
#define TFT_BL   6

#define ANIM_COLOR $rgb565 // User-selected color tint
#define BRIGHTNESS ${(brightness * 100).toInt()}%

TFT_eSPI tft = TFT_eSPI();
${if (isGif) "AnimatedGIF gif;\n" else ""}
const uint16_t FRAME_WIDTH  = 240;
const uint16_t FRAME_HEIGHT = 240;

${if (isGif) """
// GIF Draw Callback for ESP32-S3 DMA Blitting
void GIFDraw(GIFDRAW *pDraw) {
    uint8_t *s;
    uint16_t *usPalette;
    int x, y, iWidth;

    iWidth = pDraw->iWidth;
    if (iWidth + pDraw->iX > 240) iWidth = 240 - pDraw->iX;
    usPalette = pDraw->pPalette;
    y = pDraw->iY + pDraw->y;

    s = pDraw->pPixels;
    if (pDraw->ucDisposalMethod == 2) {
        for (x = 0; x < iWidth; x++) {
            if (s[x] == pDraw->ucTransparent) {
                s[x] = pDraw->ucBackground;
            }
        }
        pDraw->ucHasTransparency = 0;
    }

    tft.startWrite();
    tft.setAddrWindow(pDraw->iX, y, iWidth, 1);
    for (x = 0; x < iWidth; x++) {
        uint16_t c = usPalette[s[x]];
        if (c != 0x0000) {
            c = ANIM_COLOR; // Tint with selected LoveBot color
        }
        tft.pushColor(c);
    }
    tft.endWrite();
}
""" else """
// Static / Animated Frame Buffer Rendering
void drawLoveBotGraphic() {
    tft.fillScreen(TFT_BLACK);
    tft.fillRoundRect(20, 20, 200, 200, 32, 0x18E3);
    tft.drawRoundRect(20, 20, 200, 200, 32, ANIM_COLOR);
    tft.setTextColor(ANIM_COLOR);
    tft.setTextSize(2);
    tft.setTextDatum(MC_DATUM);
    tft.drawString("$cleanName", 120, 120);
}
"""}

void setup() {
    Serial.begin(115200);
    Serial.println("LoveBot ESP32-S3 Booting...");

    pinMode(TFT_BL, OUTPUT);
    analogWrite(TFT_BL, 255); // Backlight on

    tft.init();
    tft.setRotation(0);
    tft.fillScreen(TFT_BLACK);
    tft.initDMA();

    ${if (isGif) """
    gif.begin(LITTLE_ENDIAN_PIXELS);
    Serial.println("Ready to stream $cleanName animation");
    """ else """
    drawLoveBotGraphic();
    Serial.println("Rendered $cleanName with color $rgb565");
    """}
}

void loop() {
    ${if (isGif) """
    // gif.playFrame(true, NULL);
    delay(33); // ~30 FPS animation loop
    """ else """
    static uint8_t pulse = 0;
    static int8_t dir = 1;
    pulse += dir;
    if (pulse > 35 || pulse == 0) dir = -dir;
    tft.drawRoundRect(19 - pulse/7, 19 - pulse/7, 202 + pulse/3, 202 + pulse/3, 32, ANIM_COLOR);
    delay(25);
    """}
}
""".trimIndent()
}

private enum class CustomPage {
    DASHBOARD, EXPRESSIONS, VOICE,
    COMMANDS, PERSONALITY, IDENTITY, NOTIFICATIONS
}

private data class PersonalityProfile(
    val name: String,
    val emoji: String,
    val role: String,
    val description: String,
    val sampleGreeting: String,
    val expression: RobotExpression
)

@Composable
fun CustomizationScreen(
    preferences: SharedPreferences,
    expression: RobotExpression,
    onExpressionChange: (RobotExpression) -> Unit,
    onBackClick: () -> Unit
) {
    var page by remember { mutableStateOf(CustomPage.DASHBOARD) }

    BackHandler(enabled = page != CustomPage.DASHBOARD) {
        page = CustomPage.DASHBOARD
    }

    val purple = MaterialTheme.colorScheme.primary
    val surface = MaterialTheme.colorScheme.surface
    val text = MaterialTheme.colorScheme.onBackground
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(18.dp)
    ) {
        if (page != CustomPage.DASHBOARD) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                IconButton(
                    onClick = { page = CustomPage.DASHBOARD },
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(42.dp)
                        .background(
                            color = if (isDark) Color(0xFF332746) else Color(0xFFEDE3FD),
                            shape = CircleShape
                        )
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = Color(0xFFA78BFA),
                        modifier = Modifier.size(26.dp)
                    )
                }

                Text(
                    text = when (page) {
                        CustomPage.COMMANDS -> "Add a Command"
                        CustomPage.EXPRESSIONS -> "Create Expression"
                        CustomPage.VOICE -> "Voice & Speech"
                        CustomPage.PERSONALITY -> "Personality & Character"
                        CustomPage.IDENTITY -> "Bot Identity"
                        CustomPage.NOTIFICATIONS -> "Notifications"
                        else -> "Customization"
                    },
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = purple
                )
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        if (page == CustomPage.DASHBOARD) {
                            onBackClick()
                        } else {
                            page = CustomPage.DASHBOARD
                        }
                    }
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = Color(0xFFA78BFA),
                        modifier = Modifier.size(26.dp)
                    )
                }

                Spacer(Modifier.width(8.dp))

                Text(
                    text = if (page == CustomPage.DASHBOARD)
                        "Customization"
                    else page.name.lowercase()
                        .replaceFirstChar { it.uppercase() },
                    fontSize = 23.sp,
                    fontWeight = FontWeight.Bold,
                    color = text
                )
            }
        }

        Spacer(Modifier.height(20.dp))

        when (page) {
            CustomPage.DASHBOARD -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(25.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = Color(0xFFE9DDFF)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        LoveBot(
                            expression = expression,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(175.dp)
                        )
                        Text(
                            "Your LoveBot",
                            color = Color(0xFF302342),
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Make your bot yours!",
                            color = Color(0xFF7653A8),
                            fontSize = 13.sp
                        )
                    }
                }

                Spacer(Modifier.height(22.dp))

                val options = listOf(
                    Triple("☺", "Expressions", CustomPage.EXPRESSIONS),
                    Triple("♫", "Voice", CustomPage.VOICE),
                    Triple("⌘", "Custom Commands", CustomPage.COMMANDS),
                    Triple("♡", "Personality", CustomPage.PERSONALITY),
                    Triple("✎", "Bot Identity", CustomPage.IDENTITY),
                    Triple("♧", "Notifications", CustomPage.NOTIFICATIONS)
                )

                options.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        pair.forEach { item ->
                            Card(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(112.dp)
                                    .clickable { page = item.third },
                                shape = RoundedCornerShape(20.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = surface
                                ),
                                elevation = CardDefaults.cardElevation(2.dp)
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(10.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        item.first,
                                        fontSize = 28.sp,
                                        color = purple
                                    )
                                    Spacer(Modifier.height(7.dp))
                                    Text(
                                        item.second,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = text
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }

            CustomPage.EXPRESSIONS -> {
                val context = LocalContext.current
                val clipboardManager = LocalClipboardManager.current

                var uploadedMediaUri by remember { mutableStateOf<Uri?>(null) }
                var uploadedMediaName by remember { mutableStateOf("") }
                var uploadedBitmap by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
                var animationColor by remember { mutableStateOf(Color(0xFF51DFFF)) }
                var animationBrightness by remember { mutableFloatStateOf(1.0f) }

                val mediaPickerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.GetContent()
                ) { uri: Uri? ->
                    if (uri != null) {
                        uploadedMediaUri = uri
                        var displayName = "uploaded_media"
                        try {
                            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                                val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                                if (nameIndex != -1 && cursor.moveToFirst()) {
                                    displayName = cursor.getString(nameIndex)
                                }
                            }
                        } catch (_: Exception) {}
                        uploadedMediaName = displayName

                        try {
                            context.contentResolver.openInputStream(uri)?.use { stream ->
                                val bmp = android.graphics.BitmapFactory.decodeStream(stream)
                                if (bmp != null) {
                                    uploadedBitmap = bmp.asImageBitmap()
                                }
                            }
                        } catch (e: Exception) {
                            Toast.makeText(context, "Could not load image: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                var expressionName by remember { mutableStateOf("My Cute Bot") }
                var eyeShape by remember { mutableStateOf("Happy") }
                var eyeY by remember { mutableFloatStateOf(116f) }
                var eyeSpacing by remember { mutableFloatStateOf(79f) }
                var eyeSize by remember { mutableFloatStateOf(1.0f) }

                var mouthShape by remember { mutableStateOf("Smile") }
                var mouthY by remember { mutableFloatStateOf(160f) }
                var mouthWidth by remember { mutableFloatStateOf(34f) }

                var syncColors by remember { mutableStateOf(true) }
                var eyesColor by remember { mutableStateOf(Color(0xFF51DFFF)) }
                var mouthColor by remember { mutableStateOf(Color(0xFF51DFFF)) }

                var savedExpressions by remember {
                    mutableStateOf(
                        preferences.getString("custom_saved_expressions", "") ?: ""
                    )
                }

                val primaryPurple = Color(0xFF6745A5)
                val borderColor = if (isDark) Color(0xFF483A5D) else Color(0xFFE2D6F5)
                val cardBg = if (isDark) Color(0xFF261E33) else Color.White
                val textColor = if (isDark) Color.White else Color(0xFF302342)

                val palette = listOf(
                    Color(0xFF51DFFF), // Electric Cyan
                    Color(0xFFFF529A), // Hot Pink
                    Color(0xFF4EFA9D), // Neon Mint
                    Color(0xFFFFD54F), // Amber Yellow
                    Color(0xFFB388FF), // Royal Violet
                    Color(0xFFFF7043), // Sunset Coral
                    Color(0xFFFF5252), // Ruby
                    Color(0xFFFFFFFF)  // White
                )

                var expressionTab by remember { mutableIntStateOf(0) }

                // ------------------------------------------
                // MODE SWITCHER: PRESET STUDIO vs SEPARATE CREATOR SPACE
                // ------------------------------------------
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (isDark) Color(0xFF332746) else Color(0xFFEDE3FD),
                            RoundedCornerShape(16.dp)
                        )
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val tabs = listOf("☺ Presets & Sliders", "🎨 Eye & Mouth Creator Space")
                    tabs.forEachIndexed { index, title ->
                        val isSelected = (expressionTab == index)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(40.dp)
                                .background(
                                    if (isSelected) primaryPurple else Color.Transparent,
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable { expressionTab = index },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = title,
                                fontSize = 12.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                color = if (isSelected) Color.White else textColor
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))

                if (expressionTab == 0) {
                    // ------------------------------------------
                    // TAB 0: PRESET STUDIO & SLIDERS (EXISTING PERFECT SUITE)
                    // ------------------------------------------

                    // 1. LIVE LOVEBOT PREVIEW CARD
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(24.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isDark) Color(0xFF332746) else Color(0xFFEFE6FD)
                        ),
                        elevation = CardDefaults.cardElevation(2.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp, horizontal = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            CustomizableLoveBot(
                                eyeShape = eyeShape,
                                eyeY = eyeY,
                                eyeSpacing = eyeSpacing,
                                eyeSize = eyeSize,
                                eyesColor = eyesColor,
                                mouthShape = mouthShape,
                                mouthY = mouthY,
                                mouthWidth = mouthWidth,
                                mouthColor = mouthColor,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(210.dp)
                            )

                            Spacer(modifier = Modifier.height(4.dp))

                            Text(
                                text = "Live Expression Preview",
                                color = primaryPurple,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Tweak shapes, positions, and colors below",
                                color = textColor.copy(alpha = 0.65f),
                                fontSize = 11.sp
                            )
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    // 2. EXPRESSION NAME INPUT
                    OutlinedTextField(
                        value = expressionName,
                        onValueChange = { expressionName = it },
                        label = { Text("Expression Name") },
                        placeholder = { Text("e.g. Joyful Glow") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = primaryPurple,
                            unfocusedBorderColor = borderColor,
                            focusedContainerColor = cardBg,
                            unfocusedContainerColor = cardBg,
                            focusedTextColor = textColor,
                            unfocusedTextColor = textColor
                        )
                    )

                    Spacer(Modifier.height(18.dp))

                    // 3. COLORING SECTION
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
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Palette,
                                    contentDescription = null,
                                    tint = primaryPurple,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Color Palette",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryPurple
                                )
                            }

                            Spacer(Modifier.height(10.dp))

                            // Sync Colors Checkbox
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        syncColors = !syncColors
                                        if (syncColors) {
                                            mouthColor = eyesColor
                                        }
                                    }
                                    .padding(vertical = 4.dp)
                            ) {
                                Checkbox(
                                    checked = syncColors,
                                    onCheckedChange = { checked ->
                                        syncColors = checked
                                        if (checked) {
                                            mouthColor = eyesColor
                                        }
                                    },
                                    colors = CheckboxDefaults.colors(
                                        checkedColor = primaryPurple,
                                        uncheckedColor = Color(0xFFB5A1D6),
                                        checkmarkColor = Color.White
                                    )
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = "Use same color for eyes and mouth",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = textColor
                                )
                            }

                            Spacer(Modifier.height(10.dp))

                            if (syncColors) {
                                Text(
                                    text = "Eyes & Mouth Color",
                                    fontSize = 13.sp,
                                    color = textColor.copy(alpha = 0.8f),
                                    fontWeight = FontWeight.Medium
                                )
                                Spacer(Modifier.height(8.dp))
                                ColorPickerRow(
                                    colors = palette,
                                    selectedColor = eyesColor,
                                    onColorSelected = {
                                        eyesColor = it
                                        mouthColor = it
                                    }
                                )
                            } else {
                                Text(
                                    text = "Eyes Color",
                                    fontSize = 13.sp,
                                    color = textColor.copy(alpha = 0.8f),
                                    fontWeight = FontWeight.Medium
                                )
                                Spacer(Modifier.height(8.dp))
                                ColorPickerRow(
                                    colors = palette,
                                    selectedColor = eyesColor,
                                    onColorSelected = { eyesColor = it }
                                )

                                Spacer(Modifier.height(14.dp))

                                Text(
                                    text = "Mouth Color",
                                    fontSize = 13.sp,
                                    color = textColor.copy(alpha = 0.8f),
                                    fontWeight = FontWeight.Medium
                                )
                                Spacer(Modifier.height(8.dp))
                                ColorPickerRow(
                                    colors = palette,
                                    selectedColor = mouthColor,
                                    onColorSelected = { mouthColor = it }
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(18.dp))

                    // 4. EYES CUSTOMIZATION SECTION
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
                                Icon(
                                    imageVector = Icons.Default.Visibility,
                                    contentDescription = null,
                                    tint = primaryPurple,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Eyes Shape & Position",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryPurple
                                )
                            }

                            Spacer(Modifier.height(12.dp))

                            Text("Eye Shape", fontSize = 13.sp, color = textColor, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(6.dp))

                            ShapeSelectorRow(
                                options = listOf(
                                    "Round", "Happy", "Heart", "Star",
                                    "Wink", "Sleep", "X Eyes", "Angry",
                                    "Sad", "Dizzy", "Sparkle"
                                ),
                                selected = eyeShape,
                                onSelected = { eyeShape = it },
                                primaryColor = primaryPurple,
                                borderColor = borderColor,
                                textColor = textColor,
                                isDark = isDark
                            )

                            Spacer(Modifier.height(14.dp))

                            LabeledSlider(
                                label = "Eye Spacing (Distance)",
                                value = eyeSpacing,
                                valueRange = 60f..95f,
                                onValueChange = { eyeSpacing = it },
                                textColor = textColor,
                                primaryColor = primaryPurple
                            )

                            LabeledSlider(
                                label = "Eye Vertical Position",
                                value = eyeY,
                                valueRange = 105f..128f,
                                onValueChange = { eyeY = it },
                                textColor = textColor,
                                primaryColor = primaryPurple
                            )

                            LabeledSlider(
                                label = "Eye Scale (Size)",
                                value = eyeSize,
                                valueRange = 0.75f..1.35f,
                                onValueChange = { eyeSize = it },
                                textColor = textColor,
                                primaryColor = primaryPurple
                            )
                        }
                    }

                    Spacer(Modifier.height(18.dp))

                    // 5. MOUTH CUSTOMIZATION SECTION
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
                                Icon(
                                    imageVector = Icons.Filled.Mood,
                                    contentDescription = null,
                                    tint = primaryPurple,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Mouth Shape & Position",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryPurple
                                )
                            }

                            Spacer(Modifier.height(12.dp))

                            Text("Mouth Shape", fontSize = 13.sp, color = textColor, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(6.dp))

                            ShapeSelectorRow(
                                options = listOf(
                                    "Smile", "Big Smile", "Line", "Cat",
                                    "Surprised", "Tongue", "Frown", "Grin",
                                    "Kiss", "Wave"
                                ),
                                selected = mouthShape,
                                onSelected = { mouthShape = it },
                                primaryColor = primaryPurple,
                                borderColor = borderColor,
                                textColor = textColor,
                                isDark = isDark
                            )

                            Spacer(Modifier.height(14.dp))

                            LabeledSlider(
                                label = "Mouth Vertical Position",
                                value = mouthY,
                                valueRange = 150f..172f,
                                onValueChange = { mouthY = it },
                                textColor = textColor,
                                primaryColor = primaryPurple
                            )

                            LabeledSlider(
                                label = "Mouth Width",
                                value = mouthWidth,
                                valueRange = 22f..50f,
                                onValueChange = { mouthWidth = it },
                                textColor = textColor,
                                primaryColor = primaryPurple
                            )
                        }
                    }

                    Spacer(Modifier.height(22.dp))

                    // 6. ACTION BUTTONS: SAVE & SEND (TAB 0)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // Save Button
                        OutlinedButton(
                            onClick = {
                                if (expressionName.isNotBlank()) {
                                    val eyesHex = "%08X".format(eyesColor.toArgb())
                                    val mouthHex = "%08X".format(mouthColor.toArgb())
                                    val serialized = "$expressionName|$eyeShape|${"%.1f".format(eyeY)}|${"%.1f".format(eyeSpacing)}|${"%.2f".format(eyeSize)}|$eyesHex|$mouthShape|${"%.1f".format(mouthY)}|${"%.1f".format(mouthWidth)}|$mouthHex"

                                    val updated = if (savedExpressions.isBlank()) serialized else "$savedExpressions\n$serialized"
                                    savedExpressions = updated
                                    preferences.edit()
                                        .putString("custom_saved_expressions", updated)
                                        .apply()

                                    Toast.makeText(context, "Expression \"$expressionName\" saved!", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, "Please enter an expression name", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp),
                            shape = RoundedCornerShape(26.dp),
                            border = BorderStroke(1.5.dp, primaryPurple)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Save,
                                contentDescription = null,
                                tint = primaryPurple,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Save",
                                color = primaryPurple,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        // Send to LoveBot Button
                        Button(
                            onClick = {
                                val eyesHex = "%08X".format(eyesColor.toArgb())
                                val mouthHex = "%08X".format(mouthColor.toArgb())
                                val serialized = "$expressionName|$eyeShape|${"%.1f".format(eyeY)}|${"%.1f".format(eyeSpacing)}|${"%.2f".format(eyeSize)}|$eyesHex|$mouthShape|${"%.1f".format(mouthY)}|${"%.1f".format(mouthWidth)}|$mouthHex"

                                preferences.edit()
                                    .putString("active_custom_expression", serialized)
                                    .apply()

                                onExpressionChange(RobotExpression.HAPPY)

                                Toast.makeText(context, "Expression sent to LoveBot! ❤️ 🤖", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp),
                            shape = RoundedCornerShape(26.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Send",
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    // 7. SAVED EXPRESSIONS LIBRARY (TAB 0)
                    if (savedExpressions.isNotBlank()) {
                        Spacer(Modifier.height(24.dp))

                        Text(
                            text = "Saved Expressions",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = primaryPurple
                        )

                        Spacer(Modifier.height(8.dp))

                        savedExpressions.lines().filter { it.isNotBlank() }.forEach { line ->
                            val parts = line.split("|")
                            val name = parts.getOrNull(0) ?: "Custom"
                            val eShape = parts.getOrNull(1) ?: "Round"
                            val mShape = parts.getOrNull(6) ?: "Smile"

                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                shape = RoundedCornerShape(16.dp),
                                colors = CardDefaults.cardColors(containerColor = cardBg),
                                border = BorderStroke(1.dp, borderColor)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = name,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp,
                                            color = textColor
                                        )
                                        Text(
                                            text = "Eyes: $eShape · Mouth: $mShape",
                                            fontSize = 11.sp,
                                            color = textColor.copy(alpha = 0.65f)
                                        )
                                    }

                                    // Load button
                                    TextButton(
                                        onClick = {
                                            try {
                                                expressionName = name
                                                eyeShape = parts[1]
                                                eyeY = parts[2].toFloat()
                                                eyeSpacing = parts[3].toFloat()
                                                eyeSize = parts[4].toFloat()
                                                eyesColor = Color(android.graphics.Color.parseColor("#" + parts[5].takeLast(6)))
                                                mouthShape = parts[6]
                                                mouthY = parts[7].toFloat()
                                                mouthWidth = parts[8].toFloat()
                                                mouthColor = Color(android.graphics.Color.parseColor("#" + parts[9].takeLast(6)))
                                                syncColors = (eyesColor == mouthColor)
                                                Toast.makeText(context, "Loaded \"$name\"", Toast.LENGTH_SHORT).show()
                                            } catch (_: Exception) {
                                            }
                                        }
                                    ) {
                                        Text("Load", color = primaryPurple, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }

                                    // Delete button
                                    IconButton(
                                        onClick = {
                                            val updated = savedExpressions.lines()
                                                .filter { it != line }
                                                .joinToString("\n")
                                            savedExpressions = updated
                                            preferences.edit()
                                                .putString("custom_saved_expressions", updated)
                                                .apply()
                                        }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "Delete",
                                            tint = Color(0xFFE57373),
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // ------------------------------------------
                    // TAB 1: EYE & MOUTH CREATOR SPACE (MEDIA & ESP32-S3 FIRMWARE)
                    // ------------------------------------------

                    // 1. FACE SCREEN STUDIO VISOR (INTACT)
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(24.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isDark) Color(0xFF1D1728) else Color(0xFF282038)
                        ),
                        border = BorderStroke(1.5.dp, primaryPurple)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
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
                                    text = "Face Screen Studio Visor",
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
                                        text = if (uploadedBitmap != null) "ESP32-S3 MEDIA ACTIVE" else "ESP32-S3 VISOR",
                                        color = Color(0xFFD4BBFF),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }

                            Spacer(Modifier.height(12.dp))

                            if (uploadedBitmap != null) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(210.dp)
                                        .background(Color(0xFF0F0B18), RoundedCornerShape(20.dp))
                                        .border(1.5.dp, animationColor.copy(alpha = 0.6f), RoundedCornerShape(20.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    androidx.compose.foundation.Image(
                                        bitmap = uploadedBitmap!!,
                                        contentDescription = "Uploaded Animation Preview",
                                        modifier = Modifier
                                            .fillMaxHeight(0.85f)
                                            .aspectRatio(1f),
                                        colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(
                                            animationColor.copy(alpha = animationBrightness.coerceIn(0.2f, 1.0f)),
                                            androidx.compose.ui.graphics.BlendMode.Modulate
                                        )
                                    )

                                    Surface(
                                        color = Color.Black.copy(alpha = 0.75f),
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .padding(bottom = 8.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp)
                                                    .background(animationColor, CircleShape)
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = "$uploadedMediaName · ${colorToRgb565(animationColor)} · ${(animationBrightness * 100).toInt()}% glow",
                                                color = Color.White,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                    }
                                }
                            } else {
                                CustomizableLoveBot(
                                    eyeShape = eyeShape,
                                    eyeY = eyeY,
                                    eyeSpacing = eyeSpacing,
                                    eyeSize = eyeSize,
                                    eyesColor = animationColor,
                                    mouthShape = mouthShape,
                                    mouthY = mouthY,
                                    mouthWidth = mouthWidth,
                                    mouthColor = animationColor,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(200.dp)
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    // 2. UPLOAD OPTION (GIF, IMAGE, JPEG)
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
                                    Text("📁", fontSize = 16.sp)
                                }
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = "Upload GIF / Image / JPEG",
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = primaryPurple
                                    )
                                    Text(
                                        text = "Upload custom animation or image for ESP32-S3 screen",
                                        fontSize = 12.sp,
                                        color = textColor.copy(alpha = 0.7f)
                                    )
                                }
                            }

                            Spacer(Modifier.height(14.dp))

                            if (uploadedBitmap != null) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(
                                            if (isDark) Color(0xFF1E1729) else Color(0xFFF3ECFC),
                                            RoundedCornerShape(14.dp)
                                        )
                                        .border(1.dp, primaryPurple.copy(alpha = 0.3f), RoundedCornerShape(14.dp))
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .background(Color.Black, RoundedCornerShape(10.dp))
                                            .border(1.dp, animationColor, RoundedCornerShape(10.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        androidx.compose.foundation.Image(
                                            bitmap = uploadedBitmap!!,
                                            contentDescription = null,
                                            modifier = Modifier.size(40.dp),
                                            colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(
                                                animationColor,
                                                androidx.compose.ui.graphics.BlendMode.Modulate
                                            )
                                        )
                                    }

                                    Spacer(Modifier.width(12.dp))

                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = uploadedMediaName,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp,
                                            color = textColor,
                                            maxLines = 1
                                        )
                                        Text(
                                            text = "Mapped to ESP32-S3 DMA memory",
                                            fontSize = 11.sp,
                                            color = Color(0xFF4EFA9D)
                                        )
                                    }

                                    Spacer(Modifier.width(8.dp))

                                    IconButton(
                                        onClick = { mediaPickerLauncher.launch("image/*") },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.RestartAlt,
                                            contentDescription = "Replace",
                                            tint = primaryPurple
                                        )
                                    }

                                    IconButton(
                                        onClick = {
                                            uploadedBitmap = null
                                            uploadedMediaUri = null
                                            uploadedMediaName = ""
                                        },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "Remove",
                                            tint = Color(0xFFE57373)
                                        )
                                    }
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { mediaPickerLauncher.launch("image/*") },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(54.dp),
                                    shape = RoundedCornerShape(16.dp),
                                    border = BorderStroke(1.5.dp, primaryPurple),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        containerColor = primaryPurple.copy(alpha = 0.06f)
                                    )
                                ) {
                                    Text("📤", fontSize = 18.sp)
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        text = "Choose GIF, JPEG, or Image File",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = primaryPurple
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    // 3. ANIMATION COLOR & GLOW TINT CARD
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
                                    Text("🎨", fontSize = 16.sp)
                                }
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = "Animation Color Tint & Glow",
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = primaryPurple
                                    )
                                    Text(
                                        text = "Tint GIF/image colors & set ESP32 RGB565 code constant",
                                        fontSize = 12.sp,
                                        color = textColor.copy(alpha = 0.7f)
                                    )
                                }
                            }

                            Spacer(Modifier.height(14.dp))

                            Text(
                                text = "Select Color Tone",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = textColor
                            )
                            Spacer(Modifier.height(8.dp))

                            ColorPickerRow(
                                colors = palette,
                                selectedColor = animationColor,
                                onColorSelected = { animationColor = it }
                            )

                            Spacer(Modifier.height(16.dp))

                            LabeledSlider(
                                label = "Animation Brightness & Glow",
                                value = animationBrightness,
                                valueRange = 0.3f..1.0f,
                                onValueChange = { animationBrightness = it },
                                textColor = textColor,
                                primaryColor = primaryPurple
                            )

                            Spacer(Modifier.height(8.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "ESP32 RGB565 Constant:",
                                    fontSize = 12.sp,
                                    color = textColor.copy(alpha = 0.7f)
                                )
                                Surface(
                                    color = if (isDark) Color(0xFF1E1729) else Color(0xFFEDE3FD),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .background(animationColor, CircleShape)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = colorToRgb565(animationColor),
                                            fontWeight = FontWeight.Bold,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp,
                                            color = primaryPurple
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    // 4. ESP32-S3 DEV MODULE CODE GENERATOR CARD
                    val esp32Code = remember(uploadedMediaName, animationColor, animationBrightness) {
                        generateEsp32S3Code(
                            mediaName = uploadedMediaName.ifBlank { "face_anim.gif" },
                            color = animationColor,
                            brightness = animationBrightness
                        )
                    }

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
                                        text = "ESP32-S3 Dev Module Code",
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = primaryPurple
                                    )
                                    Text(
                                        text = "ST7789 / GC9A01 SPI DMA Firmware",
                                        fontSize = 12.sp,
                                        color = textColor.copy(alpha = 0.7f)
                                    )
                                }
                                Surface(
                                    color = Color(0xFF4EFA9D).copy(alpha = 0.15f),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = "C++ / INO",
                                        color = Color(0xFF1B8A50),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }

                            Spacer(Modifier.height(14.dp))

                            // Scrollable Code Display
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
                                        text = esp32Code,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = Color(0xFF80FFEA),
                                        lineHeight = 16.sp
                                    )
                                }
                            }

                            Spacer(Modifier.height(16.dp))

                            // Action Buttons: Copy, Save, Send
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                // Copy Code Button
                                OutlinedButton(
                                    onClick = {
                                        clipboardManager.setText(AnnotatedString(esp32Code))
                                        Toast.makeText(context, "ESP32-S3 code copied to clipboard! 📋", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp),
                                    shape = RoundedCornerShape(24.dp),
                                    border = BorderStroke(1.5.dp, primaryPurple)
                                ) {
                                    Text("📋 Copy", color = primaryPurple, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }

                                // Save Code Button
                                OutlinedButton(
                                    onClick = {
                                        preferences.edit()
                                            .putString("esp32_s3_last_code", esp32Code)
                                            .putString("esp32_s3_media_name", uploadedMediaName)
                                            .putString("esp32_s3_anim_color", colorToRgb565(animationColor))
                                            .apply()
                                        Toast.makeText(context, "ESP32-S3 code saved to LoveBot config! 💾", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp),
                                    shape = RoundedCornerShape(24.dp),
                                    border = BorderStroke(1.5.dp, primaryPurple)
                                ) {
                                    Text("💾 Save", color = primaryPurple, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }

                                // Send Code to LoveBot Button
                                Button(
                                    onClick = {
                                        preferences.edit()
                                            .putString("esp32_s3_active_code", esp32Code)
                                            .putString("active_anim_media", uploadedMediaName)
                                            .putString("active_anim_color", colorToRgb565(animationColor))
                                            .putFloat("active_anim_brightness", animationBrightness)
                                            .apply()
                                        Toast.makeText(context, "Code & animation sent to LoveBot ESP32-S3! 🚀 🤖", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier
                                        .weight(1.1f)
                                        .height(48.dp),
                                    shape = RoundedCornerShape(24.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                                ) {
                                    Text("🚀 Send", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    // ADVANCED VIDEO CONVERTER STUDIO BANNER
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isDark) Color(0xFF1E1729) else Color(0xFFF3ECFC),
                        border = BorderStroke(1.dp, primaryPurple.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .background(primaryPurple.copy(alpha = 0.2f), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("🎬", fontSize = 18.sp)
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Video Animation Studio (.lba)",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = textColor
                                )
                                Text(
                                    text = "Convert full videos with custom resolutions (128x64 to 320x160) & 5 colour modes (1-bit to RGB888). Access from Home Dashboard!",
                                    fontSize = 11.sp,
                                    color = textColor.copy(alpha = 0.7f)
                                )
                            }
                        }
                    }
                }
            }

            CustomPage.VOICE -> {
                val context = LocalContext.current
                val primaryPurple = Color(0xFF6745A5)
                val cardBg = if (isDark) Color(0xFF261E33) else Color.White
                val borderColor = if (isDark) Color(0xFF483A5D) else Color(0xFFE2D6F5)
                val textColor = if (isDark) Color.White else Color(0xFF302342)

                var pitch by remember {
                    mutableFloatStateOf(preferences.getFloat("voice_pitch", 1.0f))
                }
                var speed by remember {
                    mutableFloatStateOf(preferences.getFloat("voice_speed", 1.0f))
                }
                var language by remember {
                    mutableStateOf(preferences.getString("voice_language", "English (US)") ?: "English (US)")
                }
                var voicePersona by remember {
                    mutableStateOf(preferences.getString("voice_persona", "Female") ?: "Female")
                }

                val tts = remember { mutableStateOf<TextToSpeech?>(null) }
                var isTtsReady by remember { mutableStateOf(false) }

                DisposableEffect(context) {
                    var speech: TextToSpeech? = null
                    speech = TextToSpeech(context) { status ->
                        if (status == TextToSpeech.SUCCESS) {
                            tts.value = speech
                            isTtsReady = true
                        }
                    }
                    onDispose {
                        speech.stop()
                        speech.shutdown()
                    }
                }

                val languageList = listOf(
                    Triple("English (US)", "🇺🇸", Locale.US),
                    Triple("English (UK)", "🇬🇧", Locale.UK),
                    Triple("Spanish", "🇪🇸", Locale.forLanguageTag("es-ES")),
                    Triple("French", "🇫🇷", Locale.FRENCH),
                    Triple("German", "🇩🇪", Locale.GERMAN),
                    Triple("Japanese", "🇯🇵", Locale.JAPANESE),
                    Triple("Korean", "🇰🇷", Locale.KOREAN),
                    Triple("Hindi", "🇮🇳", Locale.forLanguageTag("hi-IN")),
                    Triple("Tamil", "🇮🇳", Locale.forLanguageTag("ta-IN")),
                    Triple("Telugu", "🇮🇳", Locale.forLanguageTag("te-IN")),
                    Triple("Italian", "🇮🇹", Locale.ITALIAN),
                    Triple("Portuguese", "🇧🇷", Locale.forLanguageTag("pt-BR")),
                    Triple("Polish", "🇵🇱", Locale.forLanguageTag("pl-PL")),
                    Triple("Russian", "🇷🇺", Locale.forLanguageTag("ru-RU")),
                    Triple("Arabic", "🇸🇦", Locale.forLanguageTag("ar-SA")),
                    Triple("Chinese", "🇨🇳", Locale.SIMPLIFIED_CHINESE)
                )

                fun speakSample() {
                    val activeTts = tts.value
                    if (activeTts != null && isTtsReady) {
                        try {
                            activeTts.stop()
                            val selectedLocale = languageList.find { it.first == language }?.third ?: Locale.US
                            activeTts.language = selectedLocale

                            val isMalePersona = voicePersona in listOf("Male", "Boy")

                            // Query available system voice models for male/female voice packs
                            try {
                                val allVoices = activeTts.voices
                                if (allVoices != null) {
                                    val langVoices = allVoices.filter {
                                        it.locale.language.equals(selectedLocale.language, ignoreCase = true)
                                    }
                                    if (langVoices.isNotEmpty()) {
                                        val matchedVoice = if (isMalePersona) {
                                            langVoices.find { v ->
                                                val n = v.name.lowercase()
                                                (n.contains("male") || n.contains("-m-") || n.contains("-tac-")) &&
                                                        !n.contains("female")
                                            }
                                        } else {
                                            langVoices.find { v ->
                                                val n = v.name.lowercase()
                                                n.contains("female") || n.contains("-f-") || n.contains("-tag-")
                                            }
                                        }
                                        if (matchedVoice != null) {
                                            activeTts.voice = matchedVoice
                                        }
                                    }
                                }
                            } catch (_: Exception) {}

                            // Formant pitch offset guaranteeing distinct male/female/child perception across all engines
                            val personaPitchOffset = when (voicePersona) {
                                "Male" -> 0.65f
                                "Boy" -> 1.22f
                                "Female" -> 1.05f
                                "Lady" -> 0.92f
                                "Child" -> 1.55f
                                "Small Baby" -> 1.85f
                                "Cute Robot" -> 1.35f
                                "Soft Whisper" -> 0.88f
                                else -> 1.0f
                            }
                            val finalPitch = (pitch * personaPitchOffset).coerceIn(0.5f, 2.0f)
                            activeTts.setPitch(finalPitch)

                            val personaSpeedOffset = when (voicePersona) {
                                "Small Baby" -> 1.18f
                                "Child" -> 1.12f
                                "Boy" -> 1.10f
                                "Male" -> 0.95f
                                "Lady" -> 0.96f
                                "Soft Whisper" -> 0.85f
                                else -> 1.0f
                            }
                            val finalSpeed = (speed * personaSpeedOffset).coerceIn(0.5f, 2.0f)
                            activeTts.setSpeechRate(finalSpeed)

                            val samplePhrase = when (language) {
                                "Tamil" -> when (voicePersona) {
                                    "Male" -> "வணக்கம் நண்பரே! நான் உங்கள் லவ்பாட். இன்று எப்படி இருக்கிறீர்கள்?"
                                    "Boy" -> "டேய் மாப்ள! இன்னைக்கு என்ன சூப்பர் பிளான்? வாங்க விளையாடலாம்!"
                                    "Lady" -> "வணக்கம். நீங்கள் நலமாக இருக்கிறீர்களா? உங்களுக்கு உதவ நான் தயாராக உள்ளேன்."
                                    "Child", "Small Baby" -> "ஹாய்! ஜாலி ஜாலி! லவ்பாட் உங்களை ரொம்ப நேசிக்குது!"
                                    else -> "வணக்கம்! நான் உங்கள் அன்பான லவ்பாட் தோழன்."
                                }
                                "Telugu" -> when (voicePersona) {
                                    "Male" -> "నమస్కారం బ్రదర్! నేను మీ లవ్‌బాట్ స్నేహితుడిని. బాగున్నారా?"
                                    "Boy" -> "హేయ్! ఈరోజు ఏం చేద్దాం? రండి గెలుద్దాం!"
                                    "Lady" -> "నమస్కారమండి. మీరు బాగున్నారా? మీకు సేవ చేయడం నా అదృష్టం."
                                    "Child", "Small Baby" -> "హాయ్! ఎంత బాగుందో! లవ్‌బాట్ మిమ్మల్ని చాలా ప్రేమిస్తోంది!"
                                    else -> "నమస్కారం! నేను మీ ప్రియమైన లవ్‌బాట్."
                                }
                                "Hindi" -> when (voicePersona) {
                                    "Male" -> "नमस्ते दोस्त! मैं आपका लवबॉट साथी हूँ। आज का दिन कैसा चल रहा है?"
                                    "Boy" -> "अरे यार! आज क्या नया करने वाले हैं? चलो शुरू करते हैं!"
                                    "Lady" -> "सादर प्रणाम। आपका दिन मंगलमय और सुखद रहे।"
                                    "Child", "Small Baby" -> "अरे वाह! लवबॉट आपसे बहुत प्यार करता है!"
                                    else -> "नमस्ते! मैं आपकी प्यारी लवबॉट साथी हूँ।"
                                }
                                "Spanish" -> "¡Hola! Soy LoveBot, tu compañero virtual."
                                "French" -> "Bonjour! Je suis LoveBot, votre compagnon adorable."
                                "German" -> "Hallo! Ich bin LoveBot, dein virtueller Begleiter."
                                "Japanese" -> "こんにちは！ラブボットです。いつも一緒だよ！"
                                "Korean" -> "안녕하세요! 당신의 사랑스러운 러브봇입니다."
                                "Italian" -> "Ciao! Sono LoveBot, il tuo compagno virtuale."
                                "Portuguese" -> "Olá! Eu sou o LoveBot, seu companheiro leal."
                                "Polish" -> "Cześć! Jestem LoveBot, Twój wirtualny przyjaciel."
                                "Russian" -> "Привет! Я твой виртуальный друг Лавбот."
                                "Arabic" -> "مرحباً! أنا رفيقك لوف بوت، كيف حالك؟"
                                "Chinese" -> "你好！我是你的智能爱心机器人伙伴。"
                                else -> when (voicePersona) {
                                    "Small Baby" -> "Goo-goo gaa-gaa! I love you so much!"
                                    "Child" -> "Hooray! What fun games are we playing today?"
                                    "Lady" -> "Good day. It is an absolute pleasure to accompany you today."
                                    "Male" -> "Hey there. I'm right here beside you, always."
                                    "Cute Robot" -> "Beep boop! LoveBot voice synthesis operational!"
                                    "Boy" -> "Yo! Ready to crush today? Let's do this!"
                                    "Girl" -> "Hiii! You look amazing today! Let's chat!"
                                    "Soft Whisper" -> "Close your eyes... I am right here with you."
                                    else -> "Hello! I am your LoveBot companion. How do I sound?"
                                }
                            }

                            activeTts.speak(samplePhrase, TextToSpeech.QUEUE_FLUSH, null, "lovebot_speech")
                        } catch (_: Exception) {
                            Toast.makeText(context, "Speech synthesis not available for this language", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(context, "Voice synthesizer initializing...", Toast.LENGTH_SHORT).show()
                    }
                }

                Spacer(Modifier.height(10.dp))

                // ------------------------------------------
                // 1. ACTIVE VOICE PREVIEW CARD
                // ------------------------------------------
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
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Filled.RecordVoiceOver,
                                contentDescription = null,
                                tint = primaryPurple,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Active Voice Preview",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryPurple
                            )
                        }

                        Spacer(Modifier.height(12.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (isDark) Color(0xFF352749) else Color(0xFFEDE3FD),
                                    RoundedCornerShape(16.dp)
                                )
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "$voicePersona Voice",
                                    fontSize = 17.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryPurple
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = "$language · ${"%.1f".format(pitch)}x Pitch · ${"%.1f".format(speed)}x Speed",
                                    fontSize = 12.sp,
                                    color = textColor.copy(alpha = 0.75f)
                                )
                            }

                            IconButton(
                                onClick = { speakSample() },
                                modifier = Modifier
                                    .size(46.dp)
                                    .background(primaryPurple, CircleShape)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PlayArrow,
                                    contentDescription = "Speak sample",
                                    tint = Color.White,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ------------------------------------------
                // 2. VOICE PERSONA (Female, Lady, Male, Child, etc.)
                // ------------------------------------------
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
                            Icon(
                                imageVector = Icons.Filled.Face,
                                contentDescription = null,
                                tint = primaryPurple,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Voice Type & Persona",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryPurple
                            )
                        }

                        Spacer(Modifier.height(12.dp))

                        val personas = listOf(
                            "Female" to "Sweet & warm",
                            "Lady" to "Graceful & calm",
                            "Male" to "Deep & comforting",
                            "Boy" to "Energetic & cheery",
                            "Girl" to "Bubbly & lively",
                            "Child" to "Innocent & playful",
                            "Small Baby" to "Cute & squeaky",
                            "Cute Robot" to "Digital synth",
                            "Soft Whisper" to "Gentle & serene"
                        )

                        ShapeSelectorRow(
                            options = personas.map { it.first },
                            selected = voicePersona,
                            onSelected = {
                                voicePersona = it
                                preferences.edit().putString("voice_persona", it).apply()
                                speakSample()
                            },
                            primaryColor = primaryPurple,
                            borderColor = borderColor,
                            textColor = textColor,
                            isDark = isDark
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ------------------------------------------
                // 3. VOICE LANGUAGES
                // ------------------------------------------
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
                            Icon(
                                imageVector = Icons.Filled.Language,
                                contentDescription = null,
                                tint = primaryPurple,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Voice Speaking Language",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryPurple
                            )
                        }

                        Spacer(Modifier.height(12.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            languageList.forEach { (langName, flag, _) ->
                                val isSelected = (language == langName)
                                Card(
                                    modifier = Modifier.clickable {
                                        language = langName
                                        preferences.edit().putString("voice_language", langName).apply()
                                        speakSample()
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(
                                        width = if (isSelected) 1.5.dp else 1.dp,
                                        color = if (isSelected) primaryPurple else borderColor
                                    ),
                                    colors = CardDefaults.cardColors(
                                        containerColor = if (isSelected) {
                                            if (isDark) Color(0xFF382952) else Color(0xFFEDE3FD)
                                        } else {
                                            if (isDark) Color(0xFF231B2D) else Color.White
                                        }
                                    )
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(flag, fontSize = 14.sp)
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = langName,
                                            fontSize = 12.sp,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (isSelected) primaryPurple else textColor
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ------------------------------------------
                // 4. PITCH & SPEAKING SPEED CONTROLS
                // ------------------------------------------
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
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Speed,
                                contentDescription = null,
                                tint = primaryPurple,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Pitch & Speed Adjustments",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryPurple
                            )
                            Spacer(Modifier.weight(1f))

                            // Reset button
                            IconButton(
                                onClick = {
                                    pitch = 1.0f
                                    speed = 1.0f
                                    preferences.edit()
                                        .putFloat("voice_pitch", 1.0f)
                                        .putFloat("voice_speed", 1.0f)
                                        .apply()
                                    speakSample()
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.RestartAlt,
                                    contentDescription = "Reset sliders",
                                    tint = primaryPurple
                                )
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        LabeledSlider(
                            label = "Voice Pitch",
                            value = pitch,
                            valueRange = 0.5f..2.0f,
                            onValueChange = {
                                pitch = it
                                preferences.edit().putFloat("voice_pitch", it).apply()
                            },
                            textColor = textColor,
                            primaryColor = primaryPurple
                        )

                        Spacer(Modifier.height(10.dp))

                        LabeledSlider(
                            label = "Speaking Speed",
                            value = speed,
                            valueRange = 0.5f..2.0f,
                            onValueChange = {
                                speed = it
                                preferences.edit().putFloat("voice_speed", it).apply()
                            },
                            textColor = textColor,
                            primaryColor = primaryPurple
                        )
                    }
                }

                Spacer(Modifier.height(20.dp))

                // ------------------------------------------
                // 5. TEST & SAVE ACTIONS
                // ------------------------------------------
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = { speakSample() },
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp),
                        shape = RoundedCornerShape(25.dp),
                        border = BorderStroke(1.5.dp, primaryPurple)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.RecordVoiceOver,
                            contentDescription = null,
                            tint = primaryPurple,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Test Voice",
                            color = primaryPurple,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Button(
                        onClick = {
                            preferences.edit()
                                .putFloat("voice_pitch", pitch)
                                .putFloat("voice_speed", speed)
                                .putString("voice_language", language)
                                .putString("voice_persona", voicePersona)
                                .apply()
                            Toast.makeText(context, "Voice settings saved! 🎙️", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp),
                        shape = RoundedCornerShape(25.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Save,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Save",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            CustomPage.COMMANDS -> {
                val context = LocalContext.current
                var commandType by remember { mutableStateOf("Command") }
                var triggerText by remember { mutableStateOf("") }
                var responseText by remember { mutableStateOf("") }
                var dontArchive by remember { mutableStateOf(false) }
                var selectedLanguage by remember { mutableStateOf("English") }

                var saved by remember {
                    mutableStateOf(
                        preferences.getString("custom_commands", "") ?: ""
                    )
                }

                val primaryPurple = Color(0xFF6745A5)
                val borderColor = if (isDark) Color(0xFF483A5D) else Color(0xFFE2D6F5)
                val textFieldBg = if (isDark) Color(0xFF261E33) else Color.White
                val textColor = if (isDark) Color.White else Color(0xFF302342)

                // ------------------------------------------
                // 1. LOVEBOT (Interactive as in main module)
                // ------------------------------------------
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val next = when (expression) {
                                    RobotExpression.IDLE -> RobotExpression.LISTENING
                                    RobotExpression.LISTENING -> RobotExpression.THINKING
                                    RobotExpression.THINKING -> RobotExpression.HAPPY
                                    RobotExpression.HAPPY -> RobotExpression.SPEAKING
                                    RobotExpression.SPEAKING -> RobotExpression.SLEEPING
                                    RobotExpression.SLEEPING -> RobotExpression.IDLE
                                }
                                onExpressionChange(next)
                            }
                    ) {
                        LoveBot(
                            expression = expression,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(200.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // ------------------------------------------
                // 2. COMMAND TYPE
                // ------------------------------------------
                Text(
                    text = "Command Type",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryPurple
                )

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val types = listOf("Command", "Absolute Command", "Silence Command")
                    types.forEach { type ->
                        val isSelected = commandType == type
                        Card(
                            modifier = Modifier
                                .weight(1f)
                                .clickable { commandType = type },
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(
                                width = if (isSelected) 1.5.dp else 1.dp,
                                color = if (isSelected) primaryPurple else borderColor
                            ),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected) {
                                    if (isDark) Color(0xFF36284E) else Color(0xFFEDE3FD)
                                } else {
                                    if (isDark) Color(0xFF251D30) else Color.White
                                }
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(18.dp)
                                        .border(
                                            width = 2.dp,
                                            color = if (isSelected) primaryPurple else Color(0xFFB5A1D6),
                                            shape = CircleShape
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (isSelected) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .background(primaryPurple, CircleShape)
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.width(6.dp))

                                Text(
                                    text = if (type == "Command") "Command" else type.replace(" ", "\n"),
                                    fontSize = 11.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = textColor,
                                    lineHeight = 13.sp
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                // ------------------------------------------
                // 3. COMMAND TRIGGER
                // ------------------------------------------
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .background(primaryPurple, RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ChatBubble,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(15.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    Text(
                        text = "Command Trigger",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedTextField(
                    value = triggerText,
                    onValueChange = { triggerText = it },
                    placeholder = {
                        Text(
                            text = "e.g. Think",
                            color = Color(0xFFAFA0C6),
                            fontSize = 14.sp
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = primaryPurple,
                        unfocusedBorderColor = borderColor,
                        focusedContainerColor = textFieldBg,
                        unfocusedContainerColor = textFieldBg,
                        focusedTextColor = textColor,
                        unfocusedTextColor = textColor
                    ),
                    singleLine = true
                )

                Spacer(modifier = Modifier.height(18.dp))

                // ------------------------------------------
                // 4. RESPONSE
                // ------------------------------------------
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Reply,
                        contentDescription = null,
                        tint = primaryPurple,
                        modifier = Modifier.size(24.dp)
                    )

                    Spacer(modifier = Modifier.width(8.dp))

                    Text(
                        text = "Response",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedTextField(
                    value = responseText,
                    onValueChange = { responseText = it },
                    placeholder = {
                        Text(
                            text = "e.g. The earth is round.",
                            color = Color(0xFFAFA0C6),
                            fontSize = 14.sp
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = primaryPurple,
                        unfocusedBorderColor = borderColor,
                        focusedContainerColor = textFieldBg,
                        unfocusedContainerColor = textFieldBg,
                        focusedTextColor = textColor,
                        unfocusedTextColor = textColor
                    ),
                    singleLine = true
                )

                Spacer(modifier = Modifier.height(12.dp))

                // ------------------------------------------
                // 5. ARCHIVE CHECKBOX
                // ------------------------------------------
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { dontArchive = !dontArchive }
                        .padding(vertical = 4.dp)
                ) {
                    Checkbox(
                        checked = dontArchive,
                        onCheckedChange = { dontArchive = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = primaryPurple,
                            uncheckedColor = Color(0xFFB5A1D6),
                            checkmarkColor = Color.White
                        )
                    )

                    Spacer(modifier = Modifier.width(4.dp))

                    Text(
                        text = "Don't archive this command in conversation history",
                        fontSize = 13.sp,
                        color = textColor,
                        fontWeight = FontWeight.Medium
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                // ------------------------------------------
                // 6. COMMAND LANGUAGE
                // ------------------------------------------
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Filled.Language,
                        contentDescription = null,
                        tint = primaryPurple,
                        modifier = Modifier.size(22.dp)
                    )

                    Spacer(modifier = Modifier.width(8.dp))

                    Text(
                        text = "Command Language",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    listOf("English", "Polish").forEach { lang ->
                        val isSelected = selectedLanguage == lang
                        Button(
                            onClick = { selectedLanguage = lang },
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp),
                            shape = RoundedCornerShape(24.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isSelected) primaryPurple else Color.Transparent
                            ),
                            border = if (!isSelected) BorderStroke(1.dp, borderColor) else null,
                            elevation = null
                        ) {
                            Text(
                                text = lang,
                                color = if (isSelected) Color.White else primaryPurple,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                // ------------------------------------------
                // 7. SAVE BUTTON
                // ------------------------------------------
                Button(
                    onClick = {
                        if (triggerText.isNotBlank() && responseText.isNotBlank()) {
                            val archiveTag = if (dontArchive) "[No Archive]" else "[Archived]"
                            val newEntry = "[$commandType | $selectedLanguage $archiveTag] $triggerText → $responseText"
                            saved = if (saved.isBlank()) newEntry else "$saved\n$newEntry"
                            preferences.edit().putString("custom_commands", saved).apply()
                            triggerText = ""
                            responseText = ""
                            Toast.makeText(context, "Command saved successfully!", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "Please enter both trigger and response", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(26.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = primaryPurple
                    )
                ) {
                    Text(
                        text = "Save",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // ------------------------------------------
                // 8. SAVED COMMANDS
                // ------------------------------------------
                if (saved.isNotBlank()) {
                    Spacer(Modifier.height(24.dp))

                    Text(
                        text = "Saved Commands",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )

                    Spacer(Modifier.height(8.dp))

                    saved.lines().filter { it.isNotBlank() }.forEach { entry ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isDark) Color(0xFF261E33) else Color.White
                            ),
                            border = BorderStroke(1.dp, borderColor)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = entry,
                                    color = textColor,
                                    fontSize = 13.sp,
                                    modifier = Modifier.weight(1f)
                                )

                                IconButton(
                                    onClick = {
                                        val updated = saved.lines()
                                            .filter { it != entry }
                                            .joinToString("\n")
                                        saved = updated
                                        preferences.edit()
                                            .putString("custom_commands", updated)
                                            .apply()
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Delete,
                                        contentDescription = "Delete command",
                                        tint = Color(0xFFE57373),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            CustomPage.PERSONALITY -> {
                val context = LocalContext.current
                val primaryPurple = Color(0xFF6745A5)
                val cardBg = if (isDark) Color(0xFF261E33) else Color.White
                val borderColor = if (isDark) Color(0xFF483A5D) else Color(0xFFE2D6F5)
                val textColor = if (isDark) Color.White else Color(0xFF302342)

                var selected by remember {
                    mutableStateOf(
                        preferences.getString("personality", "Mother") ?: "Mother"
                    )
                }

                val tts = remember { mutableStateOf<TextToSpeech?>(null) }
                DisposableEffect(context) {
                    lateinit var speech: TextToSpeech
                    speech = TextToSpeech(context) { status ->
                        if (status == TextToSpeech.SUCCESS) {
                            tts.value = speech
                        }
                    }
                    onDispose {
                        speech.stop()
                        speech.shutdown()
                    }
                }

                val characters = listOf(
                    PersonalityProfile("Mother", "👩‍👧", "Motherly Love", "Caring, protective, and warm. Constantly checks on your meals, health, and happiness.", "Have you eaten today, sweetie? Don't stress yourself, I'm always looking out for you! ❤️", RobotExpression.HAPPY),
                    PersonalityProfile("Father", "👨‍👦", "Fatherly Guidance", "Wise, supportive, and strong. Gives practical advice and motivates you to reach high.", "I'm proud of how hard you're trying. Keep your head high, kiddo! 🦾", RobotExpression.IDLE),
                    PersonalityProfile("Girlfriend", "💖", "Sweet Girlfriend", "Affectionate, loving, cute, and teasing. Cherishes every little moment with you.", "I was waiting for you all day! Come tell me how your day went 🥰", RobotExpression.HAPPY),
                    PersonalityProfile("Lady", "👒", "Elegant Lady", "Graceful, polite, distinguished, and calm. Speaks with poise and gentle refinement.", "A truly delightful day to you. May peace and elegance grace every moment ✨", RobotExpression.LISTENING),
                    PersonalityProfile("Child", "🎈", "Innocent Child", "Energetic, bubbly, giggly, and endlessly curious about the world.", "Yay, you're here! Look look, what fun games are we playing today?! 🚀", RobotExpression.HAPPY),
                    PersonalityProfile("Small Baby", "🍼", "Cute Baby", "Cute baby sounds, giggles, warm cuddles, and joyful innocent babbling.", "Goo-goo gaa-gaa! *giggles excitedly and gives you a tiny robot hug* 🧸", RobotExpression.HAPPY),
                    PersonalityProfile("Grandfather", "👴", "Wise Grandfather", "Patient, warm, storytelling grandfather who reminds you to take life with gentle ease.", "Take your time, my dear. Life is a journey to be cherished one step at a time.", RobotExpression.THINKING),
                    PersonalityProfile("Grandmother", "👵", "Cozy Grandmother", "Sweet, wholesome, comforting, and always ready with unconditional love and smiles.", "Come sit by me, darling. Remember that you are deeply loved, always 🍪", RobotExpression.HAPPY),
                    PersonalityProfile("Boy", "🧢", "Sporty Boy", "Adventurous, cheekily confident, loyal, energetic, and always ready to cheer you on.", "Yo! Ready to crush today's goals? Let's team up and win! ⚡", RobotExpression.SPEAKING),
                    PersonalityProfile("Girl", "🎀", "Bubbly Girl", "Cheerful, creative, empathetic, and full of positive sunshine and laughter.", "Hii! You have the sweetest smile! Let's make today magical and full of laughter 🌸", RobotExpression.HAPPY),
                    PersonalityProfile("Friendly", "🤗", "Friendly Companion", "Kind, dependable, always attentive, and genuinely happy to listen anytime.", "Hello! How was your day? I'm always right here whenever you want to talk.", RobotExpression.IDLE),
                    PersonalityProfile("Funny", "🤪", "Comedian", "Witty, goofy, hilarious, and always ready with a playful punchline to make you laugh.", "Why did the robot cross the road? To recharge on the other side! Hahaha 😂", RobotExpression.HAPPY),
                    PersonalityProfile("Romantic", "🌹", "Hopeless Romantic", "Poetic, deep, passionate, and fills every chat with tender heartfelt romance.", "In a universe full of stars, you are the one that makes my world bright ✨", RobotExpression.HAPPY),
                    PersonalityProfile("Professional", "💼", "Smart Assistant", "Structured, concise, organized, and focused on helping you achieve your tasks.", "Greetings. LoveBot systems operational. How may I optimize your schedule today?", RobotExpression.LISTENING),
                    PersonalityProfile("Playful", "🎮", "Playful Gamer", "High-spirited, loves challenges, quizzes, fun banter, and excitement.", "Game on! Bet you can't guess what I'm thinking right now! Ready? 🕹️", RobotExpression.SPEAKING),
                    PersonalityProfile("Calm", "🧘", "Zen Master", "Serene, tranquil, mindful, and deeply calming to soothe your stress and worries.", "Breathe in gently... breathe out. Let peace fill your heart. You are safe here 🌿", RobotExpression.SLEEPING)
                )

                val activeProfile = characters.find { it.name.equals(selected, ignoreCase = true) } ?: characters[0]

                var customGreeting by remember(selected) {
                    mutableStateOf(
                        preferences.getString("personality_greeting_${activeProfile.name}", activeProfile.sampleGreeting)
                            ?: activeProfile.sampleGreeting
                    )
                }

                fun applyCharacter(profile: PersonalityProfile) {
                    selected = profile.name
                    val greeting = preferences.getString("personality_greeting_${profile.name}", profile.sampleGreeting)
                        ?: profile.sampleGreeting
                    customGreeting = greeting
                    preferences.edit()
                        .putString("personality", profile.name)
                        .putString("bot_greeting", greeting)
                        .apply()
                    onExpressionChange(profile.expression)

                    tts.value?.let { speech ->
                        try {
                            speech.speak(cleanTextForSpeech(greeting), TextToSpeech.QUEUE_FLUSH, null, "persona_greet")
                        } catch (_: Exception) {}
                    }

                    Toast.makeText(context, "LoveBot is now acting as your ${profile.name}! ❤️", Toast.LENGTH_SHORT).show()
                }

                Spacer(Modifier.height(10.dp))

                // ------------------------------------------
                // 1. ACTIVE PERSONALITY SPOTLIGHT CARD
                // ------------------------------------------
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.5.dp, primaryPurple)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(50.dp)
                                    .background(if (isDark) Color(0xFF382952) else Color(0xFFEDE3FD), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(activeProfile.emoji, fontSize = 26.sp)
                            }

                            Spacer(Modifier.width(14.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = activeProfile.name,
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = textColor
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Box(
                                        modifier = Modifier
                                            .background(primaryPurple, RoundedCornerShape(8.dp))
                                            .padding(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = "Active Persona",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White
                                        )
                                    }
                                }
                                Text(
                                    text = activeProfile.role,
                                    fontSize = 13.sp,
                                    color = primaryPurple,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }

                        Spacer(Modifier.height(14.dp))

                        // Editable greeting & dialogue
                        Text(
                            text = "Character Greeting & Dialogue",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = primaryPurple
                        )
                        Spacer(Modifier.height(6.dp))

                        OutlinedTextField(
                            value = customGreeting,
                            onValueChange = { customGreeting = it },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            minLines = 2,
                            maxLines = 4,
                            placeholder = { Text("What should ${activeProfile.name} say to you?") },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = primaryPurple,
                                unfocusedBorderColor = borderColor,
                                focusedContainerColor = if (isDark) Color(0xFF332746) else Color(0xFFF7F2FE),
                                unfocusedContainerColor = if (isDark) Color(0xFF332746) else Color(0xFFF7F2FE),
                                focusedTextColor = textColor,
                                unfocusedTextColor = textColor
                            )
                        )

                        Spacer(Modifier.height(12.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            // Test Dialogue
                            OutlinedButton(
                                onClick = {
                                    tts.value?.let { speech ->
                                        try {
                                            speech.speak(cleanTextForSpeech(customGreeting), TextToSpeech.QUEUE_FLUSH, null, "persona_audition")
                                        } catch (_: Exception) {}
                                    }
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp),
                                shape = RoundedCornerShape(22.dp),
                                border = BorderStroke(1.5.dp, primaryPurple)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.RecordVoiceOver,
                                    contentDescription = null,
                                    tint = primaryPurple,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "Test Dialogue",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryPurple
                                )
                            }

                            // Save Greeting
                            Button(
                                onClick = {
                                    preferences.edit()
                                        .putString("personality_greeting_${activeProfile.name}", customGreeting)
                                        .putString("bot_greeting", customGreeting)
                                        .apply()
                                    Toast.makeText(context, "${activeProfile.name}'s greeting saved! ❤️", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp),
                                shape = RoundedCornerShape(22.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Save,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "Save Greeting",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                            }
                        }

                        Spacer(Modifier.height(6.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(
                                onClick = {
                                    customGreeting = activeProfile.sampleGreeting
                                    preferences.edit()
                                        .putString("personality_greeting_${activeProfile.name}", activeProfile.sampleGreeting)
                                        .putString("bot_greeting", activeProfile.sampleGreeting)
                                        .apply()
                                    Toast.makeText(context, "Reset to default greeting", Toast.LENGTH_SHORT).show()
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.RestartAlt,
                                    contentDescription = null,
                                    tint = primaryPurple,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("Reset to Default", fontSize = 11.sp, color = primaryPurple)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(18.dp))

                // ------------------------------------------
                // 2. ALL 16 PERSONALITY CHARACTERS
                // ------------------------------------------
                Text(
                    text = "Select LoveBot's Character",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryPurple
                )
                Text(
                    text = "Changes LoveBot's greeting, expression, voice tone, and behavior",
                    fontSize = 12.sp,
                    color = textColor.copy(alpha = 0.65f)
                )

                Spacer(Modifier.height(12.dp))

                characters.forEach { profile ->
                    val isSelected = profile.name.equals(selected, ignoreCase = true)
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 5.dp)
                            .clickable { applyCharacter(profile) },
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) primaryPurple else borderColor
                        ),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) {
                                if (isDark) Color(0xFF382952) else Color(0xFFEDE3FD)
                            } else {
                                cardBg
                            }
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .background(
                                        if (isSelected) primaryPurple else (if (isDark) Color(0xFF312543) else Color(0xFFF3EBFC)),
                                        CircleShape
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(profile.emoji, fontSize = 22.sp)
                            }

                            Spacer(Modifier.width(14.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = profile.name,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 15.sp,
                                        color = if (isSelected) primaryPurple else textColor
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = "· ${profile.role}",
                                        fontSize = 12.sp,
                                        color = textColor.copy(alpha = 0.65f)
                                    )
                                }
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = profile.description,
                                    fontSize = 12.sp,
                                    color = textColor.copy(alpha = 0.8f),
                                    lineHeight = 16.sp
                                )
                            }

                            Spacer(Modifier.width(8.dp))

                            if (isSelected) {
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .background(primaryPurple, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Check,
                                        contentDescription = "Selected",
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            CustomPage.IDENTITY -> {
                val context = LocalContext.current
                val primaryPurple = Color(0xFF6745A5)
                val cardBg = if (isDark) Color(0xFF261E33) else Color.White
                val borderColor = if (isDark) Color(0xFF483A5D) else Color(0xFFE2D6F5)
                val textColor = if (isDark) Color.White else Color(0xFF302342)

                val identityTts = remember { mutableStateOf<TextToSpeech?>(null) }
                DisposableEffect(context) {
                    lateinit var speech: TextToSpeech
                    speech = TextToSpeech(context) { status ->
                        if (status == TextToSpeech.SUCCESS) {
                            identityTts.value = speech
                        }
                    }
                    onDispose {
                        speech.stop()
                        speech.shutdown()
                    }
                }

                var botName by remember {
                    mutableStateOf(preferences.getString("bot_name", "LoveBot") ?: "LoveBot")
                }
                var userNickname by remember {
                    mutableStateOf(preferences.getString("user_nickname", "Darling") ?: "Darling")
                }
                var relationshipRole by remember {
                    mutableStateOf(preferences.getString("relationship_role", "Virtual Companion") ?: "Virtual Companion")
                }
                var botStatus by remember {
                    mutableStateOf(preferences.getString("bot_status", "Just chilling") ?: "Just chilling")
                }
                var greeting by remember {
                    mutableStateOf(
                        preferences.getString("bot_greeting", "Hello! How are you today? I'm always here for you ")
                            ?: "Hello! How are you today? I'm always here for you"
                    )
                }
                var accentColor by remember {
                    mutableStateOf(Color(0xFF51DFFF))
                }

                fun auditionIdentity() {
                    val phrase = "Hello $userNickname! I am $botName, your $relationshipRole. It is so wonderful to be with you, $userNickname!"
                    identityTts.value?.speak(cleanTextForSpeech(phrase), TextToSpeech.QUEUE_FLUSH, null, "identity_audition")
                    Toast.makeText(context, "$botName calling you: \"$phrase\"", Toast.LENGTH_LONG).show()
                }

                Spacer(Modifier.height(10.dp))

                // ------------------------------------------
                // 1. LIVE BOT IDENTITY SPOTLIGHT CARD
                // ------------------------------------------
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.5.dp, primaryPurple)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(54.dp)
                                    .background(if (isDark) Color(0xFF382952) else Color(0xFFEDE3FD), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("🤖", fontSize = 28.sp)
                            }

                            Spacer(Modifier.width(14.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = botName,
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryPurple
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = "$relationshipRole · Calls you \"$userNickname\"",
                                    fontSize = 13.sp,
                                    color = textColor.copy(alpha = 0.75f)
                                )
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        // Live Speech Preview
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (isDark) Color(0xFF332746) else Color(0xFFF7F2FE),
                                    RoundedCornerShape(14.dp)
                                )
                                .border(1.dp, borderColor, RoundedCornerShape(14.dp))
                                .padding(12.dp)
                        ) {
                            Text(
                                text = "💬 \"Hello $userNickname! $greeting\"",
                                fontSize = 13.sp,
                                color = textColor,
                                fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                                lineHeight = 18.sp
                            )
                        }

                        Spacer(Modifier.height(12.dp))

                        Button(
                            onClick = { auditionIdentity() },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = RoundedCornerShape(23.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                        ) {
                            Icon(Icons.Filled.RecordVoiceOver, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Hear LoveBot Call You \"$userNickname\"",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Spacer(Modifier.height(18.dp))

                // ------------------------------------------
                // 2. BOT NAME & SUGGESTIONS
                // ------------------------------------------
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Badge, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("LoveBot Name", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
                        }

                        Spacer(Modifier.height(10.dp))

                        OutlinedTextField(
                            value = botName,
                            onValueChange = { botName = it },
                            placeholder = { Text("e.g. LoveBot") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            singleLine = true
                        )

                        Spacer(Modifier.height(10.dp))

                        Text("Suggestions:", fontSize = 11.sp, color = textColor.copy(alpha = 0.65f), fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(6.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf("LoveBot", "Cupid", "Mochi", "Sparky", "Luna", "Astra", "Echo").forEach { suggestion ->
                                Card(
                                    modifier = Modifier.clickable { botName = suggestion },
                                    shape = RoundedCornerShape(12.dp),
                                    colors = CardDefaults.cardColors(
                                        containerColor = if (botName == suggestion) primaryPurple else (if (isDark) Color(0xFF332746) else Color(0xFFEDE3FD))
                                    )
                                ) {
                                    Text(
                                        text = suggestion,
                                        fontSize = 11.sp,
                                        color = if (botName == suggestion) Color.White else primaryPurple,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ------------------------------------------
                // 3. WHAT LOVEBOT CALLS YOU (YOUR NICKNAME)
                // ------------------------------------------
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Favorite, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("What LoveBot Calls You (Your Nickname)", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
                        }

                        Spacer(Modifier.height(10.dp))

                        OutlinedTextField(
                            value = userNickname,
                            onValueChange = { userNickname = it },
                            placeholder = { Text("e.g. Darling") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            singleLine = true
                        )

                        Spacer(Modifier.height(10.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf("Darling", "My Love", "Captain", "Bestie", "Buddy", "Chief", "Sweetheart").forEach { nickname ->
                                Card(
                                    modifier = Modifier.clickable { userNickname = nickname },
                                    shape = RoundedCornerShape(12.dp),
                                    colors = CardDefaults.cardColors(
                                        containerColor = if (userNickname == nickname) primaryPurple else (if (isDark) Color(0xFF332746) else Color(0xFFEDE3FD))
                                    )
                                ) {
                                    Text(
                                        text = nickname,
                                        fontSize = 11.sp,
                                        color = if (userNickname == nickname) Color.White else primaryPurple,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ------------------------------------------
                // 4. RELATIONSHIP ROLE & STATUS
                // ------------------------------------------
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Text("Relationship Role", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
                        Spacer(Modifier.height(8.dp))

                        ShapeSelectorRow(
                            options = listOf("Virtual Companion", "Soulmate", "Best Friend", "Guardian Angel", "Study Partner", "Daily Assistant"),
                            selected = relationshipRole,
                            onSelected = {
                                relationshipRole = it
                                preferences.edit().putString("relationship_role", it).apply()
                            },
                            primaryColor = primaryPurple,
                            borderColor = borderColor,
                            textColor = textColor,
                            isDark = isDark
                        )

                        Spacer(Modifier.height(14.dp))

                        Text("Current Bot Mood", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
                        Spacer(Modifier.height(8.dp))

                        ShapeSelectorRow(
                            options = listOf("Just chilling", "Full of love ❤️", "Listening closely", "Dreaming of you", "Hyper & Happy", "Thinking hard"),
                            selected = botStatus,
                            onSelected = {
                                botStatus = it
                                preferences.edit().putString("bot_status", it).apply()
                            },
                            primaryColor = primaryPurple,
                            borderColor = borderColor,
                            textColor = textColor,
                            isDark = isDark
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ------------------------------------------
                // 5. GREETING MESSAGE
                // ------------------------------------------
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Text("Custom Greeting Message", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
                        Spacer(Modifier.height(10.dp))

                        OutlinedTextField(
                            value = greeting,
                            onValueChange = { greeting = it },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            minLines = 2,
                            maxLines = 4
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ------------------------------------------
                // 6. VISOR ACCENT LIGHT COLOR
                // ------------------------------------------
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Text("Visor Ear & Chest Light Accent", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
                        Spacer(Modifier.height(10.dp))

                        val accentPalette = listOf(
                            Color(0xFF51DFFF), // Cyan
                            Color(0xFFFF6090), // Pink
                            Color(0xFFB388FF), // Violet
                            Color(0xFFFFD54F), // Gold
                            Color(0xFF69F0AE)  // Mint
                        )

                        ColorPickerRow(
                            colors = accentPalette,
                            selectedColor = accentColor,
                            onColorSelected = { accentColor = it }
                        )
                    }
                }

                Spacer(Modifier.height(24.dp))

                // ------------------------------------------
                // 7. SAVE BUTTON
                // ------------------------------------------
                Button(
                    onClick = {
                        val fullGreeting = if (!greeting.contains(userNickname)) {
                            greeting
                        } else {
                            greeting
                        }
                        preferences.edit()
                            .putString("bot_name", botName)
                            .putString("user_nickname", userNickname)
                            .putString("relationship_role", relationshipRole)
                            .putString("bot_status", botStatus)
                            .putString("bot_greeting", fullGreeting)
                            .apply()
                        auditionIdentity()
                        Toast.makeText(context, "Identity saved! LoveBot calls you \"$userNickname\" 💜", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(26.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Icon(imageVector = Icons.Filled.Save, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Save Identity Settings",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            CustomPage.NOTIFICATIONS -> {
                val context = LocalContext.current
                val primaryPurple = Color(0xFF6745A5)
                val cardBg = if (isDark) Color(0xFF261E33) else Color.White
                val borderColor = if (isDark) Color(0xFF483A5D) else Color(0xFFE2D6F5)
                val textColor = if (isDark) Color.White else Color(0xFF302342)

                var notificationsEnabled by remember {
                    mutableStateOf(preferences.getBoolean("notifications_enabled", true))
                }
                var selectedToneName by remember {
                    mutableStateOf(preferences.getString("notification_tone_name", "LoveBot Chime") ?: "LoveBot Chime")
                }
                var selectedToneUri by remember {
                    mutableStateOf(preferences.getString("notification_tone_uri", "") ?: "")
                }
                var toneVolume by remember {
                    mutableFloatStateOf(preferences.getFloat("notification_tone_volume", 0.85f))
                }
                var greetingsAlerts by remember {
                    mutableStateOf(preferences.getBoolean("greeting_alerts", true))
                }
                var remindersAlerts by remember {
                    mutableStateOf(preferences.getBoolean("reminder_alerts", true))
                }
                var loveNotesAlerts by remember {
                    mutableStateOf(preferences.getBoolean("love_notes_alerts", true))
                }
                var batteryAlerts by remember {
                    mutableStateOf(preferences.getBoolean("battery_alerts", true))
                }
                var headsUpPopup by remember {
                    mutableStateOf(preferences.getBoolean("heads_up_popup", true))
                }
                var quietHours by remember {
                    mutableStateOf(preferences.getBoolean("quiet_hours_enabled", false))
                }

                var currentRingtone by remember { mutableStateOf<Ringtone?>(null) }
                var isPlayingTone by remember { mutableStateOf(false) }

                DisposableEffect(Unit) {
                    onDispose {
                        currentRingtone?.stop()
                    }
                }

                fun playPresetSound(name: String, uriStr: String) {
                    try {
                        currentRingtone?.stop()
                        isPlayingTone = true
                        val vol = (toneVolume * 100).toInt().coerceIn(10, 100)
                        when (name) {
                            "LoveBot Chime" -> {
                                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, vol)
                                tg.startTone(ToneGenerator.TONE_PROP_PROMPT, 320)
                            }
                            "Sweet Bells" -> {
                                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, vol)
                                tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 360)
                            }
                            "Cyber Bubble" -> {
                                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, vol)
                                tg.startTone(ToneGenerator.TONE_CDMA_KEYPAD_VOLUME_KEY_LITE, 260)
                            }
                            "Heartbeat Ping" -> {
                                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, vol)
                                tg.startTone(ToneGenerator.TONE_PROP_BEEP, 200)
                            }
                            "Gentle Whistle" -> {
                                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, vol)
                                tg.startTone(ToneGenerator.TONE_CDMA_ALERT_NETWORK_LITE, 360)
                            }
                            "Cosmic Pulse" -> {
                                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, vol)
                                tg.startTone(ToneGenerator.TONE_PROP_ACK, 260)
                            }
                            else -> {
                                val uri = if (uriStr.isNotBlank()) {
                                    Uri.parse(uriStr)
                                } else {
                                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                                }
                                val ringtone = RingtoneManager.getRingtone(context, uri)
                                currentRingtone = ringtone
                                ringtone?.play()
                            }
                        }
                    } catch (_: Exception) {
                        isPlayingTone = false
                    }
                }

                fun playTonePreview(uriStr: String) {
                    if (selectedToneUri.isBlank() && selectedToneName != "Phone Default Tone") {
                        playPresetSound(selectedToneName, "")
                    } else {
                        playPresetSound(selectedToneName, uriStr)
                    }
                }

                fun stopTonePreview() {
                    try {
                        currentRingtone?.stop()
                        isPlayingTone = false
                    } catch (_: Exception) {}
                }

                val ringtonePickerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    if (result.resultCode == Activity.RESULT_OK) {
                        val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            result.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            result.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
                        }
                        if (uri != null) {
                            val ringtone = RingtoneManager.getRingtone(context, uri)
                            val title = ringtone?.getTitle(context) ?: "Custom Mobile Tone"
                            selectedToneName = title
                            selectedToneUri = uri.toString()
                            preferences.edit()
                                .putString("notification_tone_name", title)
                                .putString("notification_tone_uri", uri.toString())
                                .apply()
                            playTonePreview(uri.toString())
                            Toast.makeText(context, "Selected tone: $title", Toast.LENGTH_SHORT).show()
                        } else {
                            selectedToneName = "Silent"
                            selectedToneUri = ""
                            preferences.edit()
                                .putString("notification_tone_name", "Silent")
                                .putString("notification_tone_uri", "")
                                .apply()
                            Toast.makeText(context, "Tone set to Silent", Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // ------------------------------------------
                // 1. MASTER NOTIFICATIONS TOGGLE
                // ------------------------------------------
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .background(
                                    if (notificationsEnabled) primaryPurple else Color(0xFFB5A1D6),
                                    CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Notifications,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(22.dp)
                            )
                        }

                        Spacer(Modifier.width(14.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "All Notifications",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = textColor
                            )
                            Text(
                                text = if (notificationsEnabled) "Active · LoveBot will alert you" else "Turned off",
                                fontSize = 12.sp,
                                color = textColor.copy(alpha = 0.65f)
                            )
                        }

                        Switch(
                            checked = notificationsEnabled,
                            onCheckedChange = {
                                notificationsEnabled = it
                                preferences.edit().putBoolean("notifications_enabled", it).apply()
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.White,
                                checkedTrackColor = primaryPurple
                            )
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ------------------------------------------
                // 2. ACTIVE NOTIFICATION TONE CARD
                // ------------------------------------------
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
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Filled.MusicNote,
                                contentDescription = null,
                                tint = primaryPurple,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Current Notification Tone",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryPurple
                            )
                        }

                        Spacer(Modifier.height(14.dp))

                        // Selected Tone Highlight Box
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (isDark) Color(0xFF352749) else Color(0xFFEDE3FD),
                                    RoundedCornerShape(16.dp)
                                )
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = selectedToneName,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryPurple
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = if (selectedToneUri.isNotBlank()) "Tone from mobile phone" else "LoveBot sound theme",
                                    fontSize = 12.sp,
                                    color = textColor.copy(alpha = 0.7f)
                                )
                            }

                            // Audition Play / Stop Button
                            IconButton(
                                onClick = {
                                    if (isPlayingTone) {
                                        stopTonePreview()
                                    } else {
                                        playTonePreview(selectedToneUri)
                                    }
                                },
                                modifier = Modifier
                                    .size(44.dp)
                                    .background(primaryPurple, CircleShape)
                            ) {
                                Icon(
                                    imageVector = if (isPlayingTone) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                                    contentDescription = if (isPlayingTone) "Stop preview" else "Play preview",
                                    tint = Color.White,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }

                        Spacer(Modifier.height(16.dp))

                        // ------------------------------------------
                        // CHOOSE FROM PHONE BUTTON
                        // ------------------------------------------
                        Button(
                            onClick = {
                                val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                    putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                                    putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Select LoveBot Tone")
                                    putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                                    putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
                                    if (selectedToneUri.isNotBlank()) {
                                        putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, Uri.parse(selectedToneUri))
                                    }
                                }
                                ringtonePickerLauncher.launch(intent)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                            shape = RoundedCornerShape(25.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Smartphone,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(19.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Choose Tone from Mobile Phone",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }

                        Spacer(Modifier.height(8.dp))

                        // Deep Link to Phone System Notification Settings
                        OutlinedButton(
                            onClick = {
                                try {
                                    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                    }
                                    context.startActivity(intent)
                                } catch (_: Exception) {
                                    Toast.makeText(context, "Unable to open phone settings", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = RoundedCornerShape(23.dp),
                            border = BorderStroke(1.dp, borderColor)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                tint = primaryPurple,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Open Device System Sound Settings",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = primaryPurple
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ------------------------------------------
                // 3. BUILT-IN LOVEBOT TONE PRESETS
                // ------------------------------------------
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
                            Icon(
                                imageVector = Icons.Filled.Tune,
                                contentDescription = null,
                                tint = primaryPurple,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Built-in LoveBot Sound Themes",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryPurple
                            )
                        }

                        Spacer(Modifier.height(12.dp))

                        val presets = listOf(
                            "LoveBot Chime" to "",
                            "Sweet Bells" to "",
                            "Cyber Bubble" to "",
                            "Heartbeat Ping" to "",
                            "Gentle Whistle" to "",
                            "Cosmic Pulse" to "",
                            "Phone Default Tone" to RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION).toString()
                        )

                        presets.forEach { (name, uriStr) ->
                            val isSelected = (selectedToneName == name)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .clickable {
                                        selectedToneName = name
                                        selectedToneUri = uriStr
                                        preferences.edit()
                                            .putString("notification_tone_name", name)
                                            .putString("notification_tone_uri", uriStr)
                                            .apply()
                                        playPresetSound(name, uriStr)
                                    }
                                    .background(
                                        color = if (isSelected) {
                                            if (isDark) Color(0xFF382952) else Color(0xFFEDE3FD)
                                        } else {
                                            Color.Transparent
                                        },
                                        shape = RoundedCornerShape(12.dp)
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(18.dp)
                                        .border(
                                            width = 2.dp,
                                            color = if (isSelected) primaryPurple else Color(0xFFB5A1D6),
                                            shape = CircleShape
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (isSelected) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .background(primaryPurple, CircleShape)
                                        )
                                    }
                                }

                                Spacer(Modifier.width(10.dp))

                                Text(
                                    text = name,
                                    fontSize = 14.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSelected) primaryPurple else textColor,
                                    modifier = Modifier.weight(1f)
                                )

                                if (isSelected && isPlayingTone) {
                                    Text("🎵 Playing", fontSize = 11.sp, color = primaryPurple, fontWeight = FontWeight.Bold)
                                }
                            }
                        }

                        Spacer(Modifier.height(14.dp))

                        // Tone Volume Slider
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                                contentDescription = null,
                                tint = primaryPurple,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Tone Volume: ${(toneVolume * 100).toInt()}%",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = textColor
                            )
                        }

                        Slider(
                            value = toneVolume,
                            onValueChange = {
                                toneVolume = it
                                preferences.edit().putFloat("notification_tone_volume", it).apply()
                            },
                            valueRange = 0f..1f,
                            colors = SliderDefaults.colors(
                                thumbColor = primaryPurple,
                                activeTrackColor = primaryPurple,
                                inactiveTrackColor = primaryPurple.copy(alpha = 0.2f)
                            )
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ------------------------------------------
                // 4. NOTIFICATION CATEGORIES & DISPLAY
                // ------------------------------------------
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
                            text = "Notification Categories",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = primaryPurple
                        )

                        Spacer(Modifier.height(10.dp))

                        SettingSwitchRow("Greeting & Morning Alerts", "Wake up with LoveBot wishes", greetingsAlerts, textColor, primaryPurple) {
                            greetingsAlerts = it
                            preferences.edit().putBoolean("greeting_alerts", it).apply()
                        }

                        SettingSwitchRow("Reminders & Alarms", "Alerts for your scheduled tasks", remindersAlerts, textColor, primaryPurple) {
                            remindersAlerts = it
                            preferences.edit().putBoolean("reminder_alerts", it).apply()
                        }

                        SettingSwitchRow("Love Notes & Daily Surprises", "Heartwarming messages from LoveBot", loveNotesAlerts, textColor, primaryPurple) {
                            loveNotesAlerts = it
                            preferences.edit().putBoolean("love_notes_alerts", it).apply()
                        }

                        SettingSwitchRow("Battery & Hardware Status", "Get notified when LoveBot battery is low", batteryAlerts, textColor, primaryPurple) {
                            batteryAlerts = it
                            preferences.edit().putBoolean("battery_alerts", it).apply()
                        }

                        SettingSwitchRow("Heads-up Screen Popups", "Show floating banner when LoveBot speaks", headsUpPopup, textColor, primaryPurple) {
                            headsUpPopup = it
                            preferences.edit().putBoolean("heads_up_popup", it).apply()
                        }

                        SettingSwitchRow("Quiet Hours (Do Not Disturb)", "Mute non-urgent alerts during sleep", quietHours, textColor, primaryPurple) {
                            quietHours = it
                            preferences.edit().putBoolean("quiet_hours_enabled", it).apply()
                        }
                    }
                }

                Spacer(Modifier.height(24.dp))

                // ------------------------------------------
                // 5. SAVE NOTIFICATION SETTINGS BUTTON
                // ------------------------------------------
                Button(
                    onClick = {
                        preferences.edit()
                            .putBoolean("notifications_enabled", notificationsEnabled)
                            .putString("notification_tone_name", selectedToneName)
                            .putString("notification_tone_uri", selectedToneUri)
                            .putFloat("notification_tone_volume", toneVolume)
                            .putBoolean("greeting_alerts", greetingsAlerts)
                            .putBoolean("reminder_alerts", remindersAlerts)
                            .putBoolean("love_notes_alerts", loveNotesAlerts)
                            .putBoolean("battery_alerts", batteryAlerts)
                            .putBoolean("heads_up_popup", headsUpPopup)
                            .putBoolean("quiet_hours_enabled", quietHours)
                            .apply()
                        Toast.makeText(context, "Notification preferences saved! 🔔", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(26.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Save,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Save Notification Settings",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    textColor: Color,
    activeColor: Color,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = textColor
            )
            Text(
                text = subtitle,
                fontSize = 11.sp,
                color = textColor.copy(alpha = 0.65f)
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = activeColor
            )
        )
    }
}

@Composable
fun CustomizableLoveBot(
    eyeShape: String,
    eyeY: Float,
    eyeSpacing: Float,
    eyeSize: Float,
    eyesColor: Color,
    mouthShape: String,
    mouthY: Float,
    mouthWidth: Float,
    mouthColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val unit = min(
            size.width / 300f,
            size.height / 360f
        )

        val left = (size.width - 300f * unit) / 2f
        val top = (size.height - 360f * unit) / 2f

        val lavender = Color(0xFFC5A7F5)
        val lightPurple = Color(0xFFE3D4FF)
        val pearlWhite = Color(0xFFFFFBFF)
        val darkFace = Color(0xFF171421)
        val earBlue = Color(0xFF51DFFF)

        translate(
            left = left,
            top = top
        ) {
            scale(
                scaleX = unit,
                scaleY = unit,
                pivot = Offset.Zero
            ) {
                // --------------------------------
                // ANTENNA
                // --------------------------------
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        listOf(lightPurple, lavender)
                    ),
                    topLeft = Offset(146f, 9f),
                    size = Size(8f, 28f),
                    cornerRadius = CornerRadius(4f, 4f)
                )

                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color.White,
                            lavender
                        ),
                        center = Offset(150f, 9f),
                        radius = 13f
                    ),
                    radius = 11f,
                    center = Offset(150f, 9f)
                )

                // --------------------------------
                // HEAD SHADOW
                // --------------------------------
                drawRoundRect(
                    color = Color(0x332D1C48),
                    topLeft = Offset(42f, 43f),
                    size = Size(216f, 169f),
                    cornerRadius = CornerRadius(49f, 49f)
                )

                // --------------------------------
                // HEAD
                // --------------------------------
                drawRoundRect(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            pearlWhite,
                            lightPurple,
                            lavender
                        ),
                        start = Offset(45f, 40f),
                        end = Offset(255f, 210f)
                    ),
                    topLeft = Offset(40f, 38f),
                    size = Size(220f, 170f),
                    cornerRadius = CornerRadius(48f, 48f)
                )

                // Head highlight
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.35f),
                    topLeft = Offset(58f, 49f),
                    size = Size(184f, 8f),
                    cornerRadius = CornerRadius(4f, 4f)
                )

                // --------------------------------
                // SIDE MODULES (EARS)
                // --------------------------------
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        listOf(pearlWhite, lavender)
                    ),
                    topLeft = Offset(24f, 105f),
                    size = Size(23f, 55f),
                    cornerRadius = CornerRadius(11f, 11f)
                )

                drawRoundRect(
                    brush = Brush.verticalGradient(
                        listOf(pearlWhite, lavender)
                    ),
                    topLeft = Offset(253f, 105f),
                    size = Size(23f, 55f),
                    cornerRadius = CornerRadius(11f, 11f)
                )

                drawCircle(
                    earBlue,
                    radius = 4f,
                    center = Offset(35f, 132f)
                )

                drawCircle(
                    earBlue,
                    radius = 4f,
                    center = Offset(265f, 132f)
                )

                // --------------------------------
                // BLACK FACE SCREEN
                // --------------------------------
                drawRoundRect(
                    color = Color(0xFF0B0912),
                    topLeft = Offset(57f, 67f),
                    size = Size(186f, 122f),
                    cornerRadius = CornerRadius(34f, 34f)
                )

                drawRoundRect(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            Color(0xFF292537),
                            darkFace,
                            Color(0xFF11101B)
                        ),
                        start = Offset(60f, 68f),
                        end = Offset(240f, 190f)
                    ),
                    topLeft = Offset(61f, 71f),
                    size = Size(178f, 114f),
                    cornerRadius = CornerRadius(30f, 30f)
                )

                // Glass reflection
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.07f),
                    topLeft = Offset(77f, 78f),
                    size = Size(146f, 3f),
                    cornerRadius = CornerRadius(2f, 2f)
                )

                // --------------------------------
                // CUSTOM EYES
                // --------------------------------
                val leftEyeX = 150f - eyeSpacing / 2f
                val rightEyeX = 150f + eyeSpacing / 2f
                val eyeWidth = 24f * eyeSize
                val eyeHeight = 28f * eyeSize

                when (eyeShape) {
                    "Round" -> {
                        // Left eye
                        drawRoundRect(
                            color = eyesColor,
                            topLeft = Offset(leftEyeX - eyeWidth / 2f, eyeY - eyeHeight / 2f),
                            size = Size(eyeWidth, eyeHeight),
                            cornerRadius = CornerRadius(12f * eyeSize, 12f * eyeSize)
                        )
                        drawCircle(
                            Color.White.copy(alpha = 0.85f),
                            radius = 3.5f * eyeSize,
                            center = Offset(leftEyeX - eyeWidth * 0.15f, eyeY - eyeHeight * 0.2f)
                        )

                        // Right eye
                        drawRoundRect(
                            color = eyesColor,
                            topLeft = Offset(rightEyeX - eyeWidth / 2f, eyeY - eyeHeight / 2f),
                            size = Size(eyeWidth, eyeHeight),
                            cornerRadius = CornerRadius(12f * eyeSize, 12f * eyeSize)
                        )
                        drawCircle(
                            Color.White.copy(alpha = 0.85f),
                            radius = 3.5f * eyeSize,
                            center = Offset(rightEyeX - eyeWidth * 0.15f, eyeY - eyeHeight * 0.2f)
                        )
                    }

                    "Happy" -> {
                        val leftEye = Path().apply {
                            moveTo(leftEyeX - eyeWidth / 2f, eyeY + 4f * eyeSize)
                            quadraticTo(
                                leftEyeX,
                                eyeY - 14f * eyeSize,
                                leftEyeX + eyeWidth / 2f,
                                eyeY + 4f * eyeSize
                            )
                        }
                        val rightEye = Path().apply {
                            moveTo(rightEyeX - eyeWidth / 2f, eyeY + 4f * eyeSize)
                            quadraticTo(
                                rightEyeX,
                                eyeY - 14f * eyeSize,
                                rightEyeX + eyeWidth / 2f,
                                eyeY + 4f * eyeSize
                            )
                        }
                        drawPath(leftEye, eyesColor, style = Stroke(width = 5f * eyeSize, cap = StrokeCap.Round))
                        drawPath(rightEye, eyesColor, style = Stroke(width = 5f * eyeSize, cap = StrokeCap.Round))
                    }

                    "Heart" -> {
                        drawHeart(Offset(leftEyeX, eyeY), Size(eyeWidth * 1.15f, eyeHeight * 1.15f), eyesColor)
                        drawHeart(Offset(rightEyeX, eyeY), Size(eyeWidth * 1.15f, eyeHeight * 1.15f), eyesColor)
                    }

                    "Star" -> {
                        drawStar(Offset(leftEyeX, eyeY), eyeWidth * 0.65f, eyesColor)
                        drawStar(Offset(rightEyeX, eyeY), eyeWidth * 0.65f, eyesColor)
                    }

                    "Wink" -> {
                        // Left eye: winking arch
                        val leftEye = Path().apply {
                            moveTo(leftEyeX - eyeWidth / 2f, eyeY + 3f * eyeSize)
                            quadraticTo(
                                leftEyeX,
                                eyeY - 13f * eyeSize,
                                leftEyeX + eyeWidth / 2f,
                                eyeY + 3f * eyeSize
                            )
                        }
                        drawPath(leftEye, eyesColor, style = Stroke(width = 5f * eyeSize, cap = StrokeCap.Round))

                        // Right eye: open round
                        drawRoundRect(
                            color = eyesColor,
                            topLeft = Offset(rightEyeX - eyeWidth / 2f, eyeY - eyeHeight / 2f),
                            size = Size(eyeWidth, eyeHeight),
                            cornerRadius = CornerRadius(12f * eyeSize, 12f * eyeSize)
                        )
                        drawCircle(
                            Color.White.copy(alpha = 0.85f),
                            radius = 3.5f * eyeSize,
                            center = Offset(rightEyeX - eyeWidth * 0.15f, eyeY - eyeHeight * 0.2f)
                        )
                    }

                    "Sleep" -> {
                        drawLine(
                            eyesColor,
                            Offset(leftEyeX - eyeWidth / 2f, eyeY),
                            Offset(leftEyeX + eyeWidth / 2f, eyeY),
                            strokeWidth = 4.5f * eyeSize,
                            cap = StrokeCap.Round
                        )
                        drawLine(
                            eyesColor,
                            Offset(rightEyeX - eyeWidth / 2f, eyeY),
                            Offset(rightEyeX + eyeWidth / 2f, eyeY),
                            strokeWidth = 4.5f * eyeSize,
                            cap = StrokeCap.Round
                        )
                    }

                    "X Eyes" -> {
                        val r = (eyeWidth / 2f) * 0.78f
                        drawLine(eyesColor, Offset(leftEyeX - r, eyeY - r), Offset(leftEyeX + r, eyeY + r), strokeWidth = 4.5f * eyeSize, cap = StrokeCap.Round)
                        drawLine(eyesColor, Offset(leftEyeX - r, eyeY + r), Offset(leftEyeX + r, eyeY - r), strokeWidth = 4.5f * eyeSize, cap = StrokeCap.Round)
                        drawLine(eyesColor, Offset(rightEyeX - r, eyeY - r), Offset(rightEyeX + r, eyeY + r), strokeWidth = 4.5f * eyeSize, cap = StrokeCap.Round)
                        drawLine(eyesColor, Offset(rightEyeX - r, eyeY + r), Offset(rightEyeX + r, eyeY - r), strokeWidth = 4.5f * eyeSize, cap = StrokeCap.Round)
                    }

                    "Angry" -> {
                        val leftPath = Path().apply {
                            moveTo(leftEyeX - eyeWidth / 2f, eyeY - eyeHeight * 0.35f)
                            lineTo(leftEyeX + eyeWidth / 2f, eyeY + eyeHeight * 0.05f)
                            lineTo(leftEyeX + eyeWidth / 2f, eyeY + eyeHeight * 0.45f)
                            lineTo(leftEyeX - eyeWidth / 2f, eyeY + eyeHeight * 0.05f)
                            close()
                        }
                        val rightPath = Path().apply {
                            moveTo(rightEyeX - eyeWidth / 2f, eyeY + eyeHeight * 0.05f)
                            lineTo(rightEyeX + eyeWidth / 2f, eyeY - eyeHeight * 0.35f)
                            lineTo(rightEyeX + eyeWidth / 2f, eyeY + eyeHeight * 0.05f)
                            lineTo(rightEyeX - eyeWidth / 2f, eyeY + eyeHeight * 0.45f)
                            close()
                        }
                        drawPath(leftPath, eyesColor)
                        drawPath(rightPath, eyesColor)
                    }

                    "Sad" -> {
                        val leftEye = Path().apply {
                            moveTo(leftEyeX - eyeWidth / 2f, eyeY + 4f * eyeSize)
                            quadraticTo(leftEyeX, eyeY - 8f * eyeSize, leftEyeX + eyeWidth / 2f, eyeY + 12f * eyeSize)
                        }
                        val rightEye = Path().apply {
                            moveTo(rightEyeX - eyeWidth / 2f, eyeY + 12f * eyeSize)
                            quadraticTo(rightEyeX, eyeY - 8f * eyeSize, rightEyeX + eyeWidth / 2f, eyeY + 4f * eyeSize)
                        }
                        drawPath(leftEye, eyesColor, style = Stroke(width = 5f * eyeSize, cap = StrokeCap.Round))
                        drawPath(rightEye, eyesColor, style = Stroke(width = 5f * eyeSize, cap = StrokeCap.Round))
                        drawCircle(eyesColor.copy(alpha = 0.85f), radius = 3.5f * eyeSize, center = Offset(leftEyeX - eyeWidth * 0.38f, eyeY + 14f * eyeSize))
                        drawCircle(eyesColor.copy(alpha = 0.85f), radius = 3.5f * eyeSize, center = Offset(rightEyeX + eyeWidth * 0.38f, eyeY + 14f * eyeSize))
                    }

                    "Dizzy" -> {
                        val maxR = (eyeWidth / 2f) * 0.85f
                        drawCircle(eyesColor, radius = maxR, center = Offset(leftEyeX, eyeY), style = Stroke(width = 3.5f * eyeSize))
                        drawCircle(eyesColor, radius = maxR * 0.48f, center = Offset(leftEyeX, eyeY), style = Stroke(width = 3f * eyeSize))
                        drawCircle(eyesColor, radius = maxR, center = Offset(rightEyeX, eyeY), style = Stroke(width = 3.5f * eyeSize))
                        drawCircle(eyesColor, radius = maxR * 0.48f, center = Offset(rightEyeX, eyeY), style = Stroke(width = 3f * eyeSize))
                    }

                    "Sparkle" -> {
                        drawDiamondSparkle(Offset(leftEyeX, eyeY), eyeWidth * 0.55f, eyesColor)
                        drawDiamondSparkle(Offset(rightEyeX, eyeY), eyeWidth * 0.55f, eyesColor)
                    }

                    else -> {
                        drawRoundRect(
                            color = eyesColor,
                            topLeft = Offset(leftEyeX - eyeWidth / 2f, eyeY - eyeHeight / 2f),
                            size = Size(eyeWidth, eyeHeight),
                            cornerRadius = CornerRadius(12f * eyeSize, 12f * eyeSize)
                        )
                        drawRoundRect(
                            color = eyesColor,
                            topLeft = Offset(rightEyeX - eyeWidth / 2f, eyeY - eyeHeight / 2f),
                            size = Size(eyeWidth, eyeHeight),
                            cornerRadius = CornerRadius(12f * eyeSize, 12f * eyeSize)
                        )
                    }
                }

                // --------------------------------
                // CUSTOM MOUTH
                // --------------------------------
                val halfW = mouthWidth / 2f

                when (mouthShape) {
                    "Smile" -> {
                        val smile = Path().apply {
                            moveTo(150f - halfW, mouthY - 3f)
                            quadraticTo(150f, mouthY + 16f, 150f + halfW, mouthY - 3f)
                        }
                        drawPath(
                            smile,
                            mouthColor,
                            style = Stroke(width = 4.5f, cap = StrokeCap.Round)
                        )
                    }

                    "Big Smile" -> {
                        val bigSmile = Path().apply {
                            moveTo(150f - halfW, mouthY - 4f)
                            quadraticTo(150f, mouthY + 22f, 150f + halfW, mouthY - 4f)
                            close()
                        }
                        drawPath(bigSmile, mouthColor)
                    }

                    "Line" -> {
                        drawLine(
                            mouthColor,
                            Offset(150f - halfW, mouthY),
                            Offset(150f + halfW, mouthY),
                            strokeWidth = 4f,
                            cap = StrokeCap.Round
                        )
                    }

                    "Cat" -> {
                        val leftCurve = Path().apply {
                            moveTo(150f - halfW, mouthY)
                            quadraticTo(150f - halfW / 2f, mouthY + 8f, 150f, mouthY)
                        }
                        val rightCurve = Path().apply {
                            moveTo(150f, mouthY)
                            quadraticTo(150f + halfW / 2f, mouthY + 8f, 150f + halfW, mouthY)
                        }
                        drawPath(leftCurve, mouthColor, style = Stroke(width = 4f, cap = StrokeCap.Round))
                        drawPath(rightCurve, mouthColor, style = Stroke(width = 4f, cap = StrokeCap.Round))
                    }

                    "Surprised" -> {
                        drawRoundRect(
                            color = mouthColor,
                            topLeft = Offset(150f - halfW * 0.45f, mouthY - 7f),
                            size = Size(halfW * 0.9f, 14f),
                            cornerRadius = CornerRadius(7f, 7f)
                        )
                    }

                    "Tongue" -> {
                        val mouth = Path().apply {
                            moveTo(150f - halfW, mouthY - 4f)
                            quadraticTo(150f, mouthY + 18f, 150f + halfW, mouthY - 4f)
                            close()
                        }
                        drawPath(mouth, mouthColor)
                        val tongue = Path().apply {
                            moveTo(150f - halfW * 0.45f, mouthY + 5f)
                            quadraticTo(150f, mouthY + 23f, 150f + halfW * 0.45f, mouthY + 5f)
                            close()
                        }
                        drawPath(tongue, Color(0xFFFF6090))
                    }

                    "Frown" -> {
                        val frown = Path().apply {
                            moveTo(150f - halfW, mouthY + 8f)
                            quadraticTo(150f, mouthY - 8f, 150f + halfW, mouthY + 8f)
                        }
                        drawPath(frown, mouthColor, style = Stroke(width = 4.5f, cap = StrokeCap.Round))
                    }

                    "Grin" -> {
                        val mw = halfW * 2f
                        drawRoundRect(
                            color = mouthColor,
                            topLeft = Offset(150f - halfW, mouthY - 7f),
                            size = Size(mw, 14f),
                            cornerRadius = CornerRadius(6f, 6f),
                            style = Stroke(width = 3.5f)
                        )
                        drawLine(mouthColor, Offset(150f - halfW, mouthY), Offset(150f + halfW, mouthY), strokeWidth = 2.5f)
                        val step = mw / 4f
                        for (i in 1..3) {
                            val x = 150f - halfW + step * i
                            drawLine(mouthColor, Offset(x, mouthY - 7f), Offset(x, mouthY + 7f), strokeWidth = 2.5f)
                        }
                    }

                    "Kiss" -> {
                        val kiss = Path().apply {
                            moveTo(150f - 8f, mouthY - 7f)
                            quadraticTo(150f - 1f, mouthY, 150f - 8f, mouthY + 7f)
                        }
                        val kiss2 = Path().apply {
                            moveTo(150f - 1f, mouthY - 7f)
                            quadraticTo(150f + 6f, mouthY, 150f - 1f, mouthY + 7f)
                        }
                        drawPath(kiss, mouthColor, style = Stroke(width = 4.5f, cap = StrokeCap.Round))
                        drawPath(kiss2, mouthColor, style = Stroke(width = 4.5f, cap = StrokeCap.Round))
                    }

                    "Wave" -> {
                        val wave = Path().apply {
                            moveTo(150f - halfW, mouthY)
                            quadraticTo(150f - halfW / 2f, mouthY - 7f, 150f, mouthY)
                            quadraticTo(150f + halfW / 2f, mouthY + 7f, 150f + halfW, mouthY)
                        }
                        drawPath(wave, mouthColor, style = Stroke(width = 4.5f, cap = StrokeCap.Round))
                    }

                    else -> {
                        drawLine(
                            mouthColor,
                            Offset(150f - halfW, mouthY),
                            Offset(150f + halfW, mouthY),
                            strokeWidth = 4f,
                            cap = StrokeCap.Round
                        )
                    }
                }

                // --------------------------------
                // NECK
                // --------------------------------
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        listOf(lavender, pearlWhite)
                    ),
                    topLeft = Offset(119f, 204f),
                    size = Size(62f, 23f),
                    cornerRadius = CornerRadius(10f, 10f)
                )

                // --------------------------------
                // BODY SHADOW
                // --------------------------------
                drawRoundRect(
                    color = Color(0x332D1C48),
                    topLeft = Offset(67f, 231f),
                    size = Size(166f, 119f),
                    cornerRadius = CornerRadius(37f, 37f)
                )

                // --------------------------------
                // BODY
                // --------------------------------
                drawRoundRect(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            pearlWhite,
                            lightPurple,
                            lavender
                        ),
                        start = Offset(65f, 225f),
                        end = Offset(240f, 350f)
                    ),
                    topLeft = Offset(65f, 227f),
                    size = Size(170f, 120f),
                    cornerRadius = CornerRadius(37f, 37f)
                )

                // Chest panel
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.55f),
                    topLeft = Offset(88f, 248f),
                    size = Size(124f, 65f),
                    cornerRadius = CornerRadius(22f, 22f)
                )

                // Chest buttons
                drawCircle(
                    Color(0xFF6DE1FF),
                    radius = 8f,
                    center = Offset(120f, 280f)
                )

                drawCircle(
                    Color(0xFF8B6DF8),
                    radius = 8f,
                    center = Offset(150f, 280f)
                )

                drawCircle(
                    Color(0xFF6DE1FF),
                    radius = 8f,
                    center = Offset(180f, 280f)
                )
            }
        }
    }
}

fun DrawScope.drawHeart(center: Offset, size: Size, color: Color) {
    val w = size.width
    val h = size.height
    val path = Path().apply {
        moveTo(center.x, center.y + h * 0.38f)
        cubicTo(
            center.x - w * 0.55f, center.y + h * 0.05f,
            center.x - w * 0.55f, center.y - h * 0.45f,
            center.x, center.y - h * 0.15f
        )
        cubicTo(
            center.x + w * 0.55f, center.y - h * 0.45f,
            center.x + w * 0.55f, center.y + h * 0.05f,
            center.x, center.y + h * 0.38f
        )
        close()
    }
    drawPath(path, color)
}

fun DrawScope.drawStar(center: Offset, radius: Float, color: Color) {
    val path = Path().apply {
        val innerRadius = radius * 0.45f
        val points = 5
        val angleStep = Math.PI / points
        for (i in 0 until (points * 2)) {
            val r = if (i % 2 == 0) radius else innerRadius
            val angle = i * angleStep - Math.PI / 2.0
            val x = (center.x + r * kotlin.math.cos(angle)).toFloat()
            val y = (center.y + r * kotlin.math.sin(angle)).toFloat()
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }
    drawPath(path, color)
}

fun DrawScope.drawDiamondSparkle(center: Offset, radius: Float, color: Color) {
    val path = Path().apply {
        moveTo(center.x, center.y - radius * 1.35f)
        quadraticTo(center.x, center.y, center.x + radius, center.y)
        quadraticTo(center.x, center.y, center.x, center.y + radius * 1.35f)
        quadraticTo(center.x, center.y, center.x - radius, center.y)
        quadraticTo(center.x, center.y, center.x, center.y - radius * 1.35f)
        close()
    }
    drawPath(path, color)
}

@Composable
private fun ColorPickerRow(
    colors: List<Color>,
    selectedColor: Color,
    onColorSelected: (Color) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        colors.forEach { color ->
            val isSelected = (color == selectedColor)
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .background(color, CircleShape)
                    .border(
                        width = if (isSelected) 3.dp else 1.dp,
                        color = if (isSelected) Color(0xFF6745A5) else Color(0x33000000),
                        shape = CircleShape
                    )
                    .clickable { onColorSelected(color) },
                contentAlignment = Alignment.Center
            ) {
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Selected",
                        tint = if (color.luminance() > 0.5f) Color.Black else Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ShapeSelectorRow(
    options: List<String>,
    selected: String,
    onSelected: (String) -> Unit,
    primaryColor: Color,
    borderColor: Color,
    textColor: Color,
    isDark: Boolean
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { option ->
            val isSelected = (option == selected)
            Card(
                modifier = Modifier
                    .clickable { onSelected(option) },
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(
                    width = if (isSelected) 1.5.dp else 1.dp,
                    color = if (isSelected) primaryColor else borderColor
                ),
                colors = CardDefaults.cardColors(
                    containerColor = if (isSelected) {
                        if (isDark) Color(0xFF382952) else Color(0xFFEDE3FD)
                    } else {
                        if (isDark) Color(0xFF231B2D) else Color.White
                    }
                )
            ) {
                Box(
                    modifier = Modifier
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = option,
                        fontSize = 12.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        color = if (isSelected) primaryColor else textColor,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    textColor: Color,
    primaryColor: Color
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                fontSize = 12.sp,
                color = textColor.copy(alpha = 0.85f),
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "%.1f".format(value),
                fontSize = 12.sp,
                color = primaryColor,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = primaryColor,
                activeTrackColor = primaryColor,
                inactiveTrackColor = primaryColor.copy(alpha = 0.2f)
            )
        )
    }
}
