package com.andoso.camera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Uma hora da previsão. */
class SkyHour(
    val time: Long, val temp: Double, val rainProb: Int, val rain: Double,
    val cloud: Int, val low: Int, val mid: Int, val high: Int,
    val humidity: Int, val wind: Double, val gust: Double, val visibility: Double, val code: Int
) {
    var sunAlt = 0.0; var moonAlt = 0.0; var moonIllum = 0.0; var gcAlt = 0.0
    /** Nota do céu para astrofotografia (0..100). Só faz sentido à noite. */
    var astro = 0
    /** Céu aberto (%) segundo cada modelo (europeu, americano, alemão); -1 = sem dado. */
    var modelClear: IntArray? = null
    /** Diferença entre o modelo mais otimista e o mais pessimista (pontos de céu aberto); -1 = sem comparação. */
    var spread = -1
}

/**
 * Previsão do céu: tempo hora a hora do Open-Meteo (sem chave) + Sol, Lua e Via Láctea calculados no app.
 * A última previsão fica guardada para consultar sem sinal.
 */
object SkyForecast {
    const val CREDIT = "Previsão: Open-Meteo.com (CC BY 4.0)"

    class Data(val lat: Double, val lon: Double, val fetched: Long, val hours: List<SkyHour>, val place: String)

    private fun cacheFile(ctx: Context) = File(ctx.filesDir, "ceu.json")

    fun fetch(ctx: Context, lat: Double, lon: Double): Data {
        val url = String.format(Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&timezone=auto&forecast_days=4" +
                "&timeformat=unixtime&hourly=temperature_2m,precipitation_probability,precipitation,cloud_cover," +
                "cloud_cover_low,cloud_cover_mid,cloud_cover_high,relative_humidity_2m,wind_speed_10m,wind_gusts_10m,visibility,weather_code",
            lat, lon)
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", "AndoSoCamera/2.2 (app pessoal)")
        val code = c.responseCode
        if (code != 200) { c.disconnect(); throw RuntimeException("previsão respondeu HTTP $code") }
        val body = c.inputStream.bufferedReader().readText()
        c.disconnect()
        val place = Places.name(ctx, lat, lon, withHood = true)
        val models = try { fetchModels(lat, lon) } catch (e: Exception) { AppLog.e("ceu", "comparação de modelos falhou", e); null }
        val j = JSONObject(body).put("_lat", lat).put("_lon", lon).put("_fetched", System.currentTimeMillis()).put("_place", place)
        if (models != null) j.put("_models", models)
        cacheFile(ctx).writeText(j.toString())
        return parse(j)
    }

    /** Modelos comparados: id no Open-Meteo e nome curto. */
    val MODELS = listOf("ecmwf_ifs025" to "europeu", "gfs_seamless" to "americano", "icon_seamless" to "alemão")

    /** Segunda consulta, só nuvens por camada, de três modelos separados (para saber se eles concordam). */
    private fun fetchModels(lat: Double, lon: Double): JSONObject {
        val url = String.format(Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&timezone=auto&forecast_days=4&timeformat=unixtime" +
                "&hourly=cloud_cover_low,cloud_cover_mid,cloud_cover_high&models=%s", lat, lon, MODELS.joinToString(",") { it.first })
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", "AndoSoCamera/2.9 (app pessoal)")
        val code = c.responseCode
        if (code != 200) { c.disconnect(); throw RuntimeException("modelos responderam HTTP $code") }
        val body = c.inputStream.bufferedReader().readText()
        c.disconnect()
        val h = JSONObject(body).getJSONObject("hourly")
        val found = MODELS.filter { h.has("cloud_cover_low_${it.first}") }.map { it.second }
        AppLog.i("ceu", "modelos comparados: ${found.ifEmpty { listOf("nenhum") }.joinToString()}")
        return h
    }

    /** Céu aberto (0..100) pelas três camadas; as baixas tapam mais. */
    fun clearPct(low: Int, mid: Int, high: Int): Int =
        (100 * (1 - low / 100.0) * (1 - 0.8 * mid / 100.0) * (1 - 0.5 * high / 100.0)).roundToInt().coerceIn(0, 100)

