package com.mizio.clooi

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min

/**
 * Orecchio sempre acceso per la parola di attivazione ("Clooi").
 * Usa Vosk: riconoscimento vocale offline, gratis, senza "bip" e senza internet.
 * Il microfono lo legge l'app stessa, così può amplificare la voce (sensibilità regolabile).
 */
class WakeWord(private val ctx: Context, private val prefs: Prefs) {

    var onWake: (() -> Unit)? = null
    var onState: ((String) -> Unit)? = null
    /** Audio grezzo per chi vuole ascoltare anche altro (suoni dell'ambiente). Thread audio. */
    var onAudio: ((ShortArray, Int) -> Unit)? = null
    /** Ultime parole sentite (per capire cosa capisce quando lo chiami). */
    @Volatile var lastHeard = ""
        private set

    private val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private val lock = Any()
    @Volatile private var thread: Thread? = null
    @Volatile private var active = false
    var ready = false
        private set
    val running get() = thread != null

    fun load() {
        onState?.invoke("preparo l'orecchio…")
        StorageService.unpack(ctx, "model-it", "model",
            { m ->
                model = m
                recognizer = makeRecognizer(m)
                loadedVersion = prefs.wakeVersion
                ready = true
                onState?.invoke("pronto")
            },
            { e -> onState?.invoke("errore modello: ${e.message}") })
    }

    private var loadedVersion = -1
    @Volatile private var firing = false

    /**
     * Se c'è un addestramento, il riconoscitore ascolta SOLO le varianti imparate dalla tua voce
     * (più "[unk]" per tutto il resto): così le riconosce molto più spesso.
     */
    private fun makeRecognizer(m: Model): Recognizer {
        val learned = usable(prefs.wakeVariants)
        if (learned.isNotEmpty()) {
            val g = org.json.JSONArray()
            learned.forEach { g.put(it) }
            g.put("[unk]")
            try { return Recognizer(m, 16000f, g.toString()) } catch (_: Exception) {}
        }
        return Recognizer(m, 16000f)
    }

    /** Dopo un nuovo addestramento ricrea il riconoscitore. */
    fun refreshIfTrained() {
        val m = model ?: return
        if (loadedVersion == prefs.wakeVersion) return
        pause()
        synchronized(lock) { recognizer?.close(); recognizer = makeRecognizer(m) }
        loadedVersion = prefs.wakeVersion
    }

