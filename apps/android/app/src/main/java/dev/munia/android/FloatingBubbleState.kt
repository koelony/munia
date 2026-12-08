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
    val imeTop: Int? = null,
) {
    private val touchOverhang: Int get() = (bubbleWidth - visibleSize) / 2
    val minX: Int get() = horizontalMargin + safeLeft - touchOverhang
    val maxX: Int get() = (screenWidth - bubbleWidth - horizontalMargin - safeRight + touchOverhang).coerceAtLeast(minX)
    val minY: Int get() = safeTop.coerceAtLeast(0)
    val anchorBottom: Int get() = minOf(screenHeight - safeBottom, imeTop ?: screenHeight)
    val maxY: Int get() = (anchorBottom - bubbleHeight).coerceAtLeast(minY)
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
internal const val BUBBLE_DEFAULT_GAP_DP = 72

internal enum class BubblePose { IDLE, RECORDING, WORKING, DONE, ERROR }
internal data class BubbleOffset(val x: Float, val y: Float)

internal fun bubbleSize(size: Int): Int = size.coerceIn(BUBBLE_SIZE_MIN_DP, BUBBLE_SIZE_MAX_DP)
internal fun bubbleTouchDp(size: Int): Int = maxOf(48, bubbleSize(size))

internal const val BUBBLE_TUCK_FRACTION = .28f

internal fun bubbleHitX(dock: BubblePosition, tuck: Int): Int = dock.x + dock.edge.outward * tuck

/** Use the accessible IME window when visible, even before the overlay receives its insets. */
internal fun bubbleImeTop(windowTop: Int?, insetBottom: Int, screenHeight: Int, navBottom: Int): Int? =
    windowTop?.takeIf { it in 1 until screenHeight - navBottom }
        ?: (screenHeight - insetBottom).takeIf { insetBottom > navBottom && it >= 0 }

/** A last known IME top is only used during opening, and is scoped to the IME and orientation. */
internal class BubbleImePrediction {
    data class Key(val inputMethod: String?, val orientation: Int)
    enum class Signal { NONE, OPEN, CLOSE }
    enum class Read { LIVE, QUIET, LATE }

    private val settledTops = mutableMapOf<Key, Int>()
    private var key: Key? = null
    private var opening = false
    private var closing = false
    private var lastTop: Int? = null

    fun resolve(key: Key, top: Int?, windowPresent: Boolean, signal: Signal, read: Read): Int? {
        if (this.key != key) {
            reset()
            this.key = key
        }
        when (signal) {
            Signal.OPEN -> {
                opening = true
                closing = false
            }
            Signal.CLOSE -> {
                opening = false
                closing = true
            }
            Signal.NONE -> if (!closing && lastTop == null && (windowPresent || top != null)) opening = true
        }
        if (closing) {
            if ((!windowPresent && top == null) || read == Read.LATE) closing = false
            lastTop = null
            return null
        }
        if (read != Read.LIVE && top != null) {
            opening = false
            settledTops[key] = top
        } else if (read == Read.LATE) {
            opening = false
        }
        val expected = settledTops[key].takeIf { opening }
        lastTop = if (top != null && expected != null) minOf(top, expected) else top ?: expected
        return lastTop
    }

    fun reset() {
        opening = false
        closing = false
        lastTop = null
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
    const val KEY_GAP_DP = "floating_bubble_gap_dp"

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

    fun note(message: String) {
        state = FloatingBubbleState.RESULT_NOTICE
        statusMessage = message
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

    fun dock(bounds: BubbleBounds, edge: BubbleEdge, gap: Int): BubblePosition =
        positionForEdge(edge, bounds.anchorBottom - bounds.visualBottomOffset - gap.coerceAtLeast(0), bounds)

    fun gap(bounds: BubbleBounds, y: Int): Int =
        (bounds.anchorBottom - bounds.visualBottomOffset - y.coerceIn(bounds.minY, bounds.maxY)).coerceAtLeast(0)
}

/** Holds the last rendered bounds while a finger is down and remembers the latest insets separately. */
internal class BubblePlacement {
    var bounds: BubbleBounds? = null
        private set
    private var pending: BubbleBounds? = null

    fun update(next: BubbleBounds, touching: Boolean): Boolean {
        if (touching) {
            pending = next
            return false
        }
        pending = null
        if (next == bounds) return false
        bounds = next
        return true
    }

    fun release(): Boolean = pending?.let { update(it, touching = false) } ?: false

    fun clear() {
        bounds = null
        pending = null
    }
}

/** Interprets a single pointer independently of the bubble view. */
internal class BubbleTouchTracker(
    private val touchSlop: Float,
    private val swipeDistance: Float,
    private val holdWobble: Float,
    private val pullDistance: Float,
) {
    init {
        require(touchSlop >= 0f && swipeDistance > touchSlop && holdWobble < pullDistance)
    }

    private var downRawX = 0f
    private var downRawY = 0f
    private var startWindowX = 0
    private var startWindowY = 0
    private var downAt = 0L
    private var canDrag = false
    private var active = false
    private var moved = false
    private var holdBlocked = false

    var dragging: Boolean = false
        private set

    fun onDown(rawX: Float, rawY: Float, windowX: Int, windowY: Int, time: Long, canDrag: Boolean) {
        downRawX = rawX
        downRawY = rawY
        startWindowX = windowX
        startWindowY = windowY
        downAt = time
        this.canDrag = canDrag
        dragging = false
        moved = false
        holdBlocked = false
        active = true
    }

    fun liftIfHeld(time: Long): Boolean {
        if (!active || !canDrag || holdBlocked || dragging || time - downAt < BUBBLE_HOLD_MS) return false
        dragging = true
        return true
    }

    fun offset(rawX: Float, rawY: Float) = BubbleOffset(rawX - downRawX, rawY - downRawY)
    fun revealHints(rawX: Float, rawY: Float): Boolean {
        val (dx, dy) = offset(rawX, rawY)
        return active && !dragging && (moved || exceedsTouchSlop(dx, dy, touchSlop))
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
        trackMovement(dx, dy)
        if (pullFarEnough(dx, dy, time)) dragging = true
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
            !active || dragging -> BubbleGestureOutcome.NONE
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
            !active -> BubbleGestureOutcome.NONE
            dragging || (time - downAt > BUBBLE_FLICK_MS && pullFarEnough(dx, dy, time)) ->
                BubbleGestureOutcome.DRAG
            !moved && !exceedsTouchSlop(dx, dy, touchSlop) && (!canDrag || time - downAt < BUBBLE_HOLD_MS) -> BubbleGestureOutcome.TAP
            else -> selection(rawX, rawY)
        }
        cancel()
        return outcome
    }

    fun cancel() {
        active = false
        dragging = false
    }

    companion object {
        fun exceedsTouchSlop(dx: Float, dy: Float, touchSlop: Float): Boolean =
            hypot(dx.toDouble(), dy.toDouble()) > touchSlop.toDouble()
    }
}
