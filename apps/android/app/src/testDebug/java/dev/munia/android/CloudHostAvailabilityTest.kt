package dev.munia.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudHostAvailabilityTest {
    @Test fun onlyReadyOnlineHostsAppearInSettings() {
        val now = 1_000L
        assertTrue(isAvailableCloudHost("host", revoked = false, ready = true, seen = now - 59, now = now))
        assertFalse(isAvailableCloudHost("host", revoked = false, ready = true, seen = now - 60, now = now))
        assertFalse(isAvailableCloudHost("client", revoked = false, ready = true, seen = now, now = now))
        assertFalse(isAvailableCloudHost("host", revoked = true, ready = true, seen = now, now = now))
        assertFalse(isAvailableCloudHost("host", revoked = false, ready = false, seen = now, now = now))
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
        withServer({ _, exchange -> reply(exchange, 401, "") }) { request ->
            org.junit.Assert.assertEquals(401, readAccountGate(request).status)
        }
        val port = java.net.ServerSocket(0).use { it.localPort }
        val start = System.nanoTime()
        val error = org.junit.Assert.assertThrows(RelayException::class.java) {
            readAccountGate(okhttp3.Request.Builder().url("http://127.0.0.1:$port/").build())
        }
        org.junit.Assert.assertEquals("account-offline", error.kind)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 1200)
    }
}
