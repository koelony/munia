package dev.munia.android

import android.animation.LayoutTransition
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupMenu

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
    /** Opens Munia's Speech setup; the keyboard offers it when Dictate has nowhere to send speech. */
    private val openSetup: (() -> Unit)? = null,
    /** Shown above the actions while idle, such as the keyboard's cursor trackpad. */
    private val accessory: View? = null,
    private val requestPermission: () -> Unit,
) {
    /** Increments whenever a take or Relay job is superseded, so stale results are ignored. */
    private var job = 0
    private var sending = false
    private var dictation: RelayDictation? = null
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
    private var warnings = mutableListOf<Int>()
    private val headline = context.label("", 15f, colors.ink, strong = true).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val detail = context.label("", 14f, colors.soft).apply { setLineSpacing(0f, 1.15f) }
    private val timer = context.label("", 15f, colors.ink, strong = true).apply {
        setFontFeatureSettings("tnum")
        minWidth = context.dp(44)
    }
    private val meter = LevelMeter(context)
    private val setupLink = context.control(context.getString(R.string.voice_open_setup), Color.TRANSPARENT, colors.slate) {
        openSetup?.invoke()
    }.apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(0, paddingTop, context.dp(12), paddingBottom)
        visibility = View.GONE
    }
    private val meterRow = context.row().apply {
        addView(View(context).apply {
            background = context.rounded(colors.red, 5)
            inaccessibleDecoration()
        }, LinearLayout.LayoutParams(context.dp(10), context.dp(10)).apply { marginEnd = context.dp(8) })
        addView(timer, LinearLayout.LayoutParams(-2, -2))
        addView(meter, LinearLayout.LayoutParams(0, context.dp(28), 1f).apply { marginStart = context.dp(8) })
    }
    private val narrow = context.resources.configuration.run { screenWidthDp / fontScale < 285 }
    private val ready = if (narrow) context.column() else context.row()
    private val recording = if (narrow) context.column() else context.row()
    private val stop: Button = context.button("Stop", Emphasis.PRIMARY, ::finishRecording)

    val target = context.control("", Color.TRANSPARENT, colors.slate) { showTargets() }.apply {
        gravity = if (targetInHeader) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL
        if (!targetInHeader) setPadding(0, paddingTop, context.dp(12), paddingBottom)
        else {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
    }
    val view = context.column().apply {
        addView(headline, block())
        addView(detail, block())
        addView(setupLink, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = context.dp(4) })
        addView(meterRow, block())
        if (!targetInHeader) {
            addView(target, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = context.dp(2) })
        }
        accessory?.let { addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(4) }) }
        addView(ready)
        addView(recording)
    }

    private fun block() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(10) }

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
                if (context.canRecord()) startRecording(choice) else {
                    pending = choice
                    requestPermission()
                }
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

    fun refreshTarget() {
        val title = preferences.target.title
        target.text = context.getString(if (targetInHeader) R.string.voice_target else R.string.voice_target_long, title)
        target.contentDescription = context.getString(R.string.voice_choose_target, title)
    }

    private fun showTargets() {
        PopupMenu(context, target).apply {
            preferences.orderedLanguages().forEach { language ->
                val favorite = language.tag in preferences.favorites
                menu.add(if (favorite) "★  ${language.title}" else language.title).apply {
                    isCheckable = true
                    isChecked = language == preferences.target
                    setOnMenuItemClickListener {
                        preferences.target = language
                        refreshTarget()
                        true
                    }
                }
            }
        }.show()
    }

    fun permissionResult(granted: Boolean) {
        val choice = pending ?: return
        pending = null
        if (granted) startRecording(choice)
        else idle("Microphone access is off", "Allow it in Android settings to record.", error = true)
    }

    private fun startRecording(choice: VoiceMode) {
        if (capture.active || sending) return
        val setup = SpeechSetup(context)
        if ((choice == VoiceMode.DICTATE || setup.backend == SpeechBackend.RELAY) && openSetup != null) {
            // The keyboard only records when the speech can go somewhere; say why it can't.
            setupProblem(setup)?.let { (title, advice) ->
                MuniaLog.i("Dictate blocked in keyboard: backend=${setup.backend} reason=\"$title\"")
                idle(title, advice, error = true)
                setupLink.visibility = View.VISIBLE
                return
            }
        }
        beforeStart()
        val selected = preferences.target
        val language = selected.title
        val relay = setup.relay.takeIf { setup.backend == SpeechBackend.RELAY }
        val unavailable = if (choice == VoiceMode.TRANSLATE) "Translation is not connected yet."
            else setup.backend.unavailable
        val limit = if (relay != null) ChunkPolicy.MAX_RECORDING_SECONDS else RECORDING_LIMIT_SECONDS
        MuniaLog.i("$choice start: surface=${if (openSetup != null) "keyboard" else "app"} " +
            "backend=${if (relay != null) "RELAY chunked" else setup.backend}")
        val token = ++job
        ready.visibility = View.GONE
        accessory?.visibility = View.GONE
        target.visibility = View.GONE
        detail.visibility = View.GONE
        headline.setTextColor(colors.ink)
        headline.visibility = View.VISIBLE
        headline.setText(R.string.voice_opening)
        meter.reset()
        timer.text = clock(0)
        meterRow.visibility = View.VISIBLE
        recording.visibility = View.VISIBLE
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
            // Long Relay dictation has no visible limit; only single takes get deadline notices.
            warnings = if (relay != null) mutableListOf() else deadlineWarnings(limitSeconds).toMutableList()
            tick.run()
        }
        if (relay != null) {
            transcript.clear()
            insertedAny = false
            recordedMs = 0
            val translation = if (choice == VoiceMode.TRANSLATE) TranslationTake(selected) else null
            val session = RelayDictation(context, relay, dictationListener(relay, token, dictating, translation))
            dictation = session
            capture.start(limit, Chunker(), { piece ->
                recordedMs = piece.endMs
                session.chunk(piece)
            }, onStarted, meter::push) { result ->
                if (token != job) return@start
                result.fold(
                    { take ->
                        MuniaLog.i("Take finished: ${take.milliseconds} ms in chunks, lowInput=${take.lowInput}")
                        sending = true
                        busy(context.getString(R.string.relay_finishing))
                        session.recordingEnded()
                    },
                    {
                        MuniaLog.i("Take failed: ${it.javaClass.simpleName}")
                        session.cancel()
                        dictation = null
                        idle("Recording stopped", it.message ?: "Recording failed. Try again.", error = true)
                    },
                )
            }
            return
        }
        capture.start(limit, onStarted, meter::push) { result ->
            result.fold(
                { take ->
                    MuniaLog.i("Take finished: ${take.milliseconds} ms, ${take.file?.length() ?: 0} bytes, " +
                        "limit=${take.reachedLimit} lowInput=${take.lowInput}")
                    take.file?.delete()
                    idle(take.summary, notes(take, unavailable))
                },
                {
                    MuniaLog.i("Take failed: ${it.javaClass.simpleName}")
                    idle("Recording stopped", it.message ?: "Recording failed. Try again.", error = true)
                },
            )
        }
    }

    /** Shows chunk progress while recording and commits each session's text when it is ready. */
    private fun dictationListener(device: RelayDevice, token: Int, dictating: String, translation: TranslationTake?) = object : RelayDictation.Listener {
        override fun reconnecting() {
            if (token != job) return
            detail.text = "Reconnecting…"
            detail.visibility = View.VISIBLE
        }

        override fun progress(done: Int, pending: Int) {
            if (token != job) return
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
                    idle(failure?.title() ?: "No speech recognised", failure?.advice(context, device)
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
                            if (event.failure == RelayFailure.HOST_FAILED) idle("Translation failed",
                                "Check the AI preset and translation support on the paired device.", error = true)
                            else idle(event.failure.title(), event.failure.advice(context, device), error = true)
                        }
                        else -> Unit
                    }
                }
                return
            }
            val inserted = text.isNotBlank() && insert?.invoke(text) == true
            if (inserted) insertedAny = true
            if (text.isNotBlank() && insert == null) transcript.add(text)
            gaps.firstOrNull { it.second == RelayFailure.NOT_APPROVED }?.let { remember(device, RelayCheck(it.second, "")) }
            MuniaLog.i("Dictation commit: ${text.length} chars, gaps=${gaps.size}, last=$last, inserted=$inserted")
            val gapNote = gaps.takeIf { it.isNotEmpty() }?.let { list ->
                "Couldn't transcribe ${list.joinToString { it.first.label() }}: ${list.first().second.title()}."
            }
            if (!last) {
                // A 15-minute session rolled over: its text is in, recording continues.
                headline.text = dictating
                detail.setTextColor(if (gapNote != null) colors.redText else colors.soft)
                detail.text = gapNote ?: context.getString(R.string.relay_part_inserted)
                detail.visibility = View.VISIBLE
                return
            }
            sending = false
            dictation = null
            val length = clock(((recordedMs + 500) / 1000).toInt())
            if (insert != null) {
                when {
                    !insertedAny && gaps.isNotEmpty() -> gaps.first().second.let {
                        idle(it.title(), "${it.advice(context, device)} Nothing was inserted.", error = true)
                    }
                    gapNote != null -> idle("Inserted with a gap · $length", gapNote, error = true)
                    insertedAny -> idle("Inserted · $length", "Transcribed on the paired device over Relay.")
                    text.isNotBlank() -> idle("Transcribed · $length", "The text field closed, so nothing was inserted.")
                    else -> idle("No speech recognised · $length", "The paired device returned no text. Nothing was inserted.")
                }
            } else {
                val all = stitch(transcript)
                when {
                    all.isBlank() && gaps.isNotEmpty() -> gaps.first().second.let {
                        idle(it.title(), it.advice(context, device), error = true)
                    }
                    gapNote != null -> idle("Transcribed with a gap · $length", "$gapNote\n$all", error = true)
                    all.isNotBlank() -> idle("Transcribed · $length", all, transcript = true)
                    else -> idle("No speech recognised · $length", "The paired device returned no text.")
                }
            }
        }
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
        meterRow.visibility = View.GONE
        recording.visibility = View.GONE
        accessory?.visibility = View.GONE
        ready.visibility = View.VISIBLE
        setReadyEnabled(false)
    }

    private fun setReadyEnabled(enabled: Boolean) {
        for (index in 0 until ready.childCount) ready.getChildAt(index).apply {
            isEnabled = enabled
            alpha = if (enabled) 1f else .5f
        }
    }

    private fun notes(take: VoiceRecording, unavailable: String): CharSequence = SpannableStringBuilder().apply {
        if (take.lowInput) {
            append("Very low input. Check the microphone.")
            setSpan(ForegroundColorSpan(colors.warning), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("\n")
        }
        append(unavailable)
    }

    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            timer.text = clock(((now - startedAt) / 1000).toInt())
            val remaining = ((stopAt - now + 999) / 1000).toInt()
            val due = warnings.firstOrNull { remaining <= it }
            if (due != null) {
                warnings.removeAll { it >= due }
                headline.text = context.resources.getQuantityString(R.plurals.voice_deadline_warning, due, due)
                headline.setTextColor(colors.warning)
            }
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
    private fun setupProblem(setup: SpeechSetup): Pair<String, String>? {
        val mac = setup.relay ?: return "Speech isn't set up" to "Open Munia and pair another device to dictate."
        if (!RelayNative.available) return RelayFailure.UNAVAILABLE.title() to RelayFailure.UNAVAILABLE.advice(context, mac)
        if (setup.relayCheck?.failure == RelayFailure.NOT_APPROVED) {
            return "${mac.title} hasn't approved this device" to "Open Munia to request approval again."
        }
        return null
    }

    private fun idle(title: String = "", note: CharSequence = "", error: Boolean = false, transcript: Boolean = false) {
        endTimer()
        setupLink.visibility = View.GONE
        setReadyEnabled(true)
        detail.setTextColor(if (transcript) colors.ink else colors.soft)
        detail.setTextIsSelectable(transcript)
        headline.setTextColor(if (error) colors.redText else colors.ink)
        headline.text = title
        headline.visibility = if (title.isEmpty()) View.GONE else View.VISIBLE
        detail.text = if (note.isEmpty() && title.isEmpty() && targetInHeader) context.getString(R.string.voice_hint) else note
        detail.visibility = if (detail.text.isEmpty()) View.GONE else View.VISIBLE
        meterRow.visibility = View.GONE
        recording.visibility = View.GONE
        ready.visibility = View.VISIBLE
        accessory?.visibility = View.VISIBLE
        target.visibility = View.VISIBLE
    }
}
