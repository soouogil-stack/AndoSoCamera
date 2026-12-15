package com.andoso.camera

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Tela do Diário do Peregrino: começa e encerra o dia, carimbos, mapa offline e o vídeo do trajeto. */
class DiarioActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var content: LinearLayout
    private var liveText: TextView? = null
    private var pauseBtn: TextView? = null
    private var pendingStart = false
    private var musicCallback: ((Uri?) -> Unit)? = null

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(24)) }
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.rgb(12, 18, 34)); addView(content) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(0, b.top, 0, b.bottom); insets
        }
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        rebuild()
        main.post(tick)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            updateLive()
            main.postDelayed(this, 1000)
        }
    }

    // ------------------------------------------------------------------ montagem da tela

    private fun h1(s: String) = Ui.text(this, s, 22f, Color.WHITE, true).apply { setPadding(0, dp(8), 0, dp(4)) }
    private fun h2(s: String) = Ui.text(this, s, 16f, Ui.ACCENT, true).apply { setPadding(0, dp(16), 0, dp(6)) }
    private fun p(s: String) = Ui.text(this, s, 13f, 0xFFCCCCCC.toInt()).apply { setPadding(0, dp(2), 0, dp(2)) }
    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.rounded(0x22FFFFFF, dp(14).toFloat())
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
    }
    private fun scrollRow(vararg v: View) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false; addView(Ui.row(this@DiarioActivity, *v))
    }

    private fun rebuild() {
        content.removeAllViews()
        liveText = null; pauseBtn = null
        content.addView(Ui.row(this,
            Ui.chip(this, "‹ Câmera") { finish() },
            h1("Diário do Peregrino").apply { setPadding(dp(10), 0, 0, 0) }))

        val journey = Diario.journeyName(this)
        val active = Diario.activeDay(this)
        content.addView(Ui.row(this, p("Jornada: "), Ui.chip(this, journey) { editJourney() }))

        // ---- dia em andamento ou botão de começar
        val c = card()
        if (active != null) {
            c.addView(Ui.text(this, active.title, 18f, Color.WHITE, true))
            c.addView(p("Começou às ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(Date(active.startMs))}"))
            val lt = Ui.text(this, "…", 15f, Color.WHITE).apply { setPadding(0, dp(6), 0, dp(6)); typeface = Typeface.MONOSPACE }
            liveText = lt
            c.addView(lt)
            val pb = Ui.chip(this, if (TrackService.manualPause) "Retomar" else "Pausar") { TrackService.togglePause(this); main.postDelayed({ updateLive() }, 400) }
            pauseBtn = pb
            c.addView(scrollRow(pb,
                Ui.chip(this, "Carimbo") { stampMenu(active) },
                Ui.chip(this, "Encerrar dia") { confirmEnd() }))
            if (!TrackService.running) c.addView(Ui.chip(this, "Religar o GPS do dia") { startTrackingWithPermission() })
        } else {
            val next = Diario.nextNumber(this, journey)
            c.addView(Ui.text(this, "Nenhum dia em andamento", 16f, Color.WHITE, true))
            c.addView(p("Toque para começar a gravar a trilha. O GPS grava sozinho em segundo plano, com o celular no bolso, e pausa quando você para."))
            c.addView(scrollRow(
                Ui.chip(this, "Iniciar Dia $next", true) { startDay(journey, next) },
                Ui.chip(this, "Outro número…") { askNumber(journey, next) }))
        }
        content.addView(c)

        // ---- ajustes
        content.addView(h2("Antes da caminhada"))
        val prep = card()
        prep.addView(p("Mapa offline: baixe a região com Wi-Fi para o vídeo sair mesmo sem sinal na trilha."))
        prep.addView(Ui.text(this, Tiles.cacheSummary(this), 12f, Ui.ACCENT))
        prep.addView(scrollRow(
            Ui.chip(this, "Baixar mapa da região (30 km)") { downloadRegion() },
            Ui.chip(this, "Limpar mapa") { Tiles.clear(this); rebuild() }))
        // satélite HD (Mapbox)
        prep.addView(p("\nSatélite HD (Mapbox, o mesmo do Relive): " +
            if (Tiles.hasMapbox(this)) "chave configurada ✓" else "cole a chave pública (começa com pk.) da sua conta Mapbox."))
        prep.addView(scrollRow(
            Ui.chip(this, "Colar chave do Mapbox") { pasteMapbox() },
            Ui.chip(this, "Testar chave") { testMapbox() },
            Ui.chip(this, "Abrir conta Mapbox") {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://console.mapbox.com/account/access-tokens/"))) } catch (_: Exception) {}
            }))
        prep.addView(p("O satélite HD baixa na hora de gerar o vídeo (precisa de internet). Cada dia gasta uns 500–700 dos 20 mil pedaços grátis do mês; gerar de novo o mesmo dia não gasta mais."))
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            prep.addView(p("A Motorola pode desligar o GPS do app com a tela apagada. Libere a bateria do app:"))
            prep.addView(Ui.chip(this, "Bateria sem restrições") { askBattery() })
        } else prep.addView(p("✓ Bateria sem restrições: o GPS pode gravar com a tela apagada."))
        content.addView(prep)

        content.addView(h2("Linha da rota no vídeo"))
        val lc = card()
        val prefs = getSharedPreferences("ando", MODE_PRIVATE)
        lc.addView(p("Cor da linha (vale para os vídeos e para o teste 3D do Diagnóstico):"))
        lc.addView(scrollRow(Ui.choice(this, LINE_COLORS.map { it.first }, prefs.getInt("cor_linha", 0).coerceIn(0, LINE_COLORS.size - 1)) {
            prefs.edit().putInt("cor_linha", it).apply()
        }))
        lc.addView(Ui.toggle(this, "Mostrar o caminho que falta (linha clara à frente)", prefs.getBoolean("mostrar_falta", false)) {
            prefs.edit().putBoolean("mostrar_falta", it).apply()
        })
        content.addView(lc)

        content.addView(h2("Assinatura nas fotos"))
        val sig = card()
        sig.addView(p("Cria uma cópia da foto com ${Selos.HANDLE}, dia, km e cidade (em DCIM/AndoSo/Assinadas). A original fica limpa."))
        sig.addView(Ui.choice(this, listOf("Desligada", "Durante o Diário", "Sempre"), Selos.signatureMode(this)) { Selos.setSignatureMode(this, it) })
        content.addView(sig)

        // ---- dias anteriores
        val days = Diario.days(this)
        content.addView(h2("Dias gravados (${days.size})"))
        if (days.isEmpty()) content.addView(p("Ainda nenhum. Depois de encerrar um dia, ele aparece aqui para gerar o vídeo do trajeto."))
        for (d in days) {
            val dc = card()
            val st = Diario.stats(d)
            val media = Diario.readMedia(d)
            dc.addView(Ui.text(this, d.title + if (d.active) "  · em andamento" else "", 16f, Color.WHITE, true))
            dc.addView(p("${d.dateText()} · ${Geo.km(st.distance)} km · ${Geo.hm(st.movingMs)} andando · ↑${st.ascent.toInt()} m · " +
                "${media.count { !it.kind.isStamp && !it.kind.isVideo }} fotos · ${media.count { it.kind.isVideo }} vídeos · ${media.count { it.kind.isStamp }} carimbos"))
            dc.addView(scrollRow(
                Ui.chip(this, "Gerar vídeo", true) { videoDialog(d) },
                Ui.chip(this, "Exportar GPX") { exportGpx(d) },
                Ui.chip(this, "Editar") { editDay(d) },
                Ui.chip(this, "Apagar") { confirmDelete(d) }))
            content.addView(dc)
        }
        content.addView(p("\nMapas: relevo Terrain Tiles (Mapzen/AWS; SRTM e GMTED2010, USGS) · satélite Sentinel-2 cloudless 2016, s2maps.eu, EOX IT Services GmbH (dados Copernicus Sentinel modificados)").apply { textSize = 10f })
        updateLive()
    }

    private fun updateLive() {
        val lt = liveText ?: return
        val st = Diario.liveStats
        val running = TrackService.running
        lt.text = if (st == null || !running) "GPS ${if (running) "ligando…" else "desligado"}\n${Diario.liveStatus}" else
            "${Geo.km(st.distance, 2)} km   ${Geo.hm(st.movingMs)} andando\n" +
            "↑ ${st.ascent.toInt()} m  ↓ ${st.descent.toInt()} m   alt ${if (st.maxAlt.isNaN()) "-" else (st.lastFix?.alt?.toInt() ?: 0)} m\n" +
            "${st.points} pontos · ${Diario.liveSatellites} satélites\n${Diario.liveStatus}"
        pauseBtn?.text = if (TrackService.manualPause) "Retomar" else "Pausar"
    }

    // ------------------------------------------------------------------ começar e encerrar

    private fun startDay(journey: String, number: Int) {
        Diario.startDay(this, journey, number)
        startTrackingWithPermission()
        rebuild()
    }

    private fun startTrackingWithPermission() {
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            need += Manifest.permission.ACCESS_FINE_LOCATION; need += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) need += Manifest.permission.POST_NOTIFICATIONS
        if (need.isNotEmpty()) { pendingStart = true; requestPermissions(need.toTypedArray(), 7); return }
        try { TrackService.start(this) } catch (e: Exception) { AppLog.e("diario", "não deu para ligar o GPS", e); toast("Não deu para ligar o GPS: ${e.message}") }
        main.postDelayed({ rebuild() }, 800)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7 && pendingStart) {
            pendingStart = false
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                try { TrackService.start(this) } catch (e: Exception) { AppLog.e("diario", "não deu para ligar o GPS", e) }
                main.postDelayed({ rebuild() }, 800)
            } else toast("Sem a permissão de localização o Diário não grava a trilha. Libere em Configurações > Apps > Ando Só Câmera.")
        }
    }

    private fun confirmEnd() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Encerrar o dia?")
            .setMessage("O GPS para de gravar. Depois você pode gerar o vídeo do trajeto deste dia.")
            .setPositiveButton("Encerrar") { _, _ ->
                TrackService.stop(this)
                Diario.endDay(this)
                main.postDelayed({ rebuild() }, 500)
            }
            .setNegativeButton("Continuar andando", null).show()
    }

    private fun askNumber(journey: String, next: Int) {
        val e = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(next.toString()) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Número do dia").setView(e)
            .setPositiveButton("Iniciar") { _, _ -> startDay(journey, e.text.toString().toIntOrNull() ?: next) }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun editJourney() {
        val e = EditText(this).apply { setText(Diario.journeyName(this@DiarioActivity)) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Nome da jornada").setView(e)
            .setPositiveButton("Salvar") { _, _ -> Diario.setJourneyName(this, e.text.toString().trim().ifEmpty { "Caminho da Fé" }); rebuild() }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun editDay(d: DiaryDay) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val j = EditText(this).apply { setText(d.journey); hint = "Jornada" }
        val n = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(d.number.toString()); hint = "Dia" }
        box.addView(j); box.addView(n)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Editar dia").setView(box)
            .setPositiveButton("Salvar") { _, _ ->
                d.journey = j.text.toString().trim().ifEmpty { d.journey }
                d.number = n.text.toString().toIntOrNull() ?: d.number
                d.save(); rebuild()
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun confirmDelete(d: DiaryDay) {
        if (d.active) { toast("Encerre o dia antes de apagar"); return }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Apagar ${d.title}?")
            .setMessage("Apaga a trilha e a lista de fotos deste dia no Diário. As fotos e vídeos continuam na galeria. Não dá para desfazer.")
            .setPositiveButton("Apagar") { _, _ -> Diario.deleteDay(this, d); rebuild() }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun askBattery() {
        try {
            startActivity(Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            try { startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { toast("Abra Configurações > Apps > Ando Só Câmera > Bateria > Sem restrições") }
        }
    }

    // ------------------------------------------------------------------ carimbos

    private fun stampMenu(d: DiaryDay) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Carimbo de hoje")
            .setItems(arrayOf("Fotografar o carimbo da credencial", "Carimbo digital do Ando Só")) { _, w ->
                if (w == 0) {
                    askPlace { place ->
                        Diario.pendingStampPhoto = true
                        Diario.pendingStampLabel = if (place.isEmpty()) "Carimbo" else "Carimbo · $place"
                        toast("Agora fotografe o carimbo. A próxima foto vira o carimbo do dia.")
                        finish()
                    }
                } else askPlace { place -> makeDigitalStamp(d, place) }
            }.show()
    }

    private fun askPlace(done: (String) -> Unit) {
        val e = EditText(this).apply { hint = "Cidade ou pousada" }
        val loc = Diario.lastLocation
        worker.execute {
            val n = if (loc != null) Places.name(this, loc.latitude, loc.longitude) else ""
            runOnUiThread { if (e.text.isEmpty()) e.setText(n) }
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Onde foi o carimbo?").setView(e)
            .setPositiveButton("OK") { _, _ -> done(e.text.toString().trim()) }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun makeDigitalStamp(d: DiaryDay, place: String) {
        worker.execute {
            try {
                val bmp = Selos.digitalStamp(d.journey, place, d.number, Date())
                val uri = Storage.saveBitmap(this, bmp, "ANDOSO_CARIMBO_${Storage.stamp()}", android.media.ExifInterface.ORIENTATION_NORMAL, 95, "Carimbos", hooks = false)
                bmp.recycle()
                val loc = Diario.lastLocation
                if (uri != null) Diario.addMedia(d, DayMedia(System.currentTimeMillis(), loc?.latitude ?: Double.NaN, loc?.longitude ?: Double.NaN,
                    MediaKind.CARIMBO_DIGITAL, uri.toString(), if (place.isEmpty()) "Carimbo" else "Carimbo · $place"))
                runOnUiThread { toast(if (uri != null) "Carimbo digital salvo em DCIM/AndoSo/Carimbos" else "Não deu para salvar o carimbo"); rebuild() }
            } catch (e: Exception) { AppLog.e("carimbo", "falha no carimbo digital", e); runOnUiThread { toast("Erro no carimbo: ${e.message}") } }
        }
    }

    // ------------------------------------------------------------------ Mapbox

    private fun pasteMapbox() {
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        val txt = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim() ?: ""
        val token = Regex("pk\\.[A-Za-z0-9_\\-.]+").find(txt)?.value
        if (token == null) { toast("Copie primeiro a chave pública do Mapbox (começa com pk.)"); return }
        Tiles.setMapboxToken(this, token)
        toast("Chave do Mapbox salva. Testando…")
        rebuild()
        testMapbox()
    }

    private fun testMapbox() {
        val ll = Diario.lastLocation?.let { Pair(it.latitude, it.longitude) } ?: lastKnown() ?: Pair(-20.5386, -47.4008)
        worker.execute {
            val r = Tiles.testMapbox(this, ll.first, ll.second)
            runOnUiThread { AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Satélite HD").setMessage(r).setPositiveButton("OK", null).show() }
        }
    }

    // ------------------------------------------------------------------ mapa offline e GPX

    private fun downloadRegion() {
        val loc = Diario.lastLocation?.let { Pair(it.latitude, it.longitude) } ?: lastKnown()
        if (loc == null) { toast("Ainda sem posição. Inicie o dia ou abra o Google Maps um instante para o GPS achar você."); return }
        val cancel = AtomicBoolean(false)
        val (dlg, setText) = progressDialog("Baixando o mapa da região…") { cancel.set(true) }
        worker.execute {
            val r = try { Tiles.downloadRegion(this, loc.first, loc.second, 30_000.0, cancel) { t, f -> runOnUiThread { setText(t, f) } } }
                catch (e: Exception) { AppLog.e("mapa", "falha no download", e); "Erro: ${e.message}" }
            runOnUiThread { dlg.dismiss(); AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Mapa offline").setMessage(r).setPositiveButton("OK", null).show(); rebuild() }
        }
    }

    @Suppress("MissingPermission")
    private fun lastKnown(): Pair<Double, Double>? {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 8)
            return null
        }
        val lm = getSystemService(android.location.LocationManager::class.java)
        val l = listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER, android.location.LocationManager.FUSED_PROVIDER)
            .mapNotNull { try { lm.getLastKnownLocation(it) } catch (_: Exception) { null } }
            .maxByOrNull { it.time } ?: return null
        return Pair(l.latitude, l.longitude)
    }

    private fun exportGpx(d: DiaryDay) {
        worker.execute {
            val name = "AndoSo_${d.journey.replace(' ', '_')}_Dia${d.number}.gpx"
            val uri = Storage.saveDocument(this, name, "application/gpx+xml", Diario.gpx(d).toByteArray())
            runOnUiThread { toast(if (uri != null) "GPX salvo em Download/AndoSo/$name" else "Não deu para salvar o GPX") }
        }
    }

    // ------------------------------------------------------------------ vídeo do trajeto

    private fun videoDialog(d: DiaryDay) {
        if (d.active) { toast("Encerre o dia antes de gerar o vídeo"); return }
        val o = VideoOptions()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8)) }
        fun label(s: String) = Ui.text(this, s, 13f, Ui.ACCENT, true).apply { setPadding(0, dp(10), 0, dp(2)) }
        box.addView(label("Para quais redes? (pode marcar várias)"))
        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (pr in VideoPreset.values()) presetRow.addView(Ui.toggle(this, pr.title, pr in o.presets) { on -> if (on) o.presets += pr else o.presets -= pr })
        box.addView(presetRow)
        box.addView(Ui.toggle(this, "YouTube em 4K", o.uhd) { o.uhd = it })
        box.addView(label("Duração"))
        val durs = listOf(-1, 15, 30, 60, 90, 0)
        box.addView(HorizontalScrollView(this).apply {
            addView(Ui.choice(this@DiarioActivity, durs.map { when (it) { -1 -> "Padrão da rede"; 0 -> "Completo"; else -> "${it}s" } }, 0) { o.durationSec = durs[it] })
        })
        box.addView(label("Mapa"))
        if (Tiles.hasMapbox(this)) o.style = MapStyle.SATELITE_HD
        box.addView(HorizontalScrollView(this).apply {
            addView(Ui.choice(this@DiarioActivity, MapStyle.values().map { it.title }, o.style.ordinal) {
                o.style = MapStyle.values()[it]
                if (o.style == MapStyle.SATELITE_HD && !Tiles.hasMapbox(this@DiarioActivity)) toast("Cole a chave do Mapbox no Diário para usar o satélite HD")
            })
        })
        box.addView(p("Satélite HD: imagens do Mapbox, as mais nítidas, com o crédito © Mapbox © Maxar na tela. Relevo: livre para qualquer uso. Satélite: Sentinel-2, só uso pessoal."))
        box.addView(label("Cor da linha"))
        val prefs = getSharedPreferences("ando", MODE_PRIVATE)
        val ci = prefs.getInt("cor_linha", 0).coerceIn(0, LINE_COLORS.size - 1)
        o.lineColor = LINE_COLORS[ci].second
        box.addView(HorizontalScrollView(this).apply {
            addView(Ui.choice(this@DiarioActivity, LINE_COLORS.map { it.first }, ci) {
                o.lineColor = LINE_COLORS[it].second; prefs.edit().putInt("cor_linha", it).apply()
            })
        })
        o.showAhead = prefs.getBoolean("mostrar_falta", false)
        box.addView(Ui.toggle(this, "Mostrar o caminho que falta (linha clara à frente)", o.showAhead) {
            o.showAhead = it; prefs.edit().putBoolean("mostrar_falta", it).apply()
        })
        box.addView(label("O que aparece"))
        box.addView(HorizontalScrollView(this).apply { addView(Ui.row(this@DiarioActivity,
            Ui.toggle(this@DiarioActivity, "Números", o.showStats) { o.showStats = it },
            Ui.toggle(this@DiarioActivity, "Altitude", o.showProfile) { o.showProfile = it },
            Ui.toggle(this@DiarioActivity, "Fotos", o.showPhotos) { o.showPhotos = it },
            Ui.toggle(this@DiarioActivity, "Carimbos", o.showStamps) { o.showStamps = it })) })
        box.addView(HorizontalScrollView(this).apply { addView(Ui.row(this@DiarioActivity,
            Ui.choice(this@DiarioActivity, listOf("@a.n.d.o_so", "Logo", "Sem assinatura"), o.signature) { o.signature = it })) })
        box.addView(Ui.toggle(this, "Incluir fotos de outros apps (Osmo, câmera Motorola)", o.includeExternal) { o.includeExternal = it })
        val total = Diario.readMedia(d).size
        val pickLbl = Ui.chip(this, "Escolher fotos do vídeo (${total - Diario.excluded(d).size} de $total)") { }
        pickLbl.setOnClickListener { choosePhotos(d, o.includeExternal) { n, t -> pickLbl.text = "Escolher fotos do vídeo ($n de $t)" } }
        box.addView(pickLbl)
        box.addView(label("Música"))
        val musicLbl = p("Sem música (dá para pôr a música no Instagram/TikTok)")
        box.addView(musicLbl)
        box.addView(Ui.row(this,
            Ui.chip(this, "Escolher música") {
                musicCallback = { u -> o.musicUri = u; musicLbl.text = if (u == null) "Sem música" else "Música: ${Storage.displayName(this, u) ?: u.lastPathSegment}" }
                try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*"), 21) }
                catch (_: Exception) { toast("Sem seletor de arquivos") }
            },
            Ui.chip(this, "Sem música") { o.musicUri = null; musicLbl.text = "Sem música" }))
        box.addView(p("Dica: músicas da sua biblioteca do Ando Só Player aparecem no seletor (pasta Música/Download)."))

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Vídeo do trajeto · ${d.title}")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Gerar") { _, _ ->
                if (o.presets.isEmpty()) { toast("Marque pelo menos uma rede"); return@setPositiveButton }
                if (o.includeExternal && checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO), 9)
                    toast("Libere o acesso às fotos e toque em Gerar de novo")
                    return@setPositiveButton
                }
                render(d, o)
            }
            .setNegativeButton("Cancelar", null).show()
    }

    /**
     * Lista as fotos, vídeos e carimbos do dia com caixinha: o que estiver desmarcado não entra no vídeo.
     * Com "outros apps" ligado, mostra também as fotos da galeria tiradas no horário do dia.
     */
    private fun choosePhotos(d: DiaryDay, withExternal: Boolean, done: (Int, Int) -> Unit) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(6), dp(12), dp(6)) }
        val excluded = Diario.excluded(d)
        val tf = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
        val wait = p("Carregando as fotos…")
        box.addView(wait)
        val checks = ArrayList<Pair<String, android.widget.CheckBox>>()
        worker.execute {
            var media = Diario.readMedia(d)
            if (withExternal && checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
                media = media + RouteVideo.externalMedia(this, d)
            media = media.sortedBy { it.time }
            val thumbs = media.map { m ->
                try { contentResolver.loadThumbnail(Uri.parse(m.uri), android.util.Size(240, 240), null) } catch (_: Exception) { null }
            }
            runOnUiThread {
                box.removeView(wait)
                if (media.isEmpty()) box.addView(p("Nenhuma foto neste dia ainda."))
                media.forEachIndexed { i, m ->
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(4)) }
                    val img = android.widget.ImageView(this).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(84), dp(64)); scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                        thumbs[i]?.let { setImageBitmap(it) } ?: setBackgroundColor(0x33FFFFFF)
                    }
                    val cb = android.widget.CheckBox(this).apply {
                        isChecked = m.uri !in excluded
                        text = "  ${tf.format(java.util.Date(m.time))} · ${m.kind.title}" + if (m.label.isNotEmpty()) "\n  ${m.label}" else ""
                        setTextColor(Color.WHITE); textSize = 13f
                    }
                    img.setOnClickListener { cb.isChecked = !cb.isChecked }
                    row.addView(img); row.addView(cb)
                    box.addView(row)
                    checks += Pair(m.uri, cb)
                }
            }
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Fotos no vídeo")
            .setMessage("Desmarque o que não quer no vídeo. Se marcar mais fotos do que cabem no tempo escolhido, o app escolhe espalhadas pelo caminho; em \"Completo\" o vídeo fica mais longo.")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Salvar") { _, _ ->
                val out = excluded.toMutableSet()
                for ((u, cb) in checks) if (cb.isChecked) out -= u else out += u
                Diario.setExcluded(d, out)
                val n = checks.count { it.second.isChecked }
                done(n, checks.size)
            }
            .setNeutralButton("Marcar todas") { _, _ ->
                Diario.setExcluded(d, excluded - checks.map { it.first }.toSet()); done(checks.size, checks.size)
            }
            .setNegativeButton("Cancelar", null).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 21) { musicCallback?.invoke(if (resultCode == RESULT_OK) data?.data else null); musicCallback = null }
    }

    private fun render(d: DiaryDay, o: VideoOptions) {
        val cancel = AtomicBoolean(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val (dlg, setText) = progressDialog("Preparando o mapa…") { cancel.set(true) }
        worker.execute {
            val result = try {
                RouteVideo.renderAll(this, d, o, cancel) { t, f -> runOnUiThread { setText(t, f) } }
            } catch (e: OutOfMemoryError) {
                AppLog.e("video", "memória insuficiente no vídeo do trajeto"); RouteVideo.Result(emptyList(), "Memória insuficiente. Tente sem 4K.")
            } catch (e: Exception) {
                AppLog.e("video", "falha no vídeo do trajeto", e); RouteVideo.Result(emptyList(), "Erro: ${e.message}")
            }
            runOnUiThread {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                dlg.dismiss()
                val b = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(if (result.uris.isNotEmpty()) "Vídeo pronto" else "Vídeo do trajeto")
                    .setMessage(result.message)
                    .setPositiveButton("OK", null)
                result.uris.firstOrNull()?.let { u ->
                    b.setNeutralButton("Assistir") { _, _ ->
                        try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                        catch (_: Exception) { toast("Abra pela Galeria (DCIM/AndoSo/Trajetos)") }
                    }
                }
                b.show()
            }
        }
    }

    /** Janela de progresso com barra e botão de cancelar. Devolve a janela e a função de atualizar. */
    private fun progressDialog(title: String, onCancel: () -> Unit): Pair<AlertDialog, (String, Float) -> Unit> {
        val tv = Ui.text(this, title, 14f).apply { gravity = Gravity.CENTER }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; isIndeterminate = false }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(8))
            addView(tv); addView(bar)
        }
        val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(box).setCancelable(false)
            .setNegativeButton("Cancelar") { _, _ -> onCancel() }
            .show()
        return Pair(dlg) { t: String, f: Float -> tv.text = t; bar.progress = (f.coerceIn(0f, 1f) * 1000).toInt() }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
