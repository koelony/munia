package dev.munia.android

import android.app.Activity
import android.content.Context
import android.widget.LinearLayout

// The shared call sites and these no-op hooks are erased when the build flag is false.
@Suppress("NOTHING_TO_INLINE", "UNUSED_PARAMETER")
internal inline fun initializeDevHooks(context: Context) = Unit

@Suppress("NOTHING_TO_INLINE", "UNUSED_PARAMETER")
internal inline fun captureDevLog(message: String) = Unit

@Suppress("NOTHING_TO_INLINE", "UNUSED_PARAMETER")
internal inline fun addDevSettings(activity: Activity, page: LinearLayout, replayOnboarding: () -> Unit) = Unit

@Suppress("NOTHING_TO_INLINE")
internal inline fun initializeNativeLog() = Unit
