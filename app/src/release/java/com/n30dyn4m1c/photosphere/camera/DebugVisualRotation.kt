package com.n30dyn4m1c.photosphere.camera

import android.graphics.Bitmap

/**
 * Release no-op. The real ORB and homography rotation estimator lives in the
 * debug source set; release never runs visual pose estimation from preview
 * frames.
 */
internal class DebugVisualRotation {
    data class Delta(val yawDegrees: Float, val pitchDegrees: Float, val inliers: Int)

    fun reset() = Unit

    fun estimate(bitmap: Bitmap): Delta? = null
}
