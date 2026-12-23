package com.n30dyn4m1c.photosphere.panorama

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.n30dyn4m1c.photosphere.storage.SphereImageStore
import com.n30dyn4m1c.photosphere.stitching.StitchProgress
import com.n30dyn4m1c.photosphere.stitching.StitchStage
import com.n30dyn4m1c.photosphere.util.Logging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug-only panorama lab.
 *
 * Pick photos shot by rotating the phone, choose the projection, stitch. An
 * equirectangular result can be saved into the sphere cache with a GPano
 * region that matches what the canvas covers; a cylindrical result is saved
 * as a plain JPEG because GPano only describes an equirectangular sphere.
 *
 * This screen never exists in a release build: the activity is declared in the
 * debug manifest only, and the import screen reaches it through a class-name
 * intent behind BuildConfig.DEBUG.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PanoramaDebugScreen(
    initialFiles: List<File>,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var picked by remember { mutableStateOf(initialFiles) }
    var projection by remember { mutableStateOf(PanoramaProjection.Cylindrical) }
    var running by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<StitchProgress?>(null) }
    var result by remember { mutableStateOf<PanoramaStitchResult?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var copying by remember { mutableStateOf(false) }
    val savingGuard = remember { AtomicBoolean(false) }

    val shownResult = result
    DisposableEffect(shownResult) {
        onDispose {
            if (!savingGuard.get()) shownResult?.bitmap?.recycle()
        }
    }

    fun pickInto(dir: File) {
        result = null
        error = null
        message = null
        picked = dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".jpg") }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(PanoramaPhotoStitcher.MAX_FRAMES)
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        copying = true
        scope.launch(Dispatchers.IO) {
            val root = File(context.cacheDir, "panorama_imports")
            val stamp = System.currentTimeMillis()
            var dir = File(root, "run_$stamp")
            var suffix = 1
            while (dir.exists()) {
                dir = File(root, "run_${stamp}_${suffix++}")
            }
            if (!dir.mkdirs() && !dir.isDirectory) {
                Logging.w("Debug panorama could not create ${dir.absolutePath}")
                withContext(Dispatchers.Main) {
                    copying = false
                    error = "Could not create the panorama workspace"
                }
                return@launch
            }
            var copied = 0
            try {
                uris.forEachIndexed { index, uri ->
                    ensureActive()
                    val target = File(dir, "photo_%02d.jpg".format(index))
                    if (copyUri(context, uri, target) != null) copied++
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Logging.w("Debug panorama could not copy picked photos", error)
            }
            if (copied == 0) {
                dir.deleteRecursively()
                withContext(Dispatchers.Main) {
                    copying = false
                    error = "Could not copy the picked photos"
                }
                return@launch
            }
            withContext(Dispatchers.Main) {
                pickInto(dir)
                copying = false
            }
            // Only drop older run directories once the new set is picked, so
            // an older selection is never deleted while it may still be used.
            sweepOldPanoramaRuns(root, dir)
        }
    }

    fun start() {
        if (running || saving || copying ||
            picked.size < PanoramaPhotoStitcher.MIN_FRAMES
        ) return
        result = null
        error = null
        message = null
        running = true
        progress = StitchProgress.Preparing
        scope.launch {
            try {
                val fresh = PanoramaPhotoStitcher.stitch(
                    files = picked,
                    projection = projection,
                    horizontalFovDegrees = null,
                    onProgress = { progress = it },
                )
                result = fresh
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Logging.e("Debug panorama failed", failure)
                error = failure.message ?: failure.javaClass.simpleName
            } finally {
                running = false
                progress = null
            }
        }
    }

    BackHandler { onBack() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Panorama (debug)") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back")
                    }
                },
            )
        },
    ) { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Arbitrary photos of the same scene, shot by rotating the phone. " +
                    "Geometry is ported from AnyStitch. The generative fill stage " +
                    "needs a GPU model, so overlaps are blended instead: expect " +
                    "clean seams when the camera only rotates, and visible parallax " +
                    "when it moves between shots.",
                style = MaterialTheme.typography.bodyMedium,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    picker.launch(
                        PickVisualMediaRequest(
                            ActivityResultContracts.PickVisualMedia.ImageOnly
                        )
                    )
                }, enabled = !running && !saving && !copying) {
                    Text("Pick photos (${picked.size})")
                }
                Button(onClick = { start() },
                    enabled = !running && !saving && !copying &&
                        picked.size >= PanoramaPhotoStitcher.MIN_FRAMES) {
                    Text("Stitch")
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = projection == PanoramaProjection.Cylindrical,
                    onClick = { projection = PanoramaProjection.Cylindrical },
                    enabled = !running && !saving && !copying,
                    label = { Text("Cylindrical") },
                )
                FilterChip(
                    selected = projection == PanoramaProjection.Equirectangular,
                    onClick = { projection = PanoramaProjection.Equirectangular },
                    enabled = !running && !saving && !copying,
                    label = { Text("Equirect") },
                )
            }

            if (picked.size in 1 until PanoramaPhotoStitcher.MIN_FRAMES) {
                Text("Pick at least ${PanoramaPhotoStitcher.MIN_FRAMES} photos.",
                    color = MaterialTheme.colorScheme.error)
            }

            progress?.let { current ->
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(
                        progress = { current.displayFraction },
                    )
                    Text(
                        "${stageLabel(current.stage)} ${current.completed}/${current.total}"
                            .trim(),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium)
            }

            message?.let {
                Text(it, color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium)
            }

            result?.let { finished ->
                Text(
                    "Result ${finished.bitmap.width} x ${finished.bitmap.height} " +
                        "(${finished.projection.label})",
                    style = MaterialTheme.typography.titleSmall,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(240.dp)
                        .horizontalScroll(rememberScrollState()),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Image(
                        bitmap = finished.bitmap.asImageBitmap(),
                        contentDescription = "Panorama result",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .height(240.dp)
                            .width((240.0 * finished.bitmap.width /
                                finished.bitmap.height.coerceAtLeast(1)).dp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !saving && !copying, onClick = {
                        if (saving || copying ||
                            !savingGuard.compareAndSet(false, true)
                        ) return@Button
                        saving = true
                        scope.launch {
                            try {
                                val sphere = withContext(Dispatchers.IO) {
                                    val saved = finished.gpano?.let { gpano ->
                                        SphereImageStore.writeStitchedSphere(
                                            context = context,
                                            bitmap = finished.bitmap,
                                            gpano = gpano,
                                        )
                                    } ?: saveCylindricalPanorama(context, finished)
                                    saved.copy(diagnostics = finished.diagnostics)
                                }
                                message = "Saved ${sphere.file.name} " +
                                    "(${sphere.width}x${sphere.height})"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                error = failure.message ?: "Could not save"
                            } finally {
                                saving = false
                                savingGuard.set(false)
                            }
                        }
                    }) { Text(if (saving) "Saving..." else "Save to app gallery") }
                }
                Text(finished.diagnostics,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun stageLabel(stage: StitchStage): String = when (stage) {
    StitchStage.Preparing -> "Preparing"
    StitchStage.Reading -> "Reading"
    StitchStage.Refining -> "Matching"
    StitchStage.Seaming -> "Seaming"
    StitchStage.Stitching -> "Warping"
    StitchStage.Projecting -> "Finishing"
}

/**
 * Saves a cylindrical debug panorama as a plain JPEG in the sphere cache.
 *
 * GPano metadata only describes an equirectangular sphere, so a cylindrical
 * projection must not carry it. The returned file is still in the sphere cache
 * and is shown by the debug screen; viewers will open it as a flat image.
 */
private fun saveCylindricalPanorama(
    context: Context,
    finished: PanoramaStitchResult,
): SphereImageStore.StitchedSphere {
    val directory = File(context.cacheDir, SphereImageStore.SPHERES_DIRECTORY_NAME)
    if (!directory.mkdirs() && !directory.isDirectory) {
        throw IOException("Could not create the sphere cache")
    }
    val file = File(directory,
        "sphere_pano_%s.jpg".format(System.currentTimeMillis()))
    val temp = File(directory, file.name + ".tmp")
    var moved = false
    try {
        FileOutputStream(temp).use { out ->
            if (!finished.bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                throw IOException("Could not encode the cylindrical panorama")
            }
        }
        Files.move(temp.toPath(), file.toPath(),
            StandardCopyOption.REPLACE_EXISTING)
        moved = true
    } finally {
        if (!moved) temp.delete()
    }
    // Like the main sphere writer, keep only the newest finished sphere. The
    // shared prefix lets the main stale sweep reclaim this debug output too.
    directory.listFiles()?.forEach { stale ->
        if (stale != file && stale.name.startsWith("sphere_") &&
            stale.name.endsWith(".jpg")
        ) {
            stale.delete()
        }
    }
    return SphereImageStore.StitchedSphere(
        file = file,
        width = finished.bitmap.width,
        height = finished.bitmap.height,
        diagnostics = finished.diagnostics,
    )
}

internal fun sweepOldPanoramaRuns(root: File, keep: File) {
    root.listFiles()?.forEach { entry ->
        if (entry != keep && entry.name.startsWith("run_")) {
            entry.deleteRecursively()
        }
    }
}

internal fun copyUri(context: Context, uri: Uri, destination: File): File? {
    val partial = File(destination.parentFile, destination.name + ".part")
    return try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            partial.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IOException("Could not open $uri")
        if (!partial.renameTo(destination)) {
            throw IOException("Could not finalize $destination")
        }
        destination
    } catch (cancelled: CancellationException) {
        partial.delete()
        throw cancelled
    } catch (error: Exception) {
        Logging.w("Debug panorama could not copy $uri", error)
        partial.delete()
        null
    }
}
