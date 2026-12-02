Lectern for Android

Records the audio your phone is playing (a live class, a recorded lecture), transcribes it, and turns the transcript into organised study notes you can copy or export.

Version 3.1 · Android 10+ (API 29) · Kotlin · No account or server needed

What it does
Record: captures audio played by other apps using Android's audio-playback capture. It runs as a foreground service, so recording continues in the background.
Transcribe: sends short audio clips to Groq Whisper and saves every transcript line to the phone as soon as it arrives.
Make notes: Gemini writes structured Markdown notes. If Gemini fails, Groq (Llama) writes them automatically.
Export: copy the notes, or save them as Markdown, Word (.doc) or PDF.
Job	Service used
Speech to text	Groq Whisper (whisper-large-v3)
Notes (first choice)	Gemini (gemini-2.5-flash)
Notes (fallback)	Groq Llama 3.3 70B, then Llama 3.1 8B
Features
Languages: English, mixed, Malayalam, or auto-detect.
Multiple Groq keys: paste one key per line. Keys are used in order. A key that hits a rate limit is paused until it recovers, and an invalid key is skipped. A live panel shows each key's status.
No lost transcript: every line is saved to disk immediately. A clip that fails leaves a visible [segment not transcribed] marker instead of silently disappearing.
Long transcripts on Groq: the transcript is split at line and sentence boundaries (never mid-sentence). Each part is written up with the headings so far as context, split again if too large or cut off, and merged into one document with a title, key points and revision questions.
Automatic rate-limit handling: waits follow retry-after, and the app falls back to the 8B model if the daily limit of the 70B model is used up.
Editable note prompt: Notes tab, then Edit prompt, or Settings, then Note-writing prompt. Use Reset to default to go back. The same prompt is used by both Gemini and Groq.
Optional full transcript can be added to the copy and export output.
Setup

You need free API keys:

Groq: https://console.groq.com
Gemini: https://aistudio.google.com

Open the app, go to Settings, paste your keys, then use the Record tab. Android will ask for microphone and audio-capture permission the first time.

Build
Install Android Studio with JDK 17.
Open this folder and let Gradle sync.
Run on a device or emulator (Android 10+), or build from the command line:
gradle assembleDebug

The APK is created at app/build/outputs/apk/debug/.

Project structure
app/src/main/java/com/lectern/app/
  MainActivity.kt    UI (Record, Transcript, Notes, Settings tabs) and exports
  CaptureService.kt  Foreground service: audio capture and clip upload
  Api.kt             Groq Whisper, Groq chat and Gemini requests
  KeyPool.kt         Multi-key rotation and rate-limit tracking
  Notes.kt           Note generation, chunking, default prompt
  Settings.kt        User settings (stored on the device)
  Store.kt           Saves transcript and notes to local storage
  Md.kt              Markdown rendering
Privacy
API keys are stored only on your device (private app storage).
Audio clips go to Groq for transcription, and transcript text goes to Gemini or Groq for note writing. Nothing is sent anywhere else.
Transcripts and notes are saved on the phone, and Clear deletes them.
Never commit API keys to this repository. local.properties is ignored through .gitignore.
Permissions
Permission	Why
INTERNET	Calls to Groq and Gemini
RECORD_AUDIO	Required by Android for audio capture
FOREGROUND_SERVICE and FOREGROUND_SERVICE_MEDIA_PROJECTION	Keeps recording in the background
POST_NOTIFICATIONS	Shows the recording notification with a Stop button
WAKE_LOCK	Keeps recording while the screen is off
Limitations
Android only lets an app capture another app's audio if that app allows it. Some apps block audio capture, so nothing will be recorded from them.
Audio is captured from media playback, not from phone calls.
Free-tier Groq and Gemini quotas apply. Adding more than one Groq key helps with long sessions.
Use it only where recording is permitted, and follow the rules of your institution and the content's owner.
Version history
3.1: multi-key Groq pool with live key status; automatic fallback from Gemini to Groq.
3.0: UI rebuilt from scratch. Version 2.0 crashed on launch because a view was added to a second parent (IllegalStateException: The specified child already has a parent).
License

Add a license of your choice (for example MIT) before making the repository public.
