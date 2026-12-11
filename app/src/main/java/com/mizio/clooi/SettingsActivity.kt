package com.mizio.clooi

import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.concurrent.thread
import java.net.HttpURLConnection
import java.net.URL

/** Impostazioni, costruite via codice per restare semplici. */
class SettingsActivity : ComponentActivity() {

    private lateinit var prefs: Prefs
    private lateinit var col: LinearLayout
    private var voice: Voice? = null
    private val accent = Color.parseColor("#5FF5E0")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val scroll = ScrollView(this)
        col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(40)) }
        scroll.addView(col)
        setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, ins ->
            val b = ins.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, b.top, 0, b.bottom); ins
        }

        title("Clooi")
        note("Dì il suo nome (es. «Clooi!»), aspetta il bip e parla. Oppure tocca la faccia. Toccare la testa del robot fa lo stesso. Tieni premuta la faccia per fermare tutto.")

        section("Nome del robot")
        edit(prefs.robotName, "Clooi") { prefs.robotName = it }

        section("Cervello")
        val modes = listOf("gratis" to "Solo gratis (Gemini Nano o Gemini gratuito)",
            "ibrido" to "Ibrido: Gemini gratis per chiacchierare, Claude per le domande vere",
            "claude" to "Sempre Claude")
        val rg = RadioGroup(this)
        modes.forEachIndexed { i, (k, label) ->
            rg.addView(RadioButton(this).apply { id = 100 + i; text = label; setTextColor(Color.WHITE); isChecked = prefs.mode == k })
        }
        rg.setOnCheckedChangeListener { _, id -> prefs.mode = modes[id - 100].first }
        col.addView(rg)

        section("Chiave gratuita di Gemini")
        note("Serve se Gemini Nano sul telefono non è disponibile. Si crea gratis su aistudio.google.com → Get API key. Ha un limite di domande al giorno, più che sufficiente per un robottino.")
        edit(prefs.geminiKey, "AIza…", password = true) { prefs.geminiKey = it }
        note("Modello Gemini (lascia così se non sai):")
        edit(prefs.geminiModel, "gemini-3.1-flash-lite") { prefs.geminiModel = it }

        note("Se Gemini Nano risulta non disponibile: aggiorna AICore e Private Compute Services dal Play Store, poi riapri l'app.")
        button("Apri AICore nel Play Store") { openStore("com.google.android.aicore") }
        button("Apri Private Compute Services nel Play Store") { openStore("com.google.android.as.oss") }

        section("Chiave API di Claude")
        note("Si crea su console.anthropic.com (a consumo, pochi centesimi al mese con l'uso ibrido).")
        edit(prefs.claudeKey, "sk-ant-…", password = true) { prefs.claudeKey = it }
        section("Modello Claude")
        note("claude-haiku-5-5 è veloce ed economico; claude-sonnet-5-5 è più intelligente ma costa di più.")
        edit(prefs.claudeModel, "claude-haiku-5-5") { prefs.claudeModel = it }

        section("Invio prove a Claude (GitHub)")
        note("A fine prova della mappa l'app carica mappa, immagine e registro sul ramo «prove» del repo Clooi, così Claude li legge da solo (niente screenshot). Crea il token su github.com → Settings → Developer settings → Fine-grained tokens → Generate: Repository access «Only select repositories» → Clooi; Permissions → Contents: Read and write.")
        edit(prefs.githubToken, "github_pat_…", password = true) { prefs.githubToken = it }

        section("Voce")
        note("Server Kokoro sul NAS (es. http://192.168.1.50:8880). Se vuoto o spento usa la voce Google del telefono.")
        edit(prefs.voiceUrl, "http://indirizzo-nas:8880") { prefs.voiceUrl = it }
        val vg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        listOf("if_sara" to "Sara", "im_nicola" to "Nicola").forEachIndexed { i, (k, l) ->
            vg.addView(RadioButton(this).apply { id = 200 + i; text = l; setTextColor(Color.WHITE); isChecked = prefs.voiceName == k })
        }
        vg.setOnCheckedChangeListener { _, id -> prefs.voiceName = if (id == 200) "if_sara" else "im_nicola" }
        col.addView(vg)
        slider("Tono", 80, 150, (prefs.pitch * 100).toInt(), { "%.2f".format(it / 100f) }) { prefs.pitch = it / 100f }
        slider("Velocità", 60, 130, (prefs.speed * 100).toInt(), { "%.2f".format(it / 100f) }) { prefs.speed = it / 100f }
        button("Prova la voce") {
            if (voice == null) voice = Voice(this, prefs)
            voice?.speak("Ciao! Sono ${prefs.robotName}. Ti piace questa voce?")
        }
        button("Prova il server del NAS") { testServer(it) }

        section("Vita quotidiana")
        note("Città per il meteo (es. Milano):")
        edit(prefs.city, "Città") { prefs.city = it }
        note("Compleanno (gg/mm), per fare festa:")
        edit(prefs.birthday, "25/04") { prefs.birthday = it }
        switch("Balla da solo quando sente musica", prefs.autoDance) { prefs.autoDance = it }
        switch("Reagisce ai suoni (campanello, cane, applausi, risate…)", prefs.soundReactions) { prefs.soundReactions = it }
        note("Modo vigilanza su Telegram (facoltativo): crea un bot con @BotFather, incolla qui il token; per l'id della chat scrivi al tuo bot e usa @userinfobot.")
        edit(prefs.telegramToken, "Token del bot", password = true) { prefs.telegramToken = it }
        edit(prefs.telegramChat, "Id della chat") { prefs.telegramChat = it }

        section("Comportamento")
        switch("Sempre in ascolto della parola «${prefs.robotName}» (funziona senza internet)", prefs.wakeWordOn) { prefs.wakeWordOn = it }
        button("🎙️ Addestra la parola di attivazione (consigliato)") { startActivity(android.content.Intent(this, TrainWakeActivity::class.java)) }
        slider("Amplificazione microfono (parola di attivazione)", 10, 60, (prefs.micGain * 10).toInt(), { "×%.1f".format(it / 10f) }) { prefs.micGain = it / 10f }
        slider("Sensibilità al nome (1 bassa · 3 alta)", 1, 3, prefs.wakeSensitivity, { "$it" }) { prefs.wakeSensitivity = it }
        switch("Mostra in basso cosa sente e vede (per le prove)", prefs.showHeard) { prefs.showHeard = it }
        switch("Ascolto continuo (dopo aver risposto riascolta da solo)", prefs.continuousListening) { prefs.continuousListening = it }
        switch("Si accorge delle persone, le segue con lo sguardo e saluta chi arriva", prefs.faceWatch) { prefs.faceWatch = it }
        switch("Movimenti spontanei quando nessuno gli parla", prefs.idleMoves) { prefs.idleMoves = it }
        switch("Freno ostacoli davanti (spegnilo se si ferma senza motivo; i sensori anti-caduta restano attivi)", prefs.frontBrake) { prefs.frontBrake = it }
        switch("Inverti destra e sinistra", prefs.invertTurn) { prefs.invertTurn = it }
        slider("Velocità massima ruote", 10, 127, prefs.maxSpeed, { "$it" }) { prefs.maxSpeed = it }
        slider("Testa dritta (calibrazione)", 0, 255, prefs.headCenter, { "$it" }) { prefs.headCenter = it }
        section("Calibrazione movimenti")
        note("Servono per «vai avanti di 50 cm» e «gira di 90 gradi». Il modo più facile: dopo un movimento dì «Clooi, hai fatto 21 centimetri» (o «hai girato di 60 gradi») e si corregge da solo. Oppure scrivi qui i valori.")
        note("Centimetri al secondo (alla velocità ${prefs.calibSpeed}):")
        edit("%.1f".format(prefs.cmPerSec), "12.6") { v -> v.replace(',', '.').toFloatOrNull()?.takeIf { it > 0 }?.let { prefs.cmPerSec = it; prefs.calibSpeed = prefs.maxSpeed } }
        switch("Giri precisi col giroscopio del telefono (consigliato)", prefs.useGyro) { prefs.useGyro = it }
        note("Gradi al secondo quando gira (usato solo senza giroscopio):")
        edit("%.0f".format(prefs.degPerSec), "90") { v -> v.replace(',', '.').toFloatOrNull()?.takeIf { it > 0 }?.let { prefs.degPerSec = it } }
        button("🎯 Auto-calibrazione col foglio QR") { prefs.pendingCalibration = true; finish() }
        note("Lato del quadrato QR stampato (cm):")
        edit("%.1f".format(prefs.markerCm), "15") { v -> v.replace(',', '.').toFloatOrNull()?.takeIf { it > 2 }?.let { prefs.markerCm = it } }
        button("Prova: avanti 50 cm") { LooiBle.get(this).play(Gesture.FORWARD, null, 50.0, null) }
        button("Prova: gira a destra 90°") { LooiBle.get(this).play(Gesture.TURN_RIGHT, null, null, 90.0) }
        note("Calibrazione guidata e correzione dell'ultima misura: nel Telecomando qui sotto.")

        section("Mappe")
        button("🗺️ Mappe delle stanze") { startActivity(android.content.Intent(this, MapActivity::class.java)) }
        note("Nuova mappa, fase 1: prova se ARCore tiene la posizione a terra e se il laser dell'S25 Ultra si legge.")
        button("🧪 Prova mappa: ARCore + laser") { startActivity(android.content.Intent(this, ProvaMappaActivity::class.java)) }

        section("Registro per Claude")
        note("Se qualcosa va storto (mappa, movimenti), premi qui e incolla il testo nella chat con Claude: dice esattamente cosa ha fatto il robot.")
        button("📋 Copia il registro") {
            val cb = getSystemService(android.content.ClipboardManager::class.java)
            cb.setPrimaryClip(android.content.ClipData.newPlainText("Registro Clooi", Trace.dump().ifEmpty { "(vuoto)" }))
            (it as Button).text = "Copiato! Incollalo nella chat"
        }
        button("Svuota il registro") { Trace.clear(); (it as Button).text = "Registro svuotato" }

        section("Telecomando")
        button("🎮 Telecomando e prova sensori") {
            startActivity(android.content.Intent(this, RemoteActivity::class.java))
        }
        button("Rifai il collegamento Bluetooth da zero") {
            prefs.handshakeVariant = 0
            (it as Button).text = "Fatto: riavvia l'app"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        voice?.shutdown()
    }

    private fun openStore(pkg: String) {
        try {
            startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=$pkg")))
        } catch (_: Exception) {
            startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://play.google.com/store/apps/details?id=$pkg")))
        }
    }

    private fun testServer(v: View) {
        val b = v as Button
        val url = prefs.voiceUrl
        if (url.isBlank()) { b.text = "Prima inserisci l'indirizzo"; return }
        b.text = "Provo…"
        thread {
            val ok = try {
                val c = URL("$url/health").openConnection() as HttpURLConnection
                c.connectTimeout = 3000; c.readTimeout = 3000
                c.responseCode == 200
            } catch (_: Exception) { false }
            runOnUiThread { b.text = if (ok) "Server voce OK ✓" else "Il server non risponde ✗" }
        }
    }

    // ---- mattoncini UI ----
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun title(t: String) = col.addView(TextView(this).apply { text = t; textSize = 26f; setTextColor(accent); setPadding(0, 0, 0, dp(8)) })

    private fun section(t: String) = col.addView(TextView(this).apply { text = t; textSize = 17f; setTextColor(accent); setPadding(0, dp(22), 0, dp(4)) })

    private fun note(t: String) = col.addView(TextView(this).apply { text = t; textSize = 13f; setTextColor(Color.parseColor("#99FFFFFF")) })

    private fun edit(value: String, hint: String, password: Boolean = false, save: (String) -> Unit) {
        val e = EditText(this).apply {
            setText(value); this.hint = hint; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); isSingleLine = true
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setOnFocusChangeListener { _, has -> if (!has) save(text.toString()) }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { save(s.toString()) }
            })
        }
        col.addView(e, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun slider(label: String, min: Int, max: Int, value: Int, fmt: (Int) -> String, save: (Int) -> Unit) {
        val t = TextView(this).apply { setTextColor(Color.WHITE); setPadding(0, dp(10), 0, 0) }
        fun show(v: Int) { t.text = "$label: ${fmt(v)}" }
        show(value)
        val s = SeekBar(this).apply {
            this.min = min; this.max = max; progress = value.coerceIn(min, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { show(p); if (fromUser) save(p) }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        col.addView(t); col.addView(s)
    }

    private fun switch(label: String, value: Boolean, save: (Boolean) -> Unit) {
        @Suppress("UseSwitchCompatOrMaterialCode")
        val s = Switch(this).apply {
            text = label; setTextColor(Color.WHITE); isChecked = value; setPadding(0, dp(8), 0, dp(8))
            setOnCheckedChangeListener { _, c -> save(c) }
        }
        col.addView(s)
    }

    private fun button(label: String, onClick: (View) -> Unit) {
        val b = Button(this).apply { text = label; isAllCaps = false; gravity = Gravity.CENTER; setOnClickListener(onClick) }
        col.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
    }
}
