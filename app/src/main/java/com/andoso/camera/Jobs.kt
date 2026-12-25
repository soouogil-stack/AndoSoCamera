package com.andoso.camera

import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.DngCreator
import android.media.ExifInterface
import android.net.Uri
import java.io.File
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.max

/** O que a interface mostra durante um trabalho longo. */
interface JobUi {
    fun progress(text: String)
    fun preview(bmp: Bitmap?)
    fun done(uri: Uri?, message: String)
}

/** Trabalhos de várias fotos: céu, rastro, céu em vídeo, dark frames, Lua e HDR. */
class Jobs(private val ctx: Context, private val engine: CameraEngine) {
    private val s get() = engine.settings

    private fun guard(ui: JobUi, block: () -> Unit) {
        try { block() } catch (e: OutOfMemoryError) {
            AppLog.e("job", "memória insuficiente", null)
            ui.done(null, "Memória insuficiente. Ative \"meia resolução\" no Astro e tente de novo.")
        } catch (e: Exception) {
            AppLog.e("job", "falha no processamento", e)
            ui.done(null, "Erro no processamento: ${e.message}")
        }
    }

    private fun decodedSize(sample: Int): Pair<Int, Int> {
        val j = engine.caps?.jpegSize() ?: return Pair(0, 0)
        return Pair(j.width / sample, j.height / sample)
    }

    // ------------------------------------------------------------------ ASTRO

