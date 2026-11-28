package dev.munia.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import android.widget.LinearLayout

class MuniaKeyboard : InputMethodService() {
    private val capture = Capture()
    private var panel: VoicePanel? = null
    private var mode = VoiceMode.DICTATE
    private var voiceAllowed = false

    override fun onCreateInputView(): View = keyboard()

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        capture.discard()
        val type = info?.inputType ?: InputType.TYPE_NULL
        val variation = type and InputType.TYPE_MASK_VARIATION
        voiceAllowed = (type and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT && variation !in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )
        setInputView(keyboard())
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        capture.discard()
        panel = null
        super.onFinishInputView(finishingInput)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        panel?.discard()
        super.onConfigurationChanged(newConfig)
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onDestroy() {
        capture.close()
        super.onDestroy()
    }

    private fun keyboard(): View {
        val context = ContextThemeWrapper(withVoiceAppearance(), R.style.Theme_Munia)
        val colors = context.brand
        panel = null
        return context.column().apply {
            setBackgroundColor(colors.surface)
            setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(8))
            setOnApplyWindowInsetsListener { view, insets ->
                val nav = insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout())
                view.setPadding(context.dp(14) + nav.left, context.dp(6),
                    context.dp(14) + nav.right, context.dp(8) + nav.bottom)
                insets
            }
            addView(context.row().apply {
                addView(context.label("Munia", 18f, strong = true), LinearLayout.LayoutParams(0, -2, 1f))
                addView(ImageButton(context).apply {
                    contentDescription = "Next input method"
                    tooltipText = "Tap for next input method. Hold to choose."
                    setImageResource(R.drawable.ic_globe)
                    setColorFilter(colors.slate)
                    scaleType = android.widget.ImageView.ScaleType.CENTER
                    background = context.rounded(colors.paper, 12, colors.line)
                    setOnClickListener {
                        panel?.discard()
                        if (!switchToNextInputMethod(false)) showPicker()
                    }
                    setOnLongClickListener {
                        panel?.discard()
                        showPicker()
                        true
                    }
                }, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
            })
            if (voiceAllowed) {
                panel = VoicePanel(context, capture, mode, chooseMode = { mode = it }) {
                    startActivity(Intent(this@MuniaKeyboard, MicrophonePermissionActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                addView(checkNotNull(panel).view)
            } else {
                addView(context.label("Voice input is unavailable in this field.", 14f, colors.soft))
            }
        }
    }

    private fun showPicker() = getSystemService(InputMethodManager::class.java).showInputMethodPicker()
}

class MicrophonePermissionActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (canRecord()) finish()
        else if (state == null) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        finish()
    }
}
