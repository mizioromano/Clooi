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
import java.util.Locale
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
    companion object {
        const val STEPS = 24; const val MAX_RANGE = 2100; const val LONG_RANGE = 3000; const val MAX_LEG_PATH = 3.5; const val MAX_STATIONS = 35; const val SHORT_LEG = 1.0; const val ROOM_STOPS = 2; const val SPACING = 1.1
        /** Inclinazione (gradi) che in retromarcia vuol dire "sto salendo su qualcosa": mi fermo e torno giù. */
        const val TILT_MAX_DEG = 7.0
        /** Inclinazione (gradi) da fermo oltre la quale il giro col laser sarebbe sbagliato (sollevato o sopra un mobile). */
        const val TILT_LIFTED_DEG = 10.0
        /** Se il giroscopio non vede girare per tanto (ms), il giro è bloccato: inutile aspettare 8 s. */
        const val TURN_STALL_MS = 2200L
        /** Errore accettato nei passi del giro da 15° (la direzione vera la misura comunque il giroscopio). */
        const val SCAN_TURN_TOL = 4.0
        /** Fermate di fila senza riuscire a spostarsi: sono in trappola, salvo e finisco. */
        const val MAX_STUCK_STATIONS = 2
    }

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
        if (Trace.file == null) Trace.file = java.io.File(filesDir, "registro_prova.txt")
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
        col.addView(button("📤 Invia la prova a Claude") { uploadProva("a mano") })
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
        if (paused) { paused = false; resumedAt = SystemClock.elapsedRealtime(); Trace.log("PAUSA finita: riprendo la prova") }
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
        // 0.78: una telefonata (o lo schermo che si spegne) non butta più via la prova: il robot si ferma e la prova
        // aspetta. Quando l'app torna davanti riparte da dove era (il giro in corso lo rifà da capo).
        if (job?.isActive == true) {
            paused = true; pauseCount++
            robot.stop()
            Trace.log("PAUSA app in secondo piano (telefonata?): robot fermo, la prova aspetta")
        } else stopTest(null)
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
     * 0.70: la frequenza si misura sulle letture di QUELLA zona tra 1,8 e 4 m (non su tutte le immagini): in 0.68 su
     * 25000 immagini quasi tutte vicine nessun picco superava il 5% e il filtro non imparava niente ("-/-").
     */
    private val junkHist = Array(64) { IntArray(220) }
    private val junkCount = IntArray(64)          // per zona: letture tra 1,8 e 4 m contate
    @Volatile private var junkFrames = 0
    private fun learnJunk(g: IntArray) {
        synchronized(junkHist) {
            junkFrames++
            for (i in 0 until 64) { val b = (g[i] - 1800) / 10; if (g[i] >= 1800 && b in 0 until 220) { junkHist[i][b]++; junkCount[i]++ } }
        }
    }
    private fun isJunk(zone: Int, mm: Int): Boolean {
        if (mm < 1800 || mm >= 4000) return false
        val b = (mm - 1800) / 10
        synchronized(junkHist) {
            val tot = junkCount[zone]
            if (tot < 100) return false
            var c = 0
            for (k in b - 3..b + 3) if (k in 0 until 220) c += junkHist[zone][k]
            return c > tot * 0.25
        }
    }
    private fun junkSummary(): String = synchronized(junkHist) {
        (0 until 8).joinToString(" ") { row ->
            listOf(4, 5).joinToString("/") { col ->
                val z = row * 8 + col; val h = junkHist[z]
                var bestB = 0; var bestC = 0
                for (b in 0 until 220) { var c = 0; for (k in b - 3..b + 3) if (k in 0 until 220) c += h[k]; if (c > bestC) { bestC = c; bestB = b } }
                if (junkCount[z] >= 100 && bestC > junkCount[z] * 0.25) "${1800 + bestB * 10}" else "-"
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

    @Volatile private var paused = false
    @Volatile private var pauseCount = 0
    @Volatile private var resumedAt = 0L

    /** Se l'app è in pausa aspetta che torni davanti (robot fermo) e che il laser riparta. true = c'è stata una pausa. */
    private suspend fun waitIfPaused(): Boolean {
        if (!paused) return false
        robot.stop()
        say("In pausa: riprendo quando torni nell'app…")
        while (paused) delay(200)
        // la fotocamera (e il laser) si riaprono in onResume: aspetto immagini nuove
        val t0 = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - t0 < 8000 && (laser == null || SystemClock.elapsedRealtime() - resumedAt < 1500)) delay(100)
        return true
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

    /** Angolo (gradi, antiorario) della riga [k] del laser rispetto al centro, come in [horizontal]. */
    private fun rowOffset(k: Int): Double = -((k + 0.5) / 8 - 0.5) * 45.0

    /** Distanza grezza (mm) della riga [k] dalle colonne 4/5, senza tagli: la minore delle due valide, 0 = niente. */
    private fun rawRow(g: IntArray, k: Int): Int {
        val a = g[k * 8 + 4]; val b = g[k * 8 + 5]
        return when { a > 0 && b > 0 -> min(a, b); a > 0 -> a; else -> max(b, 0) }
    }

    /** Colonne 4, 5 e 6 della riga [k] vedono la stessa superficie verticale (entro 2,5% o 5 cm)? */
    private fun wallColumns(g: IntArray, k: Int): Boolean {
        val v0 = g[k * 8 + 4]; val v1 = g[k * 8 + 5]; val v2 = g[k * 8 + 6]
        if (v0 <= 0 || v1 <= 0 || v2 <= 0) return false
        val hi = max(v0, max(v1, v2)); val lo = min(v0, min(v1, v2))
        return (hi - lo).toDouble() <= max(50.0, 0.025 * hi)
    }

    /*
     * 0.70: letture tra 2,1 e 3 m. Nel registro 0.68 ci sono pareti vere a 2,2–2,6 m (fermata 10 verso 135–210°,
     * fermate 12–13 a ~2,6 m) che MAX_RANGE buttava via, e fantasmi alla stessa distanza. Differenze misurate:
     * una parete vera dà lo stesso valore nelle colonne 4/5/6 (entro ~25 mm), nella riga accanto e nel passo
     * accanto (15° dopo la stessa direzione cade su un'altra riga); un fantasma è legato alla zona, quindi
     * cambia tra colonne (es. 2373/2884/2867/2658) e non si ritrova nel passo vicino.
     * Restituisce la distanza (mm) se la lettura è credibile, altrimenti 0.
     */
    private fun farReading(scans: List<Pair<Double, IntArray>>, i: Int, k: Int): Int {
        val (h, g) = scans[i]
        val d = rawRow(g, k)
        if (d <= MAX_RANGE || d > LONG_RANGE) return 0
        if (!wallColumns(g, k)) return 0
        if (isJunk(k * 8 + 4, g[k * 8 + 4]) && isJunk(k * 8 + 5, g[k * 8 + 5])) return 0
        var rowOk = false
        for (kk in intArrayOf(k - 1, k + 1)) {
            if (kk !in 0 until 8) continue
            val d2 = rawRow(g, kk)
            if (d2 > 0 && abs(d2 - d).toDouble() <= 0.06 * d && wallColumns(g, kk)) rowOk = true
        }
        if (!rowOk) return 0
        val a = h + rowOffset(k)
        for (j in intArrayOf(i - 1, i + 1)) {
            if (j !in scans.indices) continue
            val (h2, g2) = scans[j]
            if (abs(h2 - h) < 5.0) continue          // stesso angolo (giro non riuscito): non è una seconda misura
            for (kk in 0 until 8) {
                if (abs(norm(h2 + rowOffset(kk) - a)) > 4.5) continue
                val d2 = rawRow(g2, kk)
                if (d2 > 0 && abs(d2 - d).toDouble() <= 0.05 * d) return d
            }
        }
        return 0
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
        var i = 0
        while (i <= STEPS) {
            if (robot.isLifted) {
                // sollevato a metà giro: i dati sono da buttare. Aspetto che mi rimettano giù e ricomincio il giro da capo.
                if (!waitPutDown()) throw IllegalStateException("mi hai sollevato e non mi hai rimesso giù")
                scans.clear(); i = 0; continue
            }
            if (waitIfPaused()) { scans.clear(); i = 0; continue }      // pausa a metà giro: lo rifaccio da capo
            val pc = pauseCount
            say("$label: ${i * 360 / STEPS}° di 360…")
            val g = medianGrid() ?: throw IllegalStateException("il laser non risponde")
            if (pauseCount != pc) continue                                  // la pausa è arrivata adesso: al giro dopo
            scans += robot.heading to g
            Trace.log("PANO h=${"%.1f".format(robot.heading)} " + g.joinToString(","))
            if (i < STEPS) {
                // tolleranza larga: la direzione vera di ogni passo la misura il giroscopio, le correzioni fini costano secondi
                val t = turnFree(360.0 / STEPS, right = false, tol = SCAN_TURN_TOL)
                if (!t.ok) {
                    if (robot.isLifted) { putDownOrQuit(); scans.clear(); i = 0; continue }   // sollevato: giro da capo
                    if (pauseCount != pc) { scans.clear(); i = 0; continue }                    // fermato dalla pausa
                    Trace.log("MAPPA ancora bloccato: giro interrotto a ${i * 360 / STEPS}°")
                    scans += robot.heading to g; break
                }
            }
            i++
        }
        val pts = ArrayList<FloatArray>()
        val open = ArrayList<FloatArray>()
        var farKept = 0; var farDropped = 0
        // Ogni zona del laser è un cono largo 45/8 = 5,6° e dà il bersaglio più vicino dentro il cono. Sullo spigolo di
        // una porta il cono vede in parte lo stipite e in parte il vuoto, e il punto veniva messo al centro del cono:
        // lo stipite "cresceva" di metà cono (5–9 cm a 1–2 m) e il varco si stringeva. Il giro a passi di 15° guarda
        // ogni direzione con 3 zone diverse sfasate: una zona che vede lontano dimostra che il suo cono è libero fino a
        // lì, quindi il punto vicino va messo solo nella parte del suo cono che nessun'altra zona ha visto libera.
        val ZW = 45.0 / 8; val B = 720            // bin da 0,5°
        val freeTo = DoubleArray(B)
        class Rd(val a: Double, val r: Double)    // a = gradi nel verso della mappa (h + 180 + o), r = metri (0 = aperto)
        val rds = ArrayList<Rd>(); val openA = ArrayList<Double>()
        fun coneBins(a: Double): IntRange = (kotlin.math.floor((a - ZW / 2) * 2).toInt() + 1) until kotlin.math.floor((a + ZW / 2) * 2).toInt()
        for (i in 0 until scans.size - 1) for ((k, od) in horizontal(scans[i].second).withIndex()) {
            val h = scans[i].first; val o = od.first; var d = od.second
            if (d <= 0) {
                // oltre 2,1 m: tengo solo le pareti lontane coerenti (vedi farReading), il resto è "niente"
                val f = farReading(scans, i, k)
                if (f > 0) { d = f; farKept++ } else if (rawRow(scans[i].second, k) > MAX_RANGE) farDropped++
            }
            if (d <= 0 || d > 4000) {
                // nessun ritorno affidabile: lì è libero almeno fino a 1,9 m
                // tutto il cono è libero: 3 raggi (centro e ±2°) così anche la mappa lo vede libero per intero
                openA += h + 180 + o
                for (da in doubleArrayOf(-2.0, 0.0, 2.0)) {
                    val a = Math.toRadians(h + 180 + o + da)
                    open += floatArrayOf((1.9 * kotlin.math.cos(a)).toFloat(), (-1.9 * kotlin.math.sin(a)).toFloat())
                }
                continue
            }
            rds += Rd(h + 180 + o, d / 1000.0)
        }
        for (rd in rds) for (b in coneBins(rd.a)) freeTo[Math.floorMod(b, B)] = max(freeTo[Math.floorMod(b, B)], rd.r)
        for (a in openA) for (b in coneBins(a)) freeTo[Math.floorMod(b, B)] = max(freeTo[Math.floorMod(b, B)], 1.9)
        var moved = 0; var dropped = 0
        for (rd in rds) {
            val tol = max(0.05, 0.04 * rd.r)
            val keep = coneBins(rd.a).filter { freeTo[Math.floorMod(it, B)] < rd.r + tol }
            if (keep.isEmpty()) { dropped++; continue }          // tutto il cono visto libero più in là: lettura sbagliata
            val am = (keep.first() + keep.last() + 1) / 4.0      // centro della parte rimasta, gradi
            if (abs(am - rd.a) > 0.3) moved++
            val a = Math.toRadians(am)          // la retrocamera guarda all'indietro (già nel verso di rd.a)
            pts += floatArrayOf((rd.r * kotlin.math.cos(a)).toFloat(), (-rd.r * kotlin.math.sin(a)).toFloat())
        }
        Trace.log("LASER bordi dei coni: $moved punti spostati verso l'ostacolo, $dropped tolti")
        // mobili bassi (divano, letto): la colonna alta li vede vicini sopra il pavimento libero. Diventano "parete".
        for ((h, g) in scans.dropLast(1)) for (k in 0 until 8) {
            val d = g[k * 8 + 7]
            if (d <= 0 || d > 500) continue
            val a = Math.toRadians(h + 180 - ((k + 0.5) / 8 - 0.5) * 45.0)
            val r = d * 0.94 / 1000.0
            pts += floatArrayOf((r * kotlin.math.cos(a)).toFloat(), (-r * kotlin.math.sin(a)).toFloat())
        }
        lastOpen = open
        Trace.log("LASER lontane 2,1–3 m: tenute $farKept, scartate $farDropped (fantasmi o non coerenti)")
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

    /** Distanza media (m) dei punti [b] messi nella posa [p] dal punto più vicino di [a], troncata a 15 cm (più bassa = meglio). */
    private fun alignScore(a: List<FloatArray>, b: List<FloatArray>, p: DoubleArray): Double {
        if (b.isEmpty()) return 0.15
        val c = kotlin.math.cos(p[2]); val s = kotlin.math.sin(p[2])
        var sum = 0.0
        for (q in b) {
            val x = c * q[0] - s * q[1] + p[0]; val y = s * q[0] + c * q[1] + p[1]
            var best = 0.0225
            for (r in a) { val d = (r[0] - x) * (r[0] - x) + (r[1] - y) * (r[1] - y); if (d < best) best = d }
            sum += sqrt(best)
        }
        return sum / b.size
    }

    /** ICP solo di spostamento: l'angolo resta quello del giroscopio. Toglie il 20% di coppie peggiori. (x, y, angolo, 0, coppie) */
    private fun icpShift(a: List<FloatArray>, b: List<FloatArray>, guess: DoubleArray): DoubleArray {
        var tx = guess[0]; var ty = guess[1]; val th = guess[2]
        val c = kotlin.math.cos(th); val s = kotlin.math.sin(th)
        var used = 0
        for (iter in 0 until 40) {
            val maxD = if (iter < 10) 0.5 else if (iter < 25) 0.25 else 0.12
            val ds = ArrayList<Double>(); val ex = ArrayList<Double>(); val ey = ArrayList<Double>()
            for (p in b) {
                val x = c * p[0] - s * p[1] + tx; val y = s * p[0] + c * p[1] + ty
                var best = Double.MAX_VALUE; var bx = 0.0; var by = 0.0
                for (q in a) { val d = (q[0] - x) * (q[0] - x) + (q[1] - y) * (q[1] - y); if (d < best) { best = d; bx = q[0].toDouble(); by = q[1].toDouble() } }
                val dd = sqrt(best)
                if (dd > maxD) continue
                ds += dd; ex += bx - x; ey += by - y
            }
            used = ds.size
            if (used < 8) break
            val cut = if (used >= 20) ds.sorted()[min((used * 0.8).toInt(), used - 1)] else maxD
            var sx = 0.0; var sy = 0.0; var n = 0
            for (i in ds.indices) if (ds[i] <= cut) { sx += ex[i]; sy += ey[i]; n++ }
            if (n == 0) break
            tx += sx / n; ty += sy / n
        }
        return doubleArrayOf(tx, ty, th, 0.0, used.toDouble())
    }

    /*
     * 0.70: allineamento di una fermata alla mappa, più robusto del singolo ICP.
     * Nel registro 0.68 la fermata 11 (in un angolo stretto, punti a 30–90 cm) dava soluzioni con angoli da −13° a −55°
     * tutte "buone" (geometria che non fissa la rotazione): scartarla era giusto, e la posizione delle ruote
     * combaciava meglio con le fermate 12–13 di quella dell'ICP (10,5 contro 11,1 cm di distanza media).
     * Qui: ICP da 9 partenze (ruote, ±6°, ±12°, ±20 cm); vince la più bassa distanza media troncata; accetto solo se
     * almeno 3 partenze arrivano allo stesso punto (entro 5 cm e 2°), il salto è < 60 cm e la rotazione < 10°
     * (il giroscopio è buono). Altrimenti provo il solo spostamento con l'angolo del giroscopio, se migliora di ≥1 cm;
     * altrimenti tengo le ruote. Prova sul registro: fermata 13 ripartendo da 30 posizioni sbagliate (±30 cm, ±6°)
     * torna giusta 29 volte (ICP singolo: 20 su 30 anche con ±10°).
     * Restituisce (x, y, angolo, errore ICP in cm o 0 se non usato) e una descrizione per il registro.
     */
    private fun alignStop(map: List<FloatArray>, local: List<FloatArray>, guess: DoubleArray): Pair<DoubleArray, String> {
        val near = map.filter { hypot(it[0] - guess[0], it[1] - guess[1]) < 4.0 }
        if (near.size < 15 || local.size < 15) return doubleArrayOf(guess[0], guess[1], guess[2], 0.0) to "ruote (pochi punti)"
        val g0 = alignScore(near, local, guess)
        val starts = arrayOf(
            doubleArrayOf(0.0, 0.0, 0.0), doubleArrayOf(0.0, 0.0, 6.0), doubleArrayOf(0.0, 0.0, -6.0),
            doubleArrayOf(0.0, 0.0, 12.0), doubleArrayOf(0.0, 0.0, -12.0), doubleArrayOf(0.2, 0.0, 0.0),
            doubleArrayOf(-0.2, 0.0, 0.0), doubleArrayOf(0.0, 0.2, 0.0), doubleArrayOf(0.0, -0.2, 0.0))
        val sols = ArrayList<Pair<Double, DoubleArray>>()
        for (st in starts) {
            val r = icp(near, local, doubleArrayOf(guess[0] + st[0], guess[1] + st[1], guess[2] + Math.toRadians(st[2])))
            if (r[4] >= 15) sols += alignScore(near, local, r) to r
        }
        var why = "poche coppie"
        if (sols.isNotEmpty()) {
            sols.sortBy { it.first }
            val bs = sols[0].first; val best = sols[0].second
            val agree = sols.count { hypot(it.second[0] - best[0], it.second[1] - best[1]) < 0.05 && abs(norm(Math.toDegrees(it.second[2] - best[2]))) < 2.0 }
            val jump = hypot(best[0] - guess[0], best[1] - guess[1])
            val dth = norm(Math.toDegrees(best[2] - guess[2]))
            why = when {
                jump >= 0.6 -> "salto ${(jump * 100).toInt()} cm"
                abs(dth) >= 10.0 -> "rotazione ${dth.toInt()}°"
                agree < 3 -> "ambiguo, $agree/${starts.size} partenze concordi"
                bs > g0 - 0.002 -> "le ruote erano già allineate"
                else -> ""
            }
            if (why.isEmpty()) return doubleArrayOf(best[0], best[1], best[2], best[3]) to
                "ICP ok ($agree/${starts.size} concordi, ${best[4].toInt()} coppie, spostata ${(jump * 100).toInt()} cm, ${"%.1f".format(dth)}°, distanza media ${"%.1f".format(g0 * 100)}→${"%.1f".format(bs * 100)} cm)"
        }
        val t = icpShift(near, local, guess)
        val ts = alignScore(near, local, t)
        if (t[4] >= 15 && hypot(t[0] - guess[0], t[1] - guess[1]) < 0.4 && ts < g0 - 0.01)
            return doubleArrayOf(t[0], t[1], guess[2], 0.0) to
                "solo spostamento ${(hypot(t[0] - guess[0], t[1] - guess[1]) * 100).toInt()} cm, angolo dal giroscopio ($why; distanza media ${"%.1f".format(g0 * 100)}→${"%.1f".format(ts * 100)} cm)"
        return doubleArrayOf(guess[0], guess[1], guess[2], 0.0) to "ruote ($why; distanza media ${"%.1f".format(g0 * 100)} cm)"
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

    /** Perché si è fermata l'ultima retromarcia. */
    private enum class Back { OK, NEAR, STALL, BLOCKED, CLIFF, TILT, LIFTED }
    private var lastBack = Back.OK
    /** Distanza (mm) dell'ostacolo visto dal laser quando l'ultima retromarcia si è fermata per [Back.NEAR]. */
    private var lastBackNearMm = 0
    /** Direzione "su" a inizio mappa (robot dritto sul pavimento), per capire se è salito su qualcosa. */
    private var gravity0: FloatArray? = null

    /** Gradi di inclinazione tra la verticale di adesso e [ref] (copia di robot.gravityNow). */
    private fun tiltFrom(ref: FloatArray?): Double {
        if (ref == null) return 0.0
        val g = robot.gravityNow
        val na = sqrt((ref[0] * ref[0] + ref[1] * ref[1] + ref[2] * ref[2]).toDouble())
        val nb = sqrt((g[0] * g[0] + g[1] * g[1] + g[2] * g[2]).toDouble())
        if (na < 1.0 || nb < 1.0) return 0.0
        val c = ((ref[0] * g[0] + ref[1] * g[1] + ref[2] * g[2]) / (na * nb)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(kotlin.math.acos(c))
    }

    /**
     * Retromarcia in linea retta finché le ruote (stima a tempo) dicono [cm]. Si ferma prima se: il laser vede
     * un ostacolo a meno di 20 cm, i sensori di caduta dietro bloccano le ruote, il robot si inclina (sta salendo
     * su un bordo di tappeto o sulla base di un mobile: torna giù in avanti), le ruote non avanzano, il laser dice
     * che non si sta muovendo, o viene sollevato. Il motivo resta in [lastBack].
     * Restituisce i cm fatti (laser se affidabile, se no ruote), al netto dell'eventuale ritorno in avanti.
     */
    private suspend fun driveBack(cm: Double): Double {
        val odo0 = robot.odometerCm
        val c0 = laser?.let { centre(it) }
        val grav = robot.gravityNow
        var lastOdo = odo0; var lastAt = SystemClock.elapsedRealtime()
        var tiltSince = 0L; var maxTilt = 0.0
        var why = Back.OK; var whyText = "ok"
        var stillHits = 0
        while (odo0 - robot.odometerCm < cm) {
            if (waitIfPaused()) { lastOdo = robot.odometerCm; lastAt = SystemClock.elapsedRealtime(); stillHits = 0; continue }
            if (robot.isLifted) { why = Back.LIFTED; whyText = "sollevato"; break }
            val near = nearBehind()
            if (near != null && near < 200) { why = Back.NEAR; lastBackNearMm = near; whyText = "ostacolo dietro a ${near / 10} cm"; break }
            if (robot.rearDangerNow) { why = Back.CLIFF; whyText = "sensori di caduta dietro"; break }
            val tilt = tiltFrom(grav); maxTilt = max(maxTilt, tilt)
            val now = SystemClock.elapsedRealtime()
            if (tilt > TILT_MAX_DEG) {
                if (tiltSince == 0L) tiltSince = now
                else if (now - tiltSince > 250) { why = Back.TILT; whyText = "mi sto inclinando (${tilt.toInt()}°): ostacolo basso"; break }
            } else tiltSince = 0L
            // più veloce (85 invece di 55, ~+50%) quando la strada è libera: rallento negli ultimi 25 cm e se il laser
            // vede qualcosa entro 45 cm, così la frenata a 20 cm resta sicura e la posizione finale precisa
            val left = cm - (odo0 - robot.odometerCm)
            robot.move(if (left > 25 && (near == null || near > 450)) -85 else -55, 0, 0.3, raw = true)
            delay(100)
            if (abs(robot.odometerCm - lastOdo) > 0.5) { lastOdo = robot.odometerCm; lastAt = SystemClock.elapsedRealtime() }
            else if (SystemClock.elapsedRealtime() - lastAt > 1200) { why = Back.STALL; whyText = "ruote ferme (bordo o sensore di caduta)"; break }
            val odo = odo0 - robot.odometerCm
            val c = laser?.let { centre(it) }
            // ruote che girano a vuoto: il laser (muro vero, sotto 2 m) non si avvicina per più controlli di fila
            if (odo > 35 && c0 != null && c != null && c0 < 2000 && abs(c0 - c) < 30) { if (++stillHits >= 4) { why = Back.BLOCKED; whyText = "bloccato (il laser non vede avvicinarsi niente)"; break } }
            else stillHits = 0
        }
        robot.stop()
        delay(300)
        // salito su qualcosa o retro sul vuoto: torno in avanti (da dove sono appena venuto) finché sono di nuovo dritto
        if (why == Back.TILT || why == Back.CLIFF) forward(10.0, grav)
        lastBack = why
        val odo = (odo0 - robot.odometerCm).coerceAtLeast(0.0)
        val c1 = laser?.let { centre(it) }
        val byLaser = if (c0 != null && c1 != null && c0 < 3500) (c0 - c1) / 10.0 else null
        Trace.log("RETRO chiesti ${cm.toInt()} cm: ruote ${odo.toInt()}, laser ${byLaser?.toInt() ?: "—"} ($whyText) incl max ${maxTilt.toInt()}°")
        return if (byLaser != null && byLaser > -5 && abs(byLaser - odo) < 25) byLaser.coerceAtLeast(0.0) else if (why == Back.BLOCKED) 0.0 else odo
    }

    /**
     * Avanti di [cm] (alla cieca, ma è la strada da cui è appena venuto in retromarcia). Con [level] si ferma appena
     * il robot è di nuovo dritto rispetto a quella verticale. Si ferma se si inclina andando avanti. Restituisce i cm fatti.
     */
    private suspend fun forward(cm: Double, levelRef: FloatArray? = null): Double {
        val odo0 = robot.odometerCm
        val grav = robot.gravityNow
        val t0 = SystemClock.elapsedRealtime()
        var lastOdo = odo0; var lastAt = t0
        while (robot.odometerCm - odo0 < cm && SystemClock.elapsedRealtime() - t0 < 2500) {
            if (robot.isLifted) break
            if (levelRef != null && robot.odometerCm - odo0 > 2 && tiltFrom(levelRef) < TILT_MAX_DEG / 2) break
            if (levelRef == null && tiltFrom(grav) > TILT_MAX_DEG) { Trace.log("MAPPA mi inclino anche andando avanti: mi fermo"); break }
            robot.move(55, 0, 0.3, raw = true)
            delay(100)
            if (abs(robot.odometerCm - lastOdo) > 0.5) { lastOdo = robot.odometerCm; lastAt = SystemClock.elapsedRealtime() }
            else if (SystemClock.elapsedRealtime() - lastAt > 800) break      // davanti è bloccato (sensori di caduta davanti)
        }
        robot.stop()
        delay(250)
        return (robot.odometerCm - odo0).coerceAtLeast(0.0)
    }

    /** Se il laser è "accecato" (un ostacolo appiccicato dietro), si stacca un po' in avanti. Restituisce i cm fatti. */
    private suspend fun unstick(): Double {
        val near = nearBehind() ?: return 0.0
        if (near >= 120) return 0.0
        Trace.log("MAPPA ostacolo dietro a ${near / 10} cm: mi stacco in avanti")
        return forward(10.0)
    }

    private class TurnResult(val ok: Boolean, val fwdCm: Double)

    /** Gira e restituisce i gradi girati davvero secondo il giroscopio (si arrende presto se è incastrato). */
    private suspend fun turnChecked(deg: Double, right: Boolean, tol: Double): Double {
        val h0 = robot.heading
        robot.turnDegrees(deg, right, tolDeg = tol, stallMs = TURN_STALL_MS)
        waitTurn()
        return abs(robot.heading - h0)
    }

    /**
     * Gira di [deg]; se non ci riesce (incastrato contro una gamba di sedia o un mobile) si stacca in avanti e
     * riprova una volta. ok = ha girato; fwdCm = cm fatti in avanti per staccarsi (per aggiornare la posizione).
     */
    private suspend fun turnFree(deg: Double, right: Boolean, tol: Double): TurnResult {
        val need = min(3.0, deg * 0.5)
        val got = turnChecked(deg, right, tol)
        if (got >= need) return TurnResult(true, 0.0)
        if (robot.isLifted) return TurnResult(false, 0.0)
        Trace.log("MAPPA non riesco a girare (${"%.1f".format(got)}° di ${deg.toInt()}): mi stacco in avanti e riprovo")
        val f = forward(8.0)
        val got2 = turnChecked(max(1.0, deg - got), right, tol)
        return TurnResult(got2 >= min(3.0, (deg - got) * 0.5), f)
    }

    /**
     * Sollevato (o rimasto inclinato su qualcosa): fermo, chiedo di essere rimesso giù e aspetto fino a [maxMs].
     * true = di nuovo a terra da 2 s; false = nessuno mi ha rimesso giù (la mappa va salvata e chiusa).
     */
    private suspend fun waitPutDown(maxMs: Long = 60_000): Boolean {
        robot.stop()
        Trace.log("MAPPA sollevato o inclinato: aspetto di essere rimesso giù")
        say("Sono sollevato o inclinato: rimettimi giù sul pavimento e riparto da solo (aspetto un minuto).")
        speak("Rimettimi giù, per favore.")
        val t0 = SystemClock.elapsedRealtime(); var okSince = 0L
        while (SystemClock.elapsedRealtime() - t0 < maxMs) {
            val now = SystemClock.elapsedRealtime()
            // a terra: almeno 3 sensori di caduta vedono il pavimento e il robot è dritto (o il laser vede il pavimento
            // dietro alla distanza solita: la "verticale" di partenza può essere cambiata se la testa si è spostata)
            val down = !robot.isLifted && robot.cliffValues.count { it != 0 } >= 3 &&
                (tiltFrom(gravity0) < TILT_LIFTED_DEG || laser?.let { floorBehind(it) } == true)
            if (!down) okSince = 0L else if (okSince == 0L) okSince = now else if (now - okSince > 2000) { Trace.log("MAPPA rimesso giù: riparto"); return true }
            delay(100)
        }
        Trace.log("MAPPA nessuno mi ha rimesso giù in ${maxMs / 1000} s")
        return false
    }

    /** Incastrato: chiede di essere sollevato e rimesso giù in uno spazio libero vicino. true = liberato. */
    private suspend fun waitRescue(maxMs: Long = 180_000): Boolean {
        robot.stop()
        say("Sono incastrato: sollevami e rimettimi giù in uno spazio libero lì vicino, poi riparto da solo (aspetto 3 minuti).")
        speak("Sono incastrato. Sollevami e rimettimi giù lì vicino, per favore.")
        val t0 = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - t0 < maxMs) {
            if (robot.isLifted) {
                Trace.log("MAPPA sollevato per liberarmi")
                val ok = waitPutDown(maxMs - (SystemClock.elapsedRealtime() - t0) + 30_000)
                if (ok) speak("Grazie, riparto.")
                return ok
            }
            delay(200)
        }
        Trace.log("MAPPA nessuno mi ha liberato in ${maxMs / 1000} s")
        return false
    }

    /** Sollevato: aspetta di essere rimesso giù; se nessuno lo fa, errore (la mappa viene salvata e la prova chiusa). */
    private suspend fun putDownOrQuit() {
        if (!waitPutDown()) throw IllegalStateException("mi hai sollevato e non mi hai rimesso giù: mi fermo")
    }

    /**
     * A inizio fermata: se il robot è rimasto inclinato (salito su un bordo o sulla base di un mobile) o sollevato,
     * il giro col laser verrebbe sbagliato. Provo a scendere in avanti; se non basta aspetto di essere rimesso giù.
     * Restituisce i cm fatti in avanti; lancia un errore se nessuno lo rimette giù.
     */
    private suspend fun ensureLevel(): Double {
        if (!robot.isLifted && tiltFrom(gravity0) < TILT_LIFTED_DEG) return 0.0
        if (!robot.isLifted && robot.cliffValues.all { it != 0 } && laser?.let { floorBehind(it) } == true) {
            // tutti i sensori vedono il pavimento e il laser lo vede dietro alla distanza solita: è la testa che si è
            // mossa, non il robot. Prendo questa come nuova verticale.
            Trace.log("MAPPA verticale cambiata di ${tiltFrom(gravity0).toInt()}° ma sono a terra: la aggiorno")
            gravity0 = robot.gravityNow
            return 0.0
        }
        var f = 0.0
        if (!robot.isLifted) {
            Trace.log("MAPPA sono inclinato di ${tiltFrom(gravity0).toInt()}°: provo a scendere in avanti")
            f = forward(12.0, gravity0)
            if (!robot.isLifted && tiltFrom(gravity0) < TILT_LIFTED_DEG) return f
        }
        if (!waitPutDown()) throw IllegalStateException("mi hai sollevato (o sono rimasto inclinato) e non mi hai rimesso giù")
        return f
    }

    /**
     * Si stacca in avanti di qualche cm (il contrario della retromarcia [dir], radianti nel mondo) e restituisce
     * la nuova posizione stimata dalle ruote. Serve dopo un blocco contro un ostacolo che il laser non vede.
     */
    private suspend fun detachForward(px: Double, py: Double, dir: Double): DoubleArray {
        val o0 = robot.odometerCm
        robot.move(55, 0, 0.6, raw = true)
        delay(900)
        robot.stop()
        delay(300)
        val dd = ((robot.odometerCm - o0) / 100.0).coerceIn(0.0, 0.3)
        return doubleArrayOf(px - dd * kotlin.math.cos(dir), py + dd * kotlin.math.sin(dir))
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
     * Mappa "a voto" (celle da 5 cm). Unendo i punti di tutte le fermate, ogni fermata ha qualche cm e 1–2° di errore:
     * lo stipite di una porta finisce spostato di 5–10 cm dentro il varco, e l'unione tiene il peggiore → una porta da
     * 80 cm diventava 35 cm. Qui ogni raggio del laser (anche quelli senza ritorno, liberi fino a 1,9 m) vota "libero"
     * per le celle che attraversa fino a 5 cm prima del suo punto, e ogni punto vota "occupato" per la sua cella: un
     * punto resta solo se la sua cella è colpita almeno tante volte quante è attraversata.
     * Prova in simulazione (porta da 80 cm, 6 fermate con errore 5 cm e 1,5°): unione 55–60 cm, a voto 80–85 cm.
     * Restituisce i punti tenuti (gli stessi oggetti di [scans]).
     */
    private fun voteKeep(scans: List<Pair<DoubleArray, List<FloatArray>>>, opens: List<List<FloatArray>>): HashSet<FloatArray> {
        val res = 0.05
        fun key(x: Double, y: Double): Long = (kotlin.math.floor(x / res).toLong() shl 32) xor (kotlin.math.floor(y / res).toLong() and 0xffffffffL)
        val free = HashMap<Long, Int>(); val hit = HashMap<Long, Int>()
        val seen = HashSet<Long>()
        fun carve(ox: Double, oy: Double, x: Double, y: Double, stop: Double) {
            val d = hypot(x - ox, y - oy); if (d < 1e-3) return
            val n = ((d - stop) / (res / 2)).toInt(); seen.clear()
            for (t in 0 until n) {
                val r = t * res / 2
                val k = key(ox + (x - ox) * r / d, oy + (y - oy) * r / d)
                if (seen.add(k)) free[k] = (free[k] ?: 0) + 1
            }
        }
        scans.forEachIndexed { si, (o, pts) ->
            for (p in pts) carve(o[0], o[1], p[0].toDouble(), p[1].toDouble(), 0.05)
            opens.getOrNull(si)?.forEach { p -> carve(o[0], o[1], p[0].toDouble(), p[1].toDouble(), 0.0) }
            for (p in pts) { val k = key(p[0].toDouble(), p[1].toDouble()); hit[k] = (hit[k] ?: 0) + 1 }
        }
        val keep = HashSet<FloatArray>()
        for ((_, pts) in scans) for (p in pts) { val k = key(p[0].toDouble(), p[1].toDouble()); if ((free[k] ?: 0) <= (hit[k] ?: 0)) keep += p }
        return keep
    }

    /** Spazio mai visto (celle da 10 cm) che il laser vedrebbe dalla posizione del robot, calcolato dall'ultimo piano. */
    private var lastHereGain = 0
    /** Perché l'ultimo piano non ha trovato mete (per il messaggio di fine). */
    private var lastPlanWhy = ""

    /**
     * Memoria dell'esplorazione tra una fermata e l'altra:
     * [goal] = la frontiera scelta l'ultima volta (ci si va fino in fondo, niente avanti e indietro);
     * [closed] = fermate fatte in zone finite: le frontiere che nascono dopo in quelle zone (ombre dietro i mobili,
     * rumore) non contano più, così non torna nelle stanze già fatte.
     */
    private fun doorKey(d: DoubleArray) = "${(d[0] * 10).toInt()},${(d[1] * 10).toInt()}"

    /** Una meta possibile per la fermata successiva (per farla scegliere all'IA). Coordinate in metri. */
    private class PlanOpt(val n: Int, val tx: Double, val ty: Double, val sx: Double, val sy: Double, val road: Double,
                          val newM2: Double, val width: Double, val door: Boolean, val hereZone: Boolean, val newZone: Boolean,
                          val isGoal: Boolean, val cells: List<DoubleArray>, val behind: Double = 0.0)
    private class GridSnap(val x0: Double, val y0: Double, val w: Int, val h: Int, val s: ByteArray)
    private var lastOptions: List<PlanOpt> = emptyList()
    private var lastGrid: GridSnap? = null

    private class ExploreMem {
        var goal: DoubleArray? = null
        val doorTries = HashMap<String, Int>()
        val probes = ArrayList<DoubleArray>()
        val closed = ArrayList<DoubleArray>()
        var tinyUsed = 0
    }

    /**
     * Esplorazione a frontiere. Costruisce la griglia dai giri fatti (raggi laser = libero, punto colpito = occupato),
     * cerca le "frontiere" (celle libere accanto a celle mai viste) raggiungibili e sceglie il varco più grande e vicino.
     * Il percorso tiene il robot ad almeno 15 cm dai punti visti (distanza vera, non a celle: un passaggio da 55 cm resta
     * aperto). La fermata non è il bordo della frontiera ma, lì vicino, il punto da cui il laser vedrebbe più spazio nuovo;
     * se da nessun punto si vedrebbe abbastanza (40 celle = 0,4 m², di più se la strada è lunga) il varco non è utile.
     * Restituisce le tappe in linea retta (al massimo 5 m in tutto); null = niente di utile e raggiungibile ([lastPlanWhy]).
     * Scelta della frontiera: divide lo spazio in "zone" separate dalle porte (passaggi stretti) e finisce prima la zona
     * dove si trova; quando la zona è finita la chiude per sempre e va alla frontiera nuova più vicina fuori dalle zone
     * chiuse (così non torna nelle stanze già fatte). Le ombre dietro i mobili (buchi chiusi piccoli) non contano.
     */
    private fun planFrontier(scans: List<Pair<DoubleArray, List<FloatArray>>>, opens: List<List<FloatArray>>, trail: List<DoubleArray>,
                             px: Double, py: Double, failed: List<DoubleArray>, escape: Int = 3,
                             walls: List<DoubleArray> = emptyList(), mem: ExploreMem? = null,
                             doors: List<DoubleArray> = emptyList(), need: Double = 0.15, prefer: DoubleArray? = null, tiny: Boolean = false): Pair<List<DoubleArray>, String>? {
        lastOptions = emptyList()
        // nessuna meta con il margine normale (15 cm dagli ostacoli): riprovo con 10 cm. Le porte viste di sbieco o
        // con lo stipite e la porta aperta accanto sulla mappa sembrano strette (i punti di fermate diverse si sbavano
        // di qualche cm), ma il robot è largo 12 cm e ci passa; in retromarcia il laser lo ferma se è davvero chiuso.
        // Qui non conto le macchie stimate dopo un blocco (larghe 24 cm, chiudono una porta stretta), ma sì gli ostacoli
        // misurati dal laser quando si è fermato (hanno un terzo valore):
        // e un posto fallito una volta sola (bloccato sulla soglia, col percorso tirato rasente lo stipite) si riprova una
        // seconda volta; dalla seconda resta fallito, quindi non riprova all'infinito.
        fun narrower(): Pair<List<DoubleArray>, String>? = if (need < 0.12) null else
            planFrontier(scans, opens, trail, px, py, failed.filter { f -> failed.count { hypot(it[0] - f[0], it[1] - f[1]) < 0.3 } >= 2 }, escape, walls.filter { it.size > 2 }, mem, doors, 0.10, prefer, tiny)?.let { it.first to "passaggio stretto: " + it.second }
        // porte segnate a mano sulla mappa: i punti entro 45 cm (stipiti, gambe di mobili accanto, punti "sbavati")
        // non contano come ostacolo, così il varco resta aperto e la stanza dietro diventa una meta
        fun atDoor(x: Double, y: Double) = doors.any { hypot(it[0] - x, it[1] - y) < 0.45 }
        var minX = px; var maxX = px; var minY = py; var maxY = py
        for ((_, pts) in scans) for (p in pts) { minX = min(minX, p[0].toDouble()); maxX = max(maxX, p[0].toDouble()); minY = min(minY, p[1].toDouble()); maxY = max(maxY, p[1].toDouble()) }
        val g = Occ(minX - 1.0, minY - 1.0, ((maxX - minX + 2) / 0.1).toInt() + 1, ((maxY - minY + 2) / 0.1).toInt() + 1)
        // spazio visto libero da ogni fermata: per settori di 2° la distanza del primo ostacolo (o 3 m se niente),
        // i settori vuoti presi dal vicino entro 6°; libere le celle più vicine di quella distanza
        // Pulizia: ogni giro "vede attraverso" le celle libere fino al primo ostacolo (freeCnt) e colpisce le celle dei suoi
        // punti (hitCnt). Un punto sbavato (errore di posizione di qualche cm, telo, rumore) cade in uno spazio che gli
        // altri giri vedono libero: se è visto libero più del doppio delle volte che è colpito non conta come ostacolo.
        val freeCnt = IntArray(g.w * g.h); val hitCnt = IntArray(g.w * g.h)
        // e da quanto vicino: un giro fatto a pochi cm (es. sulla soglia di una porta) è molto più preciso di uno da 2 m,
        // dove un errore di 1–2° di direzione sposta i punti di 5–7 cm e chiude un varco sulla mappa
        val freeNear = FloatArray(g.w * g.h) { 99f }; val hitNear = FloatArray(g.w * g.h) { 99f }
        scans.forEachIndexed { si, (o, pts) ->
            val prof = arrayOfNulls<Double>(180)
            fun put(p: FloatArray, open: Boolean) {
                val dx = p[0] - o[0]; val dy = p[1] - o[1]
                val k = (((Math.toDegrees(atan2(dy, dx)) % 360) + 360) % 360 / 2).toInt() % 180
                val d = hypot(dx, dy)
                if (open) { if (prof[k] == null) prof[k] = d } else if (prof[k] == null || d < prof[k]!!) prof[k] = d
            }
            for (p in pts) if (!atDoor(p[0].toDouble(), p[1].toDouble())) put(p, false)
            opens.getOrNull(si)?.forEach { put(it, true) }
            val full = DoubleArray(180) { k -> listOf(0, 1, -1, 2, -2, 3, -3).firstNotNullOfOrNull { dk: Int -> prof[(k + dk + 180) % 180] } ?: -1.0 }
            val i0 = g.ix(o[0]); val j0 = g.iy(o[1])
            for (j in j0 - 40..j0 + 40) for (i in i0 - 40..i0 + 40) {
                if (!g.ok(i, j)) continue
                val dx = g.cx(i) - o[0]; val dy = g.cy(j) - o[1]
                val k = (((Math.toDegrees(atan2(dy, dx)) % 360) + 360) % 360 / 2).toInt() % 180
                if (full[k] > 0 && hypot(dx, dy) < full[k] - 0.1) { val c = j * g.w + i; g.s[c] = 1; freeCnt[c]++; freeNear[c] = min(freeNear[c], hypot(dx, dy).toFloat()) }
            }
        }
        for ((o, pts) in scans) for (p in pts) { val i = g.ix(p[0].toDouble()); val j = g.iy(p[1].toDouble()); if (g.ok(i, j)) { val c = j * g.w + i; hitCnt[c]++; hitNear[c] = min(hitNear[c], hypot(p[0] - o[0], p[1] - o[1]).toFloat()) } }
        val voted = voteKeep(scans, opens)
        fun solid(p: FloatArray): Boolean {
            if (p !in voted) return false
            val x = p[0].toDouble(); val y = p[1].toDouble()
            if (atDoor(x, y)) return false
            val i = g.ix(x); val j = g.iy(y); if (!g.ok(i, j)) return false
            val c = j * g.w + i
            if (hitCnt[c] == 0) return false
            // visto libero da vicino (entro 80 cm) e colpito solo da molto più lontano: è un punto sbavato, non un ostacolo
            if (freeNear[c] < 0.8f && hitNear[c] > freeNear[c] + 0.6f) return false
            return freeCnt[c] <= 2 * hitCnt[c]
        }
        for (t in trail) g.line(g.ix(t[0]), g.iy(t[1]), g.ix(t[2]), g.iy(t[3])) { i, j -> if (g.ok(i, j) && g.s[j * g.w + i].toInt() == 0) g.s[j * g.w + i] = 1; true }
        for ((_, pts) in scans) for (p in pts) { if (!solid(p)) continue; val i = g.ix(p[0].toDouble()); val j = g.iy(p[1].toDouble()); g.s[j * g.w + i] = 2 }
        // dove il robot è stato fermo è sicuramente libero
        for ((ox, oy) in scans.map { it.first[0] to it.first[1] } + listOf(px to py)) {
            val i0 = g.ix(ox); val j0 = g.iy(oy)
            for (dj in -1..1) for (di in -1..1) if (g.ok(i0 + di, j0 + dj)) g.s[(j0 + dj) * g.w + i0 + di] = 1
        }
        // ostacoli che il laser non vede (gambe di sedie, ecc.) ma contro cui la retromarcia si è fermata subito
        // (ma non sopra la strada già fatta: lì il robot è passato davvero, e una macchia messa di sbieco dopo un blocco
        // contro uno spigolo chiudeva il corridoio da cui era venuto e lo lasciava chiuso in un angolo)
        val onTrail = BooleanArray(g.w * g.h)
        for (t in trail) g.line(g.ix(t[0]), g.iy(t[1]), g.ix(t[2]), g.iy(t[3])) { i, j -> if (g.ok(i, j)) onTrail[j * g.w + i] = true; true }
        fun wallOk(w: DoubleArray): Boolean { if (atDoor(w[0], w[1])) return false; val i = g.ix(w[0]); val j = g.iy(w[1]); return g.ok(i, j) && !onTrail[j * g.w + i] && !(i == g.ix(px) && j == g.iy(py)) }
        for (w in walls) if (wallOk(w)) g.s[g.iy(w[1]) * g.w + g.ix(w[0])] = 2
        // ostacoli allargati di ~12 cm (il robot è largo ~12 cm: basta mezzo robot più un po' di margine)
        val blocked = BooleanArray(g.w * g.h)
        for (j in 0 until g.h) for (i in 0 until g.w) if (g.s[j * g.w + i].toInt() == 2)
            for (dj in -1..1) for (di in -1..1) if (g.ok(i + di, j + dj)) blocked[(j + dj) * g.w + i + di] = true
        // dove il robot è già passato si può ripassare, anche se sulla mappa sembra stretto
        val passable = BooleanArray(g.w * g.h)
        for (t in trail) g.line(g.ix(t[0]), g.iy(t[1]), g.ix(t[2]), g.iy(t[3])) { i, j -> if (g.ok(i, j)) passable[j * g.w + i] = true; true }
        for ((o, _) in scans) { val i = g.ix(o[0]); val j = g.iy(o[1]); if (g.ok(i, j)) passable[j * g.w + i] = true }
        for (w in walls) if (wallOk(w)) passable[g.iy(w[1]) * g.w + g.ix(w[0])] = false
        // distanza vera (m) di ogni cella dal punto-ostacolo più vicino (punti del laser e ostacoli trovati in retromarcia).
        // Per il percorso conta questa, non l'allargamento a celle (che poteva chiudere un passaggio da 60–70 cm).
        val clr = DoubleArray(g.w * g.h) { 9.0 }
        fun addClr(x: Double, y: Double) {
            val i0 = g.ix(x); val j0 = g.iy(y)
            for (jj in max(0, j0 - 2)..min(g.h - 1, j0 + 2)) for (ii in max(0, i0 - 2)..min(g.w - 1, i0 + 2)) {
                val d = hypot(g.cx(ii) - x, g.cy(jj) - y)
                if (d < clr[jj * g.w + ii]) clr[jj * g.w + ii] = d
            }
        }
        for ((_, pts) in scans) for (p in pts) if (solid(p)) addClr(p[0].toDouble(), p[1].toDouble())
        for (w in walls) if (wallOk(w)) addClr(w[0], w[1])
        val bpath = BooleanArray(g.w * g.h) { clr[it] < need }     // centro del robot ad almeno 15 cm dagli ostacoli (10 se non c'è altro)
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
                // vicino al robot (30 cm) si può passare anche se "troppo vicino" a un ostacolo: è lì che si trova adesso.
                // Ma non rasente (sotto 8,5 cm): lì il robot strisciava contro le gambe dei tavoli e si incastrava.
                val nearStart = abs(ni - start % g.w) <= escape && abs(nj - start / g.w) <= escape && clr[n] >= 0.085
                if (dist[n] >= 0) continue
                if (!passable[n] && ((bpath[n] && !nearStart) || g.s[n].toInt() != 1)) continue
                dist[n] = dist[c] + 1; parent[n] = c; q.add(n)
            }
        }
        // cella mai vista che conta come spazio da esplorare: non a ridosso di un ostacolo (i buchi tra i punti di un muro
        // non contano). Nel tentativo stretto basta che sia ad almeno 10 cm dai punti veri: una porta da 30–40 cm vista
        // di sbieco ha lo stipite a una cella di distanza, ma non è un buco nel muro.
        fun unk(n: Int) = g.s[n].toInt() == 0 && (!blocked[n] || (need < 0.12 && clr[n] >= need))
        // frontiere raggiungibili, raggruppate
        fun isFrontier(c: Int): Boolean {
            if (dist[c] < 0) return false
            val i = c % g.w; val j = c / g.w
            // accanto a una cella mai vista che non sia a ridosso di un muro (i buchi tra i punti di un muro non contano)
            return arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1).any { (di, dj) -> g.ok(i + di, j + dj) && unk((j + dj) * g.w + i + di) }
        }
        // celle mai viste collegate a una frontiera (fino a [cap], entro 1,5 m): dietro una porta sono tante
        fun unknownBehind(cl: List<Int>, cap: Int = 60, rad: Int = 15): Int {
            val c0i = cl[0] % g.w; val c0j = cl[0] / g.w
            val vis = HashSet<Int>(); val qq = ArrayDeque<Int>()
            for (c in cl) for ((di, dj) in arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                val ni = c % g.w + di; val nj = c / g.w + dj
                if (!g.ok(ni, nj)) continue
                val n = nj * g.w + ni
                if (unk(n) && vis.add(n)) qq.add(n)
            }
            while (qq.isNotEmpty() && vis.size < cap) {
                val c = qq.removeFirst()
                for ((di, dj) in arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                    val ni = c % g.w + di; val nj = c / g.w + dj
                    if (!g.ok(ni, nj) || abs(ni - c0i) > rad || abs(nj - c0j) > rad) continue
                    val n = nj * g.w + ni
                    if (g.s[n].toInt() == 0 && vis.add(n)) qq.add(n)
                }
            }
            return vis.size
        }
        val seen = BooleanArray(g.w * g.h)
        var nClusters = 0; var nFailed = 0; var nShadow = 0
        val n4 = arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        // celle mai viste "dietro" la frontiera (4-vicini, non a ridosso di ostacoli, entro 2 m, al massimo 400):
        // un'ombra dietro un mobile è un buco chiuso piccolo, una stanza nuova oltre una porta è grande
        fun holeBehind(cluster: List<Int>): Int {
            var ci = 0.0; var cj = 0.0
            for (k in cluster) { ci += k % g.w; cj += k / g.w }
            ci /= cluster.size; cj /= cluster.size
            val got = HashSet<Int>(); val st = ArrayDeque<Int>()
            for (k in cluster) {
                val i = k % g.w; val j = k / g.w
                for ((di, dj) in n4) {
                    if (!g.ok(i + di, j + dj)) continue
                    val n = (j + dj) * g.w + i + di
                    if (unk(n) && got.add(n)) st.addLast(n)
                }
            }
            while (st.isNotEmpty() && got.size < 400) {
                val k = st.removeLast(); val i = k % g.w; val j = k / g.w
                for ((di, dj) in n4) {
                    val ni = i + di; val nj = j + dj
                    if (!g.ok(ni, nj)) continue
                    val n = nj * g.w + ni
                    if (!unk(n)) continue
                    if (hypot(ni - ci, nj - cj) > 20.0) continue
                    if (got.add(n)) st.addLast(n)
                }
            }
            return got.size
        }
        class Cand(val cells: List<Int>, val near: Int, val d: Double, val tx: Double, val ty: Double)
        val cands = ArrayList<Cand>()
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
            nClusters++
            // meno di 50 cm: ombre dietro piccoli mobili. Ma una porta stretta vista di sbieco dà anche solo 2–4 celle:
            // la tengo se dietro c'è tanto spazio mai visto
            // Ultima risorsa ([tiny], quando non resta nient'altro): conta anche una cella sola, se dietro c'è tantissimo
            // spazio mai visto (l'imbocco di un corridoio stretto visto da lontano). Prima la casa risultava "finita" col
            // corridoio verso il disimpegno ancora da fare.
            if (cluster.size < 5 && (if (cluster.size < 2) !tiny || unknownBehind(cluster) < 60 || holeBehind(cluster) < 200 else unknownBehind(cluster) < 40)) continue
            // un arco di frontiera che parte vicino al robot e prosegue lontano: conta solo la parte lontana
            // (prima l'arco intero veniva scartato come "troppo vicino" e una stanza restava a metà)
            val far = cluster.filter { dist[it] * 0.1 >= 0.8 }
            if (far.isNotEmpty() && far.size < cluster.size) { cluster.clear(); cluster.addAll(far) }
            val near = cluster.minByOrNull { dist[it] }!!
            val d = dist[near] * 0.1
            // ci è praticamente sopra. (Prima era 0,8 m: una frontiera a 0,5–0,8 m che il giro non aveva risolto,
            // es. l'imbocco del corridoio visto di sbieco, veniva scartata e la casa risultava "finita" a metà.)
            if (d < 0.5) continue
            val tx = g.cx(near % g.w); val ty = g.cy(near / g.w)
            if (failed.any { hypot(it[0] - tx, it[1] - ty) < 0.6 }) { nFailed++; continue }
            // ombra dietro un mobile in una stanza già vista: dietro c'è solo un buco chiuso piccolo (< 0,3 m²)
            if (holeBehind(cluster) < 30) { nShadow++; continue }
            cands += Cand(cluster, near, d, tx, ty)
        }
        lastGrid = GridSnap(g.x0, g.y0, g.w, g.h, g.s.copyOf())
        // --- PORTE SEGNATE A MANO: hanno la precedenza. Se c'è una porta dove non ho ancora fatto una fermata,
        // vado al punto raggiungibile più vicino alla porta e da lì dritto dentro la porta e 70 cm oltre: la mappa
        // davanti alle porte è spesso "sporca" (stipiti, mobili accanto), la retromarcia si ferma comunque col laser
        // se c'è davvero un ostacolo. Al massimo 4 piani per porta.
        var target = -1; var bestSize = 0; var bestGain = 0; var why = ""; var nClosedOut = 0
        var doorTail: List<DoubleArray> = emptyList()
        val doorTodo = doors.filter { d -> scans.none { hypot(it.first[0] - d[0], it.first[1] - d[1]) < 0.9 } && (mem?.doorTries?.get(doorKey(d)) ?: 0) < 4 }
        val dpick = doorTodo.minByOrNull { hypot(it[0] - px, it[1] - py) }
        if (dpick != null) {
            var bc = -1; var bv = Double.MAX_VALUE
            for (c in 0 until g.w * g.h) {
                if (dist[c] < 0) continue
                val v = hypot(g.cx(c % g.w) - dpick[0], g.cy(c / g.w) - dpick[1]) + 0.01 * dist[c]
                if (v < bv) { bv = v; bc = c }
            }
            // solo se la mappa mi porta vicino alla porta (entro 80 cm): da lontano, attraverso i mobili, non si tira dritto
            if (bc >= 0 && bv - 0.01 * dist[bc] < 0.8) {
                target = bc; why = "porta segnata a mano"; lastHereGain = 0
                mem?.let { it.doorTries[doorKey(dpick)] = (it.doorTries[doorKey(dpick)] ?: 0) + 1 }
                val ax = g.cx(bc % g.w); val ay = g.cy(bc / g.w)
                var ux = dpick[0] - ax; var uy = dpick[1] - ay; val l = hypot(ux, uy)
                if (l < 0.05) { ux = dpick[0] - px; uy = dpick[1] - py }
                val l2 = max(1e-6, hypot(ux, uy)); ux /= l2; uy /= l2
                doorTail = listOf(doubleArrayOf(dpick[0], dpick[1]), doubleArrayOf(dpick[0] + 0.7 * ux, dpick[1] + 0.7 * uy))
                mem?.goal = null
            }
        }
        if (target < 0) {
            if (cands.isEmpty()) {
                mem?.goal = null
                lastPlanWhy = when {
                    nClusters == 0 -> "non c'è più spazio inesplorato raggiungibile"
                    nFailed > 0 -> "restano $nFailed zone dove mi sono bloccato (ostacoli), le altre sono già viste"
                    else -> "restano solo angoli già visti o troppo piccoli ($nShadow ombre dietro i mobili)"
                }
                // (al massimo 2 volte per mappa: a fine casa restano sempre fessure da una cella e non finiva mai)
                return narrower() ?: (if (tiny || mem == null || mem.tinyUsed >= 2) null else planFrontier(scans, opens, trail, px, py, failed, escape, walls, mem, doors, need, prefer, true)
                    ?.let { mem.tinyUsed++; it.first to "imbocco stretto con tanto spazio dietro: " + it.second })
            }
            // --- zone: lo spazio raggiungibile diviso dai passaggi stretti (porte, corridoi, fessure tra mobile e muro) ---
            // passaggio = cella con ostacoli vicini da due lati opposti (larghezza fino a 1,1 m)
            val pw = 11
            val psg = BooleanArray(g.w * g.h)
            val axes = arrayOf(intArrayOf(1, 0), intArrayOf(0, 1), intArrayOf(1, 1), intArrayOf(1, -1))
            for (c in 0 until g.w * g.h) {
                if (dist[c] < 0) continue
                val ci = c % g.w; val cj = c / g.w
                for (ax in axes) {
                    val step = if (ax[0] != 0 && ax[1] != 0) 1.414 else 1.0
                    var d1 = -1; var d2 = -1
                    for (t in 1..pw) {
                        val i = ci + ax[0] * t; val j = cj + ax[1] * t
                        if (!g.ok(i, j)) break
                        if (g.s[j * g.w + i].toInt() == 2) { d1 = t; break }
                    }
                    if (d1 < 0) continue
                    for (t in 1..pw) {
                        val i = ci - ax[0] * t; val j = cj - ax[1] * t
                        if (!g.ok(i, j)) break
                        if (g.s[j * g.w + i].toInt() == 2) { d2 = t; break }
                    }
                    if (d2 < 0) continue
                    if ((d1 + d2) * step <= pw) { psg[c] = true; break }
                }
            }
            // zone = pezzi collegati dello stesso tipo (largo / passaggio); i pezzi sotto 15 celle (porte) restano senza zona
            val lab = IntArray(g.w * g.h) { -1 }
            val zsize = ArrayList<Int>()
            for (c in 0 until g.w * g.h) {
                if (dist[c] < 0 || lab[c] >= 0) continue
                val kind = psg[c]; val zl = zsize.size
                lab[c] = zl; val zq = ArrayDeque<Int>(); zq.add(c); var sz = 0
                while (zq.isNotEmpty()) {
                    val k = zq.removeFirst(); sz++
                    val ki = k % g.w; val kj = k / g.w
                    for ((di, dj) in n4) {
                        val ni = ki + di; val nj = kj + dj
                        if (!g.ok(ni, nj)) continue
                        val n = nj * g.w + ni
                        if (dist[n] < 0 || lab[n] >= 0 || psg[n] != kind) continue
                        lab[n] = zl; zq.add(n)
                    }
                }
                zsize += sz
            }
            for (c in 0 until g.w * g.h) if (lab[c] >= 0 && zsize[lab[c]] < 15) lab[c] = -1
            fun zoneAt(x: Double, y: Double, dx: Double = 0.0, dy: Double = 0.0): Int {
                val i = g.ix(x); val j = g.iy(y)
                if (g.ok(i, j) && lab[j * g.w + i] >= 0) return lab[j * g.w + i]
                // in una porta: la zona verso cui stava andando (direzione dell'ultimo tratto percorso)
                if (dx != 0.0 || dy != 0.0) for (s in 1..8) {
                    val ii = Math.round(i + dx * s).toInt(); val jj = Math.round(j + dy * s).toInt()
                    if (g.ok(ii, jj) && lab[jj * g.w + ii] >= 0) return lab[jj * g.w + ii]
                }
                for (r in 1..8) for (jj in j - r..j + r) for (ii in i - r..i + r) if (g.ok(ii, jj) && lab[jj * g.w + ii] >= 0) return lab[jj * g.w + ii]
                return -1
            }
            fun zoneOf(cells: List<Int>): Int {
                val cnt = HashMap<Int, Int>()
                for (k in cells) if (lab[k] >= 0) cnt[lab[k]] = (cnt[lab[k]] ?: 0) + 1
                if (cnt.isNotEmpty()) return cnt.maxByOrNull { it.value }!!.key
                // frontiera dentro una porta: la zona raggiungibile più vicina
                val got = HashSet<Int>(cells); val zq = ArrayDeque<Int>(cells)
                while (zq.isNotEmpty()) {
                    val k = zq.removeFirst()
                    if (lab[k] >= 0) return lab[k]
                    val ki = k % g.w; val kj = k / g.w
                    for ((di, dj) in n4) {
                        if (!g.ok(ki + di, kj + dj)) continue
                        val n = (kj + dj) * g.w + ki + di
                        if (dist[n] >= 0 && got.add(n)) zq.add(n)
                    }
                }
                return -1
            }
            var mdx = 0.0; var mdy = 0.0
            trail.lastOrNull()?.let { t ->
                val l = hypot(t[2] - t[0], t[3] - t[1])
                if (hypot(t[2] - px, t[3] - py) < 0.5 && l > 0.05) { mdx = (t[2] - t[0]) / l; mdy = (t[3] - t[1]) / l }
            }
            val zr = zoneAt(px, py, mdx, mdy)
            val zones = cands.map { zoneOf(it.cells) }
            // memoria: una zona dove ho fatto fermate e che non ha più frontiere è finita → la chiudo per sempre
            if (mem != null) {
                val openZones = zones.toHashSet()
                for ((o, _) in scans) {
                    val zo = zoneAt(o[0], o[1])
                    if (zo >= 0 && zo !in openZones && mem.closed.none { it[0] == o[0] && it[1] == o[1] }) mem.closed += doubleArrayOf(o[0], o[1])
                }
            }
            val closedZones = HashSet<Int>()
            nClosedOut = 0
            mem?.closed?.forEach { val z = zoneAt(it[0], it[1]); if (z >= 0) closedZones += z }
            // (un passaggio stretto tra divano e muro non è una porta: serve tanto spazio mai visto dietro, ≥ 2 m²)
            val holeCache = HashMap<Int, Int>()
            fun bigHole(i: Int) = holeCache.getOrPut(i) { holeBehind(cands[i].cells) } >= 200
            // nelle zone chiuse le frontiere nuove sono di solito ombre dietro i mobili; ma se dietro c'è tanto spazio mai
            // visto è una porta che prima la mappa sbavata chiudeva (es. la cucina vista di sbieco dal disimpegno): vale
            fun openOk(i: Int) = zones[i] !in closedZones || cands[i].cells.none { k -> lab[k] >= 0 } || bigHole(i)
            val here = cands.indices.filter { zr >= 0 && zones[it] == zr }
            var pool: List<Cand>
            if (here.isNotEmpty()) {
                pool = here.map { cands[it] }; why = "finisco questa zona"
            } else {
                // zona finita: frontiera nuova più vicina, ma non nelle zone chiuse (le frontiere dentro una porta restano buone)
                pool = cands.indices.filter { openOk(it) }.map { cands[it] }
                why = "zona finita, vado alla frontiera nuova più vicina"
            }
            // una volta scelta una meta ci si va fino in fondo (anche se la strada è più lunga di 3 m e serve una fermata in mezzo)
            val goal = prefer ?: mem?.goal
            if (goal != null) { val keep = pool.filter { hypot(it.tx - goal[0], it.ty - goal[1]) < 1.0 }; if (keep.isNotEmpty()) pool = keep }
            // spazio mai visto che il laser vedrebbe da una cella: 60 raggi fino a 1,9 m, fermi al primo ostacolo
            // (e ai buchi tra i punti di un muro: quello che c'è di là non conta)
            fun gain(c: Int): Int {
                val i0 = c % g.w; val j0 = c / g.w
                val cnt = HashSet<Int>()
                for (k in 0 until 60) {
                    val a = Math.toRadians(k * 6.0); val ca = kotlin.math.cos(a); val sa = kotlin.math.sin(a)
                    for (st in 1 until 20) {
                        val ii = kotlin.math.floor(i0 + 0.5 + ca * st).toInt(); val jj = kotlin.math.floor(j0 + 0.5 + sa * st).toInt()
                        if (!g.ok(ii, jj)) break
                        val n = jj * g.w + ii
                        if (g.s[n].toInt() == 2) break
                        if (g.s[n].toInt() == 0) { if (blocked[n]) break; cnt.add(n) }
                    }
                }
                return cnt.size
            }
            lastHereGain = gain(start)
            // ordine dei varchi: prima quelli della zona dove sono (o la meta già scelta), poi gli altri fuori dalle zone chiuse,
            // dal più vicino. Per ciascuno, il punto di fermata: tra le celle raggiungibili entro 1 m dal varco, lontane almeno
            // 50 cm dalle fermate fatte e dai posti dove si è bloccato, quella che vede più spazio nuovo. Se nemmeno la migliore
            // vede abbastanza (60 celle + 8 per ogni metro di strada oltre i 2 m) il varco non è utile e passo al successivo.
            // Zona finita: prima le PORTE verso stanze dove non è mai stato (frontiera in un passaggio stretto, o in una zona
            // senza fermate), poi il resto. Tra le porte, un giro unico in senso orario attorno alla casa (centro = media
            // delle fermate), partendo da dove si trova: così non fa avanti e indietro tra stanze opposte.
            val visitedZones = HashSet<Int>(); for ((o, _) in scans) { val z = zoneAt(o[0], o[1]); if (z >= 0) visitedZones += z }
            fun isDoor(i: Int) = (zones[i] >= 0 && zones[i] !in visitedZones) || (zones[i] in closedZones && bigHole(i)) ||
                doors.any { d -> cands[i].cells.any { k -> hypot(g.cx(k % g.w) - d[0], g.cy(k / g.w) - d[1]) < 0.8 } } ||
                (cands[i].cells.any { k -> lab[k] < 0 } && holeCache.getOrPut(i) { holeBehind(cands[i].cells) } >= 200)
            val hx = scans.map { it.first[0] }.average(); val hy = scans.map { it.first[1] }.average()
            val a0 = Math.toDegrees(atan2(py - hy, px - hx))
            fun cw(cd: Cand): Double { val a = Math.toDegrees(atan2(cd.ty - hy, cd.tx - hx)); return ((a0 - a) % 360 + 360) % 360 + 20.0 * cd.d }
            val ordered = ArrayList<Cand>()
            if (here.isNotEmpty()) for (cd in pool.sortedBy { it.d }) ordered += cd
            val rest = cands.indices.filter { cands[it] !in ordered && openOk(it) }
            val keepGoal = if (here.isEmpty() && goal != null) rest.filter { hypot(cands[it].tx - goal[0], cands[it].ty - goal[1]) < 1.0 } else emptyList()
            for (i in keepGoal) ordered += cands[i]
            for (i in rest.filter { it !in keepGoal && isDoor(it) }.sortedBy { cw(cands[it]) }) ordered += cands[i]
            for (i in rest.filter { it !in keepGoal && !isDoor(it) }.sortedBy { cands[it].d }) ordered += cands[i]
            val reach = (0 until g.w * g.h).filter { dist[it] >= 3 && (!bpath[it] || passable[it]) }
            var pick: Cand? = null
            // tutte le mete possibili (al massimo 8, nell'ordine dell'algoritmo): la scelta finale può farla l'IA ([prefer])
            val opts = ArrayList<PlanOpt>(); var firstTarget = -1; var firstCd: Cand? = null; var firstGain = 0
            for (cd in ordered) {
                if (opts.size >= 8) break
                val cl = cd.cells; val near = cd.near
                val fx = DoubleArray(cl.size) { g.cx(cl[it] % g.w) }; val fy = DoubleArray(cl.size) { g.cy(cl[it] / g.w) }
                var bv = -1.0; var bc = -1; var bg = 0
                for (c in reach) {
                    val x = g.cx(c % g.w); val y = g.cy(c / g.w)
                    var md = Double.MAX_VALUE
                    for (k in fx.indices) { val d = hypot(fx[k] - x, fy[k] - y); if (d < md) md = d }
                    if (md > 1.0) continue
                    if (scans.any { hypot(it.first[0] - x, it.first[1] - y) < 0.5 }) continue
                    if (failed.any { hypot(it[0] - x, it[1] - y) < 0.6 }) continue
                    val gn = gain(c)
                    val v = gn / (1.0 + 0.05 * max(0, dist[c] - dist[near]))
                    if (v > bv) { bv = v; bc = c; bg = gn }
                }
                val ci = cands.indexOf(cd)
                // dentro una stanza già iniziata serve vedere almeno 1,2 m² nuovi (niente fermate per un angolino);
                // per entrare in una porta verso una stanza nuova basta 0,6 m²
                val base = if (ci >= 0 && isDoor(ci)) 60 else 120
                if (bc >= 0 && bg >= base + 8 * max(0.0, dist[bc] * 0.1 - 2.0)) {
                    val door = ci >= 0 && isDoor(ci)
                    opts += PlanOpt(opts.size + 1, cd.tx, cd.ty, g.cx(bc % g.w), g.cy(bc / g.w), dist[bc] * 0.1, bg / 100.0, cl.size * 0.1,
                        door, ci >= 0 && zr >= 0 && zones[ci] == zr, ci >= 0 && zones[ci] >= 0 && zones[ci] !in visitedZones,
                        goal != null && hypot(cd.tx - goal[0], cd.ty - goal[1]) < 1.0,
                        cl.map { k -> doubleArrayOf(g.cx(k % g.w), g.cy(k / g.w)) }, holeCache.getOrPut(ci) { holeBehind(cl) } / 100.0)
                    if (firstTarget < 0) { firstTarget = bc; firstCd = cd; firstGain = bg }
                    if (prefer != null && pick == null && hypot(cd.tx - prefer[0], cd.ty - prefer[1]) < 0.3) {
                        target = bc; bestSize = cl.size; bestGain = bg; pick = cd; why = "scelta dell'IA"
                    }
                }
            }
            lastOptions = opts
            if (pick == null && firstCd != null) { target = firstTarget; bestSize = firstCd.cells.size; bestGain = firstGain; pick = firstCd }
            // Nessun varco "utile" secondo la mappa, ma dietro uno c'è tanto spazio mai visto (≥ 2 m²): la mappa lì è
            // probabilmente sporca (punti sbavati, teli, stipiti). Vado a VEDERE DA VICINO: mi fermo sul bordo del varco
            // e rifaccio il giro; una sola prova per posto.
            if (target < 0) for (cd in ordered) {
                val ci = cands.indexOf(cd)
                if (ci < 0 || !openOk(ci)) continue
                val nx = g.cx(cd.near % g.w); val ny = g.cy(cd.near / g.w)
                // al massimo 2 volte nello stesso posto (la seconda con la mappa già ripulita dal giro fatto lì vicino)
                if ((mem?.probes?.count { hypot(it[0] - nx, it[1] - ny) < 0.8 } ?: 0) >= 2) continue
                if (scans.any { hypot(it.first[0] - nx, it.first[1] - ny) < 0.3 }) continue
                if (holeCache.getOrPut(ci) { holeBehind(cd.cells) } < 200) continue
                target = cd.near; bestSize = cd.cells.size; bestGain = 0; pick = cd
                mem?.probes?.add(doubleArrayOf(nx, ny))
                why = "varco con tanto spazio dietro: vado a vedere da vicino"
                break
            }
            mem?.goal = pick?.let { doubleArrayOf(it.tx, it.ty) }
            if (target < 0) {
                lastPlanWhy = "restano ${cands.size} angoli, ma da lì non vedrei niente di utile (zone chiuse: ${closedZones.size})"
                return narrower()
            }
            if (bestGain > 0 && why != "scelta dell'IA" && (pick !in pool || here.isEmpty())) {
                val pi = cands.indexOf(pick)
                why = if (pi >= 0 && isDoor(pi)) "zona finita, entro nella porta successiva (senso orario)" else "zona finita, vado alla frontiera nuova più vicina"
            }
            nClosedOut = closedZones.size
        }
        // percorso → tappe in linea retta. Il percorso più corto della BFS passa rasente ai mobili (a 15 cm esatti):
        // sul robot vero il laser dietro li vedeva e si fermava ("ostacolo dietro a 16 cm"). Qui cerco invece il
        // percorso che sta al centro dei passaggi: ogni passo costa di più quanto più è vicino a un ostacolo (sotto 35 cm).
        val cost = DoubleArray(g.w * g.h) { Double.MAX_VALUE }; val par2 = IntArray(g.w * g.h) { -1 }
        val pq = java.util.PriorityQueue<Pair<Double, Int>>(compareBy { it.first })
        cost[start] = 0.0; pq.add(0.0 to start)
        while (pq.isNotEmpty()) {
            val (cc, c0) = pq.poll()
            if (cc > cost[c0]) continue
            if (c0 == target) break
            val ci = c0 % g.w; val cj = c0 / g.w
            for ((di, dj) in arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, 1 to -1, -1 to 1, -1 to -1)) {
                val ni = ci + di; val nj = cj + dj
                if (!g.ok(ni, nj)) continue
                val n = nj * g.w + ni
                if (dist[n] < 0) continue
                val step = (if (di != 0 && dj != 0) 1.414 else 1.0) * (1.0 + 6.0 * max(0.0, 0.35 - clr[n]) / 0.2)
                if (cc + step < cost[n]) { cost[n] = cc + step; par2[n] = c0; pq.add(cost[n] to n) }
            }
        }
        val cells = ArrayList<Int>(); var c = target
        if (par2[target] >= 0 || target == start) { while (c >= 0) { cells += c; c = if (c == start) -1 else par2[c] } }
        else { while (c >= 0) { cells += c; c = parent[c] } }
        cells.reverse()
        // tratto diritto possibile se tutte le celle sulla linea sono raggiungibili (stesse regole della BFS:
        // prima, vicino al robot, il percorso usciva a passi di 10 cm)
        // tratto diritto possibile se le celle sulla linea sono raggiungibili e lontane dagli ostacoli almeno quanto
        // il percorso centrato in quel pezzo (al massimo 25 cm): le scorciatoie non devono tornare a strisciare
        fun clear(a: Int, b: Int, need: Double): Boolean {
            var ok = true
            g.line(a % g.w, a / g.w, b % g.w, b / g.w) { i, j -> val n = j * g.w + i; if (dist[n] < 0 || clr[n] < need) { ok = false; false } else true }
            return ok
        }
        val wps = ArrayList<DoubleArray>(); var from = 0; var total = 0.0; var lx = px; var ly = py
        while (from < cells.size - 1 && total < MAX_LEG_PATH) {
            var to = cells.size - 1
            while (to > from + 1) {
                var need = 0.25
                for (k in from + 1 until to) need = min(need, clr[cells[k]] - 0.02)
                if (clear(cells[from], cells[to], need)) break
                to--
            }
            var wx = g.cx(cells[to] % g.w); var wy = g.cy(cells[to] / g.w)
            val seg = hypot(wx - lx, wy - ly)
            if (total + seg > MAX_LEG_PATH) { val f = (MAX_LEG_PATH - total) / seg; wx = lx + (wx - lx) * f; wy = ly + (wy - ly) * f }
            total += hypot(wx - lx, wy - ly)
            wps += doubleArrayOf(wx, wy); lx = wx; ly = wy; from = to
        }
        if (doorTail.isNotEmpty()) {
            wps += doorTail
            return wps to "vado nella porta segnata a mano a (${(doorTail[0][0] * 100).toInt()},${(doorTail[0][1] * 100).toInt()}), ${(dist[target] * 10)} cm di strada più la porta"
        }
        if (wps.isEmpty()) { lastPlanWhy = "la meta è dove sono già"; return null }
        return wps to "spazio inesplorato largo ${bestSize * 10} cm, da lì vedrei ${bestGain / 100.0} m² nuovi, a ${(dist[target] * 10)} cm di strada ($why; zone chiuse: $nClosedOut)"
    }

    private class Room(val ox: Double, val oy: Double, val prof: DoubleArray, var stops: Int = 1) {
        /** true se ha visto ostacoli in mezzo (letto, tavolo, sedie): allora può fare più fermate per girarci intorno. */
        var obstacles = false
        val limit get() = if (obstacles) ROOM_STOPS + 2 else ROOM_STOPS
    }

    /**
     * L'IA sceglie dove andare (la persona: "le scelte di porte e percorsi le deve fare l'IA, non un semplice algoritmo").
     * L'algoritmo trova le mete possibili e sa arrivarci in sicurezza; qui disegno la mappa con le mete numerate, il
     * percorso fatto e le fermate, e chiedo a Gemini (chiave gratuita; Claude di riserva) quale prendere e perché.
     * Restituisce il numero della meta e il motivo, oppure null (niente rete/chiave, risposta strana): decide l'algoritmo.
     */
    private suspend fun aiPick(all: List<PlanOpt>, grid: GridSnap, stations: List<DoubleArray>, closed: List<DoubleArray>,
                               trail: List<DoubleArray>, px: Double, py: Double, history: List<String>,
                               goalBlocks: List<DoubleArray>, failed: List<DoubleArray>): Pair<Int, String>? {
        val prefs = Prefs(this)
        if (prefs.geminiKey.isBlank() && prefs.claudeKey.isBlank()) return null
        fun blocks(o: PlanOpt) = goalBlocks.count { hypot(it[0] - o.tx, it[1] - o.ty) < 1.0 }
        // niente salti lontani: se ci sono mete a meno di 4 m di strada in più della più vicina, quelle lontane non le propongo
        // (prova 0.82: bloccato davanti a una porta, Gemini ha scelto una meta a 10 m nel soggiorno invece delle porte vicine)
        val nearest = all.minOf { it.road }
        val opts = all.filter { it.road <= nearest + 4.0 }.let { if (it.size >= 2) it else all }
        if (opts.size < 2) return null
        fun dir(o: PlanOpt): String {
            val dx = o.tx - px; val dy = o.ty - py
            val v = if (dy < -0.3 * abs(dx)) "in alto" else if (dy > 0.3 * abs(dx)) "in basso" else ""
            val h = if (dx > 0.3 * abs(dy)) "a destra" else if (dx < -0.3 * abs(dy)) "a sinistra" else ""
            return listOf(v, h).filter { it.isNotEmpty() }.joinToString(" ")
        }
        val img = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { drawPlanImage(opts, grid, stations, closed, trail, px, py, failed) }
        val list = opts.joinToString("\n") { o ->
            val b = blocks(o)
            "${o.n}: ${dir(o)}, ${"%.1f".format(Locale.ITALIAN, o.road)} m di strada; dietro c'è " +
                (if (o.behind >= 3.9) "MOLTO spazio mai visto (oltre 4 m², probabilmente una stanza)" else "${"%.1f".format(Locale.ITALIAN, o.behind)} m² mai visti" + if (o.behind < 1.0) " (forse solo un angolo)" else "") +
                "; varco largo ${(o.width * 100).toInt()} cm" +
                (if (o.door) "; sembra una PORTA" else "") + (if (o.newZone) " verso una zona dove non sono mai stato" else "") +
                (if (o.hereZone) "; è nella stanza dove sono adesso" else "") + (if (o.isGoal) "; è la meta che stavo già raggiungendo" else "") +
                (if (b > 0) "; ATTENZIONE: andandoci mi sono già bloccato $b volte (forse un gradino o un mobile basso)" else "")
        }
        Trace.log("MAPPA IA mete:\n$list")
        val prompt = """Sei il cervello di un piccolo robot alto 13 cm che esplora da solo una casa per farne la mappa: deve entrare in TUTTE le stanze.
Guarda bene l'immagine, vista dall'alto (1 quadretto della griglia = 50 cm): bianco = libero, nero = muri e mobili visti dal laser, grigio = mai visto.
Linea blu = strada già fatta, pallini blu = fermate fatte, pallini rossi = fermate in stanze già finite, cerchio verde = il robot adesso,
X rosse = posti dove mi sono bloccato. Le zone arancioni numerate sono i bordi tra spazio visto e mai visto (il numero è dove mi fermerei).
Mete possibili:
$list
Scelte precedenti (dalla più vecchia):
${history.takeLast(6).joinToString("\n").ifBlank { "nessuna" }}
Ragiona sulla forma della casa nell'immagine: dove sono le porte e quali stanze non ho ancora visitato. Regole:
- una porta con dietro tanto spazio mai visto (una stanza nuova) vale più di un angolo della stanza dove sono;
- se una meta mi ha già bloccato 2 volte, scegline un'altra (c'è probabilmente un gradino);
- non tornare nelle stanze finite e non fare avanti e indietro; tra porte equivalenti scegli la più vicina;
- non cambiare la meta che stavo raggiungendo se non c'è un buon motivo.
Rispondi solo con JSON: {"scelta": numero, "perche": "frase breve in italiano che dice quale stanza o porta e perché"}"""
        val raw = kotlinx.coroutines.withTimeoutOrNull(45_000) {
            try {
                if (prefs.geminiKey.isNotBlank()) try {
                    GeminiCloudBrain(prefs).askImage(img, prompt, json = true, model = "gemini-flash-latest", maxTokens = 4000)
                } catch (e: Exception) {
                    Trace.log("MAPPA IA: Gemini non risponde (${e.message}), provo Claude")
                    if (prefs.claudeKey.isNotBlank()) ClaudeBrain(prefs).askImage(img, prompt) else null
                } else ClaudeBrain(prefs).askImage(img, prompt)
            } catch (e: Exception) { Trace.log("MAPPA IA: errore ${e.message}"); null }
        } ?: return null
        return try {
            val j = org.json.JSONObject(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1))
            val n = j.getInt("scelta")
            if (opts.none { it.n == n }) null else n to j.optString("perche").take(160)
        } catch (e: Exception) { Trace.log("MAPPA IA: risposta non valida: ${raw.take(200)}"); null }
    }

    /** Immagine (JPEG base64) della mappa per l'IA: griglia del pianificatore, strada, fermate, robot, mete numerate. */
    private fun drawPlanImage(opts: List<PlanOpt>, g: GridSnap, stations: List<DoubleArray>, closed: List<DoubleArray>,
                              trail: List<DoubleArray>, px: Double, py: Double, failed: List<DoubleArray>): String {
        val k = max(2f, min(10f, 900f / max(g.w, g.h)))
        val bmp = android.graphics.Bitmap.createBitmap((g.w * k).toInt(), (g.h * k).toInt(), android.graphics.Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        fun sx(x: Double) = ((x - g.x0) / 0.1 * k).toFloat()
        fun sy(y: Double) = ((y - g.y0) / 0.1 * k).toFloat()
        val pt = Paint()
        for (j in 0 until g.h) for (i in 0 until g.w) {
            pt.color = when (g.s[j * g.w + i].toInt()) { 1 -> Color.WHITE; 2 -> Color.BLACK; else -> Color.rgb(150, 150, 150) }
            c.drawRect(i * k, j * k, (i + 1) * k, (j + 1) * k, pt)
        }
        // muri a linea continua (idea della persona: più chiari per l'IA): unisco i punti-ostacolo vicini fino a 25 cm.
        // Le porte (60–90 cm) restano aperte.
        pt.color = Color.BLACK; pt.strokeWidth = max(2f, k * 0.6f); pt.isAntiAlias = true
        for (j in 0 until g.h) for (i in 0 until g.w) {
            if (g.s[j * g.w + i].toInt() != 2) continue
            for (dj in 0..2) for (di in -2..2) {
                if (dj == 0 && di <= 0) continue
                if (di * di + dj * dj > 6) continue
                val ii = i + di; val jj = j + dj
                if (ii !in 0 until g.w || jj >= g.h || g.s[jj * g.w + ii].toInt() != 2) continue
                c.drawLine((i + 0.5f) * k, (j + 0.5f) * k, (ii + 0.5f) * k, (jj + 0.5f) * k, pt)
            }
        }
        pt.isAntiAlias = false
        pt.color = Color.argb(70, 0, 0, 0); pt.strokeWidth = 1f
        var gx = Math.ceil(g.x0 / 0.5) * 0.5
        while (gx < g.x0 + g.w * 0.1) { c.drawLine(sx(gx), 0f, sx(gx), g.h * k, pt); gx += 0.5 }
        var gy = Math.ceil(g.y0 / 0.5) * 0.5
        while (gy < g.y0 + g.h * 0.1) { c.drawLine(0f, sy(gy), g.w * k, sy(gy), pt); gy += 0.5 }
        pt.isAntiAlias = true
        pt.color = Color.rgb(30, 90, 255); pt.strokeWidth = max(2f, k * 0.4f)
        for (t in trail) c.drawLine(sx(t[0]), sy(t[1]), sx(t[2]), sy(t[3]), pt)
        for (s in stations) {
            pt.color = if (closed.any { hypot(it[0] - s[0], it[1] - s[1]) < 0.05 }) Color.rgb(220, 30, 30) else Color.rgb(30, 90, 255)
            c.drawCircle(sx(s[0]), sy(s[1]), k * 1.2f, pt)
        }
        pt.color = Color.rgb(255, 140, 0)
        for (o in opts) for (q in o.cells) c.drawRect(sx(q[0]) - k / 2, sy(q[1]) - k / 2, sx(q[0]) + k / 2, sy(q[1]) + k / 2, pt)
        val tp = Paint().apply { color = Color.BLACK; textSize = max(14f, k * 2.6f); isFakeBoldText = true; isAntiAlias = true; textAlign = Paint.Align.CENTER }
        for (o in opts) {
            pt.color = Color.rgb(255, 140, 0); c.drawCircle(sx(o.sx), sy(o.sy), tp.textSize * 0.75f, pt)
            c.drawText("${o.n}", sx(o.sx), sy(o.sy) + tp.textSize * 0.35f, tp)
        }
        pt.color = Color.rgb(230, 0, 0); pt.strokeWidth = max(2f, k * 0.5f)
        for (f in failed) { val x = sx(f[0]); val y = sy(f[1]); val r = k * 1.5f; c.drawLine(x - r, y - r, x + r, y + r, pt); c.drawLine(x - r, y + r, x + r, y - r, pt) }
        pt.color = Color.rgb(0, 200, 0); c.drawCircle(sx(px), sy(py), k * 1.6f, pt)
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
        return android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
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
        Trace.newFile()          // registro completo di questa prova (va su GitHub a fine prova)
        job = lifecycleScope.launch {
            val stations = ArrayList<DoubleArray>()        // x, y, correzione angolo (rad), errore ICP (cm)
            val rooms = ArrayList<Room>()                  // stanze riconosciute (centro = prima fermata lì)
            val failed = ArrayList<DoubleArray>()         // mete dove non è riuscito ad andare
            val walls = ArrayList<DoubleArray>()          // ostacoli invisibili al laser trovati andando in retromarcia
            val blockedTries = ArrayList<DoubleArray>()   // tratte fallite: (x, y da dove, direzione in gradi) — da lì non le ripeto
            var stuckEnd = false                           // finita perché incastrato, non perché la casa è finita
            val goalBlocks = ArrayList<DoubleArray>()     // mete (frontiere) inseguite quando si è bloccato
            val blockedTargets = ArrayList<DoubleArray>() // mete verso cui si è bloccato (dopo 4 volte la meta è "fallita")
            var houseDone = false                         // finita da sola: niente più spazio nuovo utile e raggiungibile
            val mem = ExploreMem()                        // meta scelta e zone già finite (per non tornare nelle stanze fatte)
            val aiHistory = ArrayList<String>()           // scelte fatte dall'IA (gliele ripeto ogni volta: niente avanti e indietro)
            // porte segnate a mano sull'ultima mappa: il pianificatore le tiene aperte e le visita per prime
            val knownDoors = ArrayList<DoubleArray>()
            // (la persona vuole che il robot trovi le aperture da solo: le porte segnate a mano NON vengono date al robot)
            if (knownDoors.isNotEmpty()) Trace.log("MAPPA porte segnate a mano: ${knownDoors.joinToString(" ") { "(${(it[0] * 100).toInt()},${(it[1] * 100).toInt()})" }}")
            val scans = ArrayList<Pair<DoubleArray, List<FloatArray>>>()   // per fermata: posizione e punti (mondo)
            // (la mappa mostrata e salvata è quella "a voto", vedi voteKeep: i punti sbavati che chiudono le porte non ci sono)
            val trail = ArrayList<DoubleArray>()          // tratti percorsi (x1, y1, x2, y2): lì è libero
            val opens = ArrayList<List<FloatArray>>()     // per fermata: direzioni senza ritorno (mondo)
            val doorsSeen = ArrayList<FloatArray>(); val obstSeen = ArrayList<FloatArray>()
            val map = ArrayList<FloatArray>()
            val log = StringBuilder()
            try {
                level()
                robot.startHeading()
                robot.mappingFloor = true
                delay(500)                                 // il sensore di gravità parte col giroscopio
                gravity0 = robot.gravityNow                // verticale col robot dritto sul pavimento
                var px = 0.0; var py = 0.0; var pth = 0.0
                /** Sposta la posizione stimata di [back] m in retromarcia (negativo = in avanti), con il muso a [h] gradi. */
                fun shift(back: Double, h: Double) { val dir = Math.toRadians(h + 180); px += back * kotlin.math.cos(dir); py -= back * kotlin.math.sin(dir) }
                var stuckStations = 0                      // fermate di fila da cui non è riuscito a spostarsi
                var blockStreak = 0                        // tratte bloccate di fila (0.84: dopo 3 torno sulla strada già fatta)
                // 0.85: se il giro non si è allineato alla mappa la posizione è incerta (ruote ±16% a tratto): faccio solo 1 m
                // e rifaccio il giro per riallinearmi, invece di 3,5 m alla cieca. Simulazione realistica (allineamento riuscito
                // la metà delle volte, come nelle prove vere): da 34 a 39 riuscite su 40, tratte bloccate dal 24% al 17%.
                var alignOk = true
                var shortened = false
                /**
                 * 0.84 (prova 0.83: in cucina bloccato 6 volte sull'uscita, la mappa con gli ostacoli segnati sembrava chiusa):
                 * torno indietro sulla strada che ho percorso davvero (era libera), a ritroso fino a 2,5 m e almeno 1,2 m da qui.
                 */
                var retraceCut = -1                        // se torno indietro di nuovo, continuo da dove era arrivato il ritorno di prima
                fun retrace(): Pair<List<DoubleArray>, String>? {
                    val pts = ArrayList<DoubleArray>(); var tot = 0.0; var lx = px; var ly = py
                    var k = (if (retraceCut in 0..trail.size) retraceCut else trail.size) - 1
                    while (k >= 0) {
                        val t = trail[k]; k--
                        val d = hypot(t[0] - lx, t[1] - ly)
                        if (d < 0.15) continue
                        pts += doubleArrayOf(t[0], t[1]); tot += d; lx = t[0]; ly = t[1]
                        if (tot >= 2.5 && hypot(t[0] - px, t[1] - py) >= 1.2) break
                    }
                    retraceCut = k + 1
                    return if (pts.isEmpty() || tot < 0.3) null
                    else pts to "mi sono bloccato 3 volte di fila: torno indietro sulla strada già fatta (${(tot * 100).toInt()} cm)"
                }
                for (n in 1..MAX_STATIONS) {
                    Trace.log("MAPPA inizio fermata $n")
                    val hU = robot.heading - Math.toDegrees(pth)
                    val fU = unstick() + ensureLevel()
                    if (fU > 0) shift(-fU / 100, hU)
                    val (local, mm) = kotlinx.coroutines.withTimeout(240_000) { scan360("Fermata $n") }
                    var err = 0.0
                    if (map.isNotEmpty()) {
                        // 0.70: ICP da più partenze, accettato solo se concorde (vedi alignStop); se no solo spostamento o ruote
                        val (r, how) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { alignStop(map, local, doubleArrayOf(px, py, pth)) }
                        Trace.log("MAPPA fermata $n allineamento: $how")
                        alignOk = how.startsWith("ICP ok")
                        if (!how.startsWith("ICP ok")) log.appendLine("Fermata $n: allineamento $how")
                        px = r[0]; py = r[1]; pth = r[2]; err = r[3]
                    }
                    val c = kotlin.math.cos(pth); val s = kotlin.math.sin(pth)
                    val world = local.map { p -> floatArrayOf((c * p[0] - s * p[1] + px).toFloat(), (s * p[0] + c * p[1] + py).toFloat()) }
                    map.addAll(world)
                    scans += doubleArrayOf(px, py) to world
                    opens += lastOpen.map { p -> floatArrayOf((c * p[0] - s * p[1] + px).toFloat(), (s * p[0] + c * p[1] + py).toFloat()) }
                    stations += doubleArrayOf(px, py, pth, err)
                    if (n == 1) rooms += Room(px, py, roomProfile(world, px, py))   // la stanza di partenza (per «solo questa stanza»)
                    log.appendLine("Fermata $n: x=${(px * 100).toInt()} y=${(py * 100).toInt()} cm, errore ${"%.1f".format(err)} cm, combaciamento ${"%.0f".format(mm * 100)}%")
                    mapView.showScan(voteKeep(scans, opens).let { k -> map.filter { it in k } }, emptyList(), stations.map { floatArrayOf(it[0].toFloat(), it[1].toFloat()) })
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
                        // seguendo un percorso tra gli ostacoli (anche oltre le porte), e rifà il giro solo lì.
                        // Se una tratta si blocca NON rifaccio il giro nello stesso posto: segno l'ostacolo, mi libero
                        // (avanti + retro verso lo spazio più libero) e ripianifico con la mappa che ho (max 3 tentativi).
                        // Se mi fermo a metà strada in un posto da cui non vedrei niente di nuovo, proseguo senza giro.
                        val sx = px; val sy = py
                        val trailAtScan = trail.size
                        var next: Pair<List<DoubleArray>, String>? = null
                        var relocated = false      // sollevato e rimesso giù: la posizione la ritrova il prossimo giro (ICP)
                        for (attempt in 1..3) {
                            if (robot.isLifted) { putDownOrQuit(); relocated = true; break }
                            val back = if (next == null && blockStreak >= 3) retrace() else null
                            if (back != null) blockStreak = 0
                            var plan = back ?: next ?: kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { planFrontier(scans, opens, trail, px, py, failed, walls = walls, mem = mem, doors = knownDoors)
                                ?: planFrontier(scans, opens, trail, px, py, failed, escape = 6, walls = walls, mem = mem, doors = knownDoors) }   // incastrato tra i mobili: prova a uscire
                            // più mete possibili: sceglie l'IA (l'algoritmo resta per la strada sicura e se l'IA non risponde)
                            val opts = lastOptions; val grid = lastGrid
                            if (back == null && next == null && plan != null && opts.size >= 2 && grid != null) {
                                say("Penso a dove andare…")
                                val t0 = System.currentTimeMillis()
                                val ai = aiPick(opts, grid, stations.map { doubleArrayOf(it[0], it[1]) }, mem.closed, trail, px, py, aiHistory,
                                    goalBlocks, (failed + blockedTargets.filter { t -> blockedTargets.count { hypot(it[0] - t[0], it[1] - t[1]) < 0.6 } >= 2 }).distinctBy { "${(it[0] * 5).toInt()},${(it[1] * 5).toInt()}" })
                                if (ai == null) Trace.log("MAPPA IA: nessuna risposta, decide l'algoritmo (meta 1)")
                                else {
                                    val o = opts.first { it.n == ai.first }
                                    Trace.log("MAPPA IA (${System.currentTimeMillis() - t0} ms): meta ${ai.first} di ${opts.size} a (${(o.tx * 100).toInt()},${(o.ty * 100).toInt()}): ${ai.second}")
                                    aiHistory += "fermata $n, da (${(px * 100).toInt()},${(py * 100).toInt()}) cm: scelta meta a ${"%.1f".format(Locale.ITALIAN, o.road)} m" + (if (o.door) " (porta)" else "") + " — ${ai.second}"
                                    if (ai.first != 1) {
                                        val pref = doubleArrayOf(o.tx, o.ty)
                                        val p2 = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { planFrontier(scans, opens, trail, px, py, failed, walls = walls, mem = mem, doors = knownDoors, prefer = pref)
                                            ?: planFrontier(scans, opens, trail, px, py, failed, escape = 6, walls = walls, mem = mem, doors = knownDoors, prefer = pref) }
                                        if (p2 != null) plan = p2.first to "${p2.second} — IA: ${ai.second}"
                                    } else plan = plan.first to "${plan.second} — IA: ${ai.second}"
                                }
                            }
                            next = null
                            if (plan == null) { houseDone = true; break }
                            var (wps, info) = plan
                            if (!alignOk && back == null) {
                                val cut = ArrayList<DoubleArray>(); var tot = 0.0; var lx = px; var ly = py
                                for (w in wps) {
                                    val d = hypot(w[0] - lx, w[1] - ly)
                                    if (tot + d > SHORT_LEG) {
                                        val f = if (d > 0) (SHORT_LEG - tot) / d else 0.0
                                        if (f > 0.1) cut += doubleArrayOf(lx + (w[0] - lx) * f, ly + (w[1] - ly) * f)
                                        break
                                    }
                                    cut += w; tot += d; lx = w[0]; ly = w[1]
                                }
                                var full = 0.0; var qx = px; var qy = py
                                for (w in wps) { full += hypot(w[0] - qx, w[1] - qy); qx = w[0]; qy = w[1] }
                                if (cut.isNotEmpty() && full > SHORT_LEG + 0.05) {
                                    wps = cut; info = "$info [posizione incerta: solo 1 m e rifaccio il giro]"; shortened = true
                                }
                            }
                            Trace.log("MAPPA esploro: $info, tappe ${wps.joinToString(" ") { "(${(it[0] * 100).toInt()},${(it[1] * 100).toInt()})" }}")
                            log.appendLine("Fermata $n → $info")
                            var blockedNow = false
                            for (wp in wps) {
                                val dx = wp[0] - px; val dy = wp[1] - py
                                val seg = hypot(dx, dy)
                                // tappe intermedie sotto 15 cm le salto, ma l'ultima no (anche 5 cm): è quella dentro la porta.
                                // Prima la saltava e il robot si fermava 10 cm prima della soglia, senza vedere la stanza.
                                if (seg < (if (wp === wps.last()) 0.05 else 0.15)) continue
                                val b = Math.toDegrees(atan2(-dy, dx))
                                if (blockedTries.any { hypot(it[0] - px, it[1] - py) < 0.25 && abs(norm(it[2] - b)) < 25 }) {
                                    Trace.log("MAPPA tratta verso ${b.toInt()}° già fallita da qui: non la ripeto")
                                    val dB = Math.toRadians(b)
                                    walls += doubleArrayOf(px + 0.25 * kotlin.math.cos(dB), py - 0.25 * kotlin.math.sin(dB))
                                    blockedNow = true; break
                                }
                                val turn = norm(b - 180 - (robot.heading - Math.toDegrees(pth)))
                                say("Esploro: ${info}. Giro di ${turn.toInt()}° e indietro di ${(seg * 100).toInt()} cm…")
                                if (abs(turn) > 3) {
                                    val hT = robot.heading - Math.toDegrees(pth)
                                    val t = turnFree(abs(turn), right = turn < 0, tol = 2.0)
                                    if (t.fwdCm > 0) shift(-t.fwdCm / 100, hT)
                                    if (robot.isLifted) { putDownOrQuit(); relocated = true; break }
                                    if (!t.ok) { Trace.log("MAPPA non riesco a girare verso la tappa"); blockedTries += doubleArrayOf(px, py, b); blockedNow = true; break }
                                }
                                val h2 = robot.heading - Math.toDegrees(pth)
                                val ox = px; val oy = py
                                val seg2 = hypot(wp[0] - px, wp[1] - py)
                                val done = kotlinx.coroutines.withTimeout(30_000L + (seg2 * 20_000).toLong()) { driveBack(seg2 * 100) } / 100
                                val back = lastBack
                                shift(done, h2)
                                trail += doubleArrayOf(ox, oy, px, py)
                                if (back == Back.LIFTED || robot.isLifted) { putDownOrQuit(); relocated = true; break }
                                if (done < seg2 - 0.15) {
                                    // bloccato: probabilmente un ostacolo che il laser nel giro non vede (gambe di sedie/tavolo).
                                    // Segno una macchia larga quanto una sedia, così i prossimi percorsi passano altrove.
                                    val dir = Math.toRadians(h2 + 180)
                                    // 0.76: se a fermarmi è stato il laser, segno l'ostacolo com'è davvero: per ogni riga del laser
                                    // (spicchio di 5,6°) la distanza più vicina nelle colonne che vedono gli ostacoli (3–6) e in quella
                                    // alta (bordo di letto/divano, che le righe orizzontali del giro passano sotto). Prima segnavo
                                    // una macchia di 24 cm e il percorso successivo passava 20 cm più in là, contro lo stesso mobile
                                    // (prova 11/12: 10 tentativi nello stesso punto).
                                    val gNow = if (back == Back.NEAR) laser else null
                                    var seen = 0
                                    if (gNow != null) for (k in 0 until 8) {
                                        var m = Int.MAX_VALUE
                                        for (col in 3..6) { val d = gNow[k * 8 + col]; if (d in 1 until m) m = d }
                                        val d7 = gNow[k * 8 + 7]; if (d7 in 1..500 && (d7 * 0.94).toInt() < m) m = (d7 * 0.94).toInt()
                                        if (m > 600) continue
                                        val a = Math.toRadians(h2 + 180 + rowOffset(k)); val r = m / 1000.0
                                        walls += doubleArrayOf(px + r * kotlin.math.cos(a), py - r * kotlin.math.sin(a), 1.0); seen++   // 3° valore = misurato dal laser
                                    }
                                    if (seen < 2) {
                                        val r0 = if (back == Back.NEAR) (lastBackNearMm / 1000.0).coerceIn(0.15, 0.3) else 0.2
                                        for (rr in doubleArrayOf(r0, r0 + 0.1, r0 + 0.2)) for (lat in doubleArrayOf(-0.12, 0.0, 0.12))
                                            walls += doubleArrayOf(px + rr * kotlin.math.cos(dir) + lat * kotlin.math.sin(dir), py - rr * kotlin.math.sin(dir) + lat * kotlin.math.cos(dir))
                                    }
                                    Trace.log("MAPPA ostacolo segnato: ${if (seen >= 2) "$seen punti dal laser" else "macchia stimata"}")
                                    blockedTries += doubleArrayOf(ox, oy, b)
                                    log.appendLine("Fermata $n: bloccato dopo ${(done * 100).toInt()} cm, segno l'ostacolo e passo altrove")
                                    blockedNow = true; break
                                }
                            }
                            if (relocated) break
                            if (blockedNow) blockStreak++ else { blockStreak = 0; if (back == null) retraceCut = -1 }
                            if (blockedNow) {
                                // la meta diventa "fallita" solo se mi blocco già lì vicino o alla quarta volta:
                                // l'ostacolo lo ricordano i "walls", e la porta o la stanza dietro restano da esplorare
                                val tgt = wps.last()
                                // la stessa meta (frontiera) inseguita da strade diverse: le tappe finali cambiano di 30–80 cm
                                // ogni volta e non risultava mai "fallita". Alla terza volta bloccato sulla stessa meta la lascio.
                                mem.goal?.let { gl ->
                                    goalBlocks += gl
                                    if (goalBlocks.count { hypot(it[0] - gl[0], it[1] - gl[1]) < 1.0 } >= 3) {
                                        failed += gl; failed += gl; mem.goal = null   // due volte: vale anche nel tentativo «stretto»
                                        Trace.log("MAPPA meta (${(gl[0] * 100).toInt()},${(gl[1] * 100).toInt()}) bloccata 3 volte: la lascio")
                                    }
                                }
                                val times = blockedTargets.count { hypot(it[0] - tgt[0], it[1] - tgt[1]) < 0.6 }
                                if (times >= 3 || hypot(tgt[0] - px, tgt[1] - py) < 0.6) failed += tgt
                                blockedTargets += tgt
                            }
                            if (attempt == 3) break
                            if (shortened) { shortened = false; break }      // posizione incerta: giro subito per riallinearmi
                            // spostato di almeno 50 cm: rifaccio il giro qui (la posizione da ruote dopo 1–2 m sbaglia di decine
                            // di cm, il giro col laser la corregge; proseguire senza giro faceva sbattere contro mobili "spostati")
                            // bloccato a meno di 90 cm dalla meta (di solito la soglia di una porta stretta): faccio il giro
                            // proprio qui. Visto da vicino il varco è preciso al centimetro e il giro ripulisce la mappa
                            // sbavata; senza giro ripianificava sulla stessa mappa sbagliata e andava altrove.
                            if (blockedNow && hypot(px - sx, py - sy) >= 0.3 && hypot(wps.last()[0] - px, wps.last()[1] - py) < 0.9 &&
                                stations.none { hypot(it[0] - px, it[1] - py) < 0.6 }) {   // ma non dove ho già fatto un giro (prova 11/12: 4 giri nello stesso punto)
                                Trace.log("MAPPA bloccato vicino alla meta: rifaccio il giro qui"); break
                            }
                            if (hypot(px - sx, py - sy) >= 0.5) {
                                // in un posto nuovo: rifaccio il giro qui, a meno che da qui non vedrei quasi niente di nuovo
                                // e dall'ultimo giro ho fatto poca strada (oltre 3 m la posizione da ruote non è più affidabile)
                                val sinceScan = trail.drop(trailAtScan).sumOf { hypot(it[2] - it[0], it[3] - it[1]) }
                                if (sinceScan >= 3.0) break
                                next = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { planFrontier(scans, opens, trail, px, py, failed, walls = walls, mem = mem, doors = knownDoors) }
                                if (next == null || lastHereGain >= 60) { next = null; break }
                                Trace.log("MAPPA da qui vedrei solo $lastHereGain celle nuove: proseguo senza giro")
                                continue
                            }
                            // bloccato vicino alla fermata: trappola. Senza rifare il giro mi stacco in avanti (da dove sono
                            // venuto) e metto il retro verso la direzione più libera, escluse quelle già fallite; poi ripianifico
                            Trace.log("MAPPA bloccato vicino alla fermata: ripianifico senza rifare il giro")
                            val hF = robot.heading - Math.toDegrees(pth)
                            val f = forward(15.0)
                            shift(-f / 100, hF)
                            if (robot.isLifted) { putDownOrQuit(); relocated = true; break }
                            if (attempt < 2) continue          // prima prova: basta ripianificare con l'ostacolo segnato
                            val obstacles = map + walls.map { floatArrayOf(it[0].toFloat(), it[1].toFloat()) }
                            var bestB = Double.NaN; var bestFree = 0.0
                            for (k in 0 until 24) {
                                val bb = k * 15.0
                                if (blockedTries.any { hypot(it[0] - px, it[1] - py) < 0.4 && abs(norm(it[2] - bb)) < 35 }) continue
                                val fr = freeToward(obstacles, px, py, bb)
                                if (fr > bestFree) { bestFree = fr; bestB = bb }
                            }
                            Trace.log("MAPPA trappola (tentativo $attempt): avanti ${f.toInt()} cm, più libero verso ${if (bestB.isNaN()) "—" else "${bestB.toInt()}° (${(bestFree * 100).toInt()} cm)"}")
                            if (bestB.isNaN() || bestFree < 0.6) continue
                            say("Sono incastrato: mi libero verso lo spazio più aperto…")
                            val turnE = norm(bestB - 180 - (robot.heading - Math.toDegrees(pth)))
                            if (abs(turnE) > 3) {
                                val hT = robot.heading - Math.toDegrees(pth)
                                val t = turnFree(abs(turnE), right = turnE < 0, tol = 3.0)
                                if (t.fwdCm > 0) shift(-t.fwdCm / 100, hT)
                                if (robot.isLifted) { putDownOrQuit(); relocated = true; break }
                                if (!t.ok) continue
                            }
                            val h3 = robot.heading - Math.toDegrees(pth)
                            val go = min(bestFree - 0.35, 0.5)
                            val ex = px; val ey = py
                            val d = kotlinx.coroutines.withTimeout(30_000L) { driveBack(go * 100) } / 100
                            shift(d, h3)
                            trail += doubleArrayOf(ex, ey, px, py)
                            if (lastBack == Back.LIFTED || robot.isLifted) { putDownOrQuit(); relocated = true; break }
                            if (d < go - 0.1) blockedTries += doubleArrayOf(ex, ey, bestB)
                        }
                        if (houseDone) { log.appendLine("Fine: $lastPlanWhy."); break }
                        if (relocated || hypot(px - sx, py - sy) >= 0.2) stuckStations = 0
                        else if (++stuckStations >= MAX_STUCK_STATIONS) {
                            // 0.81: incastrato davvero (ruote ferme, non riesce nemmeno a girare): non dico "ho finito",
                            // chiedo aiuto. Se mi sollevano e mi rimettono giù lì vicino riparto (il giro dopo col laser
                            // ritrova la posizione); se in 3 minuti nessuno lo fa, mi fermo e lo dico.
                            Trace.log("MAPPA incastrato da $stuckStations fermate: chiedo aiuto")
                            if (waitRescue()) { stuckStations = 0; blockedTries.clear(); continue }
                            log.appendLine("Sono incastrato da $stuckStations fermate di fila e nessuno mi ha liberato: mi fermo e salvo la mappa.")
                            stuckEnd = true
                            break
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
                    if (lastBack == Back.LIFTED) putDownOrQuit()
                    val dir = Math.toRadians(h2 + 180)
                    if (done < 0.2) {
                        failed += doubleArrayOf(px + bestGo * kotlin.math.cos(Math.toRadians(bestB)), py - bestGo * kotlin.math.sin(Math.toRadians(bestB)))
                        log.appendLine("Fermata $n: non sono riuscito ad andare di là (${(done * 100).toInt()} cm), la prossima volta provo altrove")
                    }
                    px += done * kotlin.math.cos(dir); py -= done * kotlin.math.sin(dir)
                }
                saveLaserMap(stations, voteKeep(scans, opens).let { k -> map.filter { it in k } })
                if (stuckEnd) speak("Mi sono incastrato e nessuno mi ha liberato: mi fermo. La mappa non è finita.")
                else if (!singleRoom && houseDone) speak("Ho finito la mappa: ho visto tutto quello che riesco a raggiungere, in ${stations.size} fermate.")
                else speak("Ho finito la mappa: ${stations.size} fermate.")
                say("Mappa finita: ${stations.size} fermate, ${map.size} punti.\n$log\nRosso = pareti e mobili, linea = percorso. Ora tocca la mappa per segnare le porte e i nomi delle stanze.")
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                robot.stop(); if (map.isNotEmpty()) saveLaserMap(stations, voteKeep(scans, opens).let { k -> map.filter { it in k } })
                say("Mappa interrotta: una fermata ci ha messo troppo (robot bloccato?). Mappa salvata fin qui.\n$log")
            } catch (e: kotlinx.coroutines.CancellationException) {
                robot.stop(); if (map.isNotEmpty()) saveLaserMap(stations, voteKeep(scans, opens).let { k -> map.filter { it in k } })
                throw e
            } catch (e: Exception) {
                robot.stop()
                if (map.isNotEmpty()) saveLaserMap(stations, voteKeep(scans, opens).let { k -> map.filter { it in k } })
                say("Mappa interrotta: ${e.message}\n$log")
            } finally {
                robot.mappingFloor = false; robot.rearFloorAt = 0L
                uploadProva("prova 6")      // a fine prova (anche fermata a mano) invia tutto a Claude, se c'è il token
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

    /**
     * Invia la prova sul ramo «prove» del repo Clooi (prove/AAAAMMGG-hhmmss/): registro.txt (come «Copia i risultati»),
     * laser_map.json e mappa.png (la mappa com'è sullo schermo). Serve il token GitHub nelle Impostazioni.
     * Il ramo «prove» non fa partire la compilazione dell'APK (la cartella prove è esclusa nel workflow).
     */
    private fun uploadProva(what: String) {
        val token = Prefs(this).githubToken
        if (token.isBlank()) { Trace.log("INVIO prova: manca il token GitHub nelle Impostazioni"); return }
        val text = summary() + "\n\n" + Trace.full()
        val json = try { mapFile.readText() } catch (_: Exception) { null }
        val png = try {
            val bmp = android.graphics.Bitmap.createBitmap(max(1, mapView.width), max(1, mapView.height), android.graphics.Bitmap.Config.ARGB_8888)
            mapView.draw(Canvas(bmp))
            java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } catch (_: Exception) { null }
        val dir = "prove/" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            fun put(name: String, bytes: ByteArray): String? = try {
                val c = java.net.URL("https://api.github.com/repos/mizioromano/Clooi/contents/$dir/$name").openConnection() as java.net.HttpURLConnection
                c.requestMethod = "PUT"; c.doOutput = true; c.connectTimeout = 15000; c.readTimeout = 30000
                c.setRequestProperty("Authorization", "Bearer $token")
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.setRequestProperty("Content-Type", "application/json")
                val body = org.json.JSONObject().put("message", "prova $what: $name").put("branch", "prove")
                    .put("content", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = c.responseCode
                if (code in 200..299) null else "$name: HTTP $code ${(c.errorStream?.bufferedReader()?.readText() ?: "").take(120)}"
            } catch (e: Exception) { "$name: ${e.message}" }
            val errs = listOfNotNull(
                put("registro.txt", text.toByteArray()),
                json?.let { put("laser_map.json", it.toByteArray()) },
                png?.let { put("mappa.png", it) })
            val msg = if (errs.isEmpty()) "Prova inviata a Claude ($dir)." else "Invio a Claude non riuscito: ${errs.joinToString("; ")}"
            Trace.log("INVIO $msg")
            main.post { result.append("\n$msg") }
        }
    }

    private fun saveLaserMap(stations: List<DoubleArray>, pts: List<FloatArray>) {
        try {
            val j = org.json.JSONObject()
            // porte e stanze segnate a mano restano (la base di ricarica è fissa: stesse coordinate a ogni mappa)
            try { val old = org.json.JSONObject(mapFile.readText()); old.optJSONArray("porte")?.let { j.put("porte", it) }; old.optJSONArray("stanze")?.let { j.put("stanze", it) } } catch (_: Exception) {}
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
            // tutta la mappa dentro lo schermo: centro del riquadro che la contiene, scala dal lato che sta più stretto
            // (prima era centrata sulla partenza con al massimo 6 m: la camera in alto restava fuori schermo)
            var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var z0 = Float.MAX_VALUE; var z1 = -Float.MAX_VALUE
            for (p in all) { x0 = min(x0, p[0]); x1 = max(x1, p[0]); z0 = min(z0, p[1]); z1 = max(z1, p[1]) }
            if (all.isEmpty()) { x0 = -1f; x1 = 1f; z0 = -1f; z1 = 1f }
            val cx = (x0 + x1) / 2; val cz = (z0 + z1) / 2
            val hx = max(1f, (x1 - x0) / 2 * 1.08f); val hz = max(1f, (z1 - z0) / 2 * 1.08f)
            val scale = min(width / (2 * hx), height / (2 * hz))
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
