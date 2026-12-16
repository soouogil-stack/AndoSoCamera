package com.andoso.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.max

/** Desenha por cima do visor: grade, histograma, zebra/peaking, horizonte do astro, nível e foco. */
class OverlayView(ctx: Context) : View(ctx) {
    var grid = true
    var histogram: IntArray? = null
    var mask: Bitmap? = null
    var horizon = 1f            // fração da cena (de cima) que é céu; <1 desenha a linha
    var showHorizon = false
    var levelDeg: Float? = null // inclinação (graus) para o nível da Paisagem
    var levelRoll = 0f          // ângulo do horizonte na tela (já conta o celular deitado)
    var deviceOrientation = 0
    private var focusX = -1f
    private var focusY = -1f
    private var focusAt = 0L

    private val gridPaint = Paint().apply { color = Color.argb(90, 255, 255, 255); strokeWidth = 1.5f }
    private val histBg = Paint().apply { color = Color.argb(110, 0, 0, 0) }
    private val histPaint = Paint().apply { color = Color.argb(220, 255, 255, 255) }
    private val maskPaint = Paint().apply { isFilterBitmap = false }
    private val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 224, 163, 58); strokeWidth = 4f
    }
    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 4f }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.argb(230, 224, 163, 58)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 30f; setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }

    fun showFocus(x: Float, y: Float) {
        focusX = x; focusY = y; focusAt = SystemClock.uptimeMillis(); invalidate()
        postDelayed({ invalidate() }, 1300)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        mask?.let { m -> c.drawBitmap(m, Rect(0, 0, m.width, m.height), RectF(0f, 0f, w, h), maskPaint) }
        if (grid) {
            c.drawLine(w / 3, 0f, w / 3, h, gridPaint); c.drawLine(2 * w / 3, 0f, 2 * w / 3, h, gridPaint)
            c.drawLine(0f, h / 3, w, h / 3, gridPaint); c.drawLine(0f, 2 * h / 3, w, 2 * h / 3, gridPaint)
        }
        if (showHorizon && horizon < 0.999f) {
            // a linha acompanha como o celular está segurado
            when (deviceOrientation) {
                90 -> { val x = w * (1 - horizon); c.drawLine(x, 0f, x, h, horizonPaint) }
                270 -> { val x = w * horizon; c.drawLine(x, 0f, x, h, horizonPaint) }
                180 -> { val y = h * (1 - horizon); c.drawLine(0f, y, w, y, horizonPaint) }
                else -> { val y = h * horizon; c.drawLine(0f, y, w, y, horizonPaint) }
            }
            c.drawText("céu ↑  chão ↓", 24f, if (deviceOrientation == 0) h * horizon - 12f else 60f, textPaint)
        }
        levelDeg?.let { deg ->
            val ok = abs(deg) < 1f
            levelPaint.color = if (ok) Color.argb(230, 90, 220, 120) else Color.argb(200, 255, 255, 255)
            c.save()
            c.rotate(levelRoll, w / 2, h / 2)
            c.drawLine(w * 0.3f, h / 2, w * 0.45f, h / 2, levelPaint)
            c.drawLine(w * 0.55f, h / 2, w * 0.7f, h / 2, levelPaint)
            c.restore()
            if (!ok) {
                // marca fixa do meio, alinhada à borda do celular (de pé ou deitado)
                levelPaint.color = Color.argb(150, 255, 255, 255)
                c.save(); c.rotate(-deviceOrientation.toFloat(), w / 2, h / 2)
                c.drawLine(w / 2 - w * 0.03f, h / 2, w / 2 + w * 0.03f, h / 2, levelPaint)
                c.restore()
            }
        }
        histogram?.let { hist ->
            val bw = 260f; val bh = 120f; val x0 = 20f; val y0 = 20f
            c.drawRect(x0, y0, x0 + bw, y0 + bh, histBg)
            var mx = 1
            for (v in hist) if (v > mx) mx = v
            val step = bw / hist.size
            for (i in hist.indices) {
                val hh = hist[i].toFloat() / mx * (bh - 8)
                c.drawRect(x0 + i * step, y0 + bh - hh, x0 + (i + 1) * step, y0 + bh, histPaint)
            }
        }
        if (focusX >= 0 && SystemClock.uptimeMillis() - focusAt < 1200) {
            c.drawCircle(focusX, focusY, 70f, focusPaint)
        }
    }

    companion object {
        /** Analisa uma miniatura do visor: histograma, zebra (estourado) e peaking (bordas em foco). */
        fun analyze(bmp: Bitmap, zebra: Boolean, peaking: Boolean, wantHist: Boolean, out: Bitmap?): Pair<IntArray?, Bitmap?> {
            val w = bmp.width; val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            val l = IntArray(px.size) { ImageOps.luma(px[it]) }
            val hist = if (wantHist) IntArray(64).also { hh -> for (v in l) hh[v shr 2]++ } else null
            if (!zebra && !peaking) return Pair(hist, null)
            val m = if (out != null && out.width == w && out.height == h) out
                    else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val mp = IntArray(w * h)
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                if (zebra && l[i] >= 248 && ((x + y) % 6) < 3) { mp[i] = Color.argb(170, 255, 60, 60); continue }
                if (peaking) {
                    val g = abs(l[i + 1] - l[i - 1]) + abs(l[i + w] - l[i - w])
                    if (g > 70) mp[i] = Color.argb(220, 80, 255, 120)
                }
            }
            m.setPixels(mp, 0, w, 0, 0, w, h)
            return Pair(hist, m)
        }

        @Suppress("unused")
        private fun clampF(v: Float) = max(0f, v)
    }
}
