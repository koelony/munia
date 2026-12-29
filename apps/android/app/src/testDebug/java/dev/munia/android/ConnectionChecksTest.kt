package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], qualifiers = "en")
class ConnectionChecksTest {
    private val context get() = org.robolectric.RuntimeEnvironment.getApplication()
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

    private class Attempt(val target: HealthTarget, val connect: Boolean, val reply: (HostHealth?) -> Unit) {
        var cancelled = false
    }

    private val clock = Clock()
    private val attempts = mutableListOf<Attempt>()
    private var result: HostHealth? = null
    private val checks = ConnectionChecks({ clock.time }, clock::later, { target, budget, connect, done ->
        assertEquals(if (connect) 10_000L else 2_800L, budget)
        val attempt = Attempt(target, connect, done)
        attempts.add(attempt)
        val cancel: () -> Unit = { attempt.cancelled = true }
        cancel
    }) { _, health -> result = health }

    @Test fun dictionaryPermissionDoesNotCarryOverToAnotherHostOrSession() {
        checks.update(first)
        checks.setVisible(true)
        clock.advance(0)
        assertNull(checks.dictionarySupport(first))
        attempts.single().reply(HostHealth(dictionary = true))
        assertEquals(true, checks.dictionarySupport(first))
        assertNull(checks.dictionarySupport(second))
        assertNull(checks.dictionarySupport(first.copy(accountSession = "another-session")))
        checks.update(second)
        assertNull(checks.dictionarySupport(first))
        clock.advance(0)
        attempts.last().reply(HostHealth(dictionary = false))
        assertEquals(false, checks.dictionarySupport(second))
    }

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
        checks.update(HealthTarget(first.device, problem = R.string.health_offline))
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
    @Test fun explicitRetryShowsConnectingAndSharesRecoveryWithoutPolling() {
        checks.update(first)
        checks.retry()
        assertEquals("Connecting to Cedar…", checks.notice(context)?.title)
        clock.advance(0)
        attempts.single().reply(down)
        attempts.last().reply(down)
        assertEquals("Can't reach Cedar", checks.notice(context)?.title)
        assertEquals(true, checks.notice(context)?.retry)
        assertEquals(false, checks.notice(context)?.needsSetup)
        clock.advance(35_000)
        assertEquals(2, attempts.size)
        checks.retry()
        checks.retry()
        clock.advance(0)
        attempts.last().reply(HostHealth())
        assertNull(checks.notice(context))
        clock.advance(35_000)
        assertEquals(3, attempts.size)
    }

    @Test fun aCloudNetworkChangeDoesNotTurnAPassiveCheckIntoAnExplicitDial() {
        val cloud = first.copy(accountSession = "fixture")
        checks.update(cloud)
        checks.setVisible(true)
        clock.advance(0)
        val passive = attempts.single()
        assertFalse(passive.connect)
        checks.update(cloud, networkChanged = true)
        assertFalse(passive.cancelled)
        checks.retry()
        assertTrue(passive.cancelled)
        clock.advance(0)
        assertTrue(attempts.last().connect)
    }

    @Test fun anOfflineNoticeShowsTheRemainingRoundedCheckInterval() {
        val cloud = first.copy(accountSession = "fixture")
        val notice = healthNotice(context, cloud, down, nextCheck = 120_000, now = 58_000)
        assertEquals("Host device offline", notice?.title)
        assertEquals("Next check in 2 min.", notice?.advice)
        assertEquals(true, notice?.retry)
    }

    @Test fun retryAndNetworkChangesDialButRoutineChecksOnlyAskAnOpenConnection() {
        checks.update(first)
        checks.setVisible(true)
        clock.advance(0)
        assertFalse(attempts.single().connect)
        attempts.last().reply(down)
        assertFalse(attempts.last().connect)
        attempts.last().reply(down)
        clock.advance(5_000)
        assertFalse(attempts.last().connect)
        attempts.last().reply(down)
        attempts.last().reply(down)
        // A dropped cloud session is only redialled when the person asks for it.
        checks.retry()
        clock.advance(0)
        assertTrue(attempts.last().connect)
        attempts.last().reply(down)
        assertTrue(attempts.last().connect)
        attempts.last().reply(HostHealth())
        clock.advance(30_000)
        assertFalse(attempts.last().connect)
        attempts.last().reply(HostHealth())
        checks.update(first, networkChanged = true)
        clock.advance(0)
        assertTrue(attempts.last().connect)
        attempts.last().reply(HostHealth())
        clock.advance(30_000)
        assertFalse(attempts.last().connect)
    }

    @Test fun noNetworkKeepsAHostSelectableAndVoiceCancelsAnOutstandingRetry() {
        checks.update(first.copy(problem = R.string.health_offline))
        assertEquals("Can't reach Cedar", checks.notice(context)?.title)
        assertEquals(false, checks.notice(context)?.needsSetup)
        checks.retry()
        clock.advance(0)
        assertTrue(attempts.isEmpty())
        checks.update(first)
        checks.retry()
        clock.advance(0)
        val check = attempts.single()
        checks.setBusy(true)
        assertTrue(check.cancelled)
        checks.retry()
        check.reply(down)
        assertEquals("Connecting to Cedar…", checks.notice(context)?.title)
        checks.setBusy(false)
        clock.advance(60_000)
        assertEquals(1, attempts.size)
    }

    @Test fun visibleScreenJoinsAnInFlightRetry() {
        checks.update(first)
        checks.retry()
        clock.advance(0)
        checks.setVisible(true)
        clock.advance(0)
        assertEquals(1, attempts.size)
        attempts.single().reply(HostHealth())
        assertEquals(HostHealth(), result)
    }
}
