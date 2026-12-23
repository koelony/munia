package dev.munia.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Google Play builds say that an upgrade exists and link nowhere. */
internal val canOpenPlan = BuildConfig.PLAN_URL.isNotEmpty() && Distribution.current == Distribution.GHOS

internal fun openPlan(context: Context) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(BuildConfig.PLAN_URL))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { MuniaLog.i("Plan page did not open: ${it.javaClass.simpleName}") }
}

internal fun cloudQuotaAdvice(context: Context, resetsAt: Instant?): String {
    val upgrade = context.getString(R.string.hosted_quota_upgrade)
    if (resetsAt == null) return context.getString(R.string.hosted_quota_pair) + " " + upgrade
    val locale = context.resources.configuration.locales[0]
    val time = DateTimeFormatter.ofPattern("EEE HH:mm", locale)
        .withZone(ZoneId.of("Asia/Hong_Kong")).format(resetsAt)
    return context.getString(R.string.hosted_quota_reset, time) + " " + upgrade
}

internal fun cloudQuotaMessage(context: Context, resetsAt: Instant?): String =
    context.getString(R.string.hosted_quota_title) + " " + cloudQuotaAdvice(context, resetsAt)
