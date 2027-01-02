package dev.munia.android

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.roundToInt

/**
 * Lifecycle state of the floating voice bubble overlay.
 */
internal enum class FloatingBubbleState {
    HIDDEN,
    IDLE,
    RECORDING,
    PROCESSING,
    RESULT_PENDING,
    RESULT_NOTICE,
    ERROR,
}

/**
 * Horizontal screen edge to which the floating bubble docks after a drag.
 */
internal enum class BubbleEdge {
    LEFT,
    RIGHT;

    val outward: Int get() = if (this == RIGHT) 1 else -1
}

/**
 * Screen dimensions, overlay dimensions, and safe vertical/horizontal margins in pixels.
 */
internal data class BubbleBounds(
    val screenWidth: Int,
    val screenHeight: Int,
    val bubbleWidth: Int,
    val bubbleHeight: Int,
    val horizontalMargin: Int = 0,
    val safeTop: Int = 0,
    val safeBottom: Int = 0,
    val safeLeft: Int = 0,
    val safeRight: Int = 0,
    val visibleSize: Int = bubbleWidth,
) {
    private val touchOverhang: Int get() = (bubbleWidth - visibleSize) / 2
    val minX: Int get() = horizontalMargin + safeLeft - touchOverhang
    val maxX: Int get() = (screenWidth - bubbleWidth - horizontalMargin - safeRight + touchOverhang).coerceAtLeast(minX)
    val minY: Int get() = safeTop.coerceAtLeast(0)
    val usableBottom: Int get() = screenHeight - safeBottom
    val usableHeight: Int get() = (usableBottom - minY).coerceAtLeast(0)
    val maxY: Int get() = (usableBottom - bubbleHeight).coerceAtLeast(minY)
    val visualBottomOffset: Int get() = (bubbleHeight + visibleSize + 1) / 2
}

/**
 * Docked or clamped window coordinates (`Gravity.TOP or Gravity.START`) in pixels.
 */
internal data class BubblePosition(
    val x: Int,
    val y: Int,
    val edge: BubbleEdge,
)

internal const val BUBBLE_SIZE_MIN_DP = 38
internal const val BUBBLE_SIZE_MAX_DP = 64
internal const val BUBBLE_SIZE_DEFAULT_DP = 46
internal const val BUBBLE_IDLE_TUCK_MS = 3_500L
internal const val BUBBLE_COMPLETION_MS = 1_100L
internal const val BUBBLE_HOLD_MS = 300L
internal const val BUBBLE_FLICK_MS = 250L
/** Hold to talk: about one bubble away from where the hold started. A thumb at rest drifts far less. */
internal const val BUBBLE_TALK_CANCEL_DP = 48
/** Moving that far only cancels after this much recording. Sooner, the person is moving the bubble. */
internal const val BUBBLE_TALK_CANCEL_AFTER_MS = 1_000L
internal const val BUBBLE_DEFAULT_PORTRAIT_FRACTION = .55f
internal const val BUBBLE_DEFAULT_LANDSCAPE_FRACTION = .40f
internal const val BUBBLE_KEYBOARD_MARGIN_DP = 8
internal const val BUBBLE_KEYBOARD_RETURN_MS = 400L

internal enum class BubblePose { IDLE, RECORDING, WORKING, DONE, ERROR }
internal data class BubbleOffset(val x: Float, val y: Float)

internal fun bubbleSize(size: Int): Int = size.coerceIn(BUBBLE_SIZE_MIN_DP, BUBBLE_SIZE_MAX_DP)
internal fun bubbleTouchDp(size: Int): Int = maxOf(48, bubbleSize(size))

/** How far an idle bubble slides out, as a part of its size. It first gives up the room kept for the wing. */
internal const val BUBBLE_TUCK_FRACTION = .28f + BubbleWing.MARGIN

/**
 * The wing behind the bubble. Dragging it moves the bubble and tapping it opens the menu. Distances are measured
 * from the bubble's centre: outward is towards the docked edge, and y grows downward.
 */
internal object BubbleWing {
    /** Room between the bubble and the screen edge, as a part of the bubble's size. */
    const val MARGIN = .13f
    /** A tucked bubble hides its outer corner, so the wing turns up along the rim to stay on screen. */
    const val TUCK_TURN = 40f

