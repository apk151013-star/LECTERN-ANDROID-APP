package com.lectern.app

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** An error returned by an API, with its HTTP status so callers can react (split, fall back, retry). */
class ApiError(val code: Int, message: String, val retryAfter: Long = 0) : IOException(message)

/** Model output. [cut] = the model stopped because it hit its output limit (so text is incomplete). */
class Out(val text: String, val cut: Boolean)

object Api {
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .build()

    private val JSON = "application/json".toMediaType()
    private val RETRY = setOf(429, 500, 502, 503, 504)

    /** Called with a human-readable message while waiting on a rate limit. */
    @Volatile var onWait: ((String) -> Unit)? = null

    /** Notified (audio scope) when a Groq key is switched, limited or rejected while recording. */
    @Volatile var onAudioEvent: ((String) -> Unit)? = null

    /** When the class has been stopped: don't wait for key limits to reset beyond this time (epoch ms). 0 = no cap. */
    @Volatile var stopBy = 0L

    /** One HTTP attempt. Throws [ApiError] for any non-2xx answer. */
    private fun once(build: () -> Request): String {
        return http.newCall(build()).execute().use { r ->
            val b = r.body?.string().orEmpty()
            if (r.isSuccessful) return@use b
            val msg = runCatching { JSONObject(b).optJSONObject("error")?.optString("message") }.getOrNull()
                .takeUnless { it.isNullOrBlank() } ?: b
            throw ApiError(r.code, msg.take(400), r.header("retry-after")?.toDoubleOrNull()?.toLong() ?: 0L)
        }
    }

    private fun send(label: String, build: () -> Request): String {
        val maxAttempts = if (label == "Gemini") 2 else 5
        var last: IOException? = null
        for (attempt in 0 until maxAttempts) {
            try {
                return once(build)
            } catch (e: ApiError) {
                last = e
                val m = e.message.orEmpty()
                val exhaustedForDay = m.contains("per day", true) || m.contains("daily", true)
                if (e.code !in RETRY || exhaustedForDay || attempt >= maxAttempts - 1) throw e
                val wait = if (e.code == 429)
                    (if (e.retryAfter > 0) e.retryAfter + 1 else 8L * (attempt + 1)).coerceIn(2L, 70L)
                else 2L * (attempt + 1)
                onWait?.invoke("$label is busy — continuing in ${wait}s…")
                Thread.sleep(wait * 1000)
            } catch (e: IOException) {
                last = e
                if (attempt >= 2) throw IOException("Network problem while contacting $label (${e.message})")
                Thread.sleep(2000L * (attempt + 1))
            }
        }
        throw last ?: IOException("$label request failed")
    }

    /**
     * Sends a Groq request using the key pool.
     *  - Rate limit (429): that key goes on cooldown and the SAME request is retried at once on the next ready key.
     *  - Invalid / expired key (401, 403, 400 "API key"): that key is dropped for the session, next key takes over.
     *  - Server errors / network drops: retried a few times with a short delay.
     *  - Every key limited at once: waits for the first one to recover, but never longer than [maxWaitMs]
     *    (and not past [stopBy] once the class has been stopped). After that it throws a 429 [ApiError].
     * [scope] separates limits: KeyPool.AUDIO for speech, "chat:<model>" for notes models.
     */
    private fun sendGroq(scope: String, maxWaitMs: Long, build: (String) -> Request): String {
        val hook: (String) -> Unit = { m -> (if (scope == KeyPool.AUDIO) onAudioEvent else onWait)?.invoke(m) }
        val deadline = System.currentTimeMillis() + maxWaitMs
        var serverFails = 0
        var netFails = 0
        while (true) {
            if (KeyPool.total() == 0) throw ApiError(401, "No Groq API key is set — add one in Settings.")
            if (KeyPool.allRejected()) throw ApiError(401, "Every Groq key was rejected — check them in Settings.")

            val key = KeyPool.acquire(scope)
            if (key == null) {
                val now = System.currentTimeMillis()
                val next = KeyPool.nextReadyAt(scope)
                val cap = if (stopBy > 0) minOf(deadline, stopBy) else deadline
                if (next > cap)
                    throw ApiError(429, "All Groq keys are at their limit (the next one resets at ${KeyPool.clockAt(next)})")
                hook("All Groq keys are at their limit — continuing at ${KeyPool.clockAt(next)}. Audio is kept.")
                Thread.sleep((next - now + 300).coerceIn(200L, 2000L))
                continue
            }

            try {
                val body = once { build(key) }
                KeyPool.markUsed(key, scope)
                return body
            } catch (e: ApiError) {
                val m = e.message.orEmpty()
                val badKey = e.code == 401 || e.code == 403 || (e.code == 400 && m.contains("api key", true))
                when {
                    e.code == 429 -> {
                        val ev = KeyPool.markLimited(key, scope, m, e.retryAfter)
                        hook(ev + if (KeyPool.anyReady(scope)) " — switched to the next key." else " — waiting for a reset.")
                    }
                    badKey -> {
                        val ev = KeyPool.markRejected(key, m)
                        hook(ev + if (KeyPool.anyReady(scope)) " — switched to the next key." else ".")
                    }
                    e.code in RETRY -> {
                        if (++serverFails > 4) throw e
                        Thread.sleep(2000L * serverFails)
                    }
                    else -> throw e   // e.g. 413 too large, 400 bad request: the caller decides (split, fall back)
                }
            } catch (e: IOException) {
                if (++netFails > 3) throw IOException("Network problem while contacting Groq (${e.message})")
                Thread.sleep(2000L * netFails)
            }
        }
    }

