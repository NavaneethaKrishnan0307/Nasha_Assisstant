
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.*
import java.util.Locale
import com.lovebot.connect.notifications.BotToneListResult
import com.lovebot.connect.notifications.BotToneMeta
import com.lovebot.connect.notifications.CustomToneManager
import kotlinx.coroutines.launch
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lovebot.connect.assistant.control.ControlManagerRepository
import com.lovebot.connect.assistant.ui.ControlManagerSettingsSection
import com.lovebot.connect.assistant.ui.VoiceStudioSettingsSection
import com.lovebot.connect.assistant.voice.LoveBotAppTts
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.notifications.LoveBotNotificationManager
import com.lovebot.connect.notifications.NotificationCategory
import com.lovebot.connect.service.NashaRelayService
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
// Verified Nasha ESP32-S3 N16R8 Hardware SPI Pinout (2.4" ILI9341 320x240 landscape)
#define TFT_CS   10
#define TFT_DC   9
#define TFT_RST  8
#define TFT_MOSI 11
#define TFT_SCLK 12
#define TFT_MISO 13
// After init: tft.setRotation(3); write MADCTL = 0x40 (RGB order)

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
    DASHBOARD, VOICE,
    COMMANDS, IDENTITY, NOTIFICATIONS, CONTROL_MANAGER
}

