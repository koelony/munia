package dev.munia.android

import android.content.Context
import android.content.res.Configuration
import java.time.Instant
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class InferenceSourcePickerTest {
    private fun context(locale: String): Context {
        val app = RuntimeEnvironment.getApplication()
        val config = Configuration(app.resources.configuration)
        config.setLocale(Locale.forLanguageTag(locale))
        return app.createConfigurationContext(config)
    }

    @Test fun bothPlansPreferAnOnlineDeviceAndOtherwiseUseCloud() {
        val now = 1_800_000_000_000L
        val seen = now / 1000
        assertEquals(InferenceSource.DEVICE, initialInferenceSource(isOnlineSourceDevice(seen, true, now)))
        assertEquals(InferenceSource.CLOUD, initialInferenceSource(isOnlineSourceDevice(seen - 60, true, now)))
        assertEquals(InferenceSource.CLOUD, initialInferenceSource(isOnlineSourceDevice(seen, false, now)))
        assertEquals(InferenceSource.CLOUD, initialInferenceSource(false))
    }

    @Test fun freeCloudCardCanBeSelectedWithOrWithoutAUsageResult() {
        val locale = context("en-US")
        val words = freeWords(JSONObject("""{"plan":"free","limit":2000,"weekUsed":"760"}"""))
        assertEquals("2,000 words a week · 1,240 left", locale.freeCloudAllowance(words))
        assertEquals("2,000 words a week", locale.freeCloudAllowance(null))
        assertEquals("每星期 2,000 字 · 仲有 1,240 字", context("zh-HK").freeCloudAllowance(words))
        val card = SourceChoiceCard(locale, R.string.source_choice_cloud, locale.freeCloudAllowance(words), true)
        card.setOnClickListener { card.showSelection(true) }
        assertTrue(card.isEnabled)
        assertTrue(card.performClick())
        assertTrue(card.isSelected)
    }

    @Test fun exhaustedQuotaUsesTheExactResetTimeInBothLanguages() {
        val reset = Instant.parse("2026-12-21T00:00:00Z")
        assertEquals("Weekly Cloud words used up. Resets Mon 08:00 (Hong Kong time). Upgrade to Lite for unlimited words.",
            cloudQuotaMessage(context("en-US"), reset))
        assertEquals("今個星期嘅雲端字數用晒。 香港時間 週一 08:00 重設。 升級做 Lite 就可以無限字數。",
            cloudQuotaMessage(context("zh-HK"), reset))
        assertTrue(cloudQuotaMessage(context("en-US"), null).contains("Pair a device"))
    }
}
