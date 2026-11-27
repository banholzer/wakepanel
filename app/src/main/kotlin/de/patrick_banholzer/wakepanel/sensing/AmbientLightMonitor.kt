// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.sensing

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import de.patrick_banholzer.wakepanel.motion.DetectionEvent
import de.patrick_banholzer.wakepanel.motion.LuxLightDetector

/** Light switch detection from the ambient light sensor, if the device has one. */
class AmbientLightMonitor(
    context: Context,
    private val onLux: (Float) -> Unit,
    private val onEvent: (DetectionEvent) -> Unit,
) : SensorEventListener {
    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)
    private val detector = LuxLightDetector()

    val available: Boolean get() = sensor != null

    fun start() {
        sensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        detector.reset()
    }

    /** Ignore light changes until [untilNanos] (elapsed realtime): the screen's own light. */
    fun suppressUntil(untilNanos: Long) {
        synchronized(detector) { detector.suppressUntil(untilNanos) }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val lux = event.values[0]
        onLux(lux)
        val e = synchronized(detector) { detector.onLux(lux, event.timestamp) }
        if (e != null) onEvent(e)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
