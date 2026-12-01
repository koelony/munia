package dev.munia.android

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.WindowInsets
import android.widget.EditText

/** A plain editor for connected IME tests in the debug APK. */
class VoiceImeTestActivity : Activity() {
    lateinit var editor: EditText
        private set

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        editor = EditText(this).apply {
            hint = "Keyboard practice"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
        }
        setContentView(column().apply {
            addView(editor)
            setOnApplyWindowInsetsListener { view, insets ->
                val top = insets.getInsets(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
                view.setPadding(dp(12), top + dp(8), dp(12), 0)
                insets
            }
        })
        editor.requestFocus()
    }
}
