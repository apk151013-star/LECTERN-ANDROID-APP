package com.lectern.app

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan

/** A tiny Markdown renderer so the notes look designed on screen (headings, bullets, bold, code). */
object Md {
    private const val F = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
    private val HEAD = Regex("^(#{1,4})\\s+(.*)")
    private val BULLET = Regex("^(\\s*)[-*•]\\s+(.*)")
    private val NUM = Regex("^(\\s*)(\\d+[.)])\\s+(.*)")

    fun render(md: String, text: Int, gold: Int, dim: Int, codeBg: Int, indentPx: Int): CharSequence {
        val sb = SpannableStringBuilder()
        for (raw in md.lines()) {
            val l = raw.trimEnd()
            if (l.isBlank()) continue
            val h = HEAD.find(l)
            val b = BULLET.find(l)
            val n = NUM.find(l)
            when {
                h != null -> {
                    val lvl = h.groupValues[1].length
                    if (sb.isNotEmpty()) sb.append("\n")
                    val st = sb.length
                    inline(sb, h.groupValues[2], text, codeBg)
                    sb.setSpan(RelativeSizeSpan(when (lvl) { 1 -> 1.45f; 2 -> 1.25f; 3 -> 1.1f; else -> 1f }), st, sb.length, F)
                    sb.setSpan(StyleSpan(Typeface.BOLD), st, sb.length, F)
                    sb.setSpan(ForegroundColorSpan(if (lvl <= 2) gold else text), st, sb.length, F)
                    sb.append("\n")
                }
                b != null -> {
                    val level = b.groupValues[1].length / 2
                    val st = sb.length
                    sb.append("•  ")
                    sb.setSpan(ForegroundColorSpan(gold), st, sb.length, F)
                    inline(sb, b.groupValues[2], text, codeBg)
                    sb.append("\n")
                    sb.setSpan(LeadingMarginSpan.Standard(indentPx * level + indentPx / 4, indentPx * level + indentPx), st, sb.length, F)
                }
                n != null -> {
                    val st = sb.length
                    sb.append(n.groupValues[2]).append("  ")
                    sb.setSpan(ForegroundColorSpan(gold), st, sb.length, F)
                    inline(sb, n.groupValues[3], text, codeBg)
                    sb.append("\n")
                    sb.setSpan(LeadingMarginSpan.Standard(indentPx / 4, indentPx + indentPx / 4), st, sb.length, F)
                }
                l.trim() == "---" -> {
                    val st = sb.length
                    sb.append("────────────────────\n")
                    sb.setSpan(ForegroundColorSpan(dim), st, sb.length, F)
                }
                else -> { inline(sb, l, text, codeBg); sb.append("\n") }
            }
        }
        return sb
    }

    private fun inline(sb: SpannableStringBuilder, t: String, text: Int, codeBg: Int) {
        var i = 0
        while (i < t.length) {
            if (t.startsWith("**", i)) {
                val e = t.indexOf("**", i + 2)
                if (e > i + 2) {
                    val st = sb.length
                    sb.append(t, i + 2, e)
                    sb.setSpan(StyleSpan(Typeface.BOLD), st, sb.length, F)
                    sb.setSpan(ForegroundColorSpan(0xFFFFFFFF.toInt()), st, sb.length, F)  // bold terms in pure white
                    i = e + 2; continue
                }
            }
            if (t[i] == '`') {
                val e = t.indexOf('`', i + 1)
                if (e > i + 1) {
                    val st = sb.length
                    sb.append(t, i + 1, e)
                    sb.setSpan(TypefaceSpan("monospace"), st, sb.length, F)
                    sb.setSpan(BackgroundColorSpan(codeBg), st, sb.length, F)
                    i = e + 1; continue
                }
            }
            sb.append(t[i]); i++
        }
    }
}
