package dev.munia.android

import android.os.Handler
import android.os.SystemClock
import java.util.concurrent.Executor

internal enum class EditorReadback(val status: String, val delivery: String) {
    MATCH("match", "committed_confirmed"),
    MISSING("missing", "committed_unverified"),
    DIFFERENT("mismatch", "committed_different_readback"),
    ERROR("error", "committed_unverified"),
    EDITOR_CHANGED("editor_changed", "committed_unverified"),
    TIMEOUT("timeout", "committed_unverified"),
}

/** Checks a single submitted write. A late or missing reply can only affect confirmation. */
internal fun verifyEditorDelivery(
    main: Handler,
    worker: Executor,
    surface: String,
    active: () -> Boolean,
    sameEditor: () -> Boolean,
    read: () -> Boolean?,
    done: (EditorReadback) -> Unit,
) {
    val started = SystemClock.elapsedRealtime()
    var settled = false
    var attempt = 0
    lateinit var retry: Runnable
    lateinit var timeout: Runnable
    fun log(result: EditorReadback) {
        MuniaLog.i("Editor readback surface=$surface attempt=$attempt outcome=${result.status} " +
            "elapsed_ms=${SystemClock.elapsedRealtime() - started}")
    }
    fun finish(result: EditorReadback) {
        if (settled) return
        settled = true
        main.removeCallbacks(timeout)
        main.removeCallbacks(retry)
        if (active()) done(result)
    }
    retry = Runnable {
        if (settled || !active()) return@Runnable
        if (!sameEditor()) {
            log(EditorReadback.EDITOR_CHANGED)
            finish(EditorReadback.EDITOR_CHANGED)
            return@Runnable
        }
        attempt++
        worker.execute {
            val result = runCatching(read).fold(
                { matches -> when (matches) {
                    true -> EditorReadback.MATCH
                    false -> EditorReadback.DIFFERENT
                    null -> EditorReadback.MISSING
                } },
                { EditorReadback.ERROR },
            )
            main.post {
                if (settled || !active()) return@post
                log(result)
                if (result == EditorReadback.MATCH || attempt == 2) finish(result)
                else main.postDelayed(retry, 200)
            }
        }
    }
    timeout = Runnable {
        if (active()) log(EditorReadback.TIMEOUT)
        finish(EditorReadback.TIMEOUT)
    }
    main.postDelayed(timeout, 500)
    retry.run()
}
