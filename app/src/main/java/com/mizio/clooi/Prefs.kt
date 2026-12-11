package com.mizio.clooi

import android.content.Context

/** Tutte le impostazioni dell'app, salvate sul telefono. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("looi", Context.MODE_PRIVATE)

    /** "gratis" = solo Gemini Nano, "ibrido" = Nano + Claude quando serve, "claude" = sempre Claude. */
    var mode: String
        get() = sp.getString("mode", "ibrido") ?: "ibrido"
        set(v) = sp.edit().putString("mode", v).apply()

    /** Token GitHub (fine-grained, solo il repo Clooi, Contents: lettura e scrittura) per inviare le prove della mappa. */
    var githubToken: String
        get() = sp.getString("githubToken", "") ?: ""
        set(v) = sp.edit().putString("githubToken", v.trim()).apply()

    var claudeKey: String
        get() = sp.getString("claudeKey", "") ?: ""
        set(v) = sp.edit().putString("claudeKey", v.trim()).apply()

    /** Chiave gratuita di Google AI Studio (aistudio.google.com) per Gemini via internet. */
    var geminiKey: String
        get() = sp.getString("geminiKey", "") ?: ""
        set(v) = sp.edit().putString("geminiKey", v.trim()).apply()

    var geminiModel: String
        get() = sp.getString("geminiModel", "gemini-3.1-flash-lite") ?: "gemini-3.1-flash-lite"
        set(v) = sp.edit().putString("geminiModel", v.trim()).apply()

    var claudeModel: String
        get() = sp.getString("claudeModel", "claude-haiku-5-5") ?: "claude-haiku-5-5"
        set(v) = sp.edit().putString("claudeModel", v.trim()).apply()

    /** Indirizzo del server voce Kokoro sul NAS, es. http://192.168.1.50:8880 (vuoto = voce Google). */
    var voiceUrl: String
        get() = sp.getString("voiceUrl", "") ?: ""
        set(v) = sp.edit().putString("voiceUrl", v.trim().trimEnd('/')).apply()

    var voiceName: String
        get() = sp.getString("voiceName", "if_sara") ?: "if_sara"
        set(v) = sp.edit().putString("voiceName", v).apply()

    /** Tono: 1.18 = "Sara robottino calmo". */
    var pitch: Float
        get() = sp.getFloat("pitch", 1.18f)
        set(v) = sp.edit().putFloat("pitch", v).apply()

    /** Velocità del parlato: 0.9 = "calmo". */
    var speed: Float
        get() = sp.getFloat("speed", 0.9f)
        set(v) = sp.edit().putFloat("speed", v).apply()

    /** Dopo aver risposto si rimette in ascolto da solo. */
    var continuousListening: Boolean
        get() = sp.getBoolean("continuous", false)
        set(v) = sp.edit().putBoolean("continuous", v).apply()

    /** Sempre in ascolto della parola di attivazione (il nome del robot). */
    var wakeWordOn: Boolean
        get() = sp.getBoolean("wakeWord", true)
        set(v) = sp.edit().putBoolean("wakeWord", v).apply()

    /** Amplificazione del microfono per la parola di attivazione (1 = normale). */
    var micGain: Float
        get() = sp.getFloat("micGain", 2.5f)
        set(v) = sp.edit().putFloat("micGain", v).apply()

    /** Quanto è "di manica larga" nel riconoscere il nome: 1 bassa, 2 normale, 3 alta. */
    var wakeSensitivity: Int
        get() = sp.getInt("wakeSens", 3)
        set(v) = sp.edit().putInt("wakeSens", v).apply()

    /** Come la tua voce suona al riconoscitore quando dici il nome (imparato con l'addestramento). */
    var wakeVariants: Set<String>
        get() = sp.getStringSet("wakeVariants", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("wakeVariants", v).putInt("wakeVersion", wakeVersion + 1).apply()
    val wakeVersion: Int get() = sp.getInt("wakeVersion", 0)

    /** Mostra in basso le parole che l'orecchio sente (per regolare la sensibilità). */
    var showHeard: Boolean
        get() = sp.getBoolean("showHeard", false)
        set(v) = sp.edit().putBoolean("showHeard", v).apply()

    /** Si accorge dei visi, li segue con lo sguardo e saluta chi arriva. */
    var faceWatch: Boolean
        get() = sp.getBoolean("faceWatch", true)
        set(v) = sp.edit().putBoolean("faceWatch", v).apply()

    /** Ogni tanto si guarda intorno o si muove da solo. */
    var idleMoves: Boolean
        get() = sp.getBoolean("idleMoves", true)
        set(v) = sp.edit().putBoolean("idleMoves", v).apply()

    /** Si ferma se il sensore frontale vede un ostacolo vicino (disattivalo se si blocca senza motivo). */
    var frontBrake: Boolean
        get() = sp.getBoolean("frontBrake", true)
        set(v) = sp.edit().putBoolean("frontBrake", v).apply()

    /** Sperimentale: manda i comandi anche sul canale FF02 ("boost", non confermato). */
    var turbo: Boolean
        get() = sp.getBoolean("turbo", false)
        set(v) = sp.edit().putBoolean("turbo", v).apply()

    /** Inverte destra e sinistra se il robot le confonde. */
    var invertTurn: Boolean
        get() = sp.getBoolean("invertTurn", false)
        set(v) = sp.edit().putBoolean("invertTurn", v).apply()

    /** Calibrazione distanza: centimetri al secondo misurati alla velocità calibSpeed. */
    var cmPerSec: Float
        get() = sp.getFloat("cmPerSec", 12.6f)
        set(v) = sp.edit().putFloat("cmPerSec", v).apply()
    var calibSpeed: Int
        get() = sp.getInt("calibSpeed", 100)
        set(v) = sp.edit().putInt("calibSpeed", v).apply()

    /** Calibrazione rotazione: gradi al secondo con la potenza di sterzo dei comandi "gira". */
    var degPerSec: Float
        get() = sp.getFloat("degPerSec", 90f)
        set(v) = sp.edit().putFloat("degPerSec", v).apply()

    /** Usa il giroscopio del telefono per girare di angoli precisi. */
    var useGyro: Boolean
        get() = sp.getBoolean("useGyro", true)
        set(v) = sp.edit().putBoolean("useGyro", v).apply()

    /** Correzione dei gradi misurati dal giroscopio (1 = nessuna). */
    var gyroScale: Float
        get() = sp.getFloat("gyroScale", 1f)
        set(v) = sp.edit().putFloat("gyroScale", v).apply()

    /** Gradi di "scivolamento" dopo lo stop (imparati da solo). */
    var turnOvershoot: Float
        get() = sp.getFloat("turnOvershoot", 5f)
        set(v) = sp.edit().putFloat("turnOvershoot", v).apply()

    /** Lato del marker QR stampato (cm). */
    var markerCm: Float
        get() = sp.getFloat("markerCm", 15f)
        set(v) = sp.edit().putFloat("markerCm", v).apply()

    /** Richiesta di auto-calibrazione partita dalle impostazioni. */
    var pendingCalibration: Boolean
        get() = sp.getBoolean("pendingCalib", false)
        set(v) = sp.edit().putBoolean("pendingCalib", v).apply()

    /** Città per il meteo. */
    var city: String
        get() = sp.getString("city", "") ?: ""
        set(v) = sp.edit().putString("city", v.trim()).apply()

    /** Telegram per il modo vigilanza: token del bot e id della chat. */
    var telegramToken: String
        get() = sp.getString("tgToken", "") ?: ""
        set(v) = sp.edit().putString("tgToken", v.trim()).apply()
    var telegramChat: String
        get() = sp.getString("tgChat", "") ?: ""
        set(v) = sp.edit().putString("tgChat", v.trim()).apply()

    /** Modalità: "normale", "inglese" (insegnante di inglese), "bambino". */
    var talkMode: String
        get() = sp.getString("talkMode", "normale") ?: "normale"
        set(v) = sp.edit().putString("talkMode", v).apply()

    /** Balla da solo quando sente musica. */
    var autoDance: Boolean
        get() = sp.getBoolean("autoDance", true)
        set(v) = sp.edit().putBoolean("autoDance", v).apply()

    /** Reagisce ai suoni (cane, campanello, applausi…). */
    var soundReactions: Boolean
        get() = sp.getBoolean("soundReact", true)
        set(v) = sp.edit().putBoolean("soundReact", v).apply()

    /** Compleanno "gg/mm" (per la festa). */
    var birthday: String
        get() = sp.getString("birthday", "") ?: ""
        set(v) = sp.edit().putString("birthday", v.trim()).apply()

    /** Velocità massima delle ruote (10–127). */
    var maxSpeed: Int
        get() = sp.getInt("maxSpeed", 100)
        set(v) = sp.edit().putInt("maxSpeed", v).apply()

    /** Posizione "dritta" della testa (0 = su, 255 = giù). */
    var headCenter: Int
        get() = sp.getInt("headCenter", 135)
        set(v) = sp.edit().putInt("headCenter", v).apply()

    /** Variante di aperto di mano Bluetooth che ha funzionato l'ultima volta (0 = non so). */
    var handshakeVariant: Int
        get() = sp.getInt("handshake", 0)
        set(v) = sp.edit().putInt("handshake", v).apply()

    var robotName: String
        get() = sp.getString("robotName", "Clooi") ?: "Clooi"
        set(v) = sp.edit().putString("robotName", v.trim().ifEmpty { "Clooi" }).apply()
}
