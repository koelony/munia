package dev.munia.android

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.NoCopySpan
import android.text.Spanned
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
 * an active keyboard without switching input methods.
 */
class MuniaFloatingService : AccessibilityService() {
    private enum class NoticeAction { DISMISS, REQUEST_MIC, OPEN_SETTINGS }

    private val stateMachine = FloatingBubbleStateMachine(FloatingBubbleState.HIDDEN)
    private val main = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var touchTracker: BubbleTouchTracker

    private var capture: Capture? = null
    private var dictation: RelayDictation? = null
    private var sections: DictationSections? = null
    @Volatile private var job = 0
    private var translating = false
    private var startingFgs = false
    private var startedAt = 0L
    private var sessionStartedAt = 0L
    private var stopAt = 0L
    private var insertedAny = false
    private val result = BubbleResult()
    private var rawReason: RawDictationReason? = null
    private var gapCount = 0
    private var editorAnchor: BubbleEditorSnapshot? = null
    private var pendingTap: Runnable? = null
    private var destination: BubbleDestination<AccessibilityNodeInfo>? = null

    private var editableFocused = false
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
    private var noticeDetail = ""

    private var prefsRegistered = false
    private var copyButton: TextView? = null
    private var rawButton: TextView? = null
    private var settingsButton: TextView? = null
    private var dismissButton: TextView? = null
    private var keyboardRegistered = false
    private var ownKeyboard = false
    private val keyboardObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            updateKeyboard()
            refreshFocusAndVisibility()
        }
    }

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
            editableFocused = true
            focusedIsPassword = false
            return@Runnable
        }
        if (node != null && isNodePassword(node)) {
            focusedIsPassword = true
            editableFocused = false
        } else {
            focusedIsPassword = false
            if (!stateMachine.isBusy) editableFocused = false
        }
        if (!stateMachine.isBusy) {
            hideOverlay(force = false)
        }
    }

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

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (!BuildConfig.FLOATING_BUBBLE) return
        windowManager = getSystemService(WindowManager::class.java)
        prefs = getSharedPreferences(FloatingBubbleContract.PREFS_NAME, MODE_PRIVATE)
        val slop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        touchTracker = BubbleTouchTracker(slop, maxOf(slop * 2, dp(32).toFloat()), ViewConfiguration.getLongPressTimeout().toLong())
        if (capture == null) capture = Capture(this)
        if (!prefsRegistered) {
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
            prefsRegistered = true
        }
        if (!keyboardRegistered) {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD), false, keyboardObserver,
            )
            keyboardRegistered = true
        }
        updateKeyboard()
        MuniaLog.i("MuniaFloatingService connected (enabled=${isBubbleEnabled()})")
        refreshFocusAndVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> destination?.accepts(event.source?.fieldIdentity())
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                val anchor = editorAnchor
                if (anchor != null) {
                    val current = findFocusedInputNode()
                    if (destination?.accepts(current?.fieldIdentity()) != true ||
                        current?.editorSnapshot() != anchor) editorAnchor = null
                }
            }
        }
        if (event.eventType in TRACKED_EVENT_TYPES) {
            refreshFocusAndVisibility()
        }
    }

    override fun onInterrupt() {
        MuniaLog.i("MuniaFloatingService interrupted")
        if (stateMachine.isBusy) captureFailed(getString(R.string.floating_bubble_mic_failed))
        else cancelPendingTap()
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
        main.removeCallbacks(hideRunnable)
        main.removeCallbacks(noticeDismissRunnable)
        main.removeCallbacks(tickRunnable)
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
        if (keyboardRegistered) {
            contentResolver.unregisterContentObserver(keyboardObserver)
            keyboardRegistered = false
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
        val selected = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        ownKeyboard = selected?.let(ComponentName::unflattenFromString) == ComponentName(this, MuniaKeyboard::class.java)
        if (!ownKeyboard) return
        cancelPendingTap()
        destination = null
        editorAnchor = null
        if (startingFgs) cancelActiveSession(resetToIdle = true)
        else if (stateMachine.state == FloatingBubbleState.RECORDING) stopRecording()
    }

    private fun refreshFocusAndVisibility() {
        if (ownKeyboard) {
            detachOverlay()
            return
        }
        if (!isBubbleEnabled()) {
            main.removeCallbacks(hideRunnable)
            if (!stateMachine.isBusy) hideOverlay(force = false)
            return
        }

        val focused = findFocusedInputNode()
        val field = focused?.fieldIdentity()
        destination?.accepts(field)
        editableFocused = field != null
        focusedIsPassword = focused?.let(::isNodePassword) == true
        if (stateMachine.state == FloatingBubbleState.RESULT_PENDING ||
            stateMachine.state == FloatingBubbleState.RESULT_NOTICE
        ) {
            if (!overlayAttached) renderOverlay()
            return
        }
        if (focusedIsPassword) {
            main.removeCallbacks(hideRunnable)
            if (!stateMachine.isBusy && stateMachine.state != FloatingBubbleState.ERROR) hideOverlay(force = false)
            return
        }
        if (editableFocused) {
            main.removeCallbacks(hideRunnable)
            if (stateMachine.show() || !overlayAttached) renderOverlay()
            return
        }

        if (!stateMachine.isBusy && stateMachine.state != FloatingBubbleState.ERROR &&
            stateMachine.state != FloatingBubbleState.RESULT_PENDING
        ) {
            main.removeCallbacks(hideRunnable)
            main.postDelayed(hideRunnable, HIDE_DEBOUNCE_MS)
        }
    }

    private fun findFocusedInputNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf {
            it.windowId == root.windowId && it.refresh() && it.isFocused
        }
    }

    private fun AccessibilityNodeInfo.fieldIdentity(): BubbleField<AccessibilityNodeInfo>? {
        if (!isFocused || !isEditable || isNodePassword(this)) return null
        return BubbleField(windowId, packageName?.toString() ?: return null, this)
    }

    private fun isNodePassword(node: AccessibilityNodeInfo): Boolean =
        FloatingTextInsertion.isPasswordField(node.isPassword, node.inputType)

    private fun dispatchGesture(gesture: BubbleGestureOutcome) {
        stateMachine.action(gesture, VoicePreferences(this).floatingBubbleTapMode, dockedEdge)?.let(::dispatchAction)
    }

    private fun dispatchAction(action: BubbleAction): Boolean {
        if (ownKeyboard || action !in stateMachine.availableActions(sections?.polishing == true)) return false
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
            BubbleAction.MOVE_LEFT, BubbleAction.MOVE_RIGHT, BubbleAction.MOVE_UP, BubbleAction.MOVE_DOWN -> {
                when (action) {
                    BubbleAction.MOVE_LEFT -> dockedEdge = BubbleEdge.LEFT
                    BubbleAction.MOVE_RIGHT -> dockedEdge = BubbleEdge.RIGHT
                    BubbleAction.MOVE_UP -> dockedY -= dp(64)
                    BubbleAction.MOVE_DOWN -> dockedY += dp(64)
                    else -> Unit
                }
                dockedY = dockedY.coerceIn(currentOverlayBounds().minY, currentOverlayBounds().maxY)
                renderOverlay()
            }
        }
        return true
    }

    private fun startVoice(mode: VoiceMode) {
        if (ownKeyboard || pendingTap != null || stateMachine.isBusy) return
        main.removeCallbacks(noticeDismissRunnable)
        val field = findFocusedInputNode()?.fieldIdentity() ?: return
        destination = BubbleDestination(field)
        editorAnchor = field.node.editorSnapshot()

        val health = RelayHealth.checkOnTap(this)
        if (showConnectionProblem(health.notice)) return

        val proceed = Runnable {
            pendingTap = null
            val current = findFocusedInputNode()?.fieldIdentity()
            if (ownKeyboard || !isBubbleEnabled() || destination?.accepts(current) != true) {
                destination = null
                editorAnchor = null
            } else if (!showConnectionProblem(RelayHealth.notice(this))) {
                val relay = SpeechSetup(this).relay
                when {
                    relay == null -> showConnectionProblem(HealthNotice("Choose a service host", "", true))
                    !RelayNative.available -> showTransientError(RelayFailure.UNAVAILABLE.title(), NoticeAction.OPEN_SETTINGS)
                    !canRecord() -> {
                        showTransientError(getString(R.string.floating_bubble_mic_required), NoticeAction.REQUEST_MIC)
                        openMicrophonePermission()
                    }
                    else -> startRecordingWithForegroundService(relay, mode)
                }
            }
        }
        if (health.checking) {
            // Give a quick check a chance to finish. Voice always pre-empts an outstanding probe.
            pendingTap = proceed
            main.postDelayed(proceed, TAP_CHECK_GRACE_MS)
        } else proceed.run()
    }

    private fun showConnectionProblem(notice: HealthNotice?): Boolean {
        if (notice?.error != true) return false
        showTransientError(notice.title, NoticeAction.OPEN_SETTINGS, notice.advice)
        return true
    }

    private fun cancelPendingTap() {
        pendingTap?.let(main::removeCallbacks)
        pendingTap = null
    }

    private fun startRecordingWithForegroundService(relay: RelayDevice, mode: VoiceMode) {
        val token = ++job
        val route = DictationRoute(this, relay) { token == job }
        val translation = if (mode == VoiceMode.TRANSLATE) TranslationTake(VoicePreferences(this).target) else null
        val origin = RelayHealth.origin(this, relay)
        RelayHealth.voiceActive(this, true)
        startingFgs = true
        if (!stateMachine.isVisible) stateMachine.show()
        ensureOverlayViews()
        stateMachine.startRecording()
        noticeAction = NoticeAction.DISMISS
        levelMeter?.reset()
        timerLabel?.text = clock(0)
        detailLabel?.text = getString(R.string.voice_opening)
        renderOverlay()

        FloatingMicForegroundService.ensureStarted(this, onStopped = {
            if (token == job) captureFailed(getString(R.string.floating_bubble_mic_failed))
        }) { ready ->
            if (token != job) return@ensureStarted
            startingFgs = false
            if (ready && route.isCurrent()) {
                beginCapture(token, relay, route, origin, translation)
            } else {
                FloatingMicForegroundService.stop(this)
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
        token: Int, relay: RelayDevice, route: DictationRoute, origin: HealthTarget, translation: TranslationTake?,
    ) {
        val activeCapture = capture ?: Capture(this).also { capture = it }
        insertedAny = false
        rawReason = null
        gapCount = 0
        result.clear()
        val pipeline = if (translation != null) null else DictationSections(this, relay, origin, route::isCurrent, ::renderOverlay, {}) { section, outcome ->
            if (token == job) deliverSection(relay, section, outcome)
        }
        sections = pipeline
        val session = RelayDictation(this, relay, dictationListener(token, relay, route, pipeline, translation), route)
        dictation = session
        activeCapture.start(
            ChunkPolicy.MAX_RECORDING_SECONDS,
            Chunker(),
            { piece -> if (token == job) session.chunk(piece) else piece.file.delete() },
            { started, limitSeconds ->
                if (token == job) {
                    startedAt = started
                    sessionStartedAt = started
                    stopAt = started + stopAfterMillis(limitSeconds)
                    detailLabel?.text = if (translation == null) getString(R.string.floating_bubble_recording)
                        else getString(R.string.voice_translating, translation.target.title)
                    redockOverlay()
                    main.removeCallbacks(tickRunnable)
                    tickRunnable.run()
                }
            },
            { peak -> if (token == job) levelMeter?.push(peak) },
        ) { take ->
            if (token != job) return@start
            FloatingMicForegroundService.stop(this)
            main.removeCallbacks(tickRunnable)
            take.fold(
                {
                    stateMachine.stopRecording()
                    statusLabel?.setText(R.string.floating_bubble_processing)
                    renderOverlay()
                    session.recordingEnded()
                },
                { error -> captureFailed(error.message ?: "Recording failed. Try again.") },
            )
        }
    }

    private fun captureFailed(message: String) {
        ++job
        sections?.recoverUndelivered()?.forEach { result.deliver(it.text) { false } }
        stopVoice()
        if (result.pending) {
            noticeDetail = message
            stateMachine.finishPending()
            renderOverlay()
        } else showTransientError(message)
    }

    private fun stopVoice() {
        cancelPendingTap()
        destination = null
        editorAnchor = null
        startingFgs = false
        translating = false
        main.removeCallbacks(tickRunnable)
        sections?.discard()
        sections = null
        dictation?.cancel()
        dictation = null
        capture?.discard()
        FloatingMicForegroundService.stop(this)
        RelayHealth.voiceActive(this, false)
    }

    private fun stopRecording() {
        if (stateMachine.state != FloatingBubbleState.RECORDING) return
        if (startingFgs) {
            cancelActiveSession(resetToIdle = true)
            return
        }
        main.removeCallbacks(tickRunnable)
        capture?.stop()
        stateMachine.stopRecording()
        statusLabel?.text = getString(R.string.floating_bubble_processing)
        detailLabel?.text = getString(R.string.voice_finishing)
        renderOverlay()
    }

    private fun cancelActiveSession(resetToIdle: Boolean) {
        job++
        stopVoice()
        main.removeCallbacks(noticeDismissRunnable)
        clearPendingResult()
        if (resetToIdle) {
            stateMachine.cancel()
            noticeAction = NoticeAction.DISMISS
            if (isBubbleEnabled() && !focusedIsPassword && editableFocused) {
                renderOverlay()
            } else {
                hideOverlay(force = false)
            }
        }
    }

    private fun dictationListener(
        token: Int, relay: RelayDevice, route: DictationRoute, pipeline: DictationSections?, translation: TranslationTake?,
    ) = object : RelayDictation.Listener {
        override fun reconnecting() {
            if (token != job || pipeline?.polishing == true || translating) return
            val label = getString(R.string.relay_connecting)
            detailLabel?.text = label
            if (stateMachine.state == FloatingBubbleState.PROCESSING) {
                statusLabel?.text = label
            }
            renderOverlay()
        }

        override fun progress(done: Int, pending: Int) {
            if (token != job || pipeline?.polishing == true || translating) return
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
            if (translation == null) checkNotNull(pipeline).add(text, gaps, last)
            else {
                val source = translation.accept(text, gaps.firstOrNull()?.second, last) ?: return
                finishTranslation(token, relay, route, translation, source)
            }
        }
    }

    private fun finishTranslation(
        token: Int, relay: RelayDevice, route: DictationRoute, translation: TranslationTake, source: String,
    ) {
        dictation = null
        val failure = translation.failure
        if (failure != null || source.isBlank()) {
            showTransientError(failure?.title(relay) ?: getString(R.string.floating_bubble_no_speech))
            return
        }
        if (!route.isCurrent()) {
            showTransientError(getString(R.string.floating_bubble_route_changed), NoticeAction.OPEN_SETTINGS)
            return
        }
        translating = true
        statusLabel?.text = getString(R.string.floating_bubble_translating, translation.target.title)
        renderOverlay()
        RelayClient.translate(this, relay, source, translation.target, route) { event ->
            if (token != job) return@translate
            when (event) {
                RelayEvent.Reconnecting -> {
                    statusLabel?.setText(R.string.relay_connecting)
                    renderOverlay()
                }
                is RelayEvent.Transcript -> {
                    translating = false
                    if (event.text.isBlank()) showTransientError(getString(R.string.floating_bubble_translate_failed))
                    else deliverSection(relay, DictationSection(source, emptyList(), true), DictationResult(event.text))
                }
                is RelayEvent.Failed -> {
                    translating = false
                    if (!route.isCurrent()) {
                        showTransientError(getString(R.string.floating_bubble_route_changed), NoticeAction.OPEN_SETTINGS)
                    } else showTransientError(event.failure.title(relay))
                }
                else -> Unit
            }
        }
    }

    private fun deliverSection(device: RelayDevice, section: DictationSection, outcome: DictationResult) {
        val inserted = result.deliver(outcome.text, ::deliverTranscript)
        if (inserted) insertedAny = true
        if (outcome.rawReason != null) rawReason = outcome.rawReason
        gapCount += section.gaps.size
        if (!section.last) {
            detailLabel?.text = outcome.rawReason?.let { rawDictationNotice(this, it, inserted) }
                ?: getString(R.string.floating_bubble_recording)
            statusLabel?.setText(R.string.floating_bubble_processing)
            renderOverlay()
            return
        }

        dictation = null
        sections = null
        destination = null
        editorAnchor = null
        RelayHealth.voiceActive(this, false)
        val gapNotice = if (gapCount > 0) resources.getQuantityString(R.plurals.floating_bubble_gaps, gapCount, gapCount)
            else null
        val rawNotice = rawReason?.let { rawDictationNotice(this, it, !result.pending) }
        noticeDetail = listOfNotNull(gapNotice, rawNotice).joinToString("\n")
        when {
            result.pending -> {
                stateMachine.finishPending()
                renderOverlay()
            }
            !insertedAny && section.gaps.isNotEmpty() -> {
                val failure = section.gaps.first().second
                showTransientError(failure.title(device),
                    if (failure == RelayFailure.NOT_APPROVED) NoticeAction.OPEN_SETTINGS else NoticeAction.DISMISS)
            }
            insertedAny -> {
                stateMachine.finishInserted()
                if (noticeDetail.isNotBlank()) {
                    stateMachine.note(noticeDetail)
                    scheduleNoticeDismiss(ERROR_NOTICE_MS)
                    renderOverlay()
                } else if (editableFocused && !focusedIsPassword) renderOverlay()
                else hideOverlay(force = false)
            }
            else -> showTransientError(getString(R.string.floating_bubble_no_speech))
        }
    }

    private fun AccessibilityNodeInfo.editorSnapshot(): BubbleEditorSnapshot? {
        if (fieldIdentity() == null || className != "android.widget.EditText" ||
            actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } ||
            actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION }
        ) return null
        val content = text
        val hasSpans = content is Spanned && content.getSpans(0, content.length, Any::class.java).any { it !is NoCopySpan }
        if (!FloatingTextInsertion.supportsPlainRewrite(className, inputType, hasSpans)) return null
        if (isShowingHintText) return BubbleEditorSnapshot("", 0, 0)
        val value = content?.toString().orEmpty()
        return BubbleEditorSnapshot(value, textSelectionStart, textSelectionEnd)
    }

    private fun deliverTranscript(transcript: String): Boolean {
        val node = findFocusedInputNode() ?: return false
        if (ownKeyboard || destination?.accepts(node.fieldIdentity()) != true) return false
        val edit = editorAnchor?.insertion(node.editorSnapshot(), transcript) ?: return false
        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, edit.fullText)
        }
        val accepted = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs) }.getOrDefault(false)
        val verified = findFocusedInputNode() ?: return false
        if (!accepted || destination?.accepts(verified.fieldIdentity()) != true ||
            verified.editorSnapshot()?.text != edit.fullText) return false

        val selectionArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, edit.cursorPosition)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, edit.cursorPosition)
        }
        val selected = runCatching {
            verified.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectionArgs)
        }.getOrDefault(false)
        editorAnchor = if (selected) BubbleEditorSnapshot(edit.fullText, edit.cursorPosition, edit.cursorPosition) else null
        return true
    }

    private fun clearPendingResult() {
        result.clear()
        noticeDetail = ""
        statusLabel?.text = ""
    }

    private fun copyPendingResult() {
        if (stateMachine.state != FloatingBubbleState.RESULT_PENDING || !result.pending) return
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText("Munia", result.text)
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        if (runCatching { clipboard.setPrimaryClip(clip) }.isSuccess) dismissNotice()
        else {
            noticeDetail = getString(R.string.floating_bubble_copy_failed)
            renderOverlay()
        }
    }

    private fun showTransientError(message: String, action: NoticeAction = NoticeAction.DISMISS, advice: String = "") {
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

    private fun onNoticeTapped() {
        val action = noticeAction
        dismissNotice()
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
            accessibilityDelegate = bubbleAccessibility
            setOnClickListener { dispatchGesture(BubbleGestureOutcome.TAP) }
            setOnTouchListener(bubbleTouchListener())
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
            maxLines = 3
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
            setOnClickListener { dispatchAction(BubbleAction.CANCEL) }
            setOnTouchListener(bubbleTouchListener())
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
            setOnClickListener { dispatchAction(BubbleAction.FINISH) }
            setOnTouchListener(bubbleTouchListener())
        }

        fun action(text: String, click: () -> Unit) = ui.label(text, 14f, colors.ink, strong = true).apply {
            minHeight = ui.dp(MIN_TOUCH_DP)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(9), ui.dp(4), ui.dp(9), ui.dp(4))
            setOnClickListener { click() }
        }
        val copy = action(getString(android.R.string.copy), ::copyPendingResult)
        val raw = action(getString(R.string.relay_use_raw_text)) { dispatchAction(BubbleAction.USE_RAW) }.apply {
            setOnTouchListener(bubbleTouchListener())
        }
        val settings = action(getString(R.string.voice_open_setup), ::onNoticeTapped)
        val dismiss = action(getString(R.string.floating_bubble_dismiss), ::dismissNotice)
        copyButton = copy
        rawButton = raw
        settingsButton = settings
        dismissButton = dismiss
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
            addView(ui.row().apply {
                addView(raw)
                addView(copy)
                addView(settings)
                addView(dismiss)
            }, LinearLayout.LayoutParams(-2, -2))
            accessibilityDelegate = bubbleAccessibility
            setOnClickListener { dispatchGesture(BubbleGestureOutcome.TAP) }
            setOnTouchListener(bubbleTouchListener())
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
        if (ownKeyboard || !stateMachine.isVisible) {
            detachOverlay()
            return
        }
        ensureOverlayViews()
        val ui = themedContext()
        val colors = ui.brand
        val state = stateMachine.state

        compactBubble?.visibility = if (state == FloatingBubbleState.IDLE) View.VISIBLE else View.GONE
        expandedPill?.apply {
            visibility = if (stateMachine.isExpanded) View.VISIBLE else View.GONE
            isClickable = state == FloatingBubbleState.RECORDING
            isScreenReaderFocusable = stateMachine.isBusy
        }

        val waitingForCopy = state == FloatingBubbleState.RESULT_PENDING
        val actionRequired = state == FloatingBubbleState.ERROR && noticeAction != NoticeAction.DISMISS
        val polishing = sections?.polishing == true
        copyButton?.visibility = if (waitingForCopy) View.VISIBLE else View.GONE
        rawButton?.visibility = if (state == FloatingBubbleState.PROCESSING && polishing) View.VISIBLE else View.GONE
        settingsButton?.apply {
            visibility = if (actionRequired) View.VISIBLE else View.GONE
            setText(if (noticeAction == NoticeAction.REQUEST_MIC) R.string.floating_settings_allow_mic else R.string.voice_open_setup)
        }
        dismissButton?.visibility = if (waitingForCopy || actionRequired) View.VISIBLE else View.GONE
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
                if (polishing) detailLabel?.setText(R.string.relay_polishing_section)
                else if (detailLabel?.text.isNullOrBlank()) detailLabel?.setText(R.string.floating_bubble_recording)
            }
            FloatingBubbleState.PROCESSING -> {
                recordingDot?.visibility = View.GONE
                processingSpinner?.visibility = View.VISIBLE
                noticeIcon?.visibility = View.GONE
                timerLabel?.visibility = View.GONE
                levelMeter?.visibility = View.GONE
                statusLabel?.visibility = View.VISIBLE
                statusLabel?.setTextColor(colors.ink)
                if (polishing) statusLabel?.setText(R.string.relay_polishing)
                else if (statusLabel?.text.isNullOrBlank()) statusLabel?.setText(R.string.floating_bubble_processing)
                cancelButton?.visibility = if (polishing) View.GONE else View.VISIBLE
                stopButton?.visibility = View.GONE
                detailLabel?.visibility = View.GONE
            }
            FloatingBubbleState.RESULT_PENDING -> {
                recordingDot?.visibility = View.GONE
                processingSpinner?.visibility = View.GONE
                noticeIcon?.visibility = View.VISIBLE
                timerLabel?.visibility = View.GONE
                levelMeter?.visibility = View.GONE
                statusLabel?.visibility = View.VISIBLE
                statusLabel?.setTextColor(colors.success)
                statusLabel?.setText(R.string.floating_bubble_copy_ready)
                cancelButton?.visibility = View.GONE
                stopButton?.visibility = View.GONE
                detailLabel?.visibility = View.GONE
            }
            FloatingBubbleState.ERROR, FloatingBubbleState.RESULT_NOTICE -> {
                recordingDot?.visibility = View.GONE
                processingSpinner?.visibility = View.GONE
                noticeIcon?.visibility = View.VISIBLE
                timerLabel?.visibility = View.GONE
                levelMeter?.visibility = View.GONE
                statusLabel?.visibility = View.VISIBLE
                statusLabel?.setTextColor(if (state == FloatingBubbleState.ERROR) colors.redText else colors.ink)
                statusLabel?.text = stateMachine.statusMessage.orEmpty()
                cancelButton?.visibility = View.GONE
                stopButton?.visibility = View.GONE
                detailLabel?.visibility = View.GONE
            }
            else -> Unit
        }

        if (state == FloatingBubbleState.ERROR || waitingForCopy) {
            detailLabel?.visibility = if (noticeDetail.isBlank()) View.GONE else View.VISIBLE
            detailLabel?.setTextColor(colors.soft)
            detailLabel?.text = noticeDetail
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

    private fun bubbleTouchListener(): View.OnTouchListener {
        var initialState = FloatingBubbleState.HIDDEN
        return View.OnTouchListener { view, event ->
            val params = overlayParams ?: return@OnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    initialState = stateMachine.state
                    touchTracker.onDown(event.rawX, event.rawY, params.x, params.y, event.eventTime,
                        canDrag = initialState == FloatingBubbleState.IDLE)
                    view.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (stateMachine.state == initialState) {
                        touchTracker.onMove(event.rawX, event.rawY, event.eventTime, currentOverlayBounds())?.let { (x, y) ->
                            params.x = x
                            params.y = y
                            updateOverlayLayout()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                    val gesture = touchTracker.onUp(event.rawX, event.rawY, event.eventTime)
                    if (stateMachine.state == initialState) when (gesture) {
                        BubbleGestureOutcome.TAP -> view.performClick()
                        BubbleGestureOutcome.DRAG -> settlePosition(params)
                        else -> dispatchGesture(gesture)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                    if (touchTracker.dragging) settlePosition(params)
                    touchTracker.cancel()
                    true
                }
                else -> true
            }
        }
    }

    private fun settlePosition(params: WindowManager.LayoutParams) {
        val snapped = BubbleGeometry.snapToNearestEdge(params.x, params.y, currentOverlayBounds())
        dockedEdge = snapped.edge
        dockedY = snapped.y
        animateSnapTo(snapped.x, snapped.y)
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
        private const val TAP_CHECK_GRACE_MS = 150L
        private const val BUBBLE_SIZE_DP = 56
        private const val EDGE_MARGIN_DP = 10
        private const val DEFAULT_VERTICAL_FRACTION = 0.42f
        private const val UNSET_Y = -1
        private const val HIDE_DEBOUNCE_MS = 350L
        private const val ERROR_NOTICE_MS = 3_500L
        private const val SNAP_ANIMATION_MS = 180L
        private val TRACKED_EVENT_TYPES = setOf(
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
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
