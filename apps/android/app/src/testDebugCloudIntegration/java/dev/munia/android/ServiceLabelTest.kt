package dev.munia.android

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The release packaging check proves the production APK has no label code or strings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ServiceLabelTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun expected(staging: String, dev: String) = when (BuildConfig.KOEL_ENVIRONMENT) {
        "production" -> null
        "staging" -> staging
        else -> dev
    }

    @Test fun namesTheServiceOfEveryBuildThatIsNotOnProduction() {
        assertEquals(expected("Staging service", "Dev service"), serviceNotice(context)?.title)
        if (BuildConfig.KOEL_ENVIRONMENT != "production") assertTrue(serviceNotice(context)!!.detail.isNotBlank())
    }

    @Test @Config(qualifiers = "zh-rHK")
    fun isTranslatedForHongKong() {
        assertEquals(expected("測試環境服務", "開發環境服務"), serviceNotice(context)?.title)
    }
}
