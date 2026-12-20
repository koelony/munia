package dev.munia.android

import android.content.Context

internal fun bindCloudEnvironment(context: Context) = CloudEnvironment.bind(context)

/**
 * Koel Cloud data on the device belongs to one account service. When an update points the same app
 * at another service, such as the production build installed over a staging test build of Munia,
 * nothing from the old service reaches the new one. The user signs in again. The session, cached
 * profile, plan, device list, host selection and connection checks are cleared, cloud dictionary
 * copies and their unsent edits are deleted, and account pairing gets a new device key. The local
 * dictionary, direct pairings and app settings stay, because they belong to the device.
 */
internal object CloudEnvironment {
    private const val PREFERENCES = "cloud-environment"
    private const val SERVICE = "api"

    @Synchronized fun bind(context: Context, api: String = BuildConfig.KOEL_API_URL) {
        val marker = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val account = context.getSharedPreferences("account-dev", Context.MODE_PRIVATE)
        // Builds before this marker recorded their service only next to a session.
        val previous = marker.getString(SERVICE, null)
            ?: account.getString("session-origin", null)
            ?: account.getString("api", null)?.trimEnd('/')
        if (previous == api && marker.contains(SERVICE)) return
        if (previous != null && previous != api) {
            // Every step is safe to repeat, and the marker moves only after all of them, so an
            // interrupted change finishes on the next start. The account data goes last because
            // older builds' service is read from it.
            PhoneIdentity.replaceAccountKey(context)
            dropCloudDictionaries(context, account.getString(DICTIONARY_OWNER, null))
            forgetAccountService(context, account)
            MuniaLog.i("Koel Cloud account transition=service-changed environment=${BuildConfig.KOEL_ENVIRONMENT}")
        }
        marker.edit().putString(SERVICE, api).commit()
    }

    /** Cloud copies are keyed by service and account. The local dictionary isn't touched. */
    private fun dropCloudDictionaries(context: Context, legacyOwner: String?) {
        val file = DictionaryFile(context.noBackupFilesDir)
        // A damaged or newer file stays as it is. Its cloud copies can't match this service's accounts.
        val state = runCatching { file.read(legacyOwner) }.getOrNull() ?: return
        if (state.clouds.isNotEmpty()) file.write(state.copy(clouds = emptyMap()))
    }
}
