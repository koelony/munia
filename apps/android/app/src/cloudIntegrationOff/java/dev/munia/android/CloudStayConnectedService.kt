package dev.munia.android

import android.app.Activity
import android.content.Context

@Suppress("UNUSED_PARAMETER")
internal object CloudStayConnectedService {
    const val KEY = "stay-connected"
    fun enabled(context: Context) = false
    fun resumeIfEnabled(activity: Activity) = Unit
    fun enable(activity: Activity) = false
    fun disable(context: Context) = Unit
}
