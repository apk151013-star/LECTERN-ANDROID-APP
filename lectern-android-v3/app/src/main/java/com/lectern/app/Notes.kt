package com.lectern.app

import java.io.IOException

/**
 * Turns a transcript into notes.
 *
 *  1. Gemini writes the notes (it can read the whole transcript at once).
 *  2. If Gemini fails (bad key, quota, outage, blocked, cut off) → Groq writes them instead.
 *  3. Groq has a small per-minute token limit, so its transcript is split into chunks at line / sentence
 *     boundaries (never mid-sentence), each chunk is written up with the headings so far as context
 *     (so topics stay connected), a chunk that is too big or whose answer is cut off is split again
 *     rather than summarised away, and the pieces are finally merged into one organised document.
 */
object Notes {
    val DEFAULT_PROMPT = """You are an expert teacher and note-taker. Turn the raw, auto-transcribed class transcript into complete, well-organised study notes.

How to work:
1. Understand every line and sentence in context. Transcripts contain recognition errors, half-sentences and repeats - repair them using the surrounding lines and the subject, without changing the meaning.
2. Connect related sentences, even when the teacher jumps back and forth, and group them under the topic they belong to. Keep the teaching order unless regrouping makes an idea clearer.
3. Keep EVERYTHING that carries information: every concept, definition, rule, formula, number, date, name, example, analogy, step, exception, tip and exam hint. Compress the wording, never the content. Remove only filler, greetings, repeated words and off-topic chatter.
4. Never invent facts. If something is unclear, write it as stated and mark it (unclear).

Format (Markdown):
- A "# " title, then "## " sections and "### " sub-sections that follow the lesson.
- Short bullet points; **bold** key terms and definitions; formulas, code and numbers in `backticks`; numbered lists for steps; "Example:" lines for examples.
- Finish with "## Key points" and "## Quick revision questions".
- Write in clear English."""

    class Result(val markdown: String, val engine: String, val note: String)

    private const val GROUNDING = "\n\nBase the notes strictly on the transcript. Never invent facts."

    // ───────────────────────────── entry point ─────────────────────────────
    fun make(s: Settings, transcript: String, progress: (String) -> Unit): Result {
        val text = transcript.trim()
        if (text.isEmpty()) throw IOException("The transcript is empty.")
        if (s.geminiKey.isBlank() && s.groqKey.isBlank())
            throw IOException("Add a Gemini key and/or a Groq key in Settings first.")

        var geminiProblem = ""
        if (s.geminiKey.isNotBlank()) {
            try {
                progress("Gemini is writing your notes…")
                return Result(geminiNotes(s, text, progress), "Gemini", "")
            } catch (e: Exception) {
                geminiProblem = (e.message ?: "unknown error").take(160)
                if (s.groqKey.isBlank())
                    throw IOException("$geminiProblem  (Add a Groq key in Settings to get an automatic backup.)")
                progress("Gemini could not write the notes. Switching to Groq…")
            }
        }
        return Result(groqNotes(s, text, progress), "Groq", geminiProblem)
    }

    // ───────────────────────────── Gemini ─────────────────────────────
    private fun geminiNotes(s: Settings, text: String, progress: (String) -> Unit): String {
        val llm = { sys: String, usr: String, _: Int -> Api.geminiGenerate(s, sys, usr) }
        return pipeline(s, text, llm, "Gemini", chunkChars = 120_000, mergeChars = 60_000, chunkOut = 30_000, progress = progress)
    }

    // ───────────────────────────── Groq (chunked) ─────────────────────────────
    private fun groqNotes(s: Settings, text: String, progress: (String) -> Unit): String {
        val llm = { sys: String, usr: String, max: Int -> Api.groqChat(s, sys, usr, max) }
        // Malayalam / non-Latin text costs many more tokens per character, so use smaller chunks.
        val nonLatin = text.count { it.code > 0x2FF }.toDouble() / text.length.coerceAtLeast(1)
        val chunk = if (nonLatin > 0.25) 1500 else 7000
        return pipeline(s, text, llm, "Groq", chunkChars = chunk, mergeChars = 9000, chunkOut = 2500, progress = progress)
    }

    // ───────────────────────────── the shared pipeline ─────────────────────────────
    private class Ctx(
        val s: Settings,
        val llm: (String, String, Int) -> Out,
        val label: String,
        val chunkOut: Int
    )

