package com.andoso.camera

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Sub-pilha RAW: soma alguns segundos de quadros RAW do sensor (1/3 s cada) já juntando cada
 * bloco 2x2 da matriz de cores num pixel colorido (meia resolução, sem interpolação).
 * Em ~3 s as estrelas andam menos de 1 pixel, então não precisa alinhar aqui dentro.
 */
class RawSub(val w: Int, val h: Int) {
    val sum = IntArray(w * h * 3)
    var count = 0; private set
    private var row0 = ShortArray(0)
    private var row1 = ShortArray(0)

    /** [chanAt] = canal (0 R, 1 G, 2 B) de cada posição do bloco 2x2: (0,0) (1,0) (0,1) (1,1). */
    fun add(img: Image, chanAt: IntArray) {
        if (img.format != ImageFormat.RAW_SENSOR) return
        val iw = img.width; val ih = img.height
        if (iw / 2 != w || ih / 2 != h) return
        val p = img.planes[0]
        val sb = p.buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val rowShorts = p.rowStride / 2
        if (row0.size < iw) { row0 = ShortArray(iw); row1 = ShortArray(iw) }
        val c00 = chanAt[0]; val c10 = chanAt[1]; val c01 = chanAt[2]; val c11 = chanAt[3]
        for (by in 0 until h) {
            val y = by * 2
            sb.position(y * rowShorts); sb.get(row0, 0, iw)
            sb.position((y + 1) * rowShorts); sb.get(row1, 0, iw)
            val base = by * w * 3
            for (bx in 0 until w) {
                val x = bx * 2
                val o = base + bx * 3
                sum[o + c00] += row0[x].toInt() and 0xFFFF
                sum[o + c10] += row0[x + 1].toInt() and 0xFFFF
                sum[o + c01] += row1[x].toInt() and 0xFFFF
                sum[o + c11] += row1[x + 1].toInt() and 0xFFFF
            }
        }
        count++
    }

    fun reset() { sum.fill(0); count = 0 }
}

/**
 * Empilhamento do céu em RAW: dados puros do sensor, sem a redução de ruído do celular (que apaga
 * estrelas fracas) e com muito mais precisão que os 8 bits do JPEG/YUV. As sub-pilhas são alinhadas
 * pelas estrelas e somadas em ponto flutuante; a cor (balanço de branco + matriz da câmera) e o realce
 * só entram no fim. Resultado em meia resolução (~6 MP), salvo como JPG comum.
 */
