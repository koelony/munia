package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class ConnectionChecksTest {
    private val first = HealthTarget(RelayDevice("10.0.0.1:47901", "a", "Cedar"))
    private val second = HealthTarget(RelayDevice("10.0.0.2:47901", "b", "Juniper"))
    private val down = HostHealth(failure = RelayFailure.UNREACHABLE)

    private class Clock {
        data class Task(val at: Long, val action: () -> Unit)
        var time = 0L
        val queue = mutableListOf<Task>()
        fun later(delay: Long, action: () -> Unit): () -> Unit {
            val task = Task(time + delay, action)
            queue.add(task)
            return { queue.remove(task) }
        }
        fun advance(by: Long) {
            val end = time + by
            while (true) {
                val next = queue.minByOrNull(Task::at)?.takeIf { it.at <= end } ?: break
                queue.remove(next)
                time = next.at
                next.action()
            }
            time = end
        }
    }

    private class Attempt(val target: HealthTarget, val reply: (HostHealth?) -> Unit) {
        var cancelled = false
    }

    private val clock = Clock()
    private val attempts = mutableListOf<Attempt>()
    private var result: HostHealth? = null
    private val checks = ConnectionChecks({ clock.time }, clock::later, { target, budget, done ->
        assertEquals(2_800L, budget)
        val attempt = Attempt(target, done)
        attempts.add(attempt)
        val cancel: () -> Unit = { attempt.cancelled = true }
        cancel
    }) { _, health -> result = health }

    @Test fun visibleChecksUseRecentSharedResultsAndStopWhenHidden() {
        checks.update(first)
        clock.advance(60_000)
        assertTrue(attempts.isEmpty())
        checks.setVisible(true)
        clock.advance(0)
        attempts.single().reply(HostHealth())
        checks.setVisible(false)
        clock.advance(29_000)
        checks.setVisible(true)
        assertEquals(HostHealth(), result)
        clock.advance(999)
        assertEquals(1, attempts.size)
        clock.advance(1)
        assertEquals(2, attempts.size)
        checks.setVisible(false)
        assertTrue(attempts.last().cancelled)
        clock.advance(60_000)
        assertEquals(2, attempts.size)
    }

    @Test fun retriesOnceBeforeShowingFailureAndRecoversInFiveSeconds() {
        checks.update(first)
        checks.setVisible(true)
        clock.advance(0)
        attempts.single().reply(down)
        assertNull(result)
        assertEquals(2, attempts.size)
        attempts.last().reply(down)
        assertEquals(down, result)
        clock.advance(4_999)
        assertEquals(2, attempts.size)
        clock.advance(1)
        attempts.last().reply(HostHealth())
        assertEquals(HostHealth(), result)
    }

    @Test fun anExternallyCancelledAttemptRestartsWithoutChangingTheCurrentResult() {
        checks.update(first)
        checks.setVisible(true)
        clock.advance(0)
        attempts.single().reply(HostHealth(speech = ServiceHealth.DOWN))
        clock.advance(5_000)
        attempts.last().reply(null)
        assertEquals(HostHealth(speech = ServiceHealth.DOWN), result)
        clock.advance(0)
        assertEquals(3, attempts.size)
        attempts.last().reply(HostHealth())
        assertEquals(HostHealth(), result)
    }

    @Test fun reopeningABlockedSurfaceImmediatelyRechecksWithoutDuplicatingAnActiveAttempt() {
        checks.update(first)
        checks.setVisible(true)
        clock.advance(0)
        attempts.single().reply(HostHealth(speech = ServiceHealth.DOWN))
        checks.setVisible(false)
        checks.setVisible(true)
        checks.refreshBlocked()
        clock.advance(0)
        assertEquals(2, attempts.size)
        checks.refreshBlocked()
        clock.advance(0)
        assertEquals(2, attempts.size)
        attempts.last().reply(HostHealth())
        assertEquals(HostHealth(), result)
    }

    @Test fun suppressesChecksDuringVoiceAndIgnoresStaleHostAndNetworkResults() {
        checks.update(first)
        checks.setVisible(true)
        clock.advance(0)
        val oldHost = attempts.single()
        checks.setBusy(true)
        assertTrue(oldHost.cancelled)
        checks.update(second)
        clock.advance(70_000)
        oldHost.reply(down)
        assertNull(result)
        assertEquals(1, attempts.size)
        checks.setBusy(false)
        clock.advance(0)
        val oldNetwork = attempts.last()
        assertEquals(second, oldNetwork.target)
        checks.update(second, networkChanged = true)
        assertTrue(oldNetwork.cancelled)
        oldNetwork.reply(down)
        assertNull(result)
        clock.advance(0)
        assertEquals(3, attempts.size)
    }

    @Test fun speechAndPolishSuccessClearOnlyTheirOwnServiceAndLocalProblemsDoNotProbe() {
        checks.update(HealthTarget(first.device, problem = "No network"))
        checks.setVisible(true)
        clock.advance(0)
        assertTrue(attempts.isEmpty())
        checks.update(first)
        clock.advance(0)
        attempts.single().reply(HostHealth(speech = ServiceHealth.DOWN, polish = ServiceHealth.DOWN))
        checks.report(first) { it.copy(speech = ServiceHealth.OK) }
        assertEquals(HostHealth(speech = ServiceHealth.OK, polish = ServiceHealth.DOWN), result)
        checks.report(first) { it.copy(polish = ServiceHealth.OK) }
        assertEquals(HostHealth(speech = ServiceHealth.OK, polish = ServiceHealth.OK), result)
    }
    @Test fun bubbleTapChecksOnceAndSharesRecoveryWithoutPolling() {
        checks.update(first)
        assertTrue(checks.requestOnTap())
        clock.advance(0)
        attempts.single().reply(down)
        assertNull(checks.notice())
        attempts.last().reply(down)
        assertTrue(checks.notice()!!.error)
        assertFalse(checks.requestOnTap())
        clock.advance(35_000)
        assertEquals(2, attempts.size)
        assertTrue(checks.requestOnTap())
        clock.advance(0)
        attempts.last().reply(HostHealth(polish = ServiceHealth.DOWN))
        assertFalse(checks.notice()!!.error)
        clock.advance(35_000)
        assertEquals(3, attempts.size)
    }

    @Test fun bubbleTapWithALocalProblemDoesNotProbeAndVoiceCancelsAnOutstandingTapCheck() {
        checks.update(first.copy(problem = "No network connection"))
        assertTrue(checks.notice()!!.error)
        assertFalse(checks.requestOnTap())
        checks.update(first)
        assertTrue(checks.requestOnTap())
        clock.advance(0)
        val tapCheck = attempts.single()
        checks.setBusy(true)
        assertTrue(tapCheck.cancelled)
        assertFalse(checks.requestOnTap())
        tapCheck.reply(down)
        assertNull(checks.notice())
        checks.setBusy(false)
        clock.advance(60_000)
        assertEquals(1, attempts.size)
    }

    @Test fun visibleScreenJoinsAnInFlightTapCheck() {
        checks.update(first)
        assertTrue(checks.requestOnTap())
        clock.advance(0)
        checks.setVisible(true)
        clock.advance(0)
        assertEquals(1, attempts.size)
        attempts.single().reply(HostHealth())
        assertEquals(HostHealth(), result)
    }

}
