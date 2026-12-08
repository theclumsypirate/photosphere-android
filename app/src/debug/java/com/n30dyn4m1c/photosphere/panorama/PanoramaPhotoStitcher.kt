package com.n30dyn4m1c.photosphere.panorama

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.n30dyn4m1c.photosphere.stitching.StitchProgress
import com.n30dyn4m1c.photosphere.stitching.StitchStage
import com.n30dyn4m1c.photosphere.util.Logging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgproc.Imgproc
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Result of one debug panorama run. */
internal class PanoramaStitchResult(
    val bitmap: Bitmap,
    val projection: PanoramaProjection,
    val diagnostics: String,
)

/**
 * Panorama stitching for arbitrary phone photos, debug only.
 *
 * The classic pipeline: SIFT matches between consecutive frames, a RANSAC
 * homography per pair, the homography turned into a rotation, the rotations
 * chained onto the first frame and re-centred on their mean, then every frame
 * projected onto a cylinder (or sphere) and blended.
 *
 * The projection itself is AnyStitch's, ported in [PanoramaGeometry]. What is
 * missing is AnyStitch's generative stage: the FLUX diffusion model that
 * invents the pixels a moving camera fails to cover. That model is several
 * gigabytes and needs a GPU, so it cannot ship in an APK. Rotation-only
 * panoramas do not need it, because the overlap is total; photos taken while
 * walking will show parallax seams, and the diagnostics say so.
 *
 * Nothing here is reachable from a release build: the file lives in the debug
 * source set and the import screen only offers it behind BuildConfig.DEBUG.
 */
internal object PanoramaPhotoStitcher {

    /** Most frames one debug run accepts. */
    const val MAX_FRAMES = 24

    /** Fewest frames a panorama can be made from. */
    const val MIN_FRAMES = 2

    /** Cap on the output canvas, so a full sweep cannot exhaust the heap. */
    private const val MAX_OUTPUT_PIXELS = 4_000_000

    /** Above this many frames the inputs are read smaller. */
    private const val MANY_FRAMES = 6

    private const val RATIO_TEST = 0.75f
    private const val RANSAC_PIXELS = 3.0
    private const val MIN_INLIERS = 12
    private const val MIN_MATCHES = 20

    /** Below this, a pair gets the identity rotation and a warning. */
    private const val MAX_PLAUSIBLE_ANGLE = 120.0

