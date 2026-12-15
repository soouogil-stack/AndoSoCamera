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
        saveImageBytes(ctx, bytes, "$name.jpg", "image/jpeg")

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

    private fun saveImageBytes(ctx: Context, bytes: ByteArray, fileName: String, mime: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/$FOLDER")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            r.openOutputStream(uri)?.use { it.write(bytes) }
            values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
            r.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            r.delete(uri, null, null); null
        }
    }

    /** Salva um Bitmap processado como JPEG, gravando a orientação EXIF original. */
    fun saveBitmap(ctx: Context, bmp: Bitmap, name: String, exifOrientation: Int, quality: Int = 95): Uri? {
        val tmp = File(ctx.cacheDir, "tmp_$name.jpg")
        tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        try {
            val exif = ExifInterface(tmp.absolutePath)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation.toString())
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Ando Só Câmera")
            exif.setAttribute(ExifInterface.TAG_MAKE, "motorola")
            exif.saveAttributes()
        } catch (_: Exception) {}
        val bytes = tmp.readBytes()
        tmp.delete()
        return saveImageBytes(ctx, bytes, "$name.jpg", "image/jpeg")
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

    fun createVideo(ctx: Context, name: String): PendingVideo? {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/$FOLDER")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        val pfd = r.openFileDescriptor(uri, "rw") ?: run { r.delete(uri, null, null); return null }
        return PendingVideo(uri, pfd)
    }

    fun finishVideo(ctx: Context, v: PendingVideo, keep: Boolean) {
        try { v.pfd.close() } catch (_: Exception) {}
        val r = ctx.contentResolver
        if (keep) {
            val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            r.update(v.uri, values, null, null)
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
}
