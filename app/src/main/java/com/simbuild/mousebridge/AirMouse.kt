package com.simbuild.mousebridge

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs

private const val PIXELS_PER_RADIAN = 700f
/** Rotation slower than this (rad/s) is hand tremor or sensor drift. */
private const val DEAD_ZONE = 0.025f

/** Moves the pointer by turning the phone, held upright like a TV remote pointed at the screen. */
internal class AirMouse(context: Context, private val bridge: MouseBridge) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroscope = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var lastNanos = 0L
    private var restX = 0f
    private var restY = 0f

    val available get() = gyroscope != null
    var gain = 1f

    fun start() {
        val sensor = gyroscope ?: return
        stop()
        manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        manager.unregisterListener(this)
        lastNanos = 0L
        restX = 0f
        restY = 0f
    }

    override fun onSensorChanged(event: SensorEvent) {
        val seconds = if (lastNanos == 0L) 0f else (event.timestamp - lastNanos) / 1_000_000_000f
        lastNanos = event.timestamp
        if (seconds <= 0f || seconds > 0.2f) return
        // Turning right is negative rotation around z; tipping the top up is positive around x.
        val scale = PIXELS_PER_RADIAN * gain * seconds
        restX += if (abs(event.values[2]) > DEAD_ZONE) -event.values[2] * scale else 0f
        restY += if (abs(event.values[0]) > DEAD_ZONE) -event.values[0] * scale else 0f
        val x = restX.toInt()
        val y = restY.toInt()
        restX -= x
        restY -= y
        bridge.move(x, y)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
