package com.lectern.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

/**
 * Holds every Groq key the user pasted (one per line) and tracks the state of each one:
 *  - READY    : can be used now
 *  - LIMITED  : hit a rate limit (minute / hourly / daily); comes back by itself when the reset time passes
 *  - REJECTED : invalid or expired; skipped for the rest of the session
 *
 * Limits are tracked per "scope" because Groq limits speech (audio seconds) and notes (tokens) separately:
 *  "audio" for transcription, "chat:<model>" for each notes model. Only the "audio" scope decides the
 *  live key panel's colours while recording.
 *
 * Keys are always tried in the order the user listed them, so key 1 is used until it runs out, then key 2, etc.
 * A key that has recovered is used again.
 */
object KeyPool {
    const val AUDIO = "audio"

    private class Cool(val until: Long, val kind: String, val exact: Boolean)
    private class Entry(val key: String) {
        var rejected: String? = null
        var uses = 0                           // clips transcribed with this key this session
        val cool = HashMap<String, Cool>()     // scope -> active cooldown
    }

    enum class State { READY, IN_USE, LIMITED, REJECTED }
    class Row(val index: Int, val tail: String, val state: State, val detail: String)
    class Snap(val header: String, val rows: List<Row>, val allBlocked: Boolean)

    private val entries = ArrayList<Entry>()
    private var lastKey: String? = null

    // ───────────────────────────── setup ─────────────────────────────
    /** Splits whatever the user typed (newlines, spaces, commas) into a clean, de-duplicated key list. */
    fun parse(raw: String): List<String> =
        raw.split(Regex("[\\s,;]+")).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /**
     * Loads the keys. Cooldowns of keys that are still present are kept (they are real limits).
     * [newSession] = a class is starting: forgive earlier rejections and reset the per-class counters.
     */
    @Synchronized
    fun configure(raw: String, newSession: Boolean) {
        val keys = parse(raw)
        val old = entries.associateBy { it.key }
        entries.clear()
        for (k in keys) {
            val e = old[k] ?: Entry(k)
            if (newSession) { e.rejected = null; e.uses = 0 }
            entries.add(e)
        }
        if (newSession || lastKey !in keys) lastKey = null
    }

    // ───────────────────────────── picking a key ─────────────────────────────
    private fun usable(e: Entry, scope: String, now: Long) =
        e.rejected == null && (e.cool[scope]?.until ?: 0L) <= now

    @Synchronized fun total(): Int = entries.size

    @Synchronized fun allRejected(): Boolean = entries.isNotEmpty() && entries.all { it.rejected != null }

    /** First usable key in the user's order, or null if every key is limited / rejected right now. */
    @Synchronized
    fun acquire(scope: String): String? {
        val now = System.currentTimeMillis()
        return entries.firstOrNull { usable(it, scope, now) }?.key
    }

    @Synchronized
    fun anyReady(scope: String): Boolean {
        val now = System.currentTimeMillis()
        return entries.any { usable(it, scope, now) }
    }

    /** When the soonest non-rejected key becomes usable (epoch ms). Long.MAX_VALUE if none can. */
    @Synchronized
    fun nextReadyAt(scope: String): Long =
        entries.filter { it.rejected == null }.minOfOrNull { it.cool[scope]?.until ?: 0L } ?: Long.MAX_VALUE

    // ───────────────────────────── reporting results ─────────────────────────────
    @Synchronized
    fun markUsed(key: String, scope: String) {
        val e = entries.find { it.key == key } ?: return
        if (scope == AUDIO) { e.uses++; lastKey = key }
    }

    /** Puts [key] on cooldown. Returns a short description for the status line, e.g. "Key 1 hit its daily limit". */
    @Synchronized
    fun markLimited(key: String, scope: String, msg: String, retryAfterSec: Long): String {
        val i = entries.indexOfFirst { it.key == key }
        if (i < 0) return ""
        val kind = limitKind(msg)
        val fromMsg = parseWaitSec(msg)
        val fromHeader = if (retryAfterSec > 0) retryAfterSec.toDouble() else null
        val exact = fromMsg != null || fromHeader != null
        val sec = when {
            exact -> maxOf(fromMsg ?: 0.0, fromHeader ?: 0.0)
            kind == "daily" -> 3600.0
            kind == "hourly" -> 600.0
            else -> 20.0
        }
        entries[i].cool[scope] = Cool(System.currentTimeMillis() + (sec * 1000).toLong() + 500, kind, exact)
        return "Key ${i + 1} hit its $kind limit"
    }

    @Synchronized
    fun markRejected(key: String, msg: String): String {
        val i = entries.indexOfFirst { it.key == key }
        if (i < 0) return ""
        entries[i].rejected = if (msg.contains("expired", true)) "expired key" else "invalid or expired key"
        return "Key ${i + 1} was rejected (${entries[i].rejected})"
    }

