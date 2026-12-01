package dev.munia.android

/** Size the touch keyboard as a unit, including candidate and control rows. */
internal data class TypingPanelSize(
    val compact: Boolean = false,
    val row: Int = MIN_TOUCH_DP,
    val bar: Int = MIN_TOUCH_DP,
    val gap: Int = 4,
    val grid: Int = 208,
) {
    companion object {
        fun forScreen(landscape: Boolean, heightDp: Int, verticalPaddingDp: Int, page: KeyboardPage): TypingPanelSize {
            if (!landscape || heightDp <= 0) return TypingPanelSize()
            val rows = if (page == KeyboardPage.NUMBER_PAD) 5 else 4
            val gap = 2
            val available = (heightDp * 45 / 100 - verticalPaddingDp).coerceAtLeast(rows * 10 + 20 + rows * gap)
            val bar = (available / 3).coerceIn(20, 34)
            val row = ((available - bar - rows * gap) / rows).coerceIn(10, MIN_TOUCH_DP)
            return TypingPanelSize(true, row, bar, gap, rows * row + (rows - 1) * gap)
        }
    }
}
