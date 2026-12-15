package com.andoso.camera

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Caçador de meteoros: deixa o sensor ligado direto (quadros de 1/3 s) e compara cada quadro com os anteriores.
 * Um risco reto e comprido que aparece de repente é um meteoro: o quadro é salvo na hora.
 * Riscos que continuam nos quadros seguintes (aviões, satélites) são ignorados.
 * No fim junta todos os meteoros numa imagem só.
 */
class MeteorHunter(private val ctx: Context, private val engine: CameraEngine, private val ui: JobUi) {
    private val s get() = engine.settings

    private class Streak(val cx: Float, val cy: Float, val len: Float, val angle: Float,
                         val x0: Int, val y0: Int, val x1: Int, val y1: Int)

    private val down = 4                      // análise em 1/4 da resolução
    private var w4 = 0; private var h4 = 0
    private var cur = IntArray(0); private var p1 = IntArray(0); private var p2 = IntArray(0)
    private var mask = BooleanArray(0)
    private var stack = IntArray(0)
    private var frames = 0
    private var lastSaveAt = 0L
    private var prevStreaks: List<Streak> = emptyList()
    private val found = AtomicInteger(0)
    private val planes = AtomicInteger(0)
    private val pendingSaves = AtomicInteger(0)
    private var composite: IntArray? = null
    private var compW = 0; private var compH = 0
    private val log = StringBuilder("hora,x,y,comprimento_px,angulo_graus\n")
    private val name = "ANDOSO_METEOROS_${Storage.stamp()}"

    fun run(durationSec: Int, sensitivity: Int) {
        val c = engine.caps ?: return ui.done(null, "Câmera não está pronta")
        val expS = minOf(s.astroExposureNs, c.maxExposureNs) / 1e9
        val n = (durationSec / expS).toInt().coerceAtLeast(30)
        val k = when (sensitivity) { 0 -> 8f; 2 -> 4.5f; else -> 6f }
        val exif = CameraEngine.exifFromDegrees(engine.jpegOrientation())
        val t0 = System.currentTimeMillis()
        AppLog.i("meteoros", "início · ${Fmt.seconds(durationSec.toLong())} · $n quadros de ${Fmt.shutter(s.astroExposureNs)} · ISO ${s.astroIso} · sensibilidade $sensitivity")
        ui.progress("Caçando meteoros… deixe o celular parado apontado para o céu")
        engine.startStream(n, onImage = { img ->
            try { onFrame(img, k, exif) } catch (e: Exception) { AppLog.e("meteoros", "falha no quadro", e) }
            if (frames % 9 == 0) ui.progress("Caçando meteoros · ${Fmt.seconds((System.currentTimeMillis() - t0) / 1000)}\n" +
                "${found.get()} meteoro(s) · ${planes.get()} avião/satélite ignorado(s)")
        }, onFinish = { count, cancelled ->
            engine.proc.execute {
                var waited = 0
                while (pendingSaves.get() > 0 && waited++ < 100) Thread.sleep(100)
                val comp = composite
                var uri: android.net.Uri? = null
                if (comp != null && found.get() > 0) {
                    val bmp = Bitmap.createBitmap(comp, compW, compH, Bitmap.Config.ARGB_8888)
                    uri = Storage.saveBitmap(ctx, bmp, name + "_composto", exif)
                    ui.preview(Finishing.thumb(bmp)); bmp.recycle()
                }
                if (found.get() > 0) Storage.saveDocument(ctx, "$name.csv", "text/csv", log.toString().toByteArray())
                val min = (System.currentTimeMillis() - t0) / 60_000
                AppLog.i("meteoros", "fim · $count quadros · ${found.get()} meteoros · ${planes.get()} aviões/satélites")
                ui.done(uri, if (found.get() == 0) "Nenhum meteoro em $min min ($count quadros)${if (cancelled) " · interrompido" else ""}. Céu limpo e escuro ajuda; em chuvas de meteoros (Gemínidas, Perseidas) a chance é bem maior."
                else "${found.get()} meteoro(s) em $min min! Cada um foi salvo e a imagem composta está na galeria.")
            }
        })
    }

    private fun onFrame(img: Image, k: Float, exif: Int) {
        val iw = img.width; val ih = img.height
        if (w4 == 0) {
            w4 = iw / down; h4 = ih / down
            cur = IntArray(w4 * h4); p1 = IntArray(w4 * h4); p2 = IntArray(w4 * h4)
            mask = BooleanArray(w4 * h4); stack = IntArray(w4 * h4)
        }
        // luma reduzida (média de 2 pixels por bloco 4x4, rápido)
        val pl = img.planes[0]; val buf = pl.buffer; val rs = pl.rowStride; val ps = pl.pixelStride
        for (y in 0 until h4) {
            val r0 = (y * down + 1) * rs
            for (x in 0 until w4) {
                val i0 = r0 + (x * down + 1) * ps
                val a = if (i0 < buf.limit()) buf.get(i0).toInt() and 255 else 0
                val b = if (i0 + 2 * ps < buf.limit()) buf.get(i0 + 2 * ps).toInt() and 255 else a
                cur[y * w4 + x] = (a + b) * 4   // escala ×8 para ter mais resolução
            }
        }
        frames++
        // base da imagem composta: um quadro do começo
        if (frames == 4) saveFrame(img, null, exif, baseOnly = true)
        if (frames >= 4) {
            val streaks = detect(k)
            val fresh = ArrayList<Streak>()
            for (st in streaks) {
                // já estava no quadro anterior (mesma direção, perto)? avião/satélite
                val moving = prevStreaks.any { pv ->
                    val da = abs(angleDiff(pv.angle, st.angle))
                    val dist = sqrt((pv.cx - st.cx) * (pv.cx - st.cx) + (pv.cy - st.cy) * (pv.cy - st.cy))
                    da < 15f && dist < max(pv.len, st.len) * 1.6f
                }
                if (moving) planes.incrementAndGet() else fresh += st
            }
            prevStreaks = streaks
            val now = System.currentTimeMillis()
            if (fresh.isNotEmpty() && now - lastSaveAt > 1500) {
                lastSaveAt = now
                val best = fresh.maxByOrNull { it.len }!!
                found.incrementAndGet()
                log.append(String.format(Locale.US, "%tT,%d,%d,%.0f,%.0f\n", now, (best.cx * down).toInt(), (best.cy * down).toInt(), best.len * down, best.angle))
                AppLog.i("meteoros", "meteoro! comprimento ${(best.len * down).toInt()} px · ângulo ${best.angle.toInt()}°")
                saveFrame(img, best, exif, baseOnly = false)
            }
        }
        val t = p2; p2 = p1; p1 = cur; cur = t
    }

