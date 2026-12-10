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
                    state = "lo sto scaricando…"; onState(state)
                    model.download().collect { s ->
                        when (s) {
                            is DownloadStatus.DownloadCompleted -> { available = true; state = "pronto" }
                            is DownloadStatus.DownloadFailed -> { available = false; state = "download fallito: ${s.e.message}" }
                            else -> {}
                        }
                    }
                }
                FeatureStatus.UNAVAILABLE -> {
                    available = false
                    state = "il telefono dice che non c'è"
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

    suspend fun think(userText: String, body: Body, canEscalate: Boolean): Result {
        val prompt = buildPrompt(prefs.robotName, userText, body, history, canEscalate)
        val response = model.generateContent(generateContentRequest(TextPart(prompt)) {
            temperature = 0.7f
        })
        val raw = response.candidates.firstOrNull()?.text?.trim().orEmpty()
        val parsed = parse(raw, "Gemini Nano")
        if (!parsed.needsClaude && parsed.reply.text.isNotBlank()) remember(userText, parsed.reply.text)
        return parsed
    }

    private fun remember(user: String, bot: String) {
        history.addLast("Utente: $user")
        history.addLast("${prefs.robotName}: $bot")
        while (history.size > 8) history.removeFirst()
    }

    companion object {
        fun buildPrompt(name: String, userText: String, body: Body, history: Collection<String>, canEscalate: Boolean) = buildString {
            appendLine(Brain.persona(name))
            appendLine("Adesso è ${Brain.now()}. ${body.statusLine()}")
            appendLine()
            appendLine("Rispondi SOLO con un oggetto JSON su una riga, così:")
            appendLine("""{"testo":"cosa dici","faccia":"felice","gesto":"","secondi":0,"cm":0,"gradi":0,"vai_a":"","ricorda":"","evento":{"titolo":"","inizio":""},"serve_claude":false}""")
            appendLine("faccia: una tra ${Expression.keys.joinToString(", ")}.")
            appendLine("gesto: vuoto oppure uno tra ${Gesture.keys.joinToString(", ")}. Usa un gesto quando ti chiedono di muoverti o quando è divertente.")
            appendLine("secondi: quanto dura il movimento per avanti, indietro, gira_a_sinistra, gira_a_destra, giro_completo, esplora (es. \"vai avanti per 5 secondi\" = 5, \"esplora\" = 120); 0 = durata normale. Massimo 60, esplora fino a 600.")
            appendLine("Quando ti chiedono solo di muoverti (girare, andare avanti, ballare...) metti testo vuoto: il robot fa un bip di conferma, non serve dire niente.")
            appendLine("cm: distanza per avanti/indietro se la chiedono (es. \"vai avanti di un metro\" = 100). gradi: angolo per gira_a_destra/gira_a_sinistra/giro_completo (es. \"gira a destra di 45 gradi\" = 45). 0 se non detti.")
            appendLine("vai_a: se ti chiedono di andare vicino a una cosa della stanza mappata (es. \"vai vicino alla finestra\" = \"finestra\"), altrimenti vuoto.")
            appendLine("ricorda: se l'utente ti dice qualcosa di importante su di sé o ti chiede di ricordare, scrivi qui il fatto in breve (es. \"a Mizio piace il caffè\"), altrimenti vuoto.")
            appendLine("evento: se ti chiedono di segnare un impegno in agenda, metti titolo e inizio nel formato 2026-12-11T15:00 (calcola tu la data da «domani», «venerdì»…), altrimenti lascia vuoto.")
            appendLine("Traduci i comandi in movimenti veri: annuisci = gesto si; girati / guarda alle tue spalle = gira_a_destra con gradi 180; vieni qui = avanti cm 30.")
            appendLine("Se ti chiedono di fare la mappa della stanza, usa il gesto mappa_stanza; di tutta la casa, mappa_casa (testo vuoto).")
            appendLine("Se ti chiedono di ballare la musica che c'è, a tempo o a ritmo, usa il gesto balla_a_tempo (testo vuoto).")
            appendLine("Se ti chiedono di fare un giro e guardare o riconoscere le cose intorno, usa il gesto giro_e_guarda (secondi = durata del giro, normale 60).")
            if (canEscalate) appendLine("serve_claude: true se la domanda richiede conoscenze precise, calcoli, consigli seri, notizie, ragionamenti lunghi o di vedere con la fotocamera; in quel caso testo può essere vuoto. false per saluti, chiacchiere, battute, emozioni e comandi di movimento.")
            else appendLine("serve_claude: sempre false. Rispondi tu a tutto, al meglio che puoi.")
            if (history.isNotEmpty()) {
                appendLine()
                appendLine("Conversazione recente:")
                history.forEach { appendLine(it) }
            }
            appendLine()
            appendLine("Utente: $userText")
        }

        fun parse(raw: String, source: String): Result {
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            if (start >= 0 && end > start) {
                try {
                    val j = JSONObject(raw.substring(start, end + 1))
                    val text = j.optString("testo")
                    val needs = j.optBoolean("serve_claude", false)
                    return Result(
                        Reply(text, Expression.from(j.optString("faccia")), Gesture.from(j.optString("gesto")), j.optDouble("secondi", 0.0).takeIf { it > 0 }, j.optDouble("cm", 0.0).takeIf { it > 0 }, j.optDouble("gradi", 0.0).takeIf { it > 0 }, source, j.optString("vai_a").trim().ifEmpty { null }, j.optString("ricorda").trim().ifEmpty { null }, j.optJSONObject("evento")?.let { e -> e.optString("titolo").trim().takeIf { it.isNotEmpty() && e.optString("inizio").length >= 16 }?.let { it to e.optString("inizio") } }),
                        needs || (text.isBlank() && Gesture.from(j.optString("gesto")) == null && j.optString("vai_a").isBlank() && j.optJSONObject("evento")?.optString("titolo").isNullOrBlank())
                    )
                } catch (_: Exception) {}
            }
            val clean = raw.replace(Regex("[{}\"]"), "").trim()
            return Result(Reply(clean, null, null, null, null, null, source, null), clean.isBlank())
        }
    }
}
