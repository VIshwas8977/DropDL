package com.dropdl.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class FormatOption(val key: String, val label: String)

val FORMAT_OPTIONS = listOf(
    FormatOption("best", "Best Video"),
    FormatOption("1080p", "1080p MP4"),
    FormatOption("720p", "720p MP4"),
    FormatOption("mp3", "MP3 Audio"),
    FormatOption("m4a", "M4A Audio"),
)

fun formatLabel(key: String): String =
    FORMAT_OPTIONS.firstOrNull { it.key == key }?.label ?: key

enum class EngineMode(val label: String) {
    DIRECT("Direct"),
    TERMUX("Termux yt-dlp"),
    BRIDGE("Bridge API")
}

data class DownloadItem(
    val id: String,
    val url: String,
    val fmt: String = "best",
    val engine: String = EngineMode.DIRECT.name,
    @Volatile var title: String = "",
    @Volatile var status: String = "Queued",
    @Volatile var progress: Float = 0f,
    @Volatile var speedBps: Long = 0L,
    @Volatile var etaSec: Long = -1L,
    @Volatile var downloadedBytes: Long = 0L,
    @Volatile var totalBytes: Long = 0L,
    @Volatile var fileUri: String = "",
    @Volatile var error: String = "",
    val createdAt: String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
) {
    val isActive: Boolean
        get() = status == "Queued" || status == "Fetching" || status == "Downloading" || status == "Cancelling"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("url", url)
        put("fmt", fmt)
        put("engine", engine)
        put("title", title)
        put("status", status)
        put("progress", progress.toDouble())
        put("downloadedBytes", downloadedBytes)
        put("totalBytes", totalBytes)
        put("fileUri", fileUri)
        put("error", error)
        put("createdAt", createdAt)
    }

    companion object {
        fun fromJson(obj: JSONObject): DownloadItem {
            val status = obj.optString("status", "Completed")
            val active = status == "Queued" || status == "Fetching" || status == "Downloading" || status == "Cancelling"
            return DownloadItem(
                id = obj.optString("id"),
                url = obj.optString("url"),
                fmt = obj.optString("fmt", "best"),
                engine = obj.optString("engine", EngineMode.DIRECT.name),
                title = obj.optString("title"),
                status = if (active) "Cancelled" else status,
                progress = obj.optDouble("progress", 0.0).toFloat(),
                downloadedBytes = obj.optLong("downloadedBytes", 0L),
                totalBytes = obj.optLong("totalBytes", 0L),
                fileUri = obj.optString("fileUri"),
                error = if (active) "App closed before completion" else obj.optString("error"),
                createdAt = obj.optString("createdAt")
            )
        }
    }
}

object HistoryStore {
    private const val PREFS = "dropdl_prefs"
    private const val KEY_HISTORY = "history_json"
    private const val KEY_ENGINE = "engine_mode"
    private const val KEY_BRIDGE = "bridge_url"

    fun load(context: Context): MutableList<DownloadItem> {
        val list = mutableListOf<DownloadItem>()
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_HISTORY, null) ?: return list
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                list.add(DownloadItem.fromJson(arr.getJSONObject(i)))
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun save(context: Context, items: List<DownloadItem>) {
        val arr = JSONArray()
        items.take(80).forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_HISTORY, arr.toString()).apply()
    }

    fun loadEngine(context: Context): EngineMode {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ENGINE, EngineMode.DIRECT.name)
        return try { EngineMode.valueOf(raw ?: EngineMode.DIRECT.name) } catch (_: Exception) { EngineMode.DIRECT }
    }

    fun saveEngine(context: Context, mode: EngineMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ENGINE, mode.name).apply()
    }

    fun loadBridgeUrl(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_BRIDGE, "") ?: ""

    fun saveBridgeUrl(context: Context, url: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_BRIDGE, url.trim()).apply()
    }
}

object Fmt {
    fun bytes(n: Long): String {
        if (n <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        var v = n.toDouble()
        var idx = 0
        while (v >= 1024 && idx < units.lastIndex) {
            v /= 1024.0
            idx++
        }
        return if (idx == 0) "${v.toInt()} B" else String.format(Locale.US, "%.1f %s", v, units[idx])
    }

    fun speed(bps: Long): String = if (bps <= 0L) "--" else "${bytes(bps)}/s"

    fun eta(sec: Long): String {
        if (sec < 0L) return "--:--"
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    fun shorten(text: String, max: Int = 40): String {
        val t = text.trim()
        return if (t.length <= max) t else t.take(max - 1) + "…"
    }
}
