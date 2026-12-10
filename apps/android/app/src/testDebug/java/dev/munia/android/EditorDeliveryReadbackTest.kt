package dev.munia.android

import android.os.Handler
import android.os.Looper
import java.time.Duration
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class EditorDeliveryReadbackTest {
    private val main = Handler(Looper.getMainLooper())
    private val clock = shadowOf(Looper.getMainLooper())
    private val work = ArrayDeque<Runnable>()
    private val worker = Executor { work.addLast(it) }
    private var outcome: EditorReadback? = null
    private var sameEditor = true

    private fun verify(vararg replies: Boolean?) {
        val reads = replies.iterator()
        verifyEditorDelivery(main, worker, "bubble", active = { true }, sameEditor = { sameEditor },
            read = { reads.next() }, done = { outcome = it })
    }

    private fun read() {
        work.removeFirst().run()
        clock.idle()
    }

    @Test fun matchingReplyFinishesWithoutASecondRead() {
        verify(true)
        read()
        clock.idleFor(Duration.ofMillis(500))
        assertEquals(EditorReadback.MATCH, outcome)
        assertEquals(0, work.size)
    }

    @Test fun mismatchCanConfirmOnDelayedReadback() {
        verify(false, true)
        read()
        clock.idleFor(Duration.ofMillis(199))
        assertNull(outcome)
        assertEquals(0, work.size)
        clock.idleFor(Duration.ofMillis(1))
        read()
        assertEquals(EditorReadback.MATCH, outcome)
    }

    @Test fun twoMissingRepliesStayUnverifiedAndTwoMismatchesStayDifferent() {
        for ((reply, expected) in listOf(null to EditorReadback.MISSING, false to EditorReadback.DIFFERENT)) {
            verify(reply, reply)
            read()
            clock.idleFor(Duration.ofMillis(200))
            read()
            assertEquals(expected, outcome)
        }
    }

    @Test fun editorChangeStopsVerificationWithoutPollingADifferentEditor() {
        verify(null)
        read()
        sameEditor = false
        clock.idleFor(Duration.ofMillis(200))
        assertEquals(EditorReadback.EDITOR_CHANGED, outcome)
        assertEquals(0, work.size)
    }

    @Test fun missingWorkerReplyIsBoundedAndLateSuccessIsIgnored() {
        verify(true)
        clock.idleFor(Duration.ofMillis(500))
        assertEquals(EditorReadback.TIMEOUT, outcome)
        read()
        assertEquals(EditorReadback.TIMEOUT, outcome)
    }
}
