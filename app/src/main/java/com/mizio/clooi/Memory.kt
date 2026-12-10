package com.mizio.clooi

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Una persona che Clooi conosce (con la foto del viso per riconoscerla). */
data class Person(val name: String, val photo: String)

/**
 * La memoria di Clooi: fatti che gli dici ("ricordati che…"), persone che conosce, cose successe.
 * Salvata sul telefono, resta anche dopo gli aggiornamenti; entra in ogni ragionamento dell'IA.
 */
class Memory(ctx: Context) {
    private val dir = File(ctx.filesDir, "memoria").apply { mkdirs() }
    private val file = File(dir, "memoria.json")

    private val facts = ArrayList<Pair<Long, String>>()
    private val events = ArrayList<Pair<Long, String>>()
    val people = ArrayList<Person>()
    /** Liste (spesa, cose da fare…): nome → elementi. */
    val lists = LinkedHashMap<String, MutableList<String>>()

    init { load() }

    private fun load() {
        try {
            val j = JSONObject(file.readText())
            j.optJSONArray("facts")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { facts += it.getLong("t") to it.getString("x") } }
            j.optJSONArray("events")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { events += it.getLong("t") to it.getString("x") } }
            j.optJSONObject("lists")?.let { o -> o.keys().forEach { k -> val a = o.getJSONArray(k); lists[k] = MutableList(a.length()) { a.getString(it) } } }
            j.optJSONArray("people")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { people += Person(it.getString("name"), it.getString("photo")) } }
        } catch (_: Exception) {}
    }

    private fun save() {
        fun arr(l: List<Pair<Long, String>>) = JSONArray().apply { l.forEach { put(JSONObject().put("t", it.first).put("x", it.second)) } }
        val j = JSONObject().put("facts", arr(facts)).put("events", arr(events))
            .put("people", JSONArray().apply { people.forEach { put(JSONObject().put("name", it.name).put("photo", it.photo)) } })
            .put("lists", JSONObject().apply { lists.forEach { (k, v) -> put(k, JSONArray(v)) } })
        file.writeText(j.toString(1))
    }

    fun remember(text: String) {
        val t = text.trim().trimEnd('.')
        if (t.isEmpty() || facts.any { it.second.equals(t, true) }) return
        facts += System.currentTimeMillis() to t
        while (facts.size > 200) facts.removeAt(0)
        save()
    }

    /** Toglie i ricordi che contengono queste parole. Restituisce quanti ne ha tolti. */
    fun forget(words: String): Int {
        val w = words.lowercase().split(Regex("\\s+")).filter { it.length > 2 }
        if (w.isEmpty()) return 0
        val before = facts.size
        facts.removeAll { f -> w.all { f.second.lowercase().contains(it) } }
        save()
        return before - facts.size
    }

    /** Annota una cosa successa (es. "ha visto Mizio"), per sapere cosa è successo oggi. */
    fun event(text: String) {
        events += System.currentTimeMillis() to text
        while (events.size > 100) events.removeAt(0)
        save()
    }

    fun addPerson(name: String, photoB64: String) {
        val clean = name.trim().replaceFirstChar { it.uppercase() }
        val f = "viso-${clean.lowercase().replace(Regex("[^a-z0-9]"), "_")}-${System.currentTimeMillis()}.jpg"
        File(dir, f).writeBytes(android.util.Base64.decode(photoB64, android.util.Base64.NO_WRAP))
        people.removeAll { it.name.equals(clean, true) }
        people += Person(clean, f)
        save()
    }

    fun personPhotoB64(p: Person): String? = try {
        android.util.Base64.encodeToString(File(dir, p.photo).readBytes(), android.util.Base64.NO_WRAP)
    } catch (_: Exception) { null }

    val factCount get() = facts.size

    fun addToList(list: String, item: String) {
        val l = lists.getOrPut(list.lowercase().trim()) { mutableListOf() }
        if (l.none { it.equals(item.trim(), true) }) l += item.trim()
        save()
    }

    fun removeFromList(list: String, item: String): Boolean {
        val l = lists[list.lowercase().trim()] ?: return false
        val ok = l.removeAll { it.equals(item.trim(), true) || it.lowercase().contains(item.lowercase().trim()) }
        save(); return ok
    }

    fun clearList(list: String) { lists.remove(list.lowercase().trim()); save() }

    /** Testo per l'IA: cosa ricorda. */
    fun summary(): String {
        val sb = StringBuilder()
        if (people.isNotEmpty()) sb.append("Persone che conosci: ${people.joinToString(", ") { it.name }}. ")
        lists.filter { it.value.isNotEmpty() }.forEach { (k, v) -> sb.append("Lista $k: ${v.joinToString(", ")}. ") }
        if (facts.isNotEmpty()) sb.append("Cose che ti hanno chiesto di ricordare: " + facts.takeLast(30).joinToString("; ") { it.second } + ". ")
        val fmt = SimpleDateFormat("HH:mm", Locale.ITALIAN)
        val today = events.filter { System.currentTimeMillis() - it.first < 12 * 3600_000L }.takeLast(10)
        if (today.isNotEmpty()) sb.append("Cose successe di recente: " + today.joinToString("; ") { "${fmt.format(Date(it.first))} ${it.second}" } + ".")
        return sb.toString().trim()
    }

    /** Elenco leggibile per quando gli chiedi "cosa ti ricordi?". */
    fun spoken(): String {
        if (facts.isEmpty() && people.isEmpty()) return "Non mi hai ancora chiesto di ricordare niente."
        val p = if (people.isNotEmpty()) "Conosco ${people.joinToString(" e ") { it.name }}. " else ""
        val f = if (facts.isNotEmpty()) "Mi ricordo che " + facts.takeLast(6).joinToString(", che ") { it.second } + "." else ""
        return (p + f).trim()
    }
}
