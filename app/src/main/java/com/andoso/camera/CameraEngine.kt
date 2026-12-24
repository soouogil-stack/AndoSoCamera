package com.andoso.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.TonemapCurve
import android.media.MediaCodecInfo
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Motor de câmera (Camera2). Roda numa thread própria.
 * A interface muda [mode], [settings] e a lente; o motor aplica tudo nos pedidos de captura.
 */
class CameraEngine(private val ctx: Context, val settings: Settings, private val cb: Callback) {

    interface Callback {
        fun onCameraReady(caps: Caps, previewSize: Size, kind: SessionKind)
        fun onLive(iso: Int, exposureNs: Long, focusDiopters: Float)
        fun onRecordingChanged(recording: Boolean)
        fun onSaved(uri: Uri?, message: String)
        fun onError(message: String)
    }

    val mgr: CameraManager = ctx.getSystemService(CameraManager::class.java)
    private val camThread = HandlerThread("ando-cam").apply { start() }
    val camHandler = Handler(camThread.looper)
    private val imgThread = HandlerThread("ando-img").apply { start() }
    private val imgHandler = Handler(imgThread.looper)
    private val camExecutor = Executor { camHandler.post(it) }

    /** Processamento pesado (empilhar, fundir, codificar) numa fila separada. */
    val proc: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile var caps: Caps? = null; private set
    @Volatile var cameraId: String = "0"; private set
    @Volatile var zoomRatio = 1f
    @Volatile var mode = Mode.AUTO
    @Volatile var deviceOrientation = 0
    @Volatile var focusLoupe = false
    var previewTexture: SurfaceTexture? = null

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var recorderSurface: Surface? = null
    private var recorderSurfaceSize: Size? = null
    private var recorderSurfaceHdr = false
    private var yuvReader: ImageReader? = null

    // Fluxo contínuo (Astro rápido)
    @Volatile private var streaming = false
    /** Fluxo em RAW (Astro RAW); se a câmera recusar, volta sozinho para YUV. */
    @Volatile var streamRaw = false; private set
    @Volatile private var streamSink: ((Image) -> Unit)? = null
    private var streamCount = 0
    private var streamTarget = 0
    private var streamFinish: ((Int, Boolean) -> Unit)? = null
    @Volatile var sessionKind = SessionKind.PHOTO; private set
    @Volatile var previewSize = Size(1440, 1080); private set
    @Volatile var lastResult: TotalCaptureResult? = null; private set
    private var lastLiveCb = 0L

    // Medição guardada quando o usuário passa do automático para o manual
    private var meteredExp = 16_000_000L
    private var meteredIso = 100

    // Saídas de foto
    @Volatile private var jpegSink: ((ByteArray, Long) -> Unit)? = null
    private val rawImages = HashMap<Long, Image>()
    private val rawResults = HashMap<Long, TotalCaptureResult>()
    @Volatile private var rawSink: ((Image, TotalCaptureResult) -> Unit)? = null

    // Gravação
    private var recorder: MediaRecorder? = null
    private var pendingVideo: Storage.PendingVideo? = null
    private var pendingName = ""
    @Volatile var recording = false; private set
    @Volatile var recordStartNanos = 0L; private set
    private var gyro: GyroLogger? = null
    private var lockedFocus: Float? = null

    // Toque para focar
    private var afRegions: Array<MeteringRectangle>? = null
    private var afUntil = 0L

    // Trabalho longo (astro, Lua, HDR)
    @Volatile var busy = false
    @Volatile var cancelRequested = false
    /** Quando o app perdeu a câmera (saiu da tela, print, outro app): não é a câmera recusando exposição longa. */
    /** Depois de uma captura com quadros longos, esperando a câmera ficar livre para reabrir o visor. */
    @Volatile var draining = false
        private set
    /** Até quando (relógio do sistema) o visor fica fechado esperando a câmera. */
    @Volatile var drainingUntil = 0L
        private set
    @Volatile var cameraLostAt = 0L
        private set

    /** O Android tirou a câmera do app: encerra o fluxo na hora (sem esperar o vigia de 45 s). */
    private fun lostCamera() {
        cameraLostAt = System.currentTimeMillis()
        AppLog.i("cam", "o app perdeu a câmera (saiu da tela ou outro app abriu a câmera)")
        camHandler.post { if (streaming) { cancelRequested = true; finishStream() } }
    }

    // ------------------------------------------------------------------ abrir / fechar