    // ═════════════════════════════ Groq: speech → text ═════════════════════════════
    private val JUNK = Regex(
        "^(thank you[.!]?|thanks for watching[.!]?|you[.]?|bye[.]?|\\.+|subtitles? by .*)$",
        RegexOption.IGNORE_CASE
    )

    fun transcribe(wav: ByteArray, s: Settings, tail: String): String {
        val translate = s.mode == "english"
        val model = if (translate) "whisper-large-v3" else s.whisperModel  // translation needs v3
        val url = "https://api.groq.com/openai/v1/audio/" + if (translate) "translations" else "transcriptions"
        val ctx = (s.subject + " " + tail).trim().takeLast(260)

        fun call(lang: String?, verbose: Boolean): JSONObject = JSONObject(sendGroq(KeyPool.AUDIO, 15 * 60_000L) { key ->
            val b = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", "clip.wav", wav.toRequestBody("audio/wav".toMediaType()))
                .addFormDataPart("model", model)
                .addFormDataPart("response_format", if (verbose) "verbose_json" else "json")
                .addFormDataPart("temperature", "0")
            lang?.let { b.addFormDataPart("language", it) }
            if (ctx.isNotBlank() && !translate) b.addFormDataPart("prompt", ctx)
            Request.Builder().url(url).header("Authorization", "Bearer $key").post(b.build()).build()
        })

        val text = when {
            translate -> call(null, false).optString("text")
            s.mode == "malayalam" -> call("ml", false).optString("text")
            s.mode == "auto" -> call(null, false).optString("text")
            else -> {   // "mixed": English + Malayalam. Whisper sometimes mislabels Malayalam, so re-check.
                val j = call(null, true)
                val lang = j.optString("language").lowercase()
                if (lang in listOf("english", "en", "malayalam", "ml")) j.optString("text")
                else call("ml", false).optString("text")
            }
        }.trim()
        return if (text.length < 2 || JUNK.matches(text)) "" else text
    }

    // ═════════════════════════════ Groq: notes (Llama) ═════════════════════════════
    fun groqChat(s: Settings, system: String, user: String, maxTokens: Int): Out {
        val models = listOf(s.groqNotesModel, Settings.DEF_GROQ_NOTES, "llama-3.1-8b-instant").distinct()
        var last: ApiError? = null
        for (m in models) {
            val body = JSONObject().put("model", m).put("temperature", 0.2).put("max_tokens", maxTokens)
                .put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user)))
                .toString()
            try {
                val j = JSONObject(sendGroq("chat:$m", 120_000L) { key ->
                    Request.Builder().url("https://api.groq.com/openai/v1/chat/completions")
                        .header("Authorization", "Bearer $key")
                        .post(body.toRequestBody(JSON)).build()
                })
                val ch = j.getJSONArray("choices").getJSONObject(0)
                return Out(ch.getJSONObject("message").optString("content"), ch.optString("finish_reason") == "length")
            } catch (e: ApiError) {
                val msg = e.message.orEmpty()
                val modelProblem = e.code == 404 || msg.contains("decommission", true) || msg.contains("does not exist", true)
                if (e.code == 401) throw IOException("Groq rejected the API key — check it in Settings.")
                // Too-large requests are handled by the caller (it splits the text); other client errors are real.
                if (!modelProblem && e.code !in RETRY) throw e
                last = e   // rate/daily limit or model problem → try the next Groq model (separate limits)
            }
        }
        throw last ?: IOException("Groq failed")
    }

    // ═════════════════════════════ Gemini: notes ═════════════════════════════
    fun geminiGenerate(s: Settings, system: String, user: String): Out {
        val models = listOf(s.geminiModel, Settings.DEF_GEMINI, "gemini-2.5-flash-lite", "gemini-2.0-flash").distinct()
        var last: ApiError? = null
        for (m in models) {
            val gen = JSONObject().put("temperature", 0.2).put("maxOutputTokens", 32768)
            if (m.contains("2.5") && !m.contains("pro")) {
                gen.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))  // spend tokens on the notes, not on thinking
            }
            val safety = JSONArray()
            for (c in listOf("HARASSMENT", "HATE_SPEECH", "SEXUALLY_EXPLICIT", "DANGEROUS_CONTENT"))
                safety.put(JSONObject().put("category", "HARM_CATEGORY_$c").put("threshold", "BLOCK_NONE"))
            val body = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                .put("contents", JSONArray().put(JSONObject().put("role", "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", user)))))
                .put("generationConfig", gen)
                .put("safetySettings", safety)
                .toString()
            try {
                val j = JSONObject(send("Gemini") {
                    Request.Builder()
                        .url("https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent")
                        .header("x-goog-api-key", s.geminiKey)
                        .post(body.toRequestBody(JSON)).build()
                })
                val block = j.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                if (block.isNotBlank()) throw IOException("Gemini blocked the request ($block)")
                val cand = j.optJSONArray("candidates")?.optJSONObject(0) ?: throw IOException("Gemini returned no answer")
                val parts = cand.optJSONObject("content")?.optJSONArray("parts")
                val text = if (parts == null) "" else (0 until parts.length()).joinToString("") { parts.getJSONObject(it).optString("text") }
                val reason = cand.optString("finishReason")
                if (text.isBlank()) throw IOException("Gemini returned an empty answer ($reason)")
                return Out(text, reason == "MAX_TOKENS")
            } catch (e: ApiError) {
                val badKey = e.code == 401 || e.code == 403 ||
                    (e.code == 400 && e.message.orEmpty().contains("API key", true))
                if (badKey) throw IOException("Gemini rejected the API key — check it in Settings.")
                last = e   // wrong model name / quota on this model → try the next one
            }
        }
        throw IOException("Gemini failed: ${last?.message ?: "unknown error"}")
    }
}
