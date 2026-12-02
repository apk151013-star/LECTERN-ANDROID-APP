package com.lectern.app

import android.content.Context

/** Everything the user configures. Keys are stored on the device only. */
data class Settings(
    val groqKey: String,
    val geminiKey: String,
    val mode: String,          // english | mixed | malayalam | auto
    val subject: String,
    val prompt: String,        // the prompt actually used (custom, or the default)
    val whisperModel: String,
    val geminiModel: String,
    val groqNotesModel: String
) {
    /** Every Groq key the user pasted (one per line). [groqKey] holds them all as typed. */
    val groqKeys: List<String> get() = KeyPool.parse(groqKey)

    companion object {
        const val DEF_WHISPER = "whisper-large-v3"
        const val DEF_GEMINI = "gemini-2.5-flash"
        const val DEF_GROQ_NOTES = "llama-3.3-70b-versatile"

        fun load(c: Context): Settings {
            val sp = c.getSharedPreferences("lectern", Context.MODE_PRIVATE)
            return Settings(
                groqKey = sp.getString("key_groq", "").orEmpty().trim(),
                geminiKey = sp.getString("key_gemini", "").orEmpty().trim(),
                mode = sp.getString("mode", "english").orEmpty(),
                subject = sp.getString("context", "").orEmpty().trim(),
                prompt = sp.getString("prompt", "").orEmpty().ifBlank { Notes.DEFAULT_PROMPT },
                whisperModel = sp.getString("whisper", "").orEmpty().ifBlank { DEF_WHISPER },
                geminiModel = sp.getString("gemini_model", "").orEmpty().ifBlank { DEF_GEMINI },
                groqNotesModel = sp.getString("groq_notes_model", "").orEmpty().ifBlank { DEF_GROQ_NOTES }
            )
        }
    }
}
