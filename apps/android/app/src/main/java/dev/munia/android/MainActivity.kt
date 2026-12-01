package dev.munia.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

class MainActivity : Activity() {
    private enum class Screen { HOME, SETTINGS, ABOUT, SPEECH, LANGUAGES, GUIDES, DICTATE_GUIDE, TRANSLATE_GUIDE }
    private var screen = Screen.HOME
    private lateinit var setup: SpeechSetup
    private lateinit var capture: Capture
    private lateinit var preferences: VoicePreferences
    private var voicePanel: VoicePanel? = null
    private var backRegistered = false
    private var imeVisible = false
    private val parentScreen: Screen
        get() = when (screen) {
            Screen.SPEECH, Screen.LANGUAGES -> Screen.SETTINGS
            Screen.DICTATE_GUIDE, Screen.TRANSLATE_GUIDE -> Screen.GUIDES
            else -> Screen.HOME
        }
    private val onBack = OnBackInvokedCallback { display(parentScreen) }
    private lateinit var scenery: MuniaScene
    private lateinit var root: LinearLayout
    private lateinit var page: LinearLayout
    private lateinit var scroll: ScrollView
    private var keyboardState: TextView? = null
    private var enableKeyboard: Button? = null
    private var chooseKeyboard: Button? = null
    private var downloadButton: Button? = null
    private var downloadProgress: ProgressBar? = null
    private var downloadMessage: TextView? = null
    private var practiceControls: LinearLayout? = null
    private var practice: EditText? = null
    private var draft = ""
    private var relayError: TextView? = null
    private var relayStatus: TextView? = null
    private val downloadListener: () -> Unit = { refreshDownload() }
    private val inputMethod get() = getSystemService(InputMethodManager::class.java)
    private val keyboardObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refreshKeyboard()
    }

    override fun attachBaseContext(base: Context) = super.attachBaseContext(base.withVoiceAppearance())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        capture = Capture(this)
        setup = SpeechSetup(this)
        preferences = VoicePreferences(this)
        draft = savedInstanceState?.getString("draft").orEmpty()
        screen = Screen.entries.firstOrNull { it.name == savedInstanceState?.getString("screen") } ?: Screen.HOME
        root = column().apply { isFocusableInTouchMode = true }
        scenery = MuniaScene(this).apply { elapsed = savedInstanceState?.getLong("sceneryTime") ?: 0L }
        val stage = FrameLayout(this).apply {
            setBackgroundColor(brand.paper)
            addView(scenery, FrameLayout.LayoutParams(-1, -1))
            addView(root, FrameLayout.LayoutParams(-1, -1))
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                val showing = insets.isVisible(WindowInsets.Type.ime())
                if (showing != imeVisible) {
                    imeVisible = showing
                    practiceControls?.visibility = if (showing) View.GONE else View.VISIBLE
                    if (showing && practice?.hasFocus() == true) voicePanel?.discard()
                    if (!showing) voicePanel?.refreshTarget()
                }
                updateBackCallback()
                view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
                insets
            }
        }
        setContentView(stage)
        display(screen)
    }

    override fun onStart() {
        super.onStart()
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD), false, keyboardObserver,
        )
        ModelDownload.listen(downloadListener)
        refreshDownload()
    }

    override fun onResume() {
        super.onResume()
        scenery.foreground = true
        refreshKeyboard()
    }

    override fun onPause() {
        scenery.foreground = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::setup.isInitialized) refreshKeyboard()
    }

    override fun onStop() {
        super.onStop()
        voicePanel?.discard()
        contentResolver.unregisterContentObserver(keyboardObserver)
        ModelDownload.unlisten(downloadListener)
    }

    override fun onDestroy() {
        if (backRegistered) onBackInvokedDispatcher.unregisterOnBackInvokedCallback(onBack)
        capture.close()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong("sceneryTime", scenery.elapsed)
        outState.putString("draft", practice?.text?.toString() ?: draft)
        outState.putString("screen", screen.name)
        super.onSaveInstanceState(outState)
    }

    private fun display(next: Screen) {
        draft = practice?.text?.toString() ?: draft
        practice = null
        practiceControls = null
        keyboardState = null
        enableKeyboard = null
        chooseKeyboard = null
        voicePanel?.discard()
        voicePanel = null
        downloadButton = null
        downloadProgress = null
        downloadMessage = null
        relayError = null
        relayStatus = null
        inputMethod.hideSoftInputFromWindow(root.windowToken, 0)
        screen = next
        updateBackCallback()
        root.removeAllViews()
        root.addView(toolbar())
        scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        page = column().apply { setPadding(dp(22), dp(6), dp(22), dp(26)) }
        scroll.addView(page)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        when (next) {
            Screen.HOME -> home()
            Screen.SETTINGS -> settings()
            Screen.ABOUT -> about()
            Screen.SPEECH -> speech()
            Screen.LANGUAGES -> translationSettings()
            Screen.GUIDES -> guides()
            Screen.DICTATE_GUIDE -> guide(VoiceMode.DICTATE)
            Screen.TRANSLATE_GUIDE -> guide(VoiceMode.TRANSLATE)
        }
        root.requestFocus()
    }

    private fun updateBackCallback() {
        val needed = screen != Screen.HOME && !imeVisible
        if (needed == backRegistered) return
        if (needed) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, onBack)
        } else {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(onBack)
        }
        backRegistered = needed
    }

    private fun toolbar() = column().apply {
        setPadding(dp(20), dp(4), dp(20), dp(10))
        val parent = when (screen) {
            Screen.SPEECH, Screen.LANGUAGES -> "Settings"
            Screen.GUIDES -> "Home"
            Screen.DICTATE_GUIDE, Screen.TRANSLATE_GUIDE -> "Guides"
            else -> null
        }
        if (parent != null) {
            val back = control(parent, Color.TRANSPARENT, brand.slate) { display(parentScreen) }.apply {
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_back, 0, 0, 0)
                compoundDrawableTintList = ColorStateList.valueOf(brand.slate)
                compoundDrawablePadding = dp(6)
                setPaddingRelative(dp(6), 0, dp(14), 0)
                textSize = 15f
                contentDescription = "Back to $parent"
            }
            addView(back, LinearLayout.LayoutParams(-2, dp(48)))
            return@apply
        }
        addView(row().apply {
            val icon = ImageView(this@MainActivity).apply {
                setImageResource(R.mipmap.munia)
                inaccessibleDecoration()
            }
            addView(icon, LinearLayout.LayoutParams(dp(34), dp(34)))
            addView(displayLabel("Munia", 23f), LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(9)
            })
        })
        gap(9)
        addView(row().apply {
            background = rounded(brand.surface, 15)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            listOf(Screen.HOME to "Home", Screen.SETTINGS to "Settings", Screen.ABOUT to "About").forEach { (tab, title) ->
                weighted(button(title, if (tab == screen) Emphasis.SELECTED else Emphasis.SEGMENT) { display(tab) })
            }
        })
    }

    private fun home() {
        page.gap(18)
        heading("Try voice input", "Try recording a phrase. With a paired Mac selected in Speech setup, Dictate transcribes over Relay.")
        val tryCard = column().also(page::addView)
        addVoicePractice(tryCard)
        page.gap(24)
        val guides = card("Munia Keyboard")
        guides.addView(label("Set up the keyboard and practise in a text field.", 15f, brand.soft))
        guides.gap(10)
        guides.addView(button("Open keyboard guides", Emphasis.SECONDARY) { display(Screen.GUIDES) })
    }

    private fun keyboardSetup() {
        val keyboardCard = card("Set up your keyboard")
        keyboardState = label("", 14f, brand.soft).also(keyboardCard::addView)
        keyboardCard.gap(11)
        enableKeyboard = button("Enable Munia", Emphasis.SECONDARY) {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }.also(keyboardCard::addView)
        keyboardCard.gap(7)
        chooseKeyboard = button("Choose Munia Keyboard", Emphasis.SECONDARY) {
            inputMethod.showInputMethodPicker()
        }.also(keyboardCard::addView)
        refreshKeyboard()
    }

    private fun addVoicePractice(card: LinearLayout, mode: VoiceMode? = null) {
        val panel = VoicePanel(
            this, capture, mode,
            beforeStart = {
                inputMethod.hideSoftInputFromWindow(root.windowToken, 0)
                root.requestFocus()
            },
        ) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC) }
        voicePanel = panel
        card.addView(panel.view)
    }

    private fun guides() {
        heading("Guides", "Replay either guide to set up and try Munia Keyboard.")
        val dictate = card("Dictate")
        dictate.addView(label("Practise capturing speech for a text field.", 14f, brand.soft))
        dictate.gap(9)
        dictate.addView(button("Open Dictate guide", Emphasis.SECONDARY) { display(Screen.DICTATE_GUIDE) })
        page.gap(13)
        val translate = card("Translate")
        translate.addView(label("Choose a target language, then practise recording.", 14f, brand.soft))
        translate.gap(9)
        translate.addView(button("Open Translate guide", Emphasis.SECONDARY) { display(Screen.TRANSLATE_GUIDE) })
    }

    private fun guide(mode: VoiceMode) {
        heading("${mode.title} guide", if (mode == VoiceMode.DICTATE)
            "Practise dictation. With a paired Mac selected in Speech setup, the transcript appears here."
            else "Choose a target, then practise capturing speech. Translation is unavailable in this build.")
        val practiceCard = card("Try recording")
        practiceControls = practiceCard
        addVoicePractice(practiceCard, mode)
        page.gap(18)
        keyboardSetup()
        page.gap(12)
        val keyboardCard = card("Try Munia Keyboard")
        keyboardCard.addView(label("Tap the field, then tap ${mode.title} on the keyboard.", 14f, brand.soft))
        keyboardCard.gap(10)
        practice = entry("Practice field", false, draft).also(keyboardCard::addView)
    }

    private fun refreshKeyboard() {
        val expected = ComponentName(this, MuniaKeyboard::class.java)
        val enabled = inputMethod.enabledInputMethodList.any {
            ComponentName(it.packageName, it.serviceName) == expected
        }
        val selectedId = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val selected = selectedId?.let(ComponentName::unflattenFromString) == expected
        keyboardState?.text = when {
            selected -> "Munia Keyboard is selected."
            enabled -> "Munia is enabled. Choose it as your keyboard."
            else -> "Enable Munia in Android settings to use it in a text field."
        }
        keyboardState?.setTextColor(if (selected) brand.success else brand.soft)
        enableKeyboard?.visibility = if (enabled) View.GONE else View.VISIBLE
        chooseKeyboard?.visibility = if (enabled && !selected) View.VISIBLE else View.GONE
        chooseKeyboard?.isEnabled = enabled
        chooseKeyboard?.alpha = if (enabled) 1f else 0.50f
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code == MIC) {
            voicePanel?.permissionResult(canRecord())
        }
    }

    private fun settings() {
        heading("Settings", "Manage appearance, speech and translation.")
        val appearance = card("Appearance")
        appearance.addView(row().apply {
            background = rounded(brand.surface2, 14)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            Appearance.entries.forEach { option ->
                val selected = option == preferences.appearance
                weighted(button(option.title, if (selected) Emphasis.SELECTED else Emphasis.SEGMENT) {
                    if (!selected) {
                        preferences.appearance = option
                        recreate()
                    }
                })
            }
        })
        page.gap(13)
        val speech = card("Speech setup")
        speech.addView(label("Models and desktop Relay devices", 14f, brand.soft))
        speech.gap(9)
        speech.addView(button("Open speech setup", Emphasis.SECONDARY) { display(Screen.SPEECH) })
        page.gap(13)
        val translation = card("Translation")
        translation.addView(label("Default target · ${preferences.target.title}", 14f, brand.soft))
        translation.gap(9)
        translation.addView(button("Translation languages", Emphasis.SECONDARY) { display(Screen.LANGUAGES) })
        page.gap(13)
        keyboardSetup()
    }

    private fun translationSettings() {
        heading("Translation languages", "Choose your default target and bookmark languages for quick access.")
        val active = card("Default target")
        val currentTarget = label(preferences.target.title, 18f, brand.slate, strong = true)
        active.addView(currentTarget)
        active.gap(9)
        val list = card("Languages")
        val languages = preferences.orderedLanguages()
        active.addView(button("Choose default target", Emphasis.PRIMARY) {
            chooseTarget { currentTarget.text = preferences.target.title }
        })
        languages.forEach { language ->
            list.gap(7)
            list.addView(row().apply {
                addView(label(language.title, 15f), LinearLayout.LayoutParams(0, -2, 1f))
                lateinit var star: Button
                fun describeBookmark() {
                    val bookmarked = language.tag in preferences.favorites
                    star.text = if (bookmarked) "★" else "☆"
                    star.contentDescription = if (bookmarked) "Remove ${language.title} bookmark" else "Bookmark ${language.title}"
                }
                star = control("", Color.TRANSPARENT, brand.slate) {
                    preferences.toggleFavorite(language)
                    describeBookmark()
                }
                describeBookmark()
                addView(star, LinearLayout.LayoutParams(dp(48), -2))
            })
        }
    }

    private fun chooseTarget(onChosen: () -> Unit) {
        val languages = preferences.orderedLanguages()
        val choices = languages.map { lang ->
            if (lang.tag in preferences.favorites) "★  ${lang.title}" else lang.title
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Translate to")
            .setSingleChoiceItems(choices, languages.indexOf(preferences.target)) { dialog, position ->
                preferences.target = languages[position]
                dialog.dismiss()
                onChosen()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun about() {
        heading("About Munia", "Voice input for the places you write.")
        val product = card("Munia")
        product.addView(label("Android preview", 14f, brand.slate, strong = true))
        product.gap(7)
        product.addView(label("Dictate can transcribe on a paired Mac over Relay. On-device transcription and translation are still in development.", 14f, brand.soft))
        val error = label("", 14f, brand.redText).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        page.gap(13)
        val links = card("Links")
        listOf(
            "Munia product site" to "https://koelony.com/munia/",
            "Source on GitHub" to "https://github.com/koelony/munia",
            "Koelony" to "https://koelony.com/",
            "Models on Hugging Face" to "https://huggingface.co/koelony",
            "Koelony speech demo" to "https://demo.koelony.com/en/",
            "Koelony blog · Cantonese speech recognition" to
                "https://koelony.com/blog/building-hk-cantonese-asr-v1/",
        ).forEachIndexed { index, (title, url) ->
            if (index > 0) links.addView(View(this).apply { setBackgroundColor(brand.line) },
                LinearLayout.LayoutParams(-1, 1))
            links.addView(linkRow(title) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: ActivityNotFoundException) {
                    error.text = "No browser is available to open this link."
                    error.visibility = View.VISIBLE
                }
            })
        }
        links.addView(error)
    }

    /** A full-width row that opens an external page, with an ↗ affordance. */
    private fun linkRow(title: String, onClick: () -> Unit) = row().apply {
        minimumHeight = dp(52)
        isClickable = true
        isFocusable = true
        contentDescription = "$title, opens in browser"
        background = RippleDrawable(ColorStateList.valueOf((brand.slate and 0x00ffffff) or 0x22000000), null,
            rounded(Color.WHITE, 8))
        setOnClickListener { onClick() }
        addView(label(title, 15f, brand.slate), LinearLayout.LayoutParams(0, -2, 1f))
        addView(ImageView(this@MainActivity).apply {
            setImageResource(R.drawable.ic_open_external)
            setColorFilter(brand.slate)
            inaccessibleDecoration()
        }, LinearLayout.LayoutParams(dp(18), dp(18)))
    }

    /** A 64-digit Endpoint ID in monospace, so the wrapped lines align and digits are easy to compare. */
    private fun endpointId(id: String, color: Int, size: Float = 13f) = label(id, size, color).apply {
        typeface = Typeface.MONOSPACE
        setLineSpacing(0f, 1.2f)
        setTextIsSelectable(true)
        contentDescription = "Endpoint ID ${id.chunked(4).joinToString(" ")}"
    }

    private fun heading(title: String, subtitle: String) {
        page.addView(displayLabel(title, 30f).apply { isAccessibilityHeading = true })
        page.gap(6)
        page.addView(label(subtitle, 15f, brand.soft))
        page.gap(17)
    }

    private fun speech() {
        heading("Speech setup", "Choose where Munia should turn speech into text.")
        page.addView(row().apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = rounded(brand.surface, 15)
            SpeechBackend.entries.forEach { backend ->
                val selected = setup.backend == backend
                weighted(button(
                    if (backend == SpeechBackend.LOCAL) "Model download" else "Relay devices",
                    if (selected) Emphasis.SELECTED else Emphasis.SEGMENT,
                ) {
                    setup.backend = backend
                    display(Screen.SPEECH)
                }.apply { isSelected = selected })
            }
        })
        page.gap(14)
        if (setup.backend == SpeechBackend.LOCAL) showModel() else showRelay()
    }

    private fun showModel() {
        val panel = card(ModelDownload.MODEL_NAME)
        panel.addView(label("Multilingual · 190 MB", 14f, brand.soft))
        panel.gap(9)
        panel.addView(label("Munia verifies the file before storing it. Android transcription is still in development.", 15f))
        panel.gap(14)
        downloadButton = button("Download model", Emphasis.PRIMARY) { ModelDownload.start(this) }
            .also(panel::addView)
        downloadProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
            .also(panel::addView)
        downloadMessage = label("", 14f, brand.soft).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }.also(panel::addView)
        refreshDownload()
    }

    private fun refreshDownload() {
        val button = downloadButton ?: return
        val progress = ModelDownload.progress
        val stored = ModelDownload.stored(this)
        val error = ModelDownload.error
        button.text = when {
            stored -> "Model downloaded"
            progress != null -> "Downloading · $progress%"
            error != null -> "Retry download"
            else -> "Download model"
        }
        button.isEnabled = progress == null && !stored
        button.alpha = if (button.isEnabled) 1f else 0.7f
        downloadProgress?.apply {
            visibility = if (progress == null) View.GONE else View.VISIBLE
            this.progress = progress ?: 0
        }
        downloadMessage?.apply {
            text = when {
                stored -> "File verified and saved. Android transcription is unavailable."
                error != null -> error
                else -> ""
            }
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            setTextColor(if (error != null && !stored) brand.redText else brand.soft)
        }
    }

    private fun showRelay() {
        val identity = card("This phone")
        identity.addView(label("Approve this Endpoint ID on the Mac's Relay page. Importing a code never approves the phone by itself.", 14f, brand.soft))
        identity.gap(10)
        runCatching { PhoneIdentity.publicId(this) }.fold(
            { id ->
                identity.addView(endpointId(id, brand.ink, 15f))
                identity.gap(10)
                identity.addView(button("Copy Endpoint ID", Emphasis.SECONDARY) {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Munia Endpoint ID", id))
                })
            },
            { identity.addView(label(it.message ?: "Could not create the phone identity.", 14f, brand.redText)) },
        )
        if (!RelayNative.available) {
            identity.gap(8)
            identity.addView(label("Relay connections need a 64-bit ARM phone.", 14f, brand.redText))
        }
        page.gap(13)

        val panel = card("Mac")
        val saved = setup.relay
        if (saved != null) {
            panel.addView(label(saved.locator, 19f, strong = true))
            panel.gap(3)
            panel.addView(endpointId(saved.hostEndpointId, brand.soft))
            panel.gap(9)
            val status = label("", 14f, brand.soft, strong = true).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                setLineSpacing(0f, 1.15f)
            }
            panel.addView(status)
            relayStatus = status
            showCheck(status, saved, setup.relayCheck)
            panel.gap(10)
            lateinit var test: Button
            test = button("Test connection", Emphasis.PRIMARY) {
                test.isEnabled = false
                testRelay(saved, status) { test.isEnabled = true }
            }
            panel.addView(test)
            panel.gap(7)
            panel.addView(button("Remove this Mac", Emphasis.SECONDARY) {
                setup.relay = null
                display(Screen.SPEECH)
            })
            page.gap(13)
        } else {
            panel.addView(label("Scan the pairing code on the Mac's Relay page, or paste the copied details.", 14f, brand.soft))
            panel.gap(12)
        }
        val pairing = if (saved == null) panel else card("Pair another Mac")
        pairing.addView(button(if (saved == null) "Scan QR code" else "Scan a new code",
            if (saved == null) Emphasis.PRIMARY else Emphasis.SECONDARY, ::scanRelayQr))
        relayError = label("", 14f, brand.redText).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, dp(9), 0, 0)
        }.also(pairing::addView)
        pairing.gap(13)
        val data = entry("Pairing details from the Mac", true)
        pairing.addView(data)
        pairing.gap(9)
        pairing.addView(button("Import", Emphasis.SECONDARY) { saveRelay(data.text.toString()) })
    }

    private fun showCheck(status: TextView, device: RelayDevice, check: RelayCheck?) {
        val failure = check?.failure
        status.text = when {
            check == null -> "Saved · not tested yet"
            failure == null -> "Connected · this phone is approved (${if (check.path == "relay") "relay" else "direct LAN"})"
            else -> "${failure.title()}\n${failure.advice(device.locator)}"
        }
        status.setTextColor(when {
            check == null -> brand.soft
            failure == null -> brand.success
            else -> brand.redText
        })
    }

    private fun testRelay(device: RelayDevice, status: TextView, done: () -> Unit) {
        RelayClient.check(this, device) { event ->
            when (event) {
                RelayEvent.Connecting, RelayEvent.Sending -> {
                    status.text = getString(R.string.relay_connecting)
                    status.setTextColor(brand.ink)
                }
                is RelayEvent.Connected, is RelayEvent.Failed, is RelayEvent.Transcript -> {
                    val check = when (event) {
                        is RelayEvent.Failed -> RelayCheck(event.failure, "")
                        is RelayEvent.Connected -> RelayCheck(null, event.path)
                        else -> null
                    }
                    if (setup.relay == device) setup.relayCheck = check
                    if (status.isAttachedToWindow) showCheck(status, device, check)
                    done()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun scanRelayQr() {
        relayError?.visibility = View.GONE
        startActivityForResult(Intent(this, RelayQrActivity::class.java), RELAY_QR)
    }

    @Deprecated("Receives the native scanner Activity result.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RELAY_QR) return
        if (resultCode == RESULT_OK) {
            data?.getStringExtra(QR_TEXT)?.let(::saveRelay)
        } else {
            data?.getStringExtra(QR_ERROR)?.let(::showRelayError)
        }
    }

    private fun saveRelay(text: String) {
        val device = try {
            RelayDevice.parse(text)
        } catch (error: IllegalArgumentException) {
            showRelayError(error.message ?: "Invalid desktop pairing details.")
            return
        }
        setup.relay = device
        inputMethod.hideSoftInputFromWindow(root.windowToken, 0)
        display(Screen.SPEECH)
        // Importing only stores the pin; check admission straight away so the next step is clear.
        relayStatus?.let { testRelay(device, it) {} }
    }

    private fun showRelayError(message: String) {
        relayError?.apply {
            text = message
            visibility = View.VISIBLE
        }
    }

    private fun card(title: String) = column().apply {
        setPadding(dp(15), dp(14), dp(15), dp(14))
        background = rounded((brand.surface and 0x00ffffff) or (230 shl 24), 18, brand.line)
        addView(label(title, 19f, strong = true).apply { isAccessibilityHeading = true })
        gap(7)
        page.addView(this, LinearLayout.LayoutParams(-1, -2))
    }

    private fun entry(placeholder: String, multiline: Boolean, initial: String = "") = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_TEXT or
            if (multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            else InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        hint = placeholder
        contentDescription = placeholder
        textSize = 15f
        minLines = if (multiline) 2 else 1
        maxLines = if (multiline) 4 else 2
        minHeight = dp(MIN_TOUCH_DP)
        setPadding(dp(12), dp(9), dp(12), dp(9))
        setTextColor(brand.ink)
        setHintTextColor(brand.soft)
        background = rounded(brand.paper, 12, brand.line)
        setText(initial)
    }

    private companion object {
        const val MIC = 42
        const val RELAY_QR = 43
    }
}
