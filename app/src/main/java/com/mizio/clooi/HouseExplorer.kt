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
 * Mappa tutta la casa da solo, passando per le porte aperte.
 * Mappa la stanza in cui si trova, cerca le porte non ancora attraversate, va alla più vicina, la passa
 * e mappa la stanza nuova; quando in una stanza non ci sono più porte nuove torna indietro dalla porta
 * da cui era entrato (esplorazione "in profondità"). Tutte le stanze hanno le stesse coordinate (della casa),
 * così poi sa andare da una stanza all'altra. Alla fine torna al punto di partenza.
 */
class HouseExplorer(
    private val robot: LooiBle,
    private val store: MapStore,
    private val newMapper: () -> Mapper,
    private val newLocalizer: () -> Localizer,
    private val distanceAhead: suspend () -> Double?,
    private val rearFrame: suspend () -> String?,
    private val visionOne: suspend (img: String, prompt: String) -> String,
    private val status: (String) -> Unit,
    private val say: (String) -> Unit
) {
    private val nav = Navigator(robot, status, distanceAhead)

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
            if (moved < step * 0.4) { doorProblems += "qualcosa mi bloccava prima della porta"; return false }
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

    suspend fun run(maxRooms: Int = 6, maxMinutes: Int = 25): List<RoomMap> {
        val houseId = "casa-" + System.currentTimeMillis()
        val t0 = SystemClock.elapsedRealtime()
        val crossings = ArrayList<Crossing>()
        val failedDoors = ArrayList<Pair<Double, Double>>()
        val stack = ArrayList<Crossing>() // porte da cui sono entrato (per tornare indietro)
        robot.startHeading()
        var current: RoomMap

        suspend fun mapHere(): RoomMap {
            status("Stanza ${rooms.size + 1}: la mappo…")
            val mapper = newMapper()
            val m = mapper.run(3, robot.poseX, robot.poseY, resetHeading = false)
            m.houseId = houseId
            m.name = mapper.guessedRoom.replaceFirstChar { it.uppercase() }.ifEmpty { "Stanza" }
            // nomi unici ("Camera", "Camera 2"…)
            val base = m.name
            var n = 2
            while (rooms.any { it.name.equals(m.name, true) }) { m.name = "$base $n"; n++ }
            rooms += m
            store.save(m)
            robot.localize(m.id, mapper.endX, mapper.endY)
            return m
        }

        // la prima stanza parte dalla posizione (0,0)
        robot.localize("tmp", 0.0, 0.0, resetHeading = false)
        current = mapHere()

        while (true) {
            if (SystemClock.elapsedRealtime() - t0 > maxMinutes * 60_000L) { reason = "tempo"; break }
            if ((robot.battery ?: 100) < 15) { reason = "batteria"; break }
            if (!robot.isReady) { reason = "scollegato"; break }
            if (robot.localizedMapId == null) { reason = "sollevato"; break }

            // porte di questa stanza non ancora passate (né fallite)
            fun known(x: Double, y: Double) = crossings.any { hypot(it.doorX - x, it.doorY - y) < 90 } ||
                failedDoors.any { hypot(it.first - x, it.second - y) < 60 }
            val doors = current.objects.filter { (it.type == "porta" || it.type == "passaggio") && !it.name.contains("chiusa") && !known(it.x, it.y) }
                .sortedBy { hypot(it.x - robot.poseX, it.y - robot.poseY) }

            if (doors.isNotEmpty() && rooms.size < maxRooms) {
                val d = doors.first()
                doorsFound++
                say("Vado a vedere cosa c'è oltre questa porta.")
                if (crossDoor(current, d.x, d.y)) {
                    doorsCrossed++
                    val prev = current
                    // è una stanza che conosco già? Mi oriento prima di mapparla (corregge anche gli errori accumulati)
                    status("Dove sono capitato?")
                    val loc = try { newLocalizer().run(houseId, keepHeading = true, minScore = 3) } catch (_: Exception) { null }
                    if (loc != null && loc.map.id == prev.id) {
                        // in realtà non è uscito dalla stanza: porta non valida
                        failedDoors += d.x to d.y
                        continue
                    }
                    current = if (loc != null) loc.map.also { status("Sono di nuovo in ${it.name}") } else mapHere()
                    val c = Crossing(d.x, d.y, prev.id, current.id)
                    crossings += c
                    if (loc == null) stack += c // torno indietro da qui solo se è una stanza nuova
                    if (prev.links.none { it.toId == current.id }) { prev.links += Link(d.x, d.y, current.id); store.save(prev) }
                    if (current.links.none { it.toId == prev.id }) { current.links += Link(d.x, d.y, prev.id); store.save(current) }
                } else {
                    failedDoors += d.x to d.y
                    // torna al centro della stanza per ripartire puliti
                    val (cx, cy) = store.center(current)
                    nav.goTo(cx, cy, 20.0)
                }
                continue
            }

            // niente porte nuove qui: torna indietro dalla porta da cui è entrato
            val back = stack.removeLastOrNull()
            if (back == null) { reason = "finito"; break }
            val prev = rooms.firstOrNull { it.id == back.fromId } ?: break
            status("Torno in ${prev.name}…")
            if (!crossDoor(current, back.doorX, back.doorY)) { reason = "bloccato"; break }
            current = prev
            robot.localize(current.id, robot.poseX, robot.poseY)
        }

        // torna al punto di partenza ripassando le porte all'indietro
        if (reason == "finito" || reason == "tempo") {
            status("Torno al punto di partenza…")
            while (stack.isNotEmpty()) {
                val back = stack.removeAt(stack.size - 1)
                val prev = rooms.firstOrNull { it.id == back.fromId } ?: break
                if (!crossDoor(current, back.doorX, back.doorY)) break
                current = prev
                robot.localize(current.id, robot.poseX, robot.poseY)
            }
            nav.goTo(0.0, 0.0, 15.0)
        }
        robot.stop()
        return rooms
    }
}
