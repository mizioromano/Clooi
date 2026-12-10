package com.mizio.clooi

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Registro delle decisioni del robot (ultime 400 righe), da copiare e mandare a Claude per capire i problemi. */
object Trace {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun log(msg: String) {
        lines.addLast("${fmt.format(Date())} $msg")
        while (lines.size > 400) lines.removeFirst()
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")

    @Synchronized
    fun clear() = lines.clear()
}
