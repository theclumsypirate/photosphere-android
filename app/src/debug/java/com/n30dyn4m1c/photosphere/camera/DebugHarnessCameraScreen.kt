package com.n30dyn4m1c.photosphere.camera

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.n30dyn4m1c.photosphere.storage.SphereImageStore.StitchedSphere
import com.n30dyn4m1c.photosphere.stitching.RestitchOffer

/**
 * Debug-only harness camera flow.
 *
 * The combined no-gyro aim (raw sensor fusion, touch drag and visual motion)
 * now lives inside PhotoSphereCameraScreen behind a debug gate, so the normal
 * Capture screen and this harness wrapper behave identically.
 */
@Composable
fun DebugHarnessCameraScreen(
    onSphereReady: (StitchedSphere, RestitchOffer?) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler { onBack() }
    PhotoSphereCameraScreen(
        onSphereReady = onSphereReady,
        modifier = modifier,
    )
}
