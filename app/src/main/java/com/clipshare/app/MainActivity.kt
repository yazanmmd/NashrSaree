package com.clipshare.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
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
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: AccountsStore
    private var currentVideoFile: File? = null
    private var pendingSharedUrl: String? = null
    private var lastRenderedFilePath: String? = null

    private val urlRegex = Regex("""https?://[^\s"'<>]+""")

    companion object {
        private const val ACCESS_CODE = "Teletabez"
    }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = AccountsStore(this)

        setupAccessGate()
        setupAutoPublishControls()
        setupButtons()
        observeBackgroundJobs()
        refreshAccountsSummary()
        refreshHistory()

        if (store.isAccessUnlocked) {
            requestNotificationPermissionIfNeeded()
            handleIncomingIntent(intent)
        } else {
            capturePendingShare(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (store.isAccessUnlocked) {
            handleIncomingIntent(intent)
        } else {
            capturePendingShare(intent)
            toast("الرجاء إدخال رمز الدخول أولاً")
        }
    }

    private fun setupAccessGate() {
        if (store.isAccessUnlocked) {
            binding.layoutAccessGate.visibility = View.GONE
            binding.mainContentScroll.visibility = View.VISIBLE
            return
        }

        binding.layoutAccessGate.visibility = View.VISIBLE
        binding.mainContentScroll.visibility = View.INVISIBLE

        binding.btnUnlockApp.setOnClickListener {
            val entered = binding.etAccessCode.text?.toString()?.trim().orEmpty()
            if (entered == ACCESS_CODE) {
                store.isAccessUnlocked = true
                binding.tvAccessError.visibility = View.GONE
                binding.layoutAccessGate.visibility = View.GONE
                binding.mainContentScroll.visibility = View.VISIBLE
                toast("تم تفعيل التطبيق بنجاح ✓")
                requestNotificationPermissionIfNeeded()

                pendingSharedUrl?.let { url ->
                    pendingSharedUrl = null
                    binding.etUrl.setText(url)
                    enqueueDownload(url)
                }
            } else {
                binding.tvAccessError.visibility = View.VISIBLE
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun observeBackgroundJobs() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                JobStatusBus.state.collect { state ->
                    if (state.statusText.isNotBlank() || state.isRunning) {
                        binding.layoutProgress.visibility = View.VISIBLE
                        val queueSuffix = if (state.pendingQueueCount > 1) {
                            " (في الانتظار: ${state.pendingQueueCount - 1})"
                        } else ""
                        binding.tvStatus.text = "${state.statusText}$queueSuffix"

                        if (state.isRunning) {
                            if (state.progress != null) {
                                binding.progressBar.isIndeterminate = false
                                binding.progressBar.progress = state.progress
                            } else {
                                binding.progressBar.isIndeterminate = true
                            }
                        } else {
                            binding.progressBar.isIndeterminate = false
                            binding.progressBar.progress = state.progress ?: 100
                        }
                    }

                    if (state.logLines.isNotEmpty()) {
                        binding.tvAutoPublishLog.visibility = View.VISIBLE
                        binding.tvAutoPublishLog.text = state.logLines.joinToString("\n")
                    } else {
                        binding.tvAutoPublishLog.visibility = View.GONE
                    }

                    val path = state.lastDownloadedFilePath
                    if (path != null && path != lastRenderedFilePath) {
                        val f = File(path)
                        if (f.exists()) {
                            lastRenderedFilePath = path
                            showActiveClip(f, state.lastCaption)
                            refreshHistory()
                        }
                    }
                }
            }
        }
    }

    private fun setupAutoPublishControls() {
        binding.switchAutoPublish.isChecked = store.autoPublishOnShare
        binding.switchRemoveMusic.isChecked = store.removeMusicBeforePublish
        binding.cbYouTube.isChecked = store.targetYouTube
        binding.cbInstagram.isChecked = store.targetInstagram
        binding.cbTikTok.isChecked = store.targetTikTok

        binding.switchAutoPublish.setOnCheckedChangeListener { _, checked ->
            store.autoPublishOnShare = checked
        }
        binding.switchRemoveMusic.setOnCheckedChangeListener { _, checked ->
            store.removeMusicBeforePublish = checked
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
            enqueueDownload(url)
        }

        binding.btnAutoPublishNow.setOnClickListener {
            val file = currentVideoFile
            if (file == null || !file.exists()) {
                toast("لا يوجد مقطع محمّل حالياً")
                return@setOnClickListener
            }
            val caption = binding.etCaption.text?.toString().orEmpty()
            ClipJobService.enqueuePublishOnly(this, file.absolutePath, caption)
            toast("بدأ النشر في الخلفية — يمكنك الخروج من التطبيق!")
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

    private fun capturePendingShare(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val url = extractUrl(sharedText)
            if (url != null) pendingSharedUrl = url
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val url = extractUrl(sharedText)
            if (url != null) {
                binding.etUrl.setText(url)
                enqueueDownload(url)
            } else if (sharedText.isNotBlank()) {
                binding.etUrl.setText(sharedText)
                toast("لم يتم العثور على رابط صالح في النص المشارك")
            }
        }
    }

    private fun enqueueDownload(url: String) {
        ClipJobService.enqueueDownload(this, url, store.autoPublishOnShare)
        toast("بدأ التحميل والنشر في الخلفية — يمكنك الخروج من التطبيق!")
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
