package dev.munia.android

import kotlin.math.hypot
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
    RIGHT,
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
) {
    val minX: Int get() = horizontalMargin.coerceAtLeast(0)
    val maxX: Int get() = (screenWidth - bubbleWidth - horizontalMargin).coerceAtLeast(minX)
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

/**
 * Outcome of a completed pointer gesture on the floating bubble.
 */
internal enum class BubbleGestureOutcome {
    TAP,
    DRAG,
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

/**
 * Pure-Kotlin tap-vs-drag gesture detector using Euclidean distance against `touchSlop`.
 * Once movement exceeds [touchSlop], the gesture stays a drag even if the finger returns near
 * the touch-down point.
 */
internal class BubbleTouchTracker(private val touchSlop: Float) {
    init {
        require(touchSlop >= 0f) { "touchSlop must be non-negative." }
    }

    private var downRawX = 0f
    private var downRawY = 0f
    private var startWindowX = 0
    private var startWindowY = 0
    private var active = false

    var dragging: Boolean = false
        private set

    fun onDown(rawX: Float, rawY: Float, windowX: Int, windowY: Int) {
        downRawX = rawX
        downRawY = rawY
        startWindowX = windowX
        startWindowY = windowY
        dragging = false
        active = true
    }

    /**
     * Feeds a MOVE event. Returns clamped `(x, y)` coordinates once dragging has begun, or null
     * while the pointer remains within [touchSlop] (still a tap candidate).
     */
    fun onMove(rawX: Float, rawY: Float, bounds: BubbleBounds): Pair<Int, Int>? {
        if (!active) return null
        val dx = rawX - downRawX
        val dy = rawY - downRawY
        if (!dragging && exceedsTouchSlop(dx, dy, touchSlop)) {
            dragging = true
        }
        if (!dragging) return null
        return BubbleGeometry.clamp(
            (startWindowX + dx).roundToInt(),
            (startWindowY + dy).roundToInt(),
            bounds,
        )
    }

    /** Finishes the gesture on UP, returning [BubbleGestureOutcome.TAP] or [BubbleGestureOutcome.DRAG]. */
    fun onUp(rawX: Float, rawY: Float): BubbleGestureOutcome {
        val wasDragging = active && (dragging || exceedsTouchSlop(rawX - downRawX, rawY - downRawY, touchSlop))
        reset()
        return if (wasDragging) BubbleGestureOutcome.DRAG else BubbleGestureOutcome.TAP
    }

    fun cancel() = reset()

    private fun reset() {
        active = false
        dragging = false
    }

    companion object {
        /** Returns true when Euclidean movement strictly exceeds [touchSlop]. */
        fun exceedsTouchSlop(dx: Float, dy: Float, touchSlop: Float): Boolean =
            hypot(dx.toDouble(), dy.toDouble()) > touchSlop.toDouble()
    }
}
