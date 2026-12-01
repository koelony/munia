package dev.munia.android

import android.view.View
import android.widget.PopupMenu

internal class KeyboardLayoutMenu(private val settings: TypingSettingsBridge) {
    private var menu: PopupMenu? = null

    fun dismiss() {
        menu?.dismiss()
        menu = null
    }

    fun show(
        anchor: View,
        state: KeyboardState,
        isCurrent: () -> Boolean,
        choose: (KeyboardState) -> Unit,
        systemPicker: () -> Unit,
        confirmLiteral: () -> Unit,
        privacyChanged: () -> Unit,
    ) {
        dismiss()
        val popup = PopupMenu(anchor.context, anchor)
        fun action(item: android.view.MenuItem, block: () -> Unit) {
            item.setOnMenuItemClickListener {
                if (isCurrent()) block()
                true
            }
        }
        fun checked(item: android.view.MenuItem, selected: Boolean, block: () -> Unit) {
            item.isCheckable = true
            item.isChecked = selected
            action(item, block)
        }

        checked(popup.menu.add(KeyboardMode.VOICE.title), state.mode == KeyboardMode.VOICE) {
            choose(state.select(KeyboardMode.VOICE))
        }
        for (layout in settings.options.ordered) {
            val active = if (layout.chinese == null) state.mode == KeyboardMode.ENGLISH
                else state.mode == KeyboardMode.CHINESE && state.chineseLayout == layout.chinese
            checked(popup.menu.add(layout.title), active) { choose(state.select(layout)) }
        }
        action(popup.menu.add(R.string.keyboard_system_picker), systemPicker)
        checked(popup.menu.add(R.string.keyboard_learn_order), settings.learningEnabled) {
            confirmLiteral()
            settings.toggleLearning()
        }
        checked(popup.menu.add(R.string.keyboard_private_typing), settings.incognito) {
            confirmLiteral()
            settings.toggleIncognito()
            privacyChanged()
        }
        action(popup.menu.add(R.string.keyboard_reset_learning)) {
            confirmLiteral()
            settings.learning.reset()
        }
        popup.setOnDismissListener { if (menu === popup) menu = null }
        menu = popup
        popup.show()
    }
}
