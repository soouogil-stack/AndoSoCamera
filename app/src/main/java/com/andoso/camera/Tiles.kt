package com.andoso.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tiles de mapa guardados no celular (para funcionar sem sinal na trilha).
 * - Relevo: Terrain Tiles (formato Terrarium) do programa de dados abertos da AWS.
 * - Satélite: Sentinel-2 cloudless (EOX), uso pessoal/não comercial.
 */
object Tiles {
    enum class Source(val dir: String, val ext: String, val maxZoom: Int) {
        DEM("relevo", "png", 15),
        SAT("satelite", "jpg", 14),
        MAPBOX("mapbox", "jpg", 17);

        fun url(z: Int, x: Int, y: Int, token: String): String = when (this) {
            DEM -> "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/$z/$x/$y.png"
            SAT -> "https://tiles.maps.eox.at/wmts/1.0.0/s2cloudless-2024_3857/default/g/$z/$y/$x.jpg"
            // Static Tiles API (a conta grátis sem cartão libera esta, com limite de 20 mil por mês)
            MAPBOX -> "https://api.mapbox.com/styles/v1/mapbox/satellite-v9/tiles/256/$z/$x/$y@2x?access_token=$token"
        }
    }

    const val CREDIT_MAPBOX = "© Mapbox © Maxar"

    /** Chave pública do Mapbox (pk.…), guardada só neste celular. */
    fun mapboxToken(ctx: Context): String =
        ctx.getSharedPreferences("ando", Context.MODE_PRIVATE).getString("mapbox_token", "") ?: ""

    fun setMapboxToken(ctx: Context, t: String) =
        ctx.getSharedPreferences("ando", Context.MODE_PRIVATE).edit().putString("mapbox_token", t.trim()).apply()

    fun hasMapbox(ctx: Context) = mapboxToken(ctx).startsWith("pk.")

    @Volatile var lastHttpCode = 0

    /** Quantos pedaços do Mapbox o app baixou neste mês (o plano grátis sem cartão vai até 20 mil). */
    @Synchronized
    private fun countMapbox(ctx: Context) {
        val p = ctx.getSharedPreferences("ando", Context.MODE_PRIVATE)
        val month = java.text.SimpleDateFormat("yyyy-MM", java.util.Locale.US).format(java.util.Date())
        val n = if (p.getString("mapbox_mes", "") == month) p.getInt("mapbox_qtd", 0) else 0
        p.edit().putString("mapbox_mes", month).putInt("mapbox_qtd", n + 1).apply()
    }

    fun mapboxUsage(ctx: Context): Int {
        val p = ctx.getSharedPreferences("ando", Context.MODE_PRIVATE)
        val month = java.text.SimpleDateFormat("yyyy-MM", java.util.Locale.US).format(java.util.Date())
        return if (p.getString("mapbox_mes", "") == month) p.getInt("mapbox_qtd", 0) else 0
    }

    const val CREDIT_DEM = "Relevo: Terrain Tiles (Mapzen/AWS) · SRTM e GMTED2010 (USGS)"
    const val CREDIT_SAT = "Satélite: Sentinel-2 cloudless 2024 · s2maps.eu · EOX IT Services GmbH (dados Copernicus Sentinel 2024 modificados)"

    private const val UA = "AndoSoCamera/2.0 (Android; app pessoal)"

    fun root(ctx: Context) = File(ctx.filesDir, "mapas")

    fun file(ctx: Context, s: Source, z: Int, x: Int, y: Int) = File(root(ctx), "${s.dir}/$z/$x/$y.${s.ext}")

    fun online(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: Exception) { false }

