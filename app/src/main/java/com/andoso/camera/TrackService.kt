package com.andoso.camera

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager

/**
 * Grava a trilha do dia em segundo plano (celular no bolso, tela apagada).
 * Fica como serviço em primeiro plano, com aviso fixo na barra de notificações.
 * Pausa sozinho quando você para (descanso, almoço) e volta quando você anda de novo.
 */
class TrackService : Service() {

    companion object {
        const val ACTION_START = "andoso.diario.START"
        const val ACTION_PAUSE = "andoso.diario.PAUSE"
        const val ACTION_STOP = "andoso.diario.STOP"
        private const val CHANNEL = "diario"
        private const val NOTIF_ID = 42
        private const val INTERVAL_MS = 2000L
        private const val STILL_MS = 90_000L      // parado por 1min30 → pausa automática
        private const val STILL_RADIUS = 15.0
        private const val MOVE_RADIUS = 22.0

        @Volatile var running = false; private set
        @Volatile var manualPause = false; private set

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, TrackService::class.java).setAction(ACTION_START))
        }
        fun togglePause(ctx: Context) {
            ctx.startService(Intent(ctx, TrackService::class.java).setAction(ACTION_PAUSE))
        }
        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, TrackService::class.java).setAction(ACTION_STOP))
        }
    }

    private lateinit var lm: LocationManager
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private var wake: PowerManager.WakeLock? = null
    private var day: DiaryDay? = null
    private val stats = TrackStats()
    private var autoPaused = false
    private var anchor: Location? = null
    private var anchorTime = 0L
    private var lastNotif = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        lm = getSystemService(LocationManager::class.java)
        thread = HandlerThread("gps").apply { start() }
        handler = Handler(thread.looper)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Diário do Peregrino", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Aviso enquanto a trilha do dia está sendo gravada"
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                ACTION_PAUSE -> { manualPause = !manualPause; AppLog.i("gps", if (manualPause) "pausa manual" else "retomado"); notifyNow(true) }
                ACTION_STOP -> { stopTracking(); return START_NOT_STICKY }
                else -> startTracking()
            }
        } catch (e: Exception) {
            AppLog.e("gps", "falha no serviço do Diário", e)
            Diario.liveStatus = "erro: ${e.message}"
        }
        return START_STICKY
    }

    private fun startTracking() {
        val d = Diario.activeDay(this)
        if (d == null) { stopSelf(); return }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            Diario.liveStatus = "sem permissão de localização"
            AppLog.e("gps", "sem permissão de localização")
            stopSelf(); return
        }
        startForeground(NOTIF_ID, buildNotification("Começando a gravar a trilha…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        if (running && day?.id == d.id) return
        day = d
        // Se o app foi reaberto no meio do dia, retoma as contas de onde parou
        Diario.readTrack(d).forEach { stats.add(it) }
        Diario.liveStats = stats
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndoSo:diario").apply { setReferenceCounted(false); acquire(14 * 3600_000L) }
        val provider = if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
        lm.requestLocationUpdates(provider, INTERVAL_MS, 0f, listener, thread.looper)
        try { lm.registerGnssStatusCallback(gnss, handler) } catch (_: Exception) {}
        running = true
        Diario.liveStatus = "procurando satélites…"
        AppLog.i("gps", "gravando ${d.title} · provedor $provider · GPS ligado: ${lm.isProviderEnabled(LocationManager.GPS_PROVIDER)}")
    }

    private fun stopTracking() {
        try { lm.removeUpdates(listener) } catch (_: Exception) {}
        try { lm.unregisterGnssStatusCallback(gnss) } catch (_: Exception) {}
        try { wake?.release() } catch (_: Exception) {}
        running = false
        manualPause = false
        Diario.liveStatus = "parado"
        AppLog.i("gps", "gravação parada · ${stats.points} pontos · ${Geo.km(stats.distance)} km")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) { try { lm.removeUpdates(listener) } catch (_: Exception) {}; try { wake?.release() } catch (_: Exception) {} }
        running = false
        thread.quitSafely()
        super.onDestroy()
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            try { onFix(loc) } catch (e: Exception) { AppLog.e("gps", "falha ao gravar ponto", e) }
        }
        override fun onProviderDisabled(provider: String) { Diario.liveStatus = "GPS desligado no celular"; AppLog.i("gps", "provedor $provider desligado") }
        override fun onProviderEnabled(provider: String) { AppLog.i("gps", "provedor $provider ligado") }
    }

    private val gnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            // Alguns chips (MediaTek) não marcam quais satélites entram na posição: aí conta os de sinal bom
            var used = 0; var good = 0
            for (i in 0 until status.satelliteCount) {
                if (status.usedInFix(i)) used++
                if (status.getCn0DbHz(i) >= 25f) good++
            }
            Diario.liveSatellites = if (used > 0) used else good
        }
    }

    private fun onFix(loc: Location) {
        val d = day ?: return
        if (loc.accuracy < 60f) Diario.lastLocation = loc
        val now = loc.time.takeIf { it > 0 } ?: System.currentTimeMillis()

        // Pausa automática: ficou dentro de um raio pequeno por mais de 1min30
        if (loc.accuracy < 40f) {
            val a = anchor
            if (a == null) { anchor = loc; anchorTime = now }
            else {
                val moved = a.distanceTo(loc)
                if (autoPaused) {
                    if (moved > MOVE_RADIUS) { autoPaused = false; anchor = loc; anchorTime = now; AppLog.i("gps", "andando de novo") }
                } else if (moved > STILL_RADIUS) { anchor = loc; anchorTime = now }
                else if (now - anchorTime > STILL_MS) { autoPaused = true; AppLog.i("gps", "parado: pausa automática") }
            }
        }
        val paused = manualPause || autoPaused
        Diario.livePaused = paused
        val p = TrackPoint(now, loc.latitude, loc.longitude, if (loc.hasAltitude()) loc.altitude else Double.NaN,
            loc.accuracy, if (loc.hasSpeed()) loc.speed else 0f, paused)
        Diario.appendPoint(d, p)
        stats.add(p)
        Diario.liveStats = stats
        Diario.liveStatus = when {
            manualPause -> "pausado por você"
            autoPaused -> "parado (pausa automática)"
            else -> "gravando · precisão ${loc.accuracy.toInt()} m"
        }
        notifyNow(false)
    }

    private fun notifyNow(force: Boolean) {
        val t = System.currentTimeMillis()
        if (!force && t - lastNotif < 10_000) return
        lastNotif = t
        val txt = "${Geo.km(stats.distance)} km · ${Geo.hm(stats.movingMs)} andando · ↑${stats.ascent.toInt()} m" +
            if (manualPause) " · pausado" else if (autoPaused) " · parado" else ""
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(txt))
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, DiarioActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val pause = PendingIntent.getService(this, 1, Intent(this, TrackService::class.java).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(day?.title ?: "Diário do Peregrino")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, if (manualPause) "Retomar" else "Pausar", pause).build())
            .addAction(Notification.Action.Builder(null, "Abrir o Diário", open).build())
            .build()
    }
}
