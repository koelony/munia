package dev.munia.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.animation.ValueAnimator
import android.os.Build
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Region
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.text.NoCopySpan
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.LocaleSpan
import android.text.style.SuggestionSpan
import android.text.style.UnderlineSpan
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Floating voice dictation overlay backed by an [AccessibilityService] window
 * (`TYPE_ACCESSIBILITY_OVERLAY` + `FLAG_NOT_FOCUSABLE`), letting users dictate directly over
 * an active keyboard without switching input methods.
 */
class MuniaFloatingService : AccessibilityService() {
    private enum class NoticeAction { DISMISS, REQUEST_MIC, OPEN_SETTINGS, OPEN_PLAN, OPEN_UPDATE, RETRY }

    private val stateMachine = FloatingBubbleStateMachine(FloatingBubbleState.HIDDEN)
    private val main = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private lateinit var windows: FloatingBubbleWindows
    private lateinit var prefs: SharedPreferences
    private val voicePrefs by lazy { VoicePreferences(this) }
    private lateinit var touchTracker: BubbleTouchTracker

    private var capture: Capture? = null
    private var dictation: RelayDictation? = null
    private var cancelTranslation: (() -> Unit)? = null
    private var sections: DictationSections? = null
    @Volatile private var job = 0
    private var translating = false
    private var startingFgs = false
    private var startedAt = 0L
    private var stopAt = 0L
    private var insertedAny = false
    private val result = BubbleResult()
    private data class Delivery(
        val device: RelayDevice, val section: DictationSection, val outcome: DictationResult, val origin: HealthTarget,
    )
    private val deliveries = ArrayDeque<Delivery>()
    private var readback: InsertReadback? = null
    private var readbackTask: Runnable? = null
    /** One hold-to-talk take (plan `hold-to-talk`): its quick text, and where that text shows. */
    private class Hold(
        val quick: QuickText, val field: QuickTextField?, val hosted: Boolean, val live: LiveHold?, val polish: Boolean,
    ) {
        var words = ""
        var phraseConfirmed = false
        /** Quick text on the card beside the bubble. See [cardText]. */
        var preview: CharSequence = ""
        val inField get() = field?.accepting == true
        /** What to say in place of the usual hint once the paired device gives no quick text. */
        var trouble: String? = null
        /** Parts that settled before the release. */
        var settled = 0
        var releasedAt = 0L
        var note: String? = null
    }
    private var hold: Hold? = null
    /** The take being opened started with a hold. */
    private var holdRequested = false
    /** A new hold is waiting for the last one to finish. */
    private var holdQueued = false
    private var fingerDownAt = 0L
    /** When the talking finger last moved noticeably. A finger on the move may be about to drag. */
    private var fingerMovedAt = 0L
    private var rawReason: RawDictationReason? = null
    private var hostedPolishFailure: RelayEvent.Failed? = null
    private var quotaResetAt: java.time.Instant? = null
    private var gapCount = 0
    private var firstGapFailure: RelayFailure? = null
    private var editorAnchor: BubbleEditorSnapshot? = null
    private var pendingTap: Any? = null
    private var stopHealth: (() -> Unit)? = null
    private var healthNotice: HealthNotice? = null
    private var dismissedHealthNotice: HealthNotice? = null
    private val idleHealth get() =
        healthNotice.takeIf { stateMachine.state == FloatingBubbleState.IDLE && editableFocused && !completion }
    private var waitingForConnection = false
    private val recoveredText = mutableListOf<String>()
    private var destination: BubbleDestination<AccessibilityNodeInfo>? = null
    private val inputSessions = BubbleInputSessions()
    private var inputMethodEditor: InputMethod? = null
    private var recordedInput: BubbleInputDestination<AccessibilityNodeInfo>? = null
    private var recordedMs = 0L
    private var inputWorker: ExecutorService? = null
    private var preparingInputDelivery = false
    private val refreshInputFocus = Runnable { if (prefsRegistered) refreshFocusAndVisibility() }
    private val verifyVisibleFocus = Runnable { if (overlayAttached) refreshFocusAndVisibility() }
    private var lastVisibilityDecision: Pair<Boolean, String>? = null
    private var inputConnection: () -> BubbleEditorConnection? = ::currentEditorConnection

    private var editableFocused = false
    private var imeWindowVisible = false
    private var sawFocusedNode = false
    private var focusedIsPassword = false
    private var screenOff = false

    private val dockedEdge get() = dockPosition?.edge ?: voicePrefs.floatingBubbleSide
    private var voiceMode = VoiceMode.DICTATE
    private var targetTitle: Int? = null
    private val keyboardAvoidance = BubbleKeyboardAvoidance()
    private var inputMethodPackage: String? = null
    private var previousImeInset: Int? = null
    private var dockDisplay: DockDisplay? = null
    private var dockPosition: BubblePosition? = null
    private var lastDock: DockSnapshot? = null
    private var artworkShown = false
    private var dockDeferred = false
    private var lastKeyboardState: String? = null
    private val dockFrozen get() = touching || stateMachine.isBusy
    private val readKeyboardDock = Runnable { updateDockBounds() }
    private val recheckKeyboardDock = Runnable { updateDockBounds(recheck = false) }
    private var tucked = false
    private var touching = false
    private var menuOpen = false
    /** The bubble slides to or from the place where its whole menu fits on screen. */
    private var menuMoving = false
    /** The dragged bird's centre on screen while a move is in progress; the artwork strip follows it. */
    private var dragCenterY: Float? = null
    private var completion = false
    private var recordingNote: String? = null

    private var artwork: FloatingBubbleArtwork? = null
    private var compactBubble: FrameLayout? = null
    private var wing: View? = null
    private var menu: View? = null
    private var expandedPill: LinearLayout? = null
    private var timerLabel: TextView? = null
    private var levelMeter: LevelMeter? = null
    private var targetLabel: TextView? = null
    private var statusLabel: TextView? = null
    private var detailLabel: TextView? = null
    private var quickLabel: TextView? = null
    private var pillRow: LinearLayout? = null
    private var feedbackCard: LinearLayout? = null
    private var feedbackTitle: TextView? = null
    private var feedbackAdvice: TextView? = null
    private var feedbackActions: LinearLayout? = null
    private var copyPreviewLabel: TextView? = null
    private val overlayAttached: Boolean get() = ::windows.isInitialized && windows.contains(compactBubble)

    private var noticeAction = NoticeAction.DISMISS
    private var noticeDetail = ""

