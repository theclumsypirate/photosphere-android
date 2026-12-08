package com.n30dyn4m1c.photosphere.panorama

import android.content.Context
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Debug-only panorama lab.
 *
 * Pick photos shot by rotating the phone, choose the projection, stitch. The
 * result can be saved into the app's sphere store like any other panorama, so
 * the normal viewer opens it.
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

    fun pickInto(dir: File) {
        result = null
        error = null
        message = null
        picked = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }
            ?: emptyList()
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(PanoramaPhotoStitcher.MAX_FRAMES)
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            val dir = File(File(context.cacheDir, "panorama_imports"),
                "run_${System.currentTimeMillis()}")
            dir.mkdirs()
            uris.forEachIndexed { index, uri ->
                copyUri(context, uri, File(dir, "photo_%02d.jpg".format(index)))
            }
            withContext(Dispatchers.Main) { pickInto(dir) }
        }
    }

    fun start() {
        if (running || picked.size < PanoramaPhotoStitcher.MIN_FRAMES) return
        result = null
        error = null
        message = null
        running = true
        progress = StitchProgress.Preparing
        scope.launch {
            val outcome = runCatching {
                PanoramaPhotoStitcher.stitch(
                    files = picked,
                    projection = projection,
                    horizontalFovDegrees = null,
                    onProgress = { progress = it },
                )
            }
            running = false
            progress = null
            outcome.onSuccess { result = it }
                .onFailure { failure ->
                    if (failure is CancellationException) throw failure
                    Logging.e("Debug panorama failed", failure)
                    error = failure.message ?: failure.javaClass.simpleName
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
                }, enabled = !running) {
                    Text("Pick photos (${picked.size})")
                }
                Button(onClick = { start() },
                    enabled = !running && picked.size >= PanoramaPhotoStitcher.MIN_FRAMES) {
                    Text("Stitch")
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = projection == PanoramaProjection.Cylindrical,
                    onClick = { projection = PanoramaProjection.Cylindrical },
                    enabled = !running,
                    label = { Text("Cylindrical") },
                )
                FilterChip(
                    selected = projection == PanoramaProjection.Equirectangular,
                    onClick = { projection = PanoramaProjection.Equirectangular },
                    enabled = !running,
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
                    Button(onClick = {
                        scope.launch {
                            val saved = runCatching {
                                withContext(Dispatchers.IO) {
                                    SphereImageStore.writeStitchedSphere(
                                        context = context,
                                        bitmap = finished.bitmap,
                                    ).copy(diagnostics = finished.diagnostics)
                                }
                            }
                            saved.onSuccess {
                                message = "Saved ${it.file.name} (${it.width}x${it.height})"
                            }.onFailure {
                                error = it.message ?: "Could not save"
                            }
                        }
                    }) { Text("Save to app gallery") }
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

private fun copyUri(context: Context, uri: Uri, destination: File): File? =
    runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            destination.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IOException("Could not open $uri")
        destination
    }.onFailure { error ->
        Logging.w("Debug panorama could not copy $uri", error)
    }.getOrNull()
