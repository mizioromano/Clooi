package com.mizio.clooi

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
    /** Errore di caricamento (per la diagnostica). */
    var error = ""; private set

    private val labels: List<String> = try {
        ctx.assets.open("yamnet_class_map.csv").bufferedReader().readLines().drop(1).map { line ->
            // index,mid,display_name (il nome può avere virgole tra virgolette)
            val parts = line.split(',', limit = 3)
            parts.getOrElse(2) { "" }.trim().trim('"')
        }
    } catch (e: Throwable) { error = "etichette: ${e.message}"; emptyList() }

    private val classifier: Interpreter? = try {
        val fd = ctx.assets.openFd("yamnet.tflite")
        val buf = java.io.FileInputStream(fd.fileDescriptor).channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        Interpreter(buf, Interpreter.Options().setNumThreads(2))
    } catch (e: Throwable) { error = "modello: ${e.message}"; null }

    val available get() = classifier != null && labels.isNotEmpty()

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
        if (!available) return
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
            // l'ingresso può essere [15600] o [1, 15600]
            val inShape = c.getInputTensor(0).shape()
            if (inShape.size == 1 && inShape[0] != samples.size) c.resizeInput(0, intArrayOf(samples.size))
            c.allocateTensors()
            val input = ByteBuffer.allocateDirect(samples.size * 4).order(ByteOrder.nativeOrder())
            samples.forEach { input.putFloat(it) }
            input.rewind()
            val outShape = c.getOutputTensor(0).shape()
            val rows = if (outShape.size == 2) outShape[0] else 1
            val cols = outShape.last()
            val out = Array(rows) { FloatArray(cols) }
            if (outShape.size == 2) c.run(input, out) else { val o1 = FloatArray(cols); c.run(input, o1); out[0] = o1 }
            val scores = FloatArray(cols) { k -> out.map { it[k] }.average().toFloat() }
            val top = scores.indices.sortedByDescending { scores[it] }.take(5)
            val seen = HashSet<String>()
            for (idx in top) {
                val kind = kindOf(labels.getOrElse(idx) { "" }) ?: continue
                val score = scores[idx]
                val minScore = if (kind in setOf("russare", "fischio", "pianto")) 0.55f else 0.35f
                if (score < minScore || !seen.add(kind)) continue
                // la musica deve durare un po' (3 s), gli altri suoni bastano una volta
                val need = if (kind == "musica") 3 else 1
                val s = (streak[kind] ?: 0) + 1
                streak[kind] = s
                if (s < need) continue
                val now = SystemClock.elapsedRealtime()
                val cooldown = if (kind == "musica") 120_000L else 20_000L
                if (now - (lastFired[kind] ?: 0L) < cooldown) continue
                lastFired[kind] = now
                main.post { onSound?.invoke(kind, score) }
            }
            streak.keys.toList().forEach { if (it !in seen) streak[it] = 0 }
        } catch (_: Exception) {}
    }
}
