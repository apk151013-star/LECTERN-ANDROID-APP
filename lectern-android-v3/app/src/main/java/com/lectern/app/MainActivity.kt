package com.lectern.app

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintManager
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    // ── palette ──────────────────────────────────────────────────────────────
    private val C_BG_TOP = Color.parseColor("#0A0E1C")
    private val C_BG_BOT = Color.parseColor("#121A36")
    private val C_CARD = Color.parseColor("#161D38")
    private val C_CARD_2 = Color.parseColor("#1A2242")
    private val C_FIELD = Color.parseColor("#10152B")
    private val C_STROKE = Color.parseColor("#2A3459")
    private val C_GOLD = Color.parseColor("#E7C66A")
    private val C_GOLD_DEEP = Color.parseColor("#C79A3D")
    private val C_TEXT = Color.parseColor("#EDF0FB")
    private val C_DIM = Color.parseColor("#96A0C6")
    private val C_GREEN = Color.parseColor("#5BE49B")
    private val C_RED = Color.parseColor("#F27E6B")
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private val modes = listOf("english", "mixed", "malayalam", "auto")
    private val modeLabels = listOf(
        "Translate everything to English",
        "English + Malayalam (Malayalam script)",
        "Malayalam only",
        "Original language, any (no translation)"
    )
    private val whisperIds = listOf("whisper-large-v3", "whisper-large-v3-turbo")
    private val whisperLabels = listOf("whisper-large-v3 — most accurate", "whisper-large-v3-turbo — faster")

    private lateinit var sp: SharedPreferences
    private val ui = Handler(Looper.getMainLooper())

    // views
    private lateinit var pageViews: List<View>
    private lateinit var tabTexts: List<TextView>
    private lateinit var tabLines: List<View>
    private lateinit var rec: RecButton
    private lateinit var liveChip: TextView
    private lateinit var timerTv: TextView
    private lateinit var hintTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var checkTv: TextView
    private lateinit var keysTv: TextView
    private lateinit var keysCard: View
    private var keysShown = ""
    private lateinit var captionTv: TextView
    private lateinit var transcriptMeta: TextView
    private lateinit var transcriptTv: TextView
    private lateinit var transcriptScroll: ScrollView
    private lateinit var notesBadge: TextView
    private lateinit var notesStatus: TextView
    private lateinit var notesEmpty: TextView
    private lateinit var notesTv: TextView
    private lateinit var includeSw: Switch
    private lateinit var makeBtns: List<TextView>
    private lateinit var groqKey: EditText
    private lateinit var geminiKey: EditText
    private lateinit var geminiModel: EditText
    private lateinit var subject: EditText
    private lateinit var modeSp: Spinner
    private lateinit var whisperSp: Spinner
    private lateinit var promptPreview: TextView

    private var notesMd = ""
    private var notesBadgeText = ""
    private var shown = 0
    private var busy = false
    private var lastRunning = false
    private var pendingSave: ByteArray? = null
    private var printView: WebView? = null

    // ── permission / capture flow ────────────────────────────────────────────
    private val projLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            startForegroundService(
                Intent(this, CaptureService::class.java).setAction(CaptureService.START)
                    .putExtra("code", r.resultCode).putExtra("data", data)
            )
            setStatus("Starting…")
            toast("Lectern is recording in the background — see the notification.")
        } else setStatus("Audio-capture permission was not given", true)
    }
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            projLauncher.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        } else setStatus("Android needs the microphone permission to capture class audio", true)
    }
    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val data = pendingSave
        if (uri != null && data != null) {
            runCatching { contentResolver.openOutputStream(uri)?.use { it.write(data) } }
                .onSuccess { toast("Saved") }.onFailure { toast("Could not save: ${it.message}") }
        }
        pendingSave = null
    }

    // ── lifecycle ────────────────────────────────────────────────────────────
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        sp = getSharedPreferences("lectern", Context.MODE_PRIVATE)
        Store.load(this)
        val saved = Store.loadNotes(this)
        notesMd = saved.first; notesBadgeText = saved.second
        setContentView(buildUi())
        loadSettings()
        renderNotes()
        syncTranscript()
        refreshPromptPreview()
        show(if (Settings.load(this).groqKey.isBlank()) 3 else 0)
    }

    override fun onResume() {
        super.onResume()
        CaptureService.onStatus = { s -> runOnUiThread { setStatus(s, s.startsWith("Error")) } }
        if (CaptureService.lastStatus.isNotBlank()) setStatus(CaptureService.lastStatus, CaptureService.lastStatus.startsWith("Error"))
        lastRunning = !CaptureService.running   // force a refresh on the first tick
        refreshChecklist()
        ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        CaptureService.onStatus = null
        ui.removeCallbacks(tick)
        saveSettings()
    }

    override fun onDestroy() {
        super.onDestroy()
        printView = null
    }

    /** Once a second: update the timer and pull new transcript lines (the service saves them to disk). */
    private val tick = object : Runnable {
        override fun run() {
            val on = CaptureService.running
            if (on) {
                val secs = (System.currentTimeMillis() - CaptureService.startedAt) / 1000
                timerTv.text = "%02d:%02d".format(secs / 60, secs % 60)
            }
            if (on != lastRunning) { lastRunning = on; refreshRec() }
            syncTranscript()
            renderKeys()
            ui.postDelayed(this, 1000)
        }
    }

    // ── small helpers ────────────────────────────────────────────────────────
    private fun dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()

    private fun setStatus(m: String, err: Boolean = false) {
        statusTv.text = m
        statusTv.setTextColor(if (err) C_RED else if (m.startsWith("All Groq keys") || m.contains("limit")) C_GOLD else C_GREEN)
        statusTv.visibility = if (m.isBlank()) View.GONE else View.VISIBLE
    }

    private fun setNotesStatus(m: String, err: Boolean = false) {
        notesStatus.text = m
        notesStatus.setTextColor(if (err) C_RED else C_GOLD)
        notesStatus.visibility = if (m.isBlank()) View.GONE else View.VISIBLE
    }

    private fun fmtTime(secs: Long) = "%02d:%02d".format(secs / 60, secs % 60)

    // ── styling helpers ──────────────────────────────────────────────────────
    private fun card(vararg kids: View): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        val g = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(C_CARD, C_CARD_2))
        g.cornerRadius = dp(22).toFloat(); g.setStroke(dp(1), C_STROKE)
        c.background = g
        c.setPadding(dp(18), dp(16), dp(18), dp(18))
        kids.forEach { c.addView(it) }
        return c
    }

    private fun label(t: String): TextView {
        val v = TextView(this)
        v.text = t; v.textSize = 11.5f; v.setTextColor(C_GOLD); v.typeface = Typeface.DEFAULT_BOLD
        v.letterSpacing = 0.08f; v.setPadding(0, dp(12), 0, dp(6))
        return v
    }

    private fun note(t: String): TextView {
        val v = TextView(this)
        v.text = t; v.textSize = 12.5f; v.setTextColor(C_DIM); v.setPadding(0, dp(6), 0, 0)
        return v
    }

    private fun edit(hint: String, pwd: Boolean = false): EditText {
        val e = EditText(this)
        e.hint = hint; e.setHintTextColor(C_DIM); e.setTextColor(C_TEXT); e.textSize = 15f
        val g = GradientDrawable(); g.cornerRadius = dp(14).toFloat(); g.setColor(C_FIELD); g.setStroke(dp(1), C_STROKE)
        e.background = g
        e.setPadding(dp(14), dp(12), dp(14), dp(12))
        e.inputType = if (pwd) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT
        e.setSingleLine(true)
        return e
    }

    /** A tall, multi-line box for pasting several API keys, one per line. */
    private fun editKeys(hint: String): EditText {
        val e = EditText(this)
        e.hint = hint; e.setHintTextColor(C_DIM); e.setTextColor(C_TEXT); e.textSize = 14f
        val g = GradientDrawable(); g.cornerRadius = dp(14).toFloat(); g.setColor(C_FIELD); g.setStroke(dp(1), C_STROKE)
        e.background = g
        e.setPadding(dp(14), dp(12), dp(14), dp(12))
        e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        e.setSingleLine(false); e.minLines = 3; e.maxLines = 8; e.gravity = Gravity.TOP
        e.typeface = Typeface.MONOSPACE
        return e
    }

    private fun goldBtn(t: String, f: () -> Unit): TextView {
        val b = TextView(this)
        b.text = t; b.textSize = 15.5f; b.setTextColor(Color.parseColor("#221A06")); b.typeface = Typeface.DEFAULT_BOLD
        b.gravity = Gravity.CENTER; b.setPadding(dp(16), dp(14), dp(16), dp(14))
        val g = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(C_GOLD, C_GOLD_DEEP))
        g.cornerRadius = dp(18).toFloat()
        b.background = g
        b.setOnClickListener { f() }
        return b
    }

    private fun ghostBtn(t: String, f: () -> Unit): TextView {
        val b = TextView(this)
        b.text = t; b.textSize = 13.5f; b.setTextColor(C_GOLD); b.typeface = Typeface.DEFAULT_BOLD
        b.gravity = Gravity.CENTER; b.setPadding(dp(8), dp(12), dp(8), dp(12))
        val g = GradientDrawable(); g.cornerRadius = dp(16).toFloat(); g.setColor(Color.parseColor("#141B36")); g.setStroke(dp(1), C_GOLD_DEEP)
        b.background = g
        b.setOnClickListener { f() }
        return b
    }

    private fun spinner(items: List<String>): Spinner {
        val dark = ContextThemeWrapper(this, android.R.style.Theme_Material)
        val s = Spinner(this)
        val ad = ArrayAdapter(dark, android.R.layout.simple_spinner_item, items)
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        s.adapter = ad
        val g = GradientDrawable(); g.cornerRadius = dp(14).toFloat(); g.setColor(C_FIELD); g.setStroke(dp(1), C_STROKE)
        s.background = g
        s.setPadding(dp(8), dp(6), dp(8), dp(6))
        return s
    }

    private fun row(vararg btns: View): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        btns.forEachIndexed { i, v ->
            r.addView(v, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (i > 0) leftMargin = dp(8) })
        }
        return r
    }

    private fun page(vararg cards: View): ScrollView {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(16), dp(4), dp(16), dp(24))
        cards.forEachIndexed { i, c -> col.addView(c, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = if (i == 0) 0 else dp(12) }) }
        val sv = ScrollView(this)
        sv.isFillViewport = false
        sv.addView(col, ViewGroup.LayoutParams(MATCH, WRAP))
        return sv
    }

    private fun bodyText(): TextView {
        val t = TextView(this)
        t.setTextColor(C_TEXT); t.textSize = 15f; t.setTextIsSelectable(true)
        t.setLineSpacing(dp(3).toFloat(), 1f)
        return t
    }

    // ── custom record button ─────────────────────────────────────────────────
    private inner class RecButton(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private var phase = 0f
        private val pulse = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
        }
        var recording = false
            set(v) {
                field = v
                if (v) { if (!pulse.isStarted) pulse.start() } else { pulse.cancel(); phase = 0f }
                invalidate()
            }

        override fun onDetachedFromWindow() { pulse.cancel(); super.onDetachedFromWindow() }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f; val cy = height / 2f; val r = minOf(width, height) / 2f
            p.shader = null
            if (recording) {
                p.style = Paint.Style.STROKE; p.strokeWidth = dp(2).toFloat(); p.color = C_RED
                p.alpha = ((1f - phase) * 170).toInt()
                c.drawCircle(cx, cy, r * 0.66f + r * 0.34f * phase, p)
            }
            p.style = Paint.Style.STROKE; p.strokeWidth = dp(2).toFloat()
            p.color = if (recording) C_RED else C_GOLD; p.alpha = 255
            c.drawCircle(cx, cy, r * 0.66f, p)
            p.style = Paint.Style.FILL
            if (recording) {
                p.color = C_RED
                c.drawRoundRect(RectF(cx - r * 0.22f, cy - r * 0.22f, cx + r * 0.22f, cy + r * 0.22f), dp(8).toFloat(), dp(8).toFloat(), p)
            } else {
                p.shader = LinearGradient(cx, cy - r, cx, cy + r, C_GOLD, C_GOLD_DEEP, Shader.TileMode.CLAMP)
                c.drawCircle(cx, cy, r * 0.5f, p)
                p.shader = null
            }
        }
    }

    // ═════════════════════════════ UI ═════════════════════════════
    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(C_BG_TOP, C_BG_BOT))
        root.addView(header())

        val frame = FrameLayout(this)
        pageViews = listOf(recordPage(), transcriptPage(), notesPage(), settingsPage())
        pageViews.forEach { frame.addView(it, FrameLayout.LayoutParams(MATCH, MATCH)) }
        root.addView(frame, LinearLayout.LayoutParams(MATCH, 0, 1f))
        root.addView(tabBar(), LinearLayout.LayoutParams(MATCH, WRAP))
        return root
    }

    private fun header(): View {
        val h = LinearLayout(this)
        h.orientation = LinearLayout.HORIZONTAL
        h.gravity = Gravity.CENTER_VERTICAL
        h.setPadding(dp(22), dp(14), dp(22), dp(10))
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        val title = TextView(this)
        title.text = "Lectern"; title.textSize = 32f; title.setTextColor(C_GOLD)
        title.typeface = Typeface.create("serif", Typeface.BOLD_ITALIC)
        val tag = TextView(this)
        tag.text = "Every class, beautifully noted."; tag.textSize = 12.5f; tag.setTextColor(C_DIM)
        col.addView(title); col.addView(tag)
        h.addView(col, LinearLayout.LayoutParams(0, WRAP, 1f))
        liveChip = TextView(this)
        liveChip.text = "● REC"; liveChip.textSize = 12f; liveChip.setTextColor(C_RED); liveChip.typeface = Typeface.DEFAULT_BOLD
        liveChip.letterSpacing = 0.1f; liveChip.visibility = View.GONE
        h.addView(liveChip)
        return h
    }

    private fun tabBar(): View {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setBackgroundColor(C_BG_BOT)
        val names = listOf("Record", "Transcript", "Notes", "Settings")
        val texts = ArrayList<TextView>(); val lines = ArrayList<View>()
        names.forEachIndexed { i, n ->
            val cell = LinearLayout(this)
            cell.orientation = LinearLayout.VERTICAL
            val line = View(this)
            val t = TextView(this)
            t.text = n; t.textSize = 13f; t.gravity = Gravity.CENTER; t.setPadding(0, dp(14), 0, dp(14))
            cell.addView(line, LinearLayout.LayoutParams(dp(28), dp(3)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            cell.addView(t, LinearLayout.LayoutParams(MATCH, WRAP))
            cell.setOnClickListener { show(i) }
            bar.addView(cell, LinearLayout.LayoutParams(0, WRAP, 1f))
            texts += t; lines += line
        }
        tabTexts = texts; tabLines = lines
        return bar
    }

    private fun show(i: Int) {
        saveSettings()
        pageViews.forEachIndexed { k, v -> v.visibility = if (k == i) View.VISIBLE else View.GONE }
        tabTexts.forEachIndexed { k, t ->
            t.setTextColor(if (k == i) C_GOLD else C_DIM)
            t.typeface = if (k == i) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            val g = GradientDrawable(); g.cornerRadius = dp(2).toFloat()
            g.setColor(if (k == i) C_GOLD else Color.TRANSPARENT)
            tabLines[k].background = g
        }
        if (i == 0) refreshChecklist()
    }

    // ── Record page ──────────────────────────────────────────────────────────
    private fun recordPage(): View {
        timerTv = TextView(this)
        timerTv.text = "00:00"; timerTv.textSize = 48f; timerTv.setTextColor(C_TEXT); timerTv.gravity = Gravity.CENTER
        timerTv.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)

        rec = RecButton(this)
        rec.setOnClickListener { toggle() }

        hintTv = TextView(this)
        hintTv.textSize = 13.5f; hintTv.setTextColor(C_DIM); hintTv.gravity = Gravity.CENTER
        statusTv = TextView(this)
        statusTv.textSize = 13.5f; statusTv.gravity = Gravity.CENTER; statusTv.setPadding(0, dp(8), 0, 0)
        statusTv.visibility = View.GONE

        val hero = card(timerTv)
        hero.addView(rec, LinearLayout.LayoutParams(dp(150), dp(150)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(6) })
        hero.addView(hintTv, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        hero.addView(statusTv, LinearLayout.LayoutParams(MATCH, WRAP))

        checkTv = TextView(this)
        checkTv.textSize = 14f; checkTv.setTextColor(C_TEXT); checkTv.setLineSpacing(dp(4).toFloat(), 1f)
        captionTv = TextView(this)
        captionTv.textSize = 14.5f; captionTv.setTextColor(C_TEXT); captionTv.maxLines = 5; captionTv.ellipsize = TextUtils.TruncateAt.END
        captionTv.text = "Nothing transcribed yet."

        keysTv = TextView(this)
        keysTv.textSize = 13.5f; keysTv.setTextColor(C_TEXT); keysTv.setLineSpacing(dp(3).toFloat(), 1f)
        keysCard = card(label("GROQ KEYS — LIVE"), keysTv)
        keysCard.visibility = View.GONE

        refreshRec()
        return page(hero, keysCard, card(label("READY CHECK"), checkTv), card(label("LATEST LINE"), captionTv),
            card(label("HOW IT WORKS"), note("Groq Whisper transcribes the class audio as it plays. When you tap Make notes, Gemini writes the notes; if Gemini can't, Groq writes them automatically — splitting long transcripts into parts so nothing is lost.")))
    }

    private fun refreshRec() {
        val on = CaptureService.running
        rec.recording = on
        liveChip.visibility = if (on) View.VISIBLE else View.GONE
        hintTv.text = if (on) "Listening to your class audio. You can switch apps or turn the screen off — Lectern keeps recording."
        else "Tap to start. Android will ask for microphone and audio-capture permission."
        if (!on) timerTv.text = "00:00"
    }

    /** Live panel: which Groq key is in use, which hit its limit (and when it resets), which was rejected. */
    private fun renderKeys() {
        val snap = KeyPool.snapshot(CaptureService.running)
        if (snap.rows.isEmpty()) { keysCard.visibility = View.GONE; return }
        keysCard.visibility = View.VISIBLE
        val sb = SpannableStringBuilder()
        sb.append(snap.header)
        sb.setSpan(ForegroundColorSpan(if (snap.allBlocked) C_GOLD else C_TEXT), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        for (r in snap.rows) {
            val col = when (r.state) {
                KeyPool.State.IN_USE -> C_GREEN
                KeyPool.State.LIMITED -> C_GOLD
                KeyPool.State.REJECTED -> C_RED
                KeyPool.State.READY -> C_DIM
            }
            sb.append("\n\n")
            var st = sb.length
            sb.append("●  Key ${r.index}  ${r.tail}")
            sb.setSpan(ForegroundColorSpan(col), st, st + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), st + 3, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("\n")
            st = sb.length
            sb.append("    ${r.detail}")
            sb.setSpan(ForegroundColorSpan(col), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val str = sb.toString()
        if (str != keysShown) { keysShown = str; keysTv.text = sb }
    }

    private fun refreshChecklist() {
        val s = Settings.load(this)
        KeyPool.configure(s.groqKey, false)   // keep the live panel in step with what is saved
        renderKeys()
        val sb = SpannableStringBuilder()
        fun line(ok: Boolean, optional: Boolean, t: String) {
            val st = sb.length
            sb.append(if (ok) "✓   " else if (optional) "○   " else "✕   ")
            sb.setSpan(ForegroundColorSpan(if (ok) C_GREEN else if (optional) C_DIM else C_RED), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(t).append("\n")
        }
        val n = s.groqKeys.size
        line(n > 0, false, if (n > 1) "$n Groq keys — the next one takes over when one runs out" else "Groq key — records & transcribes")
        line(s.geminiKey.isNotBlank(), true, "Gemini key — writes the notes (Groq is the backup)")
        line(Store.lines.isNotEmpty(), true, "${Store.lines.size} transcript lines saved")
        if (sb.isNotEmpty()) sb.delete(sb.length - 1, sb.length)
        checkTv.text = sb
    }

    // ── Transcript page ──────────────────────────────────────────────────────
    private fun transcriptPage(): View {
        transcriptMeta = TextView(this)
        transcriptMeta.textSize = 12.5f; transcriptMeta.setTextColor(C_DIM)
        transcriptTv = bodyText()
        transcriptTv.textSize = 14.5f

        val makeBtn = goldBtn("Make notes") { makeNotes() }
        val copyBtn = ghostBtn("Copy") { copy(Store.text()) }
        val clearBtn = ghostBtn("Clear") { confirmClear() }

        val c = card(label("LIVE TRANSCRIPT"), transcriptMeta, transcriptTv)
        c.addView(makeBtn, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(14) })
        c.addView(row(copyBtn, clearBtn), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        val p = page(c)
        transcriptScroll = p
        return p
    }

    private fun syncTranscript() {
        val snap = Store.lines.toList()
        if (shown > snap.size) shown = 0
        if (shown < snap.size) {
            val add = snap.drop(shown).joinToString("\n\n")
            if (shown == 0) transcriptTv.text = add else transcriptTv.append("\n\n$add")
            shown = snap.size
            captionTv.text = snap.last()
            transcriptMeta.text = "${snap.size} lines · ${Store.wordCount()} words · saved on this phone"
            if (CaptureService.running) transcriptScroll.post { transcriptScroll.fullScroll(View.FOCUS_DOWN) }
        } else if (snap.isEmpty()) {
            transcriptTv.text = ""
            captionTv.text = "Nothing transcribed yet."
            transcriptMeta.text = "Empty — start listening on the Record tab."
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Clear transcript?")
            .setMessage("This deletes the saved transcript and the notes made from it.")
            .setPositiveButton("Clear") { _, _ ->
                Store.clear(this); Store.clearNotes(this)
                notesMd = ""; notesBadgeText = ""; shown = 0
                syncTranscript(); renderNotes(); refreshChecklist()
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ── Notes page ───────────────────────────────────────────────────────────
    private fun notesPage(): View {
        notesBadge = TextView(this)
        notesBadge.textSize = 12.5f; notesBadge.setTextColor(C_DIM)
        notesStatus = TextView(this)
        notesStatus.textSize = 13.5f; notesStatus.setPadding(0, dp(6), 0, dp(6)); notesStatus.visibility = View.GONE
        notesEmpty = TextView(this)
        notesEmpty.text = "No notes yet.\nRecord a class, then tap Make notes."
        notesEmpty.textSize = 14.5f; notesEmpty.setTextColor(C_DIM); notesEmpty.setPadding(0, dp(10), 0, dp(10))
        notesTv = bodyText()

        val makeBtn = goldBtn("Make notes") { makeNotes() }
        val promptBtn = ghostBtn("Edit prompt") { editPrompt() }
        makeBtns = listOf(makeBtn, promptBtn)

        includeSw = Switch(this)
        includeSw.text = "Add full transcript to copy / exports"
        includeSw.setTextColor(C_DIM); includeSw.textSize = 13f; includeSw.isChecked = true

        val mdBtn = ghostBtn("Markdown") { save("class-notes.md", exportText()?.toByteArray()) }
        val wordBtn = ghostBtn("Word") { save("class-notes.doc", exportText()?.let { Notes.page(it, true).toByteArray() }) }
        val pdfBtn = ghostBtn("PDF") { printPdf() }
        val copyBtn = ghostBtn("Copy") { exportText()?.let { copy(it) } }

        val top = card(label("NOTES"), notesBadge, notesStatus)
        top.addView(row(makeBtn, promptBtn), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        val body = card(notesEmpty, notesTv)
        val exp = card(label("EXPORT"), includeSw)
        exp.addView(row(copyBtn, mdBtn), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        exp.addView(row(wordBtn, pdfBtn), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        return page(top, body, exp)
    }

    private fun renderNotes() {
        val has = notesMd.isNotBlank()
        notesEmpty.visibility = if (has) View.GONE else View.VISIBLE
        notesTv.visibility = if (has) View.VISIBLE else View.GONE
        notesTv.text = if (has) Md.render(notesMd, C_TEXT, C_GOLD, C_DIM, Color.parseColor("#252E55"), dp(18)) else ""
        notesBadge.text = notesBadgeText
        notesBadge.visibility = if (notesBadgeText.isBlank()) View.GONE else View.VISIBLE
    }

    private fun setNotesBusy(b: Boolean) {
        busy = b
        makeBtns.forEach { it.alpha = if (b) 0.45f else 1f }
    }

    private fun makeNotes() {
        if (busy) { toast("Notes are already being written…"); return }
        saveSettings()
        val text = Store.text()
        if (text.isBlank()) { toast("The transcript is empty."); return }
        val s = Settings.load(this)
        KeyPool.configure(s.groqKey, false)
        if (s.groqKey.isBlank() && s.geminiKey.isBlank()) { toast("Add a Gemini or Groq key first."); show(3); return }
        setNotesBusy(true)
        setNotesStatus("Starting…")
        show(2)
        Thread {
            Api.onWait = { m -> runOnUiThread { setNotesStatus(m) } }
            try {
                val r = Notes.make(s, text) { m -> runOnUiThread { setNotesStatus(m) } }
                val badge = if (r.engine == "Gemini") "Written by Gemini"
                else if (r.note.isNotBlank()) "Written by Groq (Gemini unavailable: ${r.note})" else "Written by Groq"
                val stamp = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date())
                Store.saveNotes(this, r.markdown, "$badge · $stamp")
                runOnUiThread {
                    notesMd = r.markdown; notesBadgeText = "$badge · $stamp"
                    renderNotes(); setNotesStatus("")
                }
            } catch (e: Exception) {
                runOnUiThread { setNotesStatus("Notes failed: ${e.message}", true) }
            } finally {
                Api.onWait = null
                runOnUiThread { setNotesBusy(false) }
            }
        }.start()
    }

    private fun exportText(): String? {
        if (notesMd.isBlank()) { toast("Make notes first."); return null }
        return if (includeSw.isChecked && Store.lines.isNotEmpty())
            notesMd + "\n\n---\n\n## Full transcript\n\n" + Store.lines.joinToString("\n\n")
        else notesMd
    }

    // ── Settings page ────────────────────────────────────────────────────────
    private fun settingsPage(): View {
        groqKey = editKeys("Paste Groq keys — one per line")
        geminiKey = edit("Paste your Gemini key", true)
        geminiModel = edit(Settings.DEF_GEMINI)
        subject = edit("e.g. Class 12 Physics")
        modeSp = spinner(modeLabels)
        whisperSp = spinner(whisperLabels)
        promptPreview = TextView(this)
        promptPreview.textSize = 13f; promptPreview.setTextColor(C_DIM); promptPreview.maxLines = 4
        promptPreview.ellipsize = TextUtils.TruncateAt.END

        val groq = card(label("GROQ API KEYS"), groqKey,
            note("Free at console.groq.com. Groq transcribes your class (Whisper) and is the automatic backup for notes."),
            note("For long classes, add several keys, one per line. When a key hits its limit or expires, the next one takes over straight away, without a gap. Keys must come from different Groq accounts (keys from one account share a single limit), and only use keys whose owners agreed."),
            label("SPEECH MODEL"), whisperSp, label("OUTPUT LANGUAGE"), modeSp)
        val gem = card(label("GEMINI API KEY"), geminiKey,
            note("Free at aistudio.google.com. Gemini writes the notes; if it fails, Groq takes over."),
            label("GEMINI MODEL"), geminiModel)
        val cls = card(label("SUBJECT (OPTIONAL)"), subject,
            note("Helps spelling of technical terms in both the transcript and the notes."))
        val pr = card(label("NOTE-WRITING PROMPT"), promptPreview)
        pr.addView(ghostBtn("Edit prompt") { editPrompt() }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        return page(groq, gem, cls, pr)
    }

    private fun refreshPromptPreview() {
        val custom = sp.getString("prompt", "").orEmpty()
        promptPreview.text = if (custom.isBlank()) "Using the built-in prompt (recommended).\n\n" + Notes.DEFAULT_PROMPT.take(160) + "…"
        else "Using your custom prompt:\n\n$custom"
    }

    /** Lets the user read, change or reset the instructions the AI follows when writing notes. */
    private fun editPrompt() {
        val et = EditText(this)
        et.setText(sp.getString("prompt", "").orEmpty().ifBlank { Notes.DEFAULT_PROMPT })
        et.setTextColor(C_TEXT); et.textSize = 13.5f
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        et.gravity = Gravity.TOP; et.minLines = 12
        val g = GradientDrawable(); g.cornerRadius = dp(12).toFloat(); g.setColor(C_FIELD); g.setStroke(dp(1), C_STROKE)
        et.background = g; et.setPadding(dp(12), dp(12), dp(12), dp(12))
        val info = TextView(this)
        info.text = "Tell the AI exactly how to write your notes. Your instructions are used by both Gemini and Groq."
        info.textSize = 13f; info.setTextColor(C_DIM); info.setPadding(0, 0, 0, dp(10))
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(20), dp(8), dp(20), 0)
        col.addView(info); col.addView(et, LinearLayout.LayoutParams(MATCH, WRAP))
        val sv = ScrollView(this); sv.addView(col)
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Note-writing prompt")
            .setView(sv)
            .setPositiveButton("Save") { _, _ ->
                val t = et.text.toString().trim()
                sp.edit().putString("prompt", if (t.isBlank() || t == Notes.DEFAULT_PROMPT.trim()) "" else t).apply()
                refreshPromptPreview(); toast("Prompt saved")
            }
            .setNeutralButton("Reset to default") { _, _ ->
                sp.edit().remove("prompt").apply(); refreshPromptPreview(); toast("Default prompt restored")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadSettings() {
        groqKey.setText(sp.getString("key_groq", ""))
        geminiKey.setText(sp.getString("key_gemini", ""))
        geminiModel.setText(sp.getString("gemini_model", ""))
        subject.setText(sp.getString("context", ""))
        modeSp.setSelection(modes.indexOf(sp.getString("mode", "english")).coerceAtLeast(0))
        whisperSp.setSelection(whisperIds.indexOf(sp.getString("whisper", Settings.DEF_WHISPER)).coerceAtLeast(0))
    }

    private fun saveSettings() {
        if (!::groqKey.isInitialized) return
        sp.edit()
            .putString("key_groq", KeyPool.parse(groqKey.text.toString()).joinToString("\n"))
            .putString("key_gemini", geminiKey.text.toString().trim())
            .putString("gemini_model", geminiModel.text.toString().trim())
            .putString("context", subject.text.toString().trim())
            .putString("mode", modes[modeSp.selectedItemPosition.coerceIn(0, modes.size - 1)])
            .putString("whisper", whisperIds[whisperSp.selectedItemPosition.coerceIn(0, whisperIds.size - 1)])
            .apply()
    }

    // ── actions ──────────────────────────────────────────────────────────────
    private fun toggle() {
        saveSettings()
        if (CaptureService.running) {
            startService(Intent(this, CaptureService::class.java).setAction(CaptureService.STOP))
            setStatus("Finishing the last segment…")
            return
        }
        if (Settings.load(this).groqKey.isBlank()) { toast("Add your Groq key first."); show(3); return }
        permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
    }

    private fun copy(t: String) {
        if (t.isBlank()) { toast("Nothing to copy"); return }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Lectern", t))
        toast("Copied")
    }

    private fun save(name: String, data: ByteArray?) {
        if (data == null) return
        pendingSave = data
        saver.launch(name.replace(".", "-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + "."))
    }

    private fun printPdf() {
        val text = exportText() ?: return
        val wv = WebView(this); printView = wv
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView, u: String) {
                getSystemService(PrintManager::class.java)
                    .print("Class notes", v.createPrintDocumentAdapter("Class notes"), PrintAttributes.Builder().build())
            }
        }
        wv.loadDataWithBaseURL(null, Notes.page(text), "text/html", "utf-8", null)
    }
}
