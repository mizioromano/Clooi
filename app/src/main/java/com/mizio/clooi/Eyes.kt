package com.mizio.clooi

import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.max

/**
 * Gli occhi veri: fotocamera frontale (dalla parte della faccia) o posteriore (più precisa, per la mappa).
 * Con la posteriore usa anche la messa a fuoco automatica come "metro" per la distanza al centro dell'inquadratura.
 */
@OptIn(ExperimentalCamera2Interop::class)
class Eyes(private val activity: ComponentActivity) {
    private var capture: ImageCapture? = null
    private var camera: Camera? = null
    private var boundBack: Boolean? = null
    private val analysisExec = Executors.newSingleThreadExecutor()

    @Volatile private var focusDiopters: Float? = null
    @Volatile private var afState: Int? = null
    private var focusCalibrated = false

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { focusDiopters = it }
            result.get(CaptureResult.CONTROL_AF_STATE)?.let { afState = it }
        }
    }

    private suspend fun ensureBound(back: Boolean): ImageCapture? {
        if (boundBack == back) capture?.let { return it }
        return suspendCancellableCoroutine { cont ->
            val future = ProcessCameraProvider.getInstance(activity)
            future.addListener({
                try {
                    val provider = future.get()
                    val icB = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    Camera2Interop.Extender(icB).setSessionCaptureCallback(captureCallback)
                    val ic = icB.build()
                    // flusso continuo (senza mostrarlo) così la messa a fuoco lavora sempre
                    val anB = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    Camera2Interop.Extender(anB).setSessionCaptureCallback(captureCallback)
                    anB.setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    val an = anB.build().also { it.setAnalyzer(analysisExec) { img -> onFrame(img) } }
                    val want = if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                    val selector = if (provider.hasCamera(want)) want else if (back) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                    provider.unbindAll()
                    val cam = provider.bindToLifecycle(activity, selector, ic, an)
                    camera = cam
                    capture = ic
                    boundBack = back
                    Trace.log("CAMERA ${if (back) "POSTERIORE" else "FRONTALE"} (${if (selector == CameraSelector.DEFAULT_BACK_CAMERA) "retro" else "frontale"} collegata)")
                    focusDiopters = null
                    focusCalibrated = try {
                        Camera2CameraInfo.from(cam.cameraInfo)
                            .getCameraCharacteristic(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) !=
                            CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED
                    } catch (_: Exception) { false }
                    cont.resume(ic)
                } catch (_: Exception) {
                    cont.resume(null)
                }
            }, ContextCompat.getMainExecutor(activity))
        }
    }

    /**
     * Distanza (cm) di ciò che c'è al centro dell'inquadratura posteriore, dalla messa a fuoco automatica.
     * null se la fotocamera non dà distanze affidabili. Valori grandi = lontano/infinito.
     */
    suspend fun focusDistanceCm(): Double? {
        ensureBound(back = true) ?: return null
        if (!focusCalibrated) return null
        val cam = camera ?: return null
        val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f, 0.15f)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        try { cam.cameraControl.startFocusAndMetering(action) } catch (_: Exception) { return null }
        // aspetta che la messa a fuoco si assesti
        var stable = 0
        var last = -1f
        repeat(25) {
            delay(80)
            val d = focusDiopters ?: return@repeat
            if (kotlin.math.abs(d - last) < 0.05f) stable++ else stable = 0
            last = d
            if (stable >= 3 && (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED)) return dioptersToCm(d).also { Trace.log("LASER = ${it.toInt()} cm") }
        }
        return focusDiopters?.let { dioptersToCm(it) }.also { Trace.log("LASER (fuoco) = ${it?.toInt()} cm") }
    }

    // ---- fotogrammi dal flusso video (per la mappa veloce: niente stop, niente scatto) ----
    @Volatile private var frameWaiter: kotlinx.coroutines.CompletableDeferred<String?>? = null
    @Volatile private var frameMaxSide = 768

    private fun onFrame(img: ImageProxy) {
        val w = frameWaiter
        if (w == null) { img.close(); return }
        frameWaiter = null
        val b64 = try {
            val raw = img.toBitmap()
            val m = Matrix().apply { postRotate(img.imageInfo.rotationDegrees.toFloat()) }
            val rot = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
            val sc = frameMaxSide.toFloat() / max(rot.width, rot.height)
            val small = if (sc < 1f) Bitmap.createScaledBitmap(rot, (rot.width * sc).toInt(), (rot.height * sc).toInt(), true) else rot
            val out = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 75, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) { null }
        img.close()
        w.complete(b64)
    }

    /** Prende il prossimo fotogramma del video (JPEG base64), senza fermare niente. */
    suspend fun grabFrame(back: Boolean, maxSide: Int = 768): String? {
        ensureBound(back) ?: return null
        frameMaxSide = maxSide
        val d = kotlinx.coroutines.CompletableDeferred<String?>()
        frameWaiter = d
        return kotlinx.coroutines.withTimeoutOrNull(1500) { d.await() }
    }

    /** Lunghezza focale in pixel per un'immagine larga [imageWidth] (lato lungo), dalla fotocamera attiva. */
    fun focalPx(imageWidth: Int): Double? {
        val cam = camera ?: return null
        return try {
            val info = Camera2CameraInfo.from(cam.cameraInfo)
            val f = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
            val size = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
            f / max(size.width, size.height) * imageWidth.toDouble()
        } catch (_: Exception) { null }
    }

    private fun dioptersToCm(d: Float): Double = if (d <= 0.05f) 2000.0 else 100.0 / d

    /** Restituisce la foto come JPEG in base64 (lato lungo max 1024 px), oppure null. */
    suspend fun snapshotBase64(back: Boolean = false, maxSide: Int = 1024): String? {
        val ic = ensureBound(back) ?: return null
        val bmp: Bitmap = suspendCancellableCoroutine { cont ->
            ic.takePicture(ContextCompat.getMainExecutor(activity), object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val b = try {
                        val raw = image.toBitmap()
                        val m = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()) }
                        Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                    } catch (_: Exception) { null }
                    image.close()
                    if (b != null) cont.resume(b) else cont.resume(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
                }
                override fun onError(exception: ImageCaptureException) {
                    cont.resume(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
                }
            })
        }
        if (bmp.width < 2) return null
        val scale = maxSide.toFloat() / max(bmp.width, bmp.height)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, if (maxSide > 1024) 92 else 80, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