    fun cached(ctx: Context): Data? = try { cacheFile(ctx).takeIf { it.exists() }?.let { parse(JSONObject(it.readText())) } } catch (_: Exception) { null }

    private fun parse(j: JSONObject): Data {
        val lat = j.getDouble("_lat"); val lon = j.getDouble("_lon")
        val h = j.getJSONObject("hourly")
        val t = h.getJSONArray("time")
        fun i(name: String, k: Int) = h.optJSONArray(name)?.optInt(k, 0) ?: 0
        fun d(name: String, k: Int) = h.optJSONArray(name)?.optDouble(k, 0.0) ?: 0.0
        // comparação de modelos (pode não existir em previsões antigas ou se a consulta falhou)
        val mh = j.optJSONObject("_models")
        val mIndex = HashMap<Long, Int>()
        mh?.optJSONArray("time")?.let { mt -> for (q in 0 until mt.length()) mIndex[mt.getLong(q) * 1000] = q }
        fun mVal(name: String, q: Int): Int {
            val a = mh?.optJSONArray(name) ?: return -1
            return if (q >= a.length() || a.isNull(q)) -1 else a.optInt(q, -1)
        }
        val out = ArrayList<SkyHour>()
        for (k in 0 until t.length()) {
            val ms = t.getLong(k) * 1000
            val sh = SkyHour(ms, d("temperature_2m", k), i("precipitation_probability", k), d("precipitation", k),
                i("cloud_cover", k), i("cloud_cover_low", k), i("cloud_cover_mid", k), i("cloud_cover_high", k),
                i("relative_humidity_2m", k), d("wind_speed_10m", k), d("wind_gusts_10m", k), d("visibility", k), i("weather_code", k))
            sh.sunAlt = SkyMath.sunAlt(ms, lat, lon)
            sh.moonAlt = SkyMath.moonAlt(ms, lat, lon)
            sh.moonIllum = SkyMath.moonIllumination(ms).first
            sh.gcAlt = SkyMath.galacticCenterAlt(ms, lat, lon)
            sh.astro = astroScore(sh)
            mIndex[ms]?.let { q ->
                val arr = IntArray(MODELS.size) { m ->
                    val id = MODELS[m].first
                    val lo = mVal("cloud_cover_low_$id", q); val mi = mVal("cloud_cover_mid_$id", q); val hi = mVal("cloud_cover_high_$id", q)
                    if (lo < 0 || mi < 0 || hi < 0) -1 else clearPct(lo, mi, hi)
                }
                val vals = arr.filter { it >= 0 } + clearPct(sh.low, sh.mid, sh.high)
                sh.modelClear = arr
                if (vals.size >= 3) sh.spread = vals.max() - vals.min()
            }
            out += sh
        }
        return Data(lat, lon, j.optLong("_fetched"), out, j.optString("_place", ""))
    }

    /** Nota de 0 a 100: nuvens (as baixas pesam mais), Lua no céu, crepúsculo, umidade, chuva e névoa. */
    fun astroScore(h: SkyHour): Int {
        if (h.sunAlt > -12) return 0
        var s = clearPct(h.low, h.mid, h.high).toDouble()
        if (h.moonAlt > 0) s *= 1 - 0.6 * h.moonIllum * min(1.0, (h.moonAlt + 5) / 25)
        if (h.sunAlt > -18) s *= 0.65
        if (h.humidity >= 95) s *= 0.8
        if (h.rainProb >= 40) s *= 0.6
        if (h.visibility in 1.0..9_999.0) s *= 0.8
        return s.roundToInt().coerceIn(0, 100)
    }

    /** Quanto dá para confiar nas horas dadas: pela maior discordância entre os modelos. null = sem comparação. */
    fun confidence(hours: List<SkyHour>): String? {
        val sp = hours.filter { it.spread >= 0 }.maxOfOrNull { it.spread } ?: return null
        return when { sp <= 25 -> "confiável"; sp <= 50 -> "mais ou menos"; else -> "incerta" }
    }

