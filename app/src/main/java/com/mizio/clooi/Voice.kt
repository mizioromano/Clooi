package com.mizio.clooi

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

/**
 * La voce del robot.
 * Se è impostato il server Kokoro sul NAS usa quello (voce "Sara robottino calmo"),
 * altrimenti (o se il NAS non risponde) usa la sintesi vocale Google del telefono con tono e velocità uguali.
 */
class Voice(private val ctx: Context, private val prefs: Prefs) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var player: MediaPlayer? = null
    private var pendingDone: (() -> Unit)? = null
    private var generation = 0

    init {
        tts = TextToSpeech(ctx) { st ->
            if (st == TextToSpeech.SUCCESS) {
                tts?.language = Locale.ITALIAN
                ttsReady = true
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { main.post { finish() } }
            @Deprecated("old") override fun onError(id: String?) { main.post { finish() } }
        })
    }

    val speaking get() = pendingDone != null

    /** Pronuncia il testo; onDone viene chiamato alla fine (anche se fallisce). */
    fun speak(text: String, onDone: () -> Unit = {}) {
        stop()
        val clean = text.replace(Regex("[*_#`]"), "").trim()
        if (clean.isEmpty()) { onDone(); return }
        pendingDone = onDone
        val gen = ++generation
        val url = prefs.voiceUrl
        if (url.isNotBlank()) {
            thread {
                val file = try { fetchKokoro(url, clean) } catch (_: Exception) { null }
                main.post {
                    if (gen != generation) return@post
                    if (file != null) playFile(file) else speakAndroid(clean)
                }
            }
        } else {
            speakAndroid(clean)
        }
    }

    fun stop() {
        generation++
        player?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        player = null
        tts?.stop()
        pendingDone = null
    }

    fun shutdown() {
        stop()
        tts?.shutdown()
    }

    /** Quando ha finito di parlare l'ultima volta (per non sentire l'eco della propria voce). */
    @Volatile var lastSpokeEnd = 0L
        private set

    private fun finish() {
        lastSpokeEnd = android.os.SystemClock.elapsedRealtime()
        val cb = pendingDone
        pendingDone = null
        cb?.invoke()
    }

    private fun speakAndroid(text: String) {
        val t = tts
        if (t == null || !ttsReady) { finish(); return }
        t.setPitch(prefs.pitch)
        t.setSpeechRate(prefs.speed)
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "looi-" + generation)
    }

    private fun fetchKokoro(base: String, text: String): File {
        val conn = URL("$base/tts").openConnection() as HttpURLConnection
        conn.connectTimeout = 3000
        conn.readTimeout = 30000
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        val body = JSONObject()
            .put("text", text)
            .put("voice", prefs.voiceName)
            .put("speed", prefs.speed.toDouble())
            .put("pitch", prefs.pitch.toDouble())
            .put("lang", "it")
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
        val f = File(ctx.cacheDir, "voce.wav")
        conn.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
        return f
    }

    private fun playFile(f: File) {
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            mp.setDataSource(f.absolutePath)
            mp.setOnCompletionListener { finish(); it.release(); if (player == it) player = null }
            mp.setOnErrorListener { m, _, _ -> finish(); m.release(); if (player == m) player = null; true }
            mp.prepare()
            player = mp
            mp.start()
        } catch (_: Exception) {
            finish()
        }
    }
}