    data class Area(val inner: Float, val outer: Float, val top: Float, val bottom: Float)

    /** The touch area in dp. It reaches the screen edge and is never smaller than 48 dp. */
    fun area(size: Float, tucked: Boolean): Area {
        val outer = size * (.5f + MARGIN - if (tucked) BUBBLE_TUCK_FRACTION else 0f)
        val bottom = -size * if (tucked) .19f else .08f
        val side = maxOf(48f, size)
        return Area(outer - side, outer, bottom - side, bottom)
    }

    /** The part of the bubble next to the wing also belongs to it, because a fingertip covers both. */
    fun owns(outward: Float, y: Float, size: Float, tucked: Boolean): Boolean =
        if (tucked) y <= -size * .27f else outward >= size * .115f && y <= -size * .115f
}

/** The actions shown around the bubble after a tap on its wing. Distances are in dp from the bubble's centre. */
internal object BubbleMenu {
    fun distance(size: Float) = 46f + size * .58f
    fun reach(size: Float) = distance(size) + 28f

    /** The action under a finger, or null for the bubble itself and the gaps, which close the menu. */
    fun action(inward: Float, y: Float, size: Float): BubbleAction? {
        val near = distance(size) - 28f
        return when {
            abs(y) > reach(size) || inward > reach(size) -> null
            y <= -near -> BubbleAction.TRANSLATE
            y >= near -> BubbleAction.DICTATE
            inward >= near -> BubbleAction.SETTINGS
            else -> null
        }
    }
}

internal fun bubbleHitX(dock: BubblePosition, tuck: Int): Int = dock.x + dock.edge.outward * tuck

internal sealed interface BubbleKeyboard {
    data class Bottom(val top: Int) : BubbleKeyboard
    data object Clear : BubbleKeyboard
    data object Unknown : BubbleKeyboard
}

/** A temporary limit on the drawn bubble's bottom, measured from the same origin as the saved dock. */
internal class BubbleKeyboardAvoidance {
    var bottomLimit: Int? = null
        private set
    private data class Return(val limit: Int?, val at: Long)
    private var pendingReturn: Return? = null

    fun observe(keyboard: BubbleKeyboard, baseBottom: Int, margin: Int, now: Long): Long? {
        val next = when (keyboard) {
            is BubbleKeyboard.Bottom -> (keyboard.top - margin).takeIf { it < baseBottom }
            BubbleKeyboard.Clear -> null
            BubbleKeyboard.Unknown -> {
                pause()
                return null
            }
        }
        val current = bottomLimit
        if (current == null || next == current || (next != null && next < current)) {
            bottomLimit = next
            pause()
            return null
        }

        val pending = pendingReturn?.takeIf { it.limit == next }
            ?: Return(next, now + BUBBLE_KEYBOARD_RETURN_MS).also { pendingReturn = it }
        if (now < pending.at) return pending.at - now
        bottomLimit = next
        pause()
        return null
    }

    fun pause() {
        pendingReturn = null
    }

    fun clear() {
        bottomLimit = null
        pause()
    }
}

internal fun bubbleResistedOffset(dx: Float, dy: Float, density: Float, edge: BubbleEdge, idle: Boolean): BubbleOffset {
    val limit = 46f * density
    fun resist(value: Float) = sign(value) * limit * (1f - exp(-abs(value) / limit))
    val vertical = abs(dy) >= maxOf(0f, -dx * edge.outward)
    return BubbleOffset(resist(dx) * if (vertical || !idle) .25f else 1f,
        resist(dy) * if (vertical) 1f else .25f)
}

internal enum class BubbleGestureOutcome { NONE, TAP, UP, DOWN, LEFT, RIGHT, DRAG }

internal enum class BubbleAction {
    DICTATE, TRANSLATE, SETTINGS, FINISH, CANCEL, USE_RAW, MOVE_LEFT, MOVE_RIGHT, MOVE_UP, MOVE_DOWN,
}

/**
 * Shared preference and accessibility-service constants for coordinating the floating bubble
 * service and the in-app Settings UI without coupling their source files.
 */
internal object FloatingBubbleContract {
    /** SharedPreferences file name (same file used by `VoicePreferences`). */
    const val PREFS_NAME = "voice_preferences"

    /** Boolean preference key controlling whether the bubble shows while the service is enabled. */
    const val KEY_ENABLED = "floating_bubble_enabled"

