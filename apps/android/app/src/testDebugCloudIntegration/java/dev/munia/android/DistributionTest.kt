package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DistributionTest {
    @Test
    fun `only the ghos build links to the plan page`() {
        if (Distribution.current == Distribution.GOOGLE_PLAY) {
            assertEquals("", BuildConfig.PLAN_URL)
        } else {
            assertTrue(BuildConfig.PLAN_URL.startsWith("https://"))
        }
        assertEquals(Distribution.current == Distribution.GHOS, canOpenPlan)
    }

    @Test
    fun `every Cloud build links to the page that deletes the account`() {
        assertTrue(BuildConfig.DELETE_ACCOUNT_URL.startsWith("https://"))
        assertTrue(BuildConfig.DELETE_ACCOUNT_URL.endsWith("/delete-account"))
    }
}
