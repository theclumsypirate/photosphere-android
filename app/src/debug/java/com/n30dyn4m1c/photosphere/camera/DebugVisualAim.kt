package com.n30dyn4m1c.photosphere.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.n30dyn4m1c.photosphere.util.Logging
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Debug-only live visual aim channel.
 *
 * A small ImageAnalysis stream feeds the ORB/homography estimator. Only frames
 * with enough inliers move the reticle, and only by a capped relative amount.
 */
internal object DebugVisualAim {

    fun createAnalysis(onDelta: (DebugVisualRotation.Delta) -> Unit): ImageAnalysis {
        val estimator = DebugVisualRotation()
        val executor = Executors.newSingleThreadExecutor()
        return ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { analysis ->
                analysis.setAnalyzer(executor) { image ->
                    try {
                        val bitmap = image.toDebugBitmap() ?: return@setAnalyzer
                        estimator.estimate(bitmap)?.let(onDelta)
                        bitmap.recycle()
                    } finally {
                        image.close()
                    }
                }
            }
    }

    private fun ImageProxy.toDebugBitmap(): Bitmap? {
        if (format != ImageFormat.YUV_420_888 || planes.size < 3) return null
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val ySize = yPlane.rowStride * height
        val uvSize = uPlane.rowStride * (height / 2)
        val nv21 = ByteArray(ySize + uvSize)

        yPlane.buffer.rewind()
        for (row in 0 until height) {
            val rowStart = row * yPlane.rowStride
            yPlane.buffer.position(rowStart)
            yPlane.buffer.get(nv21, rowStart, minOf(width, yPlane.buffer.remaining()))
        }
        val uBytes = ByteArray(uvSize)
        val vBytes = ByteArray(uvSize)
        copyPlane(uPlane, uBytes, width / 2, height / 2)
        copyPlane(vPlane, vBytes, width / 2, height / 2)
        for (i in 0 until uvSize / 2) {
            nv21[ySize + i * 2] = vBytes[i * 2]
            nv21[ySize + i * 2 + 1] = uBytes[i * 2]
        }

        val image = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val output = ByteArrayOutputStream()
        return try {
            image.compressToJpeg(Rect(0, 0, width, height), 80, output)
            BitmapFactory.decodeByteArray(output.toByteArray(), 0, output.size())
        } catch (e: Exception) {
            Logging.w("Debug visual aim could not convert a preview frame", e)
            null
        }
    }

    private fun copyPlane(
        plane: ImageProxy.PlaneProxy,
        out: ByteArray,
        width: Int,
        height: Int,
    ) {
        plane.buffer.rewind()
        for (row in 0 until height) {
            plane.buffer.position(row * plane.rowStride)
            for (col in 0 until width) {
                out[row * width + col] = plane.buffer.get(plane.buffer.position() + col * plane.pixelStride)
            }
        }
    }
}
