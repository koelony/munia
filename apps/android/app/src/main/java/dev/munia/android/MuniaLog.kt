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
    }

    /** The first 8 hex digits of a public Endpoint ID, enough to tell Macs apart. */
    fun short(endpointId: String) = endpointId.take(8)
}
