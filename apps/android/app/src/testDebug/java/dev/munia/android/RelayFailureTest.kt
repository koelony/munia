package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], qualifiers = "en")
class RelayFailureTest {
    private val context get() = org.robolectric.RuntimeEnvironment.getApplication()
    @Test fun failuresExplainWhatToDo() {
        RelayFailure.entries.forEach {
            assertEquals(false, it.title(context).isBlank())
            assertEquals(false, it.advice(context, "192.168.1.20:42179").isBlank())
        }
        assertEquals(true, RelayFailure.UNREACHABLE.advice(context, "192.168.1.20:42179").contains("192.168.1.20:42179"))
        // A silent locator surfaces as a connect timeout, so it names the address too.
        assertEquals(true, RelayFailure.TIMEOUT.advice(context, "192.168.1.20:42179").contains("192.168.1.20:42179"))
    }
}
