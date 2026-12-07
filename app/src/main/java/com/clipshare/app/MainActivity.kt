package com.clipshare.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.clipshare.app.databinding.ActivityMainBinding
import com.clipshare.app.databinding.DialogAccountsBinding
import com.clipshare.app.databinding.DialogSettingsBinding
import com.clipshare.app.databinding.ItemClipBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: AccountsStore
    private var currentVideoFile: File? = null
    private var isBusy = false

    private val urlRegex = Regex("""https?://[^\s"'<>]+""")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = AccountsStore(this)

        setupAutoPublishControls()
        setupButtons()
        refreshAccountsSummary()
        refreshHistory()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun setupAutoPublishControls() {
        binding.switchAutoPublish.isChecked = store.autoPublishOnShare
        binding.cbYouTube.isChecked = store.targetYouTube
        binding.cbInstagram.isChecked = store.targetInstagram
        binding.cbTikTok.isChecked = store.targetTikTok

        binding.switchAutoPublish.setOnCheckedChangeListener { _, checked ->
            store.autoPublishOnShare = checked
        }
        binding.cbYouTube.setOnCheckedChangeListener { _, checked ->
            store.targetYouTube = checked
        }
        binding.cbInstagram.setOnCheckedChangeListener { _, checked ->
            store.targetInstagram = checked
        }
        binding.cbTikTok.setOnCheckedChangeListener { _, checked ->
            store.targetTikTok = checked
        }
    }

    private fun refreshAccountsSummary() {
        val yt = if (store.isYouTubeConfigured()) "يوتيوب ✓" else "يوتيوب ✗"
        val ig = if (store.isInstagramConfigured()) "إنستغرام ✓" else "إنستغرام ✗"
        val tt = if (store.isTikTokConfigured()) "تيك توك ✓" else "تيك توك ✗"
        binding.tvAccountsSummary.text = "حالة الربط التلقائي:  $yt   |   $ig   |   $tt"
    }

    private fun setupButtons() {
        binding.btnAccounts.setOnClickListener {
            showAccountsSheet()
        }

        binding.btnSettings.setOnClickListener {
            showSettingsSheet()
        }

        binding.btnPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            val extracted = extractUrl(text)
            if (extracted != null) {
                binding.etUrl.setText(extracted)
            } else if (text.isNotBlank()) {
                binding.etUrl.setText(text.trim())
            } else {
                toast("الحافظة فارغة")
            }
        }

        binding.btnDownload.setOnClickListener {
            val raw = binding.etUrl.text?.toString().orEmpty()
            val url = extractUrl(raw)
            if (url == null) {
                toast("الرجاء إدخال رابط صحيح")
                return@setOnClickListener
            }
            startDownloadAndMaybePublish(url, triggerAutoPublish = store.autoPublishOnShare)
        }

        binding.btnAutoPublishNow.setOnClickListener {
            val file = currentVideoFile
            if (file == null || !file.exists()) {
                toast("لا يوجد مقطع محمّل حالياً")
                return@setOnClickListener
            }
            val caption = binding.etCaption.text?.toString().orEmpty()
            runAutoPublishFlow(file, caption)
        }

        binding.btnCopyCaption.setOnClickListener {
            copyCaptionToClipboard(showToast = true)
        }

        binding.btnPublishTikTok.setOnClickListener {
            publishManuallyToApp(
                platformName = "تيك توك",
                packageCandidates = listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill")
            )
        }

        binding.btnPublishInstagram.setOnClickListener {
            publishManuallyToApp(
                platformName = "إنستغرام",
                packageCandidates = listOf("com.instagram.android")
            )
        }

        binding.btnPublishYouTube.setOnClickListener {
            publishManuallyToApp(
                platformName = "يوتيوب",
                packageCandidates = listOf("com.google.android.youtube")
            )
        }

        binding.btnShareOther.setOnClickListener {
            shareToAnyApp()
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val url = extractUrl(sharedText)
            if (url != null) {
                binding.etUrl.setText(url)
                startDownloadAndMaybePublish(url, triggerAutoPublish = store.autoPublishOnShare)
            } else if (sharedText.isNotBlank()) {
                binding.etUrl.setText(sharedText)
                toast("لم يتم العثور على رابط صالح في النص المشارك")
            }
        }
    }

    private fun extractUrl(text: String): String? {
        return urlRegex.find(text)?.value?.trimEnd('.', ',', ')', ']')
    }

    private fun getClipsDir(): File {
        val base = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        val dir = File(base, "ClipShare")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun startDownloadAndMaybePublish(url: String, triggerAutoPublish: Boolean) {
        if (isBusy) {
            toast("يوجد عملية قيد التنفيذ حالياً...")
            return
        }

        isBusy = true
        binding.btnDownload.isEnabled = false
        binding.layoutProgress.visibility = View.VISIBLE
        binding.tvAutoPublishLog.visibility = View.GONE
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = "جاري تجهيز محرك التحميل..."

        lifecycleScope.launch {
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
                    rawUrl = url,
                    outputDir = clipsDir,
                    baseName = baseName
                ) { statusText, progress ->
                    binding.tvStatus.text = statusText
                    if (progress != null) {
                        binding.progressBar.isIndeterminate = false
                        binding.progressBar.progress = progress
                    } else {
                        binding.progressBar.isIndeterminate = true
                    }
                }

                // Save a copy to the public Gallery (Movies/ClipShare)
                withContext(Dispatchers.IO) {
                    saveCopyToGallery(result.file)
                }

                // Build clean caption + default hashtags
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
                    File(clipsDir, "${result.file.nameWithoutExtension}.txt").writeText(caption)
                }

                showActiveClip(result.file, caption)
                refreshHistory()

                // Auto-publish immediately if enabled and at least one selected platform is configured
                val hasConfiguredTarget =
                    (store.targetYouTube && store.isYouTubeConfigured()) ||
                    (store.targetInstagram && store.isInstagramConfigured()) ||
                    (store.targetTikTok && store.isTikTokConfigured())

                if (triggerAutoPublish && hasConfiguredTarget) {
                    isBusy = false
                    binding.btnDownload.isEnabled = true
                    runAutoPublishFlow(result.file, caption)
                    return@launch
                } else if (triggerAutoPublish && !hasConfiguredTarget) {
                    binding.tvStatus.text = "تم التحميل ✓ — لتمكين النشر التلقائي اربط حساباتك من زر (حساباتي)"
                    toast("تم التحميل! اربط حساباتك من (حساباتي) للنشر التلقائي")
                } else {
                    binding.layoutProgress.visibility = View.GONE
                    toast("تم تحميل المقطع بنجاح!")
                }
            } catch (e: Exception) {
                binding.progressBar.isIndeterminate = false
                binding.tvStatus.text = e.localizedMessage ?: "تعذر تحميل الرابط"
                toast("فشل التحميل — راجع الرسالة الظاهرة")
            } finally {
                isBusy = false
                binding.btnDownload.isEnabled = true
            }
        }
    }

    private fun runAutoPublishFlow(videoFile: File, caption: String) {
        if (isBusy) {
            toast("يوجد عملية قيد التنفيذ حالياً...")
            return
        }

        val targets = mutableListOf<String>()
        if (store.targetYouTube) targets.add("youtube")
        if (store.targetInstagram) targets.add("instagram")
        if (store.targetTikTok) targets.add("tiktok")

        if (targets.isEmpty()) {
            toast("اختر منصة واحدة على الأقل للنشر")
            return
        }

        isBusy = true
        binding.btnDownload.isEnabled = false
        binding.btnAutoPublishNow.isEnabled = false
        binding.layoutProgress.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true
        binding.tvAutoPublishLog.visibility = View.VISIBLE
        val logLines = mutableListOf<String>()

        fun appendLog(line: String) {
            logLines.add(line)
            binding.tvAutoPublishLog.text = logLines.joinToString("\n")
        }

        lifecycleScope.launch {
            try {
                for (platform in targets) {
                    when (platform) {
                        "youtube" -> {
                            try {
                                val res = DirectPublisher.publishToYouTube(store, videoFile, caption) {
                                    binding.tvStatus.text = it
                                }
                                appendLog("• $res")
                            } catch (e: Exception) {
                                appendLog("• يوتيوب ✗: ${e.localizedMessage}")
                            }
                        }
                        "instagram" -> {
                            try {
                                val res = DirectPublisher.publishToInstagram(store, videoFile, caption) {
                                    binding.tvStatus.text = it
                                }
                                appendLog("• $res")
                            } catch (e: Exception) {
                                appendLog("• إنستغرام ✗: ${e.localizedMessage}")
                            }
                        }
                        "tiktok" -> {
                            try {
                                val res = DirectPublisher.publishToTikTok(store, videoFile, caption) {
                                    binding.tvStatus.text = it
                                }
                                appendLog("• $res")
                            } catch (e: Exception) {
                                appendLog("• تيك توك ✗: ${e.localizedMessage}")
                            }
                        }
                    }
                }
                binding.tvStatus.text = "اكتملت عملية النشر التلقائي"
                toast("انتهت عملية النشر — راجع النتيجة")
            } finally {
                isBusy = false
                binding.btnDownload.isEnabled = true
                binding.btnAutoPublishNow.isEnabled = true
                binding.progressBar.isIndeterminate = false
                binding.progressBar.progress = 100
            }
        }
    }

    private fun showAccountsSheet() {
        val dialog = BottomSheetDialog(this)
        val ab = DialogAccountsBinding.inflate(layoutInflater)
        dialog.setContentView(ab.root)

        ab.etDefaultHashtags.setText(store.defaultHashtags)
        ab.etYtClientId.setText(store.ytClientId)
        ab.etYtClientSecret.setText(store.ytClientSecret)
        ab.etYtRefreshToken.setText(store.ytRefreshToken)

        ab.etIgAccountId.setText(store.igAccountId)
        ab.etIgAccessToken.setText(store.igAccessToken)

        ab.etTtAccessToken.setText(store.ttAccessToken)
        ab.etTtClientKey.setText(store.ttClientKey)
        ab.etTtClientSecret.setText(store.ttClientSecret)
        ab.etTtRefreshToken.setText(store.ttRefreshToken)
        ab.switchTtDirectPost.isChecked = store.ttDirectPost

        ab.btnSaveAccounts.setOnClickListener {
            store.defaultHashtags = ab.etDefaultHashtags.text?.toString().orEmpty()
            store.ytClientId = ab.etYtClientId.text?.toString().orEmpty()
            store.ytClientSecret = ab.etYtClientSecret.text?.toString().orEmpty()
            store.ytRefreshToken = ab.etYtRefreshToken.text?.toString().orEmpty()

            store.igAccountId = ab.etIgAccountId.text?.toString().orEmpty()
            store.igAccessToken = ab.etIgAccessToken.text?.toString().orEmpty()

            store.ttAccessToken = ab.etTtAccessToken.text?.toString().orEmpty()
            store.ttClientKey = ab.etTtClientKey.text?.toString().orEmpty()
            store.ttClientSecret = ab.etTtClientSecret.text?.toString().orEmpty()
            store.ttRefreshToken = ab.etTtRefreshToken.text?.toString().orEmpty()
            store.ttDirectPost = ab.switchTtDirectPost.isChecked

            refreshAccountsSummary()
            toast("تم حفظ إعدادات الحسابات بنجاح ✓")
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun showSettingsSheet() {
        val dialog = BottomSheetDialog(this)
        val sheetBinding = DialogSettingsBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)

        sheetBinding.tvCurrentVersion.text = "الإصدار الحالي: v${BuildConfig.VERSION_NAME}"

        if (VideoDownloader.hasInstagramCookies(this)) {
            sheetBinding.tvIgCookieStatus.text = "تم تسجيل الدخول لإنستغرام ✓ — التحميل مفعّل بالكامل"
        }

        sheetBinding.btnIgLogin.setOnClickListener {
            dialog.dismiss()
            startActivity(Intent(this, InstagramLoginActivity::class.java))
        }

        var latestRelease: ReleaseInfo? = null

        sheetBinding.btnCheckAppUpdate.setOnClickListener {
            sheetBinding.btnCheckAppUpdate.isEnabled = false
            sheetBinding.btnInstallAppUpdate.visibility = View.GONE
            sheetBinding.progressUpdate.visibility = View.VISIBLE
            sheetBinding.progressUpdate.isIndeterminate = true
            sheetBinding.tvUpdateStatus.text = "جاري البحث عن تحديثات على GitHub..."

            lifecycleScope.launch {
                try {
                    val release = AppUpdater.fetchLatestRelease()
                    latestRelease = release
                    sheetBinding.progressUpdate.visibility = View.GONE

                    if (AppUpdater.isNewerVersion(release.versionName, BuildConfig.VERSION_NAME)) {
                        val notesPreview = if (release.releaseNotes.isNotBlank()) {
                            "\n${release.releaseNotes.take(220)}"
                        } else ""
                        sheetBinding.tvUpdateStatus.text = "يتوفر إصدار جديد: ${release.tagName}!$notesPreview"
                        if (release.apkDownloadUrl != null) {
                            sheetBinding.btnInstallAppUpdate.visibility = View.VISIBLE
                            sheetBinding.btnInstallAppUpdate.text = "تحميل وتثبيت ${release.tagName}"
                        } else {
                            sheetBinding.tvUpdateStatus.append("\n(افتح صفحة GitHub لتحميل الملف)")
                        }
                    } else {
                        sheetBinding.tvUpdateStatus.text = "أنت تستخدم أحدث إصدار حالياً (v${BuildConfig.VERSION_NAME}) ✓"
                    }
                } catch (e: Exception) {
                    sheetBinding.progressUpdate.visibility = View.GONE
                    sheetBinding.tvUpdateStatus.text = "تعذر التحقق من التحديث: ${e.localizedMessage ?: "تأكد من الاتصال بالإنترنت"}"
                } finally {
                    sheetBinding.btnCheckAppUpdate.isEnabled = true
                }
            }
        }

        sheetBinding.btnInstallAppUpdate.setOnClickListener {
            val apkUrl = latestRelease?.apkDownloadUrl ?: return@setOnClickListener
            if (!AppUpdater.canInstallPackages(this)) {
                toast("الرجاء تفعيل (السماح بتثبيت التطبيقات من هذا المصدر) ثم أعد الضغط")
                AppUpdater.openInstallPermissionSettings(this)
                return@setOnClickListener
            }

            sheetBinding.btnInstallAppUpdate.isEnabled = false
            sheetBinding.btnCheckAppUpdate.isEnabled = false
            sheetBinding.progressUpdate.visibility = View.VISIBLE
            sheetBinding.progressUpdate.isIndeterminate = false
            sheetBinding.progressUpdate.progress = 0
            sheetBinding.tvUpdateStatus.text = "جاري تحميل التحديث: 0%"

            lifecycleScope.launch {
                try {
                    val apkFile = AppUpdater.downloadApk(this@MainActivity, apkUrl) { percent ->
                        sheetBinding.progressUpdate.progress = percent
                        sheetBinding.tvUpdateStatus.text = "جاري تحميل التحديث: $percent%"
                    }
                    sheetBinding.tvUpdateStatus.text = "اكتمل التحميل! جاري فتح شاشة التثبيت..."
                    AppUpdater.installApk(this@MainActivity, apkFile)
                } catch (e: Exception) {
                    sheetBinding.tvUpdateStatus.text = "فشل تحميل التحديث: ${e.localizedMessage}"
                    toast("فشل تحميل التحديث")
                } finally {
                    sheetBinding.btnInstallAppUpdate.isEnabled = true
                    sheetBinding.btnCheckAppUpdate.isEnabled = true
                }
            }
        }

        sheetBinding.btnSettingsUpdateEngine.setOnClickListener {
            dialog.dismiss()
            updateDownloaderEngine()
        }

        sheetBinding.btnOpenGithub.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(AppUpdater.RELEASES_PAGE_URL))
            startActivity(intent)
        }

        dialog.show()
    }

    private fun updateDownloaderEngine() {
        if (isBusy) {
            toast("انتظر انتهاء العملية الحالية...")
            return
        }
        isBusy = true
        binding.btnSettings.isEnabled = false
        binding.layoutProgress.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = "جاري تحديث محرك التحميل..."

        lifecycleScope.launch {
            try {
                val app = application as ClipShareApp
                app.engineReady.await()
                val status = withContext(Dispatchers.IO) {
                    YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
                }
                val msg = when (status) {
                    YoutubeDL.UpdateStatus.DONE -> "تم تحديث المحرك إلى أحدث إصدار!"
                    YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "المحرك محدث بالفعل لأحدث إصدار"
                    else -> "تعذر التحقق من التحديث"
                }
                binding.tvStatus.text = msg
                toast(msg)
            } catch (e: Exception) {
                binding.tvStatus.text = "فشل التحديث: ${e.localizedMessage}"
                toast("فشل تحديث المحرك")
            } finally {
                isBusy = false
                binding.btnSettings.isEnabled = true
                binding.progressBar.isIndeterminate = false
            }
        }
    }

    private fun showActiveClip(file: File, caption: String) {
        currentVideoFile = file
        binding.cardPublish.visibility = View.VISIBLE
        binding.tvClipMeta.text = caption.lineSequence().firstOrNull()?.take(80)?.ifBlank { file.name } ?: file.name
        binding.tvClipInfo.text = "الحجم: ${formatSize(file.length())} • محفوظ أيضاً في المعرض"
        binding.etCaption.setText(caption)

        lifecycleScope.launch {
            val thumb = withContext(Dispatchers.IO) { loadThumbnail(file) }
            if (thumb != null) {
                binding.ivThumb.setImageBitmap(thumb)
            } else {
                binding.ivThumb.setImageDrawable(null)
            }
        }
    }

    private fun publishManuallyToApp(platformName: String, packageCandidates: List<String>) {
        val file = currentVideoFile
        if (file == null || !file.exists()) {
            toast("لا يوجد مقطع محمّل حالياً")
            return
        }

        copyCaptionToClipboard(showToast = false)

        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        val caption = binding.etCaption.text?.toString().orEmpty()

        val installedPkg = packageCandidates.firstOrNull { pkg ->
            try {
                packageManager.getPackageInfo(pkg, 0)
                true
            } catch (_: Exception) {
                false
            }
        }

        if (installedPkg == null) {
            toast("تطبيق $platformName غير مثبت — سيتم فتح قائمة المشاركة")
            shareToAnyApp()
            return
        }

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            if (caption.isNotBlank()) {
                putExtra(Intent.EXTRA_TEXT, caption)
                putExtra(Intent.EXTRA_TITLE, caption.lineSequence().firstOrNull().orEmpty())
            }
            setPackage(installedPkg)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        try {
            if (caption.isNotBlank()) {
                toast("تم نسخ الوصف — الصقه في $platformName")
            }
            startActivity(shareIntent)
        } catch (_: Exception) {
            toast("تعذر فتح $platformName مباشرة — سيتم فتح قائمة المشاركة")
            shareToAnyApp()
        }
    }

    private fun shareToAnyApp() {
        val file = currentVideoFile
        if (file == null || !file.exists()) {
            toast("لا يوجد مقطع محمّل حالياً")
            return
        }

        copyCaptionToClipboard(showToast = false)
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        val caption = binding.etCaption.text?.toString().orEmpty()

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            if (caption.isNotBlank()) {
                putExtra(Intent.EXTRA_TEXT, caption)
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, "مشاركة المقطع عبر"))
    }

    private fun copyCaptionToClipboard(showToast: Boolean) {
        val caption = binding.etCaption.text?.toString().orEmpty().trim()
        if (caption.isNotBlank()) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Caption", caption))
            if (showToast) toast("تم نسخ الوصف")
        } else if (showToast) {
            toast("لا يوجد وصف لنسخه")
        }
    }

    private fun refreshHistory() {
        val clipsDir = getClipsDir()
        val videos = clipsDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase(Locale.US) in setOf("mp4", "mkv", "webm", "mov") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

        binding.layoutHistoryList.removeAllViews()
        if (videos.isEmpty()) {
            binding.tvEmptyHistory.visibility = View.VISIBLE
            return
        }

        binding.tvEmptyHistory.visibility = View.GONE
        val inflater = LayoutInflater.from(this)

        for (file in videos.take(15)) {
            val itemBinding = ItemClipBinding.inflate(inflater, binding.layoutHistoryList, false)
            val captionFile = File(clipsDir, "${file.nameWithoutExtension}.txt")
            val savedCaption = if (captionFile.exists()) captionFile.readText() else ""
            val title = savedCaption.lineSequence().firstOrNull()?.take(60)?.ifBlank { file.name } ?: file.name

            itemBinding.tvItemName.text = title
            itemBinding.tvItemSize.text = formatSize(file.length())

            lifecycleScope.launch {
                val thumb = withContext(Dispatchers.IO) { loadThumbnail(file) }
                if (thumb != null) itemBinding.ivItemThumb.setImageBitmap(thumb)
            }

            itemBinding.root.setOnClickListener {
                showActiveClip(file, savedCaption)
                toast("تم تحديد المقطع للنشر")
            }

            itemBinding.btnItemDelete.setOnClickListener {
                if (currentVideoFile?.absolutePath == file.absolutePath) {
                    currentVideoFile = null
                    binding.cardPublish.visibility = View.GONE
                }
                file.delete()
                if (captionFile.exists()) captionFile.delete()
                refreshHistory()
            }

            binding.layoutHistoryList.addView(itemBinding.root)
        }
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

    private fun loadThumbnail(file: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (_: Exception) {
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return "${DecimalFormat("0.0").format(mb)} MB"
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
