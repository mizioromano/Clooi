package com.mizio.clooi

import android.content.Context
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.util.Base64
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
import kotlin.math.sqrt

/**
 * L'attenzione di Clooi, sempre accesa e tutta sul telefono (gratis):
 * - vede i visi con la fotocamera frontale (ML Kit) e li segue con lo sguardo;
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
    /** Arriva qualcuno dopo almeno [absentMs] senza visi: immagine del momento. */
    var onArrival: (suspend (img: String) -> Unit)? = null
    var onBump: (() -> Unit)? = null
    var onDark: (() -> Unit)? = null
    var onLight: (() -> Unit)? = null

    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder().setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST).build())
    private val sensors = ctx.getSystemService(SensorManager::class.java)
    private var job: Job? = null
    @Volatile var lastFaceAt = 0L; private set
    var absentMs = 5 * 60_000L
    private var lastBump = 0L
    private var dark = false
    private var darkSince = 0L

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
                delay(1500)
                if (!canWatch()) continue
                val img = try { frontFrame() } catch (_: Exception) { null } ?: continue
                val faces = detect(img)
                if (faces == null || faces.isEmpty()) { onNoFace?.invoke(); continue }
                val now = SystemClock.elapsedRealtime()
                val wasAbsent = lastFaceAt == 0L || now - lastFaceAt > absentMs
                lastFaceAt = now
                val (x, y, size) = faces.maxBy { it.third }
                onFace?.invoke(x, y, size)
                if (wasAbsent) try { onArrival?.invoke(img) } catch (_: Exception) {}
            }
        }
    }

    fun stop() {
        job?.cancel()
        sensors?.unregisterListener(listener)
    }

    /** Visi trovati: posizione del centro (-1..1) e grandezza relativa. */
    private suspend fun detect(b64: String): List<Triple<Float, Float, Float>>? {
        val bytes = Base64.decode(b64, Base64.NO_WRAP)
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return suspendCancellableCoroutine { cont ->
            detector.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { list ->
                    cont.resume(list.map { f ->
                        val b = f.boundingBox
                        Triple(b.centerX() / bmp.width.toFloat() * 2 - 1, b.centerY() / bmp.height.toFloat() * 2 - 1,
                            b.width() / bmp.width.toFloat())
                    })
                }
                .addOnFailureListener { cont.resume(null) }
        }
    }

    /** C'è un viso adesso? (per salvare la foto quando ti presenti) */
    suspend fun hasFace(img: String): Boolean = detect(img)?.isNotEmpty() == true
}
