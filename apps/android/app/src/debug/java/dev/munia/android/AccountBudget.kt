package dev.munia.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal class AccountBackoff(private val now: () -> Long) {
    private var until = 0L
    private var strikes = 0

    @Synchronized fun blocked() = now() < until

    @Synchronized fun limit(retryAfterMs: Long?) {
        val time = now()
        if (time >= until) strikes++
        val fallback = (5000L shl (strikes - 1).coerceIn(0, 6)).coerceAtMost(300_000)
        until = maxOf(until, time + (retryAfterMs ?: fallback).coerceIn(1000, Int.MAX_VALUE * 1000L))
    }

    @Synchronized fun success() {
        if (now() >= until) strikes = 0
    }
}

/** Counts finished HTTP attempts by endpoint and status. Status 0 means no HTTP response. */
internal class AccountRequestCounts {
    private data class Key(val endpoint: String, val status: Int)

    private val counts = mutableMapOf<Key, Long>()

    @Synchronized fun record(endpoint: String, status: Int) {
        val key = Key(endpoint, status)
        counts[key] = (counts[key] ?: 0L) + 1L
    }

    @Synchronized fun summarize(windowMs: Long): String {
        val total = counts.values.sum()
        val detail = counts.entries.sortedWith(compareBy({ it.key.endpoint }, { it.key.status }))
            .joinToString(",") { (key, count) -> "${key.endpoint}:${key.status}=$count" }
        counts.clear()
        return "Koel Cloud API hour_summary window_ms=$windowMs total=$total counts=${detail.ifEmpty { "-" }}"
    }
}

internal object AccountBudget {
    private val backoff = AccountBackoff(SystemClock::elapsedRealtime)
    private const val HOUR_MS = 3_600_000L
    private val counts = AccountRequestCounts()
    private val running = AtomicBoolean()
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    fun startDiagnostics() {
        if (!running.compareAndSet(false, true)) return
        var started = SystemClock.elapsedRealtime()
        handler.postDelayed(object : Runnable {
            override fun run() {
                val end = SystemClock.elapsedRealtime()
                MuniaLog.i(counts.summarize(end - started))
                started = end
                handler.postDelayed(this, HOUR_MS)
            }
        }, HOUR_MS)
    }

    fun sessionExpired() {
        MuniaLog.i("Koel Cloud account transition=session-expired")
        MuniaLog.i("Koel Cloud account transition=polling-stopped")
    }

    fun sessionResumed() {
        MuniaLog.i("Koel Cloud account transition=polling-resumed")
    }

    fun check() {
        if (backoff.blocked()) throw AccountRateLimited()
    }

    fun response(status: Int, retryAfter: String?) {
        if (status == 429) {
            val delay = retryAfter?.let {
                it.toIntOrNull()?.takeIf { seconds -> seconds >= 0 }?.times(1000L)
                    ?: runCatching {
                        ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() -
                            System.currentTimeMillis()
                    }.getOrNull()
            }
            backoff.limit(delay)
            throw AccountRateLimited()
        }
        if (status in 200..299) backoff.success()
    }

    fun log(method: String, status: Int, durationMs: Long) {
        counts.record(method, status)
        MuniaLog.i("Koel Cloud API endpoint=$method status=$status duration_ms=$durationMs")
    }
}

/** Permit one automatic profile sync per process. Sign-in supplies the new profile directly. */
internal class AccountStartup {
    private var used = false

    @Synchronized fun take(): Boolean {
        if (used) return false
        used = true
        return true
    }
}
