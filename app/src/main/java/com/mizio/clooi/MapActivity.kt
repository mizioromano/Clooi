package com.mizio.clooi

import android.app.AlertDialog
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Le mappe delle stanze: pianta vista dall'alto, tocca un oggetto per vedere la foto. */
class MapActivity : ComponentActivity() {

    private lateinit var store: MapStore
    private lateinit var mapView: MapView
    private lateinit var spinner: Spinner
    private lateinit var info: TextView
    private var maps: List<RoomMap> = emptyList()
    private var current: RoomMap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = MapStore(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK); setPadding(16, 16, 16, 16) }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        spinner = Spinner(this)
        bar.addView(spinner, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(Button(this).apply { text = "Rinomina"; isAllCaps = false; setOnClickListener { rename() } })
        bar.addView(Button(this).apply { text = "Elimina"; isAllCaps = false; setOnClickListener { delete() } })
        bar.addView(Button(this).apply { text = "Cancella tutte"; isAllCaps = false; setOnClickListener { deleteAll() } })
        root.addView(bar)
        info = TextView(this).apply { setTextColor(Color.parseColor("#995FF5E0")); textSize = 12f }
        root.addView(info)
        mapView = MapView(this) { o -> showPhoto(o) }
        root.addView(mapView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        reload()
    }

    private fun reload(selectId: String? = null) {
        maps = store.all()
        val names = if (maps.isEmpty()) listOf("Nessuna mappa: dì «Clooi, mappa la stanza»") else maps.map { "${it.name} (${it.objects.size} cose)" }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { show(maps.getOrNull(pos)) }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        val idx = maps.indexOfFirst { it.id == selectId }.takeIf { it >= 0 } ?: 0
        spinner.setSelection(idx)
        show(maps.getOrNull(idx))
    }

    private fun show(m: RoomMap?) {
        current = m
        mapView.map = m
        info.text = if (m == null) "" else
            "Porte: ${m.objects.count { it.type == "porta" }} · Finestre: ${m.objects.count { it.type == "finestra" }} · " +
                "Mobili: ${m.objects.count { it.type == "mobile" }} · Punti di osservazione: ${m.stations.size}   (tocca un oggetto per la foto)"
    }

    private fun rename() {
        val m = current ?: return
        val input = EditText(this).apply { setText(m.name) }
        AlertDialog.Builder(this).setTitle("Nome della stanza").setView(input)
            .setPositiveButton("Salva") { _, _ ->
                input.text.toString().trim().takeIf { it.isNotEmpty() }?.let { m.name = it; store.save(m); reload(m.id) }
            }.setNegativeButton("Annulla", null).show()
    }

    private fun delete() {
        val m = current ?: return
        AlertDialog.Builder(this).setTitle("Eliminare la mappa «${m.name}»?").setMessage("Non si può annullare.")
            .setPositiveButton("Elimina") { _, _ -> store.delete(m.id); reload() }
            .setNegativeButton("Annulla", null).show()
    }

    private fun deleteAll() {
        if (maps.isEmpty()) return
        AlertDialog.Builder(this).setTitle("Cancellare TUTTE le mappe (${maps.size})?").setMessage("Si riparte da zero. Non si può annullare.")
            .setPositiveButton("Cancella tutte") { _, _ -> maps.forEach { store.delete(it.id) }; LooiBle.get(this).forgetPose(); reload() }
            .setNegativeButton("Annulla", null).show()
    }

    private fun showPhoto(o: MapObject) {
        val m = current ?: return
        val f = o.photo?.let { store.photo(m.id, it) }
        val v = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        v.addView(TextView(this).apply {
            text = "${o.name} (${o.type}) · visto ${o.seen} ${if (o.seen == 1) "volta" else "volte"}\n" +
                "a ${(hypot(o.x, o.y) / 100).let { "%.1f".format(it) }} m dal punto di partenza"
        })
        if (f != null && f.exists()) v.addView(ImageView(this).apply { setImageBitmap(BitmapFactory.decodeFile(f.absolutePath)); adjustViewBounds = true })
        AlertDialog.Builder(this).setView(v).setPositiveButton("Ok", null).show()
    }
}

