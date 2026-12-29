package dev.munia.android

import android.content.Context

@Suppress("UNUSED_PARAMETER")
internal fun selectedAccountRelay(context: Context): RelayDevice? = null

@Suppress("UNUSED_PARAMETER")
internal fun requireCurrentAccountSelection(context: Context, host: String, budgetMs: Long) = Unit

internal object AccountPresence {
    @Suppress("UNUSED_PARAMETER") fun startup(context: Context) = Unit
    @Suppress("UNUSED_PARAMETER") fun observed(context: Context, transport: String) = Unit
}


@Suppress("NOTHING_TO_INLINE", "UNUSED_PARAMETER")
internal inline fun bindCloudEnvironment(context: Context) = Unit

internal fun accountPreferences(context: Context) =
    context.getSharedPreferences("account-dev", Context.MODE_PRIVATE)

@Suppress("UNUSED_PARAMETER")
internal fun bundledRelayCa(context: Context): ByteArray? = null

@Suppress("UNUSED_PARAMETER")
internal fun android.content.Context.accountLabel(prefs: android.content.SharedPreferences, includeEmail: Boolean = false): String = ""

@Suppress("UNUSED_PARAMETER")
internal fun accountDirectLocators(context: Context, host: String): String? = null

@Suppress("UNUSED_PARAMETER")
internal fun rememberAccountLocators(context: Context, device: RelayDevice) = Unit

internal val RelayDevice.isHosted: Boolean get() = false
internal fun RelayDevice.newDictationReceipts(): DictationReceipts? = null

@Suppress("UNUSED_PARAMETER")
internal fun hostedTransport(
    context: Context, origin: HealthTarget, receipts: DictationReceipts? = null, continuation: String? = null,
    dictionary: DictionaryPrompt? = null, chunk: String? = null,
): HostTransport =
    error("Hosted inference is available in Koel Cloud development builds")

internal fun selectedAccountHost(context: Context): RelayDevice? = selectedAccountRelay(context)
