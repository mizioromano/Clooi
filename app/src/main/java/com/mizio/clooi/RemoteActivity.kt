package com.mizio.clooi

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Telecomando di prova: joystick per le ruote, cursore per la testa
 * e lettura in diretta di sensori e comandi inviati, per capire se i movimenti rispondono bene.
 */
class RemoteActivity : ComponentActivity() {

    private lateinit var robot: LooiBle
    private lateinit var prefs: Prefs
    private lateinit var info: TextView
    private val main = Handler(Looper.getMainLooper())
    private val accent = Color.parseColor("#5FF5E0")

    private var jx = 0f
    private var jy = 0f
    private var lastEvent = "—"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        robot = LooiBle.get(this)
        robot.stop()
        // accende i sensori del telefono per leggere l'inclinazione in diretta
        if (robot.localizedMapId == null) robot.startHeading()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // --- sinistra: joystick ruote
        val joy = JoystickView(this)
        joy.onMove = { x, y -> jx = x; jy = y; drive() }
        root.addView(joy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.2f))

        // --- centro: diagnostica
        info = TextView(this).apply {
            setTextColor(accent); typeface = Typeface.MONOSPACE; textSize = 12f
            setPadding(dp(12), 0, dp(12), 0)
        }
        val mid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        mid.addView(TextView(this).apply { text = "Telecomando Clooi"; setTextColor(accent); textSize = 18f })
        mid.addView(info, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(btn("STOP") { robot.stop() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(btn("Freno: ${onOff(prefs.frontBrake)}") { prefs.frontBrake = !prefs.frontBrake; (it as Button).text = "Freno: ${onOff(prefs.frontBrake)}" },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(btn("Inverti dx/sx: ${onOff(prefs.invertTurn)}") { prefs.invertTurn = !prefs.invertTurn; (it as Button).text = "Inverti dx/sx: ${onOff(prefs.invertTurn)}" },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
        mid.addView(row)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(btn("Avanti 2 s") { robot.play(Gesture.FORWARD, 2.0) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(btn("Sx 1 s") { robot.play(Gesture.TURN_LEFT, 1.0) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(btn("Dx 1 s") { robot.play(Gesture.TURN_RIGHT, 1.0) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(btn("Balla") { robot.play(Gesture.DANCE) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        mid.addView(row2)
        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row3.addView(btn("📏 Calibra distanza") { calibrateDistance() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row3.addView(btn("🧭 Calibra rotazione") { calibrateTurn() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        mid.addView(row3)
        mid.addView(btn("✏️ Correggi l'ultima distanza/rotazione") {
            when {
                robot.lastCmRequest != null -> askNumber("Correggi distanza", "Avevi chiesto ${robot.lastCmRequest!!.toInt()} cm. Quanti ne ha fatti davvero?") { robot.correctDistance(it) }
                robot.lastDegRequest != null -> askNumber("Correggi rotazione", "Avevi chiesto ${robot.lastDegRequest!!.toInt()}°. Di quanti gradi ha girato davvero?") { robot.correctTurn(it) }
                else -> (it as Button).text = "Prima fagli fare un movimento con distanza o angolo"
            }
        })
        mid.addView(btn("Turbo sperimentale FF02: ${onOff(prefs.turbo)}") { prefs.turbo = !prefs.turbo; (it as Button).text = "Turbo sperimentale FF02: ${onOff(prefs.turbo)}" })
        val midScroll = android.widget.ScrollView(this).apply { addView(mid) }
        root.addView(midScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.6f))

        // --- destra: testa e velocità
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val headLabel = TextView(this).apply { setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        fun showHead(v: Int) { headLabel.text = "Testa: $v\n(0 su · 255 giù)" }
        showHead(prefs.headCenter)
        right.addView(headLabel)
        right.addView(SeekBar(this).apply {
            max = 255; progress = prefs.headCenter
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) { robot.setHead(p); showHead(p) } }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val presets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (v in listOf(0, 135, 255)) presets.addView(btn("Testa $v") { robot.setHead(v); Trace.log("TELECOMANDO testa=$v"); showHead(v) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        right.addView(presets)
        right.addView(btn("Usa come «testa dritta»") {
            // salva la posizione attuale del cursore come centro
            val v = headLabel.text.toString().substringAfter("Testa: ").substringBefore("\n").toIntOrNull()
            if (v != null) { prefs.headCenter = v; (it as Button).text = "Salvata: $v" }
        })
        val speedLabel = TextView(this).apply { setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, dp(20), 0, 0) }
        fun showSpeed(v: Int) { speedLabel.text = "Velocità max: $v" }
        showSpeed(prefs.maxSpeed)
        right.addView(speedLabel)
        right.addView(SeekBar(this).apply {
            min = 10; max = 127; progress = prefs.maxSpeed
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) { prefs.maxSpeed = p; showSpeed(p) } }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        setContentView(root)
        main.post(refresher)
        main.post(holder)
    }

    override fun onPause() {
        super.onPause()
        jx = 0f; jy = 0f
        robot.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        robot.stop()
        if (robot.localizedMapId == null) robot.stopHeading()
    }

    /** Converte la posizione del joystick in velocità e sterzo. */
    private fun drive() {
        val cap = prefs.maxSpeed
        val speed = (-jy * cap).roundToInt()
        val turn = (-jx * cap).roundToInt()   // joystick a destra = gira a destra
        if (abs(speed) < 4 && abs(turn) < 4) robot.move(0, 0, 0.05) else robot.move(speed, turn, 0.4)
    }

    /** Finché tieni il joystick, rinnova il comando (il robot si ferma da solo se non riceve più niente). */
    private val holder = object : Runnable {
        override fun run() {
            if (jx != 0f || jy != 0f) drive()
            main.postDelayed(this, 100)
        }
    }

    private val refresher = object : Runnable {
        override fun run() {
            val c = robot.cliffValues
            val front = robot.frontMm?.let { "$it mm" } ?: "nessun dato"
            info.text = buildString {
                appendLine("Collegamento : ${robot.link}")
                appendLine("Batteria     : ${robot.battery?.let { "$it%" } ?: "?"}${if (robot.charging) " (in carica)" else ""}")
                appendLine()
                appendLine("Joystick     : x=${"%.2f".format(jx)} y=${"%.2f".format(jy)}")
                appendLine("Comando      : velocità ${robot.currentSpeed}  sterzo ${robot.currentTurn}")
                appendLine("Ultimo invio : ${robot.lastWheel}")
                appendLine("Invii ok     : ${robot.wheelWrites}   occupato: ${robot.wheelBusy}   errori: ${robot.wheelErrors}")
                appendLine()
                appendLine("Anti-caduta  : ${c.joinToString(" ")}  (1 = c'è il piano)")
                appendLine("Sollevato    : ${if (robot.isLifted) "SÌ" else "no"}")
                appendLine("Ostacolo dav.: $front${if (robot.frontBlockedNow) "  → BLOCCA L'AVANTI" else ""}")
                appendLine("Ultimo sens. : ${robot.lastSensor}")
                appendLine("Giroscopio   : ${if (robot.hasGyro) "attivo" else "spento"} · ultimo giro misurato ${robot.lastTurnMeasured?.let { "%.0f°".format(it) } ?: "—"} · scivola ${"%.0f".format(prefs.turnOvershoot)}°")
                appendLine("Inclinazione : ${"%.2f".format(robot.screenTilt)}  (0 = telefono dritto, + = schermo verso l'alto)")
                appendLine("Calibrazione : ${"%.0f".format(prefs.cmPerSec)} cm/s a vel. ${prefs.calibSpeed} · ${"%.0f".format(prefs.degPerSec)}°/s")
            }
            main.postDelayed(this, 200)
        }
    }

    /** Va avanti 2 s alla velocità massima, poi chiede quanti cm ha fatto. */
    private fun calibrateDistance() {
        robot.play(Gesture.FORWARD, 2.0)
        main.postDelayed({
            askNumber("Calibra distanza", "Misura quanti centimetri ha percorso in avanti e scrivili qui:") { cm ->
                prefs.cmPerSec = (cm / 2.0).toFloat()
                prefs.calibSpeed = prefs.maxSpeed
            }
        }, 2300)
    }

    /** Gira a destra per 2 s, poi chiede di quanti gradi ha girato. */
    private fun calibrateTurn() {
        robot.play(Gesture.TURN_RIGHT, 2.0)
        main.postDelayed({
            askNumber("Calibra rotazione", "Di quanti gradi ha girato? (90 = un quarto, 180 = mezzo giro, 360 = giro completo)") { deg ->
                prefs.degPerSec = (deg / 2.0).toFloat()
            }
        }, 2300)
    }

    private fun askNumber(title: String, msg: String, save: (Double) -> Unit) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(title).setMessage(msg).setView(input)
            .setPositiveButton("Salva") { _, _ ->
                input.text.toString().replace(',', '.').toDoubleOrNull()?.takeIf { it > 0 }?.let(save)
            }
            .setNegativeButton("Annulla", null)
            .show()
    }

    private fun onOff(b: Boolean) = if (b) "ON" else "OFF"
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun btn(label: String, onClick: (android.view.View) -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 12f; setOnClickListener(onClick)
    }
}
