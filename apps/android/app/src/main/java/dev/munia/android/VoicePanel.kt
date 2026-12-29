package dev.munia.android

import android.animation.LayoutTransition
import android.content.ClipData
import android.content.ClipboardManager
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
    /** Inserts a Relay transcript into the focused field and reports confirmation. */
    private val insert: ((String, () -> Boolean, () -> Boolean, (Boolean) -> Unit) -> Unit)? = null,
    /** Called for each text [insert] confirmed, with the length of the speech behind it. */
    private val onInserted: (text: String, speakingMs: Long) -> Unit = { _, _ -> },
    /** Opens the device pairing section in Settings. */
    private val openSetup: (() -> Unit)? = null,
    private val onSettingsActionChanged: (Boolean) -> Unit = {},
    /** Shown above the actions while idle, such as the keyboard's cursor trackpad. */
    private val accessory: View? = null,
    private val openLanguages: (() -> Unit)? = null,
    private val requestPermission: () -> Unit,
) {
    /** Increments whenever a take or Relay job is superseded, so stale results are ignored. */
    @Volatile private var job = 0
    private var sending = false
    private var opening = false
    private var waitingForConnection = false
    private var resultCanRetry = false
    private var copyText: String? = null
    private var dictation: RelayDictation? = null
    private var cancelTranslation: (() -> Unit)? = null
    private var sections: DictationSections? = null
    private val polishing get() = sections?.polishing == true
    private var connectionNotice: HealthNotice? = null
    private var mayShowConnection = true
    private var selectableResult = false
    private val showConnectionAfterResult = Runnable {
        mayShowConnection = true
        if (connectionNotice != null) refreshConnectionNotice()
    }
    private val polishHandler = Handler(Looper.getMainLooper())
    private var recordedMs = 0L
    private var insertedAny = false
    /** In-app Relay text; the keyboard inserts instead. */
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
    private val retryAction = context.control(context.getString(R.string.relay_retry), Color.TRANSPARENT, colors.slate) {
        if (resultCanRetry && copyText == null) idle()
        RelayHealth.retry(context)
    }.apply { visibility = View.GONE }
    private val planAction = context.control(context.getString(R.string.hosted_quota_upgrade_action), Color.TRANSPARENT, colors.slate) {
        openPlan(context)
    }.apply { visibility = View.GONE }
    private val copyAction = context.control(context.getString(android.R.string.copy), Color.TRANSPARENT, colors.slate) {
        copyText?.let {
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Munia", it))
        }
    }.apply { visibility = View.GONE }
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
            addView(retryAction, LinearLayout.LayoutParams(-2, -2))
            addView(planAction, LinearLayout.LayoutParams(-2, -2))
            addView(copyAction, LinearLayout.LayoutParams(-2, -2))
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
            addView(context.row().apply {
                accessory?.let { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
                addView(retryAction, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(4) })
                addView(planAction, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(4) })
            }, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
            addView(useRawText, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
            addView(copyAction, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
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
        accessory?.showControl(!openSettings && copyText == null)
        ready.visibility = if (openSettings) View.INVISIBLE else View.VISIBLE
        targetControls.visibility = when {
            !openSettings -> View.VISIBLE
            targetInHeader -> View.INVISIBLE
            else -> View.GONE
        }
    }

    private fun rawTextControl() =
        context.control(context.getString(R.string.relay_use_raw_text), Color.TRANSPARENT, colors.slate) {
            sections?.useRawText()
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
        if (capture.active || sending || opening || settingsAction.visibility == View.VISIBLE) return
        if (!context.canRecord()) {
            pending = choice
            requestPermission()
            return
        }
        val token = ++job
        opening = true
        RelayHealth.withSelection(context) { origin ->
            if (token != job) return@withSelection
            opening = false
            val relay = origin.device
            setupProblem(relay)?.let { (title, advice) ->
                idle(title, advice, error = true, needsSetup = true)
                return@withSelection
            }
            if (relay != null) startCapture(choice, token, relay, origin)
        }
    }

    private fun startCapture(choice: VoiceMode, token: Int, relay: RelayDevice, origin: HealthTarget) {
        beforeStart()
        val selected = preferences.target
        val language = selected.title
        val backend = if (relay.isHosted) "HOSTED" else "RELAY"
        MuniaLog.i("$choice start: surface=${if (targetInHeader) "keyboard" else "app"} backend=$backend chunked")
        waitingForConnection = false
        resultCanRetry = false
        copyText = null
        copyAction.visibility = View.GONE
        retryAction.visibility = View.GONE
        planAction.visibility = View.GONE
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
            stopAt = startedAt + stopAfterMillis(limitSeconds)
            tick.run()
        }
        transcript.clear()
        polishNotice.visibility = View.GONE
        insertedAny = false
        recordedMs = 0
        val translation = if (choice == VoiceMode.TRANSLATE) TranslationTake(selected) else null
        val route = DictationRoute(context, origin) { token == job }
        val session = RelayDictation(context, relay, dictationListener(relay, token, dictating, translation, route), route)
        dictation = session
        capture.start(RECORDING_LIMIT_SECONDS, dictationChunker(preferences.liveDictation, relay, session), { piece ->
            recordedMs = piece.endMs
            session.chunk(piece)
        }, onStarted, meter::push) { result ->
            if (token != job) return@start
            result.fold(
                { take ->
                    MuniaLog.i("Take finished: ${take.milliseconds} ms in chunks, lowInput=${take.lowInput}")
                    sending = true
                    if (!polishing) busy(speechProgress(relay)) else showPolishing()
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

    /** Shows chunk progress and commits completed sections in recording order. */
    private fun dictationListener(
        device: RelayDevice,
        token: Int,
        dictating: String,
        translation: TranslationTake?,
        route: DictationRoute,
    ) = object : RelayDictation.Listener {
        private val gapsSoFar = mutableListOf<Pair<ChunkSpan, RelayFailure>>()

        private val recovered = mutableListOf<String>()
        private var polishFailed = false
        private fun sameRoute() = route.isCurrent()

        override fun connectionPending(waiting: Boolean) {
            if (token != job) return
            waitingForConnection = waiting
            if (polishing) return
            if (capture.active) {
                detail.text = if (waiting) speechProgress(device) else ""
                detail.visibility = if (waiting) View.VISIBLE else View.GONE
            } else if (sending) busy(speechProgress(device))
        }

        override fun progress(done: Int, pending: Int) {
            if (token != job || polishing || waitingForConnection) return
            val line = when {
                pending > 0 -> {
                    val countLabel = if (device.isHosted) R.plurals.hosted_parts_pending else R.plurals.relay_parts_pending
                    context.resources.getQuantityString(countLabel, pending, pending)
                }
                done > 0 -> context.resources.getQuantityString(R.plurals.relay_parts_done, done, done)
                else -> ""
            }
            if (capture.active) {
                detail.setTextColor(colors.soft)
                detail.text = line
                detail.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
            } else if (sending && pending > 0) {
                busy(finishingSpeech(device))
                detail.text = line
                detail.visibility = View.VISIBLE
            }
        }

        override fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>) {
            if (token != job) return
            if (translation != null) {
                val source = translation.accept(text, gaps.firstOrNull()?.second, last = true) ?: return
                val unheard = dictation?.nothingSent == true
                dictation = null
                val failure = translation.failure
                if (failure != null || source.isBlank()) {
                    sending = false
                    translationFailed(source, failure?.title(device) ?: noSpeechTitle(unheard),
                        failure?.let(route::advice) ?: noSpeechAdvice(unheard, "Nothing was transcribed."), failure?.hostMayReturn == true)
                    return
                }
                busy("Translating to ${translation.target.title}…")
                cancelTranslation = RelayClient.translate(context, device, source, translation.target, route) { event ->
                    if (token != job) return@translate
                    if (event is RelayEvent.Transcript || event is RelayEvent.Failed) cancelTranslation = null
                    when (event) {
                        RelayEvent.Reconnecting, RelayEvent.WaitingForConnection ->
                            busy(context.getString(R.string.relay_waiting_for_connection))
                        RelayEvent.Sending -> busy("Translating to ${translation.target.title}…")
                        is RelayEvent.Transcript -> {
                            if (event.text.isBlank()) {
                                sending = false
                                translationFailed(source, "Translation failed", if (device.isHosted) "Koelony Cloud returned no text." else "The paired device returned no text.")
                            } else if (insert == null) {
                                sending = false
                                idle("Translated", event.text, transcript = true)
                            } else {
                                tryInsert(event.text, token, ::sameRoute) { inserted ->
                                    if (token != job) return@tryInsert
                                    sending = false
                                    if (inserted) idle("Inserted", "Translated to ${translation.target.title}.")
                                    else idle("Text wasn’t inserted", event.text, error = true, transcript = true, copy = event.text)
                                }
                            }
                        }
                        is RelayEvent.Failed -> {
                            sending = false
                            val title = if (event.failure == RelayFailure.HOSTED_QUOTA) context.getString(R.string.hosted_quota_title)
                            else event.failure.title(device)
                            translationFailed(source, title, event.advice(context, device.locator), event.failure.hostMayReturn,
                                quota = event.failure == RelayFailure.HOSTED_QUOTA)
                        }
                        else -> Unit
                    }
                }
                return
            }
            val pipeline = sections ?: DictationSections(
                context, route, ::sameRoute, ::showPolishing, ::hidePolishing, ::deliver,
            ).also { sections = it }
            pipeline.add(text, gaps, last = true)
        }

        private val deliveries = ArrayDeque<Pair<DictationSection, DictationResult>>()
        private var delivering = false

        private fun deliver(section: DictationSection, result: DictationResult) {
            deliveries.addLast(section to result)
            deliverNext()
        }

        private fun deliverNext() {
            if (delivering || token != job || deliveries.isEmpty()) return
            val (section, result) = deliveries.removeFirst()
            delivering = true
            if (transcript.isEmpty() && result.text.isNotBlank() && insert != null) {
                tryInsert(result.text, token, ::sameRoute, section.gaps) { inserted ->
                    if (token != job) return@tryInsert
                    finishDelivery(section, result, inserted)
                    delivering = false
                    deliverNext()
                }
            } else {
                finishDelivery(section, result, false)
                delivering = false
                deliverNext()
            }
        }

        private fun finishDelivery(section: DictationSection, result: DictationResult, inserted: Boolean) {
            val text = result.text
            val gaps = section.gaps
            val last = section.last
            if (text.isNotBlank()) recovered.add(text)
            if (inserted) insertedAny = true
            if (text.isNotBlank() && !inserted) transcript.add(text)
            gapsSoFar.addAll(gaps)
            if (result.rawReason?.meansFailure == true) polishFailed = true
            showPolishNotice(result, inserted)
            val count = if (device.isHosted) "" else "${text.length} chars, "
            MuniaLog.i("Dictation commit: ${count}gaps=${gaps.size}, last=$last, inserted=$inserted")
            val gapNote = (if (last) gapsSoFar else gaps).takeIf { it.isNotEmpty() }?.let { list ->
                val failure = list.first().second
                val gap = "Couldn't transcribe ${list.joinToString { it.first.label() }}: ${failure.title()}."
                if (failure == RelayFailure.HOSTED_QUOTA) cloudQuotaMessage(context, route.quotaResetAt) else gap
            }
            if (!last) {
                if (capture.active) headline.text = dictating else busy(finishingSpeech(device))
                detail.setTextColor(if (gapNote != null) colors.redText else colors.soft)
                detail.text = gapNote ?: if (capture.active && inserted) context.getString(R.string.relay_part_inserted) else ""
                detail.visibility = if (detail.text.isEmpty()) View.GONE else View.VISIBLE
                return
            }
            sending = false
            val unheard = dictation?.nothingSent == true
            dictation = null
            sections = null
            val length = clock(((recordedMs + 500) / 1000).toInt())
            val quota = gapsSoFar.any { it.second == RelayFailure.HOSTED_QUOTA }
            if (insert != null) {
                when {
                    transcript.isNotEmpty() -> idle("Text wasn’t inserted · $length",
                        listOfNotNull(gapNote, stitch(transcript)).joinToString("\n"), error = true,
                        transcript = true, copy = stitch(transcript))
                    !insertedAny && gapsSoFar.isNotEmpty() -> gapsSoFar.first().second.let {
                        idle(it.voiceTitle(), "${route.advice(it)} Nothing was inserted.", error = true, retry = it.hostMayReturn, quota = quota)
                    }
                    gapNote != null -> idle("Inserted with a gap · $length", gapNote, error = true, copy = stitch(recovered), quota = quota)
                    insertedAny && polishFailed ->
                        idle("Raw text inserted · $length", error = true, copy = stitch(recovered))
                    insertedAny -> idle("Inserted · $length")
                    else -> idle("${noSpeechTitle(unheard)} · $length", noSpeechAdvice(unheard, "Nothing was inserted."))
                }
            } else {
                val all = stitch(transcript)
                when {
                    all.isBlank() && gapsSoFar.isNotEmpty() -> gapsSoFar.first().second.let {
                        idle(it.voiceTitle(), route.advice(it), error = true, retry = it.hostMayReturn, quota = quota)
                    }
                    gapNote != null -> idle("Transcribed with a gap · $length", "$gapNote\n$all", error = true, transcript = true, quota = quota)
                    all.isNotBlank() -> idle("Transcribed · $length", all, transcript = true)
                    else -> idle("${noSpeechTitle(unheard)} · $length", noSpeechAdvice(unheard, "Nothing was transcribed."))
                }
            }
        }
    }

    /** [unheard]: the device heard no speech and sent nothing. Otherwise the service answered without words. */
    private fun noSpeechTitle(unheard: Boolean) =
        if (unheard) context.getString(R.string.speech_not_heard) else "No speech recognised"

    private fun noSpeechAdvice(unheard: Boolean, otherwise: String) =
        if (unheard) context.getString(R.string.speech_not_heard_advice) else otherwise

    private fun RelayFailure.voiceTitle(): String = if (this == RelayFailure.HOSTED_QUOTA)
        context.getString(R.string.hosted_quota_title) else title()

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
        sections?.discard()
        sections = null
        hidePolishing()
    }

    private fun hidePolishing() {
        useRawText.visibility = View.GONE
        useRawWhileRecording?.visibility = View.GONE
    }

    private fun showPolishNotice(result: DictationResult, inserted: Boolean) {
        val reason = result.rawReason ?: return
        polishNotice.text = rawDictationNotice(context, reason, inserted, result.hostedFailure)
        polishNotice.visibility = View.VISIBLE
    }

    private fun speechProgress(device: RelayDevice) = if (waitingForConnection)
        context.getString(R.string.relay_waiting_for_connection) else finishingSpeech(device)

    private fun finishingSpeech(device: RelayDevice) = context.getString(
        if (device.isHosted) R.string.hosted_finishing else R.string.relay_finishing,
    )

    private fun tryInsert(
        text: String, token: Int, canInsert: () -> Boolean, gaps: List<Pair<ChunkSpan, RelayFailure>> = emptyList(),
        done: (Boolean) -> Unit,
    ) {
        val write = insert
        val speakingMs = transcribedMs(recordedMs, gaps)
        if (write == null || !canInsert()) done(false)
        else write(text, { token == job }, canInsert) { inserted ->
            if (inserted) onInserted(text, speakingMs)
            done(inserted)
        }
    }

    private fun translationFailed(source: String, title: String, advice: String, retry: Boolean = false, quota: Boolean = false) {
        val text = source.takeIf(String::isNotBlank)
        idle(title, if (text == null) advice else "$advice\n$text", error = true, transcript = text != null, copy = text, retry = retry, quota = quota)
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
            recordingCountdownSeconds(stopAt - now)?.let { seconds ->
                headline.text = context.getString(R.string.recording_stop_hint, seconds)
                headline.setTextColor(colors.warning)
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
        opening = false
        pending = null
        copyText = null
        copyAction.visibility = View.GONE
        polishHandler.removeCallbacks(showConnectionAfterResult)
        RelayHealth.voiceActive(this, false)
        discardPolish()
        polishNotice.visibility = View.GONE
        dictation?.cancel()
        dictation = null
        cancelTranslation?.invoke()
        cancelTranslation = null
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
        if (device == null) return "Choose where Munia runs" to "Open Settings to choose Koelony Cloud or a paired device."
        if (!device.isHosted && !RelayNative.available)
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
        if (!mayShowConnection || capture.active || sending || polishing || selectableResult) return
        val notice = connectionNotice
        planAction.visibility = View.GONE
        retryAction.visibility = if (notice?.retry == true && copyText == null) View.VISIBLE else View.GONE
        showIdleActions(notice?.needsSetup == true)
        if (notice != null) polishNotice.visibility = View.GONE
        headline.text = notice?.title.orEmpty()
        headline.setTextColor(if (notice?.error == true) colors.redText else colors.soft)
        headline.visibility = if (notice == null) View.GONE else View.VISIBLE
        detail.text = notice?.advice ?: if (targetInHeader) context.getString(R.string.voice_hint) else ""
        detail.visibility = if (detail.text.isEmpty()) View.GONE else View.VISIBLE
        detail.setTextColor(colors.soft)
    }

    private fun idle(title: String = "", note: CharSequence = "", error: Boolean = false,
        transcript: Boolean = false, needsSetup: Boolean = false, copy: String? = null, retry: Boolean = false, quota: Boolean = false) {
        endTimer()
        RelayHealth.voiceActive(this, false)
        polishHandler.removeCallbacks(showConnectionAfterResult)
        mayShowConnection = title.isEmpty()
        resultCanRetry = retry
        retryAction.visibility = if (retry) View.VISIBLE else View.GONE
        planAction.visibility = if (quota && canOpenPlan) View.VISIBLE else View.GONE
        copyText = copy?.takeIf(String::isNotBlank)
        copyAction.visibility = if (copyText != null) View.VISIBLE else View.GONE
        selectableResult = transcript
        if (title.isNotEmpty() && !error && polishNotice.visibility != View.VISIBLE)
            polishHandler.postDelayed(showConnectionAfterResult, 4_000)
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
