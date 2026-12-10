package com.mizio.clooi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cervello "sveglio": Claude via API Anthropic.
 * Claude può muovere il robot, cambiare faccia e guardare con la fotocamera tramite i tool.
 */
class ClaudeBrain(private val prefs: Prefs) {

    /** Solo testi (domanda/risposta), per avere un po' di memoria della conversazione. */
    private val history = ArrayList<JSONObject>()

    fun forget() = history.clear()

    private fun tools(): JSONArray = JSONArray()
        .put(JSONObject()
            .put("name", "fai_gesto")
            .put("description", "Muove il corpo del robot: ruote e testa. Usalo quando ti chiedono di muoverti o per esprimerti col corpo. mappa_casa = esplora e mappa da solo tutta la casa passando per le porte aperte. mappa_stanza = fa la mappa della stanza con foto (porte, finestre, mobili) e alla fine chiede il nome. balla_a_tempo = ascolta la musica col microfono e balla a ritmo finché dura. giro_e_guarda = gira per la stanza fotografando e alla fine elenca le cose riconosciute (dillo brevemente e lascia fare).")
            .put("input_schema", JSONObject().put("type", "object")
                .put("properties", JSONObject().put("gesto", JSONObject().put("type", "string")
                    .put("enum", JSONArray(Gesture.keys)))
                    .put("centimetri", JSONObject().put("type", "number").put("description", "Distanza per avanti/indietro, se richiesta."))
                    .put("gradi", JSONObject().put("type", "number").put("description", "Angolo per gira_a_destra, gira_a_sinistra, giro_completo, se richiesto."))
                    .put("secondi", JSONObject().put("type", "number")
                        .put("description", "Durata per avanti, indietro, gira_a_sinistra, gira_a_destra, giro_completo (max 60) ed esplora (max 600). Ometti per la durata normale.")))
                .put("required", JSONArray().put("gesto"))))
        .put(JSONObject()
            .put("name", "fai_faccia")
            .put("description", "Cambia l'espressione degli occhi sullo schermo.")
            .put("input_schema", JSONObject().put("type", "object")
                .put("properties", JSONObject().put("espressione", JSONObject().put("type", "string")
                    .put("enum", JSONArray(Expression.keys))))
                .put("required", JSONArray().put("espressione"))))
        .put(JSONObject()
            .put("name", "vai_vicino")
            .put("description", "Va vicino a una cosa della stanza mappata (finestra, porta, divano, partenza…). Funziona solo se sai dove ti trovi nella mappa.")
            .put("input_schema", JSONObject().put("type", "object")
                .put("properties", JSONObject().put("cosa", JSONObject().put("type", "string")))
                .put("required", JSONArray().put("cosa"))))
        .put(JSONObject()
            .put("name", "aggiungi_evento")
            .put("description", "Aggiunge un impegno nel calendario del telefono. inizio nel formato 2026-12-11T15:00 (usa la data di oggi che conosci per capire «domani», «venerdì»…).")
            .put("input_schema", JSONObject().put("type", "object")
                .put("properties", JSONObject()
                    .put("titolo", JSONObject().put("type", "string"))
                    .put("inizio", JSONObject().put("type", "string"))
                    .put("durata_minuti", JSONObject().put("type", "integer")))
                .put("required", JSONArray().put("titolo").put("inizio"))))
        .put(JSONObject()
            .put("name", "ricorda")
            .put("description", "Salva un ricordo permanente (cose importanti sull'utente, sulla casa, richieste di ricordare). Scrivilo in breve in terza persona.")
            .put("input_schema", JSONObject().put("type", "object")
                .put("properties", JSONObject().put("fatto", JSONObject().put("type", "string")))
                .put("required", JSONArray().put("fatto"))))
        .put(JSONObject()
            .put("name", "guarda")
            .put("description", "Scatta una foto con la fotocamera frontale (vedi la persona davanti a te e cosa c'è intorno). Usala quando ti chiedono cosa vedi o serve guardare.")
            .put("input_schema", JSONObject().put("type", "object").put("properties", JSONObject())))

