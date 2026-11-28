package dev.munia.android

import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.LinearLayout

internal enum class VoiceMode(val title: String) {
    DICTATE("Dictate"), TRANSLATE("Translate"),
}

internal class VoicePanel(
    private val context: Context,
    private val capture: Capture,
    initialMode: VoiceMode = VoiceMode.DICTATE,
    private val chooseMode: ((VoiceMode) -> Unit)? = null,
    private val beforeStart: () -> Unit = {},
    private val requestPermission: () -> Unit,
) {
    private var mode = initialMode
    private val preferences = VoicePreferences(context)
    private val colors = context.brand
    private val modes = context.row()
    private val status = context.label("", 13f, colors.soft).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val target = context.label("", 14f, colors.slate, strong = true)
    private val start = context.control("Start recording", colors.red, colors.white) { toggle() }
    private val cancel = context.control("Cancel", colors.paper, colors.slate, colors.line) { discard() }
    val view = context.column().apply {
        if (chooseMode != null) {
            addView(modes)
            gap(8)
        }
        addView(target)
        addView(status)
        gap(8)
        addView(context.row().apply {
            weighted(start)
            addView(cancel, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(7) })
        })
    }

    init { renderMode() }

    private fun renderMode() {
        if (chooseMode != null) {
            modes.removeAllViews()
            VoiceMode.entries.forEach { choice ->
                val selected = choice == mode
                modes.weighted(context.control(
                    choice.title,
                    if (selected) colors.slate else colors.surface,
                    if (selected) colors.onSlate else colors.slate,
                    colors.line,
                ) {
                    if (mode != choice && !capture.active) {
                        mode = choice
                        chooseMode.invoke(choice)
                        renderMode()
                    }
                }.apply { isSelected = selected })
                if (choice == VoiceMode.DICTATE) {
                    modes.addView(View(context), LinearLayout.LayoutParams(context.dp(6), 1))
                }
            }
        }
        refreshTarget()
        idle(if (context.canRecord()) "Up to $MAX_RECORDING_SECONDS seconds" else "Microphone access is requested when you start.")
    }

    fun refreshTarget() {
        target.visibility = if (mode == VoiceMode.TRANSLATE) View.VISIBLE else View.GONE
        target.text = "To ${preferences.target.title}"
        target.setPadding(0, 0, 0, context.dp(4))
    }

    private fun toggle() {
        if (capture.active) {
            capture.stop()
            start.isEnabled = false
            status.text = "Finishing recording…"
        } else if (!context.canRecord()) {
            requestPermission()
        } else {
            startRecording()
        }
    }

    fun startRecording() {
        if (capture.active || !context.canRecord()) return
        beforeStart()
        val action = mode
        val language = preferences.target
        val backend = SpeechSetup(context).backend
        capture.start(
            { status.text = if (action == VoiceMode.TRANSLATE)
                "Recording to translate into ${language.title}…" else "Recording dictation…" },
            { result ->
                idle(result.fold({
                    val unavailable = if (action == VoiceMode.TRANSLATE) "Translation is not connected yet." else backend.unavailable
                    it.status(unavailable)
                }) { it.message ?: "Recording failed." })
            },
        )
        status.text = "Opening microphone…"
        start.text = "Stop recording"
        start.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
        cancel.visibility = View.VISIBLE
        enableModes(false)
    }

    fun permissionDenied() = idle("Microphone access is off. You can allow it in Android settings.")

    fun discard() {
        if (!capture.active) return
        capture.discard()
        idle("Recording cancelled.")
    }

    private fun idle(message: String) {
        status.text = message
        start.text = "Start recording"
        start.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_microphone, 0, 0, 0)
        start.isEnabled = true
        cancel.visibility = View.GONE
        enableModes(true)
    }

    private fun enableModes(enabled: Boolean) {
        for (i in 0 until modes.childCount) {
            (modes.getChildAt(i) as? Button)?.isEnabled = enabled
        }
    }
}
