package com.elewashy.nexa.feature.downloads.data.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test

class BandwidthLimiterTest {
    @Test
    fun changingToUnlimitedReleasesAnExistingLowRateWait() = runTest {
        val limiter = BandwidthLimiter(initialBytesPerSecond = 1_024L)
        limiter.throttle(bytes = 1_024) // Reserves the next one-second slot.

        val waiting = async { limiter.throttle(bytes = 1_024) }
        delay(1)
        limiter.updateLimit(0L)

        withTimeout(250) { waiting.await() }
    }

    @Test
    fun raisingLimitMidWaitWakesSleepingWorkerPromptly() = runBlocking {
        val limiter = BandwidthLimiter(initialBytesPerSecond = 1_024L)
        limiter.throttle(bytes = 1_024) // Reserves 1 second ahead.

        val startMs = System.nanoTime() / 1_000_000L
        val waiter = async(Dispatchers.IO) { limiter.throttle(bytes = 1_024) }
        delay(20)
        limiter.updateLimit(1024L * 1024L) // 1 MiB/s -> should finish almost immediately.
        withTimeout(500) { waiter.await() }
        val elapsedMs = System.nanoTime() / 1_000_000L - startMs
        assertTrue("Expected fast wakeup after raising limit, elapsed=${elapsedMs}ms", elapsedMs < 300L)
    }

    @Test
    fun concurrentWorkersPaceNearConfiguredAggregateRate() = runBlocking {
        val rate = 512L * 1024L // 512 KiB/s
        val limiter = BandwidthLimiter(initialBytesPerSecond = rate)
        val startNanos = System.nanoTime()
        // 4 workers × 4 chunks × 16 KiB = 256 KiB (~500 ms at 512 KiB/s; last slot reserved ~468 ms)
        val jobs = List(4) {
            async(Dispatchers.IO) {
                repeat(4) { limiter.throttle(16 * 1024) }
            }
        }
        withTimeout(3_000) { jobs.awaitAll() }
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("Expected aggregate pacing >= 350ms, was ${elapsedMs}ms", elapsedMs >= 350L)
        assertTrue("Expected aggregate pacing < 1500ms, was ${elapsedMs}ms", elapsedMs < 1_500L)
    }

    @Test
    fun highRateLimitDeliversAccurateThroughputWithoutTimerOvershootLoss() = runBlocking {
        val rate = 10L * 1024L * 1024L // 10 MiB/s
        val limiter = BandwidthLimiter(initialBytesPerSecond = rate)
        val chunk = 128 * 1024
        val chunks = 64 // 8 MiB -> expected ~800 ms
        val startNanos = System.nanoTime()
        repeat(chunks) { limiter.throttleAfter(chunk) }
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0
        val achievedMiBs = (8.0 * 1000.0) / elapsedMs
        assertTrue(
            "Expected >= 9.0 MiB/s on 10 MiB/s cap, got ${"%.2f".format(achievedMiBs)} MiB/s (${elapsedMs}ms)",
            achievedMiBs >= 9.0,
        )
        assertTrue(
            "Expected <= 10.6 MiB/s on 10 MiB/s cap, got ${"%.2f".format(achievedMiBs)} MiB/s (${elapsedMs}ms)",
            achievedMiBs <= 10.6,
        )
    }
}
