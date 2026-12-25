package com.andoso.camera

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class SessionKind { PHOTO, VIDEO }

enum class Mode(val title: String, val session: SessionKind) {
    AUTO("Auto", SessionKind.PHOTO),
    PRO("Pro", SessionKind.PHOTO),
    CAMINHADA("Caminhada", SessionKind.VIDEO),
    PAISAGEM("Paisagem", SessionKind.PHOTO),
    TIMELAPSE("Timelapse", SessionKind.VIDEO),
    ASTRO("Astro", SessionKind.PHOTO),
    LUA("Lua", SessionKind.PHOTO)
}

enum class AstroSub(val title: String) {
    CEU("Céu"),          // empilhamento com alinhamento das estrelas
    RASTRO("Rastro"),    // rastro de estrelas (clarear)
    TIMELAPSE("Céu em vídeo"), // timelapse do céu, com ou sem cauda
    METEOROS("Meteoros")       // caçador de meteoros (fluxo contínuo + detecção de riscos)
}

/** Presets de balanço de branco (mais confiáveis que Kelvin "chutado"). */
enum class WbPreset(val title: String, val awbMode: Int) {
    AUTO("Auto", android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO),
    DIA("Dia", android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT),
    NUBLADO("Nublado", android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    SOMBRA("Sombra", android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_SHADE),
    NOITE("Noite/céu", android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT),
    LAMPADA("Lâmpada", android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT)
}

/** Todos os ajustes do app num lugar só (a interface mexe, o motor lê). */
class Settings {
    // Pro (null = automático)
    var proIso: Int? = null
    var proExposureNs: Long? = null
    var proFocusDiopters: Float? = null
    var proWb: WbPreset = WbPreset.AUTO
    var evIndex: Int = 0
    var proRaw: Boolean = false

    // Ferramentas do visor
    var grid = true
    var histogram = true
    var zebra = false
    var peaking = false

    // Caminhada
    var walkColor = 0            // 0 normal · 1 plano (Log) · 2 HDR 10 bits
    var walkGyroflow = false
    var walkUhd = false
    var walk60 = false

    // Paisagem
    var landHdr = true
    var landInfinity = false

    // Timelapse
    var tlIntervalSec = 2f
    var tlLockAe = true
    var tlUhd = true

    // Astro
    var astroSub = AstroSub.CEU
    var astroExposureNs = 8_000_000_000L
    var astroIso = 1600
    var astroFrames = 20
    var astroGapSec = 0f
    var astroHorizon = 1.0f       // fração da cena (de cima) que é céu; 1 = tudo céu
    var astroLightPollution = true
    var astroStretch = true
    var astroTrailTail = false    // timelapse com "cauda de cometa"
    var astroSaveDng = false
    /** Diagnóstico do Céu: guarda cada quadro RAW como DNG (~25 MB cada) para refazer a noite no computador. Não fica salvo. */
    var ceuSaveFrames = false
    var astroHalfRes = false
    var astroWb = WbPreset.NOITE
    var astroNoiseReductionOff = true
    var astroFast = true          // fluxo contínuo (sem tempo morto entre fotos)
    var astroHorizonAuto = true   // o app acha a linha do horizonte sozinho (Céu)
    var astroRaw = true           // empilhar em RAW (dados puros do sensor) quando a câmera deixa
    var meteorMinutes = 60        // 0 = até tocar em parar
    var meteorSens = 1            // 0 baixa · 1 média · 2 alta

    // Lua
    var moonFrames = 30
    var moonIso = 100
    var moonExposureNs = 2_000_000L   // 1/500 s
    var moonZoom = 3f
    var moonKeepPct = 25

    // Foco infinito calibrado por lente (dioptrias)
    var infinityCal: MutableMap<String, Float> = mutableMapOf()

    // Receitas: lugar do céu (Astro) e cena do timelapse
    var skyPlace = SkyPlace.CIDADE
    var tlScene = TlScene.NUVENS

    // Timer antes de fotografar (s) e modo de vídeo no Auto
    var timerSec = 0
    var autoVideo = false
    var level = true
}

object Fmt {
    private val shutterStops = listOf(
        8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400, 320,
        250, 200, 160, 125, 100, 80, 60, 50, 40, 30, 25, 20, 15, 13, 10, 8, 6, 5, 4, 3
    )

    /** Lista de velocidades do obturador (ns) dentro do que o sensor aceita. */
    fun shutterList(minNs: Long, maxNs: Long): List<Long> {
        val out = mutableListOf<Long>()
        for (d in shutterStops) out += (1_000_000_000.0 / d).roundToLong()
        for (s in listOf(0.5, 1.0, 2.0, 4.0, 6.0, 8.0, 10.0, 15.0, 20.0, 25.0, 30.0, 45.0, 60.0)) {
            out += (s * 1e9).roundToLong()
        }
        val filtered = out.filter { it in minNs..maxNs }.toMutableList()
        if (filtered.isEmpty() || abs(filtered.last() - maxNs) > maxNs / 20) filtered += maxNs
        return filtered.distinct().sorted()
    }

    fun isoList(min: Int, max: Int): List<Int> {
        val base = listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250,
            1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 25600)
        val l = base.filter { it in min..max }.toMutableList()
        if (l.isEmpty()) l += min
        if (l.last() != max && max > l.last()) l += max
        return l
    }

    fun shutter(ns: Long): String {
        val s = ns / 1e9
        return if (s >= 0.95) {
            if (s >= 10) "${s.roundToInt()}\"" else String.format(Locale.US, "%.1f\"", s).replace(".0\"", "\"")
        } else {
            "1/${(1.0 / s).roundToInt()}"
        }
    }

    fun seconds(totalSec: Long): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return when {
            h > 0 -> "${h}h${"%02d".format(m)}"
            m > 0 -> "${m}min ${s}s"
            else -> "${s}s"
        }
    }

    fun meters(diopters: Float): String =
        if (diopters <= 0.001f) "∞" else {
            val m = 1f / diopters
            if (m >= 10f) "${m.roundToInt()} m" else String.format(Locale.US, "%.1f m", m)
        }
}


/** Horizonte passado ao empilhamento: -1 = automático. */
val Settings.horizonForStack: Float get() = if (astroHorizonAuto && astroSub == AstroSub.CEU) -1f else astroHorizon
