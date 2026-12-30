package com.andoso.camera

import kotlin.math.ln
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Onde é céu (gira com as estrelas) e onde é chão (fica parado), com a transição suave. */
interface Sky {
    fun isSky(x: Int, y: Int): Boolean
    /** 1 no céu, 0 no chão, entre os dois na borda. */
    fun weight(x: Int, y: Int): Float
}

/** Mapa céu/chão pixel a pixel (resolução cheia da pilha). */
class MaskSky(private val w: Int, private val mask: FloatArray) : Sky {
    override fun isSky(x: Int, y: Int) = mask[y * w + x] > 0.5f
    override fun weight(x: Int, y: Int) = mask[y * w + x]
}

/**
 * Separa céu e chão pelo movimento, sem linha reta: durante a captura guarda, em meia resolução, quanto os
 * contornos de cada pixel variam de quadro em quadro em duas somas — uma girando com o céu, outra parada.
 * Onde a soma parada varia menos é chão (casa, árvore, poste); onde a que gira varia menos é céu (estrelas).
 * Onde nenhuma das duas tem contorno (céu liso, parede lisa) decide quem envolve a região: o que está ligado ao
 * céu sem atravessar chão é céu; parede cercada pelas bordas do prédio é chão.
 * Testado com 3 DNGs do prédio (24/12 04:40–04:45): prédio, chaminé, andaime e árvores ficaram como chão.
 * [photoDeg] = giro da foto (EXIF): diz qual beirada da pilha é o pé da foto (regra da gravidade, 3.11).
 */
class SkyMotion(private val w: Int, private val h: Int, private val photoDeg: Int = 0) {
    private val sw = w / 2
    private val sh = h / 2
    private val n2 = sw * sh
    private val s1Sky = FloatArray(n2); private val s2Sky = FloatArray(n2)
    private val s1Fix = FloatArray(n2); private val s2Fix = FloatArray(n2)
    private val bufA = FloatArray(n2); private val bufB = FloatArray(n2); private val tmp = FloatArray(n2)
    var subs = 0; private set

    /** Luz em meia resolução → contornos (log tira o clarear do céu, o passa-alta tira o fundo). */
    private fun structure(dst: FloatArray) {
        // dst chega com a luz; sai com o contorno
        for (i in 0 until n2) dst[i] = ln(dst[i] * 959f + 20f)
        dst.copyInto(tmp)
        repeat(3) { boxBlur(tmp, sw, sh, 3) }      // ~gaussiana de 3,5 px (≈ 7 px na pilha)
        for (i in 0 until n2) dst[i] -= tmp[i]
        // blur leve igual nas duas somas: a soma que gira não leva vantagem pela interpolação do giro
        boxBlur(dst, sw, sh, 1)
    }

    /** [src] leva um ponto da referência à sub-pilha (giro do céu); null = ainda sem giro. */
    fun add(l: FloatArray, src: ((Double, Double, DoubleArray) -> Unit)?) {
        for (y in 0 until sh) for (x in 0 until sw) {
            val k = ((2 * y) * w + 2 * x) * 3
            bufA[y * sw + x] = (lumAt(l, k) + lumAt(l, k + 3) + lumAt(l, k + w * 3) + lumAt(l, k + w * 3 + 3)) / 4f
        }
        structure(bufA)
        // a soma que gira lê os mesmos contornos no lugar para onde o céu foi (borda: repete a beirada)
        if (src == null) bufA.copyInto(bufB) else {
            val o = DoubleArray(2)
            for (y in 0 until sh) for (x in 0 until sw) {
                src(2.0 * x + 0.5, 2.0 * y + 0.5, o)
                val gx = ((o[0] - 0.5) / 2.0).coerceIn(0.0, sw - 1.001); val gy = ((o[1] - 0.5) / 2.0).coerceIn(0.0, sh - 1.001)
                val x0 = gx.toInt(); val y0 = gy.toInt()
                val fx = (gx - x0).toFloat(); val fy = (gy - y0).toFloat()
                val j = y0 * sw + x0
                bufB[y * sw + x] = (bufA[j] * (1 - fx) + bufA[j + 1] * fx) * (1 - fy) + (bufA[j + sw] * (1 - fx) + bufA[j + sw + 1] * fx) * fy
            }
        }
        for (i in 0 until n2) {
            val f = bufA[i]; val s = bufB[i]
            s1Fix[i] += f; s2Fix[i] += f * f
            s1Sky[i] += s; s2Sky[i] += s * s
        }
        subs++
    }