    suspend fun think(userText: String, body: Body): Reply {
        val system = Brain.persona(prefs.robotName) + "\n" +
            "Adesso è ${Brain.now()}. ${body.statusLine()}\n" +
            "Hai dei tool per muoverti, cambiare faccia e guardare: usali con naturalezza, senza descriverli a parole. " +
            "Alla fine scegli sempre una faccia adatta a quello che dici. " +
            "Se ti chiedono solo un movimento, esegui il tool e non scrivere nessun testo: il robot fa un bip di conferma. " +
            "Traduci i comandi in movimenti veri: annuisci = gesto si (la testa va su e giù); girati / guarda alle tue spalle = gira_a_destra con gradi 180; vieni qui = avanti 30 cm."

        val messages = JSONArray()
        history.forEach { messages.put(it) }
        messages.put(JSONObject().put("role", "user").put("content", userText))

        var lastExpression: Expression? = null
        var finalText = ""

        repeat(5) {
            val res = call(system, messages)
            val content = res.getJSONArray("content")
            messages.put(JSONObject().put("role", "assistant").put("content", content))
            val texts = StringBuilder()
            val results = JSONArray()
            for (i in 0 until content.length()) {
                val block = content.getJSONObject(i)
                when (block.optString("type")) {
                    "text" -> texts.append(block.optString("text")).append(' ')
                    "tool_use" -> {
                        val id = block.getString("id")
                        val input = block.optJSONObject("input") ?: JSONObject()
                        val result: Any = when (block.getString("name")) {
                            "fai_gesto" -> {
                                val g = Gesture.from(input.optString("gesto"))
                                if (g != null) { val sec = input.optDouble("secondi", 0.0).takeIf { it > 0 }; val cm = input.optDouble("centimetri", 0.0).takeIf { it > 0 }; val dg = input.optDouble("gradi", 0.0).takeIf { it > 0 }; withContext(Dispatchers.Main) { body.gesture(g, sec, cm, dg) }; "fatto" } else "gesto sconosciuto"
                            }
                            "fai_faccia" -> {
                                val e = Expression.from(input.optString("espressione"))
                                if (e != null) { lastExpression = e; withContext(Dispatchers.Main) { body.expression(e) }; "fatto" } else "espressione sconosciuta"
                            }
                            "vai_vicino" -> {
                                val target = input.optString("cosa")
                                val ok = withContext(Dispatchers.Main) { body.goTo(target) }
                                if (ok) "sto andando (o ho spiegato perché non posso)" else "non conosco \"$target\" nella mappa"
                            }
                            "aggiungi_evento" -> {
                                val ok = withContext(Dispatchers.Main) { body.addEvent(input.optString("titolo"), input.optString("inizio"), input.optInt("durata_minuti", 60)) }
                                if (ok) "aggiunto in agenda" else "non sono riuscito (manca il permesso del calendario o la data non è valida)"
                            }
                            "ricorda" -> {
                                val f = input.optString("fatto")
                                withContext(Dispatchers.Main) { body.remember(f) }
                                "ricordato"
                            }
                            "guarda" -> {
                                val img = withContext(Dispatchers.Main) { body.photo() }
                                if (img == null) "La fotocamera non ha funzionato."
                                else JSONArray().put(JSONObject().put("type", "image").put("source", JSONObject()
                                    .put("type", "base64").put("media_type", "image/jpeg").put("data", img)))
                            }
                            else -> "tool sconosciuto"
                        }
                        results.put(JSONObject().put("type", "tool_result").put("tool_use_id", id).put("content", result))
                    }
                }
            }
            if (texts.isNotBlank()) finalText = texts.toString().trim()
            if (res.optString("stop_reason") != "tool_use" || results.length() == 0) {
                remember(userText, finalText)
                return Reply(finalText, lastExpression, null, null, null, null, "Claude")
            }
            messages.put(JSONObject().put("role", "user").put("content", results))
        }
        remember(userText, finalText)
        return Reply(finalText.ifBlank { "Mi sono un po' perso, riproviamo?" }, lastExpression, null, null, null, null, "Claude")
    }

