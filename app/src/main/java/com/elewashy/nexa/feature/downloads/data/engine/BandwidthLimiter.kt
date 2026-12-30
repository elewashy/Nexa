package com.elewashy.nexa.feature.downloads.data.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
            nextAvailableNanos = if (sanitized == 0L) 0L else System.nanoTime()
            previousSignal = limitChangedSignal
            limitChangedSignal = CompletableDeferred()
        }
        previousSignal.complete(Unit)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun throttle(bytes: Int) = pace(bytes, waitForSlotEnd = false)

    /**
     * Post-write pacing variant: reserves the transmission window for [bytes] that were just
     * written and waits until the end of that window before the caller reads the next chunk.
     * Eliminates initial burst overshoot while ensuring pause/cancel during sleep never discards
     * bytes already read from the socket.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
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
                val ahead = nextAvailableNanos - now
                if (ahead > MAX_RESERVE_AHEAD_NANOS) {
                    // Queue is already backed up far ahead; wait briefly without over-committing
                    // future slots so cancelled workers do not strand bandwidth.
                    waitNanos = ahead.coerceAtMost(LIMIT_RECHECK_NANOS)
                    observedGen = generation
                    signal = limitChangedSignal
                } else {
                    val slotStart = max(now, nextAvailableNanos)
                    val duration = (bytes.toDouble() * NANOS_PER_SECOND / limit)
                        .toLong()
                        .coerceAtLeast(1L)
                    val slotEnd = slotStart + duration
                    nextAvailableNanos = slotEnd
                    val targetNanos = if (waitForSlotEnd) slotEnd else slotStart
                    waitNanos = (targetNanos - now).coerceAtLeast(0L)
                    reserved = true
                    if (waitNanos > 0L) {
                        observedGen = generation
                        signal = limitChangedSignal
                    }
                }
            }

            if (waitNanos <= 0L) return

            val waitMs = ((waitNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
                .coerceAtLeast(1L)
            val wakeSignal = signal!!
            select<Unit> {
                wakeSignal.onAwait { }
                onTimeout(waitMs) { }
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
    }
}
