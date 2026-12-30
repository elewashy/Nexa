package com.elewashy.nexa.feature.downloads.data.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlin.math.max

/**
 * Aggregate, process-local byte-rate limiter shared by every segment and download.
 *
 * Uses a staggered virtual-clock (GCRA) reservation under a short synchronized critical section
 * and suspends *outside* the lock, so concurrent workers neither serialize behind a held `Mutex`
 * nor wake simultaneously in a thundering herd. Updating the limit wakes sleeping workers
 * immediately via a generation signal.
 */
class BandwidthLimiter(initialBytesPerSecond: Long = 0L) {
    private val lock = Any()
    @Volatile private var bytesPerSecond = initialBytesPerSecond.coerceAtLeast(0L)
    private var nextAvailableNanos = 0L
    private var generation = 0L
    @Volatile private var limitChangedSignal = CompletableDeferred<Unit>()

    val isLimited: Boolean get() = bytesPerSecond > 0L
    val currentLimitBytesPerSecond: Long get() = bytesPerSecond

    fun updateLimit(value: Long) {
        val sanitized = value.coerceAtLeast(0L)
        val previousSignal: CompletableDeferred<Unit>
        synchronized(lock) {
            if (bytesPerSecond == sanitized) return
            bytesPerSecond = sanitized
            generation++
            nextAvailableNanos = 0L
            previousSignal = limitChangedSignal
            limitChangedSignal = CompletableDeferred()
        }
        previousSignal.complete(Unit)
    }

    suspend fun throttle(bytes: Int) = pace(bytes, waitForSlotEnd = false)

    /**
     * Post-write pacing variant: reserves the transmission window for [bytes] that were just
     * written and waits until the end of that window before the caller reads the next chunk.
     * Eliminates initial burst overshoot while ensuring pause/cancel during sleep never discards
     * bytes already read from the socket.
     */
    internal suspend fun throttleAfter(bytes: Int) = pace(bytes, waitForSlotEnd = true)

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun pace(bytes: Int, waitForSlotEnd: Boolean) {
        if (bytes <= 0 || bytesPerSecond <= 0L) return
        while (true) {
            var waitNanos = 0L
            var reserved = false
            var observedGen = 0L
            var signal: CompletableDeferred<Unit>? = null

            synchronized(lock) {
                val limit = bytesPerSecond
                if (limit <= 0L) {
                    nextAvailableNanos = 0L
                    return
                }
                val now = System.nanoTime()
                val ahead = if (nextAvailableNanos == 0L) 0L else nextAvailableNanos - now
                if (ahead > MAX_RESERVE_AHEAD_NANOS) {
                    // Queue is already backed up far ahead; wait briefly without over-committing
                    // future slots so cancelled workers do not strand bandwidth.
                    waitNanos = ahead.coerceAtMost(LIMIT_RECHECK_NANOS)
                    observedGen = generation
                    signal = limitChangedSignal
                } else {
                    // Allow up to MAX_TIMER_SLACK_NANOS of catch-up so OS timer wakeup overshoot
                    // does not permanently under-deliver high rate limits (e.g. 10 MiB/s), while
                    // keeping initial starts (nextAvailableNanos == 0) burst-free.
                    val slotStart = if (nextAvailableNanos == 0L) {
                        now
                    } else {
                        max(now - MAX_TIMER_SLACK_NANOS, nextAvailableNanos)
                    }
                    val duration = (bytes.toDouble() * NANOS_PER_SECOND / limit)
                        .toLong()
                        .coerceAtLeast(1L)
                    val slotEnd = slotStart + duration
                    nextAvailableNanos = slotEnd
                    val targetNanos = if (waitForSlotEnd) slotEnd else slotStart
                    waitNanos = (targetNanos - now).coerceAtLeast(0L)
                    reserved = true
                    if (waitNanos >= NANOS_PER_MILLISECOND) {
                        observedGen = generation
                        signal = limitChangedSignal
                    }
                }
            }

            // Sub-millisecond remainders stay accounted in nextAvailableNanos and carry into
            // the next batch instead of rounding up to an extra 1 ms OS sleep per chunk.
            val waitMs = waitNanos / NANOS_PER_MILLISECOND
            if (waitMs <= 0L) return

            if (waitMs <= DIRECT_DELAY_THRESHOLD_MS) {
                // Short sleeps avoid SelectImplementation/TimeoutCancellationException allocations
                // (~1.2-7.2 KiB per chunk) while still reacting to cancellation immediately and
                // to live limit updates within <= 100 ms.
                delay(waitMs)
            } else {
                val wakeSignal = signal!!
                select<Unit> {
                    wakeSignal.onAwait { }
                    onTimeout(waitMs) { }
                }
            }

            if (reserved) {
                val limitChanged = synchronized(lock) { generation != observedGen }
                if (!limitChanged || bytesPerSecond <= 0L) return
                // Limit was updated mid-sleep to a new positive rate; re-evaluate cleanly.
            }
        }
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000.0
        const val NANOS_PER_MILLISECOND = 1_000_000L
        const val LIMIT_RECHECK_NANOS = 100_000_000L
        const val MAX_RESERVE_AHEAD_NANOS = 250_000_000L
        const val MAX_TIMER_SLACK_NANOS = 10_000_000L
        const val DIRECT_DELAY_THRESHOLD_MS = 100L
    }
}
