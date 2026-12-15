package com.andoso.camera

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.opengl.Matrix as GLM
import android.provider.MediaStore
import android.util.Size
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Formatos de cada rede social. */
enum class VideoPreset(val title: String, val tag: String, val w: Int, val h: Int, val defaultSec: Int, val bitrate: Int) {
    REELS("Instagram Reels / Stories (9:16)", "reels", 1080, 1920, 30, 16_000_000),
    FEED("Instagram feed (4:5)", "feed", 1080, 1350, 30, 14_000_000),
    TIKTOK("TikTok / YouTube Shorts (9:16, mais rápido)", "tiktok", 1080, 1920, 20, 16_000_000),
    YOUTUBE("YouTube (16:9, completo)", "youtube", 1920, 1080, 0, 20_000_000),
    WHATSAPP("Status do WhatsApp (curtinho)", "whatsapp", 720, 1280, 20, 6_000_000)
}

class VideoOptions {
    val presets = mutableSetOf(VideoPreset.REELS)
    var durationSec = -1          // -1 = padrão de cada rede · 0 = completo
    var style = MapStyle.RELEVO
    var showStats = true
    var showProfile = true
    var showPhotos = true
    var showStamps = true
    var signature = 0             // 0 = @a.n.d.o_so · 1 = logo · 2 = nada
    var musicUri: Uri? = null
    var uhd = false
    var includeExternal = false
    var lineColor = LINE_COLORS[0].second   // cor da linha da rota (e do marcador, números e perfil)
    var showAhead = false                     // mostrar o caminho que ainda falta (linha clara)
}

/** Cores da linha da rota. */
val LINE_COLORS = listOf(
    "Dourado" to 0xFFFFB838.toInt(), "Laranja" to 0xFFFF7A1A.toInt(), "Vermelho" to 0xFFFF3B30.toInt(),
    "Rosa" to 0xFFFF4FA3.toInt(), "Roxo" to 0xFFA45CFF.toInt(), "Azul" to 0xFF2F8CFF.toInt(),
    "Ciano" to 0xFF22D3EE.toInt(), "Verde" to 0xFF34C759.toInt(), "Branco" to 0xFFFFFFFF.toInt())

/** A trilha do dia já limpa, reamostrada e com a altitude do mapa de relevo. */
class RoutePlan(
    val x: FloatArray, val z: FloatArray, val h: FloatArray, val dist: FloatArray,
    val time: LongArray, val moving: LongArray, val ascent: FloatArray,
    val statsDistance: Double, val movingTotal: Long
) {
    val n get() = x.size
    val total get() = dist[n - 1]

    private fun idx(d: Float): Int {
        var lo = 0; var hi = n - 1
        while (hi - lo > 1) { val m = (lo + hi) / 2; if (dist[m] <= d) lo = m else hi = m }
        return lo
    }

    private inline fun lerpAt(d: Float, arr: FloatArray): Float {
        val dd = d.coerceIn(0f, total)
        val i = idx(dd); val j = min(i + 1, n - 1)
        val span = dist[j] - dist[i]
        val f = if (span > 0) (dd - dist[i]) / span else 0f
        return arr[i] + (arr[j] - arr[i]) * f
    }

    fun xAt(d: Float) = lerpAt(d, x)
    fun zAt(d: Float) = lerpAt(d, z)
    fun hAt(d: Float) = lerpAt(d, h)
    fun ascentAt(d: Float) = lerpAt(d, ascent)
    fun movingAt(d: Float): Long {
        val dd = d.coerceIn(0f, total); val i = idx(dd); return moving[i]
    }

    /** Distância (m) no instante dado (para pôr cada foto no lugar certo). */
    fun distAtTime(t: Long): Float? {
        if (t < time[0] - 10 * 60_000 || t > time[n - 1] + 10 * 60_000) return null
        if (t <= time[0]) return 0f
        if (t >= time[n - 1]) return total
        var lo = 0; var hi = n - 1
        while (hi - lo > 1) { val m = (lo + hi) / 2; if (time[m] <= t) lo = m else hi = m }
        val span = (time[hi] - time[lo]).coerceAtLeast(1)
        return dist[lo] + (dist[hi] - dist[lo]) * ((t - time[lo]).toFloat() / span)
    }

    val ascentTotal get() = ascent[n - 1]

    companion object {
        fun build(points: List<TrackPoint>, scene: TerrainScene, statsDistance: Double, movingTotal: Long): RoutePlan? {
            var pts = points.filter { it.acc <= 35f }
            if (pts.size < 2) pts = points
            if (pts.size < 2) return null
            // coordenadas do mundo, sem os pontos tremidos
            val xs = ArrayList<Float>(); val zs = ArrayList<Float>(); val ts = ArrayList<Long>(); val alts = ArrayList<Float>()
            val movingSrc = ArrayList<Long>()
            var mov = 0L; var lastT = pts[0].time
            for (p in pts) {
                val gap = p.time - lastT
                if (!p.paused && gap in 1..120_000) mov += gap
                lastT = p.time
                val x = scene.worldX(p.lon).toFloat(); val z = scene.worldZ(p.lat).toFloat()
                if (xs.isNotEmpty()) {
                    val dx = x - xs.last(); val dz = z - zs.last()
                    if (dx * dx + dz * dz < 25f) continue
                }
                xs += x; zs += z; ts += p.time; alts += if (p.alt.isNaN()) Float.NaN else p.alt.toFloat(); movingSrc += mov
            }
            if (xs.size < 2) return null
            // suaviza
            val m = xs.size
            val sx = FloatArray(m); val sz = FloatArray(m)
            for (i in 0 until m) {
                var ax = 0f; var az = 0f; var c = 0
                for (k in max(0, i - 2)..min(m - 1, i + 2)) { ax += xs[k]; az += zs[k]; c++ }
                sx[i] = ax / c; sz[i] = az / c
            }
            sx[0] = xs[0]; sz[0] = zs[0]; sx[m - 1] = xs[m - 1]; sz[m - 1] = zs[m - 1]
            val cum = FloatArray(m)
            for (i in 1 until m) { val dx = sx[i] - sx[i - 1]; val dz = sz[i] - sz[i - 1]; cum[i] = cum[i - 1] + sqrt(dx * dx + dz * dz) }
            val total = cum[m - 1]
            if (total < 30f) return null
            val step = max(5f, total / 2500f)
            val n = (total / step).toInt() + 1
            val rx = FloatArray(n); val rz = FloatArray(n); val rd = FloatArray(n); val rt = LongArray(n); val rm = LongArray(n); val gpsAlt = FloatArray(n)
            var j = 0
            for (i in 0 until n) {
                val d = min(total, i * step)
                while (j < m - 2 && cum[j + 1] < d) j++
                val span = (cum[j + 1] - cum[j]).coerceAtLeast(1e-3f)
                val f = ((d - cum[j]) / span).coerceIn(0f, 1f)
                rx[i] = sx[j] + (sx[j + 1] - sx[j]) * f
                rz[i] = sz[j] + (sz[j + 1] - sz[j]) * f
                rd[i] = d
                rt[i] = ts[j] + ((ts[j + 1] - ts[j]) * f).toLong()
                rm[i] = movingSrc[j] + ((movingSrc[j + 1] - movingSrc[j]) * f).toLong()
                val a0 = alts[j]; val a1 = alts[j + 1]
                gpsAlt[i] = if (a0.isNaN() || a1.isNaN()) (if (a0.isNaN()) a1 else a0) else a0 + (a1 - a0) * f
            }
            // altitude: do mapa de relevo (mais confiável); sem relevo, a do GPS
            val raw = FloatArray(n) { i -> if (scene.hasDem) scene.heightAt(rx[i].toDouble(), rz[i].toDouble()) else (if (gpsAlt[i].isNaN()) 0f else gpsAlt[i]) }
            val win = max(1, (60f / step).toInt())
            val hs = FloatArray(n)
            for (i in 0 until n) {
                var s = 0f; var c = 0
                for (k in max(0, i - win)..min(n - 1, i + win)) { s += raw[k]; c++ }
                hs[i] = s / c
            }
            val asc = FloatArray(n)
            var ref = hs[0]; var acc = 0f
            for (i in 0 until n) {
                val dlt = hs[i] - ref
                if (dlt >= 3f) { acc += dlt; ref = hs[i] } else if (dlt <= -3f) ref = hs[i]
                asc[i] = acc
            }
            return RoutePlan(rx, rz, hs, rd, rt, rm, asc, statsDistance, movingTotal)
        }
    }
}

