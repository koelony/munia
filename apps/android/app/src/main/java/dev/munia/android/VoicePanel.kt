package dev.munia.android

import android.content.Context
import android.os.SystemClock
import android.view.View
import android.widget.LinearLayout
import android.widget.PopupMenu

internal enum class VoiceMode(val title: String) {
    DICTATE("Dictate"), TRANSLATE("Translate"),
}

internal class VoicePanel(
    private val context: Context,
    private val capture: Capture,
    private val fixedMode: VoiceMode? = null,
    targetInHeader: Boolean = false,
    private val beforeStart: () -> Unit = {},
    private val requestPermission: () -> Unit,
) {
    private val preferences = VoicePreferences(context)
    private val colors = context.brand
    private var pending: VoiceMode? = null
    private var deadline = 0L
    private val status = context.label("", 15f, colors.ink, strong = true).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val timer = context.label("", 14f, colors.redText, strong = true).apply {
        setFontFeatureSettings("tnum")
    }
    private val narrow = context.resources.configuration.run { screenWidthDp / fontScale < 285 }
    private val ready = if (narrow) context.column() else context.row()
    private val recording = context.row()
    private val stop: android.widget.Button = context.control("Stop", colors.red, colors.white, onClick = ::finishRecording)

    private fun finishRecording() {
        capture.stop()
        endTimer()
        status.text = "Finishing recording…"
        stop.isEnabled = false
    }
    val target = context.control("", colors.surface, colors.slate) { showTargets() }
    val view = context.column().apply {
        addView(status)
        addView(timer)
        addView(ready)
        addView(recording)
        if (fixedMode != VoiceMode.DICTATE && !targetInHeader) addView(target)
    }

    init {
        val choices = fixedMode?.let(::listOf) ?: VoiceMode.entries
        for (choice in choices) {
            val primary = fixedMode != null || choice == VoiceMode.DICTATE
            val action = context.control(choice.title,
                if (primary) colors.slate else colors.slateSoft,
                if (primary) colors.onSlate else colors.slate) {
                if (context.canRecord()) startRecording(choice) else {
                    pending = choice
                    requestPermission()
                }
            }
            action.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (choice == VoiceMode.DICTATE) R.drawable.ic_microphone else R.drawable.ic_translate, 0, 0, 0)
            action.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(action.currentTextColor)
            addAction(ready, action)
        }
        stop.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_stop, 0, 0, 0)
        addAction(recording, stop)
        addAction(recording, context.control("Cancel", colors.paper, colors.slate, colors.line) { discard() })
        refreshTarget()
        idle("")
    }

    private fun addAction(row: LinearLayout, action: View) {
        action.minimumHeight = context.dp(52)
        if (row.orientation == LinearLayout.VERTICAL) {
            if (row.childCount > 0) row.gap(4)
            row.addView(action)
            return
        }
        row.addView(action, LinearLayout.LayoutParams(0, -2, 1f).apply {
            if (row.childCount > 0) marginStart = context.dp(8)
        })
    }

    private fun refreshTarget() {
        target.text = "To ${preferences.target.title}  ▾"
        target.contentDescription = "Translation language, ${preferences.target.title}. Change language"
        target.minimumHeight = context.dp(48)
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
        else idle("Microphone access is off. Allow it in Android settings to record.", error = true)
    }

    private fun startRecording(choice: VoiceMode) {
        if (capture.active) return
        beforeStart()
        val language = preferences.target.title
        val unavailable = if (choice == VoiceMode.TRANSLATE) "Translation is not connected yet."
            else SpeechSetup(context).backend.unavailable
        ready.visibility = View.GONE
        target.visibility = View.GONE
        status.setTextColor(colors.ink)
        status.visibility = View.VISIBLE
        status.text = "Opening microphone…"
        recording.visibility = View.VISIBLE
        stop.isEnabled = true
        capture.start({ endsAt ->
            status.text = if (choice == VoiceMode.TRANSLATE) "Recording for $language" else "Recording dictation"
            deadline = endsAt
            tick.run()
        }) { result ->
            result.fold(
                { idle(it.status(unavailable)) },
                { idle(it.message ?: "Recording failed. Try again.", error = true) },
            )
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val left = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            val seconds = ((left + 999) / 1000).toInt()
            timer.visibility = View.VISIBLE
            timer.text = if (seconds <= 5) "Auto-stop in ${seconds}s"
                else "0:%02d".format(java.util.Locale.getDefault(), MAX_RECORDING_SECONDS - seconds)
            if (seconds == 5) status.text = "${status.text} · stopping soon"
            if (left > 0) timer.postDelayed(this, (left - 1) % 1000 + 1)
        }
    }

    private fun endTimer() {
        timer.removeCallbacks(tick)
        timer.visibility = View.GONE
    }

    fun discard() {
        if (!capture.active) return
        capture.discard()
        idle("Recording cancelled.")
    }

    private fun idle(message: String, error: Boolean = false) {
        endTimer()
        status.setTextColor(if (error) colors.redText else colors.soft)
        status.text = message
        status.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        status.setPadding(0, 0, 0, context.dp(6))
        recording.visibility = View.GONE
        ready.visibility = View.VISIBLE
        target.visibility = if (fixedMode == VoiceMode.DICTATE) View.GONE else View.VISIBLE
    }
}
