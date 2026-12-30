package com.elewashy.nexa.feature.downloads.data.engine

import com.elewashy.nexa.core.network.awaitResponse
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.EOFException
import java.nio.ByteBuffer
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.coroutineContext

/** Primitive callback avoiding boxed `Long` allocations on every 128 KiB batch. */
internal fun interface ProgressSink {
    fun onProgress(deltaBytes: Long, nowNanos: Long)
}

/** One fixed, disjoint range; progress is published only after a complete disk write. */
internal class SegmentDownloader(
    private val client: OkHttpClient,
    private val item: DownloadItem,
    private val segment: DownloadSegment,
    private val writer: SegmentFileWriter,
    private val limiter: BandwidthLimiter,
    private val stateLock: Any,
    private val onProgress: ProgressSink,
    private val calls: MutableSet<Call>,
    private val bufferSize: Int = DEFAULT_BUFFER_BYTES,
    private val retryBaseDelayMillis: Long = DEFAULT_RETRY_BASE_DELAY_MILLIS,
    private val onRangeConfirmed: () -> Unit = {},
    private val bufferPool: DownloadBufferPool? = null,
    private val onServerThrottle: (Long?) -> Unit = {},
    private val shouldYieldOnThrottle: () -> Boolean = { false },
    private val onProtocolDetected: (okhttp3.Protocol) -> Unit = {},
    private val allowAsyncCommit: Boolean = false,
    private val allowRangeRetry: Boolean = true,
    private val onFullResponseOnRange: (suspend (StreamParkingScope, ByteBuffer) -> FullResponseOutcome)? = null,
    private val softPauseSignal: SoftPauseSignal? = null,
) {
    suspend fun download(
        initialResponse: Response? = null,
        deadlineNanos: Long = Long.MAX_VALUE,
        sharedBuffer: ByteBuffer? = null,
    ) {
        if (sharedBuffer != null) {
            runWithBuffer(initialResponse, deadlineNanos, sharedBuffer)
        } else if (bufferPool != null) {
            bufferPool.useBuffer { pooled -> runWithBuffer(initialResponse, deadlineNanos, pooled) }
        } else {
            val directBuffer = ByteBuffer.allocateDirect(bufferSize.coerceAtLeast(MIN_BUFFER_BYTES))
            runWithBuffer(initialResponse, deadlineNanos, directBuffer)
        }
    }

    private suspend fun runWithBuffer(
        initialResponse: Response?,
        deadlineNanos: Long,
        directBuffer: ByteBuffer,
    ) {
        var first = initialResponse
        var attempt = 0
        // Consecutive failures reset once the segment makes meaningful progress, so a long
        // transfer on a flaky link is not abandoned after five total interruptions.
        var lastFailureOffset = segment.currentOffset
        while (true) {
            coroutineContext.ensureActive()
            try {
                if (first != null) {
                    val response = first
                    first = null
                    stream(response, directBuffer, deadlineNanos)
                } else {
                    val offset = segment.currentOffset
                    val currentEnd = segment.endByte
                    if (currentEnd != Long.MAX_VALUE && offset > currentEnd) break
                    if (item.metadata.validator == null) throw UnsafeResumeException("Cannot resume without a resource validator")
                    var restartedFullStream = false
                    if (onFullResponseOnRange != null) {
                        withManagedCallResponse(
                            call = client.newCall(DownloadHttp.request(item, offset, currentEnd)),
                            existingResponse = null,
                            calls = calls,
                        ) { streamScope ->
                            val response = streamScope.response
                            if (DownloadHttp.isSameRepresentationFullResponse(response, item.totalBytes, item.metadata.validator)) {
                                when (onFullResponseOnRange.invoke(streamScope, directBuffer)) {
                                    FullResponseOutcome.HANDLED -> {
                                        restartedFullStream = true
                                        return@withManagedCallResponse
                                    }
                                    FullResponseOutcome.CLAIMED_BY_OTHER -> throw FullRestartClaimedException()
                                    FullResponseOutcome.REJECT -> Unit
                                }
                            }
                            DownloadHttp.validate(response, offset, currentEnd, item.totalBytes, item.metadata.validator)
                            onProtocolDetected(response.protocol)
                            onRangeConfirmed()
                            stream(response, directBuffer, deadlineNanos)
                        }
                    } else {
                        withDownloadResponse(client, DownloadHttp.request(item, offset, currentEnd), calls) { response ->
                            DownloadHttp.validate(response, offset, currentEnd, item.totalBytes, item.metadata.validator)
                            onProtocolDetected(response.protocol)
                            onRangeConfirmed()
                            stream(response, directBuffer, deadlineNanos)
                        }
                    }
                    if (restartedFullStream) return
                }
                synchronized(stateLock) { segment.status = SegmentStatus.COMPLETED }
                // Non-probe completed segments will never hash more bytes; cache their final
                // checksum and release the native BLAKE3 handle immediately.
                if (deadlineNanos == Long.MAX_VALUE) {
                    segment.close()
                }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: ThrottleYieldException) {
                throw e
            } catch (e: FullRestartClaimedException) {
                throw e
            } catch (e: StreamParkedException) {
                throw e
            } catch (e: UnsafeResumeException) {
                throw e
            } catch (e: HttpDownloadException) {
                if (e.isServerThrottle) {
                    val retryAfterMs = DownloadHttp.parseRetryAfterMs(e.retryAfter)
                    onServerThrottle(retryAfterMs)
                    if (segment.downloadedBytes == 0L && shouldYieldOnThrottle()) {
                        throw ThrottleYieldException()
                    }
                }
                if (!e.retryable) throw e
                val offsetNow = segment.currentOffset
                if (offsetNow - lastFailureOffset >= RETRY_PROGRESS_RESET_BYTES) attempt = 0
                lastFailureOffset = offsetNow
                if (attempt >= MAX_ATTEMPTS - 1) throw e
                delay(retryDelayMillis(attempt, e.retryAfter))
            } catch (e: java.io.IOException) {
                if (DownloadHttp.isStorageExhausted(e)) throw e
                if (!allowRangeRetry || item.metadata.validator == null || item.totalBytes < 0) throw e
                val offsetNow = segment.currentOffset
                if (offsetNow - lastFailureOffset >= RETRY_PROGRESS_RESET_BYTES) attempt = 0
                lastFailureOffset = offsetNow
                if (attempt >= MAX_ATTEMPTS - 1) throw e
                delay(retryDelayMillis(attempt, null))
            }
            attempt++
        }
        synchronized(stateLock) { segment.status = SegmentStatus.COMPLETED }
        if (deadlineNanos == Long.MAX_VALUE) {
            segment.close()
        }
    }

    private suspend fun stream(response: Response, buffer: ByteBuffer, deadlineNanos: Long) {
        DownloadHttp.checkStatus(response)
        DownloadHttp.checkEncoding(response)
        synchronized(stateLock) { segment.status = SegmentStatus.DOWNLOADING }
        val currentJob = coroutineContext[Job]
        val startNanos = System.nanoTime()
        segment.markStarted(startNanos)
        val source = response.body.source()
        val boundedDeadline = deadlineNanos != Long.MAX_VALUE
        val capacity = buffer.capacity()
        var lastFlushNanos = startNanos
        // Start with slow-flush enabled so even the first batch on a slow link flushes every
        // 150 ms; automatically disable inner-loop clock reads while throughput exceeds ~5 MiB/s.
        var checkSlowFlush = true
        val canUseAsync = allowAsyncCommit &&
            !boundedDeadline &&
            bufferPool != null &&
            bufferPool.maxPooledBuffers >= ASYNC_COMMIT_MIN_POOL_BUFFERS

        var activeBuf = buffer
        var extraBufs: Array<ByteBuffer>? = null
        var committer: AsyncBatchCommitter? = null
        var commitJob: Job? = null
        var readOffset = segment.currentOffset

        suspend fun shutdownAsyncCommitter(rethrowFailure: Boolean) {
            val activeCommitter = committer ?: return
            val job = commitJob
            committer = null
            commitJob = null
            withContext(NonCancellable) {
                val err = activeCommitter.closeAndDrain()
                job?.join()
                if (rethrowFailure && err != null) throw err
            }
            // Restore activeBuf to the caller-owned buffer before releasing all extra pooled buffers.
            activeBuf = buffer
            val extras = extraBufs
            if (extras != null) {
                extraBufs = null
                for (extra in extras) {
                    bufferPool?.release(extra)
                }
            }
            readOffset = segment.currentOffset
        }

        try {
            val parkSignal = softPauseSignal
            while (true) {
                if (parkSignal != null && parkSignal.paused) {
                    shutdownAsyncCommitter(rethrowFailure = true)
                    throw StreamParkedException()
                }
                currentJob?.ensureActive()
                val endByte = segment.endByte
                val remaining = if (committer != null) {
                    if (endByte == Long.MAX_VALUE) Long.MAX_VALUE else (endByte - readOffset + 1L).coerceAtLeast(0L)
                } else {
                    segment.remainingBytes
                }
                if (endByte != Long.MAX_VALUE && remaining == 0L) {
                    shutdownAsyncCommitter(rethrowFailure = true)
                    if (endByte == item.totalBytes - 1 && !source.exhausted()) {
                        throw UnsafeResumeException("Response contains bytes beyond the expected file length")
                    }
                    return
                }
                val activeLimit = limiter.currentLimitBytesPerSecond
                if (activeLimit > 0L && committer != null) {
                    shutdownAsyncCommitter(rethrowFailure = true)
                }
                val batchTarget = if (activeLimit > 0L) {
                    // Target ~20 batches/sec (~50 ms/batch, 8 KiB-aligned to match Okio segments)
                    // up to the direct buffer capacity so low limits stay smooth while >=2 MiB/s
                    // caps avoid 32 KiB syscall/timer churn.
                    val raw = (activeLimit / THROTTLED_BATCHES_PER_SECOND)
                        .coerceIn(MIN_BUFFER_BYTES.toLong(), capacity.toLong())
                        .toInt()
                    ((raw / MIN_BUFFER_BYTES) * MIN_BUFFER_BYTES).coerceAtLeast(MIN_BUFFER_BYTES)
                } else {
                    capacity
                }
                val batchLimit = minOf(batchTarget.toLong(), remaining).toInt()
                activeBuf.clear()
                activeBuf.limit(batchLimit)
                var eof = false
                var hitDeadline = false
                var softPaused = false
                var readError: java.io.IOException? = null
                while (activeBuf.hasRemaining()) {
                    if (checkSlowFlush || boundedDeadline) {
                        currentJob?.ensureActive()
                        if (boundedDeadline && System.nanoTime() >= deadlineNanos) {
                            hitDeadline = true
                            break
                        }
                    }
                    val count = try {
                        source.read(activeBuf)
                    } catch (e: java.io.IOException) {
                        // Keep the bytes already received in this buffer so a mid-buffer drop
                        // still advances the segment and the retry resumes after them.
                        readError = e
                        break
                    }
                    if (count < 0) {
                        eof = true
                        break
                    }
                    if (count == 0) {
                        currentJob?.ensureActive()
                        continue
                    }
                    if (parkSignal != null && parkSignal.paused) {
                        softPaused = true
                        break
                    }
                    // On slow links, flush promptly once the time-slice elapses so UI progress,
                    // pause responsiveness, and speed reporting stay smooth without waiting to
                    // fill a full 128 KiB batch.
                    if (checkSlowFlush &&
                        activeBuf.position() >= MIN_BUFFER_BYTES &&
                        System.nanoTime() - lastFlushNanos >= SLOW_FLUSH_INTERVAL_NANOS
                    ) {
                        break
                    }
                }
                val filled = activeBuf.position()
                if (filled > 0) {
                    val activeCommitter = committer
                    if (activeCommitter != null) {
                        val pos = readOffset
                        readOffset = pos + filled
                        activeBuf = activeCommitter.submitAndTakeFree(activeBuf, pos, filled)
                        val now = activeCommitter.lastCommitNanos
                        checkSlowFlush = false
                        lastFlushNanos = now
                    } else {
                        // Ranges never change while a worker runs, so disk I/O and per-segment hashing
                        // need no task-wide lock. Commit bytes before throttling so pause/cancel during
                        // rate-limit sleep never discards received bytes.
                        val position = segment.currentOffset
                        activeBuf.flip()
                        writer.writeAt(position, activeBuf)
                        activeBuf.rewind()
                        segment.updateDigestAndAdvance(activeBuf, filled)
                        val now = System.nanoTime()
                        val batchNanos = now - lastFlushNanos
                        checkSlowFlush = batchNanos >= SLOW_LINK_CHECK_THRESHOLD_NANOS
                        lastFlushNanos = now
                        onProgress.onProgress(filled.toLong(), now)

                        // Lazily enable ringed async commit only when a single-stream link proves
                        // fast (> ~64 MiB/s) with enough remaining bytes and no rate limit.
                        if (canUseAsync &&
                            !eof &&
                            !softPaused &&
                            readError == null &&
                            activeLimit == 0L &&
                            filled >= capacity &&
                            batchNanos < ASYNC_COMMIT_TRIGGER_NANOS &&
                            segment.remainingBytes >= ASYNC_COMMIT_MIN_REMAINING_BYTES
                        ) {
                            val pool = bufferPool
                            val extras = Array(ASYNC_COMMIT_EXTRA_BUFFERS) { pool.acquire() }
                            extraBufs = extras
                            readOffset = segment.currentOffset
                            val asyncCommitter = AsyncBatchCommitter(writer, segment, onProgress, extras)
                            committer = asyncCommitter
                            commitJob = asyncCommitScope.launch {
                                asyncCommitter.runLoop()
                            }
                        }
                    }
                }
                if (readError != null) {
                    shutdownAsyncCommitter(rethrowFailure = true)
                    throw readError
                }
                if (eof) {
                    shutdownAsyncCommitter(rethrowFailure = true)
                    if (segment.endByte != Long.MAX_VALUE) {
                        if (segment.remainingBytes == 0L) return
                        throw EOFException("Response ended before the requested range was complete")
                    }
                    synchronized(stateLock) {
                        segment.endByte = segment.currentOffset - 1
                        segment.status = SegmentStatus.COMPLETED
                    }
                    return
                }
                if (softPaused || (parkSignal != null && parkSignal.paused)) {
                    shutdownAsyncCommitter(rethrowFailure = true)
                    throw StreamParkedException()
                }
                if (hitDeadline || (boundedDeadline && System.nanoTime() >= deadlineNanos)) {
                    shutdownAsyncCommitter(rethrowFailure = true)
                    // Time-bounded throughput probe: stop at a chunk boundary and hand the
                    // unread remainder of this response to the next worker.
                    synchronized(stateLock) {
                        segment.endByte = segment.currentOffset - 1
                        segment.status = SegmentStatus.COMPLETED
                    }
                    return
                }
                if (filled > 0 && limiter.isLimited && segment.hasRemainingBytes) {
                    shutdownAsyncCommitter(rethrowFailure = true)
                    limiter.throttleAfter(filled)
                }
            }
        } finally {
            shutdownAsyncCommitter(rethrowFailure = false)
        }
    }

    private fun retryDelayMillis(attempt: Int, retryAfter: String?): Long {
        parseRetryAfterMillis(retryAfter)?.let { return it }
        val base = (retryBaseDelayMillis shl attempt.coerceAtMost(16)).coerceAtMost(MAX_RETRY_DELAY_MILLIS)
        val jitterBound = base / 5
        val jitter = if (jitterBound > 0) ThreadLocalRandom.current().nextLong(-jitterBound, jitterBound + 1) else 0L
        return (base + jitter).coerceIn(0L, MAX_RETRY_DELAY_MILLIS)
    }

    companion object {
        const val DEFAULT_BUFFER_BYTES = 128 * 1024
        const val MIN_BUFFER_BYTES = 8 * 1024
        const val THROTTLED_BATCH_BYTES = 32 * 1024
        private const val THROTTLED_BATCHES_PER_SECOND = 20L
        const val SLOW_FLUSH_INTERVAL_NANOS = 150_000_000L
        private const val SLOW_LINK_CHECK_THRESHOLD_NANOS = 25_000_000L
        private const val ASYNC_COMMIT_MIN_POOL_BUFFERS = 8
        private const val ASYNC_COMMIT_EXTRA_BUFFERS = 3
        private const val ASYNC_COMMIT_TRIGGER_NANOS = 2_000_000L
        private const val ASYNC_COMMIT_MIN_REMAINING_BYTES = 4L * 1024 * 1024
        private val asyncCommitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        const val DEFAULT_RETRY_BASE_DELAY_MILLIS = 500L
        const val MAX_ATTEMPTS = 5
        const val RETRY_PROGRESS_RESET_BYTES = 256 * 1024L
        const val MAX_RETRY_DELAY_MILLIS = 60_000L
        const val MAX_RETRY_AFTER_SECONDS = 300L

        /** Accepts delta-seconds or an RFC 9110 HTTP-date; returns null if unparseable. */
        internal fun parseRetryAfterMillis(value: String?): Long? = DownloadHttp.parseRetryAfterMs(value)
    }
}

