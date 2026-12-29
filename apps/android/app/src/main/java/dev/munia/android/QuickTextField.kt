package dev.munia.android

import android.os.Handler
import java.util.concurrent.Executor

/** How the last write of a hold ended. */
internal enum class QuickTextEnd {
    /** The field holds exactly the final text. */
    WRITTEN,
    /** Quick text is in the field, but it was no longer safe to replace it. */
    KEPT,
    /** Nothing was ever written, so the normal delivery can run. */
    UNTOUCHED,
}

/**
 * The words of one hold inside the user's text field (plan `hold-to-talk`). It only ever deletes characters it
 * wrote itself: before each change it reads the text around the cursor and compares it with what it left there.
 * If the user typed, moved the cursor or changed field, it stops for good and the text stays as it is.
 *
 * Public methods run on the main thread. Editors are read on [worker], because they may answer slowly.
 */
internal class QuickTextField(
    private val main: Handler,
    private val worker: Executor,
    private val connection: () -> BubbleEditorConnection?,
    /** Why this is no longer the field where the hold started, or null. Gets the restart count of the last read. */
    private val rejection: (beforeQuery: Long?) -> String?,
    private val restarts: () -> Long,
    /** Whether the focused field shows these words, for when the cursor has moved away from them. */
    private val fieldShows: (String) -> Boolean,
    /** The field cannot take more quick text. */
    private val blocked: (reason: String) -> Unit,
) {
    private class Write(val words: String, val done: ((QuickTextEnd) -> Unit)? = null, val removing: Boolean = false)

    private var wanted: Write? = null
    private var busy = false
    private var stopped: String? = null
    /** Exactly what this hold has in the field now, with the spaces that join it to the text around it. */
    private var written = ""
    private var before: String? = null
    private var after = ""

    /** True when the field has, or is about to get, words of this hold. */
    val inUse: Boolean get() = stopped == null && (busy || wanted != null) || written.isNotEmpty()

    /** False once quick text has to show somewhere else. */
    val accepting: Boolean get() = stopped == null

    fun holds(words: String) = written.isNotEmpty() && written.trim() == words.trim()

    /** Replaces the quick text. Only the newest words count while a write is running. */
    fun show(words: String) = submit(Write(words))

    /** Writes the final words and reports whether the field really has them. */
    fun settle(words: String, done: (QuickTextEnd) -> Unit) = submit(Write(words, done))

    /** Leaves everything as it is. Nothing is read or written from now on. */
    fun close() {
        stopped = stopped ?: "closed"
        wanted = null
        busy = false
    }

    /** Takes the quick text out again, if that is still safe. */
    fun remove() {
        if (inUse) submit(Write("", removing = true))
    }

    private fun submit(write: Write) {
        if (stopped != null) {
            write.done?.invoke(endWithoutWriting(write.words))
            return
        }
        val waiting = wanted
        if (waiting != null && (waiting.removing || waiting.done != null && !write.removing)) return
        wanted = write
        next()
    }

    private fun next() {
        if (busy || wanted == null) return
        busy = true
        read(attempt = 0)
    }

    private fun read(attempt: Int) {
        if (stopped != null) return
        val reason = rejection(null)
        val editor = if (reason == null) connection() else null
        if (editor == null) return stop(reason ?: "connection_lost")
        val asked = restarts()
        val length = written.length
        worker.execute {
            val seen = runCatching { editor.getSurroundingText(length + CONTEXT, CONTEXT) }.getOrNull()
            main.post { change(seen, asked, attempt) }
        }
    }

    private fun change(seen: BubbleSurroundingText?, asked: Long, attempt: Int) {
        if (stopped != null) return
        if (seen == null) return stop("no_surrounding_text")
        if (!matches(seen)) {
            // An editor can answer before it has applied the last write.
            if (attempt < READ_RETRIES && written.isNotEmpty()) main.postDelayed({ read(attempt + 1) }, READ_RETRY_MS)
            else stop("text_or_selection_changed")
            return
        }
        val reason = rejection(asked)
        val editor = if (reason == null) connection() else null
        if (editor == null) return stop(reason ?: "connection_lost")
        val write = checkNotNull(wanted)
        wanted = null
        val text = spaced(write.words)
        val same = commonStart(written, text)
        val changed = runCatching {
            if (same < written.length) {
                // Ends the keyboard's composing text first. A deletion skips over composing text.
                editor.commitText("")
                editor.deleteBefore(written.length - same)
            }
            if (same < text.length) editor.commitText(text.substring(same))
        }
        if (changed.isFailure) {
            wanted = write
            return stop("commit_failed")
        }
        written = text
        if (write.done == null) {
            busy = false
            next()
        } else confirm(write, editor)
    }

    /** Some editors accept a write and drop it, so the final words are read back. */
    private fun confirm(write: Write, editor: BubbleEditorConnection) {
        if (written.isEmpty()) return finish(write, QuickTextEnd.WRITTEN)
        verifyEditorDelivery(main, worker, "bubble",
            active = { busy && stopped == null },
            sameEditor = { rejection(null) == null },
            read = { editor.getSurroundingText(written.length + CONTEXT, CONTEXT)?.let(::matches) },
        ) { result ->
            val there = result == EditorReadback.MATCH || fieldShows(written)
            finish(write, if (there) QuickTextEnd.WRITTEN else QuickTextEnd.KEPT)
        }
    }

    private fun finish(write: Write, end: QuickTextEnd) {
        busy = false
        write.done?.invoke(end)
        next()
    }

    private fun stop(reason: String) {
        stopped = reason
        busy = false
        val write = wanted
        wanted = null
        blocked(reason)
        write?.done?.invoke(endWithoutWriting(write.words))
    }

    private fun endWithoutWriting(words: String) = when {
        written.isEmpty() -> QuickTextEnd.UNTOUCHED
        holds(words) && fieldShows(written) -> QuickTextEnd.WRITTEN
        else -> QuickTextEnd.KEPT
    }

    private fun matches(seen: BubbleSurroundingText): Boolean {
        if (seen.start != seen.end || seen.start !in 0..seen.text.length) return false
        val left = seen.text.substring(0, seen.start)
        val right = seen.text.substring(seen.end)
        val start = before
        if (start == null) {
            // The first read decides where the words go and what surrounds them.
            before = left.takeLast(CONTEXT)
            after = right.take(CONTEXT)
            return true
        }
        return left.endsWith(start + written) && right.take(CONTEXT) == after
    }

    /** The words with the spaces they need between the text that was already there. */
    private fun spaced(words: String): String {
        if (words.isBlank()) return ""
        val left = before.orEmpty()
        return BubbleSurroundingText(left + after, left.length, left.length).space(words)
    }

    companion object {
        /** Characters compared on each side of the quick text. */
        private const val CONTEXT = 16
        private const val READ_RETRIES = 2
        private const val READ_RETRY_MS = 120L

        /** How many characters two texts share at the start, never ending inside a surrogate pair. */
        internal fun commonStart(one: String, two: String): Int {
            val same = one.commonPrefixWith(two).length
            return if (same > 0 && Character.isHighSurrogate(one[same - 1])) same - 1 else same
        }
    }
}
