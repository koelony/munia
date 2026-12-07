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
) {
    val minX: Int get() = (horizontalMargin + safeLeft).coerceAtLeast(0)
    val maxX: Int get() = (screenWidth - bubbleWidth - horizontalMargin - safeRight).coerceAtLeast(minX)
    val minY: Int get() = safeTop.coerceAtLeast(0)
    val maxY: Int get() = (screenHeight - bubbleHeight - safeBottom).coerceAtLeast(minY)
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
internal const val BUBBLE_HOLD_MS = 380L
internal const val BUBBLE_DEFAULT_HEIGHT = .42f

internal enum class BubblePose { IDLE, RECORDING, WORKING, DONE, ERROR }
internal data class BubbleOffset(val x: Float, val y: Float)

internal fun bubbleSize(size: Int): Int = size.coerceIn(BUBBLE_SIZE_MIN_DP, BUBBLE_SIZE_MAX_DP)
internal fun bubbleTouchDp(size: Int): Int = maxOf(48, bubbleSize(size))

internal const val BUBBLE_TUCK_FRACTION = .28f

/** Keep the hit box outside the Back strip even after shifting toward the edge. */
internal fun bubbleEdgeInset(barInset: Int, gestureInset: Int, edgeMargin: Int, tuck: Int, clearance: Int): Int {
    val protected = maxOf(barInset, if (gestureInset > 0) gestureInset + clearance else 0)
    return if (protected == 0) 0 else (protected + tuck - edgeMargin).coerceAtLeast(0)
}

internal fun bubbleHitX(dock: BubblePosition, bounds: BubbleBounds, tuck: Int): Int =
    (dock.x + dock.edge.outward * tuck).coerceIn(0, (bounds.screenWidth - bounds.bubbleWidth).coerceAtLeast(0))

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
    const val KEY_HEIGHT = "floating_bubble_height"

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

    /** Computes a safe initial position on [edge] at [verticalFraction] (`0f..1f`) of the vertical band. */
    fun defaultPosition(
        bounds: BubbleBounds,
        edge: BubbleEdge = BubbleEdge.RIGHT,
        verticalFraction: Float = 0.45f,
    ): BubblePosition {
        val fraction = verticalFraction.coerceIn(0f, 1f)
        val y = bounds.minY + ((bounds.maxY - bounds.minY) * fraction).roundToInt()
        return positionForEdge(edge, y, bounds)
    }
}

/** Interprets a single pointer independently of the bubble view. */
internal class BubbleTouchTracker(
    private val touchSlop: Float,
    private val swipeDistance: Float,
    private val longPressMs: Long,
) {
    init {
        require(touchSlop >= 0f && swipeDistance > touchSlop && longPressMs > 0)
    }

    private var downRawX = 0f
    private var downRawY = 0f
    private var startWindowX = 0
    private var startWindowY = 0
    private var downAt = 0L
    private var canDrag = false
    private var active = false
    private var moved = false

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
        active = true
    }

    fun liftIfHeld(time: Long): Boolean {
        if (!active || !canDrag || moved || dragging || time - downAt < longPressMs) return false
        dragging = true
        return true
    }

    fun offset(rawX: Float, rawY: Float) = BubbleOffset(rawX - downRawX, rawY - downRawY)
    fun revealHints(rawX: Float, rawY: Float): Boolean {
        val (dx, dy) = offset(rawX, rawY)
        return active && !dragging && (moved || exceedsTouchSlop(dx, dy, touchSlop))
    }

    fun onMove(rawX: Float, rawY: Float, time: Long, bounds: BubbleBounds): Pair<Int, Int>? {
        if (!active) return null
        val (dx, dy) = offset(rawX, rawY)
        if (!moved && exceedsTouchSlop(dx, dy, touchSlop)) {
            liftIfHeld(time)
            moved = true
        }
        if (!dragging) return null
        return BubbleGeometry.clamp(
            (startWindowX + dx).roundToInt(),
            (startWindowY + dy).roundToInt(),
            bounds,
        )
    }

    fun selection(rawX: Float, rawY: Float): BubbleGestureOutcome {
        val (dx, dy) = offset(rawX, rawY)
        return when {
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
            dragging -> BubbleGestureOutcome.DRAG
            !moved && !exceedsTouchSlop(dx, dy, touchSlop) && time - downAt < longPressMs -> BubbleGestureOutcome.TAP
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
