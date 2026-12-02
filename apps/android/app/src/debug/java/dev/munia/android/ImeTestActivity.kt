package dev.munia.android

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.SurroundingText
import android.widget.EditText
import android.widget.LinearLayout

/** Local editor fixture for instrumented IME tests in the debug APK. */
class ImeTestActivity : Activity() {
    var extractedTextOnly = false
    lateinit var textField: EditText
        private set
    lateinit var passwordField: EditText
        private set
    lateinit var noLearningField: EditText
        private set

    lateinit var decimalField: EditText
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        textField = field("Typing practice", InputType.TYPE_CLASS_TEXT).also(fields::addView)
        passwordField = field("Password practice", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            .also(fields::addView)
        noLearningField = field("Private practice", InputType.TYPE_CLASS_TEXT).apply {
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }.also(fields::addView)
        decimalField = field("Decimal practice", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
            .also(fields::addView)
        setContentView(fields)
        textField.requestFocus()
    }

    private fun field(label: String, kind: Int) = object : EditText(this) {
        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            val input = super.onCreateInputConnection(outAttrs) ?: return null
            return object : InputConnectionWrapper(input, false) {
                override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText? {
                    val result = super.getSurroundingText(beforeLength, afterLength, flags) ?: return null
                    if (!extractedTextOnly) return result
                    // The default InputConnection method has this unknown offset.
                    return SurroundingText(result.text, result.selectionStart, result.selectionEnd, -1)
                }
            }
        }
    }.apply {
        hint = label
        isSingleLine = true
        inputType = kind
        imeOptions = EditorInfo.IME_ACTION_DONE
    }
}