    fun astro(ui: JobUi) {
        val sub = s.astroSub
        val n = if (sub == AstroSub.CEU) s.astroFrames.coerceAtMost(AstroStacker.MAX_FRAMES) else s.astroFrames
        val gap = (s.astroGapSec * 1000).toLong()
        val sample = if (s.astroHalfRes) 2 else 1
        val dir = Storage.sessionDir(ctx, "astro")
        val name = "ANDOSO_ASTRO_${Storage.stamp()}"
        val (dw, dh) = decodedSize(sample)
        val dark = DarkFrame.load(File(Storage.darkDir(ctx), DarkFrame.key(s.astroExposureNs, s.astroIso, dw, dh)))
        val withRaw = engine.hasRawStream() && s.astroSaveDng
        AppLog.i("astro", "início: ${sub.title} · $n × ${Fmt.shutter(s.astroExposureNs)} · ISO ${s.astroIso} · " +
            "intervalo ${s.astroGapSec}s · dark ${if (dark != null) "sim" else "não"} · lente ${engine.lensKey()}")
        var exif = ExifInterface.ORIENTATION_NORMAL
        var stacker: AstroStacker? = null
        var trail: TrailStacker? = null
        val t0 = System.currentTimeMillis()
        val pending = AtomicInteger(0)

        engine.captureSequence(
            count = n, gapMs = gap,
            makeRequest = { engine.stillRequest(withRaw = withRaw) },
            onFrame = { idx, bytes ->
                ui.progress("Foto ${idx + 1} de $n…")
                pending.incrementAndGet()
                engine.proc.execute {
                    try { guard(ui) {
                        File(dir, "f%04d.jpg".format(Locale.US, idx)).writeBytes(bytes)
                        if (idx == 0) {
                            exif = Storage.exifOrientationOf(bytes)
                            when (sub) {
                                AstroSub.CEU -> stacker = AstroStacker(exif, s.horizonForStack, dark, sample)
                                AstroSub.RASTRO -> trail = TrailStacker(dark, sample)
                                AstroSub.TIMELAPSE, AstroSub.METEOROS -> {}
                            }
                        }
                        when (sub) {
                            AstroSub.CEU -> stacker?.let { st ->
                                st.add(bytes)
                                ui.preview(st.preview())
                                ui.progress("Empilhadas ${st.added} · rejeitadas ${st.rejected} · ${st.lastInfo}")
                            }
                            AstroSub.RASTRO -> trail?.let { tr ->
                                tr.add(bytes)
                                if (idx % 3 == 0) ui.preview(tr.preview())
                                ui.progress("Rastro: ${tr.added} fotos (${Fmt.seconds((System.currentTimeMillis() - t0) / 1000)})")
                            }
                            AstroSub.TIMELAPSE, AstroSub.METEOROS -> {
                                if (idx % 5 == 0) ImageOps.decode(bytes, 8)?.let { ui.preview(Finishing.thumb(it)) }
                                ui.progress("Céu em vídeo: quadro ${idx + 1} de $n")
                            }
                        }
                    } } finally { pending.decrementAndGet() }
                }
            },
            waitWhile = { pending.get() >= 2 },
            onFinish = { completed, cancelled ->
                engine.proc.execute {
                    guard(ui) {
                        if (completed == 0) { ui.done(null, "Nenhuma foto feita."); return@guard }
                        val suffix = if (cancelled) " (interrompido em $completed)" else ""
                        when (sub) {
                            AstroSub.CEU -> {
                                ui.progress("Finalizando: removendo poluição luminosa e realçando…")
                                val st = stacker ?: return@guard ui.done(null, "Nada para empilhar")
                                val bmp = st.result(s.astroLightPollution, s.astroStretch)
                                    ?: return@guard ui.done(null, "Falha ao montar a imagem")
                                val uri = Storage.saveBitmap(ctx, bmp, name, exif)
                                ui.preview(Finishing.thumb(bmp)); bmp.recycle()
                                AppLog.i("astro", "céu pronto: ${st.added} empilhadas, ${st.rejected} rejeitadas, ${(System.currentTimeMillis() - t0) / 1000}s")
                                ui.done(uri, "Céu salvo: ${st.added} fotos empilhadas$suffix")
                            }
                            AstroSub.RASTRO -> {
                                val tr = trail ?: return@guard ui.done(null, "Nada para juntar")
                                val bmp = tr.result() ?: return@guard ui.done(null, "Falha no rastro")
                                val uri = Storage.saveBitmap(ctx, bmp, name + "_RASTRO", exif)
                                ui.preview(Finishing.thumb(bmp)); bmp.recycle()
                                ui.done(uri, "Rastro de estrelas salvo ($completed fotos)$suffix")
                            }
                            AstroSub.TIMELAPSE, AstroSub.METEOROS -> {
                                val files = dir.listFiles { f -> f.name.endsWith(".jpg") }?.sortedBy { it.name } ?: emptyList()
                                val uri = FrameVideoEncoder.encode(ctx, files, name + "_CEU", 30, s.astroTrailTail) { i, tot ->
                                    ui.progress("Montando o vídeo: $i/$tot")
                                }
                                ui.done(uri, if (uri != null) "Céu em vídeo salvo (${files.size} quadros)$suffix" else "Falha ao montar o vídeo")
                            }
                        }
                    }
                }
            },
            rawEach = if (withRaw) { idx: Int, img: android.media.Image, res: android.hardware.camera2.TotalCaptureResult ->
                try {
                    val dng = DngCreator(engine.caps!!.ch, res)
                    dng.setOrientation(exif)
                    Storage.saveDng(ctx, "${name}_f%04d".format(Locale.US, idx)) { out -> dng.writeImage(out, img) }
                    dng.close()
                } catch (e: Exception) { AppLog.e("astro", "DNG", e) }
            } else null
        )
    }

