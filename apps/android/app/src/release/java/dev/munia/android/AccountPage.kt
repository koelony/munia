package dev.munia.android

import android.app.Activity
import android.content.Intent
import android.widget.LinearLayout
import android.widget.ScrollView

/** Account is a development feature. The release navigation never mounts this page. */
@Suppress("UNUSED_PARAMETER")
internal class AccountPage(host: Activity) {
    fun attach(container: LinearLayout, scroll: ScrollView, pairing: Boolean) = Unit
    fun detach() = Unit
    fun importRelayCa(resultCode: Int, data: Intent?) = Unit
}
