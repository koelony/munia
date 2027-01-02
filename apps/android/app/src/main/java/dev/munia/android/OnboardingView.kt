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
    val microphoneDenied: Boolean = false,
    val microphoneGranted: Boolean = true,
    val bubbleGranted: Boolean = false,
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
    /** Set when Home opened the guide, outside onboarding. SECONDARY goes back to Home. */
    val homeGuide: HomeGuide? = null,
) {
    val fromHome get() = homeGuide != null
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
    private val hostPicker: (LinearLayout, (Boolean) -> Unit) -> Unit = { _, _ -> },
    private val connectionStep: OnboardingConnectionStep? = null,
    private val manualPairing: (LinearLayout) -> Unit = {},
    private val bubbleStyle: (BubbleEdge, Int, VoiceMode) -> Unit = { _, _, _ -> },
) {
    private val step = state.step
    private val colors = ui.brand
    private var hostReady = state.hostReady
    private val primary = ui.button(primaryLabel(), Emphasis.PRIMARY) { act(OnboardingAction.PRIMARY) }
    private val primaryBackground = primary.background
    internal val scroll = ScrollView(ui)
    internal val pairingError = ui.label("", 14f, colors.redText).apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    fun build() = ui.column().apply {
        setBackgroundColor(colors.paper)
        addView(if (state.fromHome) ui.row().apply {
            setPadding(ui.dp(14), 0, ui.dp(14), 0)
            addView(ui.brandBack(ui.getString(R.string.tab_home)) { act(OnboardingAction.SECONDARY) },
                LinearLayout.LayoutParams(-2, ui.dp(MIN_TOUCH_DP)))
        } else ui.onboardingHeader(), LinearLayout.LayoutParams(-1, ui.dp(60)))
        addView(scroll.apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(ui.column().apply {
                setPadding(ui.dp(22), ui.dp(18), ui.dp(22), ui.dp(18))
                if (!state.fromHome) addView(ui.label(connectionStep?.stepLabel ?: ui.getString(R.string.onboarding_step, step.number), 13f, colors.soft))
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
            secondaryLabel()?.let { addView(link(it, OnboardingAction.SECONDARY)) }
            if (step == OnboardingStep.HOST) setPrimaryEnabled(hostReady)
            else if (state.signingIn) setPrimaryEnabled(false)
            addView(primary, LinearLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun heading(): Pair<String, String> = when (step) {
        OnboardingStep.MICROPHONE -> when {
            state.microphoneGranted -> ui.getString(R.string.onboarding_mic_on) to ui.getString(R.string.onboarding_mic_ready)
            state.microphoneDenied -> ui.getString(R.string.onboarding_mic_enable) to ui.getString(R.string.onboarding_mic_permission)
            else -> ui.getString(R.string.onboarding_mic_allow) to ui.getString(R.string.onboarding_mic_help)
        }
        OnboardingStep.CLOUD -> ui.getString(R.string.onboarding_voice) to ui.getString(R.string.onboarding_voice_help)
        OnboardingStep.HOST -> ui.getString(R.string.voice_choose_host) to ui.getString(R.string.onboarding_host_help)
        OnboardingStep.DIRECT -> ui.getString(R.string.pair_direct) to ui.getString(R.string.onboarding_direct_help)
        OnboardingStep.ACCESS -> ui.getString(R.string.floating_settings_access_title) to
            ui.getString(R.string.floating_access_onboarding_detail)
        OnboardingStep.TALK -> ui.getString(R.string.onboarding_talk) to ui.getString(R.string.onboarding_talk_help)
        OnboardingStep.HOLD -> ui.getString(R.string.hold_to_talk_title) to
            ui.getString(R.string.hold_to_talk_guide_talk_detail)
        OnboardingStep.GESTURES -> ui.getString(R.string.onboarding_gestures) to ui.getString(R.string.onboarding_gestures_help)
        OnboardingStep.MOVE -> ui.getString(R.string.onboarding_move) to ui.getString(R.string.onboarding_move_help)
        OnboardingStep.TROUBLE -> ui.getString(R.string.onboarding_trouble) to ui.getString(R.string.onboarding_trouble_help)
        OnboardingStep.BUBBLE_SETTINGS -> ui.getString(R.string.onboarding_customize) to ui.getString(R.string.onboarding_customize_help)
        OnboardingStep.DONE -> ui.getString(R.string.onboarding_ready) to ui.getString(R.string.onboarding_ready_help)
    }

    private fun primaryLabel() = when (step) {
        OnboardingStep.MICROPHONE -> when {
            state.microphoneGranted -> ui.getString(R.string.onboarding_continue)
            state.microphoneDenied -> ui.getString(R.string.onboarding_app_settings)
            else -> ui.getString(R.string.floating_settings_allow_mic)
        }
        OnboardingStep.CLOUD -> when {
            state.alreadyConnected -> ui.getString(R.string.onboarding_continue)
            state.signingIn -> ui.getString(R.string.onboarding_waiting)
            else -> ui.getString(R.string.onboarding_google)
        }
        OnboardingStep.HOST -> ui.getString(R.string.onboarding_continue)
        OnboardingStep.DIRECT -> if (state.directlyPaired) ui.getString(R.string.onboarding_continue) else ui.getString(R.string.scan_qr)
        OnboardingStep.ACCESS -> ui.getString(R.string.floating_settings_open_accessibility)
        in bubbleGuideSteps -> ui.getString(when {
            state.homeGuide?.isLast != true -> R.string.onboarding_next
            state.bubbleGranted -> R.string.hold_guide_done
            else -> R.string.home_open_bubble
        })
        OnboardingStep.DONE -> ui.getString(R.string.try_voice)
        else -> ui.getString(R.string.onboarding_continue)
    }

    private fun secondaryLabel() = when (step) {
        OnboardingStep.CLOUD -> if (state.cloudHost != null || !state.directlyPaired) ui.getString(R.string.onboarding_instead) else null
        OnboardingStep.HOST -> ui.getString(R.string.onboarding_instead)
        OnboardingStep.DIRECT -> if (state.directlyPaired) null else ui.getString(R.string.onboarding_skip)
        OnboardingStep.ACCESS -> ui.getString(R.string.floating_access_not_now)
        in bubbleGuideSteps -> if (state.fromHome) null else ui.getString(R.string.onboarding_skip_guide)
        else -> null
    }

    private fun content(parent: LinearLayout) = with(parent) {
        when (step) {
            OnboardingStep.MICROPHONE -> if (!state.microphoneGranted) {
                addView(ui.brandCard(if (state.microphoneDenied) ui.getString(R.string.onboarding_in_settings) else ui.getString(R.string.onboarding_when_asked)).apply {
                    addView(ui.label(if (state.microphoneDenied)
                        ui.getString(R.string.onboarding_permissions)
                    else ui.getString(R.string.onboarding_while_using), 15f, colors.soft))
                })
            }
            OnboardingStep.CLOUD -> if (state.alreadyConnected) {
                addView(ui.brandCard(if (state.cloudHost != null) ui.getString(R.string.cloud_name) else ui.getString(R.string.paired_direct)).apply {
                    state.cloudHost?.takeUnless { state.cloudHosted }?.let { addView(ui.label(it, 15f, colors.soft)) }
                })
            } else addView(ui.brandCard().apply {
                addView(ui.displayLabel(ui.getString(R.string.cloud_name), 24f).apply { isAccessibilityHeading = true })
                gap(6)
                addView(ui.label(ui.getString(R.string.onboarding_recommended), 13f, colors.soft, strong = true))
                gap(8)
                addView(ui.label(ui.getString(R.string.onboarding_login), 15f, colors.soft))
                state.connectionMessage?.let { gap(10); addView(ui.label(it, 14f, colors.redText)) }
            })
            OnboardingStep.HOST -> addView(ui.brandCard().also { card ->
                hostPicker(card) { ready ->
                    hostReady = ready
                    setPrimaryEnabled(ready)
                }
            })
            OnboardingStep.DIRECT -> {
                if (state.directlyPaired) addView(ui.brandCard(ui.getString(R.string.paired_direct)))
                else addView(ui.brandCard(ui.getString(R.string.onboarding_other)).apply {
                    addView(ui.label(ui.getString(R.string.onboarding_qr), 15f, colors.soft))
                    val fields = ui.column().apply { visibility = View.GONE }
                    addView(ui.button(ui.getString(R.string.onboarding_manual), Emphasis.SEGMENT) {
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
                    addView(ui.label(ui.getString(R.string.onboarding_tailscale_on), 14f, colors.success))
                }) else addView(ui.row().apply {
                    addView(ui.label(ui.getString(R.string.onboarding_tailscale_off), 14f, colors.soft))
                    addView(link(ui.getString(R.string.onboarding_tailscale_help), OnboardingAction.TAILSCALE).startAligned(),
                        LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(8) })
                })
            }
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
            OnboardingStep.BUBBLE_SETTINGS -> addView(ui.brandCard().apply { bubbleSettings(this) })
            OnboardingStep.DONE -> addView(ui.brandCard().apply {
                summaryRow(this, ui.getString(R.string.onboarding_mic), state.microphoneGranted)
                deviceRowDivider()
                val connection = when {
                    state.cloudHosted -> ui.getString(R.string.cloud_name)
                    state.cloudHost != null -> ui.getString(R.string.onboarding_cloud_host, state.cloudHost)
                    state.directlyPaired -> ui.getString(R.string.paired_direct)
                    else -> ui.getString(R.string.onboarding_disconnected)
                }
                summaryRow(this, connection, state.cloudHost != null || state.directlyPaired,
                    connect = state.cloudHost == null && !state.directlyPaired)
                if (BuildConfig.CLOUD_INTEGRATION) {
                    deviceRowDivider()
                    summaryRow(this, ui.getString(R.string.floating_settings_title), state.bubbleGranted)
                }
            })
            else -> guide(this)
        }
    }

    private fun summaryRow(parent: LinearLayout, title: String, configured: Boolean, connect: Boolean = false) {
        parent.addView(ui.row().apply {
            minimumHeight = ui.dp(48)
            addView(ui.label(if (configured) "✓" else "–", 16f, if (configured) colors.success else colors.soft).apply {
                inaccessibleDecoration()
            }, LinearLayout.LayoutParams(ui.dp(28), -2))
            weighted(ui.label(title, 15f).apply { stateDescription = if (configured) ui.getString(R.string.onboarding_configured) else ui.getString(R.string.onboarding_unconfigured) })
            if (connect) addView(link(ui.getString(R.string.home_setup_connect), OnboardingAction.CONNECT), LinearLayout.LayoutParams(-2, -2))
        })
    }

    private fun setPrimaryEnabled(enabled: Boolean) {
        if (enabled) {
            primary.background = primaryBackground
            primary.setTextColor(colors.white)
            primary.isEnabled = true
        } else primary.neutralDisabledStyle()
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
                GuideRow("●", ui.getString(R.string.onboarding_tap), ui.getString(R.string.onboarding_red)),
                GuideRow("●", ui.getString(R.string.onboarding_tap_translate), ui.getString(R.string.onboarding_tap_help)),
            )
            OnboardingStep.HOLD -> listOf(
                GuideRow("●", ui.getString(R.string.hold_to_talk_guide_live), ui.getString(R.string.hold_to_talk_guide_live_detail)),
                GuideRow("●", ui.getString(R.string.hold_to_talk_guide_finish), ui.getString(R.string.hold_to_talk_hint)),
                GuideRow("●", ui.getString(R.string.hold_to_talk_guide_polish), ui.getString(
                    R.string.hold_to_talk_guide_polish_detail,
                    ui.getString(R.string.tab_settings),
                    ui.getString(R.string.floating_settings_title),
                    ui.getString(R.string.hold_to_talk_polish_title),
                )),
            )
            OnboardingStep.GESTURES -> listOf(
                GuideRow("↓", ui.getString(R.string.onboarding_down), ui.getString(R.string.onboarding_down_help)),
                GuideRow("↑", ui.getString(R.string.onboarding_up), ui.getString(R.string.onboarding_up_help)),
                GuideRow("←", ui.getString(R.string.onboarding_inward), ui.getString(R.string.onboarding_inward_help)),
            )
            OnboardingStep.MOVE -> listOf(
                GuideRow("↕", ui.getString(R.string.hold_to_talk_guide_move), ui.getString(R.string.hold_to_talk_guide_move_detail)),
                GuideRow("↔", ui.getString(R.string.onboarding_drag), ui.getString(R.string.onboarding_drag_help)),
                GuideRow("↕", ui.getString(R.string.onboarding_accessible_move), ui.getString(R.string.onboarding_accessible_move_help)),
            )
            else -> listOf(
                GuideRow("↕", ui.getString(R.string.onboarding_cancel), ui.getString(R.string.onboarding_cancel_help)),
                GuideRow("●", ui.getString(R.string.relay_use_raw_text), ui.getString(R.string.onboarding_raw_help)),
                GuideRow("!", ui.getString(R.string.onboarding_actions), ui.getString(R.string.onboarding_actions_help)),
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
        val pages = state.homeGuide?.steps ?: bubbleGuideSteps
        if (pages.size == 1) return
        parent.gap(16)
        parent.addView(ui.row().apply {
            gravity = Gravity.CENTER
            val active = pages.indexOf(step)
            contentDescription = ui.getString(R.string.bubble_guide_page, active + 1, pages.size)
            repeat(pages.size) { index ->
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
        options(parent, ui.getString(R.string.floating_settings_tap_action), ui.getString(R.string.floating_bubble_dictate), ui.getString(R.string.floating_bubble_translate), mode == VoiceMode.DICTATE) {
            mode = if (it) VoiceMode.DICTATE else VoiceMode.TRANSLATE
            update()
        }
        parent.gap(16)
        options(parent, ui.getString(R.string.floating_settings_side), ui.getString(R.string.floating_settings_left), ui.getString(R.string.floating_settings_right), side == BubbleEdge.LEFT) {
            side = if (it) BubbleEdge.LEFT else BubbleEdge.RIGHT
            edge.layoutParams = edgeLayout()
            update()
        }
        parent.gap(16)
        parent.addView(ui.label(ui.getString(R.string.floating_settings_size), 14f, strong = true))
        parent.addView(ui.row().apply {
            addView(ui.label(ui.getString(R.string.floating_settings_small), 12f, colors.soft))
            addView(SeekBar(ui).apply {
                min = BUBBLE_SIZE_MIN_DP
                max = BUBBLE_SIZE_MAX_DP
                progress = size
                progressTintList = ColorStateList.valueOf(colors.slate)
                thumbTintList = ColorStateList.valueOf(colors.slate)
                contentDescription = ui.getString(R.string.onboarding_size)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                        if (fromUser) { size = progress; update() }
                    }
                    override fun onStartTrackingTouch(view: SeekBar) = Unit
                    override fun onStopTrackingTouch(view: SeekBar) = Unit
                })
            }, LinearLayout.LayoutParams(0, ui.dp(48), 1f))
            addView(ui.label(ui.getString(R.string.floating_settings_large), 12f, colors.soft))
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
        val illustrated = setOf(OnboardingStep.MICROPHONE, OnboardingStep.CLOUD, OnboardingStep.DONE)
    }
}

internal fun Context.onboardingHeader() = FrameLayout(this).apply {
    addView(MuniaScene(context, initiallyLanded = true), FrameLayout.LayoutParams(dp(124), dp(60), Gravity.TOP or Gravity.END))
    addView(row().apply {
        setPadding(dp(22), 0, dp(106), 0)
        addView(ImageView(context).apply { setImageResource(R.mipmap.munia); inaccessibleDecoration() },
            LinearLayout.LayoutParams(dp(34), dp(34)))
        addView(displayLabel(getString(R.string.app_name), 23f), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(9) })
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
    brandCard(if (microphone) getString(R.string.onboarding_connect_ready) else getString(R.string.onboarding_mic_allow)).apply {
        addView(label(if (microphone) getString(R.string.onboarding_voice_help) else
            getString(R.string.onboarding_mic_help), 15f, brand.soft))
        gap(12)
        addView(button(if (microphone) getString(R.string.voice_choose_host) else getString(R.string.floating_settings_allow_mic), Emphasis.SECONDARY,
            if (microphone) connect else allowMicrophone))
    }
