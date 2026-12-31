package com.andoso.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

object ImageOps {
    fun r(c: Int) = (c shr 16) and 0xFF
    fun g(c: Int) = (c shr 8) and 0xFF
    fun b(c: Int) = c and 0xFF
    fun luma(c: Int) = (r(c) * 77 + g(c) * 150 + b(c) * 29) shr 8
    fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    fun decode(bytes: ByteArray, sample: Int = 1): Bitmap? {
        val o = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = sample
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    }

    fun decode(file: File, sample: Int = 1): Bitmap? {
        val o = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = sample
        }
        return BitmapFactory.decodeFile(file.absolutePath, o)
    }

    /**
     * Remove pixels quentes/mornos: um ponto isolado muito mais claro que todos os vizinhos
     * vira a média dos vizinhos (mesma ideia do Night Sight do Pixel).
     */
    fun fixHotPixels(px: IntArray, w: Int, h: Int): Int {
        var fixed = 0
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                val c = px[i]
                val l = luma(c)
                if (l < 40) continue
                var maxN = 0
                var k = i - w - 1
                for (dy in 0..2) {
                    for (dx in 0..2) {
                        if (!(dy == 1 && dx == 1)) {
                            val ln = luma(px[k + dx])
                            if (ln > maxN) maxN = ln
                        }
                    }
                    k += w
                }
                if (l > maxN + 45 && l > maxN * 1.7) {
                    val a = px[i - 1]; val b2 = px[i + 1]; val u = px[i - w]; val d = px[i + w]
                    px[i] = rgb(
                        (r(a) + r(b2) + r(u) + r(d)) / 4,
                        (g(a) + g(b2) + g(u) + g(d)) / 4,
                        (b(a) + b(b2) + b(u) + b(d)) / 4
                    )
                    fixed++
                }
            }
        }
        return fixed
    }
}

/** Define qual parte da foto é céu (alinha estrelas) e qual é chão (fica parado). */
class SkyRegion(w: Int, h: Int, exifOrientation: Int, horizon: Float) : Sky {
    private val byRow: Boolean
    private val sky: BooleanArray

    init {
        val deg = Storage.degreesFromExif(exifOrientation)
        byRow = deg == 0 || deg == 180
        val n = if (byRow) h else w
        sky = BooleanArray(n) { idx ->
            // fração "de cima para baixo" na foto já girada
            val f = when (deg) {
                0 -> idx.toFloat() / h
                90 -> idx.toFloat() / w
                180 -> 1f - idx.toFloat() / h
                else -> 1f - idx.toFloat() / w
            }
            f <= horizon
        }
    }

    override fun isSky(x: Int, y: Int): Boolean = if (byRow) sky[y] else sky[x]

    /**
     * 1 no céu, 0 no chão. A transição (~6% da altura) fica toda do lado do chão: o céu logo acima dos telhados,
     * que é claro na cidade, recebe o tratamento de céu inteiro (antes virava uma faixa cinza reta).
     */
    private val weights: FloatArray = run {
        val n = sky.size
        val band = max(2, (n * 0.06f).toInt())
        // posição do horizonte em índice (primeira troca céu/chão)
        var edge = -1
        for (i in 1 until n) if (sky[i] != sky[i - 1]) { edge = i; break }
        FloatArray(n) { i ->
            if (sky[i]) 1f else if (edge < 0) 0f else {
                val dist = if (i >= edge) i - edge else edge - 1 - i   // quantos pixels dentro do chão
                val t = ((dist + 1).toFloat() / band).coerceIn(0f, 1f)
                1f - t * t * (3 - 2 * t)
            }
        }
    }
    override fun weight(x: Int, y: Int): Float = if (byRow) weights[y] else weights[x]
}

data class Star(val x: Float, val y: Float, val flux: Float)

