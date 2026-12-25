package com.andoso.camera

import kotlin.math.asinh
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Acabamento do Céu RAW (3.11): UM tratamento só para céu e chão.
 *
 * Até a 3.10 o céu e o chão recebiam curvas diferentes e eram misturados pelo mapa; o chão não tinha preto,
 * fundo nem cor neutra, então qualquer pedaço de céu marcado como chão saía cinza-claro em blocos (24/12 22:32)
 * e as luzes da cidade já chegavam cortadas no branco (22:37). Agora tudo passa pelo mesmo fundo, a mesma cor,
 * o mesmo preto e a mesma curva; o chão só ganha uma compressão das luzes fortes (as partes escuras ficam
 * iguais às do céu, então um erro pequeno do mapa não aparece).
 */
object SkyFinish {

    /** Faixa de inteiros do passo do fundo: 4080 = topo do céu; acima disso ficam as luzes (sem cortar). */
    private const val HI_MAX = 4080 * 64

    class Out(val pixels: IntArray, val info: String)

    /** [m] = média linear já na cor da câmera (w*h*3), sobrescrita. null = céu pequeno demais para medir. */
    /** [satFrac]: fração das sub-pilhas em que o pixel estourou no sensor (soma parada); no chão vira branco. */
    fun render(m: FloatArray, w: Int, h: Int, sk: Sky, skyPct: Int, satFrac0: FloatArray? = null): Out? {
        val n = w * h
        // borda do estourado suave (~2 px): sem chuvisco branco onde o ruído passa e volta do limite
        val satFrac = satFrac0?.also { boxBlur(it, w, h, 2) }
        // 1) escala pelo topo do céu (luzes do chão passam disso e continuam guardadas).
        //    O histograma vai até 8 (antes ia até 1): perto das bordas a vinheta corrigida passa de 1, e uma nuvem
        //    clara ali era cortada inteira — cada cor num contorno — e virava a mancha verde lisa com borda de
        //    arco-íris (24/12 22:37)
        val topLin = run {
            val hh = IntArray(65536); var t = 0; var q = 0
            while (q < n) { if (sk.isSky(q % w, q / w)) { val k = q * 3; hh[(max(m[k], max(m[k + 1], m[k + 2])) * 8192f).toInt().coerceIn(0, 65535)]++; t++ }; q += 5 }
            if (t < 100) return null
            max(1e-4f, Finishing.percentileOf(hh, t, 0.999f) / 8192f)
        }
        val scale = 3600f / topLin
        val raw = IntArray(n * 3)
        for (q in 0 until n * 3) raw[q] = (m[q] * scale).roundToInt().coerceIn(0, HI_MAX)
        val hi = raw.copyOf()
        // fundo (brilho da cidade e cor das bordas) medido no céu e tirado da foto inteira: sem emenda no mapa
        Finishing.removeGradient(hi, w, h, sk, everywhere = true)
        for (q in 0 until n * 3) m[q] = hi[q] / 4080f
        fun skyVal(q: Int) = hi[q] / 4080f
        // 2) cor do fundo neutra, medida no céu, aplicada em tudo
        val bins = 4096
        val hc = Array(3) { IntArray(bins) }
        var ts = 0
        var q = 0
        while (q < n) {
            if (sk.weight(q % w, q / w) > 0.5f) {
                val k = q * 3
                for (c in 0..2) hc[c][(skyVal(k + c) * (bins - 1)).toInt().coerceIn(0, bins - 1)]++
                ts++
            }
            q += 3
        }
        if (ts < 100) return null
        val bg = FloatArray(3) { Finishing.percentileOf(hc[it], ts, 0.5f) / (bins - 1) }
        val bgMean = (bg[0] + bg[1] + bg[2]) / 3f
        // 3) curva (a mesma de antes para o céu): preto um pouco abaixo do fundo, fundo em ~13% de cinza
        val hl = IntArray(bins); q = 0; var tl = 0
        while (q < n) {
            if (sk.weight(q % w, q / w) > 0.5f) {
                val k = q * 3
                var mx = 0f
                for (c in 0..2) mx = max(mx, (skyVal(k + c) - bg[c] + bgMean).coerceAtLeast(0f))
                hl[(mx * (bins - 1)).toInt().coerceIn(0, bins - 1)]++; tl++
            }
            q += 3
        }
        for (p in 0 until n) {
            val k = p * 3
            for (c in 0..2) m[k + c] = (m[k + c] - bg[c] + bgMean).coerceAtLeast(0f)
        }
        val p16 = Finishing.percentileOf(hl, tl, 0.16f) / (bins - 1)
        val p50 = Finishing.percentileOf(hl, tl, 0.5f) / (bins - 1)
        val sigma = max(1e-5f, p50 - p16)
        val black = max(0f, bgMean - 2.5f * sigma)
        val topS = max(black + 1e-4f, Finishing.percentileOf(hl, tl, 0.9995f) / (bins - 1))
        val kS = solveK(((bgMean - black) / (topS - black)).coerceIn(1e-5f, 0.5f), 0.13f)
        val nS = asinh(kS)
        val inv = 1f / (topS - black)
        fun curve(v: Float) = asinh(kS * ((v - black) * inv).coerceAtLeast(0f)) / nS   // sem teto
        // 4) quanto cada pixel é "chão de dentro": 0 no céu e na faixa de ~60 px junto da borda, 1 mais para dentro.
        //    Mancha pequena marcada como chão (halo da torre, beirada) não chega a 1: fica com o tratamento do céu.
        val deep = FloatArray(n) { 1f - sk.weight(it % w, it / w) }
        val r = max(8, w / 64)
        boxBlur(deep, w, h, r); boxBlur(deep, w, h, r)
        for (p in 0 until n) deep[p] = ((deep[p] - 0.5f) * 2f).coerceIn(0f, 1f)
        // 5) chão de dentro: como ele é (sem tirar o fundo da cidade), curva suave pelo próprio brilho, luzes sem estourar
        val gs = FloatArray((n + 2) / 3); var gn = 0
        q = 0
        // o topo sai do que não estourou: o clarão em volta da luz chega perto do branco e emenda no estourado
        while (q < n) { if (deep[q] > 0.5f && (satFrac == null || satFrac[q] < 0.5f)) { val k = q * 3; gs[gn++] = max(raw[k], max(raw[k + 1], raw[k + 2])) / 4080f }; q += 3 }
        var gTop = 1f; var kG = 4f
        if (gn > 200) {
            val s0 = gs.copyOf(gn); s0.sort()
            gTop = max(1e-4f, s0[((gn - 1) * 0.995f).toInt()])
            val g50 = s0[(gn - 1) / 2]
            kG = solveK((g50 / gTop).coerceIn(1e-5f, 0.5f), GROUND_MID)
        }
        val nG = asinh(kG)
        // 6) faixa junto da borda e céu: a curva do céu; chão ali (luz de poste no horizonte) comprime as luzes fortes
        val bs = FloatArray((n + 2) / 3); var bn = 0
        q = 0
        while (q < n) { if (sk.weight(q % w, q / w) < 0.5f) { val k = q * 3; bs[bn++] = curve(max(m[k], max(m[k + 1], m[k + 2]))) }; q += 3 }
        val bTop = if (bn > 50) { val s0 = bs.copyOf(bn); s0.sort(); s0[((bn - 1) * 0.995f).toInt()] } else 1f
        val comp = Knee(KNEE, bTop)
        val out = IntArray(n * 3)
        val yy = FloatArray(3)
        for (p in 0 until n) {
            val k = p * 3
            val wt = sk.weight(p % w, p / w)
            for (c in 0..2) yy[c] = curve(m[k + c])
            if (wt < 1f) {
                val ym = max(yy[0], max(yy[1], yy[2]))
                val f = if (ym > KNEE) comp.map(ym) / ym else 1f
                for (c in 0..2) yy[c] = yy[c] * (wt + f * (1f - wt))
            }
            val d = deep[p]
            // estourado no sensor = "pelo menos isto de claro": no chão vai para o branco (não fica cinza)
            val sw = if (satFrac != null && wt < 1f) satFrac[p] * (1f - wt) else 0f
            for (c in 0..2) {
                var y = yy[c].coerceIn(0f, 1f)
                if (d > 0f) y = y * (1f - d) + (asinh(kG * raw[k + c] / 4080f / gTop) / nG).coerceIn(0f, 1f) * d
                if (sw > 0f) y += (1f - y) * sw
                out[k + c] = (y * 4080f).roundToInt()
            }
        }
        val info = "fundo ${"%.4f".format(bgMean)} · ruído ${"%.4f".format(sigma)} · curva k=${"%.0f".format(kS)} · céu $skyPct%" +
            (if (gn > 200) " · chão k=${"%.0f".format(kG)}" else "")
        val px = IntArray(n)
        // só converte para 8 bits com pontilhado (o realce já foi feito acima)
        Finishing.finish(out, w, h, sk, false, false, px)
        return Out(px, info)
    }

