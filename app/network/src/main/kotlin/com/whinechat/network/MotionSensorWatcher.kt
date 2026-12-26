package com.whinechat.network

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener

/**
 * Uses the low-power significant-motion trigger sensor (no continuous GPS or
 * wake lock) so Mesh Presence increases scan cadence briefly when moving
 * into a new neighborhood and relaxes while stationary.
 */
class MotionSensorWatcher(
    context: Context,
    private val onMoved: () -> Unit,
) {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)

    private val listener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            onMoved()
            // Re-arm once so subsequent relocations are detected cheaply.
            arm()
        }
    }

    fun arm(): Boolean {
        val mgr = sensorManager ?: return false
        val s = sensor ?: return false
        return runCatching { mgr.requestTriggerSensor(listener, s) }.getOrDefault(false)
    }

    fun cancel() {
        val mgr = sensorManager ?: return
        val s = sensor ?: return
        runCatching { mgr.cancelTriggerSensor(listener, s) }
    }
}
