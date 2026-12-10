package com.mizio.clooi

import kotlinx.coroutines.delay
import org.json.JSONObject
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Prova tutta l'escursione della testa e restituisce (posizione testa, inclinazione) più vicina all'orizzontale.
 * inclinazione 0 = telefono dritto (le fotocamere guardano in orizzontale); >0 = schermo rivolto in su
 * (retrocamera verso il pavimento, frontale verso il soffitto).
 */
suspend fun sweepHead(robot: LooiBle): Pair<Int, Double> {
    var best = robot.headCenter to 9.0
    val seen = ArrayList<String>()
    for (h in listOf(0, 64, 128, 192, 255)) {
        robot.setHead(h); delay(900)
        val z = robot.screenTilt
        seen += "$h→${"%.2f".format(z)}"
        if (abs(z) < abs(best.second)) best = h to z
    }
    Trace.log("TESTA escursione: ${seen.joinToString("  ")} → migliore ${best.first} (${"%.2f".format(best.second)})")
    robot.setHead(best.first); delay(600)
    return best
}

/** Inclina la testa finché la retrocamera è orizzontale (o appena verso l'alto), col sensore di gravità. */
suspend fun levelRearCamera(robot: LooiBle) {
    val target = -0.03
    var h = robot.headCenter
    robot.setHead(h); delay(500)
    val z1 = robot.screenTilt
    val h2 = (h + 50).coerceAtMost(255)
    robot.setHead(h2); delay(500)
    val z2 = robot.screenTilt
    val slope = (z2 - z1) / (h2 - h).coerceAtLeast(1)
    Trace.log("TESTA livello: testa ${robot.headCenter}→inclinazione ${"%.2f".format(z1)}, $h2→${"%.2f".format(z2)}")
    if (abs(slope) < 1e-4) { Trace.log("TESTA: il sensore non vede differenze, uso $h2"); return }
    h = h2
    var z = z2
    var bestH = if (abs(z1 - target) < abs(z2 - target)) robot.headCenter else h2
    var bestZ = minOf(abs(z1 - target), abs(z2 - target))
    repeat(6) {
        if (abs(z - target) < 0.03) { Trace.log("TESTA ok: $h (inclinazione ${"%.2f".format(z)})"); return }
        h = (h - ((z - target) / slope)).toInt().coerceIn(0, 255)
        robot.setHead(h); delay(400)
        z = robot.screenTilt
        if (abs(z - target) < bestZ) { bestZ = abs(z - target); bestH = h }
    }
    robot.setHead(bestH)
    Trace.log("TESTA migliore: $bestH (errore ${"%.2f".format(bestZ)})")
}

/**
 * Capisce da solo dove si trova in una stanza già mappata, senza bisogno di riposizionarlo:
 * si guarda intorno con la retrocamera (8 direzioni), misura la distanza al centro di ogni foto con la
 * messa a fuoco (laser), fa riconoscere le cose all'IA usando i nomi della mappa, poi cerca la posizione
 * e l'orientamento che fanno combaciare meglio ciò che vede con la mappa (votazione su una griglia).
 */
