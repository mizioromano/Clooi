package com.mizio.clooi

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/** Cose che il corpo del robot racconta all'app. */
sealed class LooiEvent {
    object Connected : LooiEvent()
    object Disconnected : LooiEvent()
    object TouchLeft : LooiEvent()
    object TouchRight : LooiEvent()
    object TouchFront : LooiEvent()
    object Edge : LooiEvent()
    object Lifted : LooiEvent()
    object PutDown : LooiEvent()
    data class Docked(val docked: Boolean) : LooiEvent()
}

/** Gesti costruiti solo con comandi confermati dalla community (ruote FED0 e testa FED1). */
enum class Gesture(val key: String, val label: String, val movesBase: Boolean) {
    YES("si", "Sì con la testa", false),
    NO("no", "No", true),
    LOOK_AROUND("guardati_intorno", "Guardarsi intorno", true),
    DANCE("balla", "Ballare", true),
    WIGGLE("dimenati", "Dimenarsi", true),
    SPIN("giro_completo", "Giro completo su sé stesso", true),
    FORWARD("avanti", "Avanti", true),
    BACK("indietro", "Indietro", true),
    TURN_LEFT("gira_a_sinistra", "Girarsi a sinistra", true),
    TURN_RIGHT("gira_a_destra", "Girarsi a destra", true),
    LOOK_UP("guarda_su", "Guardare su", false),
    LOOK_DOWN("guarda_giu", "Guardare giù", false),
    EXCITED("saltella", "Saltellare contento", true),
    REST("riposa", "Riposare", false),
    CENTER("testa_dritta", "Testa dritta", false),
    EXPLORE("esplora", "Esplorare", true),
    SCOUT("giro_e_guarda", "Fare un giro e riconoscere le cose", true),
    MUSIC("balla_a_tempo", "Ballare a tempo della musica che senti", true),
    MAP("mappa_stanza", "Fare la mappa della stanza", true),
    HOUSE("mappa_casa", "Esplorare e mappare tutta la casa", true);

    companion object {
        fun from(s: String?): Gesture? {
            if (s.isNullOrBlank()) return null
            val k = s.trim().lowercase(Locale.ITALIAN)
                .replace('à', 'a').replace('è', 'e').replace('é', 'e').replace('ì', 'i')
                .replace('ò', 'o').replace('ù', 'u').replace(' ', '_')
            return entries.firstOrNull { it.key == k || it.name.lowercase() == k }
        }
        val keys: List<String> get() = entries.map { it.key }
    }
}

/**
 * Collegamento Bluetooth con la base del LOOI.
 * Protocollo dai progetti aperti della community (andrey-tut/LOOI-Robot, Dan1el0sky/Looi-Robot,
 * lazybodybuilder/Looi, SOOPERCHARGE, looi-livre): FED0 = [velocità, sterzo] ripetuto di continuo,
 * FED1 = testa, FED2 = luce, FED8 = batteria, FED9 = sensori, FEDA = attivazione.
 */
@SuppressLint("MissingPermission")
class LooiBle(private val ctx: Context, private val prefs: Prefs) {

    enum class Link { IDLE, SEARCHING, CONNECTING, READY }

    var onEvent: ((LooiEvent) -> Unit)? = null
    var onStatus: ((String) -> Unit)? = null

    var link = Link.IDLE
        private set
    var battery: Int? = null
        private set
    var charging = false
        private set
    val isReady get() = link == Link.READY
    var exploring = false
        private set

    private val main = Handler(Looper.getMainLooper())
    private val manager = ctx.getSystemService(BluetoothManager::class.java)
    private val adapter get() = manager?.adapter
    private var gatt: BluetoothGatt? = null
    private val chars = HashMap<String, BluetoothGattCharacteristic>()
    private var wantConnected = false
    private var session = 0
    private var gestureToken = 0
    private var usedVariant = 1
    private var readyAt = 0L

    // Movimento
    private var speed = 0
    private var turn = 0
    private var motionDeadline = 0L
    private var tickCount = 0
    private var lastSentZero = false

    // Sensori
    private var cliff = intArrayOf(1, 1, 1, 1)
    private var lifted = false
    private var frontDistance: Int? = null
    private var frontDistanceAt = 0L

    // ---- Diagnostica per il telecomando ----
    var wheelWrites = 0; private set
    var wheelBusy = 0; private set
    var wheelErrors = 0; private set
    var lastWheel = "00 00"; private set
    var lastSensor = ""; private set
    val cliffValues: IntArray get() = cliff.copyOf()
    val isLifted get() = lifted
    val frontMm: Int? get() = if (SystemClock.elapsedRealtime() - frontDistanceAt < 1500) frontDistance else null
    val frontBlockedNow get() = frontBlocked
    val currentSpeed get() = speed
    val currentTurn get() = turn
    private var lastFrontTouch = 0L

    // ---- Coda GATT: Android accetta una sola operazione alla volta ----
    private sealed class Op {
        class Write(val key: String, val bytes: ByteArray, val withResponse: Boolean) : Op()
        class Notify(val key: String) : Op()
        class Read(val key: String) : Op()
    }
    private val queue = ArrayDeque<Op>()
    private var busy = false
    private var busySince = 0L
    private var busyTimeout = 1500L

    private fun status(s: String) = main.post { onStatus?.invoke(s) }

    // ================= Connessione =================

