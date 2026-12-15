package com.andoso.camera

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Empilhamento do céu: cada foto tem as estrelas alinhadas à primeira (compensa a rotação da Terra),
 * o chão fica parado, pixels quentes somem, o dark frame é subtraído e riscos de satélite/avião
 * são rejeitados (comparando com a média até ali).
 */
class AstroStacker(
    private val exifOrientation: Int,
    private val horizon: Float,
    private val dark: DarkFrame?,
    private val sample: Int
) {
    var w = 0; private set
    var h = 0; private set
    var added = 0; private set
    var rejected = 0; private set
    var lastInfo = ""; private set

    private var acc: IntArray? = null     // soma por canal
    private var cnt: ShortArray? = null   // quantos quadros contribuíram em cada pixel (até 600)
    private var px: IntArray? = null
    private var sky: SkyRegion? = null
    private var ref: List<Star>? = null

    private fun init(pw: Int, ph: Int) {
        w = pw; h = ph
        acc = IntArray(w * h * 3); cnt = ShortArray(w * h)
        sky = SkyRegion(w, h, exifOrientation, horizon)
    }

    /** Foto JPEG (modo normal, uma foto por vez). */
    fun add(jpeg: ByteArray): Boolean {
        if (added >= MAX_FRAMES) return false
        val bmp = ImageOps.decode(jpeg, sample) ?: run { rejected++; return false }
        val bw = bmp.width; val bh = bmp.height
        val buf = px?.takeIf { it.size == bw * bh } ?: IntArray(bw * bh).also { px = it }
        bmp.getPixels(buf, 0, bw, 0, 0, bw, bh)
        bmp.recycle()
        return addPixels(buf, bw, bh)
    }

    /** Pixels já prontos (sub-pilha do fluxo contínuo). O vetor pode ser alterado aqui dentro. */
    fun addPixels(p: IntArray, pw: Int, ph: Int): Boolean {
        if (added >= MAX_FRAMES) return false
        val t0 = System.currentTimeMillis()
        if (acc == null) init(pw, ph)
        if (pw != w || ph != h) { rejected++; return false }
        if (dark != null && dark.w == w && dark.h == h) dark.subtract(p)
        val hot = ImageOps.fixHotPixels(p, w, h)
        val sk = sky!!
        val stars = StarDetect.detect(p, w, h, sk)

        val r = ref
        if (r == null) {
            // Primeiro quadro vira a referência. Sem estrelas, os outros são somados sem alinhar.
            ref = stars
            accumulate(p, null)
            added++
            lastInfo = "quadro base · ${stars.size} estrelas · $hot pixels quentes"
        } else {
            val t = if (stars.size >= 4 && r.size >= 4) StarAlign.estimate(r, stars) else null
            if (t == null && r.size >= 4) {
                rejected++
                lastInfo = "rejeitado (estrelas não bateram: ${stars.size})"
                AppLog.i("astro", lastInfo)
                return false
            }
            accumulate(p, t)
            added++
            lastInfo = if (t != null)
                "alinhado · ${t.inliers} estrelas · desloc. ${"%.1f".format(hypotF(t.tx, t.ty))} px · giro ${"%.2f".format(Math.toDegrees(t.theta))}°"
            else "sem estrelas suficientes, somado sem alinhar"
        }
        AppLog.i("astro", "quadro ${added + rejected}: $lastInfo · ${System.currentTimeMillis() - t0} ms")
        return true
    }

    private fun hypotF(a: Double, b: Double) = kotlin.math.hypot(a, b)

    private fun accumulate(p: IntArray, t: Rigid?) {
        val a = acc!!; val n = cnt!!; val sk = sky!!
        val reject = added >= 3
        val c = t?.c ?: 1.0; val s = t?.s ?: 0.0
        val tx = t?.tx ?: 0.0; val ty = t?.ty ?: 0.0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                var rr: Int; var gg: Int; var bb: Int
                if (t != null && sk.isSky(x, y)) {
                    // origem no quadro atual: p = Rᵀ(q − t)
                    val dx = x - tx; val dy = y - ty
                    val sx = c * dx + s * dy
                    val sy = -s * dx + c * dy
                    if (sx < 0 || sy < 0 || sx >= w - 1 || sy >= h - 1) continue
                    val x0 = sx.toInt(); val y0 = sy.toInt()
                    val fx = sx - x0; val fy = sy - y0
                    val j = y0 * w + x0
                    val p00 = p[j]; val p10 = p[j + 1]; val p01 = p[j + w]; val p11 = p[j + w + 1]
                    val w00 = (1 - fx) * (1 - fy); val w10 = fx * (1 - fy); val w01 = (1 - fx) * fy; val w11 = fx * fy
                    rr = (ImageOps.r(p00) * w00 + ImageOps.r(p10) * w10 + ImageOps.r(p01) * w01 + ImageOps.r(p11) * w11).roundToInt()
                    gg = (ImageOps.g(p00) * w00 + ImageOps.g(p10) * w10 + ImageOps.g(p01) * w01 + ImageOps.g(p11) * w11).roundToInt()
                    bb = (ImageOps.b(p00) * w00 + ImageOps.b(p10) * w10 + ImageOps.b(p01) * w01 + ImageOps.b(p11) * w11).roundToInt()
                } else {
                    val v = p[i]
                    rr = ImageOps.r(v); gg = ImageOps.g(v); bb = ImageOps.b(v)
                }
                val k = i * 3
                val cn = n[i].toInt()
                if (reject && cn >= 2) {
                    // rejeição de satélite/avião: muito mais claro que a média até agora
                    val mr = a[k] / cn; val mg = a[k + 1] / cn; val mb = a[k + 2] / cn
                    val ml = (mr * 77 + mg * 150 + mb * 29) shr 8
                    val l = (rr * 77 + gg * 150 + bb * 29) shr 8
                    if (l - ml > 50) { rr = mr; gg = mg; bb = mb }
                }
                a[k] += rr
                a[k + 1] += gg
                a[k + 2] += bb
                n[i] = (cn + 1).toShort()
            }
        }
    }

    /** Miniatura do empilhamento até agora (para acompanhar ao vivo). */
    fun preview(maxSide: Int = 480): Bitmap? {
        val a = acc ?: return null
        val n = cnt ?: return null
        val step = max(1, max(w, h) / maxSide)
        val sw = w / step; val sh = h / step
        val out = IntArray(sw * sh)
        var lo = 255; var hi = 0
        for (y in 0 until sh) for (x in 0 until sw) {
            val i = (y * step) * w + x * step
            val cn = n[i].toInt()
            if (cn == 0) continue
            val k = i * 3
            val c = ImageOps.rgb(a[k] / cn, a[k + 1] / cn, a[k + 2] / cn)
            out[y * sw + x] = c
            val l = ImageOps.luma(c); if (l < lo) lo = l; if (l > hi) hi = l
        }
        // realce simples só para enxergar na tela
        val range = max(20, hi - lo)
        for (k in out.indices) {
            val c = out[k]
            fun s(v: Int) = ((v - lo) * 255 / range)
            out[k] = ImageOps.rgb(s(ImageOps.r(c)), s(ImageOps.g(c)), s(ImageOps.b(c)))
        }
        return Bitmap.createBitmap(out, sw, sh, Bitmap.Config.ARGB_8888)
    }

    /** Resultado final: média, remoção do brilho da poluição luminosa e realce. */
    fun result(lightPollution: Boolean, stretch: Boolean): Bitmap? {
        val a = acc ?: return null
        val n = cnt!!
        val out = px?.takeIf { it.size == w * h } ?: IntArray(w * h)
        for (i in 0 until w * h) {
            val cn = n[i].toInt()
            if (cn == 0) { out[i] = 0xFF000000.toInt(); continue }
            val k = i * 3
            out[i] = ImageOps.rgb(a[k] / cn, a[k + 1] / cn, a[k + 2] / cn)
        }
        acc = null; cnt = null
        if (lightPollution) Finishing.removeGradient(out, w, h, sky!!)
        if (stretch) Finishing.stretch(out, w, h, sky!!)
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    companion object { const val MAX_FRAMES = 600 }
}