    private fun pipeline(
        s: Settings, text: String, llm: (String, String, Int) -> Out, label: String,
        chunkChars: Int, mergeChars: Int, chunkOut: Int, progress: (String) -> Unit
    ): String {
        val ctx = Ctx(s, llm, label, chunkOut)
        var size = chunkChars

        // Small enough for one request → one coherent document, nothing to stitch.
        if (text.length <= chunkChars) {
            try {
                val o = llm(s.prompt + GROUNDING, userMsg(s, text), if (label == "Groq") 3500 else 30_000)
                if (!o.cut) return o.text.trim()
            } catch (e: ApiError) {
                if (!sizeProblem(e)) throw e
            }
            size = maxOf(800, text.length / 2)   // too big for the limits after all → chunk it
        }

        val chunks = splitTranscript(text, size)
        val notes = ArrayList<String>()
        var outline = emptyList<String>()
        chunks.forEachIndexed { i, c ->
            progress("$label: writing notes for part ${i + 1} of ${chunks.size}…")
            val prev = if (i > 0) chunks[i - 1].takeLast(450) else ""
            val n = chunkNotes(ctx, c, i + 1, chunks.size, outline, prev, 0)
            notes += n
            outline = (outline + headingsOf(n)).takeLast(40)
        }
        val stitched = notes.joinToString("\n\n")

        // Merge into one organised document when the draft fits in a single request.
        if (stitched.length <= mergeChars) {
            progress("$label: organising everything into one document…")
            try {
                val sys = s.prompt + GROUNDING + """

The user message contains DRAFT NOTES written part by part from consecutive sections of ONE lecture.
Produce the final notes: put split or repeated topics under a single heading, order them logically, smooth the transitions, and add the title and the closing sections requested above.
Do NOT delete any fact, definition, formula, number, name or example from the draft."""
                val o = llm(sys, "DRAFT NOTES:\n\n$stitched", if (label == "Groq") 3500 else 30_000)
                if (!o.cut && o.text.length >= stitched.length * 0.85) return o.text.trim()
            } catch (e: Exception) { /* keep the stitched notes — they are complete */ }
        }
        progress("$label: adding title and summary…")
        return finish(ctx, stitched)
    }

    private fun chunkNotes(ctx: Ctx, chunk: String, i: Int, n: Int, outline: List<String>, prevTail: String, depth: Int): String {
        val sys = ctx.s.prompt + GROUNDING + """

IMPORTANT - you are working on PART $i of $n of one long lecture; the lecture is split into consecutive parts because it is too long for one request.
- Write notes for THIS part only, but keep every fact, definition, formula, number, name, example and step in it. Compress wording, never content.
- Do NOT write a document title, "Key points" or "Quick revision questions" - ignore any instruction above that asks for them; they are added at the very end.
- Use ## and ### headings. If this part continues the last topic of the previous part, continue under that topic without repeating the heading or earlier content.
- Text under CONTEXT is earlier transcript shown only so you know where this part begins. Do not write notes for it.""" +
            (if (outline.isNotEmpty()) "\nHeadings written so far:\n" + outline.joinToString("\n") else "")
        val usr = userMsg(ctx.s, chunk, prevTail)
        try {
            val o = ctx.llm(sys, usr, ctx.chunkOut)
            if (!o.cut) return o.text.trim()
        } catch (e: ApiError) {
            if (!sizeProblem(e)) throw e
        }
        // Too large for the limits, or the answer was cut off → split this part again instead of losing anything.
        val parts = splitTranscript(chunk, maxOf(300, chunk.length * 6 / 10))
        if (parts.size < 2 || depth >= 5)
            throw IOException("A section of the transcript is too large for ${ctx.label}'s current limits.")
        val res = ArrayList<String>()
        var ol = outline
        var tail = prevTail
        for (p in parts) {
            val r = chunkNotes(ctx, p, i, n, ol, tail, depth + 1)
            res += r
            ol = (ol + headingsOf(r)).takeLast(40)
            tail = p.takeLast(450)
        }
        return res.joinToString("\n\n")
    }

    /** Title + closing sections (key points / revision questions) for notes that were stitched from parts. */
    private fun finish(ctx: Ctx, stitched: String): String {
        return try {
            val sys = "You finish a set of study notes. Output EXACTLY this format and nothing else:\n" +
                "TITLE: <a short title for the lecture>\n===\n<closing sections in Markdown>\n\n" +
                "For the closing sections, follow the closing-section requirements in the note instructions below " +
                "(for example Key points and Quick revision questions). If they request none, leave everything after === empty.\n\n" +
                "NOTE INSTRUCTIONS:\n" + ctx.s.prompt
            val o = ctx.llm(sys, "OUTLINE OF THE NOTES:\n\n" + digest(stitched), 1500)
            val title = Regex("(?im)^TITLE:\\s*(.+)$").find(o.text)?.groupValues?.get(1)?.trim()?.trim('#', ' ', '*')
                ?: "Class notes"
            val closing = o.text.substringAfter("===", "").trim()
            "# $title\n\n$stitched" + if (closing.isNotEmpty()) "\n\n$closing" else ""
        } catch (e: Exception) {
            "# Class notes\n\n$stitched"   // the notes themselves are complete; only the extras are missing
        }
    }