    suspend fun stitch(
        files: List<File>,
        projection: PanoramaProjection,
        horizontalFovDegrees: Float?,
        onProgress: (StitchProgress) -> Unit = {},
    ): PanoramaStitchResult = withContext(Dispatchers.Default) {
        require(files.size >= MIN_FRAMES) { "Need at least $MIN_FRAMES photos" }
        require(files.size <= MAX_FRAMES) { "At most $MAX_FRAMES photos in debug" }
        val started = System.currentTimeMillis()
        val notes = mutableListOf<String>()

        val maxEdge = when {
            files.size <= MANY_FRAMES -> 1024
            files.size <= 12 -> 896
            else -> 768
        }
        val fov = horizontalFovDegrees?.toDouble()
            ?: estimateHorizontalFov(files)
        notes += "FOV: ${"%.1f".format(fov)} deg"

        // Reading.
        onProgress(StitchProgress(StitchStage.Reading, 0, files.size))
        val images = ArrayList<Frame>(files.size)
        files.forEachIndexed { index, file ->
            coroutineContext.ensureActive()
            val image = decode(file, maxEdge)
            if (image == null) {
                notes += "Could not read ${file.name}"
            } else {
                images += image
            }
            onProgress(StitchProgress(StitchStage.Reading, index + 1, files.size))
        }
        require(images.size >= MIN_FRAMES) { "Need at least $MIN_FRAMES readable photos" }

        val baseWidth = images[0].width
        val baseHeight = images[0].height
        // Same lens, same horizontal field of view. Frames can still differ in
        // size after EXIF orientation, so each one gets its own focal in pixels.
        val viewFocals = images.map {
            PanoramaGeometry.focalFromFieldOfView(it.width, fov)
        }
        val renderFocalBase = viewFocals[0]
        notes += "Working size: $baseWidth x $baseHeight"
        notes += "Focal: ${"%.1f".format(renderFocalBase)} px"

        // Matching, one pair at a time, chained onto the first frame.
        onProgress(StitchProgress(StitchStage.Refining, 0, images.size - 1))
        val rotations = ArrayList<DoubleArray>(images.size)
        rotations += PanoramaGeometry.identity()
        val pairs = mutableListOf<String>()
        for (i in 1 until images.size) {
            coroutineContext.ensureActive()
            val previous = images[i - 1]
            val next = images[i]
            val estimate = estimateRotation(
                previous = previous,
                next = next,
                previousFocal = viewFocals[i - 1],
                nextFocal = viewFocals[i],
            )
            val step = if (estimate.usable) estimate.rotation
            else PanoramaGeometry.identity()
            if (!estimate.usable) {
                notes += "Pair ${i - 1}->$i rejected: ${estimate.matches} matches, " +
                    "${estimate.inliers} inliers"
            }
            pairs += "p${i - 1}->$i: ${estimate.matches}/${estimate.inliers} " +
                "inl ${"%.1f".format(estimate.angleDegrees)} deg"
            rotations += PanoramaGeometry.multiply(rotations.last(), step)
            onProgress(StitchProgress(StitchStage.Refining, i, images.size - 1))
        }

        // Centre the sweep on its mean orientation, so a wide panorama does not
        // straddle the wrap at 180 degrees.
        val mean = PanoramaGeometry.meanRotation(rotations)
        val meanInverse = PanoramaGeometry.transpose(mean)
        for (i in rotations.indices) {
            rotations[i] = PanoramaGeometry.multiply(meanInverse, rotations[i])
        }
        val views = images.mapIndexed { index, image ->
            PanoView(
                rotation = rotations[index],
                width = image.width,
                height = image.height,
                focalX = viewFocals[index],
                focalY = viewFocals[index],
                centerX = image.width / 2.0,
                centerY = image.height / 2.0,
            )
        }

        // Canvas, then a second pass at reduced resolution if it is huge.
        var scale = 1.0
        var renderFocal = renderFocalBase
        var bounds = PanoramaGeometry.canvasBounds(
            projection, views, renderFocal, renderFocal,
        )
        val pixels = bounds.width.toLong() * bounds.height.toLong()
        if (pixels > MAX_OUTPUT_PIXELS) {
            scale = sqrt(MAX_OUTPUT_PIXELS.toDouble() / pixels.toDouble())
            renderFocal = renderFocalBase * scale
            bounds = PanoramaGeometry.canvasBounds(
                projection, views, renderFocal, renderFocal,
            )
            notes += "Output scaled to ${"%.2f".format(scale)} to fit the heap"
        }
        val outWidth = bounds.width
        val outHeight = bounds.height
        notes += "Canvas: $outWidth x $outHeight (${projection.label})"
        notes += "Pairs: ${pairs.joinToString(" | ")}"

        // Warp, gain and blend.
        val total = FloatArray(outWidth * outHeight * 3)
        val weight = FloatArray(outWidth * outHeight)
        val gains = DoubleArray(images.size) { 1.0 }
        val originX = renderFocal * PI - bounds.left
        val originY = renderFocal * PI / 2.0 - bounds.top

        val mapX = Mat(outHeight, outWidth, CvType.CV_32F)
        val mapY = Mat(outHeight, outWidth, CvType.CV_32F)
        val mapXValues = FloatArray(outWidth * outHeight)
        val mapYValues = FloatArray(outWidth * outHeight)
        val mask = Mat()
        val warped = Mat()
        val warpedFloat = Mat()
        onProgress(StitchProgress(StitchStage.Stitching, 0, images.size))

        try {
            for (index in images.indices) {
                coroutineContext.ensureActive()
                PanoramaGeometry.inverseMap(
                    projection = projection,
                    view = views[index],
                    focal = renderFocal,
                    originX = originX,
                    originY = originY,
                    width = outWidth,
                    height = outHeight,
                    mapX = mapXValues,
                    mapY = mapYValues,
                )
                mapX.put(0, 0, mapXValues)
                mapY.put(0, 0, mapYValues)
                // A per-frame mask, so a set with mixed sizes is not clipped.
                val maskSource = Mat(images[index].height, images[index].width,
                    CvType.CV_8U)
                maskSource.setTo(org.opencv.core.Scalar(255.0))
                try {
                    Imgproc.remap(images[index].mat, warped, mapX, mapY,
                        Imgproc.INTER_LINEAR)
                    Imgproc.remap(maskSource, mask, mapX, mapY,
                        Imgproc.INTER_NEAREST)
                } finally {
                    maskSource.release()
                }
                // The blend accumulates floats; remap keeps the source depth.
                warped.convertTo(warpedFloat, CvType.CV_32F)

                val (gain, estimated) = estimateGain(index, warpedFloat, mask,
                    total, weight, outWidth, outHeight)
                gains[index] = gain
                if (index > 0 && !estimated) {
                    notes += "Frame $index: no overlap to measure gain"
                }
                accumulate(warpedFloat, mask, gain, total, weight, outWidth,
                    outHeight)
                onProgress(StitchProgress(StitchStage.Stitching, index + 1,
                    images.size))
            }
        } finally {
            warpedFloat.release()
            warped.release()
            mask.release()
            mapX.release()
            mapY.release()
            // Release the decoded frames here too, so an aborted run does not
            // hold native buffers until the process dies.
            images.forEach { it.mat.release() }
        }

        onProgress(StitchProgress(StitchStage.Projecting))
        val bitmap = toBitmap(total, weight, outWidth, outHeight)
        val coverage = coveredFraction(weight)
        notes += "Gains: ${gains.joinToString(", ") { "%.3f".format(it) }}"
        notes += "Coverage: ${"%.1f".format(coverage * 100)}%"
        notes += "Time: ${(System.currentTimeMillis() - started) / 1000.0} s"
        notes += "Generative fill: off (no FLUX model on device)"

        Logging.i("Panorama stitch done: $outWidth x $outHeight, ${files.size} photos")
        PanoramaStitchResult(
            bitmap = bitmap,
            projection = projection,
            diagnostics = notes.joinToString("\n"),
        )
    }

