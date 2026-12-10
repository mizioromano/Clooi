package com.mizio.clooi

import android.os.SystemClock
import kotlinx.coroutines.delay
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
    private val status: (String) -> Unit,
    private val say: (String) -> Unit
) {
    private val nav = Navigator(robot, status, distanceAhead)

    var rooms = ArrayList<RoomMap>(); private set
    var reason = ""; private set

    private data class Crossing(val doorX: Double, val doorY: Double, val fromId: String, val toId: String)

    private fun norm180(a: Double): Double { var x = a % 360; if (x > 180) x -= 360; if (x < -180) x += 360; return x }

    private suspend fun waitStill() {
        delay(150)
        var t = 0
        while (robot.moving && t < 250) { delay(60); t++ }
        delay(300)
    }

    /**
     * Passa la porta: si mette 40 cm prima, punta la retrocamera attraverso la porta, controlla col laser
     * che sia aperta (spazio libero), poi la attraversa in retromarcia a tratti.
     */
    private suspend fun crossDoor(room: RoomMap, dx: Double, dy: Double): Boolean {
        val (cx, cy) = store.center(room)
        var ang = Math.toDegrees(atan2(dy - cy, dx - cx))
        if (hypot(dx - cx, dy - cy) < 30) ang = Math.toDegrees(atan2(dy - robot.poseY, dx - robot.poseX))
        val bx = dx - 40 * cos(Math.toRadians(ang))
        val by = dy - 40 * sin(Math.toRadians(ang))
        status("Vado verso la porta…")
        if (!nav.goTo(bx, by, 12.0)) return false
        nav.face(ang)
        val free = nav.freeAhead()
        if (free != null && free < 90) { status("La porta sembra chiusa o c'è qualcosa davanti"); return false }
        status("Passo la porta…")
        var done = 0.0
        while (done < 110) {
            val f = nav.freeAhead()
            if (f != null && f < 45) break
            val moved = nav.advance(minOf(40.0, 115 - done))
            if (moved < 15) break // soglia o ostacolo
            done += moved
        }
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
            val doors = current.objects.filter { it.type == "porta" && !known(it.x, it.y) }
                .sortedBy { hypot(it.x - robot.poseX, it.y - robot.poseY) }

            if (doors.isNotEmpty() && rooms.size < maxRooms) {
                val d = doors.first()
                say("Vado a vedere cosa c'è oltre questa porta.")
                if (crossDoor(current, d.x, d.y)) {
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
