package dev.munia.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MuniaKeyboard : InputMethodService() {
    private val capture = Capture()
    private lateinit var setup: SpeechSetup
    private var status: TextView? = null
    private var mic: Button? = null
    private var keyboardRows: LinearLayout? = null
    private var shifted = false
    private var symbols = false
    private var voiceAllowed = true

    override fun onCreate() {
        super.onCreate()
        setup = SpeechSetup(this)
    }

    override fun onCreateInputView(): View = column().apply {
        setBackgroundColor(Brand.surface)
        setPadding(dp(6), dp(7), dp(6), dp(7))
        setOnApplyWindowInsetsListener { view, insets ->
            val nav = insets.getInsets(WindowInsets.Type.navigationBars())
            view.setPadding(dp(6) + nav.left, dp(7), dp(6) + nav.right, dp(7) + nav.bottom)
            insets
        }
        val header = row().apply {
            setPadding(dp(5), 0, dp(4), 0)
            addView(label("Munia", 18f, strong = true), LinearLayout.LayoutParams(0, -2, 1f))
            val switcher = control("Switch", Brand.paper, Brand.slate, Brand.line) {
                getSystemService(InputMethodManager::class.java).showInputMethodPicker()
            }.apply { contentDescription = "Switch keyboard" }
            addView(switcher)
            addView(View(this@MuniaKeyboard), LinearLayout.LayoutParams(dp(6), 1))
            mic = control("Dictate", Brand.red, Brand.white, onClick = ::toggleRecording).also(::addView)
        }
        addView(header)
        status = label("", 13f, Brand.soft).apply {
            setPadding(dp(8), dp(5), dp(8), dp(6))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addView(status)
        keyboardRows = column().also(::addView)
        refreshKeys()
        refreshVoice()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        capture.discard()
        val inputType = info?.inputType ?: InputType.TYPE_NULL
        val kind = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        voiceAllowed = kind == InputType.TYPE_CLASS_TEXT && variation !in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )
        shifted = false
        symbols = kind == InputType.TYPE_CLASS_NUMBER || kind == InputType.TYPE_CLASS_PHONE
        refreshKeys()
        refreshVoice()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        capture.discard()
        super.onFinishInputView(finishingInput)
    }

    override fun onDestroy() {
        capture.close()
        super.onDestroy()
    }

    private fun refreshVoice() {
        mic?.visibility = if (voiceAllowed) View.VISIBLE else View.GONE
        setStatus(
            when {
                !voiceAllowed -> ""
                !canRecord() -> "Allow microphone access to dictate."
                else -> "Dictate · Up to $MAX_RECORDING_SECONDS seconds"
            },
        )
    }

    private fun setStatus(copy: String) {
        status?.apply {
            text = copy
            visibility = if (copy.isEmpty()) View.GONE else View.VISIBLE
        }
        mic?.apply {
            text = if (capture.active) "Stop" else "Dictate"
            if (!capture.active) isEnabled = true
        }
    }

    private fun toggleRecording() {
        if (!voiceAllowed) return
        if (capture.active) {
            capture.stop()
            mic?.isEnabled = false
            setStatus("Finishing recording…")
        } else if (!canRecord()) {
            startActivity(Intent(this, MicrophonePermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            capture.start(
                { setStatus("Recording · Up to $MAX_RECORDING_SECONDS seconds") },
                { result -> setStatus(result.fold(setup.backend::captureStatus) {
                    it.message ?: "Recording failed."
                }) },
            )
            setStatus("Opening microphone…")
        }
    }

    private fun refreshKeys() {
        val container = keyboardRows ?: return
        container.removeAllViews()
        val rows = if (symbols) listOf("1234567890", "@#%&*()-+", ".,!?/:;") else listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        rows.forEachIndexed { index, letters ->
            container.addView(row().apply {
                if (index == 2) key(if (symbols) "ABC" else "⇧", "Shift", 1.24f, Brand.slateSoft) {
                    if (symbols) symbols = false else shifted = !shifted
                    refreshKeys()
                }
                letters.forEach { letter ->
                    val value = if (shifted) letter.uppercase() else letter.toString()
                    key(value) { type(value) }
                }
                if (index == 2) key("⌫", "Delete", 1.24f, Brand.slateSoft) {
                    val input = currentInputConnection ?: return@key
                    if (!input.getSelectedText(0).isNullOrEmpty()) input.commitText("", 1)
                    else input.deleteSurroundingTextInCodePoints(1, 0)
                }
            })
        }
        container.addView(row().apply {
            key(if (symbols) "ABC" else "123", "Letters or symbols", 1.5f, Brand.slateSoft) {
                symbols = !symbols
                shifted = false
                refreshKeys()
            }
            key(",", "Comma") { type(",") }
            key("Space", weight = 4f) { type(" ") }
            key(".", "Period") { type(".") }
            key("↵", "Enter", 1.5f, Brand.slateSoft) {
                if (!sendDefaultEditorAction(true)) sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            }
        })
    }

    private fun LinearLayout.key(
        copy: String,
        accessible: String = copy,
        weight: Float = 1f,
        fill: Int = Brand.paper,
        action: () -> Unit,
    ) {
        val key = control(copy, fill, Brand.ink, Brand.line, action).apply {
            contentDescription = accessible
            setPadding(0, 0, 0, 0)
            textSize = 15f
        }
        addView(key, LinearLayout.LayoutParams(0, dp(45), weight).apply {
            setMargins(dp(2), dp(2), dp(2), dp(2))
        })
    }

    private fun type(text: String) {
        currentInputConnection?.commitText(text, 1)
        if (shifted) {
            shifted = false
            refreshKeys()
        }
    }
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
