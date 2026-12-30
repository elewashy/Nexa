package com.elewashy.nexa.feature.downloads.data.engine

import com.elewashy.nexa.feature.downloads.data.persistence.PersistedSegment
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.elewashy.nexa.feature.downloads.domain.usecase.LinkRefreshResult
import com.elewashy.nexa.nativebridge.NexaNative
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import kotlin.coroutines.coroutineContext

class DownloadTask(
    val item: DownloadItem,
    private val client: OkHttpClient,
    private val onProgress: (DownloadTask) -> Unit = {},
    private val onStatusChange: (DownloadTask, DownloadStatus) -> Unit = { _, _ -> },
    private val restoredSegments: List<PersistedSegment> = emptyList(),
    private val bandwidthLimiter: BandwidthLimiter = BandwidthLimiter(),
    private val onMetadata: suspend (DownloadItem, String?) -> Unit = { _, _ -> },
    private val refreshLink: suspend (DownloadItem) -> LinkRefreshResult = { LinkRefreshResult.Unsupported },
    private val retryBaseDelayMillis: Long = SegmentDownloader.DEFAULT_RETRY_BASE_DELAY_MILLIS,
    private val bufferSizeBytes: Int = SegmentDownloader.DEFAULT_BUFFER_BYTES,
    bufferPool: DownloadBufferPool? = null,
    globalWorkerPermits: Semaphore? = null,
) {
    companion object {
        const val ERROR_FINALIZE_FAILED = "ERR_DOWNLOAD_FINALIZE_FAILED"
        const val ERROR_FILE_MISSING = "ERR_DOWNLOADED_FILE_MISSING"
        const val ERROR_RESUME_UNREACHABLE = "ERR_RESUME_SERVER_UNREACHABLE"
        const val ERROR_RESUME_URL_DEAD = "ERR_RESUME_URL_DEAD"
        const val ERROR_STORAGE_PERMISSION = "ERR_STORAGE_PERMISSION_MISSING"
        const val ERROR_UNSAFE_RESUME = "ERR_UNSAFE_RESUME"
        const val ERROR_LINK_REFRESH_FAILED = "ERR_LINK_REFRESH_FAILED"
        const val ERROR_SOURCE_UNAVAILABLE = "ERR_SOURCE_UNAVAILABLE"
        const val ERROR_INSUFFICIENT_STORAGE = "ERR_INSUFFICIENT_STORAGE"
        const val PART_SUFFIX = ".part"
        private const val SAMPLE_BUDGET_NANOS = 200_000_000L

        internal fun isOutOfSpace(error: Throwable): Boolean = DownloadHttp.isStorageExhausted(error)
        private const val FAST_SINGLE_STREAM_BYTES_PER_SECOND = 32L * 1024 * 1024

        internal fun rebuildSegmentsFromState(restoredSegments: List<PersistedSegment>, totalBytes: Long): List<DownloadSegment>? {
            if (restoredSegments.isEmpty() || totalBytes <= 0) return null
            var next = 0L
            val sorted = restoredSegments.sortedBy { it.startByte }
            for (state in sorted) {
                if (state.startByte != next || state.endByte < state.startByte || state.endByte >= totalBytes) return null
                val length = state.endByte - state.startByte + 1
                if (state.downloadedBytes !in 0..length || state.completed && state.downloadedBytes != length) return null
                next = state.endByte + 1
            }
            if (next != totalBytes) return null
            return sorted.mapIndexed { index, state ->
                DownloadSegment(index, state.startByte, state.endByte, state.downloadedBytes,
                    status = if (state.downloadedBytes == state.endByte - state.startByte + 1) SegmentStatus.COMPLETED else SegmentStatus.PENDING)
            }
        }
    }

    data class ProgressSnapshot(val downloadedBytes: Long, val totalBytes: Long, val segments: List<PersistedSegment>)
    private val ownsBufferPool = bufferPool == null
    private val resolvedBufferPool = bufferPool ?: DownloadBufferPool.forBufferSize(bufferSizeBytes)
    private val resolvedGlobalPermits = globalWorkerPermits ?: Semaphore(resolvedBufferPool.maxGlobalWorkers)
    private val maxWorkersPerDownload = resolvedBufferPool.maxWorkersPerDownload
    private val stateLock = Any()
    private val calls = mutableSetOf<Call>()
    private var segments = emptyList<DownloadSegment>()
    @Volatile private var verifiedRestoredFile = false
    private class Run {
        @Volatile var cancelled = false
        @Volatile var terminal = false
        @Volatile var job: Job? = null
    }
    @Volatile private var currentRun: Run? = null
    @Volatile private var writer: SegmentFileWriter? = null
    private val partFile get() = File(item.filePath + PART_SUFFIX)
    @Volatile private var lastTick = 0L
    private var speedStart = 0L
    private var speedBytes = 0L

    fun start(parentScope: CoroutineScope) = launch(parentScope)
    fun resume(parentScope: CoroutineScope) = launch(parentScope)

    private fun launch(scope: CoroutineScope): Job {
        val previousRun = currentRun
        val previousJob = previousRun?.job
        // Ignore a duplicate start while the same transfer is still running, but allow a
        // resume that arrives while a cancelled/failed run is still finishing its cleanup.
        if (previousJob?.isActive == true && previousRun.cancelled.not() && !previousRun.terminal) return previousJob
        val run = Run()
        val job = scope.launch(Dispatchers.IO) {
            previousJob?.join()
            try {
                coroutineContext.ensureActive()
                if (run.cancelled) return@launch
                item.errorMessage = null
                lastTick = 0
                item.downloadSpeedBytesPerSecond = 0
                speedStart = System.nanoTime()
                speedBytes = item.downloadedBytes
                if (segments.isEmpty() && restoredSegments.isNotEmpty()) {
                    synchronized(stateLock) {
                        if (segments.isEmpty()) {
                            segments = rebuildSegmentsFromState(restoredSegments, item.totalBytes)
                                ?: throw UnsafeResumeException("Invalid saved segment coverage")
                        }
                    }
                }
                try {
                    transfer(run)
                } catch (error: HttpDownloadException) {
                    if (run.cancelled) return@launch
                    if (error.code !in setOf(401, 403, 404, 410)) throw error
                    when (val result = refreshLink(item.copy())) {
                        is LinkRefreshResult.Success -> {
                            coroutineContext.ensureActive()
                            if (run.cancelled) return@launch
                            item.metadata = item.metadata.copy(resolvedUrl = result.url)
                            onMetadata(item, null)
                            writer?.close()
                            writer = null
                            transfer(run)
                        }
                        LinkRefreshResult.Failed -> {
                            item.errorMessage = ERROR_LINK_REFRESH_FAILED
                            throw error
                        }
                        LinkRefreshResult.Unavailable -> {
                            item.errorMessage = ERROR_SOURCE_UNAVAILABLE
                            throw error
                        }
                        LinkRefreshResult.Unsupported -> throw error
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                if (!run.cancelled) {
                    synchronized(stateLock) {
                        if (segments.isNotEmpty()) {
                            item.downloadedBytes = segments.sumOf { it.effectiveDownloadedBytes }
                        }
                        item.downloadSpeedBytesPerSecond = 0
                    }
                    item.errorMessage = if (isOutOfSpace(e)) ERROR_INSUFFICIENT_STORAGE else when (e) {
                        is UnsafeResumeException -> ERROR_UNSAFE_RESUME
                        is HttpDownloadException -> item.errorMessage ?: if (!e.retryable) ERROR_RESUME_URL_DEAD else e.message
                        else -> item.errorMessage ?: e.message ?: ERROR_RESUME_UNREACHABLE
                    }
                    updateStatus(DownloadStatus.FAILED, run)
                }
            } finally {
                item.downloadedBytes = synchronized(stateLock) {
                    if (segments.isNotEmpty()) segments.sumOf { it.effectiveDownloadedBytes } else item.downloadedBytes
                }
                item.downloadSpeedBytesPerSecond = 0
                if (item.status == DownloadStatus.FAILED || item.status == DownloadStatus.COMPLETED) {
                    closeAllSegmentHashers()
                }
                if (ownsBufferPool) {
                    resolvedBufferPool.clear()
                }
                try { writer?.close() } finally { writer = null }
            }
        }
        run.job = job
        currentRun = run
        return job
    }

    private suspend fun transfer(run: Run) {
        if (item.downloadedBytes > 0 || segments.any { it.downloadedBytes > 0 } ||
            segments.isNotEmpty() && segments.all { it.status == SegmentStatus.COMPLETED }) resumeExisting(run) else fresh(run)
    }

    fun pause() {
        val run = currentRun
        val alreadyCompleted = synchronized(stateLock) {
            if (item.status == DownloadStatus.COMPLETED) return@synchronized true
            run?.cancelled = true
            false
        }
        if (alreadyCompleted) return
        run?.job?.cancel()
        cancelCalls()
        synchronized(stateLock) {
            if (item.status == DownloadStatus.COMPLETED) return
            item.downloadedBytes = segments.sumOf { it.effectiveDownloadedBytes }.takeIf { segments.isNotEmpty() } ?: item.downloadedBytes
            item.downloadSpeedBytesPerSecond = 0
            item.status = DownloadStatus.PAUSED
            onStatusChange(this, DownloadStatus.PAUSED)
        }
    }

    fun cancel(cleanupScope: CoroutineScope? = null): Job {
        val run = currentRun
        synchronized(stateLock) {
            run?.cancelled = true
            item.status = DownloadStatus.CANCELLED
            onStatusChange(this, DownloadStatus.CANCELLED)
        }
        run?.job?.cancel()
        cancelCalls()
        val previous = run?.job
        val path = partFile
        val cleanup = (cleanupScope ?: CoroutineScope(Dispatchers.IO)).launch(Dispatchers.IO) {
            previous?.join()
            closeAllSegmentHashers()
            path.delete()
        }
        return cleanup
    }

    fun cleanup(): Job? {
        val run = currentRun
        synchronized(stateLock) { run?.cancelled = true }
        val previous = run?.job
        previous?.cancel()
        cancelCalls()
        if (previous == null || previous.isCompleted) {
            closeAllSegmentHashers()
            return null
        }
        // Wait for workers to stop before releasing hashers so no worker can update a closed handle.
        return CoroutineScope(Dispatchers.IO).launch {
            previous.join()
            closeAllSegmentHashers()
        }
    }

    private fun closeAllSegmentHashers() {
        val current = synchronized(stateLock) { segments }
        current.forEach(DownloadSegment::close)
    }

    private fun cancelCalls() = synchronized(calls) { calls.forEach(Call::cancel) }

    private fun nearestExistingDirectory(file: File): File? {
        var directory = file.parentFile
        while (directory != null && !directory.exists()) directory = directory.parentFile
        return directory
    }

    private suspend fun fresh(run: Run) {
        updateStatus(DownloadStatus.PENDING, run)
        withDownloadResponse(client, DownloadHttp.request(item), calls) { response ->
            DownloadHttp.checkStatus(response)
            if (response.code != 200) throw UnsafeResumeException("Unexpected initial response ${response.code}")
            DownloadHttp.checkEncoding(response)
            val total = response.body.contentLength()
            item.totalBytes = total
            item.metadata = item.metadata.copy(
                etag = response.header("ETag"), lastModified = DownloadHttp.strongLastModified(response),
                resolvedUrl = response.request.url.toString(),
            )
            onMetadata(item, response.header("Content-Disposition"))
            coroutineContext.ensureActive()
            if (total > 0) {
                val usable = nearestExistingDirectory(partFile)?.usableSpace ?: 0L
                if (usable in 1 until total) {
                    throw InsufficientStorageException("Insufficient free space: $usable < $total")
                }
            }
            val canSplit = total >= 1024 * 1024 && item.metadata.validator != null && response.header("Accept-Ranges").equals("bytes", true)
            synchronized(stateLock) {
                segments.forEach(DownloadSegment::close)
                segments = SegmentPlan.createSingleSegment(total)
                item.downloadedBytes = 0
            }
            if (partFile.exists() && !partFile.delete()) throw IOException("Cannot clear stale partial file")
            val output = SegmentFileWriter(partFile.path, total)
            writer = output
            // setLength is sparse sizing, not physical disk-space reservation.
            if (total > 0) output.preAllocate()
            updateStatus(DownloadStatus.DOWNLOADING, run)
            if (canSplit) {
                val sampleCap = 256 * 1024L
                val sample = DownloadSegment(0, 0, sampleCap - 1)
                val placeholder = DownloadSegment(1, sampleCap, total - 1)
                synchronized(stateLock) {
                    segments.forEach(DownloadSegment::close)
                    segments = listOf(sample, placeholder)
                }
                val started = System.nanoTime()
                // Time-bounded probe: a fast link finishes 256 KiB in a few ms, while a slow
                // link stops after the budget and still gets parallel ranges immediately.
                worker(sample, output, run).download(response, deadlineNanos = started + SAMPLE_BUDGET_NANOS)
                val elapsed = (System.nanoTime() - started).coerceAtLeast(1)
                val sampledBytes = sample.effectiveDownloadedBytes
                val fast = sampledBytes > 0 && sampledBytes.toDouble() * 1_000_000_000 / elapsed >= FAST_SINGLE_STREAM_BYTES_PER_SECOND
                val remainder = if (fast) {
                    SegmentPlan.createSingleSegment(total - sampledBytes, startOffset = sampledBytes, startId = 1)
                } else {
                    SegmentPlan.createSegments(
                        totalSize = total - sampledBytes,
                        startOffset = sampledBytes,
                        startId = 1,
                        maxSegments = maxWorkersPerDownload,
                    )
                }
                synchronized(stateLock) {
                    placeholder.close()
                    if (sampledBytes > 0L) {
                        segments = listOf(sample) + remainder
                    } else {
                        sample.close()
                        segments = remainder
                    }
                }
            }
            val activeSegments = segments.filter { it.hasRemainingBytes }
            val rangeRefused = java.util.concurrent.atomic.AtomicBoolean(false)
            val rangeConfirmed = java.util.concurrent.atomic.AtomicBoolean(false)
            val initialWorkerDone = java.util.concurrent.atomic.AtomicBoolean(false)
            val initialResponseClosed = java.util.concurrent.atomic.AtomicBoolean(false)
            val rangeJobs = mutableListOf<Job>()
            fun maybeCloseInitialResponse() {
                if (activeSegments.size > 1 &&
                    initialWorkerDone.get() &&
                    rangeConfirmed.get() &&
                    !rangeRefused.get() &&
                    initialResponseClosed.compareAndSet(false, true)
                ) {
                    try {
                        response.close()
                    } catch (_: Exception) {
                        // Best-effort early cleanup of the unread initial response tail.
                    }
                }
            }
            fun triggerRangeRefusal() {
                if (rangeRefused.compareAndSet(false, true)) {
                    val toCancel = synchronized(rangeJobs) { rangeJobs.toList() }
                    toCancel.forEach { it.cancel() }
                }
            }
            val confirmRange: () -> Unit = {
                if (rangeConfirmed.compareAndSet(false, true)) {
                    maybeCloseInitialResponse()
                }
            }
            if (activeSegments.isNotEmpty()) {
                val initialSegment = activeSegments.first()
                val rangeQueue = ConcurrentLinkedQueue(activeSegments.drop(1))
                val extraWorkersDesired = minOf(rangeQueue.size, (maxWorkersPerDownload - 1).coerceAtLeast(0))
                coroutineScope {
                    // Worker 0 always runs so every active download makes forward progress even
                    // when global worker permits are saturated by concurrent downloads.
                    val primaryPermit = resolvedGlobalPermits.tryAcquire()
                    launch {
                        try {
                            resolvedBufferPool.useBuffer { sharedBuf ->
                                worker(initialSegment, output, run).download(
                                    initialResponse = response,
                                    sharedBuffer = sharedBuf,
                                )
                                initialWorkerDone.set(true)
                                maybeCloseInitialResponse()
                                while (!rangeRefused.get()) {
                                    val nextSeg = rangeQueue.poll() ?: break
                                    try {
                                        worker(nextSeg, output, run, onRangeConfirmed = confirmRange)
                                            .download(sharedBuffer = sharedBuf)
                                    } catch (e: UnsafeResumeException) {
                                        if (rangeConfirmed.get()) throw e
                                        triggerRangeRefusal()
                                        break
                                    } catch (e: HttpDownloadException) {
                                        if (e.retryable || rangeConfirmed.get()) throw e
                                        triggerRangeRefusal()
                                        break
                                    }
                                }
                            }
                        } finally {
                            if (primaryPermit) resolvedGlobalPermits.release()
                        }
                    }

                    repeat(extraWorkersDesired) {
                        if (!resolvedGlobalPermits.tryAcquire()) return@repeat
                        val job = launch {
                            try {
                                resolvedBufferPool.useBuffer { sharedBuf ->
                                    while (!rangeRefused.get()) {
                                        val seg = rangeQueue.poll() ?: break
                                        try {
                                            worker(seg, output, run, onRangeConfirmed = confirmRange)
                                                .download(sharedBuffer = sharedBuf)
                                        } catch (e: UnsafeResumeException) {
                                            if (rangeConfirmed.get()) throw e
                                            triggerRangeRefusal()
                                            return@useBuffer
                                        } catch (e: HttpDownloadException) {
                                            if (e.retryable || rangeConfirmed.get()) throw e
                                            triggerRangeRefusal()
                                            return@useBuffer
                                        }
                                    }
                                }
                            } finally {
                                resolvedGlobalPermits.release()
                            }
                        }
                        synchronized(rangeJobs) {
                            if (rangeRefused.get()) job.cancel() else rangeJobs.add(job)
                        }
                    }
                }
            }
            if (rangeRefused.get()) {
                // The original GET is still open at the first range boundary. Reuse it,
                // overwriting all later ranges from that same representation without another GET.
                val first = activeSegments.first()
                val tail = DownloadSegment(first.id + 1, first.endByte + 1, total - 1)
                synchronized(stateLock) {
                    segments.filter { it.startByte > first.startByte }.forEach(DownloadSegment::close)
                    segments = segments.takeWhile { it.startByte <= first.startByte } + tail
                }
                worker(tail, output, run).download(response)
            }
            finalize(output, run)
        }
    }

    private suspend fun resumeExisting(run: Run) {
        if (segments.isEmpty()) throw UnsafeResumeException("No verified partial-file map")
        item.downloadedBytes = synchronized(stateLock) { segments.sumOf { it.effectiveDownloadedBytes } }
        if (!partFile.isFile) {
            // Recovery after a successful move followed by a process kill before the DB commit.
            if (segments.all { it.status == SegmentStatus.COMPLETED } && File(item.filePath).isFile && File(item.filePath).length() == item.totalBytes) {
                closeAllSegmentHashers()
                updateStatus(DownloadStatus.COMPLETED, run)
                return
            }
            throw UnsafeResumeException("Partial file missing")
        }
        verifyRestoredBytes()
        val expected = synchronized(stateLock) { segments.filter { it.downloadedBytes > 0 }.maxOfOrNull { it.startByte + it.downloadedBytes } ?: 0L }
        if (partFile.length() < expected) throw UnsafeResumeException("Partial file is shorter than saved progress")
        if (segments.any { it.hasRemainingBytes } && (item.metadata.validator == null || item.totalBytes <= 0)) {
            throw UnsafeResumeException("Resource has no safe resume validator/length; partial data preserved")
        }
        val remainingNeeded = (item.totalBytes - partFile.length()).coerceAtLeast(0L)
        if (remainingNeeded > 0L) {
            val usable = nearestExistingDirectory(partFile)?.usableSpace ?: 0L
            if (usable in 1 until remainingNeeded) {
                throw InsufficientStorageException("Insufficient free space: $usable < $remainingNeeded")
            }
        }
        ensureSegmentHashers()
        val output = SegmentFileWriter(partFile.path, item.totalBytes)
        writer = output
        updateStatus(DownloadStatus.DOWNLOADING, run)
        val pending = synchronized(stateLock) { segments.filter { it.hasRemainingBytes } }
        if (pending.isNotEmpty()) {
            val queue = ConcurrentLinkedQueue(pending)
            val workerCount = minOf(pending.size, maxWorkersPerDownload)
            coroutineScope {
                repeat(workerCount) { idx ->
                    val acquired = resolvedGlobalPermits.tryAcquire()
                    if (idx > 0 && !acquired) return@repeat
                    launch {
                        try {
                            resolvedBufferPool.useBuffer { sharedBuf ->
                                while (true) {
                                    val segment = queue.poll() ?: break
                                    worker(segment, output, run).download(sharedBuffer = sharedBuf)
                                }
                            }
                        } finally {
                            if (acquired) resolvedGlobalPermits.release()
                        }
                    }
                }
            }
        }
        finalize(output, run)
    }

    private data class Blake3VerifyTarget(
        val segment: DownloadSegment,
        val length: Long,
        val expectedChecksum: String,
        val keepHasher: Boolean,
    )

    /**
     * Failed runs release native hashers to bound memory. Before continuing in-process,
     * rebuild each partially downloaded segment's hasher from the verified bytes on disk so
     * the persisted checkpoint always covers the whole segment prefix, not just new bytes.
     */
    private suspend fun ensureSegmentHashers() {
        val missing = synchronized(stateLock) {
            segments.filter { it.downloadedBytes > 0 && it.hasRemainingBytes && !it.hasActiveHasher() }
        }
        if (missing.isEmpty()) return
        val blake3Targets = ArrayList<Blake3VerifyTarget>()
        val sha256Missing = ArrayList<Pair<DownloadSegment, String>>()
        for (segment in missing) {
            val expected = segment.checksum()
                ?: throw UnsafeResumeException("Saved partial bytes have no integrity checkpoint")
            if (SegmentHasher.isBlake3Checksum(expected)) {
                blake3Targets.add(
                    Blake3VerifyTarget(
                        segment = segment,
                        length = segment.downloadedBytes,
                        expectedChecksum = expected,
                        keepHasher = true,
                    ),
                )
            } else {
                sha256Missing.add(segment to expected)
            }
        }
        if (blake3Targets.isNotEmpty()) {
            if (!NexaNative.isAvailable) {
                throw UnsafeResumeException("Native BLAKE3 verifier unavailable for saved checkpoint")
            }
            verifyBlake3SegmentsNative(blake3Targets)
        }
        if (sha256Missing.isNotEmpty()) {
            java.nio.channels.FileChannel.open(partFile.toPath(), java.nio.file.StandardOpenOption.READ).use { channel ->
                coroutineScope {
                    sha256Missing.forEach { (segment, expected) ->
                        launch(Dispatchers.IO) { rebuildSha256SegmentHasher(channel, segment, expected) }
                    }
                }
            }
        }
    }

    private suspend fun rebuildSha256SegmentHasher(
        channel: java.nio.channels.FileChannel,
        segment: DownloadSegment,
        expected: String,
    ) {
        val hasher = Sha256SegmentHasher()
        try {
            resolvedBufferPool.useBuffer { buffer ->
                var position = segment.startByte
                var remaining = segment.downloadedBytes
                while (remaining > 0) {
                    coroutineContext.ensureActive()
                    buffer.clear()
                    buffer.limit(minOf(buffer.capacity().toLong(), remaining).toInt())
                    val read = channel.read(buffer, position)
                    if (read < 0) throw UnsafeResumeException("Partial file is shorter than saved progress")
                    if (read == 0) continue
                    buffer.flip()
                    hasher.update(buffer)
                    position += read
                    remaining -= read
                }
            }
            val actual = hasher.checksum() ?: throw IOException("Unable to compute segment checksum")
            if (actual != expected) throw UnsafeResumeException("Saved partial bytes failed integrity validation")
            segment.setRestoredHasher(hasher)
        } catch (e: Throwable) {
            hasher.close()
            throw e
        }
    }

    private suspend fun verifyRestoredBytes() {
        if (verifiedRestoredFile || restoredSegments.isEmpty()) return
        val toVerify = restoredSegments.filter { it.downloadedBytes > 0 }
        if (toVerify.isEmpty()) {
            verifiedRestoredFile = true
            return
        }
        val segmentMap = synchronized(stateLock) { segments.associateBy { it.startByte } }
        val blake3Targets = ArrayList<Blake3VerifyTarget>()
        val sha256States = ArrayList<PersistedSegment>()
        for (state in toVerify) {
            val expected = state.sha256
                ?: throw UnsafeResumeException("Saved partial bytes have no integrity checkpoint")
            if (SegmentHasher.isBlake3Checksum(expected)) {
                val seg = segmentMap.getValue(state.startByte)
                blake3Targets.add(
                    Blake3VerifyTarget(
                        segment = seg,
                        length = state.downloadedBytes,
                        expectedChecksum = expected,
                        keepHasher = seg.hasRemainingBytes,
                    ),
                )
            } else {
                sha256States.add(state)
            }
        }

        if (blake3Targets.isNotEmpty()) {
            if (!NexaNative.isAvailable) {
                throw UnsafeResumeException("Native BLAKE3 verifier unavailable for saved checkpoint")
            }
            verifyBlake3SegmentsNative(blake3Targets)
        }
        if (sha256States.isNotEmpty()) {
            verifySha256SegmentsKotlin(sha256States, segmentMap)
        }
        verifiedRestoredFile = true
    }

    private suspend fun verifyBlake3SegmentsNative(targets: List<Blake3VerifyTarget>) {
        coroutineContext.ensureActive()
        val n = targets.size
        val starts = LongArray(n) { targets[it].segment.startByte }
        val lengths = LongArray(n) { targets[it].length }
        val expectedHexes = Array(n) { SegmentHasher.stripBlake3Prefix(targets[it].expectedChecksum) }
        val keepFlags = IntArray(n) { if (targets[it].keepHasher) 1 else 0 }

        val cancelToken = NexaNative.createCancelToken()
        val cancelHook = if (cancelToken > 0L) {
            coroutineContext.job.invokeOnCompletion { NexaNative.cancelToken(cancelToken) }
        } else {
            null
        }
        val handles = try {
            withContext(Dispatchers.IO) {
                NexaNative.verifyBlake3Segments(
                    partFile.absolutePath,
                    starts,
                    lengths,
                    expectedHexes,
                    keepFlags,
                    cancelToken = cancelToken,
                )
            }
        } finally {
            cancelHook?.dispose()
            if (cancelToken > 0L) NexaNative.releaseCancelToken(cancelToken)
        } ?: throw IOException("Native segment verification failed")

        if (handles.size == 1 && handles[0] < 0L) {
            when (handles[0]) {
                NexaNative.VERIFY_ERR_CANCELLED -> throw CancellationException("Resume verification cancelled")
                NexaNative.VERIFY_ERR_EOF -> throw java.io.EOFException("Saved partial file truncated")
                NexaNative.VERIFY_ERR_MISMATCH ->
                    throw UnsafeResumeException("Saved partial bytes failed integrity validation")
                else -> throw IOException("Failed to read saved partial file during verification")
            }
        }
        if (handles.size != n) {
            handles.forEach { if (it > 0L) NexaNative.blake3Release(it) }
            throw IOException("Unexpected native verification result size: ${handles.size}")
        }
        for (i in 0 until n) {
            val h = handles[i]
            if (h > 0L) {
                targets[i].segment.setRestoredHasher(NativeBlake3SegmentHasher.fromHandle(h))
            }
        }
    }

    private suspend fun verifySha256SegmentsKotlin(
        states: List<PersistedSegment>,
        segmentMap: Map<Long, DownloadSegment>,
    ) {
        java.nio.channels.FileChannel.open(partFile.toPath(), java.nio.file.StandardOpenOption.READ).use { channel ->
            coroutineScope {
                states.map { state ->
                    async(Dispatchers.IO) {
                        val expected = state.sha256
                            ?: throw UnsafeResumeException("Saved partial bytes have no integrity checkpoint")
                        val digest = java.security.MessageDigest.getInstance("SHA-256")
                        resolvedBufferPool.useBuffer { buffer ->
                            var position = state.startByte
                            var remaining = state.downloadedBytes
                            while (remaining > 0) {
                                coroutineContext.ensureActive()
                                buffer.clear()
                                buffer.limit(minOf(buffer.capacity().toLong(), remaining).toInt())
                                val read = channel.read(buffer, position)
                                if (read < 0) throw java.io.EOFException("Saved partial file truncated")
                                if (read == 0) continue
                                buffer.flip()
                                digest.update(buffer)
                                position += read
                                remaining -= read
                            }
                        }
                        val checksum = Sha256SegmentHasher.formatHex(
                            (digest.clone() as java.security.MessageDigest).digest(),
                        )
                        if (checksum != expected) {
                            throw UnsafeResumeException("Saved partial bytes failed integrity validation")
                        }
                        segmentMap.getValue(state.startByte).setRestoredDigest(digest)
                    }
                }.awaitAll()
            }
        }
    }

    private fun worker(
        segment: DownloadSegment,
        output: SegmentFileWriter,
        run: Run,
        onRangeConfirmed: () -> Unit = {},
    ) = SegmentDownloader(
        client,
        item,
        segment,
        output,
        bandwidthLimiter,
        stateLock,
        { progress(run) },
        calls,
        bufferSize = resolvedBufferPool.bufferSize,
        retryBaseDelayMillis = retryBaseDelayMillis,
        onRangeConfirmed = onRangeConfirmed,
        bufferPool = resolvedBufferPool,
    )

    private fun progress(run: Run) {
        if (run.cancelled) return
        val now = System.nanoTime()
        // Lock-free fast path: most progress callbacks arrive between 250 ms ticks.
        if (now - lastTick < 250_000_000) return
        synchronized(stateLock) {
            if (run.cancelled || now - lastTick < 250_000_000) return
            lastTick = now
            item.downloadedBytes = segments.sumOf { it.effectiveDownloadedBytes }
            val elapsed = now - speedStart
            if (elapsed >= 1_000_000_000) {
                item.downloadSpeedBytesPerSecond = ((item.downloadedBytes - speedBytes).toDouble() * 1_000_000_000 / elapsed).toLong()
                speedStart = now
                speedBytes = item.downloadedBytes
            }
            item.etaSeconds = if (item.totalBytes > 0 && item.downloadSpeedBytesPerSecond > 0)
                (item.totalBytes - item.downloadedBytes) / item.downloadSpeedBytesPerSecond else -1
        }
        onProgress(this)
    }

    fun snapshotProgress(allowRestoredFallback: Boolean = true): ProgressSnapshot {
        val (snapshotSegments, total) = synchronized(stateLock) { segments to item.totalBytes }
        val current = if (snapshotSegments.isNotEmpty()) snapshotSegments.map { segment ->
            val (bytes, computedSha) = segment.snapshotBytesAndChecksum()
            val sha = if (restoredSegments.isNotEmpty() && !verifiedRestoredFile) {
                restoredSegments.firstOrNull { it.startByte == segment.startByte }?.sha256
            } else {
                computedSha
            }
            PersistedSegment(segment.startByte, segment.endByte, bytes, segment.status == SegmentStatus.COMPLETED, sha)
        } else if (allowRestoredFallback) restoredSegments else emptyList()
        return ProgressSnapshot(
            if (current.isNotEmpty()) current.sumOf { it.downloadedBytes } else item.downloadedBytes,
            total,
            current.filter { it.endByte >= it.startByte && it.endByte < Long.MAX_VALUE },
        )
    }

    private suspend fun finalize(output: SegmentFileWriter, run: Run) {
        coroutineContext.ensureActive()
        if (run.cancelled) return
        val bytes = synchronized(stateLock) { segments.sumOf { it.effectiveDownloadedBytes } }
        if (item.totalBytes >= 0 && bytes != item.totalBytes) throw IOException("Incomplete download: $bytes/${item.totalBytes}")
        output.force()
        output.close()
        writer = null
        coroutineContext.ensureActive()
        if (run.cancelled) return
        if (partFile.length() != bytes) throw IOException("Output length mismatch")
        // No REPLACE_EXISTING: never delete an unrelated file that claimed the target name.
        synchronized(stateLock) {
            if (run.cancelled) return
            try { Files.move(partFile.toPath(), File(item.filePath).toPath()) }
            catch (e: IOException) {
                item.errorMessage = if (isOutOfSpace(e)) ERROR_INSUFFICIENT_STORAGE else ERROR_FINALIZE_FAILED
                throw e
            }
            item.totalBytes = bytes
            item.downloadedBytes = bytes
            item.downloadSpeedBytesPerSecond = 0
            item.etaSeconds = 0
            segments.forEach(DownloadSegment::close)
            run.terminal = true
            item.status = DownloadStatus.COMPLETED
            onStatusChange(this, DownloadStatus.COMPLETED)
        }
    }

    private fun updateStatus(status: DownloadStatus, run: Run) {
        synchronized(stateLock) {
            if (run.cancelled) return
            if (status == DownloadStatus.FAILED || status == DownloadStatus.COMPLETED) run.terminal = true
            item.status = status
            onStatusChange(this, status)
        }
    }
}
