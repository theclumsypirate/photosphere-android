package com.n30dyn4m1c.photosphere.importer
import com.n30dyn4m1c.photosphere.util.Logging

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.n30dyn4m1c.photosphere.BuildConfig
import com.n30dyn4m1c.photosphere.R
import com.n30dyn4m1c.photosphere.camera.SphereDeviceProfile
import com.n30dyn4m1c.photosphere.camera.rememberSphereOptics
import com.n30dyn4m1c.photosphere.stitching.CameraPose
import com.n30dyn4m1c.photosphere.stitching.OpenCv360Stitcher
import com.n30dyn4m1c.photosphere.stitching.PhotoSphereStitcher
import com.n30dyn4m1c.photosphere.stitching.SeamMode
import com.n30dyn4m1c.photosphere.stitching.SphereFrame
import com.n30dyn4m1c.photosphere.stitching.StitchProgress
import com.n30dyn4m1c.photosphere.stitching.StitchStage
import com.n30dyn4m1c.photosphere.stitching.StitcherBackend
import com.n30dyn4m1c.photosphere.storage.SphereImageStore
import com.n30dyn4m1c.photosphere.storage.SphereImageStore.StitchedSphere
import com.n30dyn4m1c.photosphere.ui.theme.PillShape
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private const val TAG = Logging.TAG

/** How many photos the system picker may return at once. */
private const val MAX_PICK = 100

/** `UserComment` form SphereImageStore stamps capture attitudes in. */
private val ATTITUDE_RE =
    Regex("""yaw=(-?\d+(?:\.\d+)?);pitch=(-?\d+(?:\.\d+)?);roll=(-?\d+(?:\.\d+)?)""")

/**
 * Stitches photos already on the device: gallery series, or frames this app
 * saved earlier through "Save frames".
 *
 * Poses come from the `UserComment` EXIF this app stamps at capture when every
 * picked photo has one; otherwise the picks are laid on a horizon ring in pick
 * order, spaced by the lens's overlap step — the honest assumption for an
 * ordered left-to-right series, and what the pose refinement (when enabled)
 * corrects from there. Mixed sets always take the ring: half a run of stamped
 * poses plus half a run of guesses is neither.
 *
 * The stitch itself is the same [PhotoSphereStitcher] capture uses; only the
 * pixels' origin differs. A foreign lens's distortion is unknown, so none is
 * applied.
 */
