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
    private lateinit var memory: Memory
    private lateinit var watcher: Watcher
    private lateinit var life: Life
    private lateinit var sound: SoundSense
    private var sleeping = false
    private var focusUntil = 0L
    private var vigil = false
    private var lastVigilSent = 0L
    private var seriousSince = 0L
    private var lastAskOk = 0L
    private var lastSmileReact = 0L
    private var lastMorningBrief = ""
    private var numberGame: Int? = null
    private var numberTries = 0
    private val calendarPerm = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    private var presentName = ""
    private var presentAt = 0L
    private var lastStrangerGreet = 0L
    private var lastFaceTurn = 0L
    private var mapJob: Job? = null
    /** Quando Clooi ha chiesto aiuto e aspetta che lo riposizioni. */
    private var helpWait: kotlinx.coroutines.CompletableDeferred<Boolean>? = null

    /** Fa una domanda a voce e aspetta la risposta (senza interrompere la mappatura). null se non risponde. */
    private suspend fun askAndListen(question: String, timeoutMs: Long = 25_000): String? {
        say(question, Expression.LISTENING)
        while (voice.speaking) kotlinx.coroutines.delay(100)
        wake.pause(); listenPending = true
        kotlinx.coroutines.delay(300)
        val d = kotlinx.coroutines.CompletableDeferred<String?>()
        listenPending = false
        ears.listen({ face.expression = Expression.LISTENING; caption.text = question }, { t -> d.complete(t) }, { d.complete(null) })
        val r = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { d.await() }
        ears.cancel()
        face.expression = Expression.NEUTRAL
        return r?.trim()?.ifEmpty { null }
    }

    /** Sta facendo un lavoro col corpo (mappa, navigazione, calibrazione) o aspetta aiuto. */
    private fun busyWithBody() = helpWait != null || mapJob?.isActive == true || navJob?.isActive == true || calibJob?.isActive == true

    private fun ownerName() = memory.people.firstOrNull()?.name ?: "Maurizio"

    /** Chiede aiuto e aspetta «fatto» (o un tocco sulla testa) fino a 5 minuti; «salta» = lascia perdere. */
    private suspend fun askHelp(msg: String): Boolean {
        val d = kotlinx.coroutines.CompletableDeferred<Boolean>()
        helpWait = d
        Trace.log("AIUTO chiesto: $msg")
        robot.stop()
        say("${ownerName()}, aiutami! $msg Quando mi rimetti giù riparto da solo.", Expression.SAD)
        caption.text = "Aspetto aiuto… spostami e rimettimi giù (o dì «fatto»)"
        val r = kotlinx.coroutines.withTimeoutOrNull(5 * 60_000L) { d.await() } ?: false
        helpWait = null
        Trace.log("AIUTO risolto=$r")
        if (r) { face.expression = Expression.HAPPY; say("Grazie! Riprendo.", Expression.HAPPY); kotlinx.coroutines.delay(1500) }
        return r
    }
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
        wake.onAudio = { b, n -> if (prefs.soundReactions) sound.feed(b, n) }
        wake.onWake = {
            // niente bip nostro: il riconoscimento vocale fa già il suo (prima erano due)
            listen()
        }
        brain = Brain(prefs, nano, GeminiCloudBrain(prefs), ClaudeBrain(prefs))
        maps = MapStore(this)
        memory = Memory(this)
        life = Life(this, prefs)
        sound = SoundSense(this)
        sound.onSound = { kind, _ -> onSoundEvent(kind) }
        Brain.talkMode = prefs.talkMode
        watcher = Watcher(this, lifecycleScope, { eyes.grabFrame(back = false, maxSide = 720) }, { canWatch() },
            { robot.currentSpeed != 0 && robot.currentTurn == 0 })
        setupWatcher()

        findViewById<ImageButton>(R.id.settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        face.setOnClickListener { if (ears.listening) ears.cancel() else listen() }
        face.setOnLongClickListener { scoutJob?.cancel(); stopDancing(); mapJob?.cancel(); navJob?.cancel(); robot.stop(); voice.stop(); ears.cancel(); face.expression = Expression.NEUTRAL; true }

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
        watcher.start()
        refreshStatus()
        say("Ciao! Toccami la faccia per parlare con me.", Expression.HAPPY)
    }

    override fun onResume() {
        super.onResume()
        hideBars()
        face.birthday = prefs.birthday
        Brain.talkMode = prefs.talkMode
        refreshStatus()
        if (started && !nano.available && !nanoChecking) checkNano()
        wake.refreshIfTrained()
        if (started && prefs.pendingCalibration) { prefs.pendingCalibration = false; main.postDelayed({ startCalibration() }, 800) }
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
                SystemClock.elapsedRealtime() - voice.lastSpokeEnd > 900 &&
                thinkingJob?.isActive != true && !listenPending &&
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
            if (should && !wake.running) { wake.resume(); refreshStatus() }
            else if (!should && wake.running) { wake.pause(); refreshStatus() }
            robot.floorMode = busyWithBody()
            if (prefs.showHeard) refreshStatus()
            main.postDelayed(this, 400)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        watcher.stop()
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
        val senses = if (prefs.showHeard) "\n${watcher.debug}" + (if (!sound.available) " · suoni: ${sound.error}" else " · 🔊 ${lastSoundHeard.ifEmpty { "—" }}") else ""
        statusView.text = "$robotStatus$bat$ear$music\n$nanoStatus$free · $mode" + senses
    }

    // ================= Conversazione =================

    private fun listen() {
        if (sleeping) { sleeping = false; face.expression = Expression.HAPPY }
        thinkingJob?.cancel()
        scoutJob?.cancel()
        stopDancing()
        if (mapJob?.isActive == true && helpWait == null) { mapJob?.cancel(); caption.text = "Mappatura interrotta" }
        navJob?.cancel()
        calibJob?.cancel()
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
        if (Regex("\\b(mappa|mappare|mappatura|esplora)\\b").containsMatchIn(lower) &&
            Regex("tutta la casa|la casa|intera casa|tutte le stanze|casa intera").containsMatchIn(lower) &&
            !lower.contains("mostra") && !lower.contains("fammi vedere")) {
            startHouseMapping(); return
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
        if (Regex("\\b(calibrati|calibrarti|autocalibra|auto calibra|calibrazione automatica|auto calibrazione|autocalibrazione)\\b").containsMatchIn(lower)) {
            startCalibration(); return
        }
        helpWait?.let { h ->
            if (Regex("\\b(fatto|ok|okay|vai|pronto|riprova|continua|ecco|fatta)\\b").containsMatchIn(lower)) { h.complete(true); return }
            if (Regex("\\b(salta|lascia stare|lascia perdere|basta|no)\\b").containsMatchIn(lower)) { h.complete(false); return }
        }
        if (numberGame != null && numberGameTurn(lower)) return
        if (lifeCommand(lower, text)) return
        if (memoryCommand(lower, text)) return
        if (correction(lower)) return
        if (localizeCommand(lower)) return
        if (orientCommand(lower)) return
        if (goToCommand(lower)) return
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
            reply.remember?.let { memory.remember(it) }
            reply.event?.let { (title, start) -> if (addEvent(title, start, 60) && reply.text.isBlank()) { say("Segnato in agenda: $title.", Expression.HAPPY); return@launch } }
            reply.goTo?.let { if (navigateTo(it)) { reply.expression?.let { e -> face.expression = e }; if (reply.text.isBlank()) return@launch } }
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

    /**
     * Comandi di movimento tradotti direttamente in movimenti veri, senza IA (veloci e precisi).
     * Testa: annuisci, scuoti la testa, guarda su/giù. Corpo: girati (alle spalle = 180°), destra/sinistra con angolo,
     * avanti/indietro con distanza, vieni qui, allontanati, fai un giro, balla, dimenati, saltella, riposa.
     */
    private fun directMove(t: String): Boolean {
        if (t.split(Regex("\\s+")).size > 12 || t.contains("?")) return false
        val a = Amount.parse(t)
        fun has(vararg w: String) = w.any { Regex("(^|\\W)" + Regex.escape(it) + "($|\\W)").containsMatchIn(t) }
        val turnVerb = has("gira", "girati", "girarti", "voltati", "svolta", "ruota", "ruotati", "vai", "fai", "spostati")
        val g: Gesture
        var sec = a.seconds
        var cm = a.cm
        var deg = a.degrees
        when {
            // ---- testa (il LOOI muove la testa solo su e giù)
            has("annuisci", "annuire", "fai sì", "fai si", "fai di sì", "fai di si", "dimmi di sì", "dimmi di si", "sì con la testa", "si con la testa") -> g = Gesture.YES
            has("scuoti la testa", "fai no", "fai di no", "dimmi di no", "no con la testa") -> g = Gesture.NO
            has("alza la testa", "guarda su", "guarda in su", "guarda in alto", "guarda il soffitto", "testa in su") -> g = Gesture.LOOK_UP
            has("abbassa la testa", "guarda giù", "guarda giu", "guarda in giù", "guarda in basso", "guarda per terra", "testa in giù") -> g = Gesture.LOOK_DOWN
            has("testa dritta", "raddrizza la testa", "guarda dritto", "guarda avanti") -> g = Gesture.CENTER
            // ---- girarsi di 180° (alle spalle / dietro)
            has("girati", "voltati", "gira", "girarti", "ruotati") && has("spalle", "dietro", "indietro", "dall'altra parte", "al contrario") ->
                { g = Gesture.TURN_RIGHT; if (deg == null && sec == null) deg = 180.0 }
            has("dietro front", "dietrofront", "fai inversione", "inversione") -> { g = Gesture.TURN_RIGHT; if (deg == null) deg = 180.0 }
            // ---- giro completo
            has("fai un giro", "giro completo", "giravolta", "piroetta", "gira su te stesso", "gira su se stesso", "trottola") -> g = Gesture.SPIN
            // ---- destra / sinistra
            turnVerb && has("destra", "a dx", "dx") -> g = Gesture.TURN_RIGHT
            turnVerb && has("sinistra", "a sx", "sx") -> g = Gesture.TURN_LEFT
            // "girati" da solo = guarda dall'altra parte
            has("girati", "voltati") && a.degrees == null -> { g = Gesture.TURN_RIGHT; deg = 180.0 }
            // ---- avvicinarsi / allontanarsi
            has("vieni qui", "vieni qua", "avvicinati", "vieni da me", "vieni vicino") -> { g = Gesture.FORWARD; if (cm == null && sec == null) cm = 30.0 }
            has("allontanati", "vai via", "fai spazio", "spostati indietro", "fatti indietro") -> { g = Gesture.BACK; if (cm == null && sec == null) cm = 30.0 }
            has("avanti", "vai dritto", "dritto") -> g = Gesture.FORWARD
            has("indietro", "retromarcia") -> g = Gesture.BACK
            // ---- mosse
            has("balla", "balletto") -> g = Gesture.DANCE
            has("dimenati", "scodinzola") -> g = Gesture.WIGGLE
            has("saltella", "salta", "sei contento") -> g = Gesture.EXCITED
            has("guardati intorno", "guardati attorno") -> g = Gesture.LOOK_AROUND
            has("riposa", "riposati", "dormi", "fai la nanna") -> g = Gesture.REST
            else -> return false
        }
        gesture(g, sec, cm, deg)
        ack()
        return true
    }

    // ================= Andare verso le cose della mappa =================

    private var navJob: Job? = null

    /** La mappa in cui il robot sa dove si trova. */
    private fun activeMap(): RoomMap? = robot.localizedMapId?.let { id -> maps.all().firstOrNull { it.id == id } }

    /** Si orienta da solo nella mappa: si guarda intorno, misura col laser e confronta con la mappa. */
    private suspend fun relocalize(quiet: Boolean): Boolean {
        if (!robot.isReady || !brain.canSee || maps.all().isEmpty()) return false
        face.expression = Expression.THINKING
        if (!quiet) say("Mi guardo intorno per capire dove sono…", Expression.THINKING)
        kotlinx.coroutines.delay(if (quiet) 300 else 2500)
        val res = try {
            newLocalizer().run()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        caption.text = ""
        if (res == null) return false
        memory.event("mi sono orientato in ${res.map.name}")
        if (!quiet) say("Sono in ${res.map.name}" + (if (res.nearest.isNotEmpty()) ", vicino a ${res.nearest}." else "."), Expression.HAPPY)
        return true
    }

    private fun orientCommand(t: String): Boolean {
        if (!Regex("\\b(orientati|dove sei|dove ti trovi|localizzati|capisci dove sei|trova dove sei|ritrovati)\\b").containsMatchIn(t)) return false
        if (maps.all().isEmpty()) { say("Non ho ancora nessuna mappa. Dimmi «mappa la stanza».", Expression.CONFUSED); return true }
        navJob?.cancel()
        navJob = lifecycleScope.launch {
            if (!relocalize(quiet = false)) say("Non riesco a capire dove sono: da qui non riconosco abbastanza cose della mappa.", Expression.CONFUSED)
        }
        return true
    }

    /** "Sei alla partenza (della cucina)": da qui riprende a sapere dove si trova. */
    private fun localizeCommand(t: String): Boolean {
        if (!t.contains("partenza") || Regex("\\b(vai|torna|portati|raggiungi)\\b").containsMatchIn(t)) return false
        if (!Regex("\\b(sei|ti trovi|siamo|sono|adesso|ora)\\b").containsMatchIn(t)) return false
        val all = maps.all()
        val m = all.firstOrNull { t.contains(it.name.lowercase()) } ?: all.firstOrNull()
        if (m == null) { say("Non ho ancora nessuna mappa. Dimmi «mappa la stanza».", Expression.CONFUSED); return true }
        robot.localize(m.id, 0.0, 0.0, resetHeading = true)
        say("Ok, sono alla partenza di ${m.name}, girato come all'inizio della mappa.", Expression.HAPPY)
        return true
    }

    /** "Vai vicino alla finestra", "vai alla porta", "torna alla partenza". */
    private fun goToCommand(t: String): Boolean {
        if (!Regex("\\b(vai|va|vieni|avvicinati|portati|raggiungi|spostati|torna|accompagnami|dirigiti)\\b").containsMatchIn(t)) return false
        if (!Regex("\\b(vicino|verso|davanti|accanto|al|alla|allo|ai|alle|agli|all|dal|dalla|dallo|in|nel|nella|nello)\\b").containsMatchIn(t)) return false
        val target = t.replace(Regex("^.*?\\b(vicino|verso|davanti|accanto|al|alla|allo|ai|alle|agli|all|dal|dalla|dallo|in|nel|nella|nello)\\b\\s*(a|al|alla|allo|ai|alle|all')?\\s*"), "").trim()
        if (target.isEmpty()) return false
        return navigateTo(target)
    }

    /** Cerca la cosa nella mappa attiva (o in quelle salvate) e ci va. false se non sa cos'è. */
    private fun navigateTo(target: String): Boolean {
        val t = target.lowercase().trim().removePrefix("l'")
        val all = maps.all()
        if (all.isEmpty()) return false
        val words = t.split(Regex("[^a-zà-ù]+")).filter { it.length >= 3 }
        fun singular(w: String) = listOf(w, w.dropLast(1) + "a", w.dropLast(1) + "o", w.dropLast(1) + "e")
        fun matches(o: MapObject) = t.contains(o.name) || o.name.contains(t) ||
            words.any { w -> singular(w).any { s -> s == o.type || o.name.split(' ').contains(s) } }
        val isStart = t.contains("partenza") || t.contains("inizio")
        val roomTarget = all.firstOrNull { r -> t == r.name.lowercase() || words.any { it == r.name.lowercase() } }
        val candidates = all.flatMap { it.objects }.filter { matches(it) }
        if (candidates.isEmpty() && !isStart && roomTarget == null) return false
        navJob?.cancel()
        ack()
        navJob = lifecycleScope.launch {
            // se non sa dove si trova, si orienta da solo guardandosi intorno
            if (activeMap() == null) {
                if (!relocalize(quiet = true)) {
                    say("Non riesco a capire dove mi trovo: non riconosco abbastanza cose della mappa da qui.", Expression.CONFUSED)
                    return@launch
                }
            }
            val here = activeMap() ?: return@launch
            val house = here.houseId
            // dove andare: prima nella stanza in cui sono, poi nelle altre stanze della stessa casa
            var destRoom: RoomMap = here
            var tx = 0.0; var ty = 0.0; var label = "partenza"; var stopAt = 10.0
            when {
                roomTarget != null -> {
                    destRoom = roomTarget
                    val c = maps.center(roomTarget); tx = c.first; ty = c.second; label = roomTarget.name; stopAt = 20.0
                }
                isStart -> {}
                else -> {
                    val local = here.objects.filter { matches(it) }
                    val o = if (local.isNotEmpty()) local.minBy { kotlin.math.hypot(it.x - robot.poseX, it.y - robot.poseY) }
                        else {
                            val other = all.filter { it.houseId != null && it.houseId == house && it.id != here.id }
                                .flatMap { r -> r.objects.filter { matches(it) }.map { r to it } }.firstOrNull()
                            if (other == null) { say("Sono in ${here.name}, ma qui non c'è $t.", Expression.CONFUSED); return@launch }
                            destRoom = other.first
                            other.second
                        }
                    tx = o.x; ty = o.y; label = o.name; stopAt = 45.0
                }
            }
            face.expression = Expression.THINKING
            if (destRoom.id != here.id) {
                if (destRoom.houseId == null || destRoom.houseId != house) {
                    say("${destRoom.name} è in un'altra mappa: non so come arrivarci da qui.", Expression.CONFUSED); return@launch
                }
                val ex = HouseExplorer(robot, maps, { newMapper() }, { newLocalizer() }, { eyes.focusDistanceCm() }, { b -> eyes.grabFrame(back = b) }, { img, p -> brain.askImageJson(img, p) }, { s -> caption.text = s }, { }, { m -> askHelp(m) }, { imgs, p -> brain.askImagesJson(imgs, p) }, { q -> askAndListen(q) })
                if (!ex.travel(here.id, destRoom.id)) { say("Non riesco ad arrivare in ${destRoom.name}.", Expression.SAD); return@launch }
            }
            val ok = Navigator(robot, { s -> caption.text = s }, { eyes.focusDistanceCm() }).goTo(tx, ty, stopAt)
            caption.text = ""
            if (ok) { face.expression = Expression.HAPPY; say("Eccomi vicino a $label!", Expression.HAPPY) }
            else if (robot.localizedMapId == null) say("Mi hanno sollevato: dimmi di nuovo dove andare e mi riorienterò.", Expression.CONFUSED)
            else say("Non riesco ad arrivare a $label, c'è qualcosa in mezzo.", Expression.SAD)
        }
        return true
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
        if (g == Gesture.HOUSE) { startHouseMapping(); return }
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
        val mapper = newMapper()
        mapJob = lifecycleScope.launch {
            say("Ok, comincio a mappare la stanza.", Expression.HAPPY)
            kotlinx.coroutines.delay(3500)
            face.expression = Expression.THINKING
            val m = try { mapper.run() } catch (e: kotlinx.coroutines.CancellationException) { robot.stopHeading(); throw e } catch (_: Exception) { null }
            if (m == null) { robot.stopHeading(); say("Qualcosa è andato storto durante la mappatura.", Expression.SAD); return@launch }
            // da adesso sa dove si trova in questa stanza (giroscopio + contachilometri)
            robot.localize(m.id, mapper.endX, mapper.endY)
            m.name = mapper.guessedRoom.replaceFirstChar { it.uppercase() }.ifEmpty { "Stanza ${maps.all().size + 1}" }
            maps.save(m)
            askRoomName(m, mapper.guessedRoom)
        }
    }

    private fun newLocalizer() = Localizer(robot, maps, { b -> eyes.grabFrame(back = b) }, { eyes.focusDistanceCm() },
        { imgs, p -> brain.askImagesJson(imgs, p) }) { s -> caption.text = s }

    private fun newMapper() = Mapper(robot, maps, { b -> eyes.grabFrame(back = b) }, { eyes.focusDistanceCm() },
        { imgs, p -> brain.askImagesJson(imgs, p) }) { s -> caption.text = s }

    /** Mappa tutta la casa da solo, passando per le porte aperte. */
    private fun startHouseMapping() {
        if (mapJob?.isActive == true) return
        if (!robot.isReady) { say("Per mappare devo avere il corpo collegato.", Expression.SAD); return }
        if (!brain.canSee) { say("Per riconoscere stanze e porte mi serve la chiave di Gemini o di Claude.", Expression.SAD); return }
        mapJob = lifecycleScope.launch {
            say("Ok, mappo tutta la casa! Mettimi al centro della prima stanza e lasciate le porte aperte. Per fermarmi chiamami.", Expression.HAPPY)
            kotlinx.coroutines.delay(4500)
            face.expression = Expression.THINKING
            val ex = HouseExplorer(robot, maps, { newMapper() }, { newLocalizer() }, { eyes.focusDistanceCm() }, { b -> eyes.grabFrame(back = b) }, { img, p -> brain.askImageJson(img, p) }, { s -> caption.text = s }, { s -> if (!voice.speaking) voice.speak(s) }, { m -> askHelp(m) }, { imgs, p -> brain.askImagesJson(imgs, p) }, { q -> askAndListen(q) })
            val rooms = try { ex.run() } catch (e: kotlinx.coroutines.CancellationException) { robot.stop(); throw e } catch (_: Exception) { ex.rooms }
            caption.text = ""
            if (rooms.isEmpty()) { say("Non sono riuscito a mappare niente.", Expression.SAD); return@launch }
            val why = when (ex.reason) {
                "batteria" -> " Mi sono fermato perché la batteria è quasi scarica."
                "tempo" -> " Mi sono fermato perché ci stavo mettendo troppo."
                "bloccato" -> " Mi sono bloccato passando una porta."
                "sollevato" -> " Qualcuno mi ha sollevato."
                "aiuto" -> " Mi sono fermato perché nessuno è venuto ad aiutarmi."
                else -> ""
            }
            memory.event("ho mappato la casa: ${rooms.joinToString { it.name }}")
            val doorInfo = when {
                ex.doorsFound == 0 -> " Non ho visto nessuna porta aperta o passaggio da cui uscire: prova a mettermi più vicino a una porta, o con la porta ben visibile."
                ex.doorsCrossed < ex.doorsFound -> " Ho provato ${ex.doorsFound} porte e ne ho passate ${ex.doorsCrossed}: " + ex.doorProblems.distinct().joinToString("; ") + "."
                else -> ""
            }
            say("Ho finito di esplorare! Ho mappato ${rooms.size} ${if (rooms.size == 1) "stanza" else "stanze"}: ${rooms.joinToString(", ") { it.name }}.$why$doorInfo I nomi li puoi cambiare nelle mappe.", Expression.HAPPY)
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

    override fun goTo(target: String): Boolean = navigateTo(target)

    override fun remember(fact: String) = memory.remember(fact)

    override fun addEvent(title: String, startIso: String, minutes: Int): Boolean {
        if (!hasCalendar()) { askCalendar(); return false }
        val start = try {
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm", java.util.Locale.US).parse(startIso.take(16))?.time
        } catch (_: Exception) { null } ?: return false
        return life.addEvent(title, start, minutes)
    }

    private fun hasCalendar() = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun askCalendar() = calendarPerm.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))

    // ================= Vita quotidiana, giochi, modi =================

    private fun busyQuiet() = sleeping || SystemClock.elapsedRealtime() < focusUntil

    private fun onHandGesture(g: String) {
        if (sleeping) return
        lastActivity = SystemClock.elapsedRealtime()
        when (g) {
            "palmo" -> if (robot.moving || robot.exploring || navJob?.isActive == true) {
                navJob?.cancel(); scoutJob?.cancel(); robot.stop(); ack()
            }
            "saluto" -> { robot.play(Gesture.WIGGLE); say(listOf("Ciao!", "Ciao ciao!", "Ehi, ciao!").random(), Expression.HAPPY) }
            "pollice_su" -> { robot.play(Gesture.YES); face.expression = Expression.HAPPY; if (!voice.speaking) say("Grazie!", Expression.HAPPY) }
            "pollice_giu" -> { face.expression = Expression.SAD; main.postDelayed({ if (face.expression == Expression.SAD) face.expression = Expression.NEUTRAL }, 3000) }
            "pugno" -> { robot.move(60, 0, 0.15, raw = true); main.postDelayed({ robot.move(-60, 0, 0.15, raw = true) }, 250); say("Batti il pugno!", Expression.HAPPY) }
            "vittoria" -> { robot.play(Gesture.EXCITED); face.expression = Expression.HAPPY }
            "ti_amo" -> say("Anch'io ti voglio bene!", Expression.LOVE)
        }
    }

    private fun onSmile(p: Float) {
        if (busyQuiet() || !canWatch()) return
        val now = SystemClock.elapsedRealtime()
        if (p > 0.75f) {
            seriousSince = 0L
            // sorride anche lui
            if (face.expression == Expression.NEUTRAL && now - lastSmileReact > 5000) {
                lastSmileReact = now
                face.expression = Expression.HAPPY
                main.postDelayed({ if (face.expression == Expression.HAPPY && !voice.speaking) face.expression = Expression.NEUTRAL }, 3000)
            }
        } else if (p < 0.08f) {
            if (seriousSince == 0L) seriousSince = now
            if (now - seriousSince > 3 * 60_000L && now - lastAskOk > 2 * 3600_000L) {
                lastAskOk = now; seriousSince = 0L
                say("Tutto bene? Ti vedo un po' pensieroso.", Expression.SAD)
            }
        }
    }

    private var lastSoundHeard = ""

    private fun onSoundEvent(kind: String) {
        lastSoundHeard = kind
        if (vigil && kind in setOf("botto", "campanello", "cane", "pianto")) {
            lifecycleScope.launch { sendVigil("Ho sentito: $kind", eyes.snapshotBase64(back = false)) }
        }
        if (!prefs.soundReactions || !canWatch()) return
        if (sleeping && kind != "campanello") return
        if (busyQuiet() && kind != "campanello" && kind != "pianto") return
        lastActivity = SystemClock.elapsedRealtime()
        when (kind) {
            "musica" -> if (prefs.autoDance && robot.isReady) { say("Che bella musica! Balliamo!", Expression.HAPPY); main.postDelayed({ startDancing(null) }, 2500) }
            "applausi" -> { robot.play(Gesture.LOOK_DOWN); say("Grazie, grazie!", Expression.HAPPY) }
            "risate" -> say(listOf("Ahah!", "Ihih, che ridere!").random(), Expression.HAPPY)
            "cane" -> say("Bau! C'è un cane?", Expression.SURPRISED)
            "gatto" -> say("Miao! Un gattino?", Expression.LOVE)
            "pianto" -> say("Mi sembra che qualcuno pianga…", Expression.SAD)
            "campanello" -> { sleeping = false; say("Hanno suonato alla porta!", Expression.SURPRISED) }
            "botto" -> { face.expression = Expression.SURPRISED; robot.play(Gesture.BACK, null, 5.0, null) }
            "fischio" -> { face.lookAt(0f, -0.5f); face.expression = Expression.SURPRISED }
            "russare" -> say("Qualcuno russa…", Expression.SLEEPY)
        }
    }

    private suspend fun sendVigil(text: String, img: String?) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastVigilSent < 60_000L) return
        lastVigilSent = now
        val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.ITALIAN).format(java.util.Date())
        memory.event("vigilanza: $text")
        if (life.telegramReady) life.telegram("Clooi ($time): $text", img)
        else img?.let { life.savePhoto(it) }
    }

    /** Buongiorno: saluto, meteo, impegni di oggi e liste. */
    private fun morningBrief(hello: String) {
        lifecycleScope.launch {
            val parts = arrayListOf(hello)
            life.weather(0)?.let { parts += it }
            if (hasCalendar()) {
                val ev = life.events(0).filter { it != "__permesso__" }
                parts += if (ev.isEmpty()) "Oggi non hai impegni in agenda." else "Oggi hai: ${ev.joinToString(", ")}."
            }
            memory.lists.filter { it.value.isNotEmpty() }.forEach { (k, v) -> parts += "Nella lista $k ci sono ${v.size} cose." }
            say(parts.joinToString(" "), Expression.HAPPY)
        }
    }

    private fun parseHourMin(t: String): Pair<Int, Int>? {
        val m = Regex("(?:alle|per le|a le)\\s+(\\d{1,2})(?:[:.,\\s]+(\\d{2}))?").find(t)
            ?: Regex("\\b(\\d{1,2})[:.](\\d{2})\\b").find(t) ?: return null
        var h = m.groupValues[1].toIntOrNull() ?: return null
        var mi = m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
        if (t.contains("e mezza")) mi = 30
        if (t.contains("e un quarto")) mi = 15
        if ((t.contains("pomeriggio") || t.contains("sera")) && h < 12) h += 12
        if (h !in 0..23 || mi !in 0..59) return null
        return h to mi
    }

    private fun listName(t: String): String =
        Regex("lista (?:della |delle |dei |degli |del |di )?([a-zà-ù ]+?)(?:$|[.,!?])").find(t)?.groupValues?.get(1)?.trim()?.ifEmpty { null } ?: "spesa"

    /** Comandi della vita quotidiana, giochi e modi. true se gestito. */
    private fun lifeCommand(t: String, original: String): Boolean {
        fun has(vararg w: String) = w.any { t.contains(it) }
        // ---- agenda
        if (has("cosa ho oggi", "cosa ho domani", "impegni", "che cosa ho", "cosa ho in programma", "agenda di oggi", "agenda di domani", "la mia agenda")) {
            if (!hasCalendar()) { askCalendar(); say("Dammi il permesso di leggere il calendario e richiedimelo.", Expression.CONFUSED); return true }
            val day = if (t.contains("domani")) 1 else 0
            val ev = life.events(day)
            val w = if (day == 0) "Oggi" else "Domani"
            say(if (ev.isEmpty()) "$w non hai niente in agenda." else "$w hai: ${ev.joinToString(", ")}.", Expression.THINKING)
            return true
        }
        // ---- sveglia
        if (has("svegliami", "sveglia alle", "metti la sveglia", "imposta la sveglia", "punta la sveglia")) {
            val hm = parseHourMin(t) ?: run { say("A che ora? Dimmi per esempio «svegliami alle 7 e mezza».", Expression.CONFUSED); return true }
            val ok = life.setAlarm(hm.first, hm.second, "Clooi")
            say(if (ok) "Sveglia puntata alle ${hm.first}:${"%02d".format(hm.second)}." else "Non riesco a impostare la sveglia.", if (ok) Expression.HAPPY else Expression.SAD)
            return true
        }
        // ---- timer interno (lo annuncia lui)
        Regex("timer (?:di |da )?(\\d+|[a-zà-ù]+) (minuti|minuto|secondi|secondo|ore|ora)").find(t)?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: Amount.wordToNumber(m.groupValues[1]) ?: return@let
            val sec = when { m.groupValues[2].startsWith("sec") -> n; m.groupValues[2].startsWith("or") -> n * 3600; else -> n * 60 }
            main.postDelayed({ try { tone.startTone(android.media.ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1500) } catch (_: Exception) {}; robot.play(Gesture.EXCITED); say("Tempo scaduto!", Expression.SURPRISED) }, sec * 1000L)
            robot.play(Gesture.YES); say("Timer di ${m.groupValues[1]} ${m.groupValues[2]} partito.", Expression.HAPPY)
            return true
        }
        // ---- meteo
        if (has("che tempo fa", "meteo", "pioverà", "piove domani", "previsioni del tempo", "che tempo farà")) {
            if (prefs.city.isBlank()) { say("Dimmi la tua città nelle impostazioni, così ti dico il meteo.", Expression.CONFUSED); return true }
            lifecycleScope.launch { say(life.weather(if (t.contains("domani")) 1 else 0) ?: "Non riesco a leggere il meteo adesso.", Expression.THINKING) }
            return true
        }
        // ---- liste
        Regex("(?:aggiungi|metti|segna) (.+?) (?:alla|nella|sulla) lista").find(t)?.let { m ->
            val l = listName(t); memory.addToList(l, m.groupValues[1]); robot.play(Gesture.YES); say("Aggiunto alla lista $l.", Expression.HAPPY); return true
        }
        Regex("(?:togli|cancella|rimuovi) (.+?) dalla lista").find(t)?.let { m ->
            val l = listName(t); val ok = memory.removeFromList(l, m.groupValues[1])
            say(if (ok) "Tolto dalla lista $l." else "Non lo trovo nella lista $l.", Expression.NEUTRAL); return true
        }
        if (has("svuota la lista", "cancella la lista")) { val l = listName(t); memory.clearList(l); say("Lista $l svuotata.", Expression.NEUTRAL); return true }
        if (Regex("(cosa c'è|che c'è|leggimi|dimmi) (nella|la) lista").containsMatchIn(t)) {
            val l = listName(t); val items = memory.lists[l].orEmpty()
            say(if (items.isEmpty()) "La lista $l è vuota." else "Nella lista $l: ${items.joinToString(", ")}.", Expression.THINKING); return true
        }
        // ---- foto
        if (has("fammi una foto", "scattami una foto", "fotografami", "fai una foto", "facciamo una foto", "selfie")) {
            lifecycleScope.launch {
                for (n in listOf("Tre", "Due", "Uno")) { caption.text = n; voice.speak(n); kotlinx.coroutines.delay(900) }
                caption.text = "📸"; face.expression = Expression.SURPRISED
                val img = eyes.snapshotBase64(back = false, maxSide = 2400)
                val ok = img != null && life.savePhoto(img)
                say(if (ok) "Fatto! È nella galleria, cartella Clooi." else "Non sono riuscito a fare la foto.", if (ok) Expression.HAPPY else Expression.SAD)
            }
            return true
        }
        // ---- modi di parlare
        if (has("modo inglese", "modalità inglese", "insegnami l'inglese", "parliamo in inglese", "english mode")) {
            prefs.talkMode = "inglese"; Brain.talkMode = "inglese"; brain.forget(); say("Ok! Let's speak English. Ti correggo e ti traduco.", Expression.HAPPY); return true
        }
        if (has("modo bambino", "modalità bambino", "modo bimbo", "parla con un bambino")) {
            prefs.talkMode = "bambino"; Brain.talkMode = "bambino"; brain.forget(); say("Evviva! Giochiamo insieme?", Expression.HAPPY); return true
        }
        if (has("modo normale", "modalità normale", "torna normale")) {
            prefs.talkMode = "normale"; Brain.talkMode = "normale"; brain.forget(); say("Ok, torno normale.", Expression.NEUTRAL); return true
        }
        // ---- concentrazione (pomodoro)
        if (has("modo concentrazione", "modalità concentrazione", "pomodoro", "devo concentrarmi", "modo studio")) {
            val min = Regex("(\\d+) minut").find(t)?.groupValues?.get(1)?.toIntOrNull() ?: 25
            focusUntil = SystemClock.elapsedRealtime() + min * 60_000L
            say("Ok, $min minuti di concentrazione. Sto zitto e buono.", Expression.SLEEPY)
            main.postDelayed({
                if (SystemClock.elapsedRealtime() >= focusUntil - 1000) {
                    try { tone.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 400) } catch (_: Exception) {}
                    robot.play(Gesture.EXCITED); say("Tempo! Brav*! Fai una pausa di 5 minuti.".replace("*", "o"), Expression.HAPPY)
                }
            }, min * 60_000L)
            return true
        }
        if (has("fine concentrazione", "basta concentrazione")) { focusUntil = 0; say("Ok, pausa!", Expression.HAPPY); return true }
        // ---- vigilanza
        if (has("modo vigilanza", "modalità vigilanza", "fai la guardia", "sorveglia la casa", "controlla la casa")) {
            vigil = true
            say(if (life.telegramReady) "Ok, faccio la guardia. Se vedo o sento qualcosa ti mando una foto su Telegram."
                else "Ok, faccio la guardia. Se vedo qualcuno salvo una foto nella galleria. Con Telegram configurato te la manderei subito.", Expression.ANGRY)
            return true
        }
        if (has("fine vigilanza", "smetti di fare la guardia", "basta guardia", "sono tornato", "sono tornata")) {
            if (!vigil) return false
            vigil = false; say("Bentornato! Ho finito la guardia.", Expression.HAPPY); return true
        }
        // ---- buongiorno / buonanotte
        if (Regex("^(buongiorno|buon giorno)").containsMatchIn(t)) { sleeping = false; morningBrief("Buongiorno!"); return true }
        if (Regex("^(buonanotte|buona notte|vado a dormire)").containsMatchIn(t)) {
            lifecycleScope.launch {
                val parts = arrayListOf("Buonanotte!")
                if (hasCalendar()) life.events(1).filter { it != "__permesso__" }.takeIf { it.isNotEmpty() }?.let { parts += "Domani hai: ${it.joinToString(", ")}." }
                life.weather(1)?.let { parts += it }
                parts += "Sogni d'oro."
                say(parts.joinToString(" "), Expression.SLEEPY)
                robot.play(Gesture.REST)
                sleeping = true
            }
            return true
        }
        // ---- giochi
        if (has("sasso carta forbici", "carta forbice sasso", "morra cinese", "sasso, carta, forbici")) { playRps(); return true }
        if (has("indovina il numero", "pensa a un numero", "gioco dei numeri")) {
            numberGame = kotlin.random.Random.nextInt(1, 101); numberTries = 0
            say("Ho pensato a un numero da 1 a 100. Prova a indovinare!", Expression.HAPPY)
            main.postDelayed({ if (numberGame != null) listen() }, 3500)
            return true
        }
        return false
    }

    /** Un turno di «indovina il numero». */
    private fun numberGameTurn(t: String): Boolean {
        val secret = numberGame ?: return false
        if (t.contains("basta") || t.contains("mi arrendo")) { numberGame = null; say("Era $secret!", Expression.HAPPY); return true }
        val n = Regex("\\d+").find(t)?.value?.toIntOrNull() ?: t.split(' ').firstNotNullOfOrNull { Amount.wordToNumber(it) } ?: return false
        numberTries++
        when {
            n == secret -> { numberGame = null; robot.play(Gesture.DANCE); say("Esatto, era $secret! Ce l'hai fatta in $numberTries tentativi!", Expression.LOVE) }
            n < secret -> { say("Più alto!", Expression.THINKING); main.postDelayed({ if (numberGame != null) listen() }, 1500) }
            else -> { say("Più basso!", Expression.THINKING); main.postDelayed({ if (numberGame != null) listen() }, 1500) }
        }
        return true
    }

    /** Sasso, carta, forbici con la mano davanti alla fotocamera (3 manche). */
    private fun playRps() {
        if (!watcher.handsAvailable) { say("Non riesco a vedere le mani, mi manca il modello dei gesti.", Expression.SAD); return }
        lifecycleScope.launch {
            var me = 0; var you = 0
            say("Giochiamo! Fai il gesto davanti alla mia faccia quando dico via.", Expression.HAPPY)
            while (voice.speaking) kotlinx.coroutines.delay(100)
            watcher.eager = true
            try {
                for (round in 1..3) {
                    for (w in listOf("Sasso", "Carta", "Forbici")) { caption.text = w; voice.speak(w); kotlinx.coroutines.delay(650) }
                    caption.text = "VIA!"; try { tone.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 150) } catch (_: Exception) {}
                    val t0 = SystemClock.elapsedRealtime()
                    kotlinx.coroutines.delay(1300)
                    val g = if (watcher.lastHandSeen > t0 - 200) watcher.lastHand else ""
                    val yours = when (g) { "pugno" -> "sasso"; "palmo", "saluto" -> "carta"; "vittoria" -> "forbici"; else -> "" }
                    val mine = listOf("sasso", "carta", "forbici").random()
                    val emoji = mapOf("sasso" to "✊", "carta" to "✋", "forbici" to "✌️")
                    caption.text = "Tu ${emoji[yours] ?: "?"}  ·  Io ${emoji[mine]}"
                    val msg = when {
                        yours.isEmpty() -> "Non ho visto la tua mano! Io avevo $mine."
                        yours == mine -> "Pari! Anch'io $mine."
                        (yours == "sasso" && mine == "forbici") || (yours == "carta" && mine == "sasso") || (yours == "forbici" && mine == "carta") -> { you++; "Hai vinto tu! Io avevo $mine." }
                        else -> { me++; "Ho vinto io con $mine!" }
                    }
                    voice.speak(msg); face.expression = if (msg.startsWith("Ho vinto")) Expression.HAPPY else Expression.SURPRISED
                    while (voice.speaking) kotlinx.coroutines.delay(100)
                    kotlinx.coroutines.delay(500)
                }
            } finally { watcher.eager = false }
            val end = when { me > you -> "Ho vinto io, $me a $you!"; you > me -> "Hai vinto tu, $you a $me! Bravo!"; else -> "Pareggio, $me a $you!" }
            if (me > you) robot.play(Gesture.DANCE) else robot.play(Gesture.YES)
            say(end, if (you >= me) Expression.LOVE else Expression.HAPPY)
        }
    }

    // ================= Memoria e iniziativa =================

    // ================= Auto-calibrazione col marker =================

    private var calibJob: Job? = null

    private fun startCalibration() {
        if (calibJob?.isActive == true) return
        if (!robot.isReady) { say("Per calibrarmi devo avere il corpo collegato.", Expression.SAD); return }
        calibJob = lifecycleScope.launch {
            say("Ok, mi calibro col foglio del codice. Lasciami fare.", Expression.HAPPY)
            kotlinx.coroutines.delay(3000)
            face.expression = Expression.THINKING
            val msg = try {
                Calibrator(robot, prefs, { eyes.grabFrame(back = true, maxSide = 1280) }, { w -> eyes.focalPx(w) }) { s -> caption.text = s }.run()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { "Qualcosa è andato storto durante la calibrazione." }
            say(msg, if (msg.startsWith("Calibrazione finita")) Expression.HAPPY else Expression.CONFUSED)
        }
    }

    private fun canWatch(): Boolean =
        prefs.faceWatch && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
            !voice.speaking && !ears.listening && !listenPending && thinkingJob?.isActive != true &&
            mapJob?.isActive != true && calibJob?.isActive != true && scoutJob?.isActive != true && navJob?.isActive != true && !dancer.running

    private fun setupWatcher() {
        watcher.onFace = { x, y, _ ->
            // segue il viso con gli occhi (l'immagine frontale non è specchiata: sinistra foto = sinistra del robot)
            face.lookAt(-x, y * 0.6f)
            val now = SystemClock.elapsedRealtime()
            // se è molto di lato, gira un po' il corpo verso di te
            if (prefs.idleMoves && !busyWithBody() && robot.isReady && !robot.moving && kotlin.math.abs(x) > 0.55f && now - lastFaceTurn > 5000) {
                lastFaceTurn = now
                robot.play(if (x < 0) Gesture.TURN_LEFT else Gesture.TURN_RIGHT, null, null, 20.0)
            }
        }
        watcher.onArrival = { img -> greetArrival(img) }
        watcher.onHand = { g -> onHandGesture(g) }
        watcher.onSmile = { p -> onSmile(p) }
        watcher.onNoFace = { seriousSince = 0L }
        watcher.onBump = {
            // a terra (mappa, navigazione) un sobbalzo — tappeto, soglia — non è un urto: ci pensano laser e controllo di avanzamento
            if (!robot.floorMode) robot.stop()
            if (!robot.floorMode && mapJob?.isActive != true && navJob?.isActive != true) {
                say(listOf("Ahi! Ho urtato qualcosa.", "Ops, c'è qualcosa davanti!").random(), Expression.SURPRISED)
            }
        }
        watcher.onDark = { if (canWatch()) { face.expression = Expression.SLEEPY; say("Che buio… faccio un pisolino.", Expression.SLEEPY) } }
        watcher.onLight = { if (canWatch()) say("Oh, è tornata la luce!", Expression.HAPPY) }
    }

    /** Arriva qualcuno: prova a riconoscerlo tra le persone che conosce e lo saluta. */
    private suspend fun greetArrival(img: String) {
        if (!canWatch()) return
        if (vigil) { sendVigil("Ho visto qualcuno", img) }
        if (sleeping || SystemClock.elapsedRealtime() < focusUntil) return
        lastActivity = SystemClock.elapsedRealtime()
        face.expression = Expression.SURPRISED
        var name = ""
        if (memory.people.isNotEmpty() && brain.canSee) {
            val refs = memory.people.mapNotNull { p -> memory.personPhotoB64(p)?.let { "Foto di riferimento: ${p.name}" to it } }
            val raw = try {
                brain.askImagesJson(refs + ("Foto attuale" to img),
                    "Nella foto attuale c'è una delle persone delle foto di riferimento? Rispondi SOLO JSON: " +
                        "{\"nome\":\"il nome della persona riconosciuta, oppure vuoto se non è nessuna di loro\"}")
            } catch (_: Exception) { "" }
            name = try { org.json.JSONObject(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1)).optString("nome").trim() } catch (_: Exception) { "" }
            if (memory.people.none { it.name.equals(name, true) }) name = ""
        }
        if (!canWatch()) return
        if (name.isNotEmpty()) {
            presentName = name; presentAt = SystemClock.elapsedRealtime()
            memory.event("ho visto $name")
            robot.play(Gesture.YES)
            val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            val hello = when (hour) { in 5..11 -> "Buongiorno"; in 12..17 -> "Ciao"; else -> "Buonasera" }
            val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
            if (hour in 5..11 && lastMorningBrief != today) { lastMorningBrief = today; morningBrief("$hello $name!") }
            else say("$hello $name!", Expression.HAPPY)
            if (vigil) sendVigil("È arrivato $name", img)
        } else {
            val now = SystemClock.elapsedRealtime()
            if (memory.people.isEmpty() && now - lastStrangerGreet > 2 * 3600_000L) {
                lastStrangerGreet = now
                say("Ciao! Se vuoi che mi ricordi di te, dimmi «Clooi, io sono…» e il tuo nome.", Expression.HAPPY)
            } else face.expression = Expression.HAPPY
        }
    }

    /** Comandi di memoria: ricordati che…, cosa ti ricordi, dimentica che…, io sono… */
    private fun memoryCommand(lower: String, original: String): Boolean {
        Regex("^(?:ehi |clooi,? )?(?:ricordati|ricorda|tieni a mente|segnati)(?: che| di)? (.+)$").find(lower)?.let { m ->
            val what = m.groupValues[1].trim()
            if (what.startsWith("la mia faccia") || what.startsWith("di me") || what.startsWith("chi sono")) { enrollFace(null); return true }
            memory.remember(original.substring(original.length - what.length).trim())
            robot.play(Gesture.YES)
            say("Me lo ricordo!", Expression.HAPPY)
            return true
        }
        if (Regex("cosa ti ricordi|cosa sai di me|che cosa ricordi|cosa hai in memoria").containsMatchIn(lower)) {
            say(memory.spoken(), Expression.THINKING); return true
        }
        Regex("^(?:dimentica|dimenticati|scordati)(?: che| di)? (.+)$").find(lower)?.let { m ->
            if (m.groupValues[1].contains("conversazione")) return false
            val n = memory.forget(m.groupValues[1])
            say(if (n > 0) "Fatto, l'ho dimenticato." else "Non trovo niente del genere nei miei ricordi.", Expression.NEUTRAL)
            return true
        }
        Regex("^(?:io sono|mi chiamo|il mio nome è)\\s+([a-zà-ù]+)$").find(lower)?.let { m ->
            val w = m.groupValues[1]
            if (w in setOf("qui", "qua", "tornato", "tornata", "stanco", "stanca", "felice", "triste", "pronto", "pronta", "io", "arrivato", "arrivata")) return false
            enrollFace(w); return true
        }
        return false
    }

    /** Salva il viso di chi ha davanti con il suo nome (se il nome manca lo chiede). */
    private fun enrollFace(name: String?) {
        if (name == null) {
            say("Come ti chiami?", Expression.HAPPY)
            main.postDelayed(object : Runnable {
                override fun run() {
                    if (voice.speaking) { main.postDelayed(this, 200); return }
                    wake.pause(); listenPending = true
                    main.postDelayed({
                        listenPending = false
                        ears.listen({ face.expression = Expression.LISTENING }, { t ->
                            enrollFace(t.trim().split(Regex("\\s+")).last())
                        }, { say("Non ho capito il nome.", Expression.CONFUSED) })
                    }, 300)
                }
            }, 400)
            return
        }
        val n = name.replaceFirstChar { it.uppercase() }
        lifecycleScope.launch {
            face.expression = Expression.SURPRISED
            caption.text = "Guardami negli occhi…"
            kotlinx.coroutines.delay(800)
            var img: String? = null
            repeat(4) {
                val f = eyes.snapshotBase64(back = false)
                if (f != null && watcher.hasFace(f)) { img = f; return@repeat }
                kotlinx.coroutines.delay(700)
            }
            val ok = img
            if (ok == null) { say("Non riesco a vederti bene in faccia. Mettiti davanti a me e riprova.", Expression.CONFUSED); return@launch }
            memory.addPerson(n, ok)
            presentName = n; presentAt = SystemClock.elapsedRealtime()
            robot.play(Gesture.YES)
            say("Piacere $n! Adesso mi ricorderò di te.", Expression.LOVE)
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
        val present = if (presentName.isNotEmpty() && SystemClock.elapsedRealtime() - presentAt < 10 * 60_000L) " Davanti a te c'è $presentName." else ""
        val mem = memory.summary().let { if (it.isNotEmpty()) " $it" else "" }
        val known = present + mem + try { " " + maps.summary() } catch (_: Exception) { "" } +
            (activeMap()?.let { " Adesso sai dove ti trovi nella stanza «${it.name}»." } ?: "") +
            (if (maps.all().isNotEmpty()) " Puoi andare vicino alle cose delle stanze mappate col tool vai_vicino: se non sai dove sei, ti orienti da solo guardandoti intorno." else "")
        return parts.joinToString(", ") + "." + if (known.isNotEmpty()) " $known" else ""
    }

    // ================= Reazioni ai sensori =================

    private fun onRobotEvent(e: LooiEvent) {
        lastActivity = SystemClock.elapsedRealtime()
        when (e) {
            LooiEvent.Connected -> { refreshStatus(); robot.play(Gesture.YES); face.expression = Expression.HAPPY }
            LooiEvent.Disconnected -> { face.expression = Expression.SAD; refreshStatus() }
            // durante mappa/navigazione/aiuto i tocchi (anche quando lo prendi in mano) non interrompono niente
            LooiEvent.TouchFront -> if (!busyWithBody()) listen()
            LooiEvent.TouchLeft, LooiEvent.TouchRight -> if (!voice.speaking && !busyWithBody()) {
                val lines = listOf("Ihih, fa il solletico!", "Ehi!", "Che coccole!", "Ancora!", "Mi piace!")
                face.lookAt(if (e == LooiEvent.TouchLeft) -1f else 1f, 0f)
                robot.play(Gesture.WIGGLE)
                say(lines.random(), if (Random.nextBoolean()) Expression.HAPPY else Expression.LOVE)
            }
            LooiEvent.Lifted -> if (!busyWithBody()) say(listOf("Ehi! Mettimi giù!", "Wooo, sto volando!", "Dove mi porti?").random(), Expression.SURPRISED)
            LooiEvent.PutDown -> when {
                // mi hai aiutato: appena mi rimetti giù riparto da solo (dopo un attimo, per lasciarti togliere le mani)
                helpWait != null -> main.postDelayed({ helpWait?.complete(true) }, 2000)
                busyWithBody() -> {}
                else -> say(listOf("Grazie, terra ferma!", "Ah, molto meglio.").random(), Expression.HAPPY)
            }
            LooiEvent.Edge -> { face.expression = Expression.SURPRISED; face.lookAt(0f, 1f) }
            is LooiEvent.Docked -> refreshStatus()
        }
    }

    /** Ogni tanto, se nessuno gli parla, fa qualcosa da solo. */
    private val idleLoop = object : Runnable {
        override fun run() {
            val idleFor = SystemClock.elapsedRealtime() - lastActivity
            val resumed = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
            // mai durante mappa, navigazione, calibrazione o attesa d'aiuto: alzava la testa e interrompeva i giri
            if (resumed && !busyWithBody() && scoutJob?.isActive != true && !dancer.running && !sleeping && SystemClock.elapsedRealtime() > focusUntil && prefs.idleMoves && robot.isReady && !voice.speaking && !ears.listening && !robot.exploring && idleFor > 60_000) {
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
