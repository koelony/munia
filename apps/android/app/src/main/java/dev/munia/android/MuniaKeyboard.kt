package dev.munia.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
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
import android.widget.PopupMenu

class MuniaKeyboard : InputMethodService() {
    private lateinit var capture: Capture
    private var panel: VoicePanel? = null
    private var keyboardRoot: LinearLayout? = null
    private var typing: TypingInput? = null
    private var typingView: TypingKeyboardView? = null
    private var composition: CompositionSession? = null
    private val dictionaries by lazy { TypingDictionaries(assets) }
    private val phrases by lazy { AssociatedPhrases(dictionaries.associatedEntries) }
    private val phraseScope by lazy { learningScope("associated", dictionaries.associatedEntries) }
    private val lookup = CandidateLookupView()
    private var settings = TypingSettings()
    private val shapeWildcard by lazy { preferences.getBoolean("cangjie_wildcard", false) }
    private val engines = mutableMapOf<EngineConfiguration, InputEngine>()
    private data class EngineConfiguration(val layout: ChineseLayout, val generation: Int?, val lazySounds: Boolean)
    private val learning by lazy {
        CandidateLearning(
            load = { CandidateLearning.read(preferences.getString("candidate_counts_v1", "").orEmpty()) },
            save = { preferences.edit().putString("candidate_counts_v1", CandidateLearning.write(it)).apply() },
            day = { System.currentTimeMillis() / 86_400_000L },
        )
    }
    private val learningScopes = mutableMapOf<Pair<ChineseLayout, Int?>, String>()
    private var privateTyping = false
    private val learningOptIn get() = preferences.getBoolean("learn_candidate_order", false)
    private var candidates: CandidateViews? = null
    private var layoutMenu: PopupMenu? = null
    private val typingPreferences by lazy { TypingPreferences(this) }
    private val preferences get() = typingPreferences.store
    private var state = KeyboardState.restore(null)

    override fun onCreate() {
        super.onCreate()
        capture = Capture(this)
        refreshTypingSettings()
    }

