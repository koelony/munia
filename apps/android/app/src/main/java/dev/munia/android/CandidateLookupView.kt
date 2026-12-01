package dev.munia.android

import android.view.Gravity
import android.view.View
import android.widget.PopupWindow
import android.widget.ScrollView

internal class CandidateLookupView {
    private var popup: PopupWindow? = null

    fun show(anchor: View, candidate: String, codes: CandidateCodes, quickGeneration: Int) {
        dismiss()
        val context = anchor.context
        val content = context.column().apply {
            val padding = context.dp(12)
            setPadding(padding, padding, padding, padding)
            addView(context.displayLabel("查碼 · $candidate", 19f))
            gap(8)
            fun addCodes(label: String, values: List<String>, radicals: Boolean = false) {
                addView(context.label(label, 14f, context.brand.slate, strong = true))
                val display = values.joinToString("  ·  ") {
                    if (radicals) "${CangjieKeys.display(it)} ($it)" else it
                }
                addView(context.label(display.ifEmpty { "Not in table" }, 16f))
                gap(8)
            }
            addCodes("Jyutping · 粵拼", codes.jyutping)
            addCodes("Cangjie · 倉頡 5", codes.cangjie, radicals = true)
            addCodes("Quick · 速成 $quickGeneration", codes.quick, radicals = true)
        }
        val details = ScrollView(context).apply { addView(content) }
        val sheet = context.column().apply {
            background = context.rounded(context.brand.surface, 16, context.brand.line)
            addView(details, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
            addView(context.button("Close", Emphasis.SECONDARY, ::dismiss))
        }
        popup = PopupWindow(sheet, context.dp(minOf(300, context.resources.configuration.screenWidthDp - 20)),
            context.dp(minOf(244, context.resources.configuration.screenHeightDp - 16)), true).apply {
            setBackgroundDrawable(context.rounded(context.brand.surface, 16))
            elevation = context.dp(8).toFloat()
            isOutsideTouchable = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
            showAtLocation(anchor, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, context.dp(40))
        }
    }

    fun dismiss() {
        popup?.dismiss()
        popup = null
    }
}
