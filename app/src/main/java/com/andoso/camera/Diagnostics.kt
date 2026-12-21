package com.andoso.camera

import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import java.util.Locale

/** Monta o relatório de diagnóstico: o que o aparelho libera + registro + última falha. */
object Diagnostics {

    fun report(ctx: Context, engine: CameraEngine?, lenses: List<LensOption>): String {
        val sb = StringBuilder()
        val pkg = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0) } catch (_: Exception) { null }
        sb.append("=== ANDO SÓ CÂMERA · RELATÓRIO ===\n")
        sb.append("Versão do app: ${pkg?.versionName} (${pkg?.longVersionCode}) · pacote ${ctx.packageName}\n")
        sb.append("Aparelho: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) · placa ${Build.BOARD} · SoC ${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "?"}\n")
        sb.append("Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · build ${Build.DISPLAY}\n")
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
        sb.append("Memória do app: ${Runtime.getRuntime().maxMemory() / 1_048_576} MB (largeHeap ${am.largeMemoryClass} MB) · RAM livre ${mi.availMem / 1_048_576} MB\n")
        sb.append("Espaço livre: ${Storage.freeBytes(ctx) / 1_000_000_000} GB\n")
        engine?.let {
            sb.append("Modo atual: ${it.mode.title} · câmera ${it.cameraId} · zoom ${"%.2f".format(Locale.US, it.zoomRatio)} · sessão ${it.sessionKind}\n")
        }
        sb.append("\n--- Lentes que o app montou ---\n")
        lenses.forEach { sb.append("${it.label}: câmera ${it.cameraId}, zoom ${it.zoomRatio}, ≈${it.equivFocal.toInt()} mm\n") }

        sb.append("\n--- Modos do fabricante liberados (extensões) ---\n")
        sb.append(try { extensionsReport(ctx) } catch (e: Exception) { "erro ${e.message}" }).append('\n')
        sb.append("\n--- Câmeras (Camera2) ---\n")
        val mgr = engine?.mgr ?: ctx.getSystemService(android.hardware.camera2.CameraManager::class.java)
        for (id in mgr.cameraIdList) {
            try { sb.append(cameraBlock(Caps(id, mgr.getCameraCharacteristics(id)), mgr)) }
            catch (e: Exception) { sb.append("Câmera $id: erro ${e.message}\n") }
        }
        // Câmeras físicas escondidas atrás das lógicas
        for (id in mgr.cameraIdList) {
            val ch = try { mgr.getCameraCharacteristics(id) } catch (_: Exception) { continue }
            for (pid in ch.physicalCameraIds) {
                if (pid in mgr.cameraIdList) continue
                try { sb.append("(física de $id) ").append(cameraBlock(Caps(pid, mgr.getCameraCharacteristics(pid)), mgr)) }
                catch (e: Exception) { sb.append("Física $pid: ${e.message}\n") }
            }
        }

        sb.append("\n--- Etapa 2: Diário, mapa e vídeo ---\n")
        try {
            fun perm(p: String) = if (ctx.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED) "sim" else "não"
            sb.append("Permissões: localização ${perm(android.Manifest.permission.ACCESS_FINE_LOCATION)} · notificações ${perm(android.Manifest.permission.POST_NOTIFICATIONS)} · " +
                "fotos de outros apps ${perm(android.Manifest.permission.READ_MEDIA_IMAGES)}\n")
            val pm = ctx.getSystemService(android.os.PowerManager::class.java)
            sb.append("Bateria sem restrições: ${if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) "sim" else "NÃO (o GPS pode parar com a tela apagada)"}\n")
            val lm = ctx.getSystemService(android.location.LocationManager::class.java)
            sb.append("GPS ligado no celular: ${lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)} · serviço do Diário rodando: ${TrackService.running}\n")
            sb.append("Assinatura nas fotos: ${listOf("desligada", "durante o Diário", "sempre")[Selos.signatureMode(ctx).coerceIn(0, 2)]}\n")
            sb.append("Chave do Mapbox: ${if (Tiles.hasMapbox(ctx)) "configurada" else "não"}\n")
            sb.append(Tiles.cacheSummary(ctx)).append('\n')
            sb.append(Diario.diagnostics(ctx))
        } catch (e: Exception) { sb.append("erro ao montar esta parte: ${e.message}\n") }

        sb.append("\n--- Registro (inclui aberturas anteriores) ---\n").append(AppLog.recent(400)).append("\n")
        AppLog.lastCrash(ctx)?.let { sb.append("\n--- ÚLTIMA FALHA ---\n").append(it.readText().take(12_000)).append("\n") }
        return sb.toString()
    }

    private fun cameraBlock(c: Caps, mgr: android.hardware.camera2.CameraManager): String {
        val ch = c.ch
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val facing = when (c.facing) {
            CameraMetadata.LENS_FACING_BACK -> "traseira"
            CameraMetadata.LENS_FACING_FRONT -> "frontal"
            else -> "externa"
        }
        fun sizes(fmt: Int) = map?.getOutputSizes(fmt)?.sortedByDescending { it.width * it.height }?.take(5)?.joinToString { "${it.width}x${it.height}" } ?: "-"
        return buildString {
            append("\n[Câmera ${c.id}] $facing\n")
            append(c.summary()).append('\n')
            append("Físicas: ${ch.physicalCameraIds.joinToString().ifEmpty { "-" }} · lógica: ${c.logicalMulti} · manual: ${c.manualSensor}\n")
            val capNames = (ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)).joinToString { capName(it) }
            append("Capacidades: $capNames\n")
            append("Duração máx. de quadro: ${(ch.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L) / 1_000_000} ms\n")
            val maxRes = if (Build.VERSION.SDK_INT >= 31) ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) else null
            if (maxRes != null) append("Resolução máxima (modo 50 MP): JPEG ${maxRes.getOutputSizes(ImageFormat.JPEG)?.take(3)?.joinToString { "${it.width}x${it.height}" }} · RAW ${maxRes.getOutputSizes(ImageFormat.RAW_SENSOR)?.take(2)?.joinToString { "${it.width}x${it.height}" }}\n")
            if (Build.VERSION.SDK_INT >= 31) ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)?.let { append("Sensor completo: ${it.width}x${it.height}\n") }
            append("Exposição: ${Fmt.shutter(c.minExposureNs)} até ${Fmt.shutter(c.maxExposureNs)} (faixa bruta ${c.exposureRange})\n")
            append("Abertura f/${c.apertures.joinToString()} · focal ${c.focalLengths.joinToString()} mm · sensor ${c.physicalSize} · pixels ${c.pixelArray}\n")
            append("Foco mín.: ${c.minFocusDiopters} dioptrias · AF: ${c.afModes.joinToString()}\n")
            append("Estabilização vídeo: ${c.videoStabModes.joinToString()} · OIS: ${c.oisModes.joinToString()}\n")
            append("Redução de ruído: ${c.nrModes.joinToString()} · pixel quente: ${c.hotPixelModes.joinToString()} · AWB: ${c.awbModes.joinToString()}\n")
            append("FPS: ${c.fpsRanges.joinToString()}\n")
            append("JPEG: ${sizes(ImageFormat.JPEG)}\n")
            if (c.raw) append("RAW: ${sizes(ImageFormat.RAW_SENSOR)}\n")
            append("Vídeo: ${map?.getOutputSizes(MediaRecorder::class.java)?.take(6)?.joinToString { "${it.width}x${it.height}" }}\n")
            append("Visor: ${map?.getOutputSizes(SurfaceTexture::class.java)?.take(6)?.joinToString { "${it.width}x${it.height}" }}\n")
            val pw = c.jpegSize().width
            append("NPF (estrelas pontuais): ${"%.1f".format(Locale.US, c.npfSeconds(pw))} s nesta resolução\n")
        }
    }

    private fun capName(c: Int): String = when (c) {
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "básica"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "sensor manual"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "pós manual"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "reproc. privado"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "ler ajustes"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "rajada"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "reproc. YUV"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "profundidade"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "câmera lenta"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "rastreio"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "MULTI-CÂMERA LÓGICA"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "mono"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA -> "seguro"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA -> "câmera do sistema"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_OFFLINE_PROCESSING -> "offline"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR -> "ULTRA RESOLUÇÃO (50 MP)"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_REMOSAIC_REPROCESSING -> "remosaic"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT -> "10 BITS/HDR"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE -> "casos de uso"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_COLOR_SPACE_PROFILES -> "perfis de cor"
        else -> "cap$c"
    }

    /** Teste do GPS: liga por 30 s e conta tempo até achar a posição, precisão e satélites. */
    @Suppress("MissingPermission")
    fun testGps(ctx: Context, done: (String) -> Unit) {
        if (ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            done("Sem permissão de localização. Abra o Diário e toque em Iniciar dia (ele pede a permissão)."); return
        }
        val lm = ctx.getSystemService(android.location.LocationManager::class.java)
        val th = android.os.HandlerThread("teste-gps").apply { start() }
        val h = android.os.Handler(th.looper)
        val t0 = SystemClock.elapsedRealtime()
        var first = -1L; var fixes = 0; var best = Float.MAX_VALUE; var last: android.location.Location? = null
        var sats = 0; var used = 0; var good = 0
        val l = object : android.location.LocationListener {
            override fun onLocationChanged(loc: android.location.Location) {
                if (first < 0) first = SystemClock.elapsedRealtime() - t0
                fixes++; best = minOf(best, loc.accuracy); last = loc
                if (loc.accuracy < 60f) Diario.lastLocation = loc
            }
            override fun onProviderDisabled(provider: String) {}
            override fun onProviderEnabled(provider: String) {}
        }
        val g = object : android.location.GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(st: android.location.GnssStatus) {
                sats = st.satelliteCount; var u = 0; var g = 0
                for (i in 0 until st.satelliteCount) { if (st.usedInFix(i)) u++; if (st.getCn0DbHz(i) >= 25f) g++ }
                used = u; good = g
            }
        }
        val gpsOn = lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)
        try {
            lm.requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER, 1000L, 0f, l, th.looper)
            lm.registerGnssStatusCallback(g, h)
        } catch (e: Exception) { th.quitSafely(); done("Erro ao ligar o GPS: ${e.message}"); return }
        h.postDelayed({
            try { lm.removeUpdates(l); lm.unregisterGnssStatusCallback(g) } catch (_: Exception) {}
            th.quitSafely()
            val loc = last
            done(buildString {
                append("GPS ligado no celular: ${if (gpsOn) "sim" else "NÃO"}\n")
                append("Primeira posição: ${if (first < 0) "não achou em 30 s" else "${first / 1000.0} s"}\n")
                append("Posições recebidas: $fixes · melhor precisão: ${if (best == Float.MAX_VALUE) "-" else "${best.toInt()} m"}\n")
                append("Satélites: $sats vistos · $good com sinal bom · ${if (used > 0) "$used usados na posição" else "o chip não informa quais usou"}\n")
                if (loc != null) append(String.format(Locale.US, "Última: %.5f, %.5f · altitude %.0f m · velocidade %.1f m/s\n",
                    loc.latitude, loc.longitude, loc.altitude, loc.speed))
                if (fixes == 0) append("Dica: teste ao ar livre; dentro de casa o GPS demora ou não acha.\n")
            })
        }, 30_000)
    }

    /**
     * Modos do próprio fabricante que o Android deixa outros apps usarem (extensões de câmera, Android 12+):
     * NOITE é o que interessa para estrelas — a Motorola faria a captura longa por dentro.
     */
    fun extensionsReport(ctx: Context): String {
        if (Build.VERSION.SDK_INT < 31) return "Extensões de câmera: precisa de Android 12 ou mais novo."
        val mgr = ctx.getSystemService(android.hardware.camera2.CameraManager::class.java)
        val names = mapOf(0 to "AUTO", 1 to "RETOQUE", 2 to "DESFOQUE", 3 to "HDR", 4 to "NOITE")
        val sb = StringBuilder()
        var night = false
        for (id in mgr.cameraIdList) {
            try {
                val ec = mgr.getCameraExtensionCharacteristics(id)
                val list = ec.supportedExtensions
                if (4 in list) night = true
                val sizes = if (4 in list) try {
                    ec.getExtensionSupportedSizes(4, ImageFormat.JPEG).maxByOrNull { it.width * it.height }?.let { " (NOITE até ${it.width}x${it.height})" } ?: ""
                } catch (_: Exception) { "" } else ""
                sb.append("Câmera $id: ${if (list.isEmpty()) "nenhuma" else list.joinToString { names[it] ?: "#$it" }}$sizes\n")
            } catch (e: Exception) {
                sb.append("Câmera $id: erro ${e.javaClass.simpleName}\n")
            }
        }
        sb.append(if (night) "→ O modo NOITE da Motorola está liberado para o nosso app ✔" else "→ Modo NOITE não está liberado para apps de fora")
        return sb.toString()
    }

    /** Teste da trava: extensões + pedir 1 s a 32 s mesmo com o máximo anunciado de 1/3 s; o resultado liga/desliga a exposição longa. */
    fun testUnlock(ctx: Context, engine: CameraEngine, done: (String) -> Unit) {
        val ext = extensionsReport(ctx)
        AppLog.i("teste", "extensões: " + ext.replace('\n', ' '))
        val iso = engine.caps?.minIso?.coerceAtLeast(100) ?: 100
        engine.probeLongExposure(listOf(1_000_000_000L, 4_000_000_000L, 10_000_000_000L, 20_000_000_000L, 32_000_000_000L), iso) { probe ->
            val any = probe.lines().any { it.contains("OBEDECEU") && !it.startsWith("Pedi 1\"") }
            // teste interrompido (já rodando / câmera fechada) não muda nada
            if (probe.contains("Pedi ")) LongExp.set(ctx, any)
            done("1) MODO NOITE DO SISTEMA\n$ext\n\n2) PEDIR MAIS QUE O ANUNCIADO\n$probe\n\n" +
                if (any) "RESULTADO: exposição longa LIGADA no app (Astro com quadros longos)."
                else "RESULTADO: a câmera segura o limite — o Astro volta para quadros de 1/3 s.")
        }
    }

    /** Teste: pede a exposição máxima e mede quanto tempo o sensor levou de verdade. */
    fun testLongExposure(engine: CameraEngine, done: (String) -> Unit) {
        val c = engine.caps ?: return done("Câmera não está aberta")
        val askNs = c.maxExposureNs
        val iso = c.minIso.coerceAtLeast(100)
        val prevMode = engine.mode
        val prevExp = engine.settings.astroExposureNs
        val prevIso = engine.settings.astroIso
        engine.mode = Mode.ASTRO
        engine.settings.astroExposureNs = askNs
        engine.settings.astroIso = iso
        var t0 = 0L
        engine.captureSequence(
            count = 1, gapMs = 0,
            makeRequest = { t0 = SystemClock.elapsedRealtime(); engine.stillRequest() },
            onFrame = { _, bytes ->
                val took = SystemClock.elapsedRealtime() - t0
                val msg = "Exposição longa: pedi ${Fmt.shutter(askNs)} a ISO $iso; a foto levou ${"%.1f".format(Locale.US, took / 1000.0)} s " +
                    "(${bytes.size / 1024} KB). " + when {
                        askNs < 1_000_000_000L -> "LIMITE: este app só pode expor até ${Fmt.shutter(askNs)} por foto (a Motorola trava). O Astro compensa juntando muitas fotos."
                        took >= askNs / 1_000_000 * 0.8 -> "OK: o sensor respeita a exposição longa."
                        else -> "ATENÇÃO: o tempo real foi menor — a Motorola pode estar limitando."
                    }
                AppLog.i("teste", msg)
                done(msg)
            },
            onFinish = { completed, _ ->
                if (completed == 0) done("Não consegui testar: abra um modo de foto (Auto, Pro ou Astro) e tente de novo.")
                engine.mode = prevMode
                engine.settings.astroExposureNs = prevExp
                engine.settings.astroIso = prevIso
                engine.refresh()
            }
        )
    }
}
