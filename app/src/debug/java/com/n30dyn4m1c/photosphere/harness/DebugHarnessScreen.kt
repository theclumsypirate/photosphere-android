package com.n30dyn4m1c.photosphere.harness

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import com.n30dyn4m1c.photosphere.camera.DebugHarnessCameraScreen
import com.n30dyn4m1c.photosphere.camera.rememberSphereOptics
import com.n30dyn4m1c.photosphere.panorama.PanoramaPhotoStitcher
import com.n30dyn4m1c.photosphere.stitching.CameraPose
import com.n30dyn4m1c.photosphere.util.Logging
import com.n30dyn4m1c.photosphere.stitching.SphereFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebugHarnessScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val optics = rememberSphereOptics()
    var pickedFiles by remember { mutableStateOf<List<File>>(emptyList()) }
    var importDir by remember { mutableStateOf<File?>(null) }
    var state by remember { mutableStateOf(HarnessRunState()) }
    var compare by remember { mutableStateOf(false) }
    var showCamera by remember { mutableStateOf(false) }
    var coverageReport by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(100)
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            val dir = File(context.cacheDir, "harness_import_${System.currentTimeMillis()}").apply { mkdirs() }
            importDir?.takeIf { it != dir }?.deleteRecursively()
            val files = uris.mapIndexedNotNull { i, uri ->
                runCatching {
                    val f = File(dir, "frame_${"%03d".format(i)}.jpg")
                    context.contentResolver.openInputStream(uri)?.use { input -> f.outputStream().use { input.copyTo(it) } }
                    f
                }.getOrNull()
            }
            withContext(Dispatchers.Main) {
                importDir = dir
                pickedFiles = files
                state = HarnessRunState(message = "Selected ${files.size} photos")
                compare = false
            }
        }
    }

    fun loadLatestSession() {
        scope.launch(Dispatchers.IO) {
            val sessionsRoot = File(context.cacheDir, "sphere_sessions")
            val latest = sessionsRoot.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.lastModified() }
            val files = latest?.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") && !it.name.contains("_t") }
                ?.sortedBy { it.name }
                ?: emptyList()
            withContext(Dispatchers.Main) {
                if (files.isEmpty()) {
                    state = HarnessRunState(message = "No capture session frames found")
                } else {
                    pickedFiles = files
                    state = HarnessRunState(message = "Loaded ${files.size} frames from last capture session")
                    compare = false
                }
            }
        }
    }

    fun runHarnessOn(files: List<File>) {
        if (files.size < 3 || state.running) return
        scope.launch {
            val frames = withContext(Dispatchers.IO) { buildFrames(files, optics) }
            val coverage = withContext(Dispatchers.IO) {
                runCatching {
                    DebugCoverageDiagnostics.analyze(
                        context = context,
                        frames = frames,
                        horizontalFovDegrees = optics.fieldOfView.horizontalDegrees,
                        verticalFovDegrees = optics.fieldOfView.verticalDegrees,
                        distortion = optics.radialDistortion,
                    )
                }.getOrNull()
            }
            coverageReport = coverage?.summary
            state = state.copy(
                running = true,
                message = "Coverage ${coverage?.let { "${(it.coverage * 100).toInt()}%" } ?: "unknown"}. Running all harness tests...",
                results = emptyList(),
                bestId = null,
                panoramaResults = emptyList(),
                panoramaCompleted = 0,
                panoramaTotal = 0,
                panoramaCurrentLabel = "",
            )
            val final = DebugHarnessRunner.run(context, frames, optics.fieldOfView, optics) { state = it }
            val coverageLine = coverageReport ?: "No coverage report"
            DebugHarnessLog.append(context, "Coverage: $coverageLine")
            Logging.i("Harness coverage: $coverageLine")
            state = final.copy(
                message = final.message + " | " + coverageLine,
            )
        }
    }

    fun runHarness() {
        runHarnessOn(pickedFiles)
    }

    fun runPanoramaOn(files: List<File>) {
        if (files.size < PanoramaPhotoStitcher.MIN_FRAMES ||
            state.running
        ) return
        scope.launch {
            state = DebugHarnessRunner.runPanorama(context, files) {
                state = it
            }
        }
    }

    if (showCamera) {
        DebugHarnessCameraScreen(
            onSphereReady = { _, _ ->
                scope.launch(Dispatchers.IO) {
                    // Use frames from latest session for harness; stitched sphere is debug artifact.
                    val sessionsRoot = File(context.cacheDir, "sphere_sessions")
                    val latest = sessionsRoot.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.lastModified() }
                    val files = latest?.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") && !it.name.contains("_t") }
                        ?.sortedBy { it.name }
                        ?: emptyList()
                    withContext(Dispatchers.Main) {
                        showCamera = false
                        pickedFiles = files
                        compare = false
                        if (files.size >= 3) {
                            state = HarnessRunState(
                                message = "Captured ${files.size} frames. Auto-running all harness tests..."
                            )
                            runHarnessOn(files)
                        } else {
                            state = HarnessRunState(
                                message = "Capture finished, but not enough session frames found."
                            )
                        }
                    }
                }
            },
            onBack = { showCamera = false },
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Harness tests (debug)") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        if (compare && state.results.any { it.error == null }) {
            CompareResults(
                results = state.results.filter { it.error == null }.sortedByDescending { it.score },
                bestId = state.bestId,
                onClose = { compare = false },
                modifier = Modifier.padding(padding)
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Text(
                        "Debug-only stitch harness. Pick photos or capture with camera; after camera capture it auto-runs all stitch tests (seams, refinement, distortion, block exposure, warp, graph, perceptual seam, moving mask, color debug, resolution/unsharp). Scores and swipe-compares equirectangular results. The panorama checks run on the same real picked photos: cylindrical and equirectangular stitches, rotated picker order, cancellation, EXIF focal, geometry guards, GPano output and atomic copying.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            }) { Text("Pick photos (${pickedFiles.size})") }
                            OutlinedButton(onClick = { loadLatestSession() }) { Text("Use last session") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { showCamera = true }, enabled = !state.running) {
                                Text("Capture with camera")
                            }
                            Button(onClick = { runHarness() }, enabled = pickedFiles.size >= 3 && !state.running) {
                                Text(if (state.running) "Running..." else "Run harness tests")
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { runPanoramaOn(pickedFiles) },
                                enabled = pickedFiles.size >= PanoramaPhotoStitcher.MIN_FRAMES &&
                                    !state.running,
                            ) {
                                Text("Run panorama checks")
                            }
                        }
                    }
                }
                if (state.total > 0) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            LinearProgressIndicator(
                                progress = { if (state.total == 0) 0f else state.completed.toFloat() / state.total },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text("${state.completed}/${state.total} ${state.currentLabel}")
                            if (state.stitchTotal > 0) {
                                val fraction = state.stitchFraction
                                    ?: (state.stitchCompleted.toFloat() / state.stitchTotal)
                                val remaining = ((1f - fraction.coerceIn(0f, 1f)) * 100).toInt()
                                LinearProgressIndicator(
                                    progress = { fraction.coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Text(
                                    "Stitch ${state.stitchStage}: " +
                                        "${state.stitchCompleted}/${state.stitchTotal} units, " +
                                        "$remaining% left",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
                if (state.panoramaTotal > 0) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            LinearProgressIndicator(
                                progress = {
                                    state.panoramaCompleted.toFloat() /
                                        state.panoramaTotal.coerceAtLeast(1)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                "Panorama ${state.panoramaCompleted}/${state.panoramaTotal} " +
                                    state.panoramaCurrentLabel,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                state.message?.let { msg ->
                    item { Text(msg, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold) }
                }
                coverageReport?.let { report ->
                    item {
                        Text(
                            "Coverage mask (debug): $report",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (state.results.any { it.error == null }) {
                    item {
                        Button(onClick = { compare = true }) { Text("Compare / swipe results") }
                    }
                }
                val ranked = state.results.sortedByDescending { it.score }
                itemsIndexed(ranked, key = { _, r -> r.config.id }) { _, r ->
                    ResultCard(r, best = r.config.id == state.bestId)
                }
                if (state.panoramaResults.isNotEmpty()) {
                    item {
                        Text(
                            "Panorama checks (debug, real picked photos)",
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    itemsIndexed(
                        state.panoramaResults,
                        key = { _, r -> "pano_${r.name}" },
                    ) { _, r -> PanoramaCheckCard(r) }
                }
            }
        }
    }
}

@Composable
private fun PanoramaCheckCard(r: PanoramaCheckResult) {
    val status = when {
        r.skipped -> "SKIP"
        r.passed -> "PASS"
        else -> "FAIL"
    }
    val color = when {
        r.skipped -> MaterialTheme.colorScheme.outline
        r.passed -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.error
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, color)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "$status ${r.name}",
                color = color,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text(
                "${r.runtimeMs} ms",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Text(r.detail, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ResultCard(r: HarnessResult, best: Boolean) {
    val border = if (best) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier = Modifier.fillMaxWidth().border(1.dp, border).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("#${r.config.id} ${r.config.label}", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (best) Text("BEST", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        }
        if (r.error != null) {
            Text("Error: ${r.error}", color = MaterialTheme.colorScheme.error)
        } else {
            Text(
                "Score ${"%.1f".format(r.score)} | coverage ${"%.1f".format(r.metrics.coverage * 100)}% | sharp ${"%.1f".format(r.metrics.sharpness)} | seam ${"%.2f".format(r.metrics.seamPenalty)} | exposure ${"%.2f".format(r.metrics.exposureBalance)} | ${r.metrics.runtimeMs}ms",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "seam=${r.config.seamMode} refine=${r.config.useRefinement} dist=${r.config.distortionEnabled} block=${r.config.perBlockExposure} warp=${r.config.localWarpAlignment} graph=${r.config.graphSubsetSelection} percept=${r.config.perceptualSeamCost} mask=${r.config.movingObjectSeamMask} color=${r.config.debugColorFrames}",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun CompareResults(results: List<HarnessResult>, bestId: String?, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val pagerState = rememberPagerState(pageCount = { results.size })
    Column(modifier = modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onClose) { Text("Back to list") }
            Spacer(Modifier.width(8.dp))
            Text("Swipe to compare equirectangular results", style = MaterialTheme.typography.bodyMedium)
        }
        HorizontalPager(state = pagerState, modifier = Modifier.weight(1f)) { page ->
            val r = results[page]
            val bmp = remember(r.bitmapFile.path) {
                runCatching { BitmapFactory.decodeFile(r.bitmapFile.path) }.getOrNull()
            }
            Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("#${r.config.id} ${r.config.label}", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    if (r.config.id == bestId) Text("BEST", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                }
                Text("Score ${"%.1f".format(r.score)} | coverage ${"%.1f".format(r.metrics.coverage * 100)}% | sharp ${"%.1f".format(r.metrics.sharpness)} | seam ${"%.2f".format(r.metrics.seamPenalty)} | exposure ${"%.2f".format(r.metrics.exposureBalance)}")
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = r.config.label,
                        modifier = Modifier.fillMaxWidth().weight(1f).background(Color.Black),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { Text("Cannot load image") }
                }
            }
        }
        Text("Result ${pagerState.currentPage + 1}/${results.size}. Swipe left/right.", style = MaterialTheme.typography.bodySmall)
    }
}

private fun buildFrames(files: List<File>, optics: com.n30dyn4m1c.photosphere.camera.SphereOptics): List<SphereFrame> {
    val stamped = files.map { readStampedPose(it) }
    val useStamped = stamped.all { it != null }
    val poses = if (useStamped) stamped.requireNoNulls() else fallbackRing(files.size, optics.fieldOfView.horizontalDegrees)
    return files.mapIndexed { i, f -> SphereFrame(file = f, pose = poses[i], index = i) }
}

private fun readStampedPose(file: File): CameraPose? = runCatching {
    val comment = ExifInterface(file).getAttribute(ExifInterface.TAG_USER_COMMENT) ?: return@runCatching null
    val m = Regex("""yaw=(-?\d+(?:\.\d+)?);pitch=(-?\d+(?:\.\d+)?);roll=(-?\d+(?:\.\d+)?)""").find(comment) ?: return@runCatching null
    CameraPose(m.groupValues[1].toFloat(), m.groupValues[2].toFloat(), m.groupValues[3].toFloat())
}.getOrNull()

private fun fallbackRing(count: Int, hFov: Float): List<CameraPose> {
    val step = (hFov * 0.75f).coerceIn(20f, 90f)
    return List(count) { i -> CameraPose(yawDegrees = i * step, pitchDegrees = 0f, rollDegrees = 0f) }
}