object StarDetect {
    /** Acha as estrelas mais brilhantes (centroide com precisão de fração de pixel). */
    fun detect(px: IntArray, w: Int, h: Int, sky: SkyRegion, maxStars: Int = 45): List<Star> {
        val f = 4
        val dw = w / f
        val dh = h / f
        val small = IntArray(dw * dh)
        for (sy in 0 until dh) {
            for (sx in 0 until dw) {
                var s = 0
                val y0 = sy * f; val x0 = sx * f
                for (yy in 0 until f) {
                    val row = (y0 + yy) * w + x0
                    for (xx in 0 until f) s += ImageOps.luma(px[row + xx])
                }
                small[sy * dw + sx] = s
            }
        }
        // média e desvio só no céu
        var sum = 0.0; var sum2 = 0.0; var n = 0
        var k = 0
        while (k < small.size) {
            val sx = k % dw; val sy = k / dw
            if (sky.isSky(sx * f, sy * f)) {
                val v = small[k].toDouble(); sum += v; sum2 += v * v; n++
            }
            k += 7
        }
        if (n < 100) return emptyList()
        val mean = sum / n
        val std = sqrt(max(1.0, sum2 / n - mean * mean))
        val thr = max(mean + 4.0 * std, mean + 20.0 * f * f / 4)
        val cands = ArrayList<IntArray>()
        val border = 4
        for (sy in border until dh - border) {
            for (sx in border until dw - border) {
                val i = sy * dw + sx
                val v = small[i]
                if (v < thr) continue
                if (!sky.isSky(sx * f, sy * f)) continue
                var isMax = true
                loop@ for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nv = small[i + dy * dw + dx]
                    if (nv > v || (nv == v && (dy < 0 || (dy == 0 && dx < 0)))) { isMax = false; break@loop }
                }
                if (isMax) cands += intArrayOf(sx, sy, v)
            }
        }
        cands.sortByDescending { it[2] }
        val bgPix = mean / (f * f)
        val out = ArrayList<Star>()
        for (c in cands) {
            if (out.size >= maxStars) break
            val cx = c[0] * f + f / 2
            val cy = c[1] * f + f / 2
            var sw = 0.0; var swx = 0.0; var swy = 0.0
            for (yy in cy - 5..cy + 5) {
                if (yy < 0 || yy >= h) continue
                for (xx in cx - 5..cx + 5) {
                    if (xx < 0 || xx >= w) continue
                    val wv = ImageOps.luma(px[yy * w + xx]) - bgPix
                    if (wv > 0) { sw += wv; swx += wv * xx; swy += wv * yy }
                }
            }
            if (sw <= 0) continue
            val star = Star((swx / sw).toFloat(), (swy / sw).toFloat(), sw.toFloat())
            // evita duplicatas muito próximas
            if (out.none { abs(it.x - star.x) < 6 && abs(it.y - star.y) < 6 }) out += star
        }
        return out
    }
}

/** Transformação rígida: p_ref = R(θ)·p + t */
data class Rigid(val theta: Double, val tx: Double, val ty: Double, val inliers: Int) {
    val c = cos(theta)
    val s = sin(theta)
}

object StarAlign {
    private const val TOL = 3.0

    /**
     * O céu gira 0,25°/min: numa sub-pilha as estrelas andam pouco. Com nuvem, as "estrelas" achadas são
     * luzes e ruído e o alinhamento inventa giros e saltos grandes, que borram tudo. Aqui só aceita o que
     * cabe no movimento real do céu (com folga) e com estrelas suficientes.
     */
    fun plausible(t: Rigid, w: Int, h: Int, minutes: Double): Boolean {
        if (t.inliers in 1..3) return false
        // o céu gira no máximo 0,25°/min (15° por hora): folga pequena para tremida, nada além disso
        val maxRot = Math.toRadians(0.08 + 0.32 * minutes)
        if (kotlin.math.abs(t.theta) > maxRot) return false
        // quanto o centro da foto anda com essa transformação
        val cx = w / 2.0; val cy = h / 2.0
        val dx = cx - t.tx; val dy = cy - t.ty
        val sx = t.c * dx + t.s * dy; val sy = -t.s * dx + t.c * dy
        val move = kotlin.math.hypot(sx - cx, sy - cy)
        return move <= 12.0 + 0.006 * max(w, h) * (minutes + 0.5)
    }

