package com.andoso.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/** Botão redondo com um ícone desenhado em linha (sem imagens). */
class IconButton(ctx: Context, private val kind: Int) : View(ctx) {
    companion object { const val CLOUD = 0; const val PIN = 1; const val DOTS = 2; const val FLIP = 3 }

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x8C0A0E1E.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0x33FFFFFF; strokeWidth = resources.displayMetrics.density }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.WHITE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.8f * resources.displayMetrics.density
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    init { isClickable = true; isFocusable = true }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val cx = w / 2; val cy = h / 2; val r = minOf(w, h) / 2 - 1
        c.drawCircle(cx, cy, r, bg); c.drawCircle(cx, cy, r, ring)
        val u = r / 10f   // unidade do desenho
        when (kind) {
            CLOUD -> {
                val p = Path()
                p.moveTo(cx - 5.5f * u, cy + 3f * u)
                p.arcTo(RectF(cx - 7.5f * u, cy - 1f * u, cx - 3f * u, cy + 3f * u), 90f, 180f)
                p.arcTo(RectF(cx - 4.5f * u, cy - 5f * u, cx + 2f * u, cy + 1.5f * u), 190f, 160f)
                p.arcTo(RectF(cx + 0f * u, cy - 2f * u, cx + 7f * u, cy + 3f * u), 250f, 200f)
                p.close()
                c.drawPath(p, line)
            }
            PIN -> {
                val p = Path()
                p.moveTo(cx, cy + 6.5f * u)
                p.cubicTo(cx - 6f * u, cy + 0.5f * u, cx - 5.5f * u, cy - 6.5f * u, cx, cy - 6.5f * u)
                p.cubicTo(cx + 5.5f * u, cy - 6.5f * u, cx + 6f * u, cy + 0.5f * u, cx, cy + 6.5f * u)
                c.drawPath(p, line)
                c.drawCircle(cx, cy - 2f * u, 1.8f * u, line)
            }
            DOTS -> for (i in -1..1) c.drawCircle(cx + i * 4.2f * u, cy, 1.3f * u, fill)
            FLIP -> {
                val o = RectF(cx - 5.5f * u, cy - 5.5f * u, cx + 5.5f * u, cy + 5.5f * u)
                c.drawArc(o, 200f, 140f, false, line)
                c.drawArc(o, 20f, 140f, false, line)
                // setas nas pontas
                val a = Path()
                a.moveTo(cx + 5.3f * u, cy - 4.2f * u); a.lineTo(cx + 5.2f * u, cy - 1.2f * u); a.lineTo(cx + 2.3f * u, cy - 1.8f * u)
                a.moveTo(cx - 5.3f * u, cy + 4.2f * u); a.lineTo(cx - 5.2f * u, cy + 1.2f * u); a.lineTo(cx - 2.3f * u, cy + 1.8f * u)
                c.drawPath(a, line)
            }
        }
        if (isPressed) c.drawCircle(cx, cy, r, Paint().apply { color = 0x33FFFFFF })
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
}
