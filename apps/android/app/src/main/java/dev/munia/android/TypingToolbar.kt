package dev.munia.android

import android.content.Context
import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.LinearLayout

/** The stable controls around the candidate strip, shared by all manual pages. */
internal class TypingToolbar(
    private val context: Context,
    state: KeyboardState,
    canCycle: Boolean,
    private val size: TypingPanelSize,
    cycle: () -> Unit,
    systemPicker: () -> Unit,
    layouts: (View) -> Unit,
    voice: () -> Unit,
    showGestureTip: Boolean = false,
    dismissGestureTip: () -> Unit = {},
) {
    val view = context.column()
    private val controls = context.row()
    private var showTip = showGestureTip
    private val tip = if (showGestureTip) context.row().apply {
        val text = context.label(context.getString(R.string.keyboard_gesture_tip), 12f, context.brand.ink).apply {
            setPadding(context.dp(4), 0, 0, 0)
            includeFontPadding = false
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        addView(context.typingButton("×", Emphasis.SEGMENT) {
            showTip = false
            visibility = View.GONE
            dismissGestureTip()
        }.apply {
            minWidth = context.dp(MIN_TOUCH_DP)
            contentDescription = context.getString(R.string.keyboard_dismiss_gesture_tip)
        }, LinearLayout.LayoutParams(context.dp(MIN_TOUCH_DP), context.dp(size.tip)))
        setBackgroundColor(context.brand.surface2)
    } else null
    val results = context.row()
    private val picker = context.typingButton("", Emphasis.SECONDARY, cycle).apply {
        contentDescription = context.getString(
            if (canCycle) R.string.keyboard_next_layout else R.string.keyboard_system_picker,
        )
        tooltipText = contentDescription
        setOnLongClickListener { systemPicker(); true }
        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_keyboard_globe, 0, 0, 0)
        compoundDrawableTintList = ColorStateList.valueOf(currentTextColor)
        minWidth = context.dp(MIN_TOUCH_DP)
    }
    private var mic: Button? = null

    init {
        if (size.compact) {
            tip?.fitSideCutouts()
            controls.fitSideCutouts()
        }
        tip?.let { view.addView(it, LinearLayout.LayoutParams(-1, context.dp(size.tip))) }
        view.addView(controls)
        val editor = state.editor
        controls.addControl(picker)
        val layout = state.title(context)
        if (editor?.canChooseManualLayout == true) {
            val switch = context.typingButton("$layout ▾", Emphasis.SEGMENT) {}
            switch.contentDescription = context.getString(R.string.keyboard_choose_layout, layout)
            switch.setOnClickListener { layouts(switch) }
            controls.addControl(switch)
        } else if (editor?.canEdit == true) {
            controls.addView(context.label(layout, 14f).apply { setPadding(context.dp(8), 0, context.dp(8), 0) })
        }
        controls.addView(results, LinearLayout.LayoutParams(0, context.dp(size.bar), 1f))
        if (editor?.canUseVoice == true) {
            mic = context.typingButton(context.getString(R.string.keyboard_voice), Emphasis.PRIMARY, voice).apply {
                contentDescription = context.getString(R.string.keyboard_voice)
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_microphone, 0, 0, 0)
                compoundDrawableTintList = ColorStateList.valueOf(currentTextColor)
                compoundDrawablePadding = context.dp(4)
                minWidth = context.dp(MIN_TOUCH_DP)
            }.also { controls.addControl(it) }
        }
    }

    private fun LinearLayout.addControl(button: Button) {
        if (size.compact) {
            button.minHeight = context.dp(size.bar)
            button.minimumHeight = button.minHeight
            button.includeFontPadding = false
            button.setPadding(button.paddingLeft, 0, button.paddingRight, 0)
        }
        addView(button, LinearLayout.LayoutParams(-2, context.dp(size.bar)))
    }

    fun showCandidates(visible: Boolean) {
        tip?.visibility = if (showTip && !visible) View.VISIBLE else View.GONE
        picker.visibility = if (visible) View.GONE else View.VISIBLE
        mic?.text = if (visible) "" else context.getString(R.string.keyboard_voice)
    }

    private fun KeyboardState.title(context: Context) = when {
        editor?.kind == EditorKind.PHONE -> context.getString(R.string.keyboard_phone_pad)
        page == KeyboardPage.NUMBER_PAD -> context.getString(R.string.keyboard_number_pad)
        editor?.kind == EditorKind.PASSWORD -> context.getString(R.string.keyboard_password)
        mode == KeyboardMode.CHINESE -> chineseLayout.title
        else -> mode.title
    }
}
