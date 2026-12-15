package com.andoso.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class MapStyle(val title: String) {
    RELEVO("Relevo"), SATELITE("Satélite"), SATELITE_HD("Satélite HD (Mapbox)");
    val satellite get() = this != RELEVO
}

/**
 * O terreno da região do dia: alturas reais (em metros) numa grade e a textura (relevo pintado ou satélite).
 * Coordenadas do "mundo": x para leste e z para o sul, em metros, a partir do canto de cima à esquerda da região.
 */
class TerrainScene(
    val demZoom: Int,
    val px0: Double, val py0: Double,      // canto da região em pixels globais no zoom do relevo
    val mpp: Double,                       // metros por pixel do relevo
    val gw: Int, val gh: Int,              // tamanho da grade
    val cell: Double,                      // metros entre pontos da grade
    val heights: FloatArray,               // metros, gw*gh
    val texture: Bitmap,
    val hasDem: Boolean,
    val minH: Float, val maxH: Float,
    val regionWm: Double, val regionHm: Double   // tamanho da região coberta pela textura (m)
) {
    val widthM get() = (gw - 1) * cell
    val depthM get() = (gh - 1) * cell

    fun worldX(lon: Double) = (Geo.lonToPx(lon, demZoom) - px0) * mpp
    fun worldZ(lat: Double) = (Geo.latToPx(lat, demZoom) - py0) * mpp

    /** Altura (m) no ponto do mundo, interpolada. */
    fun heightAt(x: Double, z: Double): Float {
        val gx = (x / cell).coerceIn(0.0, gw - 1.001); val gz = (z / cell).coerceIn(0.0, gh - 1.001)
        val ix = gx.toInt(); val iz = gz.toInt()
        val fx = (gx - ix).toFloat(); val fz = (gz - iz).toFloat()
        val i = iz * gw + ix
        val a = heights[i]; val b = heights[i + 1]; val c = heights[i + gw]; val d = heights[i + gw + 1]
        return (a * (1 - fx) + b * fx) * (1 - fz) + (c * (1 - fx) + d * fx) * fz
    }

    companion object {
        const val MAX_GRID = 640

        /**
         * Monta o terreno para a caixa (sul, oeste, norte, leste) já com margem.
         * Baixa o que faltar (se tiver internet) e usa o que estiver guardado.
         */
        fun build(ctx: Context, south: Double, west: Double, north: Double, east: Double, style: MapStyle,
                  exaggeration: Float, cancel: AtomicBoolean, progress: (String, Float) -> Unit): TerrainScene {
            val latC = (south + north) / 2
            val extentM = max(Geo.dist(latC, west, latC, east), Geo.dist(south, west, north, west))
            // zoom do relevo: mais detalhe em regiões pequenas; em regiões enormes (ex.: trecho de carro) desce o zoom
            var z = if (extentM < 18_000) 13 else 12
            while (z > 8 && Geo.tilesInBox(south, west, north, east, z).size > 49) z--
            val mpp = Geo.metersPerPx(latC, z)
            val px0 = Geo.lonToPx(west, z); val px1 = Geo.lonToPx(east, z)
            val py0 = Geo.latToPx(north, z); val py1 = Geo.latToPx(south, z)
            val wPx = px1 - px0; val hPx = py1 - py0

            // 1) relevo
            val demTiles = Geo.tilesInBox(south, west, north, east, z)
            progress("Baixando o relevo (${demTiles.size} partes)…", 0.02f)
            val missing = Tiles.ensure(ctx, Tiles.Source.DEM, demTiles, cancel) { d, n -> progress("Baixando o relevo… $d/$n", 0.02f + 0.1f * d / n) }
            if (missing > 0) AppLog.i("mapa", "relevo: faltaram $missing de ${demTiles.size} tiles")
            val tx0 = demTiles.minOf { it.second }; val ty0 = demTiles.minOf { it.third }
            val tx1 = demTiles.maxOf { it.second }; val ty1 = demTiles.maxOf { it.third }
            val mw = (tx1 - tx0 + 1) * 256; val mh = (ty1 - ty0 + 1) * 256
            val dem = FloatArray(mw * mh) { Float.NaN }
            var loaded = 0
            val row = IntArray(256 * 256)
            for ((_, x, y) in demTiles) {
                val b = Tiles.decode(ctx, Tiles.Source.DEM, z, x, y) ?: continue
                if (b.width != 256 || b.height != 256) { b.recycle(); continue }
                b.getPixels(row, 0, 256, 0, 0, 256, 256); b.recycle()
                val ox = (x - tx0) * 256; val oy = (y - ty0) * 256
                for (j in 0 until 256) for (i in 0 until 256) {
                    val c = row[j * 256 + i]
                    dem[(oy + j) * mw + ox + i] = (((c shr 16) and 255) * 256f + ((c shr 8) and 255) + (c and 255) / 256f) - 32768f
                }
                loaded++
            }
            val hasDem = loaded > 0
            // buracos (tiles que faltaram): preenche com a média
            if (hasDem) {
                var s = 0.0; var n = 0
                for (v in dem) if (!v.isNaN()) { s += v; n++ }
                val avg = (s / max(1, n)).toFloat()
                for (i in dem.indices) if (dem[i].isNaN() || dem[i] < -500f) dem[i] = avg
            } else java.util.Arrays.fill(dem, 0f)
            val mox = px0 - tx0 * 256.0; val moy = py0 - ty0 * 256.0   // canto da região dentro do mosaico

            fun demAt(gx: Double, gy: Double): Float {   // gx, gy em pixels da região
                val x = (gx + mox - 0.5).coerceIn(0.0, mw - 1.001); val y = (gy + moy - 0.5).coerceIn(0.0, mh - 1.001)
                val ix = x.toInt(); val iy = y.toInt(); val fx = (x - ix).toFloat(); val fy = (y - iy).toFloat()
                val i = iy * mw + ix
                return (dem[i] * (1 - fx) + dem[i + 1] * fx) * (1 - fy) + (dem[i + mw] * (1 - fx) + dem[i + mw + 1] * fx) * fy
            }

            // 2) grade
            val step = max(1.0, max(wPx, hPx) / MAX_GRID)
            val gw = (wPx / step).toInt() + 1; val gh = (hPx / step).toInt() + 1
            val heights = FloatArray(gw * gh)
            var mn = Float.MAX_VALUE; var mx = -Float.MAX_VALUE
            for (j in 0 until gh) for (i in 0 until gw) {
                val h = demAt(i * step, j * step)
                heights[j * gw + i] = h
                if (h < mn) mn = h; if (h > mx) mx = h
            }
            if (!hasDem) { mn = 0f; mx = 1f }
            AppLog.i("mapa", "terreno z$z · região ${(wPx * mpp / 1000).toInt()}x${(hPx * mpp / 1000).toInt()} km · grade ${gw}x$gh · " +
                "relevo ${loaded}/${demTiles.size} tiles · altitudes ${mn.toInt()}–${mx.toInt()} m")
            progress("Pintando o relevo…", 0.14f)

            // 3) textura
            // pixels de textura por pixel de relevo: mira ~2500 px de textura (nítido de perto), no mínimo 2x
            val texScale = max(if (style.satellite) 3.0 else 2.0, minOf(8.0, 2500.0 / max(wPx, hPx)))
            var tw = (wPx * texScale).toInt(); var th = (hPx * texScale).toInt()
            val cap = 3072
            if (max(tw, th) > cap) { val k = cap.toDouble() / max(tw, th); tw = (tw * k).toInt(); th = (th * k).toInt() }
            tw = max(tw, 64); th = max(th, 64)
            val relief = paintRelief(tw, th, wPx, hPx, mn, mx, exaggeration, mpp, hasDem) { gx, gy -> demAt(gx, gy) }
            var texture = relief
            if (style.satellite) {
                val src = if (style == MapStyle.SATELITE_HD && Tiles.hasMapbox(ctx)) Tiles.Source.MAPBOX else Tiles.Source.SAT
                try {
                    satellite(ctx, src, z, px0, py0, wPx, hPx, tw, th, relief, cancel, progress)?.let { texture = it; relief.recycle() }
                } catch (e: OutOfMemoryError) { AppLog.e("mapa", "sem memória para o satélite; usando o relevo") }
            }
            return TerrainScene(z, px0, py0, mpp, gw, gh, step * mpp, heights, texture, hasDem, mn, mx, wPx * mpp, hPx * mpp)
        }

        /** Relevo pintado: cores por altitude + sombra do sol + curvas de nível. */
        private fun paintRelief(tw: Int, th: Int, wPx: Double, hPx: Double, mn: Float, mx: Float, exag: Float, mpp: Double,
                                hasDem: Boolean, h: (Double, Double) -> Float): Bitmap {
            val px = IntArray(tw * th)
            val sx = wPx / tw; val sy = hPx / th
            val range = max(30f, mx - mn)
            val stops = floatArrayOf(0f, 0.22f, 0.45f, 0.66f, 0.84f, 1f)
            val cols = arrayOf(
                intArrayOf(70, 118, 70), intArrayOf(96, 142, 80), intArrayOf(134, 152, 90),
                intArrayOf(158, 144, 100), intArrayOf(136, 116, 96), intArrayOf(214, 208, 196))
            // luz do noroeste
            val lx = -0.55f; val ly = -0.55f; val lz = 0.63f
            val dPx = (mpp * sx).toFloat()  // metros entre amostras
            val contour = if (range > 600) 100f else if (range > 250) 50f else 20f
            for (j in 0 until th) {
                val gy = j * sy
                for (i in 0 until tw) {
                    val gx = i * sx
                    val e = h(gx, gy)
                    var r: Float; var g: Float; var b: Float
                    val t = ((e - mn) / range).coerceIn(0f, 1f)
                    var k = 0
                    while (k < stops.size - 2 && t > stops[k + 1]) k++
                    val f = ((t - stops[k]) / (stops[k + 1] - stops[k])).coerceIn(0f, 1f)
                    r = cols[k][0] + (cols[k + 1][0] - cols[k][0]) * f
                    g = cols[k][1] + (cols[k + 1][1] - cols[k][1]) * f
                    b = cols[k][2] + (cols[k + 1][2] - cols[k][2]) * f
                    if (hasDem) {
                        val ex = (h(gx + sx, gy) - h(gx - sx, gy)) * exag / (2 * dPx)
                        val ey = (h(gx, gy + sy) - h(gx, gy - sy)) * exag / (2 * dPx)
                        val nl = 1f / sqrt(ex * ex + ey * ey + 1f)
                        val dot = (-ex * lx - ey * ly + lz) * nl
                        val shade = (0.45f + 0.85f * dot).coerceIn(0.35f, 1.3f)
                        r *= shade; g *= shade; b *= shade
                        // curvas de nível suaves
                        val m = e % contour
                        val slope = sqrt(ex * ex + ey * ey) / exag * dPx
                        if (m < max(1.2f, slope * 0.9f)) { r *= 0.86f; g *= 0.86f; b *= 0.86f }
                    }
                    px[j * tw + i] = (255 shl 24) or (r.toInt().coerceIn(0, 255) shl 16) or (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)
                }
            }
            return Bitmap.createBitmap(px, tw, th, Bitmap.Config.ARGB_8888)
        }

        /** Mosaico de satélite recortado na região, com a sombra do relevo por cima. */
        private fun satellite(ctx: Context, src: Tiles.Source, demZ: Int, px0: Double, py0: Double, wPx: Double, hPx: Double, tw: Int, th: Int,
                              relief: Bitmap, cancel: AtomicBoolean, progress: (String, Float) -> Unit): Bitmap? {
            // zoom do satélite: o maior que cabe na textura (o Mapbox vem em dobro de resolução, 512 px por pedaço)
            val limit = if (src == Tiles.Source.MAPBOX) 2048 else 4096
            var sz = minOf(src.maxZoom, 15)
            while (sz > demZ && max(wPx, hPx) * (1 shl (sz - demZ)) > limit) sz--
            val k = (1 shl (sz - demZ)).toDouble()
            val sx0 = px0 * k; val sy0 = py0 * k; val sw = wPx * k; val sh = hPx * k
            val tx0 = floor(sx0 / 256).toInt(); val ty0 = floor(sy0 / 256).toInt()
            val tx1 = floor((sx0 + sw) / 256).toInt(); val ty1 = floor((sy0 + sh) / 256).toInt()
            val list = mutableListOf<Triple<Int, Int, Int>>()
            for (y in ty0..ty1) for (x in tx0..tx1) list += Triple(sz, x, y)
            progress("Baixando o satélite (${list.size} partes)…", 0.16f)
            val miss = Tiles.ensure(ctx, src, list, cancel) { d, n -> progress("Baixando o satélite… $d/$n", 0.16f + 0.12f * d / n) }
            if (miss == list.size) { AppLog.i("mapa", "satélite indisponível (sem internet e sem cache); usando o relevo"); return null }
            val out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            c.drawBitmap(relief, null, Rect(0, 0, tw, th), paint)  // fundo para os tiles que faltarem
            val scale = tw / sw
            for ((_, x, y) in list) {
                val b = Tiles.decode(ctx, src, sz, x, y) ?: continue
                val l = ((x * 256 - sx0) * scale).toFloat(); val t = ((y * 256 - sy0) * scale).toFloat()
                val s = (256 * scale).toFloat()
                c.drawBitmap(b, null, RectF(l, t, l + s, t + s), paint)
                b.recycle()
            }
            // sombra do relevo: multiplica pelo brilho relativo do relevo pintado
            val a = IntArray(tw); val r = IntArray(tw)
            for (j in 0 until th) {
                out.getPixels(a, 0, tw, 0, j, tw, 1)
                relief.getPixels(r, 0, tw, 0, j, tw, 1)
                for (i in 0 until tw) {
                    val rc = r[i]
                    val lum = (((rc shr 16) and 255) * 0.3f + ((rc shr 8) and 255) * 0.59f + (rc and 255) * 0.11f) / 135f
                    val m = (0.65f + 0.45f * lum).coerceIn(0.55f, 1.25f) * 1.08f
                    val ac = a[i]
                    val rr = (((ac shr 16) and 255) * m).toInt().coerceIn(0, 255)
                    val gg = (((ac shr 8) and 255) * m).toInt().coerceIn(0, 255)
                    val bb = ((ac and 255) * m).toInt().coerceIn(0, 255)
                    a[i] = (255 shl 24) or (rr shl 16) or (gg shl 8) or bb
                }
                out.setPixels(a, 0, tw, 0, j, tw, 1)
            }
            AppLog.i("mapa", "satélite ${src.dir} z$sz · ${list.size} tiles (${miss} faltando) · textura ${tw}x$th")
            return out
        }

        @Suppress("unused")
        private fun ceilDiv(a: Double, b: Double) = ceil(a / b).toInt()
        @Suppress("unused")
        private fun clampMin(a: Float, b: Float) = min(a, b)
    }
}
