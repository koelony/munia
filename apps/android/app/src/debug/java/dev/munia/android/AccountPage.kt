package dev.munia.android

import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.CustomCredential
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.runBlocking
import android.app.Activity
import android.app.AlertDialog
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.text.format.DateUtils
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.*
import java.net.URI
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONObject

internal class AccountPage(private val host: Activity) : ContextWrapper(host) {
    private val service = AccountService(host)
    private val prefs
        get() = service.prefs

    private lateinit var page: LinearLayout
    private lateinit var body: LinearLayout
    private var scroll: ScrollView? = null
    private var pairing = false
    private var advanced = false
    private var creating = false
    private var showInactive = false
    private var busy = false
    private var offline = false
    private var notice = ""
    private val inputs = mutableMapOf<String, EditText>()
    private val drafts = mutableMapOf<String, String>()

    private fun data(vararg pairs: Pair<String, String>) =
        JSONObject().apply { pairs.forEach { put(it.first, it.second) } }

    fun attach(container: LinearLayout, scroll: ScrollView, pairing: Boolean) {
        body = container
        this.scroll = scroll
        this.pairing = pairing
        render()
        if (prefs.contains("token") && !busy) task("Refreshing…") { refresh() }
    }

    fun detach() {
        inputs["Password"]?.text?.clear()
        inputs.clear()
        drafts.clear()
        creating = false
        advanced = false
        showInactive = false
        scroll = null
        if (!busy) notice = ""
    }

    private fun relative(millis: Long) =
        if (System.currentTimeMillis() - millis < DateUtils.MINUTE_IN_MILLIS) "just now"
        else
            DateUtils.getRelativeTimeSpanString(
                    millis,
                    System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS,
                    DateUtils.FORMAT_ABBREV_RELATIVE,
                )
                .toString()

    private fun section(title: String? = null, gap: Int = 13): LinearLayout {
        body.gap(gap)
        page = brandCard(title).also(body::addView)
        return page
    }

    private fun caption(copy: String) = page.addView(label(copy, 14f, brand.soft))

    private fun field(title: String, initial: String = ""): EditText {
        val value = drafts[title] ?: initial
        page.gap(7)
        return brandEntry(title, initial = value).apply {
            isSingleLine = true
            if (title == "Password") {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            }
            page.addView(this)
            inputs[title] = this
        }
    }

    private fun action(
        title: String,
        primary: Boolean = false,
        enabled: Boolean = true,
        onClick: () -> Unit,
    ) {
        page.gap(7)
        val control =
            if (primary) button(title, Emphasis.PRIMARY, onClick)
            else control(title, Color.TRANSPARENT, brand.slate, onClick = onClick)
        control.isEnabled = enabled && !busy
        if (!control.isEnabled) control.alpha = 0.5f
        page.addView(control, LinearLayout.LayoutParams(if (primary) -1 else -2, -2))
    }

    private fun task(title: String, work: () -> Unit) {
        if (busy) return
        busy = true
        notice = title
        render()
        Thread {
                val error = runCatching(work).exceptionOrNull()
                host.runOnUiThread {
                    if (host.isDestroyed || host.isFinishing) return@runOnUiThread
                    busy = false
                    offline = error is java.io.IOException
                    notice =
                        when {
                            offline && prefs.contains("devices-refreshed") ->
                                "Account service offline. Devices last refreshed " +
                                    relative(prefs.getLong("devices-refreshed", 0)) +
                                    "."
                            offline -> "Account service unavailable. Check the API URL and retry."
                            error?.message?.startsWith("Your session ended.") == true -> ""
                            else -> error?.message.orEmpty()
                        }
                    render()
                }
            }
            .start()
    }

