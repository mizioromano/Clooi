package com.mizio.clooi

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.random.Random

class MainActivity : ComponentActivity(), Body {

    private lateinit var prefs: Prefs
    private lateinit var face: FaceView
    private lateinit var caption: TextView
    private lateinit var statusView: TextView
    private lateinit var robot: LooiBle
    private lateinit var voice: Voice
    private lateinit var ears: Ears
    private lateinit var eyes: Eyes
    private lateinit var nano: NanoBrain
    private lateinit var brain: Brain
    private lateinit var wake: WakeWord
    private var wakeState = ""
    private val tone by lazy { android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 70) }

    private val main = Handler(Looper.getMainLooper())
    private var robotStatus = "…"
    private var nanoStatus = "…"
    private var thinkingJob: Job? = null
    private var lastActivity = SystemClock.elapsedRealtime()
    private var started = false

    private val permissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA
    )

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { start() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideBars()

        prefs = Prefs(this)
        face = findViewById(R.id.face)
        caption = findViewById(R.id.caption)
        statusView = findViewById(R.id.status)
        robot = LooiBle.get(this)
        voice = Voice(this, prefs)
        ears = Ears(this)
        eyes = Eyes(this)
        nano = NanoBrain(prefs)
        wake = WakeWord(this, prefs)
        wake.onState = { wakeState = it; refreshStatus() }
        wake.onWake = {
            try { tone.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 150) } catch (_: Exception) {}
            listen()
        }
        brain = Brain(prefs, nano, GeminiCloudBrain(prefs), ClaudeBrain(prefs))

        findViewById<ImageButton>(R.id.settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        face.setOnClickListener { if (ears.listening) ears.cancel() else listen() }
        face.setOnLongClickListener { scoutJob?.cancel(); robot.stop(); voice.stop(); ears.cancel(); face.expression = Expression.NEUTRAL; true }

        robot.onStatus = { robotStatus = it; refreshStatus() }
        robot.onEvent = { onRobotEvent(it) }

        if (permissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) start()
        else askPermissions.launch(permissions)
    }

    private fun hideBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun start() {
        if (started) return
        started = true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            robot.connect()
        } else {
            robotStatus = "Manca il permesso Bluetooth"
        }
        checkNano()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) wake.load()
        main.post(wakeLoop)
        main.postDelayed(idleLoop, 30_000)
        refreshStatus()
        say("Ciao! Toccami la faccia per parlare con me.", Expression.HAPPY)
    }

    override fun onResume() {
        super.onResume()
        hideBars()
        refreshStatus()
        if (started && !nano.available && !nanoChecking) checkNano()
    }

    private var nanoChecking = false

    /** Controlla Gemini Nano; se non c'è ancora, riprova ogni 5 minuti (AICore a volte si aggiorna dopo). */
    private fun checkNano() {
        if (nanoChecking) return
        nanoChecking = true
        lifecycleScope.launch {
            nano.prepare { nanoStatus = "Nano: $it"; main.post { refreshStatus() } }
            nanoChecking = false
            if (!nano.available) main.postDelayed({ checkNano() }, 5 * 60_000L)
        }
    }

    override fun onPause() {
        super.onPause()
        wake.pause()
    }

    /** Tiene acceso l'orecchio per "Clooi" solo quando il microfono è libero e lui non sta parlando. */
    private val wakeLoop = object : Runnable {
        override fun run() {
            val should = prefs.wakeWordOn && wake.ready && !ears.listening && !voice.speaking &&
                thinkingJob?.isActive != true && !listenPending &&
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
            if (should && !wake.running) { wake.resume(); refreshStatus() }
            else if (!should && wake.running) { wake.pause(); refreshStatus() }
            main.postDelayed(this, 400)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        wake.destroy()
        main.removeCallbacksAndMessages(null)
        ears.cancel()
        voice.shutdown()
        robot.disconnect()
    }

    private fun refreshStatus() {
        val bat = robot.battery?.let { " · batteria $it%" } ?: ""
        val mode = when (prefs.mode) { "gratis" -> "solo gratis"; "claude" -> "solo Claude"; else -> "ibrido" }
        val free = if (!nano.available && prefs.geminiKey.isNotBlank()) " · uso Gemini gratis via internet" else ""
        val ear = when {
            !prefs.wakeWordOn -> ""
            wake.running -> " · 👂 dì «${prefs.robotName}»"
            wakeState.isNotEmpty() && wakeState != "pronto" -> " · orecchio: $wakeState"
            else -> ""
        }
        statusView.text = "$robotStatus$bat$ear\n$nanoStatus$free · $mode"
    }

    // ================= Conversazione =================

    private fun listen() {
        thinkingJob?.cancel()
        scoutJob?.cancel()
        voice.stop()
        robot.stop()
        lastActivity = SystemClock.elapsedRealtime()
        wake.pause()
        listenPending = true
        main.postDelayed({ listenPending = false; startEars() }, 300)
    }

    private var listenPending = false

    private fun startEars() {
        ears.listen(
            onStart = { face.expression = Expression.LISTENING; face.lookAt(0f, 0f); caption.text = "Ti ascolto…" },
            onText = { text -> caption.text = "« $text »"; answer(text) },
            onNothing = { why ->
                face.expression = Expression.NEUTRAL
                caption.text = if (why == "silenzio") "" else "Non ti ho sentito ($why)"
            }
        )
    }

    private fun answer(text: String) {
        lastActivity = SystemClock.elapsedRealtime()
        face.expression = Expression.THINKING
        val lower = text.lowercase()
        if (lower.contains("fermati") || lower == "stop" || lower.contains("stai fermo")) {
            scoutJob?.cancel(); robot.stop(); ack(); return
        }
        if (directMove(lower)) return
        if (lower.contains("dimentica") && lower.contains("conversazione")) {
            brain.forget(); say("Fatto, ho dimenticato tutto. Di cosa parlavamo?", Expression.CONFUSED); return
        }
        thinkingJob = lifecycleScope.launch {
            val reply = try {
                brain.think(text, this@MainActivity)
            } catch (e: Exception) {
                Reply("Ops, il mio cervello ha fatto cilecca. Riprova tra un attimo!", Expression.SAD)
            }
            reply.gesture?.let { gesture(it, reply.seconds) }
            // Comando eseguito senza niente da dire: solo il bip di conferma.
            if (reply.text.isBlank() && (reply.gesture != null || reply.source == "Claude")) { ack(); reply.expression?.let { face.expression = it }; return@launch }
            say(reply.text, reply.expression ?: Expression.NEUTRAL, reply.source, continueAfter = true)
        }
    }

    /**
     * Comandi di movimento semplici eseguiti subito, senza chiedere all'IA (più veloci e precisi):
     * "gira a destra", "girati a sinistra di 90 gradi", "vai avanti per 5 secondi", "torna indietro".
     */
    private fun directMove(t: String): Boolean {
        val words = t.split(Regex("\\s+")).size
        if (words > 9) return false
        val secs = Regex("(\\d+(?:[.,]\\d+)?)\\s*(secondi|secondo|sec)").find(t)?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
        val deg = Regex("(\\d+)\\s*grad").find(t)?.groupValues?.get(1)?.toDoubleOrNull()
        val turnWord = Regex("\\b(gira|girati|svolta|ruota|voltati|vai)\\b").containsMatchIn(t)
        // ~90° al secondo con la velocità di sterzo usata dai gesti
        val turnSecs = secs ?: deg?.let { it / 90.0 } ?: if (t.contains("mezzo giro")) 2.0 else null
        when {
            turnWord && t.contains("destra") -> { robot.play(Gesture.TURN_RIGHT, turnSecs); ack(); return true }
            turnWord && t.contains("sinistra") -> { robot.play(Gesture.TURN_LEFT, turnSecs); ack(); return true }
            Regex("\\b(vai |vieni |va )?avanti\\b").containsMatchIn(t) && !t.contains("?") -> { robot.play(Gesture.FORWARD, secs); ack(); return true }
            Regex("\\b(torna |vai |fai )?(indietro|retromarcia)\\b").containsMatchIn(t) && !t.contains("?") -> { robot.play(Gesture.BACK, secs); ack(); return true }
        }
        return false
    }

    /** Segnale "ricevuto": doppio bip e occhi felici, senza parlare. */
    private fun ack() {
        try { tone.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 180) } catch (_: Exception) {}
        face.expression = Expression.HAPPY
        caption.text = ""
        lastActivity = SystemClock.elapsedRealtime()
        main.postDelayed({ if (face.expression == Expression.HAPPY && !voice.speaking) face.expression = Expression.NEUTRAL }, 2500)
    }

    private fun say(text: String, expr: Expression, source: String = "", continueAfter: Boolean = false) {
        wake.pause()
        face.expression = expr
        caption.text = text
        if (source.isNotEmpty()) { nanoStatus = nanoStatus.substringBefore(" · ultimo:") + " · ultimo: $source"; refreshStatus() }
        face.talking = true
        voice.speak(text) {
            face.talking = false
            lastActivity = SystemClock.elapsedRealtime()
            main.postDelayed({ if (!voice.speaking && !ears.listening) face.expression = Expression.NEUTRAL }, 4000)
            if (continueAfter && prefs.continuousListening) main.postDelayed({ listen() }, 400)
        }
    }

    // ================= Corpo (usato anche da Claude) =================

    override fun gesture(g: Gesture, seconds: Double?) {
        if (g == Gesture.SCOUT) { startScout(seconds); return }
        if (g.movesBase && robot.exploring) robot.stop()
        robot.play(g, seconds)
    }

    private var scoutJob: Job? = null

    /** Fa un giro: si muove a tratti, a ogni sosta scatta una foto e riconosce gli oggetti; alla fine li elenca. */
    private fun startScout(seconds: Double?) {
        scoutJob?.cancel()
        if (!brain.canSee) { say("Per riconoscere le cose mi serve la chiave di Gemini o di Claude.", Expression.SAD); return }
        val total = ((seconds ?: 60.0).coerceIn(20.0, 300.0) * 1000).toLong()
        scoutJob = lifecycleScope.launch {
            val seen = LinkedHashMap<String, Int>()
            val end = SystemClock.elapsedRealtime() + total
            kotlinx.coroutines.delay(3000)
            var stops = 0
            while (SystemClock.elapsedRealtime() < end) {
                if (robot.isReady) {
                    robot.explore(6)
                    kotlinx.coroutines.delay(6000)
                    robot.stop()
                }
                kotlinx.coroutines.delay(700)
                face.expression = Expression.SURPRISED
                val img = photo()
                face.expression = Expression.THINKING
                if (img != null) {
                    val objs = try { brain.listObjects(img) } catch (_: Exception) { emptyList() }
                    objs.forEach { seen[it] = (seen[it] ?: 0) + 1 }
                    caption.text = if (objs.isEmpty()) "…" else "Vedo: " + objs.take(6).joinToString(", ")
                }
                stops++
                if (!robot.isReady && stops >= 3) break
                lastActivity = SystemClock.elapsedRealtime()
            }
            robot.stop()
            val list = seen.keys.take(25)
            if (list.isEmpty()) say("Ho fatto il giro ma non sono riuscito a riconoscere niente.", Expression.SAD)
            else say("Ecco cosa ho visto: " + list.joinToString(", ") + ".", Expression.HAPPY)
        }
    }

    override fun expression(e: Expression) { face.expression = e }

    override suspend fun photo(): String? {
        val prev = face.expression
        face.expression = Expression.SURPRISED
        val img = eyes.snapshotBase64()
        face.expression = prev
        return img
    }

    override fun statusLine(): String {
        val parts = ArrayList<String>()
        parts += if (robot.isReady) "Il tuo corpo è collegato" else "Il tuo corpo NON è collegato (non puoi muoverti)"
        robot.battery?.let { parts += "batteria del corpo $it%" + if (robot.charging) " (in carica)" else "" }
        return parts.joinToString(", ") + "."
    }

    // ================= Reazioni ai sensori =================

    private fun onRobotEvent(e: LooiEvent) {
        lastActivity = SystemClock.elapsedRealtime()
        when (e) {
            LooiEvent.Connected -> { refreshStatus(); robot.play(Gesture.YES); face.expression = Expression.HAPPY }
            LooiEvent.Disconnected -> { face.expression = Expression.SAD; refreshStatus() }
            LooiEvent.TouchFront -> listen()
            LooiEvent.TouchLeft, LooiEvent.TouchRight -> if (!voice.speaking) {
                val lines = listOf("Ihih, fa il solletico!", "Ehi!", "Che coccole!", "Ancora!", "Mi piace!")
                face.lookAt(if (e == LooiEvent.TouchLeft) -1f else 1f, 0f)
                robot.play(Gesture.WIGGLE)
                say(lines.random(), if (Random.nextBoolean()) Expression.HAPPY else Expression.LOVE)
            }
            LooiEvent.Lifted -> say(listOf("Ehi! Mettimi giù!", "Wooo, sto volando!", "Dove mi porti?").random(), Expression.SURPRISED)
            LooiEvent.PutDown -> say(listOf("Grazie, terra ferma!", "Ah, molto meglio.").random(), Expression.HAPPY)
            LooiEvent.Edge -> { face.expression = Expression.SURPRISED; face.lookAt(0f, 1f) }
            is LooiEvent.Docked -> refreshStatus()
        }
    }

    /** Ogni tanto, se nessuno gli parla, fa qualcosa da solo. */
    private val idleLoop = object : Runnable {
        override fun run() {
            val idleFor = SystemClock.elapsedRealtime() - lastActivity
            val resumed = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
            if (resumed && prefs.idleMoves && robot.isReady && !voice.speaking && !ears.listening && !robot.exploring && idleFor > 60_000) {
                when (Random.nextInt(6)) {
                    0, 1 -> robot.play(Gesture.LOOK_AROUND)
                    2 -> robot.play(Gesture.LOOK_UP)
                    3 -> { face.expression = Expression.SLEEPY; main.postDelayed({ if (face.expression == Expression.SLEEPY) face.expression = Expression.NEUTRAL }, 8000) }
                    4 -> robot.play(Gesture.WIGGLE)
                    else -> face.lookAt(Random.nextFloat() * 2 - 1, 0f)
                }
                lastActivity = SystemClock.elapsedRealtime() - Random.nextLong(0, 40_000)
            }
            refreshStatus()
            main.postDelayed(this, 15_000)
        }
    }
}