    @SuppressLint("MissingPermission")
    fun open(id: String, kind: SessionKind) {
        camHandler.post {
            closeInternal()
            cameraId = id
            sessionKind = kind
            lastResult = null
            val c = try { Caps(id, mgr.getCameraCharacteristics(id)) } catch (e: Exception) {
                cb.onError("Câmera $id indisponível"); return@post
            }
            caps = c
            try {
                mgr.openCamera(id, camExecutor, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) { device = d; createSession() }
                    override fun onDisconnected(d: CameraDevice) {
                        d.close(); if (device == d) device = null
                        lostCamera()
                    }
                    override fun onError(d: CameraDevice, error: Int) {
                        d.close(); if (device == d) device = null
                        cb.onError("Erro ao abrir a câmera (código $error)")
                        lostCamera()
                    }
                })
            } catch (e: Exception) {
                cb.onError("Não consegui abrir a câmera: ${e.message}")
            }
        }
    }

    /** Recria só a sessão (troca foto↔vídeo, liga RAW, muda 4K). */
    fun reconfigure(kind: SessionKind = mode.session) {
        camHandler.post {
            if (recording) return@post
            sessionKind = kind
            try { session?.close() } catch (_: Exception) {}
            session = null
            createSession()
        }
    }

    fun close() { camHandler.post { closeInternal() } }

    fun release() {
        camHandler.post {
            closeInternal()
            recorderSurface?.release(); recorderSurface = null; recorderSurfaceSize = null
            camThread.quitSafely(); imgThread.quitSafely()
        }
        proc.shutdown()
    }

    private fun closeInternal() {
        if (recording) stopRecordingInternal()
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        yuvReader?.close(); yuvReader = null
        streaming = false; streamSink = null
        synchronized(rawImages) { rawImages.values.forEach { it.close() }; rawImages.clear(); rawResults.clear() }
        previewSurface?.release(); previewSurface = null
    }

    private fun wantsRaw(): Boolean = (mode == Mode.PRO && settings.proRaw) ||
        (mode == Mode.ASTRO && settings.astroSaveDng)

    private fun createSession() {
        if (draining) return   // a câmera ainda termina quadros longos; o visor reabre sozinho quando ela ficar livre
        val d = device ?: return
        val c = caps ?: return
        val st = previewTexture ?: return
        val ps = if (sessionKind == SessionKind.VIDEO) c.previewSize(16f / 9f) else c.previewSize(4f / 3f)
        previewSize = ps
        st.setDefaultBufferSize(ps.width, ps.height)
        previewSurface?.release()
        val pv = Surface(st)
        previewSurface = pv
        val outputs = mutableListOf(OutputConfiguration(pv))
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        val hdr = useHdr()

        if (streaming) {
            val rs = if (streamRaw) c.rawSize() else null
            val ys = rs ?: c.yuvMaxSize()
            val yr = if (rs != null) ImageReader.newInstance(rs.width, rs.height, ImageFormat.RAW_SENSOR, 4)
                else ImageReader.newInstance(ys.width, ys.height, ImageFormat.YUV_420_888, 4)
            yr.setOnImageAvailableListener({ r ->
                val img = try { r.acquireNextImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                try { streamSink?.invoke(img) } catch (e: Exception) { AppLog.e("fluxo", "quadro", e) } finally { img.close() }
            }, imgHandler)
            yuvReader = yr
            outputs += OutputConfiguration(yr.surface)
        } else if (sessionKind == SessionKind.PHOTO) {
            val js = c.jpegSize()
            val jr = ImageReader.newInstance(js.width, js.height, ImageFormat.JPEG, 3)
            jr.setOnImageAvailableListener({ r ->
                val img = try { r.acquireNextImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                val ts = img.timestamp
                img.close()
                jpegSink?.invoke(bytes, ts)
            }, imgHandler)
            jpegReader = jr
            outputs += OutputConfiguration(jr.surface)
            if (c.raw && wantsRaw()) {
                c.rawSize()?.let { rs ->
                    val rr = ImageReader.newInstance(rs.width, rs.height, ImageFormat.RAW_SENSOR, 4)
                    rr.setOnImageAvailableListener({ r ->
                        val img = try { r.acquireNextImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                        synchronized(rawImages) { rawImages[img.timestamp] = img }
                        tryPairRaw(img.timestamp)
                    }, imgHandler)
                    rawReader = rr
                    outputs += OutputConfiguration(rr.surface)
                }
            }
        } else {
            val vs = videoSizeForMode()
            try { ensureRecorderSurface(vs, hdr) } catch (e: Exception) {
                if (hdr) {
                    settings.walkColor = 0
                    cb.onError("Este modo não aceitou HDR 10 bits; voltei para a cor normal.")
                    createSession(); return
                }
                cb.onError("Falha ao preparar o vídeo: ${e.message}"); return
            }
            outputs += OutputConfiguration(recorderSurface!!)
            if (hdr && android.os.Build.VERSION.SDK_INT >= 33) {
                outputs.forEach { it.dynamicRangeProfile = DynamicRangeProfiles.HLG10 }
            }
        }

        val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, camExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    if (streaming) { startStreamRepeating(); return }
                    startPreview()
                    cb.onCameraReady(c, ps, sessionKind)
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (streaming && streamRaw) {
                        AppLog.i("fluxo", "RAW em fluxo recusado; usando YUV")
                        streamRaw = false
                        cb.onError("A câmera não aceitou RAW em fluxo; continuei no modo normal.")
                        createSession(); return
                    }
                    if (streaming) {
                        cb.onError("O fluxo contínuo não foi aceito; use o Astro normal.")
                        finishStream(); return
                    }
                    if (hdr) {
                        settings.walkColor = 0
                        cb.onError("HDR 10 bits não foi aceito pela câmera; voltei para a cor normal.")
                        createSession(); return
                    }
                    if (rawReader != null) {
                        // Algumas combinações não aceitam RAW junto: tenta de novo sem ele
                        settings.proRaw = false; settings.astroSaveDng = false
                        cb.onError("Este modo não aceitou RAW junto; desliguei o RAW.")
                        createSession()
                    } else {
                        cb.onError("Falha ao configurar a câmera")
                    }
                }
            })
        try { d.createCaptureSession(cfg) } catch (e: Exception) { cb.onError("Sessão: ${e.message}") }
    }

    private fun videoSizeForMode(): Size {
        val c = caps!!
        val uhd = when (mode) {
            Mode.TIMELAPSE -> settings.tlUhd
            Mode.CAMINHADA -> settings.walkUhd && !settings.walk60
            else -> false
        }
        return c.videoSize(uhd)
    }

    @Suppress("DEPRECATION")
    private fun newRecorder(): MediaRecorder =
        if (android.os.Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()

    private fun configureRecorder(
        r: MediaRecorder, size: Size, fps: Int, audio: Boolean, captureRate: Double?,
        bitrate: Int, orientation: Int, hdr: Boolean = false, output: (MediaRecorder) -> Unit
    ) {
        if (audio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        output(r)
        r.setVideoEncodingBitRate(bitrate)
        if (captureRate != null) r.setCaptureRate(captureRate)
        r.setVideoFrameRate(fps)
        r.setVideoSize(size.width, size.height)
        if (hdr) {
            r.setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
            r.setVideoEncodingProfileLevel(
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
            )
        } else {
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        }
        if (audio) {
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(192_000)
            r.setAudioSamplingRate(48_000)
            r.setAudioChannels(2)
        }
        r.setOrientationHint(orientation)
    }

    /** Superfície persistente do gravador: a sessão fica pronta e o REC começa na hora. */
    private fun ensureRecorderSurface(size: Size, hdr: Boolean) {
        if (recorderSurface != null && recorderSurfaceSize == size && recorderSurfaceHdr == hdr) return
        recorderSurface?.release()
        recorderSurface = null
        val s = MediaCodec.createPersistentInputSurface()
        val tmp = File(ctx.cacheDir, "init_rec.mp4")
        val r = newRecorder()
        try {
            configureRecorder(r, size, 30, false, null, 10_000_000, 0, hdr) { it.setOutputFile(tmp.absolutePath) }
            r.setInputSurface(s)
            r.prepare()
        } catch (e: Exception) {
            s.release(); throw e
        } finally {
            r.release()
            tmp.delete()
        }
        recorderSurface = s
        recorderSurfaceSize = size
        recorderSurfaceHdr = hdr
    }

    /** HDR 10 bits só no modo Caminhada, quando a câmera e o codificador suportam. */
    fun useHdr(): Boolean = sessionKind == SessionKind.VIDEO && mode == Mode.CAMINHADA &&
        settings.walkColor == 2 && (caps?.hlg10 == true) && Caps.hevcMain10Supported()

    // ------------------------------------------------------------------ visor

    private val liveCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, result: TotalCaptureResult) {
            lastResult = result
            val now = SystemClock.uptimeMillis()
            if (now - lastLiveCb > 250) {
                lastLiveCb = now
                cb.onLive(
                    result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                    result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                )
            }
        }
    }

    fun refresh() { camHandler.post { startPreview() } }

    private fun startPreview() {
        val s = session ?: return
        val d = device ?: return
        val pv = previewSurface ?: return
        try {
            val b = d.createCaptureRequest(
                if (sessionKind == SessionKind.VIDEO) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            )
            b.addTarget(pv)
            if (recording) recorderSurface?.let { b.addTarget(it) }
            applyControls(b, still = false)
            s.setRepeatingRequest(b.build(), liveCallback, camHandler)
        } catch (e: Exception) {
            // sessão pode ter fechado no meio da troca de modo
        }
    }

    fun currentZoom(): Float {
        var z = if (mode == Mode.LUA) settings.moonZoom else zoomRatio
        if (focusLoupe) z *= 4f
        val r = caps?.zoomRange ?: return 1f
        return z.coerceIn(r.lower, r.upper)
    }

    /** Chave para guardar o foco infinito calibrado de cada lente. */
    fun lensKey(): String {
        val z = if (mode == Mode.LUA) settings.moonZoom else zoomRatio
        val b = when { z < 0.95f -> "uw"; z >= 2.5f -> "tele"; else -> "main" }
        return "$cameraId:$b"
    }

    fun infinityFocus(): Float = settings.infinityCal[lensKey()] ?: 0f

    /** Foco escolhido pela varredura do modo Lua (vale só durante a captura). */
    @Volatile var moonFocus: Float? = null

    /** Guarda a medição atual antes de entrar no manual (para o "semi-automático" do Pro). */
    fun snapshotMetering() {
        lastResult?.let {
            meteredExp = it.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: meteredExp
            meteredIso = it.get(CaptureResult.SENSOR_SENSITIVITY) ?: meteredIso
        }
    }

    private fun applyControls(b: CaptureRequest.Builder, still: Boolean) {
        val c = caps ?: return
        if (c.zoomRange != null) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom())
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        if (c.hasOis) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        val video = sessionKind == SessionKind.VIDEO

        when (mode) {
            Mode.AUTO -> {
                focusAuto(b, video)
                aeAuto(b)
                setWb(b, WbPreset.AUTO)
                if (video) stabilize(b, true)
            }
            Mode.PRO -> {
                val f = settings.proFocusDiopters
                if (f != null) focusManual(b, f) else focusAuto(b, video)
                val iso = settings.proIso
                val exp = settings.proExposureNs
                if (iso != null || exp != null) {
                    val e = exp ?: (meteredExp.toDouble() * meteredIso / (iso ?: meteredIso)).toLong()
                    val i = iso ?: (meteredIso.toDouble() * meteredExp / (exp ?: meteredExp)).roundToInt()
                    manualExposure(b, e, i, still)
                } else aeAuto(b)
                setWb(b, settings.proWb)
            }
            Mode.CAMINHADA -> {
                focusAuto(b, true)
                aeAuto(b)
                setWb(b, WbPreset.AUTO)
                stabilize(b, !settings.walkGyroflow)
                if (settings.walkColor == 1 && c.tonemapCurve) {
                    b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                    b.set(CaptureRequest.TONEMAP_CURVE, LOG_CURVE)
                }
                val fps = if (settings.walk60 && c.supportsFps(60)) 60 else 30
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
            }
            Mode.PAISAGEM -> {
                if (settings.landInfinity) focusManual(b, infinityFocus()) else focusAuto(b, false)
                aeAuto(b)
                setWb(b, WbPreset.AUTO)
            }
            Mode.TIMELAPSE -> {
                val lf = lockedFocus
                if (recording && settings.tlLockAe && lf != null) focusManual(b, lf) else focusAuto(b, true)
                aeAuto(b)
                setWb(b, WbPreset.AUTO)
                if (recording && settings.tlLockAe) {
                    b.set(CaptureRequest.CONTROL_AE_LOCK, true)
                    b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                }
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
            }
            Mode.ASTRO -> {
                focusManual(b, infinityFocus())
                manualExposure(b, settings.astroExposureNs, settings.astroIso, still)
                setWb(b, settings.astroWb)
                if (still) {
                    if (settings.astroNoiseReductionOff && c.nrModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF)) {
                        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                        b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                    }
                    if (c.hotPixelModes.contains(CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)) {
                        b.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)
                    }
                }
            }
            Mode.LUA -> {
                focusManual(b, moonFocus ?: infinityFocus())
                manualExposure(b, settings.moonExposureNs, settings.moonIso, still)
                setWb(b, WbPreset.DIA)
            }
        }
        if (still && mode != Mode.ASTRO) {
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
        }
    }

    private fun aeAuto(b: CaptureRequest.Builder) {
        val c = caps!!
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        val ev = settings.evIndex.coerceIn(c.aeCompRange.lower, c.aeCompRange.upper)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
        afRegions?.let {
            if (SystemClock.uptimeMillis() < afUntil && c.maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, it)
        }
    }

    /** Exposição manual. No visor, exposições longas viram ISO alto para você enxergar o enquadramento. */
    private fun manualExposure(b: CaptureRequest.Builder, expNs: Long, iso: Int, still: Boolean) {
        val c = caps!!
        var e = expNs.coerceIn(c.minExposureNs, c.maxExposureNs)
        var i = iso.coerceIn(c.minIso, c.maxIso)
        if (!still && e > PREVIEW_MAX_EXP) {
            val gain = e.toDouble() / PREVIEW_MAX_EXP
            i = (i * gain).roundToInt().coerceAtMost(c.maxIso)
            e = PREVIEW_MAX_EXP
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, e)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, i)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, if (still) e else max(e, 33_333_333L))
    }

    private fun focusAuto(b: CaptureRequest.Builder, video: Boolean) {
        val c = caps!!
        if (!c.hasAf) return
        val regions = afRegions
        if (regions != null && SystemClock.uptimeMillis() < afUntil && c.maxAfRegions > 0) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_REGIONS, regions)
            return
        }
        val want = if (video) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        b.set(CaptureRequest.CONTROL_AF_MODE, if (c.afModes.contains(want)) want else CameraMetadata.CONTROL_AF_MODE_AUTO)
    }

    private fun focusManual(b: CaptureRequest.Builder, diopters: Float) {
        val c = caps!!
        if (!c.hasAf) return
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters.coerceIn(0f, c.minFocusDiopters))
    }

    private fun setWb(b: CaptureRequest.Builder, p: WbPreset) {
        val c = caps!!
        b.set(CaptureRequest.CONTROL_AWB_MODE,
            if (c.awbModes.contains(p.awbMode)) p.awbMode else CameraMetadata.CONTROL_AWB_MODE_AUTO)
    }

    private fun stabilize(b: CaptureRequest.Builder, on: Boolean) {
        val c = caps!!
        val m = when {
            !on -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            c.hasPreviewStab -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            c.hasEis -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        }
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, m)
    }

    // ------------------------------------------------------------------ toque para focar

    /** nx, ny: posição do toque no visor (0..1), com o celular em pé. */
    fun tapToFocus(nx: Float, ny: Float) {
        camHandler.post {
            val c = caps ?: return@post
            val a = c.activeArray ?: return@post
            val (sx, sy) = when (c.sensorOrientation) {
                90 -> Pair(ny, 1f - nx)
                270 -> Pair(1f - ny, nx)
                180 -> Pair(1f - nx, 1f - ny)
                else -> Pair(nx, ny)
            }
            val cx = (sx * a.width()).roundToInt()
            val cy = (sy * a.height()).roundToInt()
            val half = (min(a.width(), a.height()) * 0.06f).roundToInt()
            val rect = Rect(
                (cx - half).coerceAtLeast(0), (cy - half).coerceAtLeast(0),
                (cx + half).coerceAtMost(a.width() - 1), (cy + half).coerceAtMost(a.height() - 1)
            )
            afRegions = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1))
            afUntil = SystemClock.uptimeMillis() + 5000
            val s = session ?: return@post
            val d = device ?: return@post
            try {
                val b = d.createCaptureRequest(
                    if (sessionKind == SessionKind.VIDEO) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
                )
                b.addTarget(previewSurface!!)
                if (recording) recorderSurface?.let { b.addTarget(it) }
                applyControls(b, false)
                if (b.get(CaptureRequest.CONTROL_AF_MODE) == CameraMetadata.CONTROL_AF_MODE_AUTO) {
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                }
                s.capture(b.build(), null, camHandler)
            } catch (_: Exception) {}
            startPreview()
            camHandler.postDelayed({ afRegions = null; startPreview() }, 5100)
        }
    }

    // ------------------------------------------------------------------ fotos

    fun jpegOrientation(): Int {
        val c = caps ?: return 90
        return if (c.facing == CameraMetadata.LENS_FACING_FRONT)
            (c.sensorOrientation - deviceOrientation + 360) % 360
        else (c.sensorOrientation + deviceOrientation) % 360
    }

    fun meteredExposure(): Pair<Long, Int> {
        val r = lastResult
        val e = r?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 16_000_000L
        val i = r?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
        return Pair(e, i)
    }

    /** Monta um pedido de foto. manualExp/manualIso sobrescrevem o modo (usado no HDR). */
    fun stillRequest(manualExp: Long? = null, manualIso: Int? = null, withRaw: Boolean = false): CaptureRequest? {
        val d = device ?: return null
        val jr = jpegReader ?: return null
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        b.addTarget(jr.surface)
        if (withRaw) rawReader?.let { b.addTarget(it.surface) }
        applyControls(b, still = true)
        if (manualExp != null) manualExposure(b, manualExp, manualIso ?: 100, true)
        b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
        b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
        return b.build()
    }

    fun hasRawStream() = rawReader != null

    /** Qual câmera física e distância focal estão ativas agora (para o diagnóstico das lentes). */
    fun activeLensInfo(): String {
        val r = lastResult ?: return "sem dados"
        val phys = r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: "-"
        val f = r.get(CaptureResult.LENS_FOCAL_LENGTH) ?: 0f
        val z = r.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f
        return "física $phys · focal ${"%.2f".format(java.util.Locale.US, f)} mm · zoom ${"%.2f".format(java.util.Locale.US, z)}"
    }

    /** Foto simples (Auto, Pro, Paisagem sem HDR). */
    fun captureSingle() {
        camHandler.post {
            val s = session ?: return@post
            val withRaw = hasRawStream() && mode == Mode.PRO && settings.proRaw
            val req = stillRequest(withRaw = withRaw) ?: return@post
            val name = "ANDOSO_${Storage.stamp()}"
            jpegSink = { bytes, _ ->
                jpegSink = null
                proc.execute { cb.onSaved(Storage.saveJpeg(ctx, bytes, name), "Foto salva") }
            }
            if (withRaw) {
                rawSink = { img, result ->
                    rawSink = null
                    try {
                        val dng = DngCreator(caps!!.ch, result)
                        dng.setOrientation(exifFromDegrees(jpegOrientation()))
                        Storage.saveDng(ctx, name) { out -> dng.writeImage(out, img) }
                        dng.close()
                    } catch (e: Exception) { cb.onError("DNG: ${e.message}") }
                }
            }
            try {
                s.capture(req, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                        if (withRaw) {
                            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                            synchronized(rawImages) { rawResults[ts] = result }
                            tryPairRaw(ts)
                        }
                    }
                }, camHandler)
            } catch (e: Exception) { cb.onError("Foto: ${e.message}") }
        }
    }

    private fun tryPairRaw(ts: Long) {
        val img: Image
        val res: TotalCaptureResult
        synchronized(rawImages) {
            img = rawImages[ts] ?: return
            res = rawResults[ts] ?: return
            rawImages.remove(ts); rawResults.remove(ts)
        }
        val sink = rawSink
        if (sink != null) {
            proc.execute { try { sink(img, res) } finally { img.close() } }
        } else img.close()
    }

    /**
     * Sequência de fotos (astro, Lua, HDR, dark frames).
     * O visor para durante a sequência; cada JPEG vai para [onFrame] (na thread de imagens).
     * Se [rawEach] vier, cada quadro também gera um DNG.
     */
    fun captureSequence(
        count: Int,
        gapMs: Long,
        makeRequest: (Int) -> CaptureRequest?,
        onFrame: (Int, ByteArray) -> Unit,
        onFinish: (completed: Int, cancelled: Boolean) -> Unit,
        rawEach: ((Int, Image, TotalCaptureResult) -> Unit)? = null,
        waitWhile: (() -> Boolean)? = null
    ) {
        camHandler.post {
            val s = session
            if (s == null) { onFinish(0, true); return@post }
            busy = true
            cancelRequested = false
            try { s.stopRepeating() } catch (_: Exception) {}
            var i = 0
            fun next() {
                if (cancelRequested || i >= count) {
                    jpegSink = null; rawSink = null
                    busy = false
                    startPreview()
                    onFinish(i, cancelRequested)
                    return
                }
                val idx = i
                jpegSink = { bytes, _ ->
                    jpegSink = null
                    onFrame(idx, bytes)
                    camHandler.post {
                        i++
                        // espera o processamento alcançar (evita encher a memória com fotos na fila)
                        fun go() {
                            if (!cancelRequested && waitWhile?.invoke() == true) camHandler.postDelayed({ go() }, 150)
                            else next()
                        }
                        camHandler.postDelayed({ go() }, gapMs)
                    }
                }
                if (rawEach != null) rawSink = { img, res -> rawEach(idx, img, res) }
                val req = makeRequest(idx)
                if (req == null) { cancelRequested = true; next(); return }
                try {
                    s.capture(req, object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                            if (rawEach != null) {
                                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                                synchronized(rawImages) { rawResults[ts] = result }
                                tryPairRaw(ts)
                            }
                        }
                        override fun onCaptureFailed(ss: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                            jpegSink = null
                            camHandler.post { i++; next() }
                        }
                    }, camHandler)
                } catch (e: Exception) {
                    cb.onError("Captura: ${e.message}")
                    cancelRequested = true; next()
                }
            }
            next()
        }
    }

    fun cancelJob() { cancelRequested = true }

    /**
     * Teste da trava: pede exposições MAIORES que o máximo anunciado (sem limitar ao que a câmera diz aceitar)
     * e confere o que o sensor fez: o tempo que ele informa no resultado e quanto a foto demorou de verdade.
     */
    @Volatile private var probing = false

    fun probeLongExposure(asks: List<Long>, iso: Int, done: (String) -> Unit) {
        if (probing) { done("O teste anterior ainda está rodando — espere ele terminar."); return }
        probing = true
        camHandler.post {
            val s = session; val d = device; val jr = jpegReader
            if (s == null || d == null || jr == null) { probing = false; done("Câmera não está pronta (abra Auto, Pro ou Astro)."); return@post }
            busy = true; cancelRequested = false
            try { s.stopRepeating() } catch (_: Exception) {}
            val out = StringBuilder()
            var i = 0
            fun finish() {
                jpegSink = null; busy = false; probing = false
                try { startPreview() } catch (_: Exception) {}
                done(out.toString().trim())
            }
            fun next() {
                if (i >= asks.size || cancelRequested) { finish(); return }
                val idx = i
                val ask = asks[idx]
                var res: TotalCaptureResult? = null
                var tookJpeg = -1L
                var closed = false
                val t0 = SystemClock.elapsedRealtime()
                fun close(line: String, stuck: Boolean = false) {
                    if (closed) return
                    closed = true
                    out.append(line).append('\n')
                    AppLog.i("teste", line)
                    jpegSink = null
                    if (stuck) {
                        // a foto ficou presa: cancela e para o teste (tentar mais longo só piora)
                        try { session?.abortCaptures() } catch (_: Exception) {}
                        i = asks.size
                    } else i = idx + 1
                    camHandler.postDelayed({ next() }, if (stuck) 1500 else 400)
                }
                fun check() {
                    val r = res ?: return
                    if (tookJpeg < 0) return
                    val got = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                    val fd = r.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L
                    val obeyed = got >= ask * 0.8 || tookJpeg >= ask / 1_000_000 * 0.8
                    close("Pedi ${Fmt.shutter(ask)}: o sensor diz ${Fmt.shutter(got)} (quadro ${Fmt.shutter(fd)}), a foto levou " +
                        "${"%.1f".format(java.util.Locale.US, tookJpeg / 1000.0)} s → " + if (obeyed) "OBEDECEU ✔" else "CORTOU")
                }
                jpegSink = { _, _ -> tookJpeg = SystemClock.elapsedRealtime() - t0; camHandler.post { check() } }
                val b = try { (device ?: throw IllegalStateException()).createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE) }
                    catch (e: Exception) { out.append("A câmera fechou no meio do teste.\n"); i = asks.size; finish(); return }
                b.addTarget(jr.surface)
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ask)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, ask)
                // igual ao Astro: sem redução de ruído do celular (com ela, cada foto longa ganha uma "foto escura" e leva o dobro)
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                b.set(CaptureRequest.JPEG_QUALITY, 80.toByte())
                camHandler.postDelayed({ close("Pedi ${Fmt.shutter(ask)}: sem resposta em ${(ask / 1_000_000_000L) * 2 + 15} s → TRAVOU/RECUSOU", stuck = true) },
                    ask / 1_000_000 * 2 + 15_000)
                try {
                    val ss = session ?: throw IllegalStateException("câmera fechou")
                    ss.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                            res = result; camHandler.post { check() }
                        }
                        override fun onCaptureFailed(ss: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                            camHandler.post { close("Pedi ${Fmt.shutter(ask)}: a câmera recusou (falha ${f.reason}) → RECUSOU") }
                        }
                    }, camHandler)
                } catch (e: Exception) {
                    close("Pedi ${Fmt.shutter(ask)}: erro ${e.javaClass.simpleName}: ${e.message} → RECUSOU")
                }
            }
            next()
        }
    }

    // ------------------------------------------------------------------ fluxo contínuo (Astro rápido)

    /**
     * Liga o sensor em repetição com a exposição do Astro (1/3 s) e entrega cada quadro YUV em [onImage]
     * (na thread de imagens), sem tempo morto entre as fotos. Para depois de [frames] quadros ou ao cancelar.
     */
    fun startStream(frames: Int, onImage: (Image) -> Unit, onFinish: (Int, Boolean) -> Unit, raw: Boolean = false) {
        camHandler.post {
            streamRaw = raw && caps?.raw == true && caps?.rawSize() != null
            if (device == null || caps == null) { onFinish(0, true); return@post }
            busy = true
            cancelRequested = false
            streamCount = 0
            streamTarget = frames
            streamFinish = onFinish
            streamSink = { img ->
                if (streamCount < streamTarget && !cancelRequested) {
                    onImage(img)
                    streamCount++
                }
                if (streamCount >= streamTarget || cancelRequested) {
                    streamSink = null
                    camHandler.post { finishStream() }
                }
            }
            streaming = true
            try { session?.close() } catch (_: Exception) {}
            session = null
            createSession()
        }
    }

    /** Para o fluxo mesmo que nenhum quadro chegue (a câmera travou numa exposição longa). */
    fun abortStream() {
        camHandler.post { cancelRequested = true; finishStream() }
    }

    private fun startStreamRepeating() {
        val s = session ?: return
        val d = device ?: return
        val yr = yuvReader ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            previewSurface?.let { b.addTarget(it) }
            b.addTarget(yr.surface)
            applyControls(b, still = true)
            // no RAW a vinheta não vem corrigida: pede o mapa de correção junto com cada quadro
            if (streamRaw) b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            s.setRepeatingRequest(b.build(), liveCallback, camHandler)
            AppLog.i("fluxo", "ligado${if (streamRaw) " em RAW" else ""}: ${yr.width}x${yr.height} · ${Fmt.shutter(settings.astroExposureNs)} · ISO ${settings.astroIso}")
        } catch (e: Exception) {
            cb.onError("Fluxo contínuo: ${e.message}")
            finishStream()
        }
    }

    private fun finishStream() {
        if (!streaming) return
        streaming = false
        streamSink = null
        try { session?.stopRepeating() } catch (_: Exception) {}
        // descarta os quadros já encomendados (com 10" cada, eram ~30 s parados até a câmera ficar livre)
        try { session?.abortCaptures() } catch (_: Exception) {}
        try { session?.close() } catch (_: Exception) {}
        session = null
        val done = streamFinish
        streamFinish = null
        val count = streamCount
        val cancelled = cancelRequested
        // fecha o leitor só depois que a thread de imagens terminar o quadro atual
        imgHandler.post {
            yuvReader?.close(); yuvReader = null
            camHandler.post {
                // com quadros longos a câmera ainda termina os que já estavam no sensor (até ~3 × a exposição);
                // reabrir o visor antes disso dava "Error waiting to drain" e "Falha ao configurar" (24/12 02:59).
                // A captura em si já acabou: o app sai do modo "capturando" e mostra a contagem até o visor voltar.
                val exp = settings.astroExposureNs
                val waitMs = if (exp > 2_000_000_000L) (exp / 1_000_000L * 3 + 2_000L).coerceAtMost(100_000L) else 0L
                if (waitMs > 0) {
                    draining = true; drainingUntil = System.currentTimeMillis() + waitMs
                    AppLog.i("cam", "esperando a câmera terminar os quadros longos (${waitMs / 1000} s) para reabrir o visor")
                }
                busy = false
                // entrega a captura antes de reabrir o visor: reabrir espera a câmera ficar livre e não pode atrasar a foto
                done?.invoke(count, cancelled)
                if (waitMs > 0) camHandler.postDelayed({ draining = false; createSession() }, waitMs)
                else createSession()
            }
        }
    }

    // ------------------------------------------------------------------ vídeo

    fun toggleRecording() { camHandler.post { if (recording) stopRecordingInternal() else startRecordingInternal() } }

    private fun startRecordingInternal() {
        val c = caps ?: return
        val s = session ?: return
        val surf = recorderSurface ?: return
        val size = recorderSurfaceSize ?: return
        val timelapse = mode == Mode.TIMELAPSE
        val suffix = when (mode) { Mode.TIMELAPSE -> "_TL"; Mode.CAMINHADA -> "_CAM"; else -> "" }
        val name = "ANDOSO_${Storage.stamp()}$suffix"
        val pv = Storage.createVideo(ctx, name) ?: run { cb.onError("Sem espaço para o vídeo"); return }
        val fps = if (mode == Mode.CAMINHADA && settings.walk60 && c.supportsFps(60)) 60 else 30
        val uhd = size.width >= 3840
        val bitrate = when {
            uhd -> 50_000_000
            fps == 60 -> 30_000_000
            else -> 20_000_000
        }
        val r = newRecorder()
        try {
            configureRecorder(
                r, size, fps, audio = !timelapse,
                captureRate = if (timelapse) 1.0 / settings.tlIntervalSec else null,
                bitrate = bitrate, orientation = jpegOrientation(), hdr = recorderSurfaceHdr
            ) { it.setOutputFile(pv.pfd.fileDescriptor) }
            r.setInputSurface(surf)
            r.prepare()
        } catch (e: Exception) {
            r.release(); Storage.finishVideo(ctx, pv, false)
            cb.onError("Não consegui iniciar a gravação: ${e.message}")
            return
        }
        if (timelapse && settings.tlLockAe) lockedFocus = lastResult?.get(CaptureResult.LENS_FOCUS_DISTANCE)
        recorder = r
        pendingVideo = pv
        pendingName = name
        recording = true
        startPreview()
        try {
            r.start()
        } catch (e: Exception) {
            recording = false; recorder = null; r.release()
            Storage.finishVideo(ctx, pv, false); startPreview()
            cb.onError("Falha ao gravar: ${e.message}")
            return
        }
        recordStartNanos = SystemClock.elapsedRealtimeNanos()
        if (mode == Mode.CAMINHADA && settings.walkGyroflow) {
            gyro = GyroLogger(ctx).also { it.start(recordStartNanos) }
        }
        cb.onRecordingChanged(true)
    }

    private fun stopRecordingInternal() {
        val r = recorder ?: return
        var ok = true
        try { r.stop() } catch (_: RuntimeException) { ok = false }
        r.release()
        recorder = null
        recording = false
        lockedFocus = null
        val pv = pendingVideo
        pendingVideo = null
        startPreview()
        if (pv != null) {
            Storage.finishVideo(ctx, pv, ok)
            gyro?.let { g ->
                gyro = null
                proc.execute {
                    val uri = g.stopAndSave("$pendingName.mp4", caps)
                    if (uri != null) cb.onSaved(null, "Giroscópio salvo para o Gyroflow (Download/AndoSo)")
                }
            }
            cb.onSaved(if (ok) pv.uri else null, if (ok) "Vídeo salvo" else "Vídeo muito curto, descartado")
        }
        cb.onRecordingChanged(false)
    }

    companion object {
        const val PREVIEW_MAX_EXP = 100_000_000L // 1/10 s no visor

        /** Curva "plana" estilo Log: levanta as sombras e segura os altos para editar a cor depois. */
        val LOG_CURVE: TonemapCurve by lazy {
            val n = 33
            val pts = FloatArray(n * 2)
            val k = 40.0
            for (i in 0 until n) {
                val x = i / (n - 1).toFloat()
                val y = (Math.log(1 + k * x) / Math.log(1 + k)).toFloat()
                pts[i * 2] = x
                pts[i * 2 + 1] = (0.06f + 0.86f * y).coerceIn(0f, 1f)
            }
            TonemapCurve(pts, pts.copyOf(), pts.copyOf())
        }

        fun exifFromDegrees(d: Int): Int = when (d) {
            90 -> android.media.ExifInterface.ORIENTATION_ROTATE_90
            180 -> android.media.ExifInterface.ORIENTATION_ROTATE_180
            270 -> android.media.ExifInterface.ORIENTATION_ROTATE_270
            else -> android.media.ExifInterface.ORIENTATION_NORMAL
        }
    }
}
