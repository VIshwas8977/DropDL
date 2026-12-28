package com.dropdl.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.FileInputStream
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

    @Volatile private var ytdlpReady = false
    @Volatile private var ytdlpInitError: String? = null
    private val initLock = Any()

    fun isReady(): Boolean = ytdlpReady
    fun initError(): String? = ytdlpInitError

    fun initAsync(context: Context, onReady: (Boolean, String?) -> Unit) {
        val appCtx = context.applicationContext
        pool.execute {
            val ok = ensureInitialized(appCtx)
            onReady(ok, ytdlpInitError)
        }
    }

    fun updateYtDlpAsync(context: Context, onDone: (Boolean, String) -> Unit) {
        val appCtx = context.applicationContext
        pool.execute {
            if (!ensureInitialized(appCtx)) {
                onDone(false, ytdlpInitError ?: "yt-dlp not initialized")
                return@execute
            }
            try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(
                    appCtx,
                    YoutubeDL.UpdateChannel._STABLE
                )
                val msg = when (status) {
                    YoutubeDL.UpdateStatus.DONE -> "yt-dlp updated to latest!"
                    YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp is already up to date"
                    else -> "yt-dlp update status: $status"
                }
                onDone(true, msg)
            } catch (e: Exception) {
                onDone(false, Fmt.shorten(e.message ?: "Update failed", 90))
            }
        }
    }

    private fun ensureInitialized(appCtx: Context): Boolean {
        if (ytdlpReady) return true
        synchronized(initLock) {
            if (ytdlpReady) return true
            return try {
                YoutubeDL.getInstance().init(appCtx)
                try {
                    FFmpeg.getInstance().init(appCtx)
                } catch (_: Exception) {
                    // Continue even if ffmpeg init fails
                }
                ytdlpReady = true
                ytdlpInitError = null
                true
            } catch (e: Exception) {
                ytdlpInitError = e.message ?: "Failed to initialize yt-dlp"
                false
            }
        }
    }

    fun enqueue(
        context: Context,
        item: DownloadItem,
        onFinish: () -> Unit
    ) {
        val cancelled = AtomicBoolean(false)
        cancelFlags[item.id] = cancelled
        val appCtx = context.applicationContext

        pool.execute {
            try {
                val mode = try { EngineMode.valueOf(item.engine) } catch (_: Exception) { EngineMode.YTDLP }
                when (mode) {
                    EngineMode.YTDLP -> runEmbeddedYtDlp(appCtx, item, cancelled)
                    EngineMode.DIRECT -> runDirectDownload(appCtx, item, cancelled)
                }
            } catch (e: Exception) {
                if (cancelled.get()) {
                    item.status = "Cancelled"
                    item.error = "Cancelled by user"
                } else {
                    item.status = "Failed"
                    val raw = e.message ?: "Download error"
                    // Prefer the real ERROR: line over WARNING: banner lines
                    val errLine = raw.lineSequence()
                        .firstOrNull { it.trim().startsWith("ERROR:", ignoreCase = true) }
                        ?: raw.lineSequence().firstOrNull { it.isNotBlank() && !it.trim().startsWith("WARNING:") }
                        ?: raw
                    item.error = Fmt.shorten(errLine.trim(), 120)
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
        try {
            YoutubeDL.getInstance().destroyProcessById(id)
        } catch (_: Exception) {
        }
    }

    // --------------------------------------------------------- Embedded yt-dlp
    private fun runEmbeddedYtDlp(
        context: Context,
        item: DownloadItem,
        cancelled: AtomicBoolean
    ) {
        item.status = "Fetching"
        if (!ensureInitialized(context)) {
            throw IllegalStateException(ytdlpInitError ?: "yt-dlp failed to initialize")
        }
        if (cancelled.get()) throw InterruptedException("Cancelled")

        // Download into app cache first (always writable on Android 7–16 without extra permissions)
        val tmpDir = File(context.cacheDir, "dropdl_${item.id}")
        tmpDir.mkdirs()

        try {
            val isYouTube = item.url.contains("youtube.com", true) || item.url.contains("youtu.be", true)
            val attemptClients = if (isYouTube) listOf(
                "android_vr,android,ios",
                "mweb,web_embedded",
                "default"
            ) else listOf("")

            var lastErr: Exception? = null
            var succeeded = false

            for (clientArg in attemptClients) {
                if (cancelled.get()) throw InterruptedException("Cancelled")
                // Clear partial files between fallback attempts
                tmpDir.listFiles()?.forEach { it.delete() }

                val request = YoutubeDLRequest(item.url).apply {
                    addOption("--no-playlist")
                    addOption("--no-mtime")
                    addOption("--force-ipv4")
                    addOption("--retries", "5")
                    addOption("--fragment-retries", "5")
                    addOption("-o", "${tmpDir.absolutePath}/%(title).90s.%(ext)s")
                    if (isYouTube && clientArg.isNotEmpty() && clientArg != "default") {
                        addOption("--extractor-args", "youtube:player_client=$clientArg")
                    }
                    when (item.fmt) {
                        "mp3" -> {
                            addOption("-x")
                            addOption("--audio-format", "mp3")
                            addOption("--audio-quality", "0")
                        }
                        "m4a" -> {
                            addOption("-f", "bestaudio[ext=m4a]/bestaudio/best")
                        }
                        "1080p" -> {
                            addOption("-f", "bv*[height<=1080]+ba/b[height<=1080]/best")
                            addOption("--merge-output-format", "mp4")
                        }
                        "720p" -> {
                            addOption("-f", "bv*[height<=720]+ba/b[height<=720]/best")
                            addOption("--merge-output-format", "mp4")
                        }
                        else -> {
                            addOption("-f", "bv*+ba/b")
                            addOption("--merge-output-format", "mp4")
                        }
                    }
                }

                try {
                    YoutubeDL.getInstance().execute(request, item.id) { progress, etaSeconds, line ->
                        if (cancelled.get()) return@execute
                        item.status = if (progress >= 99.5f) "Merging" else "Downloading"
                        if (progress >= 0f) item.progress = progress.coerceIn(0f, 99.9f)
                        if (etaSeconds >= 0L) item.etaSec = etaSeconds
                        if (!line.isNullOrBlank()) {
                            val dest = Regex("""Destination:\s+.*/([^/]+)""").find(line)
                            if (dest != null) item.title = dest.groupValues[1].trim()
                        }
                    }
                    succeeded = true
                    break
                } catch (e: Exception) {
                    lastErr = e
                    val msg = e.message ?: ""
                    if (cancelled.get() || (!msg.contains("403") && !msg.contains("Sign in") && !msg.contains("not available"))) {
                        throw e
                    }
                    // Retry with next YouTube player client
                    item.status = "Fetching"
                    item.progress = 0f
                }
            }

            if (!succeeded) throw (lastErr ?: IllegalStateException("Download failed"))

            if (cancelled.get()) throw InterruptedException("Cancelled")

            val outputFile = tmpDir.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                ?.maxByOrNull { it.length() }
                ?: throw IllegalStateException("No video/audio file produced by yt-dlp")

            val uriStr = copyToDownloads(context, outputFile, item.fmt)
            item.title = outputFile.name
            item.fileUri = uriStr
            item.totalBytes = outputFile.length()
            item.downloadedBytes = outputFile.length()
            item.progress = 100f
            item.speedBps = 0L
            item.etaSec = 0L
            item.status = "Completed"
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun copyToDownloads(context: Context, src: File, fmt: String): String {
        val fileName = src.name
        val mime = guessMime(fileName, fmt)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/DropDL")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Cannot create file in Downloads")
            context.contentResolver.openOutputStream(uri)?.use { out ->
                FileInputStream(src).use { input -> input.copyTo(out, 64 * 1024) }
            } ?: throw IllegalStateException("Output stream unavailable")
            uri.toString()
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "DropDL"
            )
            dir.mkdirs()
            val dest = File(dir, fileName)
            FileInputStream(src).use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out, 64 * 1024) }
            }
            Uri.fromFile(dest).toString()
        }
    }

    // --------------------------------------------------------- Direct HTTP
    private fun runDirectDownload(
        context: Context,
        item: DownloadItem,
        cancelled: AtomicBoolean
    ) {
        item.status = "Fetching"
        var conn = openConnection(item.url)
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
            throw IllegalStateException("HTTP $code")
        }

        val total = conn.contentLengthLong
        if (total > 0) item.totalBytes = total
        val fileName = guessFileName(item.url, conn.getHeaderField("Content-Disposition"), item.fmt)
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
                            return
                        }
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        downloaded += read
                        item.downloadedBytes = downloaded
                        if (total > 0) item.progress = ((downloaded * 100f) / total).coerceIn(0f, 99.9f)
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
            setRequestProperty("User-Agent", "DropDL-Android/2.0")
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