    fun estimate(ref: List<Star>, cur: List<Star>): Rigid? {
        if (ref.size < 4 || cur.size < 4) return null
        val a = ref.take(15)
        val b = cur.take(15)
        var best: Rigid? = null

        fun score(theta: Double, tx: Double, ty: Double): Int {
            val c = cos(theta); val s = sin(theta)
            var n = 0
            for (p in cur) {
                val x = c * p.x - s * p.y + tx
                val y = s * p.x + c * p.y + ty
                for (q in ref) {
                    if (abs(q.x - x) < TOL && abs(q.y - y) < TOL) { n++; break }
                }
            }
            return n
        }

        // Hipóteses só de deslocamento (rápido)
        for (p in b) for (q in a) {
            val tx = (q.x - p.x).toDouble(); val ty = (q.y - p.y).toDouble()
            val n = score(0.0, tx, ty)
            if (best == null || n > best.inliers) best = Rigid(0.0, tx, ty, n)
        }
        // Hipóteses com rotação (pares de estrelas)
        for (i in b.indices) for (j in i + 1 until b.size) {
            val dbx = (b[j].x - b[i].x).toDouble(); val dby = (b[j].y - b[i].y).toDouble()
            val db = hypot(dbx, dby)
            if (db < 40) continue
            val angB = atan2(dby, dbx)
            for (k in a.indices) for (l in a.indices) {
                if (k == l) continue
                val dax = (a[l].x - a[k].x).toDouble(); val day = (a[l].y - a[k].y).toDouble()
                if (abs(hypot(dax, day) - db) > 2.5) continue
                var th = atan2(day, dax) - angB
                while (th > Math.PI) th -= 2 * Math.PI
                while (th < -Math.PI) th += 2 * Math.PI
                if (abs(th) > 0.06) continue
                val c = cos(th); val s = sin(th)
                val tx = a[k].x - (c * b[i].x - s * b[i].y)
                val ty = a[k].y - (s * b[i].x + c * b[i].y)
                val n = score(th, tx, ty)
                if (best == null || n > best.inliers) best = Rigid(th, tx, ty, n)
            }
        }
        val bb = best ?: return null
        val minIn = max(4, (min(ref.size, cur.size) * 0.3).toInt())
        if (bb.inliers < minIn) return null
        return refine(ref, cur, bb)
    }

    /** Ajuste fino por mínimos quadrados nas estrelas que bateram. */
    private fun refine(ref: List<Star>, cur: List<Star>, g: Rigid): Rigid {
        val pa = ArrayList<Star>(); val pb = ArrayList<Star>()
        for (p in cur) {
            val x = g.c * p.x - g.s * p.y + g.tx
            val y = g.s * p.x + g.c * p.y + g.ty
            val q = ref.firstOrNull { abs(it.x - x) < TOL && abs(it.y - y) < TOL } ?: continue
            pa += q; pb += p
        }
        if (pa.size < 3) return g
        val cax = pa.map { it.x.toDouble() }.average(); val cay = pa.map { it.y.toDouble() }.average()
        val cbx = pb.map { it.x.toDouble() }.average(); val cby = pb.map { it.y.toDouble() }.average()
        var sxx = 0.0; var sxy = 0.0
        for (i in pa.indices) {
            val ax = pa[i].x - cax; val ay = pa[i].y - cay
            val bx = pb[i].x - cbx; val by = pb[i].y - cby
            sxx += bx * ax + by * ay
            sxy += bx * ay - by * ax
        }
        val th = atan2(sxy, sxx)
        val c = cos(th); val s = sin(th)
        val tx = cax - (c * cbx - s * cby)
        val ty = cay - (s * cbx + c * cby)
        return Rigid(th, tx, ty, pa.size)
    }
}

/** Dark frame mestre: média de fotos com a lente tampada (mesma exposição e ISO). */
class DarkFrame(val w: Int, val h: Int, val data: ByteArray) {
    fun subtract(px: IntArray) {
        var j = 0
        for (i in px.indices) {
            val c = px[i]
            val dr = data[j].toInt() and 0xFF
            val dg = data[j + 1].toInt() and 0xFF
            val db = data[j + 2].toInt() and 0xFF
            j += 3
            if (dr or dg or db == 0) continue
            px[i] = ImageOps.rgb(ImageOps.r(c) - dr, ImageOps.g(c) - dg, ImageOps.b(c) - db)
        }
    }

