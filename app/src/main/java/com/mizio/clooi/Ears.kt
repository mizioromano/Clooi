package com.mizio.clooi

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/** Le orecchie: riconoscimento vocale di Android in italiano. */
class Ears(private val ctx: Context) {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /** Un solo riconoscitore riusato: distruggerlo e ricrearlo ogni volta faceva fallire spesso
     *  il primo tentativo (errore "client"/"scollegato") → riprova → secondo bip. */
    private var rec: SpeechRecognizer? = null
    /** Vero anche mentre aspetta di riprovare, così l'orecchio di "Clooi" non riprende il microfono. */
    var listening = false
        private set

    /** onText riceve la frase capita; onNothing se non ha capito niente o c'è stato silenzio. */
    private var retried = false
    /** Ogni ascolto ha il suo numero: le risposte e i tentativi di uno vecchio vengono ignorati. */
    private var session = 0

    fun listen(onStart: () -> Unit, onText: (String) -> Unit, onNothing: (String) -> Unit) {
        retried = false
        start(++session, onStart, onText, onNothing)
    }

    private fun start(id: Int, onStart: () -> Unit, onText: (String) -> Unit, onNothing: (String) -> Unit) {
        if (id != session) return
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) { listening = false; onNothing("Riconoscimento vocale non disponibile"); return }
        rec?.let { if (listening) try { it.cancel() } catch (_: Exception) {} }
        val r = rec ?: SpeechRecognizer.createSpeechRecognizer(ctx).also { rec = it }
        var started = false
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (id != session) return
                listening = true
                if (!started) { started = true; onStart() }
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onError(error: Int) {
                if (id != session) return
                // errori passeggeri (servizio scollegato, occupato): riprova una volta da solo, con un
                // riconoscitore nuovo. Solo se non era ancora partito: se aveva già fatto il bip e ascoltato,
                // riprovare vuol dire un secondo bip.
                if (!retried && !started && (error == 11 || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT)) {
                    retried = true
                    release()
                    listening = true
                    main.postDelayed({ start(id, onStart, onText, onNothing) }, 600)
                    return
                }
                listening = false
                val why = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "silenzio"
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "rete"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "permesso microfono"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "occupato"
                    else -> "errore $error"
                }
                onNothing(why)
            }
            override fun onResults(results: Bundle?) {
                if (id != session) return
                listening = false
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (text.isNullOrBlank()) onNothing("silenzio") else onText(text)
            }
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "it-IT")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        }
        listening = true
        r.startListening(i)
    }

    /** Smette di ascoltare (il riconoscitore resta pronto per la prossima volta). */
    fun cancel() {
        session++
        if (listening) rec?.let { try { it.cancel() } catch (_: Exception) {} }
        listening = false
    }

    private fun release() {
        rec?.let { try { it.cancel() } catch (_: Exception) {}; try { it.destroy() } catch (_: Exception) {} }
        rec = null
    }

    fun destroy() { cancel(); release() }
}