    /** Default value for [KEY_ENABLED] when unset. */
    const val DEFAULT_ENABLED = false
    const val KEY_SIZE = "floating_bubble_size"
    const val KEY_SIDE = "floating_bubble_side"
    const val KEY_PORTRAIT_BOTTOM = "floating_bubble_portrait_bottom_fraction"
    const val KEY_LANDSCAPE_BOTTOM = "floating_bubble_landscape_bottom_fraction"

    /** Fully qualified class name of the AccessibilityService registered in AndroidManifest.xml. */
    const val SERVICE_CLASS_NAME = "dev.munia.android.MuniaFloatingService"

    /**
     * Parses `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` (colon-separated flattened
     * `ComponentName` entries, supporting both full and `.ClassName` shorthand forms).
     */
    fun isServiceEnabledInSetting(
        enabledServicesSetting: String?,
        packageName: String,
        serviceClassName: String = SERVICE_CLASS_NAME,
    ): Boolean {
        if (enabledServicesSetting.isNullOrBlank() || packageName.isBlank()) return false
        return enabledServicesSetting.split(':').any { raw ->
            val entry = raw.trim()
            val slash = entry.indexOf('/')
            if (slash <= 0 || slash >= entry.lastIndex) return@any false
            val pkg = entry.substring(0, slash)
            val rawCls = entry.substring(slash + 1)
            val cls = if (rawCls.startsWith(".")) "$pkg$rawCls" else rawCls
            pkg == packageName && cls == serviceClassName
        }
    }
}

/**
 * Pure-Kotlin state machine driving [FloatingBubbleState] transitions and status text.
 */
