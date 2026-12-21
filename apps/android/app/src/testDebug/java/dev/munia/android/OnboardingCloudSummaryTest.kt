package dev.munia.android

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Onboarding tells Koelony Cloud from an account device by the selection, never by its display name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnboardingCloudSummaryTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) repeat(view.childCount) { yieldAll(descendants(view.getChildAt(it))) }
    }

    private fun texts(state: OnboardingPageState): List<String> =
        descendants(OnboardingView(activity, state).build()).filterIsInstance<TextView>().map { it.text.toString() }.toList()

    @Test fun koelonyCloudIsNamedOnceAndAnAccountDeviceKeepsItsName() {
        val hosted = texts(OnboardingPageState(OnboardingStep.CLOUD, cloudHost = "Koelony Cloud", cloudHosted = true, hostReady = true))
        assertEquals(1, hosted.count { it == "Koelony Cloud" })

        val device = texts(OnboardingPageState(OnboardingStep.CLOUD, cloudHost = "Desk", hostReady = true))
        assertTrue("Koelony Cloud" in device)
        assertTrue("Desk" in device)

        // A device that happens to share the service's old or new name is still shown as a device.
        val lookalike = texts(OnboardingPageState(OnboardingStep.CLOUD, cloudHost = "Koelony Cloud", hostReady = true))
        assertEquals(2, lookalike.count { it == "Koelony Cloud" })
    }

    @Test fun doneSummaryNamesTheServiceOrTheDevice() {
        val hosted = texts(OnboardingPageState(OnboardingStep.DONE, cloudHost = "Koelony Cloud", cloudHosted = true, hostReady = true))
        assertTrue("Koelony Cloud" in hosted)
        assertFalse(hosted.any { it.startsWith("Koelony Cloud:") })

        val device = texts(OnboardingPageState(OnboardingStep.DONE, cloudHost = "Desk", hostReady = true))
        assertTrue("Koelony Cloud: Desk" in device)
    }
}