    // ───────────────────────────── parsing Groq's messages ─────────────────────────────
    private fun limitKind(msg: String): String {
        val m = msg.lowercase()
        return when {
            "per day" in m || "(aspd)" in m || "(tpd)" in m || "(rpd)" in m -> "daily"
            "per hour" in m || "(asph)" in m -> "hourly"
            "per minute" in m || "(rpm)" in m || "(tpm)" in m || "(aspm)" in m -> "minute"
            else -> "rate"
        }
    }

    /** Reads Groq's "Please try again in 7m12.5s" into seconds, or null if it isn't there. */
    internal fun parseWaitSec(msg: String): Double? {
        val m = Regex("try again in\\s+((?:\\d+(?:\\.\\d+)?\\s*(?:ms|d|h|m|s)\\s*)+)", RegexOption.IGNORE_CASE).find(msg)
            ?: return null
        var total = 0.0
        for (p in Regex("(\\d+(?:\\.\\d+)?)\\s*(ms|d|h|m|s)", RegexOption.IGNORE_CASE).findAll(m.groupValues[1])) {
            val v = p.groupValues[1].toDouble()
            total += when (p.groupValues[2].lowercase()) {
                "ms" -> v / 1000.0
                "s" -> v
                "m" -> v * 60
                "h" -> v * 3600
                else -> v * 86400
            }
        }
        return total
    }

    // ───────────────────────────── formatting ─────────────────────────────
    fun clockAt(ms: Long): String {
        val sameDay = SimpleDateFormat("yyyyMMdd", Locale.US).let { it.format(Date(ms)) == it.format(Date()) }
        return SimpleDateFormat(if (sameDay) "h:mm a" else "d MMM, h:mm a", Locale.getDefault()).format(Date(ms))
    }

    private fun countdown(ms: Long): String {
        val s = ceil(ms.coerceAtLeast(0) / 1000.0).toLong()
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return when {
            h > 0 -> "in ${h}h ${m}m"
            m > 0 -> "in ${m}m ${sec}s"
            else -> "in ${sec}s"
        }
    }

    /** One-liner for the notification, e.g. "key 2/3" or "all keys at limit". */
    @Synchronized
    fun brief(): String {
        if (entries.isEmpty()) return ""
        val now = System.currentTimeMillis()
        val ready = entries.count { usable(it, AUDIO, now) }
        if (entries.all { it.rejected != null }) return "all keys rejected"
        if (ready == 0) return "all keys at limit"
        val i = entries.indexOfFirst { it.key == lastKey }
        return if (i >= 0) "key ${i + 1}/${entries.size}" else "${entries.size} keys"
    }

    /** Everything the live key panel needs. Safe to call every second. */
    @Synchronized
    fun snapshot(running: Boolean): Snap {
        val now = System.currentTimeMillis()
        val rows = ArrayList<Row>()
        var limited = 0; var rejected = 0
        entries.forEachIndexed { i, e ->
            val tail = "…" + e.key.takeLast(4)
            val audio = e.cool[AUDIO]?.takeIf { it.until > now }
            // Notes-model limits are shown as a side note; they don't stop transcription.
            val chat = e.cool.filter { it.key != AUDIO && it.value.until > now }.values.maxByOrNull { it.until }
            val chatNote = chat?.let { " · notes limit resets ${clockAt(it.until)}" }.orEmpty()
            val row = when {
                e.rejected != null -> { rejected++; Row(i + 1, tail, State.REJECTED, "Rejected · ${e.rejected}") }
                audio != null -> {
                    limited++
                    val kind = audio.kind.replaceFirstChar { it.uppercase() }
                    val est = if (audio.exact) "" else " · estimated"
                    Row(i + 1, tail, State.LIMITED,
                        "$kind limit reached · resets ${clockAt(audio.until)} (${countdown(audio.until - now)})$est")
                }
                running && e.key == lastKey ->
                    Row(i + 1, tail, State.IN_USE, "In use now · ${e.uses} clips$chatNote")
                else ->
                    Row(i + 1, tail, State.READY, "Ready" + (if (e.uses > 0) " · ${e.uses} clips" else "") + chatNote)
            }
            rows.add(row)
        }
        val ready = entries.size - limited - rejected
        val header = when {
            entries.isEmpty() -> ""
            rejected == entries.size -> "All keys were rejected — check them in Settings."
            ready == 0 -> {
                val next = entries.filter { it.rejected == null }.minOf { it.cool[AUDIO]?.until ?: now }
                "All keys at their limit. Next one is back at ${clockAt(next)} (${countdown(next - now)})." +
                    if (running) " Audio is being kept and will be transcribed." else ""
            }
            else -> {
                val idx = entries.indexOfFirst { it.key == lastKey }
                val parts = ArrayList<String>()
                parts += if (running && idx >= 0) "Using key ${idx + 1} of ${entries.size}"
                         else "${entries.size} key${if (entries.size == 1) "" else "s"} · $ready ready"
                if (limited > 0) parts += "$limited at limit"
                if (rejected > 0) parts += "$rejected rejected"
                parts.joinToString(" · ")
            }
        }
        return Snap(header, rows, entries.isNotEmpty() && ready == 0 && rejected < entries.size)
    }
}
