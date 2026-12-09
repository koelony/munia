package dev.munia.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayJobDeadlineTest {
    @Test fun admissionCanExpireBeforeTheMainThreadProcessesItsTimer() {
        var now = 0L
        val job = RelayJobDeadline({ now }, 45_000L)
        now = 45_000L
        assertFalse(job.startSending())
        assertTrue(job.expire(RelayJobDeadline.Stage.CONNECTING))
        assertFalse(job.finish())
        assertTrue(job.ended)
    }

    @Test fun anAdmissionTimerCannotInterruptAnAdmittedRequest() {
        val job = RelayJobDeadline({ 0L }, 45_000L)
        assertTrue(job.startSending())
        assertFalse(job.expire(RelayJobDeadline.Stage.CONNECTING))
        assertTrue(job.finish())
        assertFalse(job.expire(RelayJobDeadline.Stage.SENDING))
        assertFalse(job.finish())
    }

    @Test fun aRequestTimeoutRejectsALateReply() {
        val job = RelayJobDeadline({ 0L }, 45_000L)
        assertTrue(job.startSending())
        assertTrue(job.expire(RelayJobDeadline.Stage.SENDING))
        assertFalse(job.finish())
        assertFalse(job.startSending())
    }
}