@Composable
fun ImportPhotosScreen(
    onSphereReady: (StitchedSphere) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val optics = rememberSphereOptics()
    val deviceProfile = remember { SphereDeviceProfile.forDevice(context) }

    var picked by remember { mutableStateOf<List<File>>(emptyList()) }
    var posesStamped by remember { mutableStateOf(false) }
    var importDir by remember { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var stitchJob by remember { mutableStateOf<Job?>(null) }
    // Overlap strategy: the prototype's winner-takes-all lives here too, so
    // an import can be re-run with each strategy on the same photos.
    // Debug builds default to the same crisp seam as the Blender room proof.
    // Release keeps the shipped blend.
    var seamMode by remember {
        mutableStateOf(if (BuildConfig.DEBUG) SeamMode.WinnerTakeAll else SeamMode.Blend)
    }
    // Progress travels as a flow: the stitcher reports from a worker thread,
    // and Compose state must not be written from there.
    val stitchProgress = remember { MutableStateFlow<StitchProgress?>(null) }
    val progress by stitchProgress.collectAsStateWithLifecycle()

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_PICK)
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            Logging.i("Picked ${uris.size} photos")
            val dir = File(File(context.cacheDir, "imports"), "import_${System.currentTimeMillis()}")
            dir.mkdirs()
            importDir?.let { old -> if (old != dir) old.deleteRecursively() }
            val files = uris.mapIndexedNotNull { index, uri ->
                copyUri(context, uri, File(dir, "import_%02d.jpg".format(index)))
            }
            if (files.size < PhotoSphereStitcher.MIN_STITCHABLE_FRAMES) {
                error = context.getString(R.string.import_need_more)
                return@launch
            }
            error = null
            picked = files
            posesStamped = files.all { readStampedPose(it) != null }
            importDir = dir
        }
    }

    fun startImportStitch() {
        val files = picked
        if (stitchJob != null || files.size < PhotoSphereStitcher.MIN_STITCHABLE_FRAMES) return
        stitchProgress.value = StitchProgress.Preparing
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val fieldOfView = optics.fieldOfView
            Logging.i("Import stitch started with ${files.size} photos (seams: $seamMode)")
            try {
                val stamped = files.map { readStampedPose(it) }
                val useStamped = stamped.all { it != null }
                Logging.i("Import poses: ${if (useStamped) "stamped EXIF" else "even ring"}")
                val poses = if (useStamped) {
                    stamped.requireNoNulls()
                } else {
                    fallbackRingPoses(files.size, fieldOfView.horizontalDegrees)
                }
                val frames = files.mapIndexed { index, file ->
                    val pose = poses[index]
                    SphereFrame(
                        file = file,
                        pose = CameraPose(
                            yawDegrees = pose.yawDegrees,
                            pitchDegrees = pose.pitchDegrees,
                            rollDegrees = pose.rollDegrees,
                        ),
                        index = index,
                    )
                }
                // Select stitcher backend based on debug preference
                val backend = StitcherBackend.getSelectedBackend(context)
                val useCppStitcher = backend == StitcherBackend.Backend.CPP_OPENCV

                // Create session ID for C++ stitcher if needed
                val cppSessionId = if (useCppStitcher) SphereImageStore.newSessionId() else null

                // Write poses.json for C++ stitcher if using C++ backend
                if (useCppStitcher) {
                    val shotRecords = frames.map { frame ->
                        SphereImageStore.ShotRecord(
                            file = frame.file,
                            index = frame.index,
                            yawDegrees = frame.pose.yawDegrees,
                            pitchDegrees = frame.pose.pitchDegrees,
                            rollDegrees = frame.pose.rollDegrees,
                        )
                    }
                    SphereImageStore.writePosesJsonForCppStitcher(
                        context = context,
                        sessionId = cppSessionId!!,
                        shots = shotRecords,
                        horizontalFovDegrees = fieldOfView.horizontalDegrees,
                    )
                }

                val stitchResult = if (useCppStitcher) {
                    // C++ OpenCV native stitcher (debug only)
                    var cppError: String? = null
                    val bitmap = OpenCv360Stitcher.create()?.let { stitcher ->
                        val outputFile = File(context.filesDir, "temp_import_stitch_${System.currentTimeMillis()}.jpg")
                        val result = stitcher.stitch360(
                            jsonPath = SphereImageStore.sessionDirectory(context, cppSessionId!!)
                                .resolve("poses.json").absolutePath,
                            outputPath = outputFile.absolutePath,
                            outWidth = 1024,
                            ssaa = 2,
                            hfovDeg = fieldOfView.horizontalDegrees,
                            doGain = true,
                            doRefine = true,
                            refineIters = 4
                        )
                        if (result.success) {
                            android.graphics.BitmapFactory.decodeFile(result.outputPath)
                        } else {
                            cppError = result.errorMessage?.takeUnless { it == "See logcat for details" }
                                ?: "Native stitcher failed"
                            null
                        }
                    } ?: run {
                        cppError = "C++ stitcher unavailable"
                        null
                    }
                    if (bitmap != null) {
                        Result.success(bitmap)
                    } else {
                        Result.failure(IllegalStateException(cppError ?: "C++ stitcher unavailable or failed"))
                    }
                } else {
                    // Kotlin PhotoSphereStitcher (default)
                    PhotoSphereStitcher.stitchPhotos(
                        frames = frames,
                        horizontalFovDegrees = fieldOfView.horizontalDegrees,
                        verticalFovDegrees = fieldOfView.verticalDegrees,
                        radialDistortion = null,
                        maxInputDimension = deviceProfile.stitchMaxInputDimension,
                        maxOutputWidth = deviceProfile.stitchMaxOutputWidth,
                        unsharpAmount = deviceProfile.unsharpAmount,
                        portraitRotationDegrees = optics.portraitRotationDegrees,
                        seamMode = seamMode,
                        crispPixelPick = StitcherBackend.isCrispPixelPick(context),
                        onProgress = { stitchProgress.value = it },
                    )
                }

                stitchResult.onSuccess { bitmap ->
                    val stitched = try {
                        withContext(Dispatchers.IO) {
                            SphereImageStore.writeStitchedSphere(
                                context = context,
                                bitmap = bitmap,
                            ).copy(
                                diagnostics = "Import: ${files.size} photos\n" +
                                    "Poses: ${if (useStamped) "stamped EXIF" else "even ring"}\n" +
                                    "Seams: $seamMode\n" +
                                    "FOV: ${fieldOfView.horizontalDegrees}° x " +
                                    "${fieldOfView.verticalDegrees}° (screen)",
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logging.e("Could not write the imported sphere", e)
                        null
                    } finally {
                        bitmap.recycle()
                    }
                    if (stitched == null) {
                        error = context.getString(
                            R.string.stitch_failed,
                            context.getString(R.string.stitch_error_write_failed),
                        )
                        return@onSuccess
                    }
                    Logging.i("Import stitch done")
                    onSphereReady(stitched)
                }.onFailure { failure ->
                    Logging.e("Import stitch failed", failure)
                    error = context.getString(
                        R.string.import_failed,
                        failure.message.orEmpty(),
                    )
                }
            } finally {
                stitchJob = null
            }
        }
        stitchJob = job
        job.start()
    }

    /**
     * Debug only: hand the picked photos to the experimental panorama lab.
     *
     * The lab lives in the debug source set, so this reaches it by class name
     * rather than by an import. Release never takes this branch, and the
     * activity is not in the release manifest either.
     */
    fun startDebugPanorama() {
        val files = picked
        if (!BuildConfig.DEBUG) return
        if (files.isEmpty() || stitchJob != null) return
        runCatching {
            context.startActivity(
                Intent()
                    .setClassName(
                        context,
                        "com.n30dyn4m1c.photosphere.panorama" +
                            ".PanoramaDebugActivity",
                    )
                    .putStringArrayListExtra(
                        "com.n30dyn4m1c.photosphere.panorama.FRAMES",
                        ArrayList(files.map { it.absolutePath }),
                    ),
            )
        }.onFailure { failure ->
            Logging.w("Debug panorama entry failed", failure)
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color.Black,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { insets ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .padding(horizontal = 32.dp),
            contentAlignment = Alignment.Center,
        ) {
            BackHandler { onBack() }
            val currentProgress = progress
            when {
                stitchJob != null && currentProgress != null -> Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (currentProgress.total > 0) {
                        CircularProgressIndicator(
                            progress = { currentProgress.displayFraction },
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    }
                    Text(
                        text = currentProgress.stageLabel() +
                            " - ${currentProgress.remainingPercent}% left",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center,
                    )
                    TextButton(onClick = { stitchJob?.cancel() }) {
                        Text(text = stringResource(R.string.stitch_cancel))
                    }
                }

                picked.isEmpty() -> Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.import_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = stringResource(R.string.import_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    error?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    Button(
                        onClick = {
                            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        shape = PillShape,
                        modifier = Modifier
                            .padding(top = 28.dp)
                            .fillMaxWidth()
                            .height(54.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.import_choose),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    TextButton(onClick = onBack, modifier = Modifier.padding(top = 8.dp)) {
                        Text(text = stringResource(R.string.import_back))
                    }
                }

                else -> Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(
                            R.string.import_ready,
                            picked.size,
                            stringResource(
                                if (posesStamped) {
                                    R.string.import_poses_stamped
                                } else {
                                    R.string.import_poses_ring
                                }
                            ),
                        ),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center,
                    )
                    error?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    Button(
                        onClick = { startImportStitch() },
                        shape = PillShape,
                        modifier = Modifier
                            .padding(top = 28.dp)
                            .fillMaxWidth()
                            .height(54.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.import_stitch, picked.size),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    // Debug only: same photos, the experimental AnyStitch-style
                    // panorama path instead of the sphere path. Release never
                    // shows this button.
                    if (BuildConfig.DEBUG) {
                        OutlinedButton(
                            onClick = { startDebugPanorama() },
                            shape = PillShape,
                            modifier = Modifier
                                .padding(top = 8.dp)
                                .fillMaxWidth()
                                .height(48.dp),
                        ) {
                            Text(
                                text = "Stitch as panorama (debug)",
                                style = MaterialTheme.typography.titleSmall,
                            )
                        }
                    }
                    // Same three strategies as capture's debug toggle, so one
                    // import can be re-run with each on the same photos.
                    TextButton(
                        onClick = {
                            seamMode = when (seamMode) {
                                SeamMode.Blend -> SeamMode.Carve
                                SeamMode.Carve -> SeamMode.WinnerTakeAll
                                SeamMode.WinnerTakeAll -> SeamMode.Blend
                            }
                        },
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        Text(
                            text = "Seams: ${when (seamMode) {
                                SeamMode.Blend -> "blend"
                                SeamMode.Carve -> "carve"
                                SeamMode.WinnerTakeAll -> "winner"
                            }}",
                        )
                    }
                    TextButton(
                        onClick = {
                            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        Text(text = stringResource(R.string.import_change))
                    }
                    TextButton(onClick = onBack) {
                        Text(text = stringResource(R.string.import_back))
                    }
                }
            }
        }
    }
}

/** The one line describing what the import stitch is currently doing. */
@Composable
private fun StitchProgress.stageLabel(): String = when (stage) {
    StitchStage.Preparing -> stringResource(R.string.stitch_stage_preparing)
    StitchStage.Reading -> stringResource(R.string.stitch_stage_reading, completed, total)
    StitchStage.Refining -> stringResource(R.string.stitch_stage_refining, completed, total)
    StitchStage.Seaming -> stringResource(R.string.stitch_stage_seaming)
    StitchStage.Stitching -> stringResource(R.string.stitch_stage_stitching)
    StitchStage.Projecting -> stringResource(R.string.stitch_stage_projecting)
}

/** Copies a picked photo into the import directory, or null when unreadable. */
private fun copyUri(context: Context, uri: Uri, dest: File): File? = runCatching {
    context.contentResolver.openInputStream(uri)?.use { input ->
        dest.outputStream().use { output -> input.copyTo(output) }
    } ?: throw IOException("Could not open $uri")
    dest
}.onFailure { error ->
    Logging.w("Could not copy $uri", error)
}.getOrNull()

/** This app's stamped attitude from a frame it saved, or null for foreign photos. */
private fun readStampedPose(file: File): CameraPose? {
    val comment = runCatching {
        ExifInterface(file).getAttribute(ExifInterface.TAG_USER_COMMENT)
    }.getOrNull() ?: return null
    val match = ATTITUDE_RE.find(comment) ?: return null
    val (yaw, pitch, roll) = match.destructured
    return runCatching {
        CameraPose(yaw.toFloat(), pitch.toFloat(), roll.toFloat())
    }.getOrNull()
}

/**
 * Poses for an ordered left-to-right series: a horizon ring spaced by the
 * lens's overlap step, centred on 0°.
 */
private fun fallbackRingPoses(count: Int, horizontalFovDegrees: Float): List<CameraPose> {
    val step = horizontalFovDegrees * 0.65f
    return List(count) { index ->
        CameraPose(
            yawDegrees = (index - (count - 1) / 2f) * step,
            pitchDegrees = 0f,
            rollDegrees = 0f,
        )
    }
}
