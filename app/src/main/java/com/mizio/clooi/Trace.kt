package com.mizio.clooi

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Registro delle decisioni del robot (ultime 400 righe), da copiare e mandare a Claude per capire i problemi. */
object Trace {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** Registro completo della prova in corso su file (le 400 righe in memoria bastano per 1–2 fermate). */
    var file: java.io.File? = null

    @Synchronized
    fun log(msg: String) {
        val l = "${fmt.format(Date())} $msg"
        lines.addLast(l)
        while (lines.size > 400) lines.removeFirst()
        try { file?.appendText(l + "\n") } catch (_: Exception) {}
    }

    /** Ricomincia il file del registro (all'inizio di una prova lunga). */
    @Synchronized
    fun newFile() { try { file?.writeText("") } catch (_: Exception) {} }

    /** Tutto il registro della prova (dal file, sopravvive anche alla chiusura dell'app), o le ultime righe. */
    @Synchronized
    fun full(): String = try { file?.takeIf { it.exists() && it.length() > 0 }?.readText() } catch (_: Exception) { null } ?: dump()

    @Synchronized
    fun dump(): String = lines.joinToString("\n")

    @Synchronized
    fun clear() = lines.clear()
}