    /** Baixa um tile (se ainda não estiver guardado). Devolve true se o arquivo existe no fim. */
    fun fetch(ctx: Context, s: Source, z: Int, x: Int, y: Int): Boolean {
        val f = file(ctx, s, z, x, y)
        if (f.exists() && f.length() > 0) return true
        f.parentFile?.mkdirs()
        var conn: HttpURLConnection? = null
        return try {
            val token = if (s == Source.MAPBOX) mapboxToken(ctx) else ""
            if (s == Source.MAPBOX && token.isEmpty()) return false
            conn = URL(s.url(z, x, y, token)).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000; conn.readTimeout = 20_000
            conn.setRequestProperty("User-Agent", UA)
            lastHttpCode = conn.responseCode
            if (conn.responseCode != 200) {
                // a chave nunca vai para o registro
                AppLog.i("mapa", "${s.dir} $z/$x/$y → HTTP ${conn.responseCode}" + if (conn.responseCode == 401) " (chave do Mapbox inválida)" else "")
                return false
            }
            val tmp = File(f.path + ".tmp")
            conn.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
            if (s == Source.MAPBOX) countMapbox(ctx)
            tmp.renameTo(f)
        } catch (e: Exception) {
            false
        } finally { conn?.disconnect() }
    }

    /** Garante uma lista de tiles, baixando em paralelo os que faltam. Devolve quantos ficaram faltando. */
    fun ensure(ctx: Context, s: Source, tiles: List<Triple<Int, Int, Int>>, cancel: AtomicBoolean,
               progress: (Int, Int) -> Unit): Int {
        val missing = tiles.filter { (z, x, y) -> !file(ctx, s, z, x, y).exists() }
        if (missing.isEmpty()) return 0
        if (!online(ctx)) return missing.size
        val pool = Executors.newFixedThreadPool(6)
        val done = AtomicInteger(0); val failed = AtomicInteger(0)
        for ((z, x, y) in missing) pool.execute {
            if (!cancel.get()) { if (!fetch(ctx, s, z, x, y)) failed.incrementAndGet() }
            progress(done.incrementAndGet(), missing.size)
        }
        pool.shutdown()
        pool.awaitTermination(30, TimeUnit.MINUTES)
        return failed.get() + if (cancel.get()) missing.size - done.get() else 0
    }

