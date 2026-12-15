package com.andoso.camera

import android.media.Image
import kotlin.math.roundToInt

/**
 * Soma quadros YUV do fluxo contínuo do sensor (1/3 s cada) numa "sub-exposição" de alguns segundos.
 * Em ~3 s as estrelas andam menos de 1 pixel, então não precisa alinhar dentro da sub-pilha.
 */
class YuvAccumulator(private val sample: Int) {
    var w = 0; private set
    var h = 0; private set
    var count = 0; private set
    private var ySum: IntArray? = null
    private var uSum: IntArray? = null
    private var vSum: IntArray? = null
    private var row = ByteArray(0)

    fun add(img: Image) {
        val iw = img.width; val ih = img.height
        if (ySum == null) {
            w = iw; h = ih
            ySum = IntArray(w * h); uSum = IntArray((w / 2) * (h / 2)); vSum = IntArray((w / 2) * (h / 2))
        }
        if (iw != w || ih != h) return
        addPlane(img.planes[0], ySum!!, w, h)
        addPlane(img.planes[1], uSum!!, w / 2, h / 2)
        addPlane(img.planes[2], vSum!!, w / 2, h / 2)
        count++
    }

    private fun addPlane(p: Image.Plane, sum: IntArray, pw: Int, ph: Int) {
        val buf = p.buffer
        val rs = p.rowStride
        val ps = p.pixelStride
        if (row.size < rs) row = ByteArray(rs)
        val need = (pw - 1) * ps + 1
        for (y in 0 until ph) {
            val start = y * rs
            if (start >= buf.limit()) break
            buf.position(start)
            val len = minOf(rs, buf.limit() - start)
            buf.get(row, 0, len)
            val base = y * pw
            if (ps == 1 && len >= pw) {
                for (x in 0 until pw) sum[base + x] += row[x].toInt() and 0xFF
            } else {
                val n = if (len >= need) pw else (len - 1) / ps + 1
                for (x in 0 until n) sum[base + x] += row[x * ps].toInt() and 0xFF
            }
        }
    }

    /** Converte a média em RGB (com [sample] = 2, já reduz para metade). Devolve (pixels, largura, altura). */
    fun toRgb(): Triple<IntArray, Int, Int> {
        val ys = ySum!!; val us = uSum!!; val vs = vSum!!
        val n = count.coerceAtLeast(1).toFloat()
        val ow = w / sample; val oh = h / sample
        val out = IntArray(ow * oh)
        val cw = w / 2
        for (oy in 0 until oh) {
            for (ox in 0 until ow) {
                val yv: Float
                val cx: Int; val cy: Int
                if (sample == 1) {
                    yv = ys[oy * w + ox] / n
                    cx = ox / 2; cy = oy / 2
                } else {
                    val x = ox * 2; val y = oy * 2
                    yv = (ys[y * w + x] + ys[y * w + x + 1] + ys[(y + 1) * w + x] + ys[(y + 1) * w + x + 1]) / (4f * n)
                    cx = ox; cy = oy
                }
                val ci = (cy.coerceAtMost(h / 2 - 1)) * cw + cx.coerceAtMost(cw - 1)
                val u = us[ci] / n - 128f
                val v = vs[ci] / n - 128f
                val r = (yv + 1.402f * v).roundToInt()
                val g = (yv - 0.344136f * u - 0.714136f * v).roundToInt()
                val b = (yv + 1.772f * u).roundToInt()
                out[oy * ow + ox] = ImageOps.rgb(r, g, b)
            }
        }
        return Triple(out, ow, oh)
    }

    fun reset() {
        ySum?.fill(0); uSum?.fill(0); vSum?.fill(0)
        count = 0
    }
}
