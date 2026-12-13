package dev.munia.android

import android.app.Application
import kotlin.concurrent.thread

/** Starts loading Relay while Android prepares the first activity or service. */
class MuniaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        if (BuildConfig.DIAGNOSTICS_LOG) initializeDevHooks(this)
        // Start loading while Android prepares the first component. Any earlier
        // bridge call waits for the same JVM class initializer to complete.
        thread(name = "Munia Relay startup") { RelayNative.available }
    }

    companion object {
        internal lateinit var instance: MuniaApp
            private set
    }
}
