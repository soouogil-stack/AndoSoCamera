package com.andoso.camera

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Contas de céu feitas no próprio app (sem internet): posição do Sol, da Lua e do centro da Via Láctea,
 * fase e iluminação da Lua. Precisão de ~1°, mais do que suficiente para planejar fotos.
 */
object SkyMath {
    private fun rad(d: Double) = d * PI / 180
    private fun deg(r: Double) = r * 180 / PI
    private fun norm(d: Double) = ((d % 360) + 360) % 360

    private fun daysJ2000(ms: Long) = ms / 86_400_000.0 + 2440587.5 - 2451545.0

    /** Ascensão reta e declinação (graus) do Sol, e a longitude eclíptica. */
    private fun sun(d: Double): Triple<Double, Double, Double> {
        val g = rad(norm(357.529 + 0.98560028 * d))
        val q = norm(280.459 + 0.98564736 * d)
        val l = rad(norm(q + 1.915 * sin(g) + 0.020 * sin(2 * g)))
        val e = rad(23.439 - 0.00000036 * d)
        val ra = deg(atan2(cos(e) * sin(l), cos(l)))
        val dec = deg(asin(sin(e) * sin(l)))
        return Triple(norm(ra), dec, deg(l))
    }

    /** Ascensão reta, declinação, longitude e latitude eclípticas da Lua (graus). */
    private fun moon(d: Double): DoubleArray {
        val L = norm(218.316 + 13.176396 * d)
        val M = rad(norm(134.963 + 13.064993 * d))
        val F = rad(norm(93.272 + 13.229350 * d))
        val lon = rad(L + 6.289 * sin(M))
        val lat = rad(5.128 * sin(F))
        val e = rad(23.439 - 0.00000036 * d)
        val ra = atan2(sin(lon) * cos(e) - Math.tan(lat) * sin(e), cos(lon))
        val dec = asin(sin(lat) * cos(e) + cos(lat) * sin(e) * sin(lon))
        return doubleArrayOf(norm(deg(ra)), deg(dec), deg(lon), deg(lat))
    }

    private fun altitude(ms: Long, lat: Double, lon: Double, ra: Double, dec: Double): Double {
        val d = daysJ2000(ms)
        val lst = norm(280.46061837 + 360.98564736629 * d + lon)
        val h = rad(lst - ra)
        val phi = rad(lat); val de = rad(dec)
        return deg(asin(sin(phi) * sin(de) + cos(phi) * cos(de) * cos(h)))
    }

    fun sunAlt(ms: Long, lat: Double, lon: Double): Double {
        val (ra, dec, _) = sun(daysJ2000(ms)); return altitude(ms, lat, lon, ra, dec)
    }

    fun moonAlt(ms: Long, lat: Double, lon: Double): Double {
        val m = moon(daysJ2000(ms)); return altitude(ms, lat, lon, m[0], m[1])
    }

    /** Centro da Via Láctea (Sagitário). */
    fun galacticCenterAlt(ms: Long, lat: Double, lon: Double) = altitude(ms, lat, lon, 266.40, -28.94)

    /** Fração iluminada da Lua (0..1) e se está crescendo. */
    fun moonIllumination(ms: Long): Pair<Double, Boolean> {
        val d = daysJ2000(ms)
        val s = sun(d).third
        val m = moon(d)
        val elong = acos(cos(rad(m[3])) * cos(rad(m[2] - s)))
        val k = (1 - cos(elong)) / 2
        val waxing = norm(m[2] - s) < 180
        return Pair(k, waxing)
    }

    fun moonPhaseName(ms: Long): String {
        val (k, wax) = moonIllumination(ms)
        return when {
            k < 0.03 -> "Lua nova"
            k > 0.97 -> "Lua cheia"
            k in 0.45..0.55 -> if (wax) "Quarto crescente" else "Quarto minguante"
            k < 0.5 -> if (wax) "Lua crescente" else "Lua minguante"
            else -> if (wax) "Crescente gibosa" else "Minguante gibosa"
        }
    }

    /** Instantes (ms) em que uma altitude cruza [limit], subindo (true) ou descendo (false), num intervalo. */
    fun crossings(from: Long, to: Long, stepMs: Long, limit: Double, f: (Long) -> Double): List<Pair<Long, Boolean>> {
        val out = ArrayList<Pair<Long, Boolean>>()
        var t = from; var prev = f(t) - limit
        while (t < to) {
            val n = t + stepMs
            val cur = f(n) - limit
            if (prev < 0 && cur >= 0) out += Pair(n, true)
            if (prev >= 0 && cur < 0) out += Pair(n, false)
            prev = cur; t = n
        }
        return out
    }

    /** Intervalos (início, fim) em que a condição vale, varrendo de [stepMs] em [stepMs]. */
    fun windows(from: Long, to: Long, stepMs: Long, cond: (Long) -> Boolean): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>()
        var start = -1L
        var t = from
        while (t <= to) {
            val c = cond(t)
            if (c && start < 0) start = t
            if (!c && start >= 0) { out += Pair(start, t); start = -1 }
            t += stepMs
        }
        if (start >= 0) out += Pair(start, to)
        return out
    }
}
