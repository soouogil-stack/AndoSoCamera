package com.andoso.camera

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : Activity(), CameraEngine.Callback, JobUi {

    private val settings = Settings()
    private lateinit var engine: CameraEngine
    private lateinit var jobs: Jobs
    private lateinit var prefs: SharedPreferences
    private val main = Handler(Looper.getMainLooper())

    // Interface
    private lateinit var root: FrameLayout
    private lateinit var textureView: TextureView
    private lateinit var overlay: OverlayView
    private lateinit var topBar: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var liveText: TextView
    private lateinit var bottom: LinearLayout
    private lateinit var panelScroll: MaxHeightScrollView
    private lateinit var panel: LinearLayout
    private lateinit var lensRow: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var shutter: ShutterView
    private lateinit var thumb: ImageView
    private lateinit var jobBox: LinearLayout
    private lateinit var jobText: TextView
    private lateinit var jobImage: ImageView
    private lateinit var countdown: TextView
    private lateinit var recipeScroll: HorizontalScrollView
    private lateinit var recipeRow: LinearLayout
    private lateinit var recipeHost: LinearLayout
    private lateinit var helpBtn: TextView
    private lateinit var ajustesBtn: TextView
    private lateinit var sheetHead: LinearLayout
    private lateinit var sheetTitle: TextView
    private lateinit var sheetStatus: TextView
    private lateinit var sheetReset: TextView
    /** O modo está com ajustes da pessoa (não a receita recomendada). */
    private var modeCustom = false
    /** Para qual modo/tipo/lugar/câmera a receita já foi ajustada. */
    private var recipeKey: String? = null
    private fun recipeKeyNow(c: Caps?) = c?.let { "${mode.name}/${settings.astroSub.name}/${settings.skyPlace.name}/${it.id}/${LongExp.unlocked}" }
    private lateinit var panelCard: LinearLayout
    private lateinit var modeScroll: HorizontalScrollView
    private lateinit var topIcons: LinearLayout
    private lateinit var skyBadge: TextView
    private lateinit var flipBtn: View
    private var topInset = 0
    /** Ajuste aberto: null = recolhido, "*" = todos, ou a chave de um ajuste só. */
    private var panelOpen: String? = null
    /** Tela limpa (toque duplo, ou sozinha durante a gravação). */
    private var uiHidden = false
    private val helpTexts = ArrayList<String>()
    private val collapsePanel = Runnable { if (panelOpen != null && panelOpen != "*") { panelOpen = null; applyPanel() } }

    // Estado
    private var mode = Mode.AUTO
    private var lenses: List<LensOption> = emptyList()
    private var allCaps: Map<String, Caps> = emptyMap()
    private var currentLens: LensOption? = null
    private var frontActive = false
    private var lastUri: Uri? = null
    private var recStart = 0L
    private var started = false
    private var analysisBmp: Bitmap? = null
    private var maskBmp: Bitmap? = null
    private lateinit var orientationListener: OrientationEventListener
    private lateinit var sensors: SensorManager
    private lateinit var scaleDetector: ScaleGestureDetector

    // ------------------------------------------------------------------ ciclo de vida

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("ando", Context.MODE_PRIVATE)
        LongExp.load(this)
        loadPrefs()
        if (prefs.getInt("recipe_ver", 0) < 5) {
            // v4: receitas do Astro mudaram (quadros longos). v5: o erro dos 540 quadros marcou o Céu como
            // "personalizado" sem o usuário mexer: esquece esses ajustes e volta ao recomendado
            val e = prefs.edit()
            for (k in prefs.all.keys) if (k.startsWith("rc_")) e.remove(k)
            e.putInt("recipe_ver", 5).apply()
            AppLog.i("app", "ajustes dos modos voltaram ao recomendado (atualização)")
        }
        prepareModeSettings()
        engine = CameraEngine(this, settings, this)
        jobs = Jobs(this, engine)
        sensors = getSystemService(SensorManager::class.java)
        buildLayout()
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val r = ((o + 45) / 90 * 90) % 360
                if (r != engine.deviceOrientation) {
                    engine.deviceOrientation = r
                    overlay.deviceOrientation = r
                    overlay.invalidate()
                    rotateUi(r)
                }
            }
        }
        if (!hasCameraPermission()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
        }
    }

    /** Ângulo atual dos ícones e da janela de captura (acompanha o celular deitado, como na câmera do sistema). */
    private var uiRot = 0f

    private fun rotateUi(r: Int) {
        if (!::jobBox.isInitialized) return
        val target = (-r).toFloat()
        val d = ((target - uiRot) % 360f + 540f) % 360f - 180f   // gira pelo caminho mais curto
        uiRot += d
        val views = mutableListOf<View>(jobBox, thumb, flipBtn)
        for (i in 0 until topIcons.childCount) views += topIcons.getChildAt(i)
        for (i in 0 until lensRow.childCount) views += lensRow.getChildAt(i)
        for (v in views) v.animate().rotation(uiRot).setDuration(250).start()
    }

    override fun onResume() {
        super.onResume()
        if (Diario.pendingStampPhoto && (mode != Mode.AUTO || settings.autoVideo)) {
            settings.autoVideo = false
            if (started) setMode(Mode.AUTO) else mode = Mode.AUTO
        }
        orientationListener.enable()
        if (::skyBadge.isInitialized) updateSkyBadge()
        if (mode == Mode.ASTRO) SkyAuto.refreshIfNeeded(this) { if (::skyBadge.isInitialized) updateSkyBadge() }
        // miniatura da última foto/vídeo do app, mesmo depois de fechar e abrir de novo
        if (lastUri == null && ::engine.isInitialized && !engine.proc.isShutdown) {
            try {
                engine.proc.execute {
                    val u = Storage.latest(this)
                    if (u != null) runOnUiThread { if (lastUri == null && !isDestroyed) { lastUri = u; loadThumb(u) } }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {}
        }
        if (hasCameraPermission()) startCamera()
        main.post(statusTick)
        main.post(analyzeTick)
        updateSensors()
    }

    override fun onPause() {
        super.onPause()
        orientationListener.disable()
        sensors.unregisterListener(levelListener)
        main.removeCallbacks(statusTick)
        main.removeCallbacks(analyzeTick)
        main.removeCallbacks(recTick)
        if (!engine.busy) { engine.close(); started = false }
        savePrefs()
    }

    override fun onDestroy() {
        super.onDestroy()
        engine.release()
    }

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasCameraPermission()) startCamera()
        else toast("Sem permissão de câmera o app não funciona. Libere em Configurações > Apps.")
    }

    private fun startCamera() {
        if (started) return
        if (!textureView.isAvailable) return // o listener chama de novo quando o visor estiver pronto
        started = true
        engine.previewTexture = textureView.surfaceTexture
        if (lenses.isEmpty()) {
            val (l, all) = Caps.build(engine.mgr)
            lenses = l; allCaps = all
            AppLog.i("app", "lentes: " + lenses.joinToString { "${it.label}(cam ${it.cameraId} z${it.zoomRatio})" })
            buildLensRow()
        }
        val lens = currentLens ?: defaultLensFor(mode) ?: lenses.firstOrNull()
        if (lens == null) { toast("Nenhuma câmera traseira encontrada"); return }
        currentLens = lens
        updateLensRow()
        engine.mode = mode
        engine.zoomRatio = lens.zoomRatio
        if (mode == Mode.LUA) settings.moonZoom = max(settings.moonZoom, lens.zoomRatio)
        engine.open(lens.cameraId, kindFor(mode))
    }

    private fun kindFor(m: Mode) = if (m == Mode.AUTO && settings.autoVideo) SessionKind.VIDEO else m.session

    // ------------------------------------------------------------------ montagem da tela

    private fun buildLayout() {
        val dp = { v: Int -> Ui.dp(this, v) }
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        textureView = TextureView(this)
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (hasCameraPermission()) startCamera()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        root.addView(textureView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = OverlayView(this)
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val zr = engine.caps?.zoomRange ?: return true
                if (mode == Mode.LUA) {
                    settings.moonZoom = (settings.moonZoom * d.scaleFactor).coerceIn(zr.lower, min(zr.upper, 20f))
                } else {
                    engine.zoomRatio = (engine.zoomRatio * d.scaleFactor).coerceIn(zr.lower, zr.upper)
                }
                engine.refresh()
                liveText.text = "Zoom ${"%.1f".format(Locale.US, totalZoom(engine.currentZoom()))}x"
                return true
            }
        })
        val gestures = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (panelOpen != null) { panelOpen = null; applyPanel(); return true }
                engine.tapToFocus(e.x / textureView.width, e.y / textureView.height)
                overlay.showFocus(e.x, e.y)
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                uiHidden = !uiHidden; updateChrome()
                return true
            }
            var evAcc = 0f
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (mode != Mode.AUTO && mode != Mode.PRO && mode != Mode.PAISAGEM) return false
                if (kotlin.math.abs(dy) < kotlin.math.abs(dx)) return false
                val c = engine.caps ?: return false
                if (c.aeCompRange.upper <= c.aeCompRange.lower) return false
                evAcc += dy
                val stepPx = Ui.dp(this@MainActivity, 36).toFloat()
                while (kotlin.math.abs(evAcc) >= stepPx) {
                    val dir = if (evAcc > 0) 1 else -1
                    evAcc -= dir * stepPx
                    settings.evIndex = (settings.evIndex + dir).coerceIn(c.aeCompRange.lower, c.aeCompRange.upper)
                    engine.refresh()
                    toastEv(c)
                }
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                if (scaleDetector.isInProgress) return
                settings.grid = !settings.grid; overlay.grid = settings.grid; overlay.invalidate()
                toast(if (settings.grid) "Grade ligada" else "Grade desligada")
            }
        })
        textureView.setOnTouchListener { v, e ->
            scaleDetector.onTouchEvent(e)
            if (!scaleDetector.isInProgress) gestures.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            true
        }

        // Barra de cima: leitura curta à esquerda, três ícones à direita
        statusText = Ui.text(this, "…", 11f).apply {
            background = Ui.rounded(0x73000000, dp(14).toFloat()); setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        skyBadge = Ui.text(this, "", 12f, Color.WHITE, true).apply {
            background = Ui.rounded(0x99000000.toInt(), dp(16).toFloat()); setPadding(dp(10), dp(6), dp(12), dp(6))
            visibility = View.GONE
            setOnClickListener { if (!engine.recording && !engine.busy) startActivity(Intent(this@MainActivity, CeuActivity::class.java)) }
        }
        fun icon(kind: Int, desc: String, click: () -> Unit) = IconButton(this, kind).apply {
            contentDescription = desc; setOnClickListener { click() }
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(6) }
        }
        topIcons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(icon(IconButton.CLOUD, "Céu de hoje") { if (!engine.recording && !engine.busy) startActivity(Intent(this@MainActivity, CeuActivity::class.java)) })
            addView(icon(IconButton.PIN, "Diário do Peregrino") { openDiary() })
            addView(icon(IconButton.DOTS, "Mais opções") { showSettings() })
        }
        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(skyBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
            addView(statusText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        liveText = Ui.text(this, "", 12f, Ui.ACCENT).apply { setShadowLayer(4f, 0f, 1f, Color.BLACK) }
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(4))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP
                addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(topIcons)
            })
            addView(liveText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        }
        root.addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Caixa de progresso dos trabalhos longos
        jobText = Ui.text(this, "", 14f).apply { gravity = Gravity.CENTER }
        jobImage = ImageView(this).apply { adjustViewBounds = true; maxHeight = dp(220) }
        val cancel = Ui.chip(this, "Parar") { engine.cancelJob(); toast("Parando depois da foto atual…") }
        jobBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = Ui.rounded(0xCC000000.toInt(), dp(14).toFloat())
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addView(jobImage, LinearLayout.LayoutParams(dp(220), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(jobText)
            addView(cancel)
            visibility = View.GONE
        }
        root.addView(jobBox, FrameLayout.LayoutParams(dp(300), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply { topMargin = -dp(80) })

        countdown = Ui.text(this, "", 96f, Color.WHITE, true).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        root.addView(countdown, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // Parte de baixo: ajuste aberto, receita do modo, lentes, modos e botões
        panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
        panelScroll = MaxHeightScrollView(this).apply { addView(panel) }
        sheetTitle = Ui.text(this, "", 16f, Color.WHITE, true)
        sheetStatus = Ui.text(this, "", 12f, 0xB3FFFFFF.toInt())
        sheetReset = Ui.chip(this, "Restaurar recomendado") { restoreRecipe() }
        fun headChip(t: String, desc: String, click: () -> Unit) = Ui.text(this, t, 15f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; contentDescription = desc
            background = Ui.rounded(0x33FFFFFF, dp(18).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(8) }
            setOnClickListener { click() }
        }
        helpBtn = headChip("?", "Como funciona") { showHelp() }
        sheetHead = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(10), dp(4))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(sheetTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(helpBtn)
                addView(headChip("✕", "Fechar") { panelOpen = null; applyPanel() })
            })
            addView(sheetStatus, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
            addView(sheetReset, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        }
        panelCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(0xEE0A0E1E.toInt(), dp(18).toFloat())
            addView(sheetHead)
            addView(panelScroll)
            visibility = View.GONE
        }
        recipeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), 0, dp(6), 0)
            background = Ui.rounded(0xB30A0E1E.toInt(), dp(22).toFloat())
        }
        recipeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            // a moldura ocupa pelo menos a largura visível e centraliza a linha; se a linha for maior, ela rola inteira
            addView(FrameLayout(this@MainActivity).apply {
                addView(recipeRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        ajustesBtn = Ui.text(this, "", 13f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
            background = Ui.rounded(0xB30A0E1E.toInt(), dp(22).toFloat())
            contentDescription = "Ajustes do modo"
            setOnClickListener { panelOpen = if (panelOpen == "*") null else "*"; applyPanel() }
        }
        recipeHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(dp(12), dp(4), dp(12), dp(4))
            addView(recipeScroll, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(ajustesBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { marginStart = dp(6) })
        }
        lensRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        for (m in Mode.values()) {
            modeRow.addView(Ui.text(this, m.title, 15f, Color.WHITE, true).apply {
                setPadding(dp(12), dp(10), dp(12), dp(10)); tag = m
                setOnClickListener { if (m == Mode.ASTRO && mode == Mode.ASTRO) chooseAstroSub() else setMode(m) }
            })
        }
        modeScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(modeRow) }

        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.rounded(0x55FFFFFF, dp(10).toFloat())
            clipToOutline = true
            setOnClickListener { openLast() }
        }
        shutter = ShutterView(this).apply { setOnClickListener { onShutter() } }
        val flip = IconButton(this, IconButton.FLIP).apply { contentDescription = "Câmera frontal"; setOnClickListener { flipCamera() } }
        flipBtn = flip
        val controls = FrameLayout(this).apply {
            addView(thumb, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.START or Gravity.CENTER_VERTICAL).apply { leftMargin = dp(24) })
            addView(shutter, FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER))
            addView(flip, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = dp(28) })
        }
        val fade = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x000A0E1E, 0x990A0E1E.toInt(), 0xF20A0E1E.toInt()))
        bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = fade
            addView(panelCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(12); rightMargin = dp(12); bottomMargin = dp(6) })
            addView(recipeHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(lensRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            addView(modeScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(96)))
        }
        root.addView(bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        // Camada vermelha da visão noturna (multiplica tudo por vermelho, sem bloquear os toques)

        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            topInset = bars.top
            topBar.setPadding(dp(10), bars.top + dp(4), dp(10), dp(4))
            bottom.setPadding(0, 0, 0, bars.bottom)
            insets
        }
        setContentView(root)
        root.post { panelScroll.maxHeight = (root.height * 0.42f).toInt() }
        highlightMode()
        buildPanel()
    }

    private fun sizePreview(ps: Size) {
        val w = root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val ratio = max(ps.width, ps.height).toFloat() / min(ps.width, ps.height)
        val h = (w * ratio).roundToInt()
        val top = if (ratio < 1.5f) topInset + Ui.dp(this, 52) else topInset
        val lp = FrameLayout.LayoutParams(w, h, Gravity.TOP).apply { topMargin = top }
        textureView.layoutParams = lp
        overlay.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.TOP).apply { topMargin = top }
    }

    private fun highlightMode() {
        for (i in 0 until modeRow.childCount) {
            val t = modeRow.getChildAt(i) as TextView
            val m = t.tag as Mode
            t.setTextColor(if (m == mode) Ui.ACCENT else 0xB3FFFFFF.toInt())
            t.text = if (m == Mode.ASTRO && mode == Mode.ASTRO) "Astro · ${settings.astroSub.title} ▾" else m.title
        }
    }

    /** Tipo de foto do céu, aberto pelo nome do modo ("Astro · Céu ▾"). */
    private fun chooseAstroSub() {
        if (engine.recording || engine.busy) return
        val desc = mapOf(AstroSub.CEU to "estrelas e Via Láctea, empilhando", AstroSub.RASTRO to "círculos das estrelas girando",
            AstroSub.TIMELAPSE to "timelapse da noite", AstroSub.METEOROS to "caça estrelas cadentes sozinho")
        val subs = AstroSub.values()
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Tipo de foto do céu")
            .setItems(subs.map { "${it.title} — ${desc[it] ?: ""}" }.toTypedArray()) { _, i ->
                settings.astroSub = subs[i]
                prepareModeSettings()
                if (!frontActive) defaultLensFor(mode)?.let { selectLens(it, kindFor(mode), forceReconfig = true) }
                highlightMode(); buildPanel()
            }.show()
    }

    private fun buildLensRow() {
        lensRow.removeAllViews()
        for (l in lenses) {
            lensRow.addView(Ui.chip(this, l.label.removeSuffix(" dig."), l == currentLens && !frontActive) {
                if (!engine.recording && !engine.busy) selectLens(l)
            }.apply {
                tag = l
                rotation = uiRot
                background = Ui.rounded(0x990A0E1E.toInt(), Ui.dp(this@MainActivity, 22).toFloat())
                minWidth = Ui.dp(this@MainActivity, 44); minHeight = Ui.dp(this@MainActivity, 44)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this@MainActivity, 44)).apply {
                    marginStart = Ui.dp(this@MainActivity, 4); marginEnd = Ui.dp(this@MainActivity, 4) }
            })
        }
    }

    private fun updateLensRow() {
        for (i in 0 until lensRow.childCount) {
            val t = lensRow.getChildAt(i) as TextView
            val on = t.tag == currentLens && !frontActive
            t.setTextColor(if (on) Ui.ACCENT else Color.WHITE)
            t.typeface = if (on) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
            t.background = Ui.rounded(if (on) 0xD90A0E1E.toInt() else 0x800A0E1E.toInt(), Ui.dp(this, 22).toFloat())
        }
    }

    private fun defaultLensFor(m: Mode): LensOption? {
        if (lenses.isEmpty()) return null
        val main = lenses.firstOrNull { it.label == "1x" }
            ?: lenses.minByOrNull { kotlin.math.abs(it.zoomRatio - 1f) + if (it.equivFocal > 40f) 10f else 0f }
        return when (Recipes.lens(m, settings)) {
            Recipes.Lens.WIDE -> lenses.minByOrNull { it.equivFocal } ?: main
            Recipes.Lens.TELE -> lenses.maxByOrNull { it.equivFocal } ?: main
            Recipes.Lens.MAIN -> main
        }
    }

    private fun selectLens(l: LensOption, kind: SessionKind = kindFor(mode), forceReconfig: Boolean = false) {
        currentLens = l
        frontActive = false
        engine.zoomRatio = l.zoomRatio
        engine.focusLoupe = false
        if (mode == Mode.LUA) settings.moonZoom = l.zoomRatio
        when {
            l.cameraId != engine.cameraId || engine.caps == null -> engine.open(l.cameraId, kind)
            kind != engine.sessionKind || forceReconfig -> engine.reconfigure(kind)
            else -> engine.refresh()
        }
        updateLensRow()
    }

    private fun flipCamera() {
        if (engine.recording || engine.busy) return
        if (frontActive) {
            currentLens?.let { selectLens(it) }
        } else {
            val fid = Caps.frontId(allCaps) ?: return toast("Sem câmera frontal")
            frontActive = true
            engine.zoomRatio = 1f
            engine.open(fid, kindFor(mode))
            updateLensRow()
        }
    }

    private fun setMode(m: Mode) {
        if (engine.recording || engine.busy) { toast("Termine a gravação ou a captura antes de trocar de modo"); return }
        val oldKind = engine.sessionKind
        mode = m
        engine.mode = m
        engine.focusLoupe = false
        prepareModeSettings()
        if (m == Mode.ASTRO) SkyAuto.refreshIfNeeded(this) { updateSkyBadge() }
        highlightMode()
        val kind = kindFor(m)
        val needRaw = (m == Mode.PRO && settings.proRaw) || (m == Mode.ASTRO && settings.astroSaveDng)
        val lens = if (frontActive) null else defaultLensFor(m)
        if (lens != null) selectLens(lens, kind, forceReconfig = kind != oldKind || (needRaw && !engine.hasRawStream()))
        else if (kind != oldKind) engine.reconfigure(kind) else engine.refresh()
        panelOpen = null
        buildPanel()
        updateShutter()
        updateSensors()
        updateChrome()
        AppLog.i("ui", "modo ${m.title}")
    }

    // ------------------------------------------------------------------ painéis de cada modo

    private fun buildPanel() {
        panel.removeAllViews()
        helpTexts.clear()
        lastKey = null
        val c = engine.caps
        ensureRecipe(c)
        overlay.histogram = null; overlay.mask = null
        overlay.showHorizon = mode == Mode.ASTRO && (settings.astroSub == AstroSub.CEU || settings.astroSub == AstroSub.METEOROS)
        overlay.horizon = if (settings.horizonForStack < 0f) 1f else settings.astroHorizon
        overlay.levelDeg = null
        overlay.invalidate()
        when (mode) {
            Mode.AUTO -> {
                add("kind", Ui.choice(this, listOf("Foto", "Vídeo"), if (settings.autoVideo) 1 else 0) {
                    settings.autoVideo = it == 1
                    engine.reconfigure(kindFor(mode)); updateShutter()
                })
                if (c != null) add("ev", evSlider(c))
                add("timer", timerChoice())
            }
            Mode.PRO -> if (c != null) buildPro(c)
            Mode.CAMINHADA -> if (c != null) buildWalk(c)
            Mode.PAISAGEM -> {
                add("opts", Ui.row(this,
                    Ui.toggle(this, "HDR (3 fotos)", settings.landHdr) { settings.landHdr = it },
                    Ui.toggle(this, "Foco ∞", settings.landInfinity) { settings.landInfinity = it; engine.refresh() },
                    Ui.toggle(this, "Nível", settings.level) { settings.level = it; updateSensors() }
                ))
                add("timer", timerChoice())
                addHelp(info("HDR junta 3 exposições para o céu não estourar. Apoie o celular para ficar nítido."))
            }
            Mode.TIMELAPSE -> if (c != null) buildTimelapse(c)
            Mode.ASTRO -> if (c != null) buildAstro(c)
            Mode.LUA -> if (c != null) buildMoon(c)
        }
        applyPanel()
        updateRecipe()
        updateSkyBadge()
    }

    // ------------------------------------------------------------------ painel recolhido + receita

    private val sectionNames = mapOf(
        "place" to "Onde você está", "scene" to "Cena", "kind" to "Foto ou vídeo", "color" to "Cor do vídeo",
        "stab" to "Estabilização", "res" to "Resolução", "opts" to "Opções", "interval" to "Intervalo entre fotos",
        "wb" to "Cor da luz", "tools" to "Ferramentas do visor", "more" to "Mais opções", "time" to "Duração",
        "focus" to "Foco", "timer" to "Timer", "exp" to "Exposição", "frames" to "Quantidade", "horizon" to "Horizonte",
        "iso" to "Sensibilidade", "sh" to "Obturador", "ev" to "Brilho", "zoom" to "Zoom")
    private var lastKey: String? = null

    private fun add(key: String, v: View) {
        if (key != lastKey) {
            lastKey = key
            sectionNames[key]?.let { name ->
                panel.addView(Ui.text(this, name.uppercase(Locale("pt", "BR")), 11f, 0x99FFFFFF.toInt(), true).apply {
                    tag = "#$key"; setPadding(Ui.dp(this@MainActivity, 14), Ui.dp(this@MainActivity, 10), 0, Ui.dp(this@MainActivity, 2))
                    letterSpacing = 0.08f
                })
            }
        }
        v.tag = key; panel.addView(v)
    }
    private fun addHelp(v: TextView) { helpTexts += v.text.toString() }
    @Suppress("UNUSED_PARAMETER") private fun addHidden(v: View) {}

    /** Mostra só o ajuste tocado na linha de valores, ou o menu completo ("*"), ou nada. */
    private fun applyPanel() {
        val open = panelOpen
        val full = open == "*"
        var any = false
        for (i in 0 until panel.childCount) {
            val v = panel.getChildAt(i)
            val tag = v.tag as? String
            val show = when {
                open == null -> false
                tag != null && tag.startsWith("#") -> full
                else -> full || tag == open
            }
            v.visibility = if (show) View.VISIBLE else View.GONE
            if (show) any = true
        }
        sheetHead.visibility = if (full) View.VISIBLE else View.GONE
        if (full) updateSheetHead()
        panelCard.visibility = if ((any || full) && !uiHidden && !engine.recording && !engine.busy) View.VISIBLE else View.GONE
        main.removeCallbacks(collapsePanel)
        if (any && !full) main.postDelayed(collapsePanel, 7000)
        updateRecipe()
    }

    private fun openPanel(key: String) {
        panelOpen = if (panelOpen == key) null else key
        applyPanel()
    }

    /** Uma linha com o resumo do modo; cada pedaço abre o seu ajuste. */
    private fun recipe(): List<Pair<String, String>> {
        val c = engine.caps
        val out = ArrayList<Pair<String, String>>()
        fun timer() { if (settings.timerSec > 0) out += "${settings.timerSec}s" to "timer" }
        when (mode) {
            Mode.AUTO -> {
                out += (if (settings.autoVideo) "Vídeo" else "Foto") to "kind"
                if (c != null && c.aeCompRange.upper > c.aeCompRange.lower)
                    out += "EV ${String.format(Locale.US, "%+.1f", settings.evIndex * c.aeCompStep)}" to "ev"
                out += (if (settings.timerSec > 0) "${settings.timerSec}s" else "Timer") to "timer"
            }
            Mode.PRO -> {
                out += "ISO ${settings.proIso ?: "auto"}" to "iso"
                out += (settings.proExposureNs?.let { Fmt.shutter(it) } ?: "Obturador auto") to "sh"
                out += (settings.proFocusDiopters?.let { Fmt.meters(it) } ?: "AF") to "focus"
                out += (if (settings.proWb == WbPreset.AUTO) "Cor auto" else settings.proWb.title) to "wb"
                if (settings.proRaw) out += "RAW" to "tools"
                timer()
            }
            Mode.CAMINHADA -> {
                out += (if (settings.walkUhd) "4K" else "1080p") + (if (settings.walk60) " · 60 fps" else " · 30") to "res"
                out += (if (settings.walkGyroflow) "Gyroflow" else "Estável") to "stab"
                out += (when (settings.walkColor) { 1 -> "Log"; 2 -> "HDR"; else -> "Cor normal" }) to "color"
            }
            Mode.PAISAGEM -> {
                out += (if (settings.landHdr) "HDR" else "1 foto") to "opts"
                out += (if (settings.landInfinity) "Foco ∞" else "AF") to "opts"
                if (settings.level) out += "Nível" to "opts"
                timer()
            }
            Mode.TIMELAPSE -> {
                out += settings.tlScene.title to "scene"
                out += "a cada ${if (settings.tlIntervalSec < 1) "½" else settings.tlIntervalSec.toInt().toString()} s" to "interval"
                if (settings.tlLockAe) out += "AE travado" to "opts"
                if (settings.tlUhd) out += "4K" to "opts"
            }
            Mode.ASTRO -> {
                out += settings.skyPlace.title to "place"
                out += Fmt.shutter(if (c != null) minOf(settings.astroExposureNs, c.maxExposureNs) else settings.astroExposureNs) to "exp"
                out += "ISO ${settings.astroIso}" to "iso"
                if (settings.astroSub == AstroSub.METEOROS) {
                    out += (if (settings.meteorMinutes == 0) "até parar" else "${settings.meteorMinutes} min") to "time"
                } else {
                    out += "${settings.astroFrames} ${if (useFastAstro()) "quadros" else "fotos"}" to "frames"
                    out += "≈${Fmt.seconds(astroTotalSec())}" to "frames"
                }
                if (settings.astroSub == AstroSub.CEU && c?.raw == true) out += "RAW" to "more"
                val cal = settings.infinityCal[engine.lensKey()] ?: 0f
                out += (if (cal == 0f) "∞" else "∞+") to "focus"
                if (settings.astroSub == AstroSub.CEU || settings.astroSub == AstroSub.METEOROS)
                    out += (if (settings.horizonForStack < 0f) "horizonte auto" else if (settings.astroHorizon >= 0.99f) "só céu" else "${(settings.astroHorizon * 100).roundToInt()}% céu") to "horizon"
                timer()
            }
            Mode.LUA -> {
                out += String.format(Locale.US, "%.1fx", totalZoom(settings.moonZoom)) to "zoom"
                out += Fmt.shutter(settings.moonExposureNs) to "sh"
                out += "ISO ${settings.moonIso}" to "iso"
                out += "${settings.moonFrames} fotos" to "frames"
                timer()
            }
        }
        return out
    }

    private fun updateRecipe() {
        if (!::recipeRow.isInitialized) return
        recipeRow.removeAllViews()
        val dp = Ui.dp(this, 1)
        val keys = (0 until panel.childCount).map { panel.getChildAt(it).tag }.toSet()
        for ((label, key) in recipe()) {
            if (key != "*" && key !in keys) continue
            val on = panelOpen == key
            recipeRow.addView(Ui.text(this, label, 13f, if (on) Color.rgb(10, 14, 30) else Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                setPadding(10 * dp, 0, 10 * dp, 0)
                background = if (on) Ui.rounded(Ui.ACCENT, 16f * dp) else null
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 32 * dp)
                setOnClickListener { openPanel(key) }
            })
        }
        checkCustom()
    }

    // ------------------------------------------------------------------ receitas

    /** Põe no modo atual os ajustes guardados da pessoa, ou a receita recomendada. */
    private fun prepareModeSettings() {
        modeCustom = Recipes.load(prefs, settings, mode)
        val c = if (::engine.isInitialized) engine.caps else null
        if (!modeCustom) Recipes.apply(settings, mode, c)
        recipeKey = recipeKeyNow(c)
        settings.evIndex = 0   // brilho é do momento (deslizar na tela), começa sempre no meio
    }

    /** Compara com a receita: se a pessoa mudou algo, guarda; se voltou ao recomendado, esquece. */
    /** Receita ajustada para a câmera aberta (ex.: limite de 1/3 s) antes de qualquer comparação. */
    private fun ensureRecipe(c: Caps?) {
        if (c != null && !modeCustom && recipeKey != recipeKeyNow(c)) {
            Recipes.apply(settings, mode, c); recipeKey = recipeKeyNow(c)
        }
    }

    private fun checkCustom() {
        if (!::engine.isInitialized || engine.caps == null) { updateAjustesBtn(); return }
        if (!modeCustom && recipeKey != recipeKeyNow(engine.caps)) { updateAjustesBtn(); return }
        val c = Recipes.isCustom(settings, mode, engine.caps)
        if (c != modeCustom || c) Recipes.save(prefs, settings, mode, c)
        modeCustom = c
        updateAjustesBtn()
    }

    private fun updateAjustesBtn() {
        if (!::ajustesBtn.isInitialized) return
        val c = modeCustom
        val txt = android.text.SpannableStringBuilder("⚙\uFE0E  Ajustes")
        if (c) {
            val st = txt.length
            txt.append("  ●")
            txt.setSpan(android.text.style.ForegroundColorSpan(Ui.ACCENT), st, txt.length, 0)
        }
        ajustesBtn.text = txt
        ajustesBtn.contentDescription = if (c) "Ajustes do modo, alterados por você" else "Ajustes do modo"
        if (panelOpen == "*") updateSheetHead()
        recipeScroll.visibility = if (recipeRow.childCount == 0) View.INVISIBLE else View.VISIBLE
    }

    private fun updateSheetHead() {
        val sub = if (mode == Mode.ASTRO) " · ${settings.astroSub.title}" else ""
        sheetTitle.text = "Ajustes · ${mode.title}$sub"
        sheetStatus.text = if (modeCustom) "Você alterou estes ajustes. Eles ficam guardados neste modo."
            else "Ajustes recomendados para este modo."
        sheetReset.visibility = if (modeCustom) View.VISIBLE else View.GONE
    }

    private fun restoreRecipe() {
        Recipes.apply(settings, mode, engine.caps)
        recipeKey = recipeKeyNow(engine.caps)
        modeCustom = false
        Recipes.save(prefs, settings, mode, false)
        if (!frontActive) defaultLensFor(mode)?.let { selectLens(it, kindFor(mode), forceReconfig = true) }
        else engine.reconfigure(kindFor(mode))
        buildPanel()
        panelOpen = "*"; applyPanel()
        updateShutter()
        toast("Ajustes recomendados de volta")
    }

    private var evToast: Toast? = null
    private fun toastEv(c: Caps) {
        evToast?.cancel()
        evToast = Toast.makeText(this, "Brilho ${String.format(Locale.US, "%+.1f", settings.evIndex * c.aeCompStep)}", Toast.LENGTH_SHORT).also { it.show() }
    }

    /** Zoom em relação à lente 1x (a tele 3x já começa em 3x, mesmo sendo outra câmera). */
    private fun totalZoom(z: Float): Float {
        val l = currentLens ?: return z
        if (frontActive) return z
        val named = l.label.substringBefore("x").replace(',', '.').toFloatOrNull()
        if (named != null && !l.label.contains("dig")) return z * named / l.zoomRatio
        val mainEq = lenses.firstOrNull { it.label == "1x" }?.equivFocal ?: return z
        return z * l.equivFocal / mainEq / l.zoomRatio
    }

    private fun astroTotalSec(): Long {
        val c = engine.caps
        val fast = useFastAstro()
        val expS = (if (c != null) minOf(settings.astroExposureNs, c.maxExposureNs) else settings.astroExposureNs) / 1e9
        val per = if (fast) expS else expS + settings.astroGapSec + 0.3
        return (per * settings.astroFrames).toLong()
    }

    private fun showHelp() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("${mode.title}: como funciona")
            .setMessage((listOf(Recipes.why(mode, settings)) + helpTexts).joinToString("\n\n"))
            .setPositiveButton("OK", null).show()
    }

    /** Selo da nota do céu no topo (só no Astro). */
    private fun updateSkyBadge() {
        if (!::skyBadge.isInitialized) return
        val d = if (mode == Mode.ASTRO) SkyForecast.cached(this) else null
        val now = System.currentTimeMillis()
        val night = d?.takeIf { now - it.fetched < 12 * 3600_000L }?.hours
            ?.filter { it.time >= now - 3600_000 && it.time <= now + 20 * 3600_000 && it.sunAlt < -12 }
        val best = night?.maxByOrNull { it.astro }
        if (best == null) {
            skyBadge.visibility = View.GONE
            statusText.visibility = if (uiHidden && !(engine.recording || engine.busy)) View.GONE else View.VISIBLE
            return
        }
        val hf = java.text.SimpleDateFormat("HH'h'", Locale.US)
        val conf = SkyForecast.confidence(night.filter { it.astro > 0 })
        val txt = android.text.SpannableString("  ${best.astro}  ${SkyForecast.label(best.astro)} · melhor às ${hf.format(java.util.Date(best.time))}" +
            (if (conf == "incerta") " · incerta" else ""))
        txt.setSpan(android.text.style.BackgroundColorSpan(SkyForecast.color(best.astro)), 0, best.astro.toString().length + 4, 0)
        txt.setSpan(android.text.style.ForegroundColorSpan(Color.rgb(10, 14, 30)), 0, best.astro.toString().length + 4, 0)
        val bat = statusText.text?.toString()?.substringBefore(" · ")?.takeIf { it.isNotBlank() }
        skyBadge.text = if (bat != null) android.text.SpannableStringBuilder(txt).append("  ·  $bat") else txt
        val show = !(uiHidden || engine.recording || engine.busy)
        skyBadge.visibility = if (show) View.VISIBLE else View.GONE
        statusText.visibility = if (show || uiHidden) View.GONE else View.VISIBLE
    }

    /** Some com tudo na tela limpa (toque duplo) e durante gravação ou captura longa. */
    private fun updateChrome() {
        if (!::recipeHost.isInitialized) return
        val active = engine.recording || engine.busy
        val hide = uiHidden || active
        val vis = if (hide) View.GONE else View.VISIBLE
        topIcons.visibility = vis
        recipeHost.visibility = vis
        lensRow.visibility = vis
        modeScroll.visibility = vis
        thumb.visibility = if (hide) View.INVISIBLE else View.VISIBLE
        flipBtn.visibility = if (hide) View.INVISIBLE else View.VISIBLE
        statusText.visibility = if (uiHidden && !active) View.GONE else View.VISIBLE
        applyPanel()
        updateSkyBadge()
    }


    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (panelOpen != null && ev.actionMasked == MotionEvent.ACTION_DOWN) {
            main.removeCallbacks(collapsePanel); main.postDelayed(collapsePanel, 7000)
        }
        val r = super.dispatchTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP) main.postDelayed({ updateRecipe() }, 60)
        return r
    }

    private fun info(s: String) = Ui.text(this, s, 12f, 0xFFCCCCCC.toInt()).apply {
        setPadding(Ui.dp(this@MainActivity, 10), Ui.dp(this@MainActivity, 2), Ui.dp(this@MainActivity, 10), Ui.dp(this@MainActivity, 4))
    }

    private fun timerChoice(): View {
        val opts = listOf(0, 3, 10)
        return Ui.row(this, info("Timer:"),
            Ui.choice(this, opts.map { if (it == 0) "Sem" else "${it}s" }, opts.indexOf(settings.timerSec).coerceAtLeast(0)) {
                settings.timerSec = opts[it]
            })
    }

    private fun evSlider(c: Caps): View {
        val lo = c.aeCompRange.lower; val hi = c.aeCompRange.upper
        if (hi <= lo) return View(this)
        return Ui.slider(this, "EV", hi - lo + 1, settings.evIndex - lo,
            { p -> String.format(Locale.US, "%+.1f", (p + lo) * c.aeCompStep) }) { p ->
            settings.evIndex = p + lo; engine.refresh()
        }
    }

    private fun buildPro(c: Caps) {
        val isoList = Fmt.isoList(c.minIso, c.maxIso)
        val shList = Fmt.shutterList(c.minExposureNs, c.maxExposureNs)
        val isoStart = settings.proIso?.let { v -> isoList.indexOfFirst { it >= v }.coerceAtLeast(0) + 1 } ?: 0
        add("iso", Ui.slider(this, "ISO", isoList.size + 1, isoStart,
            { p -> if (p == 0) "Auto" else isoList[p - 1].toString() }) { p ->
            if (settings.proIso == null && settings.proExposureNs == null) engine.snapshotMetering()
            settings.proIso = if (p == 0) null else isoList[p - 1]; engine.refresh()
        })
        val shStart = settings.proExposureNs?.let { v -> shList.indexOfFirst { it >= v }.coerceAtLeast(0) + 1 } ?: 0
        add("sh", Ui.slider(this, "Obturador", shList.size + 1, shStart,
            { p -> if (p == 0) "Auto" else Fmt.shutter(shList[p - 1]) }) { p ->
            if (settings.proIso == null && settings.proExposureNs == null) engine.snapshotMetering()
            settings.proExposureNs = if (p == 0) null else shList[p - 1]; engine.refresh()
        })
        if (c.hasAf) {
            val steps = 40
            fun diop(p: Int) = (p - 1).toFloat() / (steps - 1) * c.minFocusDiopters
            val fStart = settings.proFocusDiopters?.let { (it / c.minFocusDiopters * (steps - 1)).roundToInt() + 1 } ?: 0
            add("focus", Ui.slider(this, "Foco", steps + 1, fStart,
                { p -> if (p == 0) "AF" else Fmt.meters(diop(p)) }) { p ->
                settings.proFocusDiopters = if (p == 0) null else diop(p); engine.refresh()
            })
        }
        add("ev", evSlider(c))
        add("wb", Ui.choice(this, WbPreset.values().map { it.title }, settings.proWb.ordinal) {
            settings.proWb = WbPreset.values()[it]; engine.refresh()
        }.let { HorizontalScrollView(this).apply { addView(it); isHorizontalScrollBarEnabled = false } })
        val toggles = mutableListOf<View>()
        if (c.raw) toggles += Ui.toggle(this, "RAW", settings.proRaw) { settings.proRaw = it; engine.reconfigure() }
        toggles += Ui.toggle(this, "Histograma", settings.histogram) { settings.histogram = it; if (!it) { overlay.histogram = null; overlay.invalidate() } }
        toggles += Ui.toggle(this, "Zebra", settings.zebra) { settings.zebra = it; if (!it && !settings.peaking) { overlay.mask = null; overlay.invalidate() } }
        toggles += Ui.toggle(this, "Peaking", settings.peaking) { settings.peaking = it; if (!it && !settings.zebra) { overlay.mask = null; overlay.invalidate() } }
        add("tools", HorizontalScrollView(this).apply { addView(Ui.row(this@MainActivity, *toggles.toTypedArray())); isHorizontalScrollBarEnabled = false })
        add("timer", timerChoice())
    }

    private fun buildWalk(c: Caps) {
        val colors = mutableListOf("Cor normal")
        if (c.tonemapCurve) colors += "Plano (Log)"
        val hdrOk = c.hlg10 && Caps.hevcMain10Supported()
        if (hdrOk) colors += "HDR 10 bits"
        if (settings.walkColor == 2 && !hdrOk) settings.walkColor = 0
        val sel = when (settings.walkColor) { 1 -> colors.indexOf("Plano (Log)"); 2 -> colors.indexOf("HDR 10 bits"); else -> 0 }.coerceAtLeast(0)
        add("color", HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(Ui.choice(this@MainActivity, colors, sel) { i ->
                val wasHdr = settings.walkColor == 2
                settings.walkColor = when (colors[i]) { "Plano (Log)" -> 1; "HDR 10 bits" -> 2; else -> 0 }
                if (wasHdr || settings.walkColor == 2) engine.reconfigure() else engine.refresh()
                buildPanel()
            })
        })
        when (settings.walkColor) {
            1 -> addHelp(info("Plano (Log): sai cinza e sem contraste de propósito, para você dar a cor na edição."))
            2 -> addHelp(info("HDR 10 bits (HLG, HEVC): céu e sombra juntos, bilhões de cores. Fica lindo em telas HDR e no YouTube."))
        }
        add("stab", Ui.choice(this, listOf("Estável", "Gyroflow"), if (settings.walkGyroflow) 1 else 0) {
            settings.walkGyroflow = it == 1; engine.refresh(); buildPanel()
        })
        val t = mutableListOf<View>()
        if (c.supportsUhd()) t += Ui.toggle(this, "4K", settings.walkUhd) {
            settings.walkUhd = it; if (it) settings.walk60 = false; engine.reconfigure(); buildPanel()
        }
        if (c.supportsFps(60)) t += Ui.toggle(this, "60 fps", settings.walk60) {
            settings.walk60 = it; if (it) settings.walkUhd = false; engine.reconfigure(); buildPanel()
        }
        if (t.isNotEmpty()) add("res", Ui.row(this, *t.toTypedArray()))
        val stab = when {
            settings.walkGyroflow -> "Gyroflow: estabilização do celular desligada; o giroscópio vai para Download/AndoSo (.gcsv). Estabilize no PC com o Gyroflow (grátis)."
            c.hasPreviewStab -> "Estabilização máxima ligada (óptica + eletrônica no visor e no vídeo)."
            c.hasEis -> "Estabilização óptica + eletrônica ligada."
            else -> "Este modo da câmera não oferece estabilização eletrônica; a óptica (OIS) fica ligada."
        }
        addHelp(info(stab))
    }

    private fun buildTimelapse(c: Caps) {
        add("scene", HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(Ui.choice(this@MainActivity, TlScene.values().map { it.title }, settings.tlScene.ordinal) {
                val sc = TlScene.values()[it]
                settings.tlScene = sc; settings.tlIntervalSec = sc.interval; settings.tlLockAe = sc.lockAe
                val keep = panelOpen
                buildPanel(); panelOpen = keep; applyPanel()
            })
        })
        val opts = listOf(0.5f, 1f, 2f, 5f, 10f, 30f)
        add("interval", Ui.row(this, info("Intervalo:"),
            Ui.choice(this, opts.map { if (it < 1) "½s" else "${it.toInt()}s" }, opts.indexOf(settings.tlIntervalSec).coerceAtLeast(2)) {
                settings.tlIntervalSec = opts[it]; buildPanel()
            }))
        val t = mutableListOf<View>(Ui.toggle(this, "Travar exposição", settings.tlLockAe) { settings.tlLockAe = it })
        if (c.supportsUhd()) t += Ui.toggle(this, "4K", settings.tlUhd) { settings.tlUhd = it; engine.reconfigure() }
        add("opts", Ui.row(this, *t.toTypedArray()))
        val secPerMin = 60f / settings.tlIntervalSec / 30f
        addHelp(info("Cada 1 minuto gravando vira ${"%.1f".format(Locale.US, secPerMin)} s de vídeo. Use apoio."))
    }

    private fun buildAstro(c: Caps) {
        addHidden(Ui.choice(this, AstroSub.values().map { it.title }, settings.astroSub.ordinal) {
            settings.astroSub = AstroSub.values()[it]
            if (settings.astroSub == AstroSub.TIMELAPSE && settings.astroFrames < 30) settings.astroFrames = 120
            if (settings.astroSub == AstroSub.CEU && settings.astroFrames > AstroStacker.MAX_FRAMES) settings.astroFrames = 150
            if (settings.astroSub == AstroSub.RASTRO && settings.astroFrames < 60) settings.astroFrames = 600
            buildPanel()
        })
        SkyForecast.tonightSummary(this)?.let { addHelp(info(it)) }
        add("place", Ui.choice(this, SkyPlace.values().map { it.title }, settings.skyPlace.ordinal) {
            settings.skyPlace = SkyPlace.values()[it]
            prefs.edit().putString("sky_place", settings.skyPlace.name).apply()
            prepareModeSettings()
            val keep = panelOpen
            buildPanel(); panelOpen = keep; applyPanel()
        })
        if (settings.astroSub == AstroSub.METEOROS) { buildMeteors(c); return }
        val pw = c.jpegSize().width / (if (settings.astroHalfRes) 2 else 1)
        val npf = c.npfSeconds(pw, engine.currentZoom())
        val shortExp = c.maxExposureNs < 2_000_000_000L
        addHelp(info(if (shortExp)
            "Este celular libera só ${Fmt.shutter(c.maxExposureNs)} por foto para apps. O Ando Só compensa juntando muitas fotos: use 150+ fotos e ISO alto."
        else "Sem rastro até ~${"%.0f".format(npf)} s nesta lente (regra NPF) · limite do sensor: ${Fmt.shutter(c.maxExposureNs)}"))

        val all = Fmt.shutterList(c.minExposureNs, c.maxExposureNs)
        val shList = all.filter { it >= 250_000_000L }.ifEmpty { all.takeLast(6) }
        if (settings.astroExposureNs > c.maxExposureNs) settings.astroExposureNs = shList.last()
        add("exp", Ui.slider(this, "Exposição", shList.size, shList.indexOfFirst { it >= settings.astroExposureNs }.coerceAtLeast(0),
            { p -> Fmt.shutter(shList[p]) }) { p ->
                val wasLong = settings.astroExposureNs >= 1_000_000_000L
                settings.astroExposureNs = shList[p]; engine.refresh()
                val isLong = settings.astroExposureNs >= 1_000_000_000L
                if (wasLong != isLong && useFastAstro()) {
                    // mudou de quadro curto para longo (ou o contrário): troca a lista de quadros
                    settings.astroFrames = if (isLong) (if (settings.astroSub == AstroSub.RASTRO) 180 else 24)
                        else (if (settings.astroSub == AstroSub.RASTRO) 2700 else 540)
                    root.post { val keep = panelOpen; buildPanel(); panelOpen = keep; applyPanel() }
                }
                updateAstroTotal() })
        val isoList = Fmt.isoList(c.minIso, c.maxIso)
        add("iso", Ui.slider(this, "ISO", isoList.size, isoList.indexOfFirst { it >= settings.astroIso }.coerceAtLeast(0),
            { p -> isoList[p].toString() }) { p -> settings.astroIso = isoList[p]; engine.refresh() })
        val fast = useFastAstro()
        // quadros longos (≥1 s, trava liberada) precisam de poucas dezenas; quadros curtos (1/3 s) de centenas
        val longFr = settings.astroExposureNs >= 1_000_000_000L
        val frameOpts = when {
            fast && longFr && settings.astroSub == AstroSub.RASTRO -> listOf(30, 60, 90, 120, 180, 240, 360, 480, 720)
            fast && longFr -> listOf(4, 6, 8, 10, 15, 20, 24, 30, 36, 40, 60, 90, 120)
            fast && settings.astroSub == AstroSub.RASTRO -> listOf(900, 1800, 2700, 3600, 5400, 7200)
            fast -> listOf(90, 180, 270, 360, 540, 900, 1350, 1800, 2700)
            settings.astroSub == AstroSub.TIMELAPSE -> listOf(30, 60, 90, 120, 180, 240, 300, 450, 600, 900, 1800)
            settings.astroSub == AstroSub.RASTRO -> listOf(60, 120, 300, 600, 900, 1800, 2700, 3600)
            shortExp -> listOf(30, 60, 90, 120, 150, 180, 240, 300, 450, 600)
            else -> listOf(4, 6, 8, 10, 15, 20, 30, 40, 60, 90, 120)
        }
        if (settings.astroFrames > frameOpts.last()) settings.astroFrames = frameOpts.last()
        if (shortExp && settings.astroSub == AstroSub.CEU && settings.astroFrames < 30) settings.astroFrames = 150
        if (fast && !longFr && settings.astroFrames < frameOpts.first()) settings.astroFrames = if (settings.astroSub == AstroSub.RASTRO) 2700 else 540
        if (fast && longFr && settings.astroFrames < frameOpts.first()) settings.astroFrames = frameOpts.first()
        add("frames", Ui.slider(this, if (fast) "Quadros" else "Fotos", frameOpts.size, frameOpts.indexOfFirst { it >= settings.astroFrames }.coerceAtLeast(0),
            { p -> frameOpts[p].toString() }) { p -> settings.astroFrames = frameOpts[p]; updateAstroTotal() })
        if (shortExp && settings.astroSub == AstroSub.RASTRO) {
            add("frames", Ui.row(this, Ui.toggle(this, "Fluxo contínuo (rápido)", settings.astroFast) {
                settings.astroFast = it; buildPanel()
            }))
            if (fast) addHelp(info("Sensor ligado direto, sem pausa entre os quadros; a cada ~3 s soma tudo e alinha as estrelas. Quase o dobro de luz."))
        }
        val gapOpts = listOf(0f, 1f, 2f, 5f, 10f, 15f, 30f)
        if (!fast) add("frames", Ui.slider(this, "Intervalo", gapOpts.size, gapOpts.indexOf(settings.astroGapSec).coerceAtLeast(0),
            { p -> "${gapOpts[p].toInt()} s" }) { p -> settings.astroGapSec = gapOpts[p]; updateAstroTotal() })
        add("frames", astroTotal)
        updateAstroTotal()

        if (settings.astroSub == AstroSub.CEU) {
            add("horizon", Ui.toggle(this, "Horizonte automático", settings.astroHorizonAuto) {
                settings.astroHorizonAuto = it
                val keep = panelOpen
                buildPanel(); panelOpen = keep; applyPanel()
            })
            if (!settings.astroHorizonAuto) add("horizon", Ui.slider(this, "Horizonte", 21, (settings.astroHorizon * 20).roundToInt(),
                { p -> if (p == 20) "só céu" else "${p * 5}% céu" }) { p ->
                settings.astroHorizon = p / 20f; overlay.horizon = settings.astroHorizon; overlay.invalidate()
            })
        }
        val t = mutableListOf<View>()
        if (settings.astroSub == AstroSub.CEU) {
            t += Ui.toggle(this, "Tirar poluição luminosa", settings.astroLightPollution) { settings.astroLightPollution = it }
            t += Ui.toggle(this, "Realce", settings.astroStretch) { settings.astroStretch = it }
        }
        if (settings.astroSub == AstroSub.TIMELAPSE) t += Ui.toggle(this, "Cauda nas estrelas", settings.astroTrailTail) { settings.astroTrailTail = it }
        // no Céu o empilhamento é sempre em RAW e no sensor inteiro: meia resolução, DNG e dark frames só valem nos outros
        val ceu = settings.astroSub == AstroSub.CEU
        if (!ceu) t += Ui.toggle(this, "Meia resolução", settings.astroHalfRes) { settings.astroHalfRes = it; buildPanel() }
        t += Ui.toggle(this, "Sem redução de ruído", settings.astroNoiseReductionOff) { settings.astroNoiseReductionOff = it }
        if (c.raw && !ceu) t += Ui.toggle(this, "DNG", settings.astroSaveDng) { settings.astroSaveDng = it; engine.reconfigure() }
        // diagnóstico: os quadros brutos da captura, para refazer a noite no computador (não fica ligado ao reabrir)
        if (c.raw && ceu) t += Ui.toggle(this, "Guardar quadros (DNG)", settings.ceuSaveFrames) {
            settings.ceuSaveFrames = it
            if (it) toast("Cada quadro vira um DNG de ~25 MB (24 quadros ≈ 600 MB). Desliga sozinho ao fechar o app.")
        }
        add("more", HorizontalScrollView(this).apply { addView(Ui.row(this@MainActivity, *t.toTypedArray())); isHorizontalScrollBarEnabled = false })

        val wbs = listOf(WbPreset.NOITE, WbPreset.DIA, WbPreset.AUTO)
        add("more", Ui.row(this, info("Cor:"), Ui.choice(this, wbs.map { it.title }, wbs.indexOf(settings.astroWb).coerceAtLeast(0)) {
            settings.astroWb = wbs[it]; engine.refresh()
        }))
        add("focus", focusCalRow(c))
        val loupe = Ui.toggle(this, "Lupa de foco", engine.focusLoupe) { engine.focusLoupe = it; engine.refresh() }
        add("focus", if (settings.astroSub == AstroSub.CEU) Ui.row(this, loupe)
            else Ui.row(this, loupe, Ui.chip(this, "Dark frames") { confirmDarks() }))
        add("timer", timerChoice())
        addHelp(info("🌙 " + MoonPhase.describe()))
    }

    private val astroTotal by lazy { info("") }

    /** Caçador de meteoros: sensor ligado direto, cada risco novo no céu vira foto. */
    private fun buildMeteors(c: Caps) {
        addHelp(info("Aponte para o céu escuro (lente 0.5x), apoie bem o celular e deixe rodando. " +
            "Cada meteoro é salvo na hora; no fim sai uma imagem com todos juntos. Aviões e satélites são ignorados."))
        val all = Fmt.shutterList(c.minExposureNs, c.maxExposureNs)
        val shList = all.filter { it >= 100_000_000L }.ifEmpty { all.takeLast(4) }
        if (settings.astroExposureNs > c.maxExposureNs) settings.astroExposureNs = shList.last()
        add("exp", Ui.slider(this, "Exposição", shList.size, shList.indexOfFirst { it >= settings.astroExposureNs }.coerceAtLeast(0),
            { p -> Fmt.shutter(shList[p]) }) { p -> settings.astroExposureNs = shList[p]; engine.refresh() })
        val isoList = Fmt.isoList(c.minIso, c.maxIso)
        add("iso", Ui.slider(this, "ISO", isoList.size, isoList.indexOfFirst { it >= settings.astroIso }.coerceAtLeast(0),
            { p -> isoList[p].toString() }) { p -> settings.astroIso = isoList[p]; engine.refresh() })
        val mins = listOf(15, 30, 60, 120, 180, 0)
        add("time", Ui.row(this, info("Tempo:"), Ui.choice(this, mins.map { if (it == 0) "Até parar" else if (it < 60) "${it}min" else "${it / 60}h" },
            mins.indexOf(settings.meteorMinutes).coerceAtLeast(2)) { settings.meteorMinutes = mins[it] }))
        add("time", Ui.row(this, info("Sensibilidade:"), Ui.choice(this, listOf("Baixa", "Média", "Alta"), settings.meteorSens) { settings.meteorSens = it }))
        add("horizon", Ui.slider(this, "Horizonte", 21, (settings.astroHorizon * 20).roundToInt(),
            { p -> if (p == 20) "só céu" else "${p * 5}% céu" }) { p ->
            settings.astroHorizon = p / 20f; overlay.horizon = settings.astroHorizon; overlay.invalidate()
        })
        add("focus", focusCalRow(c))
        add("focus", Ui.row(this, Ui.toggle(this, "Lupa de foco", engine.focusLoupe) { engine.focusLoupe = it; engine.refresh() }))
        add("timer", timerChoice())
        addHelp(info("Sugestão: 4 s e ISO 800 na cidade, 10 s e ISO 1600 em céu escuro (mais que isso o meteoro some no fundo). Melhores noites: Perseidas (agosto), Oriônidas (outubro), Gemínidas (dezembro)."))
    }

    private fun updateAstroTotal() {
        val c = engine.caps
        val fast = useFastAstro()
        val expS = (if (c != null) minOf(settings.astroExposureNs, c.maxExposureNs) else settings.astroExposureNs) / 1e9
        val per = if (fast) expS else expS + settings.astroGapSec + 0.3 // + tempo de gravar cada foto
        val total = (per * settings.astroFrames).toLong()
        val extra = if (settings.astroSub == AstroSub.TIMELAPSE)
            " → ${"%.1f".format(Locale.US, settings.astroFrames / 30f)} s de vídeo" else ""
        astroTotal.text = "Tempo total ≈ ${Fmt.seconds(total)}$extra · use tripé e o timer"
    }

    private fun focusCalRow(c: Caps): View {
        if (!c.hasAf) return info("Esta lente tem foco fixo.")
        val maxD = min(0.6f, c.minFocusDiopters)
        val steps = 41
        val cur = settings.infinityCal[engine.lensKey()] ?: 0f
        return Ui.slider(this, "Foco ∞ fino", steps, (cur / maxD * (steps - 1)).roundToInt(),
            { p -> if (p == 0) "∞" else String.format(Locale.US, "+%.3f", p * maxD / (steps - 1)) }) { p ->
            settings.infinityCal[engine.lensKey()] = p * maxD / (steps - 1)
            engine.refresh(); savePrefs()
        }
    }

    private fun buildMoon(c: Caps) {
        val zr = c.zoomRange
        if (zr != null) {
            val lo = max(1f, currentLens?.zoomRatio ?: 1f)
            val hi = min(zr.upper, 20f)
            val steps = ((hi - lo) / 0.5f).roundToInt() + 1
            // mostra o aumento total em relação à lente 1x (a tele já começa em ~3x)
            val factor = totalZoom(1f)
            if (steps > 1) add("zoom", Ui.slider(this, "Zoom", steps, ((settings.moonZoom - lo) / 0.5f).roundToInt().coerceIn(0, steps - 1),
                { p -> String.format(Locale.US, "%.1fx", (lo + p * 0.5f) * factor) }) { p -> settings.moonZoom = lo + p * 0.5f; engine.refresh() })
        }
        val sh = Fmt.shutterList(c.minExposureNs, c.maxExposureNs).filter { it in 125_000L..66_700_000L }
        if (sh.isNotEmpty()) add("sh", Ui.slider(this, "Obturador", sh.size, sh.indexOfFirst { it >= settings.moonExposureNs }.coerceAtLeast(0),
            { p -> Fmt.shutter(sh[p]) }) { p -> settings.moonExposureNs = sh[p]; engine.refresh() })
        val isoList = Fmt.isoList(c.minIso, min(c.maxIso, 1600))
        add("iso", Ui.slider(this, "ISO", isoList.size, isoList.indexOfFirst { it >= settings.moonIso }.coerceAtLeast(0),
            { p -> isoList[p].toString() }) { p -> settings.moonIso = isoList[p]; engine.refresh() })
        val fr = listOf(10, 20, 30, 40, 60, 80)
        add("frames", Ui.slider(this, "Fotos", fr.size, fr.indexOfFirst { it >= settings.moonFrames }.coerceAtLeast(0),
            { p -> fr[p].toString() }) { p -> settings.moonFrames = fr[p] })
        val keep = listOf(10, 20, 25, 30, 50)
        add("frames", Ui.slider(this, "Usar melhores", keep.size, keep.indexOf(settings.moonKeepPct).coerceAtLeast(0),
            { p -> "${keep[p]}%" }) { p -> settings.moonKeepPct = keep[p] })
        add("focus", focusCalRow(c))
        add("timer", timerChoice())
        addHelp(info("🌙 " + MoonPhase.describe()))
        addHelp(info("Dica: se a Lua estiver branca demais, diminua o obturador ou o ISO até ver as crateras."))
    }

    private fun confirmDarks() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Dark frames")
            .setMessage("Tampe totalmente a lente (dedo + pano escuro). Vou tirar 10 fotos com a mesma exposição e ISO do Astro " +
                "(${Fmt.shutter(settings.astroExposureNs)}, ISO ${settings.astroIso}) para tirar o ruído do sensor das suas fotos do céu.")
            .setPositiveButton("Tampei, pode começar") { _, _ -> startJob { jobs.darks(this, 10) } }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ------------------------------------------------------------------ disparo

    private fun onShutter() {
        if (engine.draining) { toast("A câmera está terminando os quadros longos: espere o visor voltar"); return }
        if (engine.busy) { engine.cancelJob(); toast("Parando depois da foto atual…"); return }
        if (kindFor(mode) == SessionKind.VIDEO) { engine.toggleRecording(); return }
        // a exposição longa pode ter sido ligada/desligada (Teste da trava ou câmera recusou): reaplica a receita
        if (mode == Mode.ASTRO && !modeCustom && recipeKey != recipeKeyNow(engine.caps)) buildPanel()
        // Céu é uma foto: se a captura passar de 15 min, confirma antes (evita 40 min por engano)
        val tot = astroTotalSec()
        if (mode == Mode.ASTRO && settings.astroSub == AstroSub.CEU && tot > 15 * 60) {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Captura longa")
                .setMessage("${settings.astroFrames} quadros de ${Fmt.shutter(settings.astroExposureNs)} = ${Fmt.seconds(tot)} de captura. " +
                    "O recomendado para o Céu é até uns 10 minutos. Quer mesmo assim?")
                .setPositiveButton("Começar") { _, _ -> fireShutter() }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        fireShutter()
    }

    private fun fireShutter() {
        withTimer {
            when {
                mode == Mode.ASTRO && settings.astroSub == AstroSub.METEOROS -> startJob {
                    val secs = if (settings.meteorMinutes == 0) 12 * 3600 else settings.meteorMinutes * 60
                    MeteorHunter(this, engine, this).run(secs, settings.meteorSens)
                }
                mode == Mode.ASTRO -> startJob { if (useFastAstro()) jobs.astroFast(this) else jobs.astro(this) }
                mode == Mode.LUA -> startJob { jobs.moon(this) }
                mode == Mode.PAISAGEM && settings.landHdr -> startJob { jobs.hdr(this) }
                else -> { stampShot = Diario.pendingStampPhoto; engine.captureSingle(); shutter.flash() }
            }
        }
    }

    /** Fluxo contínuo vale a pena quando a exposição por foto é curta (Edge 60 Pro: 1/3 s). */
    private fun useFastAstro(): Boolean {
        val c = engine.caps ?: return false
        // o Céu sempre usa o fluxo contínuo (é o único caminho com as correções novas); o Rastro ainda deixa escolher
        return settings.astroSub == AstroSub.CEU || (settings.astroFast && settings.astroSub == AstroSub.RASTRO)
    }

    private fun startJob(block: () -> Unit) {
        jobImage.setImageDrawable(null)
        jobText.text = "Começando…"
        jobBox.visibility = View.VISIBLE
        block()
        main.postDelayed({ updateShutter(); updateChrome() }, 300)
    }

    private fun withTimer(action: () -> Unit) {
        val s = settings.timerSec
        if (s <= 0) { action(); return }
        countdown.visibility = View.VISIBLE
        for (i in s downTo 1) main.postDelayed({ countdown.text = i.toString() }, ((s - i) * 1000).toLong())
        main.postDelayed({ countdown.visibility = View.GONE; action() }, (s * 1000).toLong())
    }

    private fun updateShutter() {
        shutter.state = when {
            engine.busy -> ShutterView.State.BUSY
            engine.recording -> ShutterView.State.RECORDING
            kindFor(mode) == SessionKind.VIDEO -> ShutterView.State.VIDEO
            else -> ShutterView.State.PHOTO
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ retornos do motor

    override fun onCameraReady(caps: Caps, previewSize: Size, kind: SessionKind) {
        runOnUiThread {
            sizePreview(previewSize)
            buildPanel()
            updateShutter()
            AppLog.i("cam", "pronta: câmera ${caps.id} · ${kind} · visor ${previewSize.width}x${previewSize.height} · ${engine.activeLensInfo()}")
        }
    }

    override fun onLive(iso: Int, exposureNs: Long, focusDiopters: Float) {
        runOnUiThread {
            if (engine.recording) return@runOnUiThread
            liveText.text = "ISO $iso · ${Fmt.shutter(exposureNs)} · foco ${Fmt.meters(focusDiopters)} · " +
                "${"%.1f".format(Locale.US, totalZoom(engine.currentZoom()))}x"
        }
    }

    override fun onRecordingChanged(recording: Boolean) {
        runOnUiThread {
            updateShutter()
            if (recording) { recStart = SystemClock.elapsedRealtime(); main.post(recTick) }
            else { main.removeCallbacks(recTick); liveText.text = "" }
            uiHidden = false
            updateChrome()
            if (recording && !prefs.getBoolean("dica_tela_limpa", false)) {
                toast("Toque duas vezes na tela para ver os controles")
                prefs.edit().putBoolean("dica_tela_limpa", true).apply()
            }
            AppLog.i("video", if (recording) "gravando (${mode.title})" else "parou")
        }
    }

    override fun onSaved(uri: Uri?, message: String) {
        runOnUiThread {
            toast(if (stampShot) "Carimbo registrado no Diário" else message)
            stampShot = false
            AppLog.i("salvo", message)
            if (uri != null) { lastUri = uri; loadThumb(uri) }
        }
    }

    override fun onError(message: String) {
        runOnUiThread { toast(message) }
        AppLog.e("cam", message)
    }


    override fun progress(text: String) {
        runOnUiThread { jobBox.visibility = View.VISIBLE; jobText.text = text; updateShutter(); if (recipeHost.visibility == View.VISIBLE) updateChrome() }
    }

    override fun preview(bmp: Bitmap?) { runOnUiThread { jobImage.setImageBitmap(bmp) } }

    override fun done(uri: Uri?, message: String) {
        runOnUiThread {
            jobText.text = message
            toast(message)
            AppLog.i("job", message)
            if (uri != null) { lastUri = uri; loadThumb(uri) }
            updateShutter()
            main.postDelayed({ updateChrome() }, 400)
            if (engine.draining) showDraining(message)
            else main.postDelayed({ if (!engine.busy) jobBox.visibility = View.GONE }, 5000)
        }
    }

    /** Foto salva, mas a câmera ainda termina os quadros longos: deixa a foto na tela com a contagem até o visor voltar. */
    private fun showDraining(message: String) {
        val tick = object : Runnable {
            override fun run() {
                if (engine.draining) {
                    val s = ((engine.drainingUntil - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
                    jobBox.visibility = View.VISIBLE
                    jobText.text = "✓ $message\nA câmera está terminando os quadros longos: o visor volta em $s s."
                    main.postDelayed(this, 1000)
                } else {
                    jobText.text = "✓ $message"
                    main.postDelayed({ if (!engine.busy && !engine.draining) jobBox.visibility = View.GONE }, 3000)
                }
            }
        }
        tick.run()
    }

    // ------------------------------------------------------------------ miniatura e galeria

    private fun loadThumb(uri: Uri) {
        // o app pode estar fechando quando o vídeo termina de salvar: aí só ignora a miniatura
        if (isFinishing || isDestroyed || engine.proc.isShutdown) return
        try {
            engine.proc.execute {
                val b = try { contentResolver.loadThumbnail(uri, Size(200, 200), null) } catch (_: Exception) { null }
                runOnUiThread { if (!isDestroyed) b?.let { thumb.setImageBitmap(it) } }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private fun openLast() {
        val u = lastUri ?: return toast("Nenhuma foto ainda")
        val type = contentResolver.getType(u) ?: "image/*"
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(u, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // abre direto no Google Fotos (o app de fotos do Motorola), sem perguntar qual programa usar
        try {
            startActivity(Intent(view).setPackage("com.google.android.apps.photos"))
            return
        } catch (_: Exception) {}
        try { startActivity(view) } catch (_: Exception) { toast("Abra pela Galeria/Google Fotos (pasta AndoSo)") }
    }

    // ------------------------------------------------------------------ tarefas periódicas

    private val statusTick = object : Runnable {
        override fun run() {
            val s = Status.read(this@MainActivity)
            val bitrate = if (kindFor(mode) == SessionKind.VIDEO) {
                if (mode == Mode.TIMELAPSE) (50_000_000 / 30.0 * (1 / settings.tlIntervalSec)).toInt().coerceAtLeast(1_000_000)
                else if (settings.walkUhd && mode == Mode.CAMINHADA) 50_000_000 else 20_000_000
            } else null
            val diary = if (TrackService.running) Diario.liveStats?.let { "● ${Geo.km(it.distance)} km · " } ?: "● GPS · " else ""
            statusText.text = diary + Status.line(s, bitrate)
            if (skyBadge.visibility == View.VISIBLE) updateSkyBadge()
            if (Diario.pendingStampPhoto && !engine.recording) liveText.text = "📍 Fotografe o carimbo da credencial"
            main.postDelayed(this, 3000)
        }
    }

    private val recTick = object : Runnable {
        override fun run() {
            val sec = (SystemClock.elapsedRealtime() - recStart) / 1000
            val extra = when {
                mode == Mode.TIMELAPSE -> " → ${"%.1f".format(Locale.US, sec / settings.tlIntervalSec / 30f)} s de vídeo"
                mode == Mode.CAMINHADA && settings.walkGyroflow -> " · giroscópio gravando"
                else -> ""
            }
            liveText.text = "● REC ${Fmt.seconds(sec)}$extra"
            main.postDelayed(this, 1000)
        }
    }

    private val analyzeTick = object : Runnable {
        override fun run() {
            val wantHist = (mode == Mode.PRO || mode == Mode.PAISAGEM) && settings.histogram
            val wantZebra = mode == Mode.PRO && settings.zebra
            val wantPeak = (mode == Mode.PRO && settings.peaking) || (mode == Mode.ASTRO && engine.focusLoupe)
            if ((wantHist || wantZebra || wantPeak) && textureView.isAvailable && textureView.width > 0 && !engine.busy) {
                val w = 160
                val h = (160f * textureView.height / textureView.width).roundToInt().coerceAtLeast(1)
                val b = analysisBmp?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { analysisBmp = it }
                textureView.getBitmap(b)
                val (hist, mask) = OverlayView.analyze(b, wantZebra, wantPeak, wantHist, maskBmp)
                if (mask != null) maskBmp = mask
                overlay.histogram = hist
                overlay.mask = mask
                overlay.invalidate()
            }
            main.postDelayed(this, 300)
        }
    }

    private val levelListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val x = e.values[0]; val y = e.values[1]
            val roll = Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat()
            val deg = when (engine.deviceOrientation) {
                90 -> roll - 90f
                270 -> roll + 90f
                180 -> if (roll > 0) roll - 180f else roll + 180f
                else -> roll
            }
            overlay.levelDeg = -deg
            overlay.levelRoll = roll
            overlay.invalidate()
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private fun updateSensors() {
        sensors.unregisterListener(levelListener)
        if (mode == Mode.PAISAGEM && settings.level) {
            sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let {
                sensors.registerListener(levelListener, it, SensorManager.SENSOR_DELAY_UI)
            }
        } else { overlay.levelDeg = null; overlay.invalidate() }
    }

    // ------------------------------------------------------------------ tela vermelha


    // ------------------------------------------------------------------ ajustes e diagnóstico

    private fun showSettings() {
        val items = arrayOf(
            "Grade: ${if (settings.grid) "ligada" else "desligada"}  (atalho: segure o dedo na tela)",
            "Tela limpa  (atalho: toque duas vezes na tela)",
            "Diário do Peregrino", "Céu de hoje (previsão)", "Ícone do app", "Diagnóstico e relatório",
            "Informações da câmera", "Instagram @a.n.d.o_so", "Sobre")
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Mais opções")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> { settings.grid = !settings.grid; overlay.grid = settings.grid; overlay.invalidate(); savePrefs() }
                    1 -> { uiHidden = true; updateChrome(); toast("Toque duas vezes na tela para ver os controles") }
                    2 -> openDiary()
                    3 -> startActivity(Intent(this, CeuActivity::class.java))
                    4 -> chooseIcon()
                    5 -> showDiagnostics()
                    6 -> showCameraInfo()
                    7 -> openInstagram()
                    8 -> showAbout()
                }
            }.show()
    }

    private fun chooseIcon() {
        val icons = IconSwitcher.AppIcon.values()
        val cur = IconSwitcher.current(this).ordinal
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Ícone do app")
            .setSingleChoiceItems(icons.map { it.title }.toTypedArray(), cur) { d, which ->
                IconSwitcher.set(this, icons[which])
                toast("Ícone trocado para ${icons[which].title}. A tela inicial pode levar alguns segundos para atualizar.")
                d.dismiss()
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showCameraInfo() {
        val c = engine.caps ?: return toast("Câmera ainda abrindo")
        val pw = c.jpegSize().width
        val msg = c.summary() + "\n\nLente ativa: ${engine.activeLensInfo()}" +
            "\nNPF (estrelas pontuais): ~${"%.0f".format(c.npfSeconds(pw, engine.currentZoom()))} s" +
            "\n\n🌙 ${MoonPhase.describe()}"
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Câmera ${c.id}").setMessage(msg).setPositiveButton("OK", null).show()
    }

    private fun showAbout() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Ando Só Câmera")
            .setMessage("A câmera do peregrino: fotografa o caminho de dia, o céu à noite e conta a jornada no fim.\n\n" +
                "Feito sob medida para o Motorola Edge 60 Pro.\nFotos e vídeos: DCIM/AndoSo · Giroscópio e relatórios: Download/AndoSo\n\n" +
                "Siga a jornada no Instagram: @a.n.d.o_so\n\nEtapa 2: Diário do Peregrino, vídeo do trajeto em 3D, assinatura e caçador de meteoros.\n\n" +
                "${Tiles.CREDIT_DEM}\n${Tiles.CREDIT_SAT}")
            .setPositiveButton("OK", null)
            .setNeutralButton("Abrir Instagram") { _, _ -> openInstagram() }
            .show()
    }

    private fun openInstagram() {
        val web = Uri.parse("https://instagram.com/a.n.d.o_so")
        val app = Intent(Intent.ACTION_VIEW, Uri.parse("https://instagram.com/_u/a.n.d.o_so")).setPackage("com.instagram.android")
        try { startActivity(app) } catch (_: Exception) {
            try { startActivity(Intent(Intent.ACTION_VIEW, web)) } catch (_: Exception) { toast("instagram.com/a.n.d.o_so") }
        }
    }

    private fun showDiagnostics() {
        val report = Diagnostics.report(this, engine, lenses)
        val tv = TextView(this).apply {
            text = report; textSize = 10f; typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(Ui.dp(this@MainActivity, 12), Ui.dp(this@MainActivity, 8), Ui.dp(this@MainActivity, 12), Ui.dp(this@MainActivity, 8))
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Diagnóstico")
            .setView(scroll)
            .setPositiveButton("Enviar relatório") { _, _ -> shareReport(report) }
            .setNeutralButton("Testes…") { _, _ -> chooseTest() }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun chooseTest() {
        val items = arrayOf("Testar GPS (30 s)", "Testar mapa (download)", "Testar vídeo 3D (25 s)", "Teste de exposição", "Testar lentes", "Teste da trava (exposição longa)")
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Testes")
            .setItems(items) { _, w ->
                when (w) {
                    0 -> runAsyncTest("Teste do GPS", "Procurando satélites… (30 s, de preferência ao ar livre)") { done -> Diagnostics.testGps(this, done) }
                    1 -> runAsyncTest("Teste do mapa", "Baixando um pedaço do relevo e do satélite…") { done ->
                        Thread {
                            val ll = testLocation()
                            done(try { Tiles.selfTest(this, ll.first, ll.second) } catch (e: Exception) { "Erro: ${e.message}" })
                        }.start()
                    }
                    2 -> runAsyncTest("Teste do vídeo 3D", "Gerando um vídeo de 25 s em volta de onde você está…") { done ->
                        Thread {
                            val ll = testLocation()
                            done(try { RouteVideo.selfTest(this, ll.first, ll.second, java.util.concurrent.atomic.AtomicBoolean(false)) { t, _ -> runOnUiThread { jobText.text = t } } }
                                 catch (e: Throwable) { AppLog.e("teste", "vídeo 3D", e); "Erro: ${e.javaClass.simpleName}: ${e.message}" })
                        }.start()
                    }
                    3 -> runExposureTest()
                    4 -> testLenses()
                    5 -> runUnlockTest()
                }
            }.show()
    }

    /** Onde fazer os testes de mapa: a última posição do GPS ou, sem ela, o início do ramal Franca. */
    private fun testLocation(): Pair<Double, Double> {
        Diario.lastLocation?.let { return Pair(it.latitude, it.longitude) }
        try {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                val lm = getSystemService(android.location.LocationManager::class.java)
                val l = listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER)
                    .mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
                if (l != null) return Pair(l.latitude, l.longitude)
            }
        } catch (_: SecurityException) {}
        return Pair(-20.5386, -47.4008)   // Franca/SP
    }

    private fun runAsyncTest(title: String, wait: String, test: ((String) -> Unit) -> Unit) {
        jobImage.setImageDrawable(null)
        jobText.text = wait
        jobBox.visibility = View.VISIBLE
        AppLog.i("teste", "$title: começou")
        test { result ->
            AppLog.i("teste", "$title: " + result.replace('\n', ' '))
            runOnUiThread {
                jobBox.visibility = View.GONE
                AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(title).setMessage(result + "\n\n(O resultado já foi para o relatório.)")
                    .setPositiveButton("OK", null).show()
            }
        }
    }

    private fun shareReport(report: String) {
        val name = "AndoSo_relatorio_${Storage.stamp()}.txt"
        val uri = Storage.saveDocument(this, name, "text/plain", report.toByteArray())
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Relatório Ando Só Câmera")
            putExtra(Intent.EXTRA_TEXT, report.take(60_000))
            if (uri != null) { putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        startActivity(Intent.createChooser(send, "Enviar relatório"))
        AppLog.clearCrashes(this)
        toast("Relatório salvo em Download/AndoSo/$name")
    }

    private fun runUnlockTest() {
        if (kindFor(mode) == SessionKind.VIDEO) { toast("Mude para Auto (foto), Pro ou Astro e rode o teste de novo"); return }
        toast("Teste da trava: ~1,5 min (fotos de 1 s a 32 s), deixe o celular parado")
        Diagnostics.testUnlock(this, engine) { msg ->
            runOnUiThread {
                // a exposição longa pode ter sido ligada/desligada: reaplica a receita já (barra e painel mostram 10" na hora)
                if (mode == Mode.ASTRO) { val keep = panelOpen; buildPanel(); panelOpen = keep; applyPanel(); engine.refresh() }
                AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Teste da trava").setMessage(msg).setPositiveButton("OK", null).show()
            }
        }
    }

    private fun runExposureTest() {
        if (kindFor(mode) == SessionKind.VIDEO) { toast("Mude para Auto (foto), Pro ou Astro e rode o teste de novo"); return }
        toast("Testando a exposição máxima… deixe o celular parado")
        Diagnostics.testLongExposure(engine) { msg ->
            runOnUiThread {
                AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Teste de exposição").setMessage(msg).setPositiveButton("OK", null).show()
            }
        }
    }

    /** Passa por todas as lentes e anota qual câmera física o celular usou em cada uma. */
    private fun testLenses() {
        if (engine.recording || engine.busy || lenses.isEmpty()) return
        val back = currentLens
        val results = StringBuilder()
        toast("Testando ${lenses.size} lentes…")
        lenses.forEachIndexed { i, l ->
            main.postDelayed({ selectLens(l) }, i * 2500L)
            main.postDelayed({
                val line = "Lente ${l.label} (pedido câmera ${l.cameraId}, zoom ${l.zoomRatio}): ${engine.activeLensInfo()}"
                results.append(line).append('\n')
                AppLog.i("teste", line)
            }, i * 2500L + 2000L)
        }
        main.postDelayed({
            back?.let { selectLens(it) }
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Teste das lentes").setMessage(results.toString() + "\n(Já foi para o registro do relatório.)")
                .setPositiveButton("OK", null).show()
        }, lenses.size * 2500L + 500L)
    }

    // ------------------------------------------------------------------ preferências

    private fun loadPrefs() {
        val p = getSharedPreferences("ando", Context.MODE_PRIVATE)
        for ((k, v) in p.all) if (k.startsWith("cal_") && v is Float) settings.infinityCal[k.removePrefix("cal_")] = v
        settings.grid = p.getBoolean("grid", true)
        settings.skyPlace = SkyPlace.values().firstOrNull { it.name == p.getString("sky_place", null) } ?: SkyPlace.CIDADE
        settings.astroIso = p.getInt("astroIso", settings.astroIso)
        settings.astroExposureNs = p.getLong("astroExp", settings.astroExposureNs)
        settings.astroFrames = p.getInt("astroFrames", settings.astroFrames)
        settings.walkGyroflow = p.getBoolean("gyroflow", false)
        mode = Mode.values().getOrNull(p.getInt("mode", 0)) ?: Mode.AUTO
    }

    private fun savePrefs() {
        val e = prefs.edit()
        for ((k, v) in settings.infinityCal) e.putFloat("cal_$k", v)
        e.putBoolean("grid", settings.grid)
        e.putInt("astroIso", settings.astroIso)
        e.putLong("astroExp", settings.astroExposureNs)
        e.putInt("astroFrames", settings.astroFrames)
        e.putBoolean("gyroflow", settings.walkGyroflow)
        e.putInt("mode", mode.ordinal)
        e.apply()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun openDiary() {
        if (engine.recording || engine.busy) { toast("Termine a gravação ou a captura antes"); return }
        startActivity(Intent(this, DiarioActivity::class.java))
    }

    private var stampShot = false
}

/** ScrollView com altura máxima (o painel do modo não cobre o visor inteiro). */
class MaxHeightScrollView(ctx: Context) : ScrollView(ctx) {
    var maxHeight = Int.MAX_VALUE
        set(v) { field = v; requestLayout() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val hs = if (maxHeight < Int.MAX_VALUE) View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST) else heightMeasureSpec
        super.onMeasure(widthMeasureSpec, hs)
    }
}

/** Botão do obturador: branco (foto), vermelho (vídeo), quadrado (gravando/parar). */
class ShutterView(ctx: Context) : View(ctx) {
    enum class State { PHOTO, VIDEO, RECORDING, BUSY }

    var state = State.PHOTO
        set(v) { field = v; invalidate() }
    private var flashUntil = 0L
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 8f; color = Color.WHITE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    fun flash() { flashUntil = SystemClock.uptimeMillis() + 150; invalidate(); postDelayed({ invalidate() }, 160) }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val r = min(width, height) / 2f - 6f
        c.drawCircle(cx, cy, r, ring)
        val flashing = SystemClock.uptimeMillis() < flashUntil
        when (state) {
            State.PHOTO -> { fill.color = if (flashing) Color.LTGRAY else Color.WHITE; c.drawCircle(cx, cy, r - 12f, fill) }
            State.VIDEO -> { fill.color = Color.rgb(230, 40, 40); c.drawCircle(cx, cy, r - 12f, fill) }
            State.RECORDING -> {
                fill.color = Color.rgb(230, 40, 40)
                val s = r * 0.45f
                c.drawRoundRect(RectF(cx - s, cy - s, cx + s, cy + s), 10f, 10f, fill)
            }
            State.BUSY -> {
                fill.color = Ui.ACCENT
                val s = r * 0.42f
                c.drawRoundRect(RectF(cx - s, cy - s, cx + s, cy + s), 8f, 8f, fill)
            }
        }
    }
}
