package com.elewashy.nexa.feature.downloads.data.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadSpeedTrackerTest {
    private val ms = 1_000_000L

    @Test
    fun `first write emits immediate progress without seeding EWMA from sub-50ms burst`() {
        val tracker = DownloadSpeedTracker(tickIntervalNanos = 250 * ms, alpha = 0.35)
        val t0 = 10_000L * ms
        tracker.reset(initialBytes = 0L, nowNanos = t0)

        // Write after 2 ms: emits totalBytes immediately, speed remains 0 until window >= 50 ms
        val first = tracker.recordAndMaybeSample(128 * 1024L, expectedTotalBytes = 1024 * 1024L, nowNanos = t0 + 2 * ms)
        assertNotNull(first)
        assertEquals(128 * 1024L, first!!.totalBytes)
        assertEquals(0L, first.speedBytesPerSecond)
        assertEquals(-1L, first.etaSeconds)

        // Inside 250 ms tick window: returns null
        assertNull(tracker.recordAndMaybeSample(128 * 1024L, expectedTotalBytes = 1024 * 1024L, nowNanos = t0 + 100 * ms))

        // At 252 ms: seeds EWMA using total bytes since t0 (256 KiB + 256 KiB = 512 KiB over 0.252s ≈ 2.03 MiB/s)
        val second = tracker.recordAndMaybeSample(256 * 1024L, expectedTotalBytes = 2048 * 1024L, nowNanos = t0 + 252 * ms)
        assertNotNull(second)
        assertEquals(512 * 1024L, second!!.totalBytes)
        assertTrue("Speed should be ~2 MiB/s (was ${second.speedBytesPerSecond})", second.speedBytesPerSecond in 1_800_000L..2_300_000L)
        assertTrue("ETA should be positive (was ${second.etaSeconds})", second.etaSeconds >= 0L)
    }

    @Test
    fun `EWMA smooths transient throughput spikes and resets cleanly`() {
        val tracker = DownloadSpeedTracker(tickIntervalNanos = 250 * ms, alpha = 0.35)
        var now = 1_000L * ms
        tracker.reset(0L, nowNanos = now)

        // Advance past immediate first-tick gate, then feed steady 1 MiB/s (256 KiB per 250 ms)
        now += 250 * ms
        val s1 = tracker.recordAndMaybeSample(256 * 1024L, expectedTotalBytes = 10L * 1024 * 1024, nowNanos = now)!!
        val steadyRate = s1.speedBytesPerSecond // ~1,048,576 B/s

        // Sudden 4x spike (1 MiB in 250 ms = 4 MiB/s) should be damped by alpha = 0.35
        now += 250 * ms
        val s2 = tracker.recordAndMaybeSample(1024 * 1024L, expectedTotalBytes = 10L * 1024 * 1024, nowNanos = now)!!
        assertTrue(
            "Smoothed speed (${s2.speedBytesPerSecond}) must be strictly between steady ($steadyRate) and spike (${s2.recentBytesPerSecond})",
            s2.speedBytesPerSecond in (steadyRate + 1)..(s2.recentBytesPerSecond - 1),
        )

        tracker.reset(initialBytes = 500L, nowNanos = now)
        assertEquals(500L, tracker.currentTotalBytes())
        assertEquals(0L, tracker.currentSmoothedSpeedBytesPerSecond())
    }
}
