package dev.munia.android

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.PopupMenu
import android.widget.PopupWindow

/** Disposes key previews and menus when the typing view goes away. */
internal class KeyboardKeyPopups(private val context: Context) {
    private val glyph = context.label("", 25f, strong = true).apply {
        gravity = Gravity.CENTER
        background = context.rounded(context.brand.paper, 12, context.brand.line)
        inaccessibleDecoration()
    }
    private val preview = PopupWindow(glyph, context.dp(56), context.dp(56)).apply {
        isTouchable = false
        isClippingEnabled = false
        elevation = context.dp(5).toFloat()
    }
    private var menu: PopupMenu? = null

    @SuppressLint("ClickableViewAccessibility")
    fun attach(
        key: Button,
        alternatives: () -> List<String>,
        applySingleOnHold: Boolean = false,
        choose: (String) -> Unit,
    ) {
        // The Button handles clicks, long clicks and accessibility. Touch only controls the preview.
        key.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    preview.dismiss()
                    glyph.text = key.text
                    preview.animationStyle = if (ValueAnimator.areAnimatorsEnabled()) -1 else 0
                    preview.showAsDropDown(key, (key.width - preview.width) / 2,
                        -key.height - preview.height, Gravity.NO_GRAVITY)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> preview.dismiss()
            }
            false
        }
        if (alternatives().isNotEmpty()) {
            key.setOnLongClickListener {
                preview.dismiss()
                val options = alternatives()
                if (applySingleOnHold && options.size == 1) {
                    choose(options.single())
                    return@setOnLongClickListener true
                }
                menu?.dismiss()
                menu = PopupMenu(context, key).apply {
                    for (option in options) {
                        menu.add(option).setOnMenuItemClickListener {
                            choose(option)
                            true
                        }
                    }
                    show()
                }
                true
            }
        }
    }

    fun dismiss() {
        preview.dismiss()
        menu?.dismiss()
        menu = null
    }
}