/** Rastro de estrelas: guarda o pixel mais claro de cada foto (modo "clarear"). */
class TrailStacker(private val dark: DarkFrame?, private val sample: Int) {
    var w = 0; private set
    var h = 0; private set
    var added = 0; private set
    private var out: IntArray? = null
    private var px: IntArray? = null

    fun add(jpeg: ByteArray): Boolean {
        val bmp = ImageOps.decode(jpeg, sample) ?: return false
        val bw = bmp.width; val bh = bmp.height
        val buf = px?.takeIf { it.size == bw * bh } ?: IntArray(bw * bh).also { px = it }
        bmp.getPixels(buf, 0, bw, 0, 0, bw, bh); bmp.recycle()
        return addPixels(buf, bw, bh)
    }

    fun addPixels(p: IntArray, pw: Int, ph: Int): Boolean {
        if (out == null) { w = pw; h = ph; out = IntArray(w * h) }
        if (pw != w || ph != h) return false
        if (dark != null && dark.w == w && dark.h == h) dark.subtract(p)
        ImageOps.fixHotPixels(p, w, h)
        val o = out!!
        for (i in o.indices) {
            val c = p[i]; val m = o[i]
            o[i] = ImageOps.rgb(
                max(ImageOps.r(c), ImageOps.r(m)),
                max(ImageOps.g(c), ImageOps.g(m)),
                max(ImageOps.b(c), ImageOps.b(m))
            )
        }
        added++
        return true
    }

