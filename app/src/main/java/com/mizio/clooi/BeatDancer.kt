package com.mizio.clooi

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Ascolta la musica dal microfono, trova il tempo (BPM) e la posizione dei battiti,
 * e chiama onBeat a ogni battito. Tutto sul telefono, senza internet.
 *
 * Metodo: inviluppo di "attacchi" (aumento di energia, soprattutto sui bassi) ogni 16 ms,
 * autocorrelazione sugli ultimi ~8 s per il periodo, poi la fase che allinea meglio i battiti.
 */
class BeatDancer {

    /** Chiamato sul thread principale a ogni battito: indice del battito, durata del battito in s, intensità 0..1. */
    var onBeat: ((index: Int, period: Double, intensity: Float) -> Unit)? = null
    /** Chiamato sul thread principale quando si ferma da solo (es. musica finita). */
    var onStop: ((reason: String) -> Unit)? = null
    /** Chiamato sul thread principale con il tempo stimato (per mostrarlo). */
    var onTempo: ((bpm: Int) -> Unit)? = null
    /** L'audio grezzo, per far sentire "Clooi" anche mentre balla (chiamato sul thread audio). */
    var onAudio: ((ShortArray, Int) -> Unit)? = null

    @Volatile var running = false
        private set

    private val main = Handler(Looper.getMainLooper())
    private var thread: Thread? = null

    private val rate = 16000
    private val hop = 256                       // 16 ms
    private val hopSec = hop.toDouble() / rate
    private val histLen = 512                   // ~8 s di inviluppo
    /** Anticipo per compensare il ritardo di Bluetooth e motori (~80 ms). */
    var leadHops = 5

