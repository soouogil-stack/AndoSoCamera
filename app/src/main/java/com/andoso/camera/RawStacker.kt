package com.andoso.camera

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Sub-pilha RAW: soma alguns segundos de quadros RAW do sensor (1/3 s cada) já juntando cada
 * bloco 2x2 da matriz de cores num pixel colorido (meia resolução, sem interpolação).
 * Em ~3 s as estrelas andam menos de 1 pixel, então não precisa alinhar aqui dentro.
 */
class RawSub(val w: Int, val h: Int) {
    val sum = IntArray(w * h * 3)
    var count = 0; private set
    private var row0 = ShortArray(0)
    private var row1 = ShortArray(0)

    /** [chanAt] = canal (0 R, 1 G, 2 B) de cada posição do bloco 2x2: (0,0) (1,0) (0,1) (1,1). */
    fun add(img: Image, chanAt: IntArray) {
        if (img.format != ImageFormat.RAW_SENSOR) return
        val iw = img.width; val ih = img.height
        if (iw / 2 != w || ih / 2 != h) return
        val p = img.planes[0]
        val sb = p.buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val rowShorts = p.rowStride / 2
        if (row0.size < iw) { row0 = ShortArray(iw); row1 = ShortArray(iw) }
        val c00 = chanAt[0]; val c10 = chanAt[1]; val c01 = chanAt[2]; val c11 = chanAt[3]
        for (by in 0 until h) {
            val y = by * 2
            sb.position(y * rowShorts); sb.get(row0, 0, iw)
            sb.position((y + 1) * rowShorts); sb.get(row1, 0, iw)
            val base = by * w * 3
            for (bx in 0 until w) {
                val x = bx * 2
                val o = base + bx * 3
                sum[o + c00] += row0[x].toInt() and 0xFFFF
                sum[o + c10] += row0[x + 1].toInt() and 0xFFFF
                sum[o + c01] += row1[x].toInt() and 0xFFFF
                sum[o + c11] += row1[x + 1].toInt() and 0xFFFF
            }
        }
        count++
    }

    /** Mesmo que [add], a partir de um RAW já em memória (refazer uma captura no computador a partir dos DNGs). */
    fun addRaw(src: ShortArray, iw: Int, ih: Int, rowShorts: Int, chanAt: IntArray) {
        if (iw / 2 != w || ih / 2 != h) return
        val c00 = chanAt[0]; val c10 = chanAt[1]; val c01 = chanAt[2]; val c11 = chanAt[3]
        for (by in 0 until h) {
            val r0 = by * 2 * rowShorts; val r1 = r0 + rowShorts
            val base = by * w * 3
            for (bx in 0 until w) {
                val x = bx * 2
                val o = base + bx * 3
                sum[o + c00] += src[r0 + x].toInt() and 0xFFFF
                sum[o + c10] += src[r0 + x + 1].toInt() and 0xFFFF
                sum[o + c01] += src[r1 + x].toInt() and 0xFFFF
                sum[o + c11] += src[r1 + x + 1].toInt() and 0xFFFF
            }
        }
        count++
    }

    fun reset() { sum.fill(0); count = 0 }
}

/**
 * O que o empilhamento RAW precisa saber da câmera: preto, faixa, ganhos de cor, vinheta, matriz de cor e
 * distância focal. No celular vem do Camera2 ([fromCamera]); no computador, das etiquetas dos DNGs guardados.
 */
