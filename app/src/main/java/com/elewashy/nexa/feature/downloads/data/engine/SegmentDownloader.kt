package com.elewashy.nexa.feature.downloads.data.engine

import com.elewashy.nexa.core.network.awaitResponse
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.EOFException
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
) {
    suspend fun download(initialResponse: Response? = null) {
        var first = initialResponse
        var attempt = 0
        // Direct buffer eliminates the extra JVM-heap-to-direct copy inside FileChannel.write
        // and lets Conscrypt/BoringSSL hash directly from native memory.
        val directBuffer = java.nio.ByteBuffer.allocateDirect(64 * 1024)
        while (true) {
            coroutineContext.ensureActive()
            try {
                if (first != null) {
                    val response = first
                    first = null
                    stream(response, directBuffer)
                } else {
                    val offset = segment.currentOffset
                    if (offset > segment.endByte) break
                    if (item.metadata.validator == null) throw UnsafeResumeException("Cannot resume without a resource validator")
                    withDownloadResponse(client, DownloadHttp.request(item, offset, segment.endByte), calls) { response ->
                        DownloadHttp.validate(response, offset, segment.endByte, item.totalBytes, item.metadata.validator)
                        stream(response, directBuffer)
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

    private suspend fun stream(response: Response, directBuffer: java.nio.ByteBuffer) {
        DownloadHttp.checkStatus(response)
        DownloadHttp.checkEncoding(response)
        synchronized(stateLock) { segment.status = SegmentStatus.DOWNLOADING }
        val source = response.body.source()
        while (true) {
            coroutineContext.ensureActive()
            val remaining = segment.remainingBytes
            if (segment.endByte != Long.MAX_VALUE && remaining == 0L) {
                if (segment.endByte == item.totalBytes - 1 && !source.exhausted()) {
                    throw UnsafeResumeException("Response contains bytes beyond the expected file length")
                }
                return
            }
            val maxRead = minOf(directBuffer.capacity().toLong(), remaining).toInt()
            directBuffer.clear()
            directBuffer.limit(maxRead)
            val count = source.read(directBuffer)
            if (count < 0) {
                if (segment.endByte != Long.MAX_VALUE) throw EOFException("Response ended before the requested range was complete")
                synchronized(stateLock) {
                    segment.endByte = segment.currentOffset - 1
                    segment.status = SegmentStatus.COMPLETED
                }
                return
            }
            if (count == 0) continue
            limiter.throttle(count)
            coroutineContext.ensureActive()
            // Ranges never change while a worker runs, so disk I/O and per-segment hashing
            // need no task-wide lock.
            val position = segment.currentOffset
            directBuffer.flip()
            writer.writeAt(position, directBuffer)
            directBuffer.rewind()
            segment.updateDigestAndAdvance(directBuffer, count)
            onProgress(count.toLong())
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