internal class InsufficientStorageException(message: String) : java.io.IOException(message)
internal class ThrottleYieldException : Exception("Yielding excess worker on server throttle")
internal class FullRestartClaimedException : Exception("Another worker claimed full-stream restart")
internal class StreamParkedException : Exception("Stream parked for lossless pause")
internal enum class FullResponseOutcome { HANDLED, CLAIMED_BY_OTHER, REJECT }

/** Monomorphic volatile flag so the 8 KiB inner read loop avoids polymorphic lambda/Boolean boxing. */
internal class SoftPauseSignal {
    @Volatile var paused: Boolean = false
}

internal class StreamParkingScope(
    val call: Call,
    val response: Response,
) {
    @Volatile internal var detached: Boolean = false
    fun detach() {
        detached = true
    }
}

/**
 * Bounded, zero-allocation ring-buffered committer that overlaps disk positional writes and
 * incremental native BLAKE3 hashing with socket reads on fast single-stream downloads.
 *
 * Uses a 4-buffer FIFO ring (1 reader buffer + 3 pooled spare buffers) with watermarked reader
 * wakeup (`READER_WAKE_THRESHOLD = 3`) so the committer drains continuously without ping-pong
 * `futex` parking, while strictly preserving in-order writes, in-order hashing, and checkpoint
 * integrity ([DownloadSegment.downloadedBytes] advances only after each `writeAt` succeeds).
 */
