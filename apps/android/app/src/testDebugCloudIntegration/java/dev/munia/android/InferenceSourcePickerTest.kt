package dev.munia.android

import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class InferenceSourcePickerTest {
    @Test fun litePrefersAnOnlineDeviceAndOtherwiseUsesCloud() {
        val now = 1_800_000_000_000L
        val seen = now / 1000
        assertEquals(InferenceSource.DEVICE, initialInferenceSource(true, isOnlineSourceDevice(seen, true, now)))
        assertEquals(InferenceSource.CLOUD, initialInferenceSource(true, isOnlineSourceDevice(seen - 60, true, now)))
        assertEquals(InferenceSource.CLOUD, initialInferenceSource(true, isOnlineSourceDevice(seen, false, now)))
        assertEquals(InferenceSource.DEVICE, initialInferenceSource(false, false))
    }

    @Test fun freeCloudCardOnlyExplainsTheRestriction() {
        val context = RuntimeEnvironment.getApplication()
        val card = SourceChoiceCard(context, R.string.source_choice_cloud, R.string.source_choice_excluded, false)
        card.showSelection(false)
        assertFalse(card.isEnabled)
        assertFalse(card.isClickable)
        assertFalse(card.isFocusable)
        assertFalse(card.isSelected)
        assertEquals(1, card.childCount)
        val copy = card.getChildAt(0) as ViewGroup
        assertEquals("Only upgraded plans can connect.", (copy.getChildAt(2) as TextView).text.toString())
    }
}