/** Uma foto/vídeo/carimbo que vai aparecer no vídeo. */
class ShownMedia(val media: DayMedia, val d: Float, val card: Bitmap, val pin: Bitmap)

/**
 * O vídeo do trajeto no estilo Relive: voo 3D sobre o relevo real seguindo a trilha,
 * fotos abrindo onde foram tiradas, números ao vivo, perfil de altitude e o resumo do dia.
 */
object RouteVideo {
    class Result(val uris: List<Uri>, val message: String)

    const val EXAG = 1.6f
    private const val FPS = 30
    private const val INTRO = 2.6f
    private const val OUTRO = 4.8f
    private const val PAUSE = 1.9f

    fun renderAll(ctx: Context, day: DiaryDay, o: VideoOptions, cancel: AtomicBoolean, progress: (String, Float) -> Unit): Result {
        val t0 = System.currentTimeMillis()
        val track = Diario.readTrack(day)
        val stats = TrackStats().apply { track.forEach { add(it) } }
        if (track.size < 5 || stats.distance < 80) return Result(emptyList(), "A trilha deste dia é curta demais para o vídeo (${track.size} pontos, ${stats.distance.toInt()} m).")
        val good = track.filter { it.acc <= 50f }.ifEmpty { track }
        var south = good.minOf { it.lat }; var north = good.maxOf { it.lat }
        var west = good.minOf { it.lon }; var east = good.maxOf { it.lon }
        // margem: 45% do tamanho ou 2,5 km, o que for maior
        val latC = (south + north) / 2
        val hM = Geo.dist(south, west, north, west); val wM = Geo.dist(latC, west, latC, east)
        val marginM = max(6000.0, max(hM, wM) * 0.45)   // folga para ver o horizonte
        val dLat = Math.toDegrees(marginM / 6_371_000.0); val dLon = Math.toDegrees(marginM / (6_371_000.0 * cos(Math.toRadians(latC))))
        south -= dLat; north += dLat; west -= dLon; east += dLon

        progress("Preparando o mapa…", 0.01f)
        val scene = TerrainScene.build(ctx, south, west, north, east, o.style, EXAG, cancel) { t, f -> progress(t, f * 0.9f) }
        if (cancel.get()) return Result(emptyList(), "Cancelado.")
        val plan = RoutePlan.build(track, scene, stats.distance, stats.movingMs)
            ?: return Result(emptyList(), "Não deu para montar a rota deste dia.")

        // mídias do dia (e de outros apps, se pedido)
        val excluded = Diario.excluded(day)
        val all = ArrayList(Diario.readMedia(day).filter { it.uri !in excluded })
        if (o.includeExternal) all += queryExternal(ctx, day.startMs - 5 * 60_000, (if (day.endMs > 0) day.endMs else System.currentTimeMillis()) + 5 * 60_000)
            .filter { it.uri !in excluded }
        val counts = Triple(all.count { !it.kind.isStamp && !it.kind.isVideo }, all.count { it.kind.isVideo }, all.count { it.kind.isStamp })
        AppLog.i("video", "${day.title}: ${track.size} pontos → ${plan.n} amostras · ${Geo.km(plan.total.toDouble())} km na rota · " +
            "mídias ${all.size} · relevo ${if (scene.hasDem) "sim" else "NÃO"} · ↑${plan.ascentTotal.toInt()} m")

        // satélite HD perto da câmera (Mapbox)
        var detail: DetailMap? = null
        if (o.style == MapStyle.SATELITE_HD && Tiles.hasMapbox(ctx)) {
            try {
                val dm = DetailMap(ctx, scene)
                val miss = dm.prefetch(plan, cancel) { t, f -> progress(t, 0.9f + f * 0.1f) }
                if (cancel.get()) { dm.release(); return Result(emptyList(), "Cancelado.") }
                detail = dm
                if (miss > 0) AppLog.i("video", "satélite HD: $miss partes não baixaram (sem internet?)")
            } catch (e: OutOfMemoryError) { AppLog.e("video", "sem memória para o satélite HD") }
        }

        val uris = ArrayList<Uri>()
        val notes = ArrayList<String>()
        val presets = o.presets.sortedBy { it.ordinal }
        presets.forEachIndexed { pi, preset ->
            if (cancel.get()) return@forEachIndexed
            val base = 0.3f + 0.7f * pi / presets.size
            val span = 0.7f / presets.size
            val (w, h, br) = if (preset == VideoPreset.YOUTUBE && o.uhd) Triple(3840, 2160, 45_000_000) else Triple(preset.w, preset.h, preset.bitrate)
            val dur = durationFor(preset, o, plan, all)
            val shown = pickMedia(ctx, all, plan, o, dur, w, h)
            val name = "ANDOSO_TRAJETO_Dia${day.number}_${preset.tag}_${Storage.stamp()}"
            progress("${preset.title}: desenhando…", base)
            val res = renderOne(ctx, day, preset, w, h, br, dur, scene, plan, shown, counts, o, name, cancel, detail) { f, txt ->
                progress("${preset.title}: $txt", base + span * f)
            }
            shown.forEach { it.card.recycle(); it.pin.recycle() }
            if (res.first != null) uris += res.first!!
            notes += "${preset.title}: ${res.second}"
        }
        scene.texture.recycle()
        detail?.let { AppLog.i("video", "satélite HD: ${it.builds} janelas montadas"); it.release() }
        val secs = (System.currentTimeMillis() - t0) / 1000
        val msg = if (cancel.get()) "Cancelado." else
            (if (uris.isNotEmpty()) "Salvo em DCIM/AndoSo/Trajetos (${uris.size} vídeo${if (uris.size > 1) "s" else ""}) em ${Fmt.seconds(secs)}.\n\n" else "") +
                notes.joinToString("\n") +
                (if (!scene.hasDem) "\n\nAviso: sem o mapa de relevo (sem internet e sem mapa guardado), o terreno saiu plano." else "")
        AppLog.i("video", msg.replace('\n', ' '))
        return Result(uris, msg)
    }

