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
import android.animation.ValueAnimator
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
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
    internal enum class Screen(val tabTitle: String? = null, val tabIcon: Int = 0, val filledTabIcon: Int = 0) {
        HOME("Home", R.drawable.ic_nav_home, R.drawable.ic_nav_home_filled),
        ACCOUNT("Account", R.drawable.ic_nav_account, R.drawable.ic_nav_account_filled),
        SETTINGS("Settings", R.drawable.ic_nav_settings, R.drawable.ic_nav_settings_filled),
        ABOUT("About", R.drawable.ic_nav_about, R.drawable.ic_nav_about_filled),
        SPEECH, LANGUAGES, KEYBOARD_GUIDE, PAIR, ACCOUNT_PAIRING,
    }
    private var screen = Screen.HOME
    private val navigation by lazy { getSharedPreferences("main-navigation", MODE_PRIVATE) }
    private val accountPrefs by lazy { getSharedPreferences("account-dev", MODE_PRIVATE) }
    private val accountPage by lazy { AccountPage(this) }
    private var bottomNavigation: BottomNavigation? = null
    private val accountListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "expired" || key == null) updateAccountAttention()
    }
    private lateinit var setup: SpeechSetup
    private lateinit var capture: Capture
    private lateinit var preferences: VoicePreferences
    private var voicePanel: VoicePanel? = null
    private var backRegistered = false
    private var imeVisible = false
    private var bottomInset = 0
    private var keyboardInset = 0
    private val parentScreen: Screen
        get() = when (screen) {
            Screen.SPEECH, Screen.LANGUAGES -> Screen.SETTINGS
            Screen.PAIR, Screen.ACCOUNT_PAIRING -> Screen.SPEECH
            else -> Screen.HOME
        }
    /** The request-to-connect attempt on the PAIR screen; its token lives only here, in memory. */
    private class PairingSession(
        val payload: RelayPairingPayload,
        val transport: PairingTransport,
        val preview: Boolean,
        val code: String,
        val deviceName: String,
    ) {
        val flow = PairingFlow(payload)
        var cancel: (() -> Unit)? = null
        var waitingSince = 0L
    }
    private var pairing: PairingSession? = null
    private val pairingTick = Handler(Looper.getMainLooper())
    private var advancedOpen = false
    /** The Speech setup tab on screen. Relay first, because on-device transcription isn't available yet. */
    private var speechTab = SpeechBackend.RELAY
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
    private var practice: EditText? = null
    private var updateGuide: ((Boolean, Boolean) -> Unit)? = null
    private val guideTimer = Handler(Looper.getMainLooper())
    private var guideArt: View? = null
    /** Text reached the practice field while Munia Keyboard was the input method. */
    private var practiceArrived = false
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
        screen = restoreScreen(
            savedInstanceState?.getString("screen") ?: navigation.getString("tab", null),
            accountAvailable = BuildConfig.DEBUG,
        )
        // A pairing token never survives the process, so a restored pairing screen starts over.
        if (screen == Screen.PAIR) screen = Screen.SPEECH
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
                    bottomNavigation?.visibility = if (showing) View.GONE else View.VISIBLE
                    // Make room for the steps and the field while a keyboard is up.
                    guideArt?.visibility = if (showing) View.GONE else View.VISIBLE
                    if (!showing) voicePanel?.refreshTarget()
                    refreshKeyboard()
                    // The guide's steps fold up above the keyboard; keep the practice field in view.
                    if (showing && practice?.hasFocus() == true) scroll.post { scroll.smoothScrollTo(0, page.height) }
                }
                updateBackCallback()
                view.setPadding(bars.left, bars.top, bars.right, 0)
                bottomInset = bars.bottom
                keyboardInset = keyboard.bottom
                applyBottomInsets()
                insets
            }
        }
        setContentView(stage)
        display(screen)
        if (savedInstanceState == null) {
            handleOpenExtra(intent)
            handlePreviewLink(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD), false, keyboardObserver,
        )
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_INPUT_METHODS), false, keyboardObserver,
        )
        if (BuildConfig.DEBUG) accountPrefs.registerOnSharedPreferenceChangeListener(accountListener)
        updateAccountAttention()
        ModelDownload.listen(downloadListener)
        refreshDownload()
    }

    override fun onResume() {
        super.onResume()
        if (BuildConfig.DEBUG && screen == Screen.SPEECH) {
            display(screen)
        } else if (screen == Screen.SPEECH || screen == Screen.PAIR) {
            if (renderedTailnet != TailnetState.detect(this)) display(screen)
        }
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
        if (BuildConfig.DEBUG) accountPrefs.unregisterOnSharedPreferenceChangeListener(accountListener)
    }

    override fun onDestroy() {
        guideTimer.removeCallbacksAndMessages(null)
        if (backRegistered) onBackInvokedDispatcher.unregisterOnBackInvokedCallback(onBack)
        endPairing()
        if (screen == Screen.ACCOUNT || screen == Screen.ACCOUNT_PAIRING) accountPage.detach()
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
        if (screen == Screen.ACCOUNT || screen == Screen.ACCOUNT_PAIRING) accountPage.detach()
        draft = practice?.text?.toString() ?: draft
        practice = null
        updateGuide = null
        guideTimer.removeCallbacksAndMessages(null)
        guideArt = null
        practiceArrived = false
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
        pairingTick.removeCallbacksAndMessages(null)
        if (screen == Screen.PAIR && next != Screen.PAIR) endPairing()
        inputMethod.hideSoftInputFromWindow(root.windowToken, 0)
        screen = next
        if (next.tabTitle != null) navigation.edit().putString("tab", next.name).apply()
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
            Screen.ACCOUNT, Screen.ACCOUNT_PAIRING -> accountPage.attach(page, scroll, next == Screen.ACCOUNT_PAIRING)
            Screen.SPEECH -> speech()
            Screen.LANGUAGES -> translationSettings()
            Screen.KEYBOARD_GUIDE -> keyboardGuide()
            Screen.PAIR -> pairingScreen()
        }
        bottomNavigation = if (next.tabTitle != null) {
            BottomNavigation(this, topLevelTabs(BuildConfig.DEBUG), next) { tab ->
                if (tab != screen) display(tab)
            }.also {
                it.visibility = if (imeVisible) View.GONE else View.VISIBLE
                root.addView(it, LinearLayout.LayoutParams(-1, -2))
            }
        } else null
        applyBottomInsets()
        updateAccountAttention()
        root.requestFocus()
    }

    private fun applyBottomInsets() {
        val bar = bottomNavigation
        bar?.setPadding(0, 0, 0, bottomInset)
        root.setPadding(0, 0, 0, if (bar == null || imeVisible) maxOf(bottomInset, keyboardInset) else 0)
    }

    private fun updateAccountAttention() {
        if (BuildConfig.DEBUG) bottomNavigation?.showAccountAttention(accountPrefs.getBoolean("expired", false))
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
            Screen.PAIR -> "Speech setup"
            Screen.ACCOUNT_PAIRING -> "Relay devices"
            Screen.KEYBOARD_GUIDE -> "Home"
            else -> null
        }
        if (parent != null) {
            val back = brandBack(parent) { display(parentScreen) }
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
        guides.addView(button("Open keyboard guide", Emphasis.SECONDARY) { display(Screen.KEYBOARD_GUIDE) })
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

    private fun addVoicePractice(card: LinearLayout) {
        val panel = VoicePanel(
            this, capture,
            beforeStart = {
                inputMethod.hideSoftInputFromWindow(root.windowToken, 0)
                root.requestFocus()
            },
        ) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC) }
        voicePanel = panel
        card.addView(panel.view)
    }

    private fun keyboardGuide() {
        page.addView(label("Keyboard guide", 22f, strong = true).apply { isAccessibilityHeading = true })
        val art = KeyboardGuideArt(this)
        guideArt = art
        art.visibility = if (imeVisible) View.GONE else View.VISIBLE
        page.addView(art, LinearLayout.LayoutParams(-1, dp(144)))
        val steps = card(null)
        val status = label("", 14f, brand.slate, strong = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        steps.addView(status)
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            progressTintList = ColorStateList.valueOf(brand.slate)
            inaccessibleDecoration()
        }
        steps.addView(progress)
        val body = column().also(steps::addView)
        page.gap(8)
        val field = card(null)
        field.addView(row().apply {
            addView(label("Practice field", 19f, strong = true).apply { isAccessibilityHeading = true },
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(control("Clear", Color.TRANSPARENT, brand.slate) {
                practice?.text?.clear()
                practiceArrived = false
                refreshKeyboard()
            }.apply { contentDescription = "Clear the practice field" }, LinearLayout.LayoutParams(-2, dp(MIN_TOUCH_DP)))
        })
        field.gap(4)
        practice = entry("Practice field", true, draft).apply {
            // Sentences, with suggestions: this field stands in for an ordinary message box.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2
            hint = "Tap here to type"
            setOnFocusChangeListener { _, _ -> refreshKeyboard() }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun afterTextChanged(text: Editable?) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
                    if (count > 0 && !practiceArrived && muniaSelected()) {
                        practiceArrived = true
                        refreshKeyboard()
                    }
                }
            })
        }.also(field::addView)
        var flow = KeyboardGuideFlow(muniaEnabled())
        var rendered: KeyboardGuideStep? = null
        var completing = false
        fun move(action: () -> Unit) {
            guideTimer.removeCallbacksAndMessages(null)
            completing = false
            action()
            refreshKeyboard()
        }

        updateGuide = { enabled, selected ->
            val step = flow.step
            val finished = step == KeyboardGuideStep.FINISHED
            if (rendered != step) {
                val animate = rendered != null && ValueAnimator.areAnimatorsEnabled()
                rendered = step
                art.step = step
                status.text = if (finished) "Practice complete" else "Step ${flow.number} of ${flow.total}"
                status.contentDescription = "${status.text}. ${step.title}"
                progress.max = flow.total
                progress.progress = if (finished) flow.total else flow.number
                body.removeAllViews()
                body.addView(label(step.title, 18f, strong = true).apply { isAccessibilityHeading = true })
                if (!finished) body.addView(label(step.help, 14f, brand.soft))
                practice?.background = rounded(brand.paper, 12, if (step == KeyboardGuideStep.TAP) brand.slate else brand.line)
                fun action(title: String, click: () -> Unit) {
                    body.addView(button(title, Emphasis.SECONDARY, click))
                }
                when (step) {
                    KeyboardGuideStep.ENABLE -> action("Enable Munia") {
                        startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                    }
                    KeyboardGuideStep.SWITCH -> action("Choose Munia Keyboard") { inputMethod.showInputMethodPicker() }
                    KeyboardGuideStep.SPEAK -> if (setup.relay == null) action("Open Speech setup") {
                        speechTab = SpeechBackend.RELAY
                        display(Screen.SPEECH)
                    }
                    KeyboardGuideStep.FINISHED -> action("Practise again") {
                        root.requestFocus()
                        inputMethod.hideSoftInputFromWindow(root.windowToken, 0)
                        practiceArrived = false
                        move { flow = KeyboardGuideFlow(muniaEnabled()) }
                    }
                    KeyboardGuideStep.TAP -> Unit
                }
                if (!finished) body.addView(row().apply {
                    if (flow.canGoBack) addView(control("Back", Color.TRANSPARENT, brand.slate) {
                        move { flow.back() }
                    })
                    addView(control("Skip", Color.TRANSPARENT, brand.slate) {
                        move { flow.next(muniaEnabled()) }
                    })
                })
                if (animate) {
                    body.alpha = 0f
                    body.animate().alpha(1f).setDuration(140).start()
                }
            }
            val focused = practice?.hasFocus() == true
            if (!completing && flow.detected(enabled, focused, focused && imeVisible && selected, practiceArrived)) {
                completing = true
                status.text = getString(R.string.guide_step_complete, flow.number, flow.total)
                status.contentDescription = "Step ${flow.number} complete"
                val advance = Runnable { move { flow.next(muniaEnabled()) } }
                if (ValueAnimator.areAnimatorsEnabled()) guideTimer.postDelayed(advance, 600) else advance.run()
            }
        }
        refreshKeyboard()
    }

    private fun muniaEnabled(): Boolean {
        val expected = ComponentName(this, MuniaKeyboard::class.java)
        return inputMethod.enabledInputMethodList.any { ComponentName(it.packageName, it.serviceName) == expected }
    }

    private fun refreshKeyboard() {
        val enabled = muniaEnabled()
        val selected = muniaSelected()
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
        updateGuide?.invoke(enabled, selected)
    }

    /** Whether Munia Keyboard is the current input method, from `DEFAULT_INPUT_METHOD`. */
    private fun muniaSelected(): Boolean {
        val selectedId = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        return selectedId?.let(ComponentName::unflattenFromString) == ComponentName(this, MuniaKeyboard::class.java)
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

    private fun relayAccountCard() {
        val signedIn = getSharedPreferences("account-dev", MODE_PRIVATE).contains("token")
        val copy = AccountRelayCopy.forSession(signedIn)
        val account = card("Koel Cloud")
        account.addView(label(copy.title, 15f, strong = true))
        account.gap(4)
        account.addView(label(copy.help, 14f, brand.soft))
        account.gap(9)
        account.addView(button(copy.action, Emphasis.SECONDARY) { display(Screen.ACCOUNT) })
        if (signedIn) {
            account.gap(7)
            account.addView(button("Request pairing", Emphasis.SECONDARY) { display(Screen.ACCOUNT_PAIRING) })
        }
        page.gap(13)
    }

    private fun translationSettings() {
        heading("Translation languages", "Choose your default target and bookmark languages for quick access.")
        val active = card("Default target")
        val currentTarget = label(preferences.target.title, 18f, brand.slate, strong = true)
        active.addView(currentTarget)
        active.gap(9)
        val languages = preferences.orderedLanguages()
        active.addView(button("Choose default target", Emphasis.PRIMARY) {
            chooseTarget { currentTarget.text = preferences.target.title }
        })
        page.gap(13)
        val list = card("Languages")
        val search = entry("Search languages", false).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
            val icon = getDrawable(android.R.drawable.ic_menu_search)?.mutate()?.apply {
                setTint(brand.soft)
                setBounds(0, 0, dp(20), dp(20))
            }
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = dp(8)
        }
        val clear = control("×", Color.TRANSPARENT, brand.slate) { search.text.clear() }.apply {
            contentDescription = "Clear language search"
            visibility = View.GONE
        }
        list.addView(row().apply {
            addView(search, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clear, LinearLayout.LayoutParams(dp(48), dp(48)))
        })
        list.gap(7)
        val status = label("", 14f, brand.soft).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        list.addView(status)
        val rows = languages.associateWith { language ->
            row().apply {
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
            }.also { list.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) }) }
        }
        fun filter(query: String) {
            val matches = filterLanguages(languages, query)
            rows.forEach { (language, row) -> row.visibility = if (language in matches) View.VISIBLE else View.GONE }
            clear.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
            status.text = when (matches.size) {
                0 -> "No languages match"
                1 -> "1 language"
                else -> "${matches.size} languages"
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = filter(s.toString())
            override fun afterTextChanged(s: Editable?) = Unit
        })
        filter("")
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
        page.brandPageHeading(title, subtitle)
    }

    private fun speech() {
        heading("Speech setup", "Choose where Munia should turn speech into text.")
        page.addView(row().apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = rounded(brand.surface, 15)
            SpeechBackend.entries.forEach { backend ->
                val selected = speechTab == backend
                weighted(button(
                    if (backend == SpeechBackend.LOCAL) "Model download" else "Relay devices",
                    if (selected) Emphasis.SELECTED else Emphasis.SEGMENT,
                ) {
                    // Tabs only change the view; a saved Mac decides what Dictate uses.
                    speechTab = backend
                    display(Screen.SPEECH)
                }.apply { isSelected = selected })
            }
        })
        page.gap(14)
        if (speechTab == SpeechBackend.LOCAL) showModel() else showRelay()
    }

    private fun showModel() {
        val panel = card(ModelDownload.MODEL_NAME)
        panel.addView(label("Multilingual · 190 MB", 14f, brand.soft))
        panel.gap(9)
        panel.addView(label("Munia verifies the file before storing it. Android transcription is still in development, so Dictate uses a paired Mac under Relay devices.", 15f))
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

    private var renderedTailnet: TailnetState? = null

    private fun tailnetHint(panel: LinearLayout, device: RelayDevice?) {
        val state = TailnetState.detect(this)
        renderedTailnet = state
        panel.addView(label(state.hint, 14f, brand.soft))
        if (device != null && !device.hasTailnet) panel.addView(label(RESCAN_TAILNET, 14f, brand.soft))
        if (state != TailnetState.ACTIVE) {
            val installed = state == TailnetState.INSTALLED
            panel.addView(button(if (installed) "Open Tailscale" else "Get Tailscale", Emphasis.SECONDARY) {
                val uri = "market://details?id=$TAILSCALE_PACKAGE"
                val intent = if (installed) packageManager.getLaunchIntentForPackage(TAILSCALE_PACKAGE) else null
                try {
                    startActivity(intent ?: Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri)))
                } catch (_: android.content.ActivityNotFoundException) {
                    val web = android.net.Uri.parse("https://play.google.com/store/apps/details?id=$TAILSCALE_PACKAGE")
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, web)) }
                        .onFailure { showRelayError("Open Google Play and search for Tailscale.") }
                }
            })
        }
    }

    private fun showRelay() {
        if (BuildConfig.DEBUG) relayAccountCard()
        val panel = card("Mac")
        val saved = setup.relay
        val check = setup.relayCheck
        if (!RelayNative.available) {
            panel.addView(label("Relay connections need a 64-bit ARM phone.", 14f, brand.redText))
            panel.gap(10)
        }
        if (saved != null) {
            panel.addView(label(saved.title, 19f, strong = true))
            if (saved.hostName != null) panel.addView(label(saved.locator, 14f, brand.soft))
            panel.gap(4)
            panel.addView(label("Dictate uses this Mac.", 14f, brand.slate, strong = true))
            panel.gap(9)
            val status = label("", 14f, brand.soft, strong = true).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                setLineSpacing(0f, 1.15f)
            }
            panel.addView(status)
            relayStatus = status
            showCheck(status, saved, check)
            panel.gap(10)
            lateinit var test: Button
            test = button("Test connection", Emphasis.PRIMARY) {
                val current = setup.relay ?: return@button
                test.isEnabled = false
                testRelay(current, status) { test.isEnabled = true }
            }
            if (BuildConfig.DEBUG && saved.locator.startsWith("https://")) {
                // Each check opens a short-lived session. Continue while this Relay card is visible.
                val observe = object : Runnable {
                    override fun run() {
                        if (!status.isShown || !hasWindowFocus() || setup.relay != saved) {
                            if (status.isAttachedToWindow) status.postDelayed(this, 5_000)
                            return
                        }
                        if (!test.isEnabled) {
                            status.postDelayed(this, 5_000)
                            return
                        }
                        test.isEnabled = false
                        testRelay(saved, status, observing = true) {
                            test.isEnabled = true
                            if (status.isAttachedToWindow) status.postDelayed(this, 5_000)
                        }
                    }
                }
                status.postDelayed(observe, 1_000)
            }
            panel.addView(test)
            panel.gap(7)
            panel.addView(button("Scan a new code", Emphasis.SECONDARY, ::scanRelayQr))
            panel.gap(7)
            panel.addView(button("Remove this Mac", Emphasis.SECONDARY) {
                setup.relay = null
                display(Screen.SPEECH)
            })
        } else {
            panel.addView(label("Open Relay on your Mac and scan its pairing code. Your Mac will ask you to approve this phone.", 14f, brand.soft))
            panel.gap(12)
            panel.addView(button("Scan QR code", Emphasis.PRIMARY, ::scanRelayQr))
        }
        relayError = label("", 14f, brand.redText).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, dp(9), 0, 0)
        }.also(panel::addView)
        page.gap(13)
        tailnetHint(card("Tailscale"), saved)
        page.gap(13)
        advancedPairing(open = advancedOpen ||
            saved != null && saved.hostName == null && check?.failure == RelayFailure.NOT_APPROVED)
    }

    /** Manual pairing for version 1 codes and Macs without request-to-connect. */
    private fun advancedPairing(open: Boolean) {
        val advanced = column().apply {
            setPadding(dp(15), dp(6), dp(15), dp(if (open) 14 else 6))
            background = rounded((brand.surface and 0x00ffffff) or (230 shl 24), 18, brand.line)
        }
        page.addView(advanced, LinearLayout.LayoutParams(-1, -2))
        advanced.addView(control(if (open) "Advanced · manual pairing  ▴" else "Advanced · manual pairing  ▾",
            Color.TRANSPARENT, brand.slate) {
            advancedOpen = !open
            display(Screen.SPEECH)
        }.apply {
            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 0)
            isAccessibilityHeading = true
            stateDescription = if (open) "Expanded" else "Collapsed"
        })
        if (!open) return
        advanced.addView(label("If your Mac shows a version 1 code, approve this phone's Endpoint ID on the Mac, then paste the copied pairing details.", 14f, brand.soft))
        advanced.gap(10)
        runCatching { PhoneIdentity.publicId(this) }.fold(
            { id ->
                advanced.addView(label("This phone", 14f, brand.ink, strong = true))
                advanced.gap(4)
                advanced.addView(endpointId(id, brand.ink, 15f))
                advanced.gap(10)
                advanced.addView(button("Copy Endpoint ID", Emphasis.SECONDARY) {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Munia Endpoint ID", id))
                })
            },
            { advanced.addView(label(it.message ?: "Could not create the phone identity.", 14f, brand.redText)) },
        )
        setup.relay?.let {
            advanced.gap(12)
            advanced.addView(label("Mac Endpoint ID", 14f, brand.ink, strong = true))
            advanced.gap(4)
            advanced.addView(endpointId(it.hostEndpointId, brand.soft))
        }
        advanced.gap(13)
        val data = entry("Pairing details from the Mac", true)
        advanced.addView(data)
        advanced.gap(9)
        advanced.addView(button("Import", Emphasis.SECONDARY) { saveRelay(data.text.toString()) })
    }

    private fun showCheck(status: TextView, device: RelayDevice, check: RelayCheck?) {
        val failure = check?.failure
        status.text = when {
            check == null -> "Saved · not tested yet"
            failure == null && check.path == "relay" -> "Connected via Koelony relay"
            failure == null && check.path == "tailscale" -> "Connected via Tailscale · this phone is approved"
            failure == null -> "Connected · this phone is approved" + when (check.path) {
                "relay" -> " (relay)"
                "direct" -> " (direct LAN)"
                else -> ""
            }
            else -> "${failure.title()}\n${failure.advice(this, device)}"
        }
        status.setTextColor(when {
            check == null -> brand.soft
            failure == null -> brand.success
            else -> brand.redText
        })
    }

    private fun testRelay(device: RelayDevice, status: TextView, observing: Boolean = false, done: () -> Unit) {
        RelayClient.check(this, device, retry = !observing) { event ->
            when (event) {
                RelayEvent.Reconnecting -> status.text = "Reconnecting…"
                RelayEvent.Connecting, RelayEvent.Sending -> {
                    if (observing) return@check
                    status.text = getString(R.string.relay_connecting)
                    status.setTextColor(brand.ink)
                }
                is RelayEvent.Connected, is RelayEvent.Failed, is RelayEvent.Transcript -> {
                    val check = when (event) {
                        is RelayEvent.Failed -> RelayCheck(event.failure, "")
                        is RelayEvent.Connected -> RelayCheck(null, event.path)
                        else -> null
                    }
                    if (setup.relay == device) {
                        val learned = (event as? RelayEvent.Connected)?.updated
                        if (learned != null && device != learned) {
                            setup.relay = learned
                            setup.relayCheck = check
                            if (status.isAttachedToWindow) display(Screen.SPEECH)
                        } else setup.relayCheck = check
                    }
                    if (status.isAttachedToWindow) {
                        if (observing && check?.failure?.hostMayReturn == true) {
                            status.text = "Reconnecting…\n" + check.failure.advice(this, device)
                            status.setTextColor(brand.ink)
                        }
                        else showCheck(status, device, check)
                    }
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
        if (BuildConfig.DEBUG && requestCode == IMPORT_RELAY_CA) {
            accountPage.importRelayCa(resultCode, data)
            return
        }
        if (requestCode != RELAY_QR) return
        if (resultCode == RESULT_OK) {
            data?.getStringExtra(QR_TEXT)?.let(::saveRelay)
        } else {
            data?.getStringExtra(QR_ERROR)?.let(::showRelayError)
        }
    }

    private fun saveRelay(text: String) {
        val payload = try {
            RelayPairingPayload.parse(text)
        } catch (error: IllegalArgumentException) {
            showRelayError(error.message ?: "Invalid desktop pairing details.")
            return
        }
        val device = payload.device
        inputMethod.hideSoftInputFromWindow(root.windowToken, 0)
        if (payload.requestsConnection) return startPairing(payload, RelayPairingTransport, preview = false)
        setup.relay = device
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

    // Request-to-connect pairing (protocol 2).

    private fun startPairing(payload: RelayPairingPayload, transport: PairingTransport, preview: Boolean) {
        endPairing()
        val phoneId = try {
            PhoneIdentity.publicId(this)
        } catch (error: IllegalStateException) {
            payload.forget()
            return showRelayError(error.message ?: "Could not create the phone identity.")
        }
        val name = pairingDeviceName(Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME), Build.MODEL)
        pairing = PairingSession(payload, transport, preview,
            confirmationCode(payload.device.hostEndpointId, phoneId, payload.token), name)
        display(Screen.PAIR)
    }

    /** Cancels any request in flight and wipes the token. */
    private fun endPairing() {
        pairing?.let {
            it.cancel?.invoke()
            it.payload.forget()
        }
        pairing = null
        pairingTick.removeCallbacksAndMessages(null)
    }

    private fun requestPairing() {
        val session = pairing ?: return
        if (!session.flow.request()) return
        session.cancel = session.transport.request(session.payload, PhoneIdentity.seed(this), session.deviceName,
            onSent = {
                if (pairing !== session) return@request
                session.flow.sent()
                session.waitingSince = SystemClock.elapsedRealtime()
                renderPairing()
            },
            onDone = { outcome ->
                if (pairing !== session) return@request
                session.cancel = null
                session.flow.finish(outcome)
                // Rendering clears pending ticks, so schedule the hand-off to Speech setup after it.
                renderPairing()
                if (session.flow.state == PairingState.Approved && !session.preview) {
                    MuniaLog.i("Pairing approved: saved Mac ${MuniaLog.short(session.payload.device.hostEndpointId)}; Dictate uses Relay")
                    setup.relay = session.payload.device
                    setup.relayCheck = RelayCheck(null, "unknown")
                    speechTab = SpeechBackend.RELAY
                    pairingTick.postDelayed({ if (pairing === session) display(Screen.SPEECH) }, 1500)
                }
            })
        renderPairing()
    }

    private fun cancelPairingRequest() {
        val session = pairing ?: return
        session.cancel?.invoke()
        session.cancel = null
        session.flow.cancel()
        renderPairing()
    }

    private fun renderPairing() {
        if (screen == Screen.PAIR) display(Screen.PAIR)
    }

    private fun pairingScreen() {
        val session = pairing ?: return display(Screen.SPEECH)
        val host = session.payload.device.title
        val locator = session.payload.device.locator
        when (val state = session.flow.state) {
            PairingState.Confirm -> {
                heading("Connect to $host?", "$host will ask you to approve this phone. Nothing is shared until you do.")
                val details = card("Details")
                detailRow(details, "Mac", host)
                detailRow(details, "Address", locator)
                detailRow(details, "This phone", session.deviceName)
                tailnetHint(details, session.payload.device)
                page.gap(16)
                page.addView(button("Request connection", Emphasis.PRIMARY, ::requestPairing))
                page.gap(8)
                page.addView(button("Cancel", Emphasis.SECONDARY) { display(Screen.SPEECH) })
            }
            PairingState.Sending, PairingState.Waiting -> {
                val waiting = state == PairingState.Waiting
                heading(if (waiting) "Waiting for approval on your Mac…" else "Sending request to $host…",
                    "Check that $host shows the same code, then approve this phone there.")
                val codeCard = card("Confirmation code")
                codeCard.addView(displayLabel(groupedCode(session.code), 44f, brand.ink).apply {
                    setFontFeatureSettings("tnum")
                    letterSpacing = 0.06f
                    contentDescription = "Confirmation code ${session.code.toCharArray().joinToString(" ")}"
                })
                codeCard.gap(12)
                val status = label("", 14f, brand.soft).apply { setFontFeatureSettings("tnum") }
                codeCard.addView(row().apply {
                    addView(ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleSmall).apply {
                        indeterminateTintList = ColorStateList.valueOf(brand.slate)
                        inaccessibleDecoration()
                    }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
                    addView(status, LinearLayout.LayoutParams(0, -2, 1f))
                })
                if (waiting) countdown(status, session) else status.text = getString(R.string.pairing_connecting, locator)
                page.gap(16)
                page.addView(button("Cancel request", Emphasis.SECONDARY, ::cancelPairingRequest))
            }
            PairingState.Approved -> {
                heading("Connected to $host", if (session.preview) "Preview only. Nothing was saved."
                    else "Dictate now transcribes on this Mac over Relay.")
                val done = card("Paired")
                done.addView(label("This phone is approved on $host.", 15f, brand.success, strong = true))
            }
            is PairingState.Retryable -> {
                val failure = session.flow.failure
                val (title, advice) = when (state.reason) {
                    PairingState.Reason.DENIED -> "Request denied on the Mac" to
                        "$host declined this phone. If that was a mistake, try again and approve it on the Mac."
                    PairingState.Reason.BUSY -> "Another device is waiting" to
                        "Another device is waiting for approval on $host. Try again shortly."
                    PairingState.Reason.NO_ANSWER -> "No answer from the Mac" to
                        "Nobody approved the request on $host in time. Try again, then approve it on the Mac."
                    PairingState.Reason.ERROR -> (failure?.title() ?: "Pairing didn't finish") to
                        (failure?.advice(this, session.payload.device) ?: "The connection to $host closed before it answered. Try again.")
                }
                heading(title, advice)
                page.addView(button("Try again", Emphasis.PRIMARY, ::requestPairing))
                page.gap(8)
                page.addView(button("Cancel", Emphasis.SECONDARY) { display(Screen.SPEECH) })
            }
            PairingState.Rescan -> {
                heading("Rescan the QR code on your Mac",
                    "This code has expired or was replaced. Open the Relay page on $host and scan its current code.")
                page.addView(button("Scan again", Emphasis.PRIMARY, ::scanRelayQr))
                page.gap(8)
                page.addView(button("Cancel", Emphasis.SECONDARY) { display(Screen.SPEECH) })
            }
        }
    }

    private fun detailRow(card: LinearLayout, name: String, value: String) {
        card.addView(row().apply {
            minimumHeight = dp(36)
            addView(label(name, 14f, brand.soft), LinearLayout.LayoutParams(dp(96), -2))
            addView(label(value, 15f, brand.ink, strong = true), LinearLayout.LayoutParams(0, -2, 1f))
        })
    }

    /** "Request expires in 0:42" while the Mac's 60 s approval window runs. */
    private fun countdown(status: TextView, session: PairingSession) {
        val tick = object : Runnable {
            override fun run() {
                if (pairing !== session || session.flow.state != PairingState.Waiting) return
                val elapsed = ((SystemClock.elapsedRealtime() - session.waitingSince) / 1000).toInt()
                val left = PAIRING_WINDOW_SECONDS - elapsed
                status.text = if (left > 0) getString(R.string.pairing_expires, clock(left)) else getString(R.string.pairing_answer)
                if (left > 0) pairingTick.postDelayed(this, 1000 - (SystemClock.elapsedRealtime() - session.waitingSince) % 1000)
            }
        }
        tick.run()
    }

    private fun handleOpenExtra(intent: Intent?) {
        if (intent?.getStringExtra(EXTRA_OPEN) != OPEN_SPEECH_SETUP) return
        speechTab = SpeechBackend.RELAY
        display(Screen.SPEECH)
    }

    /** Debug builds only: `munia-preview://pair?status=…&qr=…` replays pairing screens without a Mac. */
    private fun handlePreviewLink(intent: Intent?) {
        val link = intent?.data ?: return
        if (!BuildConfig.DEBUG || link.scheme != "munia-preview") return
        if (link.host == "account") {
            display(Screen.ACCOUNT)
            return
        }
        if (link.host != "pair") return
        val payload = runCatching { RelayPairingPayload.parse(link.getQueryParameter("qr").orEmpty()) }.getOrNull() ?: return
        if (!payload.requestsConnection) return
        startPairing(payload, PreviewPairingTransport.of(link.getQueryParameter("status")), preview = true)
        if (link.getQueryParameter("request") == "1") requestPairing()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenExtra(intent)
        handlePreviewLink(intent)
    }

    private fun card(title: String?) = brandCard(title).also { page.addView(it) }

    private fun entry(placeholder: String, multiline: Boolean, initial: String = "") =
        brandEntry(placeholder, multiline, initial)

    companion object {
        /** Intent extra naming a screen to open, from the keyboard. */
        const val EXTRA_OPEN = "dev.munia.android.OPEN"
        const val OPEN_SPEECH_SETUP = "speech-setup"
        private const val MIC = 42
        private const val RELAY_QR = 43
        internal const val IMPORT_RELAY_CA = 44

        internal fun topLevelTabs(accountAvailable: Boolean) = Screen.entries.filter {
            it.tabTitle != null && (accountAvailable || it != Screen.ACCOUNT)
        }

        /** The screen to reopen from saved state; the old per-mode guides became the keyboard guide. */
        internal fun restoreScreen(name: String?, accountAvailable: Boolean = true): Screen = when (name) {
            "GUIDES", "DICTATE_GUIDE", "TRANSLATE_GUIDE" -> Screen.KEYBOARD_GUIDE
            "ACCOUNT", "ACCOUNT_PAIRING" ->
                if (accountAvailable) Screen.valueOf(name) else Screen.HOME
            else -> Screen.entries.firstOrNull { it.name == name } ?: Screen.HOME
        }
    }
}
