package dev.munia.android

import android.app.Application

/** Initializes the Relay bridge once per process, before the app or keyboard can open a session. */
class MuniaApp : Application() {
    internal val typingDictionaries by lazy { TypingDictionaries(assets) }
    internal val typingEngines by lazy { TypingEngines(typingDictionaries) }

    override fun onCreate() {
        super.onCreate()
        RelayNative.initialize(this)
    }
}
