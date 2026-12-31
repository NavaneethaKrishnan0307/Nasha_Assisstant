package com.lovebot.connect.audio

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Lightweight transparent trampoline Activity that pops Android's one-tap
 * MediaProjection consent prompt directly, starts streaming via the auto-selected
 * transport (Local Wi-Fi UDP or Cloudflare Relay), and immediately auto-plays the
 * resolved YouTube `watch?v=...` URL once capture attaches.
 */
class AudioStreamPromptActivity : ComponentActivity() {

    private var targetUrl: String? = null
    private var targetPackage: String? = null
    private var launchedPrompt = false

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            Log.i(TAG, "MediaProjection granted — starting stream then opening YouTube")
            UniversalAudioCaptureManager.syncPreferencesAndPermissions(applicationContext)
            UniversalAudioCaptureManager.startStreamingWithProjection(
                applicationContext,
                result.resultCode,
                data
            )
            // Brief settle delay so AudioPlaybackCapture attaches before the first beat plays
            Handler(Looper.getMainLooper()).postDelayed({
                openTargetVideo()
                finish()
            }, 600L)
        } else {
            Log.w(TAG, "MediaProjection declined — opening YouTube directly on phone")
            openTargetVideo()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetUrl = intent.getStringExtra(EXTRA_YOUTUBE_URL)
        targetPackage = intent.getStringExtra(EXTRA_YOUTUBE_PACKAGE)

        if (savedInstanceState != null || launchedPrompt) return
        launchedPrompt = true

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (projectionManager == null) {
            openTargetVideo()
            finish()
            return
        }
        try {
            val captureIntent = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                projectionManager.createScreenCaptureIntent(
                    android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()
                )
            } else {
                projectionManager.createScreenCaptureIntent()
            }
            projectionLauncher.launch(captureIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not launch MediaProjection prompt: ${e.message}")
            openTargetVideo()
            finish()
        }
    }

    private fun openTargetVideo() {
        val url = targetUrl ?: return
        val pkg = targetPackage
        try {
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                if (!pkg.isNullOrBlank()) setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(viewIntent)
        } catch (_: Exception) {
            runCatching {
                startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    companion object {
        private const val TAG = "AudioStreamPrompt"
        const val EXTRA_YOUTUBE_URL = "extra_youtube_url"
        const val EXTRA_YOUTUBE_PACKAGE = "extra_youtube_package"

        fun createIntent(context: Context, youtubeUrl: String, youtubePackage: String?): Intent =
            Intent(context, AudioStreamPromptActivity::class.java).apply {
                putExtra(EXTRA_YOUTUBE_URL, youtubeUrl)
                if (!youtubePackage.isNullOrBlank()) putExtra(EXTRA_YOUTUBE_PACKAGE, youtubePackage)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            }
    }
}
