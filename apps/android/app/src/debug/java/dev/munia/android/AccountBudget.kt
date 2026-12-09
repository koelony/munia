package dev.munia.android

import android.os.SystemClock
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

internal object AccountBudget {
    private val backoff = AccountBackoff(SystemClock::elapsedRealtime)
    private var hour = -1L
    private val counts = mutableMapOf<String, Int>()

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

    @Synchronized fun log(method: String, status: Int, durationMs: Long) {
        val current = SystemClock.elapsedRealtime() / 3_600_000
        if (current != hour) {
            counts.clear()
            hour = current
        }
        val count = (counts[method] ?: 0) + 1
        counts[method] = count
        MuniaLog.i("Koel Cloud API endpoint=$method status=$status duration_ms=$durationMs hour_count=$count")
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
