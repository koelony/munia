package dev.munia.android

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

private const val SESSION_ORIGIN = "session-origin"
private const val CLOUD_ACTION_FAILED = "Koelony Cloud couldn’t do this. Try again later."
private val migrationLock = Any()

// Access under migrationLock. Never retain a second copy of the credential.
private var hostedSession: HostedSession? = null

private fun stopHostedSession() {
    hostedSession?.close()
    hostedSession = null
}

internal fun accountPreferences(context: Context) = synchronized(migrationLock) {
    AccountBudget.startDiagnostics()
    val prefs = context.getSharedPreferences("account-dev", Context.MODE_PRIVATE)
    val legacyApi = prefs.getString("api", null)?.trimEnd('/')
    val legacyRelay = prefs.getString("relay", null)?.trimEnd('/')
    val savedOrigin = prefs.getString(SESSION_ORIGIN, null) ?: legacyApi
    if (prefs.contains("token") && savedOrigin != BuildConfig.KOEL_API_URL) {
        // Never send an existing session to a different account service.
        forgetAccountService(context, prefs)
    } else if (legacyApi != null || legacyRelay != null) {
        val edit = prefs.edit().remove("api").remove("relay")
        if (prefs.contains("token")) edit.putString(SESSION_ORIGIN, BuildConfig.KOEL_API_URL)
        edit.apply()
        if (legacyRelay != null && legacyRelay != BuildConfig.KOEL_RELAY_URL) {
            context.getSharedPreferences("speech_setup", Context.MODE_PRIVATE)
                .edit().remove("relay_check").apply()
        }
    }
    if (prefs.contains("force")) {
        val edit = prefs.edit().remove("force")
        // Keep a legacy selection that was previously usable only in forced Relay mode.
        if (prefs.getBoolean("force", false) && !prefs.contains("selected-host")) {
            prefs.getString("approved-host", null)?.let { edit.putString("selected-host", it) }
        }
        edit.apply()
    }
    prefs
}

/**
 * Forget the session and everything cached from its account service: profile, plan, device list,
 * host selection, admission and connection checks. A signed-in user is asked to sign in again.
 */
internal fun forgetAccountService(context: Context, prefs: SharedPreferences) = synchronized(migrationLock) {
    stopHostedSession()
    val signedIn = prefs.contains("token")
    prefs.edit().clear().apply { if (signedIn) putBoolean("expired", true) }.apply()
    if (signedIn) AccountBudget.sessionExpired()
    context.getSharedPreferences("speech_setup", Context.MODE_PRIVATE).edit()
        .remove("relay_check").remove("account_check").remove("account_check_host").apply()
}

internal fun bundledRelayCa(context: Context): ByteArray? =
    if (BuildConfig.KOEL_RELAY_CA)
        context.resources.openRawResource(R.raw.koel_relay_ca).use { it.readBytes() }
    else null

internal fun Context.accountLabel(prefs: SharedPreferences, includeEmail: Boolean = false): String {
    val name = prefs.getString("display-name", "").orEmpty()
    val email = prefs.getString("email", "").orEmpty()
    val username = prefs.getString("username", "").orEmpty()
    return when {
        name.isNotBlank() && email.isNotBlank() && includeEmail -> "$name · $email"
        name.isNotBlank() -> name
        email.isNotBlank() -> email
        username.startsWith("google-") -> getString(R.string.account_google_name)
        else -> username
    }
}

internal class AccountService(private val context: Context) {
    val prefs = accountPreferences(context)
    val api = BuildConfig.KOEL_API_URL

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decode(text: String) = Base64.decode(text, Base64.DEFAULT)

