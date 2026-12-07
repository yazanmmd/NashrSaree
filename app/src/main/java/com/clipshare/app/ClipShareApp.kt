package com.clipshare.app

import android.app.Application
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
            } catch (e: Exception) {
                Log.e("ClipShareApp", "Failed to initialize engine", e)
                engineReady.complete(Result.failure(e))
            }
        }
    }
}
