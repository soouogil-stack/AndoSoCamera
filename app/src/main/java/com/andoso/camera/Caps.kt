package com.andoso.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Size
import android.util.SizeF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Uma "lente" que o usuário escolhe: pode ser zoom óptico da câmera lógica ou outra câmera física. */
data class LensOption(
    val label: String,
    val cameraId: String,
    val zoomRatio: Float,
    val equivFocal: Float
)

/** Tudo o que o aparelho declara sobre uma câmera, lido pelo Camera2. */
class Caps(val id: String, val ch: CameraCharacteristics) {
    val hardwareLevel: Int =
        ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED
    private val capabilities: IntArray =
        ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)

    val manualSensor = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
    val raw = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
    val logicalMulti = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)

    val exposureRange: Range<Long>? = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    val isoRange: Range<Int>? = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    private val maxFrameDuration: Long = ch.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L

    /** O que a câmera ANUNCIA como exposição máxima (no Edge 60 Pro: 1/3 s). */
    val advertisedMaxNs: Long
        get() {
            val e = exposureRange?.upper ?: 33_000_000L
            return if (maxFrameDuration > 0) min(e, maxFrameDuration) else e
        }

    /**
     * Maior exposição que o app pede de verdade. O Edge 60 Pro anuncia 1/3 s mas obedece pedidos maiores
     * (Teste da trava, dez/2026): com a exposição longa liberada, vai até 32 s como o modo Pro da Motorola.
     */
    val maxExposureNs: Long
        get() = if (LongExp.unlocked && advertisedMaxNs < LongExp.MAX_NS) LongExp.MAX_NS else advertisedMaxNs
    val minExposureNs: Long get() = exposureRange?.lower ?: 100_000L
    val minIso: Int get() = isoRange?.lower ?: 100
    val maxIso: Int get() = isoRange?.upper ?: 3200

    val focalLengths: FloatArray = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: floatArrayOf(5f)
    val apertures: FloatArray = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES) ?: floatArrayOf(1.8f)
    val physicalSize: SizeF? = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
    val pixelArray: Size? = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
    val activeArray: Rect? = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
    val minFocusDiopters: Float = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val zoomRange: Range<Float>? = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
    val sensorOrientation: Int = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val facing: Int = ch.get(CameraCharacteristics.LENS_FACING) ?: CameraMetadata.LENS_FACING_BACK
    val oisModes: IntArray = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
    val videoStabModes: IntArray = ch.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
    val nrModes: IntArray = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
    val hotPixelModes: IntArray = ch.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: IntArray(0)
    val awbModes: IntArray = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
    val afModes: IntArray = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
    val fpsRanges: Array<Range<Int>> = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
    val aeCompRange: Range<Int> = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val aeCompStep: Float = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: (1f / 3f)
    val maxAfRegions: Int = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
    val maxAeRegions: Int = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
    private val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

    val hasOis get() = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
    val hasAf get() = minFocusDiopters > 0f
    val hasPreviewStab get() = videoStabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
    val hasEis get() = videoStabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)

    fun jpegSize(): Size =
        map?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height } ?: Size(4000, 3000)

    fun yuvMaxSize(): Size =
        map?.getOutputSizes(ImageFormat.YUV_420_888)?.maxByOrNull { it.width.toLong() * it.height } ?: jpegSize()

    /** Pós-processamento manual: permite a curva "plana" (Log). */
    val tonemapCurve get() = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)

    /** Vídeo HDR 10 bits (HLG) liberado por esta câmera. */
    val hlg10: Boolean
        get() = if (Build.VERSION.SDK_INT >= 33) {
            val p = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            p?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true
        } else false

    fun rawSize(): Size? =
        if (!raw) null else map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }

    /** Tamanho do visor com a proporção pedida (4:3 para foto, 16:9 para vídeo). */
    fun previewSize(aspect: Float, maxW: Int = 1920): Size {
        val all = map?.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1440, 1080)
        val match = all.filter { abs(it.width.toFloat() / it.height - aspect) < 0.02f && it.width <= maxW }
        return match.maxByOrNull { it.width.toLong() * it.height }
            ?: all.filter { it.width <= maxW }.maxByOrNull { it.width.toLong() * it.height }
            ?: all.first()
    }

    fun videoSizes(): List<Size> = map?.getOutputSizes(MediaRecorder::class.java)?.toList() ?: emptyList()

    fun videoSize(uhd: Boolean): Size {
        val sizes = videoSizes()
        if (uhd) sizes.firstOrNull { it.width == 3840 && it.height == 2160 }?.let { return it }
        return sizes.firstOrNull { it.width == 1920 && it.height == 1080 } ?: Size(1920, 1080)
    }

    fun supportsUhd() = videoSizes().any { it.width == 3840 && it.height == 2160 }
    fun supportsFps(fps: Int) = fpsRanges.any { it.lower == fps && it.upper == fps }

    /** Diagonal do sensor em mm (para converter distância focal real em equivalente 35 mm). */
    private val sensorDiag: Float
        get() {
            val p = physicalSize ?: return 7.0f
            return sqrt(p.width * p.width + p.height * p.height)
        }

    fun equivFocal(f: Float = focalLengths.first()): Float = f * 43.27f / sensorDiag

    /** Tamanho do pixel (µm) para uma foto com a largura dada (conta o agrupamento 4 em 1). */
    fun pixelPitchUm(outputWidth: Int): Float {
        val p = physicalSize ?: return 1.0f
        val longSide = max(p.width, p.height)
        return longSide * 1000f / outputWidth
    }

    /** Regra NPF: tempo máximo (s) antes de as estrelas virarem risco. */
    fun npfSeconds(outputWidth: Int, zoom: Float = 1f): Float {
        val n = apertures.first()
        val f = focalLengths.first() * zoom
        return (35f * n + 30f * pixelPitchUm(outputWidth)) / f
    }

    fun summary(): String {
        val lvl = when (hardwareLevel) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            else -> "EXTERNAL"
        }
        val z = zoomRange?.let { "%.1fx–%.0fx".format(it.lower, it.upper) } ?: "—"
        return buildString {
            append("Câmera $id · Camera2 $lvl\n")
            append("Exposição máx.: ${Fmt.shutter(maxExposureNs)}${if (maxExposureNs != advertisedMaxNs) " (anunciado ${Fmt.shutter(advertisedMaxNs)}, trava liberada)" else ""} · ISO ${minIso}–${maxIso}\n")
            append("RAW: ${if (raw) "sim" else "não"} · OIS: ${if (hasOis) "sim" else "não"} · Zoom: $z\n")
            append("Foto: ${jpegSize().width}×${jpegSize().height} · Focal ${"%.1f".format(focalLengths.first())} mm (≈${equivFocal().toInt()} mm)")
        }
    }

    companion object {
        /** Monta a lista de lentes traseiras (0.6x / 1x / 3x) e a câmera frontal. */
        fun build(mgr: CameraManager): Pair<List<LensOption>, Map<String, Caps>> {
            val all = mutableMapOf<String, Caps>()
            for (id in mgr.cameraIdList) {
                try { all[id] = Caps(id, mgr.getCameraCharacteristics(id)) } catch (_: Exception) {}
            }
            val back = all.values.filter { it.facing == CameraMetadata.LENS_FACING_BACK }
            // Se as lentes físicas aparecem separadas (versão M no Edge 60 Pro: câmeras 0, 2 e 3),
            // abre cada uma direto: dá ISO até 19200 (pela câmera "junta" o limite é 6400) e RAW de cada sensor.
            val physical = back.filter { !it.logicalMulti }
            val logical = back.firstOrNull { it.logicalMulti }
            if (physical.size >= 2) {
                val mainP = physical.minByOrNull { kotlin.math.abs(it.equivFocal() - 24f) }!!
                val base = mainP.equivFocal()
                val list = physical.sortedBy { it.equivFocal() }.map { c ->
                    val r = c.equivFocal() / base
                    val label = when {
                        c == mainP -> "1x"
                        r < 1f && logical?.zoomRange != null && logical.zoomRange.lower < 0.95f -> fmtX(logical.zoomRange.lower)
                        else -> fmtX(r)
                    }
                    LensOption(label, c.id, 1f, c.equivFocal())
                }
                return Pair(list, all)
            }
            val main = logical ?: back.minByOrNull { it.id.toIntOrNull() ?: 99 }
                ?: return Pair(emptyList(), all)
            val baseEq = main.equivFocal()
            val lenses = mutableListOf<LensOption>()
            val zr = main.zoomRange
            if (zr != null && zr.lower < 0.95f) {
                lenses += LensOption(fmtX(zr.lower), main.id, zr.lower, baseEq * zr.lower)
            }
            lenses += LensOption("1x", main.id, 1f, baseEq)
            // Câmeras físicas separadas da traseira (aparecem para o pacote com.motorola.camera3)
            val separateTele = back.any { it.id != main.id && it.equivFocal() / baseEq > 2f }
            if (zr != null && zr.upper >= 2.9f) {
                // Sem câmera lógica nem tele separada, o 3x é só recorte digital da principal
                if (!separateTele) {
                    val digital = !main.logicalMulti
                    lenses += LensOption(if (digital) "3x dig." else "3x", main.id, 3f, baseEq * 3f)
                }
            }
            // Câmeras físicas separadas (quando a Motorola não junta tudo numa câmera lógica)
            for (c in back) {
                if (c.id == main.id) continue
                val ratio = c.equivFocal() / baseEq
                if (ratio < 0.8f && lenses.none { it.zoomRatio < 0.95f }) {
                    lenses.add(0, LensOption(fmtX(ratio), c.id, 1f, c.equivFocal()))
                } else if (ratio > 2f && lenses.none { it.cameraId != main.id && it.equivFocal > baseEq * 2f }) {
                    lenses.removeAll { it.label == "3x dig." }
                    lenses += LensOption(fmtX(ratio), c.id, 1f, c.equivFocal())
                }
            }
            return Pair(lenses, all)
        }

        private var main10: Boolean? = null

        /** O codificador do celular grava HEVC 10 bits? */
        fun hevcMain10Supported(): Boolean {
            main10?.let { return it }
            val ok = try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals("video/hevc", true) } &&
                        info.getCapabilitiesForType("video/hevc").profileLevels.any {
                            it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                        }
                }
            } catch (_: Exception) { false }
            main10 = ok
            return ok
        }

        fun frontId(all: Map<String, Caps>): String? =
            all.values.firstOrNull { it.facing == CameraMetadata.LENS_FACING_FRONT }?.id

        private fun fmtX(r: Float): String {
            val s = if (r < 1f) "%.1f".format(r) else "%.0f".format(r)
            return s.replace(',', '.') + "x"
        }
    }
}


/**
 * Exposição longa além do anunciado. O Edge 60 Pro obedece até 32 s (teste de 21/12/2026; com a redução de ruído
 * desligada não há "foto escura" depois de cada quadro). O Teste da trava confirma ou desliga.
 */
object LongExp {
    const val MAX_NS = 32_000_000_000L
    @Volatile var unlocked = false
        private set

    fun load(ctx: android.content.Context) {
        unlocked = ctx.getSharedPreferences("ando", android.content.Context.MODE_PRIVATE)
            .getBoolean("exp_unlocked", android.os.Build.DEVICE == "cybert")
    }

    fun set(ctx: android.content.Context, v: Boolean) {
        if (unlocked != v) AppLog.i("exposição", if (v) "exposição longa LIGADA (até 32 s)" else "exposição longa DESLIGADA (volta a 1/3 s)")
        unlocked = v
        ctx.getSharedPreferences("ando", android.content.Context.MODE_PRIVATE).edit().putBoolean("exp_unlocked", v).apply()
    }
}