    // Retain only the non-exportable handle for this service. Each operation
    // still gets a new cipher and reads the current session and IV together.
    private val accountKey by lazy {
        val alias = "munia-account-dev"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key =
            store.getKey(alias, null) as? SecretKey
                ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                    init(
                        KeyGenParameterSpec.Builder(
                                alias,
                                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                            )
                            .setBlockModes("GCM")
                            .setEncryptionPaddings("NoPadding")
                            .build()
                    )
                    generateKey()
                }
        key
    }

    private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding") to accountKey

    private fun bearer(session: String?, iv: String?): String {
        val (c, key) = cipher()
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, decode(checkNotNull(iv))))
        return "Bearer " + String(c.doFinal(decode(checkNotNull(session))), Charsets.UTF_8)
    }

    fun gate(method: String, budgetMs: Long = ACCOUNT_GATE_BUDGET_MS): JSONObject {
        val saved = prefs.all
        val token = saved["token"] as? String ?: throw RelayException("account-session: sign in again")
        AccountBudget.check()
        val request = Request.Builder().url("$api/koel.cloud.v1.$method")
            .header("Connect-Protocol-Version", "1")
            .header("Authorization", bearer(token, saved["iv"] as? String))
            .post("{}".toRequestBody("application/json".toMediaType())).build()
        val reply = readAccountGate(request, budgetMs, record = { code, elapsed ->
            AccountBudget.log(method, code, elapsed)
        }) { MuniaLog.i("Account $method: $it") }
        AccountBudget.response(reply.status, reply.retryAfter)
        if (prefs.getString("token", null) != token) throw RelayException("account-session: account changed")
        if (reply.status == 401) {
            expireIfUnchanged(token)
            throw RelayException("account-session: sign in again")
        }
        if (reply.status in listOf(400, 403, 404, 412))
            throw RelayException("account-access: selection is no longer available")
        check(reply.status == 200) { CLOUD_ACTION_FAILED }
        return JSONObject(reply.body)
    }

    fun rpc(
        method: String,
        body: JSONObject = JSONObject(),
        auth: Boolean = true,
        expectedToken: String? = null,
        timeoutMs: Int = 5000,
    ): JSONObject = sendRpc(method, body, auth, expectedToken, timeoutMs, prefs.all)

    private fun sendRpc(
        method: String, body: JSONObject, auth: Boolean, expectedToken: String?, timeoutMs: Int,
        saved: Map<String, *>,
    ): JSONObject {
        // Read both pieces of the encrypted credential from a single preference snapshot.
        val session = saved["token"] as? String
        if (auth && (session == null || expectedToken != null && session != expectedToken)) {
            throw AccountSessionEnded()
        }
        AccountBudget.check()
        val started = android.os.SystemClock.elapsedRealtime()
        var status = 0
        val iv = saved["iv"] as? String
        val conn =
            URI("$api/koel.cloud.v1.$method").toURL().openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Connect-Protocol-Version", "1")
            if (auth) conn.setRequestProperty("Authorization", bearer(session, iv))
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            status = conn.responseCode
            AccountBudget.response(status, conn.getHeaderField("Retry-After"))
            if (method == "AuthService/SignInWithGoogle" && status == 403) {
                if (body.optBoolean("reauthenticate")) throw InputProblem(R.string.account_delete_wrong_google)
                throw InputProblem(R.string.account_forbidden)
            }
            if (auth && status == 401) {
                expireIfUnchanged(checkNotNull(session))
                throw AccountSessionEnded()
            }
            if (method == "DictionaryService/Sync" && status in listOf(400, 412)) {
                val message = conn.errorStream?.bufferedReader()?.use {
                    runCatching { JSONObject(it.readText()).optString("message") }.getOrNull()
                }
                when (message?.substringAfterLast(": ")) {
                    "dictionary_reset" -> throw DictionaryReset()
                    "full_sync_required" -> throw FullSyncRequired()
                }
            }
            if (method == "DeviceService/Register" && status == 409)
                throw DeviceOwnedByAnotherAccount()
            if (method == "DeviceService/Register" && status == 403) {
                val message = conn.errorStream?.bufferedReader()?.use { it.readText() }
                val problem = message?.let { runCatching { JSONObject(it).optString("message") }.getOrNull() }
                if (problem?.endsWith("This device has been revoked") == true) throw DeviceRevoked()
            }
            if (!auth) accountAuthError(status)?.let { throw InputProblem(it) }
            if (method == "PairingService/Get" && status in listOf(400, 403, 404, 412))
                throw RelayException("account-access: selection is no longer available")
            if (status in 500..599) throw IOException(CLOUD_ACTION_FAILED)
            check(status == 200) { CLOUD_ACTION_FAILED }
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
            AccountBudget.log(method, status, android.os.SystemClock.elapsedRealtime() - started)
        }
    }

    fun saveSession(username: String, token: String, result: JSONObject) = synchronized(migrationLock) {
        stopHostedSession()
        val wasExpired = prefs.getBoolean("expired", false)
        val (c, key) = cipher()
        c.init(Cipher.ENCRYPT_MODE, key)
        prefs
            .edit()
            .apply {
                if (prefs.getString("username", null) != username) clear()
            }
            .remove("expired")
            .putBoolean("registered", false)
            .putString("display-name", result.optString("displayName"))
            .putString("email", result.optString("email"))
            .putString("iv", encode(c.iv))
            .putString("token", encode(c.doFinal(token.toByteArray())))
            .putString(SESSION_ORIGIN, api)
            .putString("username", username)
            .apply { AccountPlan.fromSession(result)?.save(this) }
            .apply()
        if (wasExpired) AccountBudget.sessionResumed()
    }

    fun refreshProfile() {
        val token = prefs.getString("token", null) ?: return
        val result = rpc("AuthService/GetSession", expectedToken = token)
        synchronized(migrationLock) {
            if (prefs.getString("token", null) == token &&
                prefs.getString("username", null) == result.optString("username")) {
                prefs.edit {
                    putString("display-name", result.optString("displayName"))
                    putString("email", result.optString("email"))
                    AccountPlan.update(this, result)
                }
            }
        }
    }

    fun hostedState(token: String): HostedSession = synchronized(migrationLock) {
        if (prefs.getString("token", null) != token)
            throw RelayException(RelayFailure.HOSTED_SIGN_IN.kind)
        hostedSession ?: HostedSession().also { hostedSession = it }
    }

    // Stop audio immediately, including while SignOut is waiting for the network.
    fun beginSignOut(): () -> Unit = synchronized(migrationLock) {
        val saved = prefs.all.filterKeys { it == "token" || it == "iv" }
        clearSession()
        return@synchronized {
            sendRpc("AuthService/SignOut", JSONObject(), true, null, 5000, saved)
            Unit
        }
    }

    fun hostedAuthorization(expectedToken: String): String {
        val saved = prefs.all
        if (saved["token"] != expectedToken) throw RelayException(RelayFailure.HOSTED_SIGN_IN.kind)
        return bearer(expectedToken, saved["iv"] as? String)
    }

    fun hostedRejected(token: String, error: HostedError) = synchronized(migrationLock) {
        if (prefs.getString("token", null) != token) return@synchronized
        if (error == HostedError.UNAUTHENTICATED) expireIfUnchanged(token)
    }

    fun selectHostedHost(token: String): Boolean = synchronized(migrationLock) {
        if (prefs.getString("token", null) != token) return false
        SpeechSetup(context).requireHostChoice = true
        prefs.edit {
            putString("selected-host", HOSTED_HOST_ID)
            remove("selected-host-name")
            remove("admitted-host")
            putBoolean("use-account-host", true)
        }
        if (CloudStayConnectedService.enabled(context)) CloudStayConnectedService.disable(context)
        true
    }

    private fun expireIfUnchanged(token: String) = synchronized(migrationLock) {
        if (prefs.getString("token", null) == token) {
            clearSession(expired = true)
            AccountBudget.sessionExpired()
        }
    }

    fun selectHost(token: String, endpoint: String, name: String) = synchronized(migrationLock) {
        check(prefs.getString("token", null) == token)
        require(endpoint != HOSTED_HOST_ID)
        stopHostedSession()
        SpeechSetup(context).requireHostChoice = false
        prefs.edit().remove("admitted-host").putString("selected-host", endpoint)
            .putString("selected-host-name", name).putBoolean("use-account-host", true).apply()
    }

    fun rememberAdmission(device: RelayDevice) = synchronized(migrationLock) {
        if (selectedAccountRelay(context) == device)
            prefs.edit().putString("admitted-host", device.hostEndpointId).apply()
    }

    /** Apply only to the session and selection that the successful server response describes. */
    fun clearRevokedRoute(token: String, expectedHost: String?, phoneRevoked: Boolean) = synchronized(migrationLock) {
        if (prefs.getString("token", null) != token) return
        if (!phoneRevoked && (expectedHost == null || prefs.getString("selected-host", null) != expectedHost)) return
        stopHostedSession()
        prefs.edit().apply {
            remove("selected-host")
            remove("selected-host-name")
            remove("admitted-host")
            remove("approved-host")
            remove("account-locator-host")
            remove("account-direct-locators")
            remove(CloudStayConnectedService.KEY)
            if (phoneRevoked) remove("registered")
        }.apply()
        CloudStayConnectedService.disable(context)
        CloudInput.routeChanged(context, warm = false)
    }

    fun clearSession(expired: Boolean = false) = synchronized(migrationLock) {
        stopHostedSession()
        prefs
            .edit()
            .clear()
            .putBoolean("expired", expired)
            .apply()
    }
}