    fun save(file: File) {
        file.outputStream().buffered().use { out ->
            out.write("$w $h\n".toByteArray())
            out.write(data)
        }
    }

    companion object {
        fun key(expNs: Long, iso: Int, w: Int, h: Int) = "dark_${expNs / 1_000_000}ms_iso${iso}_${w}x$h.bin"

        fun load(file: File): DarkFrame? = try {
            file.inputStream().buffered().use { inp ->
                val header = StringBuilder()
                while (true) { val ch = inp.read(); if (ch == -1 || ch == '\n'.code) break; header.append(ch.toChar()) }
                val (w, h) = header.split(" ").map { it.trim().toInt() }
                val data = ByteArray(w * h * 3)
                var off = 0
                while (off < data.size) { val r = inp.read(data, off, data.size - off); if (r < 0) break; off += r }
                if (off == data.size) DarkFrame(w, h, data) else null
            }
        } catch (_: Exception) { null }
    }

    /** Junta vários darks (média). */
    class Builder {
        // Soma em Short: até 100 darks × 255 cabe sem estourar
        private var sum: ShortArray? = null
        private var px: IntArray? = null
        private var n = 0
        var w = 0; private set
        var h = 0; private set

        fun add(jpeg: ByteArray, sample: Int) {
            if (n >= 100) return
            val bmp = ImageOps.decode(jpeg, sample) ?: return
            if (sum == null) { w = bmp.width; h = bmp.height; sum = ShortArray(w * h * 3); px = IntArray(w * h) }
            if (bmp.width != w || bmp.height != h) { bmp.recycle(); return }
            val p = px!!
            bmp.getPixels(p, 0, w, 0, 0, w, h); bmp.recycle()
            val s = sum!!
            var j = 0
            for (c in p) {
                s[j] = (s[j] + ImageOps.r(c)).toShort()
                s[j + 1] = (s[j + 1] + ImageOps.g(c)).toShort()
                s[j + 2] = (s[j + 2] + ImageOps.b(c)).toShort()
                j += 3
            }
            n++
        }

        fun build(): DarkFrame? {
            val s = sum ?: return null
            if (n == 0) return null
            val d = ByteArray(s.size) { (s[it] / n).coerceIn(0, 255).toByte() }
            sum = null; px = null
            return DarkFrame(w, h, d)
        }
    }
}


/**
 * Acha onde o céu acaba olhando faixas de cima para baixo (na foto já girada): o céu é liso;
 * o chão da cidade tem luzes, prédios escuros contra o céu e muita variação. 1 = foto toda de céu.
 */
