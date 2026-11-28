package com.n30dyn4m1c.photosphere.harness

import android.graphics.BitmapFactory
import com.n30dyn4m1c.photosphere.camera.DebugVisualRotation
import java.io.File
import kotlin.math.abs

/**
 * Debug-only visual motion report.
 *
 * Runs the ORB and homography estimator over consecutive saved frames so a
 * no-gyro capture can be checked for camera rotation measured from image
 * content alone. No result is written back into the stitch, this is diagnostics.
 */
internal object DebugVisualMotionDiagnostics {

    fun report(files: List<File>): String {
        val estimator = DebugVisualRotation()
        val deltas = mutableListOf<DebugVisualRotation.Delta>()
        files.take(MAX_FRAMES).forEach { file ->
            val options = BitmapFactory.Options().apply { inSampleSize = SAMPLE }
            val bitmap = BitmapFactory.decodeFile(file.path, options) ?: return@forEach
            estimator.estimate(bitmap)?.let { deltas += it }
            bitmap.recycle()
        }
        estimator.reset()
        if (deltas.isEmpty()) return "Visual motion: no feature matches, scene may be featureless"

        val medianYaw = median(deltas.map { abs(it.yawDegrees) })
        val medianPitch = median(deltas.map { abs(it.pitchDegrees) })
        val minInliers = deltas.minOf { it.inliers }
        return "Visual motion (no gyro): ${deltas.size} pairs, median yaw %.1f deg, pitch %.1f deg, min inliers %d"
            .format(medianYaw, medianPitch, minInliers)
    }

    private fun median(values: List<Float>): Float {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private const val MAX_FRAMES = 16
    private const val SAMPLE = 4
}