    fun connect() {
        wantConnected = true
        startScan()
    }

    fun disconnect() {
        wantConnected = false
        stopScan()
        gatt?.disconnect()
    }

    private var scanning = false
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: return
            if (!name.uppercase().contains("LOOI") || link != Link.SEARCHING) return
            stopScan()
            attach(result.device, name)
        }
        override fun onScanFailed(errorCode: Int) {
            scanning = false
            link = Link.IDLE
            status("Ricerca Bluetooth fallita ($errorCode)")
            retryLater(5000)
        }
    }

    private fun startScan() {
        val a = adapter
        if (a == null || !a.isEnabled) {
            status("Accendi il Bluetooth")
            retryLater(5000)
            return
        }
        if (link == Link.SEARCHING || link == Link.CONNECTING || link == Link.READY) return
        // Se il telefono è già collegato al robot, lo riusa.
        manager?.getConnectedDevices(BluetoothProfile.GATT)?.firstOrNull { (it.name ?: "").uppercase().contains("LOOI") }?.let {
            attach(it, it.name ?: "LOOI"); return
        }
        link = Link.SEARCHING
        status("Cerco il LOOI…")
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            a.bluetoothLeScanner?.startScan(null, settings, scanCallback)
            scanning = true
        } catch (e: Exception) {
            link = Link.IDLE
            status("Non riesco a cercare: ${e.message}")
            retryLater(5000)
            return
        }
        main.postDelayed({
            if (link == Link.SEARCHING) {
                stopScan()
                link = Link.IDLE
                status("Non trovo il LOOI. Chiudi l'app ufficiale e accendi il robot.")
                retryLater(6000)
            }
        }, 20000)
    }

    private fun stopScan() {
        if (scanning) {
            try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
            scanning = false
        }
    }

    private fun retryLater(ms: Long) {
        main.postDelayed({ if (wantConnected && link == Link.IDLE) startScan() }, ms)
    }

    private fun attach(device: BluetoothDevice, name: String) {
        link = Link.CONNECTING
        status("Mi collego a $name…")
        gatt?.close()
        gatt = device.connectGatt(ctx, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            main.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    session++
                    chars.clear()
                    queue.clear(); busy = false
                    status("Collegato, leggo i canali…")
                    g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    handleDrop(g)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            main.post {
                val mainService = shortUuid(UUID.fromString("000000ff-0000-1000-8000-00805f9b34fb"))
                for (s in g.services) for (c in s.characteristics) {
                    val k = shortUuid(c.uuid)
                    if (!chars.containsKey(k) || shortUuid(s.uuid) == mainService) chars[k] = c
                }
                beginSession()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            main.post { opDone() }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) {
            main.post { opDone() }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, st: Int) {
            val k = shortUuid(c.uuid)
            main.post { handle(k, value); opDone() }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val k = shortUuid(c.uuid)
            main.post { handle(k, value) }
        }
    }

    private fun handleDrop(g: BluetoothGatt) {
        val wasReady = link == Link.READY
        val quickDrop = readyAt == 0L || SystemClock.elapsedRealtime() - readyAt < 10_000
        session++
        gestureToken++
        main.removeCallbacks(heartbeat)
        main.removeCallbacks(batteryPoll)
        exploring = false
        queue.clear(); busy = false
        chars.clear()
        speed = 0; turn = 0
        readyAt = 0
        link = Link.IDLE
        g.close()
        if (gatt == g) gatt = null
        status("Scollegato")
        if (wasReady) onEvent?.invoke(LooiEvent.Disconnected)
        if (wantConnected && quickDrop) {
            // Caduto subito dopo il collegamento: la prossima volta prova l'altro tipo di "stretta di mano".
            prefs.handshakeVariant = if (usedVariant == 1) 2 else 1
        }
        if (wantConnected) main.postDelayed({ startScan() }, 1500)
    }

    private fun beginSession() {
        if (!chars.containsKey("fed0")) {
            status("Questo dispositivo non sembra un LOOI")
            gatt?.disconnect()
            return
        }
        var variant = prefs.handshakeVariant.takeIf { it != 0 } ?: if (chars.containsKey("fef0")) 2 else 1
        if (variant == 2 && !chars.containsKey("fef0")) variant = 1
        usedVariant = variant
        status("Stretta di mano col robot…")
        val token = session
        fun later(ms: Long, block: () -> Unit) = main.postDelayed({ if (session == token) block() }, ms)

        if (variant == 2) {
            // Variante "con orario" (lazybodybuilder/Looi)
            subscribeAll()
            later(350) { write("feda", byteArrayOf(0x03)) }
            later(500) { write("fef0", timeString().toByteArray()) }
            later(650) { write("feda", byteArrayOf(0x81.toByte(), 0x01)) }
            later(950) { finishHandshake() }
        } else {
            // Variante classica (andrey-tut/LOOI-Robot)
            later(100) { write("feda", byteArrayOf(0x01)) }
            later(200) { subscribeAll() }
            later(500) { write("feda", byteArrayOf(0x03)) }
            later(700) { write("fed0", byteArrayOf(0, 0), withResponse = false); finishHandshake() }
        }
    }

    private fun timeString(): String =
        SimpleDateFormat("'A'yyyy MM dd HH mm ss", Locale.US).format(Date())

    private fun finishHandshake() {
        link = Link.READY
        readyAt = SystemClock.elapsedRealtime()
        status("Corpo collegato")
        main.removeCallbacks(heartbeat)
        main.post(heartbeat)
        main.removeCallbacks(batteryPoll)
        main.post(batteryPoll)
        setHead(prefs.headCenter)
        onEvent?.invoke(LooiEvent.Connected)
        val token = session
        val v = usedVariant
        main.postDelayed({ if (session == token && isReady) prefs.handshakeVariant = v }, 12_000)
    }

    private fun subscribeAll() {
        for ((k, c) in chars) {
            val p = c.properties
            if (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                enqueue(Op.Notify(k))
            }
        }
    }

    // ================= Coda operazioni =================

    private fun write(key: String, bytes: ByteArray, withResponse: Boolean = true) = enqueue(Op.Write(key, bytes, withResponse))

    private fun enqueue(op: Op) {
        queue.addLast(op)
        pump()
    }

    private fun opDone() {
        busy = false
        pump()
    }

    private fun pump() {
        unstick()
        if (busy) return
        val g = gatt ?: return
        while (queue.isNotEmpty()) {
            val op = queue.removeFirst()
            val started = when (op) {
                is Op.Write -> {
                    val c = chars[op.key] ?: continue
                    var type = if (op.withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    if (type == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT && c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0)
                        type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    if (type == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE && c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE == 0)
                        type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    val st = g.writeCharacteristic(c, op.bytes, type)
                    if (op.key == "fed0") {
                        when (st) {
                            android.bluetooth.BluetoothStatusCodes.SUCCESS -> { wheelWrites++; lastWheel = op.bytes.joinToString(" ") { "%02X".format(it) } }
                            android.bluetooth.BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> wheelBusy++
                            else -> wheelErrors++
                        }
                    }
                    if (st == android.bluetooth.BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY) {
                        // Il Bluetooth è ancora occupato: riprova tra poco invece di perdere il comando.
                        queue.addFirst(op)
                        main.postDelayed({ pump() }, 15)
                        return
                    }
                    if (st == android.bluetooth.BluetoothStatusCodes.SUCCESS) {
                        busy = true
                        busySince = SystemClock.elapsedRealtime()
                        // Le scritture "senza risposta" non sempre avvisano quando finiscono: sblocco rapido.
                        busyTimeout = if (type == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) 60L else 1500L
                        return
                    }
                    false
                }
                is Op.Notify -> {
                    val c = chars[op.key] ?: continue
                    g.setCharacteristicNotification(c, true)
                    val d = c.getDescriptor(CCCD) ?: continue
                    val v = if (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    g.writeDescriptor(d, v) == BluetoothGatt.GATT_SUCCESS
                }
                is Op.Read -> {
                    val c = chars[op.key] ?: continue
                    if (c.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0) continue
                    g.readCharacteristic(c)
                }
            }
            if (started) {
                busy = true
                busySince = SystemClock.elapsedRealtime()
                busyTimeout = 1500L
                return
            }
        }
    }

    private fun unstick() {
        if (busy && SystemClock.elapsedRealtime() - busySince > busyTimeout) busy = false
    }

    // ================= Battito: ripete il comando ruote ogni 50 ms =================

    private val heartbeat = object : Runnable {
        override fun run() {
            if (!isReady) return
            tick()
            heldHead?.let { if (++headTick % 6 == 0) write("fed1", byteArrayOf(it.toByte()), withResponse = false) }
            main.postDelayed(this, 50)
        }
    }

    private val batteryPoll = object : Runnable {
        override fun run() {
            if (!isReady) return
            enqueue(Op.Read("fed8"))
            main.postDelayed(this, 30_000)
        }
    }

    private val cliffOk get() = cliff.all { it != 0 }

    /**
     * A terra (mappa, navigazione): scendendo da un tappeto o passando una soglia i sensori anti-caduta vedono
     * "vuoto" per un attimo. Qui un bordo vale solo se dura più di 0,4 s; sul tavolo invece vale subito.
     */
    @Volatile var floorMode = false
        set(v) { if (field != v) Trace.log("MODO A TERRA = $v"); field = v }

    /** Stato in breve per il registro. */
    val debugState: String get() = "[cadute=${cliff.joinToString("")} sollevato=$lifted terra=$floorMode vel=$speed sterzo=$turn]"
    /** Prova mappa col laser: come [floorMode] ma non lo cambia la faccia. */
    @Volatile var mappingFloor = false
    /** Ultima volta che il laser della retrocamera ha visto il pavimento dietro: lì non c'è un gradino. */
    @Volatile var rearFloorAt = 0L
    private val onFloor get() = floorMode || mappingFloor
    private var cliffBadSince = 0L
    /** Pericolo per l'AVANTI: contano solo i sensori davanti (0, 1). Se a vedere "vuoto" sono solo quelli dietro
     *  (retro sospeso su un gradino o su un mobile basso) andare avanti è proprio il modo di scendere. */
    private val cliffDanger: Boolean
        get() = (cliff[0] == 0 || cliff[1] == 0) && (!onFloor || SystemClock.elapsedRealtime() - cliffBadSince > 400)
    private val rearDanger: Boolean
        get() {
            if (cliff[2] != 0 && cliff[3] != 0) return false
            val now = SystemClock.elapsedRealtime()
            // a terra, se il laser vede il pavimento dietro, il sensore che "vede vuoto" è il bordo di un tappeto
            if (mappingFloor && now - rearFloorAt < 300) return false
            return !onFloor || now - cliffBadSince > 400
        }
    /** Per la mappa: la retromarcia adesso è fermata dai sensori di caduta dietro. */
    val rearDangerNow get() = rearDanger

    private val frontBlocked: Boolean
        get() {
            val near = SystemClock.elapsedRealtime() - frontDistanceAt < 600 && (prefs.frontBrake && (frontDistance?.let { it in 1..44 } ?: false))
            return cliffDanger || near
        }

    private fun tick() {
        tickCount++
        val now = SystemClock.elapsedRealtime()
        if (now > motionDeadline) { speed = 0; turn = 0 }
        var s = speed
        var t = turn
        if (lifted) { s = 0; t = 0 }
        if (s > 0 && frontBlocked) s = 0
        if (s < 0 && rearDanger) s = 0
        if (s != 0 && t == 0) {
            val cmps = prefs.cmPerSec * abs(s) / max(10, prefs.calibSpeed).toDouble()
            val d = (if (s > 0) 1 else -1) * cmps * 0.05
            odometerCm += d
            if (localizedMapId != null) {
                val h = Math.toRadians(heading)
                poseX += d * kotlin.math.cos(h)
                poseY += d * kotlin.math.sin(h)
            }
        }
        val zero = s == 0 && t == 0
        // Fermo: manda "00 00" ogni 250 ms per tenere viva la connessione.
        if (zero && lastSentZero && tickCount % 5 != 0) return
        // Se il Bluetooth è occupato non accumula comandi vecchi (il prossimo battito tra 50 ms riprova).
        unstick()
        if (queue.isNotEmpty()) { pump(); return }
        if (busy) return
        write("fed0", byteArrayOf(clamp(s).toByte(), clamp(t).toByte()), withResponse = false)
        // Sperimentale: il canale FF02 ("boost") non è confermato dalla community.
        if (prefs.turbo && !zero && chars.containsKey("ff02")) write("ff02", byteArrayOf(clamp(s).toByte(), clamp(t).toByte()), withResponse = false)
        lastSentZero = zero
    }

    private fun clamp(v: Int) = max(-127, min(127, v))

    // ================= Comandi =================

    /** Muove per un po'. speed e turn da -127 a 127 (turn positivo = sinistra). */
    fun move(speed: Int, turn: Int, seconds: Double, raw: Boolean = false) {
        // raw = gesti (balli ecc.) con potenza propria; altrimenti limitato dalla velocità massima scelta
        val cap = if (raw) 127 else max(10, min(127, prefs.maxSpeed))
        this.speed = max(-cap, min(cap, speed))
        this.turn = max(-cap, min(cap, if (prefs.invertTurn) -turn else turn))
        motionDeadline = SystemClock.elapsedRealtime() + (max(0.05, min(seconds, 60.0)) * 1000).toLong()
    }

    fun stop() {
        gestureToken++
        exploring = false
        speed = 0; turn = 0
        motionDeadline = 0
    }

    /** 0 = testa in su, 255 = in giù. */
    fun setHead(v: Int) {
        Trace.log("TESTA → $v")
        lastHead = max(0, min(255, v))
        write("fed1", byteArrayOf(lastHead.toByte()), withResponse = false)
    }

    @Volatile private var lastHead = 135
    /** Testa "bloccata" su una posizione: il battito la rimanda ogni 0,3 s finché non si rilascia (null). */
    @Volatile var heldHead: Int? = null; private set
    private var headTick = 0

    /** Porta la testa a [v] a piccoli passi (come trascinando il cursore) e la tiene lì. */
    suspend fun holdHead(v: Int) {
        val target = max(0, min(255, v))
        Trace.log("TESTA tenuta → $target (da $lastHead)")
        var cur = lastHead
        while (cur != target) {
            cur = if (target > cur) min(target, cur + 12) else max(target, cur - 12)
            write("fed1", byteArrayOf(cur.toByte()), withResponse = false)
            kotlinx.coroutines.delay(50)
        }
        lastHead = target
        heldHead = target
        kotlinx.coroutines.delay(800)
    }

    fun releaseHead() { heldHead = null }

    fun setLight(level: Int) = write("fed2", byteArrayOf(max(0, min(255, level)).toByte()))

    /** seconds: durata per i movimenti (avanti, indietro, giri, esplora); null = durata predefinita. */
    /** Secondi necessari per percorrere tanti cm alla velocità massima attuale (in base alla calibrazione). */
    fun secondsForCm(cm: Double): Double {
        val top = max(10, min(127, prefs.maxSpeed))
        val cmps = prefs.cmPerSec * top / max(10, prefs.calibSpeed).toFloat()
        return (abs(cm) / max(1f, cmps)).coerceIn(0.05, 60.0)
    }

    /** Secondi necessari per girare di tanti gradi (in base alla calibrazione). */
    fun secondsForDeg(deg: Double): Double = (abs(deg) / max(5f, prefs.degPerSec)).coerceIn(0.05, 30.0)

    /**
     * seconds: durata; cm: distanza (avanti/indietro); deg: angolo (giri). Se non c'è niente, durata predefinita.
     */
    /** Ultima distanza/angolo richiesti, per poterli correggere ("hai fatto solo 21 cm"). */
    var lastCmRequest: Double? = null; private set
    var lastDegRequest: Double? = null; private set

    /** Corregge la calibrazione: chiesti [requested] cm, fatti davvero [actual]. */
    fun correctDistance(actual: Double): Boolean {
        val req = lastCmRequest ?: return false
        if (actual <= 0) return false
        prefs.cmPerSec = (prefs.cmPerSec * actual / req).toFloat().coerceIn(1f, 200f)
        lastCmRequest = null
        return true
    }

    fun correctTurn(actual: Double): Boolean {
        val req = lastDegRequest ?: return false
        if (actual <= 0) return false
        if (hasGyro) prefs.gyroScale = (prefs.gyroScale * req / actual).toFloat().coerceIn(0.3f, 3f)
        else prefs.degPerSec = (prefs.degPerSec * actual / req).toFloat().coerceIn(5f, 1000f)
        lastDegRequest = null
        return true
    }

    // ================= Giri precisi col giroscopio del telefono =================
    // Il telefono gira insieme al robot: il giroscopio misura di quanti gradi ha girato davvero.

    private val sensors = ctx.getSystemService(SensorManager::class.java)
    private val gyroSensor: Sensor? = sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gravitySensor: Sensor? = sensors?.getDefaultSensor(Sensor.TYPE_GRAVITY)
    val hasGyro get() = gyroSensor != null && prefs.useGyro
    @Volatile private var yaw = 0.0              // gradi girati (attorno alla verticale)
    @Volatile private var up = floatArrayOf(0f, 0f, 9.81f) // direzione "su" in coordinate del telefono
    /** Copia della direzione "su" (sensore di gravità, valida col giroscopio acceso): confrontandola si vede se il robot si inclina. */
    val gravityNow: FloatArray get() = up.copyOf()
    private var lastGyroNs = 0L
    private var gyroOn = false
    var lastTurnMeasured: Double? = null; private set
    /** L'ultimo [turnDegrees] con stallMs > 0 si è fermato perché non girava (incastrato o sollevato). */
    @Volatile var lastTurnStuck = false; private set

    private val gyroListener = object : SensorEventListener {
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        override fun onSensorChanged(e: SensorEvent) {
            when (e.sensor.type) {
                Sensor.TYPE_GRAVITY -> up = e.values.copyOf()
                Sensor.TYPE_GYROSCOPE -> {
                    if (lastGyroNs != 0L) {
                        val dt = (e.timestamp - lastGyroNs) / 1e9
                        val gn = kotlin.math.sqrt((up[0] * up[0] + up[1] * up[1] + up[2] * up[2]).toDouble()).coerceAtLeast(1e-3)
                        // velocità di rotazione attorno alla verticale, qualunque sia l'inclinazione del telefono
                        val rate = (e.values[0] * up[0] + e.values[1] * up[1] + e.values[2] * up[2]) / gn
                        if (dt in 0.0..0.2) {
                            val d = Math.toDegrees(rate * dt)
                            yaw += d
                            heading += d / prefs.gyroScale
                        }
                    }
                    lastGyroNs = e.timestamp
                }
            }
        }
    }

    private fun gyroStart() {
        if (gyroOn) return
        gyroOn = true
        lastGyroNs = 0L
        gravitySensor?.let { sensors?.registerListener(gyroListener, it, SensorManager.SENSOR_DELAY_GAME) }
        gyroSensor?.let { sensors?.registerListener(gyroListener, it, SensorManager.SENSOR_DELAY_FASTEST) }
    }

    /** Direzione assoluta in gradi (sinistra = positivo) da quando è stata accesa la bussola. */
    @Volatile var heading = 0.0; private set
    private var keepGyro = false

    val headCenter get() = prefs.headCenter

    /**
     * Quanto è inclinato il telefono: componente "su" lungo l'asse che esce dallo schermo (-1..1).
     * 0 = schermo verticale (retrocamera orizzontale). Valido mentre il giroscopio è acceso.
     */
    val screenTilt: Double get() {
        val g = kotlin.math.sqrt((up[0] * up[0] + up[1] * up[1] + up[2] * up[2]).toDouble()).coerceAtLeast(1e-3)
        return up[2] / g
    }

    /** Tiene acceso il giroscopio (per la mappa): la direzione si accumula da qui. */
    fun startHeading() { keepGyro = true; heading = 0.0; gyroStart() }
    fun stopHeading() { keepGyro = false; if (!turning) gyroStop() }

    // ---- Posizione nella mappa (dopo una mappatura o "sei alla partenza") ----
    @Volatile var poseX = 0.0; private set
    @Volatile var poseY = 0.0; private set
    /** Id della mappa in cui sa dove si trova (null = non lo sa). */
    @Volatile var localizedMapId: String? = null; private set

    /** Da adesso sa dove si trova: (x, y) in cm nella mappa; la direzione è quella del giroscopio. */
    fun localize(mapId: String, x: Double, y: Double, resetHeading: Boolean = false) {
        if (resetHeading) startHeading() else { keepGyro = true; gyroStart() }
        poseX = x; poseY = y
        localizedMapId = mapId
    }

    /** Imposta la direzione nel sistema della mappa (dopo essersi orientato da solo). */
    fun setMapHeading(v: Double) { heading = v }

    fun forgetPose() {
        localizedMapId = null
        keepGyro = false
        if (!turning) gyroStop()
    }

    /** Contachilometri: cm percorsi in linea retta (avanti +, indietro -), stimati dalla calibrazione. */
    @Volatile var odometerCm = 0.0
    var turning = false; private set
    val moving get() = turning || SystemClock.elapsedRealtime() < motionDeadline

    private fun gyroStop() {
        if (!gyroOn || keepGyro) return
        gyroOn = false
        sensors?.unregisterListener(gyroListener)
    }

    /**
     * Gira esattamente di [deg] gradi misurandoli col giroscopio; rallenta vicino all'obiettivo.
     * [tolDeg] = errore accettato prima delle correzioni fini. [stallMs] > 0: se il giroscopio non vede girare per
     * tanto tempo (anche dopo aver aumentato la potenza) si arrende subito invece di aspettare il timeout.
     */
    fun turnDegrees(deg: Double, right: Boolean, tolDeg: Double = 1.5, stallMs: Long = 0L) {
        if (!isReady) return
        stop()
        lastTurnStuck = false
        val token = gestureToken
        val target = abs(deg) * prefs.gyroScale          // in unità del giroscopio
        val sign = if (right) -1 else 1
        turning = true
        gyroStart()
        val startMs = SystemClock.elapsedRealtime()
        val timeoutMs = (target / 15.0 * 1000).toLong() + 6000
        var phase = 0              // 0 = giro principale, 1 = assestamento, 2 = correzione fine
        var yawSign = 0            // verso in cui il giroscopio vede girare questo comando
        var boost = 0              // potenza in più se è "inchiodato" (attrito, tappeto)
        var lastProgress = 0.0
        var lastProgressAt = startMs
        var settleUntil = 0L
        var corrections = 0
        var stoppedAt = 0.0
        var moveRef = 0.0          // progresso all'ultimo movimento vero (l'aumento di potenza non conta)
        var lastMoveAt = startMs
        main.postDelayed(object : Runnable {
            override fun run() {
                if (gestureToken != token || !isReady) { turning = false; gyroStop(); return }
                val now = SystemClock.elapsedRealtime()
                if (yawSign == 0 && abs(yaw) > 3) yawSign = if (yaw > 0) 1 else -1
                val progress = if (yawSign == 0) abs(yaw) else yaw * yawSign   // quanto ha girato nel verso giusto
                when (phase) {
                    0 -> {
                        val remaining = target - progress - prefs.turnOvershoot
                        if (progress - moveRef > 1.0) { moveRef = progress; lastMoveAt = now }
                        val stalled = stallMs > 0 && (now - lastMoveAt > stallMs || lifted)
                        if (remaining <= 0 || now - startMs > timeoutMs || stalled) {
                            speed = 0; turn = 0; motionDeadline = 0
                            stoppedAt = progress
                            if (stalled) {
                                lastTurnStuck = true
                                Trace.log("GIRO bloccato dopo ${"%.1f".format(progress / prefs.gyroScale)}° (${if (lifted) "sollevato" else "fermo da $stallMs ms"})")
                            }
                            phase = 1; settleUntil = now + 400
                        } else {
                            // se non avanza per 300 ms aumenta la potenza (si era inchiodato)
                            if (progress - lastProgress > 0.8) { lastProgress = progress; lastProgressAt = now; if (boost > 0) boost -= 1 }
                            else if (now - lastProgressAt > 300) { boost = (boost + 8).coerceAtMost(50); lastProgressAt = now }
                            val base = when {
                                remaining < 15 -> (TURN_POWER * 0.8).toInt()
                                remaining < 50 -> TURN_POWER
                                else -> (TURN_POWER * 1.4).toInt()
                            }
                            move(0, sign * (base + boost).coerceAtMost(110), 0.2, raw = true)
                        }
                    }
                    1 -> if (now >= settleUntil) {
                        if (corrections == 0 && !lastTurnStuck) {
                            // impara quanto "scivola" dopo lo stop (non se era incastrato: lì non scivola)
                            val slide = (progress - stoppedAt).coerceIn(0.0, 40.0)
                            prefs.turnOvershoot = (prefs.turnOvershoot * 0.6f + slide.toFloat() * 0.4f)
                        }
                        val err = target - progress   // >0 manca ancora, <0 è andato oltre
                        if (abs(err) <= tolDeg * prefs.gyroScale || corrections >= 5 || yawSign == 0 || lastTurnStuck) {
                            lastTurnMeasured = progress / prefs.gyroScale
                            Trace.log("GIRO chiesto=${(target / prefs.gyroScale).toInt()} fatto=${"%.1f".format(progress / prefs.gyroScale)} correzioni=$corrections${if (lastTurnStuck) " BLOCCATO" else ""}")
                            turning = false
                            gyroStop()
                            return
                        }
                        // correzione fine: un colpetto nel verso giusto (all'indietro se è andato oltre)
                        corrections++
                        val dir = if (err > 0) sign else -sign
                        val p = (34 + abs(err) * 1.5).toInt().coerceIn(34, 60)
                        move(0, dir * p, (0.06 + abs(err) / 120.0).coerceAtMost(0.25), raw = true)
                        phase = 2; settleUntil = now + 450
                    }
                    2 -> if (now >= settleUntil) { phase = 1; settleUntil = now }
                }
                main.postDelayed(this, 20)
            }
        }, 60)
        // azzera dopo aver avviato i sensori
        yaw = 0.0
    }

    fun play(g: Gesture, seconds: Double? = null, cm: Double? = null, deg: Double? = null) {
        if (seconds == null) {
            if (cm != null && (g == Gesture.FORWARD || g == Gesture.BACK)) lastCmRequest = cm
            if (g == Gesture.TURN_LEFT || g == Gesture.TURN_RIGHT || g == Gesture.SPIN)
                lastDegRequest = deg ?: if (g == Gesture.SPIN) 360.0 else 90.0
        }
        if (!isReady) return
        stop()
        val token = gestureToken
        val c = prefs.headCenter
        val steps = ArrayList<Pair<Long, () -> Unit>>()
        var t = 0L
        fun head(v: Int, after: Long) { t += after; steps += t to { setHead(v) } }
        fun drive(s: Int, tr: Int, dur: Double, after: Long) { t += after; steps += t to { move(s, tr, dur, raw = true) } }
        val top = max(10, min(127, prefs.maxSpeed))

        when (g) {
            Gesture.YES -> { for (i in 0 until 3) { head(max(0, c - 70), if (i == 0) 0 else 260); head(min(255, c + 70), 260) }; head(c, 260) }
            Gesture.NO -> { drive(0, 60, .2, 0); drive(0, -60, .2, 250); drive(0, 60, .2, 250); drive(0, -60, .2, 250) }
            Gesture.LOOK_AROUND -> { head(c - 80, 0); drive(0, 45, .4, 300); drive(0, -45, .8, 650); drive(0, 45, .4, 1000); head(c + 60, 500); head(c, 500) }
            Gesture.DANCE -> {
                // dimenata a destra e sinistra con la testa che ondeggia
                for (i in 0 until 4) { drive(0, if (i % 2 == 0) 90 else -90, .35, if (i == 0) 0 else 420); head(if (i % 2 == 0) c - 60 else c + 50, 30) }
                // avanti-indietro a ritmo
                for (i in 0 until 4) { drive(if (i % 2 == 0) 60 else -60, 0, .25, if (i == 0) 450 else 340); head(if (i % 2 == 0) c - 40 else c + 40, 30) }
                // piroetta finale
                drive(0, 100, 1.3, 450); head(c - 70, 200); head(c, 900)
            }
            Gesture.WIGGLE -> for (i in 0 until 4) drive(0, if (i % 2 == 0) 70 else -70, .2, if (i == 0) 0 else 250)
            Gesture.SPIN -> if (seconds == null && hasGyro) { turnDegrees(deg ?: 360.0, right = false); return }
                            else drive(0, TURN_POWER, seconds ?: secondsForDeg(deg ?: 360.0), 0)
            Gesture.FORWARD -> drive(top, 0, seconds ?: cm?.let { secondsForCm(it) } ?: 3.0, 0)
            Gesture.BACK -> drive(-top, 0, seconds ?: cm?.let { secondsForCm(it) } ?: 2.0, 0)
            Gesture.TURN_LEFT -> if (seconds == null && hasGyro) { turnDegrees(deg ?: 90.0, right = false); return }
                                 else drive(0, TURN_POWER, seconds ?: secondsForDeg(deg ?: 90.0), 0)
            Gesture.TURN_RIGHT -> if (seconds == null && hasGyro) { turnDegrees(deg ?: 90.0, right = true); return }
                                  else drive(0, -TURN_POWER, seconds ?: secondsForDeg(deg ?: 90.0), 0)
            Gesture.LOOK_UP -> { head(max(0, c - 100), 0); head(c, 2500) }
            Gesture.LOOK_DOWN -> { head(min(255, c + 90), 0); head(c, 2500) }
            Gesture.EXCITED -> { drive(70, 0, .18, 0); drive(-70, 0, .18, 230); drive(70, 0, .18, 230); drive(-70, 0, .18, 230); head(c - 60, 100); head(c, 300) }
            Gesture.REST -> head(min(255, c + 90), 0)
            Gesture.CENTER -> head(c, 0)
            Gesture.EXPLORE -> { explore((seconds ?: 120.0).toInt()); return }
            Gesture.SCOUT, Gesture.MUSIC, Gesture.MAP, Gesture.HOUSE -> return // gestiti dall'app (fotocamera / microfono)
        }
        for ((at, action) in steps) main.postDelayed({ if (gestureToken == token && isReady) action() }, at)
    }

    // ================= Esplorazione semplice =================
    // Va dritto; se trova un bordo o un ostacolo fa retromarcia e gira a caso. (La mappa arriva nella fase 2.)

    private enum class Ex { FORWARD, BACKING, TURNING }
    private var exState = Ex.FORWARD
    private var exUntil = 0L
    private var exEnd = 0L

    fun explore(seconds: Int) {
        if (!isReady) return
        stop()
        exploring = true
        exState = Ex.FORWARD
        exEnd = SystemClock.elapsedRealtime() + seconds * 1000L
        exUntil = SystemClock.elapsedRealtime() + Random.nextLong(2000, 4000)
        setHead(min(255, prefs.headCenter + 25))
        val token = gestureToken
        val loop = object : Runnable {
            override fun run() {
                if (!exploring || gestureToken != token || !isReady || lifted) { endExplore(); return }
                val now = SystemClock.elapsedRealtime()
                if (now > exEnd) { endExplore(); return }
                when (exState) {
                    Ex.FORWARD -> when {
                        frontBlocked -> { exState = Ex.BACKING; exUntil = now + 450; move(-26, 0, .45) }
                        now > exUntil -> { exState = Ex.TURNING; exUntil = now + Random.nextLong(300, 900); turnDir = if (Random.nextBoolean()) 1 else -1 }
                        else -> move(max(25, (prefs.maxSpeed * 0.7).toInt()), 0, .3)
                    }
                    Ex.BACKING -> if (now > exUntil) { exState = Ex.TURNING; exUntil = now + Random.nextLong(500, 1200); turnDir = if (Random.nextBoolean()) 1 else -1 }
                    Ex.TURNING -> if (now > exUntil) { exState = Ex.FORWARD; exUntil = now + Random.nextLong(2000, 4000) } else move(0, 40 * turnDir, .25)
                }
                main.postDelayed(this, 100)
            }
        }
        main.post(loop)
    }

    private var turnDir = 1

    private fun endExplore() {
        if (!exploring) return
        exploring = false
        speed = 0; turn = 0
        setHead(prefs.headCenter)
    }

    // ================= Sensori =================

    private fun handle(key: String, b: ByteArray) {
        if (b.isEmpty()) return
        if (key == "fed9") lastSensor = b.joinToString(" ") { "%02X".format(it) }
        val u = b.map { it.toInt() and 0xFF }
        if (key == "fed8") {
            battery = u[0]
            if (u.size >= 2) charging = u[1] == 1
            return
        }
        if (key != "fed9") return
        when (u[0]) {
            0x05 -> if (u.size == 1) onEvent?.invoke(LooiEvent.Docked(true))
            0x06 -> if (u.size == 1) onEvent?.invoke(LooiEvent.Docked(false))
            0x01 -> if (u.size >= 5) updateCliff(intArrayOf(u[1], u[2], u[3], u[4]))
            0x09 -> if (u.size >= 2 && u[1] == 1) onEvent?.invoke(LooiEvent.TouchLeft)
            0x0A -> if (u.size >= 2 && u[1] == 1) onEvent?.invoke(LooiEvent.TouchRight)
            0x12 -> {
                val now = SystemClock.elapsedRealtime()
                if (now - lastFrontTouch > 1500) onEvent?.invoke(LooiEvent.TouchFront)
                lastFrontTouch = now
            }
            0x0B -> if (u.size >= 2) charging = u[1] == 1
            0x0E -> if (u.size >= 3) {
                frontDistance = u[1] or (u[2] shl 8)
                frontDistanceAt = SystemClock.elapsedRealtime()
            }
        }
    }

    private var allZeroSince = 0L

    private fun updateCliff(c: IntArray) {
        val wasOk = cliffOk
        val wasLifted = lifted
        val moving = SystemClock.elapsedRealtime() < motionDeadline
        cliff = c
        val now = SystemClock.elapsedRealtime()
        if (!cliffOk) { if (cliffBadSince == 0L) { cliffBadSince = now; Trace.log("SENSORI CADUTA ${c.joinToString("")} (in movimento=$moving)") } } else if (cliffBadSince != 0L) { Trace.log("SENSORI CADUTA ok dopo ${now - cliffBadSince} ms"); cliffBadSince = 0L }
        val allZero = c.all { it == 0 }
        if (allZero && !wasLifted) {
            if (onFloor) {
                // a terra: "sollevato" solo se dura più di mezzo secondo (non per un gradino o il bordo del tappeto)
                if (allZeroSince == 0L) {
                    allZeroSince = now
                    main.postDelayed({
                        if (allZeroSince != 0L && cliff.all { it == 0 } && !lifted) {
                            lifted = true; stop(); localizedMapId = null; Trace.log("SOLLEVATO"); onEvent?.invoke(LooiEvent.Lifted)
                        }
                    }, 550)
                }
                return
            }
            lifted = true
            stop()
            localizedMapId = null // sollevato: non sa più dove si trova
            onEvent?.invoke(LooiEvent.Lifted)
            return
        }
        if (!allZero) allZeroSince = 0L
        if (wasLifted && !allZero) lifted = false
        // rimesso giù: basta che un sensore veda il pavimento (sul tappeto non sempre lo vedono tutti)
        if (wasLifted && !allZero) {
            Trace.log("RIMESSO GIÙ ${c.joinToString("")}")
            onEvent?.invoke(LooiEvent.PutDown)
        } else if (!allZero && !cliffOk && wasOk && moving && !onFloor) {
            if (speed > 0) speed = 0
            if (!exploring) onEvent?.invoke(LooiEvent.Edge)
        }
    }

    companion object {
        /** Potenza di sterzo dei comandi "gira" (la calibrazione dei gradi vale per questa). */
        const val TURN_POWER = 45

        @Volatile private var instance: LooiBle? = null

        /** Un solo collegamento per tutta l'app (faccia e telecomando usano lo stesso robot). */
        fun get(ctx: Context): LooiBle = instance ?: synchronized(this) {
            instance ?: LooiBle(ctx.applicationContext, Prefs(ctx.applicationContext)).also { instance = it }
        }

        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        fun shortUuid(u: UUID): String {
            val s = u.toString().lowercase()
            return if (s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805f9b34fb")) s.substring(4, 8) else s
        }
    }
}
