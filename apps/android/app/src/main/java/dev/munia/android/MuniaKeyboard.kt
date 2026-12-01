package dev.munia.android

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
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
    private var keyboardRoot: LinearLayout? = null
    private var typing: TypingInput? = null
    private var typingView: TypingKeyboardView? = null
    private val typingSettings by lazy { TypingSettingsBridge(this) }
    private val composition by lazy { TypingCompositionController(application as MuniaApp, typingSettings) }
    private val layoutMenu by lazy { KeyboardLayoutMenu(typingSettings) }
    private var state = KeyboardState.restore(null)

    override fun onCreate() {
        super.onCreate()
        capture = Capture(this)
        state = typingSettings.reload()
    }

    override fun onCreateInputView(): View = FrameLayout(this).apply {
        fun applyInsets(insets: WindowInsets?) {
            val bars = WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout()
            val bottomTypes = bars or WindowInsets.Type.mandatorySystemGestures()
            val nav = insets?.getInsets(bars)
            val dispatchedBottom = insets?.getInsets(bottomTypes)?.bottom ?: 0
            // Window metrics can already reflect a new navigation bar while the attached view
            // is still receiving insets from the previous navigation mode.
            val windowBottom = window?.window?.windowManager?.currentWindowMetrics
                ?.windowInsets?.getInsets(bottomTypes)?.bottom ?: 0
            setPadding(context.dp(14) + (nav?.left ?: 0), context.dp(6),
                context.dp(14) + (nav?.right ?: 0), context.dp(8) + maxOf(dispatchedBottom, windowBottom))
        }

        // The frame owns the safe area across editor sessions. Seed it when the window already
        // has insets and request the first dispatch even if the frame is attached after it.
        setOnApplyWindowInsetsListener { _, insets ->
            applyInsets(insets)
            insets
        }
        applyInsets(window?.window?.decorView?.rootWindowInsets)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                view.rootWindowInsets?.let(::applyInsets)
                view.requestApplyInsets()
            }

            override fun onViewDetachedFromWindow(view: View) = Unit
        })
        addView(column().also { keyboardRoot = it }, FrameLayout.LayoutParams(-1, -2))
        renderKeyboard()
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        endEditorSession()
        state = typingSettings.reload()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        endEditorSession()
        state = typingSettings.reload()
        val editor = KeyboardEditor.from(info?.inputType ?: InputType.TYPE_NULL, info?.imeOptions ?: 0,
            info?.actionLabel?.toString(), info?.actionId ?: 0, info?.privateImeOptions)
        state = state.start(editor)
        val bound = currentInputConnection
        typing = TypingInput(editor, { bound?.takeIf { it === currentInputConnection } }, ::sendDownUpKeyEvents) {
            typingView?.showShift(it)
        }
        if (state.mode == KeyboardMode.ENGLISH) typing?.refreshCaps()
        startComposition()
        renderKeyboard()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        endEditorSession(finishComposition = true)
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        endEditorSession(finishComposition = true)
        super.onFinishInput()
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        val selection = EditorSelection(newSelStart, newSelEnd)
        if (state.mode != KeyboardMode.VOICE) typing?.selectionChanged(selection, state.mode == KeyboardMode.ENGLISH)
        composition.selectionChanged(
            selection,
            if (candidatesStart >= 0 && candidatesEnd >= candidatesStart) {
                CompositionRange(candidatesStart, candidatesEnd)
            } else null,
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        layoutMenu.dismiss()
        composition.dismissLookup()
        typingView?.dismissPopups()
        panel?.discard()
        super.onConfigurationChanged(newConfig)
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onDestroy() {
        endEditorSession()
        keyboardRoot = null
        capture.close()
        super.onDestroy()
    }

    private fun startComposition() {
        typing?.let { composition.start(state, it) { currentInputConnection } }
    }

    private fun endEditorSession(finishComposition: Boolean = false) {
        composition.close(finishComposition)
        layoutMenu.dismiss()
        panel?.discard()
        panel = null
        typing = null
        typingView?.dismissPopups()
        typingView = null
        state = state.finish()
    }

    private fun updateKeyboard(next: KeyboardState) {
        composition.dismissFollowUps()
        if (next === state) return
        val modeChanged = next.mode != state.mode || next.chineseLayout != state.chineseLayout
        if (modeChanged) {
            composition.confirmLiteral()
            composition.close(finish = true)
            typing?.composition = null
        }
        layoutMenu.dismiss()
        panel?.discard()
        panel = null
        typingSettings.remember(state, next)
        state = next
        if (modeChanged) startComposition()
        typing?.endEditSequence()
        if (next.mode != KeyboardMode.VOICE) typing?.refreshCaps()
        renderKeyboard()
    }

    private fun renderKeyboard() {
        val root = keyboardRoot ?: return
        composition.detachViews()
        val context = ContextThemeWrapper(withVoiceAppearance(), R.style.Theme_Munia)
        val rendered = state
        typingView = null
        root.removeAllViews()
        (root.parent as View).setBackgroundColor(context.brand.surface)
        if (rendered.mode == KeyboardMode.VOICE) root.addVoice(context, rendered)
        else root.addTyping(context, rendered)
    }

    private fun LinearLayout.addVoice(context: Context, rendered: KeyboardState) {
        val typing = context.button(getString(R.string.keyboard_typing), Emphasis.SECONDARY) {
            if (state === rendered) updateKeyboard(state.returnToTyping())
        }
        val voice = VoicePanel(
            context,
            capture,
            targetInHeader = true,
            insert = { text -> state === rendered && commitTranscript(text) },
            openSetup = ::openSpeechSetup,
            accessory = CursorPad(context) { left ->
                sendDownUpKeyEvents(if (left) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
            },
            onBusyChanged = { busy -> typing.isEnabled = !busy },
        ) {
            startActivity(Intent(this@MuniaKeyboard, MicrophonePermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        panel = voice
        addView(context.row().apply {
            // Keep the voice wordmark shortcut to Android's keyboard picker.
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
                    if (state === rendered) {
                        panel?.discard()
                        showPicker()
                    }
                    true
                }
            })
            addView(FrameLayout(context).apply {
                addView(voice.target, FrameLayout.LayoutParams(-1, -2))
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(4) })
            addView(typing)
            addView(BackspaceKey(context, ::deleteChar, ::deleteWord),
                LinearLayout.LayoutParams(context.dp(56), context.dp(MIN_TOUCH_DP)))
        })
        gap(4)
        addView(voice.view)
    }

    private fun LinearLayout.addTyping(context: Context, rendered: KeyboardState) {
        val editor = rendered.editor
        val settings = typingSettings.options
        val canCycle = editor?.canChooseManualLayout == true && settings.ordered.size > 1
        val toolbar = TypingToolbar(context, rendered, canCycle,
            cycle = {
                if (state === rendered) {
                    if (canCycle) {
                        val active = if (rendered.mode == KeyboardMode.CHINESE) TypingLayout.chinese(rendered.chineseLayout)
                            else TypingLayout.ENGLISH
                        updateKeyboard(rendered.select(settings.next(active)))
                    } else openTypingPicker()
                }
            },
            systemPicker = { if (state === rendered) openTypingPicker() },
            layouts = { showLayoutMenu(it, rendered) },
            voice = { if (state === rendered) updateKeyboard(rendered.select(KeyboardMode.VOICE)) },
        )
        addView(toolbar.view)
        gap(4)
        val input = typing ?: return
        val feedback = TypingFeedback(settings)
        val view = TypingKeyboardView(
            context, rendered, input,
            shapeWildcard = typingSettings.shapeWildcard,
            toneHints = settings.toneHints,
            feedback = feedback,
            isCurrent = { state === rendered },
            showPage = { page -> if (state === rendered) updateKeyboard(rendered.showPage(page)) },
            showLayouts = { showLayoutMenu(it, rendered) },
            recentEmoji = { typingSettings.recentEmoji(editor) },
            selectEmoji = { typingSettings.rememberEmoji(editor, it) },
        )
        typingView = view
        addView(view)
        if (rendered.mode == KeyboardMode.CHINESE) {
            val grid = FrameLayout(context)
            addView(grid)
            composition.bind(context, toolbar, grid, view, feedback)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        typing?.endEditSequence()
        return super.onKeyDown(keyCode, event)
    }

    private fun openTypingPicker() {
        typing?.endEditSequence()
        composition.confirmLiteral()
        showPicker()
    }

    private fun showLayoutMenu(anchor: View, rendered: KeyboardState) {
        if (state !== rendered) return
        typing?.endEditSequence()
        layoutMenu.show(anchor, rendered, { state === rendered }, ::updateKeyboard,
            ::openTypingPicker, composition::confirmLiteral) {
            if (rendered.page == KeyboardPage.EMOJI) renderKeyboard()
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
        if (state.mode != KeyboardMode.VOICE || state.editor?.canUseVoice != true) return false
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
