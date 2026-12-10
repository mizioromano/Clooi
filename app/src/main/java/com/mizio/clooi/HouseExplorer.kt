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
    private val FLOOR_PROMPT = """
        Foto dalla fotocamera posteriore di un robot alto 15 cm, inclinata verso il pavimento nella direzione in cui sta per muoversi:
        la parte bassa della foto è a ~10 cm dal robot, la parte alta a ~2 m. Rispondi SOLO con JSON: {"spazio_libero_cm":120}
        = distanza fino al primo ostacolo sul pavimento (mobile, muro, oggetto, gradino che sale); 250 se è libero.
        Un tappeto basso o il passaggio da tappeto a pavimento NON sono ostacoli.
    """.trimIndent()

    /** Spazio libero sul pavimento nella direzione di marcia (retromarcia), visto dall'IA nella foto posteriore. */
    private suspend fun floorFree(): Double? {
        val img = camFrame(true) ?: return null
        val raw = try { visionOne(img, FLOOR_PROMPT) } catch (_: Exception) { return null }
        val v = try { JSONObject(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1)).optDouble("spazio_libero_cm", Double.NaN) } catch (_: Exception) { Double.NaN }
        Trace.log("PAVIMENTO libero = ${if (v.isNaN()) "?" else v.toInt()} cm")
        return if (v.isNaN()) null else v
    }

    // viaggia in retromarcia: la posteriore guarda il pavimento dove va e l'IA dice quanto è libero
    private val nav = Navigator(robot, status, { floorFree() }).also { it.trustFree = true }

    /**
     * Quale fotocamera usare. Sul LOOI il telefono è inclinato all'indietro: se la testa non riesce a raddrizzarlo
     * la retrocamera guarda il pavimento (inutile), mentre la frontale guarda un po' in alto ma vede pareti,
     * porte, finestre e mobili. Si decide misurando l'inclinazione vera.
     */
    private var useRear = true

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
        val img = camFrame(false) ?: return null   // frontale: vede stipiti e architravi
        val raw = try { visionOne(img, DOOR_PROMPT) } catch (_: Exception) { return null }
        val j = try { JSONObject(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1)) } catch (_: Exception) { return null }
        return DoorView(j.optBoolean("visibile"), j.optBoolean("aperta", true),
            j.optDouble("x", 0.0).let { if (it.isNaN()) 0.0 else it.coerceIn(-1.0, 1.0) },
            j.optDouble("distanza_cm", 150.0).let { if (it.isNaN()) 150.0 else it.coerceIn(20.0, 800.0) })
    }


    /** Gira la faccia (frontale) verso [bearing]. */
    private suspend fun faceFront(bearing: Double) {
        val d = norm180(bearing - robot.heading)
        if (abs(d) > 3) { robot.turnDegrees(abs(d), right = d < 0); waitStill() }
    }

    /**
     * Passa la porta: la cerca con la frontale (che vede lo stipite), calcola dov'è, ci va in retromarcia
     * controllando il pavimento con la posteriore, ricontrolla; quando è vicino la attraversa e prosegue.
     */
    private suspend fun crossDoor(room: RoomMap, dx: Double, dy: Double): Boolean {
        var bearing = Math.toDegrees(atan2(dy - robot.poseY, dx - robot.poseX))
        var dist = hypot(dx - robot.poseX, dy - robot.poseY)
        var close = false
        val scanAngles = listOf(0.0, 30.0, -30.0, 60.0, -60.0)
        repeat(5) { attempt ->
            if (close) return@repeat
            // cerca la porta con la frontale, provando qualche angolo attorno a dove dovrebbe essere
            var v: DoorView? = null
            for (a in scanAngles) {
                faceFront(bearing + a)
                status("Cerco la porta…")
                v = lookDoor()
                Trace.log("PORTA (frontale) angolo=${(bearing + a).toInt()} vista=${v?.visible} aperta=${v?.open} x=${v?.x} dist=${v?.dist?.toInt()}")
                if (v?.visible == true) { bearing = robot.heading - v.x * Mapper.HALF_FOV; dist = v.dist; break }
            }
            if (v?.visible != true) { doorProblems += "non ho più visto la porta"; return false }
            if (!v.open) { doorProblems += "una porta era chiusa"; return false }
            if (dist < 90) { close = true; return@repeat }
            // ci va in retromarcia, fino a ~60 cm dalla porta
            val step = minOf(dist - 60, 150.0)
            val tx = robot.poseX + step * cos(Math.toRadians(bearing))
            val ty = robot.poseY + step * sin(Math.toRadians(bearing))
            status("Mi avvicino alla porta…")
            if (!nav.goTo(tx, ty, 10.0)) { doorProblems += "qualcosa mi bloccava prima della porta"; Trace.log("BLOCCATO prima della porta"); return false }
        }
        if (!close) { doorProblems += "non sono riuscito ad avvicinarmi alla porta"; return false }
        status("Passo la porta…")
        nav.face(bearing)
        var done = 0.0
        while (done < 120) {
            val f = nav.freeAhead()
            if (f != null && f < 30) break
            val moved = nav.advance(minOf(40.0, 125 - done))
            if (moved < 12) break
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

    // ================= Scansione a 4 fermate, con tutte e due le fotocamere =================
    // Sul LOOI il telefono è inclinato all'indietro di ~30°: la FRONTALE guarda in alto (pareti, porte, finestre,
    // mobili alti), la POSTERIORE guarda il pavimento nella direzione opposta (ostacoli bassi, soglie, base delle porte).
    // A ogni fermata scatta con entrambe: dopo 4 fermate da 90° ogni direzione è vista "in alto" e "in basso".

    private data class Shot(val camHeading: Double, val img: String, val low: Boolean)
    private class Scan(val shots: List<Shot>, val json: JSONObject?) {
        /** Spazio libero sul pavimento per direzione (dalle foto basse): direzione → cm. */
        val floor = ArrayList<Pair<Double, Double>>()
    }

    private fun scanPrompt(n: Int) = """
        Sei gli occhi di un piccolo robot alto 15 cm, appoggiato a terra, che fa la mappa della casa.
        Ti mando $n foto, ognuna preceduta da "Foto N" e dal tipo:
        - ALTA = fotocamera frontale inclinata verso l'alto: vede pareti, porte, finestre, mobili alti (il pavimento quasi non si vede).
        - BASSA = fotocamera posteriore inclinata verso il pavimento: la parte bassa della foto è a ~10 cm dal robot, la parte alta a ~2 m;
          vede ostacoli bassi, gambe dei mobili, soglie e la base delle porte.
        Rispondi SOLO con JSON:
        {"stanza":"cucina","foto":[{"n":1,"spazio_libero_cm":200,"oggetti":[{"nome":"tavolo","tipo":"mobile","x":-0.3,"distanza_cm":180}]}]}
        - spazio_libero_cm (solo per le foto BASSA): distanza dal robot al primo ostacolo sul pavimento (mobile, muro, oggetto, gradino); 250 se è libero fino in fondo.
        - oggetti: cose ben riconoscibili (al massimo 8 per foto), nomi brevi in italiano.
          tipo: mobile, porta, passaggio, finestra, elettrodomestico, altro.
          MOLTO IMPORTANTE: segnala ogni porta e ogni passaggio verso un'altra stanza (arco, corridoio, varco), anche se ne vedi solo una parte (lo stipite, l'architrave).
          Per le porte scrivi nel nome se è aperta o chiusa (es. "porta aperta").
          x: da -1 (bordo sinistro della foto) a 1 (bordo destro). distanza_cm: stima dal robot.
        - stanza: che tipo di stanza è (cucina, soggiorno, camera, bagno, corridoio, studio…).
    """.trimIndent()

    /** 4 fermate da 90°: a ogni fermata foto frontale (in alto) e posteriore (pavimento), poi una sola richiesta all'IA. */
    private suspend fun scan4(label: String): Scan {
        val shots = ArrayList<Shot>()
        for (k in 0 until 4) {
            status("$label: fermata ${k + 1}/4")
            Trace.log("SCANSIONE $label fermata ${k + 1}/4 heading=${robot.heading.toInt()}")
            delay(400)
            camFrame(false)?.let { shots += Shot(robot.heading, it, low = false) }
            camFrame(true)?.let { shots += Shot(robot.heading + 180.0, it, low = true) }
            robot.turnDegrees(90.0, right = false); waitStill()
        }
        status("$label: riconosco cosa vedo…")
        var err = ""
        val raw = try {
            visionMany(shots.mapIndexed { i, s -> "Foto ${i + 1} ${if (s.low) "BASSA" else "ALTA"}" to s.img }, scanPrompt(shots.size))
        } catch (e: Exception) { err = e.message ?: "errore"; "" }
        val j = try { JSONObject(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1)) } catch (_: Exception) { null }
        val sc = Scan(shots, j)
        val arr = j?.optJSONArray("foto")
        var nObj = 0; var nDoors = 0
        for (i in shots.indices) {
            val f = arr?.let { a -> (0 until a.length()).map { a.optJSONObject(it) }.firstOrNull { it?.optInt("n") == i + 1 } }
            f?.optJSONArray("oggetti")?.let { o -> nObj += o.length(); for (k in 0 until o.length()) o.optJSONObject(k)?.optString("tipo")?.let { if (it == "porta" || it == "passaggio") nDoors++ } }
            if (shots[i].low) {
                val v = f?.optDouble("spazio_libero_cm", Double.NaN) ?: Double.NaN
                sc.floor += shots[i].camHeading to (if (v.isNaN()) 150.0 else v)
            }
        }
        Trace.log("IA scansione: foto=${shots.size} risposta=${raw.length} caratteri oggetti=$nObj porte/passaggi=$nDoors stanza=${j?.optString("stanza")} pavimento=${sc.floor.joinToString { "${it.first.toInt()}°:${it.second.toInt()}" }}" + if (err.isNotEmpty()) " ERRORE: $err" else "")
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
                val measured = false
                obs += Localizer.Obs(o.optString("nome").trim().lowercase(), o.optString("tipo", "altro").lowercase(),
                    sc.shots[idx].camHeading - x * Mapper.HALF_FOV, d, measured)
            }
        }
        val solver = newLocalizer()
        return scanned.mapNotNull { solver.solve(obs, it) }.filter { it.score >= 3 }.maxByOrNull { it.score }
    }

    /** Si sposta verso il centro della stanza usando lo spazio libero nelle 4 direzioni (coppie opposte). */
    private suspend fun goToCenter(sc: Scan) {
        if (sc.floor.size < 4) return
        val f = sc.floor
        fun near(a: Double, b: Double) = abs(((a - b) % 360 + 540) % 360 - 180) < 30
        var tx = robot.poseX; var ty = robot.poseY
        for (i in 0 until 2) {
            val (h, d) = f[i]
            val opp = f.firstOrNull { near(it.first, h + 180) } ?: continue
            val a = ((minOf(d, 250.0) - minOf(opp.second, 250.0)) / 2).coerceIn(-120.0, 120.0)
            tx += a * cos(Math.toRadians(h)); ty += a * sin(Math.toRadians(h))
        }
        if (hypot(tx - robot.poseX, ty - robot.poseY) < 25) return
        status("Mi metto al centro della stanza…")
        Trace.log("CENTRO stanza: sposto di ${hypot(tx - robot.poseX, ty - robot.poseY).toInt()} cm")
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
        Trace.log("MAPPA CASA: frontale (in alto) + posteriore (pavimento), testa=$head inclinazione=${"%.2f".format(tilt)}")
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
            // ostacoli sul pavimento nelle 4 direzioni (dalle foto basse)
            sc.floor.forEach { (h, d) -> if (d < 240) { val r = Math.toRadians(h)
                m.obstacles += Station(robot.poseX + d * cos(r), robot.poseY + d * sin(r)) } }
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
