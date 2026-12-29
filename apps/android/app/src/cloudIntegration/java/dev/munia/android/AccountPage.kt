package dev.munia.android

import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.CustomCredential
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.runBlocking
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.TypefaceSpan
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.widget.*
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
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
    private var renaming = false
    private var busy = false
    private var offline = false
    private var notice = ""
    private var cloudUsage: Pair<String, JSONObject>? = null
    private val inputs = mutableMapOf<String, EditText>()
    private val drafts = mutableMapOf<String, String>()

    private fun data(vararg pairs: Pair<String, String>) =
        JSONObject().apply { pairs.forEach { put(it.first, it.second) } }

    fun attach(container: LinearLayout, scroll: ScrollView, pairing: Boolean) {
        body = container
        this.scroll = scroll
        this.pairing = pairing
        render()
        if (!pairing && prefs.contains("token") && !busy) {
            task("Refreshing…") { refresh() }
            refreshWordUsage()
        }
    }

    fun detach() {
        inputs["Password"]?.text?.clear()
        inputs.clear()
        drafts.clear()
        creating = false
        showInactive = false
        renaming = false
        scroll = null
        cloudUsage = null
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

    private fun deviceSection() = section(gap = 7).apply {
        setPaddingRelative(paddingStart, dp(4), paddingEnd, dp(4))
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

    private fun task(title: String, onSuccess: () -> Unit = {}, onFinished: ((String?) -> Unit)? = null, work: () -> Unit) {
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
                                "Koelony Cloud is offline. Devices last refreshed " +
                                    relative(prefs.getLong("devices-refreshed", 0)) +
                                    "."
                            offline -> "Koelony Cloud is unavailable. Try again."
                            error?.message?.startsWith("Your session ended.") == true -> ""
                            else -> error?.message.orEmpty()
                        }
                    if (error == null) onSuccess()
                    onFinished?.invoke(notice.takeIf { error != null }.let {
                        if (error != null && it.isNullOrBlank()) "Couldn’t sign in. Try again." else it
                    })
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
            titleSuffix = "Koelony Cloud",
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
                        "Use Koelony Cloud or connect your devices",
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
            if (BuildConfig.CLOUD_INTEGRATION) {
                body.addView(
                    control(getString(R.string.account_delete), Color.TRANSPARENT, brand.redText) {
                        if (!busy) confirmDeleteAccount()
                    }.apply {
                        isEnabled = !busy
                        setPaddingRelative(0, paddingTop, paddingEnd, paddingBottom)
                    },
                    LinearLayout.LayoutParams(-2, -2),
                )
            }
            if (BuildConfig.AGENT_TEST_LOGIN) {
                body.addView(control("Link Google account", Color.TRANSPARENT, brand.slate) { google(true) })
            }
            body.addView(
                control("Sign out", Color.TRANSPARENT, brand.ink) {
                    if (busy) return@control
                    (host.application as MuniaApp).dictionaryAccount.signedOut()
                    task("Signing out…", work = service.beginSignOut())
                }.apply { setPaddingRelative(0, paddingTop, paddingEnd, paddingBottom) },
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

    fun onboardingSignIn(done: (String?) -> Unit) = google(false, done)

    private fun google(link: Boolean, done: ((String?) -> Unit)? = null) = task("Waiting for Google…", onFinished = done) {
        val result = service.rpc("AuthService/SignInWithGoogle", googleProof(), auth = link)
        finishSignIn(result.getString("username"), result)
    }

    private fun googleProof(deletionSession: String? = null): JSONObject {
        check(service.api.startsWith("https://")) { "Google sign-in requires the Koelony Cloud API." }
        val nonce = service.rpc(
            "AuthService/BeginGoogleSignIn",
            JSONObject().put("forDeletion", deletionSession != null),
            auth = deletionSession != null,
            expectedToken = deletionSession,
        ).getString("nonce")
        val option = GetSignInWithGoogleOption.Builder(BuildConfig.GOOGLE_WEB_CLIENT_ID)
            .setNonce(nonce).build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        val credential = runBlocking {
            CredentialManager.create(host).getCredential(host, request).credential
        }
        check(credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) { "Unexpected Google credential." }
        val token = GoogleIdTokenCredential.createFrom(credential.data).idToken
        return data("nonce" to nonce, "idToken" to token)
    }

    private fun confirmDeleteAccount() {
        AlertDialog.Builder(host)
            .setTitle(R.string.account_delete)
            .setMessage(R.string.account_delete_confirmation)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.account_delete_verify) { _, _ -> deleteAccount() }
            .show()
    }

    private fun deleteAccount() {
        val session = prefs.getString("token", null) ?: return
        var pending = false
        task(getString(R.string.account_delete_waiting), onSuccess = {
            notice = getString(if (pending) R.string.account_delete_pending else R.string.account_delete_done)
        }) {
            val proof = googleProof(session).put("reauthenticate", true)
            service.rpc("AuthService/SignInWithGoogle", proof, expectedToken = session)
            val result = try {
                service.rpc(
                    "AuthService/DeleteAccount",
                    data("confirmation" to "DELETE", "reauthenticationNonce" to proof.getString("nonce")),
                    expectedToken = session,
                    timeoutMs = 30_000,
                )
            } catch (lost: java.io.IOException) {
                // The reply may be lost after the service accepted the request, which revokes every
                // session. Check now instead of waiting for the next 401: if this session is gone,
                // the request went through, and dictionary sync stops with the cleared token.
                runCatching { service.rpc("UsageService/GetCurrent", expectedToken = session) }
                if (prefs.getString("token", null) == session) throw lost
                if (prefs.getString("token", null) == null) service.clearSession()
                JSONObject().put("pending", true)
            }
            pending = result.optBoolean("pending")
            if (prefs.getString("token", null) == session) {
                (host.application as MuniaApp).dictionaryAccount.signedOut()
                service.clearSession()
            }
        }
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
        runCatching { service.refreshProfile() }
        host.runOnUiThread { if (scroll != null && !pairing) refreshWordUsage() }
    }

    private fun refreshWordUsage() {
        val token = prefs.getString("token", null) ?: return
        val target = scroll ?: return
        Thread {
            val value = runCatching { service.rpc("UsageService/GetCurrent", expectedToken = token) }.getOrNull()
            val plan = AccountPlan.read(prefs)
            if (plan == null || plan.needsRefresh(value?.optString("plan") ?: plan.name, Instant.now())) {
                if (prefs.getString("token", null) == token) runCatching { service.refreshProfile() }
            }
            host.runOnUiThread {
                if (host.isDestroyed || host.isFinishing || scroll !== target || pairing) return@runOnUiThread
                if (prefs.getString("token", null) != token) {
                    if (!prefs.contains("token")) render()
                    return@runOnUiThread
                }
                cloudUsage = value?.let { token to it }
                if (inputs.isEmpty()) render()
            }
        }.start()
    }

    private fun devices(): List<JSONObject> {
        val rows =
            JSONObject(prefs.getString("devices", "{}")!!).optJSONArray("devices")
                ?: return emptyList()
        return List(rows.length(), rows::getJSONObject)
    }

    private fun isMobile(device: JSONObject) =
        device.optString("platform").trim().lowercase() in setOf("android", "ios")

    private fun deviceIcon(device: JSONObject) =
        if (isMobile(device)) R.drawable.ic_device_mobile else R.drawable.ic_device_desktop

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

    private fun watchPreferences(view: View, matches: (String?) -> Boolean, update: () -> Unit) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (matches(key)) view.post { if (view.isAttachedToWindow) update() }
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                prefs.registerOnSharedPreferenceChangeListener(listener)
                update()
            }

            override fun onViewDetachedFromWindow(v: View) {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        })
    }

    private fun day(value: Instant, pattern: String = "yMMMd", zone: ZoneId = ZoneId.systemDefault()): String {
        val locale = resources.configuration.locales[0]
        return DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, pattern), locale)
            .format(value.atZone(zone))
    }

    private fun membership() {
        val usage = cloudUsage?.takeIf { it.first == prefs.getString("token", null) }?.second
        val profile = AccountPlan.read(prefs)
        val plan = usage?.optString("plan")?.takeIf(String::isNotBlank) ?: profile?.name
        if (plan != "free" && plan != "lite") return
        val since = profile?.joinedAt?.let { day(it, "yMMM", ZoneOffset.UTC) }
        body.gap(13)
        body.addView(
            MembershipCard(this, plan == "lite", accountLabel(prefs),
                since?.let { getString(R.string.membership_since, it) }.orEmpty()),
            LinearLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL },
        )
        if (plan == "lite") {
            val end = profile?.periodEnd?.takeIf { profile.lite && it.isAfter(Instant.now()) }
            val recent = usage?.let { weeklyUsageCaption(it) }
            if (recent == null && end == null) return
            section(gap = 16)
            if (recent != null) page.addView(label(recent, 16f, strong = true))
            if (end != null) {
                if (recent != null) page.gap(6)
                caption(getString(if (profile.ending) R.string.membership_ends else R.string.membership_renews, day(end)))
            }
            return
        }
        if (usage?.optString("plan") != "free") return
        val words = freeWords(usage) ?: return
        val (left, limit) = words
        val number = NumberFormat.getIntegerInstance(resources.configuration.locales[0])
        section(gap = 16)
        val count = number.format(left)
        page.addView(label("", 15f, brand.soft).apply {
            contentDescription = weeklyUsageCaption(usage)
            text = SpannableStringBuilder(count)
                .append(" ")
                .append(getString(R.string.membership_words_left, number.format(limit)))
                .apply {
                    setSpan(TypefaceSpan(resources.getFont(R.font.goround_bold)), 0, count.length, 0)
                    setSpan(RelativeSizeSpan(2f), 0, count.length, 0)
                    setSpan(ForegroundColorSpan(brand.ink), 0, count.length, 0)
                }
        })
        page.gap(8)
        if (limit > 0) page.addView(row().apply {
            background = rounded(brand.line, 3)
            addView(
                View(context).apply { background = rounded(brand.slate, 3) },
                LinearLayout.LayoutParams(0, -1, left.toFloat()),
            )
            addView(View(context), LinearLayout.LayoutParams(0, -1, (limit - left).toFloat()))
            inaccessibleDecoration()
        }, LinearLayout.LayoutParams(-1, dp(6)))
        val reset = runCatching { Instant.parse(usage.optString("resetsAt")) }.getOrNull()
        if (reset != null) {
            page.gap(9)
            caption(getString(R.string.membership_resets, day(reset, zone = ZoneId.of("Asia/Hong_Kong"))))
        }
    }

    private fun signedIn() {
        membership()
        val rows = devices()
        val id = PhoneIdentity.accountId(this)
        val own = rows.find { it.optString("endpoint") == id }
        val revoked = own?.optBoolean("revoked") == true
        body.gap(13)
        body.addView(deviceSectionHeading("This device"))
        if (own == null || revoked) section(gap = 7) else deviceSection()
        if (own != null) {
            val name = own.getString("name")
            val rename = if (revoked || renaming) null else control("Rename", Color.TRANSPARENT, brand.slate) {
                drafts.remove("Device name")
                renaming = true
                render()
            }.apply {
                contentDescription = "Rename $name"
                isEnabled = !offline && !busy
                if (!isEnabled) alpha = 0.5f
            }
            page.addView(deviceRow(name, detail(own, true), icon = deviceIcon(own), action = rename))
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
        if (own != null && !revoked && renaming) {
            val name = field("Device name", own.getString("name"))
            page.addView(row().apply {
                addView(control("Save", Color.TRANSPARENT, brand.slate) {
                    val value = name.text.toString().trim()
                    task("Renaming…", onSuccess = ::closeRename) {
                        service.rpc("DeviceService/Rename", data("endpoint" to id, "name" to value))
                        prefs.edit().putString("name", value).apply()
                        refresh()
                    }
                }.apply { isEnabled = !busy && !offline })
                addView(control("Cancel", Color.TRANSPARENT, brand.ink) {
                    closeRename()
                    render()
                }.apply { isEnabled = !busy })
            })
        }
        if (registrationConflict) {
            action("Use a new Koelony Cloud device key") {
                AlertDialog.Builder(host)
                    .setMessage("Create a new Koelony Cloud key? Local pairings are kept.")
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
        fun addDeviceList(devices: List<JSONObject>) {
            val list = deviceSection()
            devices.forEachIndexed { index, device ->
                if (index > 0) list.deviceRowDivider()
                val endpoint = device.getString("endpoint")
                val name = device.getString("name")
                val revoked = device.optBoolean("revoked")
                val action = if (revoked) "Remove" else "Revoke"
                val manage = control(action, Color.TRANSPARENT, brand.ink) {
                    AlertDialog.Builder(host)
                        .setMessage("$action $name?")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton(action) { _, _ ->
                            task(if (revoked) "Removing…" else "Revoking…") {
                                val token = checkNotNull(prefs.getString("token", null))
                                service.rpc("DeviceService/$action", data("endpoint" to endpoint), expectedToken = token)
                                service.clearRevokedRoute(token, endpoint, phoneRevoked = false)
                                refresh()
                            }
                        }.show()
                }.apply {
                    contentDescription = "$action $name"
                    isEnabled = !offline && !busy
                    if (!isEnabled) alpha = 0.5f
                }
                list.addView(deviceRow(name, detail(device), icon = deviceIcon(device), action = manage))
            }
        }
        if (active.isNotEmpty()) addDeviceList(active)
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
            if (showInactive) addDeviceList(hidden)
        }
    }

    private fun closeRename() {
        renaming = false
        inputs.remove("Device name")
        drafts.remove("Device name")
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

    fun onboardingSourceStep(onCloud: () -> Unit, onPair: () -> Unit) = OnboardingConnectionStep(
        getString(R.string.source_choice_step),
        getString(R.string.source_choice_title),
        getString(R.string.source_choice_onboarding_intro),
    ) { panel -> renderSourceChoice(panel, onboarding = true, onCloud, onPair) }

    fun pairingStep(content: (LinearLayout) -> Unit) = OnboardingConnectionStep(
        getString(R.string.source_choice_step),
        getString(R.string.source_choice_pair),
        getString(if (prefs.contains("token")) R.string.source_choice_pair_intro else R.string.source_choice_direct_intro),
        content,
    )

    fun renderSourceChoice(
        container: LinearLayout,
        onboarding: Boolean = false,
        onCloud: () -> Unit,
        onPair: () -> Unit,
    ) {
        val panel = column()
        container.addView(panel)
        var selection: InferenceSource? = null
        var connecting = false
        var loading = false
        var problem: String? = null
        var quotaRejected = false
        val token = prefs.getString("token", null)
        var sourceUsage = cloudUsage?.takeIf { it.first == token }?.second
        var draw: () -> Unit = {}
        fun applyChoice(source: InferenceSource) {
            if (source == InferenceSource.DEVICE) {
                onPair()
                return
            }
            if (token == null || prefs.getString("token", null) != token ||
                AccountPlan.read(prefs) == null || connecting) return
            connecting = true
            problem = null
            quotaRejected = false
            draw()
            Thread {
                val result = runCatching { checkHostedHost(this, token) }
                host.runOnUiThread {
                    if (!panel.isAttachedToWindow) return@runOnUiThread
                    connecting = false
                    problem = result.exceptionOrNull()?.let { error ->
                        val failure = RelayFailure.of(error).takeIf { it.isHostedFailure }
                            ?: RelayFailure.HOSTED_UNAVAILABLE
                        quotaRejected = failure == RelayFailure.HOSTED_QUOTA
                        if (quotaRejected) cloudQuotaMessage(this, (error as? RelayException)?.quotaResetAt)
                        else "${failure.title(this@AccountPage)}. ${failure.advice(this@AccountPage, hostedHost.locator)}"
                    }
                    if (result.isSuccess && service.selectHostedHost(token)) onCloud() else draw()
                }
            }.start()
        }
        draw = {
            panel.removeAllViews()
            val current = token != null && prefs.getString("token", null) == token
            val plan = AccountPlan.read(prefs).takeIf { current }
            val lite = plan?.lite == true
            val words = sourceUsage?.takeIf { current && it.optString("plan") == "free" }?.let(::freeWords)
            val now = System.currentTimeMillis()
            val online = devices().any { row ->
                isCloudHostCandidate(row.optString("role"), row.optBoolean("revoked")) &&
                    isOnlineSourceDevice(row.optLong("seen"), row.optBoolean("speechReady", true), now)
            }
            val selected = if (plan == null) InferenceSource.DEVICE else selection ?: when {
                !onboarding && selectedAccountHost(this)?.isHosted == true -> InferenceSource.CLOUD
                !onboarding && (selectedAccountRelay(this) != null || SpeechSetup(this).relay != null) -> InferenceSource.DEVICE
                else -> initialInferenceSource(online)
            }
            if (onboarding && plan != null) {
                val since = plan.joinedAt?.let { day(it, "yMMM", ZoneOffset.UTC) }
                panel.addView(MembershipCard(this, lite, accountLabel(prefs),
                    since?.let { getString(R.string.source_choice_since, it) }.orEmpty()),
                    LinearLayout.LayoutParams(dp(244), -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
                plan.periodEnd?.let {
                    val date = getString(if (plan.ending) R.string.source_choice_ends else R.string.source_choice_renews, day(it))
                    panel.gap(9)
                    panel.addView(label(date, 13f, strong = true).apply { gravity = Gravity.CENTER })
                }
                panel.gap(16)
            } else if (!onboarding) {
                panel.addView(displayLabel(getString(R.string.source_choice_source_title), 22f).apply {
                    isAccessibilityHeading = true
                })
                panel.gap(5)
                if (plan != null) panel.addView(label(getString(R.string.source_choice_current,
                    if (lite) "Lite" else "Free"), 14f, brand.soft, strong = true))
                panel.gap(9)
            }
            val why = when {
                lite -> getString(R.string.source_choice_cloud_detail)
                plan != null -> freeCloudAllowance(words)
                loading -> getString(R.string.source_choice_checking_plan)
                else -> getString(R.string.source_choice_plan_unavailable)
            }
            val cloud = SourceChoiceCard(this, R.string.source_choice_cloud, why, plan != null && !connecting)
            val pair = SourceChoiceCard(this, R.string.source_choice_pair,
                getString(R.string.source_choice_devices_detail), !connecting)
            fun select(source: InferenceSource) {
                selection = source
                cloud.showSelection(source == InferenceSource.CLOUD)
                pair.showSelection(source == InferenceSource.DEVICE)
            }
            if (plan != null && !connecting) cloud.setOnClickListener { select(InferenceSource.CLOUD) }
            if (!connecting) pair.setOnClickListener { select(InferenceSource.DEVICE) }
            cloud.showSelection(selected == InferenceSource.CLOUD)
            pair.showSelection(selected == InferenceSource.DEVICE)
            panel.addView(cloud, LinearLayout.LayoutParams(-1, -2))
            panel.gap(8)
            panel.addView(pair, LinearLayout.LayoutParams(-1, -2))
            panel.gap(16)
            panel.addView(button(getString(if (connecting) R.string.source_choice_checking_connection
                else R.string.source_choice_continue), Emphasis.PRIMARY) { applyChoice(selection ?: selected) }
                .apply { isEnabled = !connecting })
            val quota = sourceUsage?.takeIf {
                !lite && words?.left == 0L && it.optString("creditBalance", "0").toULongOrNull() == 0uL
            }?.let {
                val reset = runCatching { Instant.parse(it.getString("resetsAt")) }.getOrNull()
                if (reset?.isAfter(Instant.now()) != false) cloudQuotaMessage(this, reset) else null
            }
            (problem ?: quota)?.let {
                panel.gap(7)
                panel.addView(label(it, 14f, if (it == quota || quotaRejected) brand.soft else brand.redText).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                })
                if (canOpenPlan && (it == quota || quotaRejected)) {
                    panel.gap(4)
                    panel.addView(button(getString(R.string.hosted_quota_upgrade_action), Emphasis.SECONDARY) { openPlan(this) })
                }
            }
        }
        if (token != null) {
            val plan = AccountPlan.read(prefs)
            val profileStale = plan == null || plan.periodEnd?.isAfter(Instant.now()) == false
            val directoryStale = System.currentTimeMillis() - prefs.getLong("devices-refreshed", 0) >= 60_000
            if (profileStale || directoryStale || plan?.lite != true) {
                loading = true
                Thread {
                    if (profileStale) runCatching { service.refreshProfile() }
                    val usage = if (prefs.getString("token", null) == token && AccountPlan.read(prefs)?.lite != true)
                        runCatching { service.rpc("UsageService/GetCurrent", expectedToken = token) }.getOrNull() else null
                    if (directoryStale && prefs.getString("token", null) == token) runCatching { refresh() }
                    host.runOnUiThread {
                        loading = false
                        if (usage != null && prefs.getString("token", null) == token) sourceUsage = usage
                        if (panel.isAttachedToWindow) draw()
                    }
                }.start()
            }
        }
        draw()
    }

    fun renderAccountDevices(
        container: LinearLayout,
        onHostReadinessChanged: (Boolean) -> Unit,
        onSelected: () -> Unit,
    ) {
        if (!prefs.contains("token") || prefs.getBoolean("expired", false)) return
        container.addView(brandCard(getString(R.string.source_choice_devices)).apply {
            renderHostPicker(this, onHostReadinessChanged = onHostReadinessChanged, onSelected = onSelected)
            if (!prefs.getBoolean("registered", false)) {
                addView(label(getString(R.string.cloud_no_host_available), 14f, brand.soft))
            }
        })
        container.gap(12)
    }

    fun pairingNavigation(ready: Boolean, onboarding: Boolean, onBack: () -> Unit, onContinue: () -> Unit) =
        column().apply {
            gap(12)
            if (onboarding) addView(button(getString(if (ready) R.string.source_choice_continue
                else R.string.source_choice_skip), Emphasis.SECONDARY, onContinue))
            addView(button(getString(R.string.source_choice_back), Emphasis.SEGMENT, onBack))
        }

    fun renderDirectPairing(
        container: LinearLayout,
        onScan: () -> Unit,
        manualPairing: (LinearLayout) -> Unit,
    ) {
        container.addView(brandCard(getString(R.string.source_choice_direct)).apply {
            addView(label(getString(R.string.source_choice_direct_detail), 14f, brand.soft))
            gap(10)
            addView(button(getString(R.string.source_choice_scan), Emphasis.PRIMARY, onScan))
            gap(6)
            val fields = column().apply { visibility = View.GONE }
            addView(button(getString(R.string.source_choice_same_network), Emphasis.SECONDARY) {
                if (fields.childCount == 0) manualPairing(fields)
                fields.visibility = if (fields.visibility == View.GONE) View.VISIBLE else View.GONE
            })
            addView(fields)
        }, LinearLayout.LayoutParams(-1, -2))
    }

    fun renderHostPicker(
        container: LinearLayout,
        onServiceAvailabilityChanged: (Boolean) -> Unit = {},
        onHostReadinessChanged: (Boolean) -> Unit = {},
        onSelected: () -> Unit,
    ) {
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        val panel = object : LinearLayout(this) {
            var visibilityChanged: (() -> Unit)? = null
            override fun onWindowVisibilityChanged(visibility: Int) {
                super.onWindowVisibilityChanged(visibility)
                visibilityChanged?.invoke()
            }
        }.apply { orientation = LinearLayout.VERTICAL }
        container.addView(panel)
        val hosts = column()
        panel.addView(hosts)
        val status = label(getString(R.string.cloud_checking_hosts), 14f, brand.soft)
        panel.addView(status)
        val error = label("", 14f, brand.redText).apply {
            visibility = View.GONE
            setPaddingRelative(0, dp(7), 0, 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        panel.addView(error)
        var connectingEndpoint: String? = null
        var problem: String? = null
        var failedEndpoint: String? = null
        var latestRows = emptyList<JSONObject>()
        var directoryAvailable: Boolean? = null

        fun showRows(rows: List<JSONObject>) {
            latestRows = rows
            hosts.removeAllViews()
            val selected = selectedAccountHost(this)
            val signedIn = prefs.contains("token")
            val candidates = if (prefs.getBoolean("registered", false)) rows.filter {
                isCloudHostCandidate(it.optString("role"), it.optBoolean("revoked"))
            } else emptyList()
            val admittedEndpoint = prefs.getString("admitted-host", null)
            val selectedIsReady = connectingEndpoint == null && candidates.any {
                val endpoint = it.optString("endpoint")
                endpoint == selected?.hostEndpointId && endpoint == admittedEndpoint && endpoint != failedEndpoint
            }
            onHostReadinessChanged(selectedIsReady)
            directoryAvailable?.let(onServiceAvailabilityChanged)
            val registered = prefs.getBoolean("registered", false)
            status.setText(if (directoryAvailable == null) R.string.source_choice_loading else R.string.source_choice_no_devices)
            status.visibility = if (signedIn && registered && candidates.isEmpty() && directoryAvailable != false)
                View.VISIBLE else View.GONE
            error.text = problem.orEmpty()
            error.visibility = if (problem == null) View.GONE else View.VISIBLE
            fun select(endpoint: String, name: String) {
                connectingEndpoint = endpoint
                failedEndpoint = null
                problem = null
                showRows(latestRows)
                worker.execute {
                    val result = runCatching {
                        val token = checkNotNull(prefs.getString("token", null))
                        service.rpc("PairingService/SelectHost", data("host" to endpoint), expectedToken = token)
                        service.selectHost(token, endpoint, name)
                    }
                    panel.post {
                        if (!panel.isAttachedToWindow) return@post
                        val device = selectedAccountRelay(this)
                        if (result.isFailure || device == null || device.hostEndpointId != endpoint) {
                            connectingEndpoint = null
                            when {
                                prefs.getBoolean("expired", false) -> problem = "Sign in again"
                                result.exceptionOrNull() is java.io.IOException -> problem = "Koelony Cloud is offline"
                                result.exceptionOrNull() is AccountRateLimited -> problem = "Koelony Cloud is busy"
                                else -> failedEndpoint = endpoint
                            }
                            showRows(latestRows)
                            return@post
                        }
                        // Remote selection is stored now, but the new row is in use only
                        // after Relay admits the connection.
                        showRows(latestRows)
                        RelayClient.check(this, device, retry = false) { event ->
                            if (event !is RelayEvent.Connected && event !is RelayEvent.Failed &&
                                event != RelayEvent.CheckCancelled) return@check
                            connectingEndpoint = null
                            if (!panel.isAttachedToWindow || selectedAccountRelay(this) != device) return@check
                            when (event) {
                                is RelayEvent.Connected -> {
                                    service.rememberAdmission(device)
                                    showRows(latestRows)
                                    onSelected()
                                }
                                is RelayEvent.Failed -> {
                                    val failure = event.failure
                                    if (failure in setOf(RelayFailure.ACCOUNT_SESSION, RelayFailure.ACCOUNT_OFFLINE, RelayFailure.ACCOUNT_BUSY)) {
                                        problem = failure.title(this@AccountPage)
                                    } else {
                                        failedEndpoint = endpoint
                                    }
                                    showRows(latestRows)
                                }
                                RelayEvent.CheckCancelled -> {
                                    showRows(latestRows)
                                }
                                else -> Unit
                            }
                        }
                    }
                }
            }
            candidates.forEachIndexed { index, device ->
                if (index > 0) hosts.deviceRowDivider()
                val endpoint = device.getString("endpoint")
                val name = device.getString("name")
                val chosen = endpoint != failedEndpoint && endpoint == selected?.hostEndpointId &&
                    endpoint == prefs.getString("admitted-host", null)
                val choose: (() -> Unit)? = if (chosen || connectingEndpoint != null) null else {
                    { select(endpoint, name) }
                }
                hosts.addView(deviceRow(
                    name, getString(if (isOnlineSourceDevice(device.optLong("seen"),
                        device.optBoolean("speechReady", true), System.currentTimeMillis()))
                        R.string.source_choice_online else R.string.source_choice_offline),
                    inUse = chosen,
                    connecting = connectingEndpoint == endpoint,
                    connectionFailed = failedEndpoint == endpoint,
                    onClick = choose,
                ))
            }
        }

        var wasVisible = false
        fun openList() {
            val visible = panel.isAttachedToWindow && panel.isShown && panel.windowVisibility == View.VISIBLE
            if (!visible) {
                wasVisible = false
                return
            }
            if (wasVisible || worker.isShutdown || !prefs.contains("token")) return
            showRows(latestRows)
            if (!prefs.getBoolean("registered", false)) return
            wasVisible = true
            worker.execute {
                val result = runCatching { refresh(); devices() }
                panel.post {
                    if (!panel.isAttachedToWindow || panel.windowVisibility != View.VISIBLE) return@post
                    result.onSuccess { rows ->
                        directoryAvailable = true
                        showRows(rows)
                        selectedAccountRelay(this)?.let { selected ->
                            RelayClient.checkBackground(this, selected) { event ->
                                if (!panel.isAttachedToWindow || selectedAccountRelay(this) != selected ||
                                    connectingEndpoint != null || event == RelayEvent.CheckCancelled) return@checkBackground
                                when (event) {
                                    is RelayEvent.Connected -> {
                                        service.rememberAdmission(selected)
                                        failedEndpoint = null
                                    }
                                    is RelayEvent.Failed -> failedEndpoint = selected.hostEndpointId
                                    else -> return@checkBackground
                                }
                                showRows(latestRows)
                            }
                        }
                    }.onFailure {
                        directoryAvailable = false
                        problem = when {
                            prefs.getBoolean("expired", false) -> "Sign in again"
                            it is AccountRateLimited -> "Koelony Cloud is busy"
                            else -> "Koelony Cloud is offline"
                        }
                        showRows(emptyList())
                    }
                }
            }
        }
        watchPreferences(panel, { it == null || it == "token" || it == "registered" }) {
            showRows(latestRows)
            openList()
        }
        panel.visibilityChanged = ::openList
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { panel.post(::openList) }
            override fun onViewDetachedFromWindow(v: View) {
                wasVisible = false
                worker.shutdown()
            }
        })
        if (panel.isAttachedToWindow) panel.post(::openList)
    }

    private fun refresh() {
        val token = prefs.getString("token", null) ?: return
        val selected = prefs.getString("selected-host", null)
        val devices = service.rpc("DeviceService/List", expectedToken = token)
        if (prefs.getString("token", null) != token) return
        val rows = devices.optJSONArray("devices")
        val endpoint = PhoneIdentity.accountId(this)
        val own =
            (0 until (rows?.length() ?: 0))
                .map { rows!!.getJSONObject(it) }
                .find { it.optString("endpoint") == endpoint }
        val phoneRevoked = own?.optBoolean("revoked") == true
        val hostUnavailable = selected != null && selected != HOSTED_HOST_ID && (0 until (rows?.length() ?: 0)).none {
            val row = rows!!.getJSONObject(it)
            row.optString("endpoint") == selected && !row.optBoolean("revoked")
        }
        if (phoneRevoked || hostUnavailable) service.clearRevokedRoute(token, selected, phoneRevoked)
        prefs
            .edit()
            .putString("devices", devices.toString())
            .putLong("devices-refreshed", System.currentTimeMillis())
            .apply()
    }
}


internal fun isCloudHostCandidate(role: String, revoked: Boolean): Boolean = role == "host" && !revoked

internal data class FreeWords(val left: Long, val limit: Long)

/** Connect omits zero values and encodes uint64 fields as decimal strings. */
internal fun freeWords(usage: JSONObject): FreeWords? {
    val used = usage.optString("weekUsed", "0").toULongOrNull() ?: return null
    val limit = usage.optString("limit").toUIntOrNull()?.toULong() ?: return null
    return FreeWords((limit - minOf(limit, used)).toLong(), limit.toLong())
}

internal fun Context.weeklyUsageCaption(usage: JSONObject): String? {
    val format = NumberFormat.getIntegerInstance(resources.configuration.locales[0])
    return when (usage.optString("plan")) {
        "" -> null
        "free" -> {
            val words = freeWords(usage) ?: return null
            getString(R.string.account_words_left, format.format(words.left))
        }
        "lite" -> {
            // weekUsed only measures the weekly allowance. A missing recentWords is not a zero.
            val recent = usage.optString("recentWords").toULongOrNull() ?: return null
            getString(R.string.membership_recent_words, format.format(recent.toString().toBigInteger()))
        }
        else -> {
            val used = usage.optString("weekUsed", "0").toULongOrNull() ?: return null
            getString(R.string.account_words_used, format.format(used.toString().toBigInteger()))
        }
    }
}