    fun confidenceColor(c: String?) = when (c) {
        "confiável" -> Color.rgb(52, 199, 89); "mais ou menos" -> Color.rgb(255, 184, 56); "incerta" -> Color.rgb(255, 90, 70); else -> Color.rgb(150, 150, 150)
    }

    fun label(score: Int) = when {
        score >= 80 -> "Excelente"; score >= 60 -> "Bom"; score >= 40 -> "Regular"; score > 0 -> "Ruim"; else -> "-"
    }

    fun color(score: Int) = when {
        score >= 80 -> Color.rgb(52, 199, 89); score >= 60 -> Color.rgb(160, 210, 70)
        score >= 40 -> Color.rgb(255, 184, 56); score > 0 -> Color.rgb(255, 90, 70); else -> Color.rgb(90, 90, 90)
    }

    fun skyText(cloud: Int) = when { cloud < 20 -> "limpo"; cloud < 50 -> "poucas nuvens"; cloud < 80 -> "parcialmente nublado"; else -> "encoberto" }

    /** Resumo curto da melhor janela da noite que vem (para o painel Astro). */
    fun tonightSummary(ctx: Context): String? {
        val d = cached(ctx) ?: return null
        if (System.currentTimeMillis() - d.fetched > 12 * 3600_000L) return null
        val now = System.currentTimeMillis()
        val night = d.hours.filter { it.time >= now - 3600_000 && it.time <= now + 20 * 3600_000 && it.sunAlt < -12 }
        if (night.isEmpty()) return null
        val best = night.maxByOrNull { it.astro } ?: return null
        val good = night.filter { it.astro >= 60 }
        val hf = SimpleDateFormat("HH'h'", Locale.US)
        val conf = confidence(night.filter { it.astro > 0 })?.let { ", previsão $it" } ?: ""
        return (if (good.isEmpty()) "Céu desta noite: ${label(best.astro).lowercase()} (melhor às ${hf.format(Date(best.time))}, nota ${best.astro})"
        else "Céu desta noite: bom de ${hf.format(Date(good.first().time))} a ${hf.format(Date(good.last().time + 3600_000))} (melhor nota ${best.astro})") + conf
    }
}

