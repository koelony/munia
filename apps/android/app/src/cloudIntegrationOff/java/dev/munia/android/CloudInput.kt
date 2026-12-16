package dev.munia.android

import android.content.Context
import java.util.concurrent.Executor
import org.json.JSONObject

/** Shared Relay call sites resolve to these hooks without creating a Cloud worker or session. */
@Suppress("UNUSED_PARAMETER")
internal object CloudInput {
    val worker: Executor get() = error("Cloud integration is disabled")

    fun nextOfflineCheck(target: HealthTarget): Long? = null
    fun start(context: Context) = Unit
    fun setActive(context: Context, owner: Any, active: Boolean) = Unit
    fun retry(context: Context, then: () -> Unit) = then()
    fun setPersistent(context: Context, status: ((RelayDevice?) -> Unit)?) = Unit
    fun finished(app: Context, failure: RelayFailure?) = Unit

    fun probe(
        app: Context,
        target: HealthTarget,
        capabilities: Boolean,
        explicit: Boolean,
        budget: Long?,
        retry: Boolean,
        reconnecting: () -> Unit,
        done: (Result<JSONObject>) -> Unit,
    ): (() -> Unit)? = null

    fun connect(
        app: Context,
        target: HealthTarget,
        retry: Boolean,
        remaining: () -> Long,
        ensureCurrent: () -> Unit,
        timing: RelayRequestTiming,
        reconnecting: () -> Unit = {},
    ): Long = throw RelayException("unavailable: Cloud integration is disabled")
}
