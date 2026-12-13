package com.clipshare.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

object MusicRemover {

    private const val HF_SPACE_BASE = "https://r3gm-audio-separator.hf.space"

    suspend fun removeMusicKeepVocals(
        context: Context,
        inputVideo: File,
        onStatus: (String) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "vocal_sep").apply { mkdirs() }
        val extractedAudio = File(workDir, "${inputVideo.nameWithoutExtension}_src.wav")
        val vocalsMp3 = File(workDir, "${inputVideo.nameWithoutExtension}_vocals.mp3")
        val cleanVideo = File(inputVideo.parentFile, "${inputVideo.nameWithoutExtension}_nomusic.mp4")

        try {
            // 1. Extract audio track as standard stereo PCM WAV (universally accepted by FFmpeg & AI separator)
            withContext(Dispatchers.Main) { onStatus("جاري استخراج الصوت لإزالة الموسيقى...") }
            runFfmpeg(
                context,
                listOf(
                    "-y",
                    "-i", inputVideo.absolutePath,
                    "-vn",
                    "-ac", "2",
                    "-ar", "44100",
                    "-c:a", "pcm_s16le",
                    extractedAudio.absolutePath
                )
            )
            if (!extractedAudio.exists() || extractedAudio.length() < 1000) {
                throw IllegalStateException("المقطع لا يحتوي على مسار صوتي")
            }

            // 2-4. Upload WAV & run AI Vocal Separator with automatic retry
            var vocalsUrl: String? = null
            var lastErr: Exception? = null
            for (attempt in 1..2) {
                try {
                    withContext(Dispatchers.Main) {
                        val suffix = if (attempt > 1) " (محاولة $attempt)" else ""
                        onStatus("جاري إزالة الموسيقى وإبقاء الكلام بالذكاء الاصطناعي$suffix...")
                    }
                    val remotePath = uploadToGradio(extractedAudio)
                    val eventId = startVocalSeparation(remotePath)
                    vocalsUrl = waitForVocalsUrl(eventId)
                    break
                } catch (e: Exception) {
                    lastErr = e
                }
            }
            val finalVocalsUrl = vocalsUrl ?: throw (lastErr ?: IllegalStateException("فشلت خدمة عزل الموسيقى"))

            // 5. Download clean vocals MP3
            withContext(Dispatchers.Main) { onStatus("جاري تحميل الصوت النظيف (بدون موسيقى)...") }
            downloadFile(finalVocalsUrl, vocalsMp3)
            if (!vocalsMp3.exists() || vocalsMp3.length() < 500) {
                throw IllegalStateException("فشل تحميل ملف الصوت المعزول")
            }

            // 6. Remux original 1080p video + clean vocals (lossless video copy!)
            withContext(Dispatchers.Main) { onStatus("جاري دمج الفيديو بأعلى جودة مع الصوت النظيف...") }
            runFfmpeg(
                context,
                listOf(
                    "-y",
                    "-i", inputVideo.absolutePath,
                    "-i", vocalsMp3.absolutePath,
                    "-c:v", "copy",
                    "-c:a", "aac",
                    "-b:a", "192k",
                    "-map", "0:v:0",
                    "-map", "1:a:0",
                    "-shortest",
                    cleanVideo.absolutePath
                )
            )
            if (!cleanVideo.exists() || cleanVideo.length() < 10_000) {
                throw IllegalStateException("فشل دمج الفيديو مع الصوت النظيف")
            }

            // Replace original file with clean no-music video
            if (inputVideo.delete() && cleanVideo.renameTo(inputVideo)) {
                inputVideo
            } else {
                cleanVideo
            }
        } finally {
            extractedAudio.delete()
            vocalsMp3.delete()
        }
    }

    private fun runFfmpeg(context: Context, args: List<String>) {
        val ffmpegBin = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        if (!ffmpegBin.exists()) {
            throw IllegalStateException("لم يتم العثور على محرك FFmpeg داخل التطبيق")
        }
        val packagesDir = File(context.noBackupFilesDir, "youtubedl-android/packages")
        val ffmpegLibDir = File(packagesDir, "ffmpeg/usr/lib")
        val pythonLibDir = File(packagesDir, "python/usr/lib")
        val cmd = mutableListOf(ffmpegBin.absolutePath)
        cmd.addAll(args)

        val pb = ProcessBuilder(cmd)
        val env = pb.environment()
        val existingLd = env["LD_LIBRARY_PATH"].orEmpty()
        env["LD_LIBRARY_PATH"] = listOf(
            ffmpegLibDir.absolutePath,
            pythonLibDir.absolutePath,
            context.applicationInfo.nativeLibraryDir,
            existingLd
        ).filter { it.isNotBlank() }.joinToString(":")
        pb.redirectErrorStream(true)

        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        val exitCode = proc.waitFor()
        if (exitCode != 0) {
            throw IllegalStateException("خطأ FFmpeg ($exitCode): ${output.takeLast(200)}")
        }
    }

    private fun uploadToGradio(audioFile: File): String {
        val boundary = "----NashrSareeAudio${UUID.randomUUID()}"
        val conn = (URL("$HF_SPACE_BASE/gradio_api/upload").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }

        DataOutputStream(conn.outputStream).use { out ->
            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"files\"; filename=\"${audioFile.name}\"\r\n")
            out.writeBytes("Content-Type: audio/wav\r\n\r\n")
            FileInputStream(audioFile).use { it.copyTo(out, 32 * 1024) }
            out.writeBytes("\r\n--$boundary--\r\n")
            out.flush()
        }

        val code = conn.responseCode
        val body = if (code in 200..299) {
            conn.inputStream.bufferedReader().use { it.readText() }
        } else {
            val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            throw IllegalStateException("فشل رفع الصوت لخدمة عزل الموسيقى ($code): ${err.take(150)}")
        }
        conn.disconnect()

        val arr = JSONArray(body)
        return arr.getString(0)
    }

    private fun startVocalSeparation(remotePath: String): String {
        val fileObj = JSONObject().apply {
            put("path", remotePath)
            put("meta", JSONObject().put("_type", "gradio.FileData"))
        }
        val dataArr = JSONArray().apply {
            put(fileObj)
            put(JSONArray().put("vocal"))
            put(false); put(false); put(false); put(false)
            put(0.15); put(0.7); put(0.8); put(0.2)
            put(0.0); put(0.0)
            put(-15); put(4.0); put(1.0); put(100); put(0)
            put(120); put(11000)
            put(0.1); put(0.5); put(0.25)
            put(-15); put(4.0); put(15); put(60); put(0)
            put("MP3")
        }
        val payload = JSONObject().put("data", dataArr).toString()

        val conn = (URL("$HF_SPACE_BASE/gradio_api/call/sound_separate").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 30_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val body = if (code in 200..299) {
            conn.inputStream.bufferedReader().use { it.readText() }
        } else {
            val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            throw IllegalStateException("فشل تشغيل عزل الموسيقى ($code): ${err.take(150)}")
        }
        conn.disconnect()
        return JSONObject(body).getString("event_id")
    }

    private fun waitForVocalsUrl(eventId: String): String {
        val conn = (URL("$HF_SPACE_BASE/gradio_api/call/sound_separate/$eventId").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 30_000
            readTimeout = 240_000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }

        var lastEvent = ""
        var resultData: String? = null

        BufferedReader(InputStreamReader(conn.inputStream)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.startsWith("event:")) {
                    lastEvent = line.removePrefix("event:").trim()
                } else if (line.startsWith("data:")) {
                    val dataStr = line.removePrefix("data:").trim()
                    if (lastEvent == "complete") {
                        resultData = dataStr
                        break
                    } else if (lastEvent == "error") {
                        conn.disconnect()
                        throw IllegalStateException("فشلت خدمة عزل الموسيقى في معالجة الصوت")
                    }
                }
            }
        }
        conn.disconnect()

        val raw = resultData ?: throw IllegalStateException("لم تصل نتيجة عزل الموسيقى من السيرفر")
        val outer = JSONArray(raw)
        val files = outer.getJSONArray(0)
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            val url = item.optString("url", "")
            val path = item.optString("path", "")
            if (url.startsWith("http")) return url
            if (path.isNotBlank()) return "$HF_SPACE_BASE/gradio_api/file=$path"
        }
        throw IllegalStateException("لم يتم العثور على رابط الصوت المعزول")
    }

    private fun downloadFile(url: String, outFile: File) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        if (conn.responseCode !in 200..299) {
            conn.disconnect()
            throw IllegalStateException("فشل تحميل الصوت المعزول (HTTP ${conn.responseCode})")
        }
        conn.inputStream.use { input ->
            FileOutputStream(outFile).use { output ->
                input.copyTo(output, 32 * 1024)
            }
        }
        conn.disconnect()
    }
}
