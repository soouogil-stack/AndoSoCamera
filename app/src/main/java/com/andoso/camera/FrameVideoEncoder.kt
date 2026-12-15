package com.andoso.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Transforma uma sequência de fotos (timelapse do céu) em MP4.
 * Com [trail] ligado, cada estrela deixa uma "cauda de cometa" que vai sumindo.
 */
object FrameVideoEncoder {

    fun encode(
        ctx: Context, frames: List<File>, name: String, fps: Int = 30,
        trail: Boolean = false, decay: Float = 0.93f, progress: (Int, Int) -> Unit
    ): Uri? {
        if (frames.size < 2) return null
        val first = frames.first()
        val bo = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(first.absolutePath, bo)
        val deg = Storage.degreesFromExif(Storage.exifOrientationOf(first))
        val srcW = if (deg % 180 == 0) bo.outWidth else bo.outHeight
        val srcH = if (deg % 180 == 0) bo.outHeight else bo.outWidth
        val landscape = srcW >= srcH
        var (tw, th) = if (landscape) Pair(3840, 2160) else Pair(2160, 3840)
        if (!encoderSupports(tw, th)) { tw = if (landscape) 1920 else 1080; th = if (landscape) 1080 else 1920 }

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, tw, th).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, if (tw >= 3840 || th >= 3840) 45_000_000 else 16_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val pv = Storage.createVideo(ctx, name) ?: run { codec.release(); return null }
        val muxer = MediaMuxer(pv.pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        var muxing = false
        val info = MediaCodec.BufferInfo()

        val canvasBmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val px = IntArray(tw * th)
        val trailBuf = if (trail) IntArray(tw * th) else null

        fun drain(endOfStream: Boolean) {
            var waits = 0
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream || ++waits > 500) return
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat); muxer.start(); muxing = true
                    }
                    idx >= 0 -> {
                        val buf = codec.getOutputBuffer(idx)
                        if (buf != null && info.size > 0 && muxing &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            muxer.writeSampleData(track, buf, info)
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                    }
                }
            }
        }

        var ok = true
        try {
            for ((i, f) in frames.withIndex()) {
                progress(i + 1, frames.size)
                // decodifica já reduzido, girado e recortado para o tamanho do vídeo
                var sample = 1
                while (srcW / (sample * 2) >= tw && srcH / (sample * 2) >= th) sample *= 2
                val bmp = ImageOps.decode(f, sample) ?: continue
                val m = Matrix()
                m.postTranslate(-bmp.width / 2f, -bmp.height / 2f)
                m.postRotate(deg.toFloat())
                val rw = if (deg % 180 == 0) bmp.width else bmp.height
                val rh = if (deg % 180 == 0) bmp.height else bmp.width
                val sc = max(tw.toFloat() / rw, th.toFloat() / rh)
                m.postScale(sc, sc)
                m.postTranslate(tw / 2f, th / 2f)
                canvas.drawColor(0xFF000000.toInt())
                canvas.drawBitmap(bmp, m, paint)
                bmp.recycle()
                canvasBmp.getPixels(px, 0, tw, 0, 0, tw, th)
                if (trailBuf != null) {
                    for (k in px.indices) {
                        val t = trailBuf[k]; val c = px[k]
                        val r = max(ImageOps.r(c), (ImageOps.r(t) * decay).toInt())
                        val g = max(ImageOps.g(c), (ImageOps.g(t) * decay).toInt())
                        val b = max(ImageOps.b(c), (ImageOps.b(t) * decay).toInt())
                        trailBuf[k] = ImageOps.rgb(r, g, b)
                    }
                    System.arraycopy(trailBuf, 0, px, 0, px.size)
                }
                var inIdx: Int
                do {
                    inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx < 0) drain(false)
                } while (inIdx < 0)
                val img = codec.getInputImage(inIdx) ?: throw IllegalStateException("sem imagem de entrada")
                writeYuv(img, px, tw, th)
                codec.queueInputBuffer(inIdx, 0, tw * th * 3 / 2, i * 1_000_000L / fps, 0)
                drain(false)
            }
            var eos: Int
            do { eos = codec.dequeueInputBuffer(10_000); if (eos < 0) drain(false) } while (eos < 0)
            codec.queueInputBuffer(eos, 0, 0, frames.size * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
        } catch (e: Exception) {
            AppLog.e("video", "falha ao montar o vídeo", e)
            ok = false
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            try { if (muxing) muxer.stop() } catch (_: Exception) { ok = false }
            muxer.release()
            canvasBmp.recycle()
        }
        Storage.finishVideo(ctx, pv, ok && muxing)
        return if (ok && muxing) pv.uri else null
    }

    private fun writeYuv(img: android.media.Image, px: IntArray, w: Int, h: Int) {
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yb = yP.buffer; val ub = uP.buffer; val vb = vP.buffer
        val ys = yP.rowStride; val yps = yP.pixelStride
        val us = uP.rowStride; val ups = uP.pixelStride
        val vs = vP.rowStride; val vps = vP.pixelStride
        for (y in 0 until h) {
            val row = y * w
            val yo = y * ys
            for (x in 0 until w) {
                val c = px[row + x]
                val r = ImageOps.r(c); val g = ImageOps.g(c); val b = ImageOps.b(c)
                yb.put(yo + x * yps, (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte())
            }
        }
        for (cy in 0 until h / 2) {
            for (cx in 0 until w / 2) {
                val c = px[(cy * 2) * w + cx * 2]
                val r = ImageOps.r(c); val g = ImageOps.g(c); val b = ImageOps.b(c)
                val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                ub.put(cy * us + cx * ups, u.coerceIn(0, 255).toByte())
                vb.put(cy * vs + cx * vps, v.coerceIn(0, 255).toByte())
            }
        }
    }

    private fun encoderSupports(w: Int, h: Int): Boolean = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } &&
                info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities.isSizeSupported(w, h)
        }
    } catch (_: Exception) { false }

    @Suppress("unused")
    private fun clamp(v: Float) = v.roundToInt().coerceIn(0, 255)
}
