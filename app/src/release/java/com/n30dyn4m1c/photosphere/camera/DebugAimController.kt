package com.n30dyn4m1c.photosphere.camera

import com.n30dyn4m1c.photosphere.sensor.OrientationData
import kotlinx.coroutines.flow.MutableStateFlow

/** Release no-op for the debug no-gyro aim combiner. */
internal class DebugAimController {
    val flow = MutableStateFlow(OrientationData())

    fun onBase(sample: OrientationData) = Unit
    fun onTouch(dx: Float, dy: Float) = Unit
    fun onVisual(delta: DebugVisualRotation.Delta) = Unit
    fun onCaptured() = Unit
}
