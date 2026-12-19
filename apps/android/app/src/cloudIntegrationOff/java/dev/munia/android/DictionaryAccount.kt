package dev.munia.android

import android.app.Activity
import android.widget.LinearLayout

/** Local-only builds include no account controls, network client or lifecycle work. */
@Suppress("UNUSED_PARAMETER")
internal class DictionaryAccount(app: MuniaApp) {
    fun start() = Unit
    fun foreground() = Unit
    fun attach(host: Activity, target: LinearLayout, footer: LinearLayout, signIn: () -> Unit): () -> Unit = {}
}