    private class Frame(val mat: Mat, val width: Int, val height: Int)

    private class RotationEstimate(
        val rotation: DoubleArray,
        val matches: Int,
        val inliers: Int,
        val angleDegrees: Double,
        val usable: Boolean,
    )

    private fun estimateRotation(
        previous: Frame,
        next: Frame,
        previousFocal: Double,
        nextFocal: Double,
    ): RotationEstimate {
        val keypointsPrevious = MatOfKeyPoint()
        val keypointsNext = MatOfKeyPoint()
        val descriptorsPrevious = Mat()
        val descriptorsNext = Mat()
        val grayPrevious = Mat()
        val grayNext = Mat()
        var matches = 0
        var inliers = 0
        try {
            Imgproc.cvtColor(previous.mat, grayPrevious, Imgproc.COLOR_RGB2GRAY)
            Imgproc.cvtColor(next.mat, grayNext, Imgproc.COLOR_RGB2GRAY)
            val sift = SIFT.create(4000)
            val noMask = Mat()
            try {
                sift.detectAndCompute(grayPrevious, noMask, keypointsPrevious,
                    descriptorsPrevious)
                sift.detectAndCompute(grayNext, noMask, keypointsNext,
                    descriptorsNext)
            } finally {
                noMask.release()
            }
            if (descriptorsPrevious.empty() || descriptorsNext.empty()) {
                return RotationEstimate(PanoramaGeometry.identity(), 0, 0, 0.0,
                    false)
            }
            val knn = mutableListOf<MatOfDMatch>()
            BFMatcher.create(Core.NORM_L2).knnMatch(descriptorsNext,
                descriptorsPrevious, knn, 2)
            val previousPoints = keypointsPrevious.toArray()
            val nextPoints = keypointsNext.toArray()
            val source = ArrayList<Point>()
            val destination = ArrayList<Point>()
            for (pair in knn) {
                val all = pair.toArray()
                if (all.size < 2) continue
                val best = all[0]
                val second = all[1]
                if (best.distance >= RATIO_TEST * second.distance) continue
                if (best.trainIdx >= previousPoints.size ||
                    best.queryIdx >= nextPoints.size
                ) continue
                source += nextPoints[best.queryIdx].pt
                destination += previousPoints[best.trainIdx].pt
            }
            matches = source.size
            if (matches < MIN_MATCHES) {
                return RotationEstimate(PanoramaGeometry.identity(), matches, 0,
                    0.0, false)
            }
            val sourceMat = MatOfPoint2f(*source.toTypedArray())
            val destinationMat = MatOfPoint2f(*destination.toTypedArray())
            val inlierMask = Mat()
            val homography = Calib3d.findHomography(
                sourceMat, destinationMat, Calib3d.RANSAC, RANSAC_PIXELS,
                inlierMask,
            )
            inliers = Core.countNonZero(inlierMask)
            inlierMask.release()
            sourceMat.release()
            destinationMat.release()
            if (homography == null || homography.empty()) {
                return RotationEstimate(PanoramaGeometry.identity(), matches,
                    inliers, 0.0, false)
            }
            val values = DoubleArray(9)
            homography.get(0, 0, values)
            homography.release()
            if (abs(values[8]) < 1e-9) {
                return RotationEstimate(PanoramaGeometry.identity(), matches,
                    inliers, 0.0, false)
            }
            val rotation = PanoramaGeometry.rotationFromHomography(
                homography = values,
                previousFocalX = previousFocal,
                previousFocalY = previousFocal,
                previousCenterX = previous.width / 2.0,
                previousCenterY = previous.height / 2.0,
                nextFocalX = nextFocal,
                nextFocalY = nextFocal,
                nextCenterX = next.width / 2.0,
                nextCenterY = next.height / 2.0,
            )
            val angle = PanoramaGeometry.angleDegrees(rotation)
            val usable = inliers >= MIN_INLIERS && angle <= MAX_PLAUSIBLE_ANGLE
            return RotationEstimate(rotation, matches, inliers, angle, usable)
        } catch (error: Throwable) {
            Logging.w("Panorama pair matching failed", error)
            return RotationEstimate(PanoramaGeometry.identity(), matches, inliers,
                0.0, false)
        } finally {
            grayPrevious.release()
            grayNext.release()
            keypointsPrevious.release()
            keypointsNext.release()
            descriptorsPrevious.release()
            descriptorsNext.release()
        }
    }

