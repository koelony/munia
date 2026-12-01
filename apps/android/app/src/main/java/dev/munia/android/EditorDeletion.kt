package dev.munia.android

import android.view.inputmethod.InputConnection

internal fun InputConnection.deletePreviousGrapheme() = deletePreviousUnit(::lastGraphemeLength)

internal fun InputConnection.deletePreviousUnit(lengthOf: (CharSequence) -> Int): Boolean {
    for (limit in listOf(128, 1024, 4096)) {
        val snapshot = editorSnapshot(before = limit) ?: return false
        if (!snapshot.collapsed) return commitText("", 1)
        val before = snapshot.beforeCursor
        val length = lengthOf(before)
        if (length == 0) return false
        // A cropped grapheme or a run of regional indicators can depend on text to the left.
        if (snapshot.offset > 0 && (length == before.length || regionalRunReachesEdge(before))) continue
        return deleteSurroundingText(length, 0)
    }
    return false
}

internal fun regionalRunReachesEdge(text: CharSequence): Boolean {
    var end = text.length
    while (end > 0) {
        val point = Character.codePointBefore(text, end)
        if (!Character.isWhitespace(point) && !Character.isSpaceChar(point)) break
        end -= Character.charCount(point)
    }
    val runEnd = end
    while (end > 1 && Character.codePointBefore(text, end) in 0x1F1E6..0x1F1FF) end -= 2
    return end < runEnd && (end == 0 || end == 1 && text[0].isLowSurrogate())
}
