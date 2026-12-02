package com.lectern.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * Records the audio other apps play (AudioPlaybackCapture) and sends it to Groq Whisper.
 * Only audio is captured — never video or screenshots.
 * Runs as a foreground service, so it keeps working with the screen off or Lectern in the background.
 * Every transcribed line is saved to disk immediately (see [Store]).
 */
class CaptureService : Service() {
    companion object {
        const val START = "start"
        const val STOP = "stop"
        const val SR = 16000
        const val NOTIF_ID = 1
        const val CHANNEL = "lectern_rec"

        @Volatile var running = false
        @Volatile var startedAt = 0L
        @Volatile var lastStatus = ""
        @Volatile var onStatus: ((String) -> Unit)? = null
    }

    private var proj: MediaProjection? = null
    private var rec: AudioRecord? = null
    private var wl: PowerManager.WakeLock? = null
    @Volatile private var alive = false
    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        when (i?.action) {
            STOP -> if (alive) alive = false else { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
            START -> if (!alive && !running) begin(i)
        }
        return START_NOT_STICKY
    }

    private fun status(m: String) { lastStatus = m; onStatus?.invoke(m) }

    private fun notif(text: String): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, CaptureService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle("Lectern is recording your class")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(0, "Stop", stop).build())
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun publish(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notif(text))
    }

    /** Keeps the notification fresh so you can always see Lectern is working in the background. */
    private val ticker = object : Runnable {
        override fun run() {
            if (!alive) return
            val secs = (System.currentTimeMillis() - startedAt) / 1000
            val keys = KeyPool.brief().let { if (it.isEmpty()) "" else "  ·  $it" }
            publish("%02d:%02d  ·  %d lines transcribed%s".format(secs / 60, secs % 60, Store.lines.size, keys))
            handler.postDelayed(this, 5000)
        }
    }

    private fun begin(i: Intent) {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Lectern recording", NotificationManager.IMPORTANCE_LOW))
        try {
            startForeground(NOTIF_ID, notif("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (e: Exception) { fail("Error: could not start the background service (${e.message})"); return }

        Store.load(this)
        val settings = Settings.load(this)
        if (settings.groqKeys.isEmpty()) { fail("Error: add your Groq API key in Settings first."); return }
        KeyPool.configure(settings.groqKey, newSession = true)   // a new class: forgive old rejections, reset counters
        Api.stopBy = 0L
        Api.onAudioEvent = { m -> status(m) }                   // "Key 1 hit its daily limit — switched to the next key."

        try {
            val code = i.getIntExtra("code", 0)
            @Suppress("DEPRECATION") val data = i.getParcelableExtra<Intent>("data")
                ?: throw IllegalStateException("Audio-capture permission was not passed to the service")
            val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
            p.registerCallback(object : MediaProjection.Callback() { override fun onStop() { alive = false } }, handler)
            proj = p
            val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
            val r = AudioRecord.Builder().setAudioFormat(fmt).setAudioPlaybackCaptureConfig(cfg)
                .setBufferSizeInBytes(SR * 2 * 4).build()
            if (r.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("Could not start audio capture")
            rec = r
        } catch (e: Exception) { fail("Error: ${e.message ?: "capture failed"}"); return }

        wl = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lectern:recording").apply { acquire(8 * 60 * 60 * 1000L) }

        alive = true; running = true; startedAt = System.currentTimeMillis()
        status("Listening")
        handler.post(ticker)
        Thread { loop(settings) }.start()
    }

    private fun fail(m: String) {
        status(m)
        running = false; alive = false
        Api.onAudioEvent = null
        runCatching { proj?.stop() }
        runCatching { wl?.release() }
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    private fun loop(s: Settings) {
        val queue = Executors.newSingleThreadExecutor()   // one worker → transcript lines stay in order
        val clock = SimpleDateFormat("HH:mm", Locale.getDefault())
        var tail = ""
        val buf = ShortArray(4096)
        var pcm = ByteArrayOutputStream()
        var samples = 0
        var silent = 0.0
        var voiced = false
        var clipStart = System.currentTimeMillis()

        fun flush() {
            if (samples == 0) return
            val bytes = pcm.toByteArray()
            val v = voiced
            val stamp = clock.format(Date(clipStart))
            pcm = ByteArrayOutputStream(); samples = 0; silent = 0.0; voiced = false
            clipStart = System.currentTimeMillis()
            if (!v) return   // skip pure silence
            queue.execute {
                try {
                    val text = Api.transcribe(wav(bytes), s, tail)
                    if (text.isNotEmpty()) {
                        tail = (tail + " " + text).takeLast(250)
                        Store.append(applicationContext, "$stamp  $text")
                    }
                    // Transcription is flowing again: clear any "key switched / waiting" message.
                    if (lastStatus.startsWith("Key ") || lastStatus.startsWith("All Groq keys")) status("Listening")
                } catch (e: Exception) {
                    val m = e.message.orEmpty()
                    if (e is ApiError && e.code == 401) {
                        status("Error: ${m.ifBlank { "Groq rejected your API key" }} — check Settings.")
                        alive = false
                    } else {
                        // Keep a visible marker so a gap in the transcript is never silent.
                        Store.append(applicationContext, "$stamp  [segment not transcribed: ${m.take(70)}]")
                        status("Error: ${m.take(120)}")
                    }
                }
            }
        }

        try {
            val r = rec!!
            r.startRecording()
            while (alive) {
                val n = r.read(buf, 0, buf.size)
                if (n < 0) { status("Error: audio capture stopped (code $n)"); break }
                if (n == 0) continue
                var sum = 0.0
                val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (k in 0 until n) { val x = buf[k] / 32768.0; sum += x * x; bb.putShort(buf[k]) }
                pcm.write(bb.array()); samples += n
                val rms = sqrt(sum / n)
                if (rms > 0.008) { voiced = true; silent = 0.0 } else silent += n.toDouble() / SR
                val secs = samples.toDouble() / SR
                // Cut at a natural pause after 8 s, or force a cut at 28 s (Whisper's window is 30 s).
                if ((secs >= 8 && silent >= 0.6) || secs >= 28) flush()
            }
            flush()
            runCatching { r.stop() }
            r.release()
        } catch (e: Exception) {
            status("Error: ${e.message}")
        } finally {
            runCatching { proj?.stop() }
            queue.shutdown()
            // Let the last clips finish. If every key is out of quota, don't wait past ~90 s after Stop.
            Api.stopBy = System.currentTimeMillis() + 85_000L
            queue.awaitTermination(100, TimeUnit.SECONDS)
            Api.onAudioEvent = null
            running = false
            handler.post {
                handler.removeCallbacksAndMessages(null)
                runCatching { wl?.release() }
                if (!lastStatus.startsWith("Error")) status("Stopped — ${Store.lines.size} lines saved")
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
        }
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray()).put("fmt ".toByteArray())
        h.putInt(16).putShort(1).putShort(1).putInt(SR).putInt(SR * 2).putShort(2).putShort(16)
        h.put("data".toByteArray()).putInt(pcm.size)
        return h.array() + pcm
    }
}