internal class FloatingBubbleStateMachine(
    initial: FloatingBubbleState = FloatingBubbleState.HIDDEN,
) {
    var state: FloatingBubbleState = initial
        private set

    var statusMessage: String? = null
        private set

    private var brief = false
    /** The note only confirms what the person just did, so the next touch doesn't wait for it to go. */
    val confirming: Boolean get() = brief && state == FloatingBubbleState.RESULT_NOTICE

    val isVisible: Boolean get() = state != FloatingBubbleState.HIDDEN
    val isBusy: Boolean get() = state == FloatingBubbleState.RECORDING || state == FloatingBubbleState.PROCESSING
    val isExpanded: Boolean
        get() = state == FloatingBubbleState.RECORDING ||
            state == FloatingBubbleState.PROCESSING ||
            state == FloatingBubbleState.RESULT_PENDING ||
            state == FloatingBubbleState.RESULT_NOTICE ||
            state == FloatingBubbleState.ERROR

    fun action(gesture: BubbleGestureOutcome, tapMode: VoiceMode, edge: BubbleEdge): BubbleAction? =
        when (state) {
            FloatingBubbleState.IDLE -> when (gesture) {
                BubbleGestureOutcome.TAP -> if (tapMode == VoiceMode.DICTATE) BubbleAction.DICTATE else BubbleAction.TRANSLATE
                BubbleGestureOutcome.DOWN -> BubbleAction.DICTATE
                BubbleGestureOutcome.UP -> BubbleAction.TRANSLATE
                BubbleGestureOutcome.LEFT -> BubbleAction.SETTINGS.takeIf { edge == BubbleEdge.RIGHT }
                BubbleGestureOutcome.RIGHT -> BubbleAction.SETTINGS.takeIf { edge == BubbleEdge.LEFT }
                else -> null
            }
            FloatingBubbleState.RECORDING -> when (gesture) {
                BubbleGestureOutcome.TAP -> BubbleAction.FINISH
                BubbleGestureOutcome.UP, BubbleGestureOutcome.DOWN -> BubbleAction.CANCEL
                else -> null
            }
            FloatingBubbleState.PROCESSING -> when (gesture) {
                BubbleGestureOutcome.UP, BubbleGestureOutcome.DOWN -> BubbleAction.CANCEL
                else -> null
            }
            else -> null
        }

    fun availableActions(polishing: Boolean): List<BubbleAction> = when (state) {
        FloatingBubbleState.IDLE -> listOf(BubbleAction.DICTATE, BubbleAction.TRANSLATE, BubbleAction.SETTINGS,
            BubbleAction.MOVE_LEFT, BubbleAction.MOVE_RIGHT, BubbleAction.MOVE_UP, BubbleAction.MOVE_DOWN)
        FloatingBubbleState.RECORDING -> listOf(BubbleAction.FINISH, BubbleAction.CANCEL)
        FloatingBubbleState.PROCESSING -> listOf(BubbleAction.CANCEL)
        else -> emptyList()
    } + listOfNotNull(BubbleAction.USE_RAW.takeIf { state == FloatingBubbleState.PROCESSING && polishing })

    /** Shows the bubble when currently hidden; never interrupts an active session. */
    fun show(): Boolean {
        if (state != FloatingBubbleState.HIDDEN) return false
        state = FloatingBubbleState.IDLE
        statusMessage = null
        return true
    }

    /**
     * Hides the bubble. When [force] is false, active [FloatingBubbleState.RECORDING] and
     * [FloatingBubbleState.PROCESSING] sessions stay visible so focus flicker does not abort them.
     */
    fun hide(force: Boolean = false): Boolean {
        if (state == FloatingBubbleState.HIDDEN) return false
        if (!force && isBusy) return false
        state = FloatingBubbleState.HIDDEN
        statusMessage = null
        return true
    }

    /** Enters [FloatingBubbleState.RECORDING] from an idle or transient-notice state. */
    fun startRecording(): Boolean {
        if (state != FloatingBubbleState.IDLE &&
            state != FloatingBubbleState.RESULT_PENDING &&
            state != FloatingBubbleState.ERROR
        ) return false
        state = FloatingBubbleState.RECORDING
        statusMessage = null
        return true
    }

    /** Transitions from [FloatingBubbleState.RECORDING] to [FloatingBubbleState.PROCESSING]. */
    fun stopRecording(): Boolean {
        if (state != FloatingBubbleState.RECORDING) return false
        state = FloatingBubbleState.PROCESSING
        return true
    }

    /** Cancels an active take or clears a visible notice back to [FloatingBubbleState.IDLE]. */
    fun cancel(): Boolean {
        if (state == FloatingBubbleState.HIDDEN || state == FloatingBubbleState.IDLE) return false
        state = FloatingBubbleState.IDLE
        statusMessage = null
        return true
    }

    /** Completes an in-flight dictation whose text was inserted directly into the field. */
    fun finishInserted(): Boolean {
        if (!isBusy) return false
        state = FloatingBubbleState.IDLE
        statusMessage = null
        return true
    }

    /** Completes an in-flight dictation whose text is waiting for a user copy or dismiss action. */
    fun finishPending(): Boolean {
        if (!isBusy) return false
        state = FloatingBubbleState.RESULT_PENDING
        statusMessage = null
        return true
    }

    /** Reports a user-visible error while the bubble is shown. */
    fun fail(message: String): Boolean {
        if (state == FloatingBubbleState.HIDDEN) return false
        state = FloatingBubbleState.ERROR
        statusMessage = message
        return true
    }

    fun note(message: String, brief: Boolean = false) {
        state = FloatingBubbleState.RESULT_NOTICE
        statusMessage = message
        this.brief = brief
    }

    /** Returns from transient [FloatingBubbleState.RESULT_PENDING] or [FloatingBubbleState.ERROR] to IDLE. */
    fun dismissNotice(): Boolean {
        if (state != FloatingBubbleState.RESULT_PENDING && state != FloatingBubbleState.RESULT_NOTICE &&
            state != FloatingBubbleState.ERROR) return false
        state = FloatingBubbleState.IDLE
        statusMessage = null
        return true
    }
}

/**
 * Pure-Kotlin coordinate math for dragging, clamping, and docking the floating bubble to the
 * nearest horizontal screen edge within vertical safe bounds.
 */
internal object BubbleGeometry {
    /** Clamps raw `(x, y)` coordinates within the safe screen bounds. */
    fun clamp(x: Int, y: Int, bounds: BubbleBounds): Pair<Int, Int> =
        x.coerceIn(bounds.minX, bounds.maxX) to y.coerceIn(bounds.minY, bounds.maxY)

