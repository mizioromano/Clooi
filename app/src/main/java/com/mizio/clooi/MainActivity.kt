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
    private val dancer = BeatDancer()
    private lateinit var maps: MapStore
    private var mapJob: Job? = null
    private var bpmText = ""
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
        dancer.onAudio = { b, n -> wake.feed(b, n) }
        dancer.onTempo = { bpm -> bpmText = "♪ $bpm BPM"; refreshStatus() }
        dancer.onBeat = { i, period, intensity -> danceBeat(i, period, intensity) }
        dancer.onStop = { reason ->
            bpmText = ""
            robot.stop()
            robot.setHead(prefs.headCenter)
            refreshStatus()
            when (reason) {
                "nessuna musica" -> say("Non sento nessuna musica. Alza il volume e riprova!", Expression.CONFUSED)
                "musica finita" -> say("Finita! Che ballo!", Expression.HAPPY)
                "microfono" -> say("Non riesco ad ascoltare col microfono.", Expression.SAD)
                "tempo" -> say("Basta, sono stanco di ballare!", Expression.SLEEPY)
                else -> face.expression = Expression.NEUTRAL
            }
        }
        wake.onWake = {
            try { tone.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 150) } catch (_: Exception) {}
            listen()
        }
        brain = Brain(prefs, nano, GeminiCloudBrain(prefs), ClaudeBrain(prefs))
        maps = MapStore(this)

        findViewById<ImageButton>(R.id.settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        face.setOnClickListener { if (ears.listening) ears.cancel() else listen() }
        face.setOnLongClickListener { scoutJob?.cancel(); stopDancing(); mapJob?.cancel(); robot.stop(); voice.stop(); ears.cancel(); face.expression = Expression.NEUTRAL; true }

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
            val should = prefs.wakeWordOn && wake.ready && !ears.listening && !voice.speaking && !dancer.running &&
                thinkingJob?.isActive != true && !listenPending &&
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
            if (should && !wake.running) { wake.resume(); refreshStatus() }
            else if (!should && wake.running) { wake.pause(); refreshStatus() }
            if (prefs.showHeard) refreshStatus()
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
            wake.running && prefs.showHeard && wake.lastHeard.isNotEmpty() -> " · 👂 ${wake.lastHeard}"
            wake.running -> " · 👂 dì «${prefs.robotName}»"
            wakeState.isNotEmpty() && wakeState != "pronto" -> " · orecchio: $wakeState"
            else -> ""
        }
        val music = if (bpmText.isNotEmpty()) " · $bpmText" else ""
        statusView.text = "$robotStatus$bat$ear$music\n$nanoStatus$free · $mode"
    }

    // ================= Conversazione =================

    private fun listen() {
        thinkingJob?.cancel()
        scoutJob?.cancel()
        stopDancing()
        if (mapJob?.isActive == true) { mapJob?.cancel(); caption.text = "Mappatura interrotta" }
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
        if (Regex("\\b(mappa|mappare|mappatura)\\b").containsMatchIn(lower) &&
            Regex("stanza|camera|cucina|bagno|salotto|soggiorno|studio|qui|questa|casa|fai|fare").containsMatchIn(lower) &&
            !lower.contains("mostra") && !lower.contains("fammi vedere")) {
            startMapping(); return
        }
        if ((lower.contains("mostra") || lower.contains("fammi vedere") || lower.contains("apri")) && lower.contains("mapp")) {
            startActivity(Intent(this, MapActivity::class.java)); ack(); return
        }
        if (Regex("\\bball(a|iamo)\\b").containsMatchIn(lower) &&
            Regex("tempo|ritmo|musica|canzone|questa|pezzo").containsMatchIn(lower)) {
            startDancing(null); return
        }
        if (correction(lower)) return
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
            reply.gesture?.let { gesture(it, reply.seconds, reply.cm, reply.deg) }
            // Comando eseguito senza niente da dire: solo il bip di conferma.
            if (reply.text.isBlank() && (reply.gesture != null || reply.source == "Claude")) { ack(); reply.expression?.let { face.expression = it }; return@launch }
            say(reply.text, reply.expression ?: Expression.NEUTRAL, reply.source, continueAfter = true)
        }
    }

    /**
     * Comandi di movimento semplici eseguiti subito, senza chiedere all'IA (più veloci e precisi):
     * "gira a destra", "girati a sinistra di 90 gradi", "vai avanti per 5 secondi", "torna indietro".
     */
    /**
     * Correzione a voce dopo un movimento: "hai fatto 21 centimetri", "sei andato solo 30 cm",
     * "hai girato di 60 gradi". Aggiusta la calibrazione in proporzione.
     */
    private fun correction(t: String): Boolean {
        if (!Regex("\\b(hai fatto|hai percorso|sei andato|hai girato|ti sei girato|sei arrivato|solo|invece)\\b").containsMatchIn(t)) return false
        val a = Amount.parse(t)
        a.cm?.let { if (robot.correctDistance(it)) { say("Grazie, ho corretto le mie misure!", Expression.HAPPY); return true } }
        a.degrees?.let { if (robot.correctTurn(it)) { say("Grazie, ho corretto i miei giri!", Expression.HAPPY); return true } }
        return false
    }

    private fun directMove(t: String): Boolean {
        val words = t.split(Regex("\\s+")).size
        if (words > 12) return false
        val a = Amount.parse(t)
        val turnWord = Regex("\\b(gira|girati|svolta|ruota|voltati|vai|fai)\\b").containsMatchIn(t)
        when {
            turnWord && t.contains("destra") -> { robot.play(Gesture.TURN_RIGHT, a.seconds, null, a.degrees); ack(); return true }
            turnWord && t.contains("sinistra") -> { robot.play(Gesture.TURN_LEFT, a.seconds, null, a.degrees); ack(); return true }
            Regex("\\b(giro completo|giravolta|piroetta)\\b").containsMatchIn(t) && !t.contains("?") -> { robot.play(Gesture.SPIN, a.seconds, null, a.degrees); ack(); return true }
            Regex("\\bavanti\\b").containsMatchIn(t) && !t.contains("?") -> { robot.play(Gesture.FORWARD, a.seconds, a.cm, null); ack(); return true }
            Regex("\\b(indietro|retromarcia)\\b").containsMatchIn(t) && !t.contains("?") -> { robot.play(Gesture.BACK, a.seconds, a.cm, null); ack(); return true }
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

    override fun gesture(g: Gesture, seconds: Double?, cm: Double?, deg: Double?) {
        if (g == Gesture.SCOUT) { startScout(seconds); return }
        if (g == Gesture.MUSIC) { startDancing(seconds); return }
        if (g == Gesture.MAP) { startMapping(); return }
        if (g.movesBase && robot.exploring) robot.stop()
        robot.play(g, seconds, cm, deg)
    }

    // ================= Ballo a tempo di musica =================

    private fun startDancing(seconds: Double?) {
        if (dancer.running) return
        wake.pause()
        robot.stop()
        face.expression = Expression.LISTENING
        caption.text = "Ascolto la musica…"
        bpmText = "♪ cerco il ritmo…"
        refreshStatus()
        dancer.start(((seconds ?: 300.0).coerceIn(20.0, 900.0)).toInt())
    }

    private fun stopDancing() {
        if (!dancer.running) return
        dancer.stop()
        robot.stop()
    }

    /** Una mossa per ogni battito: 4 battute diverse che si ripetono. */
    private fun danceBeat(i: Int, period: Double, intensity: Float) {
        if (!dancer.running) return
        lastActivity = SystemClock.elapsedRealtime()
        if (i == 0) { face.expression = Expression.HAPPY; caption.text = "" }
        face.pulse(0.6f + intensity * 0.6f)
        val c = prefs.headCenter
        val power = (45 + 60 * intensity).toInt()
        val dur = (period * 0.45).coerceIn(0.12, 0.35)
        val bar = (i / 4) % 4
        val beat = i % 4
        val side = if (i % 2 == 0) 1 else -1
        robot.setHead(c + 45)
        main.postDelayed({ if (dancer.running) robot.setHead(c - 25) }, (period * 500).toLong())
        when (bar) {
            0 -> robot.move(0, side * power, dur, raw = true)
            1 -> if (beat % 2 == 0) robot.move(0, side * (power / 2), dur, raw = true)
            2 -> robot.move(if (beat % 2 == 0) power else -power, 0, dur, raw = true)
            else -> if (beat == 3 && period > 0.4) robot.move(0, 110, period * 0.9, raw = true)
                    else robot.move(0, side * power, dur, raw = true)
        }
        if (i % 16 == 15) face.expression = listOf(Expression.HAPPY, Expression.LOVE, Expression.SURPRISED).random()
    }

    // ================= Mappa della stanza =================

    private fun startMapping() {
        if (mapJob?.isActive == true) return
        if (!robot.isReady) { say("Per mappare devo avere il corpo collegato.", Expression.SAD); return }
        if (!brain.canSee) { say("Per riconoscere mobili, porte e finestre mi serve la chiave di Gemini o di Claude.", Expression.SAD); return }
        val mapper = Mapper(robot, maps, { eyes.snapshotBase64(back = true) }, { eyes.focusDistanceCm() }, { img, p -> brain.askImageJson(img, p) }) { s -> caption.text = s }
        mapJob = lifecycleScope.launch {
            say("Ok, comincio a mappare la stanza. Mi giro e faccio delle foto.", Expression.HAPPY)
            kotlinx.coroutines.delay(3500)
            face.expression = Expression.THINKING
            val m = try { mapper.run() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
            if (m == null) { say("Qualcosa è andato storto durante la mappatura.", Expression.SAD); return@launch }
            m.name = mapper.guessedRoom.replaceFirstChar { it.uppercase() }.ifEmpty { "Stanza ${maps.all().size + 1}" }
            maps.save(m)
            askRoomName(m, mapper.guessedRoom)
        }
    }

    /** Alla fine della mappa chiede il nome della stanza e la salva. */
    private fun askRoomName(m: RoomMap, guess: String) {
        val hint = if (guess.isNotEmpty()) " Mi sembra un $guess." else ""
        val summary = "Ho visto ${m.objects.count { it.type == "porta" }} porte, ${m.objects.count { it.type == "finestra" }} finestre e ${m.objects.count { it.type == "mobile" }} mobili."
        say("Ok, ho terminato! $summary$hint Come si chiama questa stanza?", Expression.HAPPY)
        // aspetta che finisca di parlare, poi ascolta il nome
        main.postDelayed(object : Runnable {
            override fun run() {
                if (voice.speaking) { main.postDelayed(this, 200); return }
                wake.pause()
                listenPending = true
                main.postDelayed({
                    listenPending = false
                    ears.listen(
                        onStart = { face.expression = Expression.LISTENING; caption.text = "Come si chiama questa stanza?" },
                        onText = { text ->
                            val name = cleanRoomName(text)
                            m.name = name
                            maps.save(m)
                            say("Perfetto, ho salvato la mappa: $name.", Expression.HAPPY)
                        },
                        onNothing = {
                            say("Non ho capito, per ora la chiamo ${m.name}. Puoi rinominarla nelle mappe.", Expression.CONFUSED)
                        }
                    )
                }, 300)
            }
        }, 500)
    }

    private fun cleanRoomName(t: String): String {
        var s = t.trim().lowercase()
        for (p in listOf("questa è la ", "questa è il ", "questa è ", "si chiama ", "chiamala ", "è la ", "è il ", "è lo ", "la ", "il ", "lo ", "l'"))
            if (s.startsWith(p)) s = s.removePrefix(p)
        return s.trim().trimEnd('.', '!').replaceFirstChar { it.uppercase() }.ifEmpty { "Stanza" }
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
        val known = try { maps.summary() } catch (_: Exception) { "" }
        return parts.joinToString(", ") + "." + if (known.isNotEmpty()) " $known" else ""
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
