package com.n30dyn4m1c.photosphere.panorama

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.n30dyn4m1c.photosphere.metadata.GPanoMetadata
import com.n30dyn4m1c.photosphere.stitching.StitchProgress
import com.n30dyn4m1c.photosphere.stitching.StitchStage
import com.n30dyn4m1c.photosphere.util.Logging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.KeyPoint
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
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

/** Result of one debug panorama run. */
internal class PanoramaStitchResult(
    val bitmap: Bitmap,
    val projection: PanoramaProjection,
    val diagnostics: String,
    /** GPano region for an equirectangular result; null for cylindrical. */
    val gpano: GPanoMetadata?,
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
    internal const val MAX_OUTPUT_PIXELS = 2_000_000

    /** Above this many frames the inputs are read smaller. */
    private const val MANY_FRAMES = 6

    private const val SIFT_FEATURES = 4000
    private const val RATIO_TEST = 0.75f
    private const val RANSAC_PIXELS = 3.0
    private const val MIN_INLIERS = 12
    private const val MIN_MATCHES = 20

    /** Below this, a pair gets the identity rotation and a warning. */
    private const val MAX_PLAUSIBLE_ANGLE = 120.0

    /** Used when no EXIF focal length can be read. */
    private const val DEFAULT_FOV = 65.0

    /** 35 mm full frame diagonal: the reference for the EXIF equivalent focal. */
    private const val FULL_FRAME_DIAGONAL_MM = 43.266615305567875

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

        // Reading.
        onProgress(StitchProgress(StitchStage.Reading, 0, files.size))
        val images = ArrayList<Frame>(files.size)
        val features = ArrayList<FrameFeatures?>(files.size)
        try {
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

            val explicitFov = horizontalFovDegrees?.toDouble()
            val estimatedFovs: List<Double?> = if (explicitFov == null) {
                images.map {
                    horizontalFovFromExif(it.file, it.width, it.height)
                }
            } else {
                List(images.size) { null }
            }
            val knownFovs = estimatedFovs.filterNotNull().sorted()
            val fallbackFov = knownFovs.getOrNull(knownFovs.size / 2) ?: DEFAULT_FOV
            val viewFovs = images.indices.map { index ->
                explicitFov ?: estimatedFovs[index] ?: fallbackFov
            }
            val viewFocals = images.indices.map { index ->
                PanoramaGeometry.focalFromFieldOfView(images[index].width, viewFovs[index])
            }
            val distinctFovs = viewFovs.distinct()
            notes += if (distinctFovs.size == 1) {
                "FOV: ${"%.1f".format(distinctFovs[0])} deg"
            } else {
                "FOV per frame: ${viewFovs.joinToString(", ") { "%.1f".format(it) }} deg"
            }

            // Matching. Extract features once per frame, then estimate the
            // rotation between every pair the panorama needs.
            onProgress(StitchProgress(StitchStage.Refining, 0, images.size))
            for (index in images.indices) {
                coroutineContext.ensureActive()
                features += detectFeatures(images[index])
            }

            fun pairEstimate(from: Int, to: Int): RotationEstimate {
                val previousFeatures = features[from]
                val nextFeatures = features[to]
                if (previousFeatures == null || nextFeatures == null) {
                    return RotationEstimate(PanoramaGeometry.identity(), 0, 0, 0.0,
                        false)
                }
                return estimateRotation(
                    previous = images[from],
                    next = images[to],
                    previousFeatures = previousFeatures,
                    nextFeatures = nextFeatures,
                    previousFocal = viewFocals[from],
                    nextFocal = viewFocals[to],
                )
            }

            val edges = mutableListOf<RotationEdge>()
            val pairs = mutableListOf<String>()
            var adjacentComplete = true
            onProgress(StitchProgress(StitchStage.Refining, 0, images.size - 1))
            for (i in 1 until images.size) {
                coroutineContext.ensureActive()
                val estimate = pairEstimate(i - 1, i)
                pairs += "p${i - 1}->$i: ${estimate.matches}/${estimate.inliers} " +
                    "inl ${"%.1f".format(estimate.angleDegrees)} deg"
                if (estimate.usable) {
                    edges += RotationEdge(i - 1, i, estimate)
                } else {
                    adjacentComplete = false
                    notes += "Pair ${i - 1}->$i rejected: ${estimate.matches} matches, " +
                        "${estimate.inliers} inliers"
                }
                onProgress(StitchProgress(StitchStage.Refining, i, images.size - 1))
            }

            // If picker order is not the sweep order, or one pair has no
            // overlap, look at every other pair to connect the frames. If the
            // adjacent chain is complete, only close the loop between the last
            // and first frame.
            var extraUsable = 0
            if (!adjacentComplete) {
                for (from in 0 until images.size) {
                    for (to in from + 2 until images.size) {
                        coroutineContext.ensureActive()
                        val estimate = pairEstimate(from, to)
                        if (estimate.usable) {
                            edges += RotationEdge(from, to, estimate)
                            extraUsable++
                        }
                    }
                }
            } else if (images.size > 2) {
                coroutineContext.ensureActive()
                val loopEstimate = pairEstimate(0, images.size - 1)
                if (loopEstimate.usable) {
                    edges += RotationEdge(0, images.size - 1, loopEstimate)
                    extraUsable = 1
                    notes += "Loop pair 0->${images.size - 1}: " +
                        "${loopEstimate.matches}/${loopEstimate.inliers} inliers, " +
                        "inl ${"%.1f".format(loopEstimate.angleDegrees)} deg"
                } else {
                    notes += "Loop pair 0->${images.size - 1} rejected: " +
                        "${loopEstimate.matches} matches, ${loopEstimate.inliers} inliers"
                }
            }
            if (!adjacentComplete && extraUsable > 0) {
                notes += "Extra usable pairs: $extraUsable"
            }

            // Keep the largest connected component of frames and build a
            // rotation for each from the root on the strongest edges.
            val neighbors = Array(images.size) { ArrayList<Int>() }
            for (edge in edges) {
                neighbors[edge.from] += edge.to
                neighbors[edge.to] += edge.from
            }
            val seen = BooleanArray(images.size)
            var component = emptyList<Int>()
            for (seed in images.indices) {
                if (seen[seed]) continue
                val stack = ArrayList<Int>()
                val found = ArrayList<Int>()
                stack += seed
                seen[seed] = true
                while (stack.isNotEmpty()) {
                    val node = stack.removeAt(stack.size - 1)
                    found += node
                    for (other in neighbors[node]) {
                        if (!seen[other]) {
                            seen[other] = true
                            stack += other
                        }
                    }
                }
                if (found.size > component.size ||
                    (found.size == component.size && 0 in found && 0 !in component)
                ) {
                    component = found
                }
            }
            component = component.sorted()
            require(component.size >= MIN_FRAMES) {
                "Need at least $MIN_FRAMES overlapping photos"
            }
            val inComponent = BooleanArray(images.size) { it in component }
            for (index in images.indices) {
                if (!inComponent[index]) {
                    notes += "Ignored frame $index: no usable overlap with the panorama"
                }
            }

            val root = component[0]
            val rotations = Array(images.size) { PanoramaGeometry.identity() }
            val reached = BooleanArray(images.size)
            reached[root] = true
            var reachedCount = 1
            while (reachedCount < component.size) {
                var chosen: RotationEdge? = null
                for (edge in edges) {
                    if (!inComponent[edge.from] || !inComponent[edge.to]) continue
                    if (reached[edge.from] == reached[edge.to]) continue
                    val current = chosen
                    if (current == null || edge.estimate.inliers > current.estimate.inliers) {
                        chosen = edge
                    }
                }
                val edge = chosen ?: break
                if (reached[edge.from]) {
                    rotations[edge.to] = PanoramaGeometry.multiply(
                        rotations[edge.from], edge.estimate.rotation)
                    reached[edge.to] = true
                } else {
                    rotations[edge.from] = PanoramaGeometry.multiply(
                        rotations[edge.to],
                        PanoramaGeometry.transpose(edge.estimate.rotation))
                    reached[edge.from] = true
                }
                reachedCount++
            }
            val active = component.filter { reached[it] }
            require(active.size >= MIN_FRAMES) {
                "Need at least $MIN_FRAMES overlapping photos"
            }

            // Distribute loop error over all usable edges, including the
            // first-to-last loop when it exists. A pure tree has zero motion.
            val loopMotion = refineRotations(rotations, edges, active, root, inComponent)
            var maxLoopResidual = 0.0
            for (edge in edges) {
                if (!inComponent[edge.from] || !inComponent[edge.to]) continue
                val predicted = PanoramaGeometry.multiply(
                    PanoramaGeometry.transpose(rotations[edge.from]),
                    rotations[edge.to],
                )
                val residual = PanoramaGeometry.angleDegrees(
                    PanoramaGeometry.multiply(
                        PanoramaGeometry.transpose(predicted),
                        edge.estimate.rotation,
                    )
                )
                if (residual > maxLoopResidual) maxLoopResidual = residual
            }
            notes += "Loop residual: ${"%.2f".format(maxLoopResidual)} deg max, " +
                "motion ${"%.3f".format(loopMotion)} deg"

            // Centre the sweep on its middle frame. The chordal mean becomes
            // near singular for sweeps around or past a full circle, while a
            // middle frame always gives a valid rotation and leaves the cut at
            // the end of the sweep. Picker order need not be sweep order, so
            // the middle is chosen from the estimated viewing directions, not
            // from the frame indices.
            val middleIndex = middleFrameIndex(active, rotations)
            val middleRotation = rotations[middleIndex]
            val centreInverse = PanoramaGeometry.transpose(middleRotation)
            for (index in active) {
                rotations[index] = PanoramaGeometry.multiply(
                    centreInverse, rotations[index])
            }

            val activeFrames = active.map { images[it] }
            val activeFocals = active.map { viewFocals[it] }
            val views = active.mapIndexed { position, index ->
                val image = images[index]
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
            val baseWidth = activeFrames[0].width
            val baseHeight = activeFrames[0].height
            val renderFocalBase = activeFocals[0]
            notes += "Working size: $baseWidth x $baseHeight"
            notes += "Focal: ${"%.1f".format(renderFocalBase)} px"
            if (active.size != images.size) {
                notes += "Frames used: ${active.size} of ${images.size}"
            }

            // Canvas, then a reduced pass if it is huge. The bounds are
            // rounded out to whole pixels, so use a small margin and verify
            // the result instead of assuming the new area is under the cap.
            var scale = 1.0
            var renderFocal = renderFocalBase
            var bounds = PanoramaGeometry.canvasBounds(
                projection, views, renderFocal, renderFocal,
            )
            var pixels = bounds.width.toLong() * bounds.height.toLong()
            if (pixels > MAX_OUTPUT_PIXELS) {
                var attempt = 0
                while (pixels > MAX_OUTPUT_PIXELS && attempt < 4) {
                    val factor = sqrt(MAX_OUTPUT_PIXELS.toDouble() / pixels.toDouble()) *
                        0.995
                    scale *= factor
                    renderFocal = renderFocalBase * scale
                    bounds = PanoramaGeometry.canvasBounds(
                        projection, views, renderFocal, renderFocal,
                    )
                    pixels = bounds.width.toLong() * bounds.height.toLong()
                    attempt++
                }
                notes += "Output scaled to ${"%.2f".format(scale)} to fit the heap"
            }
            val outWidth = bounds.width
            val outHeight = bounds.height
            notes += "Canvas: $outWidth x $outHeight (${projection.label})"
            notes += "Pairs: ${pairs.joinToString(" | ")}"

            // Warp, gain and blend. The work buffers are shared per frame so
            // full-canvas float arrays are not reallocated 24 times.
            val total = FloatArray(outWidth * outHeight * 3)
            val weight = FloatArray(outWidth * outHeight)
            val gains = DoubleArray(activeFrames.size) { 1.0 }
            val originX = renderFocal * PI - bounds.left
            val originY = renderFocal * PI / 2.0 - bounds.top
            val mapXValues = FloatArray(outWidth * outHeight)
            val mapYValues = FloatArray(outWidth * outHeight)
            val framePixels = FloatArray(outWidth * outHeight * 3)
            val frameMask = ByteArray(outWidth * outHeight)
            val frameDistances = FloatArray(outWidth * outHeight)
            var mapX: Mat? = null
            var mapY: Mat? = null
            var mask: Mat? = null
            var warped: Mat? = null
            var warpedFloat: Mat? = null
            onProgress(StitchProgress(StitchStage.Stitching, 0, activeFrames.size))

            try {
                val mapXMat = Mat(outHeight, outWidth, CvType.CV_32F)
                mapX = mapXMat
                val mapYMat = Mat(outHeight, outWidth, CvType.CV_32F)
                mapY = mapYMat
                val maskMat = Mat()
                mask = maskMat
                val warpedMat = Mat()
                warped = warpedMat
                val warpedFloatMat = Mat()
                warpedFloat = warpedFloatMat
                for (index in activeFrames.indices) {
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
                    mapXMat.put(0, 0, mapXValues)
                    mapYMat.put(0, 0, mapYValues)
                    // A per-frame mask, so a set with mixed sizes is not clipped.
                    val maskSource = Mat(activeFrames[index].height,
                        activeFrames[index].width, CvType.CV_8U)
                    try {
                        maskSource.setTo(org.opencv.core.Scalar(255.0))
                        Imgproc.remap(activeFrames[index].mat, warpedMat, mapXMat,
                            mapYMat, Imgproc.INTER_LINEAR)
                        Imgproc.remap(maskSource, maskMat, mapXMat, mapYMat,
                            Imgproc.INTER_NEAREST)
                    } finally {
                        maskSource.release()
                    }
                    // The blend accumulates floats; remap keeps the source depth.
                    warpedMat.convertTo(warpedFloatMat, CvType.CV_32F)

                    val (gain, estimated) = estimateGain(index, warpedFloatMat,
                        maskMat, total, weight, outWidth, outHeight,
                        framePixels, frameMask)
                    gains[index] = gain
                    if (index > 0 && !estimated) {
                        notes += "Frame $index: no overlap to measure gain"
                    }
                    accumulate(warpedFloatMat, maskMat, gain, total, weight,
                        outWidth, outHeight, framePixels, frameMask,
                        frameDistances)
                    onProgress(StitchProgress(StitchStage.Stitching, index + 1,
                        activeFrames.size))
                }
            } finally {
                warpedFloat?.release()
                warped?.release()
                mask?.release()
                mapX?.release()
                mapY?.release()
            }

            onProgress(StitchProgress(StitchStage.Projecting))
            val bitmap = toBitmap(total, weight, outWidth, outHeight)
            val coverage = coveredFraction(weight)
            val gpano = if (projection == PanoramaProjection.Equirectangular) {
                val fullWidth = max(outWidth, Math.round(2.0 * PI * renderFocal).toInt())
                val fullHeight = max(outHeight, Math.round(PI * renderFocal).toInt())
                val left = bounds.left.toInt().coerceIn(
                    0, (fullWidth - outWidth).coerceAtLeast(0))
                val top = bounds.top.toInt().coerceIn(
                    0, (fullHeight - outHeight).coerceAtLeast(0))
                GPanoMetadata(
                    fullPanoWidthPixels = fullWidth,
                    fullPanoHeightPixels = fullHeight,
                    croppedAreaImageWidthPixels = outWidth,
                    croppedAreaImageHeightPixels = outHeight,
                    croppedAreaLeftPixels = left,
                    croppedAreaTopPixels = top,
                )
            } else {
                null
            }
            notes += "Gains: ${gains.joinToString(", ") { "%.3f".format(it) }}"
            notes += "Coverage: ${"%.1f".format(coverage * 100)}%"
            notes += "Time: ${(System.currentTimeMillis() - started) / 1000.0} s"
            notes += "Generative fill: off (no FLUX model on device)"

            Logging.i("Panorama stitch done: $outWidth x $outHeight, " +
                "${activeFrames.size} photos")
            PanoramaStitchResult(
                bitmap = bitmap,
                projection = projection,
                diagnostics = notes.joinToString("\n"),
                gpano = gpano,
            )
        } finally {
            features.forEach { it?.descriptors?.release() }
            images.forEach { it.mat.release() }
        }
    }

    private class Frame(
        val file: File,
        val mat: Mat,
        val width: Int,
        val height: Int,
    )

    private class FrameFeatures(
        val points: Array<KeyPoint>,
        val descriptors: Mat,
    )

    private class RotationEstimate(
        val rotation: DoubleArray,
        val matches: Int,
        val inliers: Int,
        val angleDegrees: Double,
        val usable: Boolean,
    )

    private class RotationEdge(
        val from: Int,
        val to: Int,
        val estimate: RotationEstimate,
    )

    /**
     * The frame closest to the middle of the estimated sweep arc.
     *
     * Picker order can be arbitrary, so a frame index says nothing about where
     * a view sits along the arc. The optical axis of each view gives its
     * yaw and elevation; cutting the yaw circle at the largest empty gap puts
     * the covered arc in order, and the middle of that arc is the frame to
     * centre on. On a pure vertical tilt the yaw arc is just noise, so the
     * elevation is used instead. With a full circle any cut works, and the
     * largest gap still puts the centre opposite a natural seam.
     */
    private fun middleFrameIndex(
        active: List<Int>,
        rotations: Array<DoubleArray>,
    ): Int {
        val count = active.size
        if (count == 1) return active[0]
        val yaws = DoubleArray(count)
        val elevations = DoubleArray(count)
        for (position in 0 until count) {
            val r = rotations[active[position]]
            val x = r[2]
            val y = r[5]
            val z = r[8]
            yaws[position] = atan2(x, z)
            elevations[position] = atan2(y, sqrt(x * x + z * z))
        }
        val pitchMin = elevations.minOrNull() ?: 0.0
        val pitchMax = elevations.maxOrNull() ?: 0.0
        val pitchSpan = pitchMax - pitchMin

        val yawOrder = (0 until count).sortedBy { yaws[it] }
        var largestGap = -1.0
        var gapPosition = 0
        for (step in 0 until count) {
            val current = yaws[yawOrder[step]]
            val next = if (step + 1 < count) {
                yaws[yawOrder[step + 1]]
            } else {
                yaws[yawOrder[0]] + 2.0 * PI
            }
            val gap = next - current
            if (gap > largestGap) {
                largestGap = gap
                gapPosition = step
            }
        }
        val arc = 2.0 * PI - largestGap
        if (arc < Math.toRadians(15.0) && pitchSpan > arc) {
            var best = active[0]
            var bestDelta = Double.MAX_VALUE
            val target = (pitchMin + pitchMax) / 2.0
            for (position in 0 until count) {
                val delta = abs(elevations[position] - target)
                if (delta < bestDelta) {
                    bestDelta = delta
                    best = active[position]
                }
            }
            return best
        }

        val startPosition = (gapPosition + 1) % count
        val startYaw = yaws[yawOrder[startPosition]]
        val target = arc / 2.0
        var best = active[yawOrder[startPosition]]
        var bestDelta = Double.MAX_VALUE
        for (step in 0 until count) {
            val position = yawOrder[(startPosition + step) % count]
            var delta = yaws[position] - startYaw
            if (delta < 0.0) delta += 2.0 * PI
            if (delta > arc + 1e-9) delta = 0.0
            val distance = abs(delta - target)
            if (distance < bestDelta) {
                bestDelta = distance
                best = active[position]
            }
        }
        return best
    }

    /**
     * Averages the rotation each node gets from every incident edge until the
     * loop error stops moving. The root stays at identity. On a tree every
     * candidate already equals the current rotation, so nothing moves.
     */
    private fun refineRotations(
        rotations: Array<DoubleArray>,
        edges: List<RotationEdge>,
        component: List<Int>,
        root: Int,
        inComponent: BooleanArray,
        maxRounds: Int = 20,
    ): Double {
        var lastMovement = 0.0
        for (round in 0 until maxRounds) {
            val updated = arrayOfNulls<DoubleArray>(rotations.size)
            var movement = 0.0
            for (node in component) {
                if (node == root) continue
                val sum = DoubleArray(9)
                var count = 0
                for (edge in edges) {
                    if (!inComponent[edge.from] || !inComponent[edge.to]) continue
                    val candidate = when {
                        edge.from == node -> PanoramaGeometry.multiply(
                            rotations[edge.to],
                            PanoramaGeometry.transpose(edge.estimate.rotation),
                        )
                        edge.to == node -> PanoramaGeometry.multiply(
                            rotations[edge.from], edge.estimate.rotation)
                        else -> null
                    }
                    if (candidate != null) {
                        for (k in 0 until 9) sum[k] += candidate[k]
                        count++
                    }
                }
                if (count == 0) continue
                for (k in 0 until 9) sum[k] /= count
                val next = PanoramaGeometry.orthonormalize(sum)
                val change = PanoramaGeometry.angleDegrees(
                    PanoramaGeometry.multiply(
                        PanoramaGeometry.transpose(rotations[node]), next))
                if (change > movement) movement = change
                updated[node] = next
            }
            for (node in component) {
                val next = updated[node]
                if (next != null) rotations[node] = next
            }
            lastMovement = movement
            if (movement < 1e-4) break
        }
        return lastMovement
    }

    private fun detectFeatures(frame: Frame): FrameFeatures? {
        val gray = Mat()
        val keypoints = MatOfKeyPoint()
        val descriptors = Mat()
        val noMask = Mat()
        var sift: SIFT? = null
        var keepDescriptors = false
        return try {
            Imgproc.cvtColor(frame.mat, gray, Imgproc.COLOR_RGB2GRAY)
            val detector = SIFT.create(SIFT_FEATURES)
            sift = detector
            detector.detectAndCompute(gray, noMask, keypoints, descriptors)
            if (descriptors.empty()) {
                null
            } else {
                val points = keypoints.toArray()
                keepDescriptors = true
                FrameFeatures(points, descriptors)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Logging.w("Panorama feature detection failed", error)
            null
        } finally {
            sift?.clear()
            noMask.release()
            gray.release()
            keypoints.release()
            if (!keepDescriptors) descriptors.release()
        }
    }

    private fun estimateRotation(
        previous: Frame,
        next: Frame,
        previousFeatures: FrameFeatures,
        nextFeatures: FrameFeatures,
        previousFocal: Double,
        nextFocal: Double,
    ): RotationEstimate {
        var matches = 0
        var inliers = 0
        val knn = mutableListOf<MatOfDMatch>()
        var matcher: BFMatcher? = null
        var sourceMat: MatOfPoint2f? = null
        var destinationMat: MatOfPoint2f? = null
        var inlierMask: Mat? = null
        var homography: Mat? = null
        return try {
            val bf = BFMatcher.create(Core.NORM_L2)
            matcher = bf
            bf.knnMatch(nextFeatures.descriptors, previousFeatures.descriptors,
                knn, 2)
            val previousPoints = previousFeatures.points
            val nextPoints = nextFeatures.points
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
            val sourcePoints = MatOfPoint2f(*source.toTypedArray())
            sourceMat = sourcePoints
            val destinationPoints = MatOfPoint2f(*destination.toTypedArray())
            destinationMat = destinationPoints
            val mask = Mat()
            inlierMask = mask
            val found = Calib3d.findHomography(
                sourcePoints, destinationPoints, Calib3d.RANSAC, RANSAC_PIXELS,
                mask,
            )
            homography = found
            if (found == null || found.empty()) {
                return RotationEstimate(PanoramaGeometry.identity(), matches,
                    inliers, 0.0, false)
            }
            inliers = Core.countNonZero(mask)
            val values = DoubleArray(9)
            found.get(0, 0, values)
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
            RotationEstimate(rotation, matches, inliers, angle, usable)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Logging.w("Panorama pair matching failed", error)
            RotationEstimate(PanoramaGeometry.identity(), matches, inliers, 0.0,
                false)
        } finally {
            for (pair in knn) pair.release()
            knn.clear()
            matcher?.clear()
            homography?.release()
            inlierMask?.release()
            sourceMat?.release()
            destinationMat?.release()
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
        pixels: FloatArray,
        maskBytes: ByteArray,
    ): Pair<Double, Boolean> {
        if (index == 0) return Pair(1.0, true)
        // The overlap is where this frame has pixels and the canvas already has
        // a confident value. Interior pixels only, so the frame border does not
        // skew the ratio.
        warped.get(0, 0, pixels)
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
        pixels: FloatArray,
        maskBytes: ByteArray,
        distances: FloatArray,
    ) {
        warped.get(0, 0, pixels)
        mask.get(0, 0, maskBytes)
        val distance = Mat()
        var binary: Mat? = null
        try {
            val maskBinary = Mat(mask.rows(), mask.cols(), CvType.CV_8U)
            binary = maskBinary
            Imgproc.threshold(mask, maskBinary, 1.0, 255.0,
                Imgproc.THRESH_BINARY)
            Imgproc.distanceTransform(maskBinary, distance, Imgproc.DIST_L2, 3)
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
            binary?.release()
            distance.release()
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
    private fun decode(file: File, maxEdge: Int): Frame? {
        var decoded: Bitmap? = null
        var uprightBitmap: Bitmap? = null
        var rgbaMat: Mat? = null
        var rgbMat: Mat? = null
        var outputMat: Mat? = null
        var frame: Frame? = null
        try {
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
            val bitmap = BitmapFactory.decodeFile(file.absolutePath, options)
                ?: return null
            decoded = bitmap
            val oriented = applyExifRotation(file, bitmap)
            uprightBitmap = oriented
            val rgba = Mat()
            rgbaMat = rgba
            Utils.bitmapToMat(oriented, rgba)
            val rgb = Mat()
            rgbMat = rgb
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            rgba.release()
            rgbaMat = null
            val longEdge = max(rgb.cols(), rgb.rows())
            val scaled = if (longEdge > maxEdge) {
                val ratio = maxEdge.toDouble() / longEdge
                val resized = Mat()
                try {
                    Imgproc.resize(rgb, resized,
                        org.opencv.core.Size(rgb.cols() * ratio, rgb.rows() * ratio),
                        0.0, 0.0, Imgproc.INTER_AREA)
                } catch (error: Throwable) {
                    resized.release()
                    throw error
                }
                rgb.release()
                rgbMat = null
                resized
            } else {
                rgbMat = null
                rgb
            }
            outputMat = scaled
            frame = Frame(file, scaled, scaled.cols(), scaled.rows())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Logging.w("Panorama could not decode ${file.name}", error)
            frame = null
        } finally {
            rgbaMat?.release()
            rgbMat?.release()
            if (frame == null) outputMat?.release()
            val oriented = uprightBitmap
            if (oriented != null && oriented !== decoded) oriented.recycle()
            decoded?.recycle()
        }
        return frame
    }

    private fun applyExifRotation(file: File, bitmap: Bitmap): Bitmap {
        val orientation = try {
            ExifInterface(file.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL)
        } catch (error: Exception) {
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
     * Upright horizontal field of view from one file's 35 mm equivalent focal
     * length and its own upright pixel size.
     *
     * The EXIF equivalent is relative to the 35 mm full frame diagonal. Using
     * the frame's actual upright aspect gives the width of that sensor diagonal
     * covered by the photo, so portrait frames on a 4:3 phone get the short
     * side's angle instead of the landscape angle. That is what makes their
     * pixel focal agree with landscape frames from the same camera.
     *
     * Foreign photos usually carry the tag. Without EXIF, the caller falls back
     * to the median of the other frames or the 65 degree debug default.
     */
    internal fun horizontalFovFromExif(
        file: File,
        uprightWidth: Int,
        uprightHeight: Int,
    ): Double? {
        if (uprightWidth <= 0 || uprightHeight <= 0) return null
        return try {
            val exif = ExifInterface(file.absolutePath)
            val equivalent = exif.getAttributeDouble(
                ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0.0,
            )
            if (equivalent <= 1.0) return null
            val diagonalPixels = sqrt(
                uprightWidth.toDouble() * uprightWidth +
                    uprightHeight.toDouble() * uprightHeight,
            )
            val sensorWidth = FULL_FRAME_DIAGONAL_MM * uprightWidth / diagonalPixels
            val fov = Math.toDegrees(2.0 * atan(sensorWidth / (2.0 * equivalent)))
            if (fov in 20.0..120.0) fov else null
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            null
        }
    }
}