    private fun durationFor(p: VideoPreset, o: VideoOptions, plan: RoutePlan, media: List<DayMedia>): Float {
        val req = if (o.durationSec == -1) p.defaultSec else o.durationSec
        if (req > 0) return req.toFloat()
        val km = plan.total / 1000f
        val n = media.size.coerceAtMost(30)
        return (14f + km * 1.3f + n * PAUSE + 7f).coerceIn(25f, 180f)
    }

    /** Fotos e vídeos de outros apps tirados no horário do dia. */
    fun externalMedia(ctx: Context, day: DiaryDay): List<DayMedia> =
        queryExternal(ctx, day.startMs - 5 * 60_000, (if (day.endMs > 0) day.endMs else System.currentTimeMillis()) + 5 * 60_000)

    private fun queryExternal(ctx: Context, from: Long, to: Long): List<DayMedia> {
        val out = ArrayList<DayMedia>()
        val sel = "${MediaStore.MediaColumns.DATE_TAKEN} BETWEEN ? AND ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} NOT LIKE ?"
        val args = arrayOf(from.toString(), to.toString(), "DCIM/AndoSo%")
        for ((col, kind) in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI to MediaKind.EXTERNA_FOTO, MediaStore.Video.Media.EXTERNAL_CONTENT_URI to MediaKind.EXTERNA_VIDEO)) {
            try {
                ctx.contentResolver.query(col, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_TAKEN), sel, args, null)?.use { c ->
                    while (c.moveToNext()) {
                        val uri = ContentUris.withAppendedId(col, c.getLong(0))
                        out += DayMedia(c.getLong(1), Double.NaN, Double.NaN, kind, uri.toString(), "")
                    }
                }
            } catch (e: Exception) { AppLog.e("video", "não deu para ler as fotos de outros apps", e) }
        }
        AppLog.i("video", "fotos/vídeos de outros apps no horário do dia: ${out.size}")
        return out
    }

    /** Escolhe quais mídias aparecem (cabem ~metade do tempo de voo em pausas) e prepara os cartões. */
    private fun pickMedia(ctx: Context, all: List<DayMedia>, plan: RoutePlan, o: VideoOptions, dur: Float, w: Int, h: Int): List<ShownMedia> {
        val fly = dur - INTRO - OUTRO
        val maxN = max(0, floor(fly * 0.5f / PAUSE).toInt())
        if (maxN == 0) return emptyList()
        data class C(val m: DayMedia, val d: Float)
        val cands = all.mapNotNull { m ->
            val ok = if (m.kind.isStamp) o.showStamps else o.showPhotos
            if (!ok) null else plan.distAtTime(m.time)?.let { C(m, it) }
        }.sortedBy { it.d }
        val stamps = cands.filter { it.m.kind.isStamp }.take(max(1, maxN / 2))
        val others = cands.filter { !it.m.kind.isStamp }
        val room = maxN - stamps.size
        val picked = ArrayList(stamps)
        if (room > 0 && others.isNotEmpty()) {
            if (others.size <= room) picked += others
            else for (i in 0 until room) picked += others[((i + 0.5f) * others.size / room).toInt().coerceIn(0, others.size - 1)]
        }
        // não deixa duas pausas coladas (mínimo 3% da rota entre elas)
        val sorted = picked.sortedBy { it.d }
        val spaced = ArrayList<C>()
        for (c in sorted) if (spaced.isEmpty() || c.d - spaced.last().d > plan.total * 0.03f) spaced += c
        val s = min(w, h) / 1080f
        val portrait = h > w * 1.1f
        val maxW = if (portrait) w * 0.72f else w * 0.40f
        val maxH = if (portrait) h * 0.40f else h * 0.60f
        val tf = SimpleDateFormat("HH:mm", Locale.US)
        return spaced.mapNotNull { c ->
            val thumb = try { ctx.contentResolver.loadThumbnail(Uri.parse(c.m.uri), Size(900, 900), null) } catch (e: Exception) { null }
                ?: return@mapNotNull null
            val km = Geo.km(c.d.toDouble() / plan.total * plan.statsDistance)
            val caption = when {
                c.m.kind.isStamp -> (c.m.label.ifEmpty { "Carimbo" })
                c.m.kind.isVideo -> "▶ ${tf.format(Date(c.m.time))} · km $km"
                else -> "${tf.format(Date(c.m.time))} · km $km"
            }
            val card = makeCard(thumb, caption, maxW, maxH, s)
            val pin = makePin(thumb, s, c.m.kind.isStamp)
            thumb.recycle()
            ShownMedia(c.m, c.d, card, pin)
        }
    }

    private fun makeCard(photo: Bitmap, caption: String, maxW: Float, maxH: Float, s: Float): Bitmap {
        val pad = 18f * s; val capH = 70f * s
        val k = min((maxW - pad * 2) / photo.width, (maxH - pad * 2 - capH) / photo.height)
        val pw = photo.width * k; val ph = photo.height * k
        val cw = (pw + pad * 2).toInt(); val ch = (ph + pad * 2 + capH).toInt()
        val b = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawRoundRect(RectF(0f, 0f, cw.toFloat(), ch.toFloat()), 10f * s, 10f * s, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        c.drawBitmap(photo, null, RectF(pad, pad, pad + pw, pad + ph), Paint(Paint.FILTER_BITMAP_FLAG))
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(40, 40, 40); textSize = 32f * s; textAlign = Paint.Align.CENTER }
        var text = caption
        while (tp.measureText(text) > cw - pad * 2 && text.length > 4) text = text.dropLast(2) + "…"
        c.drawText(text, cw / 2f, pad + ph + capH * 0.62f, tp)
        return b
    }

    private fun makePin(photo: Bitmap, s: Float, round: Boolean): Bitmap {
        val w = (118 * s).toInt(); val h = if (round) w else (90 * s).toInt()
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val border = 6f * s
        if (round) {
            c.drawCircle(w / 2f, h / 2f, w / 2f, white)
            val path = Path().apply { addCircle(w / 2f, h / 2f, w / 2f - border, Path.Direction.CW) }
            c.save(); c.clipPath(path)
            c.drawBitmap(photo, null, centerCrop(photo, w.toFloat(), h.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
            c.restore()
        } else {
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), white)
            c.save(); c.clipRect(border, border, w - border, h - border)
            c.drawBitmap(photo, null, centerCrop(photo, w.toFloat(), h.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
            c.restore()
        }
        return b
    }

    private fun centerCrop(b: Bitmap, w: Float, h: Float): RectF {
        val k = max(w / b.width, h / b.height)
        val bw = b.width * k; val bh = b.height * k
        return RectF((w - bw) / 2, (h - bh) / 2, (w + bw) / 2, (h + bh) / 2)
    }

    // ------------------------------------------------------------------ linha do tempo

    private class Timeline(val total: Float, anchors: List<Float>) {
        val flyEnd = total - OUTRO
        val fly = flyEnd - INTRO
        val a = anchors.sorted()
        val move = max(fly * 0.4f, fly - a.size * PAUSE)
        val pause = if (a.isEmpty()) 0f else (fly - move) / a.size

        private fun seg(u: Float): Float { val c = u.coerceIn(0f, 1f); return 0.65f * c + 0.35f * c * c * (3 - 2 * c) }

        fun progress(t: Float): Float {
            if (t <= INTRO) return 0f
            if (t >= flyEnd) return 1f
            var tt = t - INTRO
            var last = 0f
            for (x in a) {
                val segT = (x - last) * move
                if (tt <= segT) return last + seg(if (segT > 0) tt / segT else 1f) * (x - last)
                tt -= segT
                if (tt <= pause) return x
                tt -= pause
                last = x
            }
            val segT = (1f - last) * move
            return last + seg(if (segT > 0) tt / segT else 1f) * (1f - last)
        }

        /** Índice da foto aberta agora e a fase da animação (0..1). */
        fun photo(t: Float): Pair<Int, Float>? {
            var start = INTRO
            var last = 0f
            a.forEachIndexed { i, x ->
                start += (x - last) * move
                val from = start - 0.2f; val to = start + pause + 0.3f
                if (t in from..to) return Pair(i, (t - from) / (to - from))
                start += pause
                last = x
            }
            return null
        }
    }

    // ------------------------------------------------------------------ câmera

    private class Pose(var tx: Float, var ty: Float, var tz: Float, var dist: Float, var pitch: Float, var heading: Float, var ahead: Float)

    private fun lerpPose(a: Pose, b: Pose, k: Float): Pose {
        var dh = b.heading - a.heading
        while (dh > PI) dh -= (2 * PI).toFloat(); while (dh < -PI) dh += (2 * PI).toFloat()
        // distância em escala logarítmica (zoom suave)
        val ld = exp(ln(a.dist) + (ln(b.dist) - ln(a.dist)) * k)
        return Pose(a.tx + (b.tx - a.tx) * k, a.ty + (b.ty - a.ty) * k, a.tz + (b.tz - a.tz) * k, ld,
            a.pitch + (b.pitch - a.pitch) * k, a.heading + dh * k, a.ahead + (b.ahead - a.ahead) * k)
    }

    private fun ln(v: Float) = kotlin.math.ln(v.toDouble()).toFloat()
    private fun exp(v: Float) = kotlin.math.exp(v.toDouble()).toFloat()
    private fun ease(u: Float): Float { val c = u.coerceIn(0f, 1f); return c * c * (3 - 2 * c) }

    private class Cam(val view: FloatArray, val proj: FloatArray, val vp: FloatArray, val eye: FloatArray)

    private fun camFor(p: Pose, scene: TerrainScene, w: Int, h: Int, fovY: Float): Cam {
        val fx = sin(p.heading); val fz = -cos(p.heading)
        val lx = p.tx + fx * p.dist * p.ahead; val lz = p.tz + fz * p.dist * p.ahead
        var ex = p.tx - fx * p.dist * cos(p.pitch); var ez = p.tz - fz * p.dist * cos(p.pitch)
        var ey = p.ty + p.dist * sin(p.pitch)
        val ground = scene.heightAt(ex.toDouble(), ez.toDouble()) * EXAG
        if (ey < ground + p.dist * 0.15f) ey = ground + p.dist * 0.15f
        val view = FloatArray(16); val proj = FloatArray(16); val vp = FloatArray(16)
        GLM.setLookAtM(view, 0, ex, ey, ez, lx, p.ty, lz, 0f, 1f, 0f)
        val far = p.dist * 14f + max(scene.regionWm, scene.regionHm).toFloat() * 1.5f
        GLM.perspectiveM(proj, 0, fovY, w.toFloat() / h, max(3f, p.dist * 0.02f), far)
        GLM.multiplyMM(vp, 0, proj, 0, view, 0)
        return Cam(view, proj, vp, floatArrayOf(ex, ey, ez))
    }

    private fun project(c: Cam, x: Float, y: Float, z: Float, w: Int, h: Int, out: FloatArray): Boolean {
        val v = floatArrayOf(x, y, z, 1f); val r = FloatArray(4)
        GLM.multiplyMV(r, 0, c.vp, 0, v, 0)
        if (r[3] <= 0.01f) return false
        out[0] = (r[0] / r[3] * 0.5f + 0.5f) * w
        out[1] = (1f - (r[1] / r[3] * 0.5f + 0.5f)) * h
        return true
    }

    // ------------------------------------------------------------------ um vídeo

    private fun renderOne(ctx: Context, day: DiaryDay, preset: VideoPreset, w0: Int, h0: Int, br0: Int, dur: Float,
                          scene: TerrainScene, plan: RoutePlan, shown: List<ShownMedia>, counts: Triple<Int, Int, Int>,
                          o: VideoOptions, name: String, cancel: AtomicBoolean, detail: DetailMap? = null,
                          progress: (Float, String) -> Unit): Pair<Uri?, String> {
        val tmp = File(ctx.cacheDir, "trajeto_tmp.mp4")
        var w = w0; var h = h0; var br = br0
        var enc = try { VideoEncoder(w, h, br, FPS, tmp) } catch (e: Exception) {
            AppLog.e("video", "codificador ${w}x$h recusou; tentando 1080p", e)
            if (max(w, h) > 1920) { val land = w > h; w = if (land) 1920 else 1080; h = if (land) 1080 else 1920; br = 20_000_000 }
            VideoEncoder(w, h, br, FPS, tmp)
        }
        val frames = (dur * FPS).roundToInt()
        val painter = OverlayPainter(w, h, day, plan, scene, shown, counts, o)
        val t0 = System.currentTimeMillis()
        var how = "3D"
        var ok = false
        var gl: GlRenderer? = null
        try {
            val r = GlRenderer(enc.surface, w, h)
            gl = r
            r.uploadTerrain(scene, EXAG)
            val ys = FloatArray(plan.n) { i -> scene.heightAt(plan.x[i].toDouble(), plan.z[i].toDouble()) * EXAG }
            r.uploadRoute(plan.x, ys, plan.z, plan.dist)
            AppLog.i("video", "OpenGL: ${r.info}")
            var lastBuild = -1
            ok = loop(frames, dur, w, h, scene, plan, shown, painter, cancel, progress, enc, null) { params, ptsNs ->
                if (detail != null && params.detailOn > 0.02f && detail.needs(params.lookX, params.lookZ)) {
                    detail.build(params.lookX, params.lookZ)
                    r.setDetail(detail.bitmap, detail.rect)
                    lastBuild++
                }
                r.draw(params, painter.bitmap)
                r.swap(ptsNs)
            }
        } catch (e: Exception) {
            AppLog.e("video", "modo 3D falhou; usando o mapa plano", e)
            try { gl?.release() } catch (_: Exception) {}
            gl = null
            enc.abort()
            enc = VideoEncoder(w, h, br, FPS, tmp)
            how = "mapa plano (o 3D falhou: ${e.message})"
            val flat = FlatMap(scene, w, h, o.lineColor, o.showAhead)
            ok = loop(frames, dur, w, h, scene, plan, shown, painter, cancel, progress, enc, flat) { params, _ ->
                val c = enc.surface.lockHardwareCanvas()
                try { flat.draw(c, plan, params.progress); c.drawBitmap(painter.bitmap, 0f, 0f, null) }
                finally { enc.surface.unlockCanvasAndPost(c) }
            }
        } finally {
            gl?.release()
        }
        val written = if (ok) enc.finish() else { enc.abort(); 0L }
        painter.release()
        if (!ok) { tmp.delete(); return Pair(null, if (cancel.get()) "cancelado" else "falhou (veja o relatório)") }
        progress(0.97f, "juntando ${if (o.musicUri != null) "com a música" else "o arquivo"}…")
        val uri = FinalMux.save(ctx, tmp, o.musicUri, name)
        tmp.delete()
        val secs = (System.currentTimeMillis() - t0) / 1000f
        val info = "${w}x$h, ${dur.roundToInt()} s, ${shown.size} fotos/carimbos, $how, $written quadros em ${"%.0f".format(Locale.US, secs)} s " +
            "(${"%.1f".format(Locale.US, written / max(0.1f, secs))} q/s)"
        AppLog.i("video", "${preset.tag}: $info")
        return Pair(uri, if (uri != null) info else "falhou ao salvar")
    }

    /** O laço dos quadros: câmera, sobreposição e desenho. Devolve false se cancelou. */
    private fun loop(frames: Int, dur: Float, w: Int, h: Int, scene: TerrainScene, plan: RoutePlan, shown: List<ShownMedia>,
                     painter: OverlayPainter, cancel: AtomicBoolean, progress: (Float, String) -> Unit, enc: VideoEncoder,
                     flat: FlatMap?, draw: (GlRenderer.FrameParams, Long) -> Unit): Boolean {
        val tl = Timeline(dur, shown.map { it.d / plan.total })
        val portrait = h > w * 1.1f
        val fovY = if (portrait) 52f else 40f
        val total = plan.total
        val follow = (total * 0.065f).coerceIn(700f, 2400f)
        val look = (total * 0.04f).coerceIn(250f, 900f)
        // visão geral que enquadra a rota inteira
        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var minZ = Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (i in 0 until plan.n) { minX = min(minX, plan.x[i]); maxX = max(maxX, plan.x[i]); minZ = min(minZ, plan.z[i]); maxZ = max(maxZ, plan.z[i]) }
        val cx = (minX + maxX) / 2; val cz = (minZ + maxZ) / 2
        val extent = max(maxX - minX, maxZ - minZ) * 1.15f + 400f
        val fovMin = min(fovY, Math.toDegrees(2 * atan(tan(Math.toRadians(fovY / 2.0)) * w / h)).toFloat())
        val overDist = (extent * 0.62f / tan(Math.toRadians(fovMin / 2.0)).toFloat()).coerceAtLeast(follow * 1.5f)
        val cy = scene.heightAt(cx.toDouble(), cz.toDouble()) * EXAG

        fun headingAt(d: Float): Float {
            val d2 = min(total, d + look); val d1 = if (d2 - d < look * 0.5f) max(0f, d2 - look) else d
            val dx = plan.xAt(d2) - plan.xAt(d1); val dz = plan.zAt(d2) - plan.zAt(d1)
            return atan2(dx, -dz)
        }
        // câmera mais deitada, com céu e horizonte (como nos vídeos do Relive)
        val pitch = Math.toRadians(if (portrait) 26.0 else 21.0).toFloat()
        fun followPose(d: Float, hd: Float) = Pose(plan.xAt(d), scene.heightAt(plan.xAt(d).toDouble(), plan.zAt(d).toDouble()) * EXAG,
            plan.zAt(d), follow, pitch, hd, 0.35f)
        var heading = headingAt(0f)
        val startHeading = heading
        val endHeading = headingAt(total)
        val skyTop = floatArrayOf(0.42f, 0.60f, 0.86f)
        val horizon = floatArrayOf(0.93f, 0.87f, 0.80f)
        val dt = 1f / FPS
        var lastD = 0f
        for (f in 0 until frames) {
            if (cancel.get()) return false
            val t = f * dt
            val frac = tl.progress(t)
            val d = frac * total
            // rumo suavizado
            val target = headingAt(d)
            var dh = target - heading
            while (dh > PI) dh -= (2 * PI).toFloat(); while (dh < -PI) dh += (2 * PI).toFloat()
            // segue as curvas pela distância percorrida (rápido no voo) e pelo tempo (termina a curva nas pausas)
            val moved = abs(d - lastD); lastD = d
            heading += dh * (1f - exp(-(dt / 0.9f + moved / (look * 0.45f))))
            val followK = when {
                t < INTRO -> ease(t / INTRO)
                t > tl.flyEnd -> 1f - ease((t - tl.flyEnd) / 2.2f)
                else -> 1f
            }
            val pose = when {
                t < INTRO -> {
                    val over = Pose(cx, cy, cz, overDist, Math.toRadians(62.0).toFloat(), startHeading, 0f)
                    lerpPose(over, followPose(0f, startHeading), ease(t / INTRO))
                }
                t > tl.flyEnd -> {
                    val k = ease((t - tl.flyEnd) / 2.2f)
                    val orbit = endHeading + Math.toRadians(((t - tl.flyEnd) * 5.0)).toFloat()
                    lerpPose(followPose(total, heading), Pose(cx, cy, cz, overDist, Math.toRadians(58.0).toFloat(), orbit, 0f), k)
                }
                else -> followPose(d, heading)
            }
            val cam = camFor(pose, scene, w, h, fovY)
            val ahead = follow * 0.9f
            val params = GlRenderer.FrameParams(cam.vp, cam.eye, skyTop, horizon,
                pose.dist * 1.6f, pose.dist * 6.5f, d, pose.dist * 0.0075f, (5f + scene.cell.toFloat() * 0.1f) * EXAG,
                lineColor = floatArrayOf(Color.red(painter.o.lineColor) / 255f, Color.green(painter.o.lineColor) / 255f, Color.blue(painter.o.lineColor) / 255f),
                showAhead = if (painter.o.showAhead) 1f else 0f,
                detailOn = followK, lookX = plan.xAt(d) + sin(heading) * ahead, lookZ = plan.zAt(d) - cos(heading) * ahead)
            if (flat != null) {
                flat.prepare(plan, d)
                painter.paint(t, d, tl.flyEnd, dur, tl.photo(t)) { x, _, z, out -> flat.project(x, z, out) }
            } else painter.paint(t, d, tl.flyEnd, dur, tl.photo(t)) { x, y, z, out -> project(cam, x, y, z, w, h, out) }
            draw(params, f * 1_000_000_000L / FPS)
            enc.drain(false)
            if (f % 15 == 0) progress(f.toFloat() / frames * 0.95f, "quadro $f de $frames")
        }
        return true
    }

    // ------------------------------------------------------------------ teste do diagnóstico

    /** Gera um vídeo curto de teste (volta de 3 km em volta da posição) e conta como foi. */
    fun selfTest(ctx: Context, lat: Double, lon: Double, cancel: AtomicBoolean, progress: (String, Float) -> Unit): String {
        val sb = StringBuilder()
        val t0 = System.currentTimeMillis()
        val r = 500.0
        val pts = ArrayList<TrackPoint>()
        val now = System.currentTimeMillis() - 3_600_000
        for (i in 0..300) {
            val a = i / 300.0 * 2 * PI
            val dLat = Math.toDegrees(r * sin(a) / 6_371_000.0)
            val dLon = Math.toDegrees(r * (cos(a) - 1) * (1 + 0.3 * sin(3 * a)) / (6_371_000.0 * cos(Math.toRadians(lat))))
            pts += TrackPoint(now + i * 6000L, lat + dLat, lon + dLon, 800.0, 5f, 1.4f, false)
        }
        val margin = 2500.0
        val dLat = Math.toDegrees(margin / 6_371_000.0); val dLon = Math.toDegrees(margin / (6_371_000.0 * cos(Math.toRadians(lat))))
        val style = if (Tiles.hasMapbox(ctx)) MapStyle.SATELITE_HD else MapStyle.RELEVO
        val scene = TerrainScene.build(ctx, lat - dLat, lon - dLon, lat + dLat, lon + dLon, style, EXAG, cancel) { t, f -> progress(t, f * 0.5f) }
        sb.append("Relevo: ${if (scene.hasDem) "OK" else "FALTOU (terreno plano)"} · altitudes ${scene.minH.toInt()}–${scene.maxH.toInt()} m · grade ${scene.gw}x${scene.gh} · textura ${scene.texture.width}x${scene.texture.height}\n")
        val st = TrackStats().apply { pts.forEach { add(it) } }
        val plan = RoutePlan.build(pts, scene, st.distance, st.movingMs) ?: return sb.append("Rota de teste falhou\n").toString()
        val o = VideoOptions().apply {
            durationSec = 25; this.style = style
            val pr = ctx.getSharedPreferences("ando", Context.MODE_PRIVATE)
            lineColor = LINE_COLORS[pr.getInt("cor_linha", 0).coerceIn(0, LINE_COLORS.size - 1)].second
            showAhead = pr.getBoolean("mostrar_falta", false)
        }
        val detail = if (style == MapStyle.SATELITE_HD) DetailMap(ctx, scene).also { it.prefetch(plan, cancel) { t, f -> progress(t, 0.5f + f * 0.1f) } } else null
        sb.append("Mapa: ${style.title}\n")
        val day = DiaryDay(File(ctx.cacheDir, "teste")).apply { journey = "Teste"; number = 0; startMs = now }
        val res = renderOne(ctx, day, VideoPreset.WHATSAPP, 720, 1280, 6_000_000, 25f, scene, plan, emptyList(), Triple(0, 0, 0), o,
            "ANDOSO_TESTE_3D_${Storage.stamp()}", cancel, detail) { f, t -> progress("Vídeo de teste: $t", 0.6f + f * 0.4f) }
        scene.texture.recycle()
        detail?.let { sb.append("Satélite HD: ${it.builds} janelas, ${it.missing} partes faltando na última\n"); it.release() }
        sb.append("Vídeo de teste: ${if (res.first != null) "OK" else "FALHOU"} · ${res.second}\n")
        sb.append("Tempo total: ${(System.currentTimeMillis() - t0) / 1000} s · salvo em DCIM/AndoSo/Trajetos\n")
        return sb.toString()
    }
}

/**
 * Tudo o que vai por cima do mapa: marcador, fotos, números, perfil de altitude, abertura e resumo.
 * Desenha num bitmap transparente do tamanho do vídeo.
 */
private class OverlayPainter(
    val w: Int, val h: Int, val day: DiaryDay, val plan: RoutePlan, val scene: TerrainScene,
    val shown: List<ShownMedia>, val counts: Triple<Int, Int, Int>, val o: VideoOptions
) {
    val bitmap: Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    private val c = Canvas(bitmap)
    private val s = min(w, h) / 1080f
    private val portrait = h > w * 1.1f
    private val gold = o.lineColor
    private val bold = Typeface.DEFAULT_BOLD
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pt = FloatArray(2)
    private val date = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "BR")).format(Date(day.startMs))

    // retângulos do painel de números e do perfil
    private val statsRect = if (portrait) RectF(40 * s, 90 * s, w - 40 * s, 300 * s) else RectF(40 * s, 40 * s, 40 * s + 900 * s, 250 * s)
    private val profRect = if (portrait) RectF(40 * s, h - 300 * s, w - 40 * s, h - 80 * s) else RectF(40 * s, h - 250 * s, 40 * s + 900 * s, h - 40 * s)
    private val profPath = Path()
    private val profX = FloatArray(301); private val profY = FloatArray(301)

    init {
        val minH = plan.h.minOrNull() ?: 0f; val maxH = plan.h.maxOrNull() ?: 1f
        val e0 = minH - 15f; val e1 = max(maxH + 15f, e0 + 40f)
        val l = profRect.left + 22 * s; val r = profRect.right - 22 * s; val t = profRect.top + 24 * s; val b = profRect.bottom - 22 * s
        for (i in 0..300) {
            val d = plan.total * i / 300f
            profX[i] = l + (r - l) * i / 300f
            profY[i] = b - (plan.hAt(d) - e0) / (e1 - e0) * (b - t)
        }
        profPath.moveTo(profX[0], profY[0]); for (i in 1..300) profPath.lineTo(profX[i], profY[i])
    }

    fun release() = bitmap.recycle()

    fun paint(t: Float, d: Float, flyEnd: Float, dur: Float, photo: Pair<Int, Float>?, proj: (Float, Float, Float, FloatArray) -> Boolean) {
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val ex = RouteVideo.EXAG
        // pinos das fotos já passadas
        for (m in shown) {
            if (m.d > d + 1f) continue
            val x = plan.xAt(m.d); val z = plan.zAt(m.d)
            if (!proj(x, scene.heightAt(x.toDouble(), z.toDouble()) * ex, z, pt)) continue
            val px = pt[0]; val py = pt[1]
            if (px < -200 || px > w + 200 || py < -200 || py > h + 200) continue
            p.color = Color.WHITE; p.strokeWidth = 4f * s
            c.drawLine(px, py, px, py - 54 * s, p)
            c.drawBitmap(m.pin, px - m.pin.width / 2f, py - 54 * s - m.pin.height, null)
        }
        // marcador
        val mx = plan.xAt(d); val mz = plan.zAt(d)
        if (proj(mx, scene.heightAt(mx.toDouble(), mz.toDouble()) * ex, mz, pt)) {
            val pulse = 1f + 0.12f * sin(t * 5f)
            p.style = Paint.Style.FILL
            p.color = (gold and 0x00FFFFFF) or (60 shl 24); c.drawCircle(pt[0], pt[1], 52 * s * pulse, p)
            p.color = Color.argb(90, 0, 0, 0); c.drawCircle(pt[0], pt[1] + 5 * s, 34 * s, p)
            p.color = Color.WHITE; c.drawCircle(pt[0], pt[1], 31 * s, p)
            p.color = gold; c.drawCircle(pt[0], pt[1], 21 * s, p)
        }
        val outroK = if (t > flyEnd + 0.6f) min(1f, (t - flyEnd - 0.6f) / 0.6f) else 0f
        if (o.showStats && outroK < 1f) stats(d, 1f - outroK)
        if (o.showProfile) profile(d)
        photo?.let { (i, ph) -> card(shown[i], ph) }
        if (t < 3.2f) title(if (t < 2.2f) 1f else max(0f, 1f - (t - 2.2f) / 1f))
        if (t > flyEnd + 0.8f) summary(min(1f, (t - flyEnd - 0.8f) / 0.8f))
        if (t > dur - 4.6f) credits(min(1f, (t - (dur - 4.6f)) / 0.6f))
        signature()
        // crédito do satélite HD na tela o tempo todo
        if (o.style == MapStyle.SATELITE_HD && t <= dur - 4.6f) text(Tiles.CREDIT_MAPBOX, 40 * s, profRect.top - 14 * s, 19f, Color.WHITE, alpha = 0.85f)
    }

    private fun text(str: String, x: Float, y: Float, size: Float, color: Int, b: Boolean = false, align: Paint.Align = Paint.Align.LEFT, alpha: Float = 1f) {
        tp.textSize = size * s; tp.color = color; tp.typeface = if (b) bold else Typeface.DEFAULT; tp.textAlign = align
        tp.alpha = (Color.alpha(color) * alpha).toInt()
        tp.setShadowLayer(3f * s, 0f, 1f * s, Color.argb((120 * alpha).toInt(), 0, 0, 0))
        c.drawText(str, x, y, tp)
        tp.clearShadowLayer()
    }

    private fun panel(r: RectF, alpha: Float, color: Int = Color.BLACK, a: Int = 145) {
        p.style = Paint.Style.FILL
        p.color = color; p.alpha = (a * alpha).toInt()
        c.drawRoundRect(r, 28 * s, 28 * s, p)
        p.alpha = 255
    }

    private fun stats(d: Float, a: Float) {
        panel(statsRect, a)
        text(day.title, statsRect.left + 40 * s, statsRect.top + 62 * s, 44f, Color.WHITE, true, alpha = a)
        val km = d / plan.total * plan.statsDistance
        val mv = plan.movingAt(d)
        val vals = listOf(
            Geo.km(km) to "km",
            "${plan.hAt(d).roundToInt()}" to "m altitude",
            "↑${plan.ascentAt(d).roundToInt()}" to "m subidos",
            Geo.hm(mv) to "andando")
        val colW = (statsRect.width() - 80 * s) / 4
        vals.forEachIndexed { j, (v, l) ->
            val x = statsRect.left + 40 * s + j * colW
            text(v, x, statsRect.top + 140 * s, 48f, gold, true, alpha = a)
            text(l, x, statsRect.top + 180 * s, 24f, Color.rgb(230, 230, 230), alpha = a)
        }
    }

    private fun profile(d: Float) {
        panel(profRect, 1f, a = 130)
        val i = ((d / plan.total) * 300).toInt().coerceIn(0, 300)
        // área percorrida
        val fill = Path()
        fill.moveTo(profX[0], profRect.bottom - 22 * s)
        for (k in 0..i) fill.lineTo(profX[k], profY[k])
        fill.lineTo(profX[i], profRect.bottom - 22 * s); fill.close()
        p.style = Paint.Style.FILL
        p.shader = LinearGradient(0f, profRect.top, 0f, profRect.bottom, (gold and 0x00FFFFFF) or (220 shl 24), (gold and 0x00FFFFFF) or (120 shl 24), Shader.TileMode.CLAMP)
        c.drawPath(fill, p)
        p.shader = null
        p.style = Paint.Style.STROKE; p.strokeWidth = 3f * s; p.color = Color.argb(150, 255, 255, 255)
        c.drawPath(profPath, p)
        p.style = Paint.Style.FILL
        // fotos no perfil
        for (m in shown) {
            val k = ((m.d / plan.total) * 300).toInt().coerceIn(0, 300)
            p.color = if (m.media.kind.isStamp) Color.rgb(120, 170, 255) else Color.WHITE
            c.drawCircle(profX[k], profRect.top + 14 * s, 5 * s, p)
        }
        p.color = Color.WHITE; c.drawCircle(profX[i], profY[i], 10 * s, p)
    }

    private fun card(m: ShownMedia, ph: Float) {
        val a = min(1f, min(ph / 0.16f, (1f - ph) / 0.16f)).coerceIn(0f, 1f)
        if (a <= 0f) return
        val k = 0.6f + 0.4f * (a * a * (3 - 2 * a))
        val cx = if (portrait) w / 2f else w * 0.70f
        val cy = if (portrait) h * 0.43f else h * 0.47f
        c.save()
        c.translate(cx, cy + (1 - a) * 120 * s)
        c.rotate(if (m.d.toInt() % 2 == 0) -3f else 2.5f)
        c.scale(k, k)
        // sombra
        p.style = Paint.Style.FILL; p.color = Color.argb((90 * a).toInt(), 0, 0, 0)
        c.drawRoundRect(RectF(-m.card.width / 2f + 10 * s, -m.card.height / 2f + 16 * s, m.card.width / 2f + 10 * s, m.card.height / 2f + 16 * s), 14 * s, 14 * s, p)
        val bp = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = (255 * a).toInt() }
        c.drawBitmap(m.card, -m.card.width / 2f, -m.card.height / 2f, bp)
        c.restore()
    }

    private fun title(a: Float) {
        if (a <= 0f) return
        val top = h / 2f - 210 * s; val bottom = h / 2f + 190 * s
        p.style = Paint.Style.FILL; p.color = Color.argb((190 * a).toInt(), 11, 21, 48)
        c.drawRect(0f, top, w.toFloat(), bottom, p)
        val big = if (o.signature == 2) day.journey else "Ando Só"
        text(big, w / 2f, h / 2f - 30 * s, 112f, Color.WHITE, true, Paint.Align.CENTER, a)
        text("${day.journey} · Dia ${day.number}", w / 2f, h / 2f + 70 * s, 44f, gold, false, Paint.Align.CENTER, a)
        text(date, w / 2f, h / 2f + 130 * s, 32f, Color.rgb(220, 220, 220), false, Paint.Align.CENTER, a)
    }

    private fun summary(a: Float) {
        val r = if (portrait) RectF(60 * s, 90 * s + (1 - a) * 60 * s, w - 60 * s, 720 * s + (1 - a) * 60 * s)
        else RectF(60 * s, h / 2f - 330 * s, 60 * s + 900 * s, h / 2f + 330 * s)
        panel(r, a, Color.rgb(11, 21, 48), 225)
        text("Dia ${day.number} concluído", r.centerX(), r.top + 100 * s, 62f, Color.WHITE, true, Paint.Align.CENTER, a)
        val rows = listOf(
            "${Geo.km(plan.statsDistance)} km" to "percorridos",
            "↑ ${plan.ascentTotal.roundToInt()} m" to "de subida",
            Geo.hm(plan.movingTotal) to "caminhando")
        rows.forEachIndexed { j, (v, l) ->
            val y = r.top + 215 * s + j * 100 * s
            text(v, r.left + 70 * s, y, 56f, gold, true, alpha = a)
            text(l, r.right - 70 * s, y, 32f, Color.rgb(230, 230, 230), false, Paint.Align.RIGHT, a)
        }
        val (f, v, st) = counts
        val line = listOfNotNull(if (f > 0) "$f fotos" else null, if (v > 0) "$v vídeos" else null, if (st > 0) "$st carimbos" else null).joinToString(" · ")
        if (line.isNotEmpty()) text(line, r.centerX(), r.top + 530 * s, 34f, Color.rgb(230, 230, 230), false, Paint.Align.CENTER, a)
        if (o.signature == 0) text(Selos.HANDLE, r.centerX(), r.bottom - 34 * s, 40f, Color.WHITE, true, Paint.Align.CENTER, a)
    }

    private fun credits(a: Float) {
        val lines = mutableListOf(Tiles.CREDIT_DEM)
        if (o.style == MapStyle.SATELITE) lines += Tiles.CREDIT_SAT
        if (o.style == MapStyle.SATELITE_HD) lines += Tiles.CREDIT_MAPBOX
        var y = profRect.top - 14 * s - (lines.size - 1) * 24 * s
        tp.textSize = 19f * s
        for (l in lines) {
            var str = l
            while (tp.measureText(str) > w - 80 * s && str.length > 10) str = str.dropLast(2)
            text(str, 40 * s, y, 19f, Color.WHITE, alpha = a * 0.9f)
            y += 24 * s
        }
    }

    private fun signature() {
        val y = if (portrait) h - 34 * s else h - 40 * s
        when (o.signature) {
            0 -> text(Selos.HANDLE, w - 40 * s, y, 30f, Color.WHITE, true, Paint.Align.RIGHT, 0.9f)
            1 -> {
                Selos.drawMark(c, w - 66 * s, y - 12 * s, 24 * s)
                text("Ando Só", w - 100 * s, y, 28f, Color.WHITE, true, Paint.Align.RIGHT, 0.9f)
            }
        }
    }
}