/** Disegno della pianta: x avanti (verso l'alto), y a sinistra. Griglia da 50 cm. */
class MapView(ctx: Context, private val onTap: (MapObject) -> Unit) : View(ctx) {
    var map: RoomMap? = null
        set(v) { field = v; invalidate() }

    private val grid = Paint().apply { color = Color.parseColor("#1A5FF5E0"); strokeWidth = 1f }
    private val pathP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#885FF5E0"); strokeWidth = 4f; style = Paint.Style.STROKE }
    private val station = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#5FF5E0") }
    private val obstacle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#66FF5C5C") }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 28f }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private var scale = 1f
    private var cx = 0f
    private var cy = 0f

    private fun colorOf(type: String) = when (type) {
        "porta", "passaggio" -> Color.parseColor("#FFB347")
        "finestra" -> Color.parseColor("#6EC6FF")
        "mobile" -> Color.parseColor("#B388FF")
        "elettrodomestico" -> Color.parseColor("#FFD54F")
        "persona", "animale" -> Color.parseColor("#FF5C8A")
        else -> Color.parseColor("#BDBDBD")
    }

    // da coordinate stanza (cm) a schermo: x avanti → su, y sinistra → sinistra
    private fun sx(y: Double) = cx - (y * scale).toFloat()
    private fun sy(x: Double) = cy - (x * scale).toFloat()

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        val m = map ?: return
        val xs = m.objects.map { it.x } + m.path.map { it.x } + m.obstacles.map { it.x } + 0.0
        val ys = m.objects.map { it.y } + m.path.map { it.y } + m.obstacles.map { it.y } + 0.0
        val minX = xs.min() - 60; val maxX = xs.max() + 60
        val minY = ys.min() - 60; val maxY = ys.max() + 60
        scale = min(height / (maxX - minX), width / (maxY - minY)).toFloat()
        cx = width / 2f + ((maxY + minY) / 2 * scale).toFloat()
        cy = height / 2f + ((maxX + minX) / 2 * scale).toFloat()
        // griglia 50 cm
        var g = (minX / 50).toInt() * 50.0
        while (g <= maxX) { c.drawLine(0f, sy(g), width.toFloat(), sy(g), grid); g += 50 }
        g = (minY / 50).toInt() * 50.0
        while (g <= maxY) { c.drawLine(sx(g), 0f, sx(g), height.toFloat(), grid); g += 50 }
        // percorso e punti di osservazione
        for (i in 1 until m.path.size) c.drawLine(sx(m.path[i - 1].y), sy(m.path[i - 1].x), sx(m.path[i].y), sy(m.path[i].x), pathP)
        m.stations.forEach { c.drawCircle(sx(it.y), sy(it.x), 12f, station) }
        m.obstacles.forEach { c.drawCircle(sx(it.y), sy(it.x), 9f, obstacle) }
        c.drawText("partenza", sx(0.0) + 14, sy(0.0) + 10, label.apply { color = Color.parseColor("#5FF5E0") })
        // oggetti
        for (o in m.objects) {
            dot.color = colorOf(o.type)
            val r = max(10f, min(22f, 8f + o.seen * 3f))
            c.drawCircle(sx(o.y), sy(o.x), r, dot)
            label.color = Color.WHITE
            c.drawText(o.name, sx(o.y) + r + 4, sy(o.x) + 9, label)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP) {
            val m = map ?: return true
            m.objects.minByOrNull { hypot((sx(it.y) - e.x).toDouble(), (sy(it.x) - e.y).toDouble()) }
                ?.takeIf { hypot((sx(it.y) - e.x).toDouble(), (sy(it.x) - e.y).toDouble()) < 80 }
                ?.let(onTap)
        }
        return true
    }
}
