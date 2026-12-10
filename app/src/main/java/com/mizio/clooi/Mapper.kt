package com.mizio.clooi

import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Mappa una stanza a "stazioni" usando la RETROCAMERA e muovendosi in RETROMARCIA (così guarda dove va).
 * La testa si inclina da sola finché la retrocamera guarda all'orizzonte (sensore di gravità).
 *
 * In ogni stazione gira su sé stesso IN CONTINUO, lentamente; dal video prende un fotogramma ogni 30°
 * (con la direzione letta dal giroscopio in quell'istante) e li manda TUTTI INSIEME in una sola richiesta
 * all'IA (mobili, porte, finestre, spazio libero). Poi va verso la direzione più libera non ancora visitata,
 * a tratti, controllando la distanza con la messa a fuoco, e ripete.
 */
class Mapper(
    private val robot: LooiBle,
    private val store: MapStore,
    private val frame: suspend () -> String?,             // fotogramma dal video della retrocamera
    private val distanceAhead: suspend () -> Double?,     // distanza al centro (messa a fuoco), cm
    private val vision: suspend (imgs: List<Pair<String, String>>, prompt: String) -> String,
    private val status: (String) -> Unit
) {
    companion object {
        /** Metà del campo visivo orizzontale della retrocamera principale (gradi). */
        const val HALF_FOV = 35.0
        const val FRAMES = 12                 // un fotogramma ogni 30°
        const val SPIN_SPEED = 35.0           // gradi al secondo durante il giro panoramico
        const val MAP_HEAD = 255              // posizione della testa durante la mappa (fissa)

        fun prompt(n: Int) = """
            Sei gli occhi di un piccolo robot alto 15 cm che sta facendo la mappa di una stanza.
            Ti mando $n fotogrammi presi dalla sua fotocamera mentre girava su sé stesso: ognuno è preceduto da "Foto N".
            Rispondi SOLO con JSON, così:
            {"stanza":"soggiorno","foto":[{"n":1,"spazio_libero_cm":80,"oggetti":[{"nome":"divano","tipo":"mobile","x":-0.4,"distanza_cm":150}]}]}
            Per ogni foto:
            - spazio_libero_cm: quanta strada libera c'è dritto davanti (a livello del pavimento, per un robot alto 15 cm) prima di urtare qualcosa o cadere da un bordo.
            - oggetti: solo cose ben riconoscibili (al massimo 6 per foto), nomi brevi in italiano.
              tipo: mobile, porta, finestra, elettrodomestico, persona, animale, altro. Porte e finestre sono importanti.
              x: posizione orizzontale nella foto da -1 (bordo sinistro) a 1 (bordo destro). distanza_cm: stima dal robot.
            Se lo stesso oggetto compare in più foto, mettilo in ognuna con la sua x.
            stanza: che tipo di stanza sembra ("" se non si capisce).
        """.trimIndent()
    }

    var guessedRoom = ""
        private set
    /** Dove si trova alla fine della mappatura (cm nella mappa). */
    var endX = 0.0; private set
    var endY = 0.0; private set

    private var manualHeading = 0.0
    private fun heading() = if (robot.hasGyro) robot.heading else manualHeading
    /** Direzione in cui guarda la retrocamera (opposta alla faccia). */
    private fun camHeading() = heading() + 180.0

    private suspend fun waitStill(timeoutMs: Long = 20_000) {
        delay(150)
        val start = SystemClock.elapsedRealtime()
        while (robot.moving && SystemClock.elapsedRealtime() - start < timeoutMs) delay(60)
        delay(300)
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

    private fun norm180(a: Double): Double { var x = a % 360; if (x > 180) x -= 360; if (x < -180) x += 360; return x }

    /** Inclina la testa finché la retrocamera è orizzontale (o appena verso l'alto). */
    private suspend fun levelRearCamera(): Int {
        val target = -0.03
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

    /** Fotogramma raccolto in un giro: direzione della camera + immagine. */
    private data class Shot(val camHeading: Double, val img: String)

    /**
     * Giro panoramico continuo: gira piano senza fermarsi e cattura un fotogramma ogni 30°.
     * La velocità di rotazione si regola da sola col giroscopio.
     */
    /** Abbassa la testa in avanti (retrocamera) e aspetta che sia ferma: due comandi per sicurezza. */
    private suspend fun lowerHead() {
        robot.setHead(MAP_HEAD); delay(600)
        robot.setHead(MAP_HEAD); delay(900)
        Trace.log("MAPPA: testa abbassata ($MAP_HEAD) prima della scansione")
    }

    private suspend fun panorama(): List<Shot> {
        lowerHead()
        val shots = ArrayList<Shot>()
        if (!robot.hasGyro) {
            for (k in 0 until FRAMES) {
                delay(300)
                frame()?.let { shots += Shot(camHeading(), it) }
                turn(360.0 / FRAMES, right = false)
            }
            return shots
        }
        frame() // "sveglia" la camera
        val start = robot.heading
        var power = 34.0
        var lastH = robot.heading
        var lastT = SystemClock.elapsedRealtime()
        var next = 0
        val t0 = lastT
        while (true) {
            val turned = abs(robot.heading - start)
            if (next < FRAMES && turned >= next * (360.0 / FRAMES)) {
                status("Giro panoramico: ${next + 1}/$FRAMES")
                val h = camHeading()
                frame()?.let { shots += Shot(h, it) }
                next++
            }
            if (turned >= 355.0 || SystemClock.elapsedRealtime() - t0 > 60_000) break
            // regola la potenza per girare a circa SPIN_SPEED gradi al secondo
            val now = SystemClock.elapsedRealtime()
            if (now - lastT >= 250) {
                val rate = abs(robot.heading - lastH) / ((now - lastT) / 1000.0)
                power = (power + (SPIN_SPEED - rate) * 0.15).coerceIn(22.0, 70.0)
                lastH = robot.heading; lastT = now
            }
            robot.move(0, power.toInt(), 0.5, raw = true)
            delay(40)
        }
        robot.stop()
        waitStill()
        return shots
    }

    /**
     * [startX]/[startY]: dove si trova all'inizio (per la mappa di tutta la casa, coordinate comuni);
     * [resetHeading]: false per continuare la direzione del giroscopio della stanza precedente.
     */
    suspend fun run(maxStations: Int = 1, startX: Double = 0.0, startY: Double = 0.0, resetHeading: Boolean = true): RoomMap {
        val map = RoomMap("stanza-" + System.currentTimeMillis(), "Stanza", System.currentTimeMillis())
        val votes = HashMap<String, Int>()
        robot.stop()
        if (resetHeading) robot.startHeading()
        // testa sempre nella stessa posizione per tutte le scansioni (la più in avanti: retrocamera meno verso il pavimento)
        lowerHead()
        Trace.log("MAPPA: testa fissa a $MAP_HEAD, punto di partenza (${startX.toInt()}, ${startY.toInt()})")
        if (resetHeading) manualHeading = 0.0
        var px = startX
        var py = startY
        map.path += Station(px, py)
        var photoN = 0
        try {
            for (st in 0 until maxStations) {
                map.stations += Station(px, py)
                status("Punto ${st + 1}: giro panoramico…")
                val shots = panorama()
                if (shots.isEmpty()) break
                val files = shots.map { s ->
                    val f = "p${photoN++}.jpg"
                    try { store.photo(map.id, f).writeBytes(Base64.decode(s.img, Base64.NO_WRAP)) } catch (_: Exception) {}
                    f
                }
                status("Punto ${st + 1}: riconosco mobili, porte e finestre…")
                var err = ""
                val raw = try { vision(shots.mapIndexed { i, s -> "Foto ${i + 1}" to s.img }, prompt(shots.size)) } catch (e: Exception) { err = e.message ?: "errore"; "" }
                val j = parse(raw)
                Trace.log("MAPPA punto ${st + 1}: foto=${shots.size} risposta=${raw.length} car. stanza=${j?.optString("stanza")}" + if (err.isNotEmpty()) " ERRORE: $err" else "")
                val free = DoubleArray(shots.size)
                if (j != null) {
                    j.optString("stanza").trim().lowercase().takeIf { it.isNotEmpty() }?.let { votes[it] = (votes[it] ?: 0) + 1 }
                    val arr = j.optJSONArray("foto")
                    if (arr != null) for (i in 0 until arr.length()) {
                        val f = arr.optJSONObject(i) ?: continue
                        val idx = f.optInt("n", i + 1) - 1
                        if (idx !in shots.indices) continue
                        val h = shots[idx].camHeading
                        free[idx] = f.optDouble("spazio_libero_cm", 0.0).let { if (it.isNaN()) 0.0 else it }
                        val objs = f.optJSONArray("oggetti")
                        if (objs != null) for (o2 in 0 until objs.length()) {
                            val o = objs.optJSONObject(o2) ?: continue
                            val name = o.optString("nome").trim().lowercase()
                            if (name.isEmpty()) continue
                            val xImg = o.optDouble("x", 0.0).let { if (it.isNaN()) 0.0 else it.coerceIn(-1.0, 1.0) }
                            val dist = o.optDouble("distanza_cm", 150.0).let { if (it.isNaN()) 150.0 else it.coerceIn(20.0, 800.0) }
                            val bearing = Math.toRadians(h - xImg * HALF_FOV)
                            map.addObject(MapObject(name, o.optString("tipo", "altro").lowercase(),
                                px + dist * cos(bearing), py + dist * sin(bearing), files[idx]))
                        }
                        if (free[idx] in 1.0..45.0) {
                            val b = Math.toRadians(h)
                            map.obstacles += Station(px + free[idx] * cos(b), py + free[idx] * sin(b))
                        }
                    }
                }
                if (st == maxStations - 1) break

                // Dove andare: la direzione più libera che non riporta verso punti già visitati.
                var best = -1
                var bestScore = -1e9
                for (k in shots.indices) {
                    val step = min(free[k] - 35, 120.0)
                    if (step < 40) continue
                    val b = Math.toRadians(shots[k].camHeading)
                    val tx = px + step * cos(b)
                    val ty = py + step * sin(b)
                    val tooClose = map.stations.any { hypot(it.x - tx, it.y - ty) < 70 }
                    val score = step - (if (tooClose) 1000 else 0) + map.stations.minOf { hypot(it.x - tx, it.y - ty) } * 0.3
                    if (score > bestScore) { bestScore = score; best = k }
                }
                if (best < 0 || bestScore < 0) break

                // gira in modo che la retrocamera punti verso la direzione scelta, poi va in retromarcia
                val diff = norm180(shots[best].camHeading - camHeading())
                turn(abs(diff), right = diff < 0)
                val want = min(free[best] - 35, 120.0)
                status("Mi sposto di ${want.toInt()} cm in retromarcia…")
                var done = 0.0
                var blocked = false
                while (done < want - 5) {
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
                    if (moved < step * 0.5) { blocked = true; break }
                }
                if (blocked) {
                    val b = Math.toRadians(camHeading())
                    map.obstacles += Station(px + 30 * cos(b), py + 30 * sin(b))
                }
            }
            endX = px; endY = py
        } finally {
            robot.stop()
            // la testa resta abbassata: la rimette dritta chi ha chiesto la mappa, alla fine di tutto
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