    private fun estimateGain(
        index: Int,
        warped: Mat,
        mask: Mat,
        total: FloatArray,
        weight: FloatArray,
        width: Int,
        height: Int,
    ): Pair<Double, Boolean> {
        if (index == 0) return Pair(1.0, true)
        // The overlap is where this frame has pixels and the canvas already has
        // a confident value. Interior pixels only, so the frame border does not
        // skew the ratio.
        val pixels = FloatArray(warped.total().toInt() * 3)
        warped.get(0, 0, pixels)
        val maskBytes = ByteArray(mask.total().toInt())
        mask.get(0, 0, maskBytes)
        var canvasSum = 0.0
        var frameSum = 0.0
        var count = 0
        val stride = 3
        for (i in 0 until width * height) {
            if (maskBytes[i].toInt() == 0) continue
            val w = weight[i]
            if (w <= 1.0f) continue
            // Skip pixels close to the frame border by testing the neighbours.
            if (!interior(maskBytes, width, height, i)) continue
            val o = i * stride
            frameSum += pixels[o] + pixels[o + 1] + pixels[o + 2]
            canvasSum += (total[o] + total[o + 1] + total[o + 2]) / w
            count++
        }
        if (count < 500) return Pair(1.0, false)
        // Both sums are over the three channels, so divide both by count * 3
        // before comparing them, or the ratio comes out three times too big.
        val canvasMean = canvasSum / (count * 3.0)
        val frameMean = max(frameSum / (count * 3.0), 1e-3)
        return Pair((canvasMean / frameMean).coerceIn(0.5, 2.0), true)
    }

    private fun interior(mask: ByteArray, width: Int, height: Int, index: Int): Boolean {
        val x = index % width
        val y = index / width
        if (x < 2 || y < 2 || x >= width - 2 || y >= height - 2) return false
        return mask[index - 1].toInt() != 0 && mask[index + 1].toInt() != 0 &&
            mask[index - width].toInt() != 0 && mask[index + width].toInt() != 0
    }

