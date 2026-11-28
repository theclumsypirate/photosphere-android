package com.n30dyn4m1c.photosphere.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorManager
import android.view.Surface
import com.n30dyn4m1c.photosphere.util.Logging
import kotlin.math.abs

/**
 * Debug-only attitude source for phones without a gyroscope.
 *
 * Instead of trusting the vendor's geomagnetic rotation vector, this fuses the
 * raw accelerometer and the uncalibrated magnetometer itself. The magnetometer
 * bias is removed locally, the field is gated before it is trusted, and the
 * pose is held when the phone is still. That avoids the slow drift toward a
 * bad compass heading that made the earlier simulation unusable.
 */
internal class DebugNoGyroFusion private constructor() {

    private val gravity = FloatArray(3)
    private val mag = FloatArray(3)
    private val bias = FloatArray(3)
    private val rotation = FloatArray(9)
    private val remapped = FloatArray(9)
    private val basisScratch = FloatArray(9)
    private val anglesScratch = FloatArray(3)

    private var haveGravity = false
    private var haveMag = false
    private var gatedUntilNanos = 0L
    private var lastPose: OrientationData? = null
    private var lastBiasX = 0f
    private var lastBiasY = 0f
    private var lastBiasZ = 0f

    fun onSensorChanged(
        event: SensorEvent,
        displayRotation: Int,
    ): OrientationData? {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val values = event.values
                if (!haveGravity) {
                    values.copyInto(gravity)
                    haveGravity = true
                } else {
                    for (i in 0..2) gravity[i] += ACCEL_ALPHA * (values[i] - gravity[i])
                }
            }
            Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> {
                val values = event.values
                if (values.size < 6) return lastPose
                if (!haveMag) {
                    values.copyInto(mag, 0, 0, 3)
                    values.copyInto(bias, 0, 3, 6)
                    lastBiasX = bias[0]; lastBiasY = bias[1]; lastBiasZ = bias[2]
                    haveMag = true
                } else {
                    for (i in 0..2) {
                        mag[i] += MAG_ALPHA * (values[i] - mag[i])
                        bias[i] += BIAS_ALPHA * (values[i + 3] - bias[i])
                    }
                }
                val biasJump = maxOf(
                    abs(bias[0] - lastBiasX),
                    abs(bias[1] - lastBiasY),
                    abs(bias[2] - lastBiasZ),
                )
                lastBiasX = bias[0]; lastBiasY = bias[1]; lastBiasZ = bias[2]

                val calibratedX = mag[0] - bias[0]
                val calibratedY = mag[1] - bias[1]
                val calibratedZ = mag[2] - bias[2]
                val field = kotlin.math.sqrt(
                    calibratedX * calibratedX + calibratedY * calibratedY + calibratedZ * calibratedZ,
                )
                if (field !in 20f..70f || biasJump > BIAS_JUMP_LIMIT ||
                    event.accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE
                ) {
                    gatedUntilNanos = event.timestamp + GATE_NANOS
                    return lastPose
                }
            }
            else -> return lastPose
        }

        if (!haveGravity || !haveMag) return lastPose
        if (event.timestamp < gatedUntilNanos) return lastPose

        if (!SensorManager.getRotationMatrix(rotation, null, gravity, mag)) return lastPose
        val axes = DisplayAxes.forDisplayRotation(
            if (displayRotation == -1) Surface.ROTATION_0 else displayRotation,
        )
        SensorManager.remapCoordinateSystem(rotation, axes.axisX, axes.axisY, remapped)
        val basis = cameraBasisMatrix(remapped, displayRotation, basisScratch)
        val angles = anglesFromCameraBasis(basis, anglesScratch)

        val yaw = normalizeDegrees(angles[0])
        val pitch = angles[1]
        val roll = angles[2]
        val previous = lastPose
        if (previous != null) {
            if (isStill(previous, yaw, pitch, roll)) return previous
            // An accel/magnetometer solution can flip by tens of degrees in one
            // sample when the phone moves or a magnet passes nearby. No real
            // pan happens that fast, so treat it as noise and hold the pose.
            val elapsedSeconds = ((event.timestamp - previous.timestampNanos) / 1_000_000_000.0)
                .coerceIn(0.02, 1.0)
            val maxChange = MAX_RATE_DEGREES_PER_SECOND * elapsedSeconds
            val change = maxOf(
                abs(normalizeDegrees(yaw - previous.yawDegrees)),
                abs(pitch - previous.pitchDegrees),
                abs(normalizeDegrees(roll - previous.rollDegrees)),
            )
            if (change > maxChange) {
                gatedUntilNanos = event.timestamp + GATE_NANOS
                return previous
            }
        }

        val pose = OrientationData(
            yawDegrees = yaw,
            pitchDegrees = pitch,
            rollDegrees = roll,
            accuracy = when (event.accuracy) {
                SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> OrientationAccuracy.High
                SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> OrientationAccuracy.Medium
                SensorManager.SENSOR_STATUS_ACCURACY_LOW -> OrientationAccuracy.Low
                else -> OrientationAccuracy.Unknown
            },
            timestampNanos = event.timestamp,
            cameraBasis = basis.copyOf(),
            isGyroAssisted = false,
        )
        lastPose = pose
        return pose
    }

    private fun isStill(previous: OrientationData, yaw: Float, pitch: Float, roll: Float): Boolean {
        return abs(normalizeDegrees(yaw - previous.yawDegrees)) < STILL_DEGREES &&
            abs(pitch - previous.pitchDegrees) < STILL_DEGREES &&
            abs(normalizeDegrees(roll - previous.rollDegrees)) < STILL_DEGREES
    }

    companion object {
        private const val ACCEL_ALPHA = 0.08f
        private const val MAG_ALPHA = 0.10f
        private const val BIAS_ALPHA = 0.05f
        private const val BIAS_JUMP_LIMIT = 2.5f
        private const val GATE_NANOS = 1_500_000_000L
        private const val STILL_DEGREES = 0.6f
        private const val MAX_RATE_DEGREES_PER_SECOND = 70f

        fun create(context: Context): DebugNoGyroFusion? {
            val manager = context.applicationContext.getSystemService(SensorManager::class.java)
                ?: return null
            if (manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null) return null
            if (manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null) return null
            if (manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED) == null) return null
            Logging.i("Debug no-gyro fusion: raw accel + uncalibrated magnetometer")
            return DebugNoGyroFusion()
        }
    }
}
