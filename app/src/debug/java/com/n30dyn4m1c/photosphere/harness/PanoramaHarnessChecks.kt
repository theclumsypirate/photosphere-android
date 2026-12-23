package com.n30dyn4m1c.photosphere.harness

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.n30dyn4m1c.photosphere.metadata.GPanoMetadata
import com.n30dyn4m1c.photosphere.metadata.GPanoXmpInjector
import com.n30dyn4m1c.photosphere.panorama.PanoView
import com.n30dyn4m1c.photosphere.panorama.PanoramaGeometry
import com.n30dyn4m1c.photosphere.panorama.PanoramaPhotoStitcher
import com.n30dyn4m1c.photosphere.panorama.PanoramaProjection
import com.n30dyn4m1c.photosphere.panorama.PanoramaStitchResult
import com.n30dyn4m1c.photosphere.panorama.copyUri
import com.n30dyn4m1c.photosphere.panorama.sweepOldPanoramaRuns
import com.n30dyn4m1c.photosphere.stitching.StitchStage
import com.n30dyn4m1c.photosphere.util.Logging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Debug harness checks for the panorama lab, run on the picked real photos.
 *
 * The checks exercise the same path as the panorama screen instead of
 * generating synthetic frames: a cylindrical and equirectangular stitch, a
 * rotated picker order that needs the pair graph, cancellation, EXIF focal
 * and geometry guards, atomic photo copying and stale workspace cleanup.
 * Saved preview files live in `cache/harness_results`.
 */
internal object PanoramaHarnessChecks {

    val checkNames = listOf(
        "Cylindrical stitch",
        "Equirectangular stitch and GPano",
        "Rotated picker order",
        "Cancellation propagation",
        "Per-frame EXIF focal",
        "Geometry and rotation guards",
        "Atomic copy and workspace sweep",
    )

    private open class Outcome(
        val passed: Boolean,
        val skipped: Boolean = false,
        val detail: String,
    )

    suspend fun run(
        context: Context,
        files: List<File>,
        onUpdate: (
            completed: Int,
            total: Int,
            current: String,
            results: List<PanoramaCheckResult>,
        ) -> Unit,
    ): List<PanoramaCheckResult> {
        val results = ArrayList<PanoramaCheckResult>(checkNames.size)
        var baselineUsed: Int? = null

        suspend fun record(name: String, block: suspend () -> Outcome) {
            val completedBefore = results.size
            onUpdate(completedBefore, checkNames.size, name, results.toList())
            val started = System.currentTimeMillis()
            val outcome = try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Outcome(false, detail = error.message ?: error.javaClass.simpleName)
            }
            val runtime = System.currentTimeMillis() - started
            results += PanoramaCheckResult(
                name = name,
                passed = outcome.passed,
                skipped = outcome.skipped,
                detail = outcome.detail,
                runtimeMs = runtime,
            )
            val status = when {
                outcome.skipped -> "SKIP"
                outcome.passed -> "PASS"
                else -> "FAIL"
            }
            val line = "Panorama $status $name: ${outcome.detail} ($runtime ms)"
            DebugHarnessLog.append(context, line)
            Logging.i("Harness $line")
            onUpdate(results.size, checkNames.size, name, results.toList())
        }