    /** Diferença para o máximo dos 2 quadros anteriores → pixels novos → grupos → riscos retos e compridos. */
    private fun detect(k: Float): List<Streak> {
        val n = w4 * h4
        val skyRows = (h4 * s.astroHorizon.coerceIn(0.2f, 1f)).toInt()
        // ruído típico
        var sum = 0L; var cnt = 0
        var i = 0
        while (i < skyRows * w4) { sum += abs(cur[i] - max(p1[i], p2[i])); cnt++; i += 7 }
        val sigma = 1.25f * sum / max(1, cnt)
        val thr = max(48f, k * sigma)   // 48 = 6 níveis de cinza na escala ×8
        var on = 0
        for (j in 0 until n) {
            val m = j < skyRows * w4 && cur[j] - max(p1[j], p2[j]) > thr
            mask[j] = m; if (m) on++
        }
        if (on > n / 50) return emptyList()   // mudou o quadro inteiro (farol, nuvem, mexeram no celular)
        val out = ArrayList<Streak>()
        for (j in 0 until n) {
            if (!mask[j]) continue
            // grupo ligado (vizinhança 8)
            var sp = 0; stack[sp++] = j; mask[j] = false
            var c = 0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0
            var x0 = w4; var y0 = h4; var x1 = 0; var y1 = 0
            while (sp > 0) {
                val q = stack[--sp]
                val qx = q % w4; val qy = q / w4
                c++; sx += qx; sy += qy; sxx += qx.toDouble() * qx; syy += qy.toDouble() * qy; sxy += qx.toDouble() * qy
                x0 = min(x0, qx); y0 = min(y0, qy); x1 = max(x1, qx); y1 = max(y1, qy)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = qx + dx; val ny = qy + dy
                    if (nx < 0 || ny < 0 || nx >= w4 || ny >= h4) continue
                    val r = ny * w4 + nx
                    if (mask[r] && sp < stack.size) { mask[r] = false; stack[sp++] = r }
                }
            }
            if (c < 8) continue
            val mx = sx / c; val my = sy / c
            val vxx = sxx / c - mx * mx; val vyy = syy / c - my * my; val vxy = sxy / c - mx * my
            val tr = vxx + vyy; val det = vxx * vyy - vxy * vxy
            val disc = sqrt(max(0.0, tr * tr / 4 - det))
            val l1 = tr / 2 + disc; val l2 = max(0.15, tr / 2 - disc)
            val len = sqrt(12 * l1).toFloat()
            val elong = sqrt(l1 / l2).toFloat()
            if (len >= 22f && elong >= 5f) {
                val ang = Math.toDegrees(0.5 * atan2(2 * vxy, vxx - vyy)).toFloat()
                out += Streak(mx.toFloat(), my.toFloat(), len, ang, x0, y0, x1, y1)
            }
        }
        return out
    }

    private fun angleDiff(a: Float, b: Float): Float {
        var d = (a - b) % 180f
        if (d > 90f) d -= 180f; if (d < -90f) d += 180f
        return d
    }

    /** Converte o quadro em RGB (meia resolução), salva e junta o risco na imagem composta. */
    private fun saveFrame(img: Image, st: Streak?, exif: Int, baseOnly: Boolean) {
        val acc = YuvAccumulator(2)
        acc.add(img)
        pendingSaves.incrementAndGet()
        engine.proc.execute {
            try {
                val (px, w, h) = acc.toRgb()
                if (composite == null || baseOnly) { if (composite == null) { composite = px.copyOf(); compW = w; compH = h } }
                if (!baseOnly && st != null) {
                    val comp = composite
                    if (comp != null && compW == w && compH == h) {
                        val f = down / 2   // do 1/4 para a meia resolução
                        val pad = 12
                        val xa = max(0, st.x0 * f - pad); val xb = min(w - 1, st.x1 * f + pad)
                        val ya = max(0, st.y0 * f - pad); val yb = min(h - 1, st.y1 * f + pad)
                        for (y in ya..yb) for (x in xa..xb) {
                            val i = y * w + x; val a = comp[i]; val b = px[i]
                            comp[i] = ImageOps.rgb(max(ImageOps.r(a), ImageOps.r(b)), max(ImageOps.g(a), ImageOps.g(b)), max(ImageOps.b(a), ImageOps.b(b)))
                        }
                    }
                    val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
                    Storage.saveBitmap(ctx, bmp, "${name}_${found.get()}", exif)
                    ui.preview(Finishing.thumb(bmp))
                    bmp.recycle()
                }
            } catch (e: OutOfMemoryError) { AppLog.e("meteoros", "memória insuficiente ao salvar") }
            catch (e: Exception) { AppLog.e("meteoros", "falha ao salvar o quadro", e) }
            finally { pendingSaves.decrementAndGet() }
        }
    }
}