internal class DeviceRevoked : IllegalStateException("This device has been revoked")

internal class DeviceOwnedByAnotherAccount : IllegalStateException("This device is registered to another account")

internal class AccountSessionEnded :
    IllegalStateException("Your session ended. Sign in again to check this device’s registration.")

/** Re-read the existing grant. A delayed admission may never create or restore a selection. */
internal fun requireCurrentAccountSelection(context: Context, host: String, budgetMs: Long) {
    val service = AccountService(context)
    val token = service.prefs.getString("token", null) ?: throw RelayException("account-session: sign in again")
    try {
        val grant = service.gate("PairingService/Get", minOf(budgetMs, ACCOUNT_GATE_BUDGET_MS))
            .optJSONObject("request")
        if (grant?.optString("host") != host || grant.optString("status") != "approved")
            throw RelayException("account-access: selected host changed")
    } catch (error: RelayException) {
        if (error.kind == "account-access") service.clearRevokedRoute(token, host, phoneRevoked = false)
        throw error
    }
}

internal fun selectedAccountRelay(context: Context): RelayDevice? =
    selectedAccountHost(context)?.takeUnless { it.isHosted }

internal fun selectedAccountHost(context: Context): RelayDevice? {
    val settings = accountPreferences(context).all
    val host = settings["selected-host"] as? String ?: return null
    if (settings["use-account-host"] == false || settings["token"] == null) return null
    if (host == HOSTED_HOST_ID) return hostedHost
    return RelayDevice(BuildConfig.KOEL_RELAY_URL, host, settings["selected-host-name"] as? String ?: "Koelony relay")
}

