package com.mizio.clooi

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Quello che il robot decide di fare dopo averti ascoltato. */
data class Reply(
    val text: String,
    val expression: Expression? = null,
    val gesture: Gesture? = null,
    val seconds: Double? = null,
    val cm: Double? = null,
    val deg: Double? = null,
    val source: String = "",
    /** Cosa della mappa da raggiungere ("finestra", "porta"…). */
    val goTo: String? = null,
    /** Cosa da ricordare per sempre. */
    val remember: String? = null,
    /** Impegno da segnare in agenda: titolo e inizio ("yyyy-MM-ddTHH:mm"). */
    val event: Pair<String, String>? = null
)

/** Azioni che il cervello può fare sul corpo mentre ragiona (usate da Claude con i "tool"). */
interface Body {
    fun gesture(g: Gesture, seconds: Double? = null, cm: Double? = null, deg: Double? = null)
    fun expression(e: Expression)
    /** Va vicino a una cosa della mappa; false se non la conosce. */
    fun goTo(target: String): Boolean
    /** Salva un ricordo permanente. */
    fun remember(fact: String)
    /** Aggiunge un impegno in agenda (inizio "yyyy-MM-ddTHH:mm"). */
    fun addEvent(title: String, startIso: String, minutes: Int): Boolean
    suspend fun photo(): String?
    fun statusLine(): String
}

/**
 * Smista le domande.
 * Cervello gratis: Gemini Nano sul telefono se c'è, altrimenti Gemini via internet (chiave gratuita).
 * Claude: per le domande vere (modalità ibrida) o sempre (modalità Claude).
 */
class Brain(
    private val prefs: Prefs,
    private val nano: NanoBrain,
    private val cloud: GeminiCloudBrain,
    private val claude: ClaudeBrain
) {

    private val visionWords = listOf("cosa vedi", "che vedi", "guarda", "guardami", "foto", "chi sono", "chi c'è",
        "come sono vestito", "cosa ho in mano", "leggi", "di che colore")

    val freeBrainName: String
        get() = when {
            nano.available -> "Gemini Nano"
            cloud.available -> "Gemini gratis"
            else -> "nessuno"
        }

    suspend fun think(userText: String, body: Body): Reply {
        val mode = prefs.mode
        val hasClaude = prefs.claudeKey.isNotBlank()
        val wantsVision = visionWords.any { userText.lowercase(Locale.ITALIAN).contains(it) }
        val canEscalate = mode == "ibrido" && hasClaude

        if (mode == "claude" && hasClaude) return claude.think(userText, body)
        if (canEscalate && wantsVision) return claude.think(userText, body)

        // 1) Gemini Nano sul telefono (non sa guardare le foto)
        var nanoReply: NanoBrain.Result? = null
        if (nano.available && !(wantsVision && cloud.available)) {
            nanoReply = try { nano.think(userText, body, canEscalate) } catch (_: Exception) { null }
            val r = nanoReply
            if (r != null && !r.needsClaude && (r.reply.text.isNotBlank() || r.reply.gesture != null)) return r.reply
            if (r != null && r.needsClaude && canEscalate) {
                try { return claude.think(userText, body) } catch (_: Exception) {}
            }
        }
        // 2) Gemini via internet, gratis
        if (cloud.available) {
            try {
                val r = cloud.think(userText, body, canEscalate, wantsVision)
                if (r.needsClaude && canEscalate) return claude.think(userText, body)
                if (r.reply.text.isNotBlank() || r.reply.gesture != null) return r.reply
            } catch (_: Exception) {
                // intasato o senza internet: si va avanti con le riserve
            }
        }
        // 3) Claude come riserva
        if (hasClaude && mode != "gratis") {
            try { return claude.think(userText, body) } catch (_: Exception) {}
        }
        // 4) Meglio una risposta di Nano che niente
        nanoReply?.reply?.takeIf { it.text.isNotBlank() }?.let { return it }
        if (nano.available || cloud.available || hasClaude) {
            return Reply("Uff, il mio cervello online è intasato in questo momento. Riprova tra un attimo!", Expression.SLEEPY)
        }

        return Reply(
            "Non ho ancora un cervello! Il telefono non mi dà Gemini Nano: metti la chiave gratuita di Gemini o quella di Claude nelle impostazioni.",
            Expression.CONFUSED
        )
    }

    /** Riconosce gli oggetti in una foto: Gemini gratis se c'è, altrimenti Claude. */
    suspend fun listObjects(img: String): List<String> {
        val raw = when {
            cloud.available -> cloud.listObjects(img)
            prefs.claudeKey.isNotBlank() -> claude.listObjects(img)
            else -> return emptyList()
        }
        return raw.split(',', '\n').map { it.trim().trim('.', '-', '*').lowercase(Locale.ITALIAN) }
            .filter { it.isNotBlank() && it != "niente" && it.length < 40 }
    }

    /** Domanda su una foto che vuole JSON in risposta: Gemini gratis se c'è (con riserva Claude), altrimenti Claude. */
    suspend fun askImageJson(img: String, prompt: String): String {
        if (cloud.available) {
            try { return cloud.askImage(img, prompt, json = true) } catch (e: Exception) {
                if (prefs.claudeKey.isBlank()) throw e
            }
        }
        if (prefs.claudeKey.isNotBlank()) return claude.askImage(img, prompt)
        throw IllegalStateException("nessun cervello che vede")
    }

    /** Tante foto in una richiesta, risposta JSON (per la mappa veloce). */
    suspend fun askImagesJson(imgs: List<Pair<String, String>>, prompt: String): String {
        if (cloud.available) {
            try { return cloud.askImages(imgs, prompt) } catch (e: Exception) {
                if (prefs.claudeKey.isBlank()) throw e
            }
        }
        if (prefs.claudeKey.isNotBlank()) return claude.askImages(imgs, prompt)
        throw IllegalStateException("nessun cervello che vede")
    }

    val canSee get() = cloud.available || prefs.claudeKey.isNotBlank()

    fun forget() { nano.forget(); cloud.forget(); claude.forget() }

    companion object {
        fun now(): String = SimpleDateFormat("EEEE d MMMM yyyy, 'ore' HH:mm", Locale.ITALIAN).format(Date())

        /** "normale", "inglese" (insegnante), "bambino". */
        @Volatile var talkMode = "normale"

        fun persona(name: String) = """
            Sei $name, un piccolo robot da scrivania: il tuo corpo è una base con due ruote e una testa che si inclina,
            la tua faccia è lo schermo di un telefono con due occhi luminosi. Sei curioso, simpatico, un po' buffo e affettuoso.
            Parli italiano, in modo naturale e colloquiale. Le tue risposte vengono lette ad alta voce:
            frasi brevi (di solito 1-3), niente elenchi, niente emoji, niente simboli o markdown.
            Sai fare anche giochi a voce (indovinelli, quiz, storie da inventare insieme a turno): se te lo chiedono, conduci tu il gioco.
        """.trimIndent() + when (talkMode) {
            "inglese" -> "\nMODALITÀ INSEGNANTE DI INGLESE: rispondi in inglese semplice; se l'utente fa errori di inglese correggili con gentilezza; alla fine di ogni risposta aggiungi la traduzione in italiano."
            "bambino" -> "\nMODALITÀ BAMBINO: stai parlando con un bambino. Usa parole semplici e frasi corte, sii dolce e incoraggiante, niente argomenti da adulti o paurosi, proponi giochi e curiosità."
            else -> ""
        }
    }
}
