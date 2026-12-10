package com.mizio.clooi

import android.graphics.BitmapFactory
import android.util.Base64
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.tan

/**
 * Auto-calibrazione col marker QR stampato e attaccato al muro.
 * Clooi lo guarda con la retrocamera: conoscendo la misura vera del quadrato calcola distanza e angolo.
 * Poi si muove di una quantità nota, lo riguarda e corregge da solo la calibrazione di distanze e giri.
 */
class Calibrator(
    private val robot: LooiBle,
    private val prefs: Prefs,
    private val frame: suspend () -> String?,
    private val focalPx: (Int) -> Double?,
    private val status: (String) -> Unit
) {
    private val scanner = BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())

    /** Distanza (cm) e angolo (gradi, positivo = a sinistra della retrocamera) del marker. */
    data class Seen(val dist: Double, val bearing: Double)

    private suspend fun lookOnce(): Seen? {
        val b64 = frame() ?: return null
        val bytes = Base64.decode(b64, Base64.NO_WRAP)
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val codes: List<Barcode> = suspendCancellableCoroutine { c ->
            scanner.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { c.resume(it) }
                .addOnFailureListener { c.resume(emptyList()) }
        }
        val code = codes.firstOrNull { (it.rawValue ?: "").startsWith("CLOOI") } ?: codes.firstOrNull() ?: return null
        val p = code.cornerPoints ?: return null
        if (p.size < 4) return null
        // lati verticali (meno deformati se il marker è visto un po' di sbieco)
        val left = hypot((p[0].x - p[3].x).toDouble(), (p[0].y - p[3].y).toDouble())
        val right = hypot((p[1].x - p[2].x).toDouble(), (p[1].y - p[2].y).toDouble())
        val sizePx = (left + right) / 2
        if (sizePx < 10) return null
        val f = focalPx(bmp.width) ?: (bmp.width / (2 * tan(Math.toRadians(35.0))))
        val cx = p.sumOf { it.x.toDouble() } / 4
        val dist = f * prefs.markerCm / sizePx
        val bearing = -Math.toDegrees(atan((cx - bmp.width / 2.0) / f))
        return Seen(dist, bearing)
    }

    /** Media di alcune letture (più precisa). */
    private suspend fun look(n: Int = 4): Seen? {
        val list = ArrayList<Seen>()
        repeat(n + 3) {
            if (list.size >= n) return@repeat
            lookOnce()?.let { list += it }
            delay(120)
        }
        if (list.isEmpty()) return null
        val ds = list.map { it.dist }.sorted()
        return Seen(ds[ds.size / 2], list.map { it.bearing }.average())
    }

    private suspend fun waitStill() {
        delay(150)
        var t = 0
        while (robot.moving && t < 200) { delay(60); t++ }
        delay(500)
    }

    private suspend fun turn(deg: Double, left: Boolean) {
        if (deg < 2) return
        robot.turnDegrees(deg, right = !left)
        waitStill()
    }

    /** Inclina la testa finché la retrocamera è orizzontale. */
    private suspend fun levelRearCamera() {
        val target = -0.03
        var h = robot.headCenter
        robot.setHead(h); delay(500)
        val z1 = robot.screenTilt
        val h2 = (h + 50).coerceAtMost(255)
        robot.setHead(h2); delay(500)
        val z2 = robot.screenTilt
        val slope = (z2 - z1) / (h2 - h).coerceAtLeast(1)
        if (abs(slope) < 1e-4) return
        h = h2
        var z = z2
        repeat(6) {
            if (abs(z - target) < 0.03) return
            h = (h - ((z - target) / slope)).toInt().coerceIn(0, 255)
            robot.setHead(h); delay(400)
            z = robot.screenTilt
        }
    }

    /** Restituisce il resoconto da dire ad alta voce. */
    suspend fun run(): String {
        robot.stop()
        robot.startHeading()
        try {
            status("Inclino la testa…")
            levelRearCamera()
            // 1) cerca il marker girando
            status("Cerco il foglio col codice…")
            var s = look(2)
            var turns = 0
            while (s == null && turns < 12) {
                turn(30.0, left = true); turns++
                s = look(2)
            }
            val found = s ?: return "Non trovo il foglio col codice. Mettilo ben illuminato, all'altezza della mia retrocamera, a uno o due metri da me."
            // 2) si mette dritto verso il marker (retrocamera puntata)
            turn(abs(found.bearing), left = found.bearing > 0)
            val centered = look() ?: return "Ho perso di vista il codice, riproviamo."
            val oldCm = prefs.cmPerSec
            // 3) distanza: due prove da 40 cm, una verso e una lontano dal marker
            val ratios = ArrayList<Double>()
            var cur: Seen = centered
            for (k in 0 until 2) {
                val towards = cur.dist > 90
                status("Prova distanza ${k + 1}/2…")
                val req = 40.0
                robot.play(if (towards) Gesture.BACK else Gesture.FORWARD, null, req, null)
                waitStill()
                val after = look() ?: break
                val real = abs(cur.dist - after.dist)
                if (real in 8.0..120.0) ratios += real / req
                // ricentra se si è storto
                if (abs(after.bearing) > 4) { turn(abs(after.bearing), left = after.bearing > 0); cur = look() ?: break } else cur = after
            }
            if (ratios.isNotEmpty()) prefs.cmPerSec = (prefs.cmPerSec * ratios.average()).toFloat().coerceIn(1f, 200f)
            // 4) giri: un giro completo a sinistra e uno a destra; il codice deve tornare esattamente al centro.
            //    Lo spostamento del codice dice di quanti gradi ha sbagliato su 360 (misura molto precisa).
            var turnMsg = ""
            if (robot.hasGyro) {
                val errs = ArrayList<Double>()
                for (left in listOf(true, false)) {
                    val b0 = look() ?: break
                    status("Prova giro completo ${if (left) "a sinistra" else "a destra"}…")
                    turn(360.0, left = left)
                    val b1 = look() ?: break
                    val gyroDeg = robot.lastTurnMeasured ?: break
                    // a sinistra: se gira meno del giusto il codice resta a sinistra (b positivo)
                    val real = if (left) 360.0 - (b1.bearing - b0.bearing) else 360.0 + (b1.bearing - b0.bearing)
                    if (real in 300.0..420.0) {
                        errs += real - 360.0
                        // il giroscopio ha misurato gyroDeg (in gradi "suoi") ma il giro vero era real
                        prefs.gyroScale = (prefs.gyroScale * (gyroDeg / real)).toFloat().coerceIn(0.5f, 2f)
                    }
                    // rimette il codice al centro prima della prova successiva
                    val b2 = look()
                    if (b2 != null && abs(b2.bearing) > 2) turn(abs(b2.bearing), left = b2.bearing > 0)
                }
                // verifica finale: 4 giri da 90°
                val v0 = look()
                if (v0 != null) {
                    repeat(4) { turn(90.0, left = true) }
                    val v1 = look()
                    if (v1 != null) {
                        val e = abs(v1.bearing - v0.bearing)
                        turnMsg = " Giri: errore iniziale ${errs.map { abs(it).toInt() }.maxOrNull() ?: 0} gradi su un giro completo, dopo la calibrazione ${e.toInt()} gradi dopo quattro quarti di giro."
                    }
                }
            }
            val cmMsg = if (ratios.isNotEmpty()) "Faccio ${"%.1f".format(prefs.cmPerSec)} centimetri al secondo (prima pensavo ${"%.1f".format(oldCm)})."
                        else "Non sono riuscito a misurare le distanze."
            return "Calibrazione finita! $cmMsg$turnMsg"
        } finally {
            robot.stop()
            robot.stopHeading()
            robot.setHead(robot.headCenter)
        }
    }
}
