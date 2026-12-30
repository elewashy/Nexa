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
import kotlin.coroutines.coroutineContext

/** One fixed, disjoint range; progress is published only after a complete disk write. */
internal class SegmentDownloader(
    private val client: OkHttpClient,
    private val item: DownloadItem,
    private val segment: DownloadSegment,
    private val writer: SegmentFileWriter,
    private val limiter: BandwidthLimiter,
    private val stateLock: Any,
    private val onProgress: (Long, Long) -> Unit,
    private val calls: MutableSet<Call>,
    private val bufferSize: Int = DEFAULT_BUFFER_BYTES,
    private val retryBaseDelayMillis: Long = DEFAULT_RETRY_BASE_DELAY_MILLIS,
    private val onRangeConfirmed: () -> Unit = {},
    private val bufferPool: DownloadBufferPool? = null,
    private val onServerThrottle: (Long?) -> Unit = {},
    private val shouldYieldOnThrottle: () -> Boolean = { false },
    private val onProtocolDetected: (okhttp3.Protocol) -> Unit = {},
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
                    withDownloadResponse(client, DownloadHttp.request(item, offset, currentEnd), calls) { response ->
                        DownloadHttp.validate(response, offset, currentEnd, item.totalBytes, item.metadata.validator)
                        onProtocolDetected(response.protocol)
                        onRangeConfirmed()
                        stream(response, directBuffer, deadlineNanos)
                    }
                }
                synchronized(stateLock) { segment.status = SegmentStatus.COMPLETED }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: ThrottleYieldException) {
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
                if (item.metadata.validator == null || item.totalBytes < 0) throw e
                val offsetNow = segment.currentOffset
                if (offsetNow - lastFailureOffset >= RETRY_PROGRESS_RESET_BYTES) attempt = 0
                lastFailureOffset = offsetNow
                if (attempt >= MAX_ATTEMPTS - 1) throw e
                delay(retryDelayMillis(attempt, null))
            }
            attempt++
        }
        synchronized(stateLock) { segment.status = SegmentStatus.COMPLETED }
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
        while (true) {
            currentJob?.ensureActive()
            val remaining = segment.remainingBytes
            if (segment.endByte != Long.MAX_VALUE && remaining == 0L) {
                if (segment.endByte == item.totalBytes - 1 && !source.exhausted()) {
                    throw UnsafeResumeException("Response contains bytes beyond the expected file length")
                }
                return
            }
            val activeLimit = limiter.currentLimitBytesPerSecond
            val batchTarget = if (activeLimit > 0L) {
                (activeLimit / 4L)
                    .coerceIn(MIN_BUFFER_BYTES.toLong(), minOf(capacity, THROTTLED_BATCH_BYTES).toLong())
                    .toInt()
            } else {
                capacity
            }
            val batchLimit = minOf(batchTarget.toLong(), remaining).toInt()
            buffer.clear()
            buffer.limit(batchLimit)
            var eof = false
            var hitDeadline = false
            var readError: java.io.IOException? = null
            while (buffer.hasRemaining()) {
                currentJob?.ensureActive()
                if (boundedDeadline && System.nanoTime() >= deadlineNanos) {
                    hitDeadline = true
                    break
                }
                val count = try {
                    source.read(buffer)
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
                if (count == 0) continue
                // On slow links, flush promptly once the time-slice elapses so UI progress,
                // pause responsiveness, and speed reporting stay smooth without waiting to
                // fill a full 128 KiB batch.
                if (checkSlowFlush &&
                    buffer.position() >= MIN_BUFFER_BYTES &&
                    System.nanoTime() - lastFlushNanos >= SLOW_FLUSH_INTERVAL_NANOS
                ) {
                    break
                }
            }
            val filled = buffer.position()
            if (filled > 0) {
                // Ranges never change while a worker runs, so disk I/O and per-segment hashing
                // need no task-wide lock. Commit bytes before throttling so pause/cancel during
                // rate-limit sleep never discards received bytes.
                val position = segment.currentOffset
                buffer.flip()
                writer.writeAt(position, buffer)
                buffer.rewind()
                segment.updateDigestAndAdvance(buffer, filled)
                val now = System.nanoTime()
                checkSlowFlush = (now - lastFlushNanos) >= SLOW_LINK_CHECK_THRESHOLD_NANOS
                lastFlushNanos = now
                onProgress(filled.toLong(), now)
            }
            if (readError != null) throw readError
            if (eof) {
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
            if (hitDeadline || (boundedDeadline && System.nanoTime() >= deadlineNanos)) {
                // Time-bounded throughput probe: stop at a chunk boundary and hand the
                // unread remainder of this response to the next worker.
                synchronized(stateLock) {
                    segment.endByte = segment.currentOffset - 1
                    segment.status = SegmentStatus.COMPLETED
                }
                return
            }
            if (filled > 0 && limiter.isLimited && segment.hasRemainingBytes) {
                limiter.throttleAfter(filled)
            }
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
        const val SLOW_FLUSH_INTERVAL_NANOS = 150_000_000L
        private const val SLOW_LINK_CHECK_THRESHOLD_NANOS = 25_000_000L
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

internal suspend fun <T> withDownloadResponse(
    client: OkHttpClient,
    request: okhttp3.Request,
    calls: MutableSet<Call>,
    block: suspend (Response) -> T,
): T = withDownloadCallResponse(client, request, calls) { _, response -> block(response) }

internal suspend fun <T> withDownloadCallResponse(
    client: OkHttpClient,
    request: okhttp3.Request,
    calls: MutableSet<Call>,
    block: suspend (Call, Response) -> T,
): T = coroutineScope {
    val call = client.newCall(request)
    synchronized(calls) { calls.add(call) }
    // Cancels the socket while a blocking body read is in progress; one lightweight
    // coroutine per HTTP request, not per buffer.
    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { call.cancel() }
    }
    try {
        call.awaitResponse().use { block(call, it) }
    } finally {
        synchronized(calls) { calls.remove(call) }
        cancellation.cancel()
    }
}
