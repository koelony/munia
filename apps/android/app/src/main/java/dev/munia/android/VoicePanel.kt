package dev.munia.android

import android.animation.LayoutTransition
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout

internal enum class VoiceMode(val title: String) {
    DICTATE("Dictate"), TRANSLATE("Translate"),
}

/**
 * Dictate and Translate controls shared by the app and the keyboard. Idle shows the actions and the
 * last result; recording shows a red dot, the elapsed time, an input meter, Stop and Cancel.
 */
internal class VoicePanel(
    private val context: Context,
    private val capture: Capture,
    private val targetInHeader: Boolean = false,
    private val beforeStart: () -> Unit = {},
    /** Inserts a Relay transcript into the focused field; returns false when no field took it. */
    private val insert: ((String) -> Boolean)? = null,
    /** Opens the device pairing section in Settings. */
    private val openSetup: (() -> Unit)? = null,
    private val onSettingsActionChanged: (Boolean) -> Unit = {},
    /** Shown above the actions while idle, such as the keyboard's cursor trackpad. */
    private val accessory: View? = null,
    private val openLanguages: (() -> Unit)? = null,
    private val requestPermission: () -> Unit,
) {
    /** Increments whenever a take or Relay job is superseded, so stale results are ignored. */
    private var job = 0
    private var sending = false
    private var dictation: RelayDictation? = null
    private var polish: PolishAttempt? = null
    private var connectionNotice: HealthNotice? = null
    private var mayShowConnection = true
    private var selectableResult = false
    private val showConnectionAfterResult = Runnable {
        mayShowConnection = true
        if (connectionNotice != null) refreshConnectionNotice()
    }
    private var finishPolish: ((String?, RawDictationReason?) -> Unit)? = null
    private val polishHandler = Handler(Looper.getMainLooper())
    private val polishDeadline = Runnable { updatePolishDeadline() }
    private var sessionStartedAt = 0L
    private var hinted = false
    private var recordedMs = 0L
    private var insertedAny = false
    /** In-app Relay text across sessions; the keyboard inserts instead. */
    private val transcript = mutableListOf<String>()
    private val preferences = VoicePreferences(context)
    private val colors = context.brand
    private var pending: VoiceMode? = null
    private var startedAt = 0L
    private var stopAt = 0L
    private val headline = context.label("", 15f, colors.ink, strong = true).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val detail = context.label("", 14f, colors.soft).apply { setLineSpacing(0f, 1.15f) }
    private val polishNotice = context.label("", 13f, colors.soft).apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val useRawText = rawTextControl()
    private val useRawWhileRecording = if (targetInHeader) rawTextControl() else null
    private val timer = context.label("", 15f, colors.ink, strong = true).apply {
        setFontFeatureSettings("tnum")
        minWidth = context.dp(44)
    }
    private val meter = LevelMeter(context)
    private val settingsAction = context.button(context.getString(R.string.voice_open_setup), Emphasis.PRIMARY) {
        openSetup?.invoke()
    }.apply {
        minimumHeight = context.dp(52)
        visibility = View.GONE
    }
    private val meterRow = context.row().apply {
        if (targetInHeader) minimumHeight = context.dp(MIN_TOUCH_DP)
        addView(View(context).apply {
            background = context.rounded(colors.red, 5)
            inaccessibleDecoration()
        }, LinearLayout.LayoutParams(context.dp(10), context.dp(10)).apply { marginEnd = context.dp(8) })
        addView(timer, LinearLayout.LayoutParams(-2, -2))
        addView(meter, LinearLayout.LayoutParams(0, context.dp(28), 1f).apply { marginStart = context.dp(8) })
        useRawWhileRecording?.let {
            addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(8) })
        }
    }
    private val narrow = context.resources.configuration.run { screenWidthDp / fontScale < 285 }
    private val ready = if (narrow) context.column() else context.row()
    private val recording = if (narrow) context.column() else context.row()
    private val stop: Button = context.button("Stop", Emphasis.PRIMARY, ::finishRecording)

    private val translationTarget = TranslationTarget(context, preferences, compact = targetInHeader)
    val target = translationTarget.button
    private val targetControls = if (openLanguages == null || targetInHeader) target
        else context.translationTargetRow(target, openLanguages)

    val view = context.column().apply {
        if (targetInHeader) {
            // Reserve the ordinary status lines and both control rows so voice state changes
            // don't resize the IME. Longer messages can still grow beyond the status minimum.
            addView(context.column().apply {
                minimumHeight = headline.lineHeight + 2 * detail.lineHeight + context.dp(12)
                addStatusLines(gap = 6)
            })
            addView(keyboardControls())
        } else {
            addStatusLines()
            addView(useRawText, LinearLayout.LayoutParams(-2, -2))
            addView(meterRow, block())
            addView(targetControls, LinearLayout.LayoutParams(if (openLanguages == null) -2 else -1, -2).apply {
                bottomMargin = context.dp(2)
            })
            accessory?.let { addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(4) }) }
            addView(actionSlot())
        }
    }

    private fun LinearLayout.addStatusLines(gap: Int = 10) {
        addView(headline, block(gap))
        addView(detail, block(gap))
        addView(polishNotice, block(gap))
    }

    private fun actionSlot() = FrameLayout(context).apply {
        addView(ready, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        addView(recording, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        addView(settingsAction, FrameLayout.LayoutParams(-1, -1))
    }

    private fun keyboardControls() = object : LinearLayout(context) {
        private val auxiliary = FrameLayout(context).apply {
            addView(meterRow, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
            accessory?.let { addView(it, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL)) }
            addView(useRawText, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
        }
        private val actions = actionSlot()

        init {
            orientation = VERTICAL
            addView(auxiliary, LayoutParams(-1, -2).apply { bottomMargin = context.dp(4) })
            addView(actions)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            if (settingsAction.visibility != View.VISIBLE) return
            // Give the Settings button space from the hidden cursor strip without resizing the IME.
            val transfer = (context.dp(72) - actions.measuredHeight).coerceIn(0, auxiliary.measuredHeight)
            if (transfer == 0) return
            val width = MeasureSpec.makeMeasureSpec(measuredWidth, MeasureSpec.EXACTLY)
            auxiliary.measure(width, MeasureSpec.makeMeasureSpec(auxiliary.measuredHeight - transfer, MeasureSpec.EXACTLY))
            actions.measure(width, MeasureSpec.makeMeasureSpec(actions.measuredHeight + transfer, MeasureSpec.EXACTLY))
        }
    }

    private fun showIdleActions(blocked: Boolean) {
        val openSettings = blocked && openSetup != null
        if ((settingsAction.visibility == View.VISIBLE) != openSettings) {
            // Keep each gesture with the view it started on. A pending voice click must not
            // become a click on the replacement button, and vice versa.
            ready.cancelPendingInputEvents()
            settingsAction.cancelPendingInputEvents()
            onSettingsActionChanged(openSettings)
            if (!targetInHeader) {
                detail.layoutParams = (detail.layoutParams as LinearLayout.LayoutParams).apply {
                    bottomMargin = context.dp(if (openSettings) 16 else 10)
                }
            }
        }
        settingsAction.visibility = if (openSettings) View.VISIBLE else View.GONE
        accessory?.showControl(!openSettings)
        ready.visibility = if (openSettings) View.INVISIBLE else View.VISIBLE
        targetControls.visibility = when {
            !openSettings -> View.VISIBLE
            targetInHeader -> View.INVISIBLE
            else -> View.GONE
        }
    }

    private fun rawTextControl() =
        context.control(context.getString(R.string.relay_use_raw_text), Color.TRANSPARENT, colors.slate) {
            finishPolish?.invoke(null, RawDictationReason.CANCELLED)
        }.apply {
            setPaddingRelative(0, paddingTop, paddingEnd, paddingBottom)
            visibility = View.GONE
        }

    private fun View.showControl(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else if (targetInHeader) View.INVISIBLE else View.GONE
    }

    private fun block(gap: Int = 10) = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(gap) }

    init {
        // The app can animate its height changes. In the IME, lay out each action row directly
        // against the frame's safe bottom edge when the recording UI changes.
        if (!targetInHeader) {
            view.layoutTransition = LayoutTransition().apply {
                enableTransitionType(LayoutTransition.CHANGING)
                setDuration(180)
            }
        }
        if (targetInHeader) {
            headline.isSingleLine = true
            headline.ellipsize = TextUtils.TruncateAt.END
            detail.maxLines = 2
            detail.ellipsize = TextUtils.TruncateAt.END
        }
        // Primary on the right, under the thumb: Translate, then Dictate.
        for (choice in listOf(VoiceMode.TRANSLATE, VoiceMode.DICTATE)) {
            val primary = choice == VoiceMode.DICTATE
            val action = context.button(choice.title, if (primary) Emphasis.PRIMARY else Emphasis.SECONDARY) {
                startRecording(choice)
            }
            action.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (choice == VoiceMode.DICTATE) R.drawable.ic_microphone else R.drawable.ic_translate, 0, 0, 0)
            action.compoundDrawableTintList = ColorStateList.valueOf(action.currentTextColor)
            addAction(ready, action)
        }
        stop.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_stop, 0, 0, 0)
        stop.compoundDrawableTintList = ColorStateList.valueOf(stop.currentTextColor)
        addAction(recording, context.button("Cancel", Emphasis.SECONDARY) { discard() })
        addAction(recording, stop)
        refreshTarget()
        idle()
    }

    private fun finishRecording() {
        capture.stop()
        endTimer()
        headline.setText(R.string.voice_finishing)
        headline.setTextColor(colors.ink)
        stop.isEnabled = false
    }

    private fun addAction(row: LinearLayout, action: View) {
        action.minimumHeight = context.dp(52)
        if (row.orientation == LinearLayout.VERTICAL) {
            if (row.childCount > 0) row.gap(6)
            row.addView(action)
            return
        }
        row.addView(action, LinearLayout.LayoutParams(0, -2, 1f).apply {
            if (row.childCount > 0) marginStart = context.dp(8)
        })
    }

    fun refreshTarget() = translationTarget.refresh()

    fun permissionResult(granted: Boolean) {
        val choice = pending ?: return
        pending = null
        if (granted) startRecording(choice)
        else idle("Microphone access is off", "Allow it in Android settings to record.", error = true)
    }

    private fun startRecording(choice: VoiceMode) {
        if (capture.active || sending || settingsAction.visibility == View.VISIBLE) return
        val setup = SpeechSetup(context)
        val relay = setup.relay
        setupProblem(relay)?.let { (title, advice) ->
            idle(title, advice, error = true, needsSetup = true)
            return
        }
        if (relay == null) return
        if (!context.canRecord()) {
            pending = choice
            requestPermission()
            return
        }
        beforeStart()
        val selected = preferences.target
        val language = selected.title
        MuniaLog.i("$choice start: surface=${if (targetInHeader) "keyboard" else "app"} backend=RELAY chunked")
        val token = ++job
        mayShowConnection = false
        polishHandler.removeCallbacks(showConnectionAfterResult)
        RelayHealth.voiceActive(this, true)
        settingsAction.visibility = View.GONE
        ready.showControl(false)
        accessory?.showControl(false)
        targetControls.visibility = View.GONE
        detail.visibility = View.GONE
        headline.setTextColor(colors.ink)
        headline.visibility = View.VISIBLE
        headline.setText(R.string.voice_opening)
        meter.reset()
        timer.text = clock(0)
        meterRow.showControl(true)
        recording.showControl(true)
        stop.isEnabled = true
        view.keepScreenOn = true
        val dictating = if (choice == VoiceMode.TRANSLATE) context.getString(R.string.voice_translating, language)
            else context.getString(R.string.voice_dictating)
        val onStarted = { startedAt: Long, limitSeconds: Int ->
            headline.text = dictating
            this.startedAt = startedAt
            sessionStartedAt = startedAt
            hinted = false
            stopAt = startedAt + stopAfterMillis(limitSeconds)
            tick.run()
        }
        transcript.clear()
        polishNotice.visibility = View.GONE
        insertedAny = false
        recordedMs = 0
        val translation = if (choice == VoiceMode.TRANSLATE) TranslationTake(selected) else null
        val origin = RelayHealth.origin(context, relay)
        val route = if (translation == null) DictationRoute(context, relay) else null
        val session = RelayDictation(context, relay, dictationListener(relay, token, dictating, translation, route, origin), route)
        dictation = session
        capture.start(ChunkPolicy.MAX_RECORDING_SECONDS, Chunker(), { piece ->
            recordedMs = piece.endMs
            session.chunk(piece)
        }, onStarted, meter::push) { result ->
            if (token != job) return@start
            result.fold(
                { take ->
                    MuniaLog.i("Take finished: ${take.milliseconds} ms in chunks, lowInput=${take.lowInput}")
                    sending = true
                    if (polish == null) busy(context.getString(R.string.relay_finishing)) else showPolishing()
                    session.recordingEnded()
                },
                {
                    MuniaLog.i("Take failed: ${it.javaClass.simpleName}")
                    session.cancel()
                    discardPolish()
                    dictation = null
                    idle("Recording stopped", it.message ?: "Recording failed. Try again.", error = true)
                },
            )
        }
    }

    private data class DictationSection(val text: String, val gaps: List<Pair<ChunkSpan, RelayFailure>>, val last: Boolean)

    /** Shows chunk progress and commits completed sections in recording order. */
    private fun dictationListener(
        device: RelayDevice,
        token: Int,
        dictating: String,
        translation: TranslationTake?,
        route: DictationRoute?,
        origin: HealthTarget,
    ) = object : RelayDictation.Listener {
        private val sections = ArrayDeque<DictationSection>()
        private val gapsSoFar = mutableListOf<Pair<ChunkSpan, RelayFailure>>()

        private fun sameRoute() = route?.isCurrent() == true

        override fun reconnecting() {
            if (token != job || polish != null) return
            detail.text = "Reconnecting…"
            detail.visibility = View.VISIBLE
        }

        override fun progress(done: Int, pending: Int) {
            if (token != job || polish != null) return
            val line = when {
                pending > 0 -> context.resources.getQuantityString(R.plurals.relay_parts_pending, pending, pending)
                done > 0 -> context.resources.getQuantityString(R.plurals.relay_parts_done, done, done)
                else -> ""
            }
            if (capture.active) {
                detail.setTextColor(colors.soft)
                detail.text = line
                detail.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
            } else if (sending && pending > 0) {
                busy(context.getString(R.string.relay_finishing))
                detail.text = line
                detail.visibility = View.VISIBLE
            }
        }

        override fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>, last: Boolean) {
            if (token != job) return
            if (translation != null) {
                val source = translation.accept(text, gaps.firstOrNull()?.second, last) ?: return
                dictation = null
                val failure = translation.failure
                if (failure != null || source.isBlank()) {
                    sending = false
                    idle(failure?.title(device) ?: "No speech recognised", failure?.advice(context, device)
                        ?: "The paired device returned no text.", error = failure != null)
                    return
                }
                busy("Translating to ${translation.target.title}…")
                RelayClient.translate(context, device, source, translation.target) { event ->
                    if (token != job) return@translate
                    when (event) {
                        RelayEvent.Reconnecting -> busy("Reconnecting…")
                        is RelayEvent.Transcript -> {
                            sending = false
                            if (event.text.isBlank()) idle("Translation failed", "The paired device returned no text.", error = true)
                            else if (insert == null) idle("Translated", event.text, transcript = true)
                            else if (insert.invoke(event.text)) idle("Inserted", "Translated to ${translation.target.title}.")
                            else idle("Translated", "The text field closed, so nothing was inserted.")
                        }
                        is RelayEvent.Failed -> {
                            sending = false
                            idle(event.failure.title(device), event.failure.advice(context, device), error = true)
                        }
                        else -> Unit
                    }
                }
                return
            }
            sections.addLast(DictationSection(text, gaps, last))
            drainSections()
        }

        private fun drainSections() {
            while (token == job && polish == null && sections.isNotEmpty()) {
                val section = sections.removeFirst()
                val raw = section.text
                val rawReason = when {
                    raw.isBlank() -> null
                    section.gaps.isNotEmpty() -> RawDictationReason.TRANSCRIPTION_GAP
                    !sameRoute() -> RawDictationReason.HOST_CHANGED
                    else -> null
                }
                if (raw.isBlank() || rawReason != null) {
                    deliver(section, DictationResult(raw, rawReason))
                    continue
                }
                val payload = polishPayload(raw)
                if (payload == null) {
                    deliver(section, DictationResult(raw, RawDictationReason.TOO_LONG))
                    continue
                }
                polishSection(device, raw, payload, ::sameRoute, origin) { result ->
                    if (token != job) return@polishSection
                    deliver(section, result)
                    drainSections()
                }
            }
        }

        private fun deliver(section: DictationSection, result: DictationResult) {
            val text = result.text
            val gaps = section.gaps
            val last = section.last
            val inserted = text.isNotBlank() && insert?.invoke(text) == true
            if (inserted) insertedAny = true
            if (text.isNotBlank() && !inserted) transcript.add(text)
            if (sameRoute() && gaps.any { it.second == RelayFailure.NOT_APPROVED }) {
                remember(device, RelayCheck(RelayFailure.NOT_APPROVED, ""))
            }
            gapsSoFar.addAll(gaps)
            showPolishNotice(result.rawReason, inserted)
            MuniaLog.i("Dictation commit: ${text.length} chars, gaps=${gaps.size}, last=$last, inserted=$inserted")
            val gapNote = (if (last) gapsSoFar else gaps).takeIf { it.isNotEmpty() }?.let { list ->
                "Couldn't transcribe ${list.joinToString { it.first.label() }}: ${list.first().second.title()}."
            }
            if (!last) {
                if (capture.active) headline.text = dictating else busy(context.getString(R.string.relay_finishing))
                detail.setTextColor(if (gapNote != null) colors.redText else colors.soft)
                detail.text = gapNote ?: if (capture.active && inserted) context.getString(R.string.relay_part_inserted) else ""
                detail.visibility = if (detail.text.isEmpty()) View.GONE else View.VISIBLE
                return
            }
            sending = false
            dictation = null
            val length = clock(((recordedMs + 500) / 1000).toInt())
            if (insert != null) {
                when {
                    transcript.isNotEmpty() -> idle("Text wasn’t inserted · $length",
                        listOfNotNull(gapNote, stitch(transcript)).joinToString("\n"), transcript = true)
                    !insertedAny && gapsSoFar.isNotEmpty() -> gapsSoFar.first().second.let {
                        idle(it.title(), "${it.advice(context, device)} Nothing was inserted.", error = true)
                    }
                    gapNote != null -> idle("Inserted with a gap · $length", gapNote, error = true)
                    insertedAny -> idle("Inserted · $length")
                    else -> idle("No speech recognised · $length", "The paired device returned no text. Nothing was inserted.")
                }
            } else {
                val all = stitch(transcript)
                when {
                    all.isBlank() && gapsSoFar.isNotEmpty() -> gapsSoFar.first().second.let {
                        idle(it.title(), it.advice(context, device), error = true)
                    }
                    gapNote != null -> idle("Transcribed with a gap · $length", "$gapNote\n$all", error = true, transcript = true)
                    all.isNotBlank() -> idle("Transcribed · $length", all, transcript = true)
                    else -> idle("No speech recognised · $length", "The paired device returned no text.")
                }
            }
        }
    }

    private fun polishSection(
        device: RelayDevice,
        raw: String,
        request: PolishRequest,
        sameRoute: () -> Boolean,
        origin: HealthTarget,
        deliver: (DictationResult) -> Unit,
    ) {
        val attempt = PolishAttempt(raw, request.timeoutMillis, SystemClock::elapsedRealtime, sameRoute)
        polish = attempt
        fun finish(answer: String?, reason: RawDictationReason?) {
            val result = attempt.complete(answer, reason) ?: return
            discardPolish()
            deliver(result)
        }
        finishPolish = ::finish
        showPolishing()
        updatePolishDeadline()
        RelayClient.polish(context, device, request.payload, attempt) { event ->
            if (polish !== attempt) return@polish
            when (event) {
                RelayEvent.Sending -> updatePolishDeadline()
                is RelayEvent.Transcript -> {
                    val reply = readPolishResponse(event.text)
                    if (reply.text != null && sameRoute()) RelayHealth.report(origin, null, ServiceHealthKind.POLISH)
                    finish(reply.text, reply.failure)
                }
                is RelayEvent.Failed -> finish(null, when (event.failure) {
                    RelayFailure.TIMEOUT -> RawDictationReason.TIMED_OUT
                    RelayFailure.HOST_FAILED -> RawDictationReason.UPDATE_HOST
                    RelayFailure.ACCOUNT_ACCESS, RelayFailure.ACCOUNT_SESSION -> RawDictationReason.HOST_CHANGED
                    else -> RawDictationReason.POLISH_FAILED
                })
                else -> Unit
            }
        }
    }

    private fun updatePolishDeadline() {
        val remaining = polish?.timeLeftMillis() ?: return
        polishHandler.removeCallbacks(polishDeadline)
        if (remaining > 0) polishHandler.postDelayed(polishDeadline, remaining)
        else finishPolish?.invoke(null, RawDictationReason.TIMED_OUT)
    }

    private fun showPolishing() {
        if (capture.active) {
            detail.setTextColor(colors.soft)
            detail.setText(R.string.relay_polishing_section)
            detail.visibility = View.VISIBLE
            (useRawWhileRecording ?: useRawText).visibility = View.VISIBLE
        } else {
            busy(context.getString(R.string.relay_polishing))
            if (!targetInHeader) ready.showControl(false)
            useRawWhileRecording?.visibility = View.GONE
            useRawText.visibility = View.VISIBLE
        }
    }

    private fun discardPolish() {
        polish?.abandon()
        polish = null
        finishPolish = null
        polishHandler.removeCallbacks(polishDeadline)
        useRawText.visibility = View.GONE
        useRawWhileRecording?.visibility = View.GONE
    }

    private fun showPolishNotice(reason: RawDictationReason?, inserted: Boolean) {
        if (reason == null) return
        val message = when (reason) {
            RawDictationReason.POLISH_FAILED -> R.string.relay_raw_failed
            RawDictationReason.TIMED_OUT -> R.string.relay_raw_timeout
            RawDictationReason.TOO_LONG -> R.string.relay_raw_too_long
            RawDictationReason.CANCELLED -> R.string.relay_raw_cancelled
            RawDictationReason.HOST_CHANGED -> R.string.relay_raw_route_changed
            RawDictationReason.TRANSCRIPTION_GAP -> R.string.relay_raw_gap
            RawDictationReason.UPDATE_HOST -> R.string.relay_raw_update_host
            RawDictationReason.NOT_CONFIGURED -> R.string.relay_raw_not_configured
            RawDictationReason.HOST_BUSY -> R.string.relay_raw_host_busy
        }
        polishNotice.text = context.getString(message, context.getString(
            if (inserted) R.string.relay_raw_inserted else R.string.relay_raw_kept,
        ))
        polishNotice.visibility = View.VISIBLE
    }

    /** Records the latest admission result for the Mac that is still saved. */
    private fun remember(device: RelayDevice, check: RelayCheck) {
        val setup = SpeechSetup(context)
        if (setup.relay == device) setup.relayCheck = check
    }

    /** A Relay job is in flight: the actions stay visible but disabled. */
    private fun busy(message: String) {
        endTimer()
        headline.setTextColor(colors.ink)
        headline.text = message
        headline.visibility = View.VISIBLE
        detail.visibility = View.GONE
        meterRow.showControl(false)
        recording.showControl(false)
        accessory?.showControl(false)
        ready.showControl(true)
        setReadyEnabled(false)
    }

    private fun setReadyEnabled(enabled: Boolean) {
        for (index in 0 until ready.childCount) ready.getChildAt(index).apply {
            isEnabled = enabled
            alpha = if (enabled) 1f else .5f
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            timer.text = clock(((now - startedAt) / 1000).toInt())
            dictation?.let { session ->
                val inSession = now - sessionStartedAt
                if (!hinted && inSession >= ChunkPolicy.SESSION_HINT_SECONDS * 1000L) {
                    hinted = true
                    headline.setText(R.string.relay_session_hint)
                    headline.setTextColor(colors.warning)
                }
                if (inSession >= ChunkPolicy.SESSION_SECONDS * 1000L) {
                    MuniaLog.i("Dictation session rollover at ${clock(((now - startedAt) / 1000).toInt())}")
                    session.rollover()
                    capture.cut()
                    sessionStartedAt = now
                    hinted = false
                    headline.setText(R.string.voice_dictating)
                    headline.setTextColor(colors.ink)
                }
            }
            if (now < stopAt) timer.postDelayed(this, 1000 - (now - startedAt) % 1000)
        }
    }

    private fun endTimer() {
        timer.removeCallbacks(tick)
        view.keepScreenOn = false
    }

    fun discard() {
        job++
        polishHandler.removeCallbacks(showConnectionAfterResult)
        RelayHealth.voiceActive(this, false)
        discardPolish()
        polishNotice.visibility = View.GONE
        dictation?.cancel()
        dictation = null
        if (sending) {
            // Requests may still finish on the Mac, but their text must not reach a later field.
            sending = false
            idle()
        }
        if (!capture.active) return
        capture.discard()
        idle("Recording cancelled")
    }

    /** Why Dictate can't produce text right now, as a title and what to do, or null when it can. */
    private fun setupProblem(device: RelayDevice?): Pair<String, String>? {
        if (device == null) return "Pair a device" to "Dictate and Translate use a paired device over Relay."
        if (!RelayNative.available)
            return RelayFailure.UNAVAILABLE.title() to RelayFailure.UNAVAILABLE.advice(context, device)
        return null
    }

    fun connectionNotice(notice: HealthNotice?) {
        if (connectionNotice == notice) return
        val hadNotice = connectionNotice != null
        connectionNotice = notice
        if (notice != null || hadNotice) refreshConnectionNotice()
    }

    private fun refreshConnectionNotice() {
        if (!mayShowConnection || capture.active || sending || polish != null) return
        val notice = connectionNotice
        showIdleActions(notice?.error == true)
        if (selectableResult) return
        if (notice != null) polishNotice.visibility = View.GONE
        headline.text = notice?.title.orEmpty()
        headline.setTextColor(if (notice?.error == true) colors.redText else colors.soft)
        headline.visibility = if (notice == null) View.GONE else View.VISIBLE
        detail.text = notice?.advice ?: if (targetInHeader) context.getString(R.string.voice_hint) else ""
        detail.visibility = if (detail.text.isEmpty()) View.GONE else View.VISIBLE
        detail.setTextColor(colors.soft)
    }

    private fun idle(title: String = "", note: CharSequence = "", error: Boolean = false,
        transcript: Boolean = false, needsSetup: Boolean = false) {
        endTimer()
        RelayHealth.voiceActive(this, false)
        polishHandler.removeCallbacks(showConnectionAfterResult)
        mayShowConnection = title.isEmpty()
        selectableResult = transcript
        if (title.isNotEmpty()) polishHandler.postDelayed(showConnectionAfterResult, 4_000)
        setReadyEnabled(true)
        detail.setTextColor(if (transcript) colors.ink else colors.soft)
        detail.setTextIsSelectable(transcript)
        headline.setTextColor(if (error) colors.redText else colors.ink)
        headline.text = title
        headline.visibility = if (title.isEmpty()) View.GONE else View.VISIBLE
        detail.text = if (note.isEmpty() && title.isEmpty() && targetInHeader) context.getString(R.string.voice_hint) else note
        detail.visibility = if (detail.text.isEmpty()) View.GONE else View.VISIBLE
        meterRow.showControl(false)
        recording.showControl(false)
        accessory?.showControl(true)
        showIdleActions(needsSetup)
        refreshConnectionNotice()
    }
}
