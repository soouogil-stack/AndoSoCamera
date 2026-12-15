package com.andoso.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import java.io.File
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Lua com "lucky imaging": tira várias fotos rápidas, mede a nitidez de cada uma,
 * fica só com as melhores, alinha pelo centro do disco e tira a média (menos ruído, mais detalhe).
 */
class LuckyMoon {
    data class Frame(val file: File, val cx: Float, val cy: Float, val radius: Float, val score: Double)

    val frames = mutableListOf<Frame>()
    var w = 0; private set
    var h = 0; private set

    /** Analisa um quadro já salvo em disco. */
    fun analyze(file: File): Frame? {
        val small = ImageOps.decode(file, 4) ?: return null
        val sw = small.width; val sh = small.height
        val p = IntArray(sw * sh)
        small.getPixels(p, 0, sw, 0, 0, sw, sh); small.recycle()
        if (w == 0) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, o)
            w = o.outWidth; h = o.outHeight
        }
        var mx = 0
        for (c in p) { val l = ImageOps.luma(c); if (l > mx) mx = l }
        if (mx < 30) return null
        val thr = mx * 0.4
        var n = 0; var sx = 0.0; var sy = 0.0
        for (y in 0 until sh) for (x in 0 until sw) {
            if (ImageOps.luma(p[y * sw + x]) > thr) { n++; sx += x; sy += y }
        }
        if (n < 15) return null
        val cx = (sx / n * 4 + 2).toFloat()
        val cy = (sy / n * 4 + 2).toFloat()
        val radius = (sqrt(n / Math.PI) * 4).toFloat()
        val side = (radius * 1.2f).roundToInt().coerceIn(32, 1024)
        val crop = region(file, cx, cy, side) ?: return null
        val score = sharpness(crop)
        crop.recycle()
        val f = Frame(file, cx, cy, radius, score)
        frames += f
        return f
    }

    private fun region(file: File, cx: Float, cy: Float, side: Int): Bitmap? {
        val half = side / 2
        val l = (cx.roundToInt() - half).coerceIn(0, max(0, w - side))
        val t = (cy.roundToInt() - half).coerceIn(0, max(0, h - side))
        val rect = Rect(l, t, min(w, l + side), min(h, t + side))
        val dec = newDecoder(file) ?: return null
        val o = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        return try { dec.decodeRegion(rect, o) } finally { dec.recycle() }
    }

    @Suppress("DEPRECATION")
    private fun newDecoder(file: File): BitmapRegionDecoder? = try {
        if (android.os.Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(file.absolutePath)
        else BitmapRegionDecoder.newInstance(file.absolutePath, false)
    } catch (_: Exception) { null }

    /** Variância do Laplaciano: quanto maior, mais nítida (menos tremida pela atmosfera). */
    private fun sharpness(b: Bitmap): Double {
        val bw = b.width; val bh = b.height
        val p = IntArray(bw * bh)
        b.getPixels(p, 0, bw, 0, 0, bw, bh)
        val l = IntArray(p.size) { ImageOps.luma(p[it]) }
        var s = 0.0; var s2 = 0.0; var n = 0
        for (y in 1 until bh - 1) for (x in 1 until bw - 1) {
            val i = y * bw + x
            val v = (4 * l[i] - l[i - 1] - l[i + 1] - l[i - bw] - l[i + bw]).toDouble()
            s += v; s2 += v * v; n++
        }
        if (n == 0) return 0.0
        val m = s / n
        return s2 / n - m * m
    }

    /** Empilha as melhores [keepPct]% e devolve a imagem final da Lua. */
    fun stack(keepPct: Int, progress: (String) -> Unit): Bitmap? {
        if (frames.isEmpty()) return null
        val sorted = frames.sortedByDescending { it.score }
        val k = max(3, sorted.size * keepPct / 100).coerceAtMost(sorted.size)
        val best = sorted.take(k)
        val medR = best.map { it.radius }.sorted()[best.size / 2]
        val side = ((medR * 2.6f).roundToInt() / 2 * 2).coerceIn(64, min(w, h))
        val acc = FloatArray(side * side * 3)
        var used = 0
        for ((idx, f) in best.withIndex()) {
            progress("Juntando a Lua: ${idx + 1}/${best.size}")
            val big = side + 16
            val crop = region(f.file, f.cx, f.cy, big) ?: continue
            val cw = crop.width; val chh = crop.height
            val p = IntArray(cw * chh)
            crop.getPixels(p, 0, cw, 0, 0, cw, chh); crop.recycle()
            // centro fino do disco dentro do recorte
            var mx = 0
            for (c in p) { val l = ImageOps.luma(c); if (l > mx) mx = l }
            val thr = mx * 0.4
            var n = 0; var sx = 0.0; var sy = 0.0
            for (y in 0 until chh) for (x in 0 until cw) {
                if (ImageOps.luma(p[y * cw + x]) > thr) { n++; sx += x; sy += y }
            }
            if (n < 10) continue
            val ox = sx / n - side / 2.0
            val oy = sy / n - side / 2.0
            for (y in 0 until side) for (x in 0 until side) {
                val fx = x + ox; val fy = y + oy
                if (fx < 0 || fy < 0 || fx >= cw - 1 || fy >= chh - 1) continue
                val x0 = fx.toInt(); val y0 = fy.toInt()
                val ax = (fx - x0).toFloat(); val ay = (fy - y0).toFloat()
                val j = y0 * cw + x0
                val a = p[j]; val b = p[j + 1]; val c = p[j + cw]; val d = p[j + cw + 1]
                val o = (y * side + x) * 3
                acc[o] += bil(ImageOps.r(a), ImageOps.r(b), ImageOps.r(c), ImageOps.r(d), ax, ay)
                acc[o + 1] += bil(ImageOps.g(a), ImageOps.g(b), ImageOps.g(c), ImageOps.g(d), ax, ay)
                acc[o + 2] += bil(ImageOps.b(a), ImageOps.b(b), ImageOps.b(c), ImageOps.b(d), ax, ay)
            }
            used++
        }
        if (used == 0) return null
        val out = IntArray(side * side)
        for (i in out.indices) {
            out[i] = ImageOps.rgb(
                (acc[i * 3] / used).roundToInt(), (acc[i * 3 + 1] / used).roundToInt(), (acc[i * 3 + 2] / used).roundToInt()
            )
        }
        unsharp(out, side, side, 0.8f)
        AppLog.i("lua", "empilhadas $used de ${frames.size} fotos (melhores $keepPct%), recorte ${side}px")
        return Bitmap.createBitmap(out, side, side, Bitmap.Config.ARGB_8888)
    }

    private fun bil(a: Int, b: Int, c: Int, d: Int, x: Float, y: Float): Float =
        a * (1 - x) * (1 - y) + b * x * (1 - y) + c * (1 - x) * y + d * x * y

    /** Máscara de nitidez leve (realça crateras sem criar halo forte). */
    private fun unsharp(px: IntArray, w: Int, h: Int, amount: Float) {
        val blur = IntArray(px.size)
        val r = 2
        for (y in 0 until h) for (x in 0 until w) {
            var sr = 0; var sg = 0; var sb = 0; var n = 0
            for (dy in -r..r) {
                val yy = y + dy; if (yy < 0 || yy >= h) continue
                for (dx in -r..r) {
                    val xx = x + dx; if (xx < 0 || xx >= w) continue
                    val c = px[yy * w + xx]; sr += ImageOps.r(c); sg += ImageOps.g(c); sb += ImageOps.b(c); n++
                }
            }
            blur[y * w + x] = ImageOps.rgb(sr / n, sg / n, sb / n)
        }
        for (i in px.indices) {
            val c = px[i]; val b = blur[i]
            px[i] = ImageOps.rgb(
                (ImageOps.r(c) + amount * (ImageOps.r(c) - ImageOps.r(b))).roundToInt(),
                (ImageOps.g(c) + amount * (ImageOps.g(c) - ImageOps.g(b))).roundToInt(),
                (ImageOps.b(c) + amount * (ImageOps.b(c) - ImageOps.b(b))).roundToInt()
            )
        }
    }
}

