package com.n30dyn4m1c.photosphere.camera

import androidx.camera.core.ImageAnalysis

/** Release no-op for the debug live visual aim channel. */
internal object DebugVisualAim {
    fun createAnalysis(onDelta: (DebugVisualRotation.Delta) -> Unit): ImageAnalysis? = null
}
