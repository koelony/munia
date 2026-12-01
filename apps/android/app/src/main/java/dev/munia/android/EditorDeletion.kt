package dev.munia.android

import android.view.inputmethod.InputConnection

internal fun InputConnection.deletePreviousGrapheme() = deletePreviousUnit(::lastGraphemeLength)

internal fun InputConnection.deletePreviousWord(lengthOf: (CharSequence) -> Int = ::previousWordLength) =
    deletePreviousUnit(lengthOf, fallBackToGrapheme = true)

private fun InputConnection.deletePreviousUnit(
    lengthOf: (CharSequence) -> Int,
    fallBackToGrapheme: Boolean = false,
): Boolean {
    var safeFallback = 0
    for (limit in listOf(128, 1024, 4096)) {
        val snapshot = editorSnapshot(before = limit)
            ?: return !getSelectedText(0).isNullOrEmpty() && commitText("", 1)
        if (!snapshot.collapsed) return commitText("", 1)
        val before = snapshot.beforeCursor
        val length = lengthOf(before)
        if (length == 0) return false
        // A cropped grapheme or a run of regional indicators can depend on text to the left.
        val regionalRunCropped = snapshot.offset > 0 && regionalRunReachesEdge(before)
        if (fallBackToGrapheme && !regionalRunCropped) {
            val grapheme = lastGraphemeLength(before)
            safeFallback = if (snapshot.offset == 0 || grapheme < before.length) grapheme else 0
        } else safeFallback = 0
        if (regionalRunCropped || snapshot.offset > 0 && length == before.length) continue
        return deleteSurroundingText(length, 0) ||
            safeFallback > 0 && safeFallback != length && deleteSurroundingText(safeFallback, 0)
    }
    return safeFallback > 0 && deleteSurroundingText(safeFallback, 0)
}

internal fun regionalRunReachesEdge(text: CharSequence): Boolean {
    var end = text.length
    while (end > 0) {
        val point = Character.codePointBefore(text, end)
        if (!Character.isWhitespace(point) && !Character.isSpaceChar(point) && !isRegionalIndicatorExtender(point)) break
        end -= Character.charCount(point)
    }
    val runEnd = end
    while (end > 1 && Character.codePointBefore(text, end) in 0x1F1E6..0x1F1FF) end -= 2
    return end < runEnd && (end == 0 || end == 1 && text[0].isLowSurrogate())
}

private fun isRegionalIndicatorExtender(point: Int) = when (Character.getType(point)) {
    Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
    Character.ENCLOSING_MARK.toInt() -> true
    else -> point in 0x200C..0x200D || point in 0x1F3FB..0x1F3FF || point in 0xE0020..0xE007F
}
