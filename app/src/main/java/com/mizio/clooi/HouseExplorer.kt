package com.mizio.clooi

import android.os.SystemClock
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Mappa tutta la casa, stanza per stanza, col metodo semplice:
 * 1. dal centro della stanza fa 4 foto girandosi di 90° (con la distanza misurata dal laser) e mappa oggetti e porte;
 * 2. va verso la prima porta non ancora usata, la attraversa e prosegue di un metro;
 * 3. fa 4 foto veloci per capire dov'è il centro della nuova stanza e ci va;
 * 4. se è una stanza già vista non la rifà, altrimenti rifà la scansione da 4 foto; e così via;
 * 5. se un ostacolo o una soglia lo bloccano prova ad aggirarli; se non ci riesce chiede aiuto e aspetta.
 */
class HouseExplorer(
    private val robot: LooiBle,
    private val store: MapStore,
    private val newMapper: () -> Mapper,
    private val newLocalizer: () -> Localizer,
    private val distanceAhead: suspend () -> Double?,
    private val camFrame: suspend (back: Boolean) -> String?,
    private val visionOne: suspend (img: String, prompt: String) -> String,
    private val status: (String) -> Unit,
    private val say: (String) -> Unit,
    /** Chiede aiuto a voce e aspetta che tu lo riposizioni. true = posso continuare, false = lascia perdere. */
    private val askHelp: suspend (String) -> Boolean = { false },
    /** 4 foto (retrocamera) in un'unica richiesta all'IA: risposta JSON. */
    private val visionMany: suspend (imgs: List<Pair<String, String>>, prompt: String) -> String = { _, _ -> "" },
    /** Chiede a voce "che stanza è?" e restituisce il nome detto (null se nessuno risponde). */
    private val askRoom: suspend (question: String) -> String? = { null }
) {
    private fun normRoom(s: String) = s.lowercase().trim()
        .replace(Regex("^(la|il|lo|l'|i|le|gli|una|un|uno|è|e|questa è|questo è|siamo in|sei in|sei nel|sei nella)\\s+"), "")
        .replace(Regex("[^a-zà-ù0-9 ]"), "").trim()

    /** Stanza già mappata con lo stesso nome (o simile: "camera" ~ "camera da letto"). */
    private fun sameRoom(name: String): RoomMap? {
        val n = normRoom(name)
        if (n.isEmpty()) return null
        return rooms.firstOrNull { val r = normRoom(it.name); r == n || r.startsWith(n) || n.startsWith(r) }
    }
    private val nav = Navigator(robot, status, distanceAhead)

    /**
     * Quale fotocamera usare. Sul LOOI il telefono è inclinato all'indietro: se la testa non riesce a raddrizzarlo
     * la retrocamera guarda il pavimento (inutile), mentre la frontale guarda un po' in alto ma vede pareti,
     * porte, finestre e mobili. Si decide misurando l'inclinazione vera.
     */
    private var useRear = true
    private suspend fun rearFrame(): String? = camFrame(useRear)
    private val camOffset get() = if (useRear) 180.0 else 0.0

    var rooms = ArrayList<RoomMap>(); private set
    var reason = ""; private set
    /** Resoconto delle porte (per spiegare cosa è successo). */
    var doorsFound = 0; private set
    var doorsCrossed = 0; private set
    val doorProblems = ArrayList<String>()

    private data class Crossing(val doorX: Double, val doorY: Double, val fromId: String, val toId: String)

    private fun norm180(a: Double): Double { var x = a % 360; if (x > 180) x -= 360; if (x < -180) x += 360; return x }

    private suspend fun waitStill() {
        delay(150)
        var t = 0
        while (robot.moving && t < 250) { delay(60); t++ }
        delay(300)
    }

    private val DOOR_PROMPT = """
        Sei gli occhi di un piccolo robot alto 15 cm che vuole passare da una porta o da un passaggio verso un'altra stanza.
        Guarda la foto e rispondi SOLO con JSON:
        {"visibile":true,"aperta":true,"x":0.1,"distanza_cm":150}
        visibile: c'è una porta o un passaggio verso un'altra stanza in questa foto?
        aperta: si può passare (porta aperta o varco libero a livello del pavimento)?
        x: posizione orizzontale del centro del varco da -1 (bordo sinistro) a 1 (bordo destro).
        distanza_cm: stima della distanza del varco.
    """.trimIndent()

    private data class DoorView(val visible: Boolean, val open: Boolean, val x: Double, val dist: Double)

    private suspend fun lookDoor(): DoorView? {
        val img = rearFrame() ?: return null
        val raw = try { visionOne(img, DOOR_PROMPT) } catch (_: Exception) { return null }
        val j = try { JSONObject(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1)) } catch (_: Exception) { return null }
        return DoorView(j.optBoolean("visibile"), j.optBoolean("aperta", true),
            j.optDouble("x", 0.0).let { if (it.isNaN()) 0.0 else it.coerceIn(-1.0, 1.0) },
            j.optDouble("distanza_cm", 150.0).let { if (it.isNaN()) 150.0 else it.coerceIn(20.0, 800.0) })
    }

    /**
     * Passa la porta guardandola: si gira verso dove la mappa dice che c'è, la cerca con la retrocamera
     * (se non la vede gira un po' a destra e sinistra), si allinea, si avvicina a tratti ricontrollando,
     * e quando è vicino la attraversa in retromarcia controllando lo spazio col laser.
     */
    private suspend fun crossDoor(room: RoomMap, dx: Double, dy: Double): Boolean {
        val bearing0 = Math.toDegrees(atan2(dy - robot.poseY, dx - robot.poseX))
        nav.face(bearing0)
        var close = false
        var misses = 0
        var scan = 0
        val scanAngles = listOf(25.0, -50.0, 75.0, -100.0)
        repeat(8) {
            if (close) return@repeat
            status("Cerco la porta…")
            val v = lookDoor()
            Trace.log("PORTA vista=${v?.visible} aperta=${v?.open} x=${v?.x} dist=${v?.dist?.toInt()}")
            if (v == null || !v.visible) {
                misses++
                if (scan >= scanAngles.size) { doorProblems += "non ho più visto una porta"; return false }
                val a = scanAngles[scan++]
                robot.turnDegrees(abs(a), right = a < 0); waitStill()
                return@repeat
            }
            if (!v.open) { doorProblems += "una porta era chiusa"; return false }
            // allinea la retrocamera al centro del varco
            val turn = v.x * Mapper.HALF_FOV
            if (abs(turn) > 4) { robot.turnDegrees(abs(turn), right = turn > 0); waitStill() }
            if (v.dist < 70) { close = true; return@repeat }
            status("Mi avvicino alla porta…")
            val free = nav.freeAhead()
            val step = minOf(v.dist - 50, 60.0, (free ?: 999.0) - 30)
            if (step < 10) { close = true; return@repeat }
            val moved = nav.advance(step)
            if (moved < step * 0.4) { Trace.log("BLOCCATO prima della porta: chiesti=${step.toInt()} fatti=${moved.toInt()}"); doorProblems += "qualcosa mi bloccava prima della porta"; return false }
        }
        if (!close) { doorProblems += "non sono riuscito ad avvicinarmi alla porta"; return false }
        status("Passo la porta…")
        var done = 0.0
        while (done < 120) {
            val f = nav.freeAhead()
            if (f != null && f < 35) break
            val moved = nav.advance(minOf(40.0, 125 - done))
            if (moved < 12) break // soglia o ostacolo
            done += moved
        }
        Trace.log("ATTRAVERSAMENTO fatti=${done.toInt()} cm")
        if (done <= 70) doorProblems += "non sono riuscito a superare la soglia (forse troppo alta)"
        return done > 70
    }

    /** Va da una stanza all'altra della casa seguendo le porte (percorso più breve tra stanze). */
    suspend fun travel(fromId: String, toId: String): Boolean {
        val all = store.all().associateBy { it.id }
        val prev = HashMap<String, Pair<String, Link>>()
        val q = ArrayDeque<String>().apply { add(fromId) }
        val seen = hashSetOf(fromId)
        while (q.isNotEmpty()) {
            val id = q.removeFirst()
            if (id == toId) break
            for (l in all[id]?.links ?: emptyList()) if (seen.add(l.toId)) { prev[l.toId] = id to l; q.add(l.toId) }
        }
        if (toId != fromId && !prev.containsKey(toId)) return false
        val steps = ArrayList<Pair<String, Link>>()
        var cur = toId
        while (cur != fromId) { val p = prev[cur] ?: return false; steps.add(0, p); cur = p.first }
        for ((roomId, link) in steps) {
            val room = all[roomId] ?: return false
            if (!crossDoor(room, link.x, link.y)) return false
            robot.localize(link.toId, robot.poseX, robot.poseY)
        }
        return true
    }

    // ================= Scansione a 4 foto =================

    private data class Shot(val camHeading: Double, val img: String, val af: Double?)
    private class Scan(val shots: List<Shot>, val json: JSONObject?) {
        /** Distanza libera in ognuna delle 4 direzioni (laser se c'è, altrimenti stima dell'IA). */
        val free = DoubleArray(shots.size)
    }

    private fun scanPrompt(n: Int) = """
        Sei gli occhi di un piccolo robot alto 15 cm, appoggiato a terra, che fa la mappa della casa (la fotocamera può guardare un po' verso l'alto).
        Ti mando $n foto prese girandosi di 90 gradi alla volta, ognuna preceduta da "Foto N". Rispondi SOLO con JSON:
        {"stanza":"cucina","foto":[{"n":1,"spazio_libero_cm":200,"oggetti":[{"nome":"tavolo","tipo":"mobile","x":-0.3,"distanza_cm":180}]}]}
        - spazio_libero_cm: distanza dal robot al muro o al mobile che ha dritto davanti, a livello del pavimento.
        - oggetti: cose ben riconoscibili (al massimo 8 per foto), nomi brevi in italiano.
          tipo: mobile, porta, passaggio, finestra, elettrodomestico, altro.
          MOLTO IMPORTANTE: segnala ogni porta e ogni passaggio verso un'altra stanza (arco, corridoio, varco).
          Per le porte scrivi nel nome se è aperta o chiusa (es. "porta aperta").
          x: da -1 (bordo sinistro della foto) a 1 (bordo destro). distanza_cm: stima dal robot.
        - stanza: che tipo di stanza è (cucina, soggiorno, camera, bagno, corridoio, studio…).
    """.trimIndent()

    /** Gira 4 volte di 90°, a ogni passo foto + distanza col laser, poi una sola richiesta all'IA. */
    private suspend fun scan4(label: String): Scan {
        val shots = ArrayList<Shot>()
        for (k in 0 until 4) {
            status("$label: foto ${k + 1}/4")
            Trace.log("SCANSIONE $label foto ${k + 1}/4 heading=${robot.heading.toInt()}")
            delay(400)
            val h = robot.heading + camOffset
            val img = rearFrame()
            val af = if (useRear) try { distanceAhead() } catch (_: Exception) { null } else null
            if (img != null) shots += Shot(h, img, af)
            robot.turnDegrees(90.0, right = false); waitStill()
        }
        status("$label: riconosco cosa vedo…")
        val raw = try { visionMany(shots.mapIndexed { i, s -> "Foto ${i + 1}" to s.img }, scanPrompt(shots.size)) } catch (_: Exception) { "" }
        val j = try { JSONObject(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1)) } catch (_: Exception) { null }
        val sc = Scan(shots, j)
        val arr = j?.optJSONArray("foto")
        for (i in shots.indices) {
            val f = arr?.let { a -> (0 until a.length()).map { a.optJSONObject(it) }.firstOrNull { it?.optInt("n") == i + 1 } }
            val vis = f?.optDouble("spazio_libero_cm", Double.NaN) ?: Double.NaN
            val af = shots[i].af?.takeIf { it in 15.0..700.0 }
            sc.free[i] = af ?: (if (vis.isNaN()) 150.0 else vis)
        }
        return sc
    }

    /** Oggetti della scansione con la posizione nella casa (dal punto attuale). */
    private fun objectsOf(sc: Scan, px: Double, py: Double, photoFiles: List<String?>): List<MapObject> {
        val out = ArrayList<MapObject>()
        val arr = sc.json?.optJSONArray("foto") ?: return out
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val idx = f.optInt("n", i + 1) - 1
            if (idx !in sc.shots.indices) continue
            val objs = f.optJSONArray("oggetti") ?: continue
            for (k in 0 until objs.length()) {
                val o = objs.optJSONObject(k) ?: continue
                val name = o.optString("nome").trim().lowercase()
                if (name.isEmpty()) continue
                val x = o.optDouble("x", 0.0).let { if (it.isNaN()) 0.0 else it.coerceIn(-1.0, 1.0) }
                var d = o.optDouble("distanza_cm", 150.0).let { if (it.isNaN()) 150.0 else it.coerceIn(20.0, 800.0) }
                if (abs(x) < 0.18) sc.shots[idx].af?.takeIf { it in 25.0..600.0 }?.let { d = it }
                val b = Math.toRadians(sc.shots[idx].camHeading - x * Mapper.HALF_FOV)
                out += MapObject(name, o.optString("tipo", "altro").lowercase(), px + d * cos(b), py + d * sin(b), photoFiles.getOrNull(idx))
            }
        }
        return out
    }

    /** È una stanza già scansionata? Confronta quello che vede con le mappe fatte. */
    private fun recognize(sc: Scan, scanned: List<RoomMap>): Localizer.Result? {
        val obs = ArrayList<Localizer.Obs>()
        val arr = sc.json?.optJSONArray("foto") ?: return null
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val idx = f.optInt("n", i + 1) - 1
            if (idx !in sc.shots.indices) continue
            val objs = f.optJSONArray("oggetti") ?: continue
            for (k in 0 until objs.length()) {
                val o = objs.optJSONObject(k) ?: continue
                val x = o.optDouble("x", 0.0).let { if (it.isNaN()) 0.0 else it.coerceIn(-1.0, 1.0) }
                var d = o.optDouble("distanza_cm", 150.0).let { if (it.isNaN()) 150.0 else it }
                val measured = abs(x) < 0.18 && sc.shots[idx].af?.let { it in 25.0..600.0 } == true
                if (measured) d = sc.shots[idx].af!!
                obs += Localizer.Obs(o.optString("nome").trim().lowercase(), o.optString("tipo", "altro").lowercase(),
                    sc.shots[idx].camHeading - x * Mapper.HALF_FOV, d, measured)
            }
        }
        val solver = newLocalizer()
        return scanned.mapNotNull { solver.solve(obs, it) }.filter { it.score >= 3 }.maxByOrNull { it.score }
    }

    /** Si sposta verso il centro della stanza usando le 4 distanze (davanti/dietro, destra/sinistra). */
    private suspend fun goToCenter(sc: Scan) {
        if (sc.shots.size < 4) return
        val d = sc.free
        val h0 = sc.shots[0].camHeading
        val a = ((d[0] - d[2]) / 2).coerceIn(-150.0, 150.0)   // lungo la direzione della foto 1
        val b = ((d[1] - d[3]) / 2).coerceIn(-150.0, 150.0)   // lungo la direzione della foto 2 (+90°)
        if (abs(a) < 25 && abs(b) < 25) return
        val r0 = Math.toRadians(h0); val r1 = Math.toRadians(h0 + 90)
        val tx = robot.poseX + a * cos(r0) + b * cos(r1)
        val ty = robot.poseY + a * sin(r0) + b * sin(r1)
        status("Mi metto al centro della stanza…")
        nav.goTo(tx, ty, 15.0)
    }

    /** Dopo aver passato la porta prosegue di un metro (fermandosi prima degli ostacoli). */
    private suspend fun oneMeterMore() {
        var done = 0.0
        while (done < 95) {
            val f = nav.freeAhead()
            if (f != null && f < 45) break
            val m = nav.advance(minOf(35.0, 100 - done))
            if (m < 8) break
            done += m
        }
    }

    // ================= Esplorazione =================

    private data class Pending(val roomId: String, val x: Double, val y: Double, val name: String)

    suspend fun run(maxRooms: Int = 8, maxMinutes: Int = 40): List<RoomMap> {
        val houseId = "casa-" + System.currentTimeMillis()
        val t0 = SystemClock.elapsedRealtime()
        val pending = ArrayList<Pending>()            // porte ancora da provare
        val usedDoors = ArrayList<Pair<Double, Double>>() // porte già attraversate o scartate
        robot.startHeading()
        robot.localize("tmp", 0.0, 0.0, resetHeading = false)
        val (head, tilt) = sweepHead(robot)
        // |inclinazione| < 0,3 ≈ entro 17°: la retrocamera vede davanti a sé; altrimenti guarda il pavimento
        useRear = abs(tilt) < 0.3 || tilt < 0
        nav.rearMode = useRear
        Trace.log("FOTOCAMERA per la mappa: ${if (useRear) "POSTERIORE (retromarcia)" else "FRONTALE (in avanti, la posteriore guarderebbe il pavimento)"} testa=$head inclinazione=${"%.2f".format(tilt)}")
        var photoN = 0

        /** Scansione completa da 4 foto al centro: crea la mappa della stanza. */
        suspend fun mapRoomHere(sc0: Scan?, given: String? = null): RoomMap {
            val sc = sc0 ?: scan4("Stanza ${rooms.size + 1}")
            val m = RoomMap("stanza-" + System.currentTimeMillis(), "Stanza", System.currentTimeMillis())
            m.houseId = houseId
            m.stations += Station(robot.poseX, robot.poseY)
            m.path += Station(robot.poseX, robot.poseY)
            val files = sc.shots.map { s ->
                val f = "p${photoN++}.jpg"
                try { store.photo(m.id, f).writeBytes(android.util.Base64.decode(s.img, android.util.Base64.NO_WRAP)) } catch (_: Exception) {}
                f as String?
            }
            objectsOf(sc, robot.poseX, robot.poseY, files).forEach { m.addObject(it) }
            // pareti/ostacoli nelle 4 direzioni
            sc.shots.forEachIndexed { i, s -> val r = Math.toRadians(s.camHeading)
                m.obstacles += Station(robot.poseX + sc.free[i] * cos(r), robot.poseY + sc.free[i] * sin(r)) }
            val type = sc.json?.optString("stanza")?.trim()?.lowercase().orEmpty()
            val base = (given?.takeIf { it.isNotBlank() } ?: type).replaceFirstChar { it.uppercase() }.ifEmpty { "Stanza" }
            var name = base; var n = 2
            while (rooms.any { it.name.equals(name, true) }) { name = "$base $n"; n++ }
            m.name = name
            rooms += m
            store.save(m)
            robot.localize(m.id, robot.poseX, robot.poseY)
            // porte e passaggi di questa stanza da provare (non quelle già usate)
            m.objects.filter { (it.type == "porta" || it.type == "passaggio") && !it.name.contains("chiusa") }
                .filter { d -> usedDoors.none { hypot(it.first - d.x, it.second - d.y) < 120 } }
                .forEach { pending += Pending(m.id, it.x, it.y, it.name) }
            say("Ho mappato ${m.name}.")
            return m
        }

        // 1) prima stanza: è già al centro; il nome lo chiede a te
        var current = mapRoomHere(null, askRoom("Che stanza è questa?")?.let { normRoom(it) })

        while (true) {
            if (SystemClock.elapsedRealtime() - t0 > maxMinutes * 60_000L) { reason = "tempo"; break }
            if ((robot.battery ?: 100) < 15) { reason = "batteria"; break }
            if (!robot.isReady) { reason = "scollegato"; break }
            if (rooms.size >= maxRooms) { reason = "finito"; break }

            // prossima porta: prima quelle della stanza in cui sono, la più vicina
            val next = pending.filter { it.roomId == current.id }.minByOrNull { hypot(it.x - robot.poseX, it.y - robot.poseY) }
                ?: pending.firstOrNull()
            if (next == null) { reason = "finito"; break }
            pending.remove(next)
            usedDoors += next.x to next.y
            doorsFound++

            // se la porta è in un'altra stanza già fatta, ci va passando dalle porte conosciute
            if (next.roomId != current.id) {
                if (!travel(current.id, next.roomId)) {
                    val where = rooms.firstOrNull { it.id == next.roomId }?.name ?: "quella stanza"
                    val helped = askHelp("Mi sono perso tornando indietro. Portami in $where.")
                    if (!helped) { reason = "aiuto"; break }
                    robot.localize(next.roomId, robot.poseX, robot.poseY)
                }
                current = rooms.firstOrNull { it.id == next.roomId } ?: current
                robot.localize(current.id, robot.poseX, robot.poseY)
            }

            say("Vado a vedere cosa c'è oltre ${next.name}.")
            var crossed = crossDoor(current, next.x, next.y)
            if (!crossed) {
                // ostacolo o soglia: chiede aiuto
                val ok = askHelp("Non riesco a passare ${next.name}: ${doorProblems.lastOrNull() ?: "qualcosa mi blocca"}. " +
                    "Mettimi di là, nella stanza nuova. Se invece vuoi che lasci perdere questa porta dimmi «salta».")
                if (!ok) continue
                crossed = true
                // mi hai spostato a mano: riparto da qui con la posizione stimata
                robot.localize(current.id, robot.poseX, robot.poseY)
            } else oneMeterMore()
            doorsCrossed++

            // 2) nuova stanza: te lo chiede ("che stanza è?"); se non rispondi prova a capirlo da solo
            val prev = current
            val answer = askRoom("Che stanza è questa?")?.let { normRoom(it) }?.takeIf { it.isNotEmpty() }
            val byName = answer?.let { sameRoom(it) }
            val quick = scan4(answer?.replaceFirstChar { it.uppercase() } ?: "Nuova stanza")
            val known = byName?.let { r -> recognize(quick, listOf(r)) ?: Localizer.Result(r, robot.poseX, robot.poseY, 0.0, 0, "") }
                ?: if (answer == null) recognize(quick, rooms) else null
            if (known != null) {
                // già mappata: non la rifà; se l'ha riconosciuta dalle foto corregge anche la posizione
                if (known.score > 0) {
                    robot.localize(known.map.id, known.x, known.y)
                    robot.setMapHeading(known.theta + robot.heading)
                } else robot.localize(known.map.id, robot.poseX, robot.poseY)
                current = known.map
                status("Questa la conosco già: ${current.name}")
                say("Ok, ${current.name} l'ho già fatta.")
            } else {
                goToCenter(quick)
                current = mapRoomHere(null, answer)
            }
            if (prev.links.none { it.toId == current.id }) { prev.links += Link(next.x, next.y, current.id); store.save(prev) }
            if (current.links.none { it.toId == prev.id }) { current.links += Link(next.x, next.y, prev.id); store.save(current) }
            // la porta da cui sono entrato non va riprovata da questa parte
            pending.removeAll { p -> p.roomId == current.id && hypot(p.x - next.x, p.y - next.y) < 150 }
        }
        robot.stop()
        robot.setHead(robot.headCenter)
        return rooms
    }
}
