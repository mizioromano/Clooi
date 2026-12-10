package com.mizio.clooi

/**
 * Legge quantità da una frase italiana: "di 90 gradi", "di mezzo metro", "per 5 secondi",
 * "di trenta centimetri", "mezzo giro", "un quarto di giro", "1,5 metri".
 */
data class Amount(val seconds: Double? = null, val cm: Double? = null, val degrees: Double? = null) {

    companion object {
        private val units = mapOf(
            "zero" to 0, "un" to 1, "uno" to 1, "una" to 1, "due" to 2, "tre" to 3, "quattro" to 4, "cinque" to 5,
            "sei" to 6, "sette" to 7, "otto" to 8, "nove" to 9, "dieci" to 10, "undici" to 11, "dodici" to 12,
            "tredici" to 13, "quattordici" to 14, "quindici" to 15, "sedici" to 16, "diciassette" to 17,
            "diciotto" to 18, "diciannove" to 19
        )
        private val tens = mapOf(
            "venti" to 20, "trenta" to 30, "quaranta" to 40, "cinquanta" to 50, "sessanta" to 60,
            "settanta" to 70, "ottanta" to 80, "novanta" to 90
        )

        /** Converte numeri scritti a parole (fino a 999) in cifre: "centottanta" → 180, "quarantacinque" → 45. */
        fun wordToNumber(w: String): Int? {
            val s = w.lowercase()
            if (s.isEmpty()) return null
            units[s]?.let { return it }
            if (s.startsWith("cent")) {
                val rest = s.substring(4)               // "o", "ottanta", "otto", "venti"…
                if (rest.isEmpty() || rest == "o") return 100
                val r = wordToNumber(rest) ?: wordToNumber(rest.removePrefix("o")) ?: return null
                return 100 + r
            }
            val ci = s.indexOf("cent")
            if (ci > 0) {                                // "duecento", "trecentosessanta"
                val mult = units[s.substring(0, ci)] ?: return null
                val r = wordToNumber(s.substring(ci)) ?: return null
                return (mult - 1) * 100 + r
            }
            for ((name, v) in tens) {
                val stem = name.dropLast(1)              // davanti a "uno"/"otto" cade la vocale: ventuno, trentotto
                if (s == name) return v
                val rest = when {
                    s.startsWith(name) -> s.substring(name.length)
                    s.startsWith(stem) -> s.substring(stem.length)
                    else -> continue
                }
                val u = if (rest == "tré") 3 else units[rest] ?: return null
                return v + u
            }
            return null
        }

        private const val NUM = "(\\d+(?:[.,]\\d+)?|[a-zà-ù]+)"

        private fun num(raw: String): Double? =
            raw.replace(',', '.').toDoubleOrNull() ?: wordToNumber(raw)?.toDouble()

        fun parse(text: String): Amount {
            val t = text.lowercase()
            var seconds: Double? = null
            var cm: Double? = null
            var deg: Double? = null

            Regex("$NUM\\s*(secondi|secondo|sec)\\b").find(t)?.let { seconds = num(it.groupValues[1]) }
            if (seconds == null && Regex("\\bun secondo\\b").containsMatchIn(t)) seconds = 1.0

            Regex("$NUM\\s*(gradi|grado|°)").find(t)?.let { deg = num(it.groupValues[1]) }
            if (deg == null) when {
                t.contains("un quarto di giro") -> deg = 90.0
                t.contains("tre quarti di giro") -> deg = 270.0
                t.contains("mezzo giro") -> deg = 180.0
                t.contains("giro completo") || Regex("\\bun giro\\b").containsMatchIn(t) -> deg = 360.0
            }
            Regex("$NUM\\s*giri\\b").find(t)?.let { m -> num(m.groupValues[1])?.let { deg = it * 360 } }

            Regex("$NUM\\s*(centimetri|centimetro|cm)\\b").find(t)?.let { cm = num(it.groupValues[1]) }
            if (cm == null) Regex("$NUM\\s*(metri|metro|m)\\b").find(t)?.let { m -> num(m.groupValues[1])?.let { cm = it * 100 } }
            if (cm == null) when {
                t.contains("mezzo metro") -> cm = 50.0
                Regex("\\bun metro e mezzo\\b").containsMatchIn(t) -> cm = 150.0
                Regex("\\bun metro\\b").containsMatchIn(t) -> cm = 100.0
            }
            if (cm == null) Regex("$NUM\\s*(passi|passo)\\b").find(t)?.let { m -> num(m.groupValues[1])?.let { cm = it * 10 } }
            return Amount(seconds?.takeIf { it > 0 }, cm?.takeIf { it > 0 }, deg?.takeIf { it > 0 })
        }
    }
}
