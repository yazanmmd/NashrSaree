package com.clipshare.app

import android.content.Context
import android.webkit.CookieManager
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class DownloadResult(
    val file: File,
    val title: String,
    val description: String
)

object VideoDownloader {

    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    fun getInstagramCookiesFile(context: Context): File {
        return File(context.filesDir, "instagram_cookies.txt")
    }

    fun hasInstagramCookies(context: Context): Boolean {
        val f = getInstagramCookiesFile(context)
        return f.exists() && f.length() > 50 && f.readText().contains("sessionid")
    }

    fun exportWebViewInstagramCookies(context: Context): Boolean {
        val cm = CookieManager.getInstance()
        val cookieStr = cm.getCookie("https://www.instagram.com").orEmpty()
        if (!cookieStr.contains("sessionid=")) return false

        val sb = StringBuilder()
        sb.appendLine("# Netscape HTTP Cookie File")
        val expiry = (System.currentTimeMillis() / 1000L) + 86400L * 180L
        cookieStr.split(";").forEach { pair ->
            val trimmed = pair.trim()
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx > 0) {
                val name = trimmed.substring(0, eqIdx).trim()
                val value = trimmed.substring(eqIdx + 1).trim()
                sb.appendLine(".instagram.com\tTRUE\t/\tTRUE\t$expiry\t$name\t$value")
            }
        }
        getInstagramCookiesFile(context).writeText(sb.toString())
        return true
    }

    suspend fun downloadVideo(
        context: Context,
        rawUrl: String,
        outputDir: File,
        baseName: String,
        onStatus: (String, Int?) -> Unit
    ): DownloadResult = withContext(Dispatchers.IO) {
        val cleanUrl = rawUrl.trim()
        val lower = cleanUrl.lowercase()

        // 1. Fast path for TikTok via TikWM (instant HD no-watermark)
        if (lower.contains("tiktok.com")) {
            try {
                withContext(Dispatchers.Main) { onStatus("جاري تحميل مقطع تيك توك بدون علامة مائية...", null) }
                val tikResult = downloadFromTikWm(cleanUrl, outputDir, baseName, onStatus)
                if (tikResult != null) return@withContext tikResult
            } catch (_: Exception) {
                // Fall back to yt-dlp
            }
        }

        // 2. For Instagram, try yt-dlp with cookies (if saved) + mobile headers; also fallback to direct HTML/embed extraction
        if (lower.contains("instagram.com") || lower.contains("instagr.am")) {
            val errors = mutableListOf<String>()

            // Attempt A: yt-dlp (with cookies if user logged in)
            try {
                return@withContext downloadWithYtDlp(
                    context = context,
                    url = cleanUrl,
                    outputDir = outputDir,
                    baseName = baseName,
                    isInstagram = true,
                    onStatus = onStatus
                )
            } catch (e: Exception) {
                errors.add("yt-dlp: ${e.localizedMessage}")
            }

            // Attempt B: Direct Instagram embed/page scrape fallback
            try {
                withContext(Dispatchers.Main) { onStatus("جاري المحاولة بالمحرك البديل لإنستغرام...", null) }
                val igResult = downloadInstagramEmbedFallback(context, cleanUrl, outputDir, baseName, onStatus)
                if (igResult != null) return@withContext igResult
            } catch (e: Exception) {
                errors.add("IG-Fallback: ${e.localizedMessage}")
            }

            val hint = if (!hasInstagramCookies(context)) {
                "\n\nنصيحة: افتح (الإعدادات ← تسجيل دخول إنستغرام للتحميل) مرة واحدة وسيعمل التحميل من إنستغرام 100%."
            } else {
                "\n\nجرّب تحديث محرك التحميل من الإعدادات أو أعد تسجيل دخول إنستغرام."
            }
            throw IllegalStateException("تعذر تحميل مقطع إنستغرام.$hint\n\n(${errors.joinToString(" | ").take(200)})")
        }

        // 3. YouTube & all other platforms via yt-dlp
        return@withContext downloadWithYtDlp(
            context = context,
            url = cleanUrl,
            outputDir = outputDir,
            baseName = baseName,
            isInstagram = false,
            onStatus = onStatus
        )
    }

    private suspend fun downloadWithYtDlp(
        context: Context,
        url: String,
        outputDir: File,
        baseName: String,
        isInstagram: Boolean,
        onStatus: (String, Int?) -> Unit
    ): DownloadResult {
        val outputTemplate = File(outputDir, "$baseName.%(ext)s").absolutePath
        val cookiesFile = getInstagramCookiesFile(context)

        var title = ""
        var description = ""
        try {
            withContext(Dispatchers.Main) { onStatus("جاري جلب معلومات المقطع...", null) }
            val infoReq = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--user-agent", MOBILE_UA)
                if (isInstagram && cookiesFile.exists() && cookiesFile.length() > 50) {
                    addOption("--cookies", cookiesFile.absolutePath)
                }
            }
            val info = YoutubeDL.getInstance().getInfo(infoReq)
            title = info.title.orEmpty().trim()
            description = info.description.orEmpty().trim()
        } catch (_: Exception) {
            // Best-effort metadata
        }

        val request = YoutubeDLRequest(url).apply {
            addOption("-f", "bv*[ext=mp4]+ba[ext=m4a]/bv*+ba/b[ext=mp4]/b")
            addOption("-S", "res:1080,vcodec:h264,acodec:m4a")
            addOption("--merge-output-format", "mp4")
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--user-agent", MOBILE_UA)
            addOption("-o", outputTemplate)
            if (isInstagram && cookiesFile.exists() && cookiesFile.length() > 50) {
                addOption("--cookies", cookiesFile.absolutePath)
            }
        }

        withContext(Dispatchers.Main) { onStatus("جاري تحميل المقطع...", 0) }

        YoutubeDL.getInstance().execute(request) { progress, etaInSeconds, _ ->
            if (progress >= 0f) {
                val pct = progress.toInt().coerceIn(0, 100)
                val etaText = if (etaInSeconds > 0) " (${etaInSeconds}ث)" else ""
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    onStatus("جاري التحميل: $pct%$etaText", pct)
                }
            }
        }

        val downloadedFile = outputDir.listFiles()
            ?.filter { it.name.startsWith(baseName) && it.isFile && it.length() > 0 }
            ?.maxByOrNull { it.lastModified() }
            ?: throw IllegalStateException("لم يتم العثور على ملف الفيديو بعد التحميل")

        return DownloadResult(downloadedFile, title, description)
    }

    private suspend fun downloadFromTikWm(
        url: String,
        outputDir: File,
        baseName: String,
        onStatus: (String, Int?) -> Unit
    ): DownloadResult? {
        val apiUrl = "https://www.tikwm.com/api/?url=${URLEncoder.encode(url, "UTF-8")}&hd=1"
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", MOBILE_UA)
        }
        if (conn.responseCode != 200) {
            conn.disconnect()
            return null
        }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()

        val json = JSONObject(body)
        if (json.optInt("code", -1) != 0) return null
        val data = json.optJSONObject("data") ?: return null
        val playUrl = data.optString("hdplay")
        if (playUrl.isBlank()) return null

        val title = data.optString("title", "").trim()
        val outFile = File(outputDir, "$baseName.mp4")
        downloadDirectUrl(playUrl, outFile, null, onStatus)
        return DownloadResult(outFile, title, "")
    }

    private suspend fun downloadInstagramEmbedFallback(
        context: Context,
        url: String,
        outputDir: File,
        baseName: String,
        onStatus: (String, Int?) -> Unit
    ): DownloadResult? {
        val cleanBase = url.substringBefore("?").trimEnd('/')
        val embedUrl = "$cleanBase/embed/captioned/"
        val cookieHeader = CookieManager.getInstance().getCookie("https://www.instagram.com").orEmpty()

        val conn = (URL(embedUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", MOBILE_UA)
            if (cookieHeader.isNotBlank()) {
                setRequestProperty("Cookie", cookieHeader)
            }
        }
        if (conn.responseCode != 200) {
            conn.disconnect()
            return null
        }
        val html = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()

        val videoUrlRegex = Regex(""""video_url"\s*:\s*"([^"]+)"""")
        val match = videoUrlRegex.find(html) ?: return null
        val rawVideoUrl = match.groupValues[1]
            .replace("\\u0026", "&")
            .replace("\\/", "/")

        if (!rawVideoUrl.startsWith("http")) return null

        val outFile = File(outputDir, "$baseName.mp4")
        downloadDirectUrl(rawVideoUrl, outFile, cookieHeader.ifBlank { null }, onStatus)
        return DownloadResult(outFile, "", "")
    }

    private suspend fun downloadDirectUrl(
        fileUrl: String,
        outFile: File,
        cookieHeader: String?,
        onStatus: (String, Int?) -> Unit
    ) {
        val conn = (URL(fileUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", MOBILE_UA)
            if (cookieHeader != null) setRequestProperty("Cookie", cookieHeader)
        }
        if (conn.responseCode !in 200..299) {
            conn.disconnect()
            throw IllegalStateException("HTTP ${conn.responseCode}")
        }

        val total = conn.contentLengthLong
        var readTotal = 0L
        var lastPct = -1

        conn.inputStream.use { input ->
            FileOutputStream(outFile).use { output ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n == -1) break
                    output.write(buf, 0, n)
                    readTotal += n
                    if (total > 0) {
                        val pct = ((readTotal * 100) / total).toInt().coerceIn(0, 100)
                        if (pct != lastPct) {
                            lastPct = pct
                            withContext(Dispatchers.Main) {
                                onStatus("جاري التحميل: $pct%", pct)
                            }
                        }
                    }
                }
            }
        }
        conn.disconnect()
    }
}
