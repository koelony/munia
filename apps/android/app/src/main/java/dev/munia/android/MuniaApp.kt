package dev.munia.android

import android.app.Application

/** Initializes the Relay bridge once per process, before the app or keyboard can open a session. */
class MuniaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        RelayNative.initialize(this)
        if (BuildConfig.DIAGNOSTICS_LOG) initializeDevHooks(this)
    }
}
