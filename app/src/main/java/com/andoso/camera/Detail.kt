package com.andoso.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Satélite HD perto da câmera: uma "janela" de ~4,5 km com o Mapbox em zoom 16 (≈1 m por pixel),
 * que vai sendo remontada conforme a câmera anda. Longe da câmera fica a textura geral, mais leve.
 */
class DetailMap(private val ctx: Context, private val scene: TerrainScene, private val zd: Int = 16) {
    private val k = (1 shl (zd - scene.demZoom)).toDouble()
    val size = 4096                         // pixels da textura (2 por pixel global, tiles @2x)
    private val half = 1024.0               // metade da janela em pixels globais do zoom zd
    val bitmap: Bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    /** Retângulo do mundo coberto agora: x0, z0, x1, z1 (m). */
    val rect = FloatArray(4)
    var centerX = Float.NaN; private set
    var centerZ = Float.NaN; private set
    var builds = 0; private set
    var missing = 0; private set

    private fun gx(x: Double) = (scene.px0 + x / scene.mpp) * k
    private fun gz(z: Double) = (scene.py0 + z / scene.mpp) * k
    private fun wx(g: Double) = (g / k - scene.px0) * scene.mpp
    private fun wz(g: Double) = (g / k - scene.py0) * scene.mpp

    val halfMeters get() = (half / k * scene.mpp).toFloat()

    /** Tiles que cobrem um quadrado de lado [sizeM] em volta do ponto do mundo. */
    private fun tilesAround(x: Float, z: Float, halfM: Double): List<Triple<Int, Int, Int>> {
        val hg = halfM / scene.mpp * k
        val cx = gx(x.toDouble()); val cz = gz(z.toDouble())
        val out = ArrayList<Triple<Int, Int, Int>>()
        for (ty in floor((cz - hg) / 256).toInt()..floor((cz + hg) / 256).toInt())
            for (tx in floor((cx - hg) / 256).toInt()..floor((cx + hg) / 256).toInt()) out += Triple(zd, tx, ty)
        return out
    }

    /** Baixa antes do vídeo o satélite HD de um corredor ao longo da trilha. */
    fun prefetch(plan: RoutePlan, cancel: AtomicBoolean, progress: (String, Float) -> Unit): Int {
        val set = LinkedHashSet<Triple<Int, Int, Int>>()
        var d = 0f
        while (d <= plan.total) {
            set += tilesAround(plan.xAt(d), plan.zAt(d), halfMeters * 0.9)
            d += 700f
        }
        val list = set.toList()
        progress("Baixando o satélite HD da trilha (${list.size} partes)…", 0f)
        val miss = Tiles.ensure(ctx, Tiles.Source.MAPBOX, list, cancel) { a, n -> progress("Baixando o satélite HD… $a/$n", a.toFloat() / n) }
        AppLog.i("mapa", "satélite HD da trilha: ${list.size} tiles z$zd, $miss faltando")
        return miss
    }

    /** Precisa remontar? (o ponto de interesse saiu do miolo da janela) */
    fun needs(x: Float, z: Float): Boolean =
        centerX.isNaN() || max(kotlin.math.abs(x - centerX), kotlin.math.abs(z - centerZ)) > halfMeters * 0.45f

    /** Monta a janela centrada no ponto do mundo (baixa na hora o que faltar, se tiver internet). */
    fun build(x: Float, z: Float) {
        val cx = gx(x.toDouble()); val cz = gz(z.toDouble())
        val gx0 = cx - half; val gz0 = cz - half
        canvas.drawColor(0, PorterDuff.Mode.CLEAR)
        var miss = 0
        for (ty in floor(gz0 / 256).toInt()..floor((gz0 + 2 * half) / 256).toInt()) {
            for (tx in floor(gx0 / 256).toInt()..floor((gx0 + 2 * half) / 256).toInt()) {
                if (!Tiles.file(ctx, Tiles.Source.MAPBOX, zd, tx, ty).exists()) Tiles.fetch(ctx, Tiles.Source.MAPBOX, zd, tx, ty)
                val b = Tiles.decode(ctx, Tiles.Source.MAPBOX, zd, tx, ty)
                if (b == null) { miss++; continue }
                val l = ((tx * 256 - gx0) * 2).toFloat(); val t = ((ty * 256 - gz0) * 2).toFloat()
                canvas.drawBitmap(b, null, RectF(l, t, l + 512f, t + 512f), paint)
                b.recycle()
            }
        }
        rect[0] = wx(gx0).toFloat(); rect[1] = wz(gz0).toFloat()
        rect[2] = wx(gx0 + 2 * half).toFloat(); rect[3] = wz(gz0 + 2 * half).toFloat()
        centerX = x; centerZ = z
        builds++; missing = miss
    }

    fun release() = bitmap.recycle()

    @Suppress("unused") private fun clampF(v: Float, a: Float, b: Float) = min(max(v, a), b)
}
