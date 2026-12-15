package com.andoso.camera

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Codificador H.264 com superfície de entrada (o OpenGL ou o Canvas desenham nela) gravando num MP4 temporário.
 * O tempo de cada quadro é fixo (1/fps), não importa quanto demorou para desenhar.
 */
class VideoEncoder(val width: Int, val height: Int, bitrate: Int, private val fps: Int, out: File) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val surface: Surface
    private val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var track = -1
    private var started = false
    private var written = 0L
    private val info = MediaCodec.BufferInfo()

    init {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            codec.release(); muxer.release(); throw e
        }
        surface = codec.createInputSurface()
        codec.start()
    }

    /** Tira do codificador o que já ficou pronto. Com [end] = true, espera até o fim. */
    fun drain(end: Boolean) {
        if (end) codec.signalEndOfInputStream()
        while (true) {
            val i = codec.dequeueOutputBuffer(info, if (end) 10_000 else 0)
            when {
                i == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end) return
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer.addTrack(codec.outputFormat); muxer.start(); started = true
                }
                i >= 0 -> {
                    val buf = codec.getOutputBuffer(i)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && started && buf != null) {
                        info.presentationTimeUs = written * 1_000_000L / fps
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        muxer.writeSampleData(track, buf, info)
                        written++
                    }
                    codec.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    fun finish(): Long {
        try { drain(true) } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            try { if (started) muxer.stop() } catch (_: Exception) {}
            muxer.release()
            surface.release()
        }
        return written
    }

    fun abort() {
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        try { if (started) muxer.stop() } catch (_: Exception) {}
        try { muxer.release() } catch (_: Exception) {}
        try { surface.release() } catch (_: Exception) {}
    }
}

