package com.andoso.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.location.Geocoder
import android.media.ExifInterface
import android.net.Uri
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Nome da cidade a partir da posição (precisa de internet; sem ela devolve vazio). */
object Places {
    private val cache = HashMap<String, String>()

    @Suppress("DEPRECATION")
    /** Nome do lugar: cidade (assinatura e carimbo) ou, com [withHood], bairro e cidade (previsão). */
    fun name(ctx: Context, lat: Double, lon: Double, withHood: Boolean = false): String {
        if (lat.isNaN()) return ""
        val key = String.format(Locale.US, "%.3f,%.3f,%b", lat, lon, withHood)
        synchronized(cache) { cache[key]?.let { return it } }
        val n = try {
            if (!Geocoder.isPresent()) "" else {
                val a = Geocoder(ctx, Locale("pt", "BR")).getFromLocation(lat, lon, 1)?.firstOrNull()
                val city = a?.locality ?: a?.subAdminArea
                val hood = if (withHood) a?.subLocality?.takeIf { it != city } else null
                listOfNotNull(hood, city).joinToString(", ")
            }
        } catch (_: Exception) { "" }
        if (n.isNotEmpty()) synchronized(cache) { cache[key] = n }
        return n
    }
}

/** Desenhos do Ando Só: a marca, o carimbo digital e a assinatura das fotos. */
object Selos {
    const val HANDLE = "@a.n.d.o_so"
    private val worker = Executors.newSingleThreadExecutor()
    private val dateFmt get() = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "BR"))

    /** 0 = desligada · 1 = só durante o Diário · 2 = sempre */
    fun signatureMode(ctx: Context): Int = ctx.getSharedPreferences("ando", Context.MODE_PRIVATE).getInt("assinatura", 1)
    fun setSignatureMode(ctx: Context, m: Int) = ctx.getSharedPreferences("ando", Context.MODE_PRIVATE).edit().putInt("assinatura", m).apply()

    /** Marca pequena: círculo âmbar com a serra e a trilha. */
    fun drawMark(c: Canvas, cx: Float, cy: Float, r: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.style = Paint.Style.FILL; p.color = Ui.ACCENT
        c.drawCircle(cx, cy, r, p)
        p.color = Color.rgb(20, 28, 48)
        val m = Path().apply {
            moveTo(cx - r * 0.72f, cy + r * 0.38f); lineTo(cx - r * 0.2f, cy - r * 0.42f)
            lineTo(cx + r * 0.08f, cy - r * 0.02f); lineTo(cx + r * 0.32f, cy - r * 0.3f)
            lineTo(cx + r * 0.74f, cy + r * 0.38f); close()
        }
        c.drawPath(m, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = r * 0.12f; p.color = Color.WHITE; p.strokeCap = Paint.Cap.ROUND
        val t = Path().apply { moveTo(cx - r * 0.1f, cy + r * 0.85f); quadTo(cx + r * 0.35f, cy + r * 0.55f, cx - r * 0.05f, cy + r * 0.38f) }
        c.drawPath(t, p)
        p.style = Paint.Style.FILL
        c.drawCircle(cx + r * 0.42f, cy - r * 0.62f, r * 0.1f, p)
    }

    /** Linha de texto da assinatura: "Dia 3 · km 14,2 · Ouro Fino" (vazia fora do Diário). */
    fun dayLine(ctx: Context): String {
        val d = Diario.activeDay(ctx) ?: return ""
        val st = Diario.liveStats
        val loc = Diario.lastLocation
        val place = if (loc != null) Places.name(ctx, loc.latitude, loc.longitude) else ""
        return listOfNotNull("Dia ${d.number}", st?.let { "km ${Geo.km(it.distance)}" }, place.ifEmpty { null }).joinToString(" · ")
    }

    /** Desenha a assinatura no canto de baixo à direita. */
    fun drawSignature(c: Canvas, w: Int, h: Int, line2: String, date: String) {
        val s = min(w, h) / 1080f
        val pad = 28f * s
        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 40f * s; typeface = Typeface.DEFAULT_BOLD }
        val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(235, 235, 235); textSize = 27f * s }
        val lines = listOf(line2, date).filter { it.isNotEmpty() }
        val markR = 34f * s
        val textW = maxOf(title.measureText(HANDLE), lines.maxOfOrNull { sub.measureText(it) } ?: 0f)
        val boxW = markR * 2 + 22f * s + textW + pad * 2
        val boxH = pad * 2 + 46f * s + lines.size * 34f * s
        val left = w - boxW - 32f * s; val top = h - boxH - 32f * s
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 10, 16, 32) }
        c.drawRoundRect(RectF(left, top, left + boxW, top + boxH), 24f * s, 24f * s, bg)
        drawMark(c, left + pad + markR, top + boxH / 2, markR)
        val tx = left + pad + markR * 2 + 22f * s
        var y = top + pad + 38f * s
        c.drawText(HANDLE, tx, y, title)
        for (l in lines) { y += 34f * s; c.drawText(l, tx, y, sub) }
    }

    /**
     * Depois de salvar uma foto: se a assinatura estiver ligada, cria uma cópia assinada em
     * DCIM/AndoSo/Assinadas. A foto original fica limpa.
     */
    fun maybeSign(ctx: Context, uri: Uri) {
        val mode = signatureMode(ctx)
        if (mode == 0 || (mode == 1 && Diario.activeDay(ctx) == null)) return
        val app = ctx.applicationContext
        worker.execute {
            try { sign(app, uri) } catch (e: OutOfMemoryError) { AppLog.e("assinatura", "memória insuficiente") }
            catch (e: Exception) { AppLog.e("assinatura", "falha ao assinar", e) }
        }
    }

    private fun sign(ctx: Context, uri: Uri) {
        val r = ctx.contentResolver
        val orient = r.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
            ?: ExifInterface.ORIENTATION_NORMAL
        val opts = BitmapFactory.Options().apply { inMutable = true }
        var bmp = r.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return
        val deg = Storage.degreesFromExif(orient)
        if (deg != 0) {
            val m = Matrix().apply { postRotate(deg.toFloat()) }
            val rot = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            bmp.recycle(); bmp = rot.copy(Bitmap.Config.ARGB_8888, true); rot.recycle()
        }
        val c = Canvas(bmp)
        drawSignature(c, bmp.width, bmp.height, dayLine(ctx), dateFmt.format(Date()))
        val name = (Storage.displayName(ctx, uri) ?: "ANDOSO_${Storage.stamp()}").substringBeforeLast('.') + "_assinada"
        Storage.saveBitmap(ctx, bmp, name, ExifInterface.ORIENTATION_NORMAL, 94, sub = "Assinadas", hooks = false)
        bmp.recycle()
        AppLog.i("assinatura", "cópia assinada: $name")
    }

    /** Carimbo digital redondo, no estilo dos carimbos da credencial. */
    fun digitalStamp(journey: String, place: String, dayNumber: Int, date: Date, size: Int = 1080): Bitmap {
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.rgb(238, 230, 210))
        val ink = Color.rgb(36, 64, 140)
        val cx = size / 2f; val cy = size / 2f
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = ink }
        p.strokeWidth = size * 0.022f; c.drawCircle(cx, cy, size * 0.42f, p)
        p.strokeWidth = size * 0.008f; c.drawCircle(cx, cy, size * 0.36f, p)
        val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
        // texto em volta do círculo
        val arc = Path().apply { addArc(RectF(cx - size * 0.39f, cy - size * 0.39f, cx + size * 0.39f, cy + size * 0.39f), 180f, 180f) }
        t.textSize = size * 0.052f
        c.drawTextOnPath(journey.uppercase(Locale("pt", "BR")), arc, 0f, size * 0.018f, t)
        val arc2 = Path().apply { addArc(RectF(cx - size * 0.39f, cy - size * 0.39f, cx + size * 0.39f, cy + size * 0.39f), 160f, -140f) }
        t.textSize = size * 0.04f
        c.drawTextOnPath("· ANDO SÓ · $HANDLE ·", arc2, 0f, size * 0.035f, t)
        // centro
        t.textSize = size * 0.11f
        c.drawText("DIA $dayNumber", cx, cy - size * 0.03f, t)
        t.textSize = size * 0.06f; t.typeface = Typeface.DEFAULT
        val pl = place.ifEmpty { "No caminho" }
        val maxW = size * 0.6f
        while (t.measureText(pl) > maxW && t.textSize > size * 0.03f) t.textSize *= 0.92f
        c.drawText(pl, cx, cy + size * 0.07f, t)
        t.textSize = size * 0.05f
        c.drawText(dateFmt.format(date), cx, cy + size * 0.15f, t)
        // estrelinhas
        val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink }
        for (i in 0 until 5) {
            val a = Math.toRadians(200.0 + i * 35.0)
            c.drawCircle(cx + (size * 0.3f * cos(a)).toFloat(), cy - size * 0.2f + (size * 0.05f * sin(a * 2)).toFloat() - size * 0.02f, size * 0.008f, sp)
        }
        // leve rotação e textura de tinta
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val oc = Canvas(out)
        oc.drawColor(Color.rgb(238, 230, 210))
        oc.rotate(-7f, cx, cy)
        oc.drawBitmap(b, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 235 })
        b.recycle()
        return out
    }
}
