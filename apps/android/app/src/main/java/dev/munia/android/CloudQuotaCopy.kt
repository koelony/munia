package dev.munia.android

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun cloudQuotaAdvice(context: Context, resetsAt: Instant?): String {
    if (resetsAt == null) return context.getString(R.string.hosted_quota_pair)
    val locale = context.resources.configuration.locales[0]
    val time = DateTimeFormatter.ofPattern("EEE HH:mm", locale)
        .withZone(ZoneId.of("Asia/Hong_Kong")).format(resetsAt)
    return context.getString(R.string.hosted_quota_reset, time)
}

internal fun cloudQuotaMessage(context: Context, resetsAt: Instant?): String =
    context.getString(R.string.hosted_quota_title) + " " + cloudQuotaAdvice(context, resetsAt)