    private fun render() {
        val viewport = scroll ?: return
        inputs.forEach { (title, field) -> drafts[title] = field.text.toString() }
        inputs.clear()
        val offset = viewport.scrollY
        body.removeAllViews()
        val signedIn = prefs.contains("token")
        val expired = prefs.getBoolean("expired", false)
        body.brandPageHeading(
            "Account",
            if (signedIn) "Signed in as " + prefs.getString("username", "")
            else "Connect your phone and Mac from anywhere with Koel Cloud.",
        )
        val message =
            notice.ifEmpty {
                if (expired) "Your session ended. Sign in again to check this phone’s registration."
                else ""
            }
        if (message.isNotEmpty()) {
            section()
            page.addView(
                label(message, 14f, if (message == "Saved") brand.success else if (busy) brand.soft else brand.warning, true).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }
            )
        }
        if (signedIn) {
            signedIn(pairing)
            drafts.remove("Password")
        } else {
            authForm(expired)
        }
        if (signedIn) {
            body.gap(13)
            body.addView(control("Link Google account", Color.TRANSPARENT, brand.slate) { google(true) })
            body.addView(
                control("Sign out", Color.TRANSPARENT, brand.redText) {
                    task("Signing out…") {
                        try {
                            service.rpc("AuthService/SignOut")
                        } finally {
                            service.clearSession()
                        }
                    }
                },
                LinearLayout.LayoutParams(-2, -2),
            )
        }
        body.gap(13)
        body.addView(View(this).apply { setBackgroundColor(brand.line) }, LinearLayout.LayoutParams(-1, dp(1)))
        body.addView(
            control(if (advanced) "Advanced  ▴" else "Advanced  ▾", Color.TRANSPARENT, brand.soft) {
                advanced = !advanced
                render()
            }.apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, 0)
                stateDescription = if (advanced) "Expanded" else "Collapsed"
            }
        )
        if (advanced) {
            section(gap = 0)
            advancedFields()
        }
        viewport.post { viewport.scrollTo(0, offset) }
    }

    /** Google's pre-approved light Android button from its Sign in with Google brand assets. */
    private fun googleButton() = ImageButton(this).apply {
        contentDescription = "Sign in with Google"
        setImageResource(R.drawable.google_sign_in_light)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        minimumHeight = dp(MIN_TOUCH_DP)
        setPadding(0, 0, 0, 0)
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x1A000000),
            null,
            rounded(Color.WHITE, 6),
        )
        isEnabled = !busy
        if (busy) alpha = 0.5f
        setOnClickListener { google(false) }
    }

    private fun authDivider() = row().apply {
        fun rule() = View(this@AccountPage).apply { setBackgroundColor(brand.line) }
        addView(rule(), LinearLayout.LayoutParams(0, dp(1), 1f))
        addView(label("or", 13f, brand.soft).apply { setPadding(dp(12), 0, dp(12), 0) })
        addView(rule(), LinearLayout.LayoutParams(0, dp(1), 1f))
    }

    private fun authForm(expired: Boolean) {
        section(if (creating) "Create account" else "Sign in", gap = 0)
        page.addView(googleButton(), LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        page.gap(9)
        page.addView(authDivider())
        page.gap(4)
        val username = field("Username").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val password = field("Password")

        val submit = when {
            creating -> "Create account"
            expired -> "Sign in again"
            else -> "Sign in to Koelony"
        }
        action(submit, primary = true) {
            val user = username.text.toString()
            val secret = password.text.toString()
            val register = creating
            if (register) {
                val error = validateAccountRegistration(user, secret)
                if (error != null) {
                    notice = error
                    render()
                    return@action
                }
            }
            task(if (!register) "Signing in…" else "Creating account…") {
                if (register) {
                    service.rpc(
                        "AuthService/Register",
                        data("username" to user, "password" to secret),
                        auth = false,
                    )
                    host.runOnUiThread { creating = false }
                }
                signIn(if (!register) user.trim() else user, secret)
            }
        }
        page.gap(7)
        page.addView(
            control(
                if (creating) "Have an account? Sign in" else "No account? Create one",
                Color.TRANSPARENT,
                brand.slate,
            ) {
                creating = !creating
                inputs.remove("Password")
                drafts.remove("Password")
                notice = ""
                render()
            }.apply { isEnabled = !busy }
        )
    }

    private fun google(link: Boolean) = task("Waiting for Google…") {
        check(service.api == "https://api-dev.koelony.com") { "Google sign-in requires the Koel Cloud API." }
        val nonce = service.rpc("AuthService/BeginGoogleSignIn", auth = false).getString("nonce")
        val option = GetSignInWithGoogleOption.Builder("387296637240-ntfkl0c6bep5ddqilkltihushg5dfb28.apps.googleusercontent.com")
            .setNonce(nonce).build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        val credential = runBlocking {
            CredentialManager.create(host).getCredential(host, request).credential
        }
        check(credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) { "Unexpected Google credential." }
        val token = GoogleIdTokenCredential.createFrom(credential.data).idToken
        val result = service.rpc("AuthService/SignInWithGoogle", data("nonce" to nonce, "idToken" to token), auth = link)
        finishSignIn(result.getString("username"), result.getString("token"))
    }

    private fun signIn(username: String, password: String) {
        val token =
            service
                .rpc(
                    "AuthService/SignInWithPassword",
                    data("username" to username, "password" to password),
                    auth = false,
                )
                .getString("token")
        finishSignIn(username, token)
    }

    private fun finishSignIn(username: String, token: String) {
        service.saveSession(username, token)
        refresh()
        devices()
            .find {
                it.optString("endpoint") == PhoneIdentity.accountId(this) &&
                    !it.optBoolean("revoked")
            }
            ?.let { register(it.getString("name")) }
    }

    private fun devices(): List<JSONObject> {
        val rows =
            JSONObject(prefs.getString("devices", "{}")!!).optJSONArray("devices")
                ?: return emptyList()
        return List(rows.length(), rows::getJSONObject)
    }

    private fun detail(device: JSONObject, own: Boolean = false): String {
        val seen = device.optLong("seen") * 1000
        return listOfNotNull(
                if (device.optString("role") == "host") "Mac" else "Phone",
                if (own && !device.optBoolean("revoked")) "Registered" else null,
                when {
                    device.optBoolean("revoked") -> "Revoked"
                    seen == 0L -> null
                    !offline && System.currentTimeMillis() - seen < 60_000 -> "Online"
                    else -> "Last seen " + relative(seen)
                },
                when (device.optString("path")) {
                    "relay" -> "Koelony relay"
                    "tailscale" -> "Tailscale"
                    "lan" -> "Same Wi-Fi"
                    else -> null
                },
            )
            .joinToString(" · ")
    }

    private fun deviceSectionHeading(title: String) =
        label(title, 19f, strong = true).apply { isAccessibilityHeading = true }

    private fun signedIn(pairing: Boolean) {
        val rows = devices()
        val id = PhoneIdentity.accountId(this)
        val own = rows.find { it.optString("endpoint") == id }
        val revoked = own?.optBoolean("revoked") == true
        body.gap(13)
        body.addView(deviceSectionHeading("This device"))
        section(gap = 7)
        if (own != null) {
            page.addView(label(own.getString("name"), 17f, strong = true))
            page.gap(4)
            caption(detail(own, true))
        }
        if (revoked) {
            page.gap(7)
            caption("Create a new account key, register it, and ask your Mac to approve it.")
            action("Create new account key", primary = true, enabled = !offline) {
                AlertDialog.Builder(host)
                    .setMessage(
                        "Create a new identity for account pairing? Your Wi-Fi and Tailscale pairings are kept."
                    )
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Create") { _, _ ->
                        PhoneIdentity.replaceAccountKey(this)
                        prefs
                            .edit()
                            .remove("registered")
                            .remove("pending")
                            .remove("decision")
                            .remove("approved-host")
                            .remove("force")
                            .remove("presence-path")
                            .apply()
                        render()
                    }
                    .show()
            }
        } else if (own == null) {
            caption("Phone · Unregistered")
            val name = field("Device name", prefs.getString("name", "Android phone")!!)
            action("Register this phone", primary = true, enabled = !offline) {
                val value = name.text.toString().trim()
                task("Registering…") {
                    register(value)
                    refresh()
                }
            }
        } else if (!prefs.getBoolean("registered", false)) {
            action("Verify this phone", primary = true, enabled = !offline) {
                task("Verifying…") {
                    register(own.getString("name"))
                    refresh()
                }
            }
        }
        body.gap(13)
        body.addView(
            row().apply {
                weighted(deviceSectionHeading("Other devices"))
                addView(
                    control("Refresh", Color.TRANSPARENT, brand.slate) {
                            task("Refreshing…") { refresh() }
                        }
                        .apply { contentDescription = "Refresh devices" }
                )
            }
        )
        val (hidden, active) =
            rows
                .filterNot { it.optString("endpoint") == id }
                .partition {
                    it.optBoolean("revoked") ||
                        System.currentTimeMillis() / 1000 - it.optLong("seen") >= 30 * 86_400
                }
        if (active.isEmpty()) body.addView(label("No other active devices", 14f, brand.soft))
        fun deviceRow(d: JSONObject) {
            val endpoint = d.getString("endpoint")
            section(gap = 7)
            page.addView(
                row().apply {
                    weighted(
                        column().apply {
                            addView(label(d.getString("name"), 17f, strong = true))
                            gap(4)
                            addView(label(detail(d), 14f, brand.soft))
                        }
                    )
                    if (!d.optBoolean("revoked"))
                        addView(
                            control("Revoke", Color.TRANSPARENT, brand.redText) {
                                    AlertDialog.Builder(host)
                                        .setMessage("Revoke " + d.getString("name") + "?")
                                        .setNegativeButton("Cancel", null)
                                        .setPositiveButton("Revoke") { _, _ ->
                                            task("Revoking…") {
                                                service.rpc(
                                                    "DeviceService/Revoke",
                                                    data("endpoint" to endpoint),
                                                )
                                                refresh()
                                            }
                                        }
                                        .show()
                                }
                                .apply {
                                    isEnabled = !offline && !busy
                                    if (!isEnabled) alpha = 0.5f
                                }
                        )
                }
            )
            if (
                pairing &&
                    !revoked &&
                    prefs.getBoolean("registered", false) &&
                    d.getString("role") == "host" &&
                    !d.optBoolean("revoked")
            ) {
                action("Request pairing", enabled = !offline) {
                    task("Requesting…") {
                        val request =
                            service
                                .rpc("PairingService/Request", data("host" to endpoint))
                                .getString("id")
                        prefs.edit().putString("pending", request).remove("decision").apply()
                    }
                }
            }
        }
        active.forEach { deviceRow(it) }
        if (hidden.isNotEmpty()) {
            body.addView(
                control(
                        "Inactive or revoked (" +
                            hidden.size +
                            ") " +
                            if (showInactive) "▴" else "▾",
                        Color.TRANSPARENT,
                        brand.slate,
                    ) {
                        showInactive = !showInactive
                        render()
                    }
                    .apply {
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        setPadding(0, 0, 0, 0)
                        stateDescription = if (showInactive) "Expanded" else "Collapsed"
                    }
            )
            if (showInactive) hidden.forEach { deviceRow(it) }
        }
        if (
            !revoked &&
                (prefs.contains("pending") ||
                    prefs.contains("approved-host") ||
                    prefs.contains("decision"))
        ) {
            section("Pairing")
            pairingStatus()
        }
    }

    private fun register(deviceName: String) {
        require(deviceName.isNotBlank()) { "Enter a device name." }
        val endpoint = PhoneIdentity.accountId(this)
        val challenge =
            service
                .rpc("DeviceService/Challenge", data("endpoint" to endpoint))
                .getString("challenge")
        val bytes = challenge.toByteArray()
        val signature =
            Ed25519Signer().run {
                init(
                    true,
                    Ed25519PrivateKeyParameters(PhoneIdentity.accountSeed(this@AccountPage), 0),
                )
                update(bytes, 0, bytes.size)
                generateSignature()
            }
        service.rpc(
            "DeviceService/Register",
            data(
                "endpoint" to endpoint,
                "challenge" to challenge,
                "signature" to Base64.encodeToString(signature, Base64.NO_WRAP),
                "name" to deviceName,
                "role" to "client",
                "platform" to "android",
            ),
        )
        prefs.edit().putBoolean("registered", true).putString("name", deviceName).apply()
    }

    private fun pairingStatus() {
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
        prefs
            .getString("decision", null)
            ?.takeIf { it != "pending" }
            ?.let { caption(it.replaceFirstChar(Char::uppercase)) }
        prefs.getString("pending", null)?.let { id ->
            caption("Waiting for host approval")
            fun checkApproval() {
                task("Checking…") {
                    val result =
                        service.rpc("PairingService/Get", data("id" to id)).getJSONObject("request")
                    val status = result.getString("status")
                    val edit = prefs.edit().putString("decision", status)
                    if (status != "pending") edit.remove("pending")
                    if (status == "approved")
                        edit.putString("approved-host", result.getString("host"))
                    edit.apply()
                }
            }
            val screen = scroll
            page.postDelayed(
                {
                    if (
                        !busy &&
                            scroll === screen &&
                            page.isAttachedToWindow &&
                            host.hasWindowFocus() &&
                            !host.isDestroyed &&
                            !host.isFinishing
                    )
                        checkApproval()
                },
                3000,
            )
            action("Check approval", onClick = ::checkApproval)
        }
    }

    private fun advancedFields() {
        action("Import relay CA certificate") {
            host.startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"),
                MainActivity.IMPORT_RELAY_CA,
            )
        }
        val origin = field("API URL", service.api)
        val relayUrl = field("Relay URL", service.relay)
        fun saveUrls() {
            if (busy) return
            val url = origin.text.toString().trim().trimEnd('/')
            val r = relayUrl.text.toString().trim()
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
                val setup = SpeechSetup(this)
                val previous = setup.relay
                if (url != service.api) service.clearSession()
                prefs.edit().putString("api", url).putString("relay", r).apply()
                if (setup.relay != previous) setup.relayCheck = null
                host.window.insetsController?.hide(WindowInsets.Type.ime())
                notice = "Saved"
                Toast.makeText(this, notice, Toast.LENGTH_SHORT).show()
                render()
            } else {
                notice = "Enter valid service URLs"
                render()
            }
        }
        origin.imeOptions = EditorInfo.IME_ACTION_NEXT
        relayUrl.imeOptions = EditorInfo.IME_ACTION_DONE
        relayUrl.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false
            else {
                saveUrls()
                true
            }
        }
        action("Save URLs", onClick = ::saveUrls)
    }

    fun importRelayCa(resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (resultCode != Activity.RESULT_OK) return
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
        val devices = service.rpc("DeviceService/List")
        val rows = devices.optJSONArray("devices")
        val endpoint = PhoneIdentity.accountId(this)
        val own =
            (0 until (rows?.length() ?: 0))
                .map { rows!!.getJSONObject(it) }
                .find { it.optString("endpoint") == endpoint }
        if (own != null && !own.optBoolean("revoked") && prefs.getBoolean("registered", false)) {
            val path = own.optString("path").ifEmpty { "unknown" }
            val sent = AccountPresence.refresh(service, path)
            own.put("path", sent).put("seen", System.currentTimeMillis() / 1000)
        }
        prefs
            .edit()
            .putString("devices", devices.toString())
            .putLong("devices-refreshed", System.currentTimeMillis())
            .apply()
    }
}
