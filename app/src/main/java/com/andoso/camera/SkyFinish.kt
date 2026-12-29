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

    /** Só no computador: imagens internas do acabamento para diagnóstico. */
    var debug: ((String, FloatArray) -> Unit)? = null

    /** [m] = média linear já na cor da câmera (w*h*3), sobrescrita. null = céu pequeno demais para medir. */
    /** [satFrac]: fração das sub-pilhas em que o pixel estourou no sensor (soma parada); no chão vira branco. */
    /** [photoDeg]: giro da foto (EXIF), para saber qual beirada é o pé da foto. */
    fun render(m: FloatArray, w: Int, h: Int, sk: Sky, skyPct: Int, satFrac0: FloatArray? = null, photoDeg: Int = 0): Out? {
        val n = w * h
        // borda do estourado suave (~2 px): sem chuvisco branco onde o ruído passa e volta do limite
        val satFrac = satFrac0?.also { boxBlur(it, w, h, 2) }
        val ringInfo = flattenRings(m, w, h, sk, satFrac)
        // quanto cada pixel é "chão de dentro": 0 no céu e na faixa de ~60 px junto da borda, 1 mais para dentro.
        // Mancha pequena marcada como chão (halo da torre, beirada) não chega a 1: fica com o tratamento do céu.
        val deep = FloatArray(n) { 1f - sk.weight(it % w, it / w) }
        run {
            val r = max(8, w / 64)
            boxBlur(deep, w, h, r); boxBlur(deep, w, h, r)
            for (p in 0 until n) deep[p] = ((deep[p] - 0.5f) * 2f).coerceIn(0f, 1f)
        }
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
        // estourado não entra na medida do fundo: nuvem clara estourada fica clara (antes a grade "seguia" a nuvem,
        // tirava o brilho dela e ela virava mancha lisa esverdeada, com borda escura em volta — 25/12 23:15)
        Finishing.removeGradient(hi, w, h, sk, everywhere = true, skip = satFrac?.let { sf -> { p: Int -> sf[p] > 0.3f } })
        debug?.let { d -> d("raw", FloatArray(n * 3) { raw[it] / 4080f }); d("grad", FloatArray(n * 3) { hi[it] / 4080f }) }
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
        // brilho da cidade que estourou o sensor no céu e junto da borda (acima dos telhados): ali não há
        // informação; tirar o fundo dele deixava a cúpula amarela e, no chão, a faixa branca (25/12 21:04).
        // Fica com o céu em volta continuado para dentro (preenchimento suave a partir das bordas).
        // Luz estourada no chão de dentro continua branca (mais abaixo).
        var fillW: FloatArray? = null
        if (satFrac != null && satFrac.any { it > 0.02f }) {
            // a borda do estourado (estourou só em parte dos quadros, o sensor já perde a cor perto do limite)
            // entra junto: alargada ~4 px e qualquer estouro em 1/3 dos quadros já conta inteiro
            val satWide = satFrac.copyOf().also { boxBlur(it, w, h, 4) }
            // só área grande estourada (o clarão da cidade); luz pequena (luz da torre, poste longe) fica como está
            val big = bigSaturated(satFrac, w, h, sk, photoDeg)
            for (p in 0 until n) satWide[p] = if (big[p]) (max(satWide[p], satFrac[p]) * 3f).coerceAtMost(1f).let { if (it < 0.01f) 0f else it } else 0f
            debug?.let { d -> d("satWide", satWide); d("satFrac", satFrac.copyOf()); d("deep", deep) }
            fillW = satWide
            val filled = growFill(m, w, h) { p -> satWide[p] < 0.5f && sk.weight(p % w, p / w) > 0.5f }
            for (p in 0 until n) {
                val wt = sk.weight(p % w, p / w)
                val sv = satWide[p] * (wt + (1f - wt) * (1f - deep[p]))
                if (sv <= 0f) continue
                val k = p * 3
                for (c in 0..2) m[k + c] = m[k + c] * (1f - sv) + filled[k + c] * sv
            }
        }
        // o resto do estourado no céu (nuvem clara, lua atrás da nuvem) fica branco neutro: tirar o fundo azulado de
        // um branco puro deixava a nuvem esverdeada (25/12 23:15)
        if (satFrac != null) for (p in 0 until n) {
            val sf = satFrac[p]
            if (sf <= 0.02f) continue
            val wt = sk.weight(p % w, p / w)
            val sv = (sf * 2f).coerceAtMost(1f) * (1f - (fillW?.get(p) ?: 0f)) * (wt + (1f - wt) * (1f - deep[p]))
            if (sv <= 0f) continue
            val k = p * 3
            val lm = (m[k] + m[k + 1] + m[k + 2]) / 3f
            for (c in 0..2) m[k + c] += (lm - m[k + c]) * sv
        }
        val p16 = Finishing.percentileOf(hl, tl, 0.16f) / (bins - 1)
        val p50 = Finishing.percentileOf(hl, tl, 0.5f) / (bins - 1)
        val sigma = max(1e-5f, p50 - p16)
        calmBackgroundColor(m, w, h, sk, satFrac, deep)
        val black = max(0f, bgMean - 2.5f * sigma)
        val topS = max(black + 1e-4f, Finishing.percentileOf(hl, tl, 0.9995f) / (bins - 1))
        val kS = solveK(((bgMean - black) / (topS - black)).coerceIn(1e-5f, 0.5f), 0.13f)
        val nS = asinh(kS)
        val inv = 1f / (topS - black)
        fun curve(v: Float) = asinh(kS * ((v - black) * inv).coerceAtLeast(0f)) / nS   // sem teto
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
        val yy = FloatArray(3); val yc = FloatArray(3); val yg = FloatArray(3)
        for (p in 0 until n) {
            val k = p * 3
            val wt = sk.weight(p % w, p / w)
            for (c in 0..2) yy[c] = curve(m[k + c])
            if (wt >= 1f) {
                for (c in 0..2) out[k + c] = (yy[c].coerceIn(0f, 1f) * 4080f).roundToInt()
                continue
            }
            // parte do chão do pixel: junto da borda, a curva do céu com as luzes comprimidas (céu marcado como chão
            // por engano fica igual ao céu); mais para dentro, a curva do chão
            val ym = max(yy[0], max(yy[1], yy[2]))
            val f = if (ym > KNEE) comp.map(ym) / ym else 1f
            for (c in 0..2) { yc[c] = (yy[c] * f).coerceIn(0f, 1f); yg[c] = (asinh(kG * raw[k + c] / 4080f / gTop) / nG).coerceIn(0f, 1f) }
            val d = deep[p]
            val sw = if (satFrac != null) satFrac[p] * (1f - wt) * d else 0f
            for (c in 0..2) {
                val ground = yc[c] * (1f - d) + yg[c] * d
                var y = yy[c].coerceIn(0f, 1f) * wt + ground * (1f - wt)
                // estourado no sensor = "pelo menos isto de claro": no chão vai para o branco (não fica cinza)
                if (sw > 0f) y += (1f - y) * sw
                out[k + c] = (y * 4080f).roundToInt()
            }
        }
        val info = "fundo ${"%.4f".format(bgMean)} · ruído ${"%.4f".format(sigma)} · curva k=${"%.0f".format(kS)} · céu $skyPct%" +
            (if (gn > 200) " · chão k=${"%.0f".format(kG)}" else "") + " · anéis $ringInfo"
        val px = IntArray(n)
        // só converte para 8 bits com pontilhado (o realce já foi feito acima)
        Finishing.finish(out, w, h, sk, false, false, px)
        return Out(px, info)
    }

    /**
     * O clarão da cidade: região estourada grande (≥ 0,3% da foto), parada (estourou em ≥ 80% dos quadros) e
     * encostada no chão, em 1/4 da resolução. Não entram: luz pequena (luz da torre, um poste) nem nuvem clara
     * no meio do céu, que anda e estoura só em parte dos quadros (virava uma mancha lisa, 25/12 23:15).
     * Devolve o mapa em resolução cheia, alargado ~8 px.
     */
    private fun bigSaturated(sat: FloatArray, w: Int, h: Int, sk: Sky, photoDeg: Int): BooleanArray {
        val f = 4
        val lw = (w + f - 1) / f; val lh = (h + f - 1) / f; val ln = lw * lh
        val s = FloatArray(ln); val c = IntArray(ln); val g = IntArray(ln)
        for (y in 0 until h) for (x in 0 until w) {
            val q = (y / f) * lw + x / f
            if (sat[y * w + x] >= 0.8f) s[q] += 1f
            if (sk.weight(x, y) < 0.5f) g[q]++
            c[q]++
        }
        // célula de 4x4 quase toda estourada: os pontinhos de luz da torre (separados) não emendam no clarão
        val on = BooleanArray(ln) { c[it] > 0 && s[it] / c[it] > 0.5f }
        // chão de verdade: o ligado ao pé da foto (nuvem lenta marcada como chão no alto não conta, 25/12 23:15)
        val foot = BooleanArray(ln)
        run {
            val qq = IntArray(ln); var qh = 0; var qt = 0
            for (q in 0 until ln) {
                if (g[q] * 2 < c[q]) continue
                val qx = q % lw; val qy = q / lw
                val atFoot = when (photoDeg) { 90 -> qx == lw - 1; 180 -> qy == 0; 270 -> qx == 0; else -> qy == lh - 1 }
                if (atFoot) { foot[q] = true; qq[qt++] = q }
            }
            while (qh < qt) {
                val q = qq[qh++]; val qx = q % lw; val qy = q / lw
                for (d in 0..3) {
                    val xx = qx + intArrayOf(1, -1, 0, 0)[d]; val yy = qy + intArrayOf(0, 0, 1, -1)[d]
                    if (xx !in 0 until lw || yy !in 0 until lh) continue
                    val r = yy * lw + xx
                    if (!foot[r] && g[r] * 2 >= c[r]) { foot[r] = true; qq[qt++] = r }
                }
            }
        }
        val big = BooleanArray(ln)
        val seen = BooleanArray(ln)
        val queue = IntArray(ln)
        val minArea = (ln * 0.003f).toInt().coerceAtLeast(16)
        for (start in 0 until ln) {
            if (!on[start] || seen[start]) continue
            var qh = 0; var qt = 0; queue[qt++] = start; seen[start] = true
            var ground = false
            while (qh < qt) {
                val q = queue[qh++]; val qx = q % lw; val qy = q / lw
                if (!ground) for (d in 0..3) {
                    val xx = qx + intArrayOf(1, -1, 0, 0)[d]; val yy = qy + intArrayOf(0, 0, 1, -1)[d]
                    if (xx in 0 until lw && yy in 0 until lh && foot[yy * lw + xx]) { ground = true; break }
                }
                if (foot[q]) ground = true
                for (d in 0..3) {
                    val xx = qx + intArrayOf(1, -1, 0, 0)[d]; val yy = qy + intArrayOf(0, 0, 1, -1)[d]
                    if (xx !in 0 until lw || yy !in 0 until lh) continue
                    val r = yy * lw + xx
                    if (on[r] && !seen[r]) { seen[r] = true; queue[qt++] = r }
                }
            }
            if (qt >= minArea && ground) for (t in 0 until qt) big[queue[t]] = true
        }
        val grow = FloatArray(ln) { if (big[it]) 1f else 0f }.also { boxBlur(it, lw, lh, 2) }
        // > 0,01 e não > 0: a média corrida do borrão deixa restos de 1e-6 que viravam listras verticais
        return BooleanArray(w * h) { p -> grow[(p / w / f) * lw + (p % w) / f] > 0.01f }
    }

    /**
     * Preenche o que não é [source] crescendo a partir da borda (em 1/4 da resolução): cada pixel do buraco fica com
     * a média dos vizinhos já preenchidos, de fora para dentro; depois suaviza. O miolo fica com o tom da borda.
     */
    private fun growFill(v: FloatArray, w: Int, h: Int, source: (Int) -> Boolean): FloatArray {
        val f = 4
        val lw = (w + f - 1) / f; val lh = (h + f - 1) / f; val ln = lw * lh
        val lv = FloatArray(ln * 3); val cntS = IntArray(ln); val cntA = IntArray(ln)
        for (y in 0 until h) for (x in 0 until w) {
            val p = y * w + x; val q = (y / f) * lw + x / f
            cntA[q]++
            if (!source(p)) continue
            cntS[q]++
            for (c in 0..2) lv[q * 3 + c] += v[p * 3 + c]
        }
        val ok = BooleanArray(ln)
        for (q in 0 until ln) if (cntS[q] * 2 >= cntA[q] && cntS[q] > 0) { ok[q] = true; for (c in 0..2) lv[q * 3 + c] /= cntS[q] }
        if (ok.none { it }) return v.copyOf()
        var guard = 0
        while (ok.any { !it } && guard++ < lw + lh) {
            val add = ArrayList<Int>()
            val acc = FloatArray(3)
            for (q in 0 until ln) {
                if (ok[q]) continue
                val qx = q % lw; val qy = q / lw
                var k = 0; acc.fill(0f)
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = qx + dx; val yy = qy + dy
                    if (xx !in 0 until lw || yy !in 0 until lh) continue
                    val r = yy * lw + xx
                    if (ok[r]) { k++; for (c in 0..2) acc[c] += lv[r * 3 + c] }
                }
                if (k > 0) { for (c in 0..2) lv[q * 3 + c] = acc[c] / k; add.add(q) }
            }
            for (q in add) ok[q] = true
        }
        // suaviza o preenchido (as frentes de crescimento deixam ondas)
        val ch = Array(3) { c -> FloatArray(ln) { lv[it * 3 + c] } }
        for (c in 0..2) { boxBlur(ch[c], lw, lh, 6); boxBlur(ch[c], lw, lh, 6) }
        val out = FloatArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            val fx = ((x + 0.5f) / f - 0.5f).coerceIn(0f, lw - 1f); val fy = ((y + 0.5f) / f - 0.5f).coerceIn(0f, lh - 1f)
            val x0 = fx.toInt().coerceAtMost(max(0, lw - 2)); val y0 = fy.toInt().coerceAtMost(max(0, lh - 2))
            val x1 = minOf(x0 + 1, lw - 1); val y1 = minOf(y0 + 1, lh - 1)
            val tx = fx - x0; val ty = fy - y0
            val p = (y * w + x) * 3
            for (c in 0..2) {
                val a = ch[c]
                out[p + c] = (a[y0 * lw + x0] * (1 - tx) + a[y0 * lw + x1] * tx) * (1 - ty) + (a[y1 * lw + x0] * (1 - tx) + a[y1 * lw + x1] * tx) * ty
            }
        }
        return out
    }

    /**
     * Anéis em volta do centro (27/12): a correção de vinheta deixa o meio ~7% escuro, as bordas ~4% e os cantos
     * até ~20% claros, com degraus perto de 30%, 60% e 80% do raio. Igual em 5 capturas de noites e direções
     * diferentes (é da lente/correção, não do céu), só a força muda (0,3 a 1,7x: parte é preto do sensor
     * multiplicado pela vinheta). O realce do céu escuro transformava isso em anéis e cantos claros.
     * Com quase tudo céu, o perfil é medido na própria foto (mediana por anel, tirado o degradê reto da cidade);
     * com chão na foto (a luz perto do horizonte enganaria os anéis de baixo), usa a forma medida e só a força
     * sai da foto. Raio: do centro da imagem até o canto = 1.
     */
    /** Primeiro anel (de 50) que segue a forma da lente em vez da medida: 40 = 80% do raio. */
    private const val RING_CUT = 40
    private val RING_SHAPE = floatArrayOf(
        -0.0711f, -0.0713f, -0.0714f, -0.0720f, -0.0726f, -0.0717f, -0.0698f, -0.0678f, -0.0655f, -0.0623f,
        -0.0584f, -0.0538f, -0.0485f, -0.0432f, -0.0388f, -0.0346f, -0.0303f, -0.0270f, -0.0251f, -0.0236f,
        -0.0214f, -0.0180f, -0.0139f, -0.0089f, -0.0031f, 0.0037f, 0.0113f, 0.0197f, 0.0286f, 0.0348f,
        0.0350f, 0.0334f, 0.0347f, 0.0374f, 0.0391f, 0.0396f, 0.0396f, 0.0397f, 0.0392f, 0.0406f,
        0.0483f, 0.0580f, 0.0662f, 0.0777f, 0.0931f, 0.1109f, 0.1325f, 0.1561f, 0.1780f, 0.1970f)

    private fun flattenRings(m: FloatArray, w: Int, h: Int, sk: Sky, satFrac: FloatArray?): String {
        val nb = RING_SHAPE.size
        val f = 4
        val lw = w / f; val lh = h / f; val ln = lw * lh
        val cx = w / 2.0; val cy = h / 2.0; val half = kotlin.math.hypot(cx, cy)
        val lum = FloatArray(ln); val ok = BooleanArray(ln); val rc = FloatArray(ln)
        for (q in 0 until ln) {
            val qx = q % lw; val qy = q / lw
            var s = 0f; var k = 0
            for (yy in qy * f until qy * f + f) for (xx in qx * f until qx * f + f) {
                val p = yy * w + xx
                if (sk.weight(xx, yy) < 0.5f || (satFrac != null && satFrac[p] > 0.02f)) continue
                val i = p * 3; s += m[i] + 2f * m[i + 1] + m[i + 2]; k++
            }
            rc[q] = (kotlin.math.hypot(qx * f + f / 2.0 - cx, qy * f + f / 2.0 - cy) / half).toFloat()
            if (k * 2 >= f * f && s > 0f) { lum[q] = s / (4f * k); ok[q] = true }
        }
        val nOk = ok.count { it }
        if (nOk < ln / 4) return "-"
        val free = nOk >= ln * 0.85
        fun bin(r: Float) = (r * nb).toInt().coerceIn(0, nb - 1)
        fun interp(t: FloatArray, r: Float): Float {
            val x = (r * nb - 0.5f).coerceIn(0f, nb - 1f); val i = x.toInt().coerceAtMost(nb - 2); val u = x - i
            return t[i] * (1 - u) + t[i + 1] * u
        }
        val ring = FloatArray(nb)
        // degradê reto (a cidade de um lado) e anéis medidos juntos, 3 voltas
        val pl = DoubleArray(3)
        val wts = FloatArray(ln) { if (ok[it]) 1f else 0f }
        var amp = 0f
        repeat(3) {
            // plano: lum/(1+anel) = a + b·x + c·y (resistente: célula fora de 2,5 desvios sai)
            repeat(3) {
                val ata = Array(3) { DoubleArray(3) }; val atb = DoubleArray(3)
                for (q in 0 until ln) {
                    if (wts[q] <= 0f) continue
                    val x = (q % lw) / (lw - 1.0) * 2 - 1; val y = (q / lw) / (lh - 1.0) * 2 - 1
                    val b = doubleArrayOf(1.0, x, y); val v = lum[q] / (1f + interp(ring, rc[q]))
                    for (i in 0..2) { atb[i] += b[i] * v; for (j in 0..2) ata[i][j] += b[i] * b[j] }
                }
                val c = Finishing.solveN(ata, atb) ?: return "-"
                c.copyInto(pl)
                val res = ArrayList<Float>()
                for (q in 0 until ln) if (ok[q]) {
                    val x = (q % lw) / (lw - 1.0) * 2 - 1; val y = (q / lw) / (lh - 1.0) * 2 - 1
                    res += (lum[q] / (1f + interp(ring, rc[q])) - (pl[0] + pl[1] * x + pl[2] * y)).toFloat()
                }
                val ad = res.map { kotlin.math.abs(it) }.sorted()[res.size / 2] * 1.4826f
                var j = 0
                for (q in 0 until ln) if (ok[q]) { wts[q] = if (kotlin.math.abs(res[j]) <= 2.5f * ad) 1f else 0f; j++ }
            }
            val ratio = FloatArray(ln)
            for (q in 0 until ln) if (ok[q]) {
                val x = (q % lw) / (lw - 1.0) * 2 - 1; val y = (q / lw) / (lh - 1.0) * 2 - 1
                ratio[q] = (lum[q] / (pl[0] + pl[1] * x + pl[2] * y).coerceAtLeast(1e-9)).toFloat()
            }
            if (free) {
                // mediana por anel; anel com pouco céu fica com o vizinho
                val lists = Array(nb) { ArrayList<Float>() }
                for (q in 0 until ln) if (ok[q]) lists[bin(rc[q])] += ratio[q]
                val med = FloatArray(nb) { Float.NaN }
                // abaixo da mediana (30%): estrela, Via Láctea e o clarão junto da borda só clareiam, não puxam o anel
                for (b in 0 until nb) if (lists[b].size >= 20) { val s = lists[b].sorted(); med[b] = s[(s.size * 0.3f).toInt()] }
                for (b in 0 until nb) if (med[b].isNaN()) med[b] = (1 until nb).asSequence().flatMap { d -> sequenceOf(b - d, b + d) }
                    .firstOrNull { it in 0 until nb && !med[it].isNaN() }?.let { med[it] } ?: 1f
                val all = (0 until ln).filter { ok[it] }.map { ratio[it] }.sorted()
                val norm = all[(all.size * 0.3f).toInt()]
                for (b in 0 until nb) ring[b] = (med[b] / norm - 1f).coerceIn(-0.3f, 0.5f)
                // além de 80% do raio só sobram os 4 cantos, onde o brilho da cidade, a nuvem e o reflexo de poste
                // enganam a medida (29/12 03:41: cantos a +38%, moldura clara com cantos escuros). Ali segue a forma
                // conhecida da lente, emendada no último anel medido.
                val off = ring[RING_CUT - 1] - RING_SHAPE[RING_CUT - 1]
                for (b in RING_CUT until nb) ring[b] = RING_SHAPE[b] + off
            } else {
                // só a força da forma medida: mínimos quadrados de (razão - 1) contra a forma
                var sxy = 0.0; var sxx = 0.0
                for (q in 0 until ln) if (ok[q] && wts[q] > 0f) { val s = interp(RING_SHAPE, rc[q]); sxy += s * (ratio[q] - 1.0); sxx += s * s }
                // com chão e nuvem a força sai menos certa: no máximo a força típica (1x), para não exagerar
                amp = if (sxx > 0) (sxy / sxx).toFloat().coerceIn(0f, 1f) else 0f
                for (b in 0 until nb) ring[b] = RING_SHAPE[b] * amp
            }
        }
        for (y in 0 until h) for (x in 0 until w) {
            val r = (kotlin.math.hypot(x + 0.5 - cx, y + 0.5 - cy) / half).toFloat()
            val g = 1f / (1f + interp(ring, r))
            val i = (y * w + x) * 3
            m[i] *= g; m[i + 1] *= g; m[i + 2] *= g
        }
        debug?.let { d -> d("ring", FloatArray(nb) { ring[it] }) }
        val lo = ring.minOrNull() ?: 0f; val hi = ring.maxOrNull() ?: 0f
        return (if (free) "medidos" else "forma x${"%.1f".format(amp)}") + " (${"%+.0f".format(lo * 100)}%..${"%+.0f".format(hi * 100)}%)"
    }

    /**
     * Manchas de cor do fundo (verde/roxo de ~100–300 px, 26 e 27/12): o fundo já sai neutro em média, mas sobra
     * cor em manchas médias (ruído de cor que a soma não apaga, névoa iluminada) que o realce forte do céu escuro
     * aumenta muito. Aqui a cor do fundo em escala média (~64 px) é tirada do céu; o que tem brilho próprio
     * acima do fundo (nebulosa, miolo da Via Láctea) é protegido, e estrela não muda (ela é pequena demais para
     * pesar na média de 64 px). O brilho não muda: só a diferença entre as cores.
     */
    private fun calmBackgroundColor(m: FloatArray, w: Int, h: Int, sk: Sky, satFrac: FloatArray?, deep: FloatArray) {
        val f = 8
        val lw = (w + f - 1) / f; val lh = (h + f - 1) / f; val ln = lw * lh
        val sum = FloatArray(ln * 3); val cn = FloatArray(ln)
        for (y in 0 until h) for (x in 0 until w) {
            val p = y * w + x
            if (sk.weight(x, y) < 0.5f || (satFrac != null && satFrac[p] > 0.3f)) continue
            val q = (y / f) * lw + x / f; val k = p * 3
            sum[q * 3] += m[k]; sum[q * 3 + 1] += m[k + 1]; sum[q * 3 + 2] += m[k + 2]; cn[q] += 1f
        }
        val valid = (0 until ln).count { cn[it] >= f * f / 4 }
        if (valid < ln / 4) return
        // média das células com céu; célula sem céu fica com zero (não puxa nada depois do borrão: pesos)
        val lum = FloatArray(ln); val d = Array(3) { FloatArray(ln) }; val wgt = FloatArray(ln)
        for (q in 0 until ln) {
            if (cn[q] < f * f / 4) continue
            val r = sum[q * 3] / cn[q]; val g = sum[q * 3 + 1] / cn[q]; val b = sum[q * 3 + 2] / cn[q]
            val l = (r + g + b) / 3f
            lum[q] = l; d[0][q] = r - l; d[1][q] = g - l; d[2][q] = b - l; wgt[q] = 1f
        }
        // mediana 3x3 antes do borrão: estrela brilhante numa célula não vira mancha
        for (c in 0..2) {
            val src = d[c].copyOf(); val nb = FloatArray(9)
            for (y in 0 until lh) for (x in 0 until lw) {
                var n = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = (x + dx).coerceIn(0, lw - 1); val yy = (y + dy).coerceIn(0, lh - 1)
                    if (wgt[yy * lw + xx] > 0f) nb[n++] = src[yy * lw + xx]
                }
                if (n > 0) { nb.sort(0, n); d[c][y * lw + x] = nb[n / 2] }
            }
        }
        val lumB = FloatArray(ln) { lum[it] * wgt[it] }; val wB = wgt.copyOf()
        for (c in 0..2) for (q in 0 until ln) d[c][q] *= wgt[q]
        for (pass in 0 until 2) {
            boxBlur(wB, lw, lh, 4); boxBlur(lumB, lw, lh, 4); for (c in 0..2) boxBlur(d[c], lw, lh, 4)
        }
        for (q in 0 until ln) { val ww = wB[q]; if (ww > 1e-3f) { lumB[q] /= ww; for (c in 0..2) d[c][q] /= ww } else { lumB[q] = 0f; for (c in 0..2) d[c][q] = 0f } }
        // proteção: brilho próprio em escala média bem acima do vaivém do fundo (mediana + 3 desvios)
        val ls = (0 until ln).filter { wgt[it] > 0f }.map { lumB[it] }.sorted()
        val lmed = ls[ls.size / 2]
        val dev = ls.map { kotlin.math.abs(it - lmed) }.sorted().let { it[it.size / 2] * 1.4826f }.coerceAtLeast(1e-6f)
        val keep = FloatArray(ln) { (((lumB[it] - lmed) / dev - 3f) / 4f).coerceIn(0f, 1f) }
        for (y in 0 until h) {
            val fy = ((y + 0.5f) / f - 0.5f).coerceIn(0f, lh - 1f); val y0 = fy.toInt().coerceAtMost(max(0, lh - 2)); val y1 = minOf(y0 + 1, lh - 1); val ty = fy - y0
            for (x in 0 until w) {
                val p = y * w + x
                val wt = sk.weight(x, y) * (1f - deep[p])
                if (wt <= 0f) continue
                val fx = ((x + 0.5f) / f - 0.5f).coerceIn(0f, lw - 1f); val x0 = fx.toInt().coerceAtMost(max(0, lw - 2)); val x1 = minOf(x0 + 1, lw - 1); val tx = fx - x0
                fun bil(a: FloatArray) = (a[y0 * lw + x0] * (1 - tx) + a[y0 * lw + x1] * tx) * (1 - ty) + (a[y1 * lw + x0] * (1 - tx) + a[y1 * lw + x1] * tx) * ty
                val s = wt * (1f - bil(keep))
                if (s <= 0f) continue
                val k = p * 3
                for (c in 0..2) m[k + c] = (m[k + c] - s * bil(d[c])).coerceAtLeast(0f)
            }
        }
        debug?.let { dd -> dd("calmKeep", FloatArray(w * h) { p -> keep[((p / w) / f).coerceAtMost(lh - 1) * lw + ((p % w) / f).coerceAtMost(lw - 1)] }) }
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
