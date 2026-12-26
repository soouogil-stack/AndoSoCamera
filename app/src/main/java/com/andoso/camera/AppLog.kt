package com.andoso.camera

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Registro de uso e de falhas, para o relatório de diagnóstico. */
object AppLog {
    private const val MAX_LINES = 600
    private val lines = ArrayDeque<String>()
    private var file: File? = null
    private val fmt = SimpleDateFormat("dd/MM HH:mm:ss.SSS", Locale.US)

    fun init(ctx: Context) {
        if (file != null) return
        val f = File(ctx.filesDir, "registro.txt")
        if (f.exists() && f.length() > 400_000) f.writeText(f.readLines().takeLast(800).joinToString("\n") + "\n")
        file = f
        // o registro continua de uma abertura para outra: o relatório de manhã ainda mostra a noite anterior
        try {
            if (f.exists()) synchronized(this) {
                val old = f.readLines().takeLast(MAX_LINES)
                lines.clear(); lines.addAll(old)
                if (old.isNotEmpty()) lines.addLast("────────── app aberto de novo ──────────")
            }
        } catch (_: Exception) {}
        installCrashHandler(ctx)
        i("app", "Aberto · Android ${android.os.Build.VERSION.RELEASE} · ${android.os.Build.MODEL}")
    }

    /** Cópia de cada linha (refazer capturas no computador mostra o mesmo registro do celular). */
    var echo: ((String) -> Unit)? = null

    @Synchronized
    fun i(tag: String, msg: String) {
        val line = "${fmt.format(Date())} [$tag] $msg"
        try { Log.i("AndoSo", line) } catch (_: Throwable) {}
        echo?.invoke(line)
        lines.addLast(line)
        while (lines.size > MAX_LINES) lines.removeFirst()
        try { file?.appendText(line + "\n") } catch (_: Exception) {}
    }

    fun e(tag: String, msg: String, t: Throwable? = null) {
        i(tag, "ERRO: $msg" + (t?.let { " · ${it.javaClass.simpleName}: ${it.message}" } ?: ""))
        t?.let { i(tag, stack(it).lines().take(12).joinToString(" | ")) }
    }

    @Synchronized
    fun recent(n: Int = 200): String = lines.toList().takeLast(n).joinToString("\n")

    fun stack(t: Throwable): String {
        val sw = StringWriter(); t.printStackTrace(PrintWriter(sw)); return sw.toString()
    }

    private fun installCrashHandler(ctx: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, ex ->
            try {
                val f = File(ctx.filesDir, "falha_${System.currentTimeMillis()}.txt")
                f.writeText("Falha em ${fmt.format(Date())} na thread ${thread.name}\n\n${stack(ex)}\n\n--- Registro ---\n${recent(120)}")
            } catch (_: Exception) {}
            previous?.uncaughtException(thread, ex)
        }
    }

    /** Última falha salva (se houver) — some depois de enviada. */
    fun lastCrash(ctx: Context): File? =
        ctx.filesDir.listFiles { f -> f.name.startsWith("falha_") }?.maxByOrNull { it.lastModified() }

    fun clearCrashes(ctx: Context) {
        ctx.filesDir.listFiles { f -> f.name.startsWith("falha_") }?.forEach { it.delete() }
    }
}
