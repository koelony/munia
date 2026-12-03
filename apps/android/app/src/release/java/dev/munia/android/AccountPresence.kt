package dev.munia.android

import android.content.Context

@Suppress("UNUSED_PARAMETER")
internal fun selectedAccountRelay(context: Context): RelayDevice? = null

internal object AccountPresence {
    @Suppress("UNUSED_PARAMETER") fun observed(context: Context, transport: String) = Unit
}


internal fun accountPreferences(context: Context) =
    context.getSharedPreferences("account-dev", Context.MODE_PRIVATE)

@Suppress("UNUSED_PARAMETER")
internal fun bundledRelayCa(context: Context): ByteArray? = null