object HorizonAuto {
    fun detect(w: Int, h: Int, exif: Int, forStars: Boolean = false, lum: (Int, Int) -> Float): Float {
        val deg = Storage.degreesFromExif(exif)
        val n = 48; val across = 96
        val med = FloatArray(n); val vary = FloatArray(n); val lights = FloatArray(n)
        val vals = FloatArray(across * 3)
        val allVals = Array(n) { FloatArray(across * 3) }
        for (b in 0 until n) {
            var k = 0
            for (sub in 0..2) {
                val f = (b + (sub + 0.5f) / 3f) / n
                for (a in 0 until across) {
                    val u = (a + 0.5f) / across
                    val (x, y) = when (deg) {
                        90 -> Pair((f * w).toInt(), (u * h).toInt())
                        180 -> Pair(((1 - u) * w).toInt(), ((1 - f) * h).toInt())
                        270 -> Pair(((1 - f) * w).toInt(), (u * h).toInt())
                        else -> Pair((u * w).toInt(), (f * h).toInt())
                    }
                    vals[k++] = lum(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1))
                }
            }
            vals.copyInto(allVals[b], 0, 0, k)
            val sorted = vals.copyOf(k).also { it.sort() }
            val m = sorted[k / 2]
            med[b] = m
            var dev = 0f
            for (i in 0 until k) dev += kotlin.math.abs(vals[i] - m)
            vary[b] = dev / k / (m + 1e-4f)
            lights[b] = vals.take(k).count { it > m * 3f + 0.02f }.toFloat() / k
        }
        // referência: o quarto de cima (onde normalmente está o céu)
        val top = n / 4
        val refMed = med.copyOfRange(0, top).sorted()[top / 2]
        val refVary = vary.copyOfRange(0, top).sorted()[top / 2]
        fun ground(b: Int) = med[b] < refMed * 0.55f || vary[b] > refVary * 3f + 0.05f || lights[b] > 0.04f
        // mesma regra em cada terço da largura: o corte só vale se o chão começar na mesma altura nos três
        // (telhado ou morro inclinado não é horizonte: aí a foto toda fica como céu, sem linha reta)
        fun thirdStart(t: Int): Int {
            val a0 = t * across / 3; val a1 = (t + 1) * across / 3
            val tm = FloatArray(n); val tv = FloatArray(n); val tl = FloatArray(n)
            val buf = ArrayList<Float>()
            for (b in 0 until n) {
                buf.clear()
                for (sub in 0..2) for (a in a0 until a1) buf += allVals[b][sub * across + a]
                val so = buf.sorted(); val m = so[so.size / 2]
                tm[b] = m
                tv[b] = buf.sumOf { kotlin.math.abs(it - m).toDouble() }.toFloat() / buf.size / (m + 1e-4f)
                tl[b] = buf.count { it > m * 3f + 0.02f }.toFloat() / buf.size
            }
            fun g(b: Int) = tm[b] < refMed * 0.55f || tv[b] > refVary * 3f + 0.05f || tl[b] > 0.04f
            for (b in top until n - 1) if (g(b) && g(b + 1)) return b
            return n
        }
        fun thirdBottom(t: Int): Int {
            val a0 = t * across / 3; val a1 = (t + 1) * across / 3
            val buf = ArrayList<Float>()
            fun g(b: Int): Boolean {
                buf.clear()
                for (sub in 0..2) for (a in a0 until a1) buf += allVals[b][sub * across + a]
                val so = buf.sorted(); val m = so[so.size / 2]
                val tv = buf.sumOf { kotlin.math.abs(it - m).toDouble() }.toFloat() / buf.size / (m + 1e-4f)
                val tl = buf.count { it > m * 3f + 0.02f }.toFloat() / buf.size
                return m < refMed * 0.55f || tv > refVary * 3f + 0.05f || tl > 0.04f
            }
            var b = n - 1
            if (!g(b) && !g(b - 1)) return n
            while (b - 1 >= top && (g(b - 1) || (b - 2 >= top && g(b - 2)))) b--
            return b
        }
        for (b in top until n - 1) {
            if (ground(b) && ground(b + 1)) {
                val starts = (0..2).map { thirdStart(it) }
                if (starts.max() - starts.min() > 3) {
                    if (forStars) {
                        // chão é o que encosta embaixo: de baixo para cima em cada terço, até o céu aparecer
                        // (Lua ou clarão no alto não é chão); estrelas só acima do chão mais alto, com folga
                        val bottomUp = (0..2).map { t -> thirdBottom(t) }
                        val f = ((bottomUp.min() - 3f) / n).coerceIn(0.3f, 1f)
                        // 31/12 03:26: a foto toda como céu fez o app procurar estrelas nas luzes da cidade (riscos, 12 mil "pixels quentes")
                        AppLog.i("astro", "horizonte automático: borda inclinada, chão encostado embaixo em ${bottomUp.joinToString { "${it * 100 / n}%" }}; estrelas só acima de ${(f * 100).toInt()}%")
                        return f
                    }
                    AppLog.i("astro", "horizonte automático: borda inclinada (${starts.joinToString { "${it * 100 / n}%" }}), foto toda de céu")
                    return 1f
                }
                val f = ((b - 0.5f) / n).coerceIn(0.3f, 1f)
                AppLog.i("astro", "horizonte automático: ${(f * 100).toInt()}% de céu")
                return f
            }
        }
        AppLog.i("astro", "horizonte automático: foto toda de céu")
        return 1f
    }
}