    fun preview(maxSide: Int = 480): Bitmap? {
        val o = out ?: return null
        val full = Bitmap.createBitmap(o, w, h, Bitmap.Config.ARGB_8888)
        val sc = maxSide.toFloat() / max(w, h)
        val small = Bitmap.createScaledBitmap(full, (w * sc).toInt().coerceAtLeast(1), (h * sc).toInt().coerceAtLeast(1), true)
        full.recycle()
        return small
    }

    fun result(): Bitmap? {
        val o = out ?: return null
        return Bitmap.createBitmap(o, w, h, Bitmap.Config.ARGB_8888)
    }
}

/** Acabamento: tira o brilho laranja/cinza da cidade e realça as estrelas. */
object Finishing {

    fun removeGradient(px: IntArray, w: Int, h: Int, sky: SkyRegion) {
        val gx = 24
        val gy = max(8, gx * h / w)
        val cw = w.toFloat() / gx
        val ch = h.toFloat() / gy
        val bg = Array(3) { FloatArray(gx * gy) }
        val hist = Array(3) { IntArray(256) }
        for (cy in 0 until gy) for (cx in 0 until gx) {
            hist.forEach { it.fill(0) }
            var total = 0
            val x0 = (cx * cw).toInt(); val x1 = ((cx + 1) * cw).toInt().coerceAtMost(w)
            val y0 = (cy * ch).toInt(); val y1 = ((cy + 1) * ch).toInt().coerceAtMost(h)
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    if (sky.isSky(x, y)) {
                        val c = px[y * w + x]
                        hist[0][ImageOps.r(c)]++; hist[1][ImageOps.g(c)]++; hist[2][ImageOps.b(c)]++
                        total++
                    }
                    x += 3
                }
                y += 3
            }
            for (ch3 in 0..2) {
                // fundo = mediana (as estrelas são poucas e não puxam a mediana)
                bg[ch3][cy * gx + cx] = if (total < 20) -1f else percentile(hist[ch3], total, 0.5f)
            }
        }
        // células sem céu herdam a média das outras
        for (ch3 in 0..2) {
            val valid = bg[ch3].filter { it >= 0 }
            val avg = if (valid.isEmpty()) 0f else valid.average().toFloat()
            for (i in bg[ch3].indices) if (bg[ch3][i] < 0) bg[ch3][i] = avg
        }
        val pedestal = floatArrayOf(10f, 10f, 12f)
        for (y in 0 until h) {
            val fy = ((y / ch) - 0.5f).coerceIn(0f, gy - 1f)
            val iy = floor(fy).toInt().coerceAtMost(gy - 2).coerceAtLeast(0)
            val ty = fy - iy
            for (x in 0 until w) {
                if (!sky.isSky(x, y)) continue
                val fx = ((x / cw) - 0.5f).coerceIn(0f, gx - 1f)
                val ix = floor(fx).toInt().coerceAtMost(gx - 2).coerceAtLeast(0)
                val tx = fx - ix
                val i = y * w + x
                val c = px[i]
                val v = intArrayOf(ImageOps.r(c), ImageOps.g(c), ImageOps.b(c))
                for (k in 0..2) {
                    val g = bg[k]
                    val b00 = g[iy * gx + ix]; val b10 = g[iy * gx + ix + 1]
                    val b01 = g[(iy + 1) * gx + ix]; val b11 = g[(iy + 1) * gx + ix + 1]
                    val b = b00 * (1 - tx) * (1 - ty) + b10 * tx * (1 - ty) + b01 * (1 - tx) * ty + b11 * tx * ty
                    v[k] = (v[k] - b + pedestal[k]).roundToInt()
                }
                px[i] = ImageOps.rgb(v[0], v[1], v[2])
            }
        }
    }

    /** Níveis automáticos + curva suave: céu escuro, estrelas e Via Láctea aparecendo. */
    fun stretch(px: IntArray, w: Int, h: Int, sky: SkyRegion) {
        val hist = Array(3) { IntArray(256) }
        var total = 0
        var i = 0
        while (i < px.size) {
            val x = i % w; val y = i / w
            if (sky.isSky(x, y)) {
                val c = px[i]
                hist[0][ImageOps.r(c)]++; hist[1][ImageOps.g(c)]++; hist[2][ImageOps.b(c)]++
                total++
            }
            i += 5
        }
        if (total < 100) return
        val luts = Array(3) { ch ->
            val black = percentile(hist[ch], total, 0.02f)
            val white = max(black + 30f, percentile(hist[ch], total, 0.9995f))
            IntArray(256) { v ->
                val t = ((v - black) / (white - black)).coerceIn(0f, 1f)
                // curva que levanta os tons médios sem estourar o céu
                val curved = t.toDouble().pow(0.75)
                (curved * 255).roundToInt().coerceIn(0, 255)
            }
        }
        for (k in px.indices) {
            val x = k % w; val y = k / w
            if (!sky.isSky(x, y)) continue
            val c = px[k]
            px[k] = ImageOps.rgb(luts[0][ImageOps.r(c)], luts[1][ImageOps.g(c)], luts[2][ImageOps.b(c)])
        }
    }

    fun percentile(hist: IntArray, total: Int, p: Float): Float {
        val target = (total * p).toInt()
        var acc = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= target) return v.toFloat()
        }
        return 255f
    }

    /** Miniatura para mostrar o empilhamento ao vivo. */
    fun thumb(bmp: Bitmap, maxSide: Int = 480): Bitmap {
        val sc = maxSide.toFloat() / max(bmp.width, bmp.height)
        return Bitmap.createScaledBitmap(bmp, (bmp.width * sc).toInt().coerceAtLeast(1),
            (bmp.height * sc).toInt().coerceAtLeast(1), true)
    }

    @Suppress("unused")
    private fun absF(v: Float) = abs(v)
}
