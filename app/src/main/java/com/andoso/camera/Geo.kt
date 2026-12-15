package com.andoso.camera

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Um ponto gravado pelo GPS. */
data class TrackPoint(
    val time: Long, val lat: Double, val lon: Double,
    val alt: Double, val acc: Float, val speed: Float, val paused: Boolean
)

/** Contas de mapa: distâncias, rumo e coordenadas Web Mercator dos tiles. */
object Geo {
    private const val R = 6_371_008.8

    fun dist(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
        val dp = p2 - p1; val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * R * atan2(sqrt(a), sqrt(1 - a))
    }

    /** Rumo em graus (0 = norte, 90 = leste). */
    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360) % 360
    }

    // ---- Web Mercator em "pixels globais" num zoom z (tiles de 256 px)

    fun lonToPx(lon: Double, z: Int): Double = (lon + 180.0) / 360.0 * 256.0 * (1 shl z)

    fun latToPx(lat: Double, z: Int): Double {
        val s = sin(Math.toRadians(lat.coerceIn(-85.0, 85.0)))
        return (0.5 - ln((1 + s) / (1 - s)) / (4 * PI)) * 256.0 * (1 shl z)
    }

    fun pxToLon(px: Double, z: Int): Double = px / (256.0 * (1 shl z)) * 360.0 - 180.0

    fun pxToLat(py: Double, z: Int): Double {
        val n = PI - 2.0 * PI * py / (256.0 * (1 shl z))
        return Math.toDegrees(kotlin.math.atan(0.5 * (kotlin.math.exp(n) - kotlin.math.exp(-n))))
    }

    /** Metros por pixel de Mercator no zoom z, na latitude dada. */
    fun metersPerPx(lat: Double, z: Int): Double = 156_543.033928 * cos(Math.toRadians(lat)) / (1 shl z)

    fun tileX(lon: Double, z: Int) = floor(lonToPx(lon, z) / 256.0).toInt()
    fun tileY(lat: Double, z: Int) = floor(latToPx(lat, z) / 256.0).toInt()

    /** Tiles que cobrem um círculo de raio [radiusM] em volta de um ponto. */
    fun tilesAround(lat: Double, lon: Double, radiusM: Double, z: Int): List<Triple<Int, Int, Int>> {
        val dLat = Math.toDegrees(radiusM / R)
        val dLon = Math.toDegrees(radiusM / (R * cos(Math.toRadians(lat))))
        return tilesInBox(lat - dLat, lon - dLon, lat + dLat, lon + dLon, z)
    }

    fun tilesInBox(south: Double, west: Double, north: Double, east: Double, z: Int): List<Triple<Int, Int, Int>> {
        val x0 = tileX(west, z); val x1 = tileX(east, z)
        val y0 = tileY(north, z); val y1 = tileY(south, z)
        val out = mutableListOf<Triple<Int, Int, Int>>()
        for (y in y0..y1) for (x in x0..x1) out += Triple(z, x, y)
        return out
    }

    @Suppress("unused")
    fun latFromMercatorY(y: Double): Double = Math.toDegrees(2 * kotlin.math.atan(kotlin.math.exp(y)) - PI / 2)

    @Suppress("unused")
    fun mercatorY(lat: Double): Double = ln(tan(PI / 4 + Math.toRadians(lat) / 2))

    /** Formata km com vírgula: 14,2 */
    fun km(m: Double, decimals: Int = 1): String = String.format(java.util.Locale.US, "%.${decimals}f", m / 1000.0).replace('.', ',')

    fun hm(ms: Long): String {
        val min = ms / 60_000
        return "${min / 60}h${"%02d".format(min % 60)}"
    }
}

/**
 * Estatísticas de uma trilha: distância só com pontos confiáveis, tempo em movimento (sem as pausas)
 * e subida acumulada com histerese (o GPS oscila alguns metros na altitude).
 */
class TrackStats {
    var distance = 0.0; private set
    var movingMs = 0L; private set
    var ascent = 0.0; private set
    var descent = 0.0; private set
    var maxAlt = Double.NaN; private set
    var minAlt = Double.NaN; private set
    var points = 0; private set
    var lastFix: TrackPoint? = null; private set
    var firstTime = 0L; private set
    var maxGapMs = 0L; private set

    private var lastAccepted: TrackPoint? = null
    private var lastTime = 0L
    private var altRef = Double.NaN
    private var altSmooth = Double.NaN

    fun add(p: TrackPoint) {
        points++
        if (firstTime == 0L) firstTime = p.time
        if (lastTime > 0) {
            val gap = p.time - lastTime
            if (gap > maxGapMs && !p.paused) maxGapMs = gap
            if (!p.paused && gap in 1..120_000) movingMs += gap
        }
        lastTime = p.time
        lastFix = p
        if (p.acc > 35f) return
        val prev = lastAccepted
        if (prev == null) { lastAccepted = p; altitude(p.alt); return }
        val d = Geo.dist(prev.lat, prev.lon, p.lat, p.lon)
        val minStep = maxOf(4.0, p.acc * 0.6)
        if (d < minStep) return
        // salto impossível a pé (mais de 12 m/s): ignora o ponto
        val dt = (p.time - prev.time).coerceAtLeast(1) / 1000.0
        if (d / dt > 12.0 && dt < 30) return
        if (!p.paused) distance += d
        lastAccepted = p
        altitude(p.alt)
    }

    private fun altitude(a: Double) {
        if (a.isNaN() || a == 0.0) return
        altSmooth = if (altSmooth.isNaN()) a else altSmooth * 0.7 + a * 0.3
        if (altRef.isNaN()) altRef = altSmooth
        val d = altSmooth - altRef
        if (d >= 5) { ascent += d; altRef = altSmooth } else if (d <= -5) { descent -= d; altRef = altSmooth }
        if (maxAlt.isNaN() || altSmooth > maxAlt) maxAlt = altSmooth
        if (minAlt.isNaN() || altSmooth < minAlt) minAlt = altSmooth
    }
}
