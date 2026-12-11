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

    /** Domanda libera su una foto; json = chiede risposta in JSON. */
    suspend fun askImage(imgBase64: String, prompt: String, json: Boolean, model: String? = null, maxTokens: Int = 800): String {
        val parts = JSONArray()
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", imgBase64)))
            .put(JSONObject().put("text", prompt))
        val cfg = JSONObject().put("temperature", 0.2).put("maxOutputTokens", maxTokens)
        if (json) cfg.put("responseMimeType", "application/json")
        val req = JSONObject().put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", cfg)
        return call(req, model).trim()
    }

    /** Più foto in una sola richiesta (ogni foto preceduta dalla sua etichetta). Risposta JSON. */
    suspend fun askImages(imgs: List<Pair<String, String>>, prompt: String): String {
        val parts = JSONArray()
        for ((label, img) in imgs) {
            parts.put(JSONObject().put("text", label))
            parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", img)))
        }
        parts.put(JSONObject().put("text", prompt))
        val req = JSONObject().put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", JSONObject().put("temperature", 0.2).put("maxOutputTokens", 4000).put("responseMimeType", "application/json"))
        return call(req).trim()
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

    /** Prova il modello scelto; se i server sono intasati riprova e poi passa a modelli di riserva. */
    private suspend fun call(req: JSONObject, first: String? = null): String {
        val models = (listOfNotNull(first, prefs.geminiModel) + FALLBACK_MODELS).distinct()
        var last: Exception? = null
        for (m in models) {
            for (attempt in 0 until 2) {
                try { return callModel(req, m) } catch (e: Busy) {
                    last = e; kotlinx.coroutines.delay(800L * (attempt + 1))
                } catch (e: NotFound) { last = e; break }
                catch (e: Quota) { last = IllegalStateException(e.message); break }   // ogni modello ha le sue domande gratis: provo il prossimo
            }
        }
        throw last ?: IllegalStateException("Gemini non risponde")
    }

    class Busy(msg: String) : Exception(msg)
    class NotFound(msg: String) : Exception(msg)
    class Quota(msg: String) : Exception(msg)

    companion object {
        private val FALLBACK_MODELS = listOf("gemini-flash-lite-latest", "gemini-flash-latest", "gemini-2.5-flash-lite", "gemini-2.5-flash")
    }

    private suspend fun callModel(req: JSONObject, model: String): String = withContext(Dispatchers.IO) {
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
                404 -> throw NotFound("modello $model inesistente")
                429 -> throw Quota("Ho finito le domande gratis per adesso, riprova più tardi.")
                500, 502, 503, 504 -> throw Busy("Gemini intasato")
                else -> "Errore Gemini $code: $msg"
            })
        }
        val j = JSONObject(text)
        val cand = j.optJSONArray("candidates")?.optJSONObject(0) ?: return@withContext ""
        val ps = cand.optJSONObject("content")?.optJSONArray("parts") ?: return@withContext ""
        buildString { for (i in 0 until ps.length()) append(ps.optJSONObject(i)?.optString("text").orEmpty()) }
    }
}
