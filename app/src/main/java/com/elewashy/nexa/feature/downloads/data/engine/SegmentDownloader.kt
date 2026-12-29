package com.elewashy.nexa.feature.downloads.data.engine

import com.elewashy.nexa.core.network.awaitResponse
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.EOFException
import java.nio.ByteBuffer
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
) {
    suspend fun download(initialResponse: Response? = null, deadlineNanos: Long = Long.MAX_VALUE) {
        var first = initialResponse
        var attempt = 0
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
                if (!e.retryable || attempt >= 4) throw e
                val seconds = e.retryAfter?.toLongOrNull()?.coerceIn(0, 300)
                delay(seconds?.times(1000) ?: (500L shl attempt))
            } catch (e: java.io.IOException) {
                if (attempt >= 4 || item.metadata.validator == null || item.totalBytes < 0) throw e
                delay(500L shl attempt)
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
            while (buffer.hasRemaining()) {
                coroutineContext.ensureActive()
                if (boundedDeadline && System.nanoTime() >= deadlineNanos) break
                val count = source.read(buffer)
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

    companion object {
        const val DEFAULT_BUFFER_BYTES = 128 * 1024
        const val MIN_BUFFER_BYTES = 8 * 1024
    }
}

internal suspend fun <T> withDownloadResponse(
    client: OkHttpClient,
    request: okhttp3.Request,
    calls: MutableSet<Call>,
    block: suspend (Response) -> T,
): T = coroutineScope {
    val call = client.newCall(request)
    synchronized(calls) { calls.add(call) }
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
