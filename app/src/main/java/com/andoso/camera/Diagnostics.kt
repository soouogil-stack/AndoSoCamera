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

        sb.append("\n--- Registro recente ---\n").append(AppLog.recent(250)).append("\n")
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
