package com.mizio.clooi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.util.Base64
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * L'attenzione di Clooi, sempre accesa e tutta sul telefono (gratis):
 * - vede i visi con la fotocamera frontale (ML Kit), li segue con lo sguardo e capisce se sorridi;
 * - riconosce i gesti della mano (MediaPipe): saluto, pollice su/giù, palmo aperto, pugno, vittoria…;
 * - quando arriva qualcuno dopo un po' di assenza avvisa (per riconoscerlo e salutarlo);
 * - sente gli urti con l'accelerometro mentre si muove;
 * - si accorge di quando si spegne o si accende la luce.
 */
class Watcher(
    ctx: Context,
    private val scope: CoroutineScope,
    private val frontFrame: suspend () -> String?,
    private val canWatch: () -> Boolean,
    private val isMovingStraight: () -> Boolean
) {
    var onFace: ((x: Float, y: Float, size: Float) -> Unit)? = null
    var onNoFace: (() -> Unit)? = null
    /** Probabilità che il viso principale sorrida (0..1). */
    var onSmile: ((Float) -> Unit)? = null
    /** Gesto della mano: saluto, pollice_su, pollice_giu, palmo, pugno, vittoria, indice_su, ti_amo. */
    var onHand: ((gesture: String) -> Unit)? = null
    /** Arriva qualcuno dopo almeno [absentMs] senza visi: immagine del momento. */
    var onArrival: (suspend (img: String) -> Unit)? = null
    var onBump: (() -> Unit)? = null
    var onDark: (() -> Unit)? = null
    var onLight: (() -> Unit)? = null

    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder().setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL).build())

    private var handsError = ""
    private val hands: GestureRecognizer? = try {
        GestureRecognizer.createFromOptions(ctx, GestureRecognizer.GestureRecognizerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("gesture_recognizer.task").build())
            .setRunningMode(RunningMode.IMAGE)
            .setNumHands(1)
            .build())
    } catch (e: Throwable) { handsError = (e.message ?: e.javaClass.simpleName).take(80); null }
    val handsAvailable get() = hands != null

    private val sensors = ctx.getSystemService(SensorManager::class.java)
    private var job: Job? = null
    @Volatile var lastFaceAt = 0L; private set
    var absentMs = 5 * 60_000L
    private var lastBump = 0L
    private var dark = false
    private var darkSince = 0L

    /** Ultimo gesto della mano visto (per giochi tipo sasso-carta-forbici). */
    @Volatile var lastHand = ""; private set
    @Volatile var lastHandSeen = 0L; private set
    private val palmXs = ArrayList<Pair<Long, Float>>()
    private var handSeenAt = 0L
    private var pendingGesture = ""
    private val handFired = HashMap<String, Long>()
    // ---- per la diagnostica ("Mostra cosa sente e vede")
    @Volatile private var dbgFaces = 0
    @Volatile private var dbgHand = "—"
    @Volatile private var dbgFrames = 0
    val debug: String get() = "👁 visi $dbgFaces · ✋ " + (if (hands == null) "mani: $handsError" else dbgHand) + " · fotogrammi $dbgFrames"

    /** Gioco in corso: guarda la mano più spesso. */
    @Volatile var eager = false

    private val listener = object : SensorEventListener {
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        override fun onSensorChanged(e: SensorEvent) {
            when (e.sensor.type) {
                Sensor.TYPE_LINEAR_ACCELERATION -> {
                    val m = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
                    val now = SystemClock.elapsedRealtime()
                    if (m > 9f && isMovingStraight() && now - lastBump > 4000) { lastBump = now; onBump?.invoke() }
                }
                Sensor.TYPE_LIGHT -> {
                    val lux = e.values[0]
                    val now = SystemClock.elapsedRealtime()
                    if (!dark && lux < 4f) {
                        if (darkSince == 0L) darkSince = now
                        if (now - darkSince > 20_000) { dark = true; onDark?.invoke() }
                    } else if (lux >= 4f) darkSince = 0L
                    if (dark && lux > 40f) { dark = false; onLight?.invoke() }
                }
            }
        }
    }

    fun start() {
        sensors?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let { sensors.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }
        sensors?.getDefaultSensor(Sensor.TYPE_LIGHT)?.let { sensors.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL) }
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                // se c'è una mano in vista (o un gioco) guarda più spesso, per capire i saluti
                val fast = eager || SystemClock.elapsedRealtime() - handSeenAt < 5000
                delay(if (fast) 300 else 1200)
                if (!canWatch() && !eager) continue
                val img = try { frontFrame() } catch (_: Exception) { null } ?: continue
                val bytes = Base64.decode(img, Base64.NO_WRAP)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                dbgFrames++
                checkHands(bmp)
                val faces = detect(bmp)
                dbgFaces = faces?.size ?: 0
                if (faces == null || faces.isEmpty()) { onNoFace?.invoke(); continue }
                val now = SystemClock.elapsedRealtime()
                val wasAbsent = lastFaceAt == 0L || now - lastFaceAt > absentMs
                lastFaceAt = now
                val f = faces.maxBy { it.size }
                onFace?.invoke(f.x, f.y, f.size)
                f.smile?.let { onSmile?.invoke(it) }
                if (wasAbsent && !eager) try { onArrival?.invoke(img) } catch (_: Exception) {}
            }
        }
    }

    fun stop() {
        job?.cancel()
        sensors?.unregisterListener(listener)
    }

    data class FaceInfo(val x: Float, val y: Float, val size: Float, val smile: Float?)

    /** Visi trovati: posizione del centro (-1..1), grandezza relativa e sorriso. */
    private suspend fun detect(bmp: Bitmap): List<FaceInfo>? = suspendCancellableCoroutine { cont ->
        detector.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { list ->
                cont.resume(list.map { f ->
                    val b = f.boundingBox
                    FaceInfo(b.centerX() / bmp.width.toFloat() * 2 - 1, b.centerY() / bmp.height.toFloat() * 2 - 1,
                        b.width() / bmp.width.toFloat(), f.smilingProbability)
                })
            }
            .addOnFailureListener { cont.resume(null) }
    }

    /** C'è un viso adesso? (per salvare la foto quando ti presenti) */
    suspend fun hasFace(img: String): Boolean {
        val bytes = Base64.decode(img, Base64.NO_WRAP)
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
        return detect(bmp)?.isNotEmpty() == true
    }

    /** Gesti della mano; il saluto è il palmo aperto che oscilla a destra e sinistra. */
    private fun checkHands(bmp: Bitmap) {
        val h = hands ?: return
        val res = try { h.recognize(BitmapImageBuilder(bmp).build()) } catch (_: Exception) { return }
        val g = res.gestures().firstOrNull()?.firstOrNull()
        if (g == null) { dbgHand = "nessuna mano"; return }
        dbgHand = "${g.categoryName()} ${(g.score() * 100).toInt()}%"
        val lm = res.landmarks().firstOrNull()?.firstOrNull()
        val now = SystemClock.elapsedRealtime()
        handSeenAt = now
        if (g.score() < 0.45f) return
        val name = when (g.categoryName()) {
            "Open_Palm" -> "palmo"; "Closed_Fist" -> "pugno"; "Thumb_Up" -> "pollice_su"; "Thumb_Down" -> "pollice_giu"
            "Victory" -> "vittoria"; "Pointing_Up" -> "indice_su"; "ILoveYou" -> "ti_amo"; else -> return
        }
        lastHand = name; lastHandSeen = now
        if (name == "palmo" && lm != null) {
            palmXs += now to lm.x()
            palmXs.removeAll { now - it.first > 3000 }
            var turns = 0; var dir = 0
            for (i in 1 until palmXs.size) {
                val d = palmXs[i].second - palmXs[i - 1].second
                if (abs(d) < 0.04f) continue
                val nd = if (d > 0) 1 else -1
                if (dir != 0 && nd != dir) turns++
                dir = nd
            }
            if (turns >= 2) { palmXs.clear(); fire("saluto", now); return }
        }
        // gesti molto chiari valgono subito, gli altri devono ripetersi 2 volte di fila
        if (g.score() >= 0.7f || name == pendingGesture) fire(name, now) else pendingGesture = name
    }

    private fun fire(name: String, now: Long) {
        if (now - (handFired[name] ?: 0L) < 4000) return
        handFired[name] = now
        pendingGesture = ""
        onHand?.invoke(name)
    }
}