class RawStacker(
    ch: CameraCharacteristics,
    result: TotalCaptureResult?,
    private val exifOrientation: Int,
    private val horizon: Float
) {
    var w = 0; private set
    var h = 0; private set
    var added = 0; private set
    var rejected = 0; private set
    var lastInfo = ""; private set

    /** Canal de cada posição do bloco 2x2. */
    val chanAt: IntArray = when (ch.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0) {
        1 -> intArrayOf(1, 0, 2, 1)   // GRBG
        2 -> intArrayOf(1, 2, 0, 1)   // GBRG
        3 -> intArrayOf(2, 1, 1, 0)   // BGGR
        else -> intArrayOf(0, 1, 1, 2) // RGGB
    }
    private val black = FloatArray(3)          // preto somado por canal num bloco (G tem 2 pixels)
    private val range: Float
    private val gains = FloatArray(3) { 1f }
    private val ccm = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    private var acc: FloatArray? = null
    private var cnt: ShortArray? = null
    private var lin: FloatArray? = null
    private var det: IntArray? = null
    private var sky: SkyRegion? = null
    private var ref: List<Star>? = null
    private var refTime = 0L
    /** Correção de vinheta do sensor (o RAW vem sem ela): ganhos por canal numa grade pequena. */
    private var shade: Array<FloatArray>? = null
    private var shadeW = 0; private var shadeH = 0

    init {
        val pat = ch.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val dyn = result?.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val pos = arrayOf(intArrayOf(0, 0), intArrayOf(1, 0), intArrayOf(0, 1), intArrayOf(1, 1))
        for (i in 0..3) {
            val b = dyn?.getOrNull(i) ?: pat?.getOffsetForIndex(pos[i][0], pos[i][1])?.toFloat() ?: 64f
            black[chanAt[i]] += b
        }
        val white = (result?.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: ch.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        range = max(1f, white - black[0])
        result?.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { g ->
            gains[0] = g.red; gains[1] = (g.greenEven + g.greenOdd) / 2f; gains[2] = g.blue
        }
        result?.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { m ->
            shadeW = m.columnCount; shadeH = m.rowCount
            // canais do mapa: 0 R, 1 G par, 2 G ímpar, 3 B
            shade = Array(3) { c ->
                FloatArray(shadeW * shadeH) { k ->
                    val col = k % shadeW; val row = k / shadeW
                    when (c) {
                        0 -> m.getGainFactor(0, col, row)
                        1 -> (m.getGainFactor(1, col, row) + m.getGainFactor(2, col, row)) / 2f
                        else -> m.getGainFactor(3, col, row)
                    }
                }
            }
        }
        result?.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { t ->
            for (r in 0..2) for (c in 0..2) ccm[r * 3 + c] = t.getElement(c, r).toFloat()
        }
        AppLog.i("raw", "CFA ${chanAt.joinToString()} · preto ${black.joinToString { "%.0f".format(it) }} · " +
            "faixa ${"%.0f".format(range)} · ganhos ${gains.joinToString { "%.2f".format(it) }} · " +
            (if (shade != null) "vinheta ${shadeW}x$shadeH" else "sem mapa de vinheta"))
    }

    /** Uma sub-pilha pronta: normaliza, tira pixels quentes, acha estrelas, alinha e soma. */
    fun add(sub: RawSub): Boolean {
        if (sub.count == 0) return false
        val t0 = System.currentTimeMillis()
        if (acc == null) {
            w = sub.w; h = sub.h
            acc = FloatArray(w * h * 3); cnt = ShortArray(w * h); lin = FloatArray(w * h * 3); det = IntArray(w * h)
            sky = SkyRegion(w, h, exifOrientation, horizon)
        }
        if (sub.w != w || sub.h != h) { rejected++; return false }
        val l = lin!!; val s = sub.sum; val n = sub.count.toFloat()
        // linear 0..1 (G tem dois pixels por bloco) com o balanço de branco
        for (c in 0..2) {
            val div = n * range * (if (c == 1) 2f else 1f)
            val bl = n * black[c]
            val g = gains[c]
            var i = c
            while (i < l.size) { l[i] = (s[i] - bl) / div * g; i += 3 }
        }
        applyShading(l)
        fixHot(l)
        val stars = detectStars(l)
        val r = ref
        if (r == null) {
            ref = stars
            refTime = System.currentTimeMillis()
            accumulate(l, null)
            added++
            lastInfo = "base · ${stars.size} estrelas"
        } else {
            val minutes = (System.currentTimeMillis() - refTime) / 60000.0
            val est = if (stars.size >= 4 && r.size >= 4) StarAlign.estimate(r, stars) else null
            val t = est?.takeIf { StarAlign.plausible(it, w, h, minutes) }
            accumulate(l, t)
            added++
            lastInfo = if (t != null) "alinhada · ${t.inliers} estrelas · giro ${"%.2f".format(Math.toDegrees(t.theta))}°"
                else if (est != null) "alinhamento estranho (nuvem?), somada sem alinhar"
                else "poucas estrelas, somada sem alinhar"
        }
        AppLog.i("raw", "sub ${added + rejected}: ${sub.count} quadros · $lastInfo · ${System.currentTimeMillis() - t0} ms")
        return true
    }

    private fun applyShading(l: FloatArray) {
        val sh = shade ?: return
        if (shadeW < 2 || shadeH < 2) return
        val fx = (shadeW - 1).toFloat() / max(1, w - 1); val fy = (shadeH - 1).toFloat() / max(1, h - 1)
        for (y in 0 until h) {
            val gy = y * fy; val iy = gy.toInt().coerceAtMost(shadeH - 2); val ty = gy - iy
            for (x in 0 until w) {
                val gx = x * fx; val ix = gx.toInt().coerceAtMost(shadeW - 2); val tx = gx - ix
                val k0 = iy * shadeW + ix; val k1 = k0 + shadeW
                val i = (y * w + x) * 3
                for (c in 0..2) {
                    val g = sh[c]
                    val v = (g[k0] * (1 - tx) + g[k0 + 1] * tx) * (1 - ty) + (g[k1] * (1 - tx) + g[k1 + 1] * tx) * ty
                    l[i + c] *= v
                }
            }
        }
    }

    /**
     * Pixel quente: um fotosito só (logo, um canal só) muito acima dos vizinhos, com os outros canais normais.
     * Estrela pequena acende os três canais juntos, então não é apagada.
     */
    private fun fixHot(l: FloatArray) {
        val ratio = FloatArray(3); val mean = FloatArray(3)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = (y * w + x) * 3
            var spikes = 0; var calm = 0
            for (c in 0..2) {
                val a = l[i - 3 + c]; val b = l[i + 3 + c]; val u = l[i - w * 3 + c]; val d = l[i + w * 3 + c]
                val mx = max(max(a, b), max(u, d))
                mean[c] = (a + b + u + d) / 4f
                ratio[c] = (l[i + c] - mx) / (abs(mx) + 0.004f)
                if (ratio[c] > 2f) spikes++ else if (ratio[c] < 0.5f) calm++
            }
            if (spikes == 1 && calm == 2) for (c in 0..2) if (ratio[c] > 2f) l[i + c] = mean[c]
        }
    }

    /** Estrelas numa versão 8 bits realçada (só para achar e alinhar). */
    private fun detectStars(l: FloatArray): List<Star> {
        val d = det!!
        val hist = IntArray(4096)
        var i = 0
        while (i < w * h) { val k = i * 3; hist[(lum(l, k) * 4095f).toInt().coerceIn(0, 4095)]++; i += 7 }
        val tot = (w * h + 6) / 7
        val p999 = max(1e-4f, Finishing.percentileOf(hist, tot, 0.999f) / 4095f)
        for (p in 0 until w * h) {
            val v = sqrt((lum(l, p * 3) / p999).coerceIn(0f, 4f) / 4f)
            val g = (v * 255f).toInt().coerceIn(0, 255)
            d[p] = ImageOps.rgb(g, g, g)
        }
        return StarDetect.detect(d, w, h, sky!!)
    }

    private fun lum(l: FloatArray, k: Int) = (l[k] + 2f * l[k + 1] + l[k + 2]) / 4f

    private fun accumulate(l: FloatArray, t: Rigid?) {
        val a = acc!!; val n = cnt!!; val sk = sky!!
        val reject = added >= 3
        val c = t?.c ?: 1.0; val s = t?.s ?: 0.0
        val tx = t?.tx ?: 0.0; val ty = t?.ty ?: 0.0
        val px = FloatArray(3)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (t != null && sk.isSky(x, y)) {
                val dx = x - tx; val dy = y - ty
                val sx = c * dx + s * dy
                val sy = -s * dx + c * dy
                if (sx < 0 || sy < 0 || sx >= w - 1 || sy >= h - 1) continue
                val x0 = sx.toInt(); val y0 = sy.toInt()
                val fx = (sx - x0).toFloat(); val fy = (sy - y0).toFloat()
                val j = (y0 * w + x0) * 3
                val w00 = (1 - fx) * (1 - fy); val w10 = fx * (1 - fy); val w01 = (1 - fx) * fy; val w11 = fx * fy
                for (ch in 0..2) px[ch] = l[j + ch] * w00 + l[j + 3 + ch] * w10 + l[j + w * 3 + ch] * w01 + l[j + w * 3 + 3 + ch] * w11
            } else {
                val j = i * 3
                px[0] = l[j]; px[1] = l[j + 1]; px[2] = l[j + 2]
            }
            val k = i * 3
            val cn = n[i].toInt()
            if (reject && cn >= 2) {
                // satélite/avião: muito mais claro que a média até aqui
                val ml = (a[k] + 2f * a[k + 1] + a[k + 2]) / (4f * cn)
                val lv = (px[0] + 2f * px[1] + px[2]) / 4f
                if (lv - ml > max(0.05f, ml * 2.5f)) { px[0] = a[k] / cn; px[1] = a[k + 1] / cn; px[2] = a[k + 2] / cn }
            }
            a[k] += px[0]; a[k + 1] += px[1]; a[k + 2] += px[2]
            if (cn < Short.MAX_VALUE) n[i] = (cn + 1).toShort()
        }
    }

    /** Miniatura para acompanhar ao vivo. */
    fun preview(maxSide: Int = 480): Bitmap? {
        val a = acc ?: return null; val n = cnt ?: return null
        val step = max(1, max(w, h) / maxSide)
        val sw = w / step; val sh = h / step
        val tmp = FloatArray(sw * sh)
        var hi = 1e-6f
        for (y in 0 until sh) for (x in 0 until sw) {
            val i = (y * step) * w + x * step
            val cn = n[i].toInt(); if (cn == 0) continue
            val k = i * 3
            val v = (a[k] + 2f * a[k + 1] + a[k + 2]) / (4f * cn)
            tmp[y * sw + x] = v; if (v > hi) hi = v
        }
        val sorted = tmp.copyOf().also { it.sort() }
        val lo = sorted[(sorted.size * 0.05f).toInt()]
        val top = max(lo + 1e-5f, sorted[(sorted.size * 0.998f).toInt().coerceAtMost(sorted.size - 1)])
        val out = IntArray(sw * sh) {
            val v = sqrt(((tmp[it] - lo) / (top - lo)).coerceIn(0f, 1f))
            val g = (v * 255).toInt(); ImageOps.rgb(g, g, g)
        }
        return Bitmap.createBitmap(out, sw, sh, Bitmap.Config.ARGB_8888)
    }

    /** Média → cor da câmera → ponto preto → realce asinh → acabamento (fundo da cidade + níveis) → JPG. */
    fun result(lightPollution: Boolean, stretch: Boolean): Bitmap? {
        val a = acc ?: return null
        val n = cnt!!
        val sk = sky!!
        val m = lin ?: FloatArray(w * h * 3)
        for (i in 0 until w * h) {
            val cn = n[i].toInt(); val k = i * 3
            if (cn == 0) { m[k] = 0f; m[k + 1] = 0f; m[k + 2] = 0f; continue }
            val r = a[k] / cn; val g = a[k + 1] / cn; val b = a[k + 2] / cn
            m[k] = ccm[0] * r + ccm[1] * g + ccm[2] * b
            m[k + 1] = ccm[3] * r + ccm[4] * g + ccm[5] * b
            m[k + 2] = ccm[6] * r + ccm[7] * g + ccm[8] * b
        }
        acc = null; cnt = null; det = null
        // ponto preto por canal no céu (tira o tom laranja da cidade) e topo pela luminância
        val hist = Array(4) { IntArray(65536) }
        var tot = 0
        var i = 0
        while (i < w * h) {
            if (sk.isSky(i % w, i / w)) {
                val k = i * 3
                for (c in 0..2) hist[c][(m[k + c] * 65535f).toInt().coerceIn(0, 65535)]++
                hist[3][(max(m[k], max(m[k + 1], m[k + 2])) * 65535f).toInt().coerceIn(0, 65535)]++
                tot++
            }
            i += 5
        }
        if (tot < 100) return null
        val bp = FloatArray(3) { Finishing.percentileOf(hist[it], tot, 0.02f) / 65535f }
        val top = max(1e-4f, Finishing.percentileOf(hist[3], tot, 0.9995f) / 65535f - bp.minOrNull()!!)
        // asinh: abre as sombras (estrelas fracas) sem estourar as fortes; a = 40 é um realce forte e limpo
        val k = 40f
        val norm = asinh(k)
        val hi = IntArray(w * h * 3)
        for (p in 0 until w * h) {
            val q = p * 3
            for (c in 0..2) {
                val v = ((m[q + c] - bp[c]) / top).coerceAtLeast(0f)
                hi[q + c] = (asinh(k * min(v, 4f)) / norm * 4080f * 0.92f).roundToInt().coerceIn(0, 4080)
            }
        }
        lin = null
        val out = IntArray(w * h)
        Finishing.finish(hi, w, h, sk, lightPollution, stretch, out)
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }
}
