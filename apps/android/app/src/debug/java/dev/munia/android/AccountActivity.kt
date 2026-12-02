package dev.munia.android

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.util.Base64
import android.widget.*
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONObject

internal class AccountActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("account-dev", MODE_PRIVATE) }
    private val api
        get() = prefs.getString("api", "http://10.0.2.2:8787")!!

    private val relay
        get() = prefs.getString("relay", "https://10.0.2.2:8443")!!

    private lateinit var page: LinearLayout
    private var advanced = false
    private var busy = false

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

    private fun rpc(
        method: String,
        body: JSONObject = JSONObject(),
        auth: Boolean = true,
    ): JSONObject {
        val conn = URI("$api/koel.cloud.v1.$method").toURL().openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            if (auth) {
                val (c, key) = cipher()
                c.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    GCMParameterSpec(128, decode(prefs.getString("iv", "")!!)),
                )
                conn.setRequestProperty(
                    "Authorization",
                    "Bearer " +
                        String(c.doFinal(decode(prefs.getString("token", "")!!)), Charsets.UTF_8),
                )
            }
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (auth && conn.responseCode == 401) {
                clearSession()
                error("Your session ended. Sign in again to check this phone’s registration.")
            }
            check(conn.responseCode == 200) { "Account service returned HTTP ${conn.responseCode}" }
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    private fun data(vararg pairs: Pair<String, String>) =
        JSONObject().apply { pairs.forEach { put(it.first, it.second) } }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        render()
    }

    private fun label(text: String) {
        page.addView(
            TextView(this).apply {
                this.text = text
                textSize = 18f
            }
        )
    }

    private fun field(hint: String, value: String = ""): EditText =
        EditText(this).also {
            it.hint = hint
            it.setText(value)
            page.addView(it)
        }

    private fun button(title: String, action: () -> Unit) {
        page.addView(
            Button(this).apply {
                text = title
                setOnClickListener { if (!busy) action() }
            }
        )
    }

    private fun task(title: String, work: () -> Unit) {
        busy = true
        page.addView(TextView(this).apply {
            text = title
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, 1)
        Thread {
                val result = runCatching(work)
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        busy = false
                        render()
                        result.exceptionOrNull()?.let { error ->
                            val message = if (error is java.io.IOException) {
                                val refreshed = prefs.getLong("devices-refreshed", 0L)
                                if (refreshed > 0) "Account service offline. Showing devices from ${java.util.Date(refreshed)}. Refresh to retry."
                                else "Account service unavailable. Check the API URL and retry."
                            } else error.message ?: "Account unavailable"
                            page.addView(TextView(this).apply { text = message }, 1)
                        }
                    }
                }
            }
            .start()
    }

    private fun render() {
        page =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 32, 32, 32)
            }
        setContentView(ScrollView(this).apply { addView(page) })
        label("Koelony account (dev)")
        if (!prefs.contains("token")) {
            val name = field("Username")
            val password =
                field("Password").apply {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
            button("Sign in to Koelony") {
                val username = name.text.toString()
                val pass = password.text.toString()
                task("Signing in…") {
                    val token =
                        rpc(
                                "AuthService/SignInWithPassword",
                                data("username" to username, "password" to pass),
                                false,
                            )
                            .getString("token")
                    val (c, key) = cipher()
                    c.init(Cipher.ENCRYPT_MODE, key)
                    prefs
                        .edit()
                        .putString("iv", encode(c.iv))
                        .putString("token", encode(c.doFinal(token.toByteArray())))
                        .putString("username", username)
                        .apply()
                    refresh()
                }
            }
        } else {
            label("Signed in as " + prefs.getString("username", ""))
            val devices = JSONObject(prefs.getString("devices", "{}")!!).optJSONArray("devices")
            val revoked = (0 until (devices?.length() ?: 0)).any { i ->
                val device = devices!!.getJSONObject(i)
                device.optBoolean("revoked") && device.optString("endpoint") == PhoneIdentity.accountId(this)
            }
            label(
                "This device · Android client · " +
                    if (revoked) "Revoked" else if (prefs.getBoolean("registered", false)) "Registered" else "Unregistered"
            )
            val name = field("Device name", prefs.getString("name", "Android phone")!!)
            if (revoked) {
                label("This phone’s account key was revoked. To reconnect, create a new account key, register it, and ask the Mac to approve it.")
                button("Create new account key") {
                    AlertDialog.Builder(this).setMessage("Create a new identity for account pairing? Your Wi-Fi and Tailscale pairings are kept.")
                        .setNegativeButton("Cancel", null).setPositiveButton("Create") { _, _ ->
                            PhoneIdentity.replaceAccountKey(this)
                            prefs.edit().remove("registered").remove("pending").remove("decision").remove("approved-host").remove("force").apply()
                            render()
                        }.show()
                }
            } else button("Register this phone") {
                val deviceName = name.text.toString()
                task("Registering…") {
                    val endpoint = PhoneIdentity.accountId(this)
                    val challenge =
                        rpc("DeviceService/Challenge", data("endpoint" to endpoint))
                            .getString("challenge")
                    val bytes = challenge.toByteArray()
                    val signature =
                        Ed25519Signer().run {
                            init(
                                true,
                                Ed25519PrivateKeyParameters(
                                    PhoneIdentity.accountSeed(this@AccountActivity),
                                    0,
                                ),
                            )
                            update(bytes, 0, bytes.size)
                            generateSignature()
                        }
                    rpc(
                        "DeviceService/Register",
                        data(
                            "endpoint" to endpoint,
                            "challenge" to challenge,
                            "signature" to encode(signature),
                            "name" to deviceName,
                            "role" to "client",
                            "platform" to "android",
                        ),
                    )
                    prefs
                        .edit()
                        .putBoolean("registered", true)
                        .putString("name", deviceName)
                        .apply()
                    rpc("DeviceService/Heartbeat", data("path" to "unknown"))
                    refresh()
                }
            }
            label("My devices")
            button("Refresh devices") { task("Refreshing…") { refresh() } }
            for (i in 0 until (devices?.length() ?: 0)) {
                val d = devices!!.getJSONObject(i)
                val endpoint = d.getString("endpoint")
                val seen = d.optLong("seen")
                val status =
                    when {
                        d.optBoolean("revoked") -> "Revoked"
                        seen == 0L -> "Last seen unknown"
                        System.currentTimeMillis() / 1000 - seen < 60 -> "Online"
                        else -> "Last seen " + java.util.Date(seen * 1000)
                    }
                label(d.getString("name") + " · " + status + " · " + d.optString("path", "unknown"))
                if (!d.optBoolean("revoked")) {
                    if (!revoked && prefs.getBoolean("registered",false) && intent.getBooleanExtra("pairing", false) && d.getString("role") == "host")
                        button("Request pairing") {
                            task("Requesting…") {
                                val id =
                                    rpc("PairingService/Request", data("host" to endpoint))
                                        .getString("id")
                                prefs.edit().putString("pending", id).remove("decision").apply()
                            }
                        }
                    button("Revoke") {
                        AlertDialog.Builder(this)
                            .setMessage("Revoke " + d.getString("name") + "?")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Revoke") { _, _ ->
                                task("Revoking…") {
                                    rpc("DeviceService/Revoke", data("endpoint" to endpoint))
                                    if (endpoint == PhoneIdentity.accountId(this@AccountActivity)) {
                                        clearSession()
                                        error("This phone was revoked. Sign in again to set up a new account key.")
                                    }
                                    refresh()
                                }
                            }
                            .show()
                    }
                }
            }
            if (prefs.contains("approved-host"))
                page.addView(
                    Switch(this).apply {
                        text = "Force relay"
                        isChecked = prefs.getBoolean("force", false)
                        setOnCheckedChangeListener { _, checked ->
                            prefs.edit().putBoolean("force", checked).apply()
                        }
                    }
                )
            prefs.getString("decision", null)?.let(::label)
            prefs.getString("pending", null)?.let { id ->
                label("Waiting for host approval")
                fun checkApproval() {
                    task("Checking…") {
                        val result =
                            rpc("PairingService/Get", data("id" to id)).getJSONObject("request")
                        val status = result.getString("status")
                        val edit = prefs.edit().putString("decision", status)
                        if (status != "pending") edit.remove("pending")
                        if (status == "approved")
                            edit.putString("approved-host", result.getString("host"))
                        edit.apply()
                    }
                }
                val screen = page
                page.postDelayed(
                    {
                        if (
                            !busy &&
                                page === screen &&
                                hasWindowFocus() &&
                                !isDestroyed &&
                                !isFinishing
                        )
                            checkApproval()
                    },
                    3000,
                )
                button("Check approval", ::checkApproval)
            }
            button("Sign out") {
                task("Signing out…") {
                    try {
                        rpc("AuthService/SignOut")
                    } finally {
                        clearSession()
                    }
                }
            }
        }
        button("Advanced") {
            advanced = !advanced
            render()
        }
        if (advanced) {
            button("Import relay CA certificate") {
                startActivityForResult(
                    android.content
                        .Intent(android.content.Intent.ACTION_OPEN_DOCUMENT)
                        .setType("*/*"),
                    41,
                )
            }
            val origin = field("API URL", api)
            val relayUrl = field("Relay URL", relay)
            button("Save URLs") {
                val url = origin.text.toString().trimEnd('/')
                val r = relayUrl.text.toString()
                val valid =
                    runCatching {
                            fun validOrigin(uri: URI) =
                                uri.host != null &&
                                    uri.rawUserInfo == null &&
                                    uri.rawQuery == null &&
                                    uri.rawFragment == null &&
                                    uri.path.orEmpty() in listOf("", "/")
                            val a = URI(url)
                            val b = URI(r)
                            validOrigin(a) &&
                                (a.scheme == "https" ||
                                    (a.scheme == "http" &&
                                        a.host in listOf("10.0.2.2", "127.0.0.1"))) &&
                                validOrigin(b) &&
                                b.scheme == "https"
                        }
                        .getOrDefault(false)
                if (valid) {
                    if (url != api) clearSession()
                    prefs.edit().putString("api", url).putString("relay", r).apply()
                    render()
                } else label("Enter valid service URLs")
            }
        }
    }

    @Deprecated("Activity result callback")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: android.content.Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (requestCode != 41 || resultCode != RESULT_OK) return
        task("Importing relay CA…") {
            val cert =
                contentResolver.openInputStream(uri)!!.use {
                    java.security.cert.CertificateFactory.getInstance("X.509")
                        .generateCertificate(it) as java.security.cert.X509Certificate
                }
            check(cert.basicConstraints >= 0) { "Select a CA certificate" }
            val file = android.util.AtomicFile(java.io.File(noBackupFilesDir, "relay-ca.der"))
            val out = file.startWrite()
            try {
                out.write(cert.encoded)
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        }
    }

    private fun refresh() {
        val devices = rpc("DeviceService/List")
        prefs.edit().putString("devices", devices.toString()).putLong("devices-refreshed", System.currentTimeMillis()).apply()
    }

    private fun clearSession() {
        val a = api
        val r = relay
        prefs.edit().clear().putString("api", a).putString("relay", r).apply()
    }
}
