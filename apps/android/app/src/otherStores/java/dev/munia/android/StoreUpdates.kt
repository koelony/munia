package dev.munia.android

import android.app.Activity
import android.content.Context

/** Builds from outside Google Play have no store to ask. */
@Suppress("UNUSED_PARAMETER")
internal class StoreUpdates(context: Context, changed: (StoreUpdate?) -> Unit) {
    fun check() = Unit
    fun start(activity: Activity) = Unit
    fun install() = Unit
}
