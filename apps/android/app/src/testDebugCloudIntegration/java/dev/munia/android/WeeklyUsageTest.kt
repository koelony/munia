package dev.munia.android

import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class WeeklyUsageTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun theProfileChangesWithThePlanOrAtTheEndOfThePeriod() {
        val now = Instant.parse("2026-12-14T00:00:00Z")
        assertNull(AccountPlan.fromSession(JSONObject()))
        assertNull(AccountPlan.fromSession(JSONObject().put("plan", "other")))
        val free = AccountPlan.fromSession(JSONObject().put("plan", "free"))!!
        assertEquals(false, free.needsRefresh("free", now))
        assertEquals(true, free.needsRefresh("lite", now))
        val profile = JSONObject().put("plan", "lite").put("planPeriodEnd", "2027-01-15T00:30:00+08:00")
            .put("joinedAt", "2026-01-20T00:00:00Z").put("planCancelAtPeriodEnd", true)
        val plan = AccountPlan.fromSession(profile)!!
        assertEquals(Instant.parse("2027-01-14T16:30:00Z"), plan.periodEnd)
        assertEquals(true, plan.ending)
        assertEquals(false, plan.needsRefresh("lite", now))
        assertEquals(true, plan.needsRefresh("lite", plan.periodEnd!!))
        val prefs = accountPreferences(app)
        prefs.edit().also(plan::save).apply()
        assertEquals(plan, AccountPlan.read(prefs))
        prefs.edit().also(free::save).apply()
        assertEquals(free, AccountPlan.read(prefs))
        assertNull(AccountPlan.fromSession(profile.put("planPeriodEnd", "bad"))?.periodEnd)
    }

    @Test fun weeklyAllowanceIsNeverNegative() {
        val usage = JSONObject().put("plan", "free").put("limit", 2000)
        assertEquals("Words left this week: 2,000", app.weeklyUsageCaption(usage))
        assertEquals("Words left this week: 760", app.weeklyUsageCaption(usage.put("weekUsed", "1240")))
        assertEquals("Words left this week: 0", app.weeklyUsageCaption(usage.put("weekUsed", "2500")))
    }

    @Test fun noInventedAllowanceForUnknownOrIncompleteReplies() {
        val usage = JSONObject()
        assertNull(app.weeklyUsageCaption(usage))
        assertNull(app.weeklyUsageCaption(usage.put("plan", "free")))
        assertEquals("Words used this week: 10",
            app.weeklyUsageCaption(usage.put("plan", "other").put("weekUsed", "10")))
        assertNull(app.weeklyUsageCaption(usage.put("weekUsed", "-1")))
    }
}
