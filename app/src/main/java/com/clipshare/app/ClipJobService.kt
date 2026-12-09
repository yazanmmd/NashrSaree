package com.clipshare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class JobUiState(
    val isRunning: Boolean = false,
    val statusText: String = "",
    val progress: Int? = null,
    val logLines: List<String> = emptyList(),
    val lastDownloadedFilePath: String? = null,
    val lastCaption: String = "",
    val pendingQueueCount: Int = 0
)

object JobStatusBus {
    private val _state = MutableStateFlow(JobUiState())
    val state: StateFlow<JobUiState> = _state

    fun update(transform: (JobUiState) -> JobUiState) {
        _state.value = transform(_state.value)
    }
}

sealed class ClipWorkItem {
    data class DownloadAndMaybePublish(val url: String, val autoPublish: Boolean) : ClipWorkItem()
    data class PublishOnly(val filePath: String, val caption: String) : ClipWorkItem()
}

class ClipJobService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workQueue = Channel<ClipWorkItem>(Channel.UNLIMITED)
    private var pendingCount = 0
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        private const val CHANNEL_ID = "nashr_saree_bg_jobs"
        private const val NOTIF_ID = 4041
        private const val DONE_NOTIF_ID = 4042

        const val EXTRA_MODE = "mode"
        const val MODE_DOWNLOAD = "download"
        const val MODE_PUBLISH = "publish"
        const val EXTRA_URL = "url"
        const val EXTRA_AUTO_PUBLISH = "auto_publish"
        const val EXTRA_FILE_PATH = "file_path"
        const val EXTRA_CAPTION = "caption"

        fun enqueueDownload(context: Context, url: String, autoPublish: Boolean) {
            val intent = Intent(context, ClipJobService::class.java).apply {
                putExtra(EXTRA_MODE, MODE_DOWNLOAD)
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_AUTO_PUBLISH, autoPublish)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun enqueuePublishOnly(context: Context, filePath: String, caption: String) {
            val intent = Intent(context, ClipJobService::class.java).apply {
                putExtra(EXTRA_MODE, MODE_PUBLISH)
                putExtra(EXTRA_FILE_PATH, filePath)
                putExtra(EXTRA_CAPTION, caption)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundCompat("جاري تجهيز العملية في الخلفية...", null)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NashrSaree::BgJobLock").apply {
            setReferenceCounted(false)
        }

        serviceScope.launch {
            for (item in workQueue) {
                try {
                    wakeLock?.acquire(15 * 60 * 1000L)
                    when (item) {
                        is ClipWorkItem.DownloadAndMaybePublish -> handleDownloadItem(item)
                        is ClipWorkItem.PublishOnly -> handlePublishOnlyItem(item)
                    }
                } finally {
                    pendingCount = (pendingCount - 1).coerceAtLeast(0)
                    JobStatusBus.update { it.copy(pendingQueueCount = pendingCount) }
                    if (pendingCount == 0) {
                        if (wakeLock?.isHeld == true) wakeLock?.release()
                        JobStatusBus.update { it.copy(isRunning = false) }
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat("جاري العمل في الخلفية...", null)
        if (intent != null) {
            val mode = intent.getStringExtra(EXTRA_MODE)
            val item: ClipWorkItem? = when (mode) {
                MODE_DOWNLOAD -> {
                    val url = intent.getStringExtra(EXTRA_URL).orEmpty()
                    val auto = intent.getBooleanExtra(EXTRA_AUTO_PUBLISH, true)
                    if (url.isNotBlank()) ClipWorkItem.DownloadAndMaybePublish(url, auto) else null
                }
                MODE_PUBLISH -> {
                    val path = intent.getStringExtra(EXTRA_FILE_PATH).orEmpty()
                    val cap = intent.getStringExtra(EXTRA_CAPTION).orEmpty()
                    if (path.isNotBlank()) ClipWorkItem.PublishOnly(path, cap) else null
                }
                else -> null
            }

            if (item != null) {
                pendingCount++
                JobStatusBus.update {
                    it.copy(
                        isRunning = true,
                        pendingQueueCount = pendingCount
                    )
                }
                workQueue.trySend(item)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun handleDownloadItem(item: ClipWorkItem.DownloadAndMaybePublish) {
        val store = AccountsStore(applicationContext)
        updateStatus("جاري تجهيز محرك التحميل...", null, clearLog = true)

        try {
            val app = application as ClipShareApp
            val initResult = app.engineReady.await()
            if (initResult.isFailure) {
                throw initResult.exceptionOrNull() ?: IllegalStateException("تعذر تشغيل محرك التحميل")
            }

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val clipsDir = getClipsDir()
            val baseName = "clip_$timestamp"

            val result = VideoDownloader.downloadVideo(
                context = applicationContext,
                rawUrl = item.url,
                outputDir = clipsDir,
                baseName = baseName
            ) { statusText, progress ->
                updateStatus(statusText, progress)
            }

            // Automatically remove music (keep human vocals only) before saving & publishing
            val finalVideoFile = if (store.removeMusicBeforePublish) {
                MusicRemover.removeMusicKeepVocals(applicationContext, result.file) { msg ->
                    updateStatus(msg, null)
                }
            } else {
                result.file
            }

            saveCopyToGallery(finalVideoFile)

            val caption = buildString {
                if (result.title.isNotBlank()) append(result.title)
                if (result.description.isNotBlank() && result.description != result.title) {
                    if (isNotEmpty()) append("\n\n")
                    append(result.description.take(280))
                }
                if (store.defaultHashtags.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append(store.defaultHashtags)
                }
            }

            if (caption.isNotBlank()) {
                File(clipsDir, "${finalVideoFile.nameWithoutExtension}.txt").writeText(caption)
            }

            JobStatusBus.update {
                it.copy(
                    lastDownloadedFilePath = finalVideoFile.absolutePath,
                    lastCaption = caption
                )
            }

            val hasConfiguredTarget =
                (store.targetYouTube && store.isYouTubeConfigured()) ||
                (store.targetInstagram && store.isInstagramConfigured()) ||
                (store.targetTikTok && store.isTikTokConfigured())

            if (item.autoPublish && hasConfiguredTarget) {
                runPublishing(store, finalVideoFile, caption)
            } else if (item.autoPublish) {
                val msg = "تم التحميل ✓ — اربط حساباتك من (حساباتي) للنشر التلقائي"
                updateStatus(msg, 100)
                showDoneNotification("تم تحميل المقطع", msg)
            } else {
                updateStatus("تم تحميل المقطع بنجاح ✓", 100)
                showDoneNotification("تم تحميل المقطع", "المقطع جاهز للنشر في التطبيق")
            }
        } catch (e: Exception) {
            val errMsg = e.localizedMessage ?: "تعذر إكمال العملية"
            JobStatusBus.update { it.copy(logLines = listOf("• خطأ: $errMsg")) }
            updateStatus("فشل: ${errMsg.take(120)}", null)
            showDoneNotification("فشل التحميل/المعالجة", errMsg.take(200))
        }
    }

    private suspend fun handlePublishOnlyItem(item: ClipWorkItem.PublishOnly) {
        val store = AccountsStore(applicationContext)
        val file = File(item.filePath)
        if (!file.exists()) {
            updateStatus("ملف الفيديو غير موجود", null, clearLog = true)
            return
        }
        updateStatus("جاري بدء النشر في الخلفية...", null, clearLog = true)
        runPublishing(store, file, item.caption)
    }

    private suspend fun runPublishing(store: AccountsStore, videoFile: File, caption: String) {
        val targets = mutableListOf<String>()
        if (store.targetYouTube) targets.add("youtube")
        if (store.targetInstagram) targets.add("instagram")
        if (store.targetTikTok) targets.add("tiktok")

        if (targets.isEmpty()) {
            updateStatus("لم يتم اختيار أي منصة للنشر", 100)
            return
        }

        val logs = mutableListOf<String>()

        for (platform in targets) {
            when (platform) {
                "youtube" -> {
                    try {
                        val res = DirectPublisher.publishToYouTube(store, videoFile, caption) {
                            updateStatus(it, null)
                        }
                        logs.add("• $res")
                    } catch (e: Exception) {
                        logs.add("• يوتيوب ✗: ${e.localizedMessage}")
                    }
                    JobStatusBus.update { it.copy(logLines = logs.toList()) }
                }
                "instagram" -> {
                    try {
                        val res = DirectPublisher.publishToInstagram(store, videoFile, caption) {
                            updateStatus(it, null)
                        }
                        logs.add("• $res")
                    } catch (e: Exception) {
                        logs.add("• إنستغرام ✗: ${e.localizedMessage}")
                    }
                    JobStatusBus.update { it.copy(logLines = logs.toList()) }
                }
                "tiktok" -> {
                    try {
                        val res = DirectPublisher.publishToTikTok(store, videoFile, caption) {
                            updateStatus(it, null)
                        }
                        logs.add("• $res")
                    } catch (e: Exception) {
                        logs.add("• تيك توك ✗: ${e.localizedMessage}")
                    }
                    JobStatusBus.update { it.copy(logLines = logs.toList()) }
                }
            }
        }

        val summary = logs.joinToString("\n")
        updateStatus("اكتملت عملية النشر التلقائي ✓", 100)
        showDoneNotification("اكتمل النشر التلقائي", summary.ifBlank { "تمت العملية" })
    }

    private fun updateStatus(text: String, progress: Int?, clearLog: Boolean = false) {
        JobStatusBus.update { state ->
            state.copy(
                isRunning = true,
                statusText = text,
                progress = progress,
                logLines = if (clearLog) emptyList() else state.logLines
            )
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildProgressNotification(text, progress))
    }

    private fun startForegroundCompat(text: String, progress: Int?) {
        val notification = buildProgressNotification(text, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildProgressNotification(text: String, progress: Int?): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("نشر سريع — يعمل في الخلفية")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)

        if (progress != null) {
            builder.setProgress(100, progress.coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun showDoneNotification(title: String, body: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(body.lineSequence().firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(DONE_NOTIF_ID, notif)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "التحميل والنشر في الخلفية",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعارات متابعة تحميل ونشر المقاطع في الخلفية"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun getClipsDir(): File {
        val base = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        val dir = File(base, "ClipShare")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun saveCopyToGallery(file: File) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/ClipShare")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return
            contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        } catch (_: Exception) {
        }
    }
}
