package dev.munia.android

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