    /**
     * Astro rápido: o sensor fica ligado direto (quadros de 1/3 s, sem pausa entre eles).
     * A cada ~3 s de quadros, soma tudo numa sub-pilha e manda para o alinhamento das estrelas.
     * Na mesma noite capta quase o dobro de luz do modo foto a foto.
     */
    fun astroFast(ui: JobUi) {
        val c = engine.caps ?: return ui.done(null, "Câmera não está pronta")
        val sub = if (s.astroSub == AstroSub.RASTRO) AstroSub.RASTRO else AstroSub.CEU
        val n = s.astroFrames
        // no Céu a meia resolução não vale (o RAW usa o sensor inteiro); fica só no Rastro
        val sample = if (s.astroHalfRes && sub == AstroSub.RASTRO) 2 else 1
        val expS = minOf(s.astroExposureNs, c.maxExposureNs) / 1e9
        val perSub = maxOf(1, ceil(3.0 / expS).toInt())
        val exif = CameraEngine.exifFromDegrees(engine.jpegOrientation())
        val ys = c.yuvMaxSize()
        val dark = DarkFrame.load(File(Storage.darkDir(ctx), DarkFrame.key(s.astroExposureNs, s.astroIso, ys.width / sample, ys.height / sample)))
        val name = "ANDOSO_ASTRO_${Storage.stamp()}"
        val t0 = System.currentTimeMillis()
        val pool = ArrayBlockingQueue<YuvAccumulator>(2).apply { offer(YuvAccumulator(sample)); offer(YuvAccumulator(sample)) }
        val current = AtomicReference<YuvAccumulator?>(null)
        val pending = AtomicInteger(0)
        val frames = AtomicInteger(0)
        val dropped = AtomicInteger(0)
        val subs = AtomicInteger(0)
        var stacker: AstroStacker? = null
        var trail: TrailStacker? = null
        // RAW: só no Céu (o rastro não ganha com isso); se a câmera recusar, os quadros chegam em YUV
        val wantRaw = sub == AstroSub.CEU && c.raw && c.rawSize() != null
        val rawPool = ArrayBlockingQueue<RawSub>(2)
        val rawCurrent = AtomicReference<RawSub?>(null)
        var rawStacker: RawStacker? = null
        var rawChan: IntArray? = null
        // diagnóstico: cada quadro RAW vira DNG numa fila à parte (cópia rápida aqui, gravação em outra thread)
        val dngExec = if (wantRaw && s.ceuSaveFrames) java.util.concurrent.Executors.newSingleThreadExecutor() else null
        val dngPending = AtomicInteger(0)
        val dngSaved = AtomicInteger(0)
        val dngSkipped = AtomicInteger(0)
        fun saveFrameDng(img: android.media.Image, idx: Int) {
            val ex = dngExec ?: return
            val res = engine.lastResult
            if (res == null || dngPending.get() >= 2) { dngSkipped.incrementAndGet(); return }
            try {
                val iw = img.width; val ih = img.height
                val pl = img.planes[0]; val rs = pl.rowStride
                val src = pl.buffer.duplicate()
                val buf = java.nio.ByteBuffer.allocateDirect(iw * ih * 2)
                for (y in 0 until ih) {
                    src.limit(minOf(src.capacity(), y * rs + iw * 2)); src.position(y * rs)
                    buf.put(src)
                }
                buf.rewind()
                dngPending.incrementAndGet()
                ex.execute {
                    try {
                        DngCreator(c.ch, res).use { d ->
                            d.setOrientation(exif)
                            Storage.saveDng(ctx, "${name}_q%02d".format(Locale.US, idx)) { out -> d.writeByteBuffer(out, android.util.Size(iw, ih), buf, 0) }
                        }
                        dngSaved.incrementAndGet()
                    } catch (e: Exception) { AppLog.e("astro", "DNG do quadro $idx", e) } finally { dngPending.decrementAndGet() }
                }
            } catch (e: Exception) { dngSkipped.incrementAndGet(); AppLog.e("astro", "cópia do quadro $idx", e) }
        }
        // vigia: se a câmera parar de mandar quadros (exposição longa recusada), encerra e volta para 1/3 s
        val longFrames = s.astroExposureNs > c.advertisedMaxNs
        val lastFrameAt = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val stalled = java.util.concurrent.atomic.AtomicBoolean(false)
        if (longFrames) Thread {
            val limit = (expS * 2.5 * 1000).toLong() + 20_000
            while (!finished.get()) {
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                if (!finished.get() && System.currentTimeMillis() - lastFrameAt.get() > limit) {
                    stalled.set(true)
                    AppLog.i("astro", "a câmera parou de mandar quadros de ${Fmt.shutter(s.astroExposureNs)} (${limit / 1000} s sem nada)")
                    engine.abortStream()
                    break
                }
            }
        }.start()
        AppLog.i("astro", "rápido${if (wantRaw) " RAW" else ""}: ${sub.title} · $n quadros de ${Fmt.shutter(s.astroExposureNs)} · ISO ${s.astroIso} · " +
            "$perSub quadros por sub-pilha · ${ys.width}x${ys.height}/$sample · dark ${if (dark != null) "sim" else "não"}")

        fun submit(a: YuvAccumulator) {
            pending.incrementAndGet()
            subs.incrementAndGet()
            engine.proc.execute {
                try {
                    guard(ui) {
                        val (px, w, h) = a.toRgb()
                        when (sub) {
                            AstroSub.RASTRO -> {
                                val tr = trail ?: TrailStacker(dark?.takeIf { it.w == w && it.h == h }, 1).also { trail = it }
                                tr.addPixels(px, w, h)
                                if (tr.added % 2 == 1) ui.preview(tr.preview())
                            }
                            else -> {
                                val st = stacker ?: AstroStacker(exif, s.horizonForStack, dark?.takeIf { it.w == w && it.h == h }, 1).also { stacker = it }
                                st.addPixels(px, w, h)
                                ui.preview(st.preview())
                                ui.progress("Quadros ${frames.get()}/$n · sub-pilhas ${st.added} (${st.rejected} rejeitadas) · ${st.lastInfo}")
                            }
                        }
                    }
                } finally {
                    a.reset(); pool.offer(a); pending.decrementAndGet()
                }
            }
        }

        fun submitRaw(a: RawSub) {
            pending.incrementAndGet()
            subs.incrementAndGet()
            engine.proc.execute {
                try {
                    guard(ui) {
                        val st = rawStacker ?: RawStacker(c.ch, engine.lastResult, exif, s.horizonForStack).also { rawStacker = it }
                        st.add(a)
                        ui.preview(st.preview())
                        ui.progress("RAW · quadros ${frames.get()}/$n · sub-pilhas ${st.added} (${st.rejected} rejeitadas) · ${st.lastInfo}")
                    }
                } finally {
                    a.reset(); rawPool.offer(a); pending.decrementAndGet()
                }
            }
        }

        engine.startStream(
            raw = wantRaw,
            frames = n,
            onImage = { img ->
                val nowMs = System.currentTimeMillis()
                val gap = nowMs - lastFrameAt.getAndSet(nowMs)
                // quadros longos: anota o intervalo real (o celular pode tirar uma "foto escura" depois de cada um)
                if (longFrames && frames.get() in 1..4) AppLog.i("astro", "quadro ${frames.get() + 1} chegou ${"%.1f".format(Locale.US, gap / 1000.0)} s depois do anterior " +
                    "(exposição ${Fmt.shutter(s.astroExposureNs)}${if (gap > s.astroExposureNs / 1_000_000 * 1.5) " → o celular está fazendo foto escura entre os quadros" else " → sem tempo morto"})")
                if (img.format == android.graphics.ImageFormat.RAW_SENSOR) {
                    if (rawChan == null) {
                        rawChan = RawStacker(c.ch, null, exif, s.horizonForStack).chanAt
                        rawPool.offer(RawSub(img.width / 2, img.height / 2)); rawPool.offer(RawSub(img.width / 2, img.height / 2))
                    }
                    var r = rawCurrent.get()
                    if (r == null) {
                        r = rawPool.poll()
                        if (r == null) { dropped.incrementAndGet(); return@startStream }
                        rawCurrent.set(r)
                    }
                    saveFrameDng(img, frames.get() + 1)
                    r.add(img, rawChan!!)
                    val f = frames.incrementAndGet()
                    if (r.count >= perSub) { rawCurrent.set(null); submitRaw(r) }
                    if (f % 3 == 0 || expS >= 2) ui.progress("RAW · quadros $f/$n · ${Fmt.seconds((System.currentTimeMillis() - t0) / 1000)} · sub-pilhas ${subs.get()}" +
                        (if (dropped.get() > 0) " · ${dropped.get()} descartados" else ""))
                    return@startStream
                }
                var a = current.get()
                if (a == null) {
                    a = pool.poll()
                    if (a == null) { dropped.incrementAndGet(); return@startStream }
                    current.set(a)
                }
                a.add(img)
                val f = frames.incrementAndGet()
                if (a.count >= perSub) { current.set(null); submit(a) }
                if (f % 3 == 0 || expS >= 2) ui.progress("Quadros $f/$n · ${Fmt.seconds((System.currentTimeMillis() - t0) / 1000)} · sub-pilhas ${subs.get()}" +
                    (if (dropped.get() > 0) " · ${dropped.get()} descartados (processamento atrasado)" else ""))
            },
            onFinish = { count, cancelled ->
                finished.set(true)
                dngExec?.let { ex ->
                    ex.execute { AppLog.i("astro", "quadros guardados em DNG: ${dngSaved.get()}" + (if (dngSkipped.get() > 0) " · ${dngSkipped.get()} pulados (gravação atrasada)" else "") + " · DCIM/AndoSo, ${name}_qNN.dng") }
                    ex.shutdown()
                }
                // o app perdeu a câmera no meio (saiu da tela, print, outro app): não é recusa da exposição longa
                val lost = engine.cameraLostAt >= t0
                if (lost && count < 3) {
                    AppLog.i("astro", "captura interrompida: o app perdeu a câmera depois de $count quadros")
                    engine.proc.execute {
                        ui.done(null, "Captura interrompida: o app perdeu a câmera (saiu da tela, print ou outro app). " +
                            "A exposição longa continua ligada: toque no botão de novo e fique no app até a foto ser salva.")
                    }
                    current.getAndSet(null)?.let { it.reset(); pool.offer(it) }
                    rawCurrent.getAndSet(null)?.let { it.reset(); rawPool.offer(it) }
                    return@startStream
                }
                // só desliga a exposição longa se NENHUM quadro longo chegou e a câmera não foi tirada do app
                if (stalled.get() && !lost && count == 0) {
                    LongExp.set(ctx, false)
                    run {
                        engine.proc.execute {
                            ui.done(null, "A câmera não aceitou quadros longos em sequência. Voltei o Astro para quadros de 1/3 s: " +
                                "toque no botão de novo. (Para tentar de novo os longos: Diagnóstico → Testes → Teste da trava.)")
                        }
                        current.getAndSet(null)?.let { it.reset(); pool.offer(it) }
                        rawCurrent.getAndSet(null)?.let { it.reset(); rawPool.offer(it) }
                        return@startStream
                    }
                }
                current.getAndSet(null)?.let { a -> if (a.count >= maxOf(2, perSub / 2)) submit(a) else { a.reset(); pool.offer(a) } }
                rawCurrent.getAndSet(null)?.let { r -> if (r.count >= maxOf(2, perSub / 2)) submitRaw(r) else { r.reset(); rawPool.offer(r) } }
                engine.proc.execute {
                    guard(ui) {
                        if (count == 0) { ui.done(null, "Nenhum quadro captado."); return@guard }
                        val suffix = if (cancelled) " (interrompido)" else ""
                        AppLog.i("astro", "rápido terminou: $count quadros · ${subs.get()} sub-pilhas · ${dropped.get()} descartados · ${(System.currentTimeMillis() - t0) / 1000}s")
                        when (sub) {
                            AstroSub.RASTRO -> {
                                val tr = trail ?: return@guard ui.done(null, "Nada para juntar")
                                val bmp = tr.result() ?: return@guard ui.done(null, "Falha no rastro")
                                val uri = Storage.saveBitmap(ctx, bmp, name + "_RASTRO", exif)
                                ui.preview(Finishing.thumb(bmp)); bmp.recycle()
                                ui.done(uri, "Rastro salvo: $count quadros$suffix")
                            }
                            else -> {
                                ui.progress("Finalizando: removendo poluição luminosa e realçando…")
                                // (as sub-pilhas entram na mesma fila antes deste passo, então já estão somadas)
                                rawStacker?.let { rst ->
                                    val bmp = rst.result(s.astroLightPollution, s.astroStretch)
                                        ?: return@guard ui.done(null, "Falha ao montar a imagem RAW")
                                    val uri = Storage.saveBitmap(ctx, bmp, name, exif)
                                    ui.preview(Finishing.thumb(bmp)); bmp.recycle()
                                    val total = "%.0f".format(Locale.US, count * expS)
                                    AppLog.i("astro", "RAW pronto: ${rst.added} sub-pilhas, ${rst.rejected} rejeitadas, ${rst.cloudySubs} sem estrelas (nuvem)")
                                    val cloud = if (rst.mostlyCloudy) "\nCéu nublado: mais da metade da captura ficou sem estrelas; esta foto não representa uma noite limpa." else ""
                                    return@guard ui.done(uri, "Céu salvo (RAW): $count quadros (${total}s de luz) em ${rst.added} sub-pilhas$suffix$cloud")
                                }
                                val st = stacker ?: return@guard ui.done(null, "Nada para empilhar")
                                val bmp = st.result(s.astroLightPollution, s.astroStretch)
                                    ?: return@guard ui.done(null, "Falha ao montar a imagem")
                                val uri = Storage.saveBitmap(ctx, bmp, name, exif)
                                ui.preview(Finishing.thumb(bmp)); bmp.recycle()
                                val total = "%.0f".format(Locale.US, count * expS)
                                ui.done(uri, "Céu salvo: $count quadros (${total}s de luz) em ${st.added} sub-pilhas$suffix")
                            }
                        }
                    }
                }
            }
        )
    }

