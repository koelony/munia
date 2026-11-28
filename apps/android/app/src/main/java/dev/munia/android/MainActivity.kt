package dev.munia.android

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private enum class Screen { HOME, SPEECH }
    private var screen = Screen.HOME
    private lateinit var setup: SpeechSetup
    private val capture = Capture()
    private lateinit var root: LinearLayout
    private lateinit var page: LinearLayout
    private lateinit var scroll: ScrollView
    private var keyboardState: TextView? = null
    private var enableKeyboard: Button? = null
    private var chooseKeyboard: Button? = null
    private var recordingButton: Button? = null
    private var captureMessage: TextView? = null
    private var downloadButton: Button? = null
    private var downloadProgress: ProgressBar? = null
    private var downloadMessage: TextView? = null
    private var practice: EditText? = null
    private var draft = ""
    private var recordingStatus = ""
    private val downloadListener: () -> Unit = { refreshDownload() }
    private val inputMethod get() = getSystemService(InputMethodManager::class.java)
    private val keyboardObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refreshKeyboard()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setup = SpeechSetup(this)
        draft = savedInstanceState?.getString("draft").orEmpty()
        screen = if (savedInstanceState?.getBoolean("speech") == true) Screen.SPEECH else Screen.HOME
        root = column().apply {
            setBackgroundColor(Brand.paper)
            isFocusableInTouchMode = true
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
                insets
            }
        }
        setContentView(root)
        display(screen)
    }

    override fun onStart() {
        super.onStart()
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD), false, keyboardObserver,
        )
        ModelDownload.listen(downloadListener)
        refreshDownload()
    }

    override fun onResume() {
        super.onResume()
        refreshKeyboard()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::setup.isInitialized) refreshKeyboard()
    }

    override fun onStop() {
        super.onStop()
        if (capture.active) {
            capture.discard()
            updateCapture("Recording discarded.")
        }
        contentResolver.unregisterContentObserver(keyboardObserver)
        ModelDownload.unlisten(downloadListener)
    }

    override fun onDestroy() {
        capture.close()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("draft", practice?.text?.toString() ?: draft)
        outState.putBoolean("speech", screen == Screen.SPEECH)
        super.onSaveInstanceState(outState)
    }

    private fun display(next: Screen) {
        draft = practice?.text?.toString() ?: draft
        practice = null
        keyboardState = null
        enableKeyboard = null
        chooseKeyboard = null
        recordingButton = null
        captureMessage = null
        downloadButton = null
        downloadProgress = null
        downloadMessage = null
        if (capture.active) {
            capture.discard()
            recordingStatus = "Recording discarded."
        }
        screen = next
        root.removeAllViews()
        root.addView(toolbar())
        scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        page = column().apply { setPadding(dp(22), dp(6), dp(22), dp(26)) }
        scroll.addView(page)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        if (next == Screen.HOME) home() else speech()
        root.requestFocus()
    }

    private fun toolbar() = row().apply {
        setPadding(dp(20), dp(4), dp(20), dp(8))
        val icon = ImageView(this@MainActivity).apply {
            setImageResource(R.mipmap.munia)
            inaccessibleDecoration()
        }
        addView(icon, LinearLayout.LayoutParams(dp(34), dp(34)))
        val name = label("Munia", 23f, strong = true)
        addView(name, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(9) })
        addView(control(
            if (screen == Screen.HOME) "Speech setup" else "Home",
            Brand.surface, Brand.slate, Brand.line,
        ) { display(if (screen == Screen.HOME) Screen.SPEECH else Screen.HOME) })
    }

    private fun home() {
        val hero = FrameLayout(this).apply {
            background = rounded(Brand.surface, 24, Brand.line)
            clipToOutline = true
        }
        val branches = ImageView(this).apply {
            setImageResource(R.drawable.desktop_branches)
            alpha = 0.48f
            scaleType = ImageView.ScaleType.FIT_CENTER
            inaccessibleDecoration()
        }
        hero.addView(branches, FrameLayout.LayoutParams(dp(126), dp(192), Gravity.END or Gravity.BOTTOM))
        val finch = ImageView(this).apply {
            setImageResource(R.drawable.desktop_munia)
            scaleX = -1f
            inaccessibleDecoration()
        }
        hero.addView(finch, FrameLayout.LayoutParams(dp(66), dp(56), Gravity.END or Gravity.TOP).apply {
            topMargin = dp(20)
            marginEnd = dp(20)
        })
        val introduction = column().apply {
            setPadding(dp(18), dp(19), dp(74), dp(20))
            val title = label("Voice, in your\nown words.", 30f, strong = true).apply { isAccessibilityHeading = true }
            addView(title)
            gap(10)
            addView(label("Set up Munia Keyboard to dictate from a text field.", 15f, Brand.soft))
        }
        hero.addView(introduction, FrameLayout.LayoutParams(-1, -2))
        page.addView(hero)
        page.gap(19)
        val keyboardCard = card("Set up your keyboard")
        keyboardState = label("", 14f, Brand.soft).also(keyboardCard::addView)
        keyboardCard.gap(11)
        enableKeyboard = control("Enable Munia", Brand.slate, Brand.white) {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }.also(keyboardCard::addView)
        keyboardCard.gap(7)
        chooseKeyboard = control("Choose Munia Keyboard", Brand.paper, Brand.slate, Brand.line) {
            inputMethod.showInputMethodPicker()
        }.also(keyboardCard::addView)
        refreshKeyboard()
        page.gap(13)
        val tryCard = card("Try dictation")
        captureMessage = label(
            recordingStatus.ifEmpty { "Test the microphone here, or use Munia in the practice field." },
            14f, Brand.soft,
        ).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        tryCard.addView(captureMessage)
        tryCard.gap(10)
        recordingButton = control("Test microphone", Brand.red, Brand.white, onClick = ::toggleRecording)
            .apply {
                compoundDrawablePadding = dp(7)
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_microphone, 0, 0, 0)
            }.also(tryCard::addView)
        tryCard.gap(10)
        practice = entry("Practice field", false, draft).also(tryCard::addView)
    }

    private fun refreshKeyboard() {
        val expected = ComponentName(this, MuniaKeyboard::class.java)
        val enabled = inputMethod.enabledInputMethodList.any {
            ComponentName(it.packageName, it.serviceName) == expected
        }
        val selectedId = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val selected = selectedId?.let(ComponentName::unflattenFromString) == expected
        keyboardState?.text = when {
            selected -> "Munia Keyboard is selected."
            enabled -> "Munia is enabled. Choose it as your keyboard."
            else -> "Enable Munia in Android settings, then choose it below."
        }
        keyboardState?.setTextColor(if (selected) Brand.success else Brand.soft)
        enableKeyboard?.visibility = if (enabled) View.GONE else View.VISIBLE
        chooseKeyboard?.isEnabled = enabled
        chooseKeyboard?.alpha = if (enabled) 1f else 0.50f
    }

    private fun toggleRecording() {
        if (capture.active) {
            capture.stop()
            recordingButton?.isEnabled = false
            updateCapture("Finishing recording…")
            return
        }
        if (!canRecord()) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
            return
        }
        beginRecording()
    }

    private fun beginRecording() {
        if (capture.active || screen != Screen.HOME) return
        inputMethod.hideSoftInputFromWindow(root.windowToken, 0)
        root.requestFocus()
        updateCapture("Opening microphone…")
        capture.start(
            { updateCapture("Recording · up to $MAX_RECORDING_SECONDS seconds") },
            { result -> updateCapture(result.fold(setup.backend::captureStatus) {
                it.message ?: "Recording failed."
            }) },
        )
        recordingButton?.apply {
            text = "Stop recording"
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
        }
    }

    private fun updateCapture(message: String) {
        recordingStatus = message
        captureMessage?.text = message
        recordingButton?.text = if (capture.active) "Stop recording" else "Test microphone"
        if (!capture.active) recordingButton?.apply {
            isEnabled = true
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_microphone, 0, 0, 0)
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code == MIC && canRecord()) beginRecording()
        else if (code == MIC) updateCapture("Microphone permission is off. You can allow it in Android settings.")
    }

    private fun speech() {
        page.addView(label("Speech setup", 30f, strong = true).apply { isAccessibilityHeading = true })
        page.gap(6)
        page.addView(label("Choose where Munia should turn speech into text.", 15f, Brand.soft))
        page.gap(17)
        page.addView(row().apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = rounded(Brand.surface, 15)
            SpeechBackend.entries.forEach { backend ->
                val selected = setup.backend == backend
                weighted(control(
                    if (backend == SpeechBackend.LOCAL) "Model download" else "Relay devices",
                    if (selected) Brand.slate else Brand.surface,
                    if (selected) Brand.white else Brand.slate,
                ) {
                    setup.backend = backend
                    display(Screen.SPEECH)
                }.apply { isSelected = selected })
            }
        })
        page.gap(14)
        if (setup.backend == SpeechBackend.LOCAL) showModel() else showRelay()
    }

    private fun showModel() {
        val panel = card(ModelDownload.MODEL_NAME)
        panel.addView(label("Multilingual · 190 MB", 14f, Brand.soft))
        panel.gap(9)
        panel.addView(label("Munia verifies the file before storing it. Android transcription is still in development.", 15f))
        panel.gap(14)
        downloadButton = control("Download model", Brand.red, Brand.white) { ModelDownload.start(this) }
            .also(panel::addView)
        downloadProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
            .also(panel::addView)
        downloadMessage = label("", 14f, Brand.soft).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }.also(panel::addView)
        refreshDownload()
    }

    private fun refreshDownload() {
        val button = downloadButton ?: return
        val progress = ModelDownload.progress
        val stored = ModelDownload.stored(this)
        val error = ModelDownload.error
        button.text = when {
            stored -> "Model downloaded"
            progress != null -> "Downloading · $progress%"
            error != null -> "Retry download"
            else -> "Download model"
        }
        button.isEnabled = progress == null && !stored
        button.alpha = if (button.isEnabled) 1f else 0.7f
        downloadProgress?.apply {
            visibility = if (progress == null) View.GONE else View.VISIBLE
            this.progress = progress ?: 0
        }
        downloadMessage?.apply {
            text = when {
                stored -> "File verified and saved. Android transcription is unavailable."
                error != null -> error
                else -> ""
            }
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            setTextColor(if (error != null && !stored) Brand.redText else Brand.soft)
        }
    }

    private fun showRelay() {
        val panel = card("Desktop pairing")
        panel.addView(label("Copy pairing details in Munia Desktop. Relay transport is unavailable in this build.", 14f, Brand.soft))
        panel.gap(12)
        val saved = setup.relay
        if (saved != null) {
            panel.addView(label("Saved · unverified", 14f, Brand.slate, strong = true))
            panel.gap(5)
            panel.addView(label(saved.locator, 19f, strong = true))
            panel.addView(label(saved.hostEndpointId, 13f, Brand.soft).apply { setTextIsSelectable(true) })
            panel.gap(7)
            panel.addView(control("Remove saved device", Brand.paper, Brand.slate, Brand.line) {
                setup.relay = null
                display(Screen.SPEECH)
            })
            panel.gap(12)
        }
        val data = entry("Desktop pairing JSON", true)
        panel.addView(data)
        panel.gap(9)
        val actions = row()
        actions.weighted(control("Paste", Brand.paper, Brand.slate, Brand.line) {
            val clip = getSystemService(ClipboardManager::class.java).primaryClip
            if (clip != null && clip.itemCount > 0) data.setText(clip.getItemAt(0).coerceToText(this))
        })
        actions.addView(View(this), LinearLayout.LayoutParams(dp(7), 1))
        val feedback = label("", 14f, Brand.redText).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        actions.weighted(control("Save device", Brand.slate, Brand.white) {
            runCatching { RelayDevice.parse(data.text.toString()) }.fold(
                {
                    setup.relay = it
                    inputMethod.hideSoftInputFromWindow(root.windowToken, 0)
                    display(Screen.SPEECH)
                },
                { feedback.text = it.message; feedback.visibility = View.VISIBLE },
            )
        })
        panel.addView(actions)
        panel.addView(feedback)
        page.gap(13)
        val identity = card("Phone Endpoint ID")
        identity.addView(label("Copy this public ID to approve the phone in Munia Desktop.", 14f, Brand.soft))
        identity.gap(9)
        runCatching { PhoneIdentity.publicId(this) }.fold(
            { id ->
                identity.addView(label(id, 13f).apply { setTextIsSelectable(true) })
                identity.gap(8)
                identity.addView(control("Copy public ID", Brand.paper, Brand.slate, Brand.line) {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Munia Endpoint ID", id))
                })
            },
            { identity.addView(label(it.message ?: "Could not create the phone identity.", 14f, Brand.redText)) },
        )
    }

    private fun card(title: String) = column().apply {
        setPadding(dp(15), dp(14), dp(15), dp(14))
        background = rounded(Brand.surface, 18, Brand.line)
        addView(label(title, 19f, strong = true).apply { isAccessibilityHeading = true })
        gap(7)
        page.addView(this, LinearLayout.LayoutParams(-1, -2))
    }

    private fun entry(placeholder: String, multiline: Boolean, initial: String = "") = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_TEXT or
            if (multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            else InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        hint = placeholder
        contentDescription = placeholder
        textSize = 15f
        minLines = if (multiline) 2 else 1
        maxLines = if (multiline) 4 else 2
        minHeight = dp(47)
        setPadding(dp(12), dp(9), dp(12), dp(9))
        setTextColor(Brand.ink)
        setHintTextColor(Brand.soft)
        background = rounded(Brand.paper, 12, Brand.line)
        setText(initial)
    }

    private companion object {
        const val MIC = 42
    }
}
