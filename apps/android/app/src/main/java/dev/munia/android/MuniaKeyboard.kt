package dev.munia.android

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Insets as EdgeInsets
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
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
    private var editorGestureTip: Boolean? = null
    private var typingView: TypingKeyboardView? = null
    private val hardwareTyping = HardwareTyping()
    private var hardwareKeyboard = false
    private var disconnectingHardware = false
    private var hardwareStripShown = false
    private var hardwareStrip: View? = null
    private val hardwareStripLocation = IntArray(2)
    private val typingSettings by lazy { TypingSettingsBridge(this) }
    private val composition by lazy { TypingCompositionController(application as MuniaApp, typingSettings) }
    private val layoutMenu by lazy { KeyboardLayoutMenu(typingSettings) }
    private var state = KeyboardState.restore(null)

    override fun onCreate() {
        super.onCreate()
        capture = Capture(this)
        state = typingSettings.reload()
        hardwareKeyboard = resources.configuration.hasHardwareKeyboard()
        // The IME owns the safe padding. Let its background reach the display edges.
        window.window?.let { surface ->
            surface.attributes = surface.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
    }

    override fun onCreateInputView(): View = FrameLayout(this).apply {
        val content = column()
        keyboardRoot = content
        addView(content, FrameLayout.LayoutParams(-1, -2))
        fun updateInsets(insets: WindowInsets) {
            val previousPadding = paddingTop + paddingBottom
            applyInputInsets(this, insets)
            if (isLandscape() && state.mode != KeyboardMode.VOICE && keyboardRoot === content &&
                previousPadding != paddingTop + paddingBottom) renderKeyboard(insets)
        }
        setOnApplyWindowInsetsListener { _, insets ->
            updateInsets(insets)
            insets
        }
        window?.window?.decorView?.rootWindowInsets?.let(::updateInsets)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                view.rootWindowInsets?.let(::updateInsets)
                view.requestApplyInsets()
            }
            override fun onViewDetachedFromWindow(view: View) = Unit
        })
        renderKeyboard()
    }

    override fun onCreateCandidatesView(): View? {
        if (!hasHardwareKeyboard()) return null
        val context = ContextThemeWrapper(withVoiceAppearance(), R.style.Theme_Munia)
        val strip = context.row()
        composition.bindHardware(context, strip, TypingFeedback(typingSettings.options))
        return context.column().apply {
            setBackgroundColor(context.brand.surface)
            setPadding(dp(14), dp(2), dp(14), dp(2))
            setOnApplyWindowInsetsListener { view, insets ->
                applyKeyboardInsets(view, insets, dp(14), dp(2), dp(2))
                insets
            }
            addView(strip, LinearLayout.LayoutParams(-1, dp(MIN_TOUCH_DP)))
            hardwareStrip = this
        }
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val strip = hardwareStrip ?: return
        if (!hardwareStripShown || !strip.isShown) return
        // The input frame is hidden in a candidates-only window. Expose the strip for touch.
        strip.getLocationInWindow(hardwareStripLocation)
        val (left, top) = hardwareStripLocation
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.set(left, top, left + strip.width, top + strip.height)
    }

    private fun applyInputInsets(view: View, insets: WindowInsets?) {
        val voice = state.mode == KeyboardMode.VOICE
        val landscape = isLandscape()
        applyKeyboardInsets(view, insets,
            horizontal = dp(if (voice) 14 else 3),
            top = dp(if (voice && !landscape) 6 else 2),
            bottom = dp(if (voice && !landscape) 8 else 0),
            fitSideCutout = voice || !landscape)
    }

    private fun applyKeyboardInsets(
        view: View, insets: WindowInsets?, horizontal: Int, top: Int, bottom: Int, fitSideCutout: Boolean = true,
    ) {
        val nav = insets?.getInsets(WindowInsets.Type.navigationBars()) ?: EdgeInsets.NONE
        val waterfall = insets?.displayCutout?.waterfallInsets ?: EdgeInsets.NONE
        val cutout = insets?.getInsets(WindowInsets.Type.displayCutout()) ?: EdgeInsets.NONE
        val sides = EdgeInsets.max(nav, if (fitSideCutout) cutout else waterfall)
        val mandatory = insets?.getInsets(WindowInsets.Type.mandatorySystemGestures()) ?: EdgeInsets.NONE
        // The attached view can still report the previous navigation mode on its first layout.
        val bottomTypes = WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout() or
            WindowInsets.Type.mandatorySystemGestures()
        val windowBottom = window?.window?.windowManager?.currentWindowMetrics
            ?.windowInsets?.getInsets(bottomTypes)?.bottom ?: 0
        view.setPadding(maxOf(horizontal, sides.left), top, maxOf(horizontal, sides.right),
            bottom + maxOf(nav.bottom, cutout.bottom, waterfall.bottom, mandatory.bottom, windowBottom))
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        if (!restarting) editorGestureTip = null
        val input = typing
        if (restarting && disconnectingHardware && input?.composition?.hasValidSpan() == true) {
            // The framework restarts input on the same connection while rebuilding its views.
            input.endEditSequence()
            return
        }
        endEditorSession(finishComposition = restarting)
        startEditorSession(info)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (typing == null) startEditorSession(info)
        renderKeyboard()
    }

    private fun startEditorSession(info: EditorInfo?) {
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
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        editorGestureTip = null
        endEditorSession(finishComposition = true)
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        endEditorSession(finishComposition = true)
        super.onFinishInput()
    }

    override fun onFinishCandidatesView(finishingInput: Boolean) {
        // A hide requested by updateHardwareStrip only changes the UI. The superclass would
        // finish the editor's composing span and could make an ignored commit look accepted.
        if (finishingInput || !hardwareStripShown) return
        hardwareStripShown = false
        composition.close(finish = true)
        typing?.composition = null
        startComposition()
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
        val keyboardRemoved = hardwareKeyboard && !newConfig.hasHardwareKeyboard()
        hardwareKeyboard = newConfig.hasHardwareKeyboard()
        if (keyboardRemoved) hardwareTyping.editorChanged()
        layoutMenu.dismiss()
        composition.detachHardware()
        hardwareStrip = null
        hardwareStripShown = false
        composition.dismissLookup()
        typingView?.dismissPopups()
        panel?.discard()
        disconnectingHardware = keyboardRemoved
        try {
            super.onConfigurationChanged(newConfig)
        } finally {
            disconnectingHardware = false
        }
        if (keyboardRemoved && currentInputStarted && state.editor?.canEdit == true) {
            requestShowSelf(InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun onEvaluateInputViewShown() = super.onEvaluateInputViewShown() && !hasHardwareKeyboard()

    private fun hasHardwareKeyboard() = hardwareKeyboard

    private fun Configuration.hasHardwareKeyboard() =
        keyboard == Configuration.KEYBOARD_QWERTY && hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO

    private fun isLandscape() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun updateHardwareStrip() {
        val show = hasHardwareKeyboard() && composition.hasHardwareContent
        if (show != hardwareStripShown) {
            hardwareStripShown = show
            setCandidatesViewShown(show)
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onDestroy() {
        endEditorSession()
        keyboardRoot = null
        capture.close()
        super.onDestroy()
    }

    private fun startComposition() {
        typing?.let { composition.start(state, it, { currentInputConnection }, ::updateHardwareStrip) }
    }

    private fun endEditorSession(finishComposition: Boolean = false) {
        composition.close(finishComposition)
        updateHardwareStrip()
        hardwareTyping.editorChanged()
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

    private fun renderKeyboard(insets: WindowInsets? = null) {
        if (hasHardwareKeyboard()) return
        val root = keyboardRoot ?: return
        composition.detachViews()
        val context = ContextThemeWrapper(withVoiceAppearance(), R.style.Theme_Munia)
        val rendered = state
        val frame = root.parent as View
        applyInputInsets(frame, insets ?: frame.rootWindowInsets ?: window?.window?.decorView?.rootWindowInsets)
        typingView = null
        root.removeAllViews()
        frame.setBackgroundColor(context.brand.surface)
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
        val frame = parent as View
        val paddingDp = kotlin.math.ceil((frame.paddingTop + frame.paddingBottom) / resources.displayMetrics.density).toInt()
        val letters = rendered.page == KeyboardPage.LETTERS
        val numberRow = letters && settings.numberRow && editor?.canEdit == true
        val showGestureTip = letters && typingSettings.canShowGestureTip(editor) &&
            (editorGestureTip ?: typingSettings.beginGestureTip(editor).also { editorGestureTip = it })
        val size = TypingPanelSize.forScreen(isLandscape(), resources.configuration.screenHeightDp, paddingDp,
            rendered.page, settings.height, showNumberRow = numberRow, showGestureTip = showGestureTip)
        val toolbar = TypingToolbar(context, rendered, canCycle, size,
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
            showGestureTip = showGestureTip,
            dismissGestureTip = {
                editorGestureTip = false
                typingSettings.dismissGestureTip()
            },
        )
        addView(toolbar.view)
        val input = typing ?: return
        val feedback = TypingFeedback(settings)
        val view = TypingKeyboardView(
            context, rendered, input,
            shapeWildcard = typingSettings.shapeWildcard,
            toneHints = settings.toneHints,
            keyHints = settings.keyHints,
            feedback = feedback,
            size = size,
            isCurrent = { state === rendered },
            showPage = { page -> if (state === rendered) updateKeyboard(rendered.showPage(page)) },
            showLayouts = { showLayoutMenu(it, rendered) },
            recentEmoji = { typingSettings.recentEmoji(editor) },
            recentsEligible = { typingSettings.allowsRecents(editor) },
            rememberEmoji = { typingSettings.rememberEmoji(editor, it) },
        )
        if (size.compact) view.fitSideCutouts()
        typingView = view
        addView(view)
        if (rendered.mode == KeyboardMode.CHINESE) {
            val grid = FrameLayout(context)
            if (size.compact) grid.fitSideCutouts()
            addView(grid)
            composition.bind(context, toolbar, grid, view, feedback, size)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && event.isFromSource(InputDevice.SOURCE_KEYBOARD) &&
            (hasHardwareKeyboard() || event.repeatCount > 0 && hardwareTyping.owns(event.deviceId, keyCode)) &&
            event.flags and KeyEvent.FLAG_SOFT_KEYBOARD == 0
        ) {
            if (typing == null && currentInputStarted) startEditorSession(currentInputEditorInfo)
            val input = typing
            val session = input?.composition
            val toggle = state.hardwareLanguageTarget(typingSettings.options)
            val stroke = HardwareStroke(
                event.deviceId, keyCode, event.unicodeChar, event.isShiftPressed,
                event.isAltPressed || event.isCtrlPressed || event.isMetaPressed || event.isFunctionPressed,
                event.repeatCount != 0,
                printing = event.isPrintingKey,
            )
            val action = hardwareTyping.down(stroke, HardwareTypingState(
                session != null, toggle != null, input?.isComposing == true,
                session?.displayedCandidates?.size ?: 0,
            ))
            val consumed = when (action) {
                HardwareAction.Pass -> false
                HardwareAction.PassAfterLiteral -> {
                    composition.confirmLiteral()
                    false
                }
                HardwareAction.Consume -> true
                HardwareAction.ToggleLanguage -> {
                    if (toggle != null) updateKeyboard(state.select(toggle))
                    true
                }
                is HardwareAction.Insert -> {
                    input?.code(action.text, letter = true)
                    true
                }
                is HardwareAction.Pick -> {
                    session?.displayedCandidates?.getOrNull(action.index)?.let { session.select(session.revision, it.id) }
                    true
                }
                HardwareAction.Cancel -> {
                    if (session?.clear() != true) session?.dismissFollowUps()
                    true
                }
                HardwareAction.Backspace -> session?.backspace() == true
                HardwareAction.Literal -> session?.enter() == true
                HardwareAction.LiteralWithSpace -> session?.space() == true
            }
            if (hardwareTyping.finishDown(stroke, consumed)) return true
        }
        if (!KeyEvent.isModifierKey(keyCode)) typing?.endEditSequence()
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean =
        event != null && hardwareTyping.up(event.deviceId, keyCode) || super.onKeyUp(keyCode, event)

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
            if (rendered.page == KeyboardPage.EMOJI ||
                rendered.page == KeyboardPage.LETTERS && editorGestureTip == true
            ) renderKeyboard()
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
        val connection = currentInputConnection ?: return
        if (!connection.deletePreviousGrapheme()) sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
    }

    /** Deletes the word before the cursor, or the selection when there is one. */
    private fun deleteWord() {
        val connection = currentInputConnection ?: return
        if (!connection.deletePreviousVoiceWord()) sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
    }

    private fun showPicker() = getSystemService(InputMethodManager::class.java).showInputMethodPicker()
}
