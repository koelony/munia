package dev.munia.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudHostAvailabilityTest {
    @Test fun selectionCandidatesAreAssignedAndNotRevokedRegardlessOfLastHeartbeat() {
        assertTrue(isCloudHostCandidate("host", revoked = false))
        assertFalse(isCloudHostCandidate("client", revoked = false))
        assertFalse(isCloudHostCandidate("host", revoked = true))
    }

    private fun withServer(handler: (Int, java.net.Socket) -> Unit, test: (okhttp3.Request) -> Unit) {
        val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val workers = java.util.concurrent.Executors.newCachedThreadPool()
        workers.submit {
            var n = 0
            while (!server.isClosed) {
                val socket = server.accept()
                val index = ++n
                workers.submit {
                    socket.use {
                        val reader = it.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) { /* consume request headers */ }
                        handler(index, it)
                    }
                }
            }
        }
        try {
            test(okhttp3.Request.Builder().url("http://127.0.0.1:${server.localPort}/").build())
        } finally {
            server.close()
            workers.shutdownNow()
        }
    }

    private fun reply(socket: java.net.Socket, code: Int, body: String) {
        val headers = "HTTP/1.1 $code Test\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().write((headers + body).toByteArray())
    }

    @Test fun stalledFirstReadUsesAnotherConnection() {
        val ports = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            withServer({ index, exchange ->
                ports.add(exchange.port)
                if (index == 1) release.await(3, java.util.concurrent.TimeUnit.SECONDS)
                reply(exchange, 200, index.toString())
            }) { request ->
                val reply = readAccountGate(request)
                org.junit.Assert.assertEquals("2", reply.body)
                org.junit.Assert.assertEquals(2, ports.size)
                release.countDown()
            }
        } finally {
            release.countDown()
        }
    }

    @Test fun slowerFirstReadStillSucceedsIfSecondConnectionStalls() {
        withServer({ index, exchange ->
            Thread.sleep(if (index == 1) 3000 else 8000)
            reply(exchange, 200, index.toString())
        }) { request -> org.junit.Assert.assertEquals("1", readAccountGate(request).body) }
    }

    @Test fun unansweredReadsShareOneFiveSecondDeadline() {
        withServer({ _, _ -> Thread.sleep(10000) }) { request ->
            val start = System.nanoTime()
            val error = org.junit.Assert.assertThrows(RelayException::class.java) { readAccountGate(request) }
            val elapsed = (System.nanoTime() - start) / 1_000_000
            org.junit.Assert.assertEquals("account-offline", error.kind)
            assertTrue("Elapsed ${elapsed}ms", elapsed in 4700..5500)
        }
    }

    @Test fun explicitDenialAndConnectionRefusedReturnImmediately() {
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        withServer({ _, exchange ->
            attempts.incrementAndGet()
            reply(exchange, 401, "")
        }) { request ->
            org.junit.Assert.assertEquals(401, readAccountGate(request).status)
            org.junit.Assert.assertEquals(1, attempts.get())
        }
        val port = java.net.ServerSocket(0).use { it.localPort }
        val start = System.nanoTime()
        val error = org.junit.Assert.assertThrows(RelayException::class.java) {
            readAccountGate(okhttp3.Request.Builder().url("http://127.0.0.1:$port/").build())
        }
        org.junit.Assert.assertEquals("account-offline", error.kind)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 1200)
    }

    @Test fun throttleHeadersStopTheHedge() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        withServer({ _, exchange ->
            calls.incrementAndGet()
            exchange.getOutputStream().write(
                "HTTP/1.1 429 Busy\r\nRetry-After: 31\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(),
            )
        }) { request ->
            val answer = readAccountGate(request)
            org.junit.Assert.assertEquals(429, answer.status)
            org.junit.Assert.assertEquals("31", answer.retryAfter)
            org.junit.Assert.assertEquals(1, calls.get())
        }
    }

    @Test fun retryAfterAndExponentialFallbackShareABoundedBudget() {
        var now = 0L
        val backoff = AccountBackoff { now }
        for (ms in listOf(5000L, 10000L, 20000L, 40000L, 80000L, 160000L, 300000L, 300000L)) {
            backoff.limit(null)
            now += ms - 1
            assertTrue(backoff.blocked())
            now++
            assertFalse(backoff.blocked())
        }
        backoff.limit(42_000)
        now += 41_999
        assertTrue(backoff.blocked())
        now++
        assertFalse(backoff.blocked())
        backoff.success()
        backoff.limit(null)
        now += 5000
        assertFalse(backoff.blocked())
    }


    @Test fun everyHourSummarizesStatusesSeparatelyAndResetsTheCounters() {
        val counts = AccountRequestCounts()
        listOf(200, 401, 200).forEach { counts.record("DeviceService/List", it) }
        counts.record("AuthService/GetSession", 0)

        org.junit.Assert.assertEquals(
            "Koel Cloud API hour_summary window_ms=3600000 total=4 counts=AuthService/GetSession:0=1,DeviceService/List:200=2,DeviceService/List:401=1",
            counts.summarize(3_600_000),
        )
        org.junit.Assert.assertEquals(
            "Koel Cloud API hour_summary window_ms=3600000 total=0 counts=-",
            counts.summarize(3_600_000),
        )
        counts.record("DeviceService/List", 401)
        org.junit.Assert.assertEquals(
            "Koel Cloud API hour_summary window_ms=3600000 total=1 counts=DeviceService/List:401=1",
            counts.summarize(3_600_000),
        )
    }

}
