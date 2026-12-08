package com.n30dyn4m1c.photosphere.panorama

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.n30dyn4m1c.photosphere.ui.theme.PhotoSphereTheme
import java.io.File

/**
 * Hosts the debug-only panorama lab.
 *
 * Stitch as panorama runs in this activity, not inside the import flow, so a
 * crash or an out of memory in the experimental path cannot take the normal
 * camera or import screens with it.
 *
 * Debug only. The activity is declared in the debug manifest, and the release
 * manifest never contains it.
 */
class PanoramaDebugActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        val files = intent.getStringArrayListExtra(EXTRA_FRAMES)
            ?.map { File(it) }
            ?.filter { it.isFile }
            ?: emptyList()
        setContent {
            PhotoSphereTheme {
                PanoramaDebugScreen(
                    initialFiles = files,
                    onBack = { finish() },
                )
            }
        }
    }

    companion object {
        /**
         * Extra carrying the frame paths already copied by the import screen.
         * The import screen reaches this activity by class name, so the debug
         * source set is not a compile dependency of main.
         */
        const val EXTRA_FRAMES = "com.n30dyn4m1c.photosphere.panorama.FRAMES"
    }
}