    private fun refreshTypingSettings() {
        settings = typingPreferences.read()
        state = KeyboardState.restore(
            preferences.getString("last_manual_mode", null),
            preferences.getString("last_chinese_layout", null),
            settings,
        )
        learning.invalidate()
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
        refreshTypingSettings()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        endEditorSession()
        refreshTypingSettings()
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
        composition?.selectionChanged(
            selection,
            if (candidatesStart >= 0 && candidatesEnd >= candidatesStart) {
                CompositionRange(candidatesStart, candidatesEnd)
            } else null,
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        layoutMenu?.dismiss()
        lookup.dismiss()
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
        val editor = state.editor ?: return
        if (state.mode != KeyboardMode.CHINESE || !editor.canChooseManualLayout) return
        val bound = currentInputConnection ?: return
        val target = AndroidCompositionTarget(bound) { currentInputConnection }
        val layout = state.chineseLayout
        val table = dictionaries.table(layout, settings.generation)
        val config = EngineConfiguration(layout, table.generation, layout == ChineseLayout.JYUTPING && settings.lazySounds)
        val engine = engines.getOrPut(config) {
            if (layout == ChineseLayout.JYUTPING) JyutpingEngine(table.entries, config.lazySounds)
            else ShapeEngine(table.entries, layout, shapeWildcard)
        }
        val scope = {
            learningScopes.getOrPut(layout to table.generation) {
                learningScope(layout.name.lowercase() + (table.generation ?: ""), table.entries)
            }
        }
        val eligible = { editor.allowsLearning(learningOptIn, privateTyping) }
        val ranked = InputEngine { current, key ->
            val result = engine.handle(current, key)
            val ordered = learning.rank(result.composition.candidates, scope, eligible())
            result.copy(composition = result.composition.copy(candidates = ordered))
        }
        val manuallyTyping = typing ?: return
        composition = CompositionSession(
            ranked, target,
            candidateCommitted = { learning.record(it, scope, eligible()) },
            phrases = if (settings.associatedPhrases) ({ phrases }) else null,
            rankPhrases = { learning.rank(it, { phraseScope }, eligible()) },
            phraseCommitted = { learning.record(it, { phraseScope }, eligible()) },
            revert = manuallyTyping.revert,
        ) { candidates?.show(composition) }
        manuallyTyping.composition = composition
    }

    private fun endEditorSession(finishComposition: Boolean = false) {
        lookup.dismiss()
        composition?.close(finishComposition)
        composition = null
        candidates = null
        layoutMenu?.dismiss()
        layoutMenu = null
        panel?.discard()
        panel = null
        typing = null
        typingView?.dismissPopups()
        typingView = null
        state = state.finish()
    }

    private fun updateKeyboard(next: KeyboardState) {
        composition?.dismissFollowUps()
        if (next === state) return
        val modeChanged = next.mode != state.mode || next.chineseLayout != state.chineseLayout
        if (modeChanged) {
            composition?.literal()
            composition?.close(finish = true)
            composition = null
            typing?.composition = null
        }
        layoutMenu?.dismiss()
        layoutMenu = null
        panel?.discard()
        panel = null
        if (next.lastManualMode != state.lastManualMode) {
            preferences.edit().putString("last_manual_mode", next.lastManualMode.name).apply()
        }
        if (next.chineseLayout != state.chineseLayout) {
            preferences.edit().putString("last_chinese_layout", next.chineseLayout.name).apply()
        }
        state = next
        if (modeChanged) startComposition()
        typing?.endEditSequence()
        if (next.mode != KeyboardMode.VOICE) typing?.refreshCaps()
        renderKeyboard()
    }

    private fun renderKeyboard() {
        val root = keyboardRoot ?: return
        lookup.dismiss()
        val context = ContextThemeWrapper(withVoiceAppearance(), R.style.Theme_Munia)
        val rendered = state
        typingView = null
        candidates = null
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
        val toolbar = context.row()
        val canCycle = editor?.canChooseManualLayout == true && settings.ordered.size > 1
        val picker = context.button("", Emphasis.SECONDARY) {
            if (state === rendered) {
                if (canCycle) {
                    val active = if (state.mode == KeyboardMode.CHINESE) TypingLayout.chinese(state.chineseLayout)
                        else TypingLayout.ENGLISH
                    updateKeyboard(selectLayout(settings.next(active)))
                } else openTypingPicker()
            }
        }.apply {
            contentDescription = getString(if (canCycle) R.string.keyboard_next_layout else R.string.keyboard_system_picker)
            tooltipText = contentDescription
            setOnLongClickListener {
                if (state === rendered) openTypingPicker()
                true
            }
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_keyboard_globe, 0, 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(currentTextColor)
            minWidth = context.dp(MIN_TOUCH_DP)
        }
        toolbar.addView(picker)
        val layout = when {
            editor?.kind == EditorKind.PHONE -> getString(R.string.keyboard_phone_pad)
            rendered.page == KeyboardPage.NUMBER_PAD -> getString(R.string.keyboard_number_pad)
            editor?.kind == EditorKind.PASSWORD -> getString(R.string.keyboard_password)
            rendered.mode == KeyboardMode.CHINESE -> rendered.chineseLayout.title
            else -> rendered.mode.title
        }
        if (editor?.canChooseManualLayout == true) {
            val switch = context.button("$layout ▾", Emphasis.SEGMENT) {}
            switch.contentDescription = getString(R.string.keyboard_choose_layout, layout)
            switch.setOnClickListener { if (state === rendered) showLayoutMenu(switch, rendered) }
            toolbar.addView(switch)
        } else if (editor?.canEdit == true) {
            toolbar.addView(context.label(layout, 14f).apply { setPadding(context.dp(8), 0, context.dp(8), 0) })
        }
        val strip = context.row()
        toolbar.addView(strip, LinearLayout.LayoutParams(0, context.dp(MIN_TOUCH_DP), 1f))
        val mic = if (editor?.canUseVoice == true) {
            context.button(getString(R.string.keyboard_voice), Emphasis.PRIMARY) {
                if (state === rendered) updateKeyboard(state.select(KeyboardMode.VOICE))
            }.apply {
                contentDescription = getString(R.string.keyboard_voice)
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_microphone, 0, 0, 0)
                compoundDrawableTintList = ColorStateList.valueOf(currentTextColor)
                compoundDrawablePadding = context.dp(4)
                minWidth = context.dp(MIN_TOUCH_DP)
            }.also(toolbar::addView)
        } else null
        addView(toolbar)
        gap(4)
        val input = typing ?: return
        val feedback = TypingFeedback(settings)
        val view = TypingKeyboardView(
            context, rendered, input,
            shapeWildcard = shapeWildcard,
            toneHints = settings.toneHints,
            feedback = feedback,
            isCurrent = { state === rendered },
            showPage = { page -> if (state === rendered) updateKeyboard(state.showPage(page)) },
            showLayouts = { anchor -> if (state === rendered) showLayoutMenu(anchor, rendered) },
        )
        typingView = view
        addView(view)
        if (rendered.mode == KeyboardMode.CHINESE) {
            val grid = FrameLayout(context)
            addView(grid)
            candidates = CandidateViews(context, strip, grid, view, feedback, ::showCandidateCodes) { composing ->
                picker.visibility = if (composing) View.GONE else View.VISIBLE
                mic?.text = if (composing) "" else getString(R.string.keyboard_voice)
            }.apply { show(composition) }
        }
    }

