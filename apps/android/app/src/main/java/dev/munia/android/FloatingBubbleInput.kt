package dev.munia.android

internal data class BubbleEditorIdentity(
    val packageName: String?,
    val fieldId: Int,
    val fieldName: String?,
    val inputType: Int,
    val imeOptions: Int,
    val hint: String?,
)

internal class BubbleInputSessions {
    data class Target(val generation: Long, val restartCount: Long, val editor: BubbleEditorIdentity?) {
        val packageName: String? get() = editor?.packageName
    }

    private var generation = 0L
    private var restartCount = 0L
    private var editor: BubbleEditorIdentity? = null
    val password: Boolean get() = editor?.let { FloatingTextInsertion.isPasswordField(false, it.inputType) } == true
    val target: Target get() = Target(generation, restartCount, editor)
    val active: Boolean get() = editor?.packageName != null

    fun start(identity: BubbleEditorIdentity, restarting: Boolean) {
        restartCount++
        if (!restarting || !active || editor?.packageName != identity.packageName) generation++
        editor = identity
    }

    fun finish() {
        generation++
        editor = null
    }

    fun rejection(original: Target): String? = when {
        password -> "password"
        active && original.packageName != editor?.packageName -> "package_changed"
        original.generation != generation -> "input_session_changed"
        original.editor != editor -> "editor_info_changed"
        else -> null
    }
}

internal data class BubbleEditorWindow(val id: Int, val title: String?)

/** An input session may encompass multiple virtual editors. Keep any navigation evidence for the entire take. */
internal class BubbleInputDestination<T>(
    val session: BubbleInputSessions.Target,
    private val field: BubbleField<T>?,
    val windowId: Int?,
    val owner: String?,
    private val window: BubbleEditorWindow? = null,
    private val panePath: List<String>? = null,
) {
    private var invalid: String? = null
    val knowsPanePath: Boolean get() = panePath != null
    /** The editor focused when the take started, for a write when the active window no longer reports it. */
    val fieldNode: T? get() = this.field?.node

    fun invalidate(reason: String) {
        if (invalid == null) invalid = reason
    }

    fun observeSession(sessions: BubbleInputSessions) {
        sessions.rejection(session)?.let(::invalidate)
    }

    fun observeWindow(id: Int?, packageName: String?) {
        if (owner != null && packageName != null && owner != packageName) invalidate("focused_package_changed")
        if (windowId != null && id != null && windowId != id) invalidate("editor_window_changed")
    }

    fun observeWindowTitle(current: BubbleEditorWindow?) {
        if (window != null && current?.title != null && window.id == current.id && window.title != current.title) {
            invalidate("editor_window_title_changed")
        }
    }

    fun observePanePath(current: List<String>?): String? {
        if (panePath != null && current != null && current != panePath) invalidate("editor_pane_changed")
        return invalid
    }

    fun observeField(current: BubbleField<T>?) {
        if (current == null) return
        observeWindow(current.window.takeIf { it in 0 until Int.MAX_VALUE }, current.owner)
        if (field != null && field != current) invalidate("focused_editor_changed")
    }

    fun rejection(sessions: BubbleInputSessions, current: BubbleField<T>?, beforeQuery: Long? = null): String? {
        observeSession(sessions)
        observeField(current)
        val restartCount = sessions.target.restartCount
        if (beforeQuery != null && beforeQuery != restartCount) invalidate("input_restarted_during_query")
        return invalid ?: if ((field == null || current == null) && restartCount != session.restartCount) {
            "editor_unknown_after_restart"
        } else null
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
    /** Deletes [count] characters before the cursor. */
    fun deleteBefore(count: Int)
}
