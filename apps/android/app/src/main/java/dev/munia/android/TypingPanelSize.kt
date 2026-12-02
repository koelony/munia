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
    val number: Int = 0,
    val tip: Int = 0,
) {
    companion object {
        fun forScreen(
            landscape: Boolean, heightDp: Int, verticalPaddingDp: Int, page: KeyboardPage,
            height: KeyboardHeight = KeyboardHeight.NORMAL, showNumberRow: Boolean = false,
            showGestureTip: Boolean = false,
        ): TypingPanelSize {
            val rows = if (page == KeyboardPage.NUMBER_PAD) 5 else 4
            val portraitPitch = ((52 * height.percent + 50) / 100).coerceAtLeast(MIN_TOUCH_DP)
            if (!landscape || heightDp <= 0) {
                val number = if (showNumberRow) MIN_TOUCH_DP else 0
                return TypingPanelSize(row = portraitPitch, grid = rows * portraitPitch + number,
                    number = number, tip = if (showGestureTip) MIN_TOUCH_DP else 0)
            }

            val toolbar = 32
            val desiredPitch = ((42 * height.percent + 50) / 100).coerceAtLeast(38)
            val number = if (showNumberRow) 30 else 0
            val tip = if (showGestureTip) 34 else 0
            val budgetPercent = if (showNumberRow) 85 else 75
            val rowBudget = (heightDp * budgetPercent / 100 - verticalPaddingDp - toolbar - number - tip).coerceAtLeast(0)
            val pitch = minOf(desiredPitch, rowBudget / rows).coerceAtLeast(20)
            return TypingPanelSize(true, pitch, toolbar, grid = rows * pitch + number, number = number, tip = tip)
        }
    }
}