    /** Accende l'ascolto continuo. */
    @SuppressLint("MissingPermission")
    fun resume() {
        if (!ready || thread != null) return
        active = true
        val t = Thread {
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, max(minBuf, 8192)).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            } catch (_: Exception) { null }
            if (rec == null) {
                main.post { onState?.invoke("microfono occupato") }
                thread = null
                return@Thread
            }
            synchronized(lock) { recognizer?.reset() }
            val buf = ShortArray(1600) // 100 ms
            try {
                rec.startRecording()
                while (active) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) { try { onAudio?.invoke(buf, n) } catch (_: Exception) {}; process(buf, n) }
                }
            } catch (_: Exception) {
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
            }
        }
        thread = t
        t.start()
    }

    /** Spegne l'ascolto e libera il microfono (per il riconoscimento Google o mentre parla). */
    fun pause() {
        active = false
        val t = thread ?: return
        thread = null
        if (Thread.currentThread() != t) try { t.join(400) } catch (_: Exception) {}
    }

    /** Mentre balla il microfono lo usa il ballerino: gli passa l'audio per sentire comunque il nome. */
    fun feed(buf: ShortArray, n: Int) {
        if (thread != null) return
        process(buf.copyOf(n), n)
    }

    fun destroy() {
        pause()
        synchronized(lock) {
            recognizer?.close(); recognizer = null
            model?.close(); model = null
        }
    }

    /** Amplifica (sensibilità) e passa l'audio al riconoscitore. */
    private fun process(buf: ShortArray, n: Int) {
        val gain = prefs.micGain
        if (gain != 1f) for (i in 0 until n) buf[i] = max(-32768f, min(32767f, buf[i] * gain)).toInt().toShort()
        var text = ""
        var wasFinal = false
        synchronized(lock) {
            val r = recognizer ?: return
            wasFinal = try { r.acceptWaveForm(buf, n) } catch (_: Exception) { return }
            val json = if (wasFinal) r.result else r.partialResult
            text = try { JSONObject(json).let { it.optString("text").ifEmpty { it.optString("partial") } } } catch (_: Exception) { "" }
        }
        if (text.isBlank()) return
        if (wasFinal) lastHeard = text
        if (matches(text)) {
            // una sola attivazione: smette subito di ascoltare (prima arrivava due volte → doppio bip)
            if (firing) return
            firing = true
            active = false
            synchronized(lock) { recognizer?.reset() }
            lastHeard = "«$text» ✓"
            main.post {
                pause()
                firing = false
                onWake?.invoke()
            }
        }
    }

    /**
     * Il modello non conosce "Clooi", quindi accetta le parole che gli somigliano.
     * Sensibilità 1 = solo forme molto simili; 2 = normale; 3 = alta.
     */
    fun matches(text: String): Boolean {
        val name = norm(prefs.robotName)
        val tokens = text.split(' ').map { norm(it) }.filter { it.isNotEmpty() }
        // anche coppie di parole attaccate ("clo i" → "cloi")
        val candidates = tokens + tokens.zipWithNext { a, b -> a + b }
        val sens = prefs.wakeSensitivity
        // varianti imparate con l'addestramento (anche di più parole)
        val joined = text.lowercase().replace("[unk]", "").replace(Regex("[^a-zà-ù ]"), "").replace(Regex("\\s+"), " ").trim()
        if (usable(prefs.wakeVariants).any { v -> joined == v || Regex("(^| )" + Regex.escape(v) + "( |$)").containsMatchIn(joined) }) return true
        return candidates.filter { it !in COMMON }.any { w ->
            w == name || CLOOI_LIKE.matches(w) ||
                (sens >= 2 && (w in SIMILAR || (w.length in 3..7 && distance(w, name) <= 1))) ||
                (sens >= 3 && w.length in 4..7 && (distance(w, name) <= 2 || distance(w, "cloe") <= 1))
        }
    }

    private fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("[^a-z]"), "")

    private fun distance(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]
            d[0] = i
            for (j in 1..b.length) {
                val tmp = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return d[b.length]
    }

    companion object {
        private val SIMILAR = setOf("cloe", "clio", "clooi", "cloi", "clui", "chloe", "kloi", "cloy", "glooi", "cluj",
            "clou", "clu", "croi", "loi", "cloud", "clown", "kuloi", "coloi", "chiloi", "clor", "glu")
        private val CLOOI_LIKE = Regex("^(c|k|ch|g)(l|r)(o|u|oo|ou)+(i|e|y|j)?$")

        /** Parole comuni che non devono mai attivarlo da sole. */
        val COMMON = setOf("noi", "voi", "lui", "lei", "loro", "poi", "qui", "qua", "così", "cosi", "come", "che", "chi", "non", "con", "per", "una", "uno", "sono", "questo", "questa", "quello", "quella", "anche", "più", "piu", "della", "delle", "degli", "dello", "dei", "del", "nel", "nella", "sul", "sulla", "dal", "dalla", "alla", "allo", "agli", "alle", "tre", "sei", "due", "ciao", "cosa", "dove", "quando", "perché", "perche", "ora", "oggi", "bene", "male", "vero", "fare", "fai", "fa", "dire", "dici", "ok", "okay", "si", "sì", "no", "mai", "già", "gia", "ancora", "molto", "tutto", "tutti", "niente", "nulla", "casa", "luce", "cui", "suo", "sua", "mio", "mia", "tuo", "tua", "ho", "hai", "ha", "abbiamo", "hanno", "era", "erano", "sto", "sta", "stai", "vai", "va", "vado", "dai", "dài", "boh", "eh", "oh", "ah", "mah", "beh", "the", "and", "you")

        /** Varianti imparate, ripulite dalle parole comuni (corregge anche addestramenti vecchi). */
        fun usable(v: Set<String>) = v.filter { x -> x.isNotBlank() && !x.split(' ').all { it in COMMON } && x.replace(" ", "").length >= 4 }.toSet()
    }
}