    private fun lumAt(l: FloatArray, k: Int) = (l[k] + 2f * l[k + 1] + l[k + 2]) / 4f

    var info = ""; private set

    /**
     * Mapa céu/chão em resolução cheia (1 céu, 0 chão), ou null quando não dá para decidir
     * (poucas sub-pilhas, céu quase não girou, nenhuma estrela mostrou onde é céu).
     */
    private var roofFix = 0
    /** Mapa céu/chão para o ACABAMENTO (borda colada no telhado); null = igual ao devolvido por [buildMask]. */
    var finishMask: FloatArray? = null; private set

    /** [fixLum]: brilho da pilha parada em meia resolução (sw*sh), para colar a borda no telhado. */
    fun buildMask(skyTurnDeg: Double, minSubs: Int = 4, fixLum: FloatArray? = null): FloatArray? {
        roofFix = 0; finishMask = null
        if (subs < minSubs) { info = "poucas sub-pilhas ($subs)"; return null }
        if (skyTurnDeg < 0.3) { info = "o céu girou pouco (${"%.2f".format(skyTurnDeg)}°)"; return null }
        val nn = subs.toFloat()
        val vf = bufA; val vs = bufB
        for (i in 0 until n2) {
            val mf = s1Fix[i] / nn; val ms = s1Sky[i] / nn
            vf[i] = max(0f, s2Fix[i] / nn - mf * mf)
            vs[i] = max(0f, s2Sky[i] / nn - ms * ms)
        }
        repeat(3) { boxBlur(vf, sw, sh, 2); boxBlur(vs, sw, sh, 2) }
        // ruído típico: mediana do menor dos dois
        val sample = FloatArray((n2 + 6) / 7)
        var c = 0; var i = 0
        while (i < n2 && c < sample.size) { sample[c++] = min(vf[i], vs[i]); i += 7 }
        sample.sort()
        val eps = max(1e-9f, sample[c / 2])
        // evidência por pixel: 1 céu, 2 chão, 0 sem contorno para decidir
        val ev = ByteArray(n2)
        for (p in 0 until n2) {
            val r = (vf[p] + eps) / (vs[p] + eps)
            ev[p] = when {
                r > 1.6f && vf[p] > 3 * eps -> 1
                r < 0.6f && vs[p] > 3 * eps -> 2
                else -> 0
            }
        }
        // blocos de 8 px (≈ 16 px na pilha)
        val b = 8; val bw = sw / b; val bh = sh / b; val nb = bw * bh
        val lab = ByteArray(nb)
        for (by in 0 until bh) for (bx in 0 until bw) {
            var ns = 0; var ng = 0
            for (yy in by * b until (by + 1) * b) for (xx in bx * b until (bx + 1) * b) {
                when (ev[yy * sw + xx].toInt()) { 1 -> ns++; 2 -> ng++ }
            }
            val tot = b * b
            lab[by * bw + bx] = if (ng > 0.35f * tot) 2 else if (ns > 0.35f * tot) 1 else 0
        }
        if (lab.none { it.toInt() == 1 }) { info = "nenhuma estrela mostrou onde é céu"; return null }
        // o chão (engordado 1 bloco) é barreira; o que está ligado ao céu sem atravessá-la é céu
        val barrier = BooleanArray(nb)
        for (by in 0 until bh) for (bx in 0 until bw) if (lab[by * bw + bx].toInt() == 2) {
            for (dy in -1..1) for (dx in -1..1) {
                val yy = by + dy; val xx = bx + dx
                if (yy in 0 until bh && xx in 0 until bw) barrier[yy * bw + xx] = true
            }
        }
        val skyB = BooleanArray(nb)
        val queue = IntArray(nb)
        val seen = BooleanArray(nb)
        for (start in 0 until nb) {
            if (seen[start] || barrier[start]) continue
            // um pedaço ligado: vira céu se tiver algum bloco com estrela
            var qh = 0; var qt = 0; queue[qt++] = start; seen[start] = true
            var hasSky = false
            while (qh < qt) {
                val q = queue[qh++]
                if (lab[q].toInt() == 1) hasSky = true
                val qx = q % bw; val qy = q / bw
                for ((dx, dy) in NEIGHBORS) {
                    val xx = qx + dx; val yy = qy + dy
                    if (xx !in 0 until bw || yy !in 0 until bh) continue
                    val nq = yy * bw + xx
                    if (!seen[nq] && !barrier[nq]) { seen[nq] = true; queue[qt++] = nq }
                }
            }
            if (hasSky) for (t in 0 until qt) skyB[queue[t]] = true
        }
        // devolve ao céu a faixa da barreira que não é chão de verdade
        val grown = skyB.copyOf()
        for (by in 0 until bh) for (bx in 0 until bw) if (skyB[by * bw + bx]) {
            for (dy in -1..1) for (dx in -1..1) {
                val yy = by + dy; val xx = bx + dx
                if (yy in 0 until bh && xx in 0 until bw && lab[yy * bw + xx].toInt() != 2) grown[yy * bw + xx] = true
            }
        }
        // regra da gravidade (3.11): chão de verdade fica de pé — encosta no pé da foto (prédio, torre, árvore).
        // Mancha que não chega lá é céu: solta no céu (nuvem parada, ponto parado) ou pequena na beirada de cima/lado
        // (a faixa da borda que sai da foto com o giro virava chão e saía em blocos claros, 24/12 22:32).
        // Só fica chão sem tocar o pé se for grande e encostar numa beirada (galho ou telhado entrando pelo lado).
        // Regra da nuvem (3.14): mancha grande que encosta só no lado e fica bem acima do chão de verdade é nuvem
        // clara parada (25/12 23:15: 7% da foto, encostada na beirada esquerda, 18% da altura acima dos telhados).
        // Fica chão se encostar na beirada de cima (galho, marquise) ou se descer até perto do chão (telhado pelo lado).
        // Altura medida a partir do pé da foto (giro do EXIF): d = blocos acima do pé; col = posição ao longo do pé.
        val nCol = if (photoDeg == 90 || photoDeg == 270) bh else bw
        val depth = if (photoDeg == 90 || photoDeg == 270) bw else bh
        fun colOf(qx: Int, qy: Int) = if (photoDeg == 90 || photoDeg == 270) qy else qx
        fun dOf(qx: Int, qy: Int) = when (photoDeg) { 90 -> bw - 1 - qx; 180 -> qy; 270 -> qx; else -> bh - 1 - qy }
        java.util.Arrays.fill(seen, false)
        val comp = IntArray(nb) { -1 }
        val compFoot = ArrayList<Boolean>(); val compTop = ArrayList<Boolean>(); val compTouch = ArrayList<Boolean>()
        val compSize = ArrayList<Int>()
        for (start in 0 until nb) {
            if (seen[start] || grown[start]) continue
            val id = compSize.size
            var qh = 0; var qt = 0; queue[qt++] = start; seen[start] = true
            var touches = false; var foot = false; var top = false
            while (qh < qt) {
                val q = queue[qh++]
                comp[q] = id
                val qx = q % bw; val qy = q / bw
                if (qx == 0 || qy == 0 || qx == bw - 1 || qy == bh - 1) touches = true
                val d = dOf(qx, qy)
                if (d == 0) foot = true
                if (d == depth - 1) top = true
                for ((dx, dy) in NEIGHBORS) {
                    val xx = qx + dx; val yy = qy + dy
                    if (xx !in 0 until bw || yy !in 0 until bh) continue
                    val nq = yy * bw + xx
                    if (!seen[nq] && !grown[nq]) { seen[nq] = true; queue[qt++] = nq }
                }
            }
            compFoot.add(foot); compTop.add(top); compTouch.add(touches); compSize.add(qt)
        }
        // altura do chão de verdade (o que encosta no pé) em cada coluna; -1 = sem chão nessa coluna
        val footTop = IntArray(nCol) { -1 }
        // ponto mais baixo de cada mancha solta em cada coluna
        val nComp = compSize.size
        val gap = IntArray(nComp) { Int.MAX_VALUE }
        for (q in 0 until nb) { val id = comp[q]; if (id >= 0 && compFoot[id]) {
            val qx = q % bw; val qy = q / bw; val c = colOf(qx, qy); footTop[c] = max(footTop[c], dOf(qx, qy)) } }
        for (q in 0 until nb) { val id = comp[q]; if (id >= 0 && !compFoot[id]) {
            val qx = q % bw; val qy = q / bw
            val g = dOf(qx, qy) - footTop[colOf(qx, qy)]
            if (g < gap[id]) gap[id] = g } }
        var dropped = 0; var clouds = 0
        for (id in 0 until nComp) {
            if (compFoot[id]) continue
            val big = compSize[id] >= 0.03f * nb
            val keep = compTouch[id] && big && (compTop[id] || gap[id] <= 0.06f * depth)
            if (!keep) {
                if (compTouch[id] && big) clouds++
                for (q in 0 until nb) if (comp[q] == id) grown[q] = true
                dropped += compSize[id]
            }
        }
        // meia resolução: blocos, e perto da borda céu/chão vale o pixel
        val m = tmp
        for (y in 0 until sh) for (x in 0 until sw) {
            val bx = min(bw - 1, x / b); val by = min(bh - 1, y / b)
            m[y * sw + x] = if (grown[by * bw + bx]) 1f else 0f
        }
        val near = vs   // reaproveita: distância à borda dos blocos
        for (y in 0 until sh) for (x in 0 until sw) {
            val bx = min(bw - 1, x / b); val by = min(bh - 1, y / b)
            val me = grown[by * bw + bx]
            var edge = false
            loop@ for (dy in -2..2) for (dx in -2..2) {
                val xx = bx + dx; val yy = by + dy
                if (xx in 0 until bw && yy in 0 until bh && grown[yy * bw + xx] != me) { edge = true; break@loop }
            }
            near[y * sw + x] = if (edge) 1f else 0f
        }
        for (p in 0 until n2) if (near[p] > 0f) {
            when (ev[p].toInt()) { 1 -> m[p] = 1f; 2 -> m[p] = 0f }
        }
        val mSrc = m.copyOf()   // de onde vem a soma (giro x parada): borda folgada, sem fantasma do telhado
        // borda colada no telhado (3.17): perto da borda, o chão de verdade começa onde o brilho da pilha PARADA
        // muda de repente (céu liso -> telhado/parede). O contorno da pilha que segue o céu não serve aqui: o giro
        // arrasta a beirada do telhado 15–30 px para cima (29/12 20:46: faixa clara em degrau acima das casas).
        if (fixLum != null) run {
            val vert = photoDeg == 0 || photoDeg == 180
            val nLines = if (vert) sw else sh; val len = if (vert) sh else sw
            fun idx(line: Int, t: Int): Int = when (photoDeg) {   // t = 0 no alto da foto
                90 -> line * sw + t
                180 -> (sh - 1 - t) * sw + line
                270 -> line * sw + (sw - 1 - t)
                else -> t * sw + line
            }
            fun meanL(line: Int, t0: Int, t1: Int): Float { var a = 0f; for (t in t0..t1) a += fixLum[idx(line, t)]; return a / (t1 - t0 + 1) }
            var fixed = 0
            for (line in 0 until nLines) {
                var top = -1
                for (t in 6 until len - 6) {
                    if (near[idx(line, t)] <= 0f) continue
                    val up = meanL(line, t - 5, t - 2); val dn = meanL(line, t + 2, t + 5)
                    if (abs(dn - up) > 0.12f * max(max(up, dn), 1e-6f)) { top = t; break }
                }
                if (top < 0) continue
                for (t in 0 until top) {
                    val p = idx(line, t)
                    if (near[p] > 0f && m[p] < 0.5f) { m[p] = 1f; fixed++ }
                }
            }
            roofFix = fixed
            // a emenda suave (~3 px) cai no telhado, não no céu: o chão recua 1 px perto da borda
            val d = m.copyOf(); boxBlur(d, sw, sh, 1)
            for (p in 0 until n2) if (near[p] > 0f && m[p] < 0.5f && d[p] > 0.01f) m[p] = 1f
        }
        // limpa pontinhos (maioria em 5x5), suaviza a borda (~3 px na pilha) e leva à resolução cheia (bilinear)
        fun toFull(mm: FloatArray): FloatArray {
            boxBlur(mm, sw, sh, 2)
            for (p in 0 until n2) mm[p] = if (mm[p] > 0.5f) 1f else 0f
            boxBlur(mm, sw, sh, 1); boxBlur(mm, sw, sh, 1)
            val f = FloatArray(w * h)
            for (y in 0 until h) {
                val gy = ((y - 0.5f) / 2f).coerceIn(0f, sh - 1.001f); val y0 = gy.toInt(); val ty = gy - y0
                for (x in 0 until w) {
                    val gx = ((x - 0.5f) / 2f).coerceIn(0f, sw - 1.001f); val x0 = gx.toInt(); val tx = gx - x0
                    val k = y0 * sw + x0
                    f[y * w + x] = (mm[k] * (1 - tx) + mm[k + 1] * tx) * (1 - ty) + (mm[k + sw] * (1 - tx) + mm[k + sw + 1] * tx) * ty
                }
            }
            return f
        }
        // acabamento usa a borda colada no telhado; a soma continua vindo da borda folgada
        finishMask = if (roofFix > 0) toFull(m) else null
        val full = toFull(mSrc)
        val skyFrac = full.average()
        val groundBlocks = grown.count { !it }
        info = "${(skyFrac * 100).toInt()}% céu · $groundBlocks blocos de chão" + (if (dropped > 0) " ($dropped soltos viraram céu)" else "") + (if (clouds > 0) " · $clouds nuvem(ns) parada(s) devolvida(s) ao céu" else "") + (if (roofFix > 0) " · borda colada no telhado (${roofFix * 4 / 1000} mil px)" else "")
        return full
    }

    private companion object {
        val NEIGHBORS = arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
    }
}

/** Média móvel separável (borda repetida), no próprio vetor. */
internal fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int) {
    if (r <= 0) return
    val line = FloatArray(max(w, h))
    val d = 2 * r + 1
    for (y in 0 until h) {
        val o = y * w
        var s = 0f
        for (k in -r..r) s += a[o + k.coerceIn(0, w - 1)]
        for (x in 0 until w) {
            line[x] = s / d
            s += a[o + (x + r + 1).coerceAtMost(w - 1)] - a[o + (x - r).coerceAtLeast(0)]
        }
        for (x in 0 until w) a[o + x] = line[x]
    }
    for (x in 0 until w) {
        var s = 0f
        for (k in -r..r) s += a[k.coerceIn(0, h - 1) * w + x]
        for (y in 0 until h) {
            line[y] = s / d
            s += a[(y + r + 1).coerceAtMost(h - 1) * w + x] - a[(y - r).coerceAtLeast(0) * w + x]
        }
        for (y in 0 until h) a[y * w + x] = line[y]
    }
}