/** Reserva: se o 3D falhar, um mapa visto de cima que segue a trilha girando junto. */
private class FlatMap(val scene: TerrainScene, val w: Int, val h: Int, val color: Int, val showAhead: Boolean) {
    private val world = Matrix()
    private val tex = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val pts = FloatArray(2)

    /** Monta o enquadramento do quadro: segue o ponto atual, virado para onde a trilha vai. */
    fun prepare(plan: RoutePlan, d: Float) {
        val tx = plan.xAt(d); val tz = plan.zAt(d)
        val metersPerPx = min(plan.total * 0.08f, 2500f).coerceAtLeast(600f) / h * 1.6f
        val d2 = min(plan.total, d + 300f); val d1 = if (d2 - d < 150f) max(0f, d2 - 300f) else d
        val hd = Math.toDegrees(atan2((plan.xAt(d2) - plan.xAt(d1)).toDouble(), -(plan.zAt(d2) - plan.zAt(d1)).toDouble())).toFloat()
        world.reset()
        world.postTranslate(-tx, -tz); world.postRotate(-hd); world.postScale(1f / metersPerPx, 1f / metersPerPx); world.postTranslate(w / 2f, h * 0.6f)
        tex.reset()
        tex.postScale((scene.regionWm / scene.texture.width).toFloat(), (scene.regionHm / scene.texture.height).toFloat())
        tex.postConcat(world)
    }

