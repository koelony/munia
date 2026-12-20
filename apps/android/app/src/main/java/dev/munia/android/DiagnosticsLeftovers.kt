package dev.munia.android

import android.content.Context
import java.io.File
import kotlin.concurrent.thread

/** The on-device diagnostics log of builds made with diagnostics, under the app's files directory. */
internal const val DIAGNOSTICS_DIRECTORY = "diagnostics"

/**
 * A build without diagnostics, such as the production update of a staging test build, deletes the
 * log that the earlier build left behind. Nothing in it can be read or shared any more.
 */
internal fun removeDiagnosticsLeftovers(context: Context) {
    val files = context.filesDir
    thread(name = "Munia diagnostics cleanup") { deleteDiagnosticsLeftovers(files) }
}

internal fun deleteDiagnosticsLeftovers(filesDir: File): Boolean =
    File(filesDir, DIAGNOSTICS_DIRECTORY).let { !it.exists() || it.deleteRecursively() }