    /**
     * Snaps the bubble to the nearest horizontal screen edge based on its horizontal midpoint
     * relative to `screenWidth / 2`, clamping `y` within `[safeTop, screenHeight - bubbleHeight - safeBottom]`.
     * An exact midpoint tie snaps to [BubbleEdge.RIGHT].
     */
    fun snapToNearestEdge(x: Int, y: Int, bounds: BubbleBounds): BubblePosition {
        val bubbleCenterX = x + bounds.bubbleWidth / 2f
        val screenCenterX = bounds.screenWidth / 2f
        val edge = if (bubbleCenterX < screenCenterX) BubbleEdge.LEFT else BubbleEdge.RIGHT
        return positionForEdge(edge, y, bounds)
    }

    /**
     * Docks the bubble cleanly on [edge] with `y` clamped into safe vertical bounds. Useful when
     * switching between the compact bubble and expanded recording pill without overflowing offscreen.
     */
    fun positionForEdge(edge: BubbleEdge, y: Int, bounds: BubbleBounds): BubblePosition {
        val dockedX = if (edge == BubbleEdge.LEFT) bounds.minX else bounds.maxX
        val clampedY = y.coerceIn(bounds.minY, bounds.maxY)
        return BubblePosition(x = dockedX, y = clampedY, edge = edge)
    }

    fun dock(bounds: BubbleBounds, edge: BubbleEdge, bottomFraction: Float): BubblePosition {
        val bottom = bounds.minY + (bounds.usableHeight * bottomFraction.coerceIn(0f, 1f)).roundToInt()
        return positionForEdge(edge, bottom - bounds.visualBottomOffset, bounds)
    }

