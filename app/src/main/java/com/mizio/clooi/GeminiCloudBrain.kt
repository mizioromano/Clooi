package com.mizio.clooi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cervello gratuito "di riserva": Gemini via internet con la chiave gratuita di Google AI Studio.
 * Si usa quando Gemini Nano sul telefono non è disponibile. Sa anche guardare le foto.
 */
class GeminiCloudBrain(private val prefs: Prefs) {

    private val history = ArrayDeque<String>()
    val available get() = prefs.geminiKey.isNotBlank()

    fun forget() = history.clear()

    suspend fun think(userText: String, body: Body, canEscalate: Boolean, withPhoto: Boolean): NanoBrain.Result {
        val prompt = NanoBrain.buildPrompt(prefs.robotName, userText, body, history, canEscalate)
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (withPhoto) {
            val img = withContext(Dispatchers.Main) { body.photo() }
            if (img != null) {
                parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", img)))
                parts.put(JSONObject().put("text", "(La foto qui sopra è quello che vedi adesso con la fotocamera.)"))
            }
        }
        val req = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", JSONObject()
                .put("temperature", 0.7)
                .put("maxOutputTokens", 400)
                .put("responseMimeType", "application/json"))
        val raw = call(req)
        val parsed = NanoBrain.parse(raw, "Gemini (gratis)")
        if (!parsed.needsClaude && parsed.reply.text.isNotBlank()) {
            history.addLast("Utente: $userText")
            history.addLast("${prefs.robotName}: ${parsed.reply.text}")
            while (history.size > 10) history.removeFirst()
        }
        return parsed
    }

    /** Elenca gli oggetti in una foto (per il giro di esplorazione). */
    suspend fun listObjects(imgBase64: String): String {
        val parts = JSONArray()
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", imgBase64)))
            .put(JSONObject().put("text", ClaudeBrain.OBJECTS_PROMPT))
        val req = JSONObject().put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", JSONObject().put("temperature", 0.2).put("maxOutputTokens", 200))
        return call(req).trim()
    }

    private suspend fun call(req: JSONObject): String = withContext(Dispatchers.IO) {
        val model = prefs.geminiModel
        val conn = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 10000
        conn.readTimeout = 60000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("x-goog-api-key", prefs.geminiKey)
        conn.outputStream.use { it.write(req.toString().toByteArray()) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            val msg = try { JSONObject(text).getJSONObject("error").optString("message") } catch (_: Exception) { text.take(200) }
            throw IllegalStateException(when (code) {
                400, 403 -> "La chiave di Gemini non va bene. $msg"
                404 -> "Il modello Gemini \"$model\" non esiste più: cambialo nelle impostazioni."
                429 -> "Ho finito le domande gratis per adesso, riprova più tardi."
                else -> "Errore Gemini $code: $msg"
            })
        }
        val j = JSONObject(text)
        val cand = j.optJSONArray("candidates")?.optJSONObject(0) ?: return@withContext ""
        val ps = cand.optJSONObject("content")?.optJSONArray("parts") ?: return@withContext ""
        buildString { for (i in 0 until ps.length()) append(ps.optJSONObject(i)?.optString("text").orEmpty()) }
    }
}