    /** Dark frames: cubra a lente; usa a mesma exposição e ISO do Astro. */
    fun darks(ui: JobUi, count: Int = 10) {
        val sample = if (s.astroHalfRes) 2 else 1
        val builder = DarkFrame.Builder()
        AppLog.i("dark", "gravando $count darks · ${Fmt.shutter(s.astroExposureNs)} · ISO ${s.astroIso}")
        engine.captureSequence(
            count = count, gapMs = 0,
            makeRequest = { engine.stillRequest() },
            onFrame = { idx, bytes ->
                ui.progress("Dark frame ${idx + 1} de $count (mantenha a lente tampada)")
                engine.proc.execute { guard(ui) { builder.add(bytes, sample) } }
            },
            onFinish = { completed, _ ->
                engine.proc.execute {
                    guard(ui) {
                        val d = builder.build()
                        if (d == null || completed == 0) { ui.done(null, "Dark frames não gravados"); return@guard }
                        d.save(File(Storage.darkDir(ctx), DarkFrame.key(s.astroExposureNs, s.astroIso, d.w, d.h)))
                        ui.done(null, "Dark frames prontos ($completed). Pode destampar a lente.")
                    }
                }
            }
        )
    }

    // ------------------------------------------------------------------ LUA

    /**
     * Lua: o "infinito" de fábrica da lente não é exato. Antes das fotos, testa várias posições de foco
     * perto do infinito (2 fotos em cada) e fica com a que deixa a borda e as crateras mais nítidas.
     */
    fun moon(ui: JobUi) {
        val c = engine.caps
        if (c == null || !c.hasAf) { moonShoot(ui); return }
        val base = engine.infinityFocus()
        val steps = listOf(0f, 0.05f, 0.1f, 0.15f, 0.2f, 0.3f, 0.4f, 0.5f, 0.7f, 1.0f)
        val pos = (steps + base).map { it.coerceIn(0f, c.minFocusDiopters) }.distinct().sorted()
        val per = 2
        val dir = Storage.sessionDir(ctx, "lua_foco")
        val sweep = LuckyMoon()
        val score = DoubleArray(pos.size)
        AppLog.i("lua", "procurando o foco: ${pos.size} posições de ${"%.2f".format(Locale.US, pos.first())} a ${"%.2f".format(Locale.US, pos.last())}")
        ui.progress("Lua: ajustando o foco…")
        engine.captureSequence(
            count = pos.size * per, gapMs = 120,
            makeRequest = { i -> engine.moonFocus = pos[i / per]; engine.stillRequest() },
            onFrame = { idx, bytes ->
                engine.proc.execute {
                    guard(ui) {
                        val f = File(dir, "f%03d.jpg".format(Locale.US, idx))
                        f.writeBytes(bytes)
                        val fr = sweep.analyze(f)
                        if (fr != null) score[idx / per] = max(score[idx / per], fr.score)
                        f.delete()
                        ui.progress("Lua: ajustando o foco ${idx / per + 1}/${pos.size}")
                    }
                }
            },
            onFinish = { _, cancelled ->
                engine.proc.execute {
                    dir.deleteRecursively()
                    if (cancelled) { engine.moonFocus = null; ui.done(null, "Lua cancelada"); return@execute }
                    val bi = score.indices.maxByOrNull { score[it] } ?: -1
                    if (bi < 0 || score[bi] <= 0.0) {
                        engine.moonFocus = null
                        AppLog.i("lua", "foco: Lua não encontrada na varredura, uso o infinito de fábrica")
                    } else {
                        engine.moonFocus = pos[bi]
                        AppLog.i("lua", "foco escolhido: ${"%.2f".format(Locale.US, pos[bi])} (nitidez " +
                            pos.indices.joinToString(" ") { "%.2f=%.0f".format(Locale.US, pos[it], score[it]) } + ")")
                    }
                    moonShoot(ui)
                }
            }
        )
    }

