package dev.munia.android

import android.content.Context

@Suppress("UNUSED_PARAMETER")
internal fun selectedAccountRelay(context: Context): RelayDevice? = null

@Suppress("UNUSED_PARAMETER")
internal fun requireAvailableAccountHost(context: Context, host: String, budgetMs: Long) = Unit

@Suppress("UNUSED_PARAMETER")
internal fun requireCurrentAccountSelection(context: Context, host: String, budgetMs: Long) = Unit

internal object AccountPresence {
    @Suppress("UNUSED_PARAMETER") fun observed(context: Context, transport: String) = Unit
}


internal fun accountPreferences(context: Context) =
    context.getSharedPreferences("account-dev", Context.MODE_PRIVATE)

@Suppress("UNUSED_PARAMETER")
internal fun bundledRelayCa(context: Context): ByteArray? = null

@Suppress("UNUSED_PARAMETER")
internal fun accountLabel(prefs: android.content.SharedPreferences, includeEmail: Boolean = false): String = ""

@Suppress("UNUSED_PARAMETER")
internal fun accountDirectLocators(context: Context, host: String): String? = null

@Suppress("UNUSED_PARAMETER")
internal fun rememberAccountLocators(context: Context, device: RelayDevice) = Unit