    @SuppressLint("MissingPermission")
    fun start(maxSeconds: Int = 300) {
        if (running) return
        running = true
        thread = Thread {
            var reason = "fine"
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // UNPROCESSED evita il filtro anti-rumore del telefono, che "mangia" la musica; se non c'è si usa MIC.
            fun open(src: Int) = try {
                AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, hop * 8))
                    .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            } catch (_: Exception) { null }
            val rec = open(MediaRecorder.AudioSource.UNPROCESSED) ?: open(MediaRecorder.AudioSource.MIC)
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                running = false
                main.post { onStop?.invoke("microfono") }
                return@Thread
            }
            try {
                rec.startRecording()
                reason = loop(rec, maxSeconds)
            } catch (_: Exception) {
                reason = "errore"
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
                val wasRunning = running
                running = false
                if (wasRunning || reason != "fermato") main.post { onStop?.invoke(reason) }
            }
        }.also { it.priority = Thread.MAX_PRIORITY; it.start() }
    }

    fun stop() {
        running = false
    }

    private fun loop(rec: AudioRecord, maxSeconds: Int): String {
        val buf = ShortArray(hop)
        val env = FloatArray(histLen)          // inviluppo degli attacchi (circolare)
        val loud = FloatArray(histLen)         // volume (circolare)
        var n = 0L                             // numero di blocchi letti
        var lp = 0.0                           // filtro passa-basso per i "bassi"
        var prevLow = 1e-6
        var prevAll = 1e-6
        var period = 0.0                       // in blocchi
        var confidence = 0.0
        var nextBeatAt = Double.MAX_VALUE      // in blocchi (decimale, per non accumulare errori)
        var beatIndex = 0
        val startMs = SystemClock.elapsedRealtime()
        var lastMusicMs = startMs
        var heardMusic = false
        val alpha = 1.0 - kotlin.math.exp(-2.0 * Math.PI * 150.0 / rate) // passa-basso a ~150 Hz

        while (running) {
            val r = rec.read(buf, 0, hop)
            if (r <= 0) continue
            onAudio?.invoke(buf, r)

            var eLow = 0.0
            var eAll = 0.0
            for (i in 0 until r) {
                val x = buf[i] / 32768.0
                lp += alpha * (x - lp)
                eLow += lp * lp
                eAll += x * x
            }
            eLow /= r; eAll /= r
            val fluxLow = max(0.0, ln(eLow + 1e-7) - ln(prevLow + 1e-7))
            val fluxAll = max(0.0, ln(eAll + 1e-7) - ln(prevAll + 1e-7))
            prevLow = eLow; prevAll = eAll
            val idx = (n % histLen).toInt()
            env[idx] = (fluxLow * 0.65 + fluxAll * 0.35).toFloat()
            loud[idx] = sqrt(eAll).toFloat()
            n++

            val now = SystemClock.elapsedRealtime()
            if (now - startMs > maxSeconds * 1000L) return "tempo"

            // ogni ~0.5 s ricalcola tempo e fase
            if (n >= 190 && n % 32 == 0L) {
                val est = estimate(env, n)
                if (est != null) {
                    val (p, conf, phaseHops) = est
                    confidence = confidence * 0.6 + conf * 0.4
                    period = if (period == 0.0 || abs(p - period) / period > 0.12) p else period * 0.7 + p * 0.3
                    val lastBeat = n - 1 - phaseHops
                    // prossimo battito previsto dopo "adesso"
                    var nb = lastBeat.toDouble()
                    while (nb <= n) nb += period
                    if (nextBeatAt == Double.MAX_VALUE || abs(nb - nextBeatAt) > period * 0.25) nextBeatAt = nb
                    val bpm = (60.0 / (period * hopSec)).toInt()
                    main.post { onTempo?.invoke(bpm) }
                }
                val avgLoud = loud.average()
                val isMusic = confidence > 0.18 && avgLoud > 0.004
                if (isMusic) { lastMusicMs = now; heardMusic = true }
                if (!heardMusic && now - startMs > 10_000) return "nessuna musica"
                if (heardMusic && now - lastMusicMs > 6_000) return "musica finita"
            }

            if (period > 0 && n >= nextBeatAt - leadHops) {
                val periodSec = period * hopSec
                val recent = (0 until 16).map { loud[((n - 1 - it + histLen) % histLen).toInt()] }.average()
                val intensity = min(1.0, recent / 0.08).toFloat()
                val bi = beatIndex++
                if (confidence > 0.15) main.post { onBeat?.invoke(bi, periodSec, intensity) }
                nextBeatAt += period
                if (n >= nextBeatAt - leadHops) nextBeatAt = n + period
            }
        }
        return "fermato"
    }

    /** Restituisce (periodo in blocchi, affidabilità 0..1, sfasamento dall'ultimo battito in blocchi). */
    private fun estimate(env: FloatArray, n: Long): Triple<Double, Double, Long>? {
        val len = min(n, histLen.toLong()).toInt()
        val x = DoubleArray(len) { env[((n - len + it) % histLen).toInt()].toDouble() }
        val mean = x.average()
        for (i in x.indices) x[i] -= mean
        val e0 = x.sumOf { it * it }
        if (e0 < 1e-9) return null
        val minLag = (0.33 / hopSec).toInt()   // 180 BPM
        val maxLag = (1.0 / hopSec).toInt()    // 60 BPM
        var bestLag = 0
        var best = -1.0
        for (lag in minLag..maxLag) {
            var s = 0.0
            for (i in lag until len) s += x[i] * x[i - lag]
            // leggera preferenza per tempi tra 90 e 140 BPM (i più comuni)
            val bpm = 60.0 / (lag * hopSec)
            val w = if (bpm in 90.0..140.0) 1.0 else 0.85
            val v = s / e0 * w
            if (v > best) { best = v; bestLag = lag }
        }
        if (bestLag == 0) return null
        // affinamento parabolico del picco
        fun ac(l: Int): Double { var s = 0.0; for (i in l until len) s += x[i] * x[i - l]; return s }
        val a = ac(bestLag - 1); val b = ac(bestLag); val c = ac(bestLag + 1)
        val den = a - 2 * b + c
        val p = bestLag + if (abs(den) > 1e-12) (0.5 * (a - c) / den).coerceIn(-0.5, 0.5) else 0.0
        // fase: quale sfasamento allinea meglio i picchi
        var bestOff = 0
        var bestScore = -1e9
        for (off in 0 until bestLag) {
            var s = 0.0
            var k = 0.0
            while (true) {
                val i = (len - 1 - off - k * p).toInt()
                if (i < 0) break
                s += x[i]
                k += 1.0
            }
            if (s > bestScore) { bestScore = s; bestOff = off }
        }
        return Triple(p, best.coerceIn(0.0, 1.0), bestOff.toLong())
    }
}