    fun bottomFraction(bounds: BubbleBounds, y: Int): Float {
        val bottom = y.coerceIn(bounds.minY, bounds.maxY) + bounds.visualBottomOffset
        return ((bottom - bounds.minY).toFloat() / bounds.usableHeight.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    fun avoidingKeyboard(base: BubblePosition, bounds: BubbleBounds, bottomLimit: Int?): BubblePosition {
        if (bottomLimit == null) return base
        return positionForEdge(base.edge, minOf(base.y, bottomLimit - bounds.visualBottomOffset), bounds)
    }

    fun centerX(bounds: BubbleBounds, edge: BubbleEdge, diameter: Float): Float =
        if (edge == BubbleEdge.LEFT) bounds.safeLeft + bounds.horizontalMargin + diameter / 2f
        else bounds.screenWidth - bounds.safeRight - bounds.horizontalMargin - diameter / 2f
}

/** Interprets a single pointer independently of the bubble view. */
internal class BubbleTouchTracker(
    private val touchSlop: Float,
    private val swipeDistance: Float,
    private val holdWobble: Float,
    private val pullDistance: Float,
    /** With hold to talk, how far the finger may drift before it moves the bubble or drops the speech. */
    private val talkDistance: Float = pullDistance,
) {
    init {
        require(touchSlop >= 0f && swipeDistance > touchSlop && holdWobble < pullDistance)
    }

    private var downRawX = 0f
    private var downRawY = 0f
    private var startWindowX = 0
    private var startWindowY = 0
    private var downAt = 0L
    private var recordingAt = 0L
    private var canDrag = false
    private var canTalk = false
    private var wing = false
    private var active = false
    private var moved = false
    private var holdBlocked = false

    var dragging: Boolean = false
        private set

    /**
     * The hold became speech (plan `hold-to-talk`). It ends by release, by [cancel], or by moving [talkDistance].
     * In the first [BUBBLE_TALK_CANCEL_AFTER_MS] of the recording that drags the bubble. Later it drops the
     * speech, and the rest of the touch does nothing.
     */
    var talking: Boolean = false
        private set

    fun onDown(
        rawX: Float, rawY: Float, windowX: Int, windowY: Int, time: Long, canDrag: Boolean, canTalk: Boolean = false,
        wing: Boolean = false,
    ) {
        downRawX = rawX
        downRawY = rawY
        startWindowX = windowX
        startWindowY = windowY
        downAt = time
        recordingAt = 0L
        this.canDrag = canDrag
        this.canTalk = canTalk
        this.wing = wing
        dragging = false
        talking = false
        moved = false
        holdBlocked = false
        active = true
    }

    fun liftIfHeld(time: Long): Boolean {
        if (wing || canTalk || !canDrag || !held(time)) return false
        dragging = true
        return true
    }

    /** Where a hold can talk, a still one starts speech instead of lifting the bubble. */
    fun talkIfHeld(time: Long): Boolean {
        if (!canTalk || talking || !held(time)) return false
        talking = true
        return true
    }

    /** The microphone opened for the speech at [time]. */
    fun recordingStarted(time: Long) {
        recordingAt = time
    }

    private fun canCancel(time: Long) = recordingAt > 0L && time - recordingAt >= BUBBLE_TALK_CANCEL_AFTER_MS

    /** Whether a distance is more than the natural trembling of a finger. */
    fun moved(dx: Float, dy: Float) = exceedsTouchSlop(dx, dy, touchSlop)

    private fun held(time: Long) = active && !holdBlocked && !dragging && time - downAt >= BUBBLE_HOLD_MS

    fun offset(rawX: Float, rawY: Float) = BubbleOffset(rawX - downRawX, rawY - downRawY)
    fun revealHints(rawX: Float, rawY: Float): Boolean {
        val (dx, dy) = offset(rawX, rawY)
        return active && !dragging && !talking && (moved || exceedsTouchSlop(dx, dy, touchSlop))
    }

    private fun trackMovement(dx: Float, dy: Float) {
        if (exceedsTouchSlop(dx, dy, touchSlop)) moved = true
        if (exceedsTouchSlop(dx, dy, holdWobble)) holdBlocked = true
    }

    private fun pullFarEnough(dx: Float, dy: Float, time: Long): Boolean =
        canDrag && time - downAt >= BUBBLE_FLICK_MS && exceedsTouchSlop(dx, dy, pullDistance)

    fun onMove(rawX: Float, rawY: Float, time: Long, bounds: BubbleBounds): Pair<Int, Int>? {
        if (!active) return null
        val (dx, dy) = offset(rawX, rawY)
        if (talking) {
            if (!exceedsTouchSlop(dx, dy, talkDistance)) return null
            if (canCancel(time)) {
                talking = false
                active = false
                return null
            }
            if (!canDrag) return null
            talking = false
            dragging = true
            return dropPosition(rawX, rawY, bounds)
        }
        trackMovement(dx, dy)
        // The wing is a handle: it moves the bubble as soon as the finger does.
        if (pullFarEnough(dx, dy, time) || wing && canDrag && moved) dragging = true
        liftIfHeld(time)
        return if (dragging) dropPosition(rawX, rawY, bounds) else null
    }

    fun dropPosition(rawX: Float, rawY: Float, bounds: BubbleBounds): Pair<Int, Int> =
        BubbleGeometry.clamp(
            (startWindowX + rawX - downRawX).roundToInt(),
            (startWindowY + rawY - downRawY).roundToInt(),
            bounds,
        )

    fun selection(rawX: Float, rawY: Float): BubbleGestureOutcome {
        val (dx, dy) = offset(rawX, rawY)
        return when {
            !active || dragging || talking -> BubbleGestureOutcome.NONE
            abs(dx) >= swipeDistance && abs(dx) > abs(dy) ->
                if (dx > 0) BubbleGestureOutcome.RIGHT else BubbleGestureOutcome.LEFT
            abs(dy) >= swipeDistance ->
                if (dy > 0) BubbleGestureOutcome.DOWN else BubbleGestureOutcome.UP
            else -> BubbleGestureOutcome.NONE
        }
    }

    fun onUp(rawX: Float, rawY: Float, time: Long): BubbleGestureOutcome {
        val (dx, dy) = offset(rawX, rawY)
        val outcome = when {
            !active || talking -> BubbleGestureOutcome.NONE
            dragging || wing && canDrag && exceedsTouchSlop(dx, dy, touchSlop) || (time - downAt > BUBBLE_FLICK_MS && pullFarEnough(dx, dy, time)) ->
                BubbleGestureOutcome.DRAG
            !moved && !exceedsTouchSlop(dx, dy, touchSlop) && (wing || !canDrag || time - downAt < BUBBLE_HOLD_MS) -> BubbleGestureOutcome.TAP
            else -> selection(rawX, rawY)
        }
        cancel()
        return outcome
    }

    fun cancel() {
        active = false
        dragging = false
        talking = false
    }

    companion object {
        fun exceedsTouchSlop(dx: Float, dy: Float, touchSlop: Float): Boolean =
            hypot(dx.toDouble(), dy.toDouble()) > touchSlop.toDouble()
    }
}
