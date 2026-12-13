package dev.munia.android

import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run with MUNIA_BENCH_ADMISSION=1 and :app:testDebugUnitTest --tests '*AdmissionBenchmark' --rerun. */
class AdmissionBenchmark {
    @Test fun denialWhileHostIsRefreshing() {
        assumeTrue(System.getenv("MUNIA_BENCH_ADMISSION") == "1")
        repeat(14) { run ->
            var attempts = 0
            var checks = 0
            val start = System.nanoTime()
            val elapsed = { (System.nanoTime() - start) / 1_000_000L }
            val handle = openAccountHost(false, {}, {
                attempts++
                if (elapsed() < 1_000) throw RelayException("not-approved: fixture")
                42L
            }, now = elapsed, validateSelection = {
                checks++
                Thread.sleep(400)
            })
            val ms = elapsed()
            check(handle == 42L && attempts == 2 && checks == 1)
            if (run >= 2) println("sample admission $ms")
        }
    }
}
