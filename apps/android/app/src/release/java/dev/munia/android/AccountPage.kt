package dev.munia.android

import android.app.Activity
import android.widget.LinearLayout
import android.widget.ScrollView

/** Account is a development feature. The release navigation never mounts this page. */
@Suppress("UNUSED_PARAMETER")
internal class AccountPage(host: Activity) {
    fun onboardingSignIn(done: (String?) -> Unit) = done("Koel Cloud is unavailable.")
    fun attach(container: LinearLayout, scroll: ScrollView, pairing: Boolean) = Unit
    fun renderHostPicker(
        container: LinearLayout,
        onServiceAvailabilityChanged: (Boolean) -> Unit,
        onHostReadinessChanged: (Boolean) -> Unit = {},
        onSelected: () -> Unit,
    ) = Unit
    fun detach() = Unit
}
