package com.dropdl.app

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private companion object {
        val BG = Color.parseColor("#0B0E14")
        val SURFACE = Color.parseColor("#141923")
        val SURFACE_ALT = Color.parseColor("#1C2230")
        val BORDER = Color.parseColor("#262E3F")
        val ACCENT = Color.parseColor("#7C5CFF")
        val CYAN = Color.parseColor("#22D3EE")
        val GREEN = Color.parseColor("#10B981")
        val AMBER = Color.parseColor("#F59E0B")
        val RED = Color.parseColor("#EF4444")
        val TEXT = Color.parseColor("#F3F5F8")
        val TEXT_SUB = Color.parseColor("#8E99AD")
        val TEXT_MUTED = Color.parseColor("#5C667A")
        val URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    }

    private val items = mutableListOf<DownloadItem>()
    private val itemsLock = Any()
    private val handler = Handler(Looper.getMainLooper())

    private var activeTab = "drop"
    private var selectedFormat = "best"
    private var engineMode = EngineMode.YTDLP

    private lateinit var dropView: View
    private lateinit var downloadingView: View
    private lateinit var progressView: View

    private lateinit var urlInput: EditText
    private lateinit var dropStatus: TextView
    private lateinit var engineBadge: TextView

    private lateinit var dlCountLabel: TextView
    private lateinit var dlListContainer: LinearLayout

    private lateinit var kpiDone: TextView
    private lateinit var kpiActive: TextView
    private lateinit var kpiFailed: TextView
    private lateinit var overallPctLabel: TextView
    private lateinit var overallBarFill: View
    private lateinit var overallBarTrack: FrameLayout
    private lateinit var historyContainer: LinearLayout

    private val fmtChips = mutableMapOf<String, TextView>()
    private val engineChips = mutableMapOf<EngineMode, TextView>()
    private val navItems = mutableMapOf<String, Triple<View, TextView, TextView>>()

    private var lastProgressSig = ""
    private var lastDlSig = ""

    private val tickRunnable = object : Runnable {
        override fun run() {
            val activeCount = synchronized(itemsLock) { items.count { it.isActive } }
            navItems["downloading"]?.third?.text =
                if (activeCount > 0) "Downloading ($activeCount)" else "Downloading"

            if (activeTab == "downloading") renderDownloading()
            else if (activeTab == "progress") renderProgress()

            handler.postDelayed(this, 300L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        synchronized(itemsLock) { items.addAll(HistoryStore.load(this)) }
        engineMode = HistoryStore.loadEngine(this)

        setContentView(buildRoot())
        handleShareIntent(intent)
        switchTab("drop")
        handler.post(tickRunnable)

        // Pre-initialize embedded yt-dlp + ffmpeg, then silently update yt-dlp to latest
        DownloadEngine.initAsync(this) { ok, err ->
            runOnUiThread {
                if (ok) {
                    engineBadge.text = "UPDATING..."
                    engineBadge.setTextColor(CYAN)
                    DownloadEngine.updateYtDlpAsync(this@MainActivity) { updOk, msg ->
                        runOnUiThread {
                            engineBadge.text = "YT-DLP READY"
                            engineBadge.setTextColor(if (updOk) GREEN else AMBER)
                            if (updOk && msg.contains("updated", ignoreCase = true)) {
                                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                } else {
                    engineBadge.text = "INIT ERROR"
                    engineBadge.setTextColor(RED)
                    dropStatus.text = err ?: "yt-dlp init error"
                    dropStatus.setTextColor(RED)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleShareIntent(intent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        synchronized(itemsLock) { HistoryStore.save(this, items) }
        super.onDestroy()
    }

    private fun handleShareIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val url = URL_REGEX.find(shared)?.value ?: shared
            urlInput.setText(url)
            dropStatus.text = "Link received from Share sheet"
            dropStatus.setTextColor(CYAN)
            switchTab("drop")
        }
    }

    // ------------------------------------------------------------------ UI
    private fun buildRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }

        // Top Header (respects status bar / cutout insets on Android 15+)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SURFACE)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val dot = View(this).apply {
            background = roundRect(ACCENT, dp(6))
        }
        header.addView(dot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(8) })
        header.addView(label("DropDL", 19f, TEXT, bold = true))
        header.addView(
            label(" yt-dlp", 13f, CYAN, bold = true).apply { setPadding(dp(2), dp(3), 0, 0) }
        )
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        engineBadge = pill("LOADING YT-DLP", Color.parseColor("#182623"), AMBER).apply {
            setOnClickListener {
                engineBadge.text = "UPDATING..."
                engineBadge.setTextColor(CYAN)
                DownloadEngine.updateYtDlpAsync(this@MainActivity) { ok, msg ->
                    runOnUiThread {
                        engineBadge.text = "YT-DLP READY"
                        engineBadge.setTextColor(if (ok) GREEN else AMBER)
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        header.addView(engineBadge)
        root.addView(header)
        root.addView(divider())

        // Tab Body
        val body = FrameLayout(this)
        dropView = buildDropTab()
        downloadingView = buildDownloadingTab()
        progressView = buildProgressTab()
        body.addView(dropView)
        body.addView(downloadingView)
        body.addView(progressView)
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Bottom Navigation (respects gesture/nav bar insets on Android 15+)
        root.addView(divider())
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(SURFACE)
        }
        nav.addView(buildNavItem("drop", "⬇", "Drop Link"), LinearLayout.LayoutParams(0, dp(64), 1f))
        nav.addView(buildNavItem("downloading", "⟳", "Downloading"), LinearLayout.LayoutParams(0, dp(64), 1f))
        nav.addView(buildNavItem("progress", "✓", "Progress"), LinearLayout.LayoutParams(0, dp(64), 1f))
        root.addView(nav)

        // Apply system bar insets cleanly (no status bar or gesture bar overlap)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val topInset: Int
            val bottomInset: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                topInset = sys.top
                bottomInset = sys.bottom
            } else {
                @Suppress("DEPRECATION")
                topInset = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottomInset = insets.systemWindowInsetBottom
            }
            header.setPadding(dp(16), dp(14) + topInset, dp(16), dp(14))
            nav.setPadding(0, 0, 0, bottomInset)
            insets
        }
        root.requestApplyInsets()

        return root
    }

    private fun buildNavItem(key: String, icon: String, text: String): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setOnClickListener { switchTab(key) }
        }
        val indicator = View(this)
        box.addView(indicator, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        val iconView = label(icon, 19f, TEXT_MUTED, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        val txtView = label(text, 11f, TEXT_MUTED, bold = true).apply {
            gravity = Gravity.CENTER
            maxLines = 1
        }
        box.addView(iconView)
        box.addView(txtView)
        navItems[key] = Triple(indicator, iconView, txtView)
        return box
    }

    private fun buildDropTab(): View {
        val scroll = ScrollView(this).apply { setBackgroundColor(BG) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(20))
        }

        // Drop zone card
        val dropZone = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundRectStroke(Color.parseColor("#121622"), dp(14), ACCENT, dp(2))
            setPadding(dp(16), dp(22), dp(16), dp(22))
            setOnClickListener { pasteFromClipboard() }
        }
        val badge = label("⬇", 22f, CYAN, bold = true).apply {
            gravity = Gravity.CENTER
            background = roundRectStroke(Color.parseColor("#1E1B3A"), dp(24), ACCENT, dp(1))
        }
        dropZone.addView(badge, LinearLayout.LayoutParams(dp(48), dp(48)))
        dropZone.addView(
            label("Tap to Paste Link", 15f, TEXT, bold = true).apply {
                setPadding(0, dp(10), 0, dp(2))
            }
        )
        dropZone.addView(
            label("YouTube, Shorts, TikTok, Instagram, X & 1000+ sites", 11.5f, TEXT_SUB)
        )
        col.addView(dropZone, matchWrap(bottom = 14))

        // URL input
        col.addView(sectionTitle("VIDEO OR AUDIO LINK"))
        urlInput = EditText(this).apply {
            hint = "https://..."
            setHintTextColor(TEXT_MUTED)
            setTextColor(TEXT)
            textSize = 14f
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            background = roundRectStroke(SURFACE_ALT, dp(10), BORDER, dp(1))
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        col.addView(urlInput, matchWrap(top = 6, bottom = 8))

        val rowBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowBtns.addView(
            actionButton("Paste Link", SURFACE_ALT, TEXT) { pasteFromClipboard() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        )
        rowBtns.addView(
            actionButton("Clear", SURFACE_ALT, TEXT_SUB) { urlInput.setText("") },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        col.addView(rowBtns, matchWrap(bottom = 14))

        // Format pills
        col.addView(sectionTitle("QUALITY & FORMAT"))
        val fmtRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val fmtRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        FORMAT_OPTIONS.forEachIndexed { idx, opt ->
            val chip = label(opt.label, 12f, TEXT_SUB, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                setOnClickListener {
                    selectedFormat = opt.key
                    refreshChips()
                }
            }
            fmtChips[opt.key] = chip
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx % 3 != 0) marginStart = dp(6)
            }
            if (idx < 3) fmtRow1.addView(chip, lp) else fmtRow2.addView(chip, lp)
        }
        col.addView(fmtRow1, matchWrap(top = 6, bottom = 6))
        col.addView(fmtRow2, matchWrap(bottom = 14))

        // Engine selector
        col.addView(sectionTitle("ENGINE MODE"))
        val engRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        EngineMode.entries.forEachIndexed { idx, mode ->
            val chip = label(mode.label, 11.5f, TEXT_SUB, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(9), dp(6), dp(9))
                setOnClickListener {
                    engineMode = mode
                    HistoryStore.saveEngine(this@MainActivity, mode)
                    refreshChips()
                }
            }
            engineChips[mode] = chip
            engRow.addView(
                chip,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                }
            )
        }
        col.addView(engRow, matchWrap(top = 6, bottom = 10))

        // Primary CTA
        val cta = label("⬇   Download Now", 15f, TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            background = roundRect(ACCENT, dp(12))
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setOnClickListener { startDownloadFromInput() }
        }
        col.addView(cta, matchWrap(top = 6, bottom = 12))

        // Status strip
        dropStatus = label("Ready • Paste a URL or share from any app", 12f, TEXT_SUB).apply {
            gravity = Gravity.CENTER
            background = roundRectStroke(SURFACE, dp(10), BORDER, dp(1))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        col.addView(dropStatus, matchWrap())

        refreshChips()
        scroll.addView(col)
        return scroll
    }

    private fun buildDownloadingTab(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(8))
        }
        top.addView(label("Active Downloads", 17f, TEXT, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dlCountLabel = label("0 active", 12f, CYAN, bold = true)
        top.addView(dlCountLabel)
        wrap.addView(top)

        val scroll = ScrollView(this)
        dlListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(18))
        }
        scroll.addView(dlListContainer)
        wrap.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return wrap
    }

    private fun buildProgressTab(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(8))
        }
        header.addView(label("Overall Progress", 17f, TEXT, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(
            actionButton("Clear Done", SURFACE_ALT, TEXT_SUB, 11f) { clearCompleted() }
        )
        wrap.addView(header)

        // Summary card
        val summary = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRectStroke(SURFACE, dp(12), BORDER, dp(1))
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val kpiRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val (dBox, dVal) = makeKpi("COMPLETED", GREEN)
        val (aBox, aVal) = makeKpi("ACTIVE", CYAN)
        val (fBox, fVal) = makeKpi("FAILED", RED)
        kpiDone = dVal; kpiActive = aVal; kpiFailed = fVal
        kpiRow.addView(dBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        kpiRow.addView(aBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        kpiRow.addView(fBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        summary.addView(kpiRow, matchWrap(bottom = 10))

        val pctRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pctRow.addView(label("Total Completion", 12f, TEXT_SUB), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        overallPctLabel = label("0%", 12f, TEXT, bold = true)
        pctRow.addView(overallPctLabel)
        summary.addView(pctRow, matchWrap(bottom = 6))

        overallBarTrack = FrameLayout(this).apply {
            background = roundRect(Color.parseColor("#222A3A"), dp(5))
        }
        overallBarFill = View(this).apply { background = roundRect(GREEN, dp(5)) }
        overallBarTrack.addView(overallBarFill, FrameLayout.LayoutParams(0, dp(9)))
        summary.addView(overallBarTrack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(9)))

        wrap.addView(summary, matchWrap(left = 14, right = 14, bottom = 10))
        wrap.addView(
            sectionTitle("HISTORY").apply { setPadding(dp(16), dp(2), dp(16), dp(4)) }
        )

        val scroll = ScrollView(this)
        historyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(18))
        }
        scroll.addView(historyContainer)
        wrap.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return wrap
    }

    private fun makeKpi(title: String, color: Int): Pair<LinearLayout, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundRect(SURFACE_ALT, dp(8))
            setPadding(dp(6), dp(8), dp(6), dp(8))
        }
        val valView = label("0", 18f, color, bold = true)
        box.addView(valView)
        box.addView(label(title, 9f, TEXT_MUTED, bold = true))
        return box to valView
    }

    // -------------------------------------------------------------- Actions
    private fun switchTab(key: String) {
        activeTab = key
        dropView.visibility = if (key == "drop") View.VISIBLE else View.GONE
        downloadingView.visibility = if (key == "downloading") View.VISIBLE else View.GONE
        progressView.visibility = if (key == "progress") View.VISIBLE else View.GONE

        navItems.forEach { (k, triple) ->
            val active = k == key
            triple.first.setBackgroundColor(if (active) ACCENT else Color.TRANSPARENT)
            triple.second.setTextColor(if (active) ACCENT else TEXT_MUTED)
            triple.third.setTextColor(if (active) TEXT else TEXT_MUTED)
        }
        lastDlSig = ""
        lastProgressSig = ""
        if (key == "downloading") renderDownloading()
        if (key == "progress") renderProgress()
    }

    private fun refreshChips() {
        fmtChips.forEach { (k, v) ->
            val sel = k == selectedFormat
            v.background = roundRectStroke(if (sel) ACCENT else SURFACE, dp(8), if (sel) ACCENT else BORDER, dp(1))
            v.setTextColor(if (sel) TEXT else TEXT_SUB)
        }
        engineChips.forEach { (m, v) ->
            val sel = m == engineMode
            v.background = roundRectStroke(if (sel) Color.parseColor("#1D263B") else SURFACE, dp(8), if (sel) CYAN else BORDER, dp(1))
            v.setTextColor(if (sel) CYAN else TEXT_SUB)
        }
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim() ?: ""
        val url = URL_REGEX.find(clip)?.value ?: clip
        if (url.isNotEmpty()) {
            urlInput.setText(url)
            dropStatus.text = "Link pasted from clipboard"
            dropStatus.setTextColor(CYAN)
        } else {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startDownloadFromInput() {
        val url = urlInput.text.toString().trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            dropStatus.text = "Enter a valid http:// or https:// URL"
            dropStatus.setTextColor(AMBER)
            return
        }
        val item = DownloadItem(
            id = System.currentTimeMillis().toString(),
            url = url,
            fmt = selectedFormat,
            engine = engineMode.name,
            title = url,
            status = "Queued"
        )
        synchronized(itemsLock) { items.add(0, item) }
        urlInput.setText("")
        dropStatus.text = "Added to queue!"
        dropStatus.setTextColor(GREEN)

        DownloadEngine.enqueue(this, item) {
            runOnUiThread {
                synchronized(itemsLock) { HistoryStore.save(this, items) }
                lastDlSig = ""
                lastProgressSig = ""
            }
        }
        switchTab("downloading")
    }

    private fun retryItem(item: DownloadItem) {
        if (item.isActive) return
        item.status = "Queued"
        item.progress = 0f
        item.speedBps = 0L
        item.etaSec = -1L
        item.downloadedBytes = 0L
        item.totalBytes = 0L
        item.error = ""
        DownloadEngine.enqueue(this, item) {
            runOnUiThread {
                synchronized(itemsLock) { HistoryStore.save(this, items) }
                lastDlSig = ""
                lastProgressSig = ""
            }
        }
        switchTab("downloading")
    }

    private fun clearCompleted() {
        synchronized(itemsLock) {
            items.removeAll { !it.isActive }
            HistoryStore.save(this, items)
        }
        lastProgressSig = ""
        renderProgress()
    }

    // -------------------------------------------------------------- Render
    private fun renderDownloading() {
        val active = synchronized(itemsLock) { items.filter { it.isActive } }
        dlCountLabel.text = "${active.size} active"

        val sig = active.joinToString("|") {
            "${it.id}:${it.status}:${it.progress.toInt()}:${it.downloadedBytes}:${it.speedBps}"
        }
        if (sig == lastDlSig) return
        lastDlSig = sig

        dlListContainer.removeAllViews()
        if (active.isEmpty()) {
            dlListContainer.addView(
                label("No active downloads.\n\nGo to Drop Link to paste a URL.", 13f, TEXT_MUTED).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(20), dp(70), dp(20), dp(20))
                }
            )
            return
        }

        active.forEach { it ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundRectStroke(SURFACE, dp(12), BORDER, dp(1))
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(
                label(Fmt.shorten(it.title.ifBlank { it.url }, 34), 13f, TEXT, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            )
            top.addView(pill(it.status, SURFACE_ALT, if (it.status == "Downloading") CYAN else AMBER))
            card.addView(top, matchWrap(bottom = 4))
            val engLabel = try { EngineMode.valueOf(it.engine).label } catch (_: Exception) { EngineMode.YTDLP.label }
            card.addView(label("${formatLabel(it.fmt)} • $engLabel", 10.5f, TEXT_MUTED), matchWrap(bottom = 7))

            val track = FrameLayout(this).apply { background = roundRect(Color.parseColor("#222A3A"), dp(4)) }
            val fill = View(this).apply { background = roundRect(ACCENT, dp(4)) }
            track.addView(fill, FrameLayout.LayoutParams(0, dp(8)))
            card.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)))
            track.post {
                val w = (track.width * (it.progress / 100f)).toInt().coerceIn(0, track.width)
                fill.layoutParams = FrameLayout.LayoutParams(w, dp(8))
            }

            val bot = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            val sizeTxt = if (it.totalBytes > 0) "${Fmt.bytes(it.downloadedBytes)} / ${Fmt.bytes(it.totalBytes)}"
            else Fmt.bytes(it.downloadedBytes)
            bot.addView(
                label("${"%.1f".format(it.progress)}% • ${Fmt.speed(it.speedBps)} • ETA ${Fmt.eta(it.etaSec)} • $sizeTxt", 10.5f, TEXT_SUB),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            bot.addView(
                actionButton("Cancel", Color.parseColor("#2B181B"), RED, 10.5f) {
                    it.status = "Cancelling"
                    DownloadEngine.cancel(it.id)
                }
            )
            card.addView(bot)
            dlListContainer.addView(card, matchWrap(bottom = 8))
        }
    }

    private fun renderProgress() {
        val snap = synchronized(itemsLock) { items.toList() }
        val done = snap.count { it.status == "Completed" }
        val active = snap.count { it.isActive }
        val failed = snap.count { it.status == "Failed" || it.status == "Cancelled" }
        kpiDone.text = done.toString()
        kpiActive.text = active.toString()
        kpiFailed.text = failed.toString()

        val avg = if (snap.isEmpty()) 0f else snap.map { if (it.status == "Completed") 100f else it.progress }.average().toFloat()
        overallPctLabel.text = "${avg.toInt()}%"
        overallBarTrack.post {
            val w = (overallBarTrack.width * (avg / 100f)).toInt().coerceIn(0, overallBarTrack.width)
            overallBarFill.layoutParams = FrameLayout.LayoutParams(w, dp(9))
        }

        val hist = snap.filter { !it.isActive }
        val sig = hist.joinToString("|") { "${it.id}:${it.status}:${it.totalBytes}:${it.error}" }
        if (sig == lastProgressSig) return
        lastProgressSig = sig

        historyContainer.removeAllViews()
        if (hist.isEmpty()) {
            historyContainer.addView(
                label("No completed downloads yet.", 13f, TEXT_MUTED).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(20), dp(50), dp(20), dp(20))
                }
            )
            return
        }

        hist.forEach { it ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundRectStroke(SURFACE, dp(12), BORDER, dp(1))
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(
                label(Fmt.shorten(it.title.ifBlank { it.url }, 32), 13f, TEXT, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            )
            val stColor = when (it.status) {
                "Completed" -> GREEN
                "Failed" -> RED
                else -> AMBER
            }
            top.addView(pill(it.status, SURFACE_ALT, stColor))
            card.addView(top, matchWrap(bottom = 3))

            card.addView(
                label("${formatLabel(it.fmt)} • ${Fmt.bytes(it.totalBytes)} • ${it.createdAt}", 10.5f, TEXT_MUTED)
            )
            if (it.error.isNotBlank()) {
                card.addView(label(it.error, 10.5f, RED).apply { setPadding(0, dp(3), 0, 0) })
            }

            val btns = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, 0)
            }
            if (it.status == "Completed" && it.fileUri.isNotBlank()) {
                btns.addView(
                    actionButton("Open", Color.parseColor("#162923"), GREEN, 11f) {
                        try {
                            val i = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(Uri.parse(it.fileUri), "*/*")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(i)
                        } catch (_: Exception) {
                            Toast.makeText(this, "Saved in Downloads/DropDL", Toast.LENGTH_SHORT).show()
                        }
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
                )
            } else if (it.status != "Completed") {
                btns.addView(
                    actionButton("Retry", Color.parseColor("#1F1A38"), ACCENT, 11f) { retryItem(it) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
                )
            }
            btns.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            btns.addView(
                actionButton("Remove", SURFACE_ALT, TEXT_MUTED, 11f) {
                    synchronized(itemsLock) {
                        items.removeAll { x -> x.id == it.id }
                        HistoryStore.save(this, items)
                    }
                    lastProgressSig = ""
                    renderProgress()
                }
            )
            card.addView(btns)
            historyContainer.addView(card, matchWrap(bottom = 8))
        }
    }

    // -------------------------------------------------------------- Helpers
    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun label(text: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
        }

    private fun sectionTitle(text: String): TextView = label(text, 10.5f, TEXT_MUTED, bold = true)

    private fun pill(text: String, bg: Int, fg: Int): TextView = label(text, 9.5f, fg, bold = true).apply {
        background = roundRect(bg, dp(6))
        setPadding(dp(8), dp(4), dp(8), dp(4))
    }

    private fun actionButton(text: String, bg: Int, fg: Int, sizeSp: Float = 12f, onClick: () -> Unit): TextView =
        label(text, sizeSp, fg, bold = true).apply {
            gravity = Gravity.CENTER
            background = roundRect(bg, dp(8))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onClick() }
        }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(BORDER)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun roundRect(color: Int, radiusPx: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx.toFloat()
        setColor(color)
    }

    private fun roundRectStroke(color: Int, radiusPx: Int, strokeColor: Int, strokePx: Int): GradientDrawable =
        roundRect(color, radiusPx).apply { setStroke(strokePx, strokeColor) }

    private fun matchWrap(left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(left), dp(top), dp(right), dp(bottom))
        }
}
