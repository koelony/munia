package dev.munia.android

/** Input sessions, rather than node IDs, identify the editor that owned a take. */
internal class BubbleInputSessions {
    data class Target(val generation: Long, val packageName: String?)
    private var generation = 0L
    private var activePackage: String? = null
    var password: Boolean = false
        private set

    val target: Target get() = Target(generation, activePackage)
    val active: Boolean get() = activePackage != null

    fun start(packageName: String?, inputType: Int, restarting: Boolean) {
        if (!restarting || activePackage == null || activePackage != packageName) generation++
        activePackage = packageName?.takeIf { it.isNotBlank() }
        password = FloatingTextInsertion.isPasswordField(false, inputType)
    }

    fun finish() {
        generation++
        activePackage = null
        password = false
    }

    fun rejection(original: Target): String? = when {
        password -> "password"
        original.packageName != activePackage && activePackage != null -> "package_changed"
        original.generation != generation -> "input_session_changed"
        else -> null
    }
}

internal data class BubbleSurroundingText(val text: CharSequence, val start: Int, val end: Int) {
    fun space(transcript: String): String {
        if (start !in 0..text.length || end !in 0..text.length) return transcript.trim()
        val left = text.getOrNull(minOf(start, end) - 1)
        val right = text.getOrNull(maxOf(start, end))
        return FloatingTextInsertion.splice(
            "${left?.toString().orEmpty()}${right?.toString().orEmpty()}",
            if (left == null) 0 else 1, if (left == null) 0 else 1, transcript,
        ).insertedText
    }

    fun confirms(textWritten: String): Boolean =
        start == end && start in textWritten.length..text.length &&
            text.subSequence(start - textWritten.length, start).toString() == textWritten
}

internal interface BubbleEditorConnection {
    fun getSurroundingText(before: Int, after: Int): BubbleSurroundingText?
    fun commitText(text: String)
}
