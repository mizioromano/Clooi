package com.mizio.clooi

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.SharedCamera
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.EnumSet
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Fase 1 della nuova mappa: due prove di fattibilità, senza toccare il resto dell'app.
 *
 * Prova 1 — ARCore a 15 cm da terra: il robot fa un quadrato di 1 m in retromarcia (la retrocamera guarda
 * dove va) misurando la strada con ARCore invece che col tempo, poi torna al punto di partenza guidato da ARCore.
 * Si misura col metro quanto si è fermato lontano dal segno di partenza.
 *
 * Prova 2 — Laser 8×8 dell'S25 Ultra (VL53L8, quello della messa a fuoco): letto dai metadati Samsung della
 * fotocamera mentre ARCore la usa (camera condivisa). Mostra quante misure al secondo arrivano.
 *
 * Formato del laser osservato dalla community (non ufficiale): "samsung.android.control.dofMultiInfo" = [13, 9, …],
 * "samsung.android.control.dofMultiData" = 468 interi (13×9 celle × 4); la distanza in mm della cella è nei
 * 13 bit bassi del secondo valore; la griglia è ruotata di 90° rispetto alla fotocamera.
 */
@android.annotation.SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class ProvaMappaActivity : ComponentActivity(), GLSurfaceView.Renderer {
    companion object { const val STEPS = 24; const val MAX_RANGE = 2100; const val MAX_STATIONS = 25; const val ROOM_STOPS = 2; const val SPACING = 1.1 }

    private lateinit var robot: LooiBle
    private lateinit var info: TextView
    private lateinit var result: TextView
    private lateinit var mapView: TopView
    private lateinit var gl: GLSurfaceView
    private val main = Handler(Looper.getMainLooper())
    private val accent = Color.parseColor("#5FF5E0")

    // ---- ARCore e fotocamera ----
    private var session: Session? = null
    private var shared: SharedCamera? = null
    private var cameraId: String? = null
    private var installRequested = false
    private var camThread: HandlerThread? = null
    private var cam: Handler? = null
    private var device: CameraDevice? = null
    private var capture: CameraCaptureSession? = null
    private var builder: CaptureRequest.Builder? = null
    private var tex = 0
    private val arLock = Any()
    @Volatile private var arRunning = false
    @Volatile private var opening = false
    @Volatile private var setupError: String? = null
    private var depthSupported = false

    // ---- stato letto da ARCore ----
    @Volatile private var pose: Pose? = null
    @Volatile private var tracking = "—"
    @Volatile private var trackingOk = false
    @Volatile private var lostCount = 0
    private var wasTracking = false
    @Volatile private var depthFrames = 0
    @Volatile private var arFrames = 0
    @Volatile private var jumps = 0
    private var lastPose: Pose? = null
    private var head = 128

    // ---- laser ----
    private val infoKey = CaptureResult.Key("samsung.android.control.dofMultiInfo", IntArray::class.java)
    private val dataKey = CaptureResult.Key("samsung.android.control.dofMultiData", IntArray::class.java)
    @Volatile private var laser: IntArray? = null          // 64 distanze in mm (0 = nessuna), righe×colonne come la fotocamera
    @Volatile private var laserZones = 0
    @Volatile private var laserHz = 0f
    @Volatile private var laserTotal = 0
    @Volatile private var results = 0
    private var laserCount = 0
    private var laserRateStart = 0L
    private var lastLaserAt = 0L
    private var afRetried = false
    private var vendorKeysLogged = false
    private var lastLaserPointsAt = 0L
    private val recent = ArrayDeque<IntArray>()           // ultime griglie del laser (per la mediana a robot fermo)
    private var lastJumpLog = 0L

    // ---- prova 1 ----
    private var job: Job? = null
    private var headingOffset: Double? = null

    // =====================================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        robot = LooiBle.get(this)
        robot.stop()
        // sensori del telefono accesi per leggere l'inclinazione della retrocamera
        if (robot.localizedMapId == null) robot.startHeading()
        head = robot.headCenter

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val left = FrameLayout(this)
        mapView = TopView(this).apply { onTap = { x, y -> markAt(x, y) } }
        left.addView(mapView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // ARCore ha bisogno di una superficie OpenGL: piccola, nell'angolo (non serve vedere il video)
        gl = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            setRenderer(this@ProvaMappaActivity)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        left.addView(gl, FrameLayout.LayoutParams(dp(4), dp(4), Gravity.BOTTOM or Gravity.END))
        root.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.3f))

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        col.addView(TextView(this).apply { text = "Prova mappa: ARCore + laser"; textSize = 18f; setTextColor(accent) })
        info = TextView(this).apply { setTextColor(accent); typeface = Typeface.MONOSPACE; textSize = 12f; setPadding(0, dp(6), 0, dp(6)) }
        col.addView(info)
        col.addView(button("▶ Prova 1: quadrato di 1 m e ritorno") { startSquare() })
        col.addView(button("▶ Prova 3: giro panoramico col laser") { startPanorama() })
        col.addView(button("▶ Prova 4: due fermate col laser") { startTwoStations() })
        col.addView(button("▶ Prova 5: mappa di questa stanza") { startRoomMap(singleRoom = true) })
        col.addView(button("▶ Prova 6: mappa di tutta la casa") { startRoomMap(singleRoom = false) })
        col.addView(button("🗺 Mostra l'ultima mappa (tocca per segnare porte e stanze)") { showSavedMap() })
        col.addView(button("■ Ferma") { stopTest("fermata da te") })
        val heads = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        heads.addView(button("Testa ▲") { setHead(head - 15) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        heads.addView(button("Livella") { lifecycleScope.launch { level() } }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        heads.addView(button("Testa ▼") { setHead(head + 15) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(heads)
        col.addView(button("📋 Copia i risultati") {
            val cb = getSystemService(ClipboardManager::class.java)
            cb.setPrimaryClip(ClipData.newPlainText("Prova mappa Clooi", summary() + "\n\n" + Trace.dump()))
            (it as Button).text = "Copiato! Incollalo nella chat"
        })
        result = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; setPadding(0, dp(8), 0, 0) }
        col.addView(result)
        val scroll = ScrollView(this).apply { addView(col) }
        root.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        setContentView(root)

        result.text = "Prima della prova 1: segna col nastro adesivo dove sono le ruote, " +
            "metti il robot a terra con almeno 1,5 m libero dietro di lui (va in retromarcia) e aspetta «ARCore: TRACKING»."
        main.post(refresh)
    }

    private fun button(label: String, onClick: (View) -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setOnClickListener(onClick)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private val refresh = object : Runnable {
        override fun run() {
            info.text = summary()
            mapView.invalidate()
            main.postDelayed(this, 250)
        }
    }

    private fun summary(): String {
        val p = pose
        val pos = if (p != null) "x=${cm(p.tx())} z=${cm(p.tz())} h=${cm(p.ty())} cm  dir=${heading()?.toInt() ?: "?"}°" else "—"
        val grid = laser
        val centre = grid?.let { centreMm(it) }
        return buildString {
            appendLine("Robot: ${if (robot.isReady) "collegato" else "NON collegato"}")
            appendLine("ARCore: $tracking  (perso $lostCount volte, salti $jumps)")
            appendLine("Testa: $head  inclinazione retrocamera ${"%.2f".format(robot.screenTilt)} (0 = orizzontale)")
            appendLine("Posizione: $pos")
            appendLine("Profondità ARCore: ${if (depthSupported) "supportata, $depthFrames immagini" else "non supportata"}")
            appendLine("Laser 8×8: ${"%.1f".format(laserHz)} al secondo, $laserZones/64 zone, totale $laserTotal")
            appendLine("Laser al centro: ${centre?.let { "${it / 10} cm" } ?: "—"}")
            setupError?.let { appendLine("Errore: $it") }
        }.trimEnd()
    }

    private fun cm(m: Float) = (m * 100).toInt()

    // =====================================================================================
    // Ciclo di vita

    override fun onResume() {
        super.onResume()
        if (camThread == null) {
            camThread = HandlerThread("prova-camera").also { it.start() }
            cam = Handler(camThread!!.looper)
        }
        try {
            if (session == null) {
                when (ArCoreApk.getInstance().requestInstall(this, !installRequested)) {
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> { installRequested = true; return }
                    else -> {}
                }
                val s = Session(this, EnumSet.of(Session.Feature.SHARED_CAMERA))
                val c = Config(s)
                depthSupported = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                c.setDepthMode(if (depthSupported) Config.DepthMode.AUTOMATIC else Config.DepthMode.DISABLED)
                c.setFocusMode(Config.FocusMode.AUTO)
                c.setPlaneFindingMode(Config.PlaneFindingMode.DISABLED)
                c.setLightEstimationMode(Config.LightEstimationMode.DISABLED)
                c.setUpdateMode(Config.UpdateMode.LATEST_CAMERA_IMAGE)
                s.configure(c)
                session = s
                shared = s.sharedCamera
                cameraId = s.cameraConfig.cameraId
                Trace.log("PROVA ARCore pronto: camera=$cameraId profondità=${depthSupported}")
            }
        } catch (e: Exception) {
            setupError = "ARCore: ${e.javaClass.simpleName} ${e.message ?: ""}"
            Trace.log("PROVA $setupError")
            return
        }
        gl.onResume()
        gl.queueEvent { if (tex != 0) openCamera() }
    }

    override fun onPause() {
        super.onPause()
        stopTest(null)
        closeCamera()
        gl.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        tts?.shutdown()
        main.removeCallbacks(refresh)
        session?.close(); session = null
        camThread?.quitSafely(); camThread = null
    }

    // =====================================================================================
    // Fotocamera condivisa con ARCore

    private fun openCamera() {
        val s = session ?: return
        val sc = shared ?: return
        val id = cameraId ?: return
        val h = cam ?: return
        if (opening || device != null) return
        opening = true
        s.setCameraTextureName(tex)
        h.post {
            try {
                val cb = object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) { device = d; configure(d) }
                    override fun onDisconnected(d: CameraDevice) { d.close(); device = null; opening = false; arRunning = false }
                    override fun onError(d: CameraDevice, error: Int) {
                        d.close(); device = null; opening = false; arRunning = false
                        setupError = "fotocamera occupata o in errore ($error)"
                        Trace.log("PROVA $setupError")
                    }
                }
                getSystemService(CameraManager::class.java).openCamera(id, sc.createARDeviceStateCallback(cb, h), h)
            } catch (e: Exception) {
                opening = false
                setupError = "apertura fotocamera: ${e.message}"
                Trace.log("PROVA $setupError")
            }
        }
    }

    private fun configure(d: CameraDevice) {
        val sc = shared ?: return
        val h = cam ?: return
        try {
            sc.setAppSurfaces(d.id, emptyList())
            val surfaces = ArrayList(sc.arCoreSurfaces)
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            surfaces.forEach { b.addTarget(it) }
            // Il laser si accende con la messa a fuoco: si parte in modalità "foto" e poi si passa a "video"
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            builder = b
            val stateCb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(cs: CameraCaptureSession) {
                    capture = cs
                    try { cs.setRepeatingRequest(b.build(), captureCb, h) } catch (e: Exception) { setupError = "avvio video: ${e.message}" }
                }
                override fun onActive(cs: CameraCaptureSession) {
                    if (arRunning) return
                    h.postDelayed({
                        try {
                            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            cs.setRepeatingRequest(b.build(), captureCb, h)
                        } catch (_: Exception) {}
                        h.postDelayed({ resumeAr() }, 500)
                    }, 350)
                }
                override fun onConfigureFailed(cs: CameraCaptureSession) {
                    setupError = "la fotocamera ha rifiutato la sessione condivisa"
                    Trace.log("PROVA $setupError")
                }
            }
            d.createCaptureSession(surfaces, sc.createARSessionStateCallback(stateCb, h), h)
        } catch (e: Exception) {
            setupError = "configurazione fotocamera: ${e.message}"
            Trace.log("PROVA $setupError")
        }
    }

    private fun resumeAr() {
        val s = session ?: return
        try {
            synchronized(arLock) { s.resume() }
            shared?.setCaptureCallback(captureCb, cam)
            arRunning = true
            laserRateStart = SystemClock.elapsedRealtime()
            lastLaserAt = laserRateStart
            Trace.log("PROVA ARCore avviato")
        } catch (e: Exception) {
            setupError = "avvio ARCore: ${e.javaClass.simpleName} ${e.message ?: ""}"
            Trace.log("PROVA $setupError")
        }
    }

    private fun closeCamera() {
        arRunning = false
        synchronized(arLock) { try { session?.pause() } catch (_: Exception) {} }
        try { capture?.close() } catch (_: Exception) {}
        capture = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        opening = false
    }

    /** Se il laser tace per 4 s, prova una volta a "risvegliare" la messa a fuoco. */
    private fun retryAf() {
        val b = builder ?: return
        val cs = capture ?: return
        afRetried = true
        Trace.log("PROVA laser muto: riavvio la messa a fuoco")
        try {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            cs.setRepeatingRequest(b.build(), captureCb, cam)
            cam?.postDelayed({
                try {
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    cs.setRepeatingRequest(b.build(), captureCb, cam)
                } catch (_: Exception) {}
            }, 400)
        } catch (_: Exception) {}
    }

    private val captureCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(cs: CameraCaptureSession, req: CaptureRequest, r: TotalCaptureResult) {
            results++
            var grid = decodeLaser(r)
            if (grid == null) for (p in r.physicalCameraResults.values) { grid = decodeLaser(p); if (grid != null) break }
            val now = SystemClock.elapsedRealtime()
            if (!vendorKeysLogged && results == 60) {
                vendorKeysLogged = true
                val names = r.keys.map { it.name }.filter { it.startsWith("samsung") }
                Trace.log("PROVA chiavi Samsung nei metadati (${names.size}): ${names.take(40).joinToString()}")
            }
            if (grid != null) {
                laser = grid
                if (floorBehind(grid)) robot.rearFloorAt = SystemClock.elapsedRealtime()
                if (robot.moving) learnJunk(grid)
                synchronized(recent) { recent.addLast(grid); while (recent.size > 8) recent.removeFirst() }
                laserZones = grid.count { it > 0 }
                laserCount++; laserTotal++
                lastLaserAt = now
                if (now - lastLaserPointsAt > 200) { lastLaserPointsAt = now; addLaserPoints(grid) }
            } else if (arRunning && !afRetried && now - lastLaserAt > 4000) {
                retryAf()
            }
            if (now - laserRateStart >= 1000) {
                laserHz = laserCount * 1000f / (now - laserRateStart)
                laserCount = 0; laserRateStart = now
            }
        }
    }

    private fun array(r: CaptureResult, key: CaptureResult.Key<IntArray>): IntArray? {
        try { r.get(key)?.let { return it } } catch (_: Exception) {}
        for (k in r.keys) if (k.name == key.name) try { (r.get(k) as? IntArray)?.let { return it } } catch (_: Exception) {}
        return null
    }

    /** 64 distanze in mm, riga per riga come l'immagine della fotocamera; null se il laser non c'è. */
    private fun decodeLaser(r: CaptureResult): IntArray? {
        val inf = array(r, infoKey) ?: return null
        val data = array(r, dataKey) ?: return null
        if (inf.size < 2 || inf[0] != 13 || inf[1] != 9 || data.size != 468) return null
        val out = IntArray(64)
        var n = 0
        for (y in 0 until 8) for (x in 0 until 8) {
            val raw = data[(y * 13 + x) * 4 + 1] and 0xffff
            val mm = raw and 0x1fff
            if (mm == 0) continue
            out[x * 8 + 7 - y] = mm      // griglia ruotata di 90° rispetto alla fotocamera
            n++
        }
        return if (n == 0) null else out
    }

    /*
     * Valori "fantasma" del laser: quando una zona non vede niente, invece di 0 dà quasi sempre lo stesso numero
     * (2373, 2489, 2359… diverso per zona). Sembrano muri a ~2,4 m tutto intorno e chiudono la mappa. Si riconoscono
     * perché, mentre il robot gira, una zona vera cambia distanza, una fantasma resta uguale: per ogni zona conto i
     * valori (a passi di 10 mm, tra 1,8 e 4 m) letti in movimento; un valore che torna troppo spesso è fantasma.
     */
    private val junkHist = Array(64) { IntArray(220) }
    @Volatile private var junkFrames = 0
    private fun learnJunk(g: IntArray) {
        synchronized(junkHist) {
            junkFrames++
            for (i in 0 until 64) { val b = (g[i] - 1800) / 10; if (b in 0 until 220) junkHist[i][b]++ }
        }
    }
    private fun isJunk(zone: Int, mm: Int): Boolean {
        if (mm < 1800 || mm >= 4000 || junkFrames < 200) return false
        val b = (mm - 1800) / 10
        synchronized(junkHist) {
            var c = 0
            for (k in b - 3..b + 3) if (k in 0 until 220) c += junkHist[zone][k]
            return c > junkFrames * 0.12
        }
    }
    private fun junkSummary(): String = synchronized(junkHist) {
        (0 until 8).joinToString(" ") { row ->
            listOf(4, 5).joinToString("/") { col ->
                val h = junkHist[row * 8 + col]; val b = h.indices.maxByOrNull { h[it] } ?: 0
                if (h[b] > junkFrames * 0.05) "${1800 + b * 10}" else "-"
            }
        }
    }

    private fun centreMm(g: IntArray): Int? {
        val v = listOf(27, 28, 35, 36).map { g[it] }.filter { it > 0 }.sorted()
        return if (v.isEmpty()) null else v[v.size / 2]
    }

    /** Porta le misure del laser nella mappa vista dall'alto (solo ostacoli, non il pavimento). */
    private fun addLaserPoints(g: IntArray) {
        val p = pose ?: return
        if (!trackingOk) return
        val half = Math.toRadians(22.5)
        val floorY = mapView.floorY ?: return
        val pts = ArrayList<FloatArray>()
        for (row in 0 until 8) for (c in 0 until 8) {
            val mm = g[row * 8 + c]
            if (mm <= 0 || mm > 4000) continue
            val ax = tan(((c + 0.5) / 8.0 - 0.5) * 2 * half)
            val ay = tan(((row + 0.5) / 8.0 - 0.5) * 2 * half)
            val len = sqrt(ax * ax + ay * ay + 1.0)
            val d = mm / 1000.0
            val local = floatArrayOf((ax / len * d).toFloat(), (-ay / len * d).toFloat(), (-1 / len * d).toFloat())
            val w = p.transformPoint(local)
            if (w[1] > floorY + 0.04f && w[1] < floorY + 1.2f) pts += floatArrayOf(w[0], w[2])
        }
        if (pts.isNotEmpty()) main.post { mapView.addObstacles(pts) }
    }

    // =====================================================================================
    // OpenGL: serve solo per far girare ARCore

    override fun onSurfaceCreated(g: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        tex = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        openCamera()
    }

    override fun onSurfaceChanged(g: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        session?.setDisplayGeometry(windowManager.defaultDisplay.rotation, max(1, width), max(1, height))
    }

    override fun onDrawFrame(g: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (!arRunning) return
        val s = session ?: return
        synchronized(arLock) {
            if (!arRunning) return
            try {
                val frame = s.update()
                arFrames++
                val c = frame.camera
                val st = c.trackingState
                trackingOk = st == TrackingState.TRACKING
                if (!trackingOk) lastPose = null
                tracking = if (trackingOk) "TRACKING" else "${st.name} (${c.trackingFailureReason.name})"
                if (wasTracking && !trackingOk) { lostCount++; Trace.log("PROVA ARCore perso: ${c.trackingFailureReason.name}") }
                wasTracking = trackingOk
                if (trackingOk) {
                    val p = c.pose
                    lastPose?.let { q ->
                        // a 30 immagini al secondo il robot si sposta di meno di 1 cm: un salto vuol dire posizione sbagliata
                        val d = hypot((p.tx() - q.tx()).toDouble(), (p.tz() - q.tz()).toDouble()) * 100
                        if (d > 6) {
                            jumps++
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastJumpLog > 1000) { lastJumpLog = now; Trace.log("PROVA ARCore salto di ${d.toInt()} cm") }
                        }
                    }
                    lastPose = p
                    pose = p
                    main.post { mapView.addTrack(p.tx(), p.ty(), p.tz()) }
                }
                if (depthSupported) try { frame.acquireDepthImage16Bits().use { depthFrames++ } } catch (_: NotYetAvailableException) {}
            } catch (e: Exception) {
                if (setupError == null) { setupError = "ARCore update: ${e.javaClass.simpleName}"; Trace.log("PROVA $setupError") }
            }
        }
    }

    // =====================================================================================
    // Prova 1: quadrato di 1 m in retromarcia, misurato da ARCore, poi ritorno al via

    /** Direzione (gradi, antioraria vista dall'alto) in cui il robot va in RETROMARCIA, secondo ARCore. */
    private fun heading(): Double? {
        val p = pose ?: return null
        val x = p.xAxis
        if (hypot(x[0].toDouble(), x[2].toDouble()) < 0.3) return null
        val yawX = Math.toDegrees(atan2(-x[2].toDouble(), x[0].toDouble()))
        return norm(yawX + (headingOffset ?: 90.0))
    }

    private fun norm(a: Double): Double { var v = a % 360; if (v > 180) v -= 360; if (v < -180) v += 360; return v }

    private fun say(s: String) { result.text = s; Trace.log("PROVA $s") }

    private fun setHead(v: Int) { head = v.coerceIn(0, 255); robot.setHead(head) }

    /** Retrocamera all'orizzonte: vede mobili e pareti, non solo il pavimento che scorre veloce. */
    private suspend fun level() {
        say("Raddrizzo la retrocamera…")
        levelRearCamera(robot)
        delay(300)
        // ricava la posizione scelta provando a confrontare: levelRearCamera lascia la testa lì
        say("Retrocamera inclinata di ${"%.2f".format(robot.screenTilt)} (0 = orizzontale). Se ARCore dice TRACKING puoi partire.")
    }

    private fun stopTest(why: String?) {
        if (job?.isActive == true) { job?.cancel(); why?.let { say("Prova interrotta: $it") } }
        robot.stop()
    }

    private suspend fun waitTracking(maxMs: Long = 8000): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        while (!trackingOk) {
            if (SystemClock.elapsedRealtime() - t0 > maxMs) return false
            delay(100)
        }
        return true
    }

    private fun pos(): Pair<Double, Double>? = pose?.let { it.tx().toDouble() to it.tz().toDouble() }

    /** Va in retromarcia finché ARCore dice che ha fatto [cm]; restituisce i cm fatti davvero (ARCore) e quelli "a tempo". */
    private suspend fun reverse(cm: Double): Pair<Double, Double> {
        val start = pos() ?: return 0.0 to 0.0
        val odo0 = robot.odometerCm
        var lastProgress = 0.0
        var lastProgressAt = SystemClock.elapsedRealtime()
        while (true) {
            if (!trackingOk) {
                robot.stop()
                if (!waitTracking(5000)) throw IllegalStateException("ARCore ha perso la posizione per più di 5 s")
            }
            val p = pos() ?: continue
            val done = hypot(p.first - start.first, p.second - start.second) * 100
            if (done >= cm - 2) break
            if (done - lastProgress > 1) { lastProgress = done; lastProgressAt = SystemClock.elapsedRealtime() }
            else if (SystemClock.elapsedRealtime() - lastProgressAt > 3000) throw IllegalStateException("bloccato dopo ${done.toInt()} cm (bordo, ostacolo o ruote che slittano)")
            val odo = abs(robot.odometerCm - odo0)
            if (done > 2 * odo + 25) throw IllegalStateException("ARCore dice ${done.toInt()} cm ma le ruote ne hanno fatti circa ${odo.toInt()}: la posizione di ARCore è saltata")
            val speed = if (cm - done < 15) -40 else -55
            robot.move(speed, 0, 0.3, raw = true)
            delay(100)
        }
        robot.stop()
        delay(500)
        val p = pos() ?: start
        val done = hypot(p.first - start.first, p.second - start.second) * 100
        if (headingOffset == null && done > 30) {
            // la prima volta impara come la fotocamera è girata rispetto alla direzione di marcia
            val moveDir = Math.toDegrees(atan2(-(p.second - start.second), p.first - start.first))
            val x = pose!!.xAxis
            val yawX = Math.toDegrees(atan2(-x[2].toDouble(), x[0].toDouble()))
            headingOffset = norm(moveDir - yawX)
            Trace.log("PROVA direzione di marcia imparata: scarto ${headingOffset!!.toInt()}°")
        }
        return done to abs(robot.odometerCm - odo0)
    }

    /** Si gira finché ARCore dice che la retromarcia punta a [target] gradi. */
    private suspend fun turnTo(target: Double) {
        repeat(4) {
            if (!waitTracking(5000)) throw IllegalStateException("ARCore ha perso la posizione durante il giro")
            val h = heading() ?: return
            val err = norm(target - h)
            if (abs(err) < 4) return
            robot.turnDegrees(abs(err), right = err < 0)
            delay(200)
            val t0 = SystemClock.elapsedRealtime()
            while (robot.moving && SystemClock.elapsedRealtime() - t0 < 12_000) delay(60)
            delay(600)
        }
    }

    private fun startSquare() {
        if (job?.isActive == true) return
        if (!robot.isReady) { say("Il robot non è collegato: torna alla faccia, aspetta che si colleghi e riprova."); return }
        headingOffset = null
        mapView.clearTrack()
        job = lifecycleScope.launch {
            val report = StringBuilder()
            try {
                level()
                say("Aspetto che ARCore veda bene…")
                if (!waitTracking(10_000)) { say("ARCore non trova la posizione: inclina la testa perché la retrocamera veda mobili o pareti, non solo il pavimento, e riprova."); return@launch }
                val start = pos()!!
                mapView.floorY = pose!!.ty() - 0.13f
                val lost0 = lostCount
                val jumps0 = jumps
                var target: Double? = null
                for (side in 1..4) {
                    say("Lato $side di 4: retromarcia di 100 cm…")
                    target?.let { turnTo(it) }
                    val (arcm, timecm) = reverse(100.0)
                    report.appendLine("Lato $side: ARCore ${arcm.toInt()} cm, stima a tempo ${timecm.toInt()} cm")
                    val h = heading() ?: throw IllegalStateException("direzione non leggibile")
                    target = norm(h + 90)
                    say("Lato $side fatto. Giro di 90°…")
                }
                turnTo(target!!)
                // ritorno al via, a tratti, ricontrollando con ARCore
                repeat(6) {
                    val p = pos() ?: return@repeat
                    val dx = start.first - p.first; val dz = start.second - p.second
                    val dist = hypot(dx, dz) * 100
                    if (dist < 4) return@repeat
                    say("Torno al via: mancano ${dist.toInt()} cm…")
                    turnTo(Math.toDegrees(atan2(-dz, dx)))
                    reverse(min(dist, 60.0))
                }
                val p = pos()!!
                val err = hypot(p.first - start.first, p.second - start.second) * 100
                report.appendLine("Ritorno: fermo a ${err.toInt()} cm dal via secondo ARCore")
                report.appendLine("ARCore perso durante la prova: ${lostCount - lost0} volte, salti ${jumps - jumps0}")
                report.appendLine("Laser: ${"%.1f".format(laserHz)} misure al secondo, totale $laserTotal")
                say("Finito!\n$report\nOra misura col metro quanto è lontano dal segno di nastro: se è meno di 10 cm la prova è superata. Poi premi «Copia i risultati» e incollali nella chat con Claude.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                robot.stop()
                say("Prova non riuscita: ${e.message}\n$report")
            }
        }
    }

    // =====================================================================================
    // Prove 3 e 4: solo laser + giroscopio (niente ARCore)
    //
    // Dalla prova 3 del 10/12: nella griglia le COLONNE sono la verticale (0-2 guardano il pavimento) e le RIGHE
    // l'orizzontale, con il verso invertito. Le colonne 4 e 5 guardano appena sopra l'orizzonte: pareti e mobili.

    /** Mediana delle ultime griglie del laser, presa a robot fermo. */
    private suspend fun medianGrid(): IntArray? {
        delay(500)
        val frames = synchronized(recent) { recent.toList() }.takeLast(6)
        if (frames.size < 3) return null
        return IntArray(64) { i ->
            val v = frames.map { it[i] }.filter { it > 0 }.sorted()
            if (v.isEmpty()) 0 else v[v.size / 2]
        }
    }

    /** Le 8 distanze orizzontali (mm) di una griglia, con il loro angolo rispetto al centro (gradi, antiorario). */
    private fun horizontal(g: IntArray): List<Pair<Double, Int>> = (0 until 8).map { k ->
        // oltre 2,1 m il laser al buio dà quasi solo valori fantasma (2,2–2,9 m): li tratto come "niente"
        val a = g[k * 8 + 4].let { if (it > MAX_RANGE || isJunk(k * 8 + 4, it)) 0 else it }
        val b = g[k * 8 + 5].let { if (it > MAX_RANGE || isJunk(k * 8 + 5, it)) 0 else it }
        val d = when { a > 0 && b > 0 -> min(a, b); a > 0 -> a; else -> b }
        -((k + 0.5) / 8 - 0.5) * 45.0 to d
    }

    /** Quanto combaciano le fermate vicine di un giro (0 = perfetto). */
    private fun mismatch(scans: List<Pair<Double, IntArray>>): Double {
        var sum = 0.0; var n = 0
        for (i in 1 until scans.size) {
            val prev = horizontal(scans[i - 1].second).map { (o, d) -> norm(scans[i - 1].first + o) to d }
            for ((o, d) in horizontal(scans[i].second)) {
                if (d <= 0) continue
                val a = norm(scans[i].first + o)
                val m = prev.filter { it.second > 0 }.minByOrNull { abs(norm(it.first - a)) } ?: continue
                if (abs(norm(m.first - a)) > 3.5) continue
                sum += abs(d - m.second).toDouble() / max(d, m.second); n++
            }
        }
        return if (n == 0) 9.0 else sum / n
    }

    /** Distanza al centro (mm) nella direzione in cui guarda la retrocamera, dalle zone centrali. */
    private fun centre(g: IntArray): Int? {
        val v = listOf(3 * 8 + 4, 4 * 8 + 4, 3 * 8 + 5, 4 * 8 + 5).map { g[it] }.filter { it > 0 }.sorted()
        return if (v.isEmpty()) null else v[v.size / 2]
    }

    private suspend fun waitTurn() {
        delay(200)
        val t0 = SystemClock.elapsedRealtime()
        while (robot.moving && SystemClock.elapsedRealtime() - t0 < 12_000) delay(60)
    }

    /**
     * Giro di 360° a passi di 30°: punti (metri) intorno al robot, nel sistema della prova (angoli dal giroscopio).
     * Restituisce anche i dati grezzi per il registro.
     */
    /** Direzioni dell'ultimo giro in cui il laser non ha visto niente entro 4 m (punti a 3 m, nel sistema del giro). */
    private var lastOpen: List<FloatArray> = emptyList()

    private suspend fun scan360(label: String): Pair<List<FloatArray>, Double> {
        val scans = ArrayList<Pair<Double, IntArray>>()
        // 24 passi da 15° (= due giri da 30° sfasati): punti ogni ~3° invece di ~6°, muri più fitti e allineamento migliore
        for (i in 0..STEPS) {
            say("$label: ${i * 360 / STEPS}° di 360…")
            val g = medianGrid() ?: throw IllegalStateException("il laser non risponde")
            scans += robot.heading to g
            Trace.log("PANO h=${"%.1f".format(robot.heading)} " + g.joinToString(","))
            if (i < STEPS) {
                robot.turnDegrees(360.0 / STEPS, right = false); waitTurn()
                if ((robot.lastTurnMeasured ?: 15.0) < 3.0) {
                    // non gira: incastrato contro una gamba di sedia o un mobile. Mi stacco in avanti e riprovo una volta.
                    Trace.log("MAPPA non riesco a girare: mi stacco in avanti e riprovo")
                    robot.move(55, 0, 0.6, raw = true); delay(900); robot.stop(); delay(300)
                    robot.turnDegrees(360.0 / STEPS, right = false); waitTurn()
                    if ((robot.lastTurnMeasured ?: 15.0) < 3.0) { Trace.log("MAPPA ancora bloccato: giro interrotto a ${i * 360 / STEPS}°"); scans += robot.heading to g; break }
                }
            }
        }
        val pts = ArrayList<FloatArray>()
        val open = ArrayList<FloatArray>()
        for ((h, g) in scans.dropLast(1)) for ((o, d) in horizontal(g)) {
            if (d <= 0 || d > 4000) {
                // nessun ritorno affidabile: lì è libero almeno fino a 1,9 m
                val a = Math.toRadians(h + 180 + o)
                open += floatArrayOf((1.9 * kotlin.math.cos(a)).toFloat(), (-1.9 * kotlin.math.sin(a)).toFloat())
                continue
            }
            val a = Math.toRadians(h + 180 + o)          // la retrocamera guarda all'indietro
            pts += floatArrayOf((d / 1000.0 * kotlin.math.cos(a)).toFloat(), (-d / 1000.0 * kotlin.math.sin(a)).toFloat())
        }
        // mobili bassi (divano, letto): la colonna alta li vede vicini sopra il pavimento libero. Diventano "parete".
        for ((h, g) in scans.dropLast(1)) for (k in 0 until 8) {
            val d = g[k * 8 + 7]
            if (d <= 0 || d > 500) continue
            val a = Math.toRadians(h + 180 - ((k + 0.5) / 8 - 0.5) * 45.0)
            val r = d * 0.94 / 1000.0
            pts += floatArrayOf((r * kotlin.math.cos(a)).toFloat(), (-r * kotlin.math.sin(a)).toFloat())
        }
        lastOpen = open
        Trace.log("LASER fantasmi (righe 0–7, colonne 4/5): ${junkSummary()} su $junkFrames immagini in movimento")
        return pts to mismatch(scans)
    }

    private fun startPanorama() {
        if (job?.isActive == true) return
        if (!robot.isReady) { say("Il robot non è collegato: torna alla faccia, aspetta che si colleghi e riprova."); return }
        job = lifecycleScope.launch {
            try {
                level()
                robot.startHeading()
                val (pts, mm) = scan360("Giro panoramico")
                mapView.showScan(pts)
                say("Giro panoramico finito.\nGiroscopio: girato ${robot.heading.toInt()}° (dovrebbe essere 360).\n" +
                    "Combaciamento tra fermate vicine: ${"%.0f".format(mm * 100)}% di differenza (sotto 10% è buono).\n" +
                    "I punti rossi dovrebbero disegnare pareti e mobili intorno al robot. Fai una foto dello schermo, poi «Copia i risultati».")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                robot.stop()
                say("Giro panoramico non riuscito: ${e.message}")
            }
        }
    }

    /**
     * Allinea i punti [b] (visti dalla seconda fermata) a quelli [a] (prima fermata) partendo da [guess]
     * = (x, y, angolo in radianti) della seconda fermata. ICP 2D: coppie al punto più vicino, poi la
     * rototraslazione migliore, ripetuto. Restituisce (x, y, angolo, errore medio in cm, coppie usate).
     */
    private fun icp(a: List<FloatArray>, b: List<FloatArray>, guess: DoubleArray): DoubleArray {
        var tx = guess[0]; var ty = guess[1]; var th = guess[2]
        var err = 0.0; var used = 0
        for (iter in 0 until 40) {
            val maxD = if (iter < 10) 0.5 else if (iter < 25) 0.25 else 0.12
            val c = kotlin.math.cos(th); val s = kotlin.math.sin(th)
            val px = ArrayList<Double>(); val py = ArrayList<Double>(); val qx = ArrayList<Double>(); val qy = ArrayList<Double>()
            var e = 0.0
            for (p in b) {
                val x = c * p[0] - s * p[1] + tx; val y = s * p[0] + c * p[1] + ty
                var best = Double.MAX_VALUE; var bx = 0.0; var by = 0.0
                for (q in a) { val d = (q[0] - x) * (q[0] - x) + (q[1] - y) * (q[1] - y); if (d < best) { best = d; bx = q[0].toDouble(); by = q[1].toDouble() } }
                if (sqrt(best) > maxD) continue
                px += p[0].toDouble(); py += p[1].toDouble(); qx += bx; qy += by; e += sqrt(best)
            }
            used = px.size
            if (used < 8) break
            err = e / used
            val mpx = px.average(); val mpy = py.average(); val mqx = qx.average(); val mqy = qy.average()
            var sxx = 0.0; var sxy = 0.0
            for (i in px.indices) {
                val ux = px[i] - mpx; val uy = py[i] - mpy; val vx = qx[i] - mqx; val vy = qy[i] - mqy
                sxx += ux * vx + uy * vy; sxy += ux * vy - uy * vx
            }
            th = atan2(sxy, sxx)
            val c2 = kotlin.math.cos(th); val s2 = kotlin.math.sin(th)
            tx = mqx - (c2 * mpx - s2 * mpy); ty = mqy - (s2 * mpx + c2 * mpy)
        }
        return doubleArrayOf(tx, ty, th, err * 100, used.toDouble())
    }

    /** Ostacolo più vicino (mm) dietro al robot, dalle zone centrali e basse del laser (non il pavimento); null = niente. */
    /**
     * Il laser vede il pavimento dietro alla distanza solita (colonna bassa 18–42 cm in almeno 4 righe su 6)?
     * Allora dietro non c'è un gradino, anche se i sensori di caduta lampeggiano (bordo di un tappeto, pavimento scuro).
     */
    private fun floorBehind(g: IntArray): Boolean = (1..6).count { g[it * 8 + 1] in 180..420 } >= 4

    private fun nearBehind(): Int? {
        val g = laser ?: return null
        var m = Int.MAX_VALUE
        for (row in 1..6) for (col in 3..6) { val d = g[row * 8 + col]; if (d in 1 until m) m = d }
        // colonna più alta (guarda ~20° in su): un divano o un letto bassi li vede presto, prima di infilarcisi sotto
        for (row in 1..6) { val d = g[row * 8 + 7]; if (d in 1 until 350 && d / 2 < m) m = d / 2 }
        return if (m == Int.MAX_VALUE) null else m
    }

    /**
     * Retromarcia in linea retta finché le ruote (stima a tempo) dicono [cm]. Si ferma prima se il laser vede
     * un ostacolo a meno di 20 cm, se un bordo blocca le ruote, o se il laser dice che non si sta muovendo
     * (ruote che girano a vuoto contro un ostacolo). Restituisce i cm fatti (laser se affidabile, se no ruote).
     */
    private suspend fun driveBack(cm: Double): Double {
        val odo0 = robot.odometerCm
        val c0 = laser?.let { centre(it) }
        var lastOdo = odo0; var lastAt = SystemClock.elapsedRealtime()
        var why = "ok"
        while (abs(robot.odometerCm - odo0) < cm) {
            val near = nearBehind()
            if (near != null && near < 200) { why = "ostacolo dietro a ${near / 10} cm"; break }
            robot.move(-55, 0, 0.3, raw = true)
            delay(100)
            if (abs(robot.odometerCm - lastOdo) > 0.5) { lastOdo = robot.odometerCm; lastAt = SystemClock.elapsedRealtime() }
            else if (SystemClock.elapsedRealtime() - lastAt > 2500) { why = "bordo o sensore di caduta"; break }
            val odo = abs(robot.odometerCm - odo0)
            val c = laser?.let { centre(it) }
            if (odo > 35 && c0 != null && c != null && c0 < 2500 && abs(c0 - c) < 30) { why = "bloccato (il laser non vede avvicinarsi niente)"; break }
        }
        robot.stop()
        delay(300)
        val odo = abs(robot.odometerCm - odo0)
        val c1 = laser?.let { centre(it) }
        val byLaser = if (c0 != null && c1 != null && c0 < 3500) (c0 - c1) / 10.0 else null
        Trace.log("RETRO chiesti ${cm.toInt()} cm: ruote ${odo.toInt()}, laser ${byLaser?.toInt() ?: "—"} ($why)")
        return if (byLaser != null && byLaser > -5 && abs(byLaser - odo) < 25) byLaser.coerceAtLeast(0.0) else if (why.startsWith("bloccato")) 0.0 else odo
    }

    /** Se il laser è "accecato" (un ostacolo appiccicato dietro), si stacca un po' in avanti. */
    private suspend fun unstick() {
        val near = nearBehind() ?: return
        if (near >= 120) return
        Trace.log("MAPPA ostacolo dietro a ${near / 10} cm: mi stacco in avanti")
        robot.move(55, 0, 0.6, raw = true)
        delay(900)
        robot.stop()
        delay(300)
    }

    /** Spazio libero (m) dalla posizione [x],[y] verso la direzione [b] (gradi), guardando i punti vicini a quella direzione. */
    private fun freeToward(pts: List<FloatArray>, x: Double, y: Double, b: Double): Double {
        var best = Double.MAX_VALUE
        for (p in pts) {
            val dx = p[0] - x; val dy = p[1] - y
            val d = hypot(dx, dy)
            if (d < 0.05 || d > 4.0) continue
            val a = Math.toDegrees(atan2(-dy, dx))
            val off = abs(norm(a - b))
            // il robot è largo circa 12 cm: conta ciò che sta dentro un corridoio di ±12 cm
            if (off < 60 && d * kotlin.math.sin(Math.toRadians(off)) < 0.12) best = min(best, d * kotlin.math.cos(Math.toRadians(off)))
        }
        return if (best == Double.MAX_VALUE) 4.0 else best
    }

    /**
     * Prova 5: mappa di una stanza da solo. A ogni fermata fa un giro col laser, si allinea con la mappa già fatta
     * (ICP), poi va in retromarcia verso il posto libero più lontano da dove è già stato. Si ferma quando non trova
     * posti nuovi o dopo 8 fermate. La mappa (fermate + punti) viene salvata in laser_map.json.
     */
    /**
     * La stanza vista dalla prima fermata: per ogni direzione (passi di 10°) la distanza della parete più vicina.
     * Una meta è "nella stanza" se, vista dalla prima fermata, sta prima della parete (con 30 cm di margine).
     * Così il robot non passa dalle porte: oltre una porta la meta sta "dietro" la parete vista all'inizio.
     */
    /** Griglia 10 cm: 0 = mai visto, 1 = libero, 2 = occupato. */
    private class Occ(val x0: Double, val y0: Double, val w: Int, val h: Int) {
        val res = 0.1
        val s = ByteArray(w * h)
        fun ix(x: Double) = ((x - x0) / res).toInt()
        fun iy(y: Double) = ((y - y0) / res).toInt()
        fun ok(i: Int, j: Int) = i in 0 until w && j in 0 until h
        fun cx(i: Int) = x0 + (i + 0.5) * res
        fun cy(j: Int) = y0 + (j + 0.5) * res
        /** Celle sulla linea da (i1,j1) a (i2,j2), estremi compresi; [f] false = fermati. */
        fun line(i1: Int, j1: Int, i2: Int, j2: Int, f: (Int, Int) -> Boolean) {
            var x = i1; var y = j1
            val dx = abs(i2 - i1); val dy = -abs(j2 - j1)
            val sx = if (i1 < i2) 1 else -1; val sy = if (j1 < j2) 1 else -1
            var err = dx + dy
            while (true) {
                if (!f(x, y)) return
                if (x == i2 && y == j2) return
                val e2 = 2 * err
                if (e2 >= dy) { err += dy; x += sx }
                if (e2 <= dx) { err += dx; y += sy }
            }
        }
    }

    /**
     * Esplorazione a frontiere. Costruisce la griglia dai giri fatti (raggi laser = libero, punto colpito = occupato),
     * allarga gli ostacoli di 20 cm (mezzo robot + margine), cerca le "frontiere" (celle libere accanto a celle mai viste)
     * raggiungibili, sceglie il varco più grande e vicino, e restituisce le tappe in linea retta (al massimo 3 m in tutto).
     */
    private fun planFrontier(scans: List<Pair<DoubleArray, List<FloatArray>>>, opens: List<List<FloatArray>>, trail: List<DoubleArray>,
                             px: Double, py: Double, failed: List<DoubleArray>, escape: Int = 3,
                             walls: List<DoubleArray> = emptyList()): Pair<List<DoubleArray>, String>? {
        var minX = px; var maxX = px; var minY = py; var maxY = py
        for ((_, pts) in scans) for (p in pts) { minX = min(minX, p[0].toDouble()); maxX = max(maxX, p[0].toDouble()); minY = min(minY, p[1].toDouble()); maxY = max(maxY, p[1].toDouble()) }
        val g = Occ(minX - 1.0, minY - 1.0, ((maxX - minX + 2) / 0.1).toInt() + 1, ((maxY - minY + 2) / 0.1).toInt() + 1)
        // spazio visto libero da ogni fermata: per settori di 2° la distanza del primo ostacolo (o 3 m se niente),
        // i settori vuoti presi dal vicino entro 6°; libere le celle più vicine di quella distanza
        scans.forEachIndexed { si, (o, pts) ->
            val prof = arrayOfNulls<Double>(180)
            fun put(p: FloatArray, open: Boolean) {
                val dx = p[0] - o[0]; val dy = p[1] - o[1]
                val k = (((Math.toDegrees(atan2(dy, dx)) % 360) + 360) % 360 / 2).toInt() % 180
                val d = hypot(dx, dy)
                if (open) { if (prof[k] == null) prof[k] = d } else if (prof[k] == null || d < prof[k]!!) prof[k] = d
            }
            for (p in pts) put(p, false)
            opens.getOrNull(si)?.forEach { put(it, true) }
            val full = DoubleArray(180) { k -> listOf(0, 1, -1, 2, -2, 3, -3).firstNotNullOfOrNull { dk: Int -> prof[(k + dk + 180) % 180] } ?: -1.0 }
            val i0 = g.ix(o[0]); val j0 = g.iy(o[1])
            for (j in j0 - 40..j0 + 40) for (i in i0 - 40..i0 + 40) {
                if (!g.ok(i, j)) continue
                val dx = g.cx(i) - o[0]; val dy = g.cy(j) - o[1]
                val k = (((Math.toDegrees(atan2(dy, dx)) % 360) + 360) % 360 / 2).toInt() % 180
                if (full[k] > 0 && hypot(dx, dy) < full[k] - 0.1) g.s[j * g.w + i] = 1
            }
        }
        for (t in trail) g.line(g.ix(t[0]), g.iy(t[1]), g.ix(t[2]), g.iy(t[3])) { i, j -> if (g.ok(i, j) && g.s[j * g.w + i].toInt() == 0) g.s[j * g.w + i] = 1; true }
        for ((_, pts) in scans) for (p in pts) { val i = g.ix(p[0].toDouble()); val j = g.iy(p[1].toDouble()); if (g.ok(i, j)) g.s[j * g.w + i] = 2 }
        // dove il robot è stato fermo è sicuramente libero
        for ((ox, oy) in scans.map { it.first[0] to it.first[1] } + listOf(px to py)) {
            val i0 = g.ix(ox); val j0 = g.iy(oy)
            for (dj in -1..1) for (di in -1..1) if (g.ok(i0 + di, j0 + dj)) g.s[(j0 + dj) * g.w + i0 + di] = 1
        }
        // ostacoli che il laser non vede (gambe di sedie, ecc.) ma contro cui la retromarcia si è fermata subito
        for (w in walls) { val i = g.ix(w[0]); val j = g.iy(w[1]); if (g.ok(i, j) && !(i == g.ix(px) && j == g.iy(py))) g.s[j * g.w + i] = 2 }
        // ostacoli allargati di ~12 cm (il robot è largo ~12 cm: basta mezzo robot più un po' di margine)
        val blocked = BooleanArray(g.w * g.h)
        for (j in 0 until g.h) for (i in 0 until g.w) if (g.s[j * g.w + i].toInt() == 2)
            for (dj in -1..1) for (di in -1..1) if (g.ok(i + di, j + dj)) blocked[(j + dj) * g.w + i + di] = true
        // dove il robot è già passato si può ripassare, anche se sulla mappa sembra stretto
        val passable = BooleanArray(g.w * g.h)
        for (t in trail) g.line(g.ix(t[0]), g.iy(t[1]), g.ix(t[2]), g.iy(t[3])) { i, j -> if (g.ok(i, j)) passable[j * g.w + i] = true; true }
        for ((o, _) in scans) { val i = g.ix(o[0]); val j = g.iy(o[1]); if (g.ok(i, j)) passable[j * g.w + i] = true }
        for (w in walls) { val i = g.ix(w[0]); val j = g.iy(w[1]); if (g.ok(i, j) && !(i == g.ix(px) && j == g.iy(py))) passable[j * g.w + i] = false }
        // BFS dal robot sulle celle libere non bloccate
        val start = g.iy(py) * g.w + g.ix(px)
        val dist = IntArray(g.w * g.h) { -1 }; val parent = IntArray(g.w * g.h) { -1 }
        val q = ArrayDeque<Int>(); dist[start] = 0; q.add(start)
        while (q.isNotEmpty()) {
            val c = q.removeFirst(); val ci = c % g.w; val cj = c / g.w
            for ((di, dj) in arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, 1 to -1, -1 to 1, -1 to -1)) {
                val ni = ci + di; val nj = cj + dj
                if (!g.ok(ni, nj)) continue
                val n = nj * g.w + ni
                // vicino al robot (30 cm) si può passare anche se "troppo vicino" a un ostacolo: è lì che si trova adesso
                val nearStart = abs(ni - start % g.w) <= escape && abs(nj - start / g.w) <= escape
                if (dist[n] >= 0) continue
                if (!passable[n] && ((blocked[n] && !nearStart) || g.s[n].toInt() != 1)) continue
                dist[n] = dist[c] + 1; parent[n] = c; q.add(n)
            }
        }
        // frontiere raggiungibili, raggruppate
        fun isFrontier(c: Int): Boolean {
            if (dist[c] < 0) return false
            val i = c % g.w; val j = c / g.w
            // accanto a una cella mai vista che non sia a ridosso di un muro (i buchi tra i punti di un muro non contano)
            return arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1).any { (di, dj) -> g.ok(i + di, j + dj) && g.s[(j + dj) * g.w + i + di].toInt() == 0 && !blocked[(j + dj) * g.w + i + di] }
        }
        val seen = BooleanArray(g.w * g.h)
        var best: Int? = null; var bestScore = 0.0; var bestSize = 0
        for (c in 0 until g.w * g.h) {
            if (seen[c] || !isFrontier(c)) continue
            val cluster = ArrayList<Int>(); val cq = ArrayDeque<Int>(); cq.add(c); seen[c] = true
            while (cq.isNotEmpty()) {
                val k = cq.removeFirst(); cluster += k
                val i = k % g.w; val j = k / g.w
                for (dj in -1..1) for (di in -1..1) {
                    if (!g.ok(i + di, j + dj)) continue
                    val n = (j + dj) * g.w + i + di
                    if (!seen[n] && isFrontier(n)) { seen[n] = true; cq.add(n) }
                }
            }
            if (cluster.size < 5) continue                         // meno di 50 cm: ombre dietro piccoli mobili
            val near = cluster.minByOrNull { dist[it] }!!
            val d = dist[near] * 0.1
            if (d < 0.8) continue                                 // troppo vicino: lo vedrebbe già da qui
            val tx = g.cx(near % g.w); val ty = g.cy(near / g.w)
            if (failed.any { hypot(it[0] - tx, it[1] - ty) < 0.6 }) continue
            // già esplorato: i "buchi" vicino a una fermata fatta sono ombre dietro i mobili, non stanze nuove
            val newCells = cluster.count { k -> val x = g.cx(k % g.w); val y = g.cy(k / g.w); scans.all { hypot(it.first[0] - x, it.first[1] - y) >= 1.2 } }
            if (newCells < 3) continue
            // prima il vicino: finisce la zona dove si trova invece di tornare indietro nelle stanze già fatte
            val score = cluster.size / ((1.0 + d) * (1.0 + d))
            if (score > bestScore) { bestScore = score; best = near; bestSize = cluster.size }
        }
        val target = best ?: return null
        // percorso → tappe in linea retta
        val cells = ArrayList<Int>(); var c = target
        while (c >= 0) { cells += c; c = parent[c] }
        cells.reverse()
        fun clear(a: Int, b: Int): Boolean {
            var ok = true
            g.line(a % g.w, a / g.w, b % g.w, b / g.w) { i, j -> val n = j * g.w + i; if (!passable[n] && (blocked[n] || g.s[n].toInt() != 1)) { ok = false; false } else true }
            return ok
        }
        val wps = ArrayList<DoubleArray>(); var from = 0; var total = 0.0; var lx = px; var ly = py
        while (from < cells.size - 1 && total < 3.0) {
            var to = cells.size - 1
            while (to > from + 1 && !clear(cells[from], cells[to])) to--
            var wx = g.cx(cells[to] % g.w); var wy = g.cy(cells[to] / g.w)
            val seg = hypot(wx - lx, wy - ly)
            if (total + seg > 3.0) { val f = (3.0 - total) / seg; wx = lx + (wx - lx) * f; wy = ly + (wy - ly) * f }
            total += hypot(wx - lx, wy - ly)
            wps += doubleArrayOf(wx, wy); lx = wx; ly = wy; from = to
        }
        if (wps.isEmpty()) return null
        return wps to "spazio inesplorato largo ${bestSize * 10} cm a ${(dist[target] * 10)} cm di strada"
    }

    private class Room(val ox: Double, val oy: Double, val prof: DoubleArray, var stops: Int = 1) {
        /** true se ha visto ostacoli in mezzo (letto, tavolo, sedie): allora può fare più fermate per girarci intorno. */
        var obstacles = false
        val limit get() = if (obstacles) ROOM_STOPS + 2 else ROOM_STOPS
    }

    /**
     * Ostacoli in mezzo alla stanza: nel giro, un tratto di 20–120° molto più vicino di quello che c'è ai due lati,
     * con un salto netto su entrambi i bordi (almeno 50 cm e 1,4 volte). Un mobile contro il muro o un muro visto
     * di sbieco danno un salto da un lato solo, quindi non contano.
     */
    private fun middleObstacles(r: DoubleArray): Int {
        fun up(a: Double, b: Double) = b - a > 0.5 && b / a > 1.4      // da a (vicino) a b (lontano)
        var found = 0
        for (k in 0 until 36) {
            if (!up(r[k], r[(k + 35) % 36])) continue                    // bordo sinistro: prima di k è lontano
            for (len in 2..12) {
                val e = (k + len - 1) % 36
                if (up(r[e], r[(e + 1) % 36])) { found++; break }        // bordo destro: dopo e è lontano
                if (up(r[(e + 1) % 36], r[e])) break                     // il tratto si interrompe
            }
        }
        return found
    }

    /** Distanza della meta dal centro della stanza meno la distanza della parete in quella direzione (negativo = dentro). */
    private fun wallMargin(room: Room, tx: Double, ty: Double): Double {
        val dx = tx - room.ox; val dy = ty - room.oy
        val d = hypot(dx, dy)
        val a = Math.toDegrees(atan2(-dy, dx))
        val k = (((a % 360) + 360) % 360 / 10).toInt() % 36
        val wall = min(room.prof[k], min(room.prof[(k + 1) % 36], room.prof[(k + 35) % 36]))
        if (wall >= 3.99) return 1.0          // in quella direzione non ha visto niente (porta, corridoio): non è stanza
        return d - wall
    }

    private fun insideFirstRoom(room: Room, tx: Double, ty: Double) = wallMargin(room, tx, ty) < -0.3

    /** Profilo fine di un giro (72 settori da 5°): distanza minima e punto più vicino per settore, centrato in (ox, oy). */
    private fun fineProfile(pts: List<FloatArray>, ox: Double, oy: Double): Pair<DoubleArray, Array<FloatArray?>> {
        val r = DoubleArray(72) { 9.0 }; val at = arrayOfNulls<FloatArray>(72)
        for (p in pts) {
            val d = hypot(p[0] - ox, p[1] - oy)
            if (d < 0.1) continue
            val a = Math.toDegrees(atan2(-(p[1] - oy), p[0] - ox))
            val k = (((a % 360) + 360) % 360 / 5).toInt() % 72
            if (d < r[k]) { r[k] = d; at[k] = p }
        }
        return r to at
    }

    /**
     * Porte viste da una fermata: due "stipiti" vicini (settori con un punto) con in mezzo, per 5–50°, solo cose
     * molto più lontane (o niente), e una larghezza tra gli stipiti di 60–130 cm. Restituisce il centro di ogni porta.
     */
    private fun findDoors(pts: List<FloatArray>, ox: Double, oy: Double, all: List<FloatArray> = pts): List<FloatArray> {
        // c'è un punto (di qualunque fermata) entro 15 cm da (x, y)?
        fun wallAt(x: Double, y: Double) = all.any { hypot(it[0] - x, it[1] - y) < 0.15 }
        val (r, at) = fineProfile(pts, ox, oy)
        val out = ArrayList<FloatArray>()
        for (l in 0 until 72) {
            val pl = at[l] ?: continue
            if (r[l] > 3.5) continue
            for (len in 1..10) {
                val rk = (l + len + 1) % 72
                val gap = (1..len).map { r[(l + it) % 72] }
                if (gap.any { it < r[l] + 1.0 }) break                    // dietro il varco deve esserci almeno 1 m in più
                val pr = at[rk] ?: continue
                if (r[rk] > 3.5 || gap.any { it < r[rk] + 1.0 }) continue
                val w = hypot((pl[0] - pr[0]).toDouble(), (pl[1] - pr[1]).toDouble())
                if (w !in 0.55..1.3) continue
                // una porta sta in un muro: oltre ciascuno stipite, sulla stessa linea, il muro continua (30 e 50 cm più in là)
                val ux = (pr[0] - pl[0]) / w; val uy = (pr[1] - pl[1]) / w
                val leftWall = wallAt(pl[0] - 0.3 * ux, pl[1] - 0.3 * uy) && wallAt(pl[0] - 0.5 * ux, pl[1] - 0.5 * uy)
                val rightWall = wallAt(pr[0] + 0.3 * ux, pr[1] + 0.3 * uy) && wallAt(pr[0] + 0.5 * ux, pr[1] + 0.5 * uy)
                if (leftWall && rightWall) { out += floatArrayOf((pl[0] + pr[0]) / 2, (pl[1] + pr[1]) / 2, w.toFloat()); break }
            }
        }
        return out
    }

    /** Ostacoli in mezzo visti da una fermata: centro di ogni tratto vicino con salto netto su entrambi i lati. */
    private fun findMiddleObstacles(pts: List<FloatArray>, ox: Double, oy: Double): List<FloatArray> {
        val (r, at) = fineProfile(pts, ox, oy)
        fun up(a: Double, b: Double) = b - a > 0.5 && b / a > 1.4
        val out = ArrayList<FloatArray>()
        for (k in 0 until 72) {
            if (at[k] == null || !up(r[k], r[(k + 71) % 72])) continue
            for (len in 2..24) {
                val e = (k + len - 1) % 72
                if (up(r[e], r[(e + 1) % 72])) {
                    val run = (0 until len).mapNotNull { at[(k + it) % 72] }
                    if (run.size >= 2) out += floatArrayOf(run.map { it[0] }.average().toFloat(), run.map { it[1] }.average().toFloat())
                    break
                }
                if (at[e] == null || up(r[(e + 1) % 72], r[e])) break
            }
        }
        return out
    }

    /** Unisce le cose viste da più fermate: entro [near] metri sono la stessa. Restituisce (x, y, volte vista). */
    private fun merge(all: List<FloatArray>, near: Double): List<FloatArray> {
        val m = ArrayList<FloatArray>()
        for (p in all) {
            val q = m.firstOrNull { hypot((it[0] - p[0]).toDouble(), (it[1] - p[1]).toDouble()) < near }
            if (q == null) m += floatArrayOf(p[0], p[1], 1f)
            else { q[0] = (q[0] * q[2] + p[0]) / (q[2] + 1); q[1] = (q[1] * q[2] + p[1]) / (q[2] + 1); q[2] += 1f }
        }
        return m
    }

    private fun roomProfile(pts: List<FloatArray>, ox: Double, oy: Double): DoubleArray {
        val r = DoubleArray(36) { 4.0 }
        for (p in pts) {
            val d = hypot(p[0] - ox, p[1] - oy)
            val a = Math.toDegrees(atan2(-(p[1] - oy), p[0] - ox))
            val k = (((a % 360) + 360) % 360 / 10).toInt() % 36
            if (d < r[k]) r[k] = d
        }
        return r
    }

    private fun startRoomMap(singleRoom: Boolean) {
        if (job?.isActive == true) return
        if (!robot.isReady) { say("Il robot non è collegato: torna alla faccia, aspetta che si colleghi e riprova."); return }
        job = lifecycleScope.launch {
            val stations = ArrayList<DoubleArray>()        // x, y, correzione angolo (rad), errore ICP (cm)
            val rooms = ArrayList<Room>()                  // stanze riconosciute (centro = prima fermata lì)
            val failed = ArrayList<DoubleArray>()         // mete dove non è riuscito ad andare
            val walls = ArrayList<DoubleArray>()          // ostacoli invisibili al laser trovati andando in retromarcia
            val scans = ArrayList<Pair<DoubleArray, List<FloatArray>>>()   // per fermata: posizione e punti (mondo)
            val trail = ArrayList<DoubleArray>()          // tratti percorsi (x1, y1, x2, y2): lì è libero
            val opens = ArrayList<List<FloatArray>>()     // per fermata: direzioni senza ritorno (mondo)
            val doorsSeen = ArrayList<FloatArray>(); val obstSeen = ArrayList<FloatArray>()
            val map = ArrayList<FloatArray>()
            val log = StringBuilder()
            try {
                level()
                robot.startHeading()
                robot.mappingFloor = true
                var px = 0.0; var py = 0.0; var pth = 0.0
                for (n in 1..MAX_STATIONS) {
                    Trace.log("MAPPA inizio fermata $n")
                    unstick()
                    val (local, mm) = kotlinx.coroutines.withTimeout(240_000) { scan360("Fermata $n") }
                    var err = 0.0
                    if (map.isNotEmpty()) {
                        val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { icp(map, local, doubleArrayOf(px, py, pth)) }
                        val jump = hypot(r[0] - px, r[1] - py)
                        if (r[4] >= 15 && jump < 0.6 && abs(r[2] - pth) < Math.toRadians(15.0)) { px = r[0]; py = r[1]; pth = r[2]; err = r[3] }
                        else log.appendLine("Fermata $n: allineamento scartato (${r[4].toInt()} punti, salto ${(jump * 100).toInt()} cm): uso le ruote")
                    }
                    val c = kotlin.math.cos(pth); val s = kotlin.math.sin(pth)
                    val world = local.map { p -> floatArrayOf((c * p[0] - s * p[1] + px).toFloat(), (s * p[0] + c * p[1] + py).toFloat()) }
                    map.addAll(world)
                    scans += doubleArrayOf(px, py) to world
                    opens += lastOpen.map { p -> floatArrayOf((c * p[0] - s * p[1] + px).toFloat(), (s * p[0] + c * p[1] + py).toFloat()) }
                    stations += doubleArrayOf(px, py, pth, err)
                    if (n == 1) rooms += Room(px, py, roomProfile(world, px, py))   // la stanza di partenza (per «solo questa stanza»)
                    log.appendLine("Fermata $n: x=${(px * 100).toInt()} y=${(py * 100).toInt()} cm, errore ${"%.1f".format(err)} cm, combaciamento ${"%.0f".format(mm * 100)}%")
                    mapView.showScan(map, emptyList(), stations.map { floatArrayOf(it[0].toFloat(), it[1].toFloat()) })
                    val dn = findDoors(world, px, py, map); val on = findMiddleObstacles(world, px, py)
                    doorsSeen += dn; obstSeen += on
                    val doors = merge(doorsSeen, 0.5); val obst = merge(obstSeen, 0.5)
                    mapView.setLabels(mapLabels(stations, emptyList(), emptyList()))   // porte e stanze le segna la persona
                    Trace.log("MAPPA fermata $n porte viste ${dn.joinToString(" ") { "(${(it[0] * 100).toInt()},${(it[1] * 100).toInt()} larga ${(it[2] * 100).toInt()})" }} ostacoli ${on.size}; in tutto porte ${doors.size}, ostacoli ${obst.size}")
                    Trace.log("MAPPA fermata $n x=${"%.2f".format(px)} y=${"%.2f".format(py)} th=${"%.1f".format(Math.toDegrees(pth))} err=${"%.1f".format(err)}")
                    if (n == MAX_STATIONS) { log.appendLine("Raggiunto il massimo di $MAX_STATIONS fermate."); break }
                    // dove andare: direzione con spazio libero, la meta più lontana dalle fermate già fatte
                    // tutta la casa: niente "stanze" (col laser a 13 cm un soggiorno aperto non si divide bene).
                    // Fermate distanti almeno SPACING l'una dall'altra e passi fino a 1,8 m: un ambiente normale = 2–3 giri.
                    if (!singleRoom) {
                        // tutta la casa: esplorazione a "frontiere" — va al bordo tra spazio visto libero e spazio mai visto,
                        // seguendo un percorso tra gli ostacoli (anche oltre le porte), e rifà il giro solo lì
                        val plan = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { planFrontier(scans, opens, trail, px, py, failed, walls = walls)
                            ?: planFrontier(scans, opens, trail, px, py, failed, escape = 6, walls = walls) }   // incastrato tra i mobili: prova a uscire
                        if (plan == null) { log.appendLine("Non c'è più spazio inesplorato raggiungibile: casa finita."); break }
                        val (wps, info) = plan
                        Trace.log("MAPPA esploro: $info, tappe ${wps.joinToString(" ") { "(${(it[0] * 100).toInt()},${(it[1] * 100).toInt()})" }}")
                        log.appendLine("Fermata $n → $info")
                        var moved = 0.0
                        for (wp in wps) {
                            val dx = wp[0] - px; val dy = wp[1] - py
                            val seg = hypot(dx, dy)
                            if (seg < 0.15 || (seg < 0.35 && wp !== wps.last())) continue   // tappe minuscole: le salto
                            val b = Math.toDegrees(atan2(-dy, dx))
                            val turn = norm(b - 180 - (robot.heading - Math.toDegrees(pth)))
                            say("Esploro: ${info}. Giro di ${turn.toInt()}° e indietro di ${(seg * 100).toInt()} cm…")
                            if (abs(turn) > 3) { robot.turnDegrees(abs(turn), right = turn < 0); waitTurn() }
                            val h2 = robot.heading - Math.toDegrees(pth)
                            val done = kotlinx.coroutines.withTimeout(30_000L + (seg * 20_000).toLong()) { driveBack(seg * 100) } / 100
                            val dir = Math.toRadians(h2 + 180)
                            val ox = px; val oy = py
                            px += done * kotlin.math.cos(dir); py -= done * kotlin.math.sin(dir)
                            trail += doubleArrayOf(ox, oy, px, py)
                            moved += done
                            if (done < seg - 0.15) {
                                // bloccato: segno l'ostacolo appena dietro, così il prossimo percorso passa altrove
                                for (r in listOf(0.2, 0.3)) walls += doubleArrayOf(px + r * kotlin.math.cos(dir), py - r * kotlin.math.sin(dir))
                                failed += wp
                                break
                            }          // ostacolo o bordo: mi fermo qui e rifaccio il giro
                        }
                        if (moved < 0.2) {
                            failed += wps.last()
                            log.appendLine("Fermata $n: non sono riuscito ad andare di là, la prossima volta provo altrove")
                        }
                        continue
                    }
                    val maxGo = if (singleRoom) 0.9 else 1.8
                    val need = if (singleRoom) 0.45 else SPACING
                    var bestB = 0.0; var bestScore = 0.0; var bestGo = 0.0
                    for (k in 0 until 36) {
                        val b = k * 10.0
                        val free = freeToward(world, px, py, b)
                        val go = min(free - 0.35, maxGo)
                        if (go < 0.3) continue
                        val tx = px + go * kotlin.math.cos(Math.toRadians(b)); val ty = py - go * kotlin.math.sin(Math.toRadians(b))
                        if (singleRoom && !insideFirstRoom(rooms[0], tx, ty)) continue
                        if (failed.any { hypot(it[0] - tx, it[1] - ty) < 0.5 }) continue
                        val novelty = stations.minOf { hypot(it[0] - tx, it[1] - ty) }
                        if (novelty > bestScore) { bestScore = novelty; bestB = b; bestGo = go }
                    }
                    if (bestScore < need) { log.appendLine(if (singleRoom) "Nessun posto nuovo in questa stanza: finito." else "Nessun posto nuovo raggiungibile: finito."); break }
                    // la direzione di marcia (retromarcia) è il muso + 180°, nel sistema del giroscopio corretto da ICP
                    // (nei punti l'asse y è capovolto, quindi una rotazione pth dei punti è −pth negli angoli)
                    val heading = robot.heading - Math.toDegrees(pth)
                    val turn = norm(bestB - 180 - heading)
                    say("Vado verso un posto nuovo: giro di ${turn.toInt()}° e indietro di ${(bestGo * 100).toInt()} cm…")
                    if (abs(turn) > 3) { robot.turnDegrees(abs(turn), right = turn < 0); waitTurn() }
                    val h2 = robot.heading - Math.toDegrees(pth)
                    val done = kotlinx.coroutines.withTimeout(30_000L + (bestGo * 20_000).toLong()) { driveBack(bestGo * 100) } / 100
                    val dir = Math.toRadians(h2 + 180)
                    if (done < 0.2) {
                        failed += doubleArrayOf(px + bestGo * kotlin.math.cos(Math.toRadians(bestB)), py - bestGo * kotlin.math.sin(Math.toRadians(bestB)))
                        log.appendLine("Fermata $n: non sono riuscito ad andare di là (${(done * 100).toInt()} cm), la prossima volta provo altrove")
                    }
                    px += done * kotlin.math.cos(dir); py -= done * kotlin.math.sin(dir)
                }
                saveLaserMap(stations, map)
                speak("Ho finito la mappa: ${stations.size} fermate.")
                say("Mappa finita: ${stations.size} fermate, ${map.size} punti.\n$log\nRosso = pareti e mobili, linea = percorso. Ora tocca la mappa per segnare le porte e i nomi delle stanze.")
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                robot.stop(); if (map.isNotEmpty()) saveLaserMap(stations, map)
                say("Mappa interrotta: una fermata ci ha messo troppo (robot bloccato?). Mappa salvata fin qui.\n$log")
            } catch (e: kotlinx.coroutines.CancellationException) {
                robot.stop(); if (map.isNotEmpty()) saveLaserMap(stations, map)
                throw e
            } catch (e: Exception) {
                robot.stop()
                if (map.isNotEmpty()) saveLaserMap(stations, map)
                say("Mappa interrotta: ${e.message}\n$log")
            } finally {
                robot.mappingFloor = false; robot.rearFloorAt = 0L
            }
        }
    }

    private var tts: android.speech.tts.TextToSpeech? = null
    private fun speak(text: String) {
        val t = tts
        if (t != null) { t.speak(text, android.speech.tts.TextToSpeech.QUEUE_ADD, null, "clooi"); return }
        tts = android.speech.tts.TextToSpeech(this) { st ->
            if (st == android.speech.tts.TextToSpeech.SUCCESS) {
                tts?.setLanguage(java.util.Locale.ITALIAN)
                tts?.speak(text, android.speech.tts.TextToSpeech.QUEUE_ADD, null, "clooi")
            }
        }
    }

    private fun mapLabels(stations: List<DoubleArray>, doors: List<FloatArray>, obst: List<FloatArray>): List<TopView.Label> {
        val labels = ArrayList<TopView.Label>()
        stations.forEachIndexed { i, st -> labels += TopView.Label(st[0].toFloat(), st[1].toFloat(), "${i + 1}", Color.parseColor("#7CFC7C")) }
        doors.forEach { labels += TopView.Label(it[0], it[1], if (it[2] > 1f) "porta ×${it[2].toInt()}" else "porta?", Color.parseColor("#FFD54F")) }
        obst.forEach { labels += TopView.Label(it[0], it[1], "ostacolo", Color.parseColor("#4FA8FF")) }
        return labels
    }

    private val mapFile get() = java.io.File(filesDir, "laser_map.json")

    /** Carica l'ultima mappa e la disegna con le porte e le stanze segnate a mano. */
    private fun showSavedMap() {
        if (job?.isActive == true) return
        try {
            val j = org.json.JSONObject(mapFile.readText())
            val f = j.getJSONArray("fermate"); val pa = j.getJSONArray("punti")
            val stations = (0 until f.length()).map { val a = f.getJSONArray(it); doubleArrayOf(a.getDouble(0), a.getDouble(1), a.getDouble(2)) }
            val map = (0 until pa.length()).map { val a = pa.getJSONArray(it); floatArrayOf(a.getDouble(0).toFloat(), a.getDouble(1).toFloat()) }
            mapView.showScan(map, emptyList(), stations.map { floatArrayOf(it[0].toFloat(), it[1].toFloat()) })
            mapView.setLabels(savedLabels(j, stations))
            val nd = j.optJSONArray("porte")?.length() ?: 0; val nr = j.optJSONArray("stanze")?.length() ?: 0
            say("Ultima mappa: ${stations.size} fermate, ${map.size} punti. Segnate a mano: $nd porte, $nr stanze.\n" +
                "Tocca la mappa dove c'è una porta o in mezzo a una stanza per segnarla. Tocca vicino a una scritta per toglierla.")
        } catch (e: Exception) { say("Non trovo una mappa salvata: ${e.message}") }
    }

    private fun savedLabels(j: org.json.JSONObject, stations: List<DoubleArray>): List<TopView.Label> {
        val labels = ArrayList(mapLabels(stations, emptyList(), emptyList()))
        j.optJSONArray("porte")?.let { a -> for (i in 0 until a.length()) { val p = a.getJSONArray(i); labels += TopView.Label(p.getDouble(0).toFloat(), p.getDouble(1).toFloat(), "porta", Color.parseColor("#FFD54F")) } }
        j.optJSONArray("stanze")?.let { a -> for (i in 0 until a.length()) { val p = a.getJSONArray(i); labels += TopView.Label(p.getDouble(0).toFloat(), p.getDouble(1).toFloat(), p.getString(2), Color.parseColor("#FF8AD8")) } }
        return labels
    }

    /** Tocco sulla mappa: togli la scritta vicina, oppure segna una porta o il nome di una stanza. */
    private fun markAt(x: Float, y: Float) {
        if (job?.isActive == true) return
        val j = try { org.json.JSONObject(mapFile.readText()) } catch (e: Exception) { return }
        val doors = j.optJSONArray("porte") ?: org.json.JSONArray().also { j.put("porte", it) }
        val rooms = j.optJSONArray("stanze") ?: org.json.JSONArray().also { j.put("stanze", it) }
        fun near(a: org.json.JSONArray): Int? = (0 until a.length()).firstOrNull { val p = a.getJSONArray(it); hypot(p.getDouble(0) - x, p.getDouble(1) - y) < 0.3 }
        fun save() { mapFile.writeText(j.toString()); showSavedMap() }
        val nd = near(doors); val nr = near(rooms)
        if (nd != null || nr != null) {
            val what = if (nd != null) "la porta" else "«${rooms.getJSONArray(nr!!).getString(2)}»"
            android.app.AlertDialog.Builder(this).setMessage("Togliere $what?")
                .setPositiveButton("Togli") { _, _ -> if (nd != null) doors.remove(nd) else rooms.remove(nr!!); save() }
                .setNegativeButton("No", null).show()
            return
        }
        val input = android.widget.EditText(this).apply { hint = "es. cucina"; isSingleLine = true }
        android.app.AlertDialog.Builder(this).setTitle("Cosa c'è qui?")
            .setView(input)
            .setPositiveButton("Porta") { _, _ -> doors.put(org.json.JSONArray(listOf(x.toDouble(), y.toDouble()))); save() }
            .setNeutralButton("Stanza (scrivi il nome)") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) say("Scrivi il nome della stanza nella casella, poi premi «Stanza».")
                else { rooms.put(org.json.JSONArray(listOf(x.toDouble(), y.toDouble(), name))); save() }
            }
            .setNegativeButton("Annulla", null).show()
    }

    /** Rifà il riconoscimento delle porte sull'ultima mappa salvata, senza muovere il robot. */
    private fun reanalyze() {
        if (job?.isActive == true) return
        try {
            val j = org.json.JSONObject(java.io.File(filesDir, "laser_map.json").readText())
            val f = j.getJSONArray("fermate"); val pa = j.getJSONArray("punti")
            val stations = (0 until f.length()).map { val a = f.getJSONArray(it); doubleArrayOf(a.getDouble(0), a.getDouble(1), a.getDouble(2)) }
            val map = (0 until pa.length()).map { val a = pa.getJSONArray(it); floatArrayOf(a.getDouble(0).toFloat(), a.getDouble(1).toFloat()) }
            val sb = StringBuilder("Rianalisi dell'ultima mappa: ${stations.size} fermate, ${map.size} punti.\n")
            val seen = ArrayList<FloatArray>()
            stations.forEachIndexed { i, st ->
                val near = map.filter { hypot(it[0] - st[0], it[1] - st[1]) < 4.0 }
                val d = findDoors(near, st[0], st[1], map)
                seen += d
                sb.appendLine("Fermata ${i + 1}: " + if (d.isEmpty()) "nessuna porta" else d.joinToString(" ") { "porta x=${(it[0] * 100).toInt()} y=${(it[1] * 100).toInt()} larga ${(it[2] * 100).toInt()} cm" })
            }
            val doors = merge(seen, 0.5)
            mapView.showScan(map, emptyList(), stations.map { floatArrayOf(it[0].toFloat(), it[1].toFloat()) })
            mapView.setLabels(mapLabels(stations, doors, emptyList()))
            sb.appendLine("In tutto ${doors.size} porte.")
            Trace.log("RIANALISI " + sb.toString().replace("\n", " | "))
            say(sb.toString())
        } catch (e: Exception) { say("Non trovo una mappa salvata: ${e.message}") }
    }

    private fun saveLaserMap(stations: List<DoubleArray>, pts: List<FloatArray>) {
        try {
            val j = org.json.JSONObject()
            j.put("creata", System.currentTimeMillis())
            j.put("fermate", org.json.JSONArray().apply { stations.forEach { put(org.json.JSONArray(listOf(it[0], it[1], it[2]))) } })
            j.put("punti", org.json.JSONArray().apply { pts.forEach { put(org.json.JSONArray(listOf(it[0].toDouble(), it[1].toDouble()))) } })
            java.io.File(filesDir, "laser_map.json").writeText(j.toString())
            Trace.log("MAPPA salvata: ${stations.size} fermate, ${pts.size} punti")
        } catch (e: Exception) { Trace.log("MAPPA non salvata: ${e.message}") }
    }

    /** Prova 4: giro alla fermata A, retromarcia di ~50 cm, giro alla fermata B, poi si allineano i due giri. */
    private fun startTwoStations() {
        if (job?.isActive == true) return
        if (!robot.isReady) { say("Il robot non è collegato: torna alla faccia, aspetta che si colleghi e riprova."); return }
        job = lifecycleScope.launch {
            try {
                level()
                robot.startHeading()
                val (a, mmA) = scan360("Fermata A")
                val g0 = medianGrid()
                val before = g0?.let { centre(it) }
                val h = robot.heading
                say("Retromarcia di circa 50 cm…")
                val odo0 = robot.odometerCm
                var lastOdo = odo0; var lastAt = SystemClock.elapsedRealtime()
                while (abs(robot.odometerCm - odo0) < 50) {
                    robot.move(-55, 0, 0.3, raw = true)
                    delay(100)
                    if (abs(robot.odometerCm - lastOdo) > 0.5) { lastOdo = robot.odometerCm; lastAt = SystemClock.elapsedRealtime() }
                    else if (SystemClock.elapsedRealtime() - lastAt > 2500) break      // bordo o ostacolo: si ferma lì
                }
                robot.stop()
                val timeCm = abs(robot.odometerCm - odo0)
                val g1 = medianGrid()
                val after = g1?.let { centre(it) }
                val turnedWhileMoving = robot.heading - h
                val (bLocal, mmB) = scan360("Fermata B")
                // stima iniziale: ruote (tempo) lungo la direzione di retromarcia, rotazione 0 (gli angoli sono già del giroscopio)
                val dir = Math.toRadians(h + 180)
                val guess = doubleArrayOf(timeCm / 100 * kotlin.math.cos(dir), -timeCm / 100 * kotlin.math.sin(dir), 0.0)
                val r = icp(a, bLocal, guess)
                val icpCm = hypot(r[0], r[1]) * 100
                val laserCm = if (before != null && after != null && before < 3800) (before - after) / 10.0 else null
                val c = kotlin.math.cos(r[2]); val s = kotlin.math.sin(r[2])
                val bWorld = bLocal.map { p -> floatArrayOf((c * p[0] - s * p[1] + r[0]).toFloat(), (s * p[0] + c * p[1] + r[1]).toFloat()) }
                mapView.showScan(a, bWorld, listOf(floatArrayOf(0f, 0f), floatArrayOf(r[0].toFloat(), r[1].toFloat())))
                val report = "Due fermate finite.\n" +
                    "Spostamento secondo le ruote (tempo): ${timeCm.toInt()} cm\n" +
                    "Secondo il laser al centro: ${laserCm?.let { "${it.toInt()} cm" } ?: "— (niente davanti entro 4 m)"}\n" +
                    "Secondo l'allineamento dei due giri: ${icpCm.toInt()} cm, rotazione corretta ${"%.1f".format(Math.toDegrees(r[2]))}°\n" +
                    "Errore medio dell'allineamento: ${"%.1f".format(r[3])} cm su ${r[4].toInt()} punti\n" +
                    "Combaciamento interno: A ${"%.0f".format(mmA * 100)}%, B ${"%.0f".format(mmB * 100)}%; giro durante la retromarcia ${"%.1f".format(turnedWhileMoving)}°\n\n" +
                    "Misura col metro quanto si è spostato davvero (dal nastro alla nuova posizione delle ruote) e scrivilo nella chat con «Copia i risultati». " +
                    "Rosso = fermata A, azzurro = fermata B: se le pareti si sovrappongono la mappa funziona."
                say(report)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                robot.stop()
                say("Prova 4 non riuscita: ${e.message}")
            }
        }
    }
    // =====================================================================================

    /** Mappa vista dall'alto: percorso (azzurro), via (verde), ostacoli visti dal laser (rosso), griglia ogni 50 cm. */
    class TopView(ctx: Context) : View(ctx) {
        private val track = ArrayList<FloatArray>()
        private val obstacles = ArrayList<FloatArray>()
        var floorY: Float? = null
        private var scanMode = false

        /** Mostra un giro panoramico: robot al centro, punti del laser intorno. */
        private val second = ArrayList<FloatArray>()
        /** Scritte sulla mappa: posizione (x, y), testo, colore. */
        class Label(val x: Float, val y: Float, val text: String, val color: Int)
        private val labels = ArrayList<Label>()
        fun setLabels(l: List<Label>) { labels.clear(); labels.addAll(l); invalidate() }
        /** Tocco sulla mappa: riceve la posizione in metri (stesse coordinate dei punti). */
        var onTap: ((Float, Float) -> Unit)? = null
        private var vCx = 0f; private var vCz = 0f; private var vScale = 1f
        override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
            if (onTap == null) return false
            if (e.action == android.view.MotionEvent.ACTION_UP) onTap?.invoke((e.x - width / 2f) / vScale + vCx, (e.y - height / 2f) / vScale + vCz)
            return true
        }
        private val labelP = Paint().apply { textSize = 30f; isAntiAlias = true; isFakeBoldText = true }
        private val labelBg = Paint().apply { color = Color.parseColor("#CC0B0F14") }
        private val dot2 = Paint().apply { color = Color.parseColor("#4FA8FF"); isAntiAlias = true }

        /** Mostra uno o due giri: punti rossi (fermata A), azzurri (fermata B), percorso tra le fermate. */
        fun showScan(pts: List<FloatArray>, pts2: List<FloatArray> = emptyList(), path: List<FloatArray> = listOf(floatArrayOf(0f, 0f))) {
            scanMode = true
            track.clear(); obstacles.clear(); second.clear()
            track.addAll(path); labels.clear()
            obstacles.addAll(pts)
            second.addAll(pts2)
            invalidate()
        }
        private val grid = Paint().apply { color = Color.parseColor("#33FFFFFF"); strokeWidth = 1f }
        private val line = Paint().apply { color = Color.parseColor("#5FF5E0"); strokeWidth = 4f; isAntiAlias = true }
        private val dot = Paint().apply { color = Color.parseColor("#FF5A5A"); isAntiAlias = true }
        private val startP = Paint().apply { color = Color.parseColor("#7CFC7C"); isAntiAlias = true }
        private val text = Paint().apply { color = Color.parseColor("#99FFFFFF"); textSize = 28f; isAntiAlias = true }

        fun addTrack(x: Float, y: Float, z: Float) {
            if (floorY == null) floorY = y - 0.13f
            if (scanMode) return
            val last = track.lastOrNull()
            if (last == null || hypot((last[0] - x).toDouble(), (last[1] - z).toDouble()) > 0.02) track += floatArrayOf(x, z)
        }
        fun addObstacles(pts: List<FloatArray>) {
            if (scanMode) return
            obstacles.addAll(pts)
            while (obstacles.size > 4000) obstacles.removeAt(0)
        }
        fun clearTrack() { scanMode = false; track.clear(); obstacles.clear(); second.clear() }

        override fun onDraw(c: Canvas) {
            c.drawColor(Color.parseColor("#0B0F14"))
            val all = track + obstacles + second
            val cx = if (track.isEmpty()) 0f else track.first()[0]
            val cz = if (track.isEmpty()) 0f else track.first()[1]
            var span = 1.0f
            for (p in all) span = max(span, max(abs(p[0] - cx), abs(p[1] - cz)))
            span = min(span * 1.15f, 6f)
            val scale = min(width, height) / (2 * span)
            vCx = cx; vCz = cz; vScale = scale
            fun sx(x: Float) = width / 2f + (x - cx) * scale
            fun sy(z: Float) = height / 2f + (z - cz) * scale
            var g = -6f
            while (g <= 6f) {
                c.drawLine(sx(cx + g), 0f, sx(cx + g), height.toFloat(), grid)
                c.drawLine(0f, sy(cz + g), width.toFloat(), sy(cz + g), grid)
                g += 0.5f
            }
            for (p in obstacles) c.drawCircle(sx(p[0]), sy(p[1]), 4f, dot)
            for (p in second) c.drawCircle(sx(p[0]), sy(p[1]), 4f, dot2)
            for (i in 1 until track.size) c.drawLine(sx(track[i - 1][0]), sy(track[i - 1][1]), sx(track[i][0]), sy(track[i][1]), line)
            track.firstOrNull()?.let { c.drawCircle(sx(it[0]), sy(it[1]), 10f, startP) }
            track.lastOrNull()?.let { c.drawCircle(sx(it[0]), sy(it[1]), 8f, line) }
            for (l in labels) {
                val x = sx(l.x); val y = sy(l.y)
                labelP.color = l.color
                c.drawCircle(x, y, 7f, labelP)
                val w = labelP.measureText(l.text)
                c.drawRect(x + 10f, y - 26f, x + 14f + w, y + 6f, labelBg)
                c.drawText(l.text, x + 12f, y, labelP)
            }
            c.drawText("griglia: 50 cm", 16f, height - 16f, text)
        }
    }
}