    private fun showCandidateCodes(anchor: View, candidate: Candidate) {
        val quick = dictionaries.table(ChineseLayout.QUICK, settings.generation)
        val codes = CandidateCodes.lookup(
            candidate.text,
            dictionaries.table(ChineseLayout.JYUTPING, settings.generation).entries,
            dictionaries.table(ChineseLayout.CANGJIE, 5).entries,
            quick.entries,
        )
        lookup.show(anchor, candidate.text, codes, quick.generation ?: 5)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        typing?.endEditSequence()
        return super.onKeyDown(keyCode, event)
    }

    private fun openTypingPicker() {
        typing?.endEditSequence()
        composition?.literal()
        showPicker()
    }

    private fun showLayoutMenu(anchor: View, rendered: KeyboardState) {
        typing?.endEditSequence()
        layoutMenu?.dismiss()
        layoutMenu = PopupMenu(anchor.context, anchor).apply {
            addLayoutChoice(KeyboardMode.VOICE.title, rendered.mode == KeyboardMode.VOICE, rendered) {
                state.select(KeyboardMode.VOICE)
            }
            for (layout in settings.ordered) {
                val active = if (layout.chinese == null) rendered.mode == KeyboardMode.ENGLISH
                    else rendered.mode == KeyboardMode.CHINESE && layout.chinese == rendered.chineseLayout
                addLayoutChoice(layout.title, active, rendered) { selectLayout(layout) }
            }
            menu.add(R.string.keyboard_system_picker).setOnMenuItemClickListener {
                if (state === rendered) openTypingPicker()
                true
            }
            addLearningMenu(rendered)
            setOnDismissListener { if (layoutMenu === this) layoutMenu = null }
            show()
        }
    }

    private fun selectLayout(layout: TypingLayout) =
        layout.chinese?.let(state::selectChinese) ?: state.select(KeyboardMode.ENGLISH)

    private fun PopupMenu.addLearningMenu(rendered: KeyboardState) {
        menu.add(R.string.keyboard_learn_order).apply {
            isCheckable = true
            isChecked = learningOptIn
            setOnMenuItemClickListener {
                if (state === rendered) {
                    composition?.literal()
                    preferences.edit().putBoolean("learn_candidate_order", !learningOptIn).apply()
                }
                true
            }
        }
        menu.add(R.string.keyboard_private_typing).apply {
            isCheckable = true
            isChecked = privateTyping
            setOnMenuItemClickListener {
                if (state === rendered) {
                    composition?.literal()
                    privateTyping = !privateTyping
                }
                true
            }
        }
        menu.add(R.string.keyboard_reset_learning).setOnMenuItemClickListener {
            if (state === rendered) {
                composition?.literal()
                learning.reset()
            }
            true
        }
    }

    private fun PopupMenu.addLayoutChoice(
        title: String, active: Boolean, rendered: KeyboardState, selected: () -> KeyboardState,
    ) {
        menu.add(title).apply {
            isCheckable = true
            isChecked = active
            setOnMenuItemClickListener {
                if (state === rendered) updateKeyboard(selected())
                true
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
