package com.n30dyn4m1c.photosphere.camera

import android.os.SystemClock
import com.n30dyn4m1c.photosphere.sensor.OrientationAccuracy
import com.n30dyn4m1c.photosphere.sensor.OrientationData
import com.n30dyn4m1c.photosphere.sensor.normalizeDegrees
import com.n30dyn4m1c.photosphere.stitching.CameraBasis
import com.n30dyn4m1c.photosphere.stitching.CameraPose
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Debug-only aim source that combines three inputs on a no-gyro phone.
 *
 * The base attitude comes from the raw accel/magnetometer fusion. Touch drag
 * adds a deliberate offset, and the visual estimator adds a small correction
 * from image content. Both offsets are re-anchored at every capture, so none
 * of them can accumulate into a wrong absolute heading.
 */
internal class DebugAimController {

    val flow = MutableStateFlow(OrientationData())

    private var baseYaw = 0f
    private var basePitch = 0f
    private var baseRoll = 0f
    private var touchYaw = 0f
    private var touchPitch = 0f
    private var visualYaw = 0f
    private var visualPitch = 0f
    private var haveBase = false
    private var anchored = false

    fun onBase(sample: OrientationData) {
        if (!sample.hasFix || anchored) return
        // Anchor once at the start. The raw accel/magnetometer solution keeps
        // drifting on this device, so following it would make later targets
        // unreachable. All aiming after this point is relative: touch plus the
        // visual estimator.
        baseYaw = sample.yawDegrees
        basePitch = sample.pitchDegrees
        baseRoll = sample.rollDegrees
        anchored = true
        haveBase = true
        publish(sample.accuracy)
    }

    fun onTouch(dx: Float, dy: Float) {
        touchYaw = normalizeDegrees(touchYaw + dx * TOUCH_YAW_SCALE)
        touchPitch = (touchPitch + dy * TOUCH_PITCH_SCALE).coerceIn(-90f, 90f)
        visualYaw = 0f
        visualPitch = 0f
        publish(OrientationAccuracy.High)
    }

    fun onVisual(delta: DebugVisualRotation.Delta) {
        visualYaw = (visualYaw + delta.yawDegrees * VISUAL_GAIN).coerceIn(-MAX_VISUAL, MAX_VISUAL)
        visualPitch = (visualPitch + delta.pitchDegrees * VISUAL_GAIN).coerceIn(-MAX_VISUAL, MAX_VISUAL)
        publish(OrientationAccuracy.High)
    }

    /** Called when a frame lands: the visual aid is relative to that moment. */
    fun onCaptured() {
        visualYaw = 0f
        visualPitch = 0f
    }

    private fun publish(accuracy: OrientationAccuracy) {
        if (!haveBase) return
        val yaw = normalizeDegrees(baseYaw + touchYaw + visualYaw)
        val pitch = (basePitch + touchPitch + visualPitch).coerceIn(-90f, 90f)
        val roll = baseRoll
        val basis = CameraBasis.of(CameraPose(yaw, pitch, roll))
            .toRotationMatrix()
            .map { it.toFloat() }
            .toFloatArray()
        flow.value = OrientationData(
            yawDegrees = yaw,
            pitchDegrees = pitch,
            rollDegrees = roll,
            accuracy = accuracy,
            timestampNanos = SystemClock.elapsedRealtimeNanos(),
            cameraBasis = basis,
            isGyroAssisted = false,
        )
    }

    companion object {
        private const val TOUCH_YAW_SCALE = 0.16f
        private const val TOUCH_PITCH_SCALE = 0.12f
        private const val VISUAL_GAIN = 0.25f
        private const val MAX_VISUAL = 8f
    }
}