    fun project(x: Float, z: Float, out: FloatArray): Boolean {
        out[0] = x; out[1] = z; world.mapPoints(out); return true
    }

    fun draw(c: Canvas, plan: RoutePlan, d: Float) {
        c.drawColor(Color.rgb(237, 222, 204))
        c.drawBitmap(scene.texture, tex, paint)
        val done = Path(); val todo = Path()
        val stepI = max(1, plan.n / 1500)
        var i = 0
        while (i < plan.n) {
            pts[0] = plan.x[i]; pts[1] = plan.z[i]; world.mapPoints(pts)
            if (plan.dist[i] <= d) { if (done.isEmpty) done.moveTo(pts[0], pts[1]) else done.lineTo(pts[0], pts[1]) }
            else { if (todo.isEmpty) todo.moveTo(pts[0], pts[1]) else todo.lineTo(pts[0], pts[1]) }
            i += stepI
        }
        val s = min(w, h) / 1080f
        if (showAhead) { line.color = Color.argb(190, 255, 255, 255); line.strokeWidth = 8 * s; c.drawPath(todo, line) }
        line.color = Color.rgb(40, 28, 15); line.strokeWidth = 16 * s; c.drawPath(done, line)
        line.color = color; line.strokeWidth = 10 * s; c.drawPath(done, line)
    }
}
