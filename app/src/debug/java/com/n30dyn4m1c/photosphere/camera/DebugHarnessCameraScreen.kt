package com.n30dyn4m1c.photosphere.camera

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectDragGestures
import com.n30dyn4m1c.photosphere.sensor.OrientationAccuracy
import com.n30dyn4m1c.photosphere.sensor.OrientationData
import com.n30dyn4m1c.photosphere.sensor.normalizeDegrees
import com.n30dyn4m1c.photosphere.storage.SphereImageStore.StitchedSphere
import com.n30dyn4m1c.photosphere.stitching.RestitchOffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.max
import kotlin.math.min
import android.os.SystemClock

/**
 * Debug-only harness camera flow.
 *
 * Reuses the normal PhotoSphere camera UI and capture, but on a phone without
 * a gyroscope it lets the user drag the view to aim. The drag drives a
 * synthetic attitude flow that the camera consumes exactly like a real sensor,
 * so the shutter and poses come from the same code path as a gyro phone.
 */
@Composable
fun DebugHarnessCameraScreen(
    onSphereReady: (StitchedSphere, RestitchOffer?) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler { onBack() }

    val yawOffset = remember { mutableFloatStateOf(0f) }
    val pitchOffset = remember { mutableFloatStateOf(0f) }
    val orientationFlow = remember {
        MutableStateFlow(
            OrientationData(
                accuracy = OrientationAccuracy.High,
                timestampNanos = SystemClock.elapsedRealtimeNanos(),
                isGyroAssisted = false,
            ),
        )
    }

    LaunchedEffect(yawOffset.floatValue, pitchOffset.floatValue) {
        orientationFlow.value = OrientationData(
            yawDegrees = normalizeDegrees(yawOffset.floatValue),
            pitchDegrees = max(-90f, min(90f, pitchOffset.floatValue)),
            rollDegrees = 0f,
            accuracy = OrientationAccuracy.High,
            timestampNanos = SystemClock.elapsedRealtimeNanos(),
            isGyroAssisted = false,
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectDragGestures { _, dragAmount ->
                    yawOffset.floatValue += dragAmount.x * TOUCH_YAW_SCALE
                    pitchOffset.floatValue += dragAmount.y * TOUCH_PITCH_SCALE
                }
            },
    ) {
        PhotoSphereCameraScreen(
            onSphereReady = onSphereReady,
            debugOrientationFlow = orientationFlow,
        )
    }
}

/** Degrees of yaw per pixel dragged. A full screen swipe turns about 90 degrees. */
private const val TOUCH_YAW_SCALE = 0.16f

/** Degrees of pitch per pixel dragged, with downward drag aiming down. */
private const val TOUCH_PITCH_SCALE = 0.12f
