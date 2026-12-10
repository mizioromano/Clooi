package com.mizio.clooi

import android.annotation.SuppressLint
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import kotlin.coroutines.resume
import kotlin.math.sqrt

/**
 * Addestramento della parola di attivazione: dici il nome 8 volte, l'app impara come la TUA voce
 * suona al riconoscitore offline e regola da sola l'amplificazione del microfono. Poi lo prova.
 */
class TrainWakeActivity : ComponentActivity() {

    private lateinit var prefs: Prefs
    private lateinit var big: TextView
    private lateinit var log: TextView
    private lateinit var startBtn: Button
    private var model: Model? = null
    private val tone by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 80) }
    private val accent = Color.parseColor("#5FF5E0")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40); setBackgroundColor(Color.BLACK) }
        col.addView(TextView(this).apply { text = "Addestra «${prefs.robotName}»"; textSize = 24f; setTextColor(accent) })
        col.addView(TextView(this).apply {
            setTextColor(Color.parseColor("#BBFFFFFF")); textSize = 14f
            text = "Mettiti dove stai di solito quando lo chiami. Quando senti il bip e vedi «ORA!», dì il nome come lo diresti normalmente. " +
                "Lo farai 8 volte, poi 5 prove. Fai silenzio intorno, se puoi."
        })
        big = TextView(this).apply { textSize = 44f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, 40, 0, 40) }
        col.addView(big)
        startBtn = Button(this).apply { text = "Inizia l'addestramento"; isAllCaps = false; setOnClickListener { start() } }
        col.addView(startBtn)
        col.addView(Button(this).apply {
            text = "Cancella l'addestramento (torna al riconoscimento normale)"; isAllCaps = false
            setOnClickListener { prefs.wakeVariants = emptySet(); log.text = "Addestramento cancellato." }
        })
        log = TextView(this).apply { setTextColor(accent); textSize = 13f; typeface = android.graphics.Typeface.MONOSPACE; setPadding(0, 20, 0, 0) }
        col.addView(log)
        val sc = ScrollView(this).apply { addView(col) }
        setContentView(sc, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (prefs.wakeVariants.isNotEmpty()) log.text = "Addestramento attuale: ${prefs.wakeVariants.joinToString(" · ")}\nAmplificazione ×${"%.1f".format(prefs.micGain)}"
    }

    override fun onDestroy() {
        super.onDestroy()
        model?.close()
    }

    private suspend fun loadModel(): Model? = model ?: suspendCancellableCoroutine { c ->
        StorageService.unpack(this, "model-it", "model", { m -> model = m; c.resume(m) }, { c.resume(null) })
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-zà-ù ]"), "").replace(Regex("\\s+"), " ").trim()

    /** Registra [ms] millisecondi; restituisce i campioni e il picco di volume (0..1). */
    @SuppressLint("MissingPermission")
    private suspend fun record(ms: Int): Pair<ShortArray, Double> = withContext(Dispatchers.IO) {
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 8192))
        val total = rate * ms / 1000
        val data = ShortArray(total)
        var n = 0
        rec.startRecording()
        while (n < total) {
            val r = rec.read(data, n, minOf(1600, total - n))
            if (r <= 0) break
            n += r
        }
        rec.stop(); rec.release()
        // picco della media in finestre da 100 ms
        var peak = 0.0
        var i = 0
        while (i + 1600 <= n) {
            var s = 0.0
            for (k in i until i + 1600) { val v = data[k] / 32768.0; s += v * v }
            peak = maxOf(peak, sqrt(s / 1600))
            i += 1600
        }
        data to peak
    }

    private fun recognize(m: Model, data: ShortArray, gain: Float, grammar: Set<String>?): String {
        val rec = if (grammar.isNullOrEmpty()) Recognizer(m, 16000f)
                  else Recognizer(m, 16000f, JSONArray().apply { grammar.forEach { put(it) }; put("[unk]") }.toString())
        val buf = ShortArray(data.size) { (data[it] * gain).toInt().coerceIn(-32768, 32767).toShort() }
        rec.acceptWaveForm(buf, buf.size)
        val text = try { JSONObject(rec.finalResult).optString("text") } catch (_: Exception) { "" }
        rec.close()
        return norm(text.replace("[unk]", ""))
    }

    private suspend fun countdown(label: String) {
        big.setTextColor(Color.WHITE); big.text = label
        delay(900)
        big.setTextColor(accent); big.text = "ORA!"
        try { tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120) } catch (_: Exception) {}
        delay(150)
    }

    private fun start() {
        startBtn.isEnabled = false
        lifecycleScope.launch {
            log.text = "Carico il riconoscitore…\n"
            val m = loadModel()
            if (m == null) { log.append("Errore: modello vocale non disponibile.\n"); startBtn.isEnabled = true; return@launch }

            // 1) 8 registrazioni del nome
            val samples = ArrayList<ShortArray>()
            val peaks = ArrayList<Double>()
            for (i in 1..8) {
                countdown("$i / 8 …")
                val (data, peak) = record(2000)
                samples += data; peaks += peak
                big.text = "…"
                delay(400)
            }
            // 2) amplificazione: porta la tua voce a un volume comodo per il riconoscitore
            val avgPeak = peaks.sorted().let { it[it.size / 2] }.coerceAtLeast(0.003)
            val gain = (0.18 / avgPeak).toFloat().coerceIn(1f, 6f)
            log.append("Volume della tua voce: ${"%.3f".format(avgPeak)} → amplificazione ×${"%.1f".format(gain)}\n")

            // 3) come suona il nome al riconoscitore (senza vincoli)
            val heard = ArrayList<String>()
            withContext(Dispatchers.Default) { samples.forEach { heard += recognize(m, it, gain, null) } }
            log.append("Ho sentito: ${heard.joinToString(" | ") { it.ifEmpty { "(niente)" } }}\n")
            // tieni solo ciò che è uscito almeno 2 volte su 8 (così una parola sentita per caso non entra)
            val counts = HashMap<String, Int>()
            heard.filter { it.isNotBlank() }.forEach { h ->
                (setOf(h) + h.split(' ').filter { it.length >= 3 }).forEach { counts[it] = (counts[it] ?: 0) + 1 }
            }
            val variants = LinkedHashSet<String>()
            counts.filter { it.value >= 2 }.keys.forEach { variants += it }
            // mai parole comuni dell'italiano: lo farebbero partire a caso (es. «noi»)
            variants.removeAll { v -> v.split(' ').all { it in WakeWord.COMMON } }
            if (heard.count { it.isNotBlank() } < 3 || variants.isEmpty()) {
                big.text = "Riprova"
                log.append("\nNon ti ho sentito abbastanza bene: avvicinati al telefono o parla un po' più forte, poi riprova.\n")
                startBtn.isEnabled = true
                return@launch
            }
            prefs.micGain = gain
            prefs.wakeVariants = variants
            log.append("Imparato: ${variants.joinToString(" · ")}\n\n")

            // 4) prova: 5 chiamate
            var ok = 0
            for (i in 1..5) {
                countdown("Prova $i / 5")
                val (data, _) = record(2000)
                val r = withContext(Dispatchers.Default) { recognize(m, data, gain, variants) }
                val hit = r.isNotBlank() && variants.any { v -> r == v || r.contains(v) }
                if (hit) ok++
                log.append("Prova $i: ${if (hit) "✓" else "✗"} ($r)\n")
            }
            // 5) controllo falsi allarmi: una frase senza il nome
            countdown("Ora dì una frase qualsiasi SENZA il nome")
            val (neg, _) = record(3000)
            val rn = withContext(Dispatchers.Default) { recognize(m, neg, gain, variants) }
            val falseAlarm = rn.isNotBlank() && variants.any { v -> rn.contains(v) }
            log.append("Frase senza nome: ${if (falseAlarm) "⚠ si è attivato lo stesso ($rn)" else "✓ non si è attivato"}\n")
            big.text = "$ok / 5"
            log.append(when {
                ok >= 4 && !falseAlarm -> "\nOttimo! Addestramento salvato.\n"
                falseAlarm -> "\nSi attiva anche senza il nome: abbassa la «Sensibilità al nome» o rifai l'addestramento con più silenzio.\n"
                else -> "\nCosì così: puoi rifare l'addestramento parlando come fai di solito.\n"
            })
            startBtn.text = "Rifai l'addestramento"
            startBtn.isEnabled = true
        }
    }
}
