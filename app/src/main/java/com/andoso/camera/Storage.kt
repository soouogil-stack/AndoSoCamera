package com.andoso.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Salva fotos, vídeos e arquivos na galeria (DCIM/AndoSo) e em Documentos/AndoSo. */
object Storage {
    const val FOLDER = "AndoSo"

    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun saveJpeg(ctx: Context, bytes: ByteArray, name: String): Uri? =
        saveImageBytes(ctx, geotagBytes(ctx, bytes), "$name.jpg", "image/jpeg")

    /** Marca a posição do GPS (do Diário) no EXIF, se houver uma posição recente. */
    fun geotagBytes(ctx: Context, bytes: ByteArray): ByteArray {
        val loc = Diario.lastLocation ?: return bytes
        if (System.currentTimeMillis() - loc.time > 180_000) return bytes
        return try {
            val tmp = File(ctx.cacheDir, "geo_${System.nanoTime()}.jpg")
            tmp.writeBytes(bytes)
            geotagFile(tmp)
            val out = tmp.readBytes(); tmp.delete(); out
        } catch (_: Exception) { bytes }
    }

    private fun geotagFile(f: File) {
        val loc = Diario.lastLocation ?: return
        if (System.currentTimeMillis() - loc.time > 180_000) return
        try {
            val exif = ExifInterface(f.absolutePath)
            fun dms(v: Double): String {
                val a = kotlin.math.abs(v)
                val d = a.toInt(); val mf = (a - d) * 60; val m = mf.toInt(); val sec = ((mf - m) * 60 * 1000).toLong()
                return "$d/1,$m/1,$sec/1000"
            }
            exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, dms(loc.latitude))
            exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (loc.latitude >= 0) "N" else "S")
            exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, dms(loc.longitude))
            exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (loc.longitude >= 0) "E" else "W")
            if (loc.hasAltitude()) {
                exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, "${(kotlin.math.abs(loc.altitude) * 100).toLong()}/100")
                exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, if (loc.altitude >= 0) "0" else "1")
            }
            exif.saveAttributes()
        } catch (_: Exception) {}
    }

    /** Avisa o Diário e a assinatura de que uma mídia nova foi salva. */
    private fun hooks(ctx: Context, uri: Uri, mime: String) {
        try {
            Diario.onMediaSaved(ctx, uri, mime)
            if (mime == "image/jpeg") Selos.maybeSign(ctx, uri)
        } catch (e: Exception) { AppLog.e("storage", "falha nos avisos de mídia salva", e) }
    }

    fun displayName(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) { null }

    fun saveDng(ctx: Context, name: String, writer: (java.io.OutputStream) -> Unit): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.dng")
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/$FOLDER")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            r.openOutputStream(uri)?.use { writer(it) }
            values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
            r.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            r.delete(uri, null, null); null
        }
    }

    fun saveImageBytes(ctx: Context, bytes: ByteArray, fileName: String, mime: String, sub: String? = null, hooks: Boolean = true): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/$FOLDER" + (sub?.let { "/$it" } ?: ""))
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            r.openOutputStream(uri)?.use { it.write(bytes) }
            values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
            r.update(uri, values, null, null)
            if (hooks) hooks(ctx, uri, mime)
            uri
        } catch (e: Exception) {
            r.delete(uri, null, null); null
        }
    }

    /** Salva um Bitmap processado como JPEG, gravando a orientação EXIF original. */
    fun saveBitmap(ctx: Context, bmp: Bitmap, name: String, exifOrientation: Int, quality: Int = 95,
                   sub: String? = null, hooks: Boolean = true): Uri? {
        val tmp = File(ctx.cacheDir, "tmp_$name.jpg")
        tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        try {
            val exif = ExifInterface(tmp.absolutePath)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation.toString())
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Ando Só Câmera")
            exif.setAttribute(ExifInterface.TAG_MAKE, "motorola")
            exif.saveAttributes()
        } catch (_: Exception) {}
        if (hooks) geotagFile(tmp)
        val bytes = tmp.readBytes()
        tmp.delete()
        return saveImageBytes(ctx, bytes, "$name.jpg", "image/jpeg", sub, hooks)
    }

    fun exifOrientationOf(jpeg: ByteArray): Int = try {
        ExifInterface(ByteArrayInputStream(jpeg))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    fun exifOrientationOf(file: File): Int = try {
        ExifInterface(file.absolutePath)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    fun degreesFromExif(o: Int): Int = when (o) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }

    class PendingVideo(val uri: Uri, val pfd: ParcelFileDescriptor)

    fun createVideo(ctx: Context, name: String, sub: String? = null): PendingVideo? {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/$FOLDER" + (sub?.let { "/$it" } ?: ""))
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        val pfd = r.openFileDescriptor(uri, "rw") ?: run { r.delete(uri, null, null); return null }
        return PendingVideo(uri, pfd)
    }

    fun finishVideo(ctx: Context, v: PendingVideo, keep: Boolean, hooks: Boolean = true) {
        try { v.pfd.close() } catch (_: Exception) {}
        val r = ctx.contentResolver
        if (keep) {
            val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            r.update(v.uri, values, null, null)
            if (hooks) hooks(ctx, v.uri, "video/mp4")
        } else {
            r.delete(v.uri, null, null)
        }
    }

    /** Arquivos de dados (ex.: .gcsv do Gyroflow) em Download/AndoSo. */
    fun saveDocument(ctx: Context, fileName: String, mime: String, content: ByteArray): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/$FOLDER")
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            r.openOutputStream(uri)?.use { it.write(content) }
            uri
        } catch (e: Exception) {
            r.delete(uri, null, null); null
        }
    }

    /** Pasta de trabalho de uma sessão (quadros do astro, da Lua etc.). */
    fun sessionDir(ctx: Context, kind: String): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val dir = File(base, "sessoes/${kind}_${stamp()}")
        dir.mkdirs()
        return dir
    }

    fun darkDir(ctx: Context): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(base, "darks").apply { mkdirs() }
    }

    fun freeBytes(ctx: Context): Long {
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return try { android.os.StatFs(dir.absolutePath).availableBytes } catch (_: Exception) { 0L }
    }

    /** Última foto ou vídeo do app (na pasta DCIM/AndoSo), para a miniatura voltar depois de fechar o app. */
    fun latest(ctx: Context): android.net.Uri? {
        val col = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val proj = arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE)
        val sel = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND (${MediaStore.Files.FileColumns.MEDIA_TYPE}=? OR ${MediaStore.Files.FileColumns.MEDIA_TYPE}=?)"
        val args = arrayOf("DCIM/$FOLDER%", MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(), MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString())
        return try {
            ctx.contentResolver.query(col, proj, sel, args, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                if (!c.moveToFirst()) return null
                val id = c.getLong(0)
                val type = c.getInt(1)
                if (type == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
                    android.content.ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), id)
                else android.content.ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), id)
            }
        } catch (e: Exception) { AppLog.i("salvo", "não achei a última foto: ${e.message}"); null }
    }
}
