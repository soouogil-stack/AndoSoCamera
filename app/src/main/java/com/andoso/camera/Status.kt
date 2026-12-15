package com.andoso.camera

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.cos
import kotlin.math.roundToInt

/** Painel de trilha: bateria, temperatura, aquecimento e espaço. */
object Status {
    data class Snapshot(val battery: Int, val tempC: Float, val charging: Boolean, val thermal: Int, val freeBytes: Long)

    fun read(ctx: Context): Snapshot {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val plugged = (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val pm = ctx.getSystemService(PowerManager::class.java)
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        return Snapshot(pct, temp, plugged, pm.currentThermalStatus, Storage.freeBytes(ctx))
    }

    fun line(s: Snapshot, videoBitrate: Int?): String {
        val heat = when (s.thermal) {
            PowerManager.THERMAL_STATUS_NONE, PowerManager.THERMAL_STATUS_LIGHT -> ""
            PowerManager.THERMAL_STATUS_MODERATE -> " · AQUECENDO"
            else -> " · QUENTE! pause"
        }
        val gb = s.freeBytes / 1_000_000_000.0
        val rec = videoBitrate?.let {
            val secs = (s.freeBytes * 8.0 / it).toLong()
            " · ≈${Fmt.seconds(secs)} de vídeo"
        } ?: ""
        val plug = if (s.charging) "⚡" else ""
        return "🔋$plug${s.battery}% · ${s.tempC.roundToInt()}°C$heat · ${"%.0f".format(gb)} GB$rec"
    }
}

/** Fase da Lua calculada no próprio celular (sem internet). */
object MoonPhase {
    private const val SYNODIC = 29.530588853
    // Lua nova de referência: 6 jan 2000 18:14 UTC
    private const val REF_MS = 947_182_440_000L

    fun now(): Pair<Double, Double> {
        val ms = Calendar.getInstance(TimeZone.getTimeZone("UTC")).timeInMillis
        val days = (ms - REF_MS) / 86_400_000.0
        var age = days % SYNODIC
        if (age < 0) age += SYNODIC
        val illum = (1 - cos(2 * Math.PI * age / SYNODIC)) / 2
        return Pair(age, illum)
    }

    fun describe(): String {
        val (age, illum) = now()
        val name = when {
            age < 1.0 || age > 28.5 -> "Lua nova"
            age < 6.4 -> "Crescente (início)"
            age < 8.4 -> "Quarto crescente"
            age < 13.8 -> "Crescente gibosa"
            age < 15.8 -> "Lua cheia"
            age < 21.1 -> "Minguante gibosa"
            age < 23.1 -> "Quarto minguante"
            else -> "Minguante (fim)"
        }
        val pct = (illum * 100).roundToInt()
        val tip = when {
            pct < 15 -> "ótima noite para estrelas e Via Láctea"
            pct < 50 -> "dá para estrelas; a Lua atrapalha pouco"
            else -> "a Lua clareia o céu: melhor para fotos da Lua"
        }
        return "$name · ${pct}% iluminada · $tip"
    }
}