    // ───────────────────────────── helpers ─────────────────────────────
    private fun userMsg(s: Settings, body: String, context: String = ""): String {
        val sb = StringBuilder("Subject: ${s.subject.ifBlank { "not given" }}\n\n")
        if (context.isNotBlank()) sb.append("CONTEXT (earlier transcript, for understanding only):\n…").append(context).append("\n\n")
        return sb.append("TRANSCRIPT:\n").append(body).toString()
    }

    private fun sizeProblem(e: ApiError): Boolean {
        val m = e.message.orEmpty()
        return e.code == 413 || m.contains("request too large", true) ||
            (e.code == 400 && (m.contains("too large", true) || m.contains("context", true) || m.contains("reduce", true)))
    }

    private fun headingsOf(md: String) = md.lines().filter { it.trimStart().startsWith("#") }.map { it.trim() }

    private fun digest(md: String, cap: Int = 5000): String {
        val sb = StringBuilder()
        var kept = 0
        for (l in md.lines()) {
            if (l.trimStart().startsWith("#")) { sb.append(l).append('\n'); kept = 0 }
            else if (l.isNotBlank() && kept < 2) { sb.append(l).append('\n'); kept++ }
            if (sb.length > cap) break
        }
        return sb.toString()
    }

    private val SENTENCE_END = Regex("(?<=[.!?\u0964\u3002])\\s+")

    /**
     * Splits at line boundaries first, then at sentence boundaries, and only as a last resort at a space.
     * A self-check guarantees that not a single non-space character is lost.
     */
    fun splitTranscript(text: String, max: Int): List<String> {
        val units = ArrayList<String>()
        for (line in text.lines()) {
            val l = line.trim()
            if (l.isEmpty()) continue
            if (l.length <= max) units += l else units += splitLong(l, max)
        }
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (u in units) {
            if (cur.isNotEmpty() && cur.length + 1 + u.length > max) { out += cur.toString(); cur.setLength(0) }
            if (cur.isNotEmpty()) cur.append('\n')
            cur.append(u)
        }
        if (cur.isNotEmpty()) out += cur.toString()

        val before = text.count { !it.isWhitespace() }
        val after = out.sumOf { c -> c.count { !it.isWhitespace() } }
        return if (before == after) out else text.chunked(max)   // never lose text
    }

    private fun splitLong(line: String, max: Int): List<String> {
        val res = ArrayList<String>()
        val cur = StringBuilder()
        for (sentence in line.split(SENTENCE_END)) {
            var piece = sentence
            while (piece.length > max) {
                var cut = piece.lastIndexOf(' ', max)
                if (cut <= 0) cut = max
                if (cur.isNotEmpty()) { res += cur.toString(); cur.setLength(0) }
                res += piece.substring(0, cut).trim()
                piece = piece.substring(cut).trim()
            }
            if (cur.isNotEmpty() && cur.length + 1 + piece.length > max) { res += cur.toString(); cur.setLength(0) }
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(piece)
        }
        if (cur.isNotEmpty()) res += cur.toString()
        return res
    }

    // ───────────────────────────── export (Word / PDF) ─────────────────────────────
    private fun inl(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace(Regex("\\*\\*([^*]+)\\*\\*"), "<b>$1</b>").replace(Regex("\\*([^*]+)\\*"), "<i>$1</i>")
        .replace(Regex("`([^`]+)`"), "<code>$1</code>")

    fun toHtml(md: String): String {
        val sb = StringBuilder()
        var list = false
        for (raw in md.lines()) {
            val l = raw.trimEnd()
            val li = Regex("^\\s*[-*•]\\s+(.*)").find(l)
            if (li != null) {
                if (!list) { sb.append("<ul>"); list = true }
                sb.append("<li>${inl(li.groupValues[1])}</li>"); continue
            }
            if (list) { sb.append("</ul>"); list = false }
            val h = Regex("^(#{1,4})\\s+(.*)").find(l)
            if (h != null) { val n = minOf(h.groupValues[1].length, 3); sb.append("<h$n>${inl(h.groupValues[2])}</h$n>") }
            else if (l.trim() == "---") sb.append("<hr/>")
            else if (l.isNotBlank()) sb.append("<p>${inl(l)}</p>")
        }
        if (list) sb.append("</ul>")
        return sb.toString()
    }

    fun page(md: String, forWord: Boolean = false) =
        "<html ${if (forWord) "xmlns:o=\"urn:schemas-microsoft-com:office:office\" xmlns:w=\"urn:schemas-microsoft-com:office:word\"" else ""}>" +
            "<head><meta charset=\"utf-8\"><style>body{font-family:'Noto Sans Malayalam',Calibri,sans-serif;font-size:12pt;line-height:1.5}" +
            "h1{color:#1A2150}h2{color:#1A2150;border-bottom:1px solid #ccc}h3{color:#2F5496}code{background:#eef0f8}</style></head><body>${toHtml(md)}</body></html>"
}