    private var prefsRegistered = false
    private var copyButton: TextView? = null
    private var rawButton: TextView? = null
    private var settingsButton: TextView? = null
    private var dismissButton: TextView? = null
    private var systemObserversRegistered = false
    private val keyboardObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            updateKeyboard()
            MuniaLog.i("Bubble IME selection changed overlay=$overlayAttached")
            if (overlayAttached) updateDockBounds()
            refreshFocusAndVisibility()
        }
    }

    private val motionObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            artwork?.motionChanged()
            if (!ValueAnimator.areAnimatorsEnabled()) {
                expandedPill?.apply {
                    animate().cancel()
                    alpha = 1f
                    scaleX = 1f
                    scaleY = 1f
                    translationX = 0f
                }
            }
        }
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screenOff = intent.action == Intent.ACTION_SCREEN_OFF
            if (screenOff) {
                eventFocusedInput = null
            }
            refreshFocusAndVisibility()
        }
    }
    private val tuckRunnable = Runnable {
        if (overlayAttached && wingReady && !touching && !menuOpen) {
            tucked = true
            renderOverlay()
        }
    }
    private val completionRunnable = Runnable {
        completion = false
        if (stateMachine.isVisible) renderOverlay()
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == FloatingBubbleContract.KEY_ENABLED || key == null) {
            if (!isBubbleEnabled()) {
                eventFocusedInput = null
                editableFocused = false
                logVisibility(false, "disabled")
                cancelActiveSession(resetToIdle = false)
                hideOverlay(force = true)
            } else {
                refreshFocusAndVisibility()
            }
        }
        if (key == "appearance" || key == null) rebuildOverlayForAppearance()
        if (overlayAttached && key in DOCK_PREFERENCES) {
            tucked = false
            closeMenu("dock_changed", render = false)
            if (dockFrozen) deferDock()
            else {
                sampleDock()
                renderOverlay()
            }
        }
    }

    private val hideRunnable = Runnable {
        refreshFocusAndVisibility(deferHide = false)
    }

    private var eventFocusedInput: AccessibilityNodeInfo? = null

    private val noticeDismissRunnable = Runnable {
        if (stateMachine.dismissNotice()) {
            noticeAction = NoticeAction.DISMISS
            if (!isBubbleEnabled() || focusedIsPassword || !editableFocused) {
                hideOverlay(force = false)
            } else {
                renderOverlay()
            }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (stateMachine.state != FloatingBubbleState.RECORDING) return
            val now = SystemClock.elapsedRealtime()
            val remaining = recordingCountdownSeconds(stopAt - now)
            timerLabel?.apply {
                val enteringCountdown = remaining != null && contentDescription == null
                text = if (remaining != null) "−${clock(remaining)}"
                    else clock(((now - startedAt) / 1000).toInt().coerceAtLeast(0))
                contentDescription = remaining?.let { getString(R.string.recording_stop_hint, it) }
                if (enteringCountdown) redockOverlay()
            }
            if (now < stopAt) {
                main.postDelayed(this, 1000L - ((now - startedAt) % 1000L).coerceAtLeast(0L))
            }
        }
    }

    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            inputSessions.start(BubbleEditorIdentity(
                attribute.packageName?.takeIf { it.isNotBlank() }, attribute.fieldId, attribute.fieldName,
                attribute.inputType, attribute.imeOptions, attribute.hintText?.toString(),
            ), restarting)
            recordedInput?.observeSession(inputSessions)
            MuniaLog.i("Bubble input session started restarting=$restarting active=${inputSessions.active}")
            main.post(refreshInputFocus)
        }

        override fun onFinishInput() {
            inputSessions.finish()
            recordedInput?.observeSession(inputSessions)
            MuniaLog.i("Bubble input session finished")
            main.post(refreshInputFocus)
        }
    }.also { inputMethodEditor = it }

    private fun currentEditorConnection(): BubbleEditorConnection? {
        val connection = inputMethodEditor?.currentInputConnection ?: return null
        return object : BubbleEditorConnection {
            override fun getSurroundingText(before: Int, after: Int): BubbleSurroundingText? =
                connection.getSurroundingText(before, after, 0)?.let {
                    BubbleSurroundingText(it.text, it.selectionStart, it.selectionEnd)
                }

            override fun commitText(text: String) = connection.commitText(text, 1, null)

            override fun deleteBefore(count: Int) = connection.deleteSurroundingText(count, 0)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (!BuildConfig.CLOUD_INTEGRATION) return
        AppUpdates.refresh(this)
        windowManager = getSystemService(WindowManager::class.java)
        windows = FloatingBubbleWindows(windowManager)
        prefs = getSharedPreferences(FloatingBubbleContract.PREFS_NAME, MODE_PRIVATE)
        val slop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        touchTracker = BubbleTouchTracker(slop, maxOf(slop * 2, dp(38).toFloat()), dp(16).toFloat(), dp(88).toFloat(),
            dp(BUBBLE_TALK_CANCEL_DP).toFloat())
        if (capture == null) capture = Capture(this)
        if (!prefsRegistered) {
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
            prefsRegistered = true
        }
        if (!systemObserversRegistered) {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD), false, keyboardObserver,
            )
            contentResolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, motionObserver,
            )
            registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
                addAction(Intent.ACTION_SCREEN_ON)
            }, RECEIVER_NOT_EXPORTED)
            systemObserversRegistered = true
        }
        screenOff = !getSystemService(PowerManager::class.java).isInteractive
        updateKeyboard()
        MuniaLog.i("MuniaFloatingService connected (enabled=${isBubbleEnabled()})")
        refreshFocusAndVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !prefsRegistered || screenOff) return
        val eventType = event.eventType
        if (eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED && recordedInput == null &&
            editorAnchor == null && readback == null
        ) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // Repositioning our own windows also publishes bounds changes.
            if (windows.ownsAccessibilityWindow(event.windowId)) return
            scheduleDockUpdate()
            val focusChanges = AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or AccessibilityEvent.WINDOWS_CHANGE_FOCUSED
            val trackedChanges = focusChanges or AccessibilityEvent.WINDOWS_CHANGE_ADDED or
                AccessibilityEvent.WINDOWS_CHANGE_REMOVED or AccessibilityEvent.WINDOWS_CHANGE_LAYER
            if (event.windowChanges and trackedChanges != 0 && (overlayAttached || editableFocused)) {
                MuniaLog.i("Bubble window event changes=${event.windowChanges} " +
                    "overlay=$overlayAttached editor_eligible=$editableFocused")
            }
            if (event.windowChanges and trackedChanges != 0) scheduleFocusRefresh()
            if (recordedInput != null && event.windowChanges and focusChanges != 0) {
                getWindows().firstOrNull {
                    it.id == event.windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                        it.isActive
                }?.let { recordedInput?.observeWindow(editorWindowId(it.id), null) }
            }
            return
        } else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
        ) {
            scheduleDockUpdate()
        }
        val source = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> event.source
            else -> null
        }
        val sourceOwner = source?.packageName?.toString()
        if (sourceOwner != null && sourceOwner == inputMethodPackage) return
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) observeEditorWindowEvent(event)
        // Observe the event source before querying the current focus. Focus can already have returned
        // to the original editor, and a click can arrive before the editable node reports focus.
        val directEditorEvent = eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED
        recordedInput?.observeField(source?.fieldIdentity(requireFocus = !directEditorEvent))
        val passwordFocus = event.isPassword || source?.let(::isNodePassword) == true
        if (passwordFocus) {
            eventFocusedInput = null
            recordedInput?.invalidate("password")
            destination?.invalidate()
            editorAnchor = null
        } else if (source?.fieldIdentity() != null) {
            eventFocusedInput = source
            destination?.accepts(source.fieldIdentity())
        } else if (source != null && directEditorEvent) {
            eventFocusedInput = null
        }
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
        ) {
            val current = if (passwordFocus) null else findFocusedInputNode()
            readback?.observe(current)
            val anchor = editorAnchor
            val field = current?.fieldIdentity()
            if (anchor != null && field != null &&
                (destination?.accepts(field) != true || current.editorSnapshot() != anchor)
            ) editorAnchor = null
        }
        if (passwordFocus || event.eventType in TRACKED_EVENT_TYPES) {
            refreshFocusAndVisibility(passwordFocus = passwordFocus)
        }
    }

    override fun onInterrupt() {
        MuniaLog.i("MuniaFloatingService interrupted")
        if (stateMachine.isBusy) captureFailed(getString(R.string.floating_bubble_mic_failed))
        else cancelPendingTap()
    }

    private var overlayLocales: android.os.LocaleList? = null
    private var overlayNight = false

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val languageChanged = overlayLocales != newConfig.locales
        if (languageChanged) {
            // A pending copy contains the user's own words. Keep it through a locale change.
            when (stateMachine.state) {
                FloatingBubbleState.ERROR, FloatingBubbleState.RESULT_NOTICE -> dismissNotice()
                FloatingBubbleState.RESULT_PENDING -> noticeDetail = ""
                else -> Unit
            }
            recordingNote = null
            hold?.let { held ->
                if (held.trouble != null) held.trouble = getString(R.string.hold_to_talk_no_live_text)
                if (held.note != null) held.note = getString(R.string.hold_to_talk_kept)
            }
            if (stopHealth != null) {
                hideHealth()
                showHealth()
            }
        }
        // The bubble keeps its views while it is hidden, and people change the language or theme in another screen.
        val stale = languageChanged || overlayNight != newConfig.isNightModeActive
        overlayLocales = newConfig.locales
        overlayNight = newConfig.isNightModeActive
        if (overlayAttached || stale) rebuildOverlayForAppearance(languageChanged)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        MuniaLog.i("MuniaFloatingService unbind")
        tearDown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        MuniaLog.i("MuniaFloatingService destroy")
        tearDown()
        super.onDestroy()
    }

    private fun tearDown() {
        main.removeCallbacks(refreshInputFocus)
        inputSessions.finish()
        inputWorker?.shutdownNow()
        inputWorker = null
        eventFocusedInput = null
        main.removeCallbacks(hideRunnable)
        main.removeCallbacks(noticeDismissRunnable)
        main.removeCallbacks(tickRunnable)
        cancelActiveSession(resetToIdle = false)
        capture?.close()
        capture = null
        detachOverlay("service_stop")
        if (prefsRegistered) {
            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefsListener) }
            prefsRegistered = false
        }
        if (systemObserversRegistered) {
            contentResolver.unregisterContentObserver(keyboardObserver)
            contentResolver.unregisterContentObserver(motionObserver)
            unregisterReceiver(screenReceiver)
            systemObserversRegistered = false
        }
        editableFocused = false
        focusedIsPassword = false
        stateMachine.hide(force = true)
    }

    private fun isBubbleEnabled(): Boolean =
        prefs.getBoolean(FloatingBubbleContract.KEY_ENABLED, FloatingBubbleContract.DEFAULT_ENABLED)

    private fun themedContext(): Context =
        ContextThemeWrapper(withVoiceAppearance(), R.style.Theme_Munia)

    private fun updateKeyboard() {
        val selected = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD).orEmpty()
        val component = ComponentName.unflattenFromString(selected)
        inputMethodPackage = component?.packageName
    }

    private fun refreshFocusAndVisibility(
        passwordFocus: Boolean = false,
        deferHide: Boolean = true,
    ) {
        val blocked = when {
            screenOff -> "screen_off"
            !isBubbleEnabled() -> "disabled"
            else -> null
        }
        if (blocked != null) {
            editableFocused = false
            hideForFocus(blocked)
            return
        }

        val root = getRootInActiveWindow(0)
        val visibleWindows = getWindows().orEmpty()
        val imeVisible = visibleWindows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        if (imeWindowVisible && !imeVisible) eventFocusedInput = null
        imeWindowVisible = imeVisible
        val foreground = visibleWindows.asSequence()
            .filter { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            .filter { it.isFocused || it.isActive }
            .maxByOrNull { it.layer }
        val rootWindow = visibleWindows.firstOrNull { it.id == root?.windowId }
        val rootBlocked = rootWindow?.type?.let { it != AccessibilityWindowInfo.TYPE_APPLICATION } == true ||
            foreground?.let { it.type != AccessibilityWindowInfo.TYPE_APPLICATION || it.id != root?.windowId } == true ||
            (root != null && isKeyboardOrOverlay(root.windowId, root.packageName?.toString(), rootWindow))
        val focused = if (rootBlocked) null else findFocusedInputNode(root)
        val field = focused?.fieldIdentity()
        destination?.accepts(field)
        val wasEditable = editableFocused
        val inputEditor = inputSessions.target.editor
        val matchingInput = root != null && inputEditor?.packageName != null &&
            inputEditor.packageName == root.packageName?.toString()
        focusedIsPassword = (matchingInput && inputSessions.password) || passwordFocus || focused?.let(::isNodePassword) == true
        // Some WebViews expose an IME session but no editable accessibility node.
        // Trust that session only with a visible IME and a matching foreground app.
        val visibleInput = !rootBlocked && matchingInput && inputEditor?.inputType != InputType.TYPE_NULL &&
            focused == null && imeVisible
        editableFocused = (visibleInput || field != null) && !focusedIsPassword
        val hasFocusedNode = focused != null
        if (editableFocused != wasEditable || hasFocusedNode != sawFocusedNode) {
            sawFocusedNode = hasFocusedNode
            MuniaLog.i("Bubble focus changed eligible=$editableFocused node_focused=$hasFocusedNode " +
                "input_session=${inputSessions.active} overlay=$overlayAttached")
        }
        if (editableFocused) {
            main.removeCallbacks(hideRunnable)
            val reason = if (field != null) "editor_focused" else "ime_visible"
            logVisibility(true, reason)
            if (stateMachine.show() || !overlayAttached || !wasEditable) renderOverlay(reason)
            showHealth()
            if (!main.hasCallbacks(verifyVisibleFocus)) {
                main.postDelayed(verifyVisibleFocus, VISIBLE_FOCUS_RECHECK_MS)
            }
            return
        }
        if (focusedIsPassword) {
            eventFocusedInput = null
            hideForFocus("password")
        } else if (!deferHide || !overlayAttached) {
            hideForFocus(when {
                rootBlocked -> "non_editor_window"
                root == null -> "no_active_window"
                else -> "no_editable_focus"
            })
        } else if (!main.hasCallbacks(hideRunnable)) {
            main.postDelayed(hideRunnable, HIDE_DEBOUNCE_MS)
        }
    }

    private fun scheduleFocusRefresh() {
        if (!main.hasCallbacks(refreshInputFocus)) main.post(refreshInputFocus)
        if (overlayAttached) {
            // The window list may still describe the previous frame when the event arrives.
            main.removeCallbacks(verifyVisibleFocus)
            main.postDelayed(verifyVisibleFocus, DOCK_RECHECK_MS)
        }
    }

    private fun logVisibility(show: Boolean, reason: String) {
        val decision = show to reason
        if (lastVisibilityDecision == decision) return
        lastVisibilityDecision = decision
        MuniaLog.i("Bubble visibility show=$show reason=$reason")
    }

    private fun hideForFocus(reason: String) {
        logVisibility(false, reason)
        main.removeCallbacks(hideRunnable)
        cancelPendingTap()
        destination?.invalidate()
        recordedInput?.invalidate("focused_editor_changed")
        editorAnchor = null
        if (stateMachine.state == FloatingBubbleState.RECORDING) stopRecording()
        // Keep uninserted text available when the user returns to a text field.
        if (stateMachine.state != FloatingBubbleState.RESULT_PENDING && stateMachine.hide()) {
            main.removeCallbacks(noticeDismissRunnable)
            noticeAction = NoticeAction.DISMISS
        }
        detachOverlay(reason)
    }

    private fun editorWindowId(id: Int) = id.takeIf { it in 0 until Int.MAX_VALUE }

    private fun isKeyboardOrOverlay(windowId: Int, owner: String?, window: AccessibilityWindowInfo?): Boolean =
        (owner != null && owner == inputMethodPackage) ||
            windows.ownsAccessibilityWindow(windowId) ||
            window?.type in NON_EDITOR_WINDOWS

    private fun editorWindow(id: Int?): BubbleEditorWindow? {
        if (id == null) return null
        return getWindows().firstOrNull { it.id == id && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?.let { BubbleEditorWindow(it.id, it.title?.toString()?.takeIf(String::isNotBlank)) }
    }

    private fun observeEditorWindowEvent(event: AccessibilityEvent) {
        val take = recordedInput ?: return
        val owner = event.packageName?.toString() ?: return
        if (owner != take.owner || owner == packageName) return
        val id = editorWindowId(event.windowId) ?: return
        val window = getWindows().firstOrNull { it.id == id }
        if (isKeyboardOrOverlay(id, owner, window)) return
        if (window?.type == AccessibilityWindowInfo.TYPE_APPLICATION && window.isActive) {
            take.observeWindow(id, owner)
        }
    }

    private fun findFocusedInputNode(root: AccessibilityNodeInfo? = getRootInActiveWindow(0)): AccessibilityNodeInfo? {
        if (root == null) return null
        recordedInput?.let { take ->
            val owner = root.packageName?.toString()
            val window = getWindows().firstOrNull { it.id == root.windowId }
            if (isKeyboardOrOverlay(root.windowId, owner, window)) return null
            take.observeWindow(editorWindowId(root.windowId), owner)
        }
        fun isFocusedInRoot(node: AccessibilityNodeInfo): Boolean =
            node.windowId == root.windowId && node.packageName == root.packageName &&
                node.refresh() && node.isFocused && node.windowId == root.windowId && node.packageName == root.packageName

        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf(::isFocusedInRoot)
        // Chrome can return an unfocused container instead of its focused virtual editor.
        val editor = focused ?: eventFocusedInput?.takeIf { isFocusedInRoot(it) && it.fieldIdentity() != null }
        if (editor != eventFocusedInput) eventFocusedInput = null
        recordedInput?.let {
            it.observeField(editor?.fieldIdentity())
            if (editor?.let(::isNodePassword) == true) it.invalidate("password")
        }
        return editor
    }

    private fun AccessibilityNodeInfo.fieldIdentity(requireFocus: Boolean = true): BubbleField<AccessibilityNodeInfo>? {
        if ((requireFocus && !isFocused) || !isEditable || isNodePassword(this)) return null
        return BubbleField(windowId, packageName?.toString() ?: return null, this)
    }

    /** A partial path cannot distinguish a changed pane from an unavailable ancestor. */
    private fun AccessibilityNodeInfo.panePathTo(root: AccessibilityNodeInfo?): List<String>? {
        if (root == null) return null
        val titles = mutableListOf<String>()
        val visited = mutableSetOf(this)
        var node = this
        while (node != root) {
            val parent = node.getParent(0) ?: return null
            if (parent.windowId != root.windowId || !visited.add(parent) || !parent.refresh()) return null
            parent.paneTitle?.toString()?.let(titles::add)
            node = parent
        }
        return titles
    }

    private fun pinInputDestination(): BubbleField<AccessibilityNodeInfo>? {
        val root = getRootInActiveWindow(0)
        val field = findFocusedInputNode(root)?.fieldIdentity()
        val session = inputSessions.target
        val owner = session.packageName ?: field?.owner ?: root?.packageName?.toString()
        val windowId = (field?.window ?: root?.windowId)?.let(::editorWindowId)
        val panePath = field?.node?.panePathTo(root)
        recordedInput = BubbleInputDestination(session, field, windowId, owner, editorWindow(windowId), panePath).also {
            it.observeField(field)
        }
        return field
    }

    private fun isNodePassword(node: AccessibilityNodeInfo): Boolean =
        FloatingTextInsertion.isPasswordField(node.isPassword, node.inputType)

    private fun dispatchGesture(gesture: BubbleGestureOutcome) {
        if (gesture == BubbleGestureOutcome.TAP && idleHealth != null && dismissedHealthNotice != null) {
            dismissedHealthNotice = null
            CloudInput.setActive(this, this, true)
            MuniaLog.i("Bubble connection card reopened")
            renderOverlay("card_reopened")
            return
        }
        if (gesture == BubbleGestureOutcome.TAP && (pendingTap != null || startingFgs)) {
            cancelActiveSession(resetToIdle = true)
            return
        }
        stateMachine.action(gesture, voicePrefs.floatingBubbleTapMode, dockedEdge)?.let(::dispatchAction)
    }

    private fun dispatchAction(action: BubbleAction): Boolean {
        if (action !in stateMachine.availableActions(sections?.polishing == true)) return false
        closeMenu("action")
        when (action) {
            BubbleAction.DICTATE -> startVoice(VoiceMode.DICTATE)
            BubbleAction.TRANSLATE -> startVoice(VoiceMode.TRANSLATE)
            BubbleAction.SETTINGS -> {
                cancelPendingTap()
                destination = null
                editorAnchor = null
                openSpeechSettings()
            }
            BubbleAction.FINISH -> stopRecording()
            BubbleAction.CANCEL -> cancelActiveSession(resetToIdle = true)
            BubbleAction.USE_RAW -> sections?.useRawText()
            BubbleAction.MOVE_LEFT -> voicePrefs.floatingBubbleSide = BubbleEdge.LEFT
            BubbleAction.MOVE_RIGHT -> voicePrefs.floatingBubbleSide = BubbleEdge.RIGHT
            BubbleAction.MOVE_UP, BubbleAction.MOVE_DOWN -> {
                val display = dockDisplay ?: return false
                val dock = dockPosition ?: return false
                val y = dock.y + if (action == BubbleAction.MOVE_UP) -dp(64) else dp(64)
                saveDock(dock.edge, y, display)
                tucked = false
                renderOverlay()
            }
        }
        return true
    }

    private fun startVoice(mode: VoiceMode, held: Boolean = false) {
        if (screenOff || focusedIsPassword || pendingTap != null || stateMachine.isBusy) return
        holdRequested = held
        main.removeCallbacks(noticeDismissRunnable)
        val field = pinInputDestination()
        if (field == null && !inputSessions.active) {
            recordedInput = null
            return
        }
        val fallback = field.takeIf { inputConnection() == null }
        destination = fallback?.let(::BubbleDestination)
        editorAnchor = fallback?.node?.editorSnapshot()

        val tap = Any()
        pendingTap = tap
        RelayHealth.withSelection(this) { origin ->
            if (pendingTap !== tap) return@withSelection
            pendingTap = null
            if (screenOff || !editableFocused || !isBubbleEnabled() || !canStartInRecordedEditor()) {
                recordedInput = null
                destination = null
                editorAnchor = null
                return@withSelection
            }
            val relay = origin.device
            AppUpdates.refresh(this)
            when {
                AppUpdates.current?.required != null ->
                    showTransientError(getString(R.string.update_required_title), NoticeAction.OPEN_UPDATE)
                relay == null -> showTransientError(getString(R.string.health_choose), NoticeAction.OPEN_SETTINGS)
                !relay.isHosted && !RelayNative.available -> showTransientError(RelayFailure.UNAVAILABLE.title(this@MuniaFloatingService), NoticeAction.OPEN_SETTINGS)
                !canRecord() -> {
                    showTransientError(getString(R.string.floating_bubble_mic_required), NoticeAction.REQUEST_MIC)
                    openMicrophonePermission()
                }
                else -> startRecordingWithForegroundService(relay, mode, origin)
            }
        }
    }

    private fun canStartInRecordedEditor(): Boolean {
        return inputDeliveryRejection() == null &&
            (recordedInput?.session?.packageName != null || destination?.isValid == true)
    }

    private fun showHealth() {
        if (stopHealth != null) return
        stopHealth = RelayHealth.observe(this) { notice ->
            // A probe in progress hasn't changed the last known error.
            if (notice?.checking != true && notice?.title != dismissedHealthNotice?.title) dismissedHealthNotice = null
            if (healthNotice != notice) {
                healthNotice = notice
                if (stateMachine.state == FloatingBubbleState.IDLE && editableFocused) renderOverlay()
            }
        }
    }

    private fun hideHealth() {
        stopHealth?.invoke()
        stopHealth = null
        healthNotice = null
    }

    private fun cancelPendingTap() {
        pendingTap = null
    }

    private fun startRecordingWithForegroundService(relay: RelayDevice, mode: VoiceMode, origin: HealthTarget) {
        val token = ++job
        markHealthDismissed()
        val route = DictationRoute(this, origin) { token == job }
        waitingForConnection = false
        recoveredText.clear()
        val translation = if (mode == VoiceMode.TRANSLATE) TranslationTake(voicePrefs.target) else null
        voiceMode = mode
        targetTitle = translation?.target?.title
        completion = false
        main.removeCallbacks(completionRunnable)
        RelayHealth.voiceActive(this, true)
        startingFgs = true
        if (!stateMachine.isVisible) stateMachine.show()
        ensureOverlayViews()
        stateMachine.startRecording()
        noticeAction = NoticeAction.DISMISS
        levelMeter?.reset()
        artwork?.setInputLevel(0f)
        timerLabel?.contentDescription = null
        timerLabel?.text = clock(0)
        detailLabel?.text = getString(R.string.voice_opening)
        renderOverlay("voice_opening")

        val activeCapture = capture ?: Capture(this).also { capture = it }
        val storage = activeCapture.prepareChunkStorage()
        FloatingMicForegroundService.ensureStarted(this, onStopped = {
            if (token == job) captureFailed(getString(R.string.floating_bubble_mic_failed))
        }) { ready ->
            if (token != job) return@ensureStarted
            startingFgs = false
            if (ready && (!overlayAttached || screenOff || !getSystemService(PowerManager::class.java).isInteractive ||
                    !canStartInRecordedEditor())
            ) {
                cancelActiveSession(resetToIdle = true)
            } else if (ready && route.isCurrent()) {
                beginCapture(token, relay, route, translation, activeCapture, storage)
            } else {
                FloatingMicForegroundService.stop()
                val message = when {
                    ready -> getString(R.string.floating_bubble_route_changed)
                    !canRecord() -> getString(R.string.floating_bubble_mic_required)
                    else -> getString(R.string.floating_bubble_mic_failed)
                }
                showTransientError(message, if (ready) NoticeAction.OPEN_SETTINGS
                    else if (!canRecord()) NoticeAction.REQUEST_MIC else NoticeAction.DISMISS)
            }
        }
    }

    private fun beginCapture(
        token: Int, relay: RelayDevice, route: DictationRoute, translation: TranslationTake?,
        activeCapture: Capture, storage: java.util.concurrent.Future<Boolean>,
    ) {
        insertedAny = false
        rawReason = null
        hostedPolishFailure = null
        quotaResetAt = null
        recordingNote = null
        gapCount = 0
        firstGapFailure = null
        result.clear()
        val pipeline = if (translation != null) null else DictationSections(this, route, route::isCurrent, ::renderOverlay, {}) { section, outcome ->
            if (token == job) deliverSection(route.origin, section,
                if (outcome.rawReason == null) outcome else outcome.copy(text = readable(outcome.text)))
        }
        sections = pipeline
        var live: LiveHold? = null
        val session = RelayDictation(this, relay, dictationListener(token, relay, route, pipeline, translation), route) { piece, onEvent ->
            live?.finish(piece, onEvent)
                ?: RelayClient.transcribe(this, relay, piece.file, keepFile = true, route = route, onEvent = onEvent)
        }
        dictation = session
        recordedMs = 0
        val held = if (holdRequested) newHold(relay, route, session, activeCapture) else null
        hold = held
        live = held?.live
        activeCapture.start(
            RECORDING_LIMIT_SECONDS,
            if (held == null) Chunker(autoStop = if (voicePrefs.bubbleAutoStop) BubbleAutoStop() else null)
                else holdChunker(relay, session, held.quick, held.live),
            { piece ->
                if (token == job) {
                    recordedMs = piece.endMs
                    if (held != null && !piece.last) {
                        held.settled++
                        MuniaLog.i("Bubble hold part=${piece.index} settled audio_ms=${piece.endMs - piece.startMs}")
                    }
                    session.chunk(piece)
                } else piece.file.delete()
            },
            { started, limitSeconds ->
                if (token == job) {
                    startedAt = started
                    stopAt = started + stopAfterMillis(limitSeconds)
                    detailLabel?.text = if (translation == null) getString(R.string.floating_bubble_recording)
                        else getString(R.string.voice_translating, getString(translation.target.title))
                    redockOverlay()
                    main.removeCallbacks(tickRunnable)
                    tickRunnable.run()
                    if (held != null) {
                        // The microphone is open now, so this is the moment to speak.
                        compactBubble?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        held.quick.start()
                        touchTracker.recordingStarted(SystemClock.uptimeMillis())
                        MuniaLog.i("Bubble hold microphone finger_ms=${SystemClock.uptimeMillis() - fingerDownAt}")
                    }
                }
            },
            { peak ->
                if (token == job) {
                    levelMeter?.push(peak)
                    artwork?.setInputLevel(LevelMeter.normalize(peak))
                }
            },
            preparedStorage = storage,
            tap = live,
        ) { take ->
            if (token != job) return@start
            FloatingMicForegroundService.stop()
            main.removeCallbacks(tickRunnable)
            if (take.isSuccess) endTalk("limit")
            take.fold(
                {
                    stateMachine.stopRecording()
                    statusLabel?.setText(R.string.floating_bubble_processing)
                    renderOverlay()
                    session.recordingEnded()
                },
                { error ->
                    // Let go before the first sound arrived. That is no fault of the microphone.
                    if (held != null && held.releasedAt > 0 && held.quick.elapsed < QUIET_HOLD_MS) cancelActiveSession(resetToIdle = true)
                    else captureFailed(recordingError(error))
                },
            )
        }
    }

    private fun captureFailed(message: String) {
        ++job
        val held = hold
        keepUnconfirmedDeliveries()
        sections?.recoverUndelivered()?.forEach { section ->
            val words = readable(section.text)
            result.deliver(words) { held?.field?.holds(words) == true }
        }
        // Words that only show beside the bubble would be lost. Quick text in the field stays there.
        if (held != null && !result.pending && held.field?.inUse != true) result.deliver(held.quick.text) { false }
        endHold("failed", remove = false)
        stopVoice()
        if (result.pending) {
            noticeDetail = message
            stateMachine.finishPending()
            renderOverlay()
        } else showTransientError(message)
    }

    private fun stopVoice() {
        cancelPendingTap()
        endHold("stopped", remove = false)
        recordedInput = null
        preparingInputDelivery = false
        destination = null
        editorAnchor = null
        startingFgs = false
        translating = false
        waitingForConnection = false
        recoveredText.clear()
        main.removeCallbacks(tickRunnable)
        readbackTask?.let(main::removeCallbacks)
        readbackTask = null
        readback = null
        deliveries.clear()
        sections?.discard()
        sections = null
        dictation?.cancel()
        dictation = null
        cancelTranslation?.invoke()
        cancelTranslation = null
        capture?.discard()
        FloatingMicForegroundService.stop()
        RelayHealth.voiceActive(this, false)
    }

    private fun stopRecording() {
        if (stateMachine.state != FloatingBubbleState.RECORDING) return
        if (startingFgs) {
            // A second tap during "Opening microphone…" cancels without opening AudioRecord.
            cancelActiveSession(resetToIdle = true)
            return
        }
        main.removeCallbacks(tickRunnable)
        capture?.stop()
        endTalk("released")
        stateMachine.stopRecording()
        statusLabel?.text = getString(R.string.floating_bubble_processing)
        detailLabel?.text = getString(R.string.voice_finishing)
        renderOverlay()
    }

    /** [note] confirms the cancel beside the bubble for a moment. */
    private fun cancelActiveSession(resetToIdle: Boolean, note: String? = null) {
        val interruptedWrite = resetToIdle && (readback != null || preparingInputDelivery)
        if (interruptedWrite) keepUnconfirmedDeliveries()
        job++
        endHold("cancelled", remove = resetToIdle && !interruptedWrite)
        stopVoice()
        main.removeCallbacks(noticeDismissRunnable)
        if (interruptedWrite && result.pending) {
            stateMachine.finishPending()
            renderOverlay()
            return
        }
        clearPendingResult()
        if (resetToIdle) {
            stateMachine.cancel()
            noticeAction = NoticeAction.DISMISS
            if (isBubbleEnabled() && !focusedIsPassword && editableFocused) {
                if (note != null) {
                    stateMachine.note(note, brief = true)
                    scheduleNoticeDismiss(BRIEF_NOTICE_MS)
                }
                renderOverlay()
            } else {
                hideOverlay(force = false)
            }
        }
    }

    private fun dictationListener(
        token: Int, relay: RelayDevice, route: DictationRoute, pipeline: DictationSections?, translation: TranslationTake?,
    ) = object : RelayDictation.Listener {
        override fun connectionPending(waiting: Boolean) {
            if (token != job) return
            waitingForConnection = waiting
            if (pipeline?.polishing != true && !translating) renderOverlay()
        }

        override fun progress(done: Int, pending: Int) {
            if (token != job || pipeline?.polishing == true || translating || waitingForConnection) return
            val line = when {
                pending > 0 -> resources.getQuantityString(R.plurals.relay_parts_pending, pending, pending)
                done > 0 -> resources.getQuantityString(R.plurals.relay_parts_done, done, done)
                else -> getString(R.string.floating_bubble_recording)
            }
            detailLabel?.text = line
            redockOverlay()
        }

        override fun heard(index: Int, text: String) {
            if (token == job) hold?.quick?.heard(index, text)
        }

        override fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>) {
            if (token != job) return
            quotaResetAt = route.quotaResetAt
            val held = hold
            if (held != null) commitHold(held, checkNotNull(pipeline), text, gaps)
            else if (translation == null) checkNotNull(pipeline).add(text, gaps, last = true)
            else {
                val source = translation.accept(text, gaps.firstOrNull()?.second, last = true) ?: return
                finishTranslation(token, relay, route, translation, source)
            }
        }
    }

    private fun finishTranslation(
        token: Int, relay: RelayDevice, route: DictationRoute, translation: TranslationTake, source: String,
    ) {
        val unheard = dictation?.nothingSent == true
        dictation = null
        val failure = translation.failure
        if (failure != null || source.isBlank()) {
            val quota = failure == RelayFailure.HOSTED_QUOTA
            val message = if (quota) cloudQuotaMessage(this, route.quotaResetAt)
                else failure?.title(this@MuniaFloatingService, relay) ?: noSpeechMessage(unheard)
            showTranslationFailure(source, message, quota)
            return
        }
        if (!route.isCurrent()) {
            showTranslationFailure(source, getString(R.string.floating_bubble_route_changed))
            return
        }
        translating = true
        statusLabel?.text = getString(R.string.floating_bubble_translating, getString(translation.target.title))
        renderOverlay()
        cancelTranslation = RelayClient.translate(this, relay, source, translation.target, route) { event ->
            if (token != job) return@translate
            if (event is RelayEvent.Transcript || event is RelayEvent.Failed) cancelTranslation = null
            when (event) {
                RelayEvent.Reconnecting, RelayEvent.WaitingForConnection -> {
                    statusLabel?.setText(R.string.relay_waiting_for_connection)
                    renderOverlay()
                }
                RelayEvent.Sending -> {
                    statusLabel?.text = getString(R.string.floating_bubble_translating, getString(translation.target.title))
                    renderOverlay()
                }
                is RelayEvent.Transcript -> {
                    translating = false
                    if (event.text.isBlank()) showTranslationFailure(source, getString(R.string.floating_bubble_translate_failed))
                    else deliverSection(route.origin, DictationSection(source, emptyList(), true), DictationResult(event.text))
                }
                is RelayEvent.Failed -> {
                    translating = false
                    val quota = event.failure == RelayFailure.HOSTED_QUOTA
                    showTranslationFailure(source, if (quota) cloudQuotaMessage(this, event.quotaResetAt)
                    else if (event.failure.isHostedFailure || route.isCurrent()) event.failure.title(this@MuniaFloatingService, relay)
                        else getString(R.string.floating_bubble_route_changed), quota)
                }
                else -> Unit
            }
        }
    }

    private fun showTranslationFailure(source: String, message: String, quota: Boolean = false) {
        if (source.isBlank()) {
            showTransientError(message, if (quota && canOpenPlan) NoticeAction.OPEN_PLAN else NoticeAction.DISMISS)
        } else {
            result.deliver(source) { false }
            noticeDetail = message
            RelayHealth.voiceActive(this, false)
            stateMachine.finishPending()
            renderOverlay()
        }
    }

    private fun newHold(relay: RelayDevice, route: DictationRoute, session: RelayDictation, activeCapture: Capture): Hold {
        val take = recordedInput
        val metered = !relay.isHosted && getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
        // Without a keyboard connection the field can only be rewritten as a whole, so its quick text shows beside the bubble.
        val field = if (inputConnection() == null || take?.session?.packageName == null) null else QuickTextField(
            main, inputWorker ?: Executors.newSingleThreadExecutor().also { inputWorker = it },
            connection = { inputConnection() },
            rejection = { beforeQuery ->
                if (relay.isHosted && !RelayHealth.isSelected(route.origin)) "route_changed"
                else editorRejection(take, beforeQuery)
            },
            restarts = { inputSessions.target.restartCount },
            fieldShows = { words ->
                !focusedIsPassword && findFocusedInputNode()?.takeUnless(::isNodePassword)?.text?.contains(words.trim()) == true
            },
            blocked = { reason ->
                logDelivery("quick_text", reason)
                hold?.let { showQuickText(it, it.quick.words) }
            },
        )
        lateinit var held: Hold
        val live = if (relay.isHosted) openLiveHold(this, route) { index, words, took -> held.quick.drafted(index, words, took) }
            else null
        val quick = QuickText(
            SystemClock::elapsedRealtime,
            { wait, action ->
                val task = Runnable(action)
                main.postDelayed(task, wait)
                val cancel: () -> Unit = { main.removeCallbacks(task) }
                cancel
            },
            activeCapture::peek,
            if (relay.isHosted) null else { audio, onEvent -> RelayClient.listen(this, relay, audio.wave, route, onEvent) },
            ready = { session.idle && SystemClock.uptimeMillis() - fingerMovedAt >= FINGER_REST_MS },
            QuickTextPace(metered),
            stopped = { noQuickText(held) },
        ) { words -> showQuickText(held, words) }
        held = Hold(quick, field, relay.isHosted, live, voicePrefs.polishHold)
        MuniaLog.i("Bubble hold started route=${if (relay.isHosted) "hosted" else "paired"} field=${field != null} metered=$metered polish=${held.polish}")
        return held
    }

    /** Says so while the person is still speaking. Afterwards their words are on the way, and it no longer matters. */
    private fun noQuickText(held: Hold) {
        if (held !== hold || held.releasedAt > 0) return
        held.trouble = getString(R.string.hold_to_talk_no_live_text)
        renderOverlay()
    }

    /** Quick text goes into the field, or beside the bubble when the field cannot take it safely. What can still change shows there too. */
    private fun showQuickText(held: Hold, words: LiveWords) {
        if (held !== hold) return
        held.words = words.text
        held.field?.show(words.text)
        val preview = cardText(words, held.inField)
        val confirmed = words.text.isNotBlank() && words.settled == words.text.length
        if (preview.isEmpty() && held.preview.isEmpty() && confirmed == held.phraseConfirmed) return
        held.phraseConfirmed = confirmed
        held.preview = preview
        renderOverlay()
    }

    /** The whole hold is transcribed. If the setting says so it is polished once, as one text, and replaces the quick text. */
    private fun commitHold(
        held: Hold, pipeline: DictationSections, text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>,
    ) {
        if (gaps.isEmpty()) held.quick.complete() else held.quick.stop()
        // Where a chunk failed, its last quick text is all there is. Without polish, nobody adds punctuation later.
        val words = if (gaps.isEmpty() && held.polish) text else readable(text)
        MuniaLog.i("Bubble hold transcribed asr_ms=${SystemClock.elapsedRealtime() - held.releasedAt} gaps=${gaps.size}")
        if (words.isNotBlank()) showQuickText(held, held.quick.words.let { LiveWords(it.text) })
        pipeline.add(words, gaps, last = true, polish = held.polish)
        if (holdQueued) pipeline.useRawText()
    }

    /** The words of a hold that were not polished, with the punctuation its quick text has at the pauses. */
    private fun readable(words: String) = hold?.quick?.text?.ifBlank { null } ?: words

    private fun replaceQuickText(field: QuickTextField, delivery: Delivery) {
        val token = job
        preparingInputDelivery = true
        field.settle(delivery.outcome.text) { end ->
            if (token != job || !preparingInputDelivery) return@settle
            preparingInputDelivery = false
            // Nothing went in, so the normal delivery still applies: the field has stopped and is no longer in use.
            if (end != QuickTextEnd.UNTOUCHED) {
                logDelivery("quick_text", if (end == QuickTextEnd.WRITTEN) "replaced" else "kept")
                if (end == QuickTextEnd.KEPT) hold?.note = getString(R.string.hold_to_talk_kept)
                finishDelivery(delivery, inserted = end == QuickTextEnd.WRITTEN && delivery.outcome.text.isNotBlank())
            }
            drainDeliveries()
        }
    }

    /** The finger is still down, but the recording is over: moving it no longer cancels anything. */
    private fun endTalk(how: String) {
        val held = hold ?: return
        held.quick.stop()
        if (held.releasedAt == 0L) {
            held.releasedAt = SystemClock.elapsedRealtime()
            logHold(held, how)
        }
        if (touchTracker.talking) {
            touchTracker.cancel()
            artwork?.release()
        }
    }

    private fun logHold(held: Hold, how: String) {
        val quick = held.quick
        MuniaLog.i("Bubble hold ended how=$how recorded_ms=${quick.elapsed} " +
            "first_text_ms=${quick.firstTextMs} updates=${quick.updates} requests=${quick.requests} " +
            "failures=${quick.failures} sent_audio_ms=${quick.sentAudioMs} settled=${held.settled}")
    }

    /** Forgets the hold. With [remove], its quick text leaves the field too, if that is still safe. */
    private fun endHold(how: String, remove: Boolean) {
        val held = hold ?: return
        hold = null
        holdQueued = false
        if (held.releasedAt == 0L) logHold(held, how)
        held.quick.cancel()
        held.live?.close()
        if (remove) held.field?.remove() else held.field?.close()
    }

    /** A still hold on the bubble. Speech starts at once, or as soon as the last hold's words are safe. */
    private fun startTalk() {
        fingerMovedAt = 0L
        if (stateMachine.state == FloatingBubbleState.PROCESSING) {
            // The new words matter more than polishing the last ones.
            holdQueued = true
            sections?.useRawText()
            return
        }
        if (stateMachine.state != FloatingBubbleState.IDLE) dismissNotice()
        startVoice(VoiceMode.DICTATE, held = true)
    }

    private fun startQueuedTalk() {
        if (!holdQueued) return
        holdQueued = false
        if (!touching || !touchTracker.talking || stateMachine.state == FloatingBubbleState.RESULT_PENDING) return
        startTalk()
    }

    private fun canTalk(): Boolean = when (stateMachine.state) {
        FloatingBubbleState.IDLE, FloatingBubbleState.RESULT_NOTICE -> true
        FloatingBubbleState.ERROR -> noticeAction == NoticeAction.DISMISS
        FloatingBubbleState.PROCESSING -> hold != null
        else -> false
    }

    /** The finger left the bubble, or Android took the touch away. Words already spoken are kept. */
    private fun releaseTalk() {
        touchTracker.cancel()
        holdQueued = false
        if (pendingTap != null) {
            cancelPendingTap()
            recordedInput = null
        } else if (holdRequested) {
            stopRecording()
        }
    }

    /** Forgets the speech. False when there was none. */
    private fun forgetTalk(note: String? = null): Boolean {
        val queued = holdQueued
        holdQueued = false
        if (pendingTap == null && stateMachine.state != FloatingBubbleState.RECORDING) return queued
        cancelActiveSession(resetToIdle = true, note)
        return true
    }

    /** The finger moved away after a second of recording, which cancels it. The bubble stays, and the rest of the touch does nothing. */
    private fun cancelTalk() {
        if (forgetTalk(getString(R.string.hold_to_talk_cancelled))) compactBubble?.performHapticFeedback(HapticFeedbackConstants.REJECT)
        artwork?.release()
    }

    private fun deliverSection(origin: HealthTarget, section: DictationSection, outcome: DictationResult) {
        deliveries.addLast(Delivery(checkNotNull(origin.device), section, outcome, origin))
        drainDeliveries()
    }

    private fun drainDeliveries() {
        while (readback == null && !preparingInputDelivery && deliveries.isNotEmpty()) {
            val delivery = deliveries.first()
            val transcript = delivery.outcome.text
            val quickField = hold?.field
            if (quickField?.inUse == true) {
                replaceQuickText(quickField, delivery)
                continue
            }
            val rejection = when {
                transcript.isBlank() -> "empty"
                result.pending -> "earlier_section_pending"
                else -> inputDeliveryRejection()
            }
            if (rejection != null) {
                logDelivery("copy", rejection)
            } else {
                val connection = inputConnection()
                if (connection != null) {
                    if (recordedInput?.session?.packageName != null) {
                        commitThroughInput(connection, transcript)
                        continue
                    }
                    logDelivery("copy", "input_session_unavailable")
                } else if (writeTranscript(transcript)) continue
            }
            finishDelivery(delivery, inserted = false)
        }
    }

    private fun inputDeliveryRejection(beforeQuery: Long? = null): String? {
        // Recheck after the asynchronous spacing query as well as before it.
        val delivery = deliveries.firstOrNull()
        if (delivery?.device?.isHosted == true && !RelayHealth.isSelected(delivery.origin)) return "route_changed"
        return editorRejection(recordedInput, beforeQuery)
    }

    /** Why text must not go into the focused editor now, or null when it is still the one in [take]. */
    private fun editorRejection(take: BubbleInputDestination<AccessibilityNodeInfo>?, beforeQuery: Long?): String? {
        if (focusedIsPassword || inputSessions.password) return "password"
        val original = take ?: return "input_session_unavailable"
        val root = getRootInActiveWindow(0)
        val focused = findFocusedInputNode(root)
        if (focused?.let(::isNodePassword) == true) return "password"
        val field = focused?.fieldIdentity()
        original.observeWindowTitle(editorWindow(original.windowId))
        val rejection = original.rejection(inputSessions, field, beforeQuery)
        if (rejection != null || beforeQuery == null || !original.knowsPanePath || field == null) return rejection

        original.observePanePath(field.node.panePathTo(root))?.let { return it }
        // The ancestor lookups ran after the first focus check. Check the editor again before committing.
        val current = if (field.node.refresh() && field.node.isFocused) field.node else findFocusedInputNode()
        if (current?.let(::isNodePassword) == true) return "password"
        return original.rejection(inputSessions, current?.fieldIdentity(), beforeQuery)
    }

    private fun commitThroughInput(connection: BubbleEditorConnection, transcript: String) {
        val token = job
        val beforeQuery = inputSessions.target.restartCount
        val worker = inputWorker ?: Executors.newSingleThreadExecutor().also { inputWorker = it }
        preparingInputDelivery = true
        worker.execute {
            if (token != job) return@execute
            val context = runCatching { connection.getSurroundingText(2, 2) }.getOrNull()
            val spaced = context?.space(transcript) ?: transcript.trim()
            main.post {
                if (token != job || !preparingInputDelivery) return@post
                val delivery = deliveries.first()
                // Focus and the restart count must still agree after the asynchronous spacing query.
                // A virtual field can change without the platform replacing its input connection.
                val rejection = inputDeliveryRejection(beforeQuery)
                val current = if (rejection == null) inputConnection() else null
                fun complete(inserted: Boolean) {
                    preparingInputDelivery = false
                    finishDelivery(delivery, inserted)
                    drainDeliveries()
                }
                MuniaLog.i("Bubble input connection probe surrounding=${if (context == null) "none" else "ok"}")
                // An input connection left over from before an app switch accepts commitText and drops it, and
                // answers no surrounding-text query (WhatsApp after returning to it). Write through the focused
                // field instead; that write is checked against the field's own text.
                if (context == null && current != null && prepareFieldFallback()) {
                    preparingInputDelivery = false
                    logDelivery("input_connection", "silent_using_field")
                    if (!writeTranscript(transcript)) {
                        finishDelivery(delivery, inserted = false)
                        drainDeliveries()
                    }
                    return@post
                }
                if (current == null || runCatching { current.commitText(spaced) }.isFailure) {
                    logDelivery("copy", rejection ?: if (current == null) "connection_lost" else "commit_failed")
                    complete(false)
                    return@post
                }
                val editor = inputSessions.target
                val tail = spaced.takeLast(64)
                verifyEditorDelivery(main, worker,
                    active = { token == job && preparingInputDelivery },
                    sameEditor = { inputSessions.target == editor },
                    read = { current.getSurroundingText(tail.length, 0)?.confirms(tail) },
                ) { verified ->
                    // Some editors stop answering surrounding-text queries but still show the text.
                    val seen = verified != EditorReadback.MATCH && !focusedIsPassword &&
                        (findFocusedInputNode() ?: recordedFieldNode())?.text?.toString()?.endsWith(tail) == true
                    logDelivery("input_connection", if (seen) "committed_confirmed_field" else verified.delivery)
                    complete(verified == EditorReadback.MATCH || seen)
                }
            }
        }
    }

    /** Points the accessibility write at the focused field, when it takes ACTION_SET_TEXT. */
    private fun prepareFieldFallback(): Boolean {
        val reason = fieldFallbackRejection() ?: return true
        MuniaLog.i("Bubble field fallback unavailable reason=$reason")
        return false
    }

    private fun fieldFallbackRejection(): String? {
        // Recheck after the asynchronous spacing query as well as before it.
        val delivery = deliveries.firstOrNull()
        if (delivery?.device?.isHosted == true && !RelayHealth.isSelected(delivery.origin)) return "route_changed"
        if (focusedIsPassword) return "password"
        // The active window can be the keyboard or the bubble itself while the take's editor keeps focus.
        val focused = findFocusedInputNode()
        val node = focused ?: recordedFieldNode() ?: return "no_focused_field"
        if (focused == null) MuniaLog.i("Bubble field fallback using the take's editor")
        if (isNodePassword(node)) return "password"
        if (node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }) return "no_set_text"
        val field = node.fieldIdentity() ?: return "not_editable"
        val anchor = node.editorSnapshot() ?: return "no_snapshot"
        destination = BubbleDestination(field)
        editorAnchor = anchor
        return null
    }

    /** The editor focused when the take started, if it still has input focus. */
    private fun recordedFieldNode(): AccessibilityNodeInfo? {
        val node = recordedInput?.fieldNode ?: return null
        if (!node.refresh() || !node.isFocused || !node.isEditable || isNodePassword(node)) return null
        // A field keeps input focus inside its window after the user moves to another app.
        val otherApp = getWindows().any {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive && it.id != node.windowId
        }
        return node.takeUnless { otherApp }
    }

    private fun logDelivery(path: String, outcome: String) {
        MuniaLog.i("Floating bubble delivery: $path $outcome")
    }

    private fun keepUnconfirmedDeliveries() {
        val confirmed = readback?.matches(findFocusedInputNode()) == true
        deliveries.forEachIndexed { index, delivery ->
            if (index != 0 || !confirmed) result.deliver(delivery.outcome.text) { false }
        }
    }

    private fun finishDelivery(delivery: Delivery, inserted: Boolean) {
        deliveries.removeFirst()
        val (device, section, outcome) = delivery
        result.deliver(outcome.text) { inserted }
        if (inserted) {
            insertedAny = true
            SpeedStats(this).addDictation(
                outcome.text, transcribedMs(recordedMs, section.gaps), recordedInput?.owner,
            )
        }
        if (outcome.text.isNotBlank()) recoveredText.add(outcome.text)
        if (outcome.rawReason != null) {
            rawReason = outcome.rawReason
            hostedPolishFailure = outcome.hostedFailure
        }
        gapCount += section.gaps.size
        if (firstGapFailure == null) firstGapFailure = section.gaps.firstOrNull()?.second
        if (!section.last) {
            if (outcome.rawReason != null) recordingNote = rawDictationNotice(this, outcome.rawReason, inserted, outcome.hostedFailure)
            statusLabel?.setText(R.string.floating_bubble_processing)
            renderOverlay()
            return
        }

        val unheard = dictation?.nothingSent == true
        dictation = null
        sections = null
        recordedInput = null
        destination = null
        editorAnchor = null
        RelayHealth.voiceActive(this, false)
        val held = hold
        hold = null
        held?.live?.close()
        if (held != null && held.releasedAt > 0) MuniaLog.i("Bubble hold finished " +
            "final_ms=${SystemClock.elapsedRealtime() - held.releasedAt} inserted=$inserted")
        val gapNotice = if (gapCount > 0) resources.getQuantityString(R.plurals.floating_bubble_gaps, gapCount, gapCount)
            else null
        val rawNotice = rawReason?.let { rawDictationNotice(this, it, !result.pending, hostedPolishFailure) }
        val hostedGap = firstGapFailure?.takeIf { it.isHostedFailure }?.let {
            if (it == RelayFailure.HOSTED_QUOTA) cloudQuotaMessage(this, quotaResetAt) else it.title(this@MuniaFloatingService)
        }
        noticeDetail = listOfNotNull(gapNotice, hostedGap, rawNotice, held?.note).joinToString("\n")
        if (!result.pending && (gapCount > 0 || rawReason?.meansFailure == true)) {
            result.offerCopy(stitch(recoveredText))
        }
        // Why a take ends with a Copy card or a note even when its text went in. No text is logged.
        MuniaLog.i("Bubble take finished inserted_any=$insertedAny copy_offered=${result.pending} " +
            "gaps=$gapCount raw_reason=${rawReason?.name?.lowercase() ?: "none"} note=${noticeDetail.isNotBlank()}")
        recoveredText.clear()
        when {
            result.pending -> {
                stateMachine.finishPending()
                renderOverlay()
            }
            !insertedAny && firstGapFailure != null -> {
                val failure = checkNotNull(firstGapFailure)
                val title = if (failure == RelayFailure.HOSTED_QUOTA)
                    cloudQuotaMessage(this, quotaResetAt) else failure.title(this@MuniaFloatingService, device)
                showTransientError(title, when {
                    failure == RelayFailure.HOSTED_QUOTA && canOpenPlan -> NoticeAction.OPEN_PLAN
                    failure in setOf(RelayFailure.NOT_APPROVED, RelayFailure.HOSTED_PLAN, RelayFailure.HOSTED_QUOTA, RelayFailure.HOSTED_SIGN_IN) ->
                        NoticeAction.OPEN_SETTINGS
                    failure.hostMayReturn -> NoticeAction.RETRY
                    else -> NoticeAction.DISMISS
                })
            }
            insertedAny -> {
                stateMachine.finishInserted()
                completion = true
                main.removeCallbacks(completionRunnable)
                main.postDelayed(completionRunnable, BUBBLE_COMPLETION_MS)
                if (noticeDetail.isNotBlank()) {
                    stateMachine.note(noticeDetail)
                    scheduleNoticeDismiss(ERROR_NOTICE_MS)
                    renderOverlay()
                } else if (editableFocused && !focusedIsPassword) renderOverlay()
                else hideOverlay(force = false)
            }
            held != null && recordedMs < QUIET_HOLD_MS -> {
                // Holding the bubble for a moment without speaking is not worth an error.
                stateMachine.cancel()
                if (editableFocused && !focusedIsPassword) renderOverlay() else hideOverlay(force = false)
            }
            held != null && !unheard -> showTransientError(getString(R.string.hold_to_talk_unclear))
            else -> showTransientError(noSpeechMessage(unheard))
        }
        startQueuedTalk()
    }

    /** [unheard]: the device heard no speech and sent nothing. Otherwise the service answered without words. */
    private fun noSpeechMessage(unheard: Boolean) =
        getString(if (unheard) R.string.floating_bubble_not_heard else R.string.floating_bubble_no_speech)

    private fun AccessibilityNodeInfo.editorSnapshot(): BubbleEditorSnapshot? {
        if (fieldIdentity() == null || !hasAction(AccessibilityNodeInfo.ACTION_SET_TEXT)) return null
        val content = text
        val value = if (isShowingHintText) "" else content?.toString().orEmpty()
        if (value.isEmpty()) {
            // A rich editor can contain an image or another embedded child with no text.
            return BubbleEditorSnapshot("", 0, 0).takeIf { childCount == 0 }
        }
        if (!hasAction(AccessibilityNodeInfo.ACTION_SET_SELECTION) ||
            textSelectionStart !in 0..value.length || textSelectionEnd !in 0..value.length ||
            '\uFFFC' in value
        ) return null

        val plain = FloatingTextInsertion.supportsPlainRewrite(
            className, inputType, hasMeaningfulSpans(content),
            extras.getCharSequence("AccessibilityNodeInfo.chromeRole")?.toString(), isMultiLine, childCount,
        )
        return BubbleEditorSnapshot(value, textSelectionStart, textSelectionEnd).takeIf { plain }
    }

    private fun AccessibilityNodeInfo.hasAction(actionId: Int): Boolean = actionList.any { it.id == actionId }

    private fun hasMeaningfulSpans(content: CharSequence?): Boolean {
        if (content !is Spanned) return false
        return content.getSpans(0, content.length, Any::class.java).any { span ->
            when (span) {
                is SuggestionSpan, is LocaleSpan -> false
                is UnderlineSpan, is BackgroundColorSpan -> content.getSpanFlags(span) and Spanned.SPAN_COMPOSING == 0
                is NoCopySpan -> span is android.text.style.CharacterStyle ||
                    span is android.text.style.ParagraphStyle
                else -> span.javaClass.name != "android.text.style.SpellCheckSpan"
            }
        }
    }

    private inner class InsertReadback(
        private val field: BubbleField<AccessibilityNodeInfo>,
        private val before: BubbleEditorSnapshot,
        val edit: SpliceResult,
    ) {
        var restoreCaret = true
            private set

        private fun sameField(node: AccessibilityNodeInfo?): Boolean =
            !focusedIsPassword && node?.fieldIdentity() == field && destination?.accepts(field) == true

        fun matches(node: AccessibilityNodeInfo?): Boolean =
            sameField(node) && node?.text?.toString() == edit.fullText

        fun observe(node: AccessibilityNodeInfo?) {
            if (!sameField(node) || node == null) {
                restoreCaret = false
                return
            }
            val old = node.editorSnapshot() == before
            val after = matches(node) && node.textSelectionStart == node.textSelectionEnd &&
                node.textSelectionEnd in listOf(0, edit.fullText.length, edit.cursorPosition, -1)
            if (!old && !after) restoreCaret = false
        }
    }

    /** Starts one write. The next section waits until we have confirmed it or offered Copy. */
    private fun writeTranscript(transcript: String): Boolean {
        fun rejected(reason: String): Boolean {
            logDelivery("copy", reason)
            return false
        }
        val root = getRootInActiveWindow(0)
        val node = findFocusedInputNode(root) ?: recordedFieldNode() ?: return rejected("focus_unknown")
        val field = node.fieldIdentity() ?: return rejected("editor_not_eligible")
        if (destination?.accepts(field) != true) return rejected("field_changed")
        val original = recordedInput ?: return rejected("input_session_unavailable")
        if (original.knowsPanePath) {
            original.observePanePath(node.panePathTo(root))?.let { return rejected(it) }
            if (!node.refresh() || node.fieldIdentity() != field) return rejected("field_changed")
        }
        val anchor = editorAnchor ?: return rejected("fallback_snapshot_unavailable")
        val edit = anchor.insertion(node.editorSnapshot(), transcript) ?: return rejected("text_or_selection_changed")
        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, edit.fullText)
        }
        val accepted = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs) }.getOrDefault(false)
        MuniaLog.i("Bubble editor action set_text accepted=$accepted")
        if (!accepted) return rejected("set_text_rejected")

        val check = InsertReadback(field, anchor, edit)
        readback = check
        // Chrome can accept SET_TEXT before the updated value becomes visible to accessibility.
        val verified = findFocusedInputNode() ?: recordedFieldNode()
        if (check.matches(verified)) finishReadback(check, verified)
        else {
            val token = job
            val task = Runnable {
                if (token == job && readback === check) {
                    val latest = findFocusedInputNode() ?: recordedFieldNode()
                    check.observe(latest)
                    finishReadback(check, latest)
                    drainDeliveries()
                }
            }
            readbackTask = task
            main.postDelayed(task, 150L)
        }
        return true
    }

    private fun finishReadback(check: InsertReadback, node: AccessibilityNodeInfo?) {
        val edit = check.edit
        val inserted = node != null && check.matches(node)
        editorAnchor = null
        if (inserted && check.restoreCaret) {
            val selected = if (node.textSelectionStart == edit.cursorPosition &&
                node.textSelectionEnd == edit.cursorPosition
            ) true else if (node.hasAction(AccessibilityNodeInfo.ACTION_SET_SELECTION)) {
                val selectionArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, edit.cursorPosition)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, edit.cursorPosition)
                }
                runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectionArgs) }
                    .getOrDefault(false)
                    .also { MuniaLog.i("Bubble editor action set_selection accepted=$it") }
            } else false
            if (selected) editorAnchor = BubbleEditorSnapshot(edit.fullText, edit.cursorPosition, edit.cursorPosition)
        }
        readback = null
        readbackTask = null
        logDelivery("set_text", if (inserted) "confirmed" else "readback_unverified")
        finishDelivery(deliveries.first(), inserted)
    }

    private fun clearPendingResult() {
        result.clear()
        noticeDetail = ""
        copyPreviewLabel?.text = null
        statusLabel?.text = ""
    }

    private fun copyPendingResult() {
        if (stateMachine.state != FloatingBubbleState.RESULT_PENDING || !result.pending) return
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText("Munia", result.text)
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        val copied = runCatching { clipboard.setPrimaryClip(clip) }.isSuccess
        MuniaLog.i("Bubble copy tapped copied=$copied")
        if (copied) {
            dismissNotice()
            // Android 13+ draws its own clipboard confirmation, but it is small and some devices hide it.
            Toast.makeText(this, R.string.floating_bubble_copied, Toast.LENGTH_SHORT).show()
        } else {
            noticeDetail = getString(R.string.floating_bubble_copy_failed)
            renderOverlay()
        }
    }

    private fun showTransientError(message: String, action: NoticeAction = NoticeAction.DISMISS, advice: String = "") {
        recordedInput = null
        editorAnchor = null
        destination = null
        RelayHealth.voiceActive(this, false)
        main.removeCallbacks(noticeDismissRunnable)
        if (!stateMachine.isVisible) stateMachine.show()
        stateMachine.fail(message)
        noticeAction = action
        noticeDetail = advice
        renderOverlay()
        if (action == NoticeAction.DISMISS) scheduleNoticeDismiss(ERROR_NOTICE_MS)
    }

    private fun scheduleNoticeDismiss(delayMs: Long) {
        main.removeCallbacks(noticeDismissRunnable)
        main.postDelayed(noticeDismissRunnable, delayMs)
    }

    private fun dismissNotice() {
        if (!stateMachine.dismissNotice()) return
        clearPendingResult()
        main.removeCallbacks(noticeDismissRunnable)
        noticeAction = NoticeAction.DISMISS
        if (isBubbleEnabled() && !focusedIsPassword && editableFocused) renderOverlay()
        else hideOverlay(force = false)
    }

    private fun dismissHealthNotice(): Boolean {
        if (!markHealthDismissed()) return false
        renderOverlay("card_dismissed")
        return true
    }

    private fun markHealthDismissed(): Boolean {
        dismissedHealthNotice = idleHealth?.takeIf { it.retry } ?: return false
        MuniaLog.i("Bubble connection card dismissed")
        return true
    }

    private fun onNoticeTapped() {
        if (idleHealth?.retry == true) {
            MuniaLog.i("Bubble connection card retry")
            RelayHealth.retry(this)
            return
        }
        val action = noticeAction
        dismissNotice()
        when (action) {
            NoticeAction.REQUEST_MIC -> openMicrophonePermission()
            // Munia shows the required update over any screen.
            NoticeAction.OPEN_SETTINGS, NoticeAction.OPEN_UPDATE -> openSpeechSettings()
            NoticeAction.OPEN_PLAN -> openPlan(this)
            NoticeAction.RETRY -> RelayHealth.retry(this)
            NoticeAction.DISMISS -> Unit
        }
    }

    private fun openMicrophonePermission() {
        MuniaLog.i("Bubble activity requested cause=microphone_permission")
        runCatching {
            startActivity(
                Intent(this, MicrophonePermissionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun openSpeechSettings() {
        MuniaLog.i("Bubble activity requested cause=speech_setup")
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_OPEN, MainActivity.OPEN_SPEECH_SETUP)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
        }
    }

    private fun ensureOverlayViews() {
        if (compactBubble != null) return
        overlayLocales = resources.configuration.locales
        overlayNight = resources.configuration.isNightModeActive
        val ui = themedContext()
        val colors = ui.brand
        artwork = FloatingBubbleArtwork(ui).apply {
            setOnApplyWindowInsetsListener { _, insets ->
                // Insets signal a change. Only a spanning IME touch region can obscure the bubble.
                val bottom = insets.getInsets(WindowInsets.Type.ime()).bottom
                if (previousImeInset != bottom) {
                    previousImeInset = bottom
                    scheduleDockUpdate()
                    scheduleFocusRefresh()
                }
                insets
            }
        }
        compactBubble = FrameLayout(ui).apply {
            contentDescription = getString(R.string.floating_bubble_description)
            accessibilityDelegate = bubbleAccessibility
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnClickListener { dispatchGesture(BubbleGestureOutcome.TAP) }
            setOnTouchListener(bubbleTouchListener())
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
            }
        }
        wing = View(ui).apply {
            // Screen readers already have every menu action and move on the bubble itself.
            inaccessibleDecoration()
            setOnTouchListener(bubbleTouchListener())
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
            }
        }
        menu = View(ui).apply {
            inaccessibleDecoration()
            setOnTouchListener(menuTouchListener())
        }
        val timer = ui.label(clock(0), 13f, colors.ink, strong = true).apply {
            fontFeatureSettings = "tnum"
            isSingleLine = true
            minWidth = ui.dp(32)
        }
        val meter = LevelMeter(ui, bars = 9)
        val target = ui.label("", 12f, colors.soft).apply { maxLines = 2 }
        val status = ui.label("", 13f, colors.ink, strong = true).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val detail = ui.label("", 12f, colors.soft).apply { maxLines = 4 }
        val quick = ui.label("", 14f, colors.ink).apply {
            maxLines = QUICK_LINES
            keepPrivate()
        }
        val raw = ui.control(getString(R.string.relay_use_raw_text), Color.TRANSPARENT, colors.slate) {
            dispatchAction(BubbleAction.USE_RAW)
        }.apply {
            textSize = 13f
            includeFontPadding = false
            setPadding(ui.dp(8), 0, 0, 0)
            setOnTouchListener(bubbleTouchListener())
        }
        val primaryRow = ui.row().apply {
            setBaselineAligned(false)
            addView(meter, LinearLayout.LayoutParams(ui.dp(48), ui.dp(17)).apply { marginEnd = ui.dp(8) })
            addView(timer, LinearLayout.LayoutParams(-2, -2))
            addView(target, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(6) })
            addView(status, LinearLayout.LayoutParams(-2, -2))
            addView(raw, LinearLayout.LayoutParams(-2, -2))
        }

        val title = ui.label("", 14f, colors.ink, strong = true).apply {
            isAccessibilityHeading = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val preview = ui.label("", 14f, colors.ink).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            keepPrivate()
        }
        val advice = ui.label("", 13f, colors.soft)
        val copy = ui.button(getString(R.string.copy_text), Emphasis.SECONDARY, ::copyPendingResult)
        val settings = ui.button(getString(R.string.voice_open_setup), Emphasis.PRIMARY, ::onNoticeTapped)
        val dismiss = ui.button(getString(R.string.floating_bubble_dismiss), Emphasis.SEGMENT) {
            if (!dismissHealthNotice()) dismissNotice()
        }
        val actions = ui.column().apply {
            addView(settings, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(12) })
            addView(dismiss, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(4) })
        }
        val card = ui.brandCard().apply {
            fun addRow(view: View, gap: Int) {
                addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(gap) })
            }
            addRow(title, 0)
            addRow(preview, 8)
            addRow(advice, 8)
            addRow(copy, 12)
            addRow(actions, 0)
        }

        copyButton = copy
        rawButton = raw
        settingsButton = settings
        dismissButton = dismiss
        feedbackTitle = title
        copyPreviewLabel = preview
        feedbackAdvice = advice
        feedbackActions = actions
        feedbackCard = card
        pillRow = primaryRow
        expandedPill = ui.column().apply {
            gravity = Gravity.CENTER_VERTICAL
            // The recording controls must contribute their own width even for a two-character draft.
            addView(primaryRow, LinearLayout.LayoutParams(-2, -2))
            addView(quick)
            addView(detail, LinearLayout.LayoutParams(-2, -2))
            addView(card)
            accessibilityDelegate = bubbleAccessibility
            setOnClickListener { dispatchGesture(BubbleGestureOutcome.TAP) }
            setOnTouchListener(bubbleTouchListener())
        }
        timerLabel = timer
        levelMeter = meter
        targetLabel = target
        statusLabel = status
        detailLabel = detail
        quickLabel = quick
    }

    /** Keeps dictated words in the overlay away from content capture and other accessibility services. */
    private fun View.keepPrivate() {
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO
        if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
    }

    private fun rebuildOverlayForAppearance(languageChanged: Boolean = false) {
        val wasVisible = stateMachine.isVisible && overlayAttached
        val status = statusLabel?.text.takeUnless { languageChanged }
        val detail = detailLabel?.text.takeUnless { languageChanged }
        val timer = timerLabel?.text
        detachOverlay("appearance")
        artwork = null
        compactBubble = null
        wing = null
        menu = null
        expandedPill = null
        if (wasVisible) {
            ensureOverlayViews()
            statusLabel?.text = status
            detailLabel?.text = detail
            timerLabel?.text = timer ?: clock(0)
            renderOverlay()
        }
    }

    private fun renderOverlay() = renderOverlay("ui_update")

    private fun renderOverlay(reason: String) {
        // The focus check owns detachment. A paint requested by the mic or card during
        // the focus debounce should leave the existing windows in place.
        if (screenOff || !editableFocused || !stateMachine.isVisible) return
        ensureOverlayViews()
        val bubble = checkNotNull(compactBubble)
        val scene = checkNotNull(artwork)
        if (dockDisplay == null || (dockDeferred && !dockFrozen)) sampleDock()
        if (dockFrozen && !dockDeferred) deferDock()
        val bounds = checkNotNull(dockDisplay).bounds
        if (menuOpen && !wingReady) closeMenu("state_changed", render = false)
        val dock = checkNotNull(dockPosition).let { if (menuOpen) it.copy(y = menuY(bounds, it.y)) else it }
        val cx = dockCenterX(bounds, dock.edge)
        val cy = dock.y + bounds.bubbleHeight / 2f
        val state = stateMachine.state
        val pose = when {
            state == FloatingBubbleState.ERROR -> BubblePose.ERROR
            completion -> BubblePose.DONE
            state == FloatingBubbleState.PROCESSING -> BubblePose.WORKING
            state == FloatingBubbleState.RECORDING -> BubblePose.RECORDING
            else -> BubblePose.IDLE
        }
        val returning = !overlayAttached && artworkShown
        placeArtwork(scene, bounds, dragCenterY ?: cy, reason)
        if (!touching) placeBubble(bounds, dock, bubble, scene, returning, reason)
        artworkShown = artworkShown || windows.contains(scene)
        val alert = dismissedHealthNotice.takeIf { idleHealth != null }
        scene.stage(pose, voiceMode, connectionAlert = alert != null)
        if (!touching) scene.showMenu(menuOpen)
        val description = alert?.let {
            getString(R.string.floating_bubble_connection_description, it.title.replaceFirstChar { char -> char.lowercase() })
        } ?: getString(R.string.floating_bubble_description)
        if (bubble.contentDescription != description) bubble.contentDescription = description
        bubble.keepScreenOn = state == FloatingBubbleState.RECORDING
        renderPill(bounds, cx, cy, reason)
        if (wingReady && !touching && !menuOpen && !tucked) {
            if (!main.hasCallbacks(tuckRunnable)) main.postDelayed(tuckRunnable, BUBBLE_IDLE_TUCK_MS)
        } else main.removeCallbacks(tuckRunnable)
    }

    private fun placeArtwork(scene: FloatingBubbleArtwork, bounds: BubbleBounds, cy: Float, reason: String) {
        // The bird and its swipe hints fit inside a strip of fixed height centred on the bird. A drag
        // moves the strip with the bird and never resizes it: after a resize, Android can show the
        // previous frame in the new window for a moment, so the bird slid in from above or below.
        val height = minOf(dp(240), bounds.screenHeight)
        val top = (cy.roundToInt() - height / 2).coerceIn(0, bounds.screenHeight - height)
        windows.place(scene, 0, top, -1, height, "artwork", reason, touchable = false)
    }

    private fun renderPill(bounds: BubbleBounds, cx: Float, cy: Float, reason: String) {
        val pill = checkNotNull(expandedPill)
        val connection = idleHealth.takeIf { dismissedHealthNotice == null }
        if (menuOpen || !stateMachine.isExpanded && connection == null) {
            windows.remove(pill, if (reason == "card_dismissed") reason else "card_closed")
            return
        }
        val ui = pill.context
        val colors = ui.brand
        val state = stateMachine.state
        val recording = state == FloatingBubbleState.RECORDING
        val working = state == FloatingBubbleState.PROCESSING
        val copy = state == FloatingBubbleState.RESULT_PENDING
        val error = state == FloatingBubbleState.ERROR
        val card = error || copy || state == FloatingBubbleState.RESULT_NOTICE || connection != null
        val settings = error && noticeAction != NoticeAction.DISMISS || connection?.retry == true
        val polishing = sections?.polishing == true
        val raw = working && polishing
        val showDetail = when {
            recording && startingFgs -> getString(R.string.voice_opening)
            recording && polishing -> getString(R.string.relay_polishing_section)
            recording && waitingForConnection -> getString(R.string.relay_waiting_for_connection)
            recording && touchTracker.talking -> hold?.trouble ?: getString(
                if (hold?.phraseConfirmed == true) R.string.hold_phrase_confirmed else R.string.hold_to_talk_hint
            )
            recording -> recordingNote.orEmpty()
            else -> ""
        }
        val status = when {
            working && polishing -> getString(R.string.relay_polishing)
            working && waitingForConnection -> getString(R.string.relay_waiting_for_connection)
            working && statusLabel?.text == getString(R.string.relay_waiting_for_connection) && !translating ->
                getString(R.string.floating_bubble_processing)
            working && translating && targetTitle != null ->
                getString(R.string.floating_bubble_translating, getString(checkNotNull(targetTitle)))
            working -> statusLabel?.text?.takeIf { it.isNotBlank() }?.toString()
                ?: getString(R.string.floating_bubble_processing)
            else -> ""
        }

        val recordingActive = recording && !startingFgs
        timerLabel?.visibility = if (recordingActive) View.VISIBLE else View.GONE
        levelMeter?.apply {
            visibility = if (recordingActive) View.VISIBLE else View.GONE
            setLevelColor(if (voiceMode == VoiceMode.DICTATE) colors.red else colors.slate)
        }
        targetLabel?.apply {
            val title = targetTitle
            visibility = if (recordingActive && title != null) View.VISIBLE else View.GONE
            text = if (recordingActive) title?.let { getString(R.string.floating_bubble_target, getString(it)) } else null
        }
        statusLabel?.apply {
            visibility = if (working) View.VISIBLE else View.GONE
            if (working && text.toString() != status) text = status
        }
        detailLabel?.apply {
            visibility = if (showDetail.isBlank()) View.GONE else View.VISIBLE
            text = showDetail
        }

        quickLabel?.apply {
            val held = hold.takeIf { stateMachine.isBusy && !focusedIsPassword && !inputSessions.password }
            val inField = held?.inField == true
            // Beside the field, one line is enough. It keeps its place at a pause, so the card doesn't jump.
            if (isSingleLine != inField) {
                isSingleLine = inField
                if (!inField) maxLines = QUICK_LINES
                ellipsize = if (inField) TextUtils.TruncateAt.START else null
                layoutParams = layoutParams.apply { width = if (inField) -1 else -2 }
            }
            val words = held?.preview?.takeUnless { inField && !recording } ?: ""
            val stays = words.isEmpty() && inField && recording && visibility != View.GONE
            text = words
            visibility = if (stays) View.INVISIBLE else if (words.isEmpty()) View.GONE else View.VISIBLE
        }

        val gap = dp(11) + bubbleDiameter() / 2f
        val inwardEnd = if (dockedEdge == BubbleEdge.RIGHT) cx - gap else bounds.screenWidth - cx - gap
        val maxWidth = (inwardEnd.roundToInt() - dp(12)).coerceAtLeast(dp(48))
        val widthLimit = if (card) minOf(maxWidth, dp(216)) else maxWidth
        val padding = if (card) 0 else ui.dp(12)

        renderFeedbackCard(card, copy, error, settings, connection)
        layoutFeedbackActions(connection?.retry == true, widthLimit)
        rawButton?.visibility = if (raw) View.VISIBLE else View.GONE
        val wrapPolish = raw && !polishFitsInline(widthLimit - padding * 2)
        pillRow?.apply {
            visibility = if (recordingActive || working) View.VISIBLE else View.GONE
            orientation = if (wrapPolish) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (wrapPolish) Gravity.START else Gravity.CENTER_VERTICAL
            rawButton?.setPaddingRelative(if (wrapPolish) 0 else ui.dp(8), 0, 0, 0)
        }

        pill.isClickable = recording
        pill.isScreenReaderFocusable = stateMachine.isBusy
        pill.minimumHeight = if (card) 0 else ui.dp(38)
        pill.gravity = Gravity.CENTER_VERTICAL
        pill.background = if (card) null else ui.rounded(colors.surface, 19, colors.cardEdge)
        pill.elevation = if (card) 0f else ui.dp(6).toFloat()
        val verticalPadding = if (card || (raw && !wrapPolish)) 0 else ui.dp(6)
        // Quick text sits below the row, so it needs its own space above the edge.
        val bottomPadding = if (quickLabel?.visibility != View.GONE) ui.dp(8) else verticalPadding
        pill.setPadding(padding, verticalPadding, padding, bottomPadding)
        pill.measure(
            View.MeasureSpec.makeMeasureSpec(widthLimit, if (card) View.MeasureSpec.EXACTLY else View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(bounds.screenHeight, View.MeasureSpec.AT_MOST),
        )
        val entering = !windows.contains(pill)
        placePill(bounds, cx, cy, pill, touchable = stateMachine.isExpanded || settings, reason)
        if (entering && ValueAnimator.areAnimatorsEnabled()) {
            pill.pivotX = if (dockedEdge == BubbleEdge.RIGHT) pill.measuredWidth.toFloat() else 0f
            pill.pivotY = pill.measuredHeight / 2f
            pill.alpha = 0f
            pill.scaleX = .86f
            pill.scaleY = .86f
            pill.translationX = dockedEdge.outward * dp(16).toFloat()
            pill.animate().alpha(1f).scaleX(1f).scaleY(1f).translationX(0f).setDuration(200).start()
        }
    }

    private fun placePill(bounds: BubbleBounds, cx: Float, cy: Float, pill: View, touchable: Boolean, reason: String) {
        val gap = dp(11) + bubbleDiameter() / 2f
        val x = if (dockedEdge == BubbleEdge.RIGHT) cx - gap - pill.measuredWidth else cx + gap
        val bottom = keyboardAvoidance.bottomLimit?.let { minOf(bounds.usableBottom, it + dp(BUBBLE_KEYBOARD_MARGIN_DP)) }
            ?: bounds.usableBottom
        val y = (cy - pill.measuredHeight / 2).roundToInt()
            .coerceIn(bounds.safeTop, (bottom - pill.measuredHeight).coerceAtLeast(bounds.safeTop))
        windows.place(pill, x.roundToInt(), y, pill.measuredWidth, pill.measuredHeight, "card", reason, touchable)
    }

    private fun placeBubble(
        bounds: BubbleBounds, dock: BubblePosition, bubble: View, scene: FloatingBubbleArtwork,
        returning: Boolean, reason: String,
    ) {
        scene.showAt(dockCenterX(bounds, dock.edge), dock.y + bounds.bubbleHeight / 2f,
            voicePrefs.floatingBubbleSize, dock.edge, tucked, immediate = returning, immediateY = !menuMoving)
        menuMoving = false
        // Added first, so the bubble's own window stays above it and keeps every touch on the circle.
        placeWing(bounds, dock, reason)
        windows.place(bubble, bubbleHitX(dock, tuckOffset(bounds)), dock.y, bounds.bubbleWidth, bounds.bubbleHeight,
            "control", reason, allowOffscreen = true)
        placeMenu(bounds, dock, reason)
    }

    /** The wing is out only while the bubble rests, so nothing covers the recording or its controls. */
    private val wingReady: Boolean
        get() = stateMachine.state == FloatingBubbleState.IDLE && !completion && pendingTap == null && !startingFgs

    private fun placeWing(bounds: BubbleBounds, dock: BubblePosition, reason: String) {
        val area = BubbleWing.area(voicePrefs.floatingBubbleSize.toFloat(), tucked)
        val density = resources.displayMetrics.density
        val cx = bubbleHitX(dock, tuckOffset(bounds)) + bounds.bubbleWidth / 2f
        val cy = dock.y + bounds.bubbleHeight / 2f
        val side = ((area.outer - area.inner) * density).roundToInt()
        val left = if (dock.edge == BubbleEdge.RIGHT) cx + area.inner * density else cx - area.outer * density
        windows.place(checkNotNull(wing), left.roundToInt(), (cy + area.top * density).roundToInt(), side, side,
            "wing", reason, touchable = wingReady && !menuOpen, allowOffscreen = true)
    }

    private fun placeMenu(bounds: BubbleBounds, dock: BubblePosition, reason: String) {
        val view = checkNotNull(menu)
        if (!menuOpen) {
            windows.remove(view, "menu_closed")
            return
        }
        val reach = menuReach()
        val cx = dockCenterX(bounds, dock.edge).roundToInt()
        val outward = (bubbleDiameter() / 2f).roundToInt() + bounds.horizontalMargin
        windows.place(view, cx - if (dock.edge == BubbleEdge.RIGHT) reach else outward,
            dock.y + bounds.bubbleHeight / 2 - reach, reach + outward, reach * 2, "menu", reason,
            allowOffscreen = true, watchOutside = true)
    }

    private fun menuReach() =
        (BubbleMenu.reach(voicePrefs.floatingBubbleSize.toFloat()) * resources.displayMetrics.density).roundToInt()

    /** Moves a bubble near the top or bottom just far enough for its whole menu. */
    private fun menuY(bounds: BubbleBounds, y: Int): Int {
        val half = bounds.bubbleHeight / 2
        val first = bounds.minY + menuReach() - half
        val last = bounds.usableBottom - menuReach() - half
        return if (first <= last) y.coerceIn(first, last) else y
    }

    private fun openMenu() {
        if (!overlayAttached || menuOpen || !wingReady) return
        MuniaLog.i("Bubble menu opened tucked=$tucked")
        menuOpen = true
        menuMoving = true
        tucked = false
    }

    private fun closeMenu(cause: String, render: Boolean = true) {
        if (!menuOpen) return
        MuniaLog.i("Bubble menu closed cause=$cause")
        menuOpen = false
        menuMoving = true
        if (render && overlayAttached) renderOverlay("menu_closed")
    }

    private fun menuTouchListener(): View.OnTouchListener {
        var picked: BubbleAction? = null
        var pressed = false
        return View.OnTouchListener { view, event ->
            fun actionAt(): BubbleAction? {
                val density = resources.displayMetrics.density
                val reach = menuReach()
                val inward = if (dockedEdge == BubbleEdge.RIGHT) reach - event.x else event.x - (view.width - reach)
                return BubbleMenu.action(inward / density, (event.y - reach) / density,
                    voicePrefs.floatingBubbleSize.toFloat())
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> closeMenu("outside")
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> if (menuOpen) {
                    val next = actionAt()
                    if (next != null && (next != picked || !pressed)) {
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    pressed = true
                    picked = next
                    artwork?.showMenu(true, next)
                }
                MotionEvent.ACTION_UP -> {
                    val action = actionAt().takeIf { pressed && menuOpen }
                    pressed = false
                    picked = null
                    if (action == null) closeMenu("dismissed") else dispatchAction(action)
                }
                MotionEvent.ACTION_CANCEL -> {
                    pressed = false
                    picked = null
                    if (menuOpen) artwork?.showMenu(true)
                }
            }
            true
        }
    }

    private fun tuckOffset(bounds: BubbleBounds): Int =
        if (tucked) (bounds.visibleSize * BUBBLE_TUCK_FRACTION).roundToInt() else 0

    private fun polishFitsInline(availableWidth: Int): Boolean {
        val status = checkNotNull(statusLabel)
        val raw = checkNotNull(rawButton)
        raw.setPaddingRelative(dp(8), 0, 0, 0)
        val natural = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        status.measure(natural, natural)
        raw.measure(natural, natural)
        return status.measuredWidth + raw.measuredWidth <= availableWidth
    }

    private fun renderFeedbackCard(card: Boolean, copy: Boolean, error: Boolean, settings: Boolean, connection: HealthNotice?) {
        feedbackCard?.visibility = if (card) View.VISIBLE else View.GONE
        feedbackTitle?.apply {
            text = when {
                copy && result.inserted -> getString(R.string.floating_bubble_copy_inserted)
                copy -> getString(R.string.floating_bubble_copy_ready)
                else -> connection?.title ?: stateMachine.statusMessage.orEmpty()
            }
            setTextColor(if (error) context.brand.redText else context.brand.ink)
        }
        feedbackAdvice?.apply {
            val advice = noticeDetail.takeIf { error || copy } ?: connection?.advice.orEmpty()
            text = advice
            visibility = if (advice.isBlank()) View.GONE else View.VISIBLE
        }
        copyPreviewLabel?.apply {
            // Recheck focus before exposing any pending text in the overlay.
            val focused = if (copy) findFocusedInputNode() else null
            val show = copy && !focusedIsPassword && !inputSessions.password &&
                focused?.let(::isNodePassword) != true && (inputSessions.active || focused?.fieldIdentity() != null)
            text = if (show) result.text else null
            visibility = if (show) View.VISIBLE else View.GONE
        }
        copyButton?.visibility = if (copy) View.VISIBLE else View.GONE
        settingsButton?.apply {
            visibility = if (settings) View.VISIBLE else View.GONE
            setText(when {
                connection?.retry == true || noticeAction == NoticeAction.RETRY -> R.string.relay_retry
                noticeAction == NoticeAction.REQUEST_MIC -> R.string.floating_settings_allow_mic
                noticeAction == NoticeAction.OPEN_PLAN -> R.string.hosted_quota_upgrade_action
                noticeAction == NoticeAction.OPEN_UPDATE -> R.string.update_now
                else -> R.string.voice_open_setup
            })
        }
        dismissButton?.visibility = if (copy || settings) View.VISIBLE else View.GONE
    }

    private fun layoutFeedbackActions(retry: Boolean, width: Int) {
        val row = checkNotNull(feedbackActions)
        val primary = checkNotNull(settingsButton)
        val dismiss = checkNotNull(dismissButton)
        val card = checkNotNull(feedbackCard)
        val gap = dp(4)
        val availableWidth = width - card.paddingLeft - card.paddingRight
        fun textWidth(button: TextView) =
            button.paint.measureText(button.text.toString()) + button.paddingLeft + button.paddingRight
        val buttonsFit = retry && textWidth(primary) + textWidth(dismiss) <= availableWidth - gap
        val orientation = if (buttonsFit) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (row.orientation == orientation) return
        row.orientation = orientation
        primary.layoutParams = LinearLayout.LayoutParams(if (buttonsFit) 0 else -1, -2, if (buttonsFit) 1f else 0f)
            .apply { topMargin = dp(12) }
        dismiss.layoutParams = LinearLayout.LayoutParams(if (buttonsFit) -2 else -1, -2).apply {
            topMargin = if (buttonsFit) dp(12) else gap
            if (buttonsFit) marginStart = gap
        }
    }

    private fun hideOverlay(force: Boolean) {
        if (!force && main.hasCallbacks(hideRunnable)) return
        if (!stateMachine.hide(force = force) && !force) return
        hideHealth()
        main.removeCallbacks(noticeDismissRunnable)
        noticeAction = NoticeAction.DISMISS
        if (force) {
            detachOverlay("disabled")
            return
        }
        clearOverlayControls("ui_hidden")
        artwork?.hide { windows.remove(artwork, "ui_hidden") }
    }

    private fun clearOverlayControls(reason: String) {
        main.removeCallbacks(verifyVisibleFocus)
        main.removeCallbacks(readKeyboardDock)
        main.removeCallbacks(recheckKeyboardDock)
        keyboardAvoidance.clear()
        previousImeInset = null
        lastKeyboardState = null
        dockDisplay = null
        dockPosition = null
        dockDeferred = false
        main.removeCallbacks(tuckRunnable)
        main.removeCallbacks(completionRunnable)
        completion = false
        touching = false
        menuOpen = false
        menuMoving = false
        artwork?.showMenu(false)
        dragCenterY = null
        if (::touchTracker.isInitialized) touchTracker.cancel()
        copyPreviewLabel?.text = null
        copyPreviewLabel?.visibility = View.GONE
        quickLabel?.text = null
        if (::windows.isInitialized) {
            windows.remove(compactBubble, reason)
            windows.remove(wing, reason)
            windows.remove(menu, reason)
            expandedPill?.animate()?.cancel()
            windows.remove(expandedPill, reason)
        }
    }

    private fun detachOverlay(reason: String) {
        hideHealth()
        clearOverlayControls(reason)
        artwork?.dispose()
        if (::windows.isInitialized) windows.remove(artwork, reason)
    }

    private data class DockDisplay(val frame: Rect, val bounds: BubbleBounds, val orientation: Int)
    private data class DockSnapshot(val display: DockDisplay, val base: BubblePosition, val position: BubblePosition)

    private fun readDockDisplay(): DockDisplay {
        val metrics = windowManager.currentWindowMetrics
        val screen = metrics.bounds
        val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        val sideBars = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout(),
        )
        val touch = dp(bubbleTouchDp(voicePrefs.floatingBubbleSize))
        val bounds = BubbleBounds(screen.width(), screen.height(), touch, touch,
            horizontalMargin = (bubbleDiameter() * BubbleWing.MARGIN).roundToInt(),
            safeTop = bars.top, safeBottom = sideBars.bottom, safeLeft = sideBars.left, safeRight = sideBars.right,
            visibleSize = dp(voicePrefs.floatingBubbleSize))
        val orientation = if (screen.width() > screen.height()) Configuration.ORIENTATION_LANDSCAPE
            else Configuration.ORIENTATION_PORTRAIT
        return DockDisplay(screen, bounds, orientation)
    }

    private fun readKeyboard(display: DockDisplay): BubbleKeyboard {
        val windows = getWindows().orEmpty()
        val ime = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        if (ime == null) {
            // An empty window list may be a temporary accessibility snapshot.
            return if (windows.any { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }) BubbleKeyboard.Clear
                else BubbleKeyboard.Unknown
        }
        val region = Region()
        ime.getRegionInScreen(region)
        return keyboardAtBottom(region, display.frame, display.bounds, dp(BUBBLE_KEYBOARD_MARGIN_DP))
    }

    private fun scheduleDockUpdate() {
        if (overlayAttached && !main.hasCallbacks(readKeyboardDock)) main.post(readKeyboardDock)
    }

    private fun deferDock() {
        dockDeferred = true
        keyboardAvoidance.pause()
        main.removeCallbacks(recheckKeyboardDock)
    }

    private fun updateDockBounds(recheck: Boolean = true) {
        if (!overlayAttached) return
        if (dockFrozen) {
            deferDock()
            return
        }
        if (sampleDock(recheck)) renderOverlay()
    }

    private fun sampleDock(recheck: Boolean = true): Boolean {
        val display = readDockDisplay()
        val previous = dockDisplay
        if (previous != null && (previous.orientation != display.orientation || previous.frame != display.frame)) {
            keyboardAvoidance.clear()
        }
        val bounds = display.bounds
        val base = BubbleGeometry.dock(bounds, voicePrefs.floatingBubbleSide,
            voicePrefs.floatingBubbleBottomFraction(display.orientation))
        val keyboard = readKeyboard(display)
        val delay = keyboardAvoidance.observe(keyboard, base.y + bounds.visualBottomOffset,
            dp(BUBBLE_KEYBOARD_MARGIN_DP), SystemClock.uptimeMillis())
        main.removeCallbacks(recheckKeyboardDock)
        // A window or inset event can arrive before getWindows() reflects it.
        val recheckDelay = delay ?: DOCK_RECHECK_MS.takeIf { recheck }
        if (recheckDelay != null) main.postDelayed(recheckKeyboardDock, recheckDelay)
        val saved = lastDock?.takeIf { keyboard == BubbleKeyboard.Unknown && it.display == display && it.base == base }
        val next = saved?.position ?: BubbleGeometry.avoidingKeyboard(base, bounds, keyboardAvoidance.bottomLimit)
        lastDock = DockSnapshot(display, base, next)
        val changed = previous != display || dockPosition != next
        val keyboardState = when (keyboard) {
            is BubbleKeyboard.Bottom -> "bottom"
            BubbleKeyboard.Clear -> "clear"
            BubbleKeyboard.Unknown -> "unknown"
        }
        if (keyboardState != lastKeyboardState || changed) {
            MuniaLog.i("Bubble IME dock sample keyboard=$keyboardState layout_changed=$changed")
            lastKeyboardState = keyboardState
        }
        dockDisplay = display
        dockPosition = next
        dockDeferred = false
        return changed
    }

    private fun bubbleDiameter(): Float = voicePrefs.floatingBubbleSize * resources.displayMetrics.density

    private fun dockCenterX(bounds: BubbleBounds, edge: BubbleEdge) =
        BubbleGeometry.centerX(bounds, edge, bubbleDiameter())

    private fun saveDock(edge: BubbleEdge, y: Int, display: DockDisplay) {
        voicePrefs.saveFloatingBubbleDock(edge, display.orientation, BubbleGeometry.bottomFraction(display.bounds, y))
    }

    private fun redockOverlay() {
        if (overlayAttached && (!touching || touchTracker.talking)) renderOverlay()
    }

    private fun bubbleTouchListener(): View.OnTouchListener {
        var initialState = FloatingBubbleState.HIDDEN
        var openingOnDown = false
        var onWing = false
        var previousPick = BubbleGestureOutcome.NONE
        var lastX = 0f
        var lastY = 0f
        var dragBounds: BubbleBounds? = null
        fun lift() {
            artwork?.lift()
            if (onWing) artwork?.holdWing(carrying = true)
            compactBubble?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        fun follow(position: Pair<Int, Int>, bounds: BubbleBounds) {
            val cx = position.first + bounds.bubbleWidth / 2f
            val cy = position.second + bounds.bubbleHeight / 2f
            dragCenterY = cy
            // Move the strip first, so the bird keeps the same place inside it and any frame shows it under the finger.
            artwork?.let { scene ->
                placeArtwork(scene, bounds, cy, "drag")
                scene.dragTo(cx, cy)
            }
        }
        fun checkLift() {
            if (!touching || stateMachine.state != initialState || touchTracker.dragging) return
            val bounds = dragBounds ?: return
            // A long pull can cross the distance before the flick window expires and then pause.
            touchTracker.onMove(lastX, lastY, SystemClock.uptimeMillis(), bounds)?.let {
                lift()
                follow(it, bounds)
            }
        }
        var pointer = 0
        var restX = 0f
        var restY = 0f
        fun checkTalk(time: Long): Boolean {
            if (!touching || stateMachine.state != initialState || !touchTracker.talkIfHeld(time)) return false
            startTalk()
            return true
        }
        /** Follows a finger that is talking. */
        fun moveTalk(event: MotionEvent) {
            // The recording did not start, for example without the permission, so there is nothing to move or cancel.
            if (!holdQueued && pendingTap == null && stateMachine.state != FloatingBubbleState.RECORDING) {
                touchTracker.cancel()
                artwork?.release()
                return
            }
            val bounds = checkNotNull(dragBounds)
            if (touchTracker.moved(event.rawX - restX, event.rawY - restY)) {
                restX = event.rawX
                restY = event.rawY
                fingerMovedAt = event.eventTime
            }
            val dragged = touchTracker.onMove(event.rawX, event.rawY, event.eventTime, bounds)
            if (touchTracker.talking) {
                val (dx, dy) = touchTracker.offset(event.rawX, event.rawY)
                artwork?.gesture(bubbleResistedOffset(dx, dy, resources.displayMetrics.density, dockedEdge, idle = false),
                    showHints = false, idle = false, null, BubbleGestureOutcome.NONE)
            } else if (dragged != null) {
                MuniaLog.i("Bubble hold became a drag finger_ms=${event.eventTime - fingerDownAt}")
                forgetTalk()
                if (!overlayAttached) return
                lift()
                follow(dragged, bounds)
            } else cancelTalk()
        }
        fun endTouch() {
            touching = false
            dragCenterY = null
            artwork?.release()
        }
        val pull = Runnable { checkLift() }
        val hold = Runnable { if (!checkTalk(SystemClock.uptimeMillis())) checkLift() }
        return View.OnTouchListener { view, event ->
            if (!overlayAttached) return@OnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    onWing = wingReady && !menuOpen && (view === wing || view === compactBubble && wingOwns(view, event))
                    if (view === wing && !onWing) return@OnTouchListener false
                    if (view === compactBubble && stateMachine.confirming) dismissNotice()
                    initialState = stateMachine.state
                    openingOnDown = pendingTap != null || startingFgs
                    previousPick = BubbleGestureOutcome.NONE
                    val bounds = dockDisplay?.bounds ?: return@OnTouchListener false
                    dragBounds = bounds
                    val dock = checkNotNull(dockPosition)
                    touching = true
                    main.removeCallbacks(tuckRunnable)
                    val canDrag = initialState == FloatingBubbleState.IDLE && !openingOnDown
                    lastX = event.rawX
                    lastY = event.rawY
                    // Holding the card still moves the bubble: only the bubble itself listens.
                    val mayTalk = !onWing && !openingOnDown && view === compactBubble && canTalk()
                    if (mayTalk) {
                        fingerDownAt = event.eventTime
                        warmLiveHold(this)
                    }
                    pointer = event.getPointerId(0)
                    restX = lastX
                    restY = lastY
                    touchTracker.onDown(lastX, lastY, bubbleHitX(dock, tuckOffset(bounds)), dock.y,
                        event.eventTime, canDrag, mayTalk, onWing)
                    artwork?.pressed()
                    if (onWing) {
                        artwork?.holdWing(carrying = false)
                        MuniaLog.i("Bubble wing pressed on=${if (view === wing) "wing" else "bubble"} tucked=$tucked")
                        return@OnTouchListener true
                    }
                    if (canDrag) main.postAtTime(pull, event.eventTime + BUBBLE_FLICK_MS + 1)
                    if (canDrag || mayTalk) main.postAtTime(hold, event.eventTime + BUBBLE_HOLD_MS)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (touchTracker.talking || checkTalk(event.eventTime)) moveTalk(event)
                    else if (stateMachine.state == initialState &&
                        (initialState == FloatingBubbleState.IDLE || stateMachine.isBusy)
                    ) {
                        val bounds = checkNotNull(dragBounds)
                        lastX = event.rawX
                        lastY = event.rawY
                        val wasDragging = touchTracker.dragging
                        val moving = touchTracker.onMove(lastX, lastY, event.eventTime, bounds)
                        if (moving != null) {
                            if (!wasDragging) lift()
                            follow(moving, bounds)
                        } else if (touchTracker.revealHints(event.rawX, event.rawY)) {
                            val direction = touchTracker.selection(event.rawX, event.rawY)
                            val selected = stateMachine.action(direction, voicePrefs.floatingBubbleTapMode, dockedEdge)
                            val pick = direction.takeIf { selected != null } ?: BubbleGestureOutcome.NONE
                            if (pick != previousPick && selected != null) {
                                view.performHapticFeedback(if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK
                                    else HapticFeedbackConstants.CLOCK_TICK)
                            }
                            previousPick = pick
                            val (dx, dy) = touchTracker.offset(event.rawX, event.rawY)
                            val idle = initialState == FloatingBubbleState.IDLE
                            artwork?.gesture(bubbleResistedOffset(dx, dy, resources.displayMetrics.density, dockedEdge, idle),
                                showHints = true, idle, selected, direction)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(pull)
                    main.removeCallbacks(hold)
                    endTouch()
                    if (touchTracker.talking) {
                        releaseTalk()
                        if (overlayAttached) renderOverlay()
                        return@OnTouchListener true
                    }
                    val display = checkNotNull(dockDisplay)
                    val releasePosition = touchTracker.dropPosition(event.rawX, event.rawY, checkNotNull(dragBounds))
                    val wasDragging = touchTracker.dragging
                    val gesture = touchTracker.onUp(event.rawX, event.rawY, event.eventTime)
                    if (openingOnDown && (gesture == BubbleGestureOutcome.TAP ||
                            gesture == BubbleGestureOutcome.UP || gesture == BubbleGestureOutcome.DOWN)
                    ) {
                        if (pendingTap != null || stateMachine.state == FloatingBubbleState.RECORDING) {
                            cancelActiveSession(resetToIdle = true)
                        }
                    } else if (stateMachine.state == initialState) when (gesture) {
                        BubbleGestureOutcome.TAP -> if (onWing) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            openMenu()
                        } else view.performClick()
                        BubbleGestureOutcome.DRAG -> {
                            if (!wasDragging) view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            tucked = false
                            val (x, y) = releasePosition
                            saveDock(BubbleGeometry.snapToNearestEdge(x, y, display.bounds).edge, y, display)
                        }
                        else -> dispatchGesture(gesture)
                    }
                    if (overlayAttached) renderOverlay()
                    true
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    // A second finger does not interrupt someone who is talking.
                    if (touchTracker.talking && event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) return@OnTouchListener true
                    main.removeCallbacks(pull)
                    main.removeCallbacks(hold)
                    endTouch()
                    if (touchTracker.talking) releaseTalk() else touchTracker.cancel()
                    if (overlayAttached) renderOverlay()
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (touchTracker.talking && event.getPointerId(event.actionIndex) == pointer) {
                        endTouch()
                        releaseTalk()
                        if (overlayAttached) renderOverlay()
                    }
                    true
                }
                else -> true
            }
        }
    }

    /** Whether a touch on the bubble landed in the corner that belongs to its wing. */
    private fun wingOwns(view: View, event: MotionEvent): Boolean {
        val density = resources.displayMetrics.density
        return BubbleWing.owns((event.x - view.width / 2f) * dockedEdge.outward / density,
            (event.y - view.height / 2f) / density, voicePrefs.floatingBubbleSize.toFloat(), tucked)
    }

    private val bubbleAccessibility = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            if (stateMachine.state == FloatingBubbleState.PROCESSING) {
                info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            }
            for (action in stateMachine.availableActions(sections?.polishing == true)) {
                val (id, label) = accessibilityAction(action)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(id, getString(label)))
            }
        }

        override fun performAccessibilityAction(host: View, action: Int, arguments: Bundle?): Boolean {
            val bubbleAction = BubbleAction.entries.firstOrNull { accessibilityAction(it).first == action }
            return if (bubbleAction == null) super.performAccessibilityAction(host, action, arguments)
                else dispatchAction(bubbleAction)
        }
    }

    private fun accessibilityAction(action: BubbleAction): Pair<Int, Int> = when (action) {
        BubbleAction.DICTATE -> R.id.bubble_dictate to R.string.floating_bubble_dictate
        BubbleAction.TRANSLATE -> R.id.bubble_translate to R.string.floating_bubble_translate
        BubbleAction.SETTINGS -> R.id.bubble_settings to R.string.voice_open_setup
        BubbleAction.FINISH -> R.id.bubble_finish to R.string.floating_bubble_stop
        BubbleAction.CANCEL -> R.id.bubble_cancel to R.string.floating_bubble_cancel
        BubbleAction.USE_RAW -> R.id.bubble_use_raw to R.string.relay_use_raw_text
        BubbleAction.MOVE_LEFT -> R.id.bubble_move_left to R.string.floating_bubble_move_left
        BubbleAction.MOVE_RIGHT -> R.id.bubble_move_right to R.string.floating_bubble_move_right
        BubbleAction.MOVE_UP -> R.id.bubble_move_up to R.string.floating_bubble_move_up
        BubbleAction.MOVE_DOWN -> R.id.bubble_move_down to R.string.floating_bubble_move_down
    }

    companion object {
        private const val HIDE_DEBOUNCE_MS = 350L
        private const val VISIBLE_FOCUS_RECHECK_MS = 1_000L
        private const val DOCK_RECHECK_MS = 100L
        private const val ERROR_NOTICE_MS = 3_500L
        private const val BRIEF_NOTICE_MS = 1_500L
        private const val QUICK_LINES = 4
        private const val FINGER_REST_MS = 250L
        /** A hold this short without speech ends without a message. */
        private const val QUIET_HOLD_MS = 1_500L
        private val NON_EDITOR_WINDOWS = setOf(AccessibilityWindowInfo.TYPE_INPUT_METHOD,
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, AccessibilityWindowInfo.TYPE_SYSTEM)
        private val DOCK_PREFERENCES = setOf(
            FloatingBubbleContract.KEY_SIZE, FloatingBubbleContract.KEY_SIDE,
            FloatingBubbleContract.KEY_PORTRAIT_BOTTOM, FloatingBubbleContract.KEY_LANDSCAPE_BOTTOM,
        )
        private val TRACKED_EVENT_TYPES = setOf(
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
        )

        /** Checks whether this AccessibilityService is enabled in Android's secure settings. */
        internal fun isServiceEnabled(context: Context): Boolean {
            val setting = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
            return FloatingBubbleContract.isServiceEnabledInSetting(setting, context.packageName)
        }
    }
}
