package com.andoso.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import java.util.Locale

/**
 * Grava giroscópio + acelerômetro durante o vídeo no formato .gcsv do Gyroflow.
 * No Gyroflow (PC): abra o vídeo, depois "Motion data" → carregue o .gcsv.
 * Se a imagem "girar ao contrário", ajuste a orientação do IMU uma vez (ex.: XYZ → yXZ) e salve como preset.
 */
class GyroLogger(private val ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val thread = HandlerThread("ando-gyro").apply { start() }
    private val handler = Handler(thread.looper)
    private val sb = StringBuilder(1 shl 20)
    private var t0 = 0L
    private var ax = 0f; private var ay = 0f; private var az = 9.81f
    private var rows = 0

    fun start(videoStartNanos: Long) {
        t0 = videoStartNanos
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        acc?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, handler) }
        gyro?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, handler) }
    }

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> { ax = e.values[0]; ay = e.values[1]; az = e.values[2] }
            Sensor.TYPE_GYROSCOPE -> {
                val tMs = (e.timestamp - t0) / 1_000_000.0
                if (tMs < -500) return
                sb.append(String.format(Locale.US, "%.3f,%.6f,%.6f,%.6f,%.4f,%.4f,%.4f\n",
                    tMs, e.values[0], e.values[1], e.values[2], ax, ay, az))
                rows++
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun stopAndSave(videoFileName: String, caps: Caps?): Uri? {
        sm.unregisterListener(this)
        thread.quitSafely()
        try { thread.join(500) } catch (_: InterruptedException) {}
        if (rows < 10) return null
        val header = buildString {
            append("GYROFLOW IMU LOG\n")
            append("version,1.3\n")
            append("id,ando_so_camera\n")
            append("orientation,XYZ\n")
            append("note,Ando So Camera - Moto Edge 60 Pro (eixos do sensor Android, celular em pe)\n")
            append("fwversion,1.0\n")
            append("timestamp,${System.currentTimeMillis() / 1000}\n")
            append("vendor,motorola\n")
            append("videofilename,$videoFileName\n")
            append("lensprofile,\n")
            caps?.let { append("lens_info,${String.format(Locale.US, "%.2fmm", it.focalLengths.first())}\n") }
            append("tscale,0.001\n")
            append("gscale,1.0\n")
            append("ascale,0.10197162\n")
            append("t,gx,gy,gz,ax,ay,az\n")
        }
        val name = videoFileName.removeSuffix(".mp4") + ".gcsv"
        return Storage.saveDocument(ctx, name, "text/csv", (header + sb.toString()).toByteArray())
    }
}
