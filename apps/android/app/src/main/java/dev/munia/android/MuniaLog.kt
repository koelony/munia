package dev.munia.android

import android.util.Log

/**
 * Logcat breadcrumbs under the `Munia` tag for field debugging (`adb logcat -s Munia`). They name
 * the backend, sizes, durations and outcome kinds only: never tokens, keys, audio or transcripts.
 */
internal object MuniaLog {
    private const val TAG = "Munia"

    fun i(message: String) {
        Log.i(TAG, message)
        if (BuildConfig.DIAGNOSTICS_LOG) captureDevLog(message)
    }
}