private class AsyncBatchCommitter(
    private val writer: SegmentFileWriter,
    private val segment: DownloadSegment,
    private val onProgress: ProgressSink,
    initialFreeBuffers: Array<ByteBuffer>,
) {
    private val capacity = initialFreeBuffers.size + 1
    private val readerWakeThreshold = initialFreeBuffers.size.coerceAtMost(3).coerceAtLeast(1)

    private val lock = ReentrantLock()
    private val hasWork = lock.newCondition()
    private val slotFree = lock.newCondition()

    // FIFO ring of filled batches awaiting disk write + BLAKE3 commit.
    private val readyBufs = arrayOfNulls<ByteBuffer>(capacity)
    private val readyPositions = LongArray(capacity)
    private val readyLengths = IntArray(capacity)
    private var readyHead = 0
    private var readyTail = 0
    private var readyCount = 0

    // FIFO ring of free buffers ready for the reader to fill.
    private val freeBufs = arrayOfNulls<ByteBuffer>(capacity)
    private var freeHead = 0
    private var freeTail = 0
    private var freeCount = 0

    private var committerBusy = false
    private var closed = false
    private var committerWaiting = false
    private var readerWaiting = false
    @Volatile private var failure: Throwable? = null
    @Volatile var lastCommitNanos: Long = System.nanoTime()

    init {
        for (buf in initialFreeBuffers) {
            freeBufs[freeTail] = buf
            freeTail = (freeTail + 1) % capacity
            freeCount++
        }
    }

    fun runLoop() {
        var completedBuf: ByteBuffer? = null
        while (true) {
            val buf: ByteBuffer
            val pos: Long
            val len: Int
            lock.lock()
            try {
                if (completedBuf != null) {
                    freeBufs[freeTail] = completedBuf
                    freeTail = (freeTail + 1) % capacity
                    freeCount++
                    completedBuf = null
                    if (readerWaiting && (freeCount >= readerWakeThreshold || closed)) {
                        slotFree.signal()
                    }
                }
                while (readyCount == 0 && !closed) {
                    committerBusy = false
                    if (readerWaiting && freeCount > 0) {
                        slotFree.signal()
                    }
                    committerWaiting = true
                    try {
                        hasWork.await()
                    } catch (_: InterruptedException) {
                        if (readyCount == 0 && closed) {
                            if (readerWaiting) slotFree.signal()
                            return
                        }
                    } finally {
                        committerWaiting = false
                    }
                }
                if (readyCount == 0) {
                    committerBusy = false
                    if (readerWaiting) slotFree.signal()
                    return
                }
                buf = readyBufs[readyHead]!!
                readyBufs[readyHead] = null
                pos = readyPositions[readyHead]
                len = readyLengths[readyHead]
                readyHead = (readyHead + 1) % capacity
                readyCount--
                committerBusy = true
            } finally {
                lock.unlock()
            }
            try {
                buf.flip()
                writer.writeAt(pos, buf)
                buf.rewind()
                segment.updateDigestAndAdvance(buf, len)
                val now = System.nanoTime()
                lastCommitNanos = now
                onProgress.onProgress(len.toLong(), now)
            } catch (t: Throwable) {
                lock.lock()
                try {
                    failure = t
                    closed = true
                    committerBusy = false
                    // Discard remaining queued batches on error; segment progress already reflects
                    // only successfully written bytes.
                    while (readyCount > 0) {
                        readyBufs[readyHead] = null
                        readyHead = (readyHead + 1) % capacity
                        readyCount--
                    }
                    if (readerWaiting) slotFree.signal()
                } finally {
                    lock.unlock()
                }
                return
            }
            completedBuf = buf
        }
    }

    /**
     * Enqueues a filled [buffer] for FIFO commit and returns the next free buffer for reading.
     * When all buffers are in flight, waits until [readerWakeThreshold] buffers have been drained
     * to avoid per-batch futex ping-pong between reader and committer.
     */
    fun submitAndTakeFree(buffer: ByteBuffer, position: Long, filled: Int): ByteBuffer {
        lock.lock()
        try {
            failure?.let { throw it }
            readyBufs[readyTail] = buffer
            readyPositions[readyTail] = position
            readyLengths[readyTail] = filled
            readyTail = (readyTail + 1) % capacity
            readyCount++
            if (committerWaiting) hasWork.signal()

            if (freeCount == 0) {
                while (freeCount < readerWakeThreshold && !closed && failure == null && (readyCount > 0 || committerBusy)) {
                    readerWaiting = true
                    try {
                        slotFree.await()
                    } finally {
                        readerWaiting = false
                    }
                }
            }
            failure?.let { throw it }
            while (freeCount == 0) {
                failure?.let { throw it }
                readerWaiting = true
                try {
                    slotFree.await()
                } finally {
                    readerWaiting = false
                }
            }
            val next = freeBufs[freeHead]!!
            freeBufs[freeHead] = null
            freeHead = (freeHead + 1) % capacity
            freeCount--
            return next
        } finally {
            lock.unlock()
        }
    }

    fun closeAndDrain(): Throwable? {
        lock.lock()
        try {
            closed = true
            if (committerWaiting) hasWork.signal()
            while (readyCount > 0 || committerBusy) {
                readerWaiting = true
                try {
                    slotFree.awaitUninterruptibly()
                } finally {
                    readerWaiting = false
                }
            }
            return failure
        } finally {
            lock.unlock()
        }
    }
}

