package com.mizio.clooi

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/** Joystick virtuale: x e y da -1 a 1 (y = -1 in alto). Torna al centro quando lo lasci. */
class JoystickView(ctx: Context) : View(ctx) {

    var onMove: ((x: Float, y: Float) -> Unit)? = null

    private var kx = 0f
    private var ky = 0f
    private val base = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1A5FF5E0") }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#665FF5E0"); style = Paint.Style.STROKE; strokeWidth = 4f }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#5FF5E0") }
    private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#335FF5E0"); strokeWidth = 2f }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f * 0.9f
        c.drawCircle(cx, cy, r, base)
        c.drawCircle(cx, cy, r, ring)
        c.drawLine(cx - r, cy, cx + r, cy, cross)
        c.drawLine(cx, cy - r, cx, cy + r, cross)
        c.drawCircle(cx + kx * r * 0.75f, cy + ky * r * 0.75f, r * 0.25f, knob)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f * 0.75f
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                var x = (e.x - cx) / r
                var y = (e.y - cy) / r
                val d = hypot(x, y)
                if (d > 1f) { x /= d; y /= d }
                kx = x; ky = y
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { kx = 0f; ky = 0f }
        }
        onMove?.invoke(kx, ky)
        invalidate()
        return true
    }
}
