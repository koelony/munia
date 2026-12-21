package dev.munia.android

import android.app.Activity
import android.widget.LinearLayout
import android.widget.ScrollView

/** Shared navigation references this stub when Cloud integration is excluded. */
@Suppress("UNUSED_PARAMETER")
internal class AccountPage(private val host: Activity) {
    fun onboardingSignIn(done: (String?) -> Unit) = done("Koelony Cloud is unavailable.")
    fun attach(container: LinearLayout, scroll: ScrollView, pairing: Boolean) = Unit
    fun renderHostPicker(
        container: LinearLayout,
        onServiceAvailabilityChanged: (Boolean) -> Unit = {},
        onHostReadinessChanged: (Boolean) -> Unit = {},
        onSelected: () -> Unit,
    ) = Unit
    fun onboardingSourceStep(onCloud: () -> Unit, onPair: () -> Unit): OnboardingConnectionStep? = null
    fun pairingStep(content: (LinearLayout) -> Unit): OnboardingConnectionStep? = null
    fun renderSourceChoice(container: LinearLayout, onboarding: Boolean = false, onCloud: () -> Unit, onPair: () -> Unit) = Unit
    fun renderAccountDevices(container: LinearLayout, onHostReadinessChanged: (Boolean) -> Unit, onSelected: () -> Unit) = Unit
    fun renderDirectPairing(container: LinearLayout, onScan: () -> Unit, manualPairing: (LinearLayout) -> Unit) = Unit
    fun pairingNavigation(ready: Boolean, onboarding: Boolean, onBack: () -> Unit, onContinue: () -> Unit) = LinearLayout(host)
    fun detach() = Unit
}
