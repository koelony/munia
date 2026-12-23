package dev.munia.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Color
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
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.Toast
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

internal const val QR_TEXT = "dev.munia.android.relayQrText"
internal const val QR_ERROR = "dev.munia.android.relayQrError"

class MainActivity : Activity() {
    internal enum class Screen(val tabTitle: String? = null, val tabIcon: Int = 0, val filledTabIcon: Int = 0) {
        HOME("Home", R.drawable.ic_nav_home, R.drawable.ic_nav_home_filled),
        DICTIONARY("Dictionary", R.drawable.ic_nav_dictionary, R.drawable.ic_nav_dictionary_filled),
        ACCOUNT("Account", R.drawable.ic_nav_account, R.drawable.ic_nav_account_filled),
        SETTINGS("Settings", R.drawable.ic_nav_settings, R.drawable.ic_nav_settings_filled),
        ABOUT("About", R.drawable.ic_nav_about, R.drawable.ic_nav_about_filled),
        LANGUAGES, KEYBOARD_GUIDE, TYPING_TEST, PAIR, ACCOUNT_PAIRING, ONBOARDING,
    }
    private var pendingCloudNotificationStart = false
    private var screen = Screen.HOME
    private val speedStats by lazy { SpeedStats(this) }
    private var speedCard: SpeedCard? = null
    private var typingTest: TypingTestPage? = null
    private val speedObserver = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> speedCard?.refresh() }
    private val navigation by lazy { getSharedPreferences("main-navigation", MODE_PRIVATE) }
    private val onboardingPreferences by lazy { OnboardingPreferences(this) }
    private lateinit var onboarding: OnboardingFlow
    private var onboardingSigningIn = false
    private var onboardingCloudMessage: String? = null
    private var renderedOnboarding: OnboardingPageState? = null
    private val onboardingInProgress get() = onboardingPreferences.started && !onboardingPreferences.complete
    private val accountPrefs by lazy { accountPreferences(this) }
    private var dictionaryPage: DictionaryPage? = null
    private var dictionarySubpage = false
    private var toolbarSlot: FrameLayout? = null
    private val accountPage by lazy { AccountPage(this) }
    private var bottomNavigation: BottomNavigation? = null
    private val accountListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "expired" || key == null) updateAccountAttention()
        if (key == "token" || key == "expired" || key == null) refreshHome()
        if ((key == "token" || key == null) && !accountPrefs.contains("token")) {
            if (screen == Screen.SETTINGS || screen == Screen.ACCOUNT) display(screen)
        }
    }
    private lateinit var setup: SpeechSetup
    private lateinit var capture: Capture
    private lateinit var preferences: VoicePreferences
    private var voicePanel: VoicePanel? = null
    private var homeHealth: ((HealthNotice?) -> Unit)? = null
    private var stopHomeHealth: (() -> Unit)? = null
    private var resumed = false
    private data class HomeState(
        val microphone: Boolean,
        val connection: Boolean,
    ) {
        val ready get() = microphone && connection
    }
    private var homeState: HomeState? = null
    private var backRegistered = false
    private var imeVisible = false
    private var bottomInset = 0
    private var keyboardInset = 0
    private val parentScreen: Screen
        get() = when (screen) {
            Screen.PAIR -> if (onboardingInProgress && onboarding.step == OnboardingStep.DIRECT) Screen.ONBOARDING else Screen.SETTINGS
            Screen.ACCOUNT_PAIRING -> Screen.SETTINGS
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
    private var settingsPairing = false
    private val onBack = OnBackInvokedCallback {
        when {
            BuildConfig.CLOUD_INTEGRATION && screen == Screen.SETTINGS && settingsPairing -> showSettingsPairing(false)
            screen == Screen.ONBOARDING || (screen == Screen.KEYBOARD_GUIDE && onboardingInProgress) -> {
                if (onboarding.back()) showOnboardingStep() else finish()
            }
            screen == Screen.DICTIONARY && dictionaryPage?.handleBack() == true -> Unit
            else -> display(parentScreen)
        }
    }
    private lateinit var flock: BackgroundFlock
    private lateinit var scenery: MuniaScene
    private lateinit var root: LinearLayout
    private lateinit var page: LinearLayout
    private lateinit var scroll: ScrollView
    private var keyboardToggle: Switch? = null
    private val keyboardComponent by lazy { ComponentName(this, MuniaKeyboard::class.java) }
    private var awaitingBubbleAccess = false
    private var homeActions: HomeActions? = null
    private var floatingShowToggle: Switch? = null
    private var floatingOptions: LinearLayout? = null
    private var floatingSize: SeekBar? = null
    private var floatingSide: RadioGroup? = null
    private var floatingSideIds: Map<BubbleEdge, Int> = emptyMap()
    private val floatingPrefs by lazy { getSharedPreferences(FloatingBubbleContract.PREFS_NAME, MODE_PRIVATE) }
    private val floatingStyleObserver = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == FloatingBubbleContract.KEY_ENABLED || key == null) {
            refreshFloatingBubble()
        }
        if (key == FloatingBubbleContract.KEY_SIDE || key == FloatingBubbleContract.KEY_SIZE) {
            refreshFloatingBubbleStyle()
        }
    }
    private var practice: EditText? = null
    private var updateGuide: ((Boolean, Boolean) -> Unit)? = null
    private val guideTimer = Handler(Looper.getMainLooper())
    private var guideArt: View? = null
    /** Text reached the practice field while Munia Keyboard was the input method. */
    private var practiceArrived = false
    private var draft = ""
    private var relayError: TextView? = null
    private var relayStatus: TextView? = null
    private val inputMethod get() = getSystemService(InputMethodManager::class.java)
    private val keyboardObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            refreshKeyboard()
            refreshHome()
            typingTest?.refreshKeyboard()
        }
    }
    private val accessibilityObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            refreshFloatingBubble()
        }
    }

    override fun attachBaseContext(base: Context) = super.attachBaseContext(base.withVoiceAppearance())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        capture = Capture(this)
        setup = SpeechSetup(this)
        preferences = VoicePreferences(this)
        onboarding = onboardingPreferences.restore(BuildConfig.CLOUD_INTEGRATION, BuildConfig.FLOATING_BUBBLE)
        awaitingBubbleAccess = savedInstanceState?.getBoolean("awaitingBubbleAccess") == true
        draft = savedInstanceState?.getString("draft").orEmpty()
        screen = restoreScreen(
            savedInstanceState?.getString("screen") ?: navigation.getString("tab", null),
            cloudIntegration = BuildConfig.CLOUD_INTEGRATION,
        )
        // A pairing token never survives the process, so a restored pairing screen starts over.
        if (screen == Screen.PAIR) screen = parentScreen
        if (BuildConfig.CLOUD_INTEGRATION && savedInstanceState?.containsKey("screen") != true &&
            !onboardingPreferences.complete &&
            (onboardingPreferences.started || !navigation.contains("tab")) && !intent.hasExtra(EXTRA_OPEN)
        ) {
            onboardingPreferences.save(onboarding)
            screen = if (onboarding.step == OnboardingStep.KEYBOARD_GUIDE) Screen.KEYBOARD_GUIDE else Screen.ONBOARDING
        }
        if (screen == Screen.ONBOARDING && onboardingPreferences.complete) screen = Screen.HOME
        root = column().apply { isFocusableInTouchMode = true }
        flock = BackgroundFlock(this)
        scenery = MuniaScene(this, savedInstanceState?.getBoolean("birdLanded") == true)
        val stage = FrameLayout(this).apply {
            setBackgroundColor(brand.paper)
            addView(flock, FrameLayout.LayoutParams(-1, -1))
            addView(scenery, FrameLayout.LayoutParams(dp(124), dp(60), Gravity.TOP or Gravity.END))
            addView(root, FrameLayout.LayoutParams(-1, -1))
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                val showing = insets.isVisible(WindowInsets.Type.ime())
                if (showing != imeVisible) {
                    imeVisible = showing
                    MuniaLog.i("Munia activity IME visibility changed shown=$showing")
                    bottomNavigation?.visibility = if (showing || !showTopLevelChrome()) View.GONE else View.VISIBLE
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
        stage.viewTreeObserver.addOnGlobalLayoutListener {
            if (::scroll.isInitialized) {
                val heading = page.findViewById<View>(R.id.brand_page_heading)
                val contentTop = scroll.top + page.top + (heading?.bottom ?: page.paddingTop)
                flock.setFlightArea(contentTop, scroll.bottom)
            }
        }
        setContentView(stage)
        display(screen)
        if (screen == Screen.SETTINGS && savedInstanceState != null) {
            val offset = savedInstanceState.getInt("settingsScroll")
            scroll.post { scroll.scrollTo(0, offset) }
        }
        if (savedInstanceState == null) {
            handleOpenExtra(intent)
            handlePreviewLink(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        if (!BuildConfig.CLOUD_INTEGRATION) return
        speedStats.listen(speedObserver)
        speedCard?.refresh()
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD), false, keyboardObserver,
        )
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_INPUT_METHODS), false, keyboardObserver,
        )
        if (BuildConfig.FLOATING_BUBBLE) {
            floatingPrefs.registerOnSharedPreferenceChangeListener(floatingStyleObserver)
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, accessibilityObserver,
            )
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED), false, accessibilityObserver,
            )
        }
        accountPrefs.registerOnSharedPreferenceChangeListener(accountListener)
        AccountPresence.startup(this)
        CloudInput.start(this)
        updateAccountAttention()
    }

    override fun onResume() {
        super.onResume()
        if (BuildConfig.CLOUD_INTEGRATION) (application as MuniaApp).dictionaryAccount.foreground()
        resumed = true
        flock.foreground = true
        scenery.foreground = true
        if (!BuildConfig.CLOUD_INTEGRATION) return
        if (pendingCloudNotificationStart) {
            pendingCloudNotificationStart = false
            setStayConnected(true)
        } else {
            CloudStayConnectedService.resumeIfEnabled(this)
        }
        refreshHome()
        observeHomeHealth()
        refreshKeyboard()
        if (awaitingBubbleAccess) {
            awaitingBubbleAccess = false
            if (!floatingBubbleServiceEnabled()) preferences.floatingBubbleEnabled = false
        }
        refreshFloatingBubble()
        if (screen == Screen.ONBOARDING) resumeOnboarding()
    }

    private fun observeHomeHealth() {
        if (BuildConfig.CLOUD_INTEGRATION && resumed && screen == Screen.HOME && stopHomeHealth == null) {
            homeHealth?.let { stopHomeHealth = RelayHealth.observe(this, it) }
        }
    }

    private fun stopObservingHome() {
        stopHomeHealth?.invoke()
        stopHomeHealth = null
    }

    override fun onPause() {
        resumed = false
        stopObservingHome()
        flock.foreground = false
        scenery.foreground = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        typingTest?.windowFocusChanged(hasFocus)
        if (BuildConfig.CLOUD_INTEGRATION && hasFocus && ::setup.isInitialized) {
            refreshKeyboard()
            refreshFloatingBubble()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!BuildConfig.CLOUD_INTEGRATION) return
        speedStats.stopListening(speedObserver)
        voicePanel?.discard()
        contentResolver.unregisterContentObserver(keyboardObserver)
        if (BuildConfig.FLOATING_BUBBLE) {
            contentResolver.unregisterContentObserver(accessibilityObserver)
            floatingPrefs.unregisterOnSharedPreferenceChangeListener(floatingStyleObserver)
        }
        accountPrefs.unregisterOnSharedPreferenceChangeListener(accountListener)
    }

    override fun onDestroy() {
        guideTimer.removeCallbacksAndMessages(null)
        if (backRegistered) onBackInvokedDispatcher.unregisterOnBackInvokedCallback(onBack)
        endPairing()
        dictionaryPage?.detach()
        dictionaryPage = null
        dictionarySubpage = false
        toolbarSlot = null
        if (screen == Screen.ACCOUNT || screen == Screen.ACCOUNT_PAIRING) accountPage.detach()
        capture.close()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("birdLanded", scenery.landed)
        outState.putBoolean("awaitingBubbleAccess", awaitingBubbleAccess)
        outState.putString("draft", practice?.text?.toString() ?: draft)
        outState.putString("screen", screen.name)
        if (screen == Screen.SETTINGS) outState.putInt("settingsScroll", scroll.scrollY)
        super.onSaveInstanceState(outState)
    }

    private fun display(next: Screen) {
        stopObservingHome()
        homeHealth = null
        dictionaryPage?.detach()
        dictionaryPage = null
        dictionarySubpage = false
        toolbarSlot = null
        if (screen == Screen.ACCOUNT || screen == Screen.ACCOUNT_PAIRING) accountPage.detach()
        draft = practice?.text?.toString() ?: draft
        practice = null
        updateGuide = null
        guideTimer.removeCallbacksAndMessages(null)
        guideArt = null
        practiceArrived = false
        keyboardToggle = null
        homeActions = null
        speedCard = null
        typingTest = null
        floatingShowToggle = null
        floatingOptions = null
        floatingSize = null
        floatingSide = null
        floatingSideIds = emptyMap()
        voicePanel?.discard()
        voicePanel = null
        relayError = null
        relayStatus = null
        pairingTick.removeCallbacksAndMessages(null)
        if (screen == Screen.PAIR && next != Screen.PAIR) endPairing()
        hideEditorKeyboard("screen_change")
        if (next != screen) flock.restart()
        screen = next
        if (next.tabTitle != null && (BuildConfig.CLOUD_INTEGRATION || onboardingPreferences.complete)) {
            navigation.edit().putString("tab", next.name).apply()
        }
        updateBackCallback()
        root.removeAllViews()
        if (next == Screen.ONBOARDING) {
            flock.visibility = View.GONE
            scenery.visibility = View.GONE
            bottomNavigation = null
            renderOnboarding()
            applyBottomInsets()
            root.requestFocus()
            return
        }
        val headerSlot = FrameLayout(this)
        toolbarSlot = headerSlot
        root.addView(headerSlot, LinearLayout.LayoutParams(-1, -2))
        scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        page = column().apply { setPadding(dp(22), dp(6), dp(22), dp(26)) }
        scroll.addView(page)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        when (next) {
            Screen.HOME -> home()
            Screen.SETTINGS -> settings()
            Screen.ABOUT -> about()
            Screen.ACCOUNT, Screen.ACCOUNT_PAIRING -> accountPage.attach(page, scroll, next == Screen.ACCOUNT_PAIRING)
            Screen.DICTIONARY -> dictionaryPage = DictionaryPage(
                this,
                page,
                scroll,
                signIn = { display(Screen.ACCOUNT) },
                onSubpageChanged = { inSubpage ->
                    if (dictionarySubpage != inSubpage) {
                        dictionarySubpage = inSubpage
                        if (!inSubpage) hideEditorKeyboard("dictionary_hub")
                        updateChrome()
                    }
                },
            )
            Screen.LANGUAGES -> translationSettings()
            Screen.KEYBOARD_GUIDE -> keyboardGuide(onboardingInProgress && onboarding.step == OnboardingStep.KEYBOARD_GUIDE)
            Screen.TYPING_TEST -> typingTest = TypingTestPage(
                page,
                speedStats,
                muniaSelected = ::muniaSelected,
                chooseKeyboard = { inputMethod.showInputMethodPicker() },
                hideKeyboard = {
                    root.requestFocus()
                    hideEditorKeyboard("typing_test")
                },
                goHome = { display(Screen.HOME) },
            )
            Screen.PAIR -> pairingScreen()
            Screen.ONBOARDING -> error("Onboarding has its own layout")
        }
        bottomNavigation = if (next.tabTitle != null) {
            BottomNavigation(this, topLevelTabs(BuildConfig.CLOUD_INTEGRATION), next) { tab ->
                if (tab != screen) display(tab)
            }.also {
                root.addView(it, LinearLayout.LayoutParams(-1, -2))
            }
        } else null
        updateChrome()
        updateAccountAttention()
        root.requestFocus()
        observeHomeHealth()
    }

    private fun showTopLevelChrome() = screen.tabTitle != null && !(screen == Screen.DICTIONARY && dictionarySubpage)

    private fun updateChrome() {
        val topLevel = showTopLevelChrome()
        val decorationVisibility = if (topLevel) View.VISIBLE else View.GONE
        flock.visibility = decorationVisibility
        scenery.visibility = decorationVisibility
        toolbarSlot?.let { slot ->
            slot.removeAllViews()
            slot.addView(toolbar(), FrameLayout.LayoutParams(-1, -2))
        }
        bottomNavigation?.visibility = if (topLevel && !imeVisible) View.VISIBLE else View.GONE
        applyBottomInsets()
    }

    private fun hideEditorKeyboard(cause: String) {
        MuniaLog.i("Munia activity IME hide requested cause=$cause")
        inputMethod.hideSoftInputFromWindow(root.windowToken, 0)
    }

    private fun applyBottomInsets() {
        val bar = bottomNavigation
        val barVisible = bar != null && bar.visibility == View.VISIBLE
        bar?.setPadding(0, 0, 0, bottomInset)
        root.setPadding(0, 0, 0, if (!barVisible || imeVisible) maxOf(bottomInset, keyboardInset) else 0)
    }

    private fun updateAccountAttention() {
        if (BuildConfig.CLOUD_INTEGRATION) bottomNavigation?.showAccountAttention(accountPrefs.getBoolean("expired", false))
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
        if (screen == Screen.KEYBOARD_GUIDE && onboardingInProgress && onboarding.step == OnboardingStep.KEYBOARD_GUIDE) {
            addView(onboardingHeader())
            return@apply
        }
        setPadding(dp(20), dp(4), dp(20), dp(10))
        val parent = when (screen) {
            Screen.PAIR -> if (parentScreen == Screen.ONBOARDING) "Pair directly" else "Settings"
            Screen.ACCOUNT_PAIRING -> "Settings"
            Screen.DICTIONARY -> if (dictionarySubpage) "Dictionary" else null
            Screen.KEYBOARD_GUIDE, Screen.LANGUAGES, Screen.TYPING_TEST -> "Home"
            else -> null
        }
        if (parent != null) {
            val back = brandBack(parent) {
                if (screen == Screen.DICTIONARY && dictionaryPage?.handleBack() == true) return@brandBack
                display(parentScreen)
            }
            addView(back, LinearLayout.LayoutParams(-2, dp(48)))
            return@apply
        }
        addView(row().apply {
            minimumHeight = dp(52)
            setPaddingRelative(0, 0, dp(106), 0)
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

    private fun currentHomeState(): HomeState {
        return HomeState(
            microphone = canRecord(),
            connection = setup.relay != null,
        )
    }

    private fun refreshHome() {
        if (screen == Screen.HOME && homeState != currentHomeState()) display(Screen.HOME)
    }

    private fun home() {
        if (!BuildConfig.CLOUD_INTEGRATION) {
            page.brandPageHeading("Home", null)
            return
        }
        val state = currentHomeState()
        homeState = state
        if (state.ready) {
            page.gap(18)
            val prompt = page.brandPageHeading("Try voice input", "Record a phrase to try Dictate or Translate.")
            val tryCard = column().also(page::addView)
            val actions = addHomeActions()
            addVoicePractice(tryCard) { blocked ->
                val visibility = if (blocked) View.GONE else View.VISIBLE
                prompt?.visibility = visibility
                actions.view.visibility = visibility
            }
            addSpeedCard()
            return
        }

        page.brandPageHeading("Try voice input", "Record a phrase to try Dictate or Translate.")
        page.addView(homeSetupReminder(state.microphone, ::allowMicrophone) { display(Screen.SETTINGS) })
        addHomeActions()
        addSpeedCard()
    }

    private fun addSpeedCard() {
        speedCard = SpeedCard(this, speedStats) { display(Screen.TYPING_TEST) }.also {
            page.addView(it.view, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun addHomeActions(): HomeActions {
        val actions = HomeActions(
            this,
            floatingBubbleAvailable = BuildConfig.FLOATING_BUBBLE,
            onFloatingBubbleClick = ::toggleFloatingBubbleFromHome,
            onKeyboardGuideClick = { display(Screen.KEYBOARD_GUIDE) },
        )
        homeActions = actions
        actions.updateFloatingBubble(floatingBubbleActive())
        page.addView(actions.view, LinearLayout.LayoutParams(-1, -2))
        return actions
    }

    private fun allowMicrophone() {
        val previouslyDenied = navigation.getBoolean("microphone-denied", false)
        if (previouslyDenied && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
        }
    }

    private fun showOnboardingStep() {
        onboardingPreferences.save(onboarding)
        display(if (onboarding.step == OnboardingStep.KEYBOARD_GUIDE) Screen.KEYBOARD_GUIDE else Screen.ONBOARDING)
    }

    private fun resumeOnboarding() {
        when (onboarding.step) {
            OnboardingStep.MICROPHONE -> if (renderedOnboarding?.microphoneGranted == false && canRecord()) {
                onboarding.microphoneGranted()
                showOnboardingStep()
            }
            OnboardingStep.ACCESS -> if (floatingBubbleServiceEnabled()) {
                preferences.floatingBubbleEnabled = true
                onboarding.accessibilityGranted()
                showOnboardingStep()
            }
            OnboardingStep.DIRECT -> {
                if (renderedOnboarding?.tailscale != (TailnetState.detect(this) == TailnetState.ACTIVE)) showOnboardingStep()
            }
            OnboardingStep.KEYBOARD -> if (renderedOnboarding?.keyboardEnabled != muniaEnabled()) showOnboardingStep()
            else -> Unit
        }
    }

    private fun renderOnboarding() {
        val cloud = selectedAccountHost(this)
        val hostReady = cloud != null && (cloud.isHosted ||
            cloud.hostEndpointId == accountPrefs.getString("admitted-host", null))
        val status = OnboardingPageState(
            step = onboarding.step,
            bubble = onboarding.bubble,
            keyboard = onboarding.keyboard,
            microphoneGranted = canRecord(),
            microphoneDenied = navigation.getBoolean("microphone-denied", false),
            bubbleGranted = preferences.floatingBubbleEnabled && floatingBubbleServiceEnabled(),
            keyboardEnabled = muniaEnabled(),
            tailscale = onboarding.step == OnboardingStep.DIRECT && TailnetState.detect(this) == TailnetState.ACTIVE,
            cloudHost = cloud?.title?.takeIf { hostReady },
            cloudHosted = hostReady && cloud?.isHosted == true,
            directlyPaired = cloud == null && setup.relay != null,
            hostReady = hostReady,
            signingIn = onboardingSigningIn,
            connectionMessage = onboardingCloudMessage,
            bubbleSize = preferences.floatingBubbleSize,
            bubbleSide = preferences.floatingBubbleSide,
            tapMode = preferences.floatingBubbleTapMode,
        )
        renderedOnboarding = status
        val view = OnboardingView(this, status, act = ::onboardingAction,
            selectInput = { bubble, enabled ->
                if (bubble) onboarding.chooseInputs(bubble = enabled) else onboarding.chooseInputs(keyboard = enabled)
                onboardingPreferences.save(onboarding)
            },
            hostPicker = { panel, onReady ->
                accountPage.renderHostPicker(panel, onHostReadinessChanged = onReady, onSelected = {})
            },
            connectionStep = if (BuildConfig.CLOUD_INTEGRATION) when (onboarding.step) {
                OnboardingStep.HOST -> accountPage.onboardingSourceStep(
                    onCloud = { onboardingAction(OnboardingAction.PRIMARY) },
                    onPair = { onboardingAction(OnboardingAction.SECONDARY) },
                )
                OnboardingStep.DIRECT -> accountPage.pairingStep(::renderDevicePairing)
                else -> null
            } else null,
            manualPairing = ::manualPairingFields,
            bubbleStyle = { side, size, mode ->
                preferences.floatingBubbleSide = side
                preferences.floatingBubbleSize = size
                preferences.floatingBubbleTapMode = mode
            },
        )
        root.addView(view.build(), LinearLayout.LayoutParams(-1, 0, 1f))
        scroll = view.scroll
        page = scroll.getChildAt(0) as LinearLayout
        if (!BuildConfig.CLOUD_INTEGRATION && onboarding.step == OnboardingStep.DIRECT) relayError = view.pairingError
    }

    private fun onboardingAction(action: OnboardingAction) {
        when (action) {
            OnboardingAction.TAILSCALE -> openTailscaleGuide()
            OnboardingAction.CONNECT -> {
                onboarding.openConnection()
                showOnboardingStep()
            }
            OnboardingAction.ACCESS_HELP -> {
                Toast.makeText(this, R.string.floating_access_restricted_help, Toast.LENGTH_LONG).show()
                openAppInfo()
            }
            OnboardingAction.SECONDARY -> {
                when (onboarding.step) {
                    OnboardingStep.CLOUD, OnboardingStep.HOST -> onboarding.advance()
                    OnboardingStep.DIRECT -> onboarding.connectedOrSkipped()
                    OnboardingStep.INPUT -> onboarding.skipInputs()
                    OnboardingStep.ACCESS -> {
                        preferences.floatingBubbleEnabled = false
                        onboarding.declineAccessibility()
                    }
                    else -> onboarding.skipGuide()
                }
                showOnboardingStep()
            }
            OnboardingAction.PRIMARY -> onboardingPrimary()
        }
    }

    private fun onboardingPrimary() {
        when (onboarding.step) {
            OnboardingStep.MICROPHONE -> if (canRecord()) {
                onboarding.microphoneGranted()
            } else {
                if (navigation.getBoolean("microphone-denied", false)) openAppInfo() else allowMicrophone()
                return
            }
            OnboardingStep.CLOUD -> if (renderedOnboarding?.alreadyConnected == true) {
                onboarding.connectedOrSkipped()
            } else {
                beginOnboardingSignIn()
                return
            }
            OnboardingStep.HOST -> onboarding.connectedOrSkipped()
            OnboardingStep.DIRECT -> if (renderedOnboarding?.directlyPaired == true) {
                onboarding.connectedOrSkipped()
            } else {
                scanRelayQr()
                return
            }
            OnboardingStep.INPUT -> {
                val granted = onboarding.bubble && floatingBubbleServiceEnabled()
                if (granted) preferences.floatingBubbleEnabled = true
                onboarding.continueInputs(granted)
            }
            OnboardingStep.ACCESS -> {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                return
            }
            OnboardingStep.KEYBOARD -> if (muniaEnabled()) {
                onboarding.advance()
            } else {
                openKeyboardSettings()
                return
            }
            OnboardingStep.DONE -> {
                onboardingPreferences.finish()
                display(Screen.HOME)
                return
            }
            else -> onboarding.advance()
        }
        showOnboardingStep()
    }

    private fun beginOnboardingSignIn() {
        if (accountPrefs.contains("token") &&
            !accountPrefs.getBoolean("expired", false)
        ) {
            onboarding.signedIn()
            showOnboardingStep()
            return
        }
        onboardingSigningIn = true
        onboardingCloudMessage = null
        showOnboardingStep()
        accountPage.onboardingSignIn { error ->
            onboardingSigningIn = false
            onboardingCloudMessage = error
            if (screen != Screen.ONBOARDING || onboarding.step != OnboardingStep.CLOUD) return@onboardingSignIn
            if (error == null) onboarding.signedIn()
            showOnboardingStep()
        }
    }

    private fun openAppInfo() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun openTailscaleGuide() {
        val locale = resources.configuration.locales[0]
        val url = if (locale.language == "zh" && locale.country == "HK") "https://koelony.com/munia/zh-hk/tailscale/"
            else MUNIA_TAILSCALE_GUIDE
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { showRelayError("Could not open the Tailscale guide.") }
    }

    private fun keyboardSetup() {
        val title = getString(R.string.keyboard_name)
        val keyboardCard = card(null).apply { setPadding(paddingLeft, paddingLeft, paddingLeft, paddingLeft) }
        keyboardCard.addView(row().apply {
            setBaselineAligned(false)
            weighted(column().apply {
                addView(label(title, 15f, strong = true))
                gap(4)
                addView(label(getString(R.string.keyboard_settings_summary), 14f, brand.soft))
            })
            val toggle = brandSwitch(title)
            keyboardToggle = toggle
            addView(toggle, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        })
        refreshKeyboard()
    }

    private fun liveDictationSetup() {
        val title = getString(R.string.live_dictation_title)
        val liveCard = card(null).apply { setPadding(paddingLeft, paddingLeft, paddingLeft, paddingLeft) }
        liveCard.addView(row().apply {
            setBaselineAligned(false)
            weighted(column().apply {
                addView(label(title, 15f, strong = true))
                gap(4)
                addView(label(getString(R.string.live_dictation_summary), 14f, brand.soft))
            })
            addView(brandSwitch(title).apply {
                isChecked = preferences.liveDictation
                setOnCheckedChangeListener { _, enabled -> preferences.liveDictation = enabled }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        })
    }

    private fun toggleKeyboard(toggle: Switch) {
        val turnOn = toggle.isChecked
        val restored = if (turnOn) restoreKeyboardComponent() else {
            packageManager.setComponentEnabledSetting(keyboardComponent,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            false
        }
        refreshKeyboard()
        val state = packageManager.getComponentEnabledSetting(keyboardComponent)
        MuniaLog.i("keyboard toggle ${if (turnOn) "on" else "off"} component=$state enabled=${toggle.isChecked} selected=${muniaSelected()}")
        if (!turnOn || toggle.isChecked) return

        // Android rebuilds the IME list asynchronously and can remember a previously enabled IME.
        fun checkRegistration(attempt: Int) {
            toggle.isEnabled = true
            if (keyboardToggle !== toggle || !resumed || isFinishing || isDestroyed) return
            refreshKeyboard()
            if (toggle.isChecked) return
            if (restored && attempt < 20 && inputMethod.inputMethodList.none {
                    ComponentName(it.packageName, it.serviceName) == keyboardComponent
                }) {
                toggle.isEnabled = false
                toggle.postDelayed({ checkRegistration(attempt + 1) }, 150)
                return
            }
            AlertDialog.Builder(this)
                .setTitle(R.string.keyboard_settings_enable_title)
                .setMessage(R.string.keyboard_settings_explanation)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.keyboard_settings_open) { _, _ -> openKeyboardSettings() }
                .show()
        }
        checkRegistration(0)
    }

    private fun restoreKeyboardComponent(): Boolean {
        if (packageManager.getComponentEnabledSetting(keyboardComponent) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) return false
        packageManager.setComponentEnabledSetting(keyboardComponent,
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
        return true
    }

    private fun openKeyboardSettings() {
        restoreKeyboardComponent()
        startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
    }

    private fun floatingBubbleSetup() {
        val bubbleCard = card(null).apply {
            val inset = paddingLeft
            setPadding(inset, inset, inset, inset)
        }
        bubbleCard.addView(row().apply {
            setBaselineAligned(false)
            weighted(column().apply {
                addView(label(getString(R.string.floating_settings_show), 15f, strong = true))
                gap(4)
                addView(label(getString(R.string.floating_settings_summary), 14f, brand.soft))
            })
            floatingShowToggle = brandSwitch(getString(R.string.floating_settings_show)).also { addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) }) }
        })
        val options = column().apply { visibility = View.GONE }
        floatingOptions = options
        options.gap(14)
        options.addView(View(this).apply { setBackgroundColor(brand.line) }, LinearLayout.LayoutParams(-1, dp(1)))
        options.gap(14)
        options.addView(label(getString(R.string.floating_settings_size), 14f, strong = true))
        options.gap(8)
        val slider = SeekBar(this).apply {
            min = BUBBLE_SIZE_MIN_DP
            max = BUBBLE_SIZE_MAX_DP
            progress = preferences.floatingBubbleSize
            minHeight = dp(MIN_TOUCH_DP)
            progressTintList = ColorStateList.valueOf(brand.slate)
            thumbTintList = ColorStateList.valueOf(brand.slate)
            contentDescription = getString(R.string.floating_settings_size)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) preferences.floatingBubbleSize = progress
                }

                override fun onStartTrackingTouch(view: SeekBar) = Unit
                override fun onStopTrackingTouch(view: SeekBar) = Unit
            })
        }
        floatingSize = slider
        val small = label(getString(R.string.floating_settings_small), 12f, brand.soft)
        val large = label(getString(R.string.floating_settings_large), 12f, brand.soft)
        // Layout the visible labels and track with the other groups, keeping the full seek target.
        val trackOverhang = (dp(MIN_TOUCH_DP) - maxOf(dp(18), small.lineHeight, large.lineHeight)).coerceAtLeast(0) / 2
        options.addView(row().apply {
            setBaselineAligned(false)
            addView(small)
            addView(slider, LinearLayout.LayoutParams(0, dp(MIN_TOUCH_DP), 1f))
            addView(large)
        }, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = -trackOverhang
            bottomMargin = -trackOverhang
        })
        options.gap(20)
        options.addView(label(getString(R.string.floating_settings_side), 14f, strong = true))
        options.gap(8)
        val sides = RadioGroup(this).apply { orientation = LinearLayout.HORIZONTAL }
        floatingSide = sides
        floatingSideIds = BubbleEdge.entries.associateWith { edge ->
            val choice = RadioButton(this).apply {
                id = View.generateViewId()
                setText(if (edge == BubbleEdge.LEFT) R.string.floating_settings_left else R.string.floating_settings_right)
                styleBubbleOption()
                setOnClickListener { preferences.floatingBubbleSide = edge }
            }
            sides.addView(choice, RadioGroup.LayoutParams(0, -2, 1f).apply {
                if (edge == BubbleEdge.LEFT) marginEnd = dp(8)
            })
            choice.id
        }
        options.addView(sides)
        options.gap(8)
        options.addView(label(getString(R.string.floating_settings_move), 13f, brand.soft))
        options.gap(20)
        options.addView(label(getString(R.string.floating_settings_tap_action), 14f, strong = true))
        options.gap(8)
        val modes = RadioGroup(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (mode in VoiceMode.entries) {
            val choice = RadioButton(this).apply {
                id = View.generateViewId()
                text = mode.title
                styleBubbleOption()
            }
            modes.addView(choice, RadioGroup.LayoutParams(0, -2, 1f).apply {
                if (mode == VoiceMode.DICTATE) marginEnd = dp(8)
            })
            if (preferences.floatingBubbleTapMode == mode) modes.check(choice.id)
            choice.setOnClickListener { preferences.floatingBubbleTapMode = mode }
        }
        options.addView(modes)
        bubbleCard.addView(options)
        refreshFloatingBubble()
    }

    private fun floatingBubbleServiceEnabled(): Boolean =
        Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1 &&
            MuniaFloatingService.isServiceEnabled(this)

    private fun floatingBubbleActive(): Boolean =
        BuildConfig.FLOATING_BUBBLE && preferences.floatingBubbleEnabled && floatingBubbleServiceEnabled()

    private fun toggleFloatingBubbleFromHome() {
        if (!BuildConfig.FLOATING_BUBBLE) return
        if (floatingBubbleActive()) {
            preferences.floatingBubbleEnabled = false
            refreshFloatingBubble()
            return
        }
        if (floatingBubbleServiceEnabled()) {
            preferences.floatingBubbleEnabled = true
            refreshFloatingBubble()
            Toast.makeText(this, "Floating bubble is on. Tap any text field to use it.", Toast.LENGTH_SHORT).show()
        } else {
            explainFloatingBubbleAccess()
        }
    }

    private fun refreshFloatingBubble() {
        val active = floatingBubbleActive()
        homeActions?.updateFloatingBubble(active)
        val toggle = floatingShowToggle ?: return
        toggle.setOnCheckedChangeListener(null)
        toggle.isChecked = active
        floatingOptions?.visibility = if (active) View.VISIBLE else View.GONE
        refreshFloatingBubbleStyle()
        toggle.setOnCheckedChangeListener { _, enabled ->
            if (!enabled || floatingBubbleServiceEnabled()) {
                preferences.floatingBubbleEnabled = enabled
                floatingOptions?.visibility = if (enabled) View.VISIBLE else View.GONE
            } else {
                refreshFloatingBubble()
                explainFloatingBubbleAccess()
            }
        }
    }

    private fun refreshFloatingBubbleStyle() {
        floatingSize?.progress = preferences.floatingBubbleSize
        floatingSideIds[preferences.floatingBubbleSide]?.let { floatingSide?.check(it) }
    }

    private fun explainFloatingBubbleAccess() {
        AlertDialog.Builder(this)
            .setTitle(R.string.floating_settings_access_title)
            .setMessage(accessibilityDisclosure(this))
            .setNegativeButton(R.string.floating_access_not_now, null)
            .setPositiveButton(R.string.floating_settings_open_accessibility) { _, _ ->
                val opened = runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }.isSuccess
                if (opened) {
                    awaitingBubbleAccess = true
                    preferences.floatingBubbleEnabled = true
                }
            }
            .show()
    }

    private fun addVoicePractice(card: LinearLayout, onSettingsActionChanged: (Boolean) -> Unit) {
        val panel = VoicePanel(
            this, capture,
            beforeStart = {
                hideEditorKeyboard("voice_start")
                root.requestFocus()
            },
            openSetup = { display(Screen.SETTINGS) },
            onSettingsActionChanged = onSettingsActionChanged,
            openLanguages = { display(Screen.LANGUAGES) },
        ) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC) }
        voicePanel = panel
        homeHealth = panel::connectionNotice
        card.addView(panel.view)
    }

    private fun keyboardGuide(inOnboarding: Boolean = false) {
        if (inOnboarding) {
            page.addView(label("Step 3 of 3", 13f, brand.soft))
            page.gap(12)
            page.addView(displayLabel("Keyboard guide", 30f).apply { isAccessibilityHeading = true })
        } else page.addView(label("Keyboard guide", 22f, strong = true).apply { isAccessibilityHeading = true })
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
        val field = if (inOnboarding) steps else card(null)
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
        var flow = KeyboardGuideFlow(muniaEnabled(), onboardingPreferences.keyboardStep.takeIf { inOnboarding })
        var rendered: KeyboardGuideStep? = null
        var completing = false
        fun move(action: () -> Unit) {
            guideTimer.removeCallbacksAndMessages(null)
            completing = false
            action()
            refreshKeyboard()
        }
        val primary = if (inOnboarding) button("Next", Emphasis.PRIMARY) {
            when (flow.step) {
                KeyboardGuideStep.ENABLE -> openKeyboardSettings()
                KeyboardGuideStep.SWITCH -> inputMethod.showInputMethodPicker()
                KeyboardGuideStep.FINISHED -> {
                    onboarding.advance()
                    showOnboardingStep()
                }
                else -> move { flow.next(muniaEnabled()) }
            }
        } else null
        if (primary != null) root.addView(column().apply {
            setPadding(dp(22), dp(8), dp(22), dp(16))
            addView(button("Skip guide", Emphasis.SEGMENT) {
                onboarding.skipGuide()
                showOnboardingStep()
            })
            addView(primary)
        }, LinearLayout.LayoutParams(-1, -2))

        updateGuide = { enabled, selected ->
            val step = flow.step
            val finished = step == KeyboardGuideStep.FINISHED
            if (rendered != step) {
                val animate = rendered != null && ValueAnimator.areAnimatorsEnabled()
                rendered = step
                if (inOnboarding) onboardingPreferences.keyboardStep = step
                primary?.text = when (step) {
                    KeyboardGuideStep.ENABLE -> "Enable Munia"
                    KeyboardGuideStep.SWITCH -> "Choose Munia Keyboard"
                    KeyboardGuideStep.FINISHED -> "Finish setup"
                    else -> "Next"
                }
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
                if (!inOnboarding) when (step) {
                    KeyboardGuideStep.ENABLE -> action("Enable Munia") {
                        openKeyboardSettings()
                    }
                    KeyboardGuideStep.SWITCH -> action("Choose Munia Keyboard") { inputMethod.showInputMethodPicker() }
                    KeyboardGuideStep.SPEAK -> if (setup.relay == null) action("Choose where Munia runs") {
                        display(Screen.SETTINGS)
                    }
                    KeyboardGuideStep.FINISHED -> action("Practise again") {
                        root.requestFocus()
                        hideEditorKeyboard("practice_reset")
                        practiceArrived = false
                        move { flow = KeyboardGuideFlow(muniaEnabled()) }
                    }
                    KeyboardGuideStep.TAP -> Unit
                }
                if (!finished && !inOnboarding) body.addView(row().apply {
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
        // PackageManager changes immediately. InputMethodManager may still hold the old list.
        return packageManager.getComponentEnabledSetting(keyboardComponent) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
            inputMethod.enabledInputMethodList.any { ComponentName(it.packageName, it.serviceName) == keyboardComponent }
    }

    private fun refreshKeyboard() {
        val enabled = muniaEnabled()
        val selected = muniaSelected()
        keyboardToggle?.let { toggle ->
            toggle.setOnCheckedChangeListener(null)
            toggle.isChecked = enabled
            toggle.setOnCheckedChangeListener { _, _ -> toggleKeyboard(toggle) }
        }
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
            val granted = canRecord()
            if (grants.isNotEmpty()) navigation.edit().putBoolean("microphone-denied", !granted).apply()
            voicePanel?.permissionResult(granted)
            if (screen == Screen.ONBOARDING && onboarding.step == OnboardingStep.MICROPHONE) {
                if (granted) onboarding.microphoneGranted()
                showOnboardingStep()
                return
            }
            refreshHome()
            refreshFloatingBubble()
        } else if (code == CLOUD_NOTIFICATIONS) {
            if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                if (resumed) setStayConnected(true) else pendingCloudNotificationStart = true
            } else {
                Toast.makeText(this, R.string.cloud_notification_required, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showSettingsPairing(show: Boolean) {
        settingsPairing = show
        display(Screen.SETTINGS)
    }

    private fun renderDevicePairing(panel: LinearLayout) {
        val inOnboarding = screen == Screen.ONBOARDING
        val done = {
            if (inOnboarding) onboardingAction(OnboardingAction.SECONDARY)
            else showSettingsPairing(false)
        }
        val back = {
            if (inOnboarding) { if (onboarding.back()) showOnboardingStep() }
            else showSettingsPairing(false)
        }
        val footer = column()
        fun update(ready: Boolean) {
            footer.removeAllViews()
            footer.addView(accountPage.pairingNavigation(ready || setup.relay != null, inOnboarding, back, done))
        }
        accountPage.renderAccountDevices(panel, ::update, done)
        setup.localRelay?.let { relay ->
            panel.addView(brandCard("Paired directly").apply {
                localPairingControls(this, relay, setup.relay == relay)
            })
            panel.gap(12)
        }
        accountPage.renderDirectPairing(panel, ::scanRelayQr, ::manualPairingFields)
        relayError = label("", 14f, brand.redText).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }.also(panel::addView)
        panel.addView(footer)
        update(false)
    }

    private fun settings() {
        if (BuildConfig.CLOUD_INTEGRATION && settingsPairing) {
            accountPage.pairingStep(::renderDevicePairing)?.let { step ->
                page.brandPageHeading(step.title, step.subtitle)
                step.render(page)
                return
            }
        }
        page.brandPageHeading("Settings", null)
        if (BuildConfig.CLOUD_INTEGRATION) {
            settingsSection("Devices")
            showRelay()
            page.gap(25)
            settingsSection("Keyboard")
            keyboardSetup()
            page.gap(25)
            settingsSection(getString(R.string.live_dictation_section))
            liveDictationSetup()
            page.gap(25)
        }
        if (BuildConfig.FLOATING_BUBBLE) {
            settingsSection(getString(R.string.floating_settings_title))
            floatingBubbleSetup()
            page.gap(25)
        }
        page.addView(row().apply {
            weighted(displayLabel("Appearance", 21f).apply { isAccessibilityHeading = true })
            addView(row().apply {
                background = rounded(brand.surface2, 26)
                Appearance.entries.forEach { appearance ->
                    val selected = appearance == preferences.appearance
                    val (outline, filled) = when (appearance) {
                        Appearance.SYSTEM -> R.drawable.ic_appearance_system to R.drawable.ic_appearance_system_filled
                        Appearance.LIGHT -> R.drawable.ic_appearance_light to R.drawable.ic_appearance_light_filled
                        Appearance.DARK -> R.drawable.ic_appearance_dark to R.drawable.ic_appearance_dark_filled
                    }
                    addView(ImageButton(this@MainActivity).apply {
                        setImageResource(if (selected) filled else outline)
                        imageTintList = ColorStateList.valueOf(if (selected) brand.ink else brand.soft)
                        background = RippleDrawable(
                            ColorStateList.valueOf((brand.ink and 0x00ffffff) or 0x22000000),
                            null,
                            rounded(brand.surface2, 24),
                        )
                        scaleType = ImageView.ScaleType.CENTER
                        contentDescription = appearance.title
                        tooltipText = appearance.title
                        isSelected = selected
                        setOnClickListener {
                            if (!selected) {
                                preferences.appearance = appearance
                                recreate()
                            }
                        }
                    }, LinearLayout.LayoutParams(dp(MIN_TOUCH_DP), dp(MIN_TOUCH_DP)))
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        })
        if (BuildConfig.DIAGNOSTICS_LOG) addDevSettings(this, page) {
            onboarding = OnboardingFlow(
                cloudAvailable = BuildConfig.CLOUD_INTEGRATION,
                bubbleAvailable = BuildConfig.FLOATING_BUBBLE,
                bubble = preferences.floatingBubbleEnabled && floatingBubbleServiceEnabled(),
                keyboard = muniaEnabled(),
            )
            onboardingPreferences.restart(onboarding)
            display(Screen.ONBOARDING)
        }
    }

    private fun settingsSection(title: String) {
        page.addView(displayLabel(title, 21f).apply { isAccessibilityHeading = true })
        page.gap(10)
    }

    private fun relayAccountEntry() {
        val signedIn = accountPrefs.contains("token")
        val expired = accountPrefs.getBoolean("expired", false)
        if (!signedIn || expired) {
            val hero = card(null, CardArt.BRANCH)
            hero.addView(displayLabel("Koelony Cloud", 24f).apply { isAccessibilityHeading = true })
            hero.gap(5)
            hero.addView(label("Sign in to use Koelony Cloud or connect your devices.", 15f, brand.soft))
            if (expired) {
                hero.gap(8)
                hero.addView(label("Session expired", 13f, brand.warning, strong = true))
            }
            hero.gap(12)
            hero.addView(button(if (expired) "Sign in again" else "Sign in", Emphasis.PRIMARY) {
                display(Screen.ACCOUNT)
            })
            page.gap(13)
            return
        }

        fun accountStatus(): String {
            if (accountPrefs.getBoolean("expired", false)) return "Sign in again"
            val account = accountLabel(accountPrefs)
            return if (account.isBlank()) "Connected" else account
        }
        val statusLabel = label(accountStatus(), 13f, brand.success).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            inaccessibleDecoration()
        }
        fun refreshLabel(entry: View) {
            val status = accountStatus()
            statusLabel.text = status
            statusLabel.setTextColor(when {
                accountPrefs.getBoolean("expired", false) -> brand.warning
                else -> brand.success
            })
            entry.contentDescription = "Account, $status"
        }
        val accountRow = row().apply {
            val accountEntry = this
            val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "display-name" || key == "email" || key == "username" || key == "expired") {
                    post { refreshLabel(accountEntry) }
                }
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    accountPrefs.registerOnSharedPreferenceChangeListener(listener)
                    refreshLabel(accountEntry)
                }
                override fun onViewDetachedFromWindow(v: View) {
                    accountPrefs.unregisterOnSharedPreferenceChangeListener(listener)
                }
            })
            minimumHeight = dp(MIN_TOUCH_DP)
            setPaddingRelative(dp(2), dp(6), dp(2), dp(6))
            isFocusable = true
            refreshLabel(accountEntry)
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            }
            setOnClickListener { display(Screen.ACCOUNT) }
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_cloud)
                imageTintList = ColorStateList.valueOf(brand.soft)
                inaccessibleDecoration()
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
            weighted(column().apply {
                addView(label("Account", 15f, strong = true).apply { inaccessibleDecoration() })
                gap(3)
                addView(statusLabel)
            })
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_settings_chevron)
                imageTintList = ColorStateList.valueOf(brand.soft)
                inaccessibleDecoration()
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) })
        }
        val panel = card(null).apply {
            setPaddingRelative(paddingStart, dp(7), paddingEnd, paddingBottom)
        }
        panel.addView(accountRow, LinearLayout.LayoutParams(-1, -2))
        page.gap(12)
        accountPage.renderSourceChoice(page, onCloud = {
            setup.relayCheck = null
            val offset = scroll.scrollY
            display(Screen.SETTINGS)
            scroll.post { scroll.scrollTo(0, offset) }
        }, onPair = { showSettingsPairing(true) })
        if (!accountPrefs.getBoolean("registered", false)) {
            panel.addView(button("Register this device", Emphasis.PRIMARY) { display(Screen.ACCOUNT) })
        }
        if (selectedAccountRelay(this) != null) {
            panel.deviceRowDivider()
            panel.addView(stayConnectedRow())
        }
        page.gap(13)
    }

    private fun stayConnectedRow() = column().apply {
        setPaddingRelative(0, dp(8), 0, dp(8))
        val toggle = brandSwitch(getString(R.string.cloud_stay_connected)).apply {
            text = getString(R.string.cloud_stay_connected)
            setTextColor(brand.ink)
            textSize = 15f
            minimumHeight = dp(MIN_TOUCH_DP)
            setOnClickListener {
                val checked = isChecked
                isChecked = CloudStayConnectedService.enabled(this@MainActivity)
                setStayConnected(checked)
            }
        }
        fun refresh() { toggle.isChecked = CloudStayConnectedService.enabled(this@MainActivity) }
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == CloudStayConnectedService.KEY) refresh()
        }
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                accountPrefs.registerOnSharedPreferenceChangeListener(listener)
                refresh()
            }
            override fun onViewDetachedFromWindow(view: View) {
                accountPrefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        })
        refresh()
        addView(toggle, LinearLayout.LayoutParams(-1, -2))
        addView(label(getString(R.string.cloud_stay_connected_summary), 13f, brand.soft))
    }

    private fun setStayConnected(enabled: Boolean) {
        if (!enabled) {
            CloudStayConnectedService.disable(this)
        } else if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), CLOUD_NOTIFICATIONS)
        } else if (!CloudStayConnectedService.enable(this)) {
            Toast.makeText(this, R.string.cloud_notification_required, Toast.LENGTH_LONG).show()
        }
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
        if (BuildConfig.CLOUD_INTEGRATION) {
            product.addView(label("Dictate and Translate use Koelony Cloud or a paired device you choose in Settings.", 14f, brand.soft))
        }
        serviceNotice(this)?.let { notice ->
            product.gap(10)
            product.addView(label(notice.title, 14f, brand.warning, strong = true))
            product.gap(4)
            product.addView(label(notice.detail, 14f, brand.soft))
        }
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

    private fun heading(title: String, subtitle: String) {
        page.brandPageHeading(title, subtitle)
    }

    private fun showRelay() {
        if (BuildConfig.CLOUD_INTEGRATION) {
            relayAccountEntry()
            if (accountPrefs.contains("token") && !accountPrefs.getBoolean("expired", false)) return
        }
        val saved = setup.localRelay
        val localControls = saved?.let { column() }
        var localActive: Boolean? = null
        fun refreshLocalControls() {
            if (saved == null || localControls == null) return
            val active = setup.relay == saved
            if (active == localActive) return
            localActive = active
            relayStatus = null
            localControls.removeAllViews()
            localPairingControls(localControls, saved, active)
        }
        if (localControls != null) {
            card("Paired directly").addView(localControls)
            refreshLocalControls()
            page.gap(13)
        }
        pairingArea()
        page.gap(13)
        page.addView(pairingNetworkHint())
    }

    private fun localPairingControls(panel: LinearLayout, saved: RelayDevice, active: Boolean) {
        if (!active) {
            panel.addView(deviceRow(saved.title, "Desktop · Use local pairing") {
                setup.relay = saved
                display(Screen.SETTINGS)
            })
            return
        }
        val status = label("", 13f, brand.soft).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        panel.addView(deviceRow(saved.title, status, inUse = true))
        relayStatus = status
        showCheck(status, saved, setup.relayCheck)
        lateinit var test: Button
        test = control("Test connection", Color.TRANSPARENT, brand.slate) {
            test.isEnabled = false
            testRelay(saved, status) { test.isEnabled = true }
        }.apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPaddingRelative(0, paddingTop, paddingEnd, paddingBottom)
        }
        val remove = control("Remove pairing", Color.TRANSPARENT, brand.ink) {
            setup.relay = null
            display(Screen.SETTINGS)
        }.apply { setPaddingRelative(paddingStart, paddingTop, 0, paddingBottom) }
        panel.addView(row().apply {
            weighted(test)
            addView(remove, LinearLayout.LayoutParams(-2, -2))
        })
    }

    private fun pairingArea() {
        val panel = card("Pair a device", CardArt.LEAVES).apply {
            setPaddingRelative(paddingStart, paddingTop, paddingEnd, dp(6))
        }
        if (setup.relay == null && !RelayNative.available) {
            panel.addView(label("Relay connections need a 64-bit ARM device.", 14f, brand.redText))
            panel.gap(8)
        }
        panel.addView(label("Scan the QR code shown on the other device.", 14f, brand.soft))
        panel.gap(9)
        panel.addView(button("Scan QR code", Emphasis.SECONDARY, ::scanRelayQr))
        panel.gap(7)
        val manual = column().apply { visibility = View.GONE }
        lateinit var toggle: Button
        toggle = control("Pair manually  ▾", Color.TRANSPARENT, brand.ink) {
            val expanded = manual.visibility != View.VISIBLE
            manual.visibility = if (expanded) View.VISIBLE else View.GONE
            toggle.stateDescription = if (expanded) "Expanded" else "Collapsed"
            toggle.text = if (expanded) "Pair manually  ▴" else "Pair manually  ▾"
            if (!expanded) {
                hideEditorKeyboard("manual_pairing_collapsed")
                toggle.requestFocus()
            }
        }.apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPaddingRelative(0, 0, dp(8), 0)
            stateDescription = "Collapsed"
        }
        panel.addView(toggle, LinearLayout.LayoutParams(-2, -2))
        panel.addView(manual)
        manualPairingFields(manual)
        relayError = label("", 14f, brand.redText).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, dp(9), 0, 0)
        }.also(panel::addView)
    }

    private fun manualPairingFields(panel: LinearLayout) {
        panel.addView(label(getString(R.string.manual_pair_help), 14f, brand.soft))
        val address = entry(getString(R.string.manual_pair_ip), false).apply { setSingleLine() }
        val port = entry(getString(R.string.manual_pair_port), false).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
        }
        val code = entry(getString(R.string.manual_pair_code), false).apply {
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setSingleLine()
        }
        lateinit var pair: Button
        pair = button(getString(R.string.manual_pair_submit), Emphasis.SECONDARY) {
            val value = code.text.toString().trim()
            val ip = address.text.toString().trim()
            val number = port.text.toString().trim()
            val locator = if (ip.isEmpty() && number.isEmpty()) null else "$ip:$number"
            if (value.startsWith("{")) saveRelay(value, locator)
            else {
                val short = ManualPairingAddress.normalizeCode(value)
                if (short == null || locator == null || ManualPairingAddress.parse(locator)?.port == null) {
                    showRelayError(getString(R.string.manual_pair_invalid))
                } else if (!RelayNative.available) {
                    showRelayError(getString(R.string.manual_pair_failed))
                } else {
                    if (!pair.isEnabled) return@button
                    pair.isEnabled = false
                    relayError?.visibility = View.GONE
                    val failureMessage = getString(R.string.manual_pair_failed)
                    Thread({
                        val resolved = runCatching {
                            val seed = PhoneIdentity.seed(applicationContext)
                            try { RelayNative.resolveShortCode(seed, locator, short) } finally { seed.fill(0) }
                        }
                        runOnUiThread {
                            if (panel.isAttachedToWindow) {
                                pair.isEnabled = true
                                resolved.onSuccess { saveRelay(it) }.onFailure { showRelayError(failureMessage) }
                            }
                        }
                    }, "munia-pair-lookup").start()
                }
            }
        }
        address.setOnReceiveContentListener(arrayOf("text/*")) { _, content ->
            val clip = content.clip
            val pasted = if (clip.itemCount == 1) {
                ManualPairingAddress.parse(clip.getItemAt(0).coerceToText(this).toString())
            } else null
            if (pasted != null) {
                address.setText(pasted.ip)
                address.setSelection(address.length())
                pasted.port?.let(port::setText)
                pasted.code?.let(code::setText)
                relayError?.visibility = View.GONE
            } else {
                showRelayError(getString(R.string.manual_pair_invalid))
            }
            null
        }
        for (view in listOf(address, port, code, pair)) {
            panel.gap(7)
            panel.addView(view)
        }
    }

    private fun pairingNetworkHint(): TextView {
        val services = if (BuildConfig.CLOUD_INTEGRATION) "Koelony Cloud or Tailscale" else "Tailscale"
        val copy = "Without $services, both devices need to be on the same network or Wi-Fi."
        val links = SpannableString(copy)
        fun link(title: String, open: () -> Unit) {
            val start = copy.indexOf(title)
            links.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) = open()
            }, start, start + title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (BuildConfig.CLOUD_INTEGRATION) link("Koelony Cloud") { display(Screen.ACCOUNT) }
        link("Tailscale", ::openTailscaleGuide)
        return label("", 14f, brand.soft).apply {
            text = links
            setLinkTextColor(brand.slate)
            movementMethod = LinkMovementMethod.getInstance()
        }
    }

    private fun showCheck(status: TextView, device: RelayDevice, check: RelayCheck?) {
        val failure = check?.failure
        status.text = when {
            check == null -> "Saved · not tested yet"
            failure == null && check.path == "relay" -> "Connected via Koelony relay"
            failure == null && check.path == "tailscale" -> "Connected via Tailscale"
            failure == null && check.path == "direct" -> "Connected · Same network"
            failure == null -> "Connected"
            else -> "${failure.title(device)}\n${failure.advice(this, device)}"
        }
        status.setTextColor(if (failure == null) brand.soft else brand.redText)
    }

    private fun testRelay(device: RelayDevice, status: TextView, done: () -> Unit) {
        RelayClient.check(this, device) { event ->
            when (event) {
                RelayEvent.NoSpeech -> Unit
                RelayEvent.Reconnecting -> status.text = "Reconnecting…"
                RelayEvent.CheckCancelled -> {
                    if (status.isAttachedToWindow) showCheck(status, device, setup.relayCheck)
                    done()
                }
                RelayEvent.Connecting, RelayEvent.WaitingForConnection, RelayEvent.Sending -> {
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
                            if (status.isAttachedToWindow) display(Screen.SETTINGS)
                        } else setup.relayCheck = check
                    }
                    if (status.isAttachedToWindow) showCheck(status, device, check)
                    done()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun scanRelayQr() {
        relayError?.visibility = View.GONE
        openRelayQrScanner(RELAY_QR)
    }

    @Deprecated("Receives the native scanner Activity result.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RELAY_QR) return
        if (resultCode == RESULT_OK) {
            data?.getStringExtra(QR_TEXT)?.let { saveRelay(it) }
        } else {
            data?.getStringExtra(QR_ERROR)?.let(::showRelayError)
        }
    }

    private fun saveRelay(text: String, preferredLocator: String? = null) {
        val payload = try {
            RelayPairingPayload.parse(text, preferredLocator)
        } catch (error: IllegalArgumentException) {
            showRelayError(error.message ?: "Invalid device pairing details.")
            return
        }
        val device = payload.device
        hideEditorKeyboard("open_speech_setup")
        if (payload.requestsConnection) return startPairing(payload, RelayPairingTransport, preview = false)
        setup.relay = device
        returnFromPairing()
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
            return showRelayError(error.message ?: "Could not create this device’s identity.")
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
                // Rendering clears pending ticks, so schedule the return to Settings after it.
                renderPairing()
                if (session.flow.state == PairingState.Approved && !session.preview) {
                    MuniaLog.i("Pairing approved: saved host for voice input")
                    setup.relay = session.payload.device
                    setup.relayCheck = RelayCheck(null, "unknown")
                    pairingTick.postDelayed({ if (pairing === session) returnFromPairing() }, 1500)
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

    private fun returnFromPairing() {
        if (onboardingInProgress && onboarding.step == OnboardingStep.DIRECT) {
            onboarding.connectedOrSkipped()
            showOnboardingStep()
        } else {
            settingsPairing = false
            display(Screen.SETTINGS)
        }
    }

    private fun renderPairing() {
        if (screen == Screen.PAIR) display(Screen.PAIR)
    }

    private fun pairingScreen() {
        val session = pairing ?: return display(parentScreen)
        val host = session.payload.device.title
        val locator = session.payload.device.locator
        when (val state = session.flow.state) {
            PairingState.Confirm -> {
                heading("Connect to $host?", "Approve this device on $host to finish pairing.")
                val details = card("Details")
                detailRow(details, "Other device", host)
                detailRow(details, "Address", locator)
                detailRow(details, "This device", session.deviceName)
                page.gap(16)
                page.addView(button("Request connection", Emphasis.PRIMARY, ::requestPairing))
                page.gap(8)
                page.addView(button("Cancel", Emphasis.SECONDARY) { display(parentScreen) })
            }
            PairingState.Sending, PairingState.Waiting -> {
                val waiting = state == PairingState.Waiting
                heading(if (waiting) "Waiting for approval…" else "Sending request to $host…",
                    "Check that $host shows the same code, then approve the request there.")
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
                    else "Dictate now transcribes on the paired device over Relay.")
                val done = card("Paired")
                done.addView(label("This device is approved on $host.", 15f, brand.success, strong = true))
            }
            is PairingState.Retryable -> {
                val failure = session.flow.failure
                val (title, advice) = when (state.reason) {
                    PairingState.Reason.DENIED -> "Pairing request declined" to
                        "$host declined the request. To pair, try again and approve the request there."
                    PairingState.Reason.BUSY -> "Another device is waiting" to
                        "Another device is waiting for approval on $host. Try again shortly."
                    PairingState.Reason.NO_ANSWER -> "No answer from the other device" to
                        "The request expired. Try again and approve it on $host."
                    PairingState.Reason.ERROR -> (failure?.title() ?: "Pairing didn't finish") to
                        (failure?.advice(this, session.payload.device) ?: "The connection to $host closed before it answered. Try again.")
                }
                heading(title, advice)
                page.addView(button("Try again", Emphasis.PRIMARY, ::requestPairing))
                page.gap(8)
                page.addView(button("Cancel", Emphasis.SECONDARY) { display(parentScreen) })
            }
            PairingState.Rescan -> {
                heading("Get a new pairing code",
                    "This code expired or was replaced. Open Relay on $host for its current code.")
                page.addView(button("Scan again", Emphasis.PRIMARY, ::scanRelayQr))
                page.gap(8)
                page.addView(button("Enter a new code", Emphasis.SECONDARY) { display(parentScreen) })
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
        if (!BuildConfig.CLOUD_INTEGRATION || intent?.getStringExtra(EXTRA_OPEN) != OPEN_SPEECH_SETUP) return
        display(Screen.SETTINGS)
    }

    /** Debug builds only: `munia-preview://pair?status=…&qr=…` replays pairing screens without a Mac. */
    private fun handlePreviewLink(intent: Intent?) {
        val link = intent?.data ?: return
        if (!BuildConfig.CLOUD_INTEGRATION || link.scheme != "munia-preview") return
        if (link.host == "account") {
            display(Screen.ACCOUNT)
            return
        }
        if (link.host == "settings") {
            display(Screen.SETTINGS)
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

    private fun card(title: String?, art: CardArt? = null) = brandCard(title, art).also { page.addView(it) }

    private fun entry(placeholder: String, multiline: Boolean, initial: String = "") =
        brandEntry(placeholder, multiline, initial)

    companion object {
        /** Intent extra naming a screen to open, from the keyboard. */
        const val EXTRA_OPEN = "dev.munia.android.OPEN"
        const val OPEN_SPEECH_SETUP = "speech-setup"
        private const val MIC = 42
        private const val RELAY_QR = 43
        private const val CLOUD_NOTIFICATIONS = 44

        internal fun topLevelTabs(accountAvailable: Boolean) = Screen.entries.filter {
            it.tabTitle != null && (accountAvailable || it != Screen.ACCOUNT)
        }

        /** Restore a usable screen even when the build changed since the last launch. */
        internal fun restoreScreen(name: String?, cloudIntegration: Boolean = BuildConfig.CLOUD_INTEGRATION): Screen {
            val screen = when (name) {
                "GUIDES", "DICTATE_GUIDE", "TRANSLATE_GUIDE" -> Screen.KEYBOARD_GUIDE
                "SPEECH", "KEYBOARD_SETTINGS", "APPEARANCE" -> Screen.SETTINGS
                else -> Screen.entries.firstOrNull { it.name == name } ?: Screen.HOME
            }
            return when {
                cloudIntegration -> screen
                screen == Screen.SETTINGS || screen == Screen.ABOUT || screen == Screen.DICTIONARY -> screen
                else -> Screen.HOME
            }
        }
    }
}
