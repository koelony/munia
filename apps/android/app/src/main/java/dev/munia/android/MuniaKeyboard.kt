package dev.munia.android

import android.Manifest
import android.animation.LayoutTransition
import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout

class MuniaKeyboard : InputMethodService() {
    private lateinit var capture: Capture
    private var panel: VoicePanel? = null
    private var voiceAllowed = false

    override fun onCreate() {
        super.onCreate()
        capture = Capture(this)
    }

    override fun onCreateInputView(): View = keyboard()

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        panel?.discard()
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
        panel?.discard()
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
            layoutTransition = LayoutTransition().apply {
                enableTransitionType(LayoutTransition.CHANGING)
                setDuration(180)
            }
            setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(8))
            setOnApplyWindowInsetsListener { view, insets ->
                // Keep every control clear of the 3-button bar, the gesture pill and the system's
                // keyboard navigation buttons, whichever reaches higher.
                val nav = insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout())
                val gestures = insets.getInsets(WindowInsets.Type.mandatorySystemGestures())
                view.setPadding(context.dp(14) + nav.left, context.dp(6),
                    context.dp(14) + nav.right, context.dp(8) + maxOf(nav.bottom, gestures.bottom))
                insets
            }
            val voice = if (voiceAllowed) VoicePanel(context, capture, targetInHeader = true, insert = ::commitTranscript, openSetup = ::openSpeechSetup,
                accessory = CursorPad(context) { left ->
                    sendDownUpKeyEvents(if (left) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
                }) {
                startActivity(Intent(this@MuniaKeyboard, MicrophonePermissionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else null
            panel = voice
            addView(context.row().apply {
                // Long-press the wordmark for Android's keyboard picker; the navigation bar's
                // keyboard switcher remains the usual way to change keyboards.
                addView(context.row().apply {
                    addView(ImageView(context).apply {
                        setImageResource(R.drawable.desktop_munia)
                        inaccessibleDecoration()
                    }, LinearLayout.LayoutParams(context.dp(28), context.dp(26)).apply { marginEnd = context.dp(5) })
                    addView(context.displayLabel("Munia", 18f), LinearLayout.LayoutParams(-2, -2))
                    minimumHeight = context.dp(MIN_TOUCH_DP)
                    contentDescription = "Munia Keyboard. Hold to switch keyboard."
                    isLongClickable = true
                    setOnLongClickListener {
                        panel?.discard()
                        showPicker()
                        true
                    }
                })
                addView(FrameLayout(context).apply {
                    voice?.let { addView(it.target, FrameLayout.LayoutParams(-1, -2)) }
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(4) })
                addView(BackspaceKey(context, ::deleteChar, ::deleteWord),
                    LinearLayout.LayoutParams(context.dp(56), context.dp(MIN_TOUCH_DP)))
            })
            gap(4)
            if (voice != null) {
                addView(voice.view)
            } else {
                addView(context.label("Voice input is unavailable in this field.", 14f, colors.soft))
            }
        }
    }

    private fun openSpeechSetup() {
        requestHideSelf(0)
        startActivity(Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN, MainActivity.OPEN_SPEECH_SETUP)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }

    /** Commits a Relay transcript at the cursor, separated by a space from preceding text. */
    private fun commitTranscript(text: String): Boolean {
        val connection = currentInputConnection ?: return false
        if (!voiceAllowed) return false
        val before = connection.getTextBeforeCursor(1, 0)
        val spaced = if (!before.isNullOrEmpty() && !before.last().isWhitespace()) " $text" else text
        return connection.commitText(spaced, 1)
    }

    private fun deleteChar() {
        sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
    }

    /** Deletes the word before the cursor, or the selection when there is one. */
    private fun deleteWord() {
        val connection = currentInputConnection ?: return
        val selected = connection.getSelectedText(0)
        if (!selected.isNullOrEmpty()) return deleteChar()
        val before = connection.getTextBeforeCursor(64, 0)
        if (before.isNullOrEmpty()) return deleteChar()
        connection.deleteSurroundingText(BackspaceRepeat.wordLength(before), 0)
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