/** HDR da Paisagem: junta 3 exposições dando mais peso aos pixels bem expostos de cada uma. */
object HdrFusion {
    private val weight = FloatArray(256) { v ->
        val l = v / 255f
        (exp(-((l - 0.5f) * (l - 0.5f)) / 0.08f) + 1e-3f)
    }

    fun fuse(jpegs: List<ByteArray>): Bitmap? {
        val bmps = jpegs.mapNotNull { ImageOps.decode(it) }
        if (bmps.isEmpty()) return null
        val w = bmps[0].width; val h = bmps[0].height
        val ok = bmps.filter { it.width == w && it.height == h }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val rows = Array(ok.size) { IntArray(w) }
        val outRow = IntArray(w)
        // curva leve de contraste para não ficar "lavado"
        val curve = IntArray(256) { v ->
            val t = v / 255.0
            val s = t + 0.12 * t * (1 - t) * (2 * t - 1) * 2
            (s.coerceIn(0.0, 1.0) * 255).roundToInt()
        }
        for (y in 0 until h) {
            for (k in ok.indices) ok[k].getPixels(rows[k], 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                var sw = 0f; var r = 0f; var g = 0f; var b = 0f
                for (k in ok.indices) {
                    val c = rows[k][x]
                    val wt = weight[ImageOps.luma(c)]
                    sw += wt; r += wt * ImageOps.r(c); g += wt * ImageOps.g(c); b += wt * ImageOps.b(c)
                }
                outRow[x] = ImageOps.rgb(curve[(r / sw).roundToInt().coerceIn(0, 255)],
                    curve[(g / sw).roundToInt().coerceIn(0, 255)], curve[(b / sw).roundToInt().coerceIn(0, 255)])
            }
            out.setPixels(outRow, 0, w, 0, y, w, 1)
        }
        bmps.forEach { it.recycle() }
        return out
    }
}