        record(checkNames[0]) {
            val outcome = checkCylindrical(context, files)
            baselineUsed = (outcome as? CylindricalOutcome)?.used
            outcome
        }
        record(checkNames[1]) { checkEquirectangular(context, files) }
        record(checkNames[2]) { checkRotatedOrder(context, files, baselineUsed) }
        record(checkNames[3]) { checkCancellation(files) }
        record(checkNames[4]) { checkExifFocal(files) }
        record(checkNames[5]) { checkGeometry(files) }
        record(checkNames[6]) { checkCopyAndSweep(context, files) }
        return results
    }

    private class CylindricalOutcome(
        passed: Boolean,
        detail: String,
        val used: Int,
    ) : Outcome(passed, detail = detail)

    private suspend fun checkCylindrical(
        context: Context,
        files: List<File>,
    ): Outcome {
        var result: PanoramaStitchResult? = null
        return try {
            val stitched = PanoramaPhotoStitcher.stitch(
                files = files,
                projection = PanoramaProjection.Cylindrical,
                horizontalFovDegrees = null,
            )
            result = stitched
            val bitmap = stitched.bitmap
            val failures = ArrayList<String>()
            val pixels = bitmap.width.toLong() * bitmap.height.toLong()
            if (bitmap.width <= 0 || bitmap.height <= 0) failures += "empty bitmap"
            if (pixels > PanoramaPhotoStitcher.MAX_OUTPUT_PIXELS) {
                failures += "$pixels px exceeds cap"
            }
            if (stitched.projection != PanoramaProjection.Cylindrical) {
                failures += "wrong projection"
            }
            if (stitched.gpano != null) {
                failures += "cylindrical result carries GPano"
            }
            val diagnostics = stitched.diagnostics
            val required = listOf(
                "Loop residual", "FOV", "Canvas", "Coverage",
                "Generative fill",
            )
            for (token in required) {
                if (!diagnostics.contains(token)) {
                    failures += "diagnostics missing '$token'"
                }
            }
            val output = resultFile(context, "panorama_cylindrical.jpg")
            if (!saveBitmap(bitmap, output)) {
                failures += "could not save preview"
            } else {
                if (containsText(output, "GPano:")) {
                    failures += "cylindrical preview contains GPano"
                }
                val bounds = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                BitmapFactory.decodeFile(output.path, bounds)
                if (bounds.outWidth != bitmap.width ||
                    bounds.outHeight != bitmap.height
                ) {
                    failures += "preview does not decode at result size"
                }
            }
            val used = usedFrames(diagnostics, files.size)
            val fovLine = diagnostics.lineSequence()
                .firstOrNull { it.startsWith("FOV") } ?: "FOV line missing"
            CylindricalOutcome(
                passed = failures.isEmpty(),
                detail = if (failures.isEmpty()) {
                    "${bitmap.width}x${bitmap.height}, $pixels px, " +
                        "$used of ${files.size} frames; $fovLine"
                } else {
                    failures.joinToString("; ")
                },
                used = used,
            )
        } finally {
            result?.bitmap?.safeRecycle()
        }
    }

    private suspend fun checkEquirectangular(
        context: Context,
        files: List<File>,
    ): Outcome {
        var result: PanoramaStitchResult? = null
        return try {
            val stitched = PanoramaPhotoStitcher.stitch(
                files = files,
                projection = PanoramaProjection.Equirectangular,
                horizontalFovDegrees = null,
            )
            result = stitched
            val bitmap = stitched.bitmap
            val failures = ArrayList<String>()
            val gpano = stitched.gpano
            if (gpano == null) {
                failures += "missing GPano metadata"
            } else {
                if (gpano.croppedAreaImageWidthPixels != bitmap.width ||
                    gpano.croppedAreaImageHeightPixels != bitmap.height
                ) {
                    failures += "GPano cropped area does not match bitmap"
                }
                if (gpano.croppedAreaLeftPixels + bitmap.width >
                    gpano.fullPanoWidthPixels ||
                    gpano.croppedAreaTopPixels + bitmap.height >
                    gpano.fullPanoHeightPixels
                ) {
                    failures += "GPano region outside full panorama"
                }
                if (gpano.projectionType !=
                    GPanoMetadata.PROJECTION_EQUIRECTANGULAR
                ) {
                    failures += "GPano projection is not equirectangular"
                }
                val packet = GPanoXmpInjector.buildXmpPacket(gpano)
                val markers = listOf(
                    "GPano:FullPanoWidthPixels=\"${gpano.fullPanoWidthPixels}\"",
                    "GPano:FullPanoHeightPixels=\"${gpano.fullPanoHeightPixels}\"",
                    "GPano:CroppedAreaImageWidthPixels=" +
                        "\"${gpano.croppedAreaImageWidthPixels}\"",
                    "GPano:CroppedAreaLeftPixels=" +
                        "\"${gpano.croppedAreaLeftPixels}\"",
                )
                for (marker in markers) {
                    if (!packet.contains(marker)) {
                        failures += "GPano packet missing $marker"
                    }
                }
                val output = resultFile(context, "panorama_equirect.jpg")
                if (!saveBitmap(bitmap, output)) {
                    failures += "could not save preview"
                } else {
                    val injected = GPanoXmpInjector.inject(output, gpano)
                    if (injected.isFailure) {
                        failures += "GPano injection failed: " +
                            injected.exceptionOrNull()?.message
                    } else {
                        val fullMarker =
                            "GPano:FullPanoWidthPixels=\"${gpano.fullPanoWidthPixels}\""
                        if (!containsText(output, fullMarker)) {
                            failures += "saved preview lacks GPano marker"
                        }
                        val bounds = BitmapFactory.Options().apply {
                            inJustDecodeBounds = true
                        }
                        BitmapFactory.decodeFile(output.path, bounds)
                        if (bounds.outWidth != bitmap.width ||
                            bounds.outHeight != bitmap.height
                        ) {
                            failures += "injected preview no longer decodes"
                        }
                    }
                }
            }
            val region = if (gpano != null) {
                "${gpano.croppedAreaImageWidthPixels}x" +
                    "${gpano.croppedAreaImageHeightPixels} in " +
                    "${gpano.fullPanoWidthPixels}x" +
                    "${gpano.fullPanoHeightPixels} at " +
                    "(${gpano.croppedAreaLeftPixels}," +
                    "${gpano.croppedAreaTopPixels})"
            } else {
                "none"
            }
            Outcome(
                passed = failures.isEmpty(),
                detail = if (failures.isEmpty()) {
                    "${bitmap.width}x${bitmap.height}; GPano $region; " +
                        "injected JPEG verified"
                } else {
                    failures.joinToString("; ")
                },
            )
        } finally {
            result?.bitmap?.safeRecycle()
        }
    }

    private suspend fun checkRotatedOrder(
        context: Context,
        files: List<File>,
        baselineUsed: Int?,
    ): Outcome {
        val rotated = files.drop(1) + files.first()
        var result: PanoramaStitchResult? = null
        return try {
            val stitched = PanoramaPhotoStitcher.stitch(
                files = rotated,
                projection = PanoramaProjection.Cylindrical,
                horizontalFovDegrees = null,
            )
            result = stitched
            val bitmap = stitched.bitmap
            val failures = ArrayList<String>()
            val used = usedFrames(stitched.diagnostics, files.size)
            val pixels = bitmap.width.toLong() * bitmap.height.toLong()
            if (pixels > PanoramaPhotoStitcher.MAX_OUTPUT_PIXELS) {
                failures += "$pixels px exceeds cap"
            }
            if (used < PanoramaPhotoStitcher.MIN_FRAMES) {
                failures += "only $used frames used"
            }
            if (!stitched.diagnostics.contains("Loop residual")) {
                failures += "missing rotation graph diagnostics"
            }
            val baseline = baselineUsed ?: files.size
            if (used < baseline - 1) {
                failures += "lost frames: $used used vs $baseline in forward order"
            }
            val output = resultFile(context, "panorama_rotated.jpg")
            if (!saveBitmap(bitmap, output)) {
                failures += "could not save preview"
            }
            Outcome(
                passed = failures.isEmpty(),
                detail = if (failures.isEmpty()) {
                    "${bitmap.width}x${bitmap.height}; $used of " +
                        "${files.size} frames used with rotated order " +
                        "(forward $baseline)"
                } else {
                    failures.joinToString("; ")
                },
            )
        } finally {
            result?.bitmap?.safeRecycle()
        }
    }

    private suspend fun checkCancellation(files: List<File>): Outcome {
        var cancelled = false
        var completed = false
        var failure: String? = null
        coroutineScope {
            var jobRef: Job? = null
            val job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                try {
                    val result = PanoramaPhotoStitcher.stitch(
                        files = files,
                        projection = PanoramaProjection.Cylindrical,
                        horizontalFovDegrees = null,
                        onProgress = { progress ->
                            if (progress.stage == StitchStage.Reading &&
                                progress.completed >= 1
                            ) {
                                jobRef?.cancel(
                                    CancellationException("harness cancel")
                                )
                            }
                        },
                    )
                    completed = true
                    result.bitmap.safeRecycle()
                } catch (cancelledError: CancellationException) {
                    cancelled = true
                    throw cancelledError
                } catch (error: Exception) {
                    failure = error.message ?: error.javaClass.simpleName
                }
            }
            jobRef = job
            job.start()
            job.join()
        }
        return when {
            completed -> Outcome(false, detail = "stitch finished before cancel")
            failure != null ->
                Outcome(false, detail = "non-cancellation failure: $failure")
            !cancelled ->
                Outcome(false, detail = "CancellationException was swallowed")
            else -> Outcome(
                true,
                detail = "CancellationException propagated after first frame",
            )
        }
    }

    private fun checkExifFocal(files: List<File>): Outcome {
        var withExif = 0
        var checked = 0
        val failures = ArrayList<String>()
        for (file in files) {
            val equivalent = try {
                ExifInterface(file.absolutePath).getAttributeDouble(
                    ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0.0,
                )
            } catch (error: Exception) {
                0.0
            }
            if (equivalent <= 1.0) continue
            withExif++
            val size = uprightDimensions(file)
            if (size == null) {
                failures += "${file.name}: cannot read dimensions"
                continue
            }
            val (width, height) = size
            val fovWidth = PanoramaPhotoStitcher.horizontalFovFromExif(
                file, width, height,
            )
            val fovHeight = PanoramaPhotoStitcher.horizontalFovFromExif(
                file, height, width,
            )
            if (fovWidth == null || fovHeight == null) {
                failures += "${file.name}: horizontal FOV out of range"
                continue
            }
            val focalWidth = PanoramaGeometry.focalFromFieldOfView(
                width, fovWidth,
            )
            val focalHeight = PanoramaGeometry.focalFromFieldOfView(
                height, fovHeight,
            )
            if (!focalWidth.isFinite() || !focalHeight.isFinite() ||
                abs(focalWidth - focalHeight) > 1e-3
            ) {
                failures += "${file.name}: rotated aspect focal mismatch " +
                    "($focalWidth vs $focalHeight px)"
                continue
            }
            checked++
        }
        if (withExif == 0) {
            return Outcome(
                true,
                skipped = true,
                detail = "No EXIF 35 mm focal in selected photos; " +
                    "stitch used the fallback FOV",
            )
        }
        if (failures.isNotEmpty()) {
            return Outcome(false, detail = failures.joinToString("; "))
        }
        return Outcome(
            true,
            detail = "$checked of $withExif EXIF frames give matching pixel " +
                "focal in portrait and landscape (within 0.001 px)",
        )
    }

    private fun checkGeometry(files: List<File>): Outcome {
        val file = files.first()
        val size = uprightDimensions(file)
            ?: return Outcome(false, detail = "cannot read first photo size")
        val (width, height) = size
        val fov = PanoramaPhotoStitcher.horizontalFovFromExif(
            file, width, height,
        ) ?: 65.0
        val focal = PanoramaGeometry.focalFromFieldOfView(width, fov)
        val angle = 0.2
        val rotation = doubleArrayOf(
            cos(angle), 0.0, sin(angle),
            0.0, 1.0, 0.0,
            -sin(angle), 0.0, cos(angle),
        )
        val view = PanoView(
            rotation = rotation,
            width = width,
            height = height,
            focalX = focal,
            focalY = focal,
            centerX = width / 2.0,
            centerY = height / 2.0,
        )
        val failures = ArrayList<String>()

        // Every border point of the view must land inside the dense bounds.
        for (projection in PanoramaProjection.values()) {
            val bounds = PanoramaGeometry.canvasBounds(
                projection, listOf(view), focal, focal,
            )
            var outside = 0
            fun inspect(u: Double, v: Double) {
                val localX = (u - view.centerX) / view.focalX
                val localY = (v - view.centerY) / view.focalY
                val world = PanoramaGeometry.transform(
                    view.rotation, localX, localY, 1.0,
                )
                val (px, py) = PanoramaGeometry.project(
                    projection, world[0], world[1], world[2], focal, focal,
                )
                if (!px.isFinite() || !py.isFinite()) return
                if (px < bounds.left - 1e-6 || px > bounds.right + 1e-6 ||
                    py < bounds.top - 1e-6 || py > bounds.bottom + 1e-6
                ) {
                    outside++
                }
            }
            for (u in 0 until width) {
                inspect(u.toDouble(), 0.0)
                inspect(u.toDouble(), (height - 1).toDouble())
            }
            for (v in 0 until height) {
                inspect(0.0, v.toDouble())
                inspect((width - 1).toDouble(), v.toDouble())
            }
            if (outside > 0) {
                failures += "${projection.label}: $outside border points " +
                    "outside bounds"
            }
            if (!bounds.left.isFinite() || !bounds.top.isFinite() ||
                !bounds.right.isFinite() || !bounds.bottom.isFinite()
            ) {
                failures += "${projection.label}: non-finite bounds"
            }

            val mapWidth = 24
            val mapHeight = 18
            val mapX = FloatArray(mapWidth * mapHeight)
            val mapY = FloatArray(mapWidth * mapHeight)
            PanoramaGeometry.inverseMap(
                projection = projection,
                view = view,
                focal = focal,
                originX = 0.0,
                originY = 0.0,
                width = mapWidth,
                height = mapHeight,
                mapX = mapX,
                mapY = mapY,
            )
            var compared = 0
            for (row in 0 until mapHeight) {
                for (col in 0 until mapWidth) {
                    val direct = PanoramaGeometry.sourcePixel(
                        projection = projection,
                        view = view,
                        focal = focal,
                        canvasX = col.toDouble(),
                        canvasY = row.toDouble(),
                        originX = 0.0,
                        originY = 0.0,
                    )
                    val index = row * mapWidth + col
                    if (direct == null) {
                        if (mapX[index].toDouble() != -1.0e6) {
                            failures += "${projection.label}: behind-camera " +
                                "map is not missing at $col,$row"
                            break
                        }
                    } else {
                        if (abs(mapX[index] - direct[0]) > 5e-3 ||
                            abs(mapY[index] - direct[1]) > 5e-3
                        ) {
                            failures += "${projection.label}: inverseMap " +
                                "differs at $col,$row"
                            break
                        }
                        compared++
                    }
                }
            }
            if (compared == 0) {
                failures += "${projection.label}: no visible map samples"
            }
        }

        val zero = PanoramaGeometry.orthonormalize(DoubleArray(9))
        if (PanoramaGeometry.determinant(zero) != 1.0) {
            failures += "zero matrix did not become identity"
        }
        val reflected = PanoramaGeometry.orthonormalize(
            doubleArrayOf(
                -1.0, 0.0, 0.0,
                0.0, 1.0, 0.0,
                0.0, 0.0, 1.0,
            ),
        )
        if (abs(PanoramaGeometry.determinant(reflected) - 1.0) > 1e-9) {
            failures += "reflection was not corrected"
        }
        val turned = doubleArrayOf(
            -1.0, 0.0, 0.0,
            0.0, 1.0, 0.0,
            0.0, 0.0, -1.0,
        )
        val turnedView = PanoView(
            rotation = turned,
            width = width,
            height = height,
            focalX = focal,
            focalY = focal,
            centerX = width / 2.0,
            centerY = height / 2.0,
        )
        val turnedBounds = PanoramaGeometry.canvasBounds(
            PanoramaProjection.Cylindrical, listOf(turnedView), focal, focal,
        )
        if (!turnedBounds.left.isFinite() || !turnedBounds.top.isFinite() ||
            !turnedBounds.right.isFinite() || !turnedBounds.bottom.isFinite() ||
            turnedBounds.width <= 0 || turnedBounds.height <= 0
        ) {
            failures += "back-facing bounds are invalid"
        }
        return Outcome(
            passed = failures.isEmpty(),
            detail = if (failures.isEmpty()) {
                "inverseMap matches sourcePixel, dense borders include all " +
                    "points, rotation guards fixed (${width}x${height})"
            } else {
                failures.joinToString("; ")
            },
        )
    }

    private fun checkCopyAndSweep(
        context: Context,
        files: List<File>,
    ): Outcome {
        val source = files.first()
        val root = File(
            File(context.cacheDir, "harness_results"),
            "panorama_copy_check",
        )
        if (root.exists()) root.deleteRecursively()
        val current = File(root, "run_current").apply { mkdirs() }
        val old = File(root, "run_old").apply { mkdirs() }
        val oldPhoto = File(old, "photo_00.jpg")
        val failures = ArrayList<String>()
        try {
            oldPhoto.outputStream().use { output ->
                source.inputStream().use { input -> input.copyTo(output) }
            }
            val copied = copyUri(
                context, Uri.fromFile(source), File(current, "photo_00.jpg"),
            )
            if (copied == null || !copied.exists()) {
                failures += "copyUri did not create target"
            } else {
                if (copied.length() != source.length()) {
                    failures += "copied length differs from source"
                }
                if (File(current, "photo_00.jpg.part").exists()) {
                    failures += "part file left after copy"
                }
            }
            sweepOldPanoramaRuns(root, current)
            if (old.exists()) failures += "old run directory not swept"
            if (!current.exists()) failures += "current run directory removed"

            val invalid = File(current, "photo_01.jpg")
            val missing = copyUri(
                context,
                Uri.parse("content://com.n30dyn4m1c.photosphere.missing/none"),
                invalid,
            )
            if (missing != null) {
                failures += "invalid URI copy reported success"
            }
            if (invalid.exists() || File(current, "photo_01.jpg.part").exists()) {
                failures += "invalid URI left partial file"
            }
        } finally {
            root.deleteRecursively()
        }
        return Outcome(
            passed = failures.isEmpty(),
            detail = if (failures.isEmpty()) {
                "copy finalized atomically, invalid source left no part file, " +
                    "stale run directory swept"
            } else {
                failures.joinToString("; ")
            },
        )
    }

    private fun usedFrames(diagnostics: String, total: Int): Int {
        val match = Regex("Frames used: (\\d+) of (\\d+)").find(diagnostics)
            ?: return total
        return match.groupValues[1].toIntOrNull() ?: total
    }

    private fun resultFile(context: Context, name: String): File {
        val directory = File(context.cacheDir, "harness_results").apply {
            mkdirs()
        }
        return File(directory, name)
    }

    private fun saveBitmap(bitmap: Bitmap, file: File): Boolean = try {
        FileOutputStream(file).use { output ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)
        }
    } catch (error: Exception) {
        false
    }

    private fun containsText(file: File, text: String): Boolean = try {
        String(file.readBytes(), Charsets.ISO_8859_1).contains(text)
    } catch (error: Exception) {
        false
    }

    private fun uprightDimensions(file: File): Pair<Int, Int>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val orientation = try {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        } catch (error: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val swaps = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE
        return if (swaps) {
            Pair(bounds.outHeight, bounds.outWidth)
        } else {
            Pair(bounds.outWidth, bounds.outHeight)
        }
    }
}
