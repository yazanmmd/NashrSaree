package com.clipshare.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

object DirectPublisher {

    // =========================================================================
    // 1. YOUTUBE SHORTS (YouTube Data API v3 - Resumable Upload)
    // =========================================================================
    suspend fun publishToYouTube(
        store: AccountsStore,
        videoFile: File,
        caption: String,
        onStatus: (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        if (!store.isYouTubeConfigured()) {
            throw IllegalStateException("حساب يوتيوب غير مربوط — اربطه من (حساباتي)")
        }

        withContext(Dispatchers.Main) { onStatus("يوتيوب: جاري تجديد تصريح الدخول...") }
        val accessToken = refreshGoogleToken(store.ytClientId, store.ytClientSecret, store.ytRefreshToken)

        val rawTitle = caption.lineSequence().firstOrNull()?.trim().orEmpty()
            .ifBlank { "فيديو قصير #Shorts" }
        val finalTitle = (if (rawTitle.contains("#shorts", ignoreCase = true)) rawTitle else "$rawTitle #Shorts")
            .take(98)
        val finalDesc = if (caption.isNotBlank()) "$caption\n\n#Shorts" else "#Shorts"

        val metadataJson = JSONObject().apply {
            put("snippet", JSONObject().apply {
                put("title", finalTitle)
                put("description", finalDesc)
                put("categoryId", "22")
            })
            put("status", JSONObject().apply {
                put("privacyStatus", store.ytPrivacy.ifBlank { "public" })
                put("selfDeclaredMadeForKids", false)
            })
        }.toString()

        withContext(Dispatchers.Main) { onStatus("يوتيوب: جاري تهيئة الرفع...") }

        val initUrl = "https://www.googleapis.com/upload/youtube/v3/videos?uploadType=resumable&part=snippet,status"
        val initConn = (URL(initUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 20_000
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("X-Upload-Content-Length", videoFile.length().toString())
            setRequestProperty("X-Upload-Content-Type", "video/mp4")
        }
        initConn.outputStream.use { it.write(metadataJson.toByteArray(Charsets.UTF_8)) }

        val initCode = initConn.responseCode
        val uploadUrl = initConn.getHeaderField("Location")
        if (initCode !in 200..299 || uploadUrl.isNullOrBlank()) {
            val err = readError(initConn)
            initConn.disconnect()
            throw IllegalStateException("فشل تهيئة رفع يوتيوب ($initCode): ${err.take(180)}")
        }
        initConn.disconnect()

        withContext(Dispatchers.Main) { onStatus("يوتيوب: جاري رفع الفيديو...") }

        val putConn = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            setFixedLengthStreamingMode(videoFile.length())
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "video/mp4")
        }

        val total = videoFile.length()
        var sent = 0L
        var lastPct = -1
        FileInputStream(videoFile).use { input ->
            putConn.outputStream.use { out ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n == -1) break
                    out.write(buf, 0, n)
                    sent += n
                    if (total > 0) {
                        val pct = ((sent * 100) / total).toInt().coerceIn(0, 100)
                        if (pct != lastPct && pct % 5 == 0) {
                            lastPct = pct
                            withContext(Dispatchers.Main) { onStatus("يوتيوب: جاري الرفع $pct%...") }
                        }
                    }
                }
            }
        }

        val putCode = putConn.responseCode
        val respBody = if (putCode in 200..299) {
            putConn.inputStream.bufferedReader().use { it.readText() }
        } else {
            val err = readError(putConn)
            putConn.disconnect()
            throw IllegalStateException("فشل رفع يوتيوب ($putCode): ${err.take(180)}")
        }
        putConn.disconnect()

        val videoId = JSONObject(respBody).optString("id", "")
        "تم النشر على يوتيوب شورتس ✓ ($videoId)"
    }

    private fun refreshGoogleToken(clientId: String, clientSecret: String, refreshToken: String): String {
        val form = "client_id=${enc(clientId)}&client_secret=${enc(clientSecret)}&refresh_token=${enc(refreshToken)}&grant_type=refresh_token"
        val conn = (URL("https://oauth2.googleapis.com/token").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code !in 200..299) {
            val err = readError(conn)
            conn.disconnect()
            throw IllegalStateException("فشل تجديد توكن يوتيوب ($code): ${err.take(160)}")
        }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        return JSONObject(body).getString("access_token")
    }

    // =========================================================================
    // 2. INSTAGRAM REELS (Graph API v21.0 - Direct Resumable Upload to Meta)
    // =========================================================================
    suspend fun publishToInstagram(
        store: AccountsStore,
        videoFile: File,
        caption: String,
        onStatus: (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        if (!store.isInstagramConfigured()) {
            throw IllegalStateException("حساب إنستغرام غير مربوط — اربطه من (حساباتي)")
        }

        withContext(Dispatchers.Main) { onStatus("إنستغرام: جاري تهيئة الرفع المباشر لـ Meta...") }
        val createUrl = "https://graph.facebook.com/v21.0/${enc(store.igAccountId)}/media"
        val createForm = buildString {
            append("media_type=REELS")
            append("&upload_type=resumable")
            append("&caption=${enc(caption.take(2100))}")
            append("&share_to_feed=true")
            append("&access_token=${enc(store.igAccessToken)}")
        }

        val createResp = postForm(createUrl, createForm)
        val createJson = JSONObject(createResp)
        val creationId = createJson.optString("id")
        val uploadUri = createJson.optString("uri")
        if (creationId.isBlank() || uploadUri.isBlank()) {
            throw IllegalStateException("لم يُرجع إنستغرام رابط الرفع المباشر: ${createResp.take(180)}")
        }

        // Step 2: Upload MP4 bytes directly to Meta's rupload.facebook.com server
        withContext(Dispatchers.Main) { onStatus("إنستغرام: جاري رفع الفيديو مباشرة لإنستغرام...") }
        val fileSize = videoFile.length()
        val uploadConn = (URL(uploadUri).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(fileSize)
            connectTimeout = 30_000
            readTimeout = 180_000
            setRequestProperty("Authorization", "OAuth ${store.igAccessToken}")
            setRequestProperty("offset", "0")
            setRequestProperty("file_size", fileSize.toString())
            setRequestProperty("Content-Type", "application/octet-stream")
        }
        FileInputStream(videoFile).use { input ->
            uploadConn.outputStream.use { out ->
                input.copyTo(out, 32 * 1024)
            }
        }
        val uploadCode = uploadConn.responseCode
        if (uploadCode !in 200..299) {
            val err = readError(uploadConn)
            uploadConn.disconnect()
            throw IllegalStateException("فشل رفع الفيديو لإنستغرام ($uploadCode): ${err.take(180)}")
        }
        uploadConn.disconnect()

        // Step 3: Poll until Instagram finishes processing the video (up to 4 minutes)
        withContext(Dispatchers.Main) { onStatus("إنستغرام: جاري معالجة الفيديو...") }
        var ready = false
        var lastStatusCode = ""
        for (attempt in 1..60) {
            delay(4_000)
            val statusUrl = "https://graph.facebook.com/v21.0/$creationId?fields=status_code,status&access_token=${enc(store.igAccessToken)}"
            val statusJson = JSONObject(getUrl(statusUrl))
            val statusCode = statusJson.optString("status_code", "")
            lastStatusCode = statusCode
            when (statusCode) {
                "FINISHED", "PUBLISHED" -> {
                    ready = true
                    break
                }
                "ERROR", "EXPIRED" -> {
                    throw IllegalStateException("فشلت معالجة إنستغرام للفيديو: ${statusJson.optString("status")}")
                }
                else -> {
                    withContext(Dispatchers.Main) {
                        onStatus("إنستغرام: جاري المعالجة ($attempt/60)...")
                    }
                }
            }
        }
        if (!ready) {
            throw IllegalStateException("استغرقت معالجة إنستغرام وقتاً طويلاً ($lastStatusCode)")
        }

        withContext(Dispatchers.Main) { onStatus("إنستغرام: جاري النشر النهائي...") }
        val publishUrl = "https://graph.facebook.com/v21.0/${enc(store.igAccountId)}/media_publish"
        val publishForm = "creation_id=${enc(creationId)}&access_token=${enc(store.igAccessToken)}"
        val publishResp = postForm(publishUrl, publishForm)
        val mediaId = JSONObject(publishResp).optString("id", "")
        "تم النشر على إنستغرام ريلز ✓ ($mediaId)"
    }

    private fun uploadToTemporaryHost(videoFile: File): String {
        // Primary: litterbox.catbox.moe (free 1h temporary direct MP4 link)
        try {
            val url = uploadMultipart(
                endpoint = "https://litterbox.catbox.moe/resources/internals/api.php",
                fields = mapOf("reqtype" to "fileupload", "time" to "1h"),
                fileFieldName = "fileToUpload",
                file = videoFile
            ).trim()
            if (url.startsWith("http")) return url
        } catch (_: Exception) {
        }

        // Fallback: tmpfiles.org
        val resp = uploadMultipart(
            endpoint = "https://tmpfiles.org/api/v1/upload",
            fields = emptyMap(),
            fileFieldName = "file",
            file = videoFile
        )
        val rawUrl = JSONObject(resp).getJSONObject("data").getString("url")
        return rawUrl.replace("tmpfiles.org/", "tmpfiles.org/dl/")
    }

    // =========================================================================
    // 3. TIKTOK (Content Posting API v2)
    // =========================================================================
    suspend fun publishToTikTok(
        store: AccountsStore,
        videoFile: File,
        caption: String,
        onStatus: (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        if (!store.isTikTokConfigured()) {
            throw IllegalStateException("حساب تيك توك غير مربوط — اربطه من (حساباتي)")
        }

        val token = if (store.ttClientKey.isNotBlank() && store.ttClientSecret.isNotBlank() && store.ttRefreshToken.isNotBlank()) {
            withContext(Dispatchers.Main) { onStatus("تيك توك: جاري تجديد التوكن...") }
            refreshTikTokToken(store)
        } else {
            store.ttAccessToken
        }

        val fileSize = videoFile.length()
        val endpoint = if (store.ttDirectPost) {
            "https://open.tiktokapis.com/v2/post/publish/video/init/"
        } else {
            "https://open.tiktokapis.com/v2/post/publish/inbox/video/init/"
        }

        val payload = JSONObject().apply {
            if (store.ttDirectPost) {
                put("post_info", JSONObject().apply {
                    put("title", caption.take(2000).ifBlank { "فيديو جديد" })
                    put("privacy_level", "PUBLIC_TO_EVERYONE")
                })
            }
            put("source_info", JSONObject().apply {
                put("source", "FILE_UPLOAD")
                put("video_size", fileSize)
                put("chunk_size", fileSize)
                put("total_chunk_count", 1)
            })
        }.toString()

        withContext(Dispatchers.Main) { onStatus("تيك توك: جاري تهيئة الرفع...") }
        val initConn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 20_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        initConn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }

        val initCode = initConn.responseCode
        val initBody = if (initCode in 200..299) {
            initConn.inputStream.bufferedReader().use { it.readText() }
        } else {
            val err = readError(initConn)
            initConn.disconnect()
            throw IllegalStateException("فشل تهيئة تيك توك ($initCode): ${err.take(180)}")
        }
        initConn.disconnect()

        val initJson = JSONObject(initBody)
        val errObj = initJson.optJSONObject("error")
        if (errObj != null && errObj.optString("code", "ok") != "ok") {
            throw IllegalStateException("خطأ تيك توك: ${errObj.optString("message")}")
        }
        val uploadUrl = initJson.getJSONObject("data").getString("upload_url")

        withContext(Dispatchers.Main) { onStatus("تيك توك: جاري رفع الفيديو...") }
        val putConn = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            setFixedLengthStreamingMode(fileSize)
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("Content-Type", "video/mp4")
            setRequestProperty("Content-Range", "bytes 0-${fileSize - 1}/$fileSize")
        }
        FileInputStream(videoFile).use { input ->
            putConn.outputStream.use { out ->
                input.copyTo(out, 32 * 1024)
            }
        }
        val putCode = putConn.responseCode
        if (putCode !in 200..299) {
            val err = readError(putConn)
            putConn.disconnect()
            throw IllegalStateException("فشل رفع ملف تيك توك ($putCode): ${err.take(160)}")
        }
        putConn.disconnect()

        if (store.ttDirectPost) {
            "تم النشر المباشر على تيك توك ✓"
        } else {
            "تم إرسال المقطع إلى صندوق تيك توك (مسودة) ✓"
        }
    }

    private fun refreshTikTokToken(store: AccountsStore): String {
        val form = "client_key=${enc(store.ttClientKey)}&client_secret=${enc(store.ttClientSecret)}&grant_type=refresh_token&refresh_token=${enc(store.ttRefreshToken)}"
        val resp = postForm("https://open.tiktokapis.com/v2/oauth/token/", form)
        val json = JSONObject(resp)
        val newAccess = json.optString("access_token")
        val newRefresh = json.optString("refresh_token")
        if (newAccess.isBlank()) throw IllegalStateException("فشل تجديد توكن تيك توك: ${resp.take(160)}")
        store.ttAccessToken = newAccess
        if (newRefresh.isNotBlank()) store.ttRefreshToken = newRefresh
        return newAccess
    }

    // =========================================================================
    // HTTP Helpers
    // =========================================================================
    private fun postForm(url: String, formBody: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        conn.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = if (code in 200..299) {
            conn.inputStream.bufferedReader().use { it.readText() }
        } else {
            val err = readError(conn)
            conn.disconnect()
            throw IllegalStateException("HTTP $code: ${err.take(200)}")
        }
        conn.disconnect()
        return text
    }

    private fun getUrl(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
        }
        val code = conn.responseCode
        val text = if (code in 200..299) {
            conn.inputStream.bufferedReader().use { it.readText() }
        } else {
            val err = readError(conn)
            conn.disconnect()
            throw IllegalStateException("HTTP $code: ${err.take(200)}")
        }
        conn.disconnect()
        return text
    }

    private fun uploadMultipart(
        endpoint: String,
        fields: Map<String, String>,
        fileFieldName: String,
        file: File
    ): String {
        val boundary = "----NashrSaree${UUID.randomUUID()}"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }

        DataOutputStream(conn.outputStream).use { out ->
            for ((k, v) in fields) {
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"$k\"\r\n\r\n")
                out.writeBytes("$v\r\n")
            }
            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"$fileFieldName\"; filename=\"${file.name}\"\r\n")
            out.writeBytes("Content-Type: video/mp4\r\n\r\n")
            FileInputStream(file).use { input -> input.copyTo(out, 32 * 1024) }
            out.writeBytes("\r\n--$boundary--\r\n")
            out.flush()
        }

        val code = conn.responseCode
        val text = if (code in 200..299) {
            conn.inputStream.bufferedReader().use { it.readText() }
        } else {
            val err = readError(conn)
            conn.disconnect()
            throw IllegalStateException("فشل رفع الفيديو المؤقت ($code): ${err.take(180)}")
        }
        conn.disconnect()
        return text
    }

    private fun readError(conn: HttpURLConnection): String {
        return try {
            conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")
}
