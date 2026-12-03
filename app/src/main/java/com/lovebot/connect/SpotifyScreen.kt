package com.lovebot.connect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

private val LightPurpleBack = Color(0xFFA78BFA)
private val SpotifyGreen = Color(0xFF1DB954)

@Composable
fun SpotifyScreen(
    isDarkMode: Boolean,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    val preferences = remember {
        context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
    }

    var spotifyAccessGranted by remember {
        mutableStateOf(preferences.getBoolean("spotify_access_granted", true))
    }
    var currentTrack by remember {
        mutableStateOf(preferences.getString("spotify_current_track", "No track playing") ?: "No track playing")
    }
    var currentArtist by remember {
        mutableStateOf(preferences.getString("spotify_current_artist", "Open Spotify to play music") ?: "Open Spotify to play music")
    }
    var currentAlbum by remember {
        mutableStateOf(preferences.getString("spotify_current_album", "Spotify Music") ?: "Spotify Music")
    }
    var isPlaying by remember {
        mutableStateOf(preferences.getBoolean("spotify_is_playing", false))
    }
    var syncedSong by remember {
        mutableStateOf(preferences.getString("lovebot_synced_song", null))
    }

    var customTrackInput by remember { mutableStateOf("") }
    var customArtistInput by remember { mutableStateOf("") }

    // Broadcast receiver for Spotify events
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                when (intent?.action) {
                    "com.spotify.music.metadatachanged" -> {
                        val track = intent.getStringExtra("track") ?: ""
                        val artist = intent.getStringExtra("artist") ?: ""
                        val album = intent.getStringExtra("album") ?: ""
                        if (track.isNotBlank()) {
                            currentTrack = track
                            currentArtist = artist
                            currentAlbum = album
                            preferences.edit()
                                .putString("spotify_current_track", track)
                                .putString("spotify_current_artist", artist)
                                .putString("spotify_current_album", album)
                                .apply()
                        }
                    }
                    "com.spotify.music.playbackstatechanged" -> {
                        val playing = intent.getBooleanExtra("playing", false)
                        isPlaying = playing
                        preferences.edit().putBoolean("spotify_is_playing", playing).apply()
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction("com.spotify.music.metadatachanged")
            addAction("com.spotify.music.playbackstatechanged")
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {}
        }
    }

    // Theme colors
    val backgroundColor = if (isDarkMode) Color(0xFF171221) else Color(0xFFFAF7FF)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val innerCardBg = if (isDarkMode) Color(0xFF332746) else Color(0xFFF3EBFC)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)
    val subtitleColor = if (isDarkMode) Color(0xFFC5B8D8) else Color(0xFF6B5C80)
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val primaryPurple = Color(0xFF6745A5)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        // Top bar with standard light purple back arrow
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            IconButton(onClick = onBackClick) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = LightPurpleBack,
                    modifier = Modifier.size(26.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Spotify Connect",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = textColor
                )
                Text(
                    text = "Stream & sync mobile music to LoveBot",
                    fontSize = 12.sp,
                    color = subtitleColor
                )
            }

            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(SpotifyGreen.copy(alpha = 0.15f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.MusicNote,
                    contentDescription = "Spotify",
                    tint = SpotifyGreen,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        // ------------------------------------------
        // 1. SPOTIFY ACCESS & SETUP CARD
        // ------------------------------------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .background(SpotifyGreen, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Filled.MusicNote,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(26.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Spotify Access",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = textColor
                        )
                        Text(
                            text = if (spotifyAccessGranted) "Access Active · Ready to sync" else "Grant access to link Spotify",
                            fontSize = 12.sp,
                            color = if (spotifyAccessGranted) SpotifyGreen else subtitleColor
                        )
                    }

                    Switch(
                        checked = spotifyAccessGranted,
                        onCheckedChange = { granted ->
                            spotifyAccessGranted = granted
                            preferences.edit().putBoolean("spotify_access_granted", granted).apply()
                            Toast.makeText(
                                context,
                                if (granted) "Spotify access granted! 🎵" else "Spotify access turned off",
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = SpotifyGreen
                        )
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = innerCardBg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = null,
                            tint = SpotifyGreen,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Tip: In the Spotify app, open Settings → turn ON \"Device Broadcast Status\" to allow song detection.",
                            fontSize = 11.sp,
                            color = textColor.copy(alpha = 0.85f),
                            lineHeight = 15.sp
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ------------------------------------------
        // 2. NOW PLAYING ON MOBILE PHONE
        // ------------------------------------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "LIVE SPOTIFY DETECTION",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = SpotifyGreen,
                        letterSpacing = 1.sp
                    )

                    Spacer(modifier = Modifier.weight(1f))

                    Surface(
                        color = if (isPlaying) SpotifyGreen.copy(alpha = 0.15f) else Color.Gray.copy(alpha = 0.15f),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = if (isPlaying) "Playing ▶" else "Paused ⏸",
                            color = if (isPlaying) SpotifyGreen else Color.Gray,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Animated music icon box
                    Box(
                        modifier = Modifier
                            .size(62.dp)
                            .background(
                                if (isPlaying) SpotifyGreen.copy(alpha = 0.2f) else innerCardBg,
                                RoundedCornerShape(16.dp)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isPlaying) {
                            EqualizerBars(color = SpotifyGreen)
                        } else {
                            Icon(
                                imageVector = Icons.Filled.MusicNote,
                                contentDescription = null,
                                tint = SpotifyGreen,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = currentTrack,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = textColor,
                            maxLines = 1
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = currentArtist,
                            fontSize = 13.sp,
                            color = subtitleColor,
                            maxLines = 1
                        )
                        if (currentAlbum.isNotBlank()) {
                            Text(
                                text = "Album: $currentAlbum",
                                fontSize = 11.sp,
                                color = subtitleColor.copy(alpha = 0.7f),
                                maxLines = 1
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Transmit live song button
                Button(
                    onClick = {
                        val trackToSync = if (currentTrack != "No track playing") currentTrack else "Love Melody"
                        val artistToSync = if (currentArtist != "Open Spotify to play music") currentArtist else "Spotify"
                        val fullSynced = "$trackToSync - $artistToSync"
                        syncedSong = fullSynced
                        preferences.edit()
                            .putString("lovebot_synced_song", fullSynced)
                            .putString("spotify_current_track", trackToSync)
                            .putString("spotify_current_artist", artistToSync)
                            .apply()
                        Toast.makeText(context, "Transmitted \"$trackToSync\" to LoveBot! 🎵", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = SpotifyGreen)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Send Detected Song to LoveBot 🎵",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ------------------------------------------
        // 3. SELECT / SEARCH ANY SONG MANUALLY
        // ------------------------------------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                        contentDescription = null,
                        tint = primaryPurple,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Choose or Search Song for LoveBot",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Quick presets
                Text(
                    text = "Tap a favorite to quickly select:",
                    fontSize = 12.sp,
                    color = subtitleColor
                )

                Spacer(modifier = Modifier.height(8.dp))

                val presets = listOf(
                    "Sweet Love Melody" to "LoveBot Romance",
                    "Lofi Midnight Chill" to "LoveBot Beats",
                    "Happy Rhythm Walk" to "Upbeat Vibes",
                    "Warm Acoustic Hug" to "Gentle Melodies",
                    "Cyber Heartbeat" to "Robot Synthwave"
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    presets.forEach { (title, artist) ->
                        val isSelected = currentTrack == title
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (isSelected) primaryPurple else innerCardBg,
                            border = BorderStroke(1.dp, if (isSelected) primaryPurple else borderColor),
                            modifier = Modifier.clickable {
                                customTrackInput = title
                                customArtistInput = artist
                                currentTrack = title
                                currentArtist = artist
                                preferences.edit()
                                    .putString("spotify_current_track", title)
                                    .putString("spotify_current_artist", artist)
                                    .apply()
                            }
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                Text(
                                    text = title,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isSelected) Color.White else textColor
                                )
                                Text(
                                    text = artist,
                                    fontSize = 10.sp,
                                    color = if (isSelected) Color.White.copy(alpha = 0.8f) else subtitleColor
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Custom Track Input
                OutlinedTextField(
                    value = customTrackInput,
                    onValueChange = { customTrackInput = it },
                    label = { Text("Song Title") },
                    placeholder = { Text("e.g. Perfect, Starboy, Shape of You") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = primaryPurple,
                        unfocusedBorderColor = borderColor,
                        focusedContainerColor = innerCardBg,
                        unfocusedContainerColor = innerCardBg,
                        focusedTextColor = textColor,
                        unfocusedTextColor = textColor
                    )
                )

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedTextField(
                    value = customArtistInput,
                    onValueChange = { customArtistInput = it },
                    label = { Text("Artist / Singer") },
                    placeholder = { Text("e.g. Ed Sheeran, The Weeknd") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = primaryPurple,
                        unfocusedBorderColor = borderColor,
                        focusedContainerColor = innerCardBg,
                        unfocusedContainerColor = innerCardBg,
                        focusedTextColor = textColor,
                        unfocusedTextColor = textColor
                    )
                )

                Spacer(modifier = Modifier.height(12.dp))

                Button(
                    onClick = {
                        val trackName = customTrackInput.ifBlank { "Custom Melody" }
                        val artistName = customArtistInput.ifBlank { "LoveBot Music" }
                        val full = "$trackName - $artistName"
                        syncedSong = full
                        currentTrack = trackName
                        currentArtist = artistName
                        preferences.edit()
                            .putString("lovebot_synced_song", full)
                            .putString("spotify_current_track", trackName)
                            .putString("spotify_current_artist", artistName)
                            .apply()
                        Toast.makeText(context, "Transmitted \"$trackName\" to LoveBot! 🎵", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                    shape = RoundedCornerShape(23.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Transmit Custom Song to LoveBot",
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ------------------------------------------
        // 4. LOVEBOT STATUS & SPOTIFY APP LAUNCHER
        // ------------------------------------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "🤖 LoveBot Active Sound",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = if (syncedSong != null)
                        "Currently playing on LoveBot: $syncedSong 🎶"
                    else
                        "No song synced yet. Tap any send button above to transmit a song to LoveBot.",
                    fontSize = 13.sp,
                    color = if (syncedSong != null) SpotifyGreen else subtitleColor,
                    fontWeight = if (syncedSong != null) FontWeight.Bold else FontWeight.Normal
                )

                Spacer(modifier = Modifier.height(14.dp))

                // Launch Spotify App button
                OutlinedButton(
                    onClick = {
                        try {
                            val spotifyIntent = context.packageManager.getLaunchIntentForPackage("com.spotify.music")
                            if (spotifyIntent != null) {
                                context.startActivity(spotifyIntent)
                            } else {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://open.spotify.com")))
                            }
                        } catch (_: Exception) {
                            Toast.makeText(context, "Unable to launch Spotify app", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(1.5.dp, SpotifyGreen)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        tint = SpotifyGreen,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Open Spotify App 🎧",
                        color = SpotifyGreen,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun EqualizerBars(color: Color) {
    val infiniteTransition = rememberInfiniteTransition(label = "equalizer")

    val bar1 by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(
            animation = tween(400, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "bar1"
    )

    val bar2 by infiniteTransition.animateFloat(
        initialValue = 0.8f,
        targetValue = 0.25f,
        animationSpec = infiniteRepeatable(
            animation = tween(320, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "bar2"
    )

    val bar3 by infiniteTransition.animateFloat(
        initialValue = 0.4f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(480, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "bar3"
    )

    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.Bottom,
        modifier = Modifier.height(28.dp)
    ) {
        Box(
            modifier = Modifier
                .width(5.dp)
                .fillMaxHeight(bar1)
                .background(color, RoundedCornerShape(2.dp))
        )
        Box(
            modifier = Modifier
                .width(5.dp)
                .fillMaxHeight(bar2)
                .background(color, RoundedCornerShape(2.dp))
        )
        Box(
            modifier = Modifier
                .width(5.dp)
                .fillMaxHeight(bar3)
                .background(color, RoundedCornerShape(2.dp))
        )
    }
}
