package dev.munia.android

import android.app.Application
import kotlin.concurrent.thread

class MuniaApp : Application() {
    internal val dictionaryAccount by lazy { DictionaryAccount(this) }
    internal val dictionary by lazy { DictionaryStore(this) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Before anything reads account or dictionary data.
        if (BuildConfig.CLOUD_INTEGRATION) bindCloudEnvironment(this)
        dictionary.load()
        if (BuildConfig.DIAGNOSTICS_LOG) initializeDevHooks(this) else removeDiagnosticsLeftovers(this)
        // Start loading while Android prepares the first component. Any earlier
        // bridge call waits for the same JVM class initializer to complete.
        if (BuildConfig.CLOUD_INTEGRATION) {
            dictionaryAccount.start()
            thread(name = "Munia Relay startup") { RelayNative.available }
        }
    }

    companion object {
        internal lateinit var instance: MuniaApp
            private set
    }
}