internal fun accountDirectLocators(context: Context, host: String): String? {
    val prefs = accountPreferences(context)
    if (prefs.getString("account-locator-host", null) != host) return null
    return prefs.getString("account-direct-locators", null)
}

internal fun rememberAccountLocators(context: Context, device: RelayDevice) {
    if (selectedAccountRelay(context)?.hostEndpointId == device.hostEndpointId) {
        accountPreferences(context).edit().putString("account-locator-host", device.hostEndpointId)
            .putString("account-direct-locators", device.nativeLocators).apply()
    }
}

internal object AccountPresence {
    private val worker = Executors.newSingleThreadExecutor()
    private val startup = AccountStartup()

    fun startup(context: Context) {
        val service = AccountService(context.applicationContext)
        if (startup.take() && service.prefs.contains("token")) worker.execute {
            runCatching { service.refreshProfile() }
        }
    }

    fun observed(context: Context, transport: String) {
        val path =
            when (transport) {
                "direct" -> "lan"
                "relay",
                "tailscale" -> transport
                else -> return
            }
        val service = AccountService(context)
        val prefs = service.prefs
        val token = prefs.getString("token", null) ?: return
        worker.execute {
            synchronized(this) {
                if (
                    !prefs.getBoolean("registered", false) ||
                        prefs.getString("token", null) != token
                )
                    return@execute
                val last = prefs.getLong("presence-time", 0)
                if (
                    prefs.getString("presence-path", null) == path &&
                        System.currentTimeMillis() - last in 0 until 30_000
                )
                    return@execute
                runCatching { publish(service, path, token) }
            }
        }
    }

    private fun publish(service: AccountService, path: String, token: String) {
        service.rpc(
            "DeviceService/Heartbeat",
            JSONObject().put("path", path),
            expectedToken = token,
        )
        if (service.prefs.getString("token", null) == token) {
            service.prefs
                .edit()
                .putLong("presence-time", System.currentTimeMillis())
                .putString("presence-path", path)
                .apply()
        }
    }
}
