package com.mizio.clooi

import android.util.Base64
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Usa la RETROCAMERA (più precisa) e quindi si muove in RETROMARCIA, così guarda sempre dove va;
 * la testa si inclina da sola finché la retrocamera guarda all'orizzonte (sensore di gravità).
 *
 * Mappa una stanza a "stazioni": in ogni stazione gira su sé stesso in 8 passi da 45° (misurati col giroscopio),
 * a ogni passo fa una foto e la fa analizzare (mobili, porte, finestre, spazio libero davanti).
 * Poi si sposta verso la direzione più libera e non ancora visitata, fermandosi prima degli ostacoli, e ripete.
 * Posizione: direzione dal giroscopio + distanza stimata dalla calibrazione (contachilometri).
 */
class Mapper(
    private val robot: LooiBle,
    private val store: MapStore,
    private val photo: suspend () -> String?,          // foto con la retrocamera
    private val distanceAhead: suspend () -> Double?,  // distanza al centro (messa a fuoco della retrocamera), cm
    private val vision: suspend (img: String, prompt: String) -> String,
    private val status: (String) -> Unit
) {
    companion object {
        /** Metà del campo visivo orizzontale della fotocamera frontale (gradi). */
        const val HALF_FOV = 35.0
        const val STEPS = 8

        val PROMPT = """
            Sei gli occhi di un piccolo robot alto 15 cm, appoggiato a terra o su un tavolo, (foto dalla sua fotocamera posteriore) che sta facendo la mappa di una stanza.
            La foto è esattamente quello che ha davanti. Rispondi SOLO con JSON, così:
            {"oggetti":[{"nome":"divano","tipo":"mobile","x":-0.4,"distanza_cm":150}],"spazio_libero_cm":80,"stanza":"soggiorno"}
            - tipo: uno tra mobile, porta, finestra, elettrodomestico, persona, animale, altro.
            - x: posizione orizzontale nella foto, da -1 (bordo sinistro) a 1 (bordo destro).
            - distanza_cm: stima della distanza dal robot.
            - spazio_libero_cm: quanta strada libera c'è dritto davanti al robot, a livello del suo corpo, prima di urtare qualcosa o cadere da un bordo. Se c'è un ostacolo vicino scrivi un numero piccolo.
            - stanza: che tipo di stanza sembra (o "" se non si capisce).
            Metti solo cose ben riconoscibili (al massimo 8), nomi brevi in italiano. Porte e finestre sono importanti.
        """.trimIndent()
    }

    /** Il tipo di stanza più votato dalle foto (per suggerire il nome). */
    var guessedRoom = ""
        private set

    private var manualHeading = 0.0
    private fun heading() = if (robot.hasGyro) robot.heading else manualHeading

    private suspend fun waitStill(timeoutMs: Long = 20_000) {
        delay(150)
        val start = System.currentTimeMillis()
        while (robot.moving && System.currentTimeMillis() - start < timeoutMs) delay(60)
        delay(350) // lascia fermare le ruote e la foto non viene mossa
    }

    private suspend fun turn(deg: Double, right: Boolean) {
        if (deg < 3) return
        if (robot.hasGyro) robot.turnDegrees(deg, right)
        else {
            robot.play(if (right) Gesture.TURN_RIGHT else Gesture.TURN_LEFT, null, null, deg)
            manualHeading += if (right) -deg else deg
        }
        waitStill()
    }

    /** Direzione in cui guarda la retrocamera (opposta alla faccia). */
    private fun camHeading() = heading() + 180.0

    /**
     * Inclina la testa finché la retrocamera è orizzontale (o appena verso l'alto).
     * Prova due posizioni per capire in che verso si muove, poi corregge.
     */
    private suspend fun levelRearCamera(): Int {
        val target = -0.03 // leggermente verso l'alto
        var h = robot.headCenter
        robot.setHead(h); delay(500)
        val z1 = robot.screenTilt
        val h2 = (h + 50).coerceAtMost(255)
        robot.setHead(h2); delay(500)
        val z2 = robot.screenTilt
        val slope = (z2 - z1) / (h2 - h).coerceAtLeast(1)
        if (abs(slope) < 1e-4) { robot.setHead(h2); return h2 }
        h = h2
        var z = z2
        repeat(6) {
            if (abs(z - target) < 0.03) return h
            h = (h - ((z - target) / slope)).toInt().coerceIn(0, 255)
            robot.setHead(h); delay(400)
            z = robot.screenTilt
        }
        return h
    }

    private fun norm180(a: Double): Double { var x = a % 360; if (x > 180) x -= 360; if (x < -180) x += 360; return x }

    suspend fun run(maxStations: Int = 3): RoomMap {
        val map = RoomMap("stanza-" + System.currentTimeMillis(), "Stanza", System.currentTimeMillis())
        val votes = HashMap<String, Int>()
        robot.stop()
        robot.startHeading()
        status("Inclino la testa per la retrocamera…")
        delay(300)
        levelRearCamera()
        manualHeading = 0.0
        var px = 0.0
        var py = 0.0
        map.path += Station(0.0, 0.0)
        var photoN = 0
        try {
            for (st in 0 until maxStations) {
                map.stations += Station(px, py)
                val free = DoubleArray(STEPS)
                val dirs = DoubleArray(STEPS)
                for (k in 0 until STEPS) {
                    status("Stanza: punto ${st + 1}, guardo ${k + 1}/$STEPS…")
                    delay(400)
                    val h = camHeading()
                    dirs[k] = h
                    val img = photo()
                    if (img != null) {
                        val file = "p${photoN++}.jpg"
                        try { store.photo(map.id, file).writeBytes(Base64.decode(img, Base64.NO_WRAP)) } catch (_: Exception) {}
                        val raw = try { vision(img, PROMPT) } catch (_: Exception) { "" }
                        val j = parse(raw)
                        val af = try { distanceAhead() } catch (_: Exception) { null }
                        if (j != null) {
                            free[k] = j.optDouble("spazio_libero_cm", 0.0).let { if (it.isNaN()) 0.0 else it }
                            // la messa a fuoco misura davvero la distanza al centro: se è più vicina, vince lei
                            if (af != null && af in 10.0..400.0) free[k] = kotlin.math.min(free[k], af - 10)
                            j.optString("stanza").trim().lowercase().takeIf { it.isNotEmpty() }?.let { votes[it] = (votes[it] ?: 0) + 1 }
                            val objs = j.optJSONArray("oggetti")
                            if (objs != null) for (i in 0 until objs.length()) {
                                val o = objs.optJSONObject(i) ?: continue
                                val name = o.optString("nome").trim().lowercase()
                                if (name.isEmpty()) continue
                                val xImg = o.optDouble("x", 0.0).let { if (it.isNaN()) 0.0 else it.coerceIn(-1.0, 1.0) }
                                val dist = o.optDouble("distanza_cm", 150.0).let { if (it.isNaN()) 150.0 else it.coerceIn(20.0, 800.0) }
                                val bearing = Math.toRadians(h - xImg * HALF_FOV)
                                map.addObject(MapObject(name, o.optString("tipo", "altro").lowercase(),
                                    px + dist * cos(bearing), py + dist * sin(bearing), file))
                            }
                            if (free[k] in 1.0..45.0) {
                                val b = Math.toRadians(h)
                                map.obstacles += Station(px + free[k] * cos(b), py + free[k] * sin(b))
                            }
                        }
                    }
                    turn(360.0 / STEPS, right = false)
                }
                if (st == maxStations - 1) break

                // Scegli dove andare: la direzione più libera che non riporta verso punti già visitati.
                var best = -1
                var bestScore = -1e9
                for (k in 0 until STEPS) {
                    val step = min(free[k] - 35, 120.0)
                    if (step < 40) continue
                    val b = Math.toRadians(dirs[k])
                    val tx = px + step * cos(b)
                    val ty = py + step * sin(b)
                    val tooClose = map.stations.any { hypot(it.x - tx, it.y - ty) < 70 }
                    val score = step - (if (tooClose) 1000 else 0) + map.stations.minOf { hypot(it.x - tx, it.y - ty) } * 0.3
                    if (score > bestScore) { bestScore = score; best = k }
                }
                if (best < 0 || bestScore < 0) break
                // gira in modo che la retrocamera punti verso la direzione scelta, poi va in retromarcia
                val diff = norm180(dirs[best] - camHeading())
                turn(abs(diff), right = diff < 0)
                val want = min(free[best] - 35, 120.0)
                status("Stanza: mi sposto di ${want.toInt()} cm in retromarcia…")
                var done = 0.0
                var blocked = false
                while (done < want - 5) {
                    // a tratti di 40 cm, controllando la distanza con la messa a fuoco
                    val ahead = try { distanceAhead() } catch (_: Exception) { null }
                    if (ahead != null && ahead < 45) { blocked = true; break }
                    val step = min(40.0, want - done)
                    val odo0 = robot.odometerCm
                    robot.play(Gesture.BACK, null, step, null)
                    waitStill(10_000)
                    val moved = (odo0 - robot.odometerCm).coerceAtLeast(0.0)
                    val b = Math.toRadians(camHeading())
                    px += moved * cos(b)
                    py += moved * sin(b)
                    map.path += Station(px, py)
                    done += moved
                    if (moved < step * 0.5) { blocked = true; break } // fermato dai sensori anti-caduta
                }
                if (blocked) {
                    val b = Math.toRadians(camHeading())
                    map.obstacles += Station(px + 30 * cos(b), py + 30 * sin(b))
                }
            }
        } finally {
            robot.stop()
            robot.stopHeading()
            robot.setHead(robot.headCenter)
        }
        guessedRoom = votes.maxByOrNull { it.value }?.key ?: ""
        return map
    }

    private fun parse(raw: String): JSONObject? {
        val s = raw.indexOf('{')
        val e = raw.lastIndexOf('}')
        if (s < 0 || e <= s) return null
        return try { JSONObject(raw.substring(s, e + 1)) } catch (_: Exception) { null }
    }
}
