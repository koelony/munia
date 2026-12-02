package dev.munia.android

internal enum class KeyboardHeight(val title: String, val percent: Int) {
    SHORT("Short", 90), NORMAL("Normal", 100), TALL("Tall", 112);

    companion object {
        fun restore(name: String?) = entries.firstOrNull { it.name == name } ?: NORMAL
    }
}

/** Touch pitch includes the visible separator between rows. */
internal data class TypingPanelSize(
    val compact: Boolean = false,
    val row: Int = 52,
    val bar: Int = MIN_TOUCH_DP,
    val gap: Int = 0,
    val grid: Int = 208,
) {
    companion object {
        fun forScreen(
            landscape: Boolean, heightDp: Int, verticalPaddingDp: Int, page: KeyboardPage,
            height: KeyboardHeight = KeyboardHeight.NORMAL,
        ): TypingPanelSize {
            val rows = if (page == KeyboardPage.NUMBER_PAD) 5 else 4
            val portraitPitch = ((52 * height.percent + 50) / 100).coerceAtLeast(MIN_TOUCH_DP)
            if (!landscape || heightDp <= 0) return TypingPanelSize(row = portraitPitch, grid = rows * portraitPitch)

            val toolbar = 32
            val desiredPitch = ((42 * height.percent + 50) / 100).coerceAtLeast(38)
            val rowBudget = (heightDp * 75 / 100 - verticalPaddingDp - toolbar).coerceAtLeast(0)
            val pitch = minOf(desiredPitch, rowBudget / rows).coerceAtLeast(20)
            return TypingPanelSize(true, pitch, toolbar, grid = rows * pitch)
        }
    }
}