    private fun moonShoot(ui: JobUi) {
        val n = s.moonFrames
        val dir = Storage.sessionDir(ctx, "lua")
        val name = "ANDOSO_LUA_${Storage.stamp()}"
        val lucky = LuckyMoon()
        var exif = ExifInterface.ORIENTATION_NORMAL
        AppLog.i("lua", "início: $n fotos · ${Fmt.shutter(s.moonExposureNs)} · ISO ${s.moonIso} · zoom ${s.moonZoom}x")
        engine.captureSequence(
            count = n, gapMs = 0,
            makeRequest = { engine.stillRequest() },
            onFrame = { idx, bytes ->
                engine.proc.execute {
                    guard(ui) {
                        if (idx == 0) exif = Storage.exifOrientationOf(bytes)
                        val f = File(dir, "l%03d.jpg".format(Locale.US, idx))
                        f.writeBytes(bytes)
                        val fr = lucky.analyze(f)
                        ui.progress("Lua: foto ${idx + 1}/$n · " + (fr?.let { "nitidez ${"%.0f".format(it.score)}" } ?: "Lua não encontrada no quadro"))
                    }
                }
            },
            onFinish = { completed, _ ->
                engine.moonFocus = null
                engine.proc.execute {
                    guard(ui) {
                        if (lucky.frames.isEmpty()) {
                            ui.done(null, "Não achei a Lua nas fotos. Centralize e diminua o brilho (ISO/obturador).")
                            return@guard
                        }
                        // salva também a melhor foto inteira
                        val best = lucky.frames.maxByOrNull { it.score }!!
                        Storage.saveJpeg(ctx, best.file.readBytes(), name + "_MELHOR")
                        val bmp = lucky.stack(s.moonKeepPct, s.moonZoom) { ui.progress(it) }
                            ?: return@guard ui.done(null, "Falha ao juntar a Lua")
                        val uri = Storage.saveBitmap(ctx, bmp, name, exif)
                        ui.preview(Finishing.thumb(bmp)); bmp.recycle()
                        dir.deleteRecursively()
                        ui.done(uri, "Lua salva: melhores ${s.moonKeepPct}% de $completed fotos")
                    }
                }
            }
        )
    }

