package dev.munia.android

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Floating voice dictation overlay backed by an [AccessibilityService] window
 * (`TYPE_ACCESSIBILITY_OVERLAY` + `FLAG_NOT_FOCUSABLE`), letting users dictate directly over
 * Gboard or any other active keyboard with zero IME switching and zero keyboard dismissal.
 */
class MuniaFloatingService : AccessibilityService() {
    private enum class DeliveryOutcome { INSERTED, COPIED, PASSWORD_BLOCKED, EMPTY }
    private enum class NoticeAction { DISMISS, REQUEST_MIC, OPEN_SETTINGS }

    private val stateMachine = FloatingBubbleStateMachine(FloatingBubbleState.HIDDEN)
    private val main = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var touchTracker: BubbleTouchTracker

    private var capture: Capture? = null
    private var dictation: RelayDictation? = null
    private var job = 0
    private var sending = false
    private var startingFgs = false
    private var startedAt = 0L
    private var sessionStartedAt = 0L
    private var stopAt = 0L
    private var recordedMs = 0L
    private var insertedAny = false
    private var copiedAny = false
    private var passwordBlockedAny = false

    private var lastEditableNode: AccessibilityNodeInfo? = null
    private var focusedIsPassword = false

    private var dockedEdge = BubbleEdge.RIGHT
    private var dockedY = UNSET_Y
    private var snapAnimator: ValueAnimator? = null

    private var overlayRoot: FrameLayout? = null
    private var compactBubble: FrameLayout? = null
    private var expandedPill: LinearLayout? = null
    private var recordingDot: View? = null
    private var processingSpinner: ProgressBar? = null
    private var noticeIcon: ImageView? = null
    private var timerLabel: TextView? = null
    private var levelMeter: LevelMeter? = null
    private var statusLabel: TextView? = null
    private var detailLabel: TextView? = null
    private var cancelButton: TextView? = null
    private var stopButton: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayAttached = false
    private var noticeAction = NoticeAction.DISMISS

