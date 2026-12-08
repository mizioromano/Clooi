package com.mizio.clooi

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import org.json.JSONObject

/** Cervello gratuito: Gemini Nano che gira dentro il telefono (S25 Ultra), senza internet. */
class NanoBrain(private val prefs: Prefs) {

    data class Result(val reply: Reply, val needsClaude: Boolean)

    private val model by lazy { Generation.getClient() }
    var available = false
        private set
    var state = "non controllato"
        private set
    private val history = ArrayDeque<String>()

    /** Controlla se Gemini Nano c'è; se va scaricato, lo scarica. */
    suspend fun prepare(onState: (String) -> Unit) {
        try {
            when (model.checkStatus()) {
                FeatureStatus.AVAILABLE -> { available = true; state = "pronto" }
                FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> {
                    state = "download in corso"; onState(state)
                    model.download().collect { s ->
                        when (s) {
                            is DownloadStatus.DownloadCompleted -> { available = true; state = "pronto" }
                            is DownloadStatus.DownloadFailed -> { available = false; state = "download fallito" }
                            else -> {}
                        }
                    }
                }
                FeatureStatus.UNAVAILABLE -> {
                    available = false
                    state = "non disponibile (aggiorna AICore dal Play Store, riprovo da solo)"
                }
                else -> { available = false; state = "stato sconosciuto" }
            }
        } catch (e: Exception) {
            available = false
            state = "errore: ${e.message}"
        }
        onState(state)
    }

    fun forget() = history.clear()

    suspend fun think(userText: String, body: Body): Result {
        val name = prefs.robotName
        val prompt = buildString {
            appendLine(Brain.persona(name))
            appendLine("Adesso è ${Brain.now()}. ${body.statusLine()}")
            appendLine()
            appendLine("Rispondi SOLO con un oggetto JSON su una riga, così:")
            appendLine("""{"testo":"cosa dici","faccia":"felice","gesto":"","serve_claude":false}""")
            appendLine("faccia: una tra ${Expression.keys.joinToString(", ")}.")
            appendLine("gesto: vuoto oppure uno tra ${Gesture.keys.joinToString(", ")}. Usa un gesto quando ti chiedono di muoverti o quando è divertente.")
            appendLine("serve_claude: true se la domanda richiede conoscenze precise, calcoli, consigli seri, notizie, ragionamenti lunghi o di vedere con la fotocamera; in quel caso testo può essere vuoto. false per saluti, chiacchiere, battute, emozioni e comandi di movimento.")
            if (history.isNotEmpty()) {
                appendLine()
                appendLine("Conversazione recente:")
                history.forEach { appendLine(it) }
            }
            appendLine()
            appendLine("Utente: $userText")
        }
        val response = model.generateContent(generateContentRequest(TextPart(prompt)) {
            temperature = 0.7f
        })
        val raw = response.candidates.firstOrNull()?.text?.trim().orEmpty()
        val parsed = parse(raw)
        if (!parsed.needsClaude && parsed.reply.text.isNotBlank()) remember(userText, parsed.reply.text)
        return parsed
    }

    private fun remember(user: String, bot: String) {
        history.addLast("Utente: $user")
        history.addLast("${prefs.robotName}: $bot")
        while (history.size > 8) history.removeFirst()
    }

    private fun parse(raw: String): Result {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start >= 0 && end > start) {
            try {
                val j = JSONObject(raw.substring(start, end + 1))
                val text = j.optString("testo")
                val needs = j.optBoolean("serve_claude", false)
                return Result(
                    Reply(text, Expression.from(j.optString("faccia")), Gesture.from(j.optString("gesto")), "Gemini Nano"),
                    needs || text.isBlank()
                )
            } catch (_: Exception) {}
        }
        val clean = raw.replace(Regex("[{}\"]"), "").trim()
        return Result(Reply(clean, null, null, "Gemini Nano"), clean.isBlank())
    }
}
