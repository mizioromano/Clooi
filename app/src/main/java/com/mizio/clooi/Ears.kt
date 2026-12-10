package com.mizio.clooi

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/** Le orecchie: riconoscimento vocale di Android in italiano. */
class Ears(private val ctx: Context) {
    private var rec: SpeechRecognizer? = null
    var listening = false
        private set

    /** onText riceve la frase capita; onNothing se non ha capito niente o c'è stato silenzio. */
    private var retried = false

    fun listen(onStart: () -> Unit, onText: (String) -> Unit, onNothing: (String) -> Unit) {
        retried = false
        start(onStart, onText, onNothing)
    }

    private fun start(onStart: () -> Unit, onText: (String) -> Unit, onNothing: (String) -> Unit) {
        cancel()
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) { onNothing("Riconoscimento vocale non disponibile"); return }
        val r = SpeechRecognizer.createSpeechRecognizer(ctx)
        rec = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { listening = true; onStart() }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onError(error: Int) {
                listening = false
                // errori passeggeri (servizio scollegato, occupato): riprova una volta da solo
                if (!retried && (error == 11 || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT)) {
                    retried = true
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ start(onStart, onText, onNothing) }, 500)
                    return
                }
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

    fun cancel() {
        listening = false
        rec?.let { try { it.cancel() } catch (_: Exception) {}; it.destroy() }
        rec = null
    }
}
