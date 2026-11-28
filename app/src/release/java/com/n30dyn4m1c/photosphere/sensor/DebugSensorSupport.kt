package com.n30dyn4m1c.photosphere.sensor

import android.hardware.Sensor
import android.hardware.SensorManager

/**
 * Release no-op. The real no-gyro simulation lives in the debug source set;
 * release keeps the shipped sensor selection unchanged.
 */
internal object DebugSensorSupport {
    fun noGyroSimulatedVector(manager: SensorManager?): Sensor? = null
}
