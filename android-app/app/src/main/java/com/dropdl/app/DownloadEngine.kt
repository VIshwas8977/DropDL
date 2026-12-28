package com.dropdl.app

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object DownloadEngine {
    private val pool = Executors.newFixedThreadPool(2)
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()

    fun enqueue(
        context: Context,
        item: DownloadItem,
        bridgeUrl: String,
        onFinish: () -> Unit
    ) {
        val cancelled = AtomicBoolean(false)
        cancelFlags[item.id] = cancelled
        val appCtx = context.applicationContext

        pool.execute {
            try {
                when (EngineMode.valueOf(item.engine)) {
                    EngineMode.TERMUX -> launchTermux(appCtx, item)
                    EngineMode.BRIDGE -> runBridgeDownload(appCtx, item, bridgeUrl, cancelled)
                    EngineMode.DIRECT -> runDirectDownload(appCtx, item, cancelled)
                }
            } catch (e: Exception) {
                if (cancelled.get()) {
                    item.status = "Cancelled"
                    item.error = "Cancelled by user"
                } else {
                    item.status = "Failed"
                    item.error = Fmt.shorten(e.message ?: "Download error", 90)
                }
                item.speedBps = 0L
                item.etaSec = -1L
            } finally {
                cancelFlags.remove(item.id)
                onFinish()
            }
        }
    }

    fun cancel(id: String) {
        cancelFlags[id]?.set(true)
    }

    private fun launchTermux(context: Context, item: DownloadItem) {
        item.status = "Fetching"
        val fmtFlag = when (item.fmt) {
            "mp3" -> "-x --audio-format mp3"
            "m4a" -> "-f bestaudio[ext=m4a]/bestaudio"
            "1080p" -> "-f bv*[height<=1080]+ba/b[height<=1080]/best"
            "720p" -> "-f bv*[height<=720]+ba/b[height<=720]/best"
            else -> "-f bv*+ba/b"
        }
        val cmd = "yt-dlp $fmtFlag -o \"~/storage/downloads/DropDL/%(title)s.%(ext)s\" \"${item.url}\""

        // Try Termux RUN_COMMAND intent if installed
        val intent = Intent("com.termux.RUN_COMMAND").apply {
            setClassName("com.termux", "com.termux.app.RunCommandService")
            putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", cmd))
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", false)
        }
        try {
            val started = context.startService(intent)
            if (started != null) {
                item.status = "Completed"
                item.progress = 100f
                item.title = "Sent to Termux yt-dlp"
                return
            }
        } catch (_: Exception) {
        }
        throw IllegalStateException("Termux not found or RUN_COMMAND disabled. Switch to Direct or Bridge API.")
    }

    private fun runBridgeDownload(
        context: Context,
        item: DownloadItem,
        bridgeBase: String,
        cancelled: AtomicBoolean
    ) {
        val base = bridgeBase.trim().trimEnd('/')
        if (base.isEmpty()) {
            throw IllegalStateException("Set a Bridge API URL first (e.g. http://192.168.1.5:8787).")
        }
        val encoded = java.net.URLEncoder.encode(item.url, "UTF-8")
        val targetUrl = "$base/download?url=$encoded&format=${item.fmt}"
        streamUrlToDownloads(context, item, targetUrl, cancelled)
    }

    private val SITE_DOMAINS = listOf(
        "youtube.com", "youtu.be", "tiktok.com", "instagram.com",
        "twitter.com", "x.com", "facebook.com", "reddit.com", "vimeo.com"
    )

    private fun runDirectDownload(
        context: Context,
        item: DownloadItem,
        cancelled: AtomicBoolean
    ) {
        val host = try { URL(item.url).host.lowercase() } catch (_: Exception) { "" }
        if (SITE_DOMAINS.any { host.contains(it) }) {
            throw IllegalStateException(
                "YouTube/social links need yt-dlp extraction. Switch Engine Mode to 'Termux yt-dlp' or 'Bridge API'."
            )
        }
        streamUrlToDownloads(context, item, item.url, cancelled)
    }

    private fun streamUrlToDownloads(
        context: Context,
        item: DownloadItem,
        urlString: String,
        cancelled: AtomicBoolean
    ) {
        item.status = "Fetching"
        var conn = openConnection(urlString)
        var redirects = 0
        while (conn.responseCode in listOf(301, 302, 303, 307, 308) && redirects < 5) {
            val next = conn.getHeaderField("Location") ?: break
            conn.disconnect()
            conn = openConnection(next)
            redirects++
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            if (code == 429) {
                throw IllegalStateException("HTTP 429 (rate limited). Use Termux yt-dlp or Bridge API for video sites.")
            }
            throw IllegalStateException("HTTP $code")
        }

        val total = conn.contentLengthLong
        if (total > 0) item.totalBytes = total
        val fileName = guessFileName(urlString, conn.getHeaderField("Content-Disposition"), item.fmt)
        item.title = fileName
        item.status = "Downloading"

        val mime = guessMime(fileName, item.fmt)
        var outStream: OutputStream? = null
        var uriString = ""

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/DropDL")
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Cannot create file in Downloads")
                uriString = uri.toString()
                outStream = context.contentResolver.openOutputStream(uri)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "DropDL"
                )
                dir.mkdirs()
                val file = File(dir, fileName)
                uriString = Uri.fromFile(file).toString()
                outStream = FileOutputStream(file)
            }

            if (outStream == null) throw IllegalStateException("Output stream unavailable")

            val buf = ByteArray(16 * 1024)
            var downloaded = 0L
            var lastTime = System.currentTimeMillis()
            var lastBytes = 0L

            conn.inputStream.use { input ->
                outStream.use { output ->
                    while (true) {
                        if (cancelled.get()) {
                            item.status = "Cancelled"
                            item.error = "Cancelled by user"
                            item.speedBps = 0L
                            item.etaSec = -1L
                            return
                        }
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        downloaded += read
                        item.downloadedBytes = downloaded
                        if (total > 0) {
                            item.progress = ((downloaded * 100f) / total).coerceIn(0f, 99.9f)
                        }
                        val now = System.currentTimeMillis()
                        val dt = now - lastTime
                        if (dt >= 400L) {
                            val speed = ((downloaded - lastBytes) * 1000L) / dt
                            item.speedBps = speed
                            item.etaSec = if (total > 0 && speed > 0) (total - downloaded) / speed else -1L
                            lastTime = now
                            lastBytes = downloaded
                        }
                    }
                }
            }

            item.fileUri = uriString
            item.totalBytes = if (total > 0) total else downloaded
            item.downloadedBytes = downloaded
            item.progress = 100f
            item.speedBps = 0L
            item.etaSec = 0L
            item.status = "Completed"
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(urlString: String): HttpURLConnection {
        return (URL(urlString).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "DropDL-Android/1.0")
        }
    }

    private fun guessFileName(url: String, disposition: String?, fmt: String): String {
        if (!disposition.isNullOrBlank()) {
            val match = Regex("""filename="?([^";]+)"?""", RegexOption.IGNORE_CASE).find(disposition)
            if (match != null) return match.groupValues[1].trim()
        }
        val pathSeg = try {
            URL(url).path.substringAfterLast('/').substringBefore('?')
        } catch (_: Exception) { "" }
        if (pathSeg.isNotBlank() && pathSeg.contains('.')) return pathSeg.take(90)
        val ext = when (fmt) {
            "mp3" -> "mp3"
            "m4a" -> "m4a"
            else -> "mp4"
        }
        return "DropDL_${System.currentTimeMillis()}.$ext"
    }

    private fun guessMime(fileName: String, fmt: String): String = when {
        fileName.endsWith(".mp3", true) || fmt == "mp3" -> "audio/mpeg"
        fileName.endsWith(".m4a", true) || fmt == "m4a" -> "audio/mp4"
        fileName.endsWith(".webm", true) -> "video/webm"
        else -> "video/mp4"
    }
}
