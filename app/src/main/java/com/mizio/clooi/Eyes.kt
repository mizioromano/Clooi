package com.mizio.clooi

import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.max

/** Gli occhi veri: scatta una foto con la fotocamera frontale (quella dalla parte della faccia). */
class Eyes(private val activity: ComponentActivity) {
    private var capture: ImageCapture? = null

    private suspend fun ensureBound(): ImageCapture? {
        capture?.let { return it }
        return suspendCancellableCoroutine { cont ->
            val future = ProcessCameraProvider.getInstance(activity)
            future.addListener({
                try {
                    val provider = future.get()
                    val ic = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .build()
                    val selector = if (provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA))
                        CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                    provider.unbindAll()
                    provider.bindToLifecycle(activity, selector, ic)
                    capture = ic
                    cont.resume(ic)
                } catch (_: Exception) {
                    cont.resume(null)
                }
            }, ContextCompat.getMainExecutor(activity))
        }
    }

    /** Restituisce la foto come JPEG in base64 (lato lungo max 1024 px), oppure null. */
    suspend fun snapshotBase64(): String? {
        val ic = ensureBound() ?: return null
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
        val scale = 1024f / max(bmp.width, bmp.height)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 80, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