/** Junta o vídeo temporário com a música (opcional) e salva em DCIM/AndoSo/Trajetos. */
object FinalMux {
    private class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int)

    fun save(ctx: Context, video: File, music: Uri?, name: String): Uri? {
        val ex = MediaExtractor()
        ex.setDataSource(video.path)
        var vTrack = -1
        for (i in 0 until ex.trackCount) if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) { vTrack = i; break }
        if (vTrack < 0) { ex.release(); return null }
        val vFormat = ex.getTrackFormat(vTrack)
        val durUs = if (vFormat.containsKey(MediaFormat.KEY_DURATION)) vFormat.getLong(MediaFormat.KEY_DURATION) else 0L
        ex.selectTrack(vTrack)

        val audio = if (music != null) try { encodeMusic(ctx, music, durUs) } catch (e: Exception) {
            AppLog.e("video", "música não entrou", e); null
        } else null

        val pv = Storage.createVideo(ctx, name, "Trajetos") ?: run { ex.release(); return null }
        var ok = false
        val mux = MediaMuxer(pv.pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val vt = mux.addTrack(vFormat)
            val at = audio?.let { mux.addTrack(it.first) } ?: -1
            mux.start()
            val buf = ByteBuffer.allocate(4 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var ai = 0
            val samples = audio?.second ?: emptyList()
            while (true) {
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                val pts = ex.sampleTime
                // áudio que vem antes deste quadro
                while (at >= 0 && ai < samples.size && samples[ai].ptsUs <= pts) {
                    val s = samples[ai++]
                    info.set(0, s.data.size, s.ptsUs, s.flags)
                    mux.writeSampleData(at, ByteBuffer.wrap(s.data), info)
                }
                info.set(0, size, pts, if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                mux.writeSampleData(vt, buf, info)
                ex.advance()
            }
            while (at >= 0 && ai < samples.size) {
                val s = samples[ai++]
                info.set(0, s.data.size, s.ptsUs, s.flags)
                mux.writeSampleData(at, ByteBuffer.wrap(s.data), info)
            }
            mux.stop()
            ok = true
        } catch (e: Exception) {
            AppLog.e("video", "falha ao juntar o vídeo final", e)
        } finally {
            try { mux.release() } catch (_: Exception) {}
            ex.release()
            Storage.finishVideo(ctx, pv, ok, hooks = false)
        }
        return if (ok) pv.uri else null
    }

    /**
     * Decodifica a música e codifica de novo em AAC, cortada no tamanho do vídeo,
     * com entrada suave (0,5 s) e saída suave (2,5 s).
     */
    private fun encodeMusic(ctx: Context, uri: Uri, durUs: Long): Pair<MediaFormat, List<Sample>>? {
        val ex = MediaExtractor()
        ex.setDataSource(ctx, uri, null)
        var at = -1
        for (i in 0 until ex.trackCount) if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { at = i; break }
        if (at < 0) { ex.release(); AppLog.i("video", "arquivo de música sem áudio"); return null }
        val inFmt = ex.getTrackFormat(at)
        ex.selectTrack(at)
        val dec = MediaCodec.createDecoderByType(inFmt.getString(MediaFormat.KEY_MIME)!!)
        dec.configure(inFmt, null, null, 0)
        dec.start()
        var enc: MediaCodec? = null
        var sr = 44100; var ch = 2
        var encFormat: MediaFormat? = null
        val out = ArrayList<Sample>()
        val info = MediaCodec.BufferInfo()
        val eInfo = MediaCodec.BufferInfo()
        var inDone = false; var decDone = false
        var framesWritten = 0L   // quadros de áudio (amostras por canal) enviados ao codificador
        val fadeIn = 500_000L; val fadeOut = 2_500_000L

        fun drainEnc(wait: Boolean): Boolean {
            val e = enc ?: return false
            while (true) {
                val i = e.dequeueOutputBuffer(eInfo, if (wait) 10_000 else 0)
                when {
                    i == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                    i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> encFormat = e.outputFormat
                    i >= 0 -> {
                        val b = e.getOutputBuffer(i)
                        if (eInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && eInfo.size > 0 && b != null) {
                            val arr = ByteArray(eInfo.size)
                            b.position(eInfo.offset); b.get(arr)
                            out += Sample(arr, eInfo.presentationTimeUs, eInfo.flags)
                        }
                        e.releaseOutputBuffer(i, false)
                        if (eInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                    }
                }
            }
        }

        fun feedEnc(pcm: ShortArray, count: Int, end: Boolean) {
            val e = enc ?: return
            var off = 0
            while (off < count || end) {
                val i = e.dequeueInputBuffer(10_000)
                if (i < 0) { drainEnc(false); continue }
                val b = e.getInputBuffer(i)!!
                b.clear()
                var n = min((count - off), b.capacity() / 2)
                n -= n % ch
                val pts = framesWritten * 1_000_000L / sr
                if (n > 0) {
                    val sb = b.order(ByteOrder.nativeOrder()).asShortBuffer()
                    sb.put(pcm, off, n)
                    off += n
                    framesWritten += n / ch
                }
                val last = end && off >= count
                e.queueInputBuffer(i, 0, n * 2, pts, if (last) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                drainEnc(false)
                if (last) break
            }
        }

        try {
            var finished = false
            while (!finished) {
                if (!inDone) {
                    val i = dec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val b = dec.getInputBuffer(i)!!
                        val n = ex.readSampleData(b, 0)
                        if (n < 0 || ex.sampleTime > durUs + 1_000_000) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true
                        } else { dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                if (!decDone) {
                    val o = dec.dequeueOutputBuffer(info, 10_000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = dec.outputFormat
                        sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                        if (f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) != android.media.AudioFormat.ENCODING_PCM_16BIT) {
                            AppLog.i("video", "música em formato PCM não suportado"); return null
                        }
                        val ef = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, ch).apply {
                            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                        }
                        enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                            configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); start()
                        }
                    } else if (o >= 0) {
                        val b = dec.getOutputBuffer(o)
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (b != null && info.size > 0 && enc != null) {
                            b.position(info.offset); b.limit(info.offset + info.size)
                            val sb = b.order(ByteOrder.nativeOrder()).asShortBuffer()
                            val srcCh = dec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            val frames = sb.remaining() / srcCh
                            val pcm = ShortArray(frames * ch)
                            var k = 0
                            for (f in 0 until frames) {
                                val t = (framesWritten + f) * 1_000_000L / sr
                                if (t >= durUs) break
                                val g = min(1f, t.toFloat() / fadeIn) * min(1f, (durUs - t).toFloat() / fadeOut)
                                for (c in 0 until ch) {
                                    val v = sb.get(f * srcCh + min(c, srcCh - 1))
                                    pcm[k++] = (v * g).toInt().toShort()
                                }
                            }
                            val reachedEnd = framesWritten + k / ch >= durUs * sr / 1_000_000L
                            feedEnc(pcm, k, reachedEnd)
                            if (reachedEnd) { decDone = true }
                        }
                        dec.releaseOutputBuffer(o, false)
                        if (eos && !decDone) { decDone = true; feedEnc(ShortArray(0), 0, true) }
                    }
                }
                if (decDone) {
                    var tries = 0
                    while (!drainEnc(true) && tries++ < 300) {}
                    finished = true
                }
            }
        } finally {
            try { dec.stop() } catch (_: Exception) {}
            dec.release()
            try { enc?.stop() } catch (_: Exception) {}
            enc?.release()
            ex.release()
        }
        val f = encFormat ?: return null
        AppLog.i("video", "música: ${out.size} blocos AAC · ${sr} Hz · $ch canais")
        return Pair(f, out)
    }
}
