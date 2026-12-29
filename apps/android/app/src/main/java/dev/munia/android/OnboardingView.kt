package dev.munia.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar

internal const val MUNIA_TAILSCALE_GUIDE = "https://koelony.com/munia/tailscale/"

internal data class OnboardingPageState(
    val step: OnboardingStep,
    val bubbleAvailable: Boolean = BuildConfig.FLOATING_BUBBLE,
    val bubble: Boolean = false,
    val keyboard: Boolean = false,
    val microphoneDenied: Boolean = false,
    val microphoneGranted: Boolean = true,
    val bubbleGranted: Boolean = false,
    val keyboardEnabled: Boolean = false,
    val tailscale: Boolean = false,
    val cloudHost: String? = null,
    /** True when [cloudHost] is Koelony Cloud itself rather than one of the account's devices. */
    val cloudHosted: Boolean = false,
    val directlyPaired: Boolean = false,
    val hostReady: Boolean = false,
    val signingIn: Boolean = false,
    val connectionMessage: String? = null,
    val bubbleSize: Int = BUBBLE_SIZE_DEFAULT_DP,
    val bubbleSide: BubbleEdge = BubbleEdge.RIGHT,
    val tapMode: VoiceMode = VoiceMode.DICTATE,
) {
    val alreadyConnected get() = cloudHost != null || directlyPaired
}

internal enum class OnboardingAction { PRIMARY, SECONDARY, ACCESS_HELP, TAILSCALE, CONNECT }

internal data class OnboardingConnectionStep(
    val stepLabel: String,
    val title: String,
    val subtitle: String,
    val render: (LinearLayout) -> Unit,
)

