package com.n30dyn4m1c.photosphere.sensor

import android.content.Context
import android.hardware.SensorEvent

/**
 * Release no-op. The real raw accel/magnetometer fusion lives in the debug
 * source set; release keeps the shipped sensor selection.
 */
internal class DebugNoGyroFusion private constructor() {
    fun onSensorChanged(event: SensorEvent, displayRotation: Int): OrientationData? = null

    companion object {
        fun create(context: Context): DebugNoGyroFusion? = null
    }
}
