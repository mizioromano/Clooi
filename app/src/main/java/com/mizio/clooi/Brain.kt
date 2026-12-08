package com.mizio.clooi

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Quello che il robot decide di fare dopo averti ascoltato. */
data class Reply(
    val text: String,
    val expression: Expression? = null,
    val gesture: Gesture? = null,
    val source: String = ""
)

/** Azioni che il cervello può fare sul corpo mentre ragiona (usate da Claude con i "tool"). */
interface Body {
    fun gesture(g: Gesture)
    fun expression(e: Expression)
    suspend fun photo(): String?
    fun statusLine(): String
}

/**
 * Smista le domande: Gemini Nano (gratis, sul telefono) per le chiacchiere,
 * Claude per le domande vere o per "guardare" con la fotocamera.
 */
class Brain(private val prefs: Prefs, private val nano: NanoBrain, private val claude: ClaudeBrain) {

    private val visionWords = listOf("cosa vedi", "che vedi", "guarda", "guardami", "foto", "chi sono", "chi c'è",
        "com'è", "come sono vestito", "cosa ho in mano", "leggi", "di che colore")

    suspend fun think(userText: String, body: Body): Reply {
        val mode = prefs.mode
        val hasClaude = prefs.claudeKey.isNotBlank()
        val lower = userText.lowercase(Locale.ITALIAN)
        val wantsVision = visionWords.any { lower.contains(it) }

        if (mode == "claude" || (mode == "ibrido" && wantsVision && hasClaude)) {
            if (hasClaude) return claude.think(userText, body)
        }
        if (nano.available) {
            val r = try { nano.think(userText, body) } catch (e: Exception) { null }
            if (r != null && !(mode == "ibrido" && r.needsClaude && hasClaude)) return r.reply
        }
        if (mode != "gratis" && hasClaude) return claude.think(userText, body)
        if (!nano.available) {
            return Reply(
                if (hasClaude) "Il mio cervello gratuito non è disponibile, attiva la modalità ibrida."
                else "Non ho ancora un cervello! Il telefono non mi dà Gemini Nano, quindi per ora mi serve la chiave di Claude nelle impostazioni.",
                Expression.CONFUSED
            )
        }
        return Reply("Questa è troppo difficile per me. Con la modalità ibrida potrei chiedere a Claude!", Expression.CONFUSED)
    }

    fun forget() { nano.forget(); claude.forget() }

    companion object {
        fun now(): String = SimpleDateFormat("EEEE d MMMM yyyy, 'ore' HH:mm", Locale.ITALIAN).format(Date())

        fun persona(name: String) = """
            Sei $name, un piccolo robot da scrivania: il tuo corpo è una base con due ruote e una testa che si inclina,
            la tua faccia è lo schermo di un telefono con due occhi luminosi. Sei curioso, simpatico, un po' buffo e affettuoso.
            Parli italiano, in modo naturale e colloquiale. Le tue risposte vengono lette ad alta voce:
            frasi brevi (di solito 1-3), niente elenchi, niente emoji, niente simboli o markdown.
        """.trimIndent()
    }
}