    private fun remember(user: String, bot: String) {
        if (bot.isBlank()) return
        history.add(JSONObject().put("role", "user").put("content", user))
        history.add(JSONObject().put("role", "assistant").put("content", bot))
        while (history.size > 16) history.removeAt(0)
    }

    /** Domanda libera su una foto (risposta testuale). */
    suspend fun askImage(imgBase64: String, prompt: String): String {
        val msg = JSONArray().put(JSONObject().put("role", "user").put("content", JSONArray()
            .put(JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", imgBase64)))
            .put(JSONObject().put("type", "text").put("text", prompt))))
        val res = call("Sei gli occhi di un piccolo robot. Rispondi esattamente nel formato richiesto.", msg, withTools = false)
        val c = res.getJSONArray("content")
        return buildString { for (i in 0 until c.length()) append(c.getJSONObject(i).optString("text")) }.trim()
    }

    /** Più foto in una sola richiesta (ogni foto preceduta dalla sua etichetta). */
    suspend fun askImages(imgs: List<Pair<String, String>>, prompt: String): String {
        val content = JSONArray()
        for ((label, img) in imgs) {
            content.put(JSONObject().put("type", "text").put("text", label))
            content.put(JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", img)))
        }
        content.put(JSONObject().put("type", "text").put("text", prompt))
        val msg = JSONArray().put(JSONObject().put("role", "user").put("content", content))
        val res = call("Sei gli occhi di un piccolo robot. Rispondi esattamente nel formato richiesto.", msg, withTools = false, maxTokens = 4000)
        val c = res.getJSONArray("content")
        return buildString { for (i in 0 until c.length()) append(c.getJSONObject(i).optString("text")) }.trim()
    }

    /** Elenca gli oggetti in una foto (per il giro di esplorazione). */
    suspend fun listObjects(imgBase64: String): String {
        val msg = JSONArray().put(JSONObject().put("role", "user").put("content", JSONArray()
            .put(JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", imgBase64)))
            .put(JSONObject().put("type", "text").put("text", OBJECTS_PROMPT))))
        val res = call("Riconosci oggetti nelle foto.", msg, withTools = false)
        val c = res.getJSONArray("content")
        return buildString { for (i in 0 until c.length()) append(c.getJSONObject(i).optString("text")) }.trim()
    }

    private suspend fun call(system: String, messages: JSONArray, withTools: Boolean = true, maxTokens: Int = 600): JSONObject = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", prefs.claudeModel)
            .put("max_tokens", maxTokens)
            .put("system", system)
            .put("messages", messages)
        if (withTools) body.put("tools", tools())
        val conn = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 10000
        conn.readTimeout = 60000
        conn.doOutput = true
        conn.setRequestProperty("content-type", "application/json")
        conn.setRequestProperty("x-api-key", prefs.claudeKey)
        conn.setRequestProperty("anthropic-version", "2023-06-01")
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            val msg = try { JSONObject(text).getJSONObject("error").optString("message") } catch (_: Exception) { text.take(200) }
            throw IllegalStateException(when (code) {
                401 -> "La chiave di Claude non è valida."
                429 -> "Claude è occupato, riprova tra poco."
                529 -> "Claude è sovraccarico, riprova tra poco."
                else -> "Errore Claude $code: $msg"
            })
        }
        JSONObject(text)
    }

    companion object {
        const val OBJECTS_PROMPT = "Elenca gli oggetti e le cose riconoscibili in questa foto (mobili, oggetti, animali, persone), in italiano, nomi brevi separati da virgole, senza altre parole. Se non si capisce niente scrivi: niente"
    }
}
