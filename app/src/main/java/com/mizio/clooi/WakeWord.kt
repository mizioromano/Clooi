package com.mizio.clooi

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.text.Normalizer

/**
 * Orecchio sempre acceso per la parola di attivazione ("Clooi").
 * Usa Vosk: riconoscimento vocale offline, gratis, senza "bip" e senza internet.
 * Il modello italiano piccolo è dentro l'APK.
 */
class WakeWord(private val ctx: Context, private val prefs: Prefs) {

    var onWake: (() -> Unit)? = null
    var onState: ((String) -> Unit)? = null
    var lastHeard = ""
        private set

    private val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var service: SpeechService? = null
    var ready = false
        private set
    val running get() = service != null

    fun load() {
        onState?.invoke("preparo l'orecchio…")
        StorageService.unpack(ctx, "model-it", "model",
            { m ->
                model = m
                recognizer = Recognizer(m, 16000f)
                ready = true
                onState?.invoke("pronto")
            },
            { e -> onState?.invoke("errore modello: ${e.message}") })
    }

    /** Accende l'ascolto continuo (libera il microfono con pause()). */
    fun resume() {
        if (!ready || service != null) return
        try {
            recognizer?.reset()
            val s = SpeechService(recognizer, 16000f)
            s.startListening(listener)
            service = s
        } catch (e: Exception) {
            onState?.invoke("microfono occupato")
        }
    }

    /** Spegne l'ascolto e libera il microfono (per il riconoscimento Google o mentre parla). */
    fun pause() {
        service?.let { try { it.stop(); it.shutdown() } catch (_: Exception) {} }
        service = null
    }

    fun destroy() {
        pause()
        recognizer?.close()
        model?.close()
    }

    private val listener = object : RecognitionListener {
        override fun onPartialResult(hypothesis: String?) = check(hypothesis, "partial")
        override fun onResult(hypothesis: String?) = check(hypothesis, "text")
        override fun onFinalResult(hypothesis: String?) = check(hypothesis, "text")
        override fun onError(exception: Exception?) { main.post { pause(); onState?.invoke("errore: ${exception?.message}") } }
        override fun onTimeout() {}
    }

    private fun check(json: String?, field: String) {
        val text = try { JSONObject(json ?: return).optString(field) } catch (_: Exception) { return }
        if (text.isBlank()) return
        lastHeard = text
        if (matches(text)) {
            main.post {
                if (service == null) return@post
                pause()
                onWake?.invoke()
            }
        }
    }

    /** Il modello non conosce "Clooi", quindi accetta le parole che gli somigliano (cloe, clui, cloi, chloe…). */
    fun matches(text: String): Boolean {
        val name = norm(prefs.robotName)
        return text.split(' ').map { norm(it) }.any { w ->
            w.isNotEmpty() && (w == name || w in SIMILAR || CLOOI_LIKE.matches(w))
        }
    }

    private fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("[^a-z]"), "")

    companion object {
        private val SIMILAR = setOf("cloe", "clio", "clooi", "cloi", "clui", "chloe", "kloi", "cloy", "glooi", "cluj", "clou", "clu", "cloe", "croi", "loi")
        private val CLOOI_LIKE = Regex("^(c|k|ch|g)(l|r)(o|u|oo|ou)+(i|e|y|j)?$")
    }
}
