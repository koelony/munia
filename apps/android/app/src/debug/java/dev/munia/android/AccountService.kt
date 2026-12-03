package dev.munia.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal class AccountService(context: Context) {
    val prefs = context.getSharedPreferences("account-dev", Context.MODE_PRIVATE)
    val api
        get() = accountApi(prefs.getString("api", null))

    val relay
        get() = accountRelayUrl(prefs.getString("relay", null))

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
        // Read the origin and encrypted credential from a single preference snapshot.
        val saved = prefs.all
        val session = saved["token"] as? String
        check(expectedToken == null || session == expectedToken) { "Account changed" }
        val iv = saved["iv"] as? String
        val origin = accountApi(saved["api"] as? String)
        val conn =
            URI("$origin/koel.cloud.v1.$method").toURL().openConnection() as HttpURLConnection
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
                error("Your session ended. Sign in again to check this phone’s registration.")
            }
            val status = conn.responseCode
            if (!auth || status == 429) accountAuthError(status)?.let { error(it) }
            check(status == 200) { "Account service returned HTTP $status" }
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    fun saveSession(username: String, token: String) {
        val (c, key) = cipher()
        c.init(Cipher.ENCRYPT_MODE, key)
        prefs
            .edit()
            .remove("expired")
            .putString("iv", encode(c.iv))
            .putString("token", encode(c.doFinal(token.toByteArray())))
            .putString("username", username)
            .apply()
    }

    fun clearSession(expired: Boolean = false) {
        val origin = api
        val relayUrl = relay
        prefs
            .edit()
            .clear()
            .putString("api", origin)
            .putString("relay", relayUrl)
            .putBoolean("expired", expired)
            .apply()
    }
}

internal fun selectedAccountRelay(context: Context): RelayDevice? {
    val settings = context.getSharedPreferences("account-dev", Context.MODE_PRIVATE).all
    val host = settings["approved-host"] as? String ?: return null
    if (settings["force"] != true || settings["token"] == null) return null
    return RelayDevice(accountRelayUrl(settings["relay"] as? String), host, "Koelony relay")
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