    private var debugReceiverRegistered = false
    private var prefsRegistered = false
    private var pendingClipboardRestore: Runnable? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == FloatingBubbleContract.KEY_ENABLED || key == null) {
            if (!isBubbleEnabled()) {
                cancelActiveSession(resetToIdle = false)
                hideOverlay(force = true)
            } else {
                refreshFocusAndVisibility()
            }
        }
        if (key == "appearance" || key == null) {
            rebuildOverlayForAppearance()
        }
    }

    private val hideRunnable = Runnable {
        val node = findFocusedInputNode()
        if (node != null && node.isEditable && !isNodePassword(node)) {
            lastEditableNode = node
            focusedIsPassword = false
            return@Runnable
        }
        if (node != null && isNodePassword(node)) {
            focusedIsPassword = true
            lastEditableNode = null
        } else {
            focusedIsPassword = false
            if (!stateMachine.isBusy) lastEditableNode = null
        }
        if (!stateMachine.isBusy) {
            hideOverlay(force = false)
        }
    }

    private val noticeDismissRunnable = Runnable {
        if (stateMachine.dismissNotice()) {
            noticeAction = NoticeAction.DISMISS
            if (!isBubbleEnabled() || focusedIsPassword || lastEditableNode == null) {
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
            timerLabel?.text = clock(((now - startedAt) / 1000).toInt().coerceAtLeast(0))
            dictation?.let { session ->
                val inSession = now - sessionStartedAt
                if (inSession >= ChunkPolicy.SESSION_SECONDS * 1000L) {
                    MuniaLog.i("Floating dictation rollover at ${clock(((now - startedAt) / 1000).toInt())}")
                    session.rollover()
                    capture?.cut()
                    sessionStartedAt = now
                }
            }
            if (now < stopAt) {
                main.postDelayed(this, 1000L - ((now - startedAt) % 1000L).coerceAtLeast(0L))
            }
        }
    }

    private val debugReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!BuildConfig.DEBUG || intent == null) return
            when (intent.action) {
                ACTION_DEBUG_INSERT_TEXT -> {
                    val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                    val outcome = deliverTranscript(text)
                    MuniaLog.i("Floating debug insert: chars=${text.length}, outcome=$outcome")
                    when (outcome) {
                        DeliveryOutcome.INSERTED -> {
                            if (stateMachine.isVisible) {
                                stateMachine.dismissNotice()
                                renderOverlay()
                            }
                        }
                        DeliveryOutcome.COPIED -> {
                            if (!stateMachine.isVisible) stateMachine.show()
                            if (stateMachine.isBusy) {
                                stateMachine.finishCopied(getString(R.string.floating_bubble_copied))
                            } else {
                                stateMachine.fail(getString(R.string.floating_bubble_copied))
                            }
                            noticeAction = NoticeAction.DISMISS
                            renderOverlay()
                            scheduleNoticeDismiss(COPIED_NOTICE_MS)
                        }
                        DeliveryOutcome.PASSWORD_BLOCKED -> {
                            showTransientError(getString(R.string.floating_bubble_password_blocked))
                        }
                        DeliveryOutcome.EMPTY -> Unit
                    }
                }
                ACTION_DEBUG_TOGGLE_RECORDING -> {
                    MuniaLog.i("Floating debug toggle: state=${stateMachine.state}")
                    when (stateMachine.state) {
                        FloatingBubbleState.RECORDING -> stopRecording()
                        FloatingBubbleState.PROCESSING -> cancelActiveSession(resetToIdle = true)
                        FloatingBubbleState.HIDDEN -> {
                            if (isBubbleEnabled()) {
                                stateMachine.show()
                                renderOverlay()
                                onBubbleTapped()
                            }
                        }
                        else -> onBubbleTapped()
                    }
                }
                ACTION_DEBUG_DUMP_STATE -> {
                    val node = findFocusedInputNode()
                    val params = overlayParams
                    val root = overlayRoot
                    val w = root?.width ?: 0
                    val h = root?.height ?: 0
                    val cx = (params?.x ?: 0) + w / 2
                    val cy = (params?.y ?: 0) + h / 2
                    val stopCenter = viewScreenCenter(stopButton)
                    val cancelCenter = viewScreenCenter(cancelButton)
                    MuniaLog.i(
                        "Floating state: state=${stateMachine.state} attached=$overlayAttached " +
                            "enabled=${isBubbleEnabled()} edge=$dockedEdge pos=(${params?.x},${params?.y}) " +
                            "size=(${w}x${h}) center=($cx,$cy) " +
                            "stop=$stopCenter cancel=$cancelCenter " +
                            "focusedEditable=${node?.isEditable == true} focusedPassword=${node?.let(::isNodePassword) == true} " +
                            "fgsRunning=${FloatingMicForegroundService.running}",
                    )
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        windowManager = getSystemService(WindowManager::class.java)
        prefs = getSharedPreferences(FloatingBubbleContract.PREFS_NAME, MODE_PRIVATE)
        touchTracker = BubbleTouchTracker(ViewConfiguration.get(this).scaledTouchSlop.toFloat())
        if (capture == null) capture = Capture(this)
        if (!prefsRegistered) {
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
            prefsRegistered = true
        }
        registerDebugReceiverIfNeeded()
        MuniaLog.i("MuniaFloatingService connected (enabled=${isBubbleEnabled()})")
        refreshFocusAndVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType in TRACKED_EVENT_TYPES) {
            refreshFocusAndVisibility(event)
        }
    }

    override fun onInterrupt() {
        MuniaLog.i("MuniaFloatingService interrupted")
        cancelActiveSession(resetToIdle = true)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (overlayAttached) {
            rebuildOverlayForAppearance()
        }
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
        isConnected = false
        main.removeCallbacks(hideRunnable)
        main.removeCallbacks(noticeDismissRunnable)
        main.removeCallbacks(tickRunnable)
        pendingClipboardRestore?.let(main::removeCallbacks)
        pendingClipboardRestore = null
        snapAnimator?.cancel()
        snapAnimator = null
        cancelActiveSession(resetToIdle = false)
        capture?.close()
        capture = null
        FloatingMicForegroundService.stop(this)
        detachOverlay()
        if (prefsRegistered) {
            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefsListener) }
            prefsRegistered = false
        }
        if (debugReceiverRegistered) {
            runCatching { unregisterReceiver(debugReceiver) }
            debugReceiverRegistered = false
        }
        lastEditableNode = null
        focusedIsPassword = false
        stateMachine.hide(force = true)
    }

    private fun registerDebugReceiverIfNeeded() {
        if (!BuildConfig.DEBUG || debugReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_DEBUG_INSERT_TEXT)
            addAction(ACTION_DEBUG_TOGGLE_RECORDING)
            addAction(ACTION_DEBUG_DUMP_STATE)
        }
        runCatching {
            registerReceiver(debugReceiver, filter, Context.RECEIVER_EXPORTED)
            debugReceiverRegistered = true
        }.onFailure { error ->
            MuniaLog.i("Floating debug receiver registration failed (${error.javaClass.simpleName})")
        }
    }

    private fun isBubbleEnabled(): Boolean =
        prefs.getBoolean(FloatingBubbleContract.KEY_ENABLED, FloatingBubbleContract.DEFAULT_ENABLED)

    private fun themedContext(): Context =
        ContextThemeWrapper(withVoiceAppearance(), R.style.Theme_Munia)

    private fun refreshFocusAndVisibility(event: AccessibilityEvent? = null) {
        if (!isBubbleEnabled()) {
            main.removeCallbacks(hideRunnable)
            if (!stateMachine.isBusy) hideOverlay(force = false)
            return
        }

        val focused = findFocusedInputNode() ?: event?.source?.takeIf { it.isFocused && isCandidateInputNode(it) }
        if (focused != null) {
            if (isNodePassword(focused)) {
                main.removeCallbacks(hideRunnable)
                focusedIsPassword = true
                lastEditableNode = null
                if (!stateMachine.isBusy && stateMachine.state != FloatingBubbleState.ERROR) {
                    hideOverlay(force = false)
                }
                return
            }
            if (focused.isEditable) {
                main.removeCallbacks(hideRunnable)
                focusedIsPassword = false
                lastEditableNode = focused
                if (stateMachine.show() || !overlayAttached) {
                    renderOverlay()
                }
                return
            }
        }

        if (!stateMachine.isBusy && stateMachine.state != FloatingBubbleState.ERROR &&
            stateMachine.state != FloatingBubbleState.RESULT_COPIED
        ) {
            main.removeCallbacks(hideRunnable)
            main.postDelayed(hideRunnable, HIDE_DEBOUNCE_MS)
        }
    }

    private fun findFocusedInputNode(): AccessibilityNodeInfo? {
        val direct = runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (direct != null && isCandidateInputNode(direct)) return direct

        val interactiveWindows = runCatching { windows }.getOrNull().orEmpty()
        val appWindows = interactiveWindows
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.isFocused }
        for (window in appWindows) {
            val root = runCatching { window.root }.getOrNull() ?: continue
            val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            if (focused != null && isCandidateInputNode(focused)) return focused
        }

        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        val fallback = runCatching { activeRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (fallback != null && isCandidateInputNode(fallback)) return fallback

        return direct ?: fallback
    }

    private fun isCandidateInputNode(node: AccessibilityNodeInfo): Boolean =
        node.isEditable || isNodePassword(node)

    private fun isNodePassword(node: AccessibilityNodeInfo): Boolean =
        FloatingTextInsertion.isPasswordField(node.isPassword, node.inputType)

    private fun onBubbleTapped() {
        if (stateMachine.isBusy || startingFgs || capture?.active == true || sending) return
        main.removeCallbacks(noticeDismissRunnable)

        val currentFocused = findFocusedInputNode()
        if (currentFocused != null && isNodePassword(currentFocused)) {
            focusedIsPassword = true
            lastEditableNode = null
            MuniaLog.i("Floating bubble blocked: password field")
            showTransientError(getString(R.string.floating_bubble_password_blocked))
            return
        }
        if (currentFocused != null && currentFocused.isEditable) {
            focusedIsPassword = false
            lastEditableNode = currentFocused
        }

        if (!canRecord()) {
            MuniaLog.i("Floating bubble: microphone permission missing")
            showTransientError(
                getString(R.string.floating_bubble_mic_required),
                action = NoticeAction.REQUEST_MIC,
            )
            openMicrophonePermission()
            return
        }

        val setup = SpeechSetup(this)
        val relay = setup.relay
        if (relay != null && !RelayNative.available) {
            showTransientError(RelayFailure.UNAVAILABLE.title())
            return
        }
        if (relay != null && setup.relayCheck?.failure == RelayFailure.NOT_APPROVED) {
            showTransientError(
                RelayFailure.NOT_APPROVED.title(),
                action = NoticeAction.OPEN_SETTINGS,
            )
            return
        }

        startRecordingWithForegroundService(relay)
    }

    private fun startRecordingWithForegroundService(relay: RelayDevice?) {
        val token = ++job
        startingFgs = true
        if (!stateMachine.isVisible) stateMachine.show()
        ensureOverlayViews()
        stateMachine.startRecording()
        noticeAction = NoticeAction.DISMISS
        levelMeter?.reset()
        timerLabel?.text = clock(0)
        detailLabel?.text = getString(R.string.voice_opening)
        renderOverlay()

        FloatingMicForegroundService.ensureStarted(this) { ready ->
            startingFgs = false
            if (token != job) {
                if (ready) FloatingMicForegroundService.stop(this)
                return@ensureStarted
            }
            if (!ready) {
                MuniaLog.i("Floating bubble: mic foreground service failed to start")
                showTransientError(
                    if (!canRecord()) getString(R.string.floating_bubble_mic_required)
                    else "Could not start recording.",
                    action = if (!canRecord()) NoticeAction.REQUEST_MIC else NoticeAction.DISMISS,
                )
                return@ensureStarted
            }
            beginCapture(token, relay)
        }
    }

    private fun beginCapture(token: Int, relay: RelayDevice?) {
        val activeCapture = capture ?: Capture(this).also { capture = it }
        insertedAny = false
        copiedAny = false
        passwordBlockedAny = false
        recordedMs = 0L

        val onStarted: (Long, Int) -> Unit = { started, limitSeconds ->
            if (token == job) {
                startedAt = started
                sessionStartedAt = started
                stopAt = started + stopAfterMillis(limitSeconds)
                detailLabel?.text = getString(R.string.floating_bubble_recording)
                redockOverlay()
                main.removeCallbacks(tickRunnable)
                tickRunnable.run()
            }
        }
        val onLevel: (Int) -> Unit = { peak ->
            if (token == job) levelMeter?.push(peak)
        }

        if (relay != null) {
            MuniaLog.i("Floating DICTATE start: surface=floating backend=RELAY chunked")
            val session = RelayDictation(this, relay, dictationListener(relay, token))
            dictation = session
            activeCapture.start(
                ChunkPolicy.MAX_RECORDING_SECONDS,
                Chunker(),
                { piece ->
                    if (token == job) {
                        recordedMs = piece.endMs
                        session.chunk(piece)
                    } else {
                        piece.file.delete()
                    }
                },
                onStarted,
                onLevel,
            ) { result ->
                FloatingMicForegroundService.stop(this)
                main.removeCallbacks(tickRunnable)
                if (token != job) return@start
                result.fold(
                    { take ->
                        MuniaLog.i("Floating take finished: ${take.milliseconds} ms in chunks, lowInput=${take.lowInput}")
                        sending = true
                        if (stateMachine.state == FloatingBubbleState.RECORDING) {
                            stateMachine.stopRecording()
                        }
                        statusLabel?.text = getString(R.string.floating_bubble_processing)
                        renderOverlay()
                        session.recordingEnded()
                    },
                    { error ->
                        MuniaLog.i("Floating take failed: ${error.javaClass.simpleName}")
                        session.cancel()
                        dictation = null
                        sending = false
                        showTransientError(error.message ?: "Recording failed. Try again.")
                    },
                )
            }
            return
        }

        // No paired Relay device yet: still exercise real mic FGS + AudioRecord capture cleanly,
        // delete the temporary WAV immediately, and guide the user to Settings without faking text.
        MuniaLog.i("Floating DICTATE start: surface=floating backend=UNPAIRED")
        activeCapture.start(RECORDING_LIMIT_SECONDS, onStarted, onLevel) { result ->
            FloatingMicForegroundService.stop(this)
            main.removeCallbacks(tickRunnable)
            if (token != job) {
                result.getOrNull()?.file?.delete()
                return@start
            }
            result.fold(
                { take ->
                    MuniaLog.i("Floating take finished: ${take.milliseconds} ms, lowInput=${take.lowInput} (no paired relay)")
                    take.file?.delete()
                    showTransientError(
                        "Pair a device in Settings to transcribe.",
                        action = NoticeAction.OPEN_SETTINGS,
                    )
                },
                { error ->
                    MuniaLog.i("Floating take failed: ${error.javaClass.simpleName}")
                    showTransientError(error.message ?: "Recording failed. Try again.")
                },
            )
        }
    }

    private fun stopRecording() {
        if (stateMachine.state != FloatingBubbleState.RECORDING) return
        main.removeCallbacks(tickRunnable)
        capture?.stop()
        stateMachine.stopRecording()
        statusLabel?.text = getString(R.string.floating_bubble_processing)
        detailLabel?.text = getString(R.string.voice_finishing)
        renderOverlay()
    }

    private fun cancelActiveSession(resetToIdle: Boolean) {
        job++
        startingFgs = false
        main.removeCallbacks(tickRunnable)
        main.removeCallbacks(noticeDismissRunnable)
        dictation?.cancel()
        dictation = null
        sending = false
        capture?.discard()
        FloatingMicForegroundService.stop(this)
        if (resetToIdle) {
            stateMachine.cancel()
            noticeAction = NoticeAction.DISMISS
            if (isBubbleEnabled() && !focusedIsPassword && lastEditableNode != null) {
                renderOverlay()
            } else {
                hideOverlay(force = false)
            }
        }
    }

    private fun dictationListener(device: RelayDevice, token: Int) = object : RelayDictation.Listener {
        override fun reconnecting() {
            if (token != job) return
            val label = getString(R.string.relay_connecting)
            detailLabel?.text = label
            if (stateMachine.state == FloatingBubbleState.PROCESSING) {
                statusLabel?.text = label
            }
            renderOverlay()
        }

        override fun progress(done: Int, pending: Int) {
            if (token != job) return
            val line = when {
                pending > 0 -> resources.getQuantityString(R.plurals.relay_parts_pending, pending, pending)
                done > 0 -> resources.getQuantityString(R.plurals.relay_parts_done, done, done)
                else -> getString(R.string.floating_bubble_recording)
            }
            detailLabel?.text = line
            redockOverlay()
        }

        override fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>, last: Boolean) {
            if (token != job) return
            gaps.firstOrNull { it.second == RelayFailure.NOT_APPROVED }?.let {
                rememberRelayCheck(device, RelayCheck(it.second, ""))
            }
            val outcome = if (text.isNotBlank()) deliverTranscript(text) else DeliveryOutcome.EMPTY
            when (outcome) {
                DeliveryOutcome.INSERTED -> insertedAny = true
                DeliveryOutcome.COPIED -> copiedAny = true
                DeliveryOutcome.PASSWORD_BLOCKED -> passwordBlockedAny = true
                DeliveryOutcome.EMPTY -> Unit
            }
            MuniaLog.i("Floating dictation commit: ${text.length} chars, gaps=${gaps.size}, last=$last, outcome=$outcome")

            if (!last) {
                detailLabel?.text = when (outcome) {
                    DeliveryOutcome.INSERTED -> getString(R.string.relay_part_inserted)
                    DeliveryOutcome.COPIED -> getString(R.string.floating_bubble_copied)
                    DeliveryOutcome.PASSWORD_BLOCKED -> getString(R.string.floating_bubble_password_blocked)
                    DeliveryOutcome.EMPTY -> getString(R.string.floating_bubble_recording)
                }
                redockOverlay()
                return
            }

            sending = false
            dictation = null
            when {
                passwordBlockedAny -> {
                    showTransientError(getString(R.string.floating_bubble_password_blocked))
                }
                !insertedAny && !copiedAny && gaps.isNotEmpty() -> {
                    val failure = gaps.first().second
                    showTransientError(
                        failure.title(),
                        action = if (failure == RelayFailure.NOT_APPROVED) NoticeAction.OPEN_SETTINGS else NoticeAction.DISMISS,
                    )
                }
                copiedAny -> {
                    stateMachine.finishCopied(getString(R.string.floating_bubble_copied))
                    noticeAction = NoticeAction.DISMISS
                    renderOverlay()
                    scheduleNoticeDismiss(COPIED_NOTICE_MS)
                }
                insertedAny -> {
                    stateMachine.finishInserted()
                    noticeAction = NoticeAction.DISMISS
                    if (focusedIsPassword || lastEditableNode == null) {
                        hideOverlay(force = false)
                    } else {
                        renderOverlay()
                    }
                }
                else -> {
                    showTransientError("No speech recognised.")
                }
            }
        }
    }

    private fun rememberRelayCheck(device: RelayDevice, check: RelayCheck) {
        val setup = SpeechSetup(this)
        if (setup.relay == device) setup.relayCheck = check
    }

    /**
     * Resolves the active focused field, plans safe cursor-aware insertion through
     * [FloatingTextInsertion], executes `ACTION_SET_TEXT` + `ACTION_SET_SELECTION`, and falls back
     * to `ACTION_PASTE` (with clipboard restore) or `CLIPBOARD_ONLY` while strictly refusing
     * password fields.
     */
    private fun deliverTranscript(transcript: String): DeliveryOutcome {
        val liveNode = findFocusedInputNode()
        val node = when {
            liveNode != null -> {
                liveNode.refresh()
                if (isNodePassword(liveNode)) {
                    focusedIsPassword = true
                    lastEditableNode = null
                } else if (liveNode.isEditable) {
                    focusedIsPassword = false
                    lastEditableNode = liveNode
                }
                liveNode
            }
            focusedIsPassword -> null
            else -> lastEditableNode?.takeIf { runCatching { it.refresh() }.getOrDefault(false) && it.isEditable }
        }

        val target = when {
            node != null -> node.toInsertionTarget()
            focusedIsPassword -> InsertionTarget(isEditable = true, isPassword = true)
            else -> null
        }

        val plan = FloatingTextInsertion.plan(target, transcript)
        if (!plan.allowed) {
            return when (plan.refusalReason) {
                InsertionRefusalReason.PASSWORD_FIELD -> {
                    MuniaLog.i("Floating insert refused: password")
                    DeliveryOutcome.PASSWORD_BLOCKED
                }
                InsertionRefusalReason.EMPTY_TRANSCRIPT, null -> DeliveryOutcome.EMPTY
            }
        }

        var strategy = plan.strategy
        val supportsPaste = target?.supportsPaste == true

        if (strategy == InsertionStrategy.SET_TEXT && node != null) {
            if (performSetText(node, plan.fullText, plan.cursorPosition)) {
                MuniaLog.i("Floating insert ok: strategy=SET_TEXT chars=${plan.clipboardText.length} cursor=${plan.cursorPosition}")
                return DeliveryOutcome.INSERTED
            }
            MuniaLog.i("Floating insert SET_TEXT failed; falling back")
            strategy = FloatingTextInsertion.fallbackAfterFailure(InsertionStrategy.SET_TEXT, supportsPaste)
        }

        if (strategy == InsertionStrategy.PASTE_FALLBACK && node != null) {
            if (performPasteFallback(node, plan.pasteText)) {
                MuniaLog.i("Floating insert ok: strategy=PASTE_FALLBACK chars=${plan.pasteText.length}")
                return DeliveryOutcome.INSERTED
            }
            MuniaLog.i("Floating insert PASTE_FALLBACK failed; copying to clipboard")
            strategy = FloatingTextInsertion.fallbackAfterFailure(InsertionStrategy.PASTE_FALLBACK, supportsPaste = false)
        }

        if (strategy == InsertionStrategy.CLIPBOARD_ONLY) {
            copyToClipboard(plan.clipboardText)
            MuniaLog.i("Floating insert fallback: strategy=CLIPBOARD_ONLY chars=${plan.clipboardText.length}")
            return DeliveryOutcome.COPIED
        }

        return DeliveryOutcome.EMPTY
    }

    private fun AccessibilityNodeInfo.toInsertionTarget(): InsertionTarget {
        val actions = actionList
        val supportsSetText = actions.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        val supportsPaste = actions.any { it.id == AccessibilityNodeInfo.ACTION_PASTE }
        return InsertionTarget(
            text = text?.toString().orEmpty(),
            isShowingHintText = isShowingHintText,
            selectionStart = textSelectionStart,
            selectionEnd = textSelectionEnd,
            isEditable = isEditable,
            isPassword = isPassword,
            inputType = inputType,
            supportsSetText = supportsSetText,
            supportsPaste = supportsPaste,
        )
    }

    private fun performSetText(node: AccessibilityNodeInfo, fullText: String, cursorPosition: Int): Boolean {
        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, fullText)
        }
        val setOk = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
        }.getOrDefault(false)
        if (!setOk) return false

        val selectionArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursorPosition)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursorPosition)
        }
        runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectionArgs)
        }
        return true
    }

    private fun performPasteFallback(node: AccessibilityNodeInfo, pasteText: String): Boolean {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
        pendingClipboardRestore?.let(main::removeCallbacks)
        pendingClipboardRestore = null
        val previous = runCatching { clipboard.primaryClip }.getOrNull()
        val copied = runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, pasteText))
            true
        }.getOrDefault(false)
        if (!copied) return false

        val pasted = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
        if (!pasted) return false

        val restore = Runnable {
            pendingClipboardRestore = null
            runCatching {
                val current = clipboard.primaryClip
                val matchesTemp = current != null && current.itemCount > 0 &&
                    current.getItemAt(0).text?.toString() == pasteText
                if (matchesTemp) {
                    if (previous != null) clipboard.setPrimaryClip(previous)
                    else clipboard.clearPrimaryClip()
                }
            }
        }
        pendingClipboardRestore = restore
        main.postDelayed(restore, CLIPBOARD_RESTORE_DELAY_MS)
        return true
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return
        pendingClipboardRestore?.let(main::removeCallbacks)
        pendingClipboardRestore = null
        runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
        }
    }

    private fun showTransientError(message: String, action: NoticeAction = NoticeAction.DISMISS) {
        main.removeCallbacks(noticeDismissRunnable)
        if (!stateMachine.isVisible) stateMachine.show()
        stateMachine.fail(message)
        noticeAction = action
        renderOverlay()
        scheduleNoticeDismiss(ERROR_NOTICE_MS)
    }

    private fun scheduleNoticeDismiss(delayMs: Long) {
        main.removeCallbacks(noticeDismissRunnable)
        main.postDelayed(noticeDismissRunnable, delayMs)
    }

    private fun onNoticeTapped() {
        val action = noticeAction
        main.removeCallbacks(noticeDismissRunnable)
        noticeAction = NoticeAction.DISMISS
        if (stateMachine.dismissNotice()) {
            if (isBubbleEnabled() && !focusedIsPassword && lastEditableNode != null) renderOverlay()
            else hideOverlay(force = false)
        }
        when (action) {
            NoticeAction.REQUEST_MIC -> openMicrophonePermission()
            NoticeAction.OPEN_SETTINGS -> openSpeechSettings()
            NoticeAction.DISMISS -> Unit
        }
    }

    private fun openMicrophonePermission() {
        runCatching {
            startActivity(
                Intent(this, MicrophonePermissionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun openSpeechSettings() {
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_OPEN, MainActivity.OPEN_SPEECH_SETUP)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
        }
    }

    private fun ensureOverlayViews() {
        if (overlayRoot != null) return
        val ui = themedContext()
        val colors = ui.brand

        val root = FrameLayout(ui).apply {
            clipChildren = false
            clipToPadding = false
            val pad = ui.dp(6)
            setPadding(pad, pad, pad, pad)
        }

        val bubble = FrameLayout(ui).apply {
            background = ui.rounded(colors.surface, 28, colors.cardEdge)
            elevation = ui.dp(6).toFloat()
            contentDescription = getString(R.string.floating_bubble_description)
            isClickable = true
            isFocusable = false
            addView(
                ImageView(ui).apply {
                    setImageResource(R.drawable.desktop_munia)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    inaccessibleDecoration()
                },
                FrameLayout.LayoutParams(ui.dp(32), ui.dp(27), Gravity.CENTER),
            )
            addView(
                FrameLayout(ui).apply {
                    background = ui.rounded(colors.red, 10, colors.surface)
                    elevation = ui.dp(2).toFloat()
                    inaccessibleDecoration()
                    addView(
                        ImageView(ui).apply {
                            setImageResource(R.drawable.ic_microphone)
                            imageTintList = ColorStateList.valueOf(colors.white)
                            inaccessibleDecoration()
                        },
                        FrameLayout.LayoutParams(ui.dp(12), ui.dp(12), Gravity.CENTER),
                    )
                },
                FrameLayout.LayoutParams(ui.dp(20), ui.dp(20), Gravity.BOTTOM or Gravity.END),
            )
            setOnClickListener { onBubbleTapped() }
            setOnTouchListener(createDragTouchListener(enableTapClick = true))
        }

        val dot = View(ui).apply {
            background = ui.rounded(colors.red, 5)
            inaccessibleDecoration()
        }
        val spinner = ProgressBar(ui, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(colors.slate)
            inaccessibleDecoration()
        }
        val icon = ImageView(ui).apply {
            setImageResource(R.drawable.desktop_munia)
            scaleType = ImageView.ScaleType.FIT_CENTER
            inaccessibleDecoration()
        }
        val timer = ui.label(clock(0), 14f, colors.ink, strong = true).apply {
            setFontFeatureSettings("tnum")
            isSingleLine = true
            minWidth = ui.dp(34)
        }
        val meter = LevelMeter(ui)
        val status = ui.label("", 13f, colors.ink, strong = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = ui.dp(200)
        }
        val detail = ui.label("", 12f, colors.soft).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = ui.dp(260)
        }
        val cancel = ui.label(getString(R.string.floating_bubble_cancel), 13f, colors.ink, strong = true).apply {
            gravity = Gravity.CENTER
            isSingleLine = true
            minHeight = ui.dp(36)
            setPaddingRelative(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
            background = ui.rounded(colors.surface2, 16, colors.secondaryEdge)
            contentDescription = getString(R.string.floating_bubble_cancel)
            isClickable = true
            setOnClickListener { cancelActiveSession(resetToIdle = true) }
        }
        val stop = ui.row().apply {
            gravity = Gravity.CENTER
            minimumHeight = ui.dp(36)
            setPaddingRelative(ui.dp(10), ui.dp(6), ui.dp(12), ui.dp(6))
            background = ui.rounded(colors.red, 16)
            contentDescription = getString(R.string.floating_bubble_stop)
            isClickable = true
            addView(
                ImageView(ui).apply {
                    setImageResource(R.drawable.ic_stop)
                    imageTintList = ColorStateList.valueOf(colors.white)
                    inaccessibleDecoration()
                },
                LinearLayout.LayoutParams(ui.dp(14), ui.dp(14)).apply { marginEnd = ui.dp(5) },
            )
            addView(
                ui.label(getString(R.string.floating_bubble_stop), 13f, colors.white, strong = true).apply {
                    isSingleLine = true
                    inaccessibleDecoration()
                },
                LinearLayout.LayoutParams(-2, -2),
            )
            setOnClickListener { stopRecording() }
        }

        val primaryRow = ui.row().apply {
            addView(dot, LinearLayout.LayoutParams(ui.dp(10), ui.dp(10)).apply { marginEnd = ui.dp(6) })
            addView(spinner, LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)).apply { marginEnd = ui.dp(8) })
            addView(icon, LinearLayout.LayoutParams(ui.dp(24), ui.dp(20)).apply { marginEnd = ui.dp(8) })
            addView(timer, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ui.dp(8) })
            addView(meter, LinearLayout.LayoutParams(ui.dp(60), ui.dp(22)).apply { marginEnd = ui.dp(8) })
            addView(status, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ui.dp(8) })
            addView(cancel, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ui.dp(6) })
            addView(stop, LinearLayout.LayoutParams(-2, -2))
        }

        val pill = ui.column().apply {
            background = ui.rounded(colors.surface, 24, colors.cardEdge)
            elevation = ui.dp(8).toFloat()
            setPaddingRelative(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
            addView(primaryRow, LinearLayout.LayoutParams(-2, -2))
            addView(detail, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(4) })
            isClickable = true
            setOnClickListener {
                if (stateMachine.state == FloatingBubbleState.RESULT_COPIED ||
                    stateMachine.state == FloatingBubbleState.ERROR
                ) {
                    onNoticeTapped()
                }
            }
            setOnTouchListener(createDragTouchListener(enableTapClick = true))
        }

        root.addView(bubble, FrameLayout.LayoutParams(ui.dp(BUBBLE_SIZE_DP), ui.dp(BUBBLE_SIZE_DP)))
        root.addView(pill, FrameLayout.LayoutParams(-2, -2))

        overlayRoot = root
        compactBubble = bubble
        expandedPill = pill
        recordingDot = dot
        processingSpinner = spinner
        noticeIcon = icon
        timerLabel = timer
        levelMeter = meter
        statusLabel = status
        detailLabel = detail
        cancelButton = cancel
        stopButton = stop
    }

    private fun rebuildOverlayForAppearance() {
        val wasVisible = stateMachine.isVisible && overlayAttached
        detachOverlay()
        overlayRoot = null
        compactBubble = null
        expandedPill = null
        if (wasVisible) renderOverlay()
    }

    private fun renderOverlay() {
        if (!stateMachine.isVisible) {
            detachOverlay()
            return
        }
        ensureOverlayViews()
        val ui = themedContext()
        val colors = ui.brand
        val state = stateMachine.state

        compactBubble?.visibility = if (state == FloatingBubbleState.IDLE) View.VISIBLE else View.GONE
        expandedPill?.visibility = if (stateMachine.isExpanded) View.VISIBLE else View.GONE

        when (state) {
            FloatingBubbleState.RECORDING -> {
                recordingDot?.visibility = View.VISIBLE
                processingSpinner?.visibility = View.GONE
                noticeIcon?.visibility = View.GONE
                timerLabel?.visibility = View.VISIBLE
                levelMeter?.visibility = View.VISIBLE
                statusLabel?.visibility = View.GONE
                cancelButton?.visibility = View.VISIBLE
                stopButton?.visibility = View.VISIBLE
                detailLabel?.visibility = View.VISIBLE
                detailLabel?.setTextColor(colors.soft)
                if (detailLabel?.text.isNullOrBlank()) {
                    detailLabel?.text = getString(R.string.floating_bubble_recording)
                }
            }
            FloatingBubbleState.PROCESSING -> {
                recordingDot?.visibility = View.GONE
                processingSpinner?.visibility = View.VISIBLE
                noticeIcon?.visibility = View.GONE
                timerLabel?.visibility = View.GONE
                levelMeter?.visibility = View.GONE
                statusLabel?.visibility = View.VISIBLE
                statusLabel?.setTextColor(colors.ink)
                if (statusLabel?.text.isNullOrBlank()) {
                    statusLabel?.text = getString(R.string.floating_bubble_processing)
                }
                cancelButton?.visibility = View.VISIBLE
                stopButton?.visibility = View.GONE
                detailLabel?.visibility = View.GONE
            }
            FloatingBubbleState.RESULT_COPIED -> {
                recordingDot?.visibility = View.GONE
                processingSpinner?.visibility = View.GONE
                noticeIcon?.visibility = View.VISIBLE
                timerLabel?.visibility = View.GONE
                levelMeter?.visibility = View.GONE
                statusLabel?.visibility = View.VISIBLE
                statusLabel?.setTextColor(colors.success)
                statusLabel?.text = stateMachine.statusMessage ?: getString(R.string.floating_bubble_copied)
                cancelButton?.visibility = View.GONE
                stopButton?.visibility = View.GONE
                detailLabel?.visibility = View.GONE
            }
            FloatingBubbleState.ERROR -> {
                recordingDot?.visibility = View.GONE
                processingSpinner?.visibility = View.GONE
                noticeIcon?.visibility = View.VISIBLE
                timerLabel?.visibility = View.GONE
                levelMeter?.visibility = View.GONE
                statusLabel?.visibility = View.VISIBLE
                statusLabel?.setTextColor(colors.redText)
                statusLabel?.text = stateMachine.statusMessage.orEmpty()
                cancelButton?.visibility = View.GONE
                stopButton?.visibility = View.GONE
                detailLabel?.visibility = View.GONE
            }
            else -> Unit
        }

        val root = overlayRoot ?: return
        root.keepScreenOn = state == FloatingBubbleState.RECORDING
        val bounds = measureOverlayBounds(root)
        val position = if (dockedY == UNSET_Y) {
            BubbleGeometry.defaultPosition(bounds, dockedEdge, DEFAULT_VERTICAL_FRACTION).also {
                dockedEdge = it.edge
                dockedY = it.y
            }
        } else {
            BubbleGeometry.positionForEdge(dockedEdge, dockedY, bounds)
        }

        val params = overlayParams ?: createLayoutParams(position.x, position.y).also { overlayParams = it }
        params.x = position.x
        params.y = position.y

        if (!overlayAttached) {
            runCatching {
                windowManager.addView(root, params)
                overlayAttached = true
            }.onFailure { error ->
                MuniaLog.i("Floating overlay addView failed (${error.javaClass.simpleName})")
            }
        } else {
            updateOverlayLayout()
        }
    }

    private fun hideOverlay(force: Boolean) {
        if (stateMachine.hide(force = force) || (force && overlayAttached)) {
            main.removeCallbacks(noticeDismissRunnable)
            noticeAction = NoticeAction.DISMISS
            detachOverlay()
        }
    }

    private fun detachOverlay() {
        snapAnimator?.cancel()
        snapAnimator = null
        val root = overlayRoot
        if (overlayAttached && root != null) {
            runCatching { windowManager.removeViewImmediate(root) }
                .onFailure { runCatching { windowManager.removeView(root) } }
        }
        overlayAttached = false
    }

    private fun createLayoutParams(x: Int, y: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

    private fun measureOverlayBounds(root: View): BubbleBounds {
        val metrics = windowManager.currentWindowMetrics
        val screen = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        val margin = dp(EDGE_MARGIN_DP)
        val maxWidth = (screen.width() - margin * 2).coerceAtLeast(dp(BUBBLE_SIZE_DP))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(screen.height(), View.MeasureSpec.AT_MOST),
        )
        val width = root.measuredWidth.coerceAtLeast(dp(BUBBLE_SIZE_DP))
        val height = root.measuredHeight.coerceAtLeast(dp(BUBBLE_SIZE_DP))
        return BubbleBounds(
            screenWidth = screen.width(),
            screenHeight = screen.height(),
            bubbleWidth = width,
            bubbleHeight = height,
            horizontalMargin = margin,
            safeTop = insets.top + margin,
            safeBottom = insets.bottom + margin,
        )
    }

    private fun currentOverlayBounds(): BubbleBounds {
        val root = overlayRoot ?: return BubbleBounds(0, 0, 0, 0)
        val metrics = windowManager.currentWindowMetrics
        val screen = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        val margin = dp(EDGE_MARGIN_DP)
        val width = root.width.takeIf { it > 0 } ?: root.measuredWidth.coerceAtLeast(dp(BUBBLE_SIZE_DP))
        val height = root.height.takeIf { it > 0 } ?: root.measuredHeight.coerceAtLeast(dp(BUBBLE_SIZE_DP))
        return BubbleBounds(
            screenWidth = screen.width(),
            screenHeight = screen.height(),
            bubbleWidth = width,
            bubbleHeight = height,
            horizontalMargin = margin,
            safeTop = insets.top + margin,
            safeBottom = insets.bottom + margin,
        )
    }

    private fun updateOverlayLayout() {
        val root = overlayRoot ?: return
        val params = overlayParams ?: return
        if (!overlayAttached) return
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun redockOverlay() {
        if (!overlayAttached || touchTracker.dragging) return
        val root = overlayRoot ?: return
        val params = overlayParams ?: return
        val bounds = measureOverlayBounds(root)
        val position = BubbleGeometry.positionForEdge(dockedEdge, dockedY, bounds)
        if (params.x != position.x || params.y != position.y) {
            params.x = position.x
            params.y = position.y
            updateOverlayLayout()
        }
    }

    private fun viewScreenCenter(view: View?): String {
        if (view == null || view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) {
            return "none"
        }
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return "(${loc[0] + view.width / 2},${loc[1] + view.height / 2})"
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createDragTouchListener(enableTapClick: Boolean) = View.OnTouchListener { view, event ->
        val params = overlayParams ?: return@OnTouchListener false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                snapAnimator?.cancel()
                touchTracker.onDown(event.rawX, event.rawY, params.x, params.y)
                view.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80).start()
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val moved = touchTracker.onMove(event.rawX, event.rawY, currentOverlayBounds())
                if (moved != null) {
                    params.x = moved.first
                    params.y = moved.second
                    dockedY = moved.second
                    updateOverlayLayout()
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                view.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                when (touchTracker.onUp(event.rawX, event.rawY)) {
                    BubbleGestureOutcome.TAP -> {
                        if (enableTapClick) view.performClick()
                    }
                    BubbleGestureOutcome.DRAG -> {
                        val snapped = BubbleGeometry.snapToNearestEdge(params.x, params.y, currentOverlayBounds())
                        dockedEdge = snapped.edge
                        dockedY = snapped.y
                        animateSnapTo(snapped.x, snapped.y)
                    }
                }
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                view.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                touchTracker.cancel()
                true
            }
            else -> false
        }
    }

    private fun animateSnapTo(targetX: Int, targetY: Int) {
        val params = overlayParams ?: return
        val startX = params.x
        val startY = params.y
        if (startX == targetX && startY == targetY) return
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SNAP_ANIMATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                params.x = (startX + (targetX - startX) * f).roundToInt()
                params.y = (startY + (targetY - startY) * f).roundToInt()
                updateOverlayLayout()
            }
            start()
        }
    }

    companion object {
        private const val BUBBLE_SIZE_DP = 56
        private const val EDGE_MARGIN_DP = 10
        private const val DEFAULT_VERTICAL_FRACTION = 0.42f
        private const val UNSET_Y = -1
        private const val HIDE_DEBOUNCE_MS = 350L
        private const val COPIED_NOTICE_MS = 2_800L
        private const val ERROR_NOTICE_MS = 3_500L
        private const val CLIPBOARD_RESTORE_DELAY_MS = 350L
        private const val SNAP_ANIMATION_MS = 180L
        private const val CLIP_LABEL = "Munia"
        private val TRACKED_EVENT_TYPES = setOf(
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
        )

        /** Debug-only ADB verification broadcast actions (`BuildConfig.DEBUG` guarded). */
        internal const val ACTION_DEBUG_INSERT_TEXT = "dev.munia.android.debug.FLOATING_INSERT_TEXT"
        internal const val ACTION_DEBUG_TOGGLE_RECORDING = "dev.munia.android.debug.FLOATING_TOGGLE_RECORDING"
        internal const val ACTION_DEBUG_DUMP_STATE = "dev.munia.android.debug.FLOATING_DUMP_STATE"
        internal const val EXTRA_TEXT = "text"

        /** Live in-process flag indicating whether Android currently has this service bound. */
        @Volatile
        internal var isConnected: Boolean = false
            private set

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
