package com.elewashy.nexa.feature.downloads.data.engine

import java.util.concurrent.atomic.AtomicLong

/**
 * Low-contention throughput and ETA tracker using an exponentially weighted moving average (EWMA).
 *
 * Hot-path workers perform only an [AtomicLong.addAndGet] and an uncontended [lastTickNanos]
 * check. Once per [tickIntervalNanos] (default 250 ms), the winning thread computes a synchronized
 * snapshot so UI speed and ETA stay smooth without torn reads or per-write lock contention.
 */
internal class DownloadSpeedTracker(
    private val tickIntervalNanos: Long = 250_000_000L,
    private val alpha: Double = 0.35,
) {
    private val totalTransferred = AtomicLong(0L)
    private val lastTickNanos = AtomicLong(0L)
    private val sampleLock = Any()

    private var windowStartNanos = 0L
    private var windowStartBytes = 0L
    private var ewmaBytesPerSecond = 0.0
    private var latestWindowBytesPerSecond = 0.0

    data class Snapshot(
        val totalBytes: Long,
        val speedBytesPerSecond: Long,
        val recentBytesPerSecond: Long,
        val etaSeconds: Long,
    )

    fun reset(initialBytes: Long = 0L, nowNanos: Long = System.nanoTime()) {
        val clamped = initialBytes.coerceAtLeast(0L)
        synchronized(sampleLock) {
            totalTransferred.set(clamped)
            // Arm the first tick immediately so UI/listeners see initial progress without waiting
            // 250 ms, while keeping windowStartNanos at nowNanos so EWMA only seeds after a
            // meaningful measurement window.
            lastTickNanos.set(nowNanos - tickIntervalNanos)
            windowStartNanos = nowNanos
            windowStartBytes = clamped
            ewmaBytesPerSecond = 0.0
            latestWindowBytesPerSecond = 0.0
        }
    }

    /** Records [deltaBytes] written to disk and returns a refreshed [Snapshot] if the tick elapsed. */
    fun recordAndMaybeSample(
        deltaBytes: Long,
        expectedTotalBytes: Long,
        nowNanos: Long = System.nanoTime(),
    ): Snapshot? {
        val currentTotal = totalTransferred.addAndGet(deltaBytes)
        val previousTick = lastTickNanos.get()
        if (nowNanos - previousTick < tickIntervalNanos) return null
        if (!lastTickNanos.compareAndSet(previousTick, nowNanos)) return null
        return synchronized(sampleLock) {
            val elapsedNanos = (nowNanos - windowStartNanos).coerceAtLeast(1L)
            if (elapsedNanos < MIN_SPEED_WINDOW_NANOS) {
                val speed = ewmaBytesPerSecond.toLong().coerceAtLeast(0L)
                val eta = if (expectedTotalBytes > 0L && speed > 0L) {
                    ((expectedTotalBytes - currentTotal).coerceAtLeast(0L)) / speed
                } else {
                    -1L
                }
                return@synchronized Snapshot(
                    totalBytes = currentTotal,
                    speedBytesPerSecond = speed,
                    recentBytesPerSecond = latestWindowBytesPerSecond.toLong().coerceAtLeast(0L),
                    etaSeconds = eta,
                )
            }
            val windowDelta = (currentTotal - windowStartBytes).coerceAtLeast(0L)
            val instantRate = windowDelta.toDouble() * 1_000_000_000.0 / elapsedNanos
            latestWindowBytesPerSecond = instantRate
            ewmaBytesPerSecond = if (ewmaBytesPerSecond <= 0.0) {
                instantRate
            } else {
                alpha * instantRate + (1.0 - alpha) * ewmaBytesPerSecond
            }
            windowStartNanos = nowNanos
            windowStartBytes = currentTotal

            val speed = ewmaBytesPerSecond.toLong().coerceAtLeast(0L)
            val eta = if (expectedTotalBytes > 0L && speed > 0L) {
                ((expectedTotalBytes - currentTotal).coerceAtLeast(0L)) / speed
            } else {
                -1L
            }
            Snapshot(
                totalBytes = currentTotal,
                speedBytesPerSecond = speed,
                recentBytesPerSecond = instantRate.toLong().coerceAtLeast(0L),
                etaSeconds = eta,
            )
        }
    }

    fun currentTotalBytes(): Long = totalTransferred.get()

    fun currentSmoothedSpeedBytesPerSecond(): Long = synchronized(sampleLock) {
        ewmaBytesPerSecond.toLong().coerceAtLeast(0L)
    }

    private companion object {
        const val MIN_SPEED_WINDOW_NANOS = 50_000_000L
    }
}
