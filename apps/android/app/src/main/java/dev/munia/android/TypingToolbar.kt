package dev.munia.android

import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.widget.Button
import android.widget.LinearLayout

/** The stable controls around the candidate strip, shared by all manual pages. */
internal class TypingToolbar(
    private val context: Context,
    state: KeyboardState,
    canCycle: Boolean,
    cycle: () -> Unit,
    systemPicker: () -> Unit,
    layouts: (View) -> Unit,
    voice: () -> Unit,
) {
    val view = context.row()
    val results = context.row()
    private val picker = context.button("", Emphasis.SECONDARY, cycle).apply {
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
        val editor = state.editor
        view.addView(picker)
        val layout = state.title(context)
        if (editor?.canChooseManualLayout == true) {
            val switch = context.button("$layout ▾", Emphasis.SEGMENT) {}
            switch.contentDescription = context.getString(R.string.keyboard_choose_layout, layout)
            switch.setOnClickListener { layouts(switch) }
            view.addView(switch)
        } else if (editor?.canEdit == true) {
            view.addView(context.label(layout, 14f).apply { setPadding(context.dp(8), 0, context.dp(8), 0) })
        }
        view.addView(results, LinearLayout.LayoutParams(0, context.dp(MIN_TOUCH_DP), 1f))
        if (editor?.canUseVoice == true) {
            mic = context.button(context.getString(R.string.keyboard_voice), Emphasis.PRIMARY, voice).apply {
                contentDescription = context.getString(R.string.keyboard_voice)
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_microphone, 0, 0, 0)
                compoundDrawableTintList = ColorStateList.valueOf(currentTextColor)
                compoundDrawablePadding = context.dp(4)
                minWidth = context.dp(MIN_TOUCH_DP)
            }.also(view::addView)
        }
    }

    fun showCandidates(visible: Boolean) {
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
