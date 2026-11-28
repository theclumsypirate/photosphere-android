package com.n30dyn4m1c.photosphere.sensor

import android.hardware.Sensor
import android.hardware.SensorManager
import com.n30dyn4m1c.photosphere.util.Logging

/**
 * Debug-only no-gyroscope attitude source.
 *
 * A phone without a gyroscope has no game rotation vector. Android still
 * allows a rotation vector built from the accelerometer and magnetometer, but
 * the dedicated geomagnetic rotation vector is the sensor meant for exactly
 * that case. Using it here, together with the display smoother, gives a
 * no-gyro phone a steady phone-pose signal that behaves like the gyro path
 * closely enough to drive the viewfinder and the movable reticle.
 */
internal object DebugSensorSupport {
    fun noGyroSimulatedVector(manager: SensorManager?): Sensor? {
        if (manager == null) return null
        val hasGyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
        if (hasGyro) return null

        val game = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        if (game != null) return null

        val geomagnetic = manager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
        if (geomagnetic != null) {
            Logging.i("Debug no-gyro simulation: using geomagnetic rotation vector")
        }
        return geomagnetic
    }
}