    fun decode(ctx: Context, s: Source, z: Int, x: Int, y: Int): Bitmap? {
        val f = file(ctx, s, z, x, y)
        if (!f.exists()) return null
        return try { BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inPremultiplied = false }) }
        catch (_: Exception) { null }
    }

    /** Baixa relevo e satélite em volta de um ponto (antes da caminhada, com Wi-Fi). */
    fun downloadRegion(ctx: Context, lat: Double, lon: Double, radiusM: Double, cancel: AtomicBoolean,
                       progress: (String, Float) -> Unit): String {
        if (!online(ctx)) return "Sem internet agora. Conecte no Wi-Fi e tente de novo."
        val jobs = listOf(
            Triple(Source.DEM, 12, radiusM), Triple(Source.DEM, 13, radiusM * 0.6),
            Triple(Source.SAT, 13, radiusM), Triple(Source.SAT, 14, radiusM * 0.5)
        )
        val lists = jobs.map { (s, z, r) -> Pair(s, Geo.tilesAround(lat, lon, r, z)) }
        val total = lists.sumOf { it.second.size }
        var base = 0
        var failed = 0
        val t0 = System.currentTimeMillis()
        for ((s, l) in lists) {
            if (cancel.get()) break
            failed += ensure(ctx, s, l, cancel) { d, n ->
                progress("Baixando ${if (s == Source.DEM) "relevo" else "satélite"}… ${base + d}/$total", (base + d).toFloat() / total)
            }
            base += l.size
        }
        val msg = "Região de ${(radiusM / 1000).toInt()} km em volta de você: $total tiles" +
            (if (failed > 0) " ($failed não baixaram)" else "") + " em ${(System.currentTimeMillis() - t0) / 1000}s.\n${cacheSummary(ctx)}"
        AppLog.i("mapa", msg.replace('\n', ' '))
        return if (cancel.get()) "Cancelado. O que já baixou ficou guardado." else msg
    }

    fun cacheSummary(ctx: Context): String {
        fun count(d: File): Pair<Int, Long> {
            var n = 0; var b = 0L
            d.walkTopDown().filter { it.isFile }.forEach { n++; b += it.length() }
            return Pair(n, b)
        }
        val (nd, bd) = count(File(root(ctx), Source.DEM.dir))
        val (ns, bs) = count(File(root(ctx), Source.SAT.dir))
        val (nm, bm) = count(File(root(ctx), Source.MAPBOX.dir))
        val used = mapboxUsage(ctx)
        return "Mapa guardado: relevo $nd tiles, satélite $ns tiles, satélite HD $nm tiles (${(bd + bs + bm) / 1_000_000} MB)" +
            if (used > 0) " · Mapbox este mês: $used de 20.000" else ""
    }

    fun clear(ctx: Context) { root(ctx).deleteRecursively() }

    /** Testa a chave do Mapbox baixando um pedaço do satélite HD perto do ponto. */
    fun testMapbox(ctx: Context, lat: Double, lon: Double): String {
        if (!hasMapbox(ctx)) return "Nenhuma chave do Mapbox no app (ela começa com pk.)."
        if (!online(ctx)) return "Sem internet agora."
        val z = 16; val x = Geo.tileX(lon, z); val y = Geo.tileY(lat, z)
        val f = file(ctx, Source.MAPBOX, z, x, y)
        if (f.exists()) f.delete()
        val t0 = System.currentTimeMillis()
        val ok = fetch(ctx, Source.MAPBOX, z, x, y)
        val ms = System.currentTimeMillis() - t0
        val b = if (ok) decode(ctx, Source.MAPBOX, z, x, y) else null
        val r = if (ok && b != null) "Chave OK: satélite HD baixado em $ms ms (${f.length() / 1024} KB, ${b.width}x${b.height} px)."
        else when (lastHttpCode) {
            401 -> "A chave foi recusada (HTTP 401). Confira se copiou o token inteiro, começando com pk."
            403 -> "O Mapbox recusou o acesso (HTTP 403). A chave pode ter restrição de URL ou de app."
            429 -> "O Mapbox disse que passou do limite (HTTP 429). Sem cartão, a conta grátis libera 20 mil pedaços por mês."
            else -> "Falhou (HTTP $lastHttpCode)."
        }
        b?.recycle()
        AppLog.i("mapa", "teste Mapbox: " + r)
        return r
    }

    /** Teste do diagnóstico: baixa um tile de cada tipo e mede o tempo. */
    fun selfTest(ctx: Context, lat: Double, lon: Double): String = buildString {
        append("Internet: ${if (online(ctx)) "sim" else "não"}\n")
        for ((s, z) in listOf(Source.DEM to 12, Source.SAT to 14)) {
            val x = Geo.tileX(lon, z); val y = Geo.tileY(lat, z)
            val f = file(ctx, s, z, x, y)
            val had = f.exists()
            if (had) f.delete()
            val t0 = System.currentTimeMillis()
            val ok = fetch(ctx, s, z, x, y)
            val ms = System.currentTimeMillis() - t0
            val bmp = if (ok) decode(ctx, s, z, x, y) else null
            var extra = ""
            if (bmp != null && s == Source.DEM) {
                val c = bmp.getPixel(128, 128)
                val elev = ((c shr 16 and 255) * 256 + (c shr 8 and 255) + (c and 255) / 256.0) - 32768
                extra = " · altitude no centro do tile ${elev.toInt()} m"
            }
            append("${s.dir} z$z: ${if (ok) "OK" else "FALHOU"} em ${ms} ms · ${f.length() / 1024} KB · imagem ${bmp?.width}x${bmp?.height}$extra\n")
            bmp?.recycle()
        }
        append(cacheSummary(ctx)).append('\n')
    }
}
