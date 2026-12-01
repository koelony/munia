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
    private val fixedMode: VoiceMode? = null,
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
        if (fixedMode != VoiceMode.DICTATE && !targetInHeader) {
            addView(target, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = context.dp(2) })
        }
        accessory?.let { addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(4) }) }
        addView(ready)
        addView(recording)
    }

    private fun block() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(10) }

    init {
        // Idle stays compact; the meter row appears only while recording. Height changes animate
        // (and snap when system animations are off) instead of reserving empty space.
        view.layoutTransition = LayoutTransition().apply {
            enableTransitionType(LayoutTransition.CHANGING)
            setDuration(180)
        }
        if (targetInHeader) {
            headline.isSingleLine = true
            headline.ellipsize = TextUtils.TruncateAt.END
            detail.maxLines = 2
            detail.ellipsize = TextUtils.TruncateAt.END
        }
        // Primary on the right, under the thumb: Translate, then Dictate.
        val choices = fixedMode?.let(::listOf) ?: listOf(VoiceMode.TRANSLATE, VoiceMode.DICTATE)
        for (choice in choices) {
            val primary = fixedMode != null || choice == VoiceMode.DICTATE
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
        if (choice == VoiceMode.DICTATE && openSetup != null) {
            // The keyboard only records when the speech can go somewhere; say why it can't.
            setupProblem(setup)?.let { (title, advice) ->
                MuniaLog.i("Dictate blocked in keyboard: backend=${setup.backend} reason=\"$title\"")
                idle(title, advice, error = true)
                setupLink.visibility = View.VISIBLE
                return
            }
        }
        beforeStart()
        val language = preferences.target.title
        val relay = setup.relay.takeIf { choice == VoiceMode.DICTATE && setup.backend == SpeechBackend.RELAY }
        val unavailable = if (choice == VoiceMode.TRANSLATE) "Translation is not connected yet."
            else setup.backend.unavailable
        val limit = if (relay != null) RELAY_HOST_MAX_SECONDS else RECORDING_LIMIT_SECONDS
        MuniaLog.i("$choice start: surface=${if (openSetup != null) "keyboard" else "app"} " +
            "backend=${if (relay != null) "RELAY" else setup.backend} limit=${limit}s")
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
        capture.start(limit, { startedAt, limitSeconds ->
            headline.text = if (choice == VoiceMode.TRANSLATE) context.getString(R.string.voice_translating, language)
                else context.getString(R.string.voice_dictating)
            this.startedAt = startedAt
            stopAt = startedAt + stopAfterMillis(limitSeconds)
            warnings = deadlineWarnings(limitSeconds).toMutableList()
            tick.run()
        }, meter::push) { result ->
            result.fold(
                { take ->
                    MuniaLog.i("Take finished: ${take.milliseconds} ms, ${take.file?.length() ?: 0} bytes, " +
                        "limit=${take.reachedLimit} lowInput=${take.lowInput}")
                    if (relay != null && token == job) send(take, relay, token)
                    else {
                        take.file?.delete()
                        idle(take.summary, notes(take, unavailable))
                    }
                },
                {
                    MuniaLog.i("Take failed: ${it.javaClass.simpleName}")
                    idle("Recording stopped", it.message ?: "Recording failed. Try again.", error = true)
                },
            )
        }
    }

    /** Sends one finished take to the paired Mac and shows or inserts its real transcript. */
    private fun send(take: VoiceRecording, device: RelayDevice, token: Int) {
        val file = take.file ?: return idle("Recording stopped", "The recording file is missing.", error = true)
        val length = clock((take.milliseconds + 500) / 1000)
        if (relayRejection(take.milliseconds, file.length()) != null) {
            MuniaLog.i("Relay request refused locally: ${take.milliseconds} ms, ${file.length()} bytes over the Host limit")
            file.delete()
            return idle("Too long for Relay · $length",
                "The Mac accepts up to ${clock(RELAY_HOST_MAX_SECONDS)} per request. Nothing was sent.", error = true)
        }
        sending = true
        busy(context.getString(R.string.relay_connecting))
        RelayClient.transcribe(context, device, file) { event ->
            if (token != job) return@transcribe
            when (event) {
                RelayEvent.Connecting -> busy(context.getString(R.string.relay_connecting))
                RelayEvent.Sending -> busy(context.getString(R.string.relay_transcribing))
                is RelayEvent.Connected -> Unit
                is RelayEvent.Transcript -> {
                    sending = false
                    remember(device, RelayCheck(null, event.path))
                    val text = event.text.trim()
                    MuniaLog.i("Dictate result: ${text.length} chars, inserted=${insert != null && text.isNotEmpty()}")
                    when {
                        text.isEmpty() -> idle("No speech recognised · $length", "The Mac returned no text. Nothing was inserted.")
                        insert?.invoke(text) == true -> idle("Inserted · $length", "Transcribed on the Mac over Relay.")
                        insert != null -> idle("Transcribed · $length", "The text field closed, so nothing was inserted.")
                        else -> idle("Transcribed · $length", text, transcript = true)
                    }
                }
                is RelayEvent.Failed -> {
                    sending = false
                    if (event.failure == RelayFailure.NOT_APPROVED) remember(device, RelayCheck(event.failure, ""))
                    idle(event.failure.title(), event.failure.advice(device.locator), error = true)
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
            if (now < stopAt) timer.postDelayed(this, 1000 - (now - startedAt) % 1000)
        }
    }

    private fun endTimer() {
        timer.removeCallbacks(tick)
        view.keepScreenOn = false
    }

    fun discard() {
        job++
        if (sending) {
            // The request may still finish on the Mac, but its text must not reach a later field.
            sending = false
            idle()
        }
        if (!capture.active) return
        capture.discard()
        idle("Recording cancelled")
    }

    /** Why Dictate can't produce text right now, as a title and what to do, or null when it can. */
    private fun setupProblem(setup: SpeechSetup): Pair<String, String>? {
        val mac = setup.relay ?: return "Speech isn't set up" to "Open Munia and pair your Mac to dictate."
        if (!RelayNative.available) return RelayFailure.UNAVAILABLE.title() to RelayFailure.UNAVAILABLE.advice(mac.locator)
        if (setup.relayCheck?.failure == RelayFailure.NOT_APPROVED) {
            return "${mac.title} hasn't approved this phone" to "Open Munia to request approval again."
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
        target.visibility = if (fixedMode == VoiceMode.DICTATE) View.GONE else View.VISIBLE
    }
}