@Composable
fun CustomizationScreen(
    preferences: SharedPreferences,
    expression: RobotExpression,
    onExpressionChange: (RobotExpression) -> Unit,
    openControlManager: Boolean = false,
    onBackClick: () -> Unit
) {
    var page by remember(openControlManager) {
        mutableStateOf(if (openControlManager) CustomPage.CONTROL_MANAGER else CustomPage.DASHBOARD)
    }

    BackHandler(enabled = page != CustomPage.DASHBOARD) {
        if (openControlManager && page == CustomPage.CONTROL_MANAGER) {
            onBackClick()
        } else {
            page = CustomPage.DASHBOARD
        }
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
                    onClick = {
                        if (openControlManager && page == CustomPage.CONTROL_MANAGER) {
                            onBackClick()
                        } else {
                            page = CustomPage.DASHBOARD
                        }
                    },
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
                        CustomPage.VOICE -> "Voice & Speech"
                        CustomPage.IDENTITY -> "Bot Identity"
                        CustomPage.NOTIFICATIONS -> "Notifications"
                        CustomPage.CONTROL_MANAGER -> "Control Manager"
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
                    Triple("♫", "Voice", CustomPage.VOICE),
                    Triple("⌘", "Custom Commands", CustomPage.COMMANDS),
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

            CustomPage.VOICE -> {
                VoiceStudioSettingsSection(
                    preferences = preferences,
                    isDark = isDark
                )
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

            CustomPage.IDENTITY -> {
                val context = LocalContext.current
                val primaryPurple = Color(0xFF6745A5)
                val cardBg = if (isDark) Color(0xFF261E33) else Color.White
                val borderColor = if (isDark) Color(0xFF483A5D) else Color(0xFFE2D6F5)
                val textColor = if (isDark) Color.White else Color(0xFF302342)

                val appTts = remember(context) { LoveBotAppTts.getInstance(context) }
                val settingsProvider = remember(preferences) { SharedPrefsVoiceSettingsProvider(preferences) }
                LaunchedEffect(appTts) { appTts.warmUpIfReady() }
                DisposableEffect(appTts) {
                    onDispose { appTts.stop() }
                }

                var botName by remember {
                    mutableStateOf(preferences.getString("bot_name", "LoveBot") ?: "LoveBot")
                }
                var userNickname by remember {
                    mutableStateOf(preferences.getString("user_nickname", "Darling") ?: "Darling")
                }
                var greeting by remember {
                    mutableStateOf(
                        preferences.getString("bot_greeting", "Hello! How are you today? I'm always here for you.")
                            ?: "Hello! How are you today? I'm always here for you."
                    )
                }
                val savedBotName = remember { preferences.getString("bot_name", "LoveBot") ?: "LoveBot" }
                val savedNickname = remember { preferences.getString("user_nickname", "Darling") ?: "Darling" }
                val savedGreeting = remember {
                    preferences.getString("bot_greeting", "Hello! How are you today? I'm always here for you.")
                        ?: "Hello! How are you today? I'm always here for you."
                }
                val hasUnsavedIdentity = botName.trim() != savedBotName.trim() ||
                    userNickname.trim() != savedNickname.trim() ||
                    greeting.trim() != savedGreeting.trim()

                fun auditionIdentity() {
                    val phrase = "Hello $userNickname! I am $botName. It is so wonderful to be with you, $userNickname!"
                    appTts.speakWithCurrentSettings(
                        text = cleanTextForSpeech(phrase),
                        customPreferences = preferences
                    )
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
                                    text = "Calls you \"$userNickname\"",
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
                // 4. GREETING MESSAGE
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

                Spacer(Modifier.height(24.dp))

                // ------------------------------------------
                // 5. SAVE BUTTON
                // ------------------------------------------
                Button(
                    onClick = {
                        val cleanName = botName.trim().ifBlank { "LoveBot" }
                        val cleanNick = userNickname.trim().ifBlank { "Darling" }
                        val cleanGreeting = greeting.trim()
                        botName = cleanName
                        userNickname = cleanNick
                        greeting = cleanGreeting
                        settingsProvider.saveIdentitySettings(
                            botName = cleanName,
                            userNickname = cleanNick,
                            botGreeting = cleanGreeting
                        )
                        appTts.syncCloudPreferencesAsync(preferences)
                        val syncedBot = NashaRelayService.pushIdentity()
                        auditionIdentity()
                        Toast.makeText(
                            context,
                            if (syncedBot) {
                                "Identity saved & synced to ESP32-S3! 💜"
                            } else {
                                "Identity saved! Will sync when ESP32-S3 connects."
                            },
                            Toast.LENGTH_SHORT
                        ).show()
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
                        text = if (hasUnsavedIdentity) "Save & Sync Identity Settings *" else "Save Identity Settings",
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
                var selectedCustomToneId by remember {
                    mutableStateOf(preferences.getString("notification_custom_tone_id", "") ?: "")
                }
                var toneVolume by remember {
                    mutableFloatStateOf(preferences.getFloat("notification_tone_volume", 0.85f))
                }
                var sdToneState by remember { mutableStateOf(BotToneListResult()) }
                var isLoadingSdTones by remember { mutableStateOf(false) }
                var isUploadingTone by remember { mutableStateOf(false) }
                var tonePendingDelete by remember { mutableStateOf<BotToneMeta?>(null) }
                var catTonePickerKey by remember { mutableStateOf<String?>(null) }
                var catReminderTone by remember {
                    mutableStateOf(LoveBotNotificationManager.getCategoryTone(preferences, LoveBotNotificationManager.CAT_REMINDER))
                }
                var catWhatsappTone by remember {
                    mutableStateOf(LoveBotNotificationManager.getCategoryTone(preferences, LoveBotNotificationManager.CAT_WHATSAPP))
                }
                var catMissedCallTone by remember {
                    mutableStateOf(LoveBotNotificationManager.getCategoryTone(preferences, LoveBotNotificationManager.CAT_MISSED_CALL))
                }
                var catBatteryTone by remember {
                    mutableStateOf(LoveBotNotificationManager.getCategoryTone(preferences, LoveBotNotificationManager.CAT_BATTERY))
                }
                val notifScope = rememberCoroutineScope()

                fun refreshCategoryToneState() {
                    catReminderTone = LoveBotNotificationManager.getCategoryTone(preferences, LoveBotNotificationManager.CAT_REMINDER)
                    catWhatsappTone = LoveBotNotificationManager.getCategoryTone(preferences, LoveBotNotificationManager.CAT_WHATSAPP)
                    catMissedCallTone = LoveBotNotificationManager.getCategoryTone(preferences, LoveBotNotificationManager.CAT_MISSED_CALL)
                    catBatteryTone = LoveBotNotificationManager.getCategoryTone(preferences, LoveBotNotificationManager.CAT_BATTERY)
                }

                fun refreshSdTones() {
                    val ip = CustomToneManager.resolveBotIp(context)
                    notifScope.launch {
                        isLoadingSdTones = true
                        val res = CustomToneManager.listBotTones(ip)
                        sdToneState = res
                        isLoadingSdTones = false
                        if (res.reachable && selectedCustomToneId.isNotBlank() && res.tones.none { it.id == selectedCustomToneId }) {
                            selectedCustomToneId = ""
                            selectedToneName = "LoveBot Chime"
                            selectedToneUri = ""
                            preferences.edit()
                                .putString("notification_tone_name", "LoveBot Chime")
                                .putString("notification_tone_uri", "")
                                .putString("notification_custom_tone_id", "")
                                .apply()
                            NashaRelayService.pushNotificationPrefs()
                        }
                    }
                }

                LaunchedEffect(Unit) {
                    refreshSdTones()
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

                var isPlayingTone by remember { mutableStateOf(false) }
                var lastToneVolSendMs by remember { mutableLongStateOf(0L) }

                var hasNotifPermission by remember {
                    mutableStateOf(LoveBotNotificationManager.hasPostNotificationPermission(context))
                }
                val notifPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    hasNotifPermission = granted
                    Toast.makeText(
                        context,
                        if (granted) "Notification permission granted!" else "Enable notifications in Settings for alerts.",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                DisposableEffect(Unit) {
                    onDispose {
                        LoveBotNotificationManager.stopTone()
                    }
                }

                fun previewOnBotAsync(presetName: String, customId: String) {
                    val volPct = (toneVolume * 100f).toInt().coerceIn(0, 100)
                    val ip = CustomToneManager.resolveBotIp(context)
                    notifScope.launch {
                        val sentLan = CustomToneManager.previewToneOnBot(ip, presetName, customId, volPct)
                        if (!sentLan) {
                            NashaRelayService.sendDeviceCommand(
                                "preview_tone",
                                mapOf(
                                    "tonePreset" to presetName,
                                    "customToneId" to customId,
                                    "volume" to volPct
                                )
                            )
                        }
                    }
                }

                fun playPresetSound(name: String, uriStr: String, customId: String = "") {
                    isPlayingTone = !name.equals("Silent", ignoreCase = true)
                    LoveBotNotificationManager.playTone(context, name, uriStr, toneVolume, customToneId = customId)
                    if (!name.equals("Silent", ignoreCase = true)) {
                        previewOnBotAsync(name, customId)
                    }
                }

                fun playTonePreview(uriStr: String) {
                    if (selectedCustomToneId.isNotBlank()) {
                        playPresetSound(selectedToneName, "", selectedCustomToneId)
                    } else if (selectedToneUri.isBlank() && selectedToneName != "Phone Default Tone") {
                        playPresetSound(selectedToneName, "", "")
                    } else {
                        playPresetSound(selectedToneName, uriStr, "")
                    }
                }

                fun stopTonePreview() {
                    LoveBotNotificationManager.stopTone()
                    NashaRelayService.sendDeviceCommand("stop_audio")
                    isPlayingTone = false
                }

                fun uploadCustomToneUri(uri: Uri, title: String) {
                    if (isUploadingTone) return
                    val toneId = CustomToneManager.generateToneId(title)
                    isUploadingTone = true
                    Toast.makeText(context, "Converting '$title' (up to 10s) for bot SD card…", Toast.LENGTH_SHORT).show()
                    notifScope.launch {
                        val decoded = CustomToneManager.decodeUriToPcm24kMono(context, uri)
                        decoded.fold(
                            onSuccess = { pcmBytes ->
                                CustomToneManager.saveCachedPcm(context, toneId, pcmBytes)
                                val ip = CustomToneManager.resolveBotIp(context)
                                val uploaded = CustomToneManager.uploadToneToBot(ip, toneId, title, pcmBytes)
                                uploaded.fold(
                                    onSuccess = { meta ->
                                        selectedCustomToneId = meta.id
                                        selectedToneName = meta.name
                                        preferences.edit()
                                            .putString("notification_tone_name", meta.name)
                                            .putString("notification_tone_uri", uri.toString())
                                            .putString("notification_custom_tone_id", meta.id)
                                            .apply()
                                        NashaRelayService.pushNotificationPrefs()
                                        refreshSdTones()
                                        playPresetSound(meta.name, "", meta.id)
                                        Toast.makeText(
                                            context,
                                            "Saved '${meta.name}' (${String.format(Locale.US, "%.1f", meta.durationMs / 1000f)}s) to bot SD card!",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    },
                                    onFailure = { err ->
                                        CustomToneManager.deleteCachedPcm(context, toneId)
                                        Toast.makeText(
                                            context,
                                            "SD upload failed: ${err.message ?: "check bot Wi-Fi & SD card"}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                )
                            },
                            onFailure = { err ->
                                Toast.makeText(
                                    context,
                                    "Could not decode tone: ${err.message ?: "unsupported format"}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        )
                        isUploadingTone = false
                    }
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
                            selectedCustomToneId = ""
                            preferences.edit()
                                .putString("notification_tone_name", title)
                                .putString("notification_tone_uri", uri.toString())
                                .putString("notification_custom_tone_id", "")
                                .apply()
                            NashaRelayService.pushNotificationPrefs()
                            uploadCustomToneUri(uri, title)
                        } else {
                            selectedToneName = "Silent"
                            selectedToneUri = ""
                            selectedCustomToneId = ""
                            preferences.edit()
                                .putString("notification_tone_name", "Silent")
                                .putString("notification_tone_uri", "")
                                .putString("notification_custom_tone_id", "")
                                .apply()
                            NashaRelayService.pushNotificationPrefs()
                            Toast.makeText(context, "Tone set to Silent & synced", Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                if (!hasNotifPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFB74D).copy(alpha = 0.16f)),
                        border = BorderStroke(1.dp, Color(0xFFFFB74D))
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Notification permission is required for reminders & alerts.",
                                fontSize = 12.sp,
                                color = textColor,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    notifPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                                }
                            ) {
                                Text("Allow", fontWeight = FontWeight.Bold, color = primaryPurple)
                            }
                        }
                    }
                }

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
                                NashaRelayService.pushNotificationPrefs()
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
                                    text = when {
                                        selectedCustomToneId.isNotBlank() -> "Synced on bot SD card (exact tone)"
                                        selectedToneUri.isNotBlank() -> "Phone tone (not uploaded to bot SD yet)"
                                        else -> "LoveBot sound theme"
                                    },
                                    fontSize = 12.sp,
                                    color = textColor.copy(alpha = 0.7f)
                                )
                                if (selectedToneUri.isNotBlank() && selectedCustomToneId.isBlank() && !isUploadingTone) {
                                    Spacer(Modifier.height(6.dp))
                                    TextButton(
                                        onClick = {
                                            runCatching { Uri.parse(selectedToneUri) }.getOrNull()?.let { u ->
                                                uploadCustomToneUri(u, selectedToneName)
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Text("Upload to Bot SD Card", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
                                    }
                                }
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
                            val isSelected = (selectedCustomToneId.isBlank() && selectedToneName == name)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .clickable {
                                        selectedToneName = name
                                        selectedToneUri = uriStr
                                        selectedCustomToneId = ""
                                        preferences.edit()
                                            .putString("notification_tone_name", name)
                                            .putString("notification_tone_uri", uriStr)
                                            .putString("notification_custom_tone_id", "")
                                            .apply()
                                        NashaRelayService.pushNotificationPrefs()
                                        playPresetSound(name, uriStr, "")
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
                            onValueChange = { next ->
                                toneVolume = next
                                preferences.edit().putFloat("notification_tone_volume", next).apply()
                                LoveBotNotificationManager.setActiveToneVolume(next)
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now - lastToneVolSendMs >= 120L) {
                                    lastToneVolSendMs = now
                                    val pct = (next * 100f).toInt().coerceIn(0, 100)
                                    NashaRelayService.sendDeviceCommand("set_tone_volume", mapOf("volume" to pct))
                                }
                            },
                            onValueChangeFinished = {
                                val pct = (toneVolume * 100f).toInt().coerceIn(0, 100)
                                NashaRelayService.sendDeviceCommand("set_tone_volume", mapOf("volume" to pct))
                                NashaRelayService.pushNotificationPrefs()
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
                // 3B. SAVED CUSTOM TONES ON BOT SD CARD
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
                            Icon(Icons.Filled.MusicNote, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Saved on Bot SD Card",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryPurple
                                )
                                val statusSub = when {
                                    isUploadingTone -> "Uploading custom tone (max 10s)…"
                                    isLoadingSdTones -> "Checking bot SD card…"
                                    !sdToneState.reachable -> sdToneState.error ?: "Bot unreachable over LAN Wi-Fi"
                                    !sdToneState.mounted -> "No SD card mounted on ESP32-S3"
                                    else -> {
                                        val freeMb = sdToneState.freeBytes / (1024L * 1024L)
                                        "${sdToneState.tones.size} tone(s) · ${freeMb} MB free · max 10s"
                                    }
                                }
                                Text(
                                    text = statusSub,
                                    fontSize = 11.sp,
                                    color = textColor.copy(alpha = 0.7f)
                                )
                            }
                            IconButton(
                                enabled = !isLoadingSdTones && !isUploadingTone,
                                onClick = { refreshSdTones() }
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = "Refresh SD tones", tint = primaryPurple)
                            }
                        }

                        if (isUploadingTone) {
                            Spacer(Modifier.height(8.dp))
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = primaryPurple)
                        }

                        if (sdToneState.mounted && sdToneState.tones.isEmpty() && !isLoadingSdTones) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "No custom tones yet. Use 'Pick From Mobile' above to save up to a 10-second tone onto the bot's SD card.",
                                fontSize = 12.sp,
                                color = textColor.copy(alpha = 0.65f)
                            )
                        }

                        sdToneState.tones.forEach { tone ->
                            val isSelected = selectedCustomToneId == tone.id
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        color = if (isSelected) {
                                            if (isDark) Color(0xFF382952) else Color(0xFFEDE3FD)
                                        } else {
                                            if (isDark) Color(0xFF1F182B) else Color(0xFFF6F1FD)
                                        },
                                        shape = RoundedCornerShape(12.dp)
                                    )
                                    .clickable {
                                        selectedCustomToneId = tone.id
                                        selectedToneName = tone.name
                                        selectedToneUri = ""
                                        preferences.edit()
                                            .putString("notification_tone_name", tone.name)
                                            .putString("notification_tone_uri", "")
                                            .putString("notification_custom_tone_id", tone.id)
                                            .apply()
                                        NashaRelayService.pushNotificationPrefs()
                                        playPresetSound(tone.name, "", tone.id)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = tone.name,
                                        fontSize = 13.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isSelected) primaryPurple else textColor
                                    )
                                    val sec = String.format(Locale.US, "%.1f", tone.durationMs / 1000f)
                                    val kb = (tone.sizeBytes + 512) / 1024
                                    Text(
                                        text = "${sec}s · ${kb} KB${if (isSelected) " · Active" else ""}",
                                        fontSize = 11.sp,
                                        color = textColor.copy(alpha = 0.65f)
                                    )
                                }
                                IconButton(
                                    onClick = { playPresetSound(tone.name, "", tone.id) }
                                ) {
                                    Icon(Icons.Filled.PlayArrow, contentDescription = "Preview", tint = primaryPurple)
                                }
                                IconButton(
                                    onClick = { tonePendingDelete = tone }
                                ) {
                                    Icon(Icons.Filled.Delete, contentDescription = "Delete tone", tint = Color(0xFFEF4444))
                                }
                            }
                        }
                    }
                }

                tonePendingDelete?.let { target ->
                    AlertDialog(
                        onDismissRequest = { tonePendingDelete = null },
                        title = { Text("Delete Custom Tone?") },
                        text = { Text("Remove '${target.name}' from the bot SD card? If it's currently active, Nasha will switch back to LoveBot Chime.") },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    val delId = target.id
                                    tonePendingDelete = null
                                    notifScope.launch {
                                        val ip = CustomToneManager.resolveBotIp(context)
                                        val res = CustomToneManager.deleteToneOnBot(ip, delId)
                                        CustomToneManager.deleteCachedPcm(context, delId)
                                        // Also notify over relay in case bot switched network
                                        NashaRelayService.sendDeviceCommand("delete_tone", mapOf("id" to delId))
                                        res.fold(
                                            onSuccess = { updated ->
                                                sdToneState = updated
                                                LoveBotNotificationManager.clearCustomToneReferences(preferences, delId)
                                                if (selectedCustomToneId == delId) {
                                                    selectedCustomToneId = ""
                                                    selectedToneName = "LoveBot Chime"
                                                    selectedToneUri = ""
                                                }
                                                refreshCategoryToneState()
                                                NashaRelayService.pushNotificationPrefs()
                                                Toast.makeText(context, "Deleted '${target.name}' from SD card", Toast.LENGTH_SHORT).show()
                                            },
                                            onFailure = { err ->
                                                Toast.makeText(context, err.message ?: "Delete failed", Toast.LENGTH_SHORT).show()
                                                refreshSdTones()
                                            }
                                        )
                                    }
                                }
                            ) {
                                Text("Delete", color = Color(0xFFEF4444), fontWeight = FontWeight.Bold)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { tonePendingDelete = null }) {
                                Text("Cancel")
                            }
                        }
                    )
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
                            text = "Notification Categories & Separate Tunes",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = primaryPurple
                        )
                        Text(
                            text = "Assign a different tune to each alert type — changes sync immediately to ESP32.",
                            fontSize = 11.sp,
                            color = textColor.copy(alpha = 0.65f)
                        )

                        Spacer(Modifier.height(12.dp))

                        @Composable
                        fun CategoryTuneRow(
                            title: String,
                            subtitle: String,
                            catKey: String,
                            tonePair: Pair<String, String>,
                            checked: Boolean? = null,
                            onCheckedChange: ((Boolean) -> Unit)? = null
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = textColor)
                                        Text(subtitle, fontSize = 11.sp, color = textColor.copy(alpha = 0.65f))
                                    }
                                    if (checked != null && onCheckedChange != null) {
                                        Switch(
                                            checked = checked,
                                            onCheckedChange = onCheckedChange,
                                            colors = SwitchDefaults.colors(
                                                checkedThumbColor = Color.White,
                                                checkedTrackColor = primaryPurple
                                            )
                                        )
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(
                                            if (isDark) Color(0xFF332746) else Color(0xFFF3ECFD),
                                            RoundedCornerShape(12.dp)
                                        )
                                        .clickable { catTonePickerKey = catKey }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.MusicNote,
                                        contentDescription = null,
                                        tint = primaryPurple,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = tonePair.first.ifBlank { "LoveBot Chime" },
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = primaryPurple
                                        )
                                        Text(
                                            text = if (tonePair.second.isNotBlank()) "Custom SD tone · Tap to change" else "Tap to change tune",
                                            fontSize = 10.sp,
                                            color = textColor.copy(alpha = 0.65f)
                                        )
                                    }
                                    IconButton(
                                        onClick = { playPresetSound(tonePair.first, "", tonePair.second) },
                                        modifier = Modifier.size(30.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.PlayArrow,
                                            contentDescription = "Preview $title tune",
                                            tint = primaryPurple,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                            HorizontalDivider(color = borderColor.copy(alpha = 0.45f))
                        }

                        CategoryTuneRow(
                            title = "Reminders & Alarms",
                            subtitle = "Loops like an alarm with STOP button on ESP32",
                            catKey = LoveBotNotificationManager.CAT_REMINDER,
                            tonePair = catReminderTone,
                            checked = remindersAlerts,
                            onCheckedChange = {
                                remindersAlerts = it
                                preferences.edit().putBoolean("reminder_alerts", it).apply()
                                NashaRelayService.pushNotificationPrefs()
                            }
                        )

                        CategoryTuneRow(
                            title = "WhatsApp Notifications",
                            subtitle = "Separate tune for allowed WhatsApp messages",
                            catKey = LoveBotNotificationManager.CAT_WHATSAPP,
                            tonePair = catWhatsappTone
                        )

                        CategoryTuneRow(
                            title = "Missed Calls",
                            subtitle = "Separate tune for allowed missed calls",
                            catKey = LoveBotNotificationManager.CAT_MISSED_CALL,
                            tonePair = catMissedCallTone
                        )

                        CategoryTuneRow(
                            title = "Battery Low",
                            subtitle = "Get notified when LoveBot battery is low",
                            catKey = LoveBotNotificationManager.CAT_BATTERY,
                            tonePair = catBatteryTone,
                            checked = batteryAlerts,
                            onCheckedChange = {
                                batteryAlerts = it
                                preferences.edit().putBoolean("battery_alerts", it).apply()
                                NashaRelayService.pushNotificationPrefs()
                            }
                        )

                        Spacer(Modifier.height(6.dp))

                        SettingSwitchRow("Greeting & Morning Alerts", "Wake up with LoveBot wishes", greetingsAlerts, textColor, primaryPurple) {
                            greetingsAlerts = it
                            preferences.edit().putBoolean("greeting_alerts", it).apply()
                            NashaRelayService.pushNotificationPrefs()
                        }

                        SettingSwitchRow("Love Notes & Daily Surprises", "Heartwarming messages from LoveBot", loveNotesAlerts, textColor, primaryPurple) {
                            loveNotesAlerts = it
                            preferences.edit().putBoolean("love_notes_alerts", it).apply()
                            NashaRelayService.pushNotificationPrefs()
                        }

                        SettingSwitchRow("Heads-up Screen Popups", "Show floating banner when LoveBot speaks", headsUpPopup, textColor, primaryPurple) {
                            headsUpPopup = it
                            preferences.edit().putBoolean("heads_up_popup", it).apply()
                            NashaRelayService.pushNotificationPrefs()
                        }

                        SettingSwitchRow("Quiet Hours (Do Not Disturb)", "Mute non-urgent alerts during sleep", quietHours, textColor, primaryPurple) {
                            quietHours = it
                            preferences.edit().putBoolean("quiet_hours_enabled", it).apply()
                            NashaRelayService.pushNotificationPrefs()
                        }
                    }
                }

                // Per-category tune picker dialog
                catTonePickerKey?.let { activeCatKey ->
                    val catLabel = when (activeCatKey) {
                        LoveBotNotificationManager.CAT_REMINDER -> "Reminders & Alarms"
                        LoveBotNotificationManager.CAT_WHATSAPP -> "WhatsApp Notifications"
                        LoveBotNotificationManager.CAT_MISSED_CALL -> "Missed Calls"
                        LoveBotNotificationManager.CAT_BATTERY -> "Battery Low"
                        else -> "Notification"
                    }
                    val currentPair = when (activeCatKey) {
                        LoveBotNotificationManager.CAT_REMINDER -> catReminderTone
                        LoveBotNotificationManager.CAT_WHATSAPP -> catWhatsappTone
                        LoveBotNotificationManager.CAT_MISSED_CALL -> catMissedCallTone
                        LoveBotNotificationManager.CAT_BATTERY -> catBatteryTone
                        else -> selectedToneName to selectedCustomToneId
                    }
                    val builtInOptions = listOf(
                        "LoveBot Chime" to "",
                        "Sweet Bells" to "",
                        "Cyber Bubble" to "",
                        "Heartbeat Ping" to "",
                        "Gentle Whistle" to "",
                        "Cosmic Pulse" to "",
                        "Silent" to ""
                    )
                    val sdOptions = sdToneState.tones.map { it.name to it.id }
                    val allOptions = sdOptions + builtInOptions

                    AlertDialog(
                        onDismissRequest = { catTonePickerKey = null },
                        containerColor = cardBg,
                        titleContentColor = textColor,
                        title = { Text("Tune for $catLabel", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
                        text = {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 360.dp)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                allOptions.forEach { (tName, tCustomId) ->
                                    val isSel = (currentPair.first == tName && currentPair.second == tCustomId)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(
                                                if (isSel) {
                                                    if (isDark) Color(0xFF3A2A56) else Color(0xFFEDE3FD)
                                                } else Color.Transparent,
                                                RoundedCornerShape(10.dp)
                                            )
                                            .clickable {
                                                LoveBotNotificationManager.setCategoryTone(preferences, activeCatKey, tName, tCustomId)
                                                refreshCategoryToneState()
                                                NashaRelayService.pushNotificationPrefs()
                                                if (!tName.equals("Silent", ignoreCase = true)) {
                                                    playPresetSound(tName, "", tCustomId)
                                                }
                                                Toast.makeText(context, "$catLabel tune -> $tName (synced)", Toast.LENGTH_SHORT).show()
                                                catTonePickerKey = null
                                            }
                                            .padding(horizontal = 10.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = if (tCustomId.isNotBlank()) "$tName (SD)" else tName,
                                            fontSize = 13.sp,
                                            fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                            color = if (isSel) primaryPurple else textColor,
                                            modifier = Modifier.weight(1f)
                                        )
                                        if (isSel) {
                                            Icon(
                                                imageVector = Icons.Filled.CheckCircle,
                                                contentDescription = null,
                                                tint = primaryPurple,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { catTonePickerKey = null }) {
                                Text("Close", color = primaryPurple, fontWeight = FontWeight.Bold)
                            }
                        }
                    )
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
                            .putString("notification_custom_tone_id", selectedCustomToneId)
                            .putFloat("notification_tone_volume", toneVolume)
                            .putBoolean("greeting_alerts", greetingsAlerts)
                            .putBoolean("reminder_alerts", remindersAlerts)
                            .putBoolean("love_notes_alerts", loveNotesAlerts)
                            .putBoolean("battery_alerts", batteryAlerts)
                            .putBoolean("heads_up_popup", headsUpPopup)
                            .putBoolean("quiet_hours_enabled", quietHours)
                            .apply()
                        val synced = NashaRelayService.pushNotificationPrefs()
                        if (selectedToneUri.isNotBlank() && selectedCustomToneId.isBlank()) {
                            val parsedUri = runCatching { Uri.parse(selectedToneUri) }.getOrNull()
                            if (parsedUri != null) {
                                uploadCustomToneUri(parsedUri, selectedToneName)
                                return@Button
                            }
                        }
                        Toast.makeText(
                            context,
                            if (synced) "Notification preferences saved & synced to ESP32-S3! 🔔" else "Notification preferences saved! 🔔",
                            Toast.LENGTH_SHORT
                        ).show()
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

                Spacer(Modifier.height(10.dp))

                OutlinedButton(
                    onClick = {
                        val shown = LoveBotNotificationManager.showNotification(
                            context = context,
                            title = "LoveBot Test Alert",
                            body = "Notifications are working with tone: $selectedToneName",
                            category = NotificationCategory.GENERAL,
                            bypassPolicy = true,
                            forwardToBot = false
                        )
                        val sentBot = NashaRelayService.sendNotificationAlert(
                            title = "Test Alert",
                            body = "Tone: $selectedToneName"
                        )
                        Toast.makeText(
                            context,
                            when {
                                shown && sentBot -> "Test sent to phone & ESP32-S3!"
                                shown -> "Test shown on phone (bot offline)."
                                else -> "Grant notification permission first."
                            },
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(23.dp),
                    border = BorderStroke(1.dp, primaryPurple)
                ) {
                    Icon(Icons.Filled.Notifications, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Send Test Notification (Phone + Bot)", color = primaryPurple, fontWeight = FontWeight.SemiBold)
                }
            }

            CustomPage.CONTROL_MANAGER -> {
                ControlManagerSettingsSection(isDark = isDark)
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
