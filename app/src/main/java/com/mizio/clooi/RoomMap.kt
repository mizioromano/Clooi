package com.mizio.clooi

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.hypot

/** Una cosa riconosciuta nella stanza. Coordinate in cm dal punto di partenza (x avanti, y a sinistra). */
data class MapObject(
    var name: String,
    val type: String,          // mobile, porta, finestra, elettrodomestico, persona, animale, altro
    var x: Double,
    var y: Double,
    val photo: String?,        // nome del file foto in cui è stata vista
    var seen: Int = 1
)

/** Collegamento tra stanze attraverso una porta (coordinate della casa). */
data class Link(val x: Double, val y: Double, val toId: String)

/** Un punto in cui il robot si è fermato a guardarsi intorno. */
data class Station(val x: Double, val y: Double)

data class RoomMap(
    val id: String,
    var name: String,
    val created: Long,
    val stations: MutableList<Station> = mutableListOf(),
    val path: MutableList<Station> = mutableListOf(),
    val objects: MutableList<MapObject> = mutableListOf(),
    /** Direzioni con poco spazio libero: punti dove ha visto un ostacolo vicino. */
    val obstacles: MutableList<Station> = mutableListOf(),
    /** Se fa parte di una mappa di tutta la casa: id comune (coordinate condivise tra le stanze). */
    var houseId: String? = null,
    /** Porte attraversate: punto della porta e stanza a cui porta. */
    val links: MutableList<Link> = mutableListOf()
) {
    /** Aggiunge un oggetto, unendolo a uno uguale già visto vicino (media delle posizioni). */
    fun addObject(o: MapObject) {
        val same = objects.firstOrNull {
            (it.name.equals(o.name, true) || (it.type == o.type && o.type in setOf("porta", "finestra"))) &&
                hypot(it.x - o.x, it.y - o.y) < 90
        }
        if (same != null) {
            same.x = (same.x * same.seen + o.x) / (same.seen + 1)
            same.y = (same.y * same.seen + o.y) / (same.seen + 1)
            same.seen++
        } else objects += o
    }

    /** Descrizione breve per l'IA ("in cucina ci sono: finestra, tavolo…"). */
    fun summary(): String {
        val things = objects.sortedByDescending { it.seen }.take(15).joinToString(", ") { it.name }
        return "$name: $things"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("created", created)
        .put("stations", JSONArray().apply { stations.forEach { put(JSONArray().put(it.x).put(it.y)) } })
        .put("path", JSONArray().apply { path.forEach { put(JSONArray().put(it.x).put(it.y)) } })
        .put("obstacles", JSONArray().apply { obstacles.forEach { put(JSONArray().put(it.x).put(it.y)) } })
        .put("houseId", houseId ?: "")
        .put("links", JSONArray().apply { links.forEach { put(JSONObject().put("x", it.x).put("y", it.y).put("to", it.toId)) } })
        .put("objects", JSONArray().apply {
            objects.forEach {
                put(JSONObject().put("name", it.name).put("type", it.type).put("x", it.x).put("y", it.y)
                    .put("photo", it.photo ?: "").put("seen", it.seen))
            }
        })

    companion object {
        private fun points(a: JSONArray?): MutableList<Station> {
            val out = mutableListOf<Station>()
            if (a != null) for (i in 0 until a.length()) a.optJSONArray(i)?.let { out += Station(it.optDouble(0), it.optDouble(1)) }
            return out
        }

        fun fromJson(j: JSONObject): RoomMap {
            val m = RoomMap(j.getString("id"), j.optString("name", "Stanza"), j.optLong("created"),
                points(j.optJSONArray("stations")), points(j.optJSONArray("path")), mutableListOf(), points(j.optJSONArray("obstacles")))
            m.houseId = j.optString("houseId").ifEmpty { null }
            j.optJSONArray("links")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { m.links += Link(it.getDouble("x"), it.getDouble("y"), it.getString("to")) } }
            val objs = j.optJSONArray("objects") ?: JSONArray()
            for (i in 0 until objs.length()) {
                val o = objs.getJSONObject(i)
                m.objects += MapObject(o.optString("name"), o.optString("type", "altro"), o.optDouble("x"), o.optDouble("y"),
                    o.optString("photo").ifEmpty { null }, o.optInt("seen", 1))
            }
            return m
        }
    }
}

/** Salva le mappe nella memoria dell'app (restano anche dopo gli aggiornamenti). */
class MapStore(ctx: Context) {
    private val dir = File(ctx.filesDir, "mappe").apply { mkdirs() }

    fun folder(id: String) = File(dir, id).apply { mkdirs() }

    fun save(m: RoomMap) {
        File(folder(m.id), "mappa.json").writeText(m.toJson().toString(1))
    }

    fun all(): List<RoomMap> = (dir.listFiles() ?: emptyArray())
        .mapNotNull { f -> File(f, "mappa.json").takeIf { it.exists() } }
        .mapNotNull { try { RoomMap.fromJson(JSONObject(it.readText())) } catch (_: Exception) { null } }
        .sortedByDescending { it.created }

    fun delete(id: String) { File(dir, id).deleteRecursively() }

    fun photo(id: String, name: String) = File(folder(id), name)

    /** Centro approssimativo di una stanza (media dei punti di osservazione). */
    fun center(m: RoomMap): Pair<Double, Double> =
        if (m.stations.isEmpty()) 0.0 to 0.0 else m.stations.map { it.x }.average() to m.stations.map { it.y }.average()

    /** Riassunto di tutte le stanze per l'IA. */
    fun summary(): String {
        val maps = all()
        if (maps.isEmpty()) return ""
        return "Stanze che hai mappato: " + maps.take(8).joinToString("; ") { it.summary() } + "."
    }
}