    /** k da curva asinh que leva [x] (fração do topo) a [target] de cinza. */
    private fun solveK(x: Float, target: Float): Float {
        var lo = 0.5f; var hi = 600f
        repeat(40) { val mid = (lo + hi) / 2; if (asinh(mid * x) / asinh(mid) < target) lo = mid else hi = mid }
        return lo
    }

    /** Meio-tom do chão de dentro (o chão iluminado da cidade aparece, sem lavar). */
    private const val GROUND_MID = 0.28f

    /** Acima disto (≈ cinza 35%, logo acima do fundo do céu) o chão é comprimido. */
    const val KNEE = 0.35f

    /**
     * Joelho suave: até [knee] y fica igual; depois a inclinação cai de 1 para [s], de modo que [top]
     * (as luzes mais fortes do chão) chega em 1. Se o chão não passa de 1, nada muda.
     */
    class Knee(private val knee: Float, top: Float) {
        private val kk = 0.12f
        private val xMax = top - knee
        val s: Float = if (xMax <= 1f - knee) 1f else {
            val ke = kk * (1f - exp(-xMax / kk))
            ((1f - knee - ke) / (xMax - ke)).coerceIn(0.02f, 1f)
        }
        fun map(y: Float): Float {
            if (y <= knee || s >= 1f) return y
            val x = y - knee
            return knee + s * x + (1f - s) * kk * (1f - exp(-x / kk))
        }
    }
}
