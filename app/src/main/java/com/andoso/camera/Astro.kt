package com.andoso.camera

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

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

    private var lastGood: Rigid? = null
    private var lastGoodMin = 0.0

    private fun init(pw: Int, ph: Int, p: IntArray) {
        w = pw; h = ph
        acc = IntArray(w * h * 3); cnt = ShortArray(w * h)
        val hz = if (horizon < 0f) HorizonAuto.detect(w, h, exifOrientation) { x, y -> ImageOps.luma(p[y * w + x]) / 255f } else horizon
        sky = SkyRegion(w, h, exifOrientation, hz)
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
    private var refTime = 0L

    fun addPixels(p: IntArray, pw: Int, ph: Int): Boolean {
        if (added >= MAX_FRAMES) return false
        val t0 = System.currentTimeMillis()
        if (acc == null) init(pw, ph, p)
        if (pw != w || ph != h) { rejected++; return false }
        if (dark != null && dark.w == w && dark.h == h) dark.subtract(p)
        val hot = ImageOps.fixHotPixels(p, w, h)
        val sk = sky!!
        val stars = StarDetect.detect(p, w, h, sk)

        val r = ref
        if (r == null) {
            // Primeiro quadro vira a referência. Sem estrelas, os outros são somados sem alinhar.
            ref = stars
            refTime = System.currentTimeMillis()
            accumulate(p, null)
            added++
            lastInfo = "quadro base · ${stars.size} estrelas · $hot pixels quentes"
        } else {
            val minutes = (System.currentTimeMillis() - refTime) / 60000.0
            val raw = if (stars.size >= 4 && r.size >= 4) StarAlign.estimate(r, stars) else null
            // com nuvem ou poucas estrelas: soma sem alinhar (celular apoiado), em vez de borrar ou descartar
            var t = raw?.takeIf { StarAlign.plausible(it, w, h, minutes) }
            if (t != null) { lastGood = t; lastGoodMin = minutes }
            else lastGood?.let { g ->
                // nuvem passando: segue o movimento do céu medido antes (ele é constante)
                val ratio = minutes / lastGoodMin
                if (lastGoodMin > 0.1 && ratio <= 3.0) t = Rigid(g.theta * ratio, g.tx * ratio, g.ty * ratio, 0)
            }
            if (raw != null && t == null) AppLog.i("astro", "alinhamento estranho ignorado (giro ${"%.2f".format(Math.toDegrees(raw.theta))}°, ${raw.inliers} estrelas)")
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
        // média em 1/16 de nível: a pilha ganha precisão, não joga fora (é isso que evita as faixas)
        for (i in 0 until w * h) {
            val cn = n[i].toInt()
            val k = i * 3
            if (cn == 0) { a[k] = 0; a[k + 1] = 0; a[k + 2] = 0; continue }
            val half = cn / 2
            a[k] = (a[k] * 16 + half) / cn; a[k + 1] = (a[k + 1] * 16 + half) / cn; a[k + 2] = (a[k + 2] * 16 + half) / cn
        }
        acc = null; cnt = null
        Finishing.finish(a, w, h, sky!!, lightPollution, stretch, out)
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

    /** Resultado; com [stretch] o rastro ganha um realce leve (na cidade ele saía quase preto). */
    fun result(stretch: Boolean = true): Bitmap? {
        val o = out ?: return null
        if (stretch) {
            val hi = IntArray(w * h * 3)
            for (i in o.indices) { val c = o[i]; hi[i * 3] = ImageOps.r(c) * 16; hi[i * 3 + 1] = ImageOps.g(c) * 16; hi[i * 3 + 2] = ImageOps.b(c) * 16 }
            Finishing.finish(hi, w, h, SkyRegion(w, h, 1, 1f), false, true, o)
        }
        return Bitmap.createBitmap(o, w, h, Bitmap.Config.ARGB_8888)
    }
}

/** Acabamento: tira o brilho laranja/cinza da cidade e realça as estrelas. */
object Finishing {

    private const val ONE = 16          // 1 nível de 8 bits = 16 unidades
    private const val MAXV = 255 * ONE

    /**
     * Acabamento em alta precisão. [m] = w*h*3 valores em 1/16 de nível (0..4080).
     * 1) tira o brilho da cidade com um fundo bem suave (sem blocos), só no céu;
     * 2) realça o céu com ganho limitado (no máximo ~5x, para não inventar faixas);
     * 3) volta para 8 bits com um pontilhado leve, que some com os degraus.
     */
    fun finish(m: IntArray, w: Int, h: Int, sky: Sky, lightPollution: Boolean, stretch: Boolean, out: IntArray) {
        if (lightPollution) removeGradient(m, w, h, sky)
        val lut = if (stretch) stretchLuts(m, w, h, sky) else null
        var seed = 0x2545F491
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val k = i * 3
            var r = m[k].coerceIn(0, MAXV); var g = m[k + 1].coerceIn(0, MAXV); var b = m[k + 2].coerceIn(0, MAXV)
            // realce só no céu, sumindo aos poucos no horizonte: sem emenda e sem estourar o chão iluminado
            if (lut != null) {
                val wt = sky.weight(x, y)
                if (wt > 0f) {
                    r = (r + (lut[0][r] - r) * wt).toInt(); g = (g + (lut[1][g] - g) * wt).toInt(); b = (b + (lut[2][b] - b) * wt).toInt()
                }
            }
            // pontilhado triangular de ±1 nível
            seed = seed xor (seed shl 13); seed = seed xor (seed ushr 17); seed = seed xor (seed shl 5)
            val d = ((seed and 15) + ((seed ushr 4) and 15)) - 15
            out[i] = ImageOps.rgb(((r + d + 8) shr 4).coerceIn(0, 255), ((g + d + 8) shr 4).coerceIn(0, 255), ((b + d + 8) shr 4).coerceIn(0, 255))
        }
    }

    /** Colunas da grade do fundo (testes no computador mudam aqui). */
    var gradGrid = 16

    /** [everywhere]: o fundo medido no céu sai da foto inteira (Céu RAW 3.11: céu e chão com o mesmo tratamento). */
    /** [skip]: pixels que não entram na medida do fundo (estourados no sensor: nuvem clara, clarão). */
    fun removeGradient(m: IntArray, w: Int, h: Int, sky: Sky, everywhere: Boolean = false, skip: ((Int) -> Boolean)? = null) {
        // a vinheta da lente já chega corrigida (curva medida): a grade só acompanha o brilho da cidade no céu
        val gx = gradGrid
        val gy = max(8, (gx * h + w / 2) / w)
        val cw = w.toFloat() / gx; val ch = h.toFloat() / gy
        val bins = MAXV + 1
        val hist = Array(3) { IntArray(bins) }
        val grid = Array(3) { FloatArray(gx * gy) { -1f } }
        for (cy in 0 until gy) for (cx in 0 until gx) {
            hist.forEach { it.fill(0) }
            var total = 0
            val x0 = (cx * cw).toInt(); val x1 = ((cx + 1) * cw).toInt().coerceAtMost(w)
            val y0 = (cy * ch).toInt(); val y1 = ((cy + 1) * ch).toInt().coerceAtMost(h)
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    if (sky.isSky(x, y) && (skip == null || !skip(y * w + x))) {
                        val k = (y * w + x) * 3
                        hist[0][m[k].coerceIn(0, MAXV)]++; hist[1][m[k + 1].coerceIn(0, MAXV)]++; hist[2][m[k + 2].coerceIn(0, MAXV)]++
                        total++
                    }
                    x += 4
                }
                y += 4
            }
            // abaixo da mediana: estrelas e luzes não puxam o fundo para cima
            if (total >= 40) for (c in 0..2) grid[c][cy * gx + cx] = percentileN(hist[c], total, 0.35f)
        }
        for (c in 0..2) {
            val g = grid[c]
            if (g.none { it >= 0 }) return
            // células sem céu copiam a vizinha válida mais próxima (não a média da foto toda)
            var guard = 0
            while (g.any { it < 0 } && guard++ < gx + gy) {
                val copy = g.copyOf()
                for (cy in 0 until gy) for (cx in 0 until gx) {
                    if (copy[cy * gx + cx] >= 0) continue
                    var s = 0f; var n = 0
                    for (dy in -1..1) for (dx in -1..1) {
                        val xx = cx + dx; val yy = cy + dy
                        if (xx in 0 until gx && yy in 0 until gy && copy[yy * gx + xx] >= 0) { s += copy[yy * gx + xx]; n++ }
                    }
                    if (n > 0) g[cy * gx + cx] = s / n
                }
            }
            // mediana 3x3 uma vez: tira célula puxada por luz/nuvem sem "achatar" a curva (a média 2x criava a mancha central)
            val copy = g.copyOf()
            val nb = FloatArray(9)
            for (cy in 0 until gy) for (cx in 0 until gx) {
                var n = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = (cx + dx).coerceIn(0, gx - 1); val yy = (cy + dy).coerceIn(0, gy - 1)
                    nb[n++] = copy[yy * gx + xx]
                }
                nb.sort(); g[cy * gx + cx] = nb[4]
            }
        }
        // Cor: a grade fina vale só para o BRILHO. A diferença de cor entre canais vira um degradê largo
        // (plano + termo radial), senão nuvens de brilhos diferentes viram manchas rosa/verdes.
        smoothChroma(grid, gx, gy)
        // fundo em baixa resolução (bicúbico), depois bilinear por pixel: sem degraus nem linhas de grade
        val step = 8
        val bw = (w + step - 1) / step + 1; val bh = (h + step - 1) / step + 1
        val low = Array(3) { FloatArray(bw * bh) }
        for (c in 0..2) for (by in 0 until bh) for (bx in 0 until bw) {
            low[c][by * bw + bx] = bicubic(grid[c], gx, gy, (bx * step) / cw - 0.5f, (by * step) / ch - 0.5f)
        }
        val ped = floatArrayOf(10f * ONE, 10f * ONE, 12f * ONE)
        for (y in 0 until h) {
            val fy = y.toFloat() / step; val iy = fy.toInt().coerceAtMost(bh - 2); val ty = fy - iy
            for (x in 0 until w) {
                val wt = if (everywhere) 1f else sky.weight(x, y)
                if (wt <= 0f) continue
                val fx = x.toFloat() / step; val ix = fx.toInt().coerceAtMost(bw - 2); val tx = fx - ix
                val k = (y * w + x) * 3
                for (c in 0..2) {
                    val L = low[c]
                    val bg = (L[iy * bw + ix] * (1 - tx) + L[iy * bw + ix + 1] * tx) * (1 - ty) +
                        (L[(iy + 1) * bw + ix] * (1 - tx) + L[(iy + 1) * bw + ix + 1] * tx) * ty
                    m[k + c] = (m[k + c] - (bg - ped[c]) * wt).roundToInt()
                }
            }
        }
    }

    private fun smoothChroma(grid: Array<FloatArray>, gx: Int, gy: Int) {
        val n = gx * gy
        val lum = FloatArray(n) { (grid[0][it] + grid[1][it] + grid[2][it]) / 3f }
        // a cor é proporção entre canais (R/média, B/média), não diferença: com a mesma cor, um pedaço mais claro
        // do céu tinha diferença maior e o degradê errava — um lado azul, o outro laranja (simulação de 24/12)
        val dch = Array(3) { ch -> DoubleArray(n) { i -> if (lum[i] > ONE) (grid[ch][i] / lum[i] - 1.0) else 0.0 } }
        // base: 1, x, y, x², y², xy, r⁴, x·r², y·r² (x e y de -1 a 1). Com só plano + r² sobrava até 3% de cor
        // nas bordas (a lente deixa o meio esverdeado), e o realce forte transformava isso em azul/roxo nos lados
        // e verde no meio (céu puro de 25/12); com estes 9 termos o erro cai para ~0,3%. Com pouco céu na foto
        // (menos de 30 células) volta ao plano + r², que não inventa curva onde não há medida.
        val valid = (0 until n).count { lum[it] > ONE }
        val full = valid >= 30
        val nb = if (full) 9 else 4
        fun basis(i: Int): DoubleArray {
            val x = (i % gx) / (gx - 1.0) * 2 - 1; val y = (i / gx) / (gy - 1.0) * 2 - 1
            val r2 = x * x + y * y
            return if (full) doubleArrayOf(1.0, x, y, x * x, y * y, x * y, r2 * r2, x * r2, y * r2)
            else doubleArrayOf(1.0, x, y, r2)
        }
        // ajuste resistente (3 voltas): célula que foge muito do degradê — nuvem laranja da cidade — deixa de puxar
        // a cor da foto inteira
        val wts = DoubleArray(n) { if (lum[it] > ONE) 1.0 else 0.0 }
        val coefs = Array(3) { DoubleArray(nb) }
        val res = DoubleArray(n)
        for (iter in 0 until 3) {
            val ata = Array(nb) { DoubleArray(nb) }
            for (i in 0 until n) { val wi = wts[i]; if (wi <= 0.0) continue; val b = basis(i); for (r in 0 until nb) for (c in 0 until nb) ata[r][c] += wi * b[r] * b[c] }
            var ok = true
            for (ch in 0..2) {
                val atb = DoubleArray(nb)
                for (i in 0 until n) { val wi = wts[i]; if (wi <= 0.0) continue; val b = basis(i); val d = dch[ch][i]; for (r in 0 until nb) atb[r] += wi * b[r] * d }
                val cf = solveN(ata, atb)
                if (cf == null) { ok = false; break }
                coefs[ch] = cf
            }
            if (!ok) { if (iter == 0) return else break }
            if (iter == 2) break
            for (i in 0 until n) {
                val b = basis(i); var e2 = 0.0
                for (ch in 0..2) { val c = coefs[ch]; var fv = 0.0; for (r in 0 until nb) fv += c[r] * b[r]; val e = dch[ch][i] - fv; e2 += e * e }
                res[i] = kotlin.math.sqrt(e2)
            }
            val sorted = res.copyOf().also { it.sort() }
            val sc = max(1.4826 * sorted[n / 2], 0.02)   // nunca mais justo que 2% de cor
            var kept = 0
            for (i in 0 until n) {
                if (lum[i] <= ONE) { wts[i] = 0.0; continue }
                val u = res[i] / (3 * sc); wts[i] = if (u < 1) (1 - u * u) * (1 - u * u) else 0.0; if (wts[i] > 0) kept++
            }
            if (kept < 2 * nb) for (i in 0 until n) wts[i] = if (lum[i] > ONE) 1.0 else 0.0
        }
        for (ch in 0..2) {
            val coef = coefs[ch]
            for (i in 0 until n) {
                val b = basis(i)
                var fv = 0.0; for (r in 0 until nb) fv += coef[r] * b[r]
                grid[ch][i] = lum[i] * (1f + fv.toFloat())
            }
        }
    }

    /** Sistema linear pequeno (eliminação de Gauss com pivô). null se não tiver solução estável. */
    internal fun solveN(a0: Array<DoubleArray>, b0: DoubleArray): DoubleArray? {
        val n = b0.size
        val a = Array(n) { r -> DoubleArray(n + 1) { c -> if (c < n) a0[r][c] else b0[r] } }
        for (col in 0 until n) {
            var piv = col
            for (r in col + 1 until n) if (abs(a[r][col]) > abs(a[piv][col])) piv = r
            if (abs(a[piv][col]) < 1e-9) return null
            val t = a[col]; a[col] = a[piv]; a[piv] = t
            for (r in 0 until n) if (r != col) {
                val f = a[r][col] / a[col][col]
                for (c in col..n) a[r][c] -= f * a[col][c]
            }
        }
        return DoubleArray(n) { a[it][n] / a[it][it] }
    }

    private fun bicubic(g: FloatArray, gx: Int, gy: Int, fx: Float, fy: Float): Float {
        val x = fx.coerceIn(0f, gx - 1f); val y = fy.coerceIn(0f, gy - 1f)
        val ix = floor(x).toInt(); val iy = floor(y).toInt()
        val tx = x - ix; val ty = y - iy
        fun at(xx: Int, yy: Int) = g[yy.coerceIn(0, gy - 1) * gx + xx.coerceIn(0, gx - 1)]
        fun cr(p0: Float, p1: Float, p2: Float, p3: Float, t: Float) =
            p1 + 0.5f * t * (p2 - p0 + t * (2f * p0 - 5f * p1 + 4f * p2 - p3 + t * (3f * (p1 - p2) + p3 - p0)))
        val rows = FloatArray(4) { j -> cr(at(ix - 1, iy - 1 + j), at(ix, iy - 1 + j), at(ix + 1, iy - 1 + j), at(ix + 2, iy - 1 + j), tx) }
        return cr(rows[0], rows[1], rows[2], rows[3], ty)
    }

    /** Níveis do céu: ponto preto por canal (tira a cor da cidade), ganho comum e limitado, curva suave. */
    private fun stretchLuts(m: IntArray, w: Int, h: Int, sky: Sky): Array<IntArray>? {
        val bins = MAXV + 1
        val hist = Array(4) { IntArray(bins) }
        var total = 0
        var i = 0
        while (i < w * h) {
            val x = i % w; val y = i / w
            if (sky.isSky(x, y)) {
                val k = i * 3
                val r = m[k].coerceIn(0, MAXV); val g = m[k + 1].coerceIn(0, MAXV); val b = m[k + 2].coerceIn(0, MAXV)
                hist[0][r]++; hist[1][g]++; hist[2][b]++; hist[3][max(r, max(g, b))]++
                total++
            }
            i += 5
        }
        if (total < 100) return null
        val black = FloatArray(3) { percentileN(hist[it], total, 0.01f) }
        val top = percentileN(hist[3], total, 0.999f)
        val range = max(48f * ONE, top - black.minOrNull()!!)   // ganho no máximo ~5,3x
        return Array(3) { c ->
            IntArray(bins) { v ->
                val t = ((v - black[c]) / range).coerceIn(0f, 1f)
                (t.toDouble().pow(0.8) * MAXV).roundToInt()
            }
        }
    }

    fun percentileOf(hist: IntArray, total: Int, p: Float): Float = percentileN(hist, total, p)

    private fun percentileN(hist: IntArray, total: Int, p: Float): Float {
        val target = (total * p).toInt()
        var acc = 0
        for (v in hist.indices) { acc += hist[v]; if (acc >= target) return v.toFloat() }
        return (hist.size - 1).toFloat()
    }

    /** Miniatura para mostrar o empilhamento ao vivo. */
    fun thumb(bmp: Bitmap, maxSide: Int = 480): Bitmap {
        val sc = maxSide.toFloat() / max(bmp.width, bmp.height)
        return Bitmap.createScaledBitmap(bmp, (bmp.width * sc).toInt().coerceAtLeast(1),
            (bmp.height * sc).toInt().coerceAtLeast(1), true)
    }
}
