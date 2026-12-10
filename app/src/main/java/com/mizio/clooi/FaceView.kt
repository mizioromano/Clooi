package com.mizio.clooi

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/** Le espressioni che la faccia sa fare (i nomi sono quelli che usa l'IA). */
enum class Expression(val key: String) {
    NEUTRAL("neutro"), HAPPY("felice"), SAD("triste"), SURPRISED("sorpreso"),
    ANGRY("arrabbiato"), SLEEPY("assonnato"), THINKING("pensieroso"),
    LOVE("innamorato"), CONFUSED("confuso"), LISTENING("ascolto");

    companion object {
        fun from(s: String?): Expression? {
            if (s.isNullOrBlank()) return null
            val k = s.trim().lowercase()
            return entries.firstOrNull { it.key == k || it.name.lowercase() == k }
        }
        val keys: List<String> get() = entries.filter { it != LISTENING }.map { it.key }
    }
}

/** Due occhi luminosi su sfondo nero, con battito di ciglia, sguardo che si sposta ed espressioni. */
class FaceView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    var expression = Expression.NEUTRAL
        set(v) { field = v; invalidate() }

    /** Mentre parla gli occhi "rimbalzano" un po'. */
    var talking = false
        set(v) { field = v; invalidate() }

    private val eye = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#5FF5E0") }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5FF5E0"); alpha = 60
        maskFilter = android.graphics.BlurMaskFilter(40f, android.graphics.BlurMaskFilter.Blur.NORMAL)
    }
    private val black = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val heart = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF5C8A") }

    private var blink = 0f            // 0 aperto, 1 chiuso
    private var lookX = 0f            // -1..1
    private var lookY = 0f
    private var targetX = 0f
    private var targetY = 0f
    private var phase = 0f

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null) // per l'alone sfumato
        scheduleBlink()
        scheduleLook()
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000; repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                phase += 0.12f
                lookX += (targetX - lookX) * 0.15f
                lookY += (targetY - lookY) * 0.15f
                invalidate()
            }
            start()
        }
    }

    /** Compleanno "gg/mm" per la festa (impostato dall'app). */
    var birthday = ""

    private enum class Deco { NONE, CHRISTMAS, NEW_YEAR, HALLOWEEN, BIRTHDAY }
    private fun decoNow(): Deco {
        val c = java.util.Calendar.getInstance()
        val d = c.get(java.util.Calendar.DAY_OF_MONTH); val m = c.get(java.util.Calendar.MONTH) + 1
        if (birthday.isNotBlank() && birthday.split('/').let { it.size == 2 && it[0].trim().toIntOrNull() == d && it[1].trim().toIntOrNull() == m }) return Deco.BIRTHDAY
        return when {
            (m == 12 && d == 31) || (m == 1 && d == 1) -> Deco.NEW_YEAR
            (m == 12 && d >= 1) || (m == 1 && d <= 6) -> Deco.CHRISTMAS
            m == 10 && d >= 29 || (m == 11 && d == 1) -> Deco.HALLOWEEN
            else -> Deco.NONE
        }
    }
    private val decoPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val flakes = List(40) { floatArrayOf(Random.nextFloat(), Random.nextFloat(), 0.5f + Random.nextFloat()) }

    private fun drawDeco(c: Canvas, leftEye: RectF, size: Float) {
        val deco = decoNow()
        val w = width.toFloat(); val h = height.toFloat()
        when (deco) {
            Deco.CHRISTMAS -> {
                // neve che scende
                decoPaint.color = Color.WHITE; decoPaint.alpha = 170
                for (f in flakes) {
                    val y = ((f[1] + phase * 0.004f * f[2]) % 1f) * h
                    c.drawCircle(f[0] * w, y, 3f + f[2] * 3f, decoPaint)
                }
                decoPaint.alpha = 255
                // cappello di Babbo Natale sull'occhio sinistro
                val bx = leftEye.centerX(); val by = leftEye.top - size * 0.02f; val hw = size * 0.17f
                val p = Path(); p.moveTo(bx - hw, by); p.lineTo(bx + hw, by); p.lineTo(bx + hw * 1.6f, by - size * 0.22f); p.close()
                decoPaint.color = Color.parseColor("#E53935"); c.drawPath(p, decoPaint)
                decoPaint.color = Color.WHITE
                c.drawRoundRect(RectF(bx - hw * 1.15f, by - size * 0.035f, bx + hw * 1.15f, by + size * 0.03f), 20f, 20f, decoPaint)
                c.drawCircle(bx + hw * 1.6f, by - size * 0.22f, size * 0.035f, decoPaint)
            }
            Deco.NEW_YEAR, Deco.BIRTHDAY -> {
                val colors = intArrayOf(Color.parseColor("#FF5C8A"), Color.parseColor("#FFD54F"), Color.parseColor("#6EC6FF"), Color.parseColor("#B388FF"))
                for ((i, f) in flakes.withIndex()) {
                    decoPaint.color = colors[i % colors.size]
                    val y = ((f[1] + phase * 0.006f * f[2]) % 1f) * h
                    c.drawRect(f[0] * w, y, f[0] * w + 10f, y + 16f, decoPaint)
                }
                if (deco == Deco.BIRTHDAY) {
                    val bx = leftEye.centerX(); val by = leftEye.top - size * 0.02f; val hw = size * 0.12f
                    val p = Path(); p.moveTo(bx - hw, by); p.lineTo(bx + hw, by); p.lineTo(bx, by - size * 0.25f); p.close()
                    decoPaint.color = Color.parseColor("#B388FF"); c.drawPath(p, decoPaint)
                    decoPaint.color = Color.parseColor("#FFD54F"); c.drawCircle(bx, by - size * 0.25f, size * 0.03f, decoPaint)
                }
            }
            else -> {}
        }
    }

    private var pulseAmt = 0f

    /** Piccolo "salto" degli occhi (sul battito della musica). */
    fun pulse(strength: Float = 1f) {
        ValueAnimator.ofFloat(0.18f * strength, 0f).apply {
            duration = 220
            addUpdateListener { pulseAmt = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    fun lookAt(x: Float, y: Float) { targetX = x.coerceIn(-1f, 1f); targetY = y.coerceIn(-1f, 1f) }

    private fun scheduleBlink() {
        postDelayed({
            ValueAnimator.ofFloat(0f, 1f, 0f).apply {
                duration = 180
                addUpdateListener { blink = it.animatedValue as Float }
                start()
            }
            scheduleBlink()
        }, Random.nextLong(2200, 6000))
    }

    private fun scheduleLook() {
        postDelayed({
            if (expression != Expression.THINKING) {
                if (Random.nextFloat() < 0.6f) lookAt(Random.nextFloat() * 1.4f - 0.7f, Random.nextFloat() * 0.8f - 0.4f)
                else lookAt(0f, 0f)
            }
            scheduleLook()
        }, Random.nextLong(1500, 4500))
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        val w = width.toFloat()
        val h = height.toFloat()
        val size = min(w, h)
        var ew = size * 0.22f * (1f + pulseAmt)
        var eh = size * 0.30f * (1f + pulseAmt)
        if (expression == Expression.SURPRISED) { ew *= 1.15f; eh *= 1.15f }
        if (expression == Expression.LISTENING) { eh *= 1.08f }
        val gap = size * 0.14f
        val bounce = if (talking) sin(phase * 2.2f) * size * 0.012f else 0f
        val cx = w / 2 + lookX * size * 0.08f
        val cy = h * 0.45f + lookY * size * 0.06f + bounce
        var tx = lookX
        var ty = lookY
        if (expression == Expression.THINKING) { tx = 0.6f; ty = -0.5f }

        // Halloween: occhi color zucca
        eye.color = if (decoNow() == Deco.HALLOWEEN) Color.parseColor("#FF9800") else Color.parseColor("#5FF5E0")
        glow.color = eye.color; glow.alpha = 60
        var leftRect: RectF? = null
        for (side in listOf(-1, 1)) {
            val ex = cx + side * (gap / 2 + ew / 2) + tx * size * 0.02f
            val ey = cy + ty * size * 0.02f
            var hEye = eh
            if (expression == Expression.CONFUSED && side == 1) hEye *= 0.55f
            if (expression == Expression.THINKING && side == -1) hEye *= 0.8f
            val closed = blink.coerceIn(0f, 1f)
            hEye *= (1f - 0.92f * closed)
            val r = RectF(ex - ew / 2, ey - hEye / 2, ex + ew / 2, ey + hEye / 2)
            if (side == -1) leftRect = RectF(ex - ew / 2, ey - eh / 2, ex + ew / 2, ey + eh / 2)
            val radius = min(ew, hEye) * 0.35f

            if (expression == Expression.LOVE) {
                drawHeart(c, ex, ey, ew * 1.1f)
                continue
            }
            c.drawRoundRect(r, radius, radius, glow)
            c.drawRoundRect(r, radius, radius, eye)

            when (expression) {
                Expression.HAPPY -> {
                    // occhi a "mezzaluna": copro la parte bassa
                    c.drawOval(RectF(r.left - ew * 0.2f, r.centerY() + hEye * 0.05f, r.right + ew * 0.2f, r.bottom + hEye * 0.9f), black)
                }
                Expression.SAD -> {
                    // palpebra inclinata verso l'esterno
                    val p = Path()
                    val inner = if (side == -1) r.right else r.left
                    val outer = if (side == -1) r.left else r.right
                    p.moveTo(inner, r.top - 2); p.lineTo(outer, r.top - 2); p.lineTo(outer, r.top + hEye * 0.45f); p.close()
                    c.drawPath(p, black)
                }
                Expression.ANGRY -> {
                    val p = Path()
                    val inner = if (side == -1) r.right else r.left
                    val outer = if (side == -1) r.left else r.right
                    p.moveTo(inner, r.top - 2); p.lineTo(outer, r.top - 2); p.lineTo(inner, r.top + hEye * 0.5f); p.close()
                    c.drawPath(p, black)
                }
                Expression.SLEEPY -> c.drawRect(r.left - 2, r.top - 2, r.right + 2, r.top + hEye * 0.55f, black)
                else -> {}
            }
        }
        leftRect?.let { drawDeco(c, it, size) }
    }

    private fun drawHeart(c: Canvas, x: Float, y: Float, s: Float) {
        val beat = 1f + sin(phase) * 0.05f
        val k = s * beat
        val p = Path()
        p.moveTo(x, y + k * 0.35f)
        p.cubicTo(x - k * 0.9f, y - k * 0.2f, x - k * 0.35f, y - k * 0.75f, x, y - k * 0.3f)
        p.cubicTo(x + k * 0.35f, y - k * 0.75f, x + k * 0.9f, y - k * 0.2f, x, y + k * 0.35f)
        c.drawPath(p, heart)
    }
}
