package com.elewashy.nexa.feature.downloads.data.engine

import com.elewashy.nexa.core.network.awaitResponse
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.EOFException
import java.nio.ByteBuffer
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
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
    private val onProgress: (Long) -> Unit,
    private val calls: MutableSet<Call>,
    private val bufferSize: Int = DEFAULT_BUFFER_BYTES,
    private val retryBaseDelayMillis: Long = DEFAULT_RETRY_BASE_DELAY_MILLIS,
) {
    suspend fun download(initialResponse: Response? = null, deadlineNanos: Long = Long.MAX_VALUE) {
        var first = initialResponse
        var attempt = 0
        // Consecutive failures reset once the segment makes meaningful progress, so a long
        // transfer on a flaky link is not abandoned after five total interruptions.
        var lastFailureOffset = segment.currentOffset
        // Direct buffer eliminates the extra JVM-heap-to-direct copy inside FileChannel.write
        // and lets Conscrypt/BoringSSL hash directly from native memory. Okio returns at most
        // 8 KiB per read(ByteBuffer), so the stream loop fills this buffer across several reads
        // before issuing one positional write, one digest update, and one progress tick.
        val directBuffer = ByteBuffer.allocateDirect(bufferSize.coerceAtLeast(MIN_BUFFER_BYTES))
        while (true) {
            coroutineContext.ensureActive()
            try {
                if (first != null) {
                    val response = first
                    first = null
                    stream(response, directBuffer, deadlineNanos)
                } else {
                    val offset = segment.currentOffset
                    if (offset > segment.endByte) break
                    if (item.metadata.validator == null) throw UnsafeResumeException("Cannot resume without a resource validator")
                    withDownloadResponse(client, DownloadHttp.request(item, offset, segment.endByte), calls) { response ->
                        DownloadHttp.validate(response, offset, segment.endByte, item.totalBytes, item.metadata.validator)
                        stream(response, directBuffer, deadlineNanos)
                    }
                }
                synchronized(stateLock) { segment.status = SegmentStatus.COMPLETED }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnsafeResumeException) {
                throw e
            } catch (e: HttpDownloadException) {
                if (!e.retryable) throw e
                val offsetNow = segment.currentOffset
                if (offsetNow - lastFailureOffset >= RETRY_PROGRESS_RESET_BYTES) attempt = 0
                lastFailureOffset = offsetNow
                if (attempt >= MAX_ATTEMPTS - 1) throw e
                delay(retryDelayMillis(attempt, e.retryAfter))
            } catch (e: java.io.IOException) {
                if (e is InsufficientStorageException || DownloadTask.isOutOfSpace(e)) throw e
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
        val source = response.body.source()
        val boundedDeadline = deadlineNanos != Long.MAX_VALUE
        while (true) {
            coroutineContext.ensureActive()
            val remaining = segment.remainingBytes
            if (segment.endByte != Long.MAX_VALUE && remaining == 0L) {
                if (segment.endByte == item.totalBytes - 1 && !source.exhausted()) {
                    throw UnsafeResumeException("Response contains bytes beyond the expected file length")
                }
                return
            }
            buffer.clear()
            buffer.limit(minOf(buffer.capacity().toLong(), remaining).toInt())
            var eof = false
            var readError: java.io.IOException? = null
            while (buffer.hasRemaining()) {
                coroutineContext.ensureActive()
                if (boundedDeadline && System.nanoTime() >= deadlineNanos) break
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
                // When a limit is active, pace each small read so the buffer never bursts
                // above the configured rate; otherwise this is a single volatile check.
                limiter.throttle(count)
            }
            val filled = buffer.position()
            if (filled > 0) {
                // Ranges never change while a worker runs, so disk I/O and per-segment hashing
                // need no task-wide lock.
                val position = segment.currentOffset
                buffer.flip()
                writer.writeAt(position, buffer)
                buffer.rewind()
                segment.updateDigestAndAdvance(buffer, filled)
                onProgress(filled.toLong())
            }
            if (readError != null) throw readError
            if (eof) {
                if (segment.endByte != Long.MAX_VALUE) {
                    throw EOFException("Response ended before the requested range was complete")
                }
                synchronized(stateLock) {
                    segment.endByte = segment.currentOffset - 1
                    segment.status = SegmentStatus.COMPLETED
                }
                return
            }
            if (boundedDeadline && System.nanoTime() >= deadlineNanos) {
                // Time-bounded throughput probe: stop at a chunk boundary and hand the
                // unread remainder of this response to the next worker.
                synchronized(stateLock) {
                    segment.endByte = segment.currentOffset - 1
                    segment.status = SegmentStatus.COMPLETED
                }
                return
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
        const val DEFAULT_RETRY_BASE_DELAY_MILLIS = 500L
        const val MAX_ATTEMPTS = 5
        const val RETRY_PROGRESS_RESET_BYTES = 256 * 1024L
        const val MAX_RETRY_DELAY_MILLIS = 60_000L
        const val MAX_RETRY_AFTER_SECONDS = 300L

        /** Accepts delta-seconds or an RFC 9110 HTTP-date; returns null if unparseable. */
        internal fun parseRetryAfterMillis(value: String?): Long? {
            val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            text.toLongOrNull()?.let { seconds ->
                return seconds.coerceIn(0L, MAX_RETRY_AFTER_SECONDS) * 1000L
            }
            return runCatching {
                val target = OffsetDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                (target - System.currentTimeMillis()).coerceIn(0L, MAX_RETRY_AFTER_SECONDS * 1000L)
            }.getOrNull()
        }
    }
}

internal class InsufficientStorageException(message: String) : java.io.IOException(message)

internal suspend fun <T> withDownloadResponse(
    client: OkHttpClient,
    request: okhttp3.Request,
    calls: MutableSet<Call>,
    block: suspend (Response) -> T,
): T = coroutineScope {
    val call = client.newCall(request)
    synchronized(calls) { calls.add(call) }
    // Cancels the socket while a blocking body read is in progress; one lightweight
    // coroutine per HTTP request, not per buffer.
    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { call.cancel() }
    }
    try {
        call.awaitResponse().use { block(it) }
    } finally {
        synchronized(calls) { calls.remove(call) }
        cancellation.cancel()
    }
}
