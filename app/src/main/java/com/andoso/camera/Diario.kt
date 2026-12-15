package com.andoso.camera

import android.content.Context
import android.location.Location
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class MediaKind(val title: String) {
    FOTO("Foto"), VIDEO("Vídeo"), CARIMBO_FOTO("Carimbo"), CARIMBO_DIGITAL("Carimbo digital"),
    EXTERNA_FOTO("Foto de outro app"), EXTERNA_VIDEO("Vídeo de outro app");

    val isStamp get() = this == CARIMBO_FOTO || this == CARIMBO_DIGITAL
    val isVideo get() = this == VIDEO || this == EXTERNA_VIDEO
}

/** Uma foto, vídeo ou carimbo ligado a um ponto da trilha. */
data class DayMedia(
    val time: Long, val lat: Double, val lon: Double,
    val kind: MediaKind, val uri: String, val label: String
)

/** Um dia de caminhada: pasta com meta.json, trilha.csv e midias.csv. */
class DiaryDay(val dir: File) {
    val id: String get() = dir.name
    var journey = "Caminho da Fé"
    var number = 1
    var startMs = 0L
    var endMs = 0L
    var startPlace = ""
    var endPlace = ""

    val active get() = endMs == 0L
    val title get() = "$journey · Dia $number"

    fun dateText(): String = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "BR")).format(Date(startMs))

    fun load(): DiaryDay {
        val f = File(dir, "meta.json")
        if (f.exists()) try {
            val j = JSONObject(f.readText())
            journey = j.optString("journey", journey)
            number = j.optInt("number", number)
            startMs = j.optLong("start", 0)
            endMs = j.optLong("end", 0)
            startPlace = j.optString("startPlace", "")
            endPlace = j.optString("endPlace", "")
        } catch (e: Exception) { AppLog.e("diario", "meta ilegível em $id", e) }
        return this
    }

    fun save() {
        val j = JSONObject()
            .put("journey", journey).put("number", number)
            .put("start", startMs).put("end", endMs)
            .put("startPlace", startPlace).put("endPlace", endPlace)
        File(dir, "meta.json").writeText(j.toString(2))
    }

    val trackFile get() = File(dir, "trilha.csv")
    val mediaFile get() = File(dir, "midias.csv")
}

/**
 * O Diário do Peregrino: guarda os dias, a trilha do GPS, as fotos e os carimbos de cada dia.
 * Tudo fica na memória interna do app (some só se o app for desinstalado); a trilha também
 * pode ser exportada em GPX para Download/AndoSo.
 */
object Diario {
    private const val PREF_ACTIVE = "diario_ativo"

    /** Última posição boa recebida (para marcar fotos). Atualizada pelo serviço de GPS. */
    @Volatile var lastLocation: Location? = null

    /** Quando ligado, a próxima foto tirada vira "foto do carimbo da credencial". */
    @Volatile var pendingStampPhoto = false
    @Volatile var pendingStampLabel = ""

    // Estado ao vivo (o serviço escreve, a tela lê)
    @Volatile var liveStats: TrackStats? = null
    @Volatile var livePaused = false
    @Volatile var liveSatellites = 0
    @Volatile var liveStatus = ""

    fun root(ctx: Context): File = File(ctx.filesDir, "diario").apply { mkdirs() }

    fun days(ctx: Context): List<DiaryDay> =
        (root(ctx).listFiles { f -> f.isDirectory } ?: emptyArray())
            .map { DiaryDay(it).load() }
            .sortedByDescending { it.startMs }

    fun day(ctx: Context, id: String): DiaryDay? =
        File(root(ctx), id).takeIf { it.isDirectory }?.let { DiaryDay(it).load() }

    fun activeDay(ctx: Context): DiaryDay? {
        val id = ctx.getSharedPreferences("ando", Context.MODE_PRIVATE).getString(PREF_ACTIVE, null) ?: return null
        return day(ctx, id)?.takeIf { it.active }
    }

