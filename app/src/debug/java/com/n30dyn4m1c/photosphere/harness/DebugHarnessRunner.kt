package com.n30dyn4m1c.photosphere.harness

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import com.n30dyn4m1c.photosphere.camera.FieldOfView
import com.n30dyn4m1c.photosphere.camera.SphereOptics
import com.n30dyn4m1c.photosphere.panorama.PanoramaPhotoStitcher
import com.n30dyn4m1c.photosphere.stitching.CameraPose
import com.n30dyn4m1c.photosphere.stitching.PhotoSphereStitcher
import com.n30dyn4m1c.photosphere.stitching.SeamMode
import com.n30dyn4m1c.photosphere.stitching.SphereFrame
import com.n30dyn4m1c.photosphere.util.Logging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal object DebugHarnessRunner {

    fun defaultConfigs(): List<HarnessConfig> {
        val configs = mutableListOf<HarnessConfig>()
        var id = 1
        fun add(
            label: String, seam: SeamMode, refine: Boolean, dist: Boolean,
            block: Boolean, graph: Boolean, warp: Boolean, perceptual: Boolean, mask: Boolean,
            colorDebug: Boolean = false, maxIn: Int = 1280, maxOut: Int = 4096, unsharp: Float = 0f,
        ) {
            configs += HarnessConfig(
                (id++).toString(), label, seam, refine, dist, block, graph, warp, perceptual, mask, colorDebug, maxIn, maxOut, unsharp
            )
        }

        // Baselines
        add("Blend/sensor", SeamMode.Blend, false, true, false, false, false, false, false)
        add("Blend/refine", SeamMode.Blend, true, true, false, false, false, false, false)
        add("Carve/refine", SeamMode.Carve, true, true, false, false, false, false, false)
        add("Winner/refine", SeamMode.WinnerTakeAll, true, true, false, false, false, false, false)

        // Distortion A/B
        add("Blend/refine/no-dist", SeamMode.Blend, true, false, false, false, false, false, false)
        add("Carve/refine/no-dist", SeamMode.Carve, true, false, false, false, false, false, false)

        // Single debug toggles on top of carve/refine
        add("Carve+block", SeamMode.Carve, true, true, true, false, false, false, false)
        add("Carve+graph", SeamMode.Carve, true, true, false, true, false, false, false)
        add("Carve+warp", SeamMode.Carve, true, true, false, false, true, false, false)
        add("Carve+perceptual", SeamMode.Carve, true, true, false, false, false, true, false)
        add("Carve+mask", SeamMode.Carve, true, true, false, false, false, false, true)

        // Winner/Blend single toggles
        add("Winner+block", SeamMode.WinnerTakeAll, true, true, true, false, false, false, false)
        add("Winner+warp", SeamMode.WinnerTakeAll, true, true, false, false, true, false, false)
        add("Blend+block", SeamMode.Blend, true, true, true, false, false, false, false)
        add("Blend+warp", SeamMode.Blend, true, true, false, false, true, false, false)

        // Pairwise useful combos
        add("Carve+block+warp", SeamMode.Carve, true, true, true, false, true, false, false)
        add("Carve+block+graph", SeamMode.Carve, true, true, true, true, false, false, false)
        add("Carve+warp+graph", SeamMode.Carve, true, true, false, true, true, false, false)
        add("Carve+perceptual+mask", SeamMode.Carve, true, true, false, false, false, true, true)
        add("Winner+block+warp", SeamMode.WinnerTakeAll, true, true, true, false, true, false, false)

        // Kitchen sink
        add("Carve/all-debug", SeamMode.Carve, true, true, true, true, true, true, true)
        add("Winner/all-debug", SeamMode.WinnerTakeAll, true, true, true, true, true, true, true)
        add("Blend/all-debug", SeamMode.Blend, true, true, true, true, true, true, true)

        // Resolution/unsharp sensitivity (common practical variants)
        add("Carve/refine/1024in", SeamMode.Carve, true, true, false, false, false, false, false, false, 1024, 4096, 0f)
        add("Carve/refine/1536in", SeamMode.Carve, true, true, false, false, false, false, false, false, 1536, 4096, 0f)
        add("Carve/refine/6k", SeamMode.Carve, true, true, false, false, false, false, false, false, 1280, 6144, 0f)
        add("Carve/refine/unsharp", SeamMode.Carve, true, true, false, false, false, false, false, false, 1280, 4096, 0.35f)
        add("Winner/refine/6k", SeamMode.WinnerTakeAll, true, true, false, false, false, false, false, false, 1280, 6144, 0f)

        // Debug color-frame visualization (placement/alignment sanity)
        add("Color/Blend", SeamMode.Blend, true, true, false, false, false, false, false, true)
        add("Color/Carve", SeamMode.Carve, true, true, false, false, false, false, false, true)
        add("Color/Winner", SeamMode.WinnerTakeAll, true, true, false, false, false, false, false, true)

        return configs
    }

    suspend fun run(
        context: Context,
        frames: List<SphereFrame>,
        fieldOfView: FieldOfView,
        optics: SphereOptics,
        configs: List<HarnessConfig> = defaultConfigs(),
        onState: (HarnessRunState) -> Unit,
    ): HarnessRunState = withContext(Dispatchers.Default) {
        val outDir = File(context.cacheDir, "harness_results").apply {
            deleteRecursively(); mkdirs()
        }
        DebugHarnessLog.reset(
            context,
            listOf(
                "Harness run ${stamp()}",
                "Photos: ${frames.size}, stitch configs: ${configs.size}",
            ),
        )
        Logging.i(
            "Harness run started: ${frames.size} photos, ${configs.size} stitch configs"
        )
        logFramePoses(context, frames)
        val results = mutableListOf<HarnessResult>()
        var state = HarnessRunState(running = true, total = configs.size)
        onState(state)
        for ((i, cfg) in configs.withIndex()) {
            currentCoroutineContext().ensureActive()
            state = state.copy(completed = i, currentLabel = cfg.label)
            onState(state)
            val started = System.currentTimeMillis()
            val stitched = PhotoSphereStitcher.stitchPhotos(
                frames = frames,
                horizontalFovDegrees = fieldOfView.horizontalDegrees,
                verticalFovDegrees = fieldOfView.verticalDegrees,
                radialDistortion = if (cfg.distortionEnabled) optics.radialDistortion else null,
                maxInputDimension = cfg.maxInputDimension,
                maxOutputWidth = cfg.maxOutputWidth,
                unsharpAmount = cfg.unsharpAmount,
                pivot = com.n30dyn4m1c.photosphere.stitching.PivotModel.None,
                portraitRotationDegrees = optics.portraitRotationDegrees,
                useRefinement = cfg.useRefinement,
                seamMode = cfg.seamMode,
                debugColorFrames = cfg.debugColorFrames,
                movingObjectSeamMask = cfg.movingObjectSeamMask,
                perBlockExposure = cfg.perBlockExposure,
                graphSubsetSelection = cfg.graphSubsetSelection,
                localWarpAlignment = cfg.localWarpAlignment,
                perceptualSeamCost = cfg.perceptualSeamCost,
                onProgress = { progress ->
                    state = state.copy(
                        stitchStage = progress.stage.name,
                        stitchCompleted = progress.completed,
                        stitchTotal = progress.total,
                        stitchFraction = progress.fraction,
                    )
                    onState(state)
                },
            )
            val runtime = System.currentTimeMillis() - started
            val result = stitched.fold(
                onSuccess = { bmp ->
                    val metrics = analyze(bmp, runtime)
                    val file = File(outDir, "${cfg.id}_${cfg.label.replace(Regex("[^A-Za-z0-9_-]"), "_")}.jpg")
                    FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                    val r = HarnessResult(cfg, metrics, score(metrics, cfg), file, bmp.width, bmp.height)
                    bmp.safeRecycle()
                    r
                },
                onFailure = { e ->
                    HarnessResult(cfg, HarnessMetrics(0f, 0f, 1f, 0f, 0f, runtime, 0), 0f, File(outDir, "${cfg.id}_error.txt"), 0, 0, e.message ?: "error")
                }
            )
            results += result
            val line = if (result.error != null) {
                "#${cfg.id} ${cfg.label}: ERROR ${result.error} (${runtime} ms)"
            } else {
                "#${cfg.id} ${cfg.label}: score=" +
                    "${"%.1f".format(result.score)} coverage=" +
                    "${"%.1f".format(result.metrics.coverage * 100)}% sharp=" +
                    "${"%.1f".format(result.metrics.sharpness)} seam=" +
                    "${"%.2f".format(result.metrics.seamPenalty)} exposure=" +
                    "${"%.2f".format(result.metrics.exposureBalance)} " +
                    "${result.width}x${result.height} " +
                    "(${result.metrics.pixels} px, $runtime ms)"
            }
            DebugHarnessLog.append(context, line)
            Logging.i("Harness $line")
            val best = results.filter { it.error == null }.maxByOrNull { it.score }?.config?.id
            state = state.copy(completed = i + 1, results = results.toList(), bestId = best)
            onState(state)
        }
        val bestLine = "Best: #${state.bestId}"
        DebugHarnessLog.append(context, bestLine)
        Logging.i("Harness $bestLine")
        val pano = if (frames.size >= PanoramaPhotoStitcher.MIN_FRAMES) {
            runPanoramaChecks(context, frames.map { it.file }, state, onState)
        } else {
            state
        }
        val summary = buildString {
            append("Best: #${pano.bestId}")
            if (pano.panoramaResults.isNotEmpty()) {
                append(" | ")
                append(panoramaSummary(pano.panoramaResults))
            }
        }
        val done = pano.copy(
            running = false,
            currentLabel = "Done",
            panoramaCurrentLabel = "",
            message = summary,
        )
        onState(done)
        done
    }

    /** Runs only the debug panorama checks on picked or captured photos. */
    suspend fun runPanorama(
        context: Context,
        files: List<File>,
        onState: (HarnessRunState) -> Unit,
    ): HarnessRunState = withContext(Dispatchers.Default) {
        val total = PanoramaHarnessChecks.checkNames.size
        DebugHarnessLog.reset(
            context,
            listOf(
                "Panorama checks ${stamp()}",
                "Photos: ${files.size}",
            ),
        )
        logPhotoMetadata(
            context,
            files,
            "Panorama rotations are estimated from image features; " +
                "EXIF 35 mm focal sets each frame's FOV when present",
        )
        if (files.size < PanoramaPhotoStitcher.MIN_FRAMES) {
            val line = "Skipped: need at least " +
                "${PanoramaPhotoStitcher.MIN_FRAMES} photos"
            DebugHarnessLog.append(context, line)
            Logging.i("Harness $line")
        }
        var current = HarnessRunState(
            running = true,
            currentLabel = "Panorama checks",
            panoramaTotal = total,
            panoramaCurrentLabel = PanoramaHarnessChecks.checkNames.first(),
            message = "Running panorama checks on ${files.size} photos...",
        )
        onState(current)
        current = if (files.size >= PanoramaPhotoStitcher.MIN_FRAMES) {
            runPanoramaChecks(context, files, current, onState)
        } else {
            current
        }
        val message = if (current.panoramaResults.isNotEmpty()) {
            panoramaSummary(current.panoramaResults)
        } else {
            "Need at least ${PanoramaPhotoStitcher.MIN_FRAMES} photos for " +
                "panorama checks"
        }
        val done = current.copy(
            running = false,
            currentLabel = "Done",
            panoramaCurrentLabel = "",
            message = message,
        )
        onState(done)
        done
    }

    private suspend fun runPanoramaChecks(
        context: Context,
        files: List<File>,
        start: HarnessRunState,
        onState: (HarnessRunState) -> Unit,
    ): HarnessRunState {
        val total = PanoramaHarnessChecks.checkNames.size
        var current = start.copy(
            panoramaResults = emptyList(),
            panoramaCompleted = 0,
            panoramaTotal = total,
            panoramaCurrentLabel = PanoramaHarnessChecks.checkNames.first(),
            currentLabel = "Panorama: ${PanoramaHarnessChecks.checkNames.first()}",
        )
        onState(current)
        val startLine = "Panorama checks on ${files.size} photos"
        DebugHarnessLog.append(context, startLine)
        Logging.i("Harness $startLine")
        val results = PanoramaHarnessChecks.run(context, files) {
                completed, _, label, checks ->
            current = current.copy(
                panoramaCompleted = completed,
                panoramaTotal = total,
                panoramaCurrentLabel = label,
                panoramaResults = checks,
                currentLabel = "Panorama: $label",
            )
            onState(current)
        }
        current = current.copy(
            panoramaResults = results,
            panoramaCompleted = results.size,
            panoramaTotal = total,
            panoramaCurrentLabel = "",
            currentLabel = "Panorama checks done",
        )
        val summary = panoramaSummary(results)
        DebugHarnessLog.append(context, summary)
        Logging.i("Harness $summary")
        onState(current)
        return current
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    private data class PhotoExif(
        val width: Int,
        val height: Int,
        val orientation: Int,
        val focal35: Double,
        val poseYawPitchRoll: Triple<Double, Double, Double>?,
        val hfov: Double?,
        val vfov: Double?,
        val comment: String,
    )

    private fun readPhotoExif(file: File): PhotoExif {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val exif = runCatching { ExifInterface(file.absolutePath) }.getOrNull()
        val comment = exif?.getAttribute(ExifInterface.TAG_USER_COMMENT).orEmpty()
        val poseMatch = POSE_REGEX.find(comment)
        val pose = poseMatch?.let {
            Triple(
                it.groupValues[1].toDouble(),
                it.groupValues[2].toDouble(),
                it.groupValues[3].toDouble(),
            )
        }
        val fovMatch = FOV_REGEX.find(comment)
        val orientation = runCatching {
            exif?.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            ) ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val focal35 = runCatching {
            exif?.getAttributeDouble(
                ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
                0.0,
            ) ?: 0.0
        }.getOrDefault(0.0)
        return PhotoExif(
            width = bounds.outWidth.coerceAtLeast(0),
            height = bounds.outHeight.coerceAtLeast(0),
            orientation = orientation,
            focal35 = focal35,
            poseYawPitchRoll = pose,
            hfov = fovMatch?.groupValues?.get(1)?.toDoubleOrNull(),
            vfov = fovMatch?.groupValues?.get(2)?.toDoubleOrNull(),
            comment = comment,
        )
    }

    private fun photoFields(exif: PhotoExif): String {
        val parts = mutableListOf(
            "${exif.width}x${exif.height}",
            "orientation=${exif.orientation}",
        )
        if (exif.focal35 > 1.0) {
            parts += "focal35=%.2fmm".format(Locale.US, exif.focal35)
        }
        if (exif.hfov != null && exif.vfov != null) {
            parts += "exifHfov=%.3f,exifVfov=%.3f".format(
                Locale.US, exif.hfov, exif.vfov,
            )
        }
        val pose = exif.poseYawPitchRoll
        if (pose != null) {
            parts += "exifPose=(yaw=%.3f,pitch=%.3f,roll=%.3f)".format(
                Locale.US, pose.first, pose.second, pose.third,
            )
        } else {
            parts += "exifPose=absent"
        }
        if (exif.comment.isNotBlank()) {
            parts += "exifComment=\"${exif.comment.trim()}\""
        }
        return parts.joinToString(" ")
    }

    private fun logFramePoses(context: Context, frames: List<SphereFrame>) {
        val metas = frames.map { readPhotoExif(it.file) }
        val stamped = metas.count { it.poseYawPitchRoll != null }
        val allStamped = stamped == frames.size
        val header = if (allStamped) {
            "Frame poses: all $stamped frames use real EXIF stamped coordinates"
        } else {
            "Frame poses: fallback ring used, only $stamped of " +
                "${frames.size} frames carry EXIF coordinates"
        }
        DebugHarnessLog.append(context, header)
        Logging.i("Harness $header")
        frames.forEachIndexed { index, frame ->
            val exif = metas[index]
            val pose = frame.pose
            val used = "usedPose=(yaw=%.3f,pitch=%.3f,roll=%.3f)".format(
                Locale.US,
                pose.yawDegrees.toDouble(),
                pose.pitchDegrees.toDouble(),
                pose.rollDegrees.toDouble(),
            )
            val source = if (allStamped) "exif" else "fallback-ring"
            val line = "Photo ${index + 1}: ${frame.file.name} " +
                "${photoFields(exif)} $used source=$source " +
                "file=${frame.file.absolutePath}"
            DebugHarnessLog.append(context, line)
            Logging.i("Harness $line")
        }
    }

    private fun logPhotoMetadata(
        context: Context,
        files: List<File>,
        note: String,
    ) {
        val header = "Source photos: ${files.size}; $note"
        DebugHarnessLog.append(context, header)
        Logging.i("Harness $header")
        files.forEachIndexed { index, file ->
            val exif = readPhotoExif(file)
            val line = "Photo ${index + 1}: ${file.name} " +
                "${photoFields(exif)} file=${file.absolutePath}"
            DebugHarnessLog.append(context, line)
            Logging.i("Harness $line")
        }
    }

    private val POSE_REGEX = Regex(
        """yaw=(-?\d+(?:\.\d+)?);pitch=(-?\d+(?:\.\d+)?);roll=(-?\d+(?:\.\d+)?)"""
    )
    private val FOV_REGEX = Regex(
        """hfov=(-?\d+(?:\.\d+)?);vfov=(-?\d+(?:\.\d+)?)"""
    )

    private fun panoramaSummary(results: List<PanoramaCheckResult>): String {
        val passed = results.count { it.passed && !it.skipped }
        val failed = results.count { !it.passed && !it.skipped }
        val skipped = results.count { it.skipped }
        return "Panorama checks: $passed passed, $failed failed, " +
            "$skipped skipped"
    }

    private fun score(m: HarnessMetrics, config: HarnessConfig): Float {
        // Weighted score 0..100; higher is better. Debug color frames are diagnostic only.
        if (config.debugColorFrames) return 0f
        val coverage = m.coverage.coerceIn(0f, 1f)
        val sharp = (m.sharpness / 120f).coerceIn(0f, 1f)
        val seam = (1f - m.seamPenalty.coerceIn(0f, 1f))
        val exposure = m.exposureBalance.coerceIn(0f, 1f)
        val lumaPenalty = when {
            m.meanLuma < 0.08f -> m.meanLuma / 0.08f
            m.meanLuma > 0.95f -> (1f - m.meanLuma) / 0.05f
            else -> 1f
        }
        return (coverage * 30f + sharp * 25f + seam * 20f + exposure * 15f + lumaPenalty * 10f)
    }

    private fun analyze(bitmap: Bitmap, runtimeMs: Long): HarnessMetrics {
        val w = bitmap.width
        val h = bitmap.height
        val step = max(1, min(w, h) / 512)
        val sw = w / step
        val sh = h / step
        val pixels = IntArray(sw * sh)
        var pi = 0
        for (y in 0 until sh) for (x in 0 until sw) pixels[pi++] = bitmap.getPixel(x * step, y * step)
        var covered = 0
        var lumaSum = 0.0
        var lumaSq = 0.0
        val lumas = FloatArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = ((c shr 16) and 0xff) / 255f
            val g = ((c shr 8) and 0xff) / 255f
            val b = (c and 0xff) / 255f
            val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
            lumas[i] = l
            lumaSum += l
            lumaSq += l * l
            if (((c shr 16) and 0xff) + ((c shr 8) and 0xff) + (c and 0xff) > 8) covered++
        }
        val n = pixels.size.coerceAtLeast(1)
        val meanLuma = (lumaSum / n).toFloat()
        val variance = (lumaSq / n - (lumaSum / n) * (lumaSum / n)).coerceAtLeast(0.0)
        val exposureBalance = (1.0 / (1.0 + sqrt(variance) * 2.5)).toFloat()
        var lapSum = 0.0
        var lapCount = 0
        var seamSum = 0.0
        var seamCount = 0
        for (y in 1 until sh - 1) {
            for (x in 1 until sw - 1) {
                val idx = y * sw + x
                val c = lumas[idx]
                val lap = abs(4 * c - lumas[idx - 1] - lumas[idx + 1] - lumas[idx - sw] - lumas[idx + sw])
                lapSum += lap
                lapCount++
                val dx = abs(lumas[idx + 1] - lumas[idx - 1])
                val dy = abs(lumas[idx + sw] - lumas[idx - sw])
                val localContrast = dx + dy
                if (localContrast > 0.18f) { seamSum += localContrast; seamCount++ }
            }
        }
        val sharpness = if (lapCount > 0) (lapSum / lapCount * 1000f).toFloat() else 0f
        val seamPenalty = if (seamCount > 0) (seamSum / seamCount).toFloat().coerceIn(0f, 1f) else 0f
        return HarnessMetrics(
            coverage = covered.toFloat() / n,
            sharpness = sharpness,
            seamPenalty = seamPenalty,
            exposureBalance = exposureBalance,
            meanLuma = meanLuma,
            runtimeMs = runtimeMs,
            pixels = w * h,
        )
    }

    fun loadFramesFromFiles(files: List<File>): List<SphereFrame> {
        return files.mapIndexed { i, f -> SphereFrame(file = f, pose = CameraPose(0f, 0f, 0f), index = i) }
    }
}
