package com.clipshare.app

import android.app.Application
import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ClipShareApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val engineReady = CompletableDeferred<Result<Unit>>()

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            try {
                YoutubeDL.getInstance().init(this@ClipShareApp)
                FFmpeg.getInstance().init(this@ClipShareApp)
                engineReady.complete(Result.success(Unit))

                // Silently keep yt-dlp fresh (once every 3 days)
                val prefs = getSharedPreferences("engine_meta", Context.MODE_PRIVATE)
                val lastCheck = prefs.getLong("last_ytdlp_update", 0L)
                val threeDaysMs = 3L * 24 * 60 * 60 * 1000
                if (System.currentTimeMillis() - lastCheck > threeDaysMs) {
                    try {
                        YoutubeDL.getInstance().updateYoutubeDL(
                            this@ClipShareApp,
                            YoutubeDL.UpdateChannel.STABLE
                        )
                        prefs.edit().putLong("last_ytdlp_update", System.currentTimeMillis()).apply()
                    } catch (e: Exception) {
                        Log.w("ClipShareApp", "Background yt-dlp update skipped: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                Log.e("ClipShareApp", "Failed to initialize engine", e)
                engineReady.complete(Result.failure(e))
            }
        }
    }
}