    private fun accumulate(
        warped: Mat,
        mask: Mat,
        gain: Double,
        total: FloatArray,
        weight: FloatArray,
        width: Int,
        height: Int,
    ) {
        val pixels = FloatArray(warped.total().toInt() * 3)
        warped.get(0, 0, pixels)
        val maskBytes = ByteArray(mask.total().toInt())
        mask.get(0, 0, maskBytes)
        val distance = Mat()
        val binary = Mat(mask.rows(), mask.cols(), CvType.CV_8U)
        try {
            Imgproc.threshold(mask, binary, 1.0, 255.0,
                Imgproc.THRESH_BINARY)
            Imgproc.distanceTransform(binary, distance, Imgproc.DIST_L2, 3)
            val distances = FloatArray(distance.total().toInt())
            distance.get(0, 0, distances)
            for (i in 0 until width * height) {
                if (maskBytes[i].toInt() == 0) continue
                val w = minOf(distances[i].toDouble(), 30.0)
                if (w <= 0.0) continue
                val o = i * 3
                total[o] = (total[o] + pixels[o] * gain * w).toFloat()
                total[o + 1] = (total[o + 1] + pixels[o + 1] * gain * w).toFloat()
                total[o + 2] = (total[o + 2] + pixels[o + 2] * gain * w).toFloat()
                weight[i] = (weight[i] + w).toFloat()
            }
        } finally {
            distance.release()
            binary.release()
        }
    }

    private fun toBitmap(
        total: FloatArray,
        weight: FloatArray,
        width: Int,
        height: Int,
    ): Bitmap {
        val pixels = IntArray(width * height)
        for (i in pixels.indices) {
            val w = weight[i]
            if (w <= 1e-6f) {
                pixels[i] = 0xFF000000.toInt()
                continue
            }
            val o = i * 3
            val r = (total[o] / w).toInt().coerceIn(0, 255)
            val g = (total[o + 1] / w).toInt().coerceIn(0, 255)
            val b = (total[o + 2] / w).toInt().coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun coveredFraction(weight: FloatArray): Double {
        var covered = 0
        for (w in weight) if (w > 1e-6f) covered++
        return covered.toDouble() / weight.size
    }

    /**
     * Decodes one photo to RGB, upright, with the long edge under [maxEdge].
     *
     * The EXIF rotation matters: a phone writes the sensor orientation into the
     * file, and a panorama built from rotated frames is gibberish.
     */
    private fun decode(file: File, maxEdge: Int): Frame? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, options)
            ?: return null
        val upright = applyExifRotation(file, decoded)
        val rgba = Mat()
        Utils.bitmapToMat(upright, rgba)
        val rgb = Mat()
        Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
        rgba.release()
        val longEdge = max(rgb.cols(), rgb.rows())
        val scaled = if (longEdge > maxEdge) {
            val ratio = maxEdge.toDouble() / longEdge
            val resized = Mat()
            Imgproc.resize(rgb, resized,
                org.opencv.core.Size(rgb.cols() * ratio, rgb.rows() * ratio),
                0.0, 0.0, Imgproc.INTER_AREA)
            rgb.release()
            resized
        } else {
            rgb
        }
        if (upright !== decoded) upright.recycle()
        decoded.recycle()
        Frame(scaled, scaled.cols(), scaled.rows())
    } catch (error: Throwable) {
        Logging.w("Panorama could not decode ${file.name}", error)
        null
    }

    private fun applyExifRotation(file: File, bitmap: Bitmap): Bitmap {
        val orientation = try {
            ExifInterface(file.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL)
        } catch (error: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height,
            matrix, true)
    }

    /**
     * Horizontal field of view from the 35 mm equivalent focal length.
     *
     * Foreign photos usually carry it. Without EXIF, the debug default is 65
     * degrees, which is close to most phone main cameras at 1x.
     */
    private fun estimateHorizontalFov(files: List<File>): Double {
        val estimates = files.mapNotNull { file ->
            runCatching {
                val exif = ExifInterface(file.absolutePath)
                val equivalent = exif.getAttributeDouble(
                    ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0.0,
                )
                if (equivalent <= 1.0) return@runCatching null
                val storedLandscape = exif.getAttributeInt(
                    ExifInterface.TAG_PIXEL_X_DIMENSION, 4,
                ) >= exif.getAttributeInt(
                    ExifInterface.TAG_PIXEL_Y_DIMENSION, 3,
                )
                // A quarter turn swaps the stored width into the upright
                // height, so the upright horizontal edge is the sensor's
                // short one for portrait photos.
                val orientation = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
                val swaps = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                    orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                    orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                    orientation == ExifInterface.ORIENTATION_TRANSVERSE
                val uprightLandscape = storedLandscape != swaps
                val sensor = if (uprightLandscape) 36.0 else 24.0
                Math.toDegrees(2.0 * kotlin.math.atan(sensor / (2.0 * equivalent)))
            }.getOrNull()
        }.filter { it in 20.0..120.0 }
        if (estimates.isEmpty()) return 65.0
        estimates.sort()
        return estimates[estimates.size / 2]
    }
}
