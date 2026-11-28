package com.n30dyn4m1c.photosphere.camera

import android.graphics.Bitmap
import com.n30dyn4m1c.photosphere.util.Logging
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.CvType
import org.opencv.core.DMatch
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.features2d.DescriptorMatcher
import org.opencv.features2d.ORB
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.tan

/**
 * Debug-only relative camera rotation from image content, with no IMU.
 *
 * ORB matches between consecutive frames, RANSAC fits a homography, and the
 * rotation part is read back as a small yaw/pitch delta. The app's existing
 * pose refiner does the same job for finished captures; this is the live,
 * lightweight version used as an aim aid on phones without a gyroscope.
 */
internal class DebugVisualRotation {

    data class Delta(val yawDegrees: Float, val pitchDegrees: Float, val inliers: Int)

    private val orb = ORB.create(MAX_FEATURES)
    private val matcher = DescriptorMatcher.create(DescriptorMatcher.BRUTEFORCE_HAMMING)
    private var previousGray: Mat? = null
    private var previousKeypoints: MatOfKeyPoint? = null
    private var previousDescriptors = Mat()

    fun reset() {
        previousGray?.release()
        previousKeypoints?.release()
        previousDescriptors.release()
        previousGray = null
        previousKeypoints = null
        previousDescriptors = Mat()
    }

    fun estimate(bitmap: Bitmap): Delta? {
        val rgba = Mat()
        val gray = Mat()
        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_BGRA2GRAY)
            val keypoints = MatOfKeyPoint()
            val descriptors = Mat()
            orb.detectAndCompute(gray, Mat(), keypoints, descriptors)

            val previous = previousKeypoints
            if (previousDescriptors.empty() || previous == null || descriptors.empty()) {
                store(gray, keypoints, descriptors)
                return null
            }

            val knn = mutableListOf<MatOfDMatch>()
            matcher.knnMatch(descriptors, previousDescriptors, knn, 2)
            val currentPoints = keypoints.toArray()
            val previousPoints = previous.toArray()
            val good = mutableListOf<DMatch>()
            knn.forEach { matchesForOnePoint ->
                val pair = matchesForOnePoint.toArray()
                if (pair.size != 2) return@forEach
                if (pair[0].distance >= RATIO * pair[1].distance) return@forEach
                if (pair[0].queryIdx >= currentPoints.size ||
                    pair[0].trainIdx >= previousPoints.size
                ) return@forEach
                good += pair[0]
            }
            knn.forEach { it.release() }
            if (good.size < MIN_INLIERS) {
                store(gray, keypoints, descriptors)
                return null
            }

            val from = MatOfPoint2f(*good.map { currentPoints[it.queryIdx].pt }.toTypedArray())
            val to = MatOfPoint2f(*good.map { previousPoints[it.trainIdx].pt }.toTypedArray())
            val homography = Calib3d.findHomography(from, to, Calib3d.RANSAC, RANSAC_PIXELS)
            from.release(); to.release()
            if (homography.empty()) {
                store(gray, keypoints, descriptors)
                return null
            }

            val delta = rotationFromHomography(homography, bitmap.width, bitmap.height, good.size)
            homography.release()
            store(gray, keypoints, descriptors)
            return delta
        } finally {
            rgba.release()
            gray.release()
        }
    }

    private fun rotationFromHomography(
        homography: Mat,
        width: Int,
        height: Int,
        inliers: Int,
    ): Delta? {
        val focal = max(width, height) / (2.0 * tan(Math.toRadians(ASSUMED_FOV / 2.0)))
        val intrinsics = Mat.eye(3, 3, CvType.CV_64F)
        intrinsics.put(0, 0, focal, 0.0, width / 2.0)
        intrinsics.put(1, 0, 0.0, focal, height / 2.0)
        val inverse = intrinsics.inv()
        val rotation = inverse.mul(homography).mul(intrinsics)
        val rotationVector = Mat()
        return try {
            Calib3d.Rodrigues(rotation, rotationVector)
            val pitch = Math.toDegrees(rotationVector.get(0, 0)[0]).toFloat()
            val yaw = Math.toDegrees(rotationVector.get(1, 0)[0]).toFloat()
            Delta(yaw, pitch, inliers)
        } catch (e: Exception) {
            Logging.w("Debug visual rotation rejected a degenerate homography", e)
            null
        } finally {
            intrinsics.release(); inverse.release(); rotation.release(); rotationVector.release()
        }
    }

    private fun store(gray: Mat, keypoints: MatOfKeyPoint, descriptors: Mat) {
        previousGray?.release()
        previousKeypoints?.release()
        previousDescriptors.release()
        previousGray = gray.clone()
        previousKeypoints = MatOfKeyPoint(*keypoints.toArray())
        previousDescriptors = descriptors.clone()
    }

    companion object {
        private const val MAX_FEATURES = 600
        private const val RATIO = 0.75f
        private const val MIN_INLIERS = 8
        private const val RANSAC_PIXELS = 3.0
        private const val ASSUMED_FOV = 70.0
    }
}