    fun journeyName(ctx: Context): String =
        ctx.getSharedPreferences("ando", Context.MODE_PRIVATE).getString("jornada", "Caminho da Fé") ?: "Caminho da Fé"

    fun setJourneyName(ctx: Context, name: String) {
        ctx.getSharedPreferences("ando", Context.MODE_PRIVATE).edit().putString("jornada", name).apply()
    }

    /** Próximo número de dia dentro da jornada. */
    fun nextNumber(ctx: Context, journey: String): Int =
        (days(ctx).filter { it.journey == journey }.maxOfOrNull { it.number } ?: 0) + 1

    fun startDay(ctx: Context, journey: String, number: Int): DiaryDay {
        val id = "dia_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val d = DiaryDay(File(root(ctx), id).apply { mkdirs() })
        d.journey = journey; d.number = number; d.startMs = System.currentTimeMillis()
        d.save()
        ctx.getSharedPreferences("ando", Context.MODE_PRIVATE).edit().putString(PREF_ACTIVE, id).apply()
        AppLog.i("diario", "dia iniciado: ${d.title} ($id)")
        return d
    }

    fun endDay(ctx: Context) {
        val d = activeDay(ctx) ?: return
        d.endMs = System.currentTimeMillis()
        d.save()
        ctx.getSharedPreferences("ando", Context.MODE_PRIVATE).edit().remove(PREF_ACTIVE).apply()
        AppLog.i("diario", "dia encerrado: ${d.title} · ${readTrack(d).size} pontos")
    }

    fun deleteDay(ctx: Context, d: DiaryDay) {
        if (activeDay(ctx)?.id == d.id) return
        d.dir.deleteRecursively()
    }

    // ------------------------------------------------------------------ trilha

    @Synchronized
    fun appendPoint(d: DiaryDay, p: TrackPoint) {
        d.trackFile.appendText(String.format(Locale.US, "%d,%.7f,%.7f,%.1f,%.1f,%.2f,%d\n",
            p.time, p.lat, p.lon, p.alt, p.acc, p.speed, if (p.paused) 1 else 0))
    }

    fun readTrack(d: DiaryDay): List<TrackPoint> {
        val f = d.trackFile
        if (!f.exists()) return emptyList()
        val out = ArrayList<TrackPoint>()
        f.forEachLine { line ->
            val c = line.split(',')
            if (c.size >= 7) try {
                out += TrackPoint(c[0].toLong(), c[1].toDouble(), c[2].toDouble(), c[3].toDouble(),
                    c[4].toFloat(), c[5].toFloat(), c[6] == "1")
            } catch (_: Exception) {}
        }
        return out
    }

    fun stats(d: DiaryDay): TrackStats = TrackStats().apply { readTrack(d).forEach { add(it) } }

    // ------------------------------------------------------------------ mídias

    @Synchronized
    fun addMedia(d: DiaryDay, m: DayMedia) {
        val label = m.label.replace(',', ' ').replace('\n', ' ')
        d.mediaFile.appendText(String.format(Locale.US, "%d,%.7f,%.7f,%s,%s,%s\n",
            m.time, m.lat, m.lon, m.kind.name, m.uri, label))
    }

    /** Fotos/vídeos que você tirou do vídeo do trajeto (guardado por dia). */
    fun excluded(d: DiaryDay): MutableSet<String> {
        val f = java.io.File(d.dir, "fora_do_video.txt")
        return if (f.exists()) f.readLines().filter { it.isNotBlank() }.toMutableSet() else mutableSetOf()
    }

    fun setExcluded(d: DiaryDay, uris: Set<String>) {
        java.io.File(d.dir, "fora_do_video.txt").writeText(uris.joinToString("\n"))
    }