class Localizer(
    private val robot: LooiBle,
    private val store: MapStore,
    private val camFrame: suspend (back: Boolean) -> String?,
    private val distanceAhead: suspend () -> Double?,
    private val vision: suspend (imgs: List<Pair<String, String>>, prompt: String) -> String,
    private val status: (String) -> Unit
) {
    data class Obs(val name: String, val type: String, val bearing: Double, val dist: Double, val measured: Boolean)
    data class Result(val map: RoomMap, val x: Double, val y: Double, val theta: Double, val score: Int, val nearest: String)

    private suspend fun waitStill() {
        delay(150)
        var t = 0
        while (robot.moving && t < 200) { delay(60); t++ }
        delay(350)
    }

    private var useRear = true
    private suspend fun frame() = camFrame(useRear)

    /** Si guarda intorno e restituisce le osservazioni (direzioni nel sistema del giroscopio attuale). */
    private suspend fun look(names: List<String>): List<Obs> {
        val shots = ArrayList<Triple<Double, String, Double?>>()
        for (k in 0 until 8) {
            status("Mi guardo intorno ${k + 1}/8…")
            delay(250)
            val camH = robot.heading + if (useRear) 180.0 else 0.0
            val img = frame()
            val af = if (useRear) try { distanceAhead() } catch (_: Exception) { null } else null
            if (img != null) shots += Triple(camH, img, af)
            robot.turnDegrees(45.0, right = false)
            waitStill()
        }
        if (shots.isEmpty()) return emptyList()
        status("Riconosco cosa vedo…")
        val prompt = """
            Sei gli occhi di un piccolo robot alto 15 cm che cerca di capire dove si trova in una stanza che conosce già.
            Ti mando ${shots.size} foto prese girando su sé stesso, ognuna preceduta da "Foto N".
            Cose che il robot ha già visto in casa (se riconosci una di queste USA ESATTAMENTE questo nome): ${names.joinToString(", ")}.
            Rispondi SOLO con JSON: {"foto":[{"n":1,"oggetti":[{"nome":"divano","tipo":"mobile","x":-0.4,"distanza_cm":150}]}]}
            tipo: mobile, porta, finestra, elettrodomestico, altro. x: da -1 (bordo sinistro) a 1 (bordo destro). distanza_cm: stima.
            Metti solo cose ben riconoscibili e che non si spostano (niente persone o animali), al massimo 6 per foto.
        """.trimIndent()
        val raw = try { vision(shots.mapIndexed { i, s -> "Foto ${i + 1}" to s.second }, prompt) } catch (_: Exception) { "" }
        val j = try { JSONObject(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1)) } catch (_: Exception) { return emptyList() }
        val out = ArrayList<Obs>()
        val arr = j.optJSONArray("foto") ?: return emptyList()
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val idx = f.optInt("n", i + 1) - 1
            if (idx !in shots.indices) continue
            val (camH, _, af) = shots[idx]
            val objs = f.optJSONArray("oggetti") ?: continue
            for (k in 0 until objs.length()) {
                val o = objs.optJSONObject(k) ?: continue
                val name = o.optString("nome").trim().lowercase()
                if (name.isEmpty()) continue
                val x = o.optDouble("x", 0.0).let { if (it.isNaN()) 0.0 else it.coerceIn(-1.0, 1.0) }
                var d = o.optDouble("distanza_cm", 150.0).let { if (it.isNaN()) 150.0 else it.coerceIn(20.0, 800.0) }
                // al centro della foto la distanza vera la dà la messa a fuoco (laser)
                val measured = abs(x) < 0.18 && af != null && af in 25.0..600.0
                if (measured) d = af!!
                out += Obs(name, o.optString("tipo", "altro").lowercase(), camH - x * Mapper.HALF_FOV, d, measured)
            }
        }
        return out
    }

    private fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("[^a-z ]"), "").trim()

    private fun same(o: Obs, m: MapObject): Boolean {
        val a = norm(o.name); val b = norm(m.name)
        if (a == b || a.contains(b) || b.contains(a)) return true
        return o.type == m.type && o.type in setOf("porta", "finestra")
    }

    /** Cerca la posa (x, y, theta) che fa combaciare il maggior numero di osservazioni con la mappa. */
    fun solve(obs: List<Obs>, map: RoomMap): Result? {
        if (obs.size < 2 || map.objects.isEmpty()) return null
        val cand = obs.map { o -> map.objects.filter { same(o, it) } }
        if (cand.count { it.isNotEmpty() } < 2) return null
        val cell = 30.0
        var bestScore = 0.0
        var best: Triple<Double, Double, Double>? = null
        var bestDistinct = 0
        fun evaluate(theta: Double) {
            // per ogni cella: osservazioni distinte che la indicano e somma delle posizioni
            val votes = HashMap<Long, Pair<MutableSet<Int>, DoubleArray>>()
            for ((i, o) in obs.withIndex()) {
                val cs = cand[i]
                if (cs.isEmpty()) continue
                val b = Math.toRadians(theta + o.bearing)
                for (m in cs) {
                    val px = m.x - o.dist * cos(b)
                    val py = m.y - o.dist * sin(b)
                    // vota anche le celle vicine (le distanze sono stimate)
                    for (dx in -1..1) for (dy in -1..1) {
                        val key = ((floor(px / cell).toLong() + dx) shl 32) xor ((floor(py / cell).toLong() + dy) and 0xffffffffL)
                        val v = votes.getOrPut(key) { mutableSetOf<Int>() to DoubleArray(3) }
                        if (v.first.add(i)) {
                            val w = (if (o.measured) 2.0 else 1.0) / cs.size * (if (dx == 0 && dy == 0) 1.0 else 0.5)
                            v.second[0] += px * w; v.second[1] += py * w; v.second[2] += w
                        }
                    }
                }
            }
            for ((_, v) in votes) {
                val score = v.second[2]
                if (score > bestScore) {
                    bestScore = score
                    bestDistinct = v.first.size
                    best = Triple(v.second[0] / v.second[2], v.second[1] / v.second[2], theta)
                }
            }
        }
        var t = 0.0
        while (t < 360.0) { evaluate(t); t += 4.0 }
        val coarse = best ?: return null
        var f = coarse.third - 4
        while (f <= coarse.third + 4) { evaluate(f); f += 1.0 }
        val (x, y, theta) = best ?: return null
        if (bestDistinct < 2) return null
        val nearest = map.objects.minByOrNull { hypot(it.x - x, it.y - y) }?.name ?: ""
        return Result(map, x, y, ((theta % 360) + 360) % 360, bestDistinct, nearest)
    }

    /** Si orienta in tutte le stanze mappate e sceglie quella che combacia meglio. */
    /**
     * [houseId]: cerca solo tra le stanze di questa casa. [keepHeading]: non azzera il giroscopio
     * (se non si ritrova, la posizione stimata resta quella di prima).
     */
    suspend fun run(houseId: String? = null, keepHeading: Boolean = false, minScore: Int = 2): Result? {
        val maps = store.all().filter { houseId == null || it.houseId == houseId }
        if (maps.isEmpty()) return null
        val names = maps.flatMap { m -> m.objects.map { it.name } }.distinct().take(60)
        robot.stop()
        if (!keepHeading) robot.startHeading()
        status("Inclino la testa…")
        val (_, tilt) = sweepHead(robot)
        useRear = abs(tilt) < 0.3 || tilt < 0
        Trace.log("ORIENTAMENTO con fotocamera ${if (useRear) "posteriore" else "frontale"}")
        val obs = try { look(names) } finally { robot.stop(); robot.setHead(robot.headCenter) }
        val res = maps.mapNotNull { solve(obs, it) }.filter { it.score >= minScore }.maxByOrNull { it.score }
            ?: run { if (!keepHeading) robot.stopHeading(); return null }
        // da qui sa dove si trova: direzione nella mappa = theta + direzione del giroscopio
        robot.localize(res.map.id, res.x, res.y)
        robot.setMapHeading(res.theta + robot.heading)
        return res
    }
}
