package dev.munia.android

import android.content.Context
import android.icu.text.RelativeDateTimeFormatter
import android.icu.text.RelativeDateTimeFormatter.Direction
import android.icu.text.RelativeDateTimeFormatter.RelativeUnit
import android.text.format.DateUtils
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/** DateUtils normally uses the process locale, even when a screen uses fallback resources. */
internal fun Context.relativeTime(time: Long, now: Long, flags: Int = 0): CharSequence {
    val locale = interfaceLocale
    if (Locale.getDefault() == locale) {
        return DateUtils.getRelativeTimeSpanString(time, now, DateUtils.MINUTE_IN_MILLIS, flags)
    }
    val elapsed = now - time
    val (unit, size) = when {
        elapsed < DateUtils.HOUR_IN_MILLIS -> RelativeUnit.MINUTES to DateUtils.MINUTE_IN_MILLIS
        elapsed < DateUtils.DAY_IN_MILLIS -> RelativeUnit.HOURS to DateUtils.HOUR_IN_MILLIS
        elapsed < DateUtils.WEEK_IN_MILLIS -> RelativeUnit.DAYS to DateUtils.DAY_IN_MILLIS
        else -> return DateFormat.getDateInstance(DateFormat.MEDIUM, locale).format(Date(time))
    }
    return RelativeDateTimeFormatter.getInstance(locale).format((elapsed / size).toDouble(), Direction.LAST, unit)
}
