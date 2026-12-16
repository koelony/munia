package dev.munia.android

import android.content.SharedPreferences
import java.time.Instant
import org.json.JSONObject

private const val ACCOUNT_PLAN_KEY = "plan"
private const val JOINED_AT = "joined-at"
private const val PERIOD_END = "plan-period-end"
private const val CANCEL_AT_PERIOD_END = "plan-cancel-at-period-end"

internal data class AccountPlan(
    val lite: Boolean,
    val periodEnd: Instant? = null,
    val ending: Boolean = false,
    val joinedAt: Instant? = null,
) {
    val name get() = if (lite) "lite" else "free"

    fun save(edit: SharedPreferences.Editor) {
        edit.putString(ACCOUNT_PLAN_KEY, name)
            .putString(PERIOD_END, periodEnd?.toString())
            .putBoolean(CANCEL_AT_PERIOD_END, ending)
            .putString(JOINED_AT, joinedAt?.toString())
    }

    fun needsRefresh(usagePlan: String, now: Instant) =
        name != usagePlan || (periodEnd != null && !periodEnd.isAfter(now))

    companion object {
        fun update(edit: SharedPreferences.Editor, result: JSONObject) {
            val plan = fromSession(result)
            if (plan != null) plan.save(edit)
            else edit.remove(ACCOUNT_PLAN_KEY).remove(PERIOD_END).remove(CANCEL_AT_PERIOD_END).remove(JOINED_AT)
        }

        fun fromSession(session: JSONObject): AccountPlan? = parse(
            session.optString("plan"), session.optString("planPeriodEnd"),
            session.opt("planCancelAtPeriodEnd") == true, session.optString("joinedAt"),
        )

        fun read(prefs: SharedPreferences): AccountPlan? {
            val saved = prefs.all
            return parse(saved[ACCOUNT_PLAN_KEY] as? String, saved[PERIOD_END] as? String,
                saved[CANCEL_AT_PERIOD_END] == true, saved[JOINED_AT] as? String)
        }

        private fun parse(name: String?, end: String?, ending: Boolean, joined: String?): AccountPlan? {
            val since = parseDate(joined)
            return when (name) {
                "free" -> AccountPlan(false, joinedAt = since)
                "lite" -> AccountPlan(true, parseDate(end), ending, since)
                else -> null
            }
        }

        private fun parseDate(value: String?): Instant? =
            value?.takeIf(String::isNotBlank)?.let { runCatching { Instant.parse(it) }.getOrNull() }
    }
}