class RawSetup(
    val chanAt: IntArray,
    val black: FloatArray,
    val range: Float,
    val gains: FloatArray,
    val shade: Array<FloatArray>?,
    val shadeW: Int,
    val shadeH: Int,
    val lensCurve: DoubleArray?,
    val ccm: FloatArray,
    val fFull: Double,
    val cxFull: Double,
    val cyFull: Double
) {
    companion object {
        fun fromCamera(ch: CameraCharacteristics, result: TotalCaptureResult?): RawSetup {
            val chanAt: IntArray = when (ch.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0) {
                1 -> intArrayOf(1, 0, 2, 1)   // GRBG
                2 -> intArrayOf(1, 2, 0, 1)   // GBRG
                3 -> intArrayOf(2, 1, 1, 0)   // BGGR
                else -> intArrayOf(0, 1, 1, 2) // RGGB
            }
            val black = FloatArray(3)
            val pat = ch.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            val dyn = result?.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
            val pos = arrayOf(intArrayOf(0, 0), intArrayOf(1, 0), intArrayOf(0, 1), intArrayOf(1, 1))
            for (i in 0..3) {
                val b = dyn?.getOrNull(i) ?: pat?.getOffsetForIndex(pos[i][0], pos[i][1])?.toFloat() ?: 64f
                black[chanAt[i]] += b
            }
            val white = (result?.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
                ?: ch.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
            val range = max(1f, white - black[0])
            val gains = FloatArray(3) { 1f }
            result?.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { g ->
                gains[0] = g.red; gains[1] = (g.greenEven + g.greenOdd) / 2f; gains[2] = g.blue
            }
            var shade: Array<FloatArray>? = null
            var shadeW = 0; var shadeH = 0
            result?.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { m ->
                shadeW = m.columnCount; shadeH = m.rowCount
                // canais do mapa: 0 R, 1 G par, 2 G ímpar, 3 B. Força total e por cor: medido num DNG de fundo liso
                // (22/12), o mapa cheio deixa as três cores iguais; o que sobra é só brilho, tirado pela curva da lente.
                val cnt = shadeW * shadeH
                val r = FloatArray(cnt); val g = FloatArray(cnt); val b = FloatArray(cnt)
                for (k in 0 until cnt) {
                    val col = k % shadeW; val row = k / shadeW
                    r[k] = m.getGainFactor(0, col, row)
                    g[k] = (m.getGainFactor(1, col, row) + m.getGainFactor(2, col, row)) / 2f
                    b[k] = m.getGainFactor(3, col, row)
                }
                shade = arrayOf(r, g, b)
            }
            // Sobra de vinheta depois do mapa do celular (o fabricante corrige só parte): curva medida por lente
            // em fotos de fundo liso (DNG, 22/12). r = distância ao centro / meia diagonal.
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            val arr = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val lensCurve = if (shade == null || facing != CameraCharacteristics.LENS_FACING_BACK || arr == null) null
            else lensCurveFor(arr.width, arr.height)
            val ccm = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            result?.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { t ->
                for (r in 0..2) for (c in 0..2) ccm[r * 3 + c] = t.getElement(c, r).toFloat()
            }
            val intr = ch.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
            val pix = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val phys = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val foc = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val geo = if (foc != null && phys != null && pix != null && phys.width > 0f) foc / (phys.width / pix.width) else 0f
            val useIntr = intr != null && intr.size >= 4 && geo > 0f && intr[0] > geo * 0.7f && intr[0] < geo * 1.3f
            return RawSetup(chanAt, black, range, gains, shade, shadeW, shadeH, lensCurve, ccm,
                if (useIntr) intr!![0].toDouble() else geo.toDouble(),
                if (useIntr) intr!![2].toDouble() else -1.0,
                if (useIntr) intr!![3].toDouble() else -1.0)
        }

        /** Curva da sobra de vinheta medida para cada lente (pelo tamanho do sensor). */
        fun lensCurveFor(pw: Int, ph: Int): DoubleArray? = when {
            pw == 4096 && ph == 3072 -> doubleArrayOf(-1.2814, 1.6530, -0.8557)   // 1x
            pw == 4080 && ph == 3060 -> doubleArrayOf(-0.9971, 1.1006, -0.4849)   // 0,5x
            else -> null
        }
    }
}

/**
 * Empilhamento do céu em RAW: dados puros do sensor, sem a redução de ruído do celular (que apaga
 * estrelas fracas) e com muito mais precisão que os 8 bits do JPEG/YUV. As sub-pilhas são alinhadas
 * pelas estrelas e somadas em ponto flutuante; a cor (balanço de branco + matriz da câmera) e o realce
 * só entram no fim. Resultado em meia resolução (~6 MP), salvo como JPG comum.
 */
class RawStacker(
    setup: RawSetup,
    private val exifOrientation: Int,
    private val horizon: Float
) {
    constructor(ch: CameraCharacteristics, result: TotalCaptureResult?, exifOrientation: Int, horizon: Float) :
        this(RawSetup.fromCamera(ch, result), exifOrientation, horizon)

    /** Relógio das sub-pilhas (ms). No celular é a hora; no computador, a hora de cada quadro guardado. */
    var clock: () -> Long = { System.currentTimeMillis() }
    /** Só no computador: recebe imagens internas (mapa céu/chão, somas) para diagnóstico. No celular fica nulo. */
    var debug: ((String, FloatArray) -> Unit)? = null

    var w = 0; private set
    var h = 0; private set
    var added = 0; private set
    var rejected = 0; private set
    var lastInfo = ""; private set
    /** Sub-pilhas sem estrelas medidas (nuvem): seguiram a previsão ou ficaram de fora. */
    var cloudySubs = 0; private set
    /** Mais da metade sem estrelas: o resultado não representa uma noite limpa. */
    val mostlyCloudy get() = added + rejected >= 4 && cloudySubs * 2 > added + rejected

    /** Canal de cada posição do bloco 2x2. */
    val chanAt: IntArray = setup.chanAt
    private val black = setup.black.copyOf()   // preto somado por canal num bloco (G tem 2 pixels)
    private val range: Float = setup.range
    private val gains = setup.gains.copyOf()
    private val ccm = setup.ccm.copyOf()

    private var acc: FloatArray? = null
    private var cnt: ShortArray? = null
    private var lin: FloatArray? = null
    private var det: IntArray? = null
    private var sky: SkyRegion? = null
    /** Horizonte automático: céu e chão decididos pixel a pixel pelo movimento (3.10), não por uma linha reta. */
    private val motionMode = horizon < 0f
    private var motion: SkyMotion? = null
    /** Soma parada (sem girar): é o chão no fim. */
    private var accFix: FloatArray? = null
    private var fixN = 0
    private var satBuf: BooleanArray? = null
    private var rawCopy: FloatArray? = null
    /** Em quantas sub-pilhas cada pixel (soma parada) estourou: no fim vira branco no chão. */
    private var satCnt: ShortArray? = null
    private var ref: List<Star>? = null
    private var refTime = 0L
    private var lastGood: Rigid? = null
    private var lastGoodMin = 0.0
    private var subIndex = 0
    private var hotA: BooleanArray? = null
    private var hot: BooleanArray? = null
    var horizonUsed = 0f; private set

    // --- geometria da lente: para alinhar girando a "esfera do céu" (cantos sem vírgula) ---
    private val fFull: Double
    private val cxFull: Double
    private val cyFull: Double
    private var fpx = 0.0; private var ccx = 0.0; private var ccy = 0.0
    private var lastGoodQ: DoubleArray? = null
    /** Minuto da medida que gerou [lastGoodQ] (o giro e o momento andam sempre juntos). */
    private var lastGoodQMin = 0.0
    /** O céu gira em volta do polo 360° por dia sideral = 0,2507° por minuto, para qualquer lado que se aponte. */
    private val SKY_DEG_PER_MIN = 0.2507
    /** Primeira medida boa pela esfera: serve de régua quando o celular levou uma pancada logo depois do 1º quadro. */
    private var anchorQ: DoubleArray? = null
    private var anchorMin = 0.0
    /** Último giro usado na soma (medido ou previsto): é quanto o céu girou para o mapa céu/chão. */
    private var lastUsedQ: DoubleArray? = null
    /** Ângulo (graus) do giro que leva a medida [a] até a [b]. */
    private fun relAngle(a: DoubleArray, b: DoubleArray): Double {
        val d = abs(a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]).coerceAtMost(1.0)
        return Math.toDegrees(2 * kotlin.math.acos(d))
    }
    /** O giro bate com a velocidade do céu desde o 1º quadro — ou desde a primeira medida boa
     *  (uma pancada no celular logo no começo soma um giro fixo em todas as medidas: 24/12 04:11). */
    private fun rateOk(sp: DoubleArray, ang: Double, minutes: Double): Boolean {
        val e = SKY_DEG_PER_MIN * minutes
        // folga de 25% (mínimo 0,02°): antes o mínimo era 0,05°, e no começo isso deixava passar 0,08° quando o
        // esperado era 0,125° (luzes paradas puxando a medida, 24/12 22:45) — e o app seguia essa velocidade errada
        if (abs(ang - e) <= maxOf(0.02, 0.25 * e)) return true
        val aq = anchorQ ?: return false
        val dt = minutes - anchorMin
        if (dt < 0.5) return false   // antes disso um giro parado (telhado) e o do céu ainda ficam perto demais
        val er = SKY_DEG_PER_MIN * dt
        return abs(relAngle(aq, sp) - er) <= maxOf(0.03, 0.25 * er)
    }
    var sphereUsed = 0; private set

    // --- pontos parados (luz de poste, grade, fio): não são estrelas ---
    private var firstRaw: List<Star>? = null
    private var stillCount: IntArray? = null
    private val fixedPts = ArrayList<Star>()

    /** Correção de vinheta do sensor (o RAW vem sem ela): ganhos por canal numa grade pequena. */
    private var shade: Array<FloatArray>? = setup.shade
    private var shadeW = setup.shadeW; private var shadeH = setup.shadeH
    /** Coeficientes da sobra de vinheta da lente: brilho relativo p(r) = 1 + a r² + b r⁴ + c r⁶. */
    private var lensCurve: DoubleArray? = setup.lensCurve
    private var lensGain: FloatArray? = null

    init {
        fFull = setup.fFull; cxFull = setup.cxFull; cyFull = setup.cyFull
        AppLog.i("raw", "CFA ${chanAt.joinToString()} · preto ${black.joinToString { "%.0f".format(it) }} · " +
            "faixa ${"%.0f".format(range)} · ganhos ${gains.joinToString { "%.2f".format(it) }} · " +
            (if (shade != null) "vinheta ${shadeW}x$shadeH" else "sem mapa de vinheta") +
            (if (lensCurve != null) " · curva da lente medida" else ""))
    }

    /** Uma sub-pilha pronta: normaliza, tira pixels quentes, acha estrelas, alinha e soma. */
    fun add(sub: RawSub): Boolean {
        if (sub.count == 0) return false
        val t0 = System.currentTimeMillis()
        if (acc == null) {
            w = sub.w; h = sub.h
            acc = FloatArray(w * h * 3); cnt = ShortArray(w * h); lin = FloatArray(w * h * 3); det = IntArray(w * h)
            if (motionMode) { motion = SkyMotion(w, h, Storage.degreesFromExif(exifOrientation)); accFix = FloatArray(w * h * 3) }
            // RAW somado em blocos 2x2: metade da resolução, metade da distância focal em pixels
            fpx = fFull / 2.0
            ccx = if (cxFull > 0) cxFull / 2.0 else w / 2.0
            ccy = if (cyFull > 0) cyFull / 2.0 else h / 2.0
            if (fpx < 0.3 * w || fpx > 3.0 * w) fpx = 0.0
        }
        if (sub.w != w || sub.h != h) { rejected++; return false }
        val l = lin!!; val s = sub.sum; val n = sub.count.toFloat()
        // linear 0..1 (G tem dois pixels por bloco) com o balanço de branco. Luz estourada no sensor fica no
        // teto de todas as cores (o do canal de menor ganho): sem isso o balanço multiplica o vermelho e o azul
        // e o branco estourado vira magenta (DNG das luzes da cidade, 23/12)
        val top = minOf(gains[0], minOf(gains[1], gains[2]))
        for (c in 0..2) {
            val div = n * range * (if (c == 1) 2f else 1f)
            val bl = n * black[c]
            val g = gains[c]
            var i = c
            while (i < l.size) { l[i] = min((s[i] - bl) / div * g, top); i += 3 }
        }
        // estourado continua branco depois da vinheta (que multiplica cada cor por um valor): sem isso as luzes
        // estouradas da cidade viravam manchas lilás no acabamento sem corte (simulação de 24/12)
        val sat = satBuf?.takeIf { it.size == w * h } ?: BooleanArray(w * h).also { satBuf = it }
        for (p in 0 until w * h) { val k = p * 3; sat[p] = l[k] >= top || l[k + 1] >= top || l[k + 2] >= top }
        applyShading(l)
        applyLensCurve(l)
        for (p in 0 until w * h) if (sat[p]) { val k = p * 3; val mx = max(l[k], max(l[k + 1], l[k + 2])); l[k] = mx; l[k + 1] = mx; l[k + 2] = mx }
        if (sky == null) {
            horizonUsed = if (horizon < 0f) HorizonAuto.detect(w, h, exifOrientation, forStars = true) { x, y -> lum(l, (y * w + x) * 3) * 8f } else horizon
            sky = SkyRegion(w, h, exifOrientation, horizonUsed)
        }
        // o chão (soma parada) fica com os pixels originais: consertar "pixel quente" ali só apagava luzes da cidade
        // (8 mil no chão em 25/12). Pixel quente atrapalha só no céu, onde a soma gira e ele viraria risco.
        val lRaw = if (accFix != null) (rawCopy?.takeIf { it.size == l.size } ?: FloatArray(l.size).also { rawCopy = it }).also { l.copyInto(it) } else null
        trackHot(l)
        fixHot(l)
        val all = detectStars(l)
        val shape = lastShape
        val r0 = ref
        // a base fica guardada até o quadro seguinte confirmar que ela não saiu tremida (toque no botão,
        // celular escorregando): base tremida deslocava a referência e o app recusava os quadros bons (26/12 04:20)
        val pb = pendL
        if (r0 != null && pb != null) {
            val ps = pendShape
            if (!ps.isNaN() && !shape.isNaN() && ps > SHAKE_MIN_PX && ps > SHAKE_RATIO * shape) {
                pendL = null; pendRaw = null; pendSat = null
                added--; rejected++
                AppLog.i("raw", "quadro base tremido (estrelas de ${"%.1f".format(ps)} px contra ${"%.1f".format(shape)} px): " +
                    "deixado de fora, este vira a base")
                setBase(all, l, lRaw, shape, sat)
                AppLog.i("raw", "sub ${added + rejected}: ${sub.count} quadros · $lastInfo · ${System.currentTimeMillis() - t0} ms")
                return true
            }
            if (!ps.isNaN() && !shape.isNaN() && shape > SHAKE_MIN_PX && shape > SHAKE_RATIO * ps) {
                rejected++
                lastInfo = "tremido (estrelas de ${"%.1f".format(shape)} px contra ${"%.1f".format(ps)} px), deixado de fora"
                AppLog.i("raw", "sub ${added + rejected}: ${sub.count} quadros · $lastInfo · ${System.currentTimeMillis() - t0} ms")
                return true
            }
            flushBase()
        } else if (r0 != null && !shape.isNaN() && goodShapes.size >= 2) {
            // tremida no meio da captura: estrelas bem maiores que nos quadros bons
            val med = goodShapes.sorted()[goodShapes.size / 2]
            if (shape > SHAKE_MIN_PX && shape > SHAKE_RATIO * med) {
                rejected++
                lastInfo = "tremido (estrelas de ${"%.1f".format(shape)} px contra ${"%.1f".format(med)} px), deixado de fora"
                AppLog.i("raw", "sub ${added + rejected}: ${sub.count} quadros · $lastInfo · ${System.currentTimeMillis() - t0} ms")
                return true
            }
        }
        if (r0 == null) {
            setBase(all, l, lRaw, shape, sat)
        } else {
            if (!shape.isNaN() && goodShapes.size < 12) goodShapes += shape
            val minutes = (clock() - refTime) / 60000.0
            markFixed(all, minutes)
            val stars = withoutFixed(all)
            val r = withoutFixed(r0)
            val est = if (stars.size >= 4 && r.size >= 4) StarAlign.estimate(r, stars) else null
            var t = est?.takeIf { StarAlign.plausible(it, w, h, minutes) }
            var warp: Warp? = null
            var how = ""
            if (t != null) {
                val sp = sphereFit(r, stars, t)
                val ang = sp?.let { Math.toDegrees(2 * kotlin.math.acos(kotlin.math.abs(it[0]).coerceAtMost(1.0))) }
                // o céu gira 0,25° por minuto, para qualquer lado que se aponte: dá para conferir a medida
                if (ang != null && ang > 0.05 + 0.32 * minutes) { t = null; how = "giro rápido demais" }
                else if (minutes >= 1.0 && ang != null && ang < 0.1 * minutes) { t = null; how = "parado (agarrou no chão?)" }
                else if (minutes >= 1.0 && ang == null && rigidMove(t) < 1.5 * minutes) { t = null; how = "parado (agarrou no chão?)" }
                // a velocidade do céu é conhecida (0,25°/min): medida muito fora dela é falsa, mesmo no começo
                // (ex.: 0,02° quando o esperado era 0,11° = agarrou o telhado; antes o app aprendia a velocidade
                // com essas primeiras medidas erradas e depois recusava as certas — riscos em 23/12 21:35)
                else if (ang != null && sp != null && minutes >= 0.25 && !rateOk(sp, ang, minutes)) {
                    t = null; how = "giro fora da velocidade do céu (${"%.2f".format(ang)}°, esperado ${"%.2f".format(SKY_DEG_PER_MIN * minutes)}°)"
                }
                else if (sp != null) {
                    warp = SphereWarp(quatToMat(sp), fpx, ccx, ccy); lastGoodQ = sp; lastGoodQMin = minutes; lastUsedQ = sp
                    if (anchorQ == null && minutes > 0.1) { anchorQ = sp; anchorMin = minutes }
                    sphereUsed++; how = "esfera · ${"%.2f".format(ang)}°"
                }
                // alinhamento simples (sem esfera): depois que a esfera já funcionou, ou girando ao contrário
                // do que foi medido antes, é medida falsa (luzes do chão, nuvem)
                else if (minutes >= 1.0 && sphereUsed > 0) { t = null; how = "medida fraca (sem esfera)" }
                else if (minutes >= 1.0 && lastGood?.let { g -> abs(g.theta) > 1e-4 && abs(t.theta) > 1e-4 && (g.theta > 0) != (t.theta > 0) } == true) {
                    t = null; how = "girou ao contrário"
                }
                else { warp = RigidWarp(t); how = "giro ${"%.2f".format(Math.toDegrees(t.theta))}°" }
                if (t != null) { lastGood = t; lastGoodMin = minutes }
                if (ang != null && (how.startsWith("giro rápido") || how.startsWith("giro fora"))) rateFault = ang - SKY_DEG_PER_MIN * minutes
            }
            // celular mexeu logo no começo (29/12 20:52): todas as medidas passam do giro do céu pela mesma sobra,
            // porque a base ficou na posição antiga. Três seguidas assim -> recomeça com este quadro como base.
            val rf = rateFault; rateFault = null
            if (rf != null && minutes < 3.0 && added + rejected <= 12) earlyOff += rf else if (warp != null) earlyOff.clear()
            if (earlyOff.size >= 3 && earlyOff.average() > 0.07 && earlyOff.max() - earlyOff.min() <= 0.03) {   // 27/12 03:28: nuvem dava +0,05° crescendo — não é mexida
                val lost = added
                restartFrom(all, l, lRaw, shape, sat)
                AppLog.i("raw", "o celular mexeu no começo (medidas ${"%.2f".format(earlyOff.average())}° além do giro do céu em " +
                    "${earlyOff.size} quadros seguidos): recomecei com este quadro como base ($lost quadros antes ficaram de fora)")
                earlyOff.clear()
                AppLog.i("raw", "sub ${added + rejected}: ${sub.count} quadros · $lastInfo · ${System.currentTimeMillis() - t0} ms")
                return true
            }
            var predicted = false
            if (warp == null) {
                // segue o movimento medido, mas só até 2 min sem medir: depois disso o chute vira risco
                val q = lastGoodQ
                val baseMin = if (q != null) lastGoodQMin else lastGoodMin
                val ratio = if (baseMin > 0) minutes / baseMin else 99.0
                val gap = minutes - maxOf(lastGoodMin, lastGoodQMin)
                // esfera: a velocidade do céu é conhecida (0,25°/min); da medida só vem o eixo (para onde gira).
                // Antes o app esticava o giro medido — se ele estava curto, a previsão ficava curta e riscava (22:45)
                if (q != null && baseMin > 0.1 && gap <= 2.0) {
                    val pq = skyPredict(q, minutes - lastGoodQMin)
                    warp = SphereWarp(quatToMat(pq), fpx, ccx, ccy); lastUsedQ = pq
                    predicted = true
                } else if (q == null && baseMin > 0.1 && ratio <= 6.0 && gap <= 2.0) {
                    warp = lastGood!!.let { g -> RigidWarp(Rigid(g.theta * ratio, g.tx * ratio, g.ty * ratio, 0)) }
                    predicted = true
                } else if (baseMin > 0.1 && how.isEmpty()) how = "sem estrelas há ${"%.1f".format(gap)} min"
            }
            // sem medida e sem previsão: nos primeiros ~12 s as estrelas quase não andam (soma sem alinhar);
            // depois disso somar sem alinhar vira risco, então a sub-pilha fica de fora
            if (warp == null && minutes > 0.2) {
                rejected++; cloudySubs++
                lastInfo = (if (how.isNotEmpty()) "medida recusada: $how" else if (est != null) "alinhamento impossível (nuvem?)" else "poucas estrelas (nuvem?)") +
                    ", deixada de fora para não riscar"
                AppLog.i("raw", "sub ${added + rejected}: ${sub.count} quadros · $lastInfo · ${System.currentTimeMillis() - t0} ms")
                return true
            }
            accumulate(l, warp, lRaw)
            added++
            if (predicted) cloudySubs++
            val fx = if (fixedPts.isNotEmpty()) " · ${fixedPts.size} pontos parados ignorados" else ""
            lastInfo = if (predicted) "nuvem: seguiu o movimento do céu medido antes" + (if (how.isNotEmpty()) " ($how)" else "")
                else if (t != null) "alinhada · ${t.inliers} estrelas · $how$fx"
                else if (est != null) "alinhamento estranho (nuvem?), somada sem alinhar (início)"
                else "poucas estrelas, somada sem alinhar (início)"
        }
        AppLog.i("raw", "sub ${added + rejected}: ${sub.count} quadros · $lastInfo · ${System.currentTimeMillis() - t0} ms")
        return true
    }

    // --- recomeço quando o celular mexe no começo ---
    private var rateFault: Double? = null
    private val earlyOff = ArrayList<Double>()
    private fun restartFrom(all: List<Star>, l: FloatArray, lRaw: FloatArray?, shape: Float, sat: BooleanArray) {
        acc?.fill(0f); cnt?.fill(0); det?.fill(0); accFix?.fill(0f); fixN = 0; satCnt?.fill(0)
        if (motionMode) motion = SkyMotion(w, h, Storage.degreesFromExif(exifOrientation))
        lastGood = null; lastGoodMin = 0.0; lastGoodQ = null; lastGoodQMin = 0.0
        anchorQ = null; anchorMin = 0.0; lastUsedQ = null; sphereUsed = 0
        pendL = null; pendRaw = null; pendSat = null
        rejected += added + 0; added = 0; cloudySubs = 0
        setBase(all, l, lRaw, shape, sat)
    }

    // --- base guardada até ser confirmada (tremida) ---
    private var pendL: FloatArray? = null
    private var pendRaw: FloatArray? = null
    private var pendSat: BooleanArray? = null
    private var pendShape = Float.NaN
    private val goodShapes = ArrayList<Float>()
    /** Estrela tremida: eixo maior acima de 2 px e 1,6x o dos quadros bons (estrela parada mede ~1 px). */
    private val SHAKE_MIN_PX = 2.0f
    private val SHAKE_RATIO = 1.6f

    private fun setBase(all: List<Star>, l: FloatArray, lRaw: FloatArray?, shape: Float, sat: BooleanArray) {
        ref = all
        firstRaw = all; stillCount = IntArray(all.size); fixedPts.clear()
        refTime = clock()
        pendL = l.copyOf(); pendRaw = lRaw?.copyOf(); pendSat = sat.copyOf(); pendShape = shape
        goodShapes.clear(); if (!shape.isNaN()) goodShapes += shape
        added++
        lastInfo = "base · ${all.size} estrelas" + if (!shape.isNaN()) " · estrela ${"%.1f".format(shape)} px" else ""
    }

    /** Soma a base guardada (o quadro seguinte confirmou que ela está boa, ou a captura acabou). */
    private fun flushBase() {
        val pl = pendL ?: return
        val keep = satBuf
        satBuf = pendSat
        accumulate(pl, null, pendRaw)
        satBuf = keep
        pendL = null; pendRaw = null; pendSat = null
    }

    private fun applyLensCurve(l: FloatArray) {
        val cf = lensCurve ?: return
        val gmap = lensGain?.takeIf { it.size == w * h } ?: FloatArray(w * h).also { gm ->
            val cx = w / 2.0; val cy = h / 2.0; val half = kotlin.math.hypot(cx, cy)
            for (y in 0 until h) for (x in 0 until w) {
                val rr = kotlin.math.hypot(x + 0.5 - cx, y + 0.5 - cy) / half
                val r2 = rr * rr
                val p = 1 + cf[0] * r2 + cf[1] * r2 * r2 + cf[2] * r2 * r2 * r2
                gm[y * w + x] = (1.0 / p.coerceAtLeast(0.3)).toFloat()
            }
            lensGain = gm
        }
        for (k in 0 until w * h) { val g = gmap[k]; val i = k * 3; l[i] *= g; l[i + 1] *= g; l[i + 2] *= g }
    }

    private fun applyShading(l: FloatArray) {
        val sh = shade ?: return
        if (shadeW < 2 || shadeH < 2) return
        val fx = (shadeW - 1).toFloat() / max(1, w - 1); val fy = (shadeH - 1).toFloat() / max(1, h - 1)
        for (y in 0 until h) {
            val gy = y * fy; val iy = gy.toInt().coerceAtMost(shadeH - 2); val ty = gy - iy
            for (x in 0 until w) {
                val gx = x * fx; val ix = gx.toInt().coerceAtMost(shadeW - 2); val tx = gx - ix
                val k0 = iy * shadeW + ix; val k1 = k0 + shadeW
                val i = (y * w + x) * 3
                for (c in 0..2) {
                    val g = sh[c]
                    val v = (g[k0] * (1 - tx) + g[k0 + 1] * tx) * (1 - ty) + (g[k1] * (1 - tx) + g[k1 + 1] * tx) * ty
                    l[i + c] *= v
                }
            }
        }
    }

    /**
     * Pixel quente: um fotosito só (logo, um canal só) muito acima dos vizinhos, com os outros canais normais.
     * Estrela pequena acende os três canais juntos, então não é apagada.
     */
    private fun fixHot(l: FloatArray) {
        val ratio = FloatArray(3); val mean = FloatArray(3)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = (y * w + x) * 3
            var spikes = 0; var calm = 0
            for (c in 0..2) {
                val a = l[i - 3 + c]; val b = l[i + 3 + c]; val u = l[i - w * 3 + c]; val d = l[i + w * 3 + c]
                val mx = max(max(a, b), max(u, d))
                mean[c] = (a + b + u + d) / 4f
                ratio[c] = (l[i + c] - mx) / (abs(mx) + 0.004f)
                if (ratio[c] > 2f) spikes++ else if (ratio[c] < 0.5f) calm++
            }
            if (spikes == 1 && calm == 2) for (c in 0..2) if (ratio[c] > 2f) l[i + c] = mean[c]
        }
    }

    /**
     * Pixels quentes ficam sempre no mesmo lugar do sensor e acendem UMA cor só (o DNG escuro de 22/12 mostrou
     * ~300, quase todos isolados); estrela acende as três cores. Compara as sub-pilhas 1 e 3 (o mapa já vale da 3ª
     * em diante) e completa com a 16: o que se repete é defeito do sensor e é apagado em todas as próximas
     * (senão vira tracinho colorido quando o app gira as fotos para seguir o céu).
     */
    private fun trackHot(l: FloatArray) {
        val idx = subIndex++
        if (idx == 0 || idx == 2 || idx == 15) {
            val m = hotCandidates(l)
            when (idx) {
                0 -> hotA = m
                2 -> { val a = hotA!!; val hh = BooleanArray(w * h) { m[it] && a[it] }; hot = hh }
                else -> { val a = hotA; val hh = hot ?: BooleanArray(w * h); if (a != null) for (k in m.indices) if (m[k] && a[k]) hh[k] = true; hot = hh; hotA = null }
            }
            hot?.let { hh -> if (idx >= 2) AppLog.i("raw", "pixels quentes achados: ${hh.count { it }}") }
            if (idx >= 2) hot?.let { hh -> debug?.invoke("hot$idx", FloatArray(w * h) { if (hh[it]) 1f else 0f }) }
        }
        val hh = hot ?: return
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            if (!hh[y * w + x]) continue
            val i = (y * w + x) * 3
            for (c in 0..2) l[i + c] = (l[i - 3 + c] + l[i + 3 + c] + l[i - w * 3 + c] + l[i + w * 3 + c]) / 4f
        }
    }

    /**
     * Candidatos a pixel quente numa sub-pilha: alguma cor bem acima da mediana dos 4 vizinhos (mais de 6x o ruído
     * do lugar, medido em blocos de 64 px: a correção de vinheta deixa os cantos mais ruidosos) e as outras cores
     * normais. Testado com o DNG escuro e o de fundo liso deste celular (22/12): acha os fortes sem marcar estrelas.
     */
    private fun hotCandidates(l: FloatArray): BooleanArray {
        val d = FloatArray(w * h * 3)
        val n = FloatArray(4)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = (y * w + x) * 3
            for (c in 0..2) {
                n[0] = l[i - 3 + c]; n[1] = l[i + 3 + c]; n[2] = l[i - w * 3 + c]; n[3] = l[i + w * 3 + c]
                n.sort()
                d[i + c] = l[i + c] - (n[1] + n[2]) / 2f
            }
        }
        val B = 64
        val bxN = (w + B - 1) / B; val byN = (h + B - 1) / B
        val sig = FloatArray(bxN * byN * 3)
        val samp = FloatArray((B / 4) * (B / 4))
        for (by in 0 until byN) for (bx in 0 until bxN) for (c in 0..2) {
            var k = 0
            var y = by * B + 1
            while (y < min(h - 1, (by + 1) * B)) {
                var x = bx * B + 1
                while (x < min(w - 1, (bx + 1) * B) && k < samp.size) { samp[k++] = abs(d[(y * w + x) * 3 + c]); x += 4 }
                y += 4
            }
            if (k == 0) { sig[(by * bxN + bx) * 3 + c] = 1f; continue }
            java.util.Arrays.sort(samp, 0, k)
            sig[(by * bxN + bx) * 3 + c] = 1.4826f * samp[k / 2] + 1e-6f
        }
        val m = BooleanArray(w * h)
        val sk = sky!!
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            // só no céu: no chão, janelas e luzes da cidade parecem pixel quente (12 mil no DNG de 23/12) e não giram
            if (!sk.isSky(x, y)) continue
            val i = (y * w + x) * 3
            val sb = ((y / B) * bxN + x / B) * 3
            var spike = 0; var calm = 0
            for (c in 0..2) {
                val v = d[i + c]; val sg = sig[sb + c]
                if (v > 6f * sg) spike++ else if (v < 2f * sg) calm++
            }
            if (spike in 1..2 && spike + calm == 3) m[y * w + x] = true
        }
        return m
    }

    /** Estrelas numa versão 8 bits realçada (só para achar e alinhar). */
    private var lumBuf: FloatArray? = null

    /**
     * Estrelas pelo fundo LOCAL (blocos de 32 px): no céu da cidade o brilho muda muito de um canto ao outro,
     * e um limite único para a foto toda (o jeito antigo) ficava acima de todas as estrelas.
     * Estrela = pico acima de fundo + 5σ do próprio bloco, com vizinhos também acesos (pixel quente sozinho não conta).
     */
    private fun detectStars(l: FloatArray): List<Star> {
        val sk = sky!!
        val L = lumBuf?.takeIf { it.size == w * h } ?: FloatArray(w * h).also { lumBuf = it }
        for (p in 0 until w * h) L[p] = lum(l, p * 3)
        val B = 32
        val bw = (w + B - 1) / B; val bh = (h + B - 1) / B
        val bgB = FloatArray(bw * bh) { -1f }; val sdB = FloatArray(bw * bh) { -1f }
        val tmp = FloatArray((B / 2) * (B / 2))
        for (by in 0 until bh) for (bx in 0 until bw) {
            var n = 0
            var y = by * B
            while (y < min(h, by * B + B)) {
                var x = bx * B
                while (x < min(w, bx * B + B)) { if (sk.isSky(x, y)) tmp[n++] = L[y * w + x]; x += 2 }
                y += 2
            }
            if (n < 32) continue
            val v = tmp.copyOf(n); v.sort()
            val med = v[n / 2]
            for (i in 0 until n) v[i] = kotlin.math.abs(v[i] - med)
            v.sort()
            bgB[by * bw + bx] = med; sdB[by * bw + bx] = max(1e-6f, 1.4826f * v[n / 2])
        }
        if (bgB.none { it >= 0f }) return emptyList()
        val out = ArrayList<Star>()
        val border = 6
        for (y in border until h - border) {
            val by = y / B
            for (x in border until w - border) {
                val k = by * bw + x / B
                val bg = bgB[k]; if (bg < 0f) continue
                val sd = sdB[k]
                val p = y * w + x
                val v = L[p]
                if (v < bg + 5f * sd) continue
                // pico local 3x3
                var isMax = true; var lit = 0
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nv = L[p + dy * w + dx]
                    if (nv > v || nv == v && (dy < 0 || dy == 0 && dx < 0)) isMax = false
                    if (nv > bg + 2f * sd) lit++
                }
                if (!isMax || lit < 2) continue
                if (!sk.isSky(x, y)) continue
                var sw = 0.0; var swx = 0.0; var swy = 0.0
                for (yy in y - 2..y + 2) for (xx in x - 2..x + 2) {
                    val wv = L[yy * w + xx] - bg
                    if (wv > 0) { sw += wv; swx += wv * xx; swy += wv * yy }
                }
                if (sw > 0) out += Star((swx / sw).toFloat(), (swy / sw).toFloat(), (sw / sd).toFloat())
            }
        }
        out.sortByDescending { it.flux }
        val res = ArrayList<Star>()
        for (st in out) {
            if (res.size >= 45) break
            if (res.none { kotlin.math.abs(it.x - st.x) < 6 && kotlin.math.abs(it.y - st.y) < 6 }) res += st
        }
        // forma das estrelas: celular tremido estica todas para o mesmo lado (risco curto em vez de ponto)
        lastShape = Float.NaN
        if (res.size >= 8) {
            val R = 7
            val sz = ArrayList<Float>()
            for (st in res.take(20)) {
                val cx = st.x.roundToInt(); val cy = st.y.roundToInt()
                if (cx < R || cy < R || cx >= w - R || cy >= h - R) continue
                val k = (cy / B) * bw + cx / B
                val bg = bgB[k]; if (bg < 0f) continue
                val th = 3f * sdB[k]
                var s0 = 0.0; var sx = 0.0; var sy = 0.0
                for (yy in cy - R..cy + R) for (xx in cx - R..cx + R) {
                    val v = L[yy * w + xx] - bg; if (v <= th) continue
                    s0 += v; sx += v * xx; sy += v * yy
                }
                if (s0 <= 0) continue
                val mx = sx / s0; val my = sy / s0
                var mxx = 0.0; var myy = 0.0; var mxy = 0.0
                for (yy in cy - R..cy + R) for (xx in cx - R..cx + R) {
                    val v = L[yy * w + xx] - bg; if (v <= th) continue
                    val dx = xx - mx; val dy = yy - my
                    mxx += v * dx * dx; myy += v * dy * dy; mxy += v * dx * dy
                }
                mxx /= s0; myy /= s0; mxy /= s0
                val lmax = (mxx + myy) / 2 + sqrt(((mxx - myy) / 2) * ((mxx - myy) / 2) + mxy * mxy)
                sz += sqrt(lmax).toFloat()
            }
            if (sz.size >= 6) { sz.sort(); lastShape = sz[sz.size / 2] }
        }
        return res
    }
    /** Tamanho (px, eixo maior) da estrela típica no último quadro; NaN se houve poucas estrelas para medir. */
    private var lastShape = Float.NaN

    private fun lum(l: FloatArray, k: Int) = (l[k] + 2f * l[k + 1] + l[k + 2]) / 4f

    /** Leva um ponto da foto de referência até a posição dele numa sub-pilha. */
    private interface Warp { fun src(x: Double, y: Double, o: DoubleArray) }

    private class RigidWarp(val t: Rigid) : Warp {
        override fun src(x: Double, y: Double, o: DoubleArray) {
            val dx = x - t.tx; val dy = y - t.ty
            o[0] = t.c * dx + t.s * dy; o[1] = -t.s * dx + t.c * dy
        }
    }

    /** Giro de verdade do céu: cada pixel vira uma direção (pela distância focal), gira, e volta a ser pixel. */
    private class SphereWarp(val r: DoubleArray, val f: Double, val cx: Double, val cy: Double) : Warp {
        override fun src(x: Double, y: Double, o: DoubleArray) {
            val vx = (x - cx) / f; val vy = (y - cy) / f
            // direção na sub-pilha = Rᵀ · direção na referência
            val a = r[0] * vx + r[3] * vy + r[6]
            val b = r[1] * vx + r[4] * vy + r[7]
            val c = r[2] * vx + r[5] * vy + r[8]
            if (c <= 1e-6) { o[0] = -1.0; o[1] = -1.0; return }
            o[0] = cx + f * a / c; o[1] = cy + f * b / c
        }
    }

    private fun dir(st: Star): DoubleArray {
        val x = (st.x - ccx) / fpx; val y = (st.y - ccy) / fpx
        val n = sqrt(x * x + y * y + 1.0)
        return doubleArrayOf(x / n, y / n, 1.0 / n)
    }

    /**
     * Refina a medida plana (rígida) como giro da esfera: pares de estrelas casados pela rígida, rotação 3D pelo
     * método de Horn (quatérnio). Só usa se acertar as estrelas pelo menos tão bem quanto a rígida.
     */
    private fun sphereFit(ref: List<Star>, cur: List<Star>, t: Rigid): DoubleArray? {
        if (fpx <= 0.0) return null
        val pa = ArrayList<Star>(); val pb = ArrayList<Star>()
        for (st in cur) {
            val rx = t.c * st.x - t.s * st.y + t.tx; val ry = t.s * st.x + t.c * st.y + t.ty
            var best: Star? = null; var bd = 9.0
            for (q in ref) { val d = (q.x - rx) * (q.x - rx) + (q.y - ry) * (q.y - ry); if (d < bd) { bd = d; best = q } }
            if (best != null) { pa += st; pb += best }
        }
        if (pa.size < 6) return null
        fun fit(ia: List<Int>): DoubleArray {
            val m = DoubleArray(9)
            for (i in ia) { val a = dir(pa[i]); val b = dir(pb[i]); for (u in 0..2) for (v in 0..2) m[u * 3 + v] += a[u] * b[v] }
            return horn(m)
        }
        fun err(q: DoubleArray, i: Int): Double {
            val rm = quatToMat(q); val a = dir(pa[i])
            val bx = rm[0] * a[0] + rm[1] * a[1] + rm[2] * a[2]
            val by = rm[3] * a[0] + rm[4] * a[1] + rm[5] * a[2]
            val bz = rm[6] * a[0] + rm[7] * a[1] + rm[8] * a[2]
            if (bz <= 1e-6) return 1e9
            val px = ccx + fpx * bx / bz; val py = ccy + fpx * by / bz
            return kotlin.math.hypot(px - pb[i].x, py - pb[i].y)
        }
        var idx = pa.indices.toList()
        var q = fit(idx)
        // tira os pares ruins e refaz uma vez
        idx = idx.filter { err(q, it) < 2.0 }
        if (idx.size < 6) return null
        q = fit(idx)
        val es = idx.map { err(q, it) }.let { e -> sqrt(e.sumOf { it * it } / e.size) }
        val er = idx.map { i ->
            val st = pa[i]; val rx = t.c * st.x - t.s * st.y + t.tx; val ry = t.s * st.x + t.c * st.y + t.ty
            kotlin.math.hypot(rx - pb[i].x, ry - pb[i].y)
        }.let { e -> sqrt(e.sumOf { it * it } / e.size) }
        return if (es <= er + 0.05) q else null
    }

    /** Horn: quatérnio (w,x,y,z) que leva as direções a → b, a partir de M[u][v] = Σ a_u·b_v. */
    private fun horn(m: DoubleArray): DoubleArray {
        val sxx = m[0]; val sxy = m[1]; val sxz = m[2]; val syx = m[3]; val syy = m[4]; val syz = m[5]; val szx = m[6]; val szy = m[7]; val szz = m[8]
        val nm = doubleArrayOf(
            sxx + syy + szz, syz - szy, szx - sxz, sxy - syx,
            syz - szy, sxx - syy - szz, sxy + syx, szx + sxz,
            szx - sxz, sxy + syx, -sxx + syy - szz, syz + szy,
            sxy - syx, szx + sxz, syz + szy, -sxx - syy + szz)
        val shift = sqrt(nm.sumOf { it * it }) + 1e-12
        var q = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
        repeat(80) {
            val nq = DoubleArray(4) { i -> var v = shift * q[i]; for (j in 0..3) v += nm[i * 4 + j] * q[j]; v }
            val len = sqrt(nq.sumOf { it * it })
            q = DoubleArray(4) { nq[it] / len }
        }
        if (q[0] < 0) for (i in 0..3) q[i] = -q[i]
        return q
    }

    private fun quatToMat(q: DoubleArray): DoubleArray {
        val (w0, x, y, z) = listOf(q[0], q[1], q[2], q[3])
        return doubleArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - w0 * z), 2 * (x * z + w0 * y),
            2 * (x * y + w0 * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w0 * x),
            2 * (x * z - w0 * y), 2 * (y * z + w0 * x), 1 - 2 * (x * x + y * y))
    }

    /** Produto de quaternions (Hamilton, w primeiro): quatToMat(a⊗b) = quatToMat(a)·quatToMat(b). */
    internal fun quatMul(a: DoubleArray, b: DoubleArray): DoubleArray = doubleArrayOf(
        a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
        a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
        a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
        a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0])

    private fun quatConj(a: DoubleArray) = doubleArrayOf(a[0], -a[1], -a[2], -a[3])

    /**
     * Previsão do giro [dtMin] minutos depois da medida [q]: q ⊗ giro(eixo do céu, 0,2507°/min · dt).
     * O eixo sai de duas medidas boas afastadas (âncora → última), que cancela uma pancada no celular;
     * sem isso, do próprio [q] (sem pancada o eixo de q já é o do polo). Vale para os dois jeitos de compor.
     */
    private fun skyPredict(q: DoubleArray, dtMin: Double): DoubleArray {
        val aq = anchorQ
        val rel = if (aq != null && lastGoodQMin - anchorMin >= 0.5) quatMul(quatConj(aq), q) else q
        return quatMul(q, axisRot(rel, SKY_DEG_PER_MIN * dtMin))
    }

    /** Giro de [deg] graus em volta do eixo de [q] (mesmo sentido). */
    private fun axisRot(q: DoubleArray, deg: Double): DoubleArray {
        val s0 = if (q[0] < 0) -1.0 else 1.0
        val ax = q[1] * s0; val ay = q[2] * s0; val az = q[3] * s0
        val len = kotlin.math.sqrt(ax * ax + ay * ay + az * az)
        if (len < 1e-12) return doubleArrayOf(1.0, 0.0, 0.0, 0.0)
        val half = Math.toRadians(deg) / 2
        val f = kotlin.math.sin(half) / len
        return doubleArrayOf(kotlin.math.cos(half), ax * f, ay * f, az * f)
    }

    /** Quanto a medida rígida move os cantos da foto (pixels). */
    private fun rigidMove(t: Rigid): Double {
        var mx = 0.0
        for ((x, y) in listOf(0.0 to 0.0, w.toDouble() to 0.0, 0.0 to h.toDouble(), w.toDouble() to h.toDouble())) {
            val rx = t.c * x - t.s * y + t.tx; val ry = t.s * x + t.c * y + t.ty
            mx = max(mx, kotlin.math.hypot(rx - x, ry - y))
        }
        return mx
    }

    /**
     * Ponto que continua no mesmo pixel da primeira sub-pilha por 3 sub-pilhas seguidas, depois de ~36 s,
     * é chão (poste, janela, grade, fio contra o céu claro): a partir daí não entra no alinhamento.
     */
    private fun markFixed(stars: List<Star>, minutes: Double) {
        if (minutes < 0.6) return
        val fr = firstRaw ?: return; val sc = stillCount ?: return
        val before = fixedPts.size
        for (i in fr.indices) {
            val p = fr[i]
            if (fixedPts.any { it === p }) continue
            val still = stars.any { kotlin.math.abs(it.x - p.x) < 1.0f && kotlin.math.abs(it.y - p.y) < 1.0f }
            sc[i] = if (still) sc[i] + 1 else 0
            if (sc[i] >= 3) fixedPts += p
        }
        if (fixedPts.size > before) AppLog.i("raw", "pontos parados (não são estrelas): ${fixedPts.size}")
    }

    private fun withoutFixed(list: List<Star>): List<Star> =
        if (fixedPts.isEmpty()) list else list.filter { st -> fixedPts.none { kotlin.math.abs(it.x - st.x) < 2.5f && kotlin.math.abs(it.y - st.y) < 2.5f } }

    private fun accumulate(l: FloatArray, t: Warp?, lRaw: FloatArray? = null) {
        val a = acc!!; val n = cnt!!; val sk = sky!!
        val reject = added >= 3
        val px = FloatArray(3)
        val o = DoubleArray(2)
        val fix = accFix
        if (fix != null) {
            // soma parada: o chão (mesma recusa de satélite/avião, comparando com a média parada)
            val fn = fixN.toFloat()
            val lf = lRaw ?: l
            for (k in 0 until w * h * 3 step 3) {
                var r = lf[k]; var g = lf[k + 1]; var b = lf[k + 2]
                if (reject && fixN >= 2) {
                    val ml = (fix[k] + 2f * fix[k + 1] + fix[k + 2]) / (4f * fn)
                    val lv = (r + 2f * g + b) / 4f
                    if (lv - ml > max(0.05f, ml * 2.5f)) { r = fix[k] / fn; g = fix[k + 1] / fn; b = fix[k + 2] / fn }
                }
                fix[k] += r; fix[k + 1] += g; fix[k + 2] += b
            }
            fixN++
            satBuf?.let { sb ->
                val sc = satCnt ?: ShortArray(w * h).also { satCnt = it }
                for (p in 0 until w * h) if (sb[p] && sc[p] < Short.MAX_VALUE) sc[p] = (sc[p] + 1).toShort()
            }
            motion?.add(l, t?.let { wp -> { x: Double, y: Double, oo: DoubleArray -> wp.src(x, y, oo) } })
        }
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            // com o mapa pelo movimento a soma do céu gira a foto inteira; o chão sai da soma parada no fim
            if (t != null && (motionMode || sk.isSky(x, y))) {
                t.src(x.toDouble(), y.toDouble(), o)
                val sx = o[0]; val sy = o[1]
                if (sx < 0 || sy < 0 || sx >= w - 1 || sy >= h - 1) continue
                val x0 = sx.toInt(); val y0 = sy.toInt()
                val fx = (sx - x0).toFloat(); val fy = (sy - y0).toFloat()
                val j = (y0 * w + x0) * 3
                val w00 = (1 - fx) * (1 - fy); val w10 = fx * (1 - fy); val w01 = (1 - fx) * fy; val w11 = fx * fy
                for (ch in 0..2) px[ch] = l[j + ch] * w00 + l[j + 3 + ch] * w10 + l[j + w * 3 + ch] * w01 + l[j + w * 3 + 3 + ch] * w11
            } else {
                val j = i * 3
                px[0] = l[j]; px[1] = l[j + 1]; px[2] = l[j + 2]
            }
            val k = i * 3
            val cn = n[i].toInt()
            if (reject && cn >= 2) {
                // satélite/avião: muito mais claro que a média até aqui
                val ml = (a[k] + 2f * a[k + 1] + a[k + 2]) / (4f * cn)
                val lv = (px[0] + 2f * px[1] + px[2]) / 4f
                if (lv - ml > max(0.05f, ml * 2.5f)) { px[0] = a[k] / cn; px[1] = a[k + 1] / cn; px[2] = a[k + 2] / cn }
            }
            a[k] += px[0]; a[k + 1] += px[1]; a[k + 2] += px[2]
            if (cn < Short.MAX_VALUE) n[i] = (cn + 1).toShort()
        }
    }

    /** Miniatura para acompanhar ao vivo. */
    fun preview(maxSide: Int = 480): Bitmap? {
        val a = acc ?: return null; val n = cnt ?: return null
        val step = max(1, max(w, h) / maxSide)
        val sw = w / step; val sh = h / step
        val tmp = FloatArray(sw * sh)
        var hi = 1e-6f
        for (y in 0 until sh) for (x in 0 until sw) {
            val i = (y * step) * w + x * step
            val cn = n[i].toInt(); if (cn == 0) continue
            val k = i * 3
            val v = (a[k] + 2f * a[k + 1] + a[k + 2]) / (4f * cn)
            tmp[y * sw + x] = v; if (v > hi) hi = v
        }
        val sorted = tmp.copyOf().also { it.sort() }
        val lo = sorted[(sorted.size * 0.05f).toInt()]
        val top = max(lo + 1e-5f, sorted[(sorted.size * 0.998f).toInt().coerceAtMost(sorted.size - 1)])
        val out = IntArray(sw * sh) {
            val v = sqrt(((tmp[it] - lo) / (top - lo)).coerceIn(0f, 1f))
            val g = (v * 255).toInt(); ImageOps.rgb(g, g, g)
        }
        return Bitmap.createBitmap(out, sw, sh, Bitmap.Config.ARGB_8888)
    }

    /** Média → cor da câmera → ponto preto → realce asinh → acabamento (fundo da cidade + níveis) → JPG. */
    fun result(lightPollution: Boolean, stretch: Boolean): Bitmap? {
        val px = resultPixels() ?: return null
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Os pixels da foto final (ARGB, w*h). Sem Android: é o mesmo caminho no celular e no computador. */
    fun resultPixels(): IntArray? {
        if (acc == null) return null
        flushBase()
        val a = acc ?: return null
        val n = cnt!!
        val line = sky!!
        val fix = accFix
        // céu e chão: mapa pelo movimento; se não der para decidir, a linha do horizonte automático (borda suave)
        var finishMask: FloatArray? = null
        val mask: FloatArray? = if (motionMode && fix != null && fixN > 0) {
            val turn = (lastUsedQ ?: lastGoodQ)?.let { Math.toDegrees(2 * kotlin.math.acos(abs(it[0]).coerceAtMost(1.0))) } ?: 0.0
            val sw2 = w / 2; val sh2 = h / 2
            val fixLum = FloatArray(sw2 * sh2) { q -> val k = ((q / sw2) * 2 * w + (q % sw2) * 2) * 3; fix[k] + fix[k + 1] + fix[k + 2] }
            val mm = motion?.buildMask(turn, fixLum = fixLum)
            finishMask = motion?.finishMask
            AppLog.i("raw", "céu e chão pelo movimento: " + (motion?.info ?: "-") + if (mm == null) " → usei a linha do horizonte" else "")
            mm ?: FloatArray(w * h) { line.weight(it % w, it / w) }
        } else null
        motion = null
        debug?.let { d ->
            d("mask", finishMask ?: mask ?: FloatArray(w * h) { line.weight(it % w, it / w) })
            d("fix", fix ?: FloatArray(0)); d("acc", a); d("cnt", FloatArray(w * h) { n[it].toFloat() })
        }
        val sk: Sky = if (mask != null) MaskSky(w, finishMask ?: mask) else line
        finishMask = null
        val skyPct = if (mask != null) (mask.average() * 100).toInt() else (horizonUsed * 100).toInt()
        val m = lin ?: FloatArray(w * h * 3)
        val fn = max(1, fixN).toFloat()
        for (i in 0 until w * h) {
            val cn = n[i].toInt(); val k = i * 3
            if (mask != null && fix != null) {
                // junta: céu da soma que gira, chão da soma parada (borda da soma girada sem dados = parada)
                val mk = if (cn == 0) 0f else mask[i]
                val c0 = if (cn == 0) 1f else cn.toFloat()
                val r = mk * a[k] / c0 + (1 - mk) * fix[k] / fn
                val g = mk * a[k + 1] / c0 + (1 - mk) * fix[k + 1] / fn
                val b = mk * a[k + 2] / c0 + (1 - mk) * fix[k + 2] / fn
                m[k] = ccm[0] * r + ccm[1] * g + ccm[2] * b
                m[k + 1] = ccm[3] * r + ccm[4] * g + ccm[5] * b
                m[k + 2] = ccm[6] * r + ccm[7] * g + ccm[8] * b
                continue
            }
            if (cn == 0) { m[k] = 0f; m[k + 1] = 0f; m[k + 2] = 0f; continue }
            val r = a[k] / cn; val g = a[k + 1] / cn; val b = a[k + 2] / cn
            m[k] = ccm[0] * r + ccm[1] * g + ccm[2] * b
            m[k + 1] = ccm[3] * r + ccm[4] * g + ccm[5] * b
            m[k + 2] = ccm[6] * r + ccm[7] * g + ccm[8] * b
        }
        acc = null; cnt = null; det = null; accFix = null
        // céu e chão com o mesmo fundo, cor, preto e curva; o chão só tem as luzes fortes comprimidas (3.11)
        val satFrac = satCnt?.takeIf { fixN > 0 }?.let { sc -> FloatArray(w * h) { sc[it] / fixN.toFloat() } }
        satCnt = null; satBuf = null; rawCopy = null
        val fin = SkyFinish.render(m, w, h, sk, skyPct, satFrac, Storage.degreesFromExif(exifOrientation),
            clear = added + rejected >= 8 && cloudySubs * 10 <= (added + rejected) * 3) ?: return null
        AppLog.i("raw", "acabamento: ${fin.info}")
        lin = null
        val out = fin.pixels
        return out
    }
}
