package dev.munia.android

import android.app.Application
import kotlin.concurrent.thread

class MuniaApp : Application() {
    internal val dictionary by lazy { DictionaryStore(this) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        dictionary.load()
        if (BuildConfig.DIAGNOSTICS_LOG) initializeDevHooks(this)
        // Start loading while Android prepares the first component. Any earlier
        // bridge call waits for the same JVM class initializer to complete.
        if (BuildConfig.CLOUD_INTEGRATION) {
            thread(name = "Munia Relay startup") { RelayNative.available }
        }
    }

    companion object {
        internal lateinit var instance: MuniaApp
            private set
    }
}
