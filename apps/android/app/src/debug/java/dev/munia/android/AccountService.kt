package dev.munia.android

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

private const val SESSION_ORIGIN = "session-origin"
private val migrationLock = Any()

internal fun accountPreferences(context: Context) = synchronized(migrationLock) {
    val prefs = context.getSharedPreferences("account-dev", Context.MODE_PRIVATE)
    val legacyApi = prefs.getString("api", null)?.trimEnd('/')
    val legacyRelay = prefs.getString("relay", null)?.trimEnd('/')
    val savedOrigin = prefs.getString(SESSION_ORIGIN, null) ?: legacyApi
    if (prefs.contains("token") && savedOrigin != BuildConfig.KOEL_API_URL) {
        // Never send an existing session to a different account service.
        prefs.edit().clear().putBoolean("expired", true).apply()
        context.getSharedPreferences("speech_setup", Context.MODE_PRIVATE)
            .edit().remove("relay_check").apply()
    } else if (legacyApi != null || legacyRelay != null) {
        val edit = prefs.edit().remove("api").remove("relay")
        if (prefs.contains("token")) edit.putString(SESSION_ORIGIN, BuildConfig.KOEL_API_URL)
        edit.apply()
        if (legacyRelay != null && legacyRelay != BuildConfig.KOEL_RELAY_URL) {
            context.getSharedPreferences("speech_setup", Context.MODE_PRIVATE)
                .edit().remove("relay_check").apply()
        }
    }
    prefs
}

internal fun bundledRelayCa(context: Context): ByteArray? =
    if (BuildConfig.KOEL_RELAY_CA)
        context.resources.openRawResource(R.raw.koel_relay_ca).use { it.readBytes() }
    else null

internal fun accountLabel(prefs: SharedPreferences, includeEmail: Boolean = false): String {
    val name = prefs.getString("display-name", "").orEmpty()
    val email = prefs.getString("email", "").orEmpty()
    val username = prefs.getString("username", "").orEmpty()
    return when {
        name.isNotBlank() && email.isNotBlank() && includeEmail -> "$name · $email"
        name.isNotBlank() -> name
        email.isNotBlank() -> email
        username.startsWith("google-") -> "Google account"
        else -> username
    }
}

internal class AccountService(context: Context) {
    val prefs = accountPreferences(context)
    val api = BuildConfig.KOEL_API_URL

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decode(text: String) = Base64.decode(text, Base64.DEFAULT)

    private fun cipher(): Pair<Cipher, SecretKey> {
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
        return Cipher.getInstance("AES/GCM/NoPadding") to key
    }

    fun rpc(
        method: String,
        body: JSONObject = JSONObject(),
        auth: Boolean = true,
        expectedToken: String? = null,
    ): JSONObject {
        // Read both pieces of the encrypted credential from a single preference snapshot.
        val saved = prefs.all
        val session = saved["token"] as? String
        check(expectedToken == null || session == expectedToken) { "Account changed" }
        val iv = saved["iv"] as? String
        val conn =
            URI("$api/koel.cloud.v1.$method").toURL().openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Connect-Protocol-Version", "1")
            if (auth) {
                val (c, key) = cipher()
                c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, decode(checkNotNull(iv))))
                conn.setRequestProperty(
                    "Authorization",
                    "Bearer " + String(c.doFinal(decode(checkNotNull(session))), Charsets.UTF_8),
                )
            }
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (method == "AuthService/SignInWithGoogle" && conn.responseCode == 403)
                error("This Google account is not allowed.")
            if (auth && conn.responseCode == 401) {
                if (session == prefs.getString("token", null)) clearSession(expired = true)
                throw AccountSessionEnded()
            }
            val status = conn.responseCode
            if (method == "DeviceService/Register" && status == 409)
                throw DeviceOwnedByAnotherAccount()
            if (method == "DeviceService/Register" && status == 403) {
                val message = conn.errorStream?.bufferedReader()?.use { it.readText() }
                val problem = message?.let { runCatching { JSONObject(it).optString("message") }.getOrNull() }
                if (problem?.endsWith("This device has been revoked") == true) throw DeviceRevoked()
            }
            if (!auth || status == 429) accountAuthError(status)?.let { error(it) }
            check(status == 200) { "Account service returned HTTP $status" }
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    fun saveSession(username: String, token: String, result: JSONObject) {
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
            .apply()
    }

    fun refreshProfile() {
        val token = prefs.getString("token", null) ?: return
        val result = rpc("AuthService/GetSession", expectedToken = token)
        if (prefs.getString("token", null) == token &&
            prefs.getString("username", null) == result.optString("username")) {
            prefs.edit()
                .putString("display-name", result.optString("displayName"))
                .putString("email", result.optString("email"))
                .apply()
        }
    }

    fun clearSession(expired: Boolean = false) {
        prefs
            .edit()
            .clear()
            .putBoolean("expired", expired)
            .apply()
    }
}

internal class DeviceRevoked : IllegalStateException("This device has been revoked")

internal class DeviceOwnedByAnotherAccount : IllegalStateException("This device is registered to another account")

private class AccountSessionEnded :
    IllegalStateException("Your session ended. Sign in again to check this device’s registration.")

internal fun requireAccountRelaySession(context: Context) {
    val service = AccountService(context)
    val token = service.prefs.getString("token", null) ?: throw RelayException("account-session: sign in again")
    try {
        service.rpc("AuthService/GetSession", expectedToken = token)
    } catch (_: AccountSessionEnded) {
        throw RelayException("account-session: sign in again")
    } catch (_: IOException) {
        throw RelayException("account-offline: could not reach Koel Cloud")
    }
}

internal fun selectedAccountRelay(context: Context): RelayDevice? {
    val settings = accountPreferences(context).all
    val host = settings["selected-host"] as? String ?: settings["approved-host"] as? String ?: return null
    if (settings["use-account-host"] == false || settings["token"] == null) return null
    if (settings["selected-host"] == null && settings["force"] != true) return null
    return RelayDevice(BuildConfig.KOEL_RELAY_URL, host, settings["selected-host-name"] as? String ?: "Koelony relay")
}

internal fun accountDirectLocators(context: Context, host: String): String? {
    val prefs = accountPreferences(context)
    if (prefs.getBoolean("force", false) || prefs.getString("account-locator-host", null) != host) return null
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

    @Synchronized
    fun refresh(service: AccountService, directoryPath: String): String {
        val path = service.prefs.getString("presence-path", null) ?: directoryPath
        publish(service, path, checkNotNull(service.prefs.getString("token", null)))
        return path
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
