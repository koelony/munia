package dev.munia.android

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.text.TextUtils
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupMenu

internal class TranslationTarget(
    private val context: Context,
    private val preferences: VoicePreferences,
    private val compact: Boolean = false,
) {
    val button = context.control("", Color.TRANSPARENT, context.brand.slate, onClick = ::showTargets).apply {
        gravity = if (compact) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL
        if (compact) {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        } else {
            setPaddingRelative(0, paddingTop, context.dp(12), paddingBottom)
        }
    }

    init { refresh() }

    fun refresh() {
        val title = preferences.target.title
        button.text = context.getString(if (compact) R.string.voice_target else R.string.voice_target_long, title)
        button.contentDescription = context.getString(R.string.voice_choose_target, title)
    }

    private fun showTargets() {
        PopupMenu(context, button).apply {
            val favorites = preferences.favorites
            preferences.orderedLanguages().forEach { language ->
                menu.add(if (language.tag in favorites) "★  ${language.title}" else language.title).apply {
                    isCheckable = true
                    isChecked = language == preferences.target
                    setOnMenuItemClickListener {
                        preferences.target = language
                        refresh()
                        true
                    }
                }
            }
        }.show()
    }
}

internal fun Context.translationTargetRow(target: Button, openLanguages: () -> Unit): LinearLayout {
    val link = label("Language settings", 14f, brand.slate).apply {
        paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
        minimumHeight = dp(MIN_TOUCH_DP)
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        setOnClickListener { openLanguages() }
    }
    return if (resources.configuration.run { screenWidthDp / fontScale < 300 }) column().apply {
        addView(target)
        addView(link, LinearLayout.LayoutParams(-2, -2))
    } else row().apply {
        target.isSingleLine = true
        target.ellipsize = TextUtils.TruncateAt.END
        addView(target, LinearLayout.LayoutParams(0, -2, 1f))
        addView(link, LinearLayout.LayoutParams(-2, -2))
    }
}
