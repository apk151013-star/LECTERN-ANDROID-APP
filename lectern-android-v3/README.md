# Lectern 3.0

Records the audio your phone plays (a live class, a recorded lecture), transcribes it, and turns it into organised study notes.

| Job | Who does it |
|---|---|
| Record + transcribe | **Groq** Whisper (`whisper-large-v3`) |
| Write the notes | **Gemini** first |
| If Gemini fails (bad key, quota, outage, cut off) | **Groq** (Llama 3.3 70B → 8B backup) writes them automatically |

## Why 2.0 would not open
`MainActivity` built its cards by adding views that were still children of another layout. Android throws
`IllegalStateException: The specified child already has a parent` in `onCreate`, so the app closed instantly.
The UI is rebuilt from scratch in 3.0 (fresh views only), with a proper theme and launcher icon.

## Long transcripts on Groq (no information loss)
Groq's free tier allows ~12,000 tokens/minute. For Groq the transcript is:
1. split at **line, then sentence** boundaries (never mid-sentence; a self-check verifies no character is dropped),
2. written up part by part, each part seeing the **headings so far** and a little earlier transcript, so topics stay connected,
3. **split again** (not summarised) if a part is too big or its answer is cut off,
4. rate-limit waits are automatic (`retry-after`), falling back to the 8B model if the daily limit of the 70B is used up,
5. merged into one organised document (title, key points, revision questions).

Every transcribed line is saved to disk the moment it arrives, and failed segments leave a visible
`[segment not transcribed]` marker instead of silently disappearing.

## Edit the note prompt
Notes tab → **Edit prompt** (or Settings → Note-writing prompt). Change it, or **Reset to default**.
The prompt is used by both Gemini and Groq.

## Build
Open the folder in Android Studio (JDK 17) → Sync → Run, or `gradle assembleDebug`. Android 10+.
Free keys: https://console.groq.com and https://aistudio.google.com