internal suspend fun <T> withDownloadResponse(
    client: OkHttpClient,
    request: okhttp3.Request,
    calls: MutableSet<Call>,
    block: suspend (Response) -> T,
): T = coroutineScope {
    val call = client.newCall(request)
    var finished = false
    synchronized(calls) { calls.add(call) }
    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!finished) call.cancel()
        }
    }
    try {
        call.awaitResponse().use { response ->
            val result = block(response)
            finished = true
            result
        }
    } finally {
        synchronized(calls) { calls.remove(call) }
        cancellation.cancel()
    }
}

internal suspend fun <T> withManagedCallResponse(
    call: Call,
    existingResponse: Response?,
    calls: MutableSet<Call>,
    block: suspend (StreamParkingScope) -> T,
): T = coroutineScope {
    var scope: StreamParkingScope? = null
    var finished = false
    synchronized(calls) { calls.add(call) }
    // Cancels the socket while a blocking body read is in progress; one lightweight
    // coroutine per HTTP request, not per buffer.
    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (scope?.detached != true && !finished) call.cancel()
        }
    }
    val response = try {
        existingResponse ?: call.awaitResponse()
    } catch (e: Throwable) {
        synchronized(calls) { calls.remove(call) }
        cancellation.cancel()
        throw e
    }
    val activeScope = StreamParkingScope(call, response).also { scope = it }
    try {
        val result = block(activeScope)
        finished = true
        result
    } finally {
        synchronized(calls) { calls.remove(call) }
        if (!activeScope.detached) {
            response.close()
        }
        cancellation.cancel()
    }
}