    fun readMedia(d: DiaryDay): List<DayMedia> {
        val f = d.mediaFile
        if (!f.exists()) return emptyList()
        val out = ArrayList<DayMedia>()
        f.forEachLine { line ->
            val c = line.split(',', limit = 6)
            if (c.size >= 6) try {
                out += DayMedia(c[0].toLong(), c[1].toDouble(), c[2].toDouble(),
                    MediaKind.valueOf(c[3]), c[4], c[5])
            } catch (_: Exception) {}
        }
        return out
    }

    /**
     * Chamado pelo Storage sempre que uma foto ou vídeo é salvo na galeria.
     * Se tiver um dia em andamento, liga a mídia ao ponto atual da trilha.
     */
    fun onMediaSaved(ctx: Context, uri: Uri, mime: String) {
        try {
            val d = activeDay(ctx) ?: return
            val loc = lastLocation
            val stamp = pendingStampPhoto && mime.startsWith("image/")
            val kind = when {
                stamp -> MediaKind.CARIMBO_FOTO
                mime.startsWith("video/") -> MediaKind.VIDEO
                else -> MediaKind.FOTO
            }
            val label = if (stamp) pendingStampLabel else ""
            if (stamp) { pendingStampPhoto = false; pendingStampLabel = "" }
            addMedia(d, DayMedia(System.currentTimeMillis(), loc?.latitude ?: Double.NaN, loc?.longitude ?: Double.NaN,
                kind, uri.toString(), label))
            AppLog.i("diario", "${kind.title} ligada ao ${d.title}")
        } catch (e: Exception) { AppLog.e("diario", "falha ao ligar mídia ao dia", e) }
    }

    // ------------------------------------------------------------------ exportação

    fun gpx(d: DiaryDay): String {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"Ando Só Câmera\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        sb.append("<metadata><name>${xml(d.title)}</name><time>${iso.format(Date(d.startMs))}</time></metadata>\n")
        for (m in readMedia(d)) if (!m.lat.isNaN()) {
            sb.append(String.format(Locale.US, "<wpt lat=\"%.7f\" lon=\"%.7f\"><time>%s</time><name>%s</name></wpt>\n",
                m.lat, m.lon, iso.format(Date(m.time)), xml(if (m.label.isNotEmpty()) m.label else m.kind.title)))
        }
        sb.append("<trk><name>${xml(d.title)}</name><trkseg>\n")
        for (p in readTrack(d)) {
            if (p.acc > 50f) continue
            sb.append(String.format(Locale.US, "<trkpt lat=\"%.7f\" lon=\"%.7f\"><ele>%.1f</ele><time>%s</time></trkpt>\n",
                p.lat, p.lon, p.alt, iso.format(Date(p.time))))
        }
        sb.append("</trkseg></trk>\n</gpx>\n")
        return sb.toString()
    }

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** Resumo para o relatório de diagnóstico. */
    fun diagnostics(ctx: Context): String = buildString {
        val all = days(ctx)
        append("Dias gravados: ${all.size} · dia em andamento: ${activeDay(ctx)?.title ?: "nenhum"}\n")
        for (d in all.take(4)) {
            val tr = readTrack(d)
            val st = TrackStats().apply { tr.forEach { add(it) } }
            val accs = tr.map { it.acc }.sorted()
            val medAcc = if (accs.isEmpty()) 0f else accs[accs.size / 2]
            val paused = tr.count { it.paused }
            append("· ${d.title} (${d.dateText()}): ${tr.size} pontos, ${Geo.km(st.distance)} km, " +
                "em movimento ${Geo.hm(st.movingMs)}, ↑${st.ascent.toInt()} m, precisão mediana ${medAcc.toInt()} m, " +
                "maior falha ${st.maxGapMs / 1000}s, pausados $paused, mídias ${readMedia(d).size}\n")
        }
        append("Estado ao vivo: ${liveStatus.ifEmpty { "-" }} · satélites $liveSatellites\n")
    }
}
