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
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.text.format.DateUtils
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.widget.*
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
    private var registrationConflict = false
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
                    registrationConflict = error is DeviceOwnedByAnotherAccount
                    notice =
                        when {
                            offline && prefs.contains("devices-refreshed") ->
                                "Account service offline. Devices last refreshed " +
                                    relative(prefs.getLong("devices-refreshed", 0)) +
                                    "."
                            offline -> "Account service unavailable. Try again."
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
            if (signedIn) "Signed in as " + accountLabel(prefs, includeEmail = true) else null,
            titleSuffix = "Koel Cloud",
        )
        val message =
            notice.ifEmpty {
                if (expired) "Your session ended. Sign in again to check this device’s registration."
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
            if (pairing) renderHostPicker(body, onSelected = ::render) else signedIn()
            drafts.remove("Password")
        } else {
            body.addView(column().apply {
                gravity = Gravity.CENTER
                addView(brandCard(art = CardArt.SPRIG).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    addView(label(
                        "Connect your devices from anywhere",
                        16f,
                        brand.soft,
                    ).apply {
                        gravity = Gravity.CENTER
                        setLineSpacing(dp(3).toFloat(), 1f)
                    }, LinearLayout.LayoutParams(-1, -2))
                    gap(16)
                    addView(googleButton(), LinearLayout.LayoutParams(-2, -2))
                }, LinearLayout.LayoutParams(-1, -2))
            }, LinearLayout.LayoutParams(-1, -2, 1f))
            if (BuildConfig.AGENT_TEST_LOGIN) testLoginForm()
        }
        if (signedIn && !pairing) {
            body.gap(13)
            body.addView(control("Link Google account", Color.TRANSPARENT, brand.slate) { google(true) })
            body.addView(
                control("Sign out", Color.TRANSPARENT, brand.ink) {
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

    private fun testLoginForm() {
        section("Test login (agents)")
        val username = field("Username").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val password = field("Password")

        val submit = if (creating) "Create test account" else "Sign in with password"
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
                if (creating) "Back to test sign-in" else "Create a test account",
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
        finishSignIn(result.getString("username"), result)
    }

    private fun signIn(username: String, password: String) {
        val result = service.rpc(
            "AuthService/SignInWithPassword",
            data("username" to username, "password" to password),
            auth = false,
        )
        finishSignIn(username, result)
    }

    private fun finishSignIn(username: String, result: JSONObject) {
        service.saveSession(username, result.getString("token"), result)
        refresh()
        val endpoint = PhoneIdentity.accountId(this)
        val name = devices().find { it.optString("endpoint") == endpoint }?.optString("name")
            ?.takeIf { it.isNotBlank() }
            ?: prefs.getString("name", null)?.takeIf { it.isNotBlank() }
            ?: pairingDeviceName(
                android.provider.Settings.Global.getString(contentResolver, "device_name"),
                android.os.Build.MODEL,
            )
        try {
            register(name)
        } catch (_: DeviceRevoked) {
            // This is a fresh, successful account sign-in. The revoked key remains revoked.
            PhoneIdentity.replaceAccountKey(this)
            prefs.edit().remove("selected-host").remove("approved-host").remove("pending").apply()
            register(name)
        }
        refresh()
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
                when (device.optString("platform").trim().lowercase()) {
                    "android", "ios" -> "Mobile"
                    "macos", "windows", "linux" -> "Desktop"
                    else -> "Device"
                },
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

    private fun signedIn() {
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
            caption("Create a new account key to register this device again.")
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
                            .remove("selected-host")
                            .remove("selected-host-name")
                            .remove("force")
                            .remove("presence-path")
                            .apply()
                        render()
                    }
                    .show()
            }
        } else if (own == null) {
            caption("This device is unregistered")
            val name = field("Device name", prefs.getString("name", "This device")!!)
            action("Register this device", primary = true, enabled = !offline) {
                val value = name.text.toString().trim()
                task("Registering…") {
                    register(value)
                    refresh()
                }
            }
        } else if (!prefs.getBoolean("registered", false)) {
            action("Verify this device", primary = true, enabled = !offline) {
                task("Verifying…") {
                    register(own.getString("name"))
                    refresh()
                }
            }
        }
        if (own != null && !revoked) {
            val rename = field("Device name", own.getString("name"))
            action("Rename", enabled = !offline) {
                val value = rename.text.toString().trim()
                task("Renaming…") {
                    service.rpc("DeviceService/Rename", data("endpoint" to id, "name" to value))
                    prefs.edit().putString("name", value).apply()
                    refresh()
                }
            }
        }
        if (registrationConflict) {
            action("Use a new Koel Cloud device key") {
                AlertDialog.Builder(host)
                    .setMessage("Create a new Koel Cloud key? Local pairings are kept.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Create") { _, _ ->
                        PhoneIdentity.replaceAccountKey(this)
                        prefs.edit().remove("registered").remove("selected-host").remove("approved-host").apply()
                        registrationConflict = false
                        notice = ""
                        render()
                    }.show()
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
                    val revokedDevice = d.optBoolean("revoked")
                    val action = if (revokedDevice) "Remove" else "Revoke"
                    addView(control(action, Color.TRANSPARENT, brand.ink) {
                        AlertDialog.Builder(host)
                            .setMessage("$action " + d.getString("name") + "?")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton(action) { _, _ ->
                                task(if (revokedDevice) "Removing…" else "Revoking…") {
                                    service.rpc("DeviceService/$action", data("endpoint" to endpoint))
                                    refresh()
                                }
                            }.show()
                    }.apply {
                        isEnabled = !offline && !busy
                        if (!isEnabled) alpha = 0.5f
                    })
                }
            )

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

    fun renderHostPicker(
        container: LinearLayout,
        onAvailabilityChanged: (serviceOnline: Boolean, hostAvailable: Boolean) -> Unit = { _, _ -> },
        onSelected: () -> Unit,
    ) {
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        val panel = brandCard("Choose a host")
        container.addView(panel)
        val status = label("Checking hosts…", 14f, brand.soft)
        panel.addView(status)
        val hosts = column()
        panel.addView(hosts)
        var selecting = false

        fun showRows(rows: List<JSONObject>) {
            hosts.removeAllViews()
            val selected = prefs.getString("selected-host", null) ?: prefs.getString("approved-host", null)
            val candidates = rows.filter { it.optString("role") == "host" && !it.optBoolean("revoked") }
            val selectedName = prefs.getString("selected-host-name", null)
            val now = System.currentTimeMillis() / 1000
            onAvailabilityChanged(true, candidates.any {
                it.optString("endpoint") == selected && now - it.optLong("seen") < 60 && it.optBoolean("speechReady")
            })
            status.text = when {
                selectedName != null && candidates.none { it.optString("endpoint") == selected } ->
                    "$selectedName · Offline"
                candidates.isEmpty() -> "No hosts available"
                else -> ""
            }
            candidates.forEach { device ->
                val endpoint = device.getString("endpoint")
                val online = now - device.optLong("seen") < 60
                val ready = online && device.optBoolean("speechReady")
                val detail = when {
                    !online -> "Offline"
                    !ready -> "Speech host unavailable"
                    endpoint == selected && prefs.getBoolean("use-account-host", true) -> "Selected · Ready for speech"
                    else -> "Online · Ready for speech"
                }
                hosts.addView(button(device.getString("name") + " · " + detail, Emphasis.SECONDARY) {
                    if (selecting) return@button
                    selecting = true
                    status.text = "Selecting host…"
                    worker.execute {
                        val result = runCatching {
                            val token = checkNotNull(prefs.getString("token", null))
                            service.rpc("PairingService/SelectHost", data("host" to endpoint), expectedToken = token)
                            if (prefs.getString("token", null) == token) prefs.edit()
                                .putString("selected-host", endpoint)
                                .putString("selected-host-name", device.getString("name"))
                                .putBoolean("use-account-host", true)
                                .apply()
                        }
                        panel.post {
                            if (panel.isAttachedToWindow) {
                                selecting = false
                                if (result.isSuccess) onSelected()
                                else status.text = "Could not choose this host. Try again."
                            }
                        }
                    }
                }.apply { isEnabled = ready && (endpoint != selected || !prefs.getBoolean("use-account-host", true)) })
            }
        }

        val observer = object : Runnable {
            override fun run() {
                if (!panel.isAttachedToWindow) return
                worker.execute {
                    val result = runCatching { refresh(); devices() }
                    panel.post {
                        if (panel.isAttachedToWindow) {
                            result.onSuccess(::showRows).onFailure {
                                status.text = "Offline"
                                hosts.removeAllViews()
                                onAvailabilityChanged(false, false)
                            }
                            panel.postDelayed(this, 5_000)
                        }
                    }
                }
            }
        }
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { panel.post(observer) }
            override fun onViewDetachedFromWindow(v: View) {
                panel.removeCallbacks(observer)
                worker.shutdown()
            }
        })
        if (panel.isAttachedToWindow) panel.post(observer)
    }

    private fun refresh() {
        service.refreshProfile()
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