    // ------------------------------------------------------------------ HDR

    fun hdr(ui: JobUi) {
        val c = engine.caps ?: return
        val (e, iso) = engine.meteredExposure()
        val mult = doubleArrayOf(0.25, 1.0, 4.0)
        val shots = arrayOfNulls<ByteArray>(3)
        val name = "ANDOSO_HDR_${Storage.stamp()}"
        AppLog.i("hdr", "base ${Fmt.shutter(e)} ISO $iso")
        engine.captureSequence(
            count = 3, gapMs = 0,
            makeRequest = { i ->
                var ee = (e * mult[i]).toLong()
                var ii = iso
                if (ee > c.maxExposureNs) {
                    ii = (iso * ee.toDouble() / c.maxExposureNs).toInt().coerceAtMost(c.maxIso)
                    ee = c.maxExposureNs
                }
                ee = max(ee, c.minExposureNs)
                engine.stillRequest(ee, ii)
            },
            onFrame = { i, bytes ->
                shots[i] = bytes
                ui.progress("HDR: foto ${i + 1} de 3")
            },
            onFinish = { completed, _ ->
                engine.proc.execute {
                    guard(ui) {
                        val list = shots.filterNotNull()
                        if (list.size < 3 || completed < 3) {
                            list.getOrNull(1)?.let { Storage.saveJpeg(ctx, it, name) }
                            ui.done(null, "HDR incompleto; salvei a foto normal.")
                            return@guard
                        }
                        ui.progress("Juntando as 3 exposições…")
                        val exif = Storage.exifOrientationOf(list[1])
                        val bmp = HdrFusion.fuse(list) ?: return@guard ui.done(null, "Falha no HDR")
                        val uri = Storage.saveBitmap(ctx, bmp, name, exif)
                        bmp.recycle()
                        ui.done(uri, "Paisagem HDR salva")
                    }
                }
            }
        )
    }
}
