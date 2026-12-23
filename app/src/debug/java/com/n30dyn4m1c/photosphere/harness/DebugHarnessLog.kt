package com.n30dyn4m1c.photosphere.harness

import android.content.Context
import com.n30dyn4m1c.photosphere.util.Logging
import java.io.File

/**
 * Plain text summary of the latest harness run.
 *
 * The same lines go through [Logging], so they also appear in the JSON log,
 * while this file gives the report one stable place to read the whole run
 * from: normal stitch configs, panorama checks and their details.
 */
internal object DebugHarnessLog {

    private const val DIRECTORY = "harness_results"
    private const val FILE_NAME = "harness_log.txt"

    fun reset(context: Context, header: List<String>) {
        write(context) { header.joinToString("\n", postfix = "\n") }
    }

    fun append(context: Context, line: String) {
        write(context) { existing ->
            if (existing.isEmpty() || existing.endsWith("\n")) {
                existing + line + "\n"
            } else {
                "$existing\n$line\n"
            }
        }
    }

    private fun write(context: Context, update: (String) -> String) {
        try {
            val directory = File(context.cacheDir, DIRECTORY).apply { mkdirs() }
            val file = File(directory, FILE_NAME)
            val existing = if (file.isFile) file.readText() else ""
            file.writeText(update(existing))
        } catch (error: Exception) {
            Logging.w("Could not write harness log", error)
        }
    }
}