/** Tela "Céu de hoje": previsão para fotos de dia e de noite, com nota do céu para astrofotografia. */
class CeuActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var content: LinearLayout
    private fun dp(v: Int) = Ui.dp(this, v)
    private val hf = SimpleDateFormat("HH:mm", Locale.US)
    private val df = SimpleDateFormat("EEEE, dd/MM", Locale("pt", "BR"))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(24)) }
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.rgb(10, 14, 30)); addView(content) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(0, b.top, 0, b.bottom); insets
        }
        setContentView(scroll)
        SkyForecast.cached(this)?.let { show(it, offline = true) } ?: header("Buscando a previsão…")
        refresh()
    }

    private fun refresh() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 3)
            return
        }
        if (SkyForecast.cached(this) == null) { content.removeAllViews(); header("Achando onde você está…") }
        else android.widget.Toast.makeText(this, "Achando onde você está…", android.widget.Toast.LENGTH_SHORT).show()
        Loc.fresh(this) { loc ->
            if (loc == null) {
                content.removeAllViews()
                header("Não achei sua localização. Ligue a localização do celular e toque em Atualizar.")
                return@fresh
            }
            fetchFor(loc.latitude to loc.longitude)
        }
    }

    private fun fetchFor(ll: Pair<Double, Double>) {
        worker.execute {
            try {
                val d = SkyForecast.fetch(this, ll.first, ll.second)
                AppLog.i("ceu", "previsão atualizada (${d.hours.size} horas)")
                runOnUiThread { show(d, offline = false) }
            } catch (e: Exception) {
                AppLog.e("ceu", "previsão falhou", e)
                runOnUiThread {
                    val c = SkyForecast.cached(this)
                    if (c != null) show(c, offline = true, error = "Sem internet agora: mostrando a última previsão guardada.")
                    else { content.removeAllViews(); header("Não deu para buscar a previsão: ${e.message}") }
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 3) {
            if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) refresh()
            else { content.removeAllViews(); header("Preciso da sua localização para a previsão do lugar onde você está.") }
        }
    }

    private fun header(msg: String) {
        content.addView(Ui.row(this, Ui.chip(this, "‹ Câmera") { finish() },
            Ui.text(this, "Céu de hoje", 22f, Color.WHITE, true).apply { setPadding(dp(10), 0, 0, 0) }))
        content.addView(Ui.text(this, msg, 14f, 0xFFCCCCCC.toInt()).apply { setPadding(0, dp(10), 0, 0) })
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.rounded(0x22FFFFFF, dp(14).toFloat())
        setPadding(dp(14), dp(10), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
    }

    private fun t(s: String, size: Float = 13f, color: Int = 0xFFDDDDDD.toInt(), bold: Boolean = false) =
        Ui.text(this, s, size, color, bold).apply { setPadding(0, dp(2), 0, dp(2)) }

    private fun show(d: SkyForecast.Data, offline: Boolean, error: String? = null) {
        content.removeAllViews()
        content.addView(Ui.row(this, Ui.chip(this, "‹ Câmera") { finish() },
            Ui.text(this, "Céu de hoje", 22f, Color.WHITE, true).apply { setPadding(dp(10), 0, 0, 0) },
            Ui.chip(this, "Atualizar") { content.addView(t("Atualizando…"), 1); refresh() }))
        val when_ = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(d.fetched))
        content.addView(t("${d.place.ifEmpty { String.format(Locale.US, "%.3f, %.3f", d.lat, d.lon) }} · atualizado $when_" +
            (if (offline) " (guardado)" else ""), 12f, Ui.ACCENT))
        error?.let { content.addView(t(it, 12f, Color.rgb(255, 150, 120))) }

        val zone = java.util.TimeZone.getDefault()
        val cal = java.util.Calendar.getInstance(zone)
        cal.timeInMillis = System.currentTimeMillis()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0); cal.set(java.util.Calendar.MINUTE, 0); cal.set(java.util.Calendar.SECOND, 0); cal.set(java.util.Calendar.MILLISECOND, 0)
        val day0 = cal.timeInMillis
        // 1) a noite de hoje, resumida; 2) o dia de hoje; 3) os próximos dias em uma linha cada
        nightCard(d, day0 + 12 * 3600_000L, 0, content)
        dayCard(d, day0, 0, content)
        for (k in 1 until 3) nextDayRow(d, day0 + k * 86_400_000L, k)
        content.addView(t("\nNota do céu (0 a 100): nuvens (as baixas atrapalham mais), Lua no céu, crepúsculo, umidade, chuva e névoa. " +
            "Acima de 60 vale sair para fotografar estrelas; acima de 80 é noite de Via Láctea.", 12f, 0xFFAAAAAA.toInt()))
        content.addView(t(SkyForecast.CREDIT, 11f, 0xFF888888.toInt()))
    }

    private val hh = SimpleDateFormat("HH'h'", Locale.US)

    /** Nuvens em palavras (no lugar de "baixas/médias/altas %"). */
    private fun cloudWords(h: SkyHour) = when {
        h.low >= 60 || h.cloud >= 90 && h.high < 70 -> "fechado"
        h.high >= 60 && h.low < 30 && h.mid < 30 -> "véu fino"
        h.cloud < 20 -> "limpo"
        else -> "parcial"
    }

    /** Linha "Ver detalhes ▾" que abre/fecha um bloco. */
    private fun details(parent: LinearLayout, label: String = "Ver detalhes por hora"): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val tg = t("$label ▾", 13f, Color.rgb(120, 170, 255))
        tg.setOnClickListener {
            val open = box.visibility != View.VISIBLE
            box.visibility = if (open) View.VISIBLE else View.GONE
            tg.text = if (open) "Fechar detalhes ▴" else "$label ▾"
        }
        tg.setPadding(0, dp(8), 0, dp(2))
        parent.addView(tg); parent.addView(box)
        return box
    }

    /** Barra de horas colorida (uma célula por hora) com as horas embaixo. */
    private fun hourBar(parent: LinearLayout, hours: List<SkyHour>, color: (SkyHour) -> Int, mark: SkyHour? = null) {
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val labels = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        hours.forEachIndexed { i, h ->
            bar.addView(View(this).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(3).toFloat(); setColor(color(h))
                    if (h === mark) setStroke(dp(2), Color.WHITE)
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(22), 1f).apply { marginEnd = dp(2) }
            })
            labels.addView(Ui.text(this, if (i % 2 == 0 || hours.size <= 10) hh.format(Date(h.time)).removeSuffix("h") else "", 10f, 0xFF999999.toInt()).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(2) }
            })
        }
        parent.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        parent.addView(labels)
    }

    private fun rainColor(p: Int) = when {
        p < 10 -> 0x22FFFFFF; p < 40 -> Color.rgb(150, 190, 240); p < 70 -> Color.rgb(80, 140, 230); else -> Color.rgb(30, 90, 210)
    }

    private fun dayCard(d: SkyForecast.Data, start: Long, k: Int, into: LinearLayout) {
        val end = start + 86_400_000L
        val hours = d.hours.filter { it.time in start until end }
        if (hours.isEmpty()) return
        val c = card()
        c.addView(t((if (k == 0) "Hoje · " else if (k == 1) "Amanhã · " else "") + df.format(Date(start)).replaceFirstChar { it.uppercase() }, 16f, Color.WHITE, true))
        val sunUp = SkyMath.crossings(start, end, 60_000, -0.833) { SkyMath.sunAlt(it, d.lat, d.lon) }
        val rise = sunUp.firstOrNull { it.second }?.first; val set = sunUp.lastOrNull { !it.second }?.first
        val golden = SkyMath.windows(start, end, 120_000) { val a = SkyMath.sunAlt(it, d.lat, d.lon); a > -4 && a < 6 }
        val blue = SkyMath.windows(start, end, 120_000) { val a = SkyMath.sunAlt(it, d.lat, d.lon); a > -6 && a <= -4 }
        fun span(p: Pair<Long, Long>) = "${hf.format(Date(p.first))}–${hf.format(Date(p.second))}"
        // de tarde é o que mais interessa no mesmo dia; de manhã fica nos detalhes
        val gEve = golden.lastOrNull(); val bEve = blue.lastOrNull()
        c.addView(t("☀ Luz dourada ${gEve?.let { span(it) } ?: "-"} · hora azul ${bEve?.let { span(it) } ?: "-"}", 13f, Ui.ACCENT))
        val dayH = hours.filter { it.sunAlt > -6 }
        if (dayH.isNotEmpty()) {
            val avgCloud = dayH.map { it.cloud }.average().roundToInt()
            val maxGust = dayH.maxOf { it.gust }
            val tmin = hours.minOf { it.temp }; val tmax = hours.maxOf { it.temp }
            c.addView(t("${SkyForecast.skyText(avgCloud).replaceFirstChar { it.uppercase() }} · ${tmin.roundToInt()}–${tmax.roundToInt()} °C · " +
                (if (maxGust > 38) "ruim para o drone" else if (maxGust > 28) "drone com cuidado" else "bom para o drone")))
            // chuva: frase + barra de horas
            val wet = dayH.filter { it.rainProb >= 30 }
            val rainTxt = if (wet.isEmpty()) "Sem chuva prevista de dia" else {
                val peak = wet.maxByOrNull { it.rainProb }!!
                "Chuva das ${hh.format(Date(wet.first().time))} às ${hh.format(Date(wet.last().time + 3600_000))}" +
                    (if (wet.size > 1) ", mais forte às ${hh.format(Date(peak.time))}" else "") + " (até ${peak.rainProb}%)"
            }
            c.addView(t("☂ $rainTxt", 13f, Color.rgb(150, 190, 240)))
            hourBar(c, dayH, { rainColor(it.rainProb) })
            val box = details(c)
            box.addView(t("Nasce ${rise?.let { hf.format(Date(it)) } ?: "-"} · põe ${set?.let { hf.format(Date(it)) } ?: "-"}"))
            box.addView(t("Luz dourada: " + golden.joinToString("  e  ") { span(it) }, 12f, Ui.ACCENT))
            box.addView(t("Hora azul: " + blue.joinToString("  e  ") { span(it) }, 12f, Color.rgb(120, 170, 255)))
            box.addView(t("Rajadas até ${maxGust.roundToInt()} km/h", 12f))
            for (h in dayH) box.addView(t("${hh.format(Date(h.time))}  ·  ${cloudWords(h)} (${h.cloud}%)  ·  chuva ${h.rainProb}%  ·  ${h.temp.roundToInt()} °C", 12f, 0xFFCCCCCC.toInt()))
        }
        into.addView(c)
    }

    private fun nightCard(d: SkyForecast.Data, noon: Long, k: Int, into: LinearLayout) {
        val end = noon + 24 * 3600_000L
        val night = d.hours.filter { it.time in noon until end && it.sunAlt < -12 }
        if (night.isEmpty()) return
        val c = card()
        val best = night.maxByOrNull { it.astro }!!
        val label = SkyForecast.label(best.astro)
        // selo + título
        c.addView(Ui.row(this,
            Ui.text(this, "  $label · ${best.astro}  ", 12f, Color.rgb(10, 14, 30), true).apply {
                background = Ui.rounded(SkyForecast.color(best.astro), dp(8).toFloat()); setPadding(dp(6), dp(3), dp(6), dp(3))
            },
            Ui.text(this, if (k == 0) "  Esta noite" else "  Noite de ${SimpleDateFormat("dd/MM", Locale.US).format(Date(noon))}", 14f, 0xFFBBBBBB.toInt())))
        // janela: horas seguidas perto da melhor nota
        val idx = night.indexOf(best)
        var a = idx; var b = idx
        while (a > 0 && night[a - 1].astro >= best.astro - 6 && night[a - 1].astro > 0) a--
        while (b < night.size - 1 && night[b + 1].astro >= best.astro - 6 && night[b + 1].astro > 0) b++
        val moonX = SkyMath.crossings(noon, end, 120_000, 0.0) { SkyMath.moonAlt(it, d.lat, d.lon) }
        val mr = moonX.firstOrNull { it.second }?.first; val ms = moonX.firstOrNull { !it.second }?.first
        var from = night[a].time - 1800_000L
        var to = night[b].time + 1800_000L
        // a Lua se põe dentro da janela: começa depois que ela some (e a janela não fica curta demais)
        val moonSetsInside = ms != null && ms in from..to && night[a].moonAlt > 0
        if (moonSetsInside) {
            from = maxOf(from, ms!! + 300_000L)
            to = maxOf(to, minOf(from + 45 * 60_000L, night.last().time + 1800_000L))
        }
        val title = if (best.astro <= 0) "Céu ruim a noite toda" else "Melhor das ${hf.format(Date(from))} às ${hf.format(Date(to))}"
        c.addView(t(title, 17f, Color.WHITE, true))
        // os modelos concordam? (olha as horas da janela; se o céu é ruim, a noite toda)
        val win = if (best.astro <= 0) night else night.subList(a, b + 1)
        val conf = SkyForecast.confidence(win)
        if (conf != null) c.addView(t("● Previsão $conf" + when (conf) {
            "confiável" -> ": os modelos concordam"
            "incerta" -> ": os modelos discordam, olhe o céu antes de sair"
            else -> ": os modelos discordam um pouco"
        }, 13f, SkyForecast.confidenceColor(conf)))
        // por quê, em uma frase
        val why = mutableListOf<String>()
        if (moonSetsInside || ms != null && ms <= to && ms >= noon && best.moonAlt <= 0 && best.moonIllum > 0.3) why += "Depois que a Lua se põe."
        else if (best.moonAlt > 0 && best.moonIllum > 0.5) why += "Lua forte no céu."
        why += when (cloudWords(best)) {
            "véu fino" -> "Véu fino de nuvens altas: só as estrelas brilhantes."
            "fechado" -> "Céu fechado: não vale sair."
            "limpo" -> "Céu limpo."
            else -> "Nuvens parciais: dá entre elas."
        }
        if (best.humidity >= 95) why += "Pode ter névoa."
        c.addView(t(why.joinToString(" "), 13f, 0xFFBBBBBB.toInt()))
        hourBar(c, night, { if (it.astro <= 0) Color.rgb(70, 70, 80) else SkyForecast.color(it.astro) }, best)
        // marcas: Lua e névoa
        val marks = mutableListOf<String>()
        ms?.let { if (it in noon..end) marks += "☾ Lua até ${hf.format(Date(it))}" }
        night.drop(idx + 1).firstOrNull { it.humidity >= 95 }?.let { marks += "névoa a partir das ${hh.format(Date(it.time))}" }
        if (marks.isNotEmpty()) c.addView(t(marks.joinToString("  ·  "), 12f, 0xFFAAAAAA.toInt()))
        val box = details(c)
        val dark = SkyMath.windows(noon, end, 120_000) { SkyMath.sunAlt(it, d.lat, d.lon) < -18 }.firstOrNull()
        box.addView(t("Céu escuro de verdade: " + (dark?.let { "${hf.format(Date(it.first))}–${hf.format(Date(it.second))}" } ?: "-"), 12f))
        val mid = noon + 12 * 3600_000L
        val illum = (SkyMath.moonIllumination(mid).first * 100).roundToInt()
        box.addView(t("☾ ${SkyMath.moonPhaseName(mid)} ($illum%) · nasce ${mr?.let { hf.format(Date(it)) } ?: "-"} · põe ${ms?.let { hf.format(Date(it)) } ?: "-"}", 12f))
        val mw = SkyMath.windows(noon, end, 300_000) { SkyMath.sunAlt(it, d.lat, d.lon) < -18 && SkyMath.galacticCenterAlt(it, d.lat, d.lon) > 15 }
        box.addView(t("Via Láctea (centro): " + if (mw.isEmpty()) "abaixo do horizonte nesta época" else
            mw.joinToString(" e ") { "${hf.format(Date(it.first))}–${hf.format(Date(it.second))}" }, 12f, Color.rgb(190, 170, 255)))
        for (h in night) box.addView(t("${hh.format(Date(h.time))}  ·  nota ${h.astro}  ·  ${cloudWords(h)}" +
            (if (h.moonAlt > 0) " · Lua no céu" else "") + (if (h.humidity >= 95) " · névoa" else ""), 12f, 0xFFCCCCCC.toInt()))
        best.modelClear?.let { mc ->
            val parts = SkyForecast.MODELS.indices.filter { mc[it] >= 0 }.map { "${SkyForecast.MODELS[it].second} ${mc[it]}%" }
            if (parts.isNotEmpty()) box.addView(t("Céu aberto às ${hh.format(Date(best.time))} por modelo: " + parts.joinToString(" · "), 12f, 0xFFAAAAAA.toInt()))
        }
        into.addView(c)
    }

    /** Próximos dias: uma linha; tocando, abre o dia e a noite completos. */
    private fun nextDayRow(d: SkyForecast.Data, start: Long, k: Int) {
        val hours = d.hours.filter { it.time in start until start + 86_400_000L }
        if (hours.isEmpty()) return
        val night = d.hours.filter { it.time in start + 12 * 3600_000L until start + 36 * 3600_000L && it.sunAlt < -12 }
        val bestN = night.maxOfOrNull { it.astro } ?: 0
        val dayH = hours.filter { it.sunAlt > -6 }
        val avgCloud = if (dayH.isEmpty()) 0 else dayH.map { it.cloud }.average().roundToInt()
        val rain = dayH.maxOfOrNull { it.rainProb } ?: 0
        val name = (if (k == 1) "Amanhã" else SimpleDateFormat("EEE dd", Locale("pt", "BR")).format(Date(start)).replaceFirstChar { it.uppercase() })
        val c = card()
        val row = Ui.text(this, "$name  ·  ${SkyForecast.skyText(avgCloud)}, chuva até $rain%  ·  noite ${SkyForecast.label(bestN).lowercase()} ($bestN)  ▾", 13f, Color.WHITE)
        c.addView(row)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        var built = false
        row.setOnClickListener {
            if (!built) { dayCard(d, start, k, box); nightCard(d, start + 12 * 3600_000L, k, box); built = true }
            box.visibility = if (box.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        c.addView(box)
        content.addView(c)
    }
}

/** Posição do celular para a previsão: pede uma nova ao GPS/rede na hora; se demorar, usa a última guardada. */
object Loc {
    private fun granted(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun lastKnown(ctx: Context): android.location.Location? {
        Diario.lastLocation?.takeIf { System.currentTimeMillis() - it.time < 5 * 60_000L }?.let { return it }
        if (!granted(ctx)) return null
        return try {
            val lm = ctx.getSystemService(android.location.LocationManager::class.java)
            lm.getProviders(true).mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (_: Exception) { null } }
                .maxByOrNull { it.time }
        } catch (_: SecurityException) { null }
    }

    /** Entrega uma posição nova (até [timeoutMs]) na thread principal; null se não houver permissão nem posição. */
    fun fresh(ctx: Context, timeoutMs: Long = 10_000L, done: (android.location.Location?) -> Unit) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Diario.lastLocation?.takeIf { System.currentTimeMillis() - it.time < 60_000L }?.let { l -> main.post { done(l) }; return }
        if (!granted(ctx)) { main.post { done(null) }; return }
        val lm = ctx.getSystemService(android.location.LocationManager::class.java)
        val cancel = android.os.CancellationSignal()
        var finished = false
        fun finish(l: android.location.Location?) {
            if (finished) return
            finished = true
            cancel.cancel()
            done(l ?: lastKnown(ctx))
        }
        val providers = try { lm.getProviders(true) } catch (_: Exception) { emptyList<String>() }
            .sortedBy { when (it) { "fused" -> 0; android.location.LocationManager.GPS_PROVIDER -> 1; else -> 2 } }
        if (providers.isEmpty()) { main.post { finish(null) }; return }
        for (p in providers) {
            try {
                lm.getCurrentLocation(p, cancel, { r -> main.post(r) }) { l -> if (l != null) finish(l) }
            } catch (_: Exception) {}
        }
        main.postDelayed({ finish(null) }, timeoutMs)
    }

    fun km(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val r = FloatArray(1)
        android.location.Location.distanceBetween(aLat, aLon, bLat, bLon, r)
        return r[0] / 1000.0
    }
}

/** Mantém a previsão do selo do Astro em dia: atualiza se ficou velha ou se você mudou de lugar. */
object SkyAuto {
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var lastTry = 0L

    fun refreshIfNeeded(ctx: Context, updated: () -> Unit) {
        val now = System.currentTimeMillis()
        if (now - lastTry < 15 * 60_000L) return
        lastTry = now
        Loc.fresh(ctx.applicationContext, 8_000L) { loc ->
            loc ?: return@fresh
            val c = SkyForecast.cached(ctx)
            val far = c == null || Loc.km(c.lat, c.lon, loc.latitude, loc.longitude) > 20.0
            val old = c == null || now - c.fetched > 3 * 3600_000L
            if (!far && !old) return@fresh
            worker.execute {
                try {
                    SkyForecast.fetch(ctx.applicationContext, loc.latitude, loc.longitude)
                    AppLog.i("ceu", "selo atualizado sozinho (${if (far) "outro lugar" else "previsão velha"})")
                    android.os.Handler(android.os.Looper.getMainLooper()).post(updated)
                } catch (e: Exception) { AppLog.i("ceu", "selo: sem internet para atualizar") }
            }
        }
    }
}
