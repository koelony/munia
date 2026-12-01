package dev.munia.android

import android.text.InputType
import android.view.inputmethod.EditorInfo

internal enum class KeyboardMode(val title: String) {
    VOICE("Voice"),
    ENGLISH("English"),
    CHINESE("中文"),
}

internal enum class KeyboardPage {
    LETTERS, NUMBERS, SYMBOLS, NUMBER_PAD, EMOJI,
}

internal enum class EditorKind {
    TEXT, URL, EMAIL, PASSWORD, NUMBER, PHONE, DATETIME, UNAVAILABLE,
}

internal data class KeyboardEditor(
    val kind: EditorKind,
    val noPersonalizedLearning: Boolean,
    val numericExtras: String = "",
    val capsFlags: Int = 0,
    val allowDoubleSpace: Boolean = false,
    val enter: EnterCommand = EnterCommand.EnterKey,
    val incognito: Boolean = false,
) {
    val canReadForDeletion get() = canUseVoice
    val canUseVoice get() = kind == EditorKind.TEXT || kind == EditorKind.URL || kind == EditorKind.EMAIL
    val canChooseManualLayout get() = kind == EditorKind.TEXT
    val canLearn get() = kind == EditorKind.TEXT && !noPersonalizedLearning && !incognito
    fun allowsLearning(optIn: Boolean, privateTyping: Boolean) = optIn && !privateTyping && canLearn
    val canEdit get() = kind != EditorKind.UNAVAILABLE
    val primaryPage get() = when (kind) {
        EditorKind.NUMBER, EditorKind.PHONE, EditorKind.DATETIME -> KeyboardPage.NUMBER_PAD
        else -> KeyboardPage.LETTERS
    }

    // Android reports word caps at a paragraph start even for a sentence-caps request.
    fun shouldAutoCap(cursorCapsMode: Int) = capsFlags != 0 && cursorCapsMode != 0

    companion object {
        private const val CAPS_FLAGS =
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_CAP_WORDS or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES

        fun from(
            inputType: Int,
            imeOptions: Int,
            actionLabel: String? = null,
            actionId: Int = 0,
            privateImeOptions: String? = null,
        ): KeyboardEditor {
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            val noLearning = imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
            val editor = when (inputType and InputType.TYPE_MASK_CLASS) {
                InputType.TYPE_CLASS_TEXT -> KeyboardEditor(
                    when (variation) {
                        InputType.TYPE_TEXT_VARIATION_PASSWORD,
                        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> EditorKind.PASSWORD
                        InputType.TYPE_TEXT_VARIATION_URI -> EditorKind.URL
                        InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                        InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> EditorKind.EMAIL
                        else -> EditorKind.TEXT
                    },
                    noLearning,
                )
                InputType.TYPE_CLASS_NUMBER -> KeyboardEditor(EditorKind.NUMBER, noLearning, buildString {
                    if (variation != InputType.TYPE_NUMBER_VARIATION_PASSWORD) {
                        if (inputType and InputType.TYPE_NUMBER_FLAG_SIGNED != 0) append('-')
                        if (inputType and InputType.TYPE_NUMBER_FLAG_DECIMAL != 0) append('.')
                    }
                })
                InputType.TYPE_CLASS_PHONE -> KeyboardEditor(EditorKind.PHONE, noLearning)
                InputType.TYPE_CLASS_DATETIME -> KeyboardEditor(EditorKind.DATETIME, noLearning, when (variation) {
                    InputType.TYPE_DATETIME_VARIATION_DATE -> "/-"
                    InputType.TYPE_DATETIME_VARIATION_TIME -> ":"
                    else -> "/-:"
                })
                else -> KeyboardEditor(EditorKind.UNAVAILABLE, noLearning)
            }
            val normalText = editor.kind == EditorKind.TEXT
            return editor.copy(
                capsFlags = if (normalText) inputType and CAPS_FLAGS else 0,
                allowDoubleSpace = normalText && when (variation) {
                    InputType.TYPE_TEXT_VARIATION_NORMAL,
                    InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
                    InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE,
                    InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT -> true
                    else -> false
                },
                enter = EnterCommand.from(inputType, imeOptions, actionLabel, actionId),
                incognito = privateImeOptions?.split(',')?.any { it.trim() == "dev.munia.android.incognito" } == true,
            )
        }
    }
}

@ConsistentCopyVisibility
internal data class KeyboardState private constructor(
    val lastManualMode: KeyboardMode,
    val chineseLayout: ChineseLayout,
    val editor: KeyboardEditor?,
    val mode: KeyboardMode,
    val page: KeyboardPage,
    val pageBeforeEmoji: KeyboardPage = KeyboardPage.LETTERS,
) {
    private fun manualModeFor(editor: KeyboardEditor?) =
        if (editor?.canChooseManualLayout == true) lastManualMode else KeyboardMode.ENGLISH

    fun start(editor: KeyboardEditor) =
        copy(editor = editor, mode = manualModeFor(editor), page = editor.primaryPage,
            pageBeforeEmoji = KeyboardPage.LETTERS)

    fun finish() =
        copy(editor = null, mode = KeyboardMode.ENGLISH, page = KeyboardPage.LETTERS,
            pageBeforeEmoji = KeyboardPage.LETTERS)

    fun select(mode: KeyboardMode): KeyboardState {
        val editor = editor ?: return this
        if (mode == this.mode) return this
        return when {
            mode == KeyboardMode.VOICE && editor.canUseVoice -> copy(mode = mode)
            mode != KeyboardMode.VOICE && editor.canChooseManualLayout ->
                copy(mode = mode, lastManualMode = mode, page = editor.primaryPage)
            else -> this
        }
    }

    fun select(layout: TypingLayout) = layout.chinese?.let(::selectChinese) ?: select(KeyboardMode.ENGLISH)

    fun selectChinese(layout: ChineseLayout): KeyboardState {
        if (editor?.canChooseManualLayout != true) return this
        if (mode == KeyboardMode.CHINESE && chineseLayout == layout) return this
        return select(KeyboardMode.CHINESE).copy(chineseLayout = layout, page = KeyboardPage.LETTERS)
    }

    fun showPage(page: KeyboardPage): KeyboardState {
        if (this.page == page || mode == KeyboardMode.VOICE || editor?.canEdit != true ||
            editor.primaryPage != KeyboardPage.LETTERS || page == KeyboardPage.NUMBER_PAD) return this
        if (page == KeyboardPage.EMOJI) {
            if (!editor.canChooseManualLayout) return this
            return copy(page = page, pageBeforeEmoji = this.page)
        }
        return copy(page = page)
    }

    fun returnToTyping() =
        if (mode == KeyboardMode.VOICE) copy(mode = manualModeFor(editor)) else this

    companion object {
        fun restore(savedMode: String?, savedChinese: String? = null, settings: TypingSettings = TypingSettings()): KeyboardState {
            val preferred = settings.preferred(savedMode, savedChinese)
            val chinese = preferred.chinese ?: settings.ordered.firstOrNull {
                it.chinese != null && it.name == savedChinese
            }?.chinese ?: settings.ordered.firstNotNullOfOrNull { it.chinese } ?: ChineseLayout.JYUTPING
            return KeyboardState(
                chineseLayout = chinese,
                lastManualMode = if (preferred.chinese == null) KeyboardMode.ENGLISH else KeyboardMode.CHINESE,
                editor = null,
                mode = KeyboardMode.ENGLISH,
                page = KeyboardPage.LETTERS,
            )
        }
    }
}
