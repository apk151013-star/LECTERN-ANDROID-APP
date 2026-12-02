package com.lectern.app

import android.content.Context
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Keeps the transcript on disk line by line, so nothing is lost if the app is closed,
 * killed by the system, or the phone restarts in the middle of a class.
 */
object Store {
    val lines = CopyOnWriteArrayList<String>()
    private var loaded = false

    private fun tf(c: Context) = File(c.filesDir, "transcript.txt")

    @Synchronized
    fun load(c: Context) {
        if (loaded) return
        loaded = true
        val f = tf(c)
        if (f.exists()) lines.addAll(f.readLines().filter { it.isNotBlank() })
    }

    @Synchronized
    fun append(c: Context, line: String) {
        val clean = line.replace('\n', ' ').trim()
        if (clean.isEmpty()) return
        lines.add(clean)
        runCatching { tf(c).appendText(clean + "\n") }
    }

    @Synchronized
    fun clear(c: Context) {
        lines.clear()
        runCatching { tf(c).delete() }
    }

    fun text(): String = lines.joinToString("\n")

    fun wordCount(): Int = lines.sumOf { l -> l.trim().split(Regex("\\s+")).size }

    // ── Notes (last generated) ───────────────────────────────────────────────
    fun saveNotes(c: Context, md: String, badge: String) {
        runCatching {
            File(c.filesDir, "notes.md").writeText(md)
            File(c.filesDir, "notes_badge.txt").writeText(badge)
        }
    }

    fun loadNotes(c: Context): Pair<String, String> {
        val n = File(c.filesDir, "notes.md")
        val b = File(c.filesDir, "notes_badge.txt")
        return Pair(
            if (n.exists()) runCatching { n.readText() }.getOrDefault("") else "",
            if (b.exists()) runCatching { b.readText() }.getOrDefault("") else ""
        )
    }

    fun clearNotes(c: Context) {
        runCatching { File(c.filesDir, "notes.md").delete(); File(c.filesDir, "notes_badge.txt").delete() }
    }
}