/** The same view is rendered by the activity and the Android preview tool. */
internal class OnboardingView(
    private val ui: Context,
    private val state: OnboardingPageState,
    private val act: (OnboardingAction) -> Unit = {},
    private val selectInput: (bubble: Boolean, enabled: Boolean) -> Unit = { _, _ -> },
    private val hostPicker: (LinearLayout, (Boolean) -> Unit) -> Unit = { _, _ -> },
    private val connectionStep: OnboardingConnectionStep? = null,
    private val manualPairing: (LinearLayout) -> Unit = {},
    private val bubbleStyle: (BubbleEdge, Int, VoiceMode) -> Unit = { _, _, _ -> },
) {
    private val step = state.step
    private val colors = ui.brand
    private var bubble = state.bubble
    private var keyboard = state.keyboard
    private var hostReady = state.hostReady
    private val primary = ui.button(primaryLabel(), Emphasis.PRIMARY) { act(OnboardingAction.PRIMARY) }
    private val primaryBackground = primary.background
    private val inputHint = ui.label("Turn on at least one to continue", 14f, colors.soft).apply { gravity = Gravity.CENTER }
    private val skipInputs = link("Skip for now", OnboardingAction.SECONDARY)
    internal val scroll = ScrollView(ui)
    internal val pairingError = ui.label("", 14f, colors.redText).apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    fun build() = ui.column().apply {
        setBackgroundColor(colors.paper)
        addView(ui.onboardingHeader(), LinearLayout.LayoutParams(-1, ui.dp(60)))
        addView(scroll.apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(ui.column().apply {
                setPadding(ui.dp(22), ui.dp(18), ui.dp(22), ui.dp(18))
                addView(ui.label(connectionStep?.stepLabel ?: "Step ${step.number} of 3", 13f, colors.soft))
                gap(if (connectionStep == null) 12 else 7)
                val (title, detail) = connectionStep?.let { it.title to it.subtitle } ?: heading()
                addView(ui.displayLabel(title, if (connectionStep == null) 30f else 26f).apply { isAccessibilityHeading = true })
                gap(8)
                addView(ui.label(detail, 16f, colors.soft))
                gap(if (connectionStep == null) 24 else 13)
                if (connectionStep != null) connectionStep.render(this)
                else {
                    content(this)
                    if (step in illustrated) illustration(this)
                }
            }, FrameLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        if (connectionStep == null) addView(ui.column().apply {
            setPadding(ui.dp(22), ui.dp(8), ui.dp(22), ui.dp(16))
            if (step == OnboardingStep.INPUT) {
                addView(inputHint)
                addView(skipInputs)
                updateInputs()
            } else secondaryLabel()?.let { addView(link(it, OnboardingAction.SECONDARY)) }
            if (step == OnboardingStep.HOST) setPrimaryEnabled(hostReady)
            else if (state.signingIn) setPrimaryEnabled(false)
            addView(primary, LinearLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun heading(): Pair<String, String> = when (step) {
        OnboardingStep.MICROPHONE -> when {
            state.microphoneGranted -> "Microphone access is on" to "Munia can record when you dictate or translate."
            state.microphoneDenied -> "Turn on the microphone" to "Munia needs microphone permission to record your voice."
            else -> "Allow microphone access" to "Munia needs to hear you when you dictate or translate."
        }
        OnboardingStep.CLOUD -> "Set up voice input" to "Choose where Munia processes your voice."
        OnboardingStep.HOST -> "Choose where Munia runs" to "Use Koelony Cloud or a computer running Munia Relay."
        OnboardingStep.DIRECT -> "Pair directly" to "Use a QR code to connect without signing in."
        OnboardingStep.INPUT -> "How do you want to talk to Munia?" to if (state.bubbleAvailable)
            "Choose one or both. You can change this in Settings." else "Turn on Munia Keyboard to use voice in text fields."
        OnboardingStep.ACCESS -> ui.getString(R.string.floating_settings_access_title) to
            ui.getString(R.string.floating_access_onboarding_detail)
        OnboardingStep.TALK -> "Talk with the bubble" to "Use the bubble to dictate or translate in a text field."
        OnboardingStep.GESTURES -> "Swipe for more actions" to "Start with the bubble at the edge of the screen."
        OnboardingStep.MOVE -> "Move the bubble" to "Keep it where it’s easy to reach."
        OnboardingStep.TROUBLE -> "When something goes wrong" to "Keep your text or try again."
        OnboardingStep.BUBBLE_SETTINGS -> "Make the bubble yours" to "Choose what tapping does, and where the bubble sits."
        OnboardingStep.KEYBOARD, OnboardingStep.KEYBOARD_GUIDE -> "Keyboard guide" to
            KeyboardGuideFlow(state.keyboardEnabled).step.help
        OnboardingStep.DONE -> "You’re ready" to "You can change these anytime in Settings."
    }

    private fun primaryLabel() = when (step) {
        OnboardingStep.MICROPHONE -> when {
            state.microphoneGranted -> "Continue"
            state.microphoneDenied -> "Open app settings"
            else -> "Allow microphone"
        }
        OnboardingStep.CLOUD -> when {
            state.alreadyConnected -> "Continue"
            state.signingIn -> "Waiting for Google…"
            else -> "Sign in with Google"
        }
        OnboardingStep.HOST -> "Continue"
        OnboardingStep.DIRECT -> if (state.directlyPaired) "Continue" else "Scan QR code"
        OnboardingStep.ACCESS -> ui.getString(R.string.floating_settings_open_accessibility)
        OnboardingStep.TALK, OnboardingStep.GESTURES, OnboardingStep.MOVE, OnboardingStep.TROUBLE -> "Next"
        OnboardingStep.KEYBOARD -> if (state.keyboardEnabled) "Start guide" else "Enable Munia"
        OnboardingStep.KEYBOARD_GUIDE -> "Next"
        OnboardingStep.DONE -> "Try voice input"
        else -> "Continue"
    }

    private fun secondaryLabel() = when (step) {
        OnboardingStep.CLOUD -> if (state.cloudHost != null || !state.directlyPaired) "Pair directly instead" else null
        OnboardingStep.HOST -> "Pair directly instead"
        OnboardingStep.DIRECT -> if (state.directlyPaired) null else "Skip for now"
        OnboardingStep.ACCESS -> ui.getString(R.string.floating_access_not_now)
        OnboardingStep.TALK, OnboardingStep.GESTURES, OnboardingStep.MOVE, OnboardingStep.TROUBLE,
        OnboardingStep.KEYBOARD, OnboardingStep.KEYBOARD_GUIDE -> "Skip guide"
        else -> null
    }

    private fun content(parent: LinearLayout) = with(parent) {
        when (step) {
            OnboardingStep.MICROPHONE -> if (!state.microphoneGranted) {
                addView(ui.brandCard(if (state.microphoneDenied) "In Android settings" else "When Android asks").apply {
                    addView(ui.label(if (state.microphoneDenied)
                        "Open Permissions, choose Microphone, then allow access while using the app."
                    else "Choose “While using the app”.", 15f, colors.soft))
                })
            }
            OnboardingStep.CLOUD -> if (state.alreadyConnected) {
                addView(ui.brandCard(if (state.cloudHost != null) "Koelony Cloud" else "Paired directly").apply {
                    state.cloudHost?.takeUnless { state.cloudHosted }?.let { addView(ui.label(it, 15f, colors.soft)) }
                })
            } else addView(ui.brandCard().apply {
                addView(ui.displayLabel("Koelony Cloud", 24f).apply { isAccessibilityHeading = true })
                gap(6)
                addView(ui.label("Recommended", 13f, colors.soft, strong = true))
                gap(8)
                addView(ui.label("Sign in, then choose Koelony Cloud or your computer.", 15f, colors.soft))
                state.connectionMessage?.let { gap(10); addView(ui.label(it, 14f, colors.redText)) }
            })
            OnboardingStep.HOST -> addView(ui.brandCard().also { card ->
                hostPicker(card) { ready ->
                    hostReady = ready
                    setPrimaryEnabled(ready)
                }
            })
            OnboardingStep.DIRECT -> {
                if (state.directlyPaired) addView(ui.brandCard("Paired directly"))
                else addView(ui.brandCard("On the other device").apply {
                    addView(ui.label("Open Relay in Munia and show the pairing QR code.", 15f, colors.soft))
                    val fields = ui.column().apply { visibility = View.GONE }
                    addView(ui.button("Pair manually", Emphasis.SEGMENT) {
                        fields.visibility = if (fields.visibility == View.GONE) View.VISIBLE else View.GONE
                    }.startAligned(), LinearLayout.LayoutParams(-2, -2))
                    addView(fields)
                    manualPairing(fields)
                    addView(pairingError)
                })
                gap(12)
                if (state.tailscale) addView(ui.row().apply {
                    minimumHeight = ui.dp(48)
                    addView(View(ui).apply { background = ui.rounded(colors.success, 4); inaccessibleDecoration() },
                        LinearLayout.LayoutParams(ui.dp(8), ui.dp(8)).apply { marginEnd = ui.dp(8) })
                    addView(ui.label("Connected with Tailscale", 14f, colors.success))
                }) else addView(ui.row().apply {
                    addView(ui.label("Tailscale isn’t on.", 14f, colors.soft))
                    addView(link("How to use Tailscale with Munia", OnboardingAction.TAILSCALE).startAligned(),
                        LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(8) })
                })
            }
            OnboardingStep.INPUT -> addView(ui.brandCard().apply {
                if (state.bubbleAvailable) {
                    inputRow(this, "Floating bubble", "Suggested for talking in any app.", bubble) {
                        bubble = it
                        selectInput(true, it)
                        updateInputs()
                    }
                    gap(12)
                    deviceRowDivider()
                    gap(12)
                }
                inputRow(this, "Munia Keyboard", "Talk from a text field.", keyboard) {
                    keyboard = it
                    selectInput(false, it)
                    updateInputs()
                }
            })
            OnboardingStep.ACCESS -> addView(ui.brandCard().apply {
                accessibilityDisclosureParagraphs.forEachIndexed { i, paragraph ->
                    if (i > 0) gap(8)
                    val local = paragraph == R.string.floating_access_stays_local
                    addView(if (local) ui.label(ui.getString(paragraph), 15f, strong = true)
                        else ui.label(ui.getString(paragraph), 15f, colors.soft))
                }
                listOf(
                    ui.getString(R.string.floating_settings_open_accessibility),
                    ui.getString(R.string.floating_access_step_select, ui.getString(R.string.floating_service_label)),
                    ui.getString(R.string.floating_access_step_turn_on),
                ).forEachIndexed { i, text ->
                    gap(12)
                    addView(ui.label("${i + 1}. $text", 15f, strong = true))
                }
                gap(8)
                addView(link(ui.getString(R.string.floating_access_restricted), OnboardingAction.ACCESS_HELP).startAligned(),
                    LinearLayout.LayoutParams(-1, -2))
            })
            OnboardingStep.TALK, OnboardingStep.GESTURES, OnboardingStep.MOVE, OnboardingStep.TROUBLE -> guide(this)
            OnboardingStep.BUBBLE_SETTINGS -> addView(ui.brandCard().apply { bubbleSettings(this) })
            OnboardingStep.KEYBOARD, OnboardingStep.KEYBOARD_GUIDE -> {
                val guide = KeyboardGuideFlow(state.keyboardEnabled).step
                addView(ui.brandCard(guide.title).apply {
                    addView(KeyboardGuideArt(ui).apply { this.step = guide }, LinearLayout.LayoutParams(-1, ui.dp(140)))
                })
            }
            OnboardingStep.DONE -> addView(ui.brandCard().apply {
                summaryRow(this, "Microphone", state.microphoneGranted)
                deviceRowDivider()
                val connection = when {
                    state.cloudHosted -> "Koelony Cloud"
                    state.cloudHost != null -> "Koelony Cloud: ${state.cloudHost}"
                    state.directlyPaired -> "Paired directly"
                    else -> "Not connected yet"
                }
                summaryRow(this, connection, state.cloudHost != null || state.directlyPaired,
                    connect = state.cloudHost == null && !state.directlyPaired)
                if (state.bubbleAvailable) {
                    deviceRowDivider()
                    summaryRow(this, "Floating bubble", state.bubbleGranted)
                }
                deviceRowDivider()
                summaryRow(this, "Munia Keyboard", state.keyboardEnabled)
            })
        }
    }

    private fun summaryRow(parent: LinearLayout, title: String, configured: Boolean, connect: Boolean = false) {
        parent.addView(ui.row().apply {
            minimumHeight = ui.dp(48)
            addView(ui.label(if (configured) "✓" else "–", 16f, if (configured) colors.success else colors.soft).apply {
                inaccessibleDecoration()
            }, LinearLayout.LayoutParams(ui.dp(28), -2))
            weighted(ui.label(title, 15f).apply { stateDescription = if (configured) "Set up" else "Not set up" })
            if (connect) addView(link("Connect", OnboardingAction.CONNECT), LinearLayout.LayoutParams(-2, -2))
        })
    }

    private fun setPrimaryEnabled(enabled: Boolean) {
        if (enabled) {
            primary.background = primaryBackground
            primary.setTextColor(colors.white)
            primary.isEnabled = true
        } else primary.neutralDisabledStyle()
    }

    private fun updateInputs() {
        val canContinue = bubble || keyboard
        setPrimaryEnabled(canContinue)
        inputHint.visibility = if (canContinue) View.GONE else View.VISIBLE
        skipInputs.visibility = if (canContinue) View.GONE else View.VISIBLE
    }

    private fun inputRow(parent: LinearLayout, title: String, detail: String, selected: Boolean, onChange: (Boolean) -> Unit) {
        parent.addView(ui.row().apply {
            setBaselineAligned(false)
            weighted(ui.column().apply {
                addView(ui.label(title, 17f, strong = true))
                gap(4)
                addView(ui.label(detail, 14f, colors.soft))
            })
            addView(ui.brandSwitch(title).apply {
                isChecked = selected
                setOnCheckedChangeListener { _, enabled -> onChange(enabled) }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(12) })
        })
    }

    private fun illustration(parent: LinearLayout) {
        parent.addView(FrameLayout(ui).apply {
            minimumHeight = ui.dp(92)
            addView(ImageView(ui).apply {
                setImageResource(R.drawable.card_sprig)
                alpha = .42f
                inaccessibleDecoration()
            }, FrameLayout.LayoutParams(ui.dp(124), ui.dp(88), Gravity.CENTER))
            addView(ImageView(ui).apply {
                setImageResource(R.drawable.desktop_munia)
                alpha = .7f
                inaccessibleDecoration()
            }, FrameLayout.LayoutParams(ui.dp(54), ui.dp(48), Gravity.CENTER).apply { bottomMargin = ui.dp(16) })
        }, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private data class GuideRow(val glyph: String, val title: String, val detail: String)

    private fun guide(parent: LinearLayout) {
        val rows = when (step) {
            OnboardingStep.TALK -> listOf(
                GuideRow("●", "Tap to dictate", "Start speaking when the bubble turns red."),
                GuideRow("●", ui.getString(R.string.hold_to_talk_title), ui.getString(R.string.hold_to_talk_guide_talk_detail)),
                GuideRow("●", "Set tap to Translate", "Choose what a tap does in Bubble settings."),
            )
            OnboardingStep.GESTURES -> listOf(
                GuideRow("↓", "Swipe down to dictate", "Start dictating from the idle bubble."),
                GuideRow("↑", "Swipe up to translate", "Use your selected translation language."),
                GuideRow("←", "Swipe inward for settings", "Swipe away from the edge where the bubble sits."),
            )
            OnboardingStep.MOVE -> listOf(
                GuideRow("↕", ui.getString(R.string.hold_to_talk_guide_move), ui.getString(R.string.hold_to_talk_guide_move_detail)),
                GuideRow("↔", "Drag to the other edge", "Or choose a side in Bubble settings."),
                GuideRow("↕", "Move with accessibility actions", "With a screen reader, move left, right, up or down."),
            )
            else -> listOf(
                GuideRow("↕", "Swipe up or down to cancel", "Works while recording or processing."),
                GuideRow("●", "Use raw text", "Tap it while Munia is polishing."),
                GuideRow("!", "Copy, Retry or Dismiss", "Copy text that didn’t insert. Retry checks the connection. Dismiss leaves a red dot. Tap it to reopen."),
            )
        }
        parent.addView(ui.brandCard().apply {
            addView(BubbleGuideArt(ui, step), LinearLayout.LayoutParams(-1, ui.dp(180)))
            rows.forEachIndexed { index, item ->
                if (index != 0) deviceRowDivider()
                addView(ui.row().apply {
                    setPadding(0, ui.dp(8), 0, ui.dp(8))
                    addView(ui.label(item.glyph, 17f, colors.slate, strong = true).apply { inaccessibleDecoration() },
                        LinearLayout.LayoutParams(ui.dp(31), -2))
                    weighted(ui.column().apply {
                        addView(ui.label(item.title, 15f, strong = true))
                        gap(3)
                        addView(ui.label(item.detail, 13f, colors.soft))
                    })
                })
            }
        })
        parent.gap(16)
        parent.addView(ui.row().apply {
            gravity = Gravity.CENTER
            val active = step.ordinal - OnboardingStep.TALK.ordinal
            contentDescription = "Bubble guide, page ${active + 1} of 4"
            repeat(4) { index ->
                addView(View(ui).apply {
                    background = ui.rounded(if (index == active) colors.slate else colors.line, 4)
                    inaccessibleDecoration()
                }, LinearLayout.LayoutParams(ui.dp(8), ui.dp(8)).apply { marginStart = ui.dp(5); marginEnd = ui.dp(5) })
            }
        })
    }

    private fun bubbleSettings(parent: LinearLayout) {
        var size = state.bubbleSize
        var side = state.bubbleSide
        var mode = state.tapMode
        val art = FloatingBubbleArtwork(ui, screenCoordinates = false) { false }
        val edge = View(ui).apply {
            setBackgroundColor(colors.line)
            inaccessibleDecoration()
        }
        fun edgeLayout() = FrameLayout.LayoutParams(ui.dp(1), -1,
            if (side == BubbleEdge.LEFT) Gravity.START else Gravity.END)

        fun paintBubble() {
            val inset = ui.dp(size / 2) + ui.dp(9)
            val x = if (side == BubbleEdge.LEFT) inset else art.width - inset
            art.showAt(x.toFloat(), art.height / 2f, size, side, tucked = false, immediate = true)
            art.stage(BubblePose.IDLE, VoiceMode.DICTATE)
        }

        fun update() {
            paintBubble()
            bubbleStyle(side, size, mode)
        }
        parent.addView(FrameLayout(ui).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR // Bubble sides are physical screen edges.
            setBackgroundColor(colors.paper)
            addView(edge, edgeLayout())
            addView(art, FrameLayout.LayoutParams(-1, -1))
            art.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                paintBubble()
            }
        }, LinearLayout.LayoutParams(-1, ui.dp(90)))
        parent.gap(18)
        options(parent, "Tap the bubble to", "Dictate", "Translate", mode == VoiceMode.DICTATE) {
            mode = if (it) VoiceMode.DICTATE else VoiceMode.TRANSLATE
            update()
        }
        parent.gap(16)
        options(parent, "Side", "Left", "Right", side == BubbleEdge.LEFT) {
            side = if (it) BubbleEdge.LEFT else BubbleEdge.RIGHT
            edge.layoutParams = edgeLayout()
            update()
        }
        parent.gap(16)
        parent.addView(ui.label("Size", 14f, strong = true))
        parent.addView(ui.row().apply {
            addView(ui.label("Small", 12f, colors.soft))
            addView(SeekBar(ui).apply {
                min = BUBBLE_SIZE_MIN_DP
                max = BUBBLE_SIZE_MAX_DP
                progress = size
                progressTintList = ColorStateList.valueOf(colors.slate)
                thumbTintList = ColorStateList.valueOf(colors.slate)
                contentDescription = "Bubble size"
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                        if (fromUser) { size = progress; update() }
                    }
                    override fun onStartTrackingTouch(view: SeekBar) = Unit
                    override fun onStopTrackingTouch(view: SeekBar) = Unit
                })
            }, LinearLayout.LayoutParams(0, ui.dp(48), 1f))
            addView(ui.label("Large", 12f, colors.soft))
        })
    }

    private fun options(parent: LinearLayout, title: String, first: String, second: String, selectFirst: Boolean,
        change: (Boolean) -> Unit) {
        parent.addView(ui.label(title, 14f, strong = true))
        parent.gap(8)
        parent.addView(RadioGroup(ui).apply {
            orientation = LinearLayout.HORIZONTAL
            listOf(first, second).forEachIndexed { index, value ->
                addView(RadioButton(ui).apply {
                    id = View.generateViewId()
                    text = value
                    styleBubbleOption()
                    isChecked = (index == 0) == selectFirst
                    setOnClickListener { change(index == 0) }
                }, RadioGroup.LayoutParams(0, -2, 1f).apply { if (index == 0) marginEnd = ui.dp(8) })
            }
        })
    }

    private fun link(title: String, action: OnboardingAction) = ui.button(title, Emphasis.SEGMENT) { act(action) }
    private fun View.startAligned() = apply {
        if (this is android.widget.Button) gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPaddingRelative(0, paddingTop, paddingEnd, paddingBottom)
    }

    private companion object {
        val illustrated = setOf(OnboardingStep.MICROPHONE, OnboardingStep.CLOUD, OnboardingStep.INPUT, OnboardingStep.DONE)
    }
}

internal fun Context.onboardingHeader() = FrameLayout(this).apply {
    addView(MuniaScene(context, initiallyLanded = true), FrameLayout.LayoutParams(dp(124), dp(60), Gravity.TOP or Gravity.END))
    addView(row().apply {
        setPadding(dp(22), 0, dp(106), 0)
        addView(ImageView(context).apply { setImageResource(R.mipmap.munia); inaccessibleDecoration() },
            LinearLayout.LayoutParams(dp(34), dp(34)))
        addView(displayLabel("Munia", 23f), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(9) })
    }, FrameLayout.LayoutParams(-1, dp(60)))
}

internal fun RadioButton.styleBubbleOption() {
    val ui = context
    val checked = intArrayOf(android.R.attr.state_checked)
    buttonDrawable = null
    minHeight = ui.dp(MIN_TOUCH_DP)
    gravity = Gravity.CENTER
    setTextColor(ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(ui.brand.paper, ui.brand.ink)))
    background = StateListDrawable().apply {
        addState(checked, ui.rounded(ui.brand.ink, 9))
        addState(intArrayOf(), ui.rounded(ui.brand.surface, 9, ui.brand.cardEdge))
    }
}

internal fun Context.homeSetupReminder(microphone: Boolean, allowMicrophone: () -> Unit, connect: () -> Unit) =
    brandCard(if (microphone) "Connect when you’re ready" else "Allow microphone access").apply {
        addView(label(if (microphone) "Choose where Munia processes your voice." else
            "Munia needs to hear you when you dictate or translate.", 15f, brand.soft))
        gap(12)
        addView(button(if (microphone) "Choose where Munia runs" else "Allow microphone", Emphasis.SECONDARY,
            if (microphone) connect else allowMicrophone))
    }
