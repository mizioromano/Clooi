package com.mizio.clooi

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.google.mediapipe.tasks.audio.audioclassifier.AudioClassifier
import com.google.mediapipe.tasks.components.containers.AudioData
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.audio.core.RunningMode
import java.util.concurrent.Executors

/**
 * Sente i suoni dell'ambiente (sul telefono, gratis): musica, applausi, risate, cane, gatto,
 * bambino che piange, campanello, colpi forti. Usa YAMNet (521 tipi di suoni) sull'audio
 * che arriva dall'orecchio sempre acceso, senza occupare il microfono una seconda volta.
 */
class SoundSense(ctx: Context) {

    /** Suono riconosciuto (in italiano semplice) con affidabilità 0..1. */
    var onSound: ((kind: String, score: Float) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private val classifier: AudioClassifier? = try {
        AudioClassifier.createFromOptions(ctx, AudioClassifier.AudioClassifierOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("yamnet.tflite").build())
            .setRunningMode(RunningMode.AUDIO_CLIPS)
            .setMaxResults(5)
            .build())
    } catch (_: Exception) { null }

    val available get() = classifier != null

    private val window = FloatArray(15600) // ~1 s a 16 kHz
    private var filled = 0
    @Volatile private var busy = false
    private val lastFired = HashMap<String, Long>()
    private val streak = HashMap<String, Int>()

    /** Etichette YAMNet → cosa interessa a Clooi. */
    private fun kindOf(label: String): String? {
        val l = label.lowercase()
        return when {
            l == "music" || l.startsWith("musical instrument") || l == "singing" -> "musica"
            l == "applause" || l == "clapping" -> "applausi"
            l.contains("laughter") || l == "giggle" || l == "chuckle, chortle" -> "risate"
            l == "dog" || l == "bark" || l == "bow-wow" -> "cane"
            l == "cat" || l == "meow" || l == "purr" -> "gatto"
            l.contains("baby cry") || l == "crying, sobbing" -> "pianto"
            l == "doorbell" || l == "ding-dong" || l == "knock" -> "campanello"
            l == "bang" || l == "slam" || l == "explosion" || l == "smash, crash" || l == "breaking" -> "botto"
            l == "whistling" || l == "whistle" -> "fischio"
            l == "snoring" -> "russare"
            else -> null
        }
    }

    /** Riceve l'audio grezzo (16 kHz mono) dall'orecchio. */
    fun feed(buf: ShortArray, n: Int) {
        if (classifier == null) return
        var i = 0
        while (i < n) {
            val take = minOf(n - i, window.size - filled)
            for (k in 0 until take) window[filled + k] = buf[i + k] / 32768f
            filled += take; i += take
            if (filled == window.size) {
                filled = 0
                if (!busy) {
                    busy = true
                    val copy = window.copyOf()
                    exec.execute { classify(copy); busy = false }
                }
            }
        }
    }

    private fun classify(samples: FloatArray) {
        val c = classifier ?: return
        try {
            val data = AudioData.create(AudioData.AudioDataFormat.builder().setNumOfChannels(1).setSampleRate(16000f).build(), samples.size)
            data.load(samples)
            val res = c.classify(data)
            val cats = res.classificationResults().firstOrNull()?.classifications()?.firstOrNull()?.categories() ?: return
            val seen = HashSet<String>()
            for (cat in cats) {
                val kind = kindOf(cat.categoryName()) ?: continue
                if (cat.score() < 0.35f || !seen.add(kind)) continue
                // la musica deve durare un po' (3 s), gli altri suoni bastano una volta
                val need = if (kind == "musica") 3 else 1
                val s = (streak[kind] ?: 0) + 1
                streak[kind] = s
                if (s < need) continue
                val now = SystemClock.elapsedRealtime()
                val cooldown = if (kind == "musica") 120_000L else 20_000L
                if (now - (lastFired[kind] ?: 0L) < cooldown) continue
                lastFired[kind] = now
                val score = cat.score()
                main.post { onSound?.invoke(kind, score) }
            }
            streak.keys.toList().forEach { if (it !in seen) streak[it] = 0 }
        } catch (_: Exception) {}
    }
}
