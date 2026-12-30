package com.elewashy.nexa.feature.downloads.data.engine

import com.elewashy.nexa.feature.downloads.data.persistence.PersistedSegment
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.elewashy.nexa.feature.downloads.domain.usecase.LinkRefreshResult
import com.elewashy.nexa.nativebridge.NexaNative
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
    private val parkedStreamIdleTimeoutMillis: Long = DEFAULT_PARKED_STREAM_IDLE_MS,
    private val onWillParkStream: (DownloadTask, String, Boolean) -> Boolean = { _, _, _ -> true },
    private val onStreamUnparked: (DownloadTask) -> Unit = {},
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
        const val HTTP2_MAX_STREAMS = 2
        private const val SAMPLE_BUDGET_NANOS = 200_000_000L
        private const val MIN_STEAL_ETA_MILLIS = 400L
        private const val DEFAULT_THROTTLE_COOLDOWN_MS = 1_000L
        private const val MAX_THROTTLE_COOLDOWN_MS = 60_000L
        private const val SOFT_PAUSE_GRACE_MS = 1_000L
        const val DEFAULT_PARKED_STREAM_IDLE_MS = 180_000L
        private val streamHousekeepingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        internal fun isMultiplexedProtocol(protocol: Protocol): Boolean =
            protocol == Protocol.HTTP_2 || protocol == Protocol.H2_PRIOR_KNOWLEDGE

        internal fun isOutOfSpace(error: Throwable): Boolean = DownloadHttp.isStorageExhausted(error)
        private const val FAST_SINGLE_STREAM_BYTES_PER_SECOND = 32L * 1024 * 1024
        private const val LIMIT_SATURATION_RATIO = 0.75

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
        val softPauseSignal = SoftPauseSignal()
        val softPaused: Boolean get() = softPauseSignal.paused
        @Volatile var parked = false
        @Volatile var terminal = false
        @Volatile var canSoftPause: () -> Boolean = { false }
        @Volatile var softPauseWatchdog: Job? = null
        @Volatile var job: Job? = null
    }
    private class ParkedStream(
        val call: Call,
        val response: okhttp3.Response,
        val offset: Long,
        val host: String,
        val isMultiplexed: Boolean,
        val idleTimer: Job,
    ) {
        fun close() {
            idleTimer.cancel()
            try { call.cancel() } catch (_: Exception) {}
            try { response.close() } catch (_: Exception) {}
        }
    }
    @Volatile private var currentRun: Run? = null
    @Volatile private var writer: SegmentFileWriter? = null
    @Volatile internal var activeHost: String? = null
    private val parkedStreamLock = Any()
    private var parkedStream: ParkedStream? = null
    internal val hasParkedStream: Boolean get() = synchronized(parkedStreamLock) { parkedStream != null }
    private val partFile get() = File(item.filePath + PART_SUFFIX)
    private val speedTracker = DownloadSpeedTracker()

    fun start(parentScope: CoroutineScope) = launch(parentScope)
    fun resume(parentScope: CoroutineScope) = launch(parentScope)

    private fun launch(scope: CoroutineScope): Job {
        val previousRun = currentRun
        val previousJob = previousRun?.job
        // Ignore a duplicate start while the same transfer is still running, but allow a
        // resume that arrives while a cancelled/soft-paused/failed run is still finishing cleanup.
        if (previousJob?.isActive == true &&
            !previousRun.cancelled &&
            !previousRun.softPaused &&
            !previousRun.terminal
        ) return previousJob
        val run = Run()
        val job = scope.launch(Dispatchers.IO) {
            previousJob?.join()
            try {
                coroutineContext.ensureActive()
                if (run.cancelled || run.softPaused) return@launch
                item.errorMessage = null
                item.downloadSpeedBytesPerSecond = 0
                speedTracker.reset(item.downloadedBytes)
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
            } catch (_: StreamParkedException) {
                // Stream was parked cleanly for lossless resume; status is already PAUSED.
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                if (!run.cancelled && !run.softPaused) {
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
                activeHost = null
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
        pauseAndReportSoftPark(allowStreamPark = true)
    }

    /**
     * Pauses this download. When [allowStreamPark] is `true`, returns `true` if an active
     * single-stream HTTP response is being parked cleanly for lossless in-session resume
     * (allowing the caller to let the worker exit cleanly instead of hard-cancelling the
     * socket immediately). Pass `allowStreamPark = false` on network loss, FGS timeout, or
     * memory pressure so sockets close immediately.
     */
    internal fun pauseAndReportSoftPark(allowStreamPark: Boolean = true): Boolean {
        val run = currentRun
        val alreadyCompleted = synchronized(stateLock) {
            if (item.status == DownloadStatus.COMPLETED) return@synchronized true
            if (allowStreamPark && run != null && !run.cancelled && !run.terminal && run.canSoftPause()) {
                run.softPauseSignal.paused = true
            } else {
                run?.cancelled = true
            }
            false
        }
        if (alreadyCompleted) return false
        if (!allowStreamPark) {
            evictParkedStream()
        }
        val softPausing = run != null && run.softPaused && !run.cancelled
        if (softPausing) {
            val targetRun = run
            targetRun.softPauseWatchdog = streamHousekeepingScope.launch {
                delay(SOFT_PAUSE_GRACE_MS)
                val shouldHardCancel = synchronized(parkedStreamLock) {
                    if (targetRun.parked || targetRun.terminal || targetRun.cancelled) {
                        false
                    } else {
                        targetRun.cancelled = true
                        true
                    }
                }
                if (shouldHardCancel) {
                    targetRun.job?.cancel()
                    cancelCalls()
                }
            }
        } else {
            run?.job?.cancel()
            cancelCalls()
        }
        synchronized(stateLock) {
            if (item.status == DownloadStatus.COMPLETED) return false
            item.downloadedBytes = segments.sumOf { it.effectiveDownloadedBytes }.takeIf { segments.isNotEmpty() } ?: item.downloadedBytes
            item.downloadSpeedBytesPerSecond = 0
            item.status = DownloadStatus.PAUSED
            onStatusChange(this, DownloadStatus.PAUSED)
        }
        return softPausing
    }

    fun cancel(cleanupScope: CoroutineScope? = null): Job {
        val run = currentRun
        synchronized(stateLock) {
            run?.cancelled = true
            item.status = DownloadStatus.CANCELLED
            onStatusChange(this, DownloadStatus.CANCELLED)
        }
        evictParkedStream()
        run?.job?.cancel()
        cancelCalls()
        val previous = run?.job
        val path = partFile
        val cleanup = (cleanupScope ?: CoroutineScope(Dispatchers.IO)).launch(Dispatchers.IO) {
            previous?.join()
            evictParkedStream()
            closeAllSegmentHashers()
            path.delete()
        }
        return cleanup
    }

    fun cleanup(): Job? {
        val run = currentRun
        synchronized(stateLock) { run?.cancelled = true }
        evictParkedStream()
        val previous = run?.job
        previous?.cancel()
        cancelCalls()
        if (previous == null || previous.isCompleted) {
            evictParkedStream()
            closeAllSegmentHashers()
            return null
        }
        // Wait for workers to stop before releasing hashers so no worker can update a closed handle.
        return CoroutineScope(Dispatchers.IO).launch {
            previous.join()
            evictParkedStream()
            closeAllSegmentHashers()
        }
    }

    /** Closes and discards any parked HTTP stream (e.g. on network interface switch or idle expiry). */
    internal fun evictParkedStream() {
        val existing = synchronized(parkedStreamLock) {
            val current = parkedStream
            parkedStream = null
            current
        }
        if (existing != null) {
            existing.close()
            onStreamUnparked(this)
        }
    }

    private fun parkStream(streamScope: StreamParkingScope, offset: Long, run: Run) {
        val host = streamScope.response.request.url.host
        val isMultiplexed = isMultiplexedProtocol(streamScope.response.protocol)
        if (!onWillParkStream(this, host, isMultiplexed)) {
            // Engine declined parking (e.g. active peer download on the same HTTP/2 host);
            // leave streamScope attached so withManagedCallResponse closes it immediately.
            run.terminal = true
            run.softPauseWatchdog?.cancel()
            run.softPauseWatchdog = null
            return
        }
        var parkedNow = false
        var previous: ParkedStream? = null
        synchronized(parkedStreamLock) {
            if (run.cancelled) {
                // Race with cancel/cleanup: leave streamScope attached for immediate close.
            } else {
                streamScope.detach()
                previous = parkedStream
                val timer = streamHousekeepingScope.launch {
                    delay(parkedStreamIdleTimeoutMillis)
                    evictParkedStream()
                }
                parkedStream = ParkedStream(streamScope.call, streamScope.response, offset, host, isMultiplexed, timer)
                run.parked = true
                run.terminal = true
                parkedNow = true
            }
        }
        previous?.close()
        if (!parkedNow) {
            onStreamUnparked(this)
        }
        run.softPauseWatchdog?.cancel()
        run.softPauseWatchdog = null
    }

    private fun hasValidParkedStream(pending: List<DownloadSegment>): Boolean {
        val single = pending.singleOrNull() ?: return false
        return synchronized(parkedStreamLock) {
            val p = parkedStream ?: return@synchronized false
            !p.call.isCanceled() && p.offset == single.currentOffset
        }
    }

    private fun takeValidParkedStream(pending: List<DownloadSegment>): ParkedStream? {
        val single = pending.singleOrNull()
        val stale: ParkedStream?
        val valid = synchronized(parkedStreamLock) {
            val p = parkedStream
            parkedStream = null
            if (p != null && single != null && !p.call.isCanceled() && p.offset == single.currentOffset) {
                stale = null
                p
            } else {
                stale = p
                null
            }
        }
        if (stale != null) {
            stale.close()
            onStreamUnparked(this)
        }
        if (valid != null) {
            valid.idleTimer.cancel()
            onStreamUnparked(this)
        }
        return valid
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
        evictParkedStream()
        updateStatus(DownloadStatus.PENDING, run)
        withManagedCallResponse(
            call = client.newCall(DownloadHttp.request(item)),
            existingResponse = null,
            calls = calls,
        ) { initialScope ->
            val initialCall = initialScope.call
            val response = initialScope.response
            activeHost = response.request.url.host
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
            val multiplexedProtocol = AtomicBoolean(isMultiplexedProtocol(response.protocol))
            val effectiveMaxWorkers = if (multiplexedProtocol.get()) {
                minOf(maxWorkersPerDownload, HTTP2_MAX_STREAMS)
            } else {
                maxWorkersPerDownload
            }
            val canSplit = total >= 1024 * 1024 && item.metadata.validator != null && response.header("Accept-Ranges").equals("bytes", true)
            val sampleCap = 256 * 1024L
            val initialProbeSegments = if (canSplit) {
                listOf(
                    DownloadSegment(0, 0, sampleCap - 1),
                    DownloadSegment(1, sampleCap, total - 1),
                )
            } else {
                SegmentPlan.createSingleSegment(total)
            }
            synchronized(stateLock) {
                segments.forEach(DownloadSegment::close)
                segments = initialProbeSegments
                item.downloadedBytes = 0
            }
            speedTracker.reset(0L)
            if (partFile.exists() && !partFile.delete()) throw IOException("Cannot clear stale partial file")
            val output = SegmentFileWriter(partFile.path, total)
            writer = output
            // setLength is sparse sizing, not physical disk-space reservation.
            if (total > 0) output.preAllocate()
            updateStatus(DownloadStatus.DOWNLOADING, run)
            var rangeRefusedFinal = false
            var parkedDuringInitialFinal = false
            var firstActiveSegment: DownloadSegment? = null
            resolvedBufferPool.useBuffer { primaryBuf ->
                if (canSplit) {
                    val sample = initialProbeSegments[0]
                    val placeholder = initialProbeSegments[1]
                    val started = System.nanoTime()
                    // Time-bounded probe: a fast link finishes 256 KiB in a few ms, while a slow
                    // link stops after the budget and still gets parallel ranges immediately.
                    worker(sample, output, run).download(
                        initialResponse = response,
                        deadlineNanos = started + SAMPLE_BUDGET_NANOS,
                        sharedBuffer = primaryBuf,
                    )
                    val elapsed = (System.nanoTime() - started).coerceAtLeast(1)
                    val sampledBytes = sample.effectiveDownloadedBytes
                    val sampledRate = sampledBytes.toDouble() * 1_000_000_000.0 / elapsed
                    val activeLimit = bandwidthLimiter.currentLimitBytesPerSecond
                    val limitSaturated = activeLimit > 0L && sampledRate >= activeLimit * LIMIT_SATURATION_RATIO
                    val cannotBeneficiallySplit = (total - sampledBytes) < SegmentPlan.MIN_SPLIT_BYTES || effectiveMaxWorkers <= 1
                    val singleStreamSufficient = sampledBytes > 0L &&
                        (sampledRate >= FAST_SINGLE_STREAM_BYTES_PER_SECOND || limitSaturated || cannotBeneficiallySplit)
                    if (singleStreamSufficient) {
                        // Extend the probe segment directly to cover the full file, reusing its
                        // live native BLAKE3 hasher and avoiding a second segment/worker setup.
                        synchronized(stateLock) {
                            placeholder.close()
                            sample.extendEndByte(total - 1)
                            segments = listOf(sample)
                        }
                    } else {
                        val remainder = SegmentPlan.createSegments(
                            totalSize = total - sampledBytes,
                            startOffset = sampledBytes,
                            startId = 1,
                            maxSegments = effectiveMaxWorkers,
                        )
                        synchronized(stateLock) {
                            placeholder.close()
                            // Probe segment is final once we split; cache its checksum and release
                            // its native BLAKE3 handle immediately rather than holding it until finalize().
                            sample.close()
                            if (sampledBytes > 0L) {
                                segments = listOf(sample) + remainder
                            } else {
                                segments = remainder
                            }
                        }
                    }
                }
                val activeSegments = segments.filter { it.hasRemainingBytes }
                if (activeSegments.size == 1) {
                    // Single-stream fast path: stream directly on this coroutine using primaryBuf
                    // without launching child coroutines or allocating multi-worker coordination state.
                    val singleSegment = activeSegments[0]
                    run.canSoftPause = { true }
                    val primaryPermit = resolvedGlobalPermits.tryAcquire()
                    try {
                        worker(
                            singleSegment,
                            output,
                            run,
                            allowAsyncCommit = true,
                            softPauseSignal = run.softPauseSignal,
                        ).download(
                            initialResponse = response,
                            sharedBuffer = primaryBuf,
                        )
                    } catch (_: StreamParkedException) {
                        parkStream(initialScope, singleSegment.currentOffset, run)
                        return@withManagedCallResponse
                    } finally {
                        run.canSoftPause = { false }
                        if (primaryPermit) resolvedGlobalPermits.release()
                    }
                } else if (activeSegments.size > 1) {
                    val rangeRefused = AtomicBoolean(false)
                    val rangeConfirmed = AtomicBoolean(false)
                    val initialWorkerDone = AtomicBoolean(false)
                    val initialResponseClosed = AtomicBoolean(false)
                    val parkedDuringInitial = AtomicBoolean(false)
                    val throttled = AtomicBoolean(false)
                    val targetWorkers = AtomicInteger(effectiveMaxWorkers)
                    val throttleUntilNanos = AtomicLong(0L)
                    val nextSegId = AtomicInteger((synchronized(stateLock) { segments.maxOfOrNull { it.id } ?: 0 }) + 1)
                    val rangeJobs = mutableListOf<Job>()
                    run.canSoftPause = { rangeRefused.get() && !initialWorkerDone.get() }

                    fun maybeCloseInitialResponse() {
                        if (initialWorkerDone.get() &&
                            rangeConfirmed.get() &&
                            !rangeRefused.get() &&
                            initialResponseClosed.compareAndSet(false, true)
                        ) {
                            try {
                                // Cancel the underlying Call before closing the response so OkHttp aborts
                                // the unread tail immediately instead of synchronously discarding for 100 ms.
                                initialCall.cancel()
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
                    val onThrottle: (Long?) -> Unit = { retryAfterMs ->
                        throttled.set(true)
                        reduceTargetWorkers(targetWorkers)
                        advanceThrottleCooldown(throttleUntilNanos, retryAfterMs)
                    }

                    val initialSegment = activeSegments.first()
                    firstActiveSegment = initialSegment
                    val rangeQueue = ConcurrentLinkedQueue(activeSegments.drop(1))
                    val extraWorkersDesired = minOf(rangeQueue.size, (effectiveMaxWorkers - 1).coerceAtLeast(0))
                    val queueLock = Any()
                    var liveWorkers = 1 // Worker 0 is always counted; extra workers increment as spawned.

                    fun pollOrStealLocked(isPrimary: Boolean): DownloadSegment? {
                        if (!isPrimary && liveWorkers > targetWorkers.get().coerceAtLeast(1) && liveWorkers > 1) {
                            liveWorkers--
                            return null
                        }
                        rangeQueue.poll()?.let { return it }
                        val canSteal = rangeConfirmed.get() &&
                            !rangeRefused.get() &&
                            !throttled.get() &&
                            !multiplexedProtocol.get() &&
                            liveWorkers <= targetWorkers.get()
                        if (canSteal) {
                            tryStealStragglerTail(nextSegId)?.let { return it }
                        }
                        liveWorkers--
                        return null
                    }

                    coroutineScope {
                        val primaryPermit = resolvedGlobalPermits.tryAcquire()
                        launch {
                            var accounted = true
                            try {
                                try {
                                    worker(
                                        initialSegment,
                                        output,
                                        run,
                                        onServerThrottle = onThrottle,
                                        softPauseSignal = run.softPauseSignal,
                                    ).download(
                                        initialResponse = response,
                                        sharedBuffer = primaryBuf,
                                    )
                                } catch (_: StreamParkedException) {
                                    parkedDuringInitial.set(true)
                                    return@launch
                                }
                                initialWorkerDone.set(true)
                                maybeCloseInitialResponse()
                                while (!rangeRefused.get()) {
                                    awaitThrottleCooldown(throttleUntilNanos)
                                    val nextSeg = synchronized(queueLock) {
                                        val seg = pollOrStealLocked(isPrimary = true)
                                        if (seg == null) accounted = false
                                        seg
                                    } ?: break
                                    try {
                                        worker(
                                            nextSeg,
                                            output,
                                            run,
                                            onRangeConfirmed = confirmRange,
                                            onServerThrottle = onThrottle,
                                        ).download(sharedBuffer = primaryBuf)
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
                            } finally {
                                if (accounted) synchronized(queueLock) { liveWorkers-- }
                                if (primaryPermit) resolvedGlobalPermits.release()
                            }
                        }

                        repeat(extraWorkersDesired) {
                            if (!resolvedGlobalPermits.tryAcquire()) return@repeat
                            synchronized(queueLock) { liveWorkers++ }
                            val job = launch {
                                var accounted = true
                                try {
                                    resolvedBufferPool.useBuffer { sharedBuf ->
                                        while (!rangeRefused.get()) {
                                            awaitThrottleCooldown(throttleUntilNanos)
                                            val seg = synchronized(queueLock) {
                                                val polled = pollOrStealLocked(isPrimary = false)
                                                if (polled == null) accounted = false
                                                polled
                                            } ?: break
                                            try {
                                                worker(
                                                    seg,
                                                    output,
                                                    run,
                                                    onRangeConfirmed = confirmRange,
                                                    onServerThrottle = onThrottle,
                                                    shouldYieldOnThrottle = {
                                                        synchronized(queueLock) {
                                                            if (seg.downloadedBytes == 0L &&
                                                                liveWorkers > targetWorkers.get().coerceAtLeast(1) &&
                                                                liveWorkers > 1
                                                            ) {
                                                                rangeQueue.offer(seg)
                                                                liveWorkers--
                                                                accounted = false
                                                                true
                                                            } else {
                                                                false
                                                            }
                                                        }
                                                    },
                                                ).download(sharedBuffer = sharedBuf)
                                            } catch (_: ThrottleYieldException) {
                                                return@useBuffer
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
                                    if (accounted) synchronized(queueLock) { liveWorkers-- }
                                    resolvedGlobalPermits.release()
                                }
                            }
                            synchronized(rangeJobs) {
                                if (rangeRefused.get()) job.cancel() else rangeJobs.add(job)
                            }
                        }
                    }
                    rangeRefusedFinal = rangeRefused.get()
                    parkedDuringInitialFinal = parkedDuringInitial.get()
                    run.canSoftPause = { false }
                }
                if (parkedDuringInitialFinal) {
                    val first = firstActiveSegment!!
                    synchronized(stateLock) {
                        segments.filter { it.startByte > first.startByte }.forEach(DownloadSegment::close)
                        first.extendEndByte(total - 1)
                        segments = segments.takeWhile { it.startByte <= first.startByte }
                    }
                    parkStream(initialScope, first.currentOffset, run)
                    return@withManagedCallResponse
                }
                if (rangeRefusedFinal) {
                    // The original GET is still open at the first range boundary. Reuse it,
                    // overwriting all later ranges from that same representation without another GET.
                    val first = firstActiveSegment!!
                    val tail = DownloadSegment(first.id + 1, first.endByte + 1, total - 1)
                    synchronized(stateLock) {
                        segments.filter { it.startByte > first.startByte }.forEach(DownloadSegment::close)
                        segments = segments.takeWhile { it.startByte <= first.startByte } + tail
                    }
                    run.canSoftPause = { true }
                    try {
                        worker(
                            tail,
                            output,
                            run,
                            allowAsyncCommit = true,
                            allowRangeRetry = false,
                            softPauseSignal = run.softPauseSignal,
                        ).download(initialResponse = response, sharedBuffer = primaryBuf)
                    } catch (_: StreamParkedException) {
                        parkStream(initialScope, tail.currentOffset, run)
                        return@withManagedCallResponse
                    } finally {
                        run.canSoftPause = { false }
                    }
                }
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
        val initialPending = synchronized(stateLock) { segments.filter { it.hasRemainingBytes } }
        val parkedAvailable = hasValidParkedStream(initialPending)
        if (!parkedAvailable && initialPending.isNotEmpty() && (item.metadata.validator == null || item.totalBytes <= 0)) {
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
        speedTracker.reset(item.downloadedBytes)
        updateStatus(DownloadStatus.DOWNLOADING, run)
        val pending = synchronized(stateLock) { segments.filter { it.hasRemainingBytes } }
        val parked = takeValidParkedStream(pending)
        if (parked != null) {
            activeHost = parked.host
            val singleSegment = pending.single()
            val primaryPermit = resolvedGlobalPermits.tryAcquire()
            val adoptedCompleted = try {
                resolvedBufferPool.useBuffer { sharedBuf ->
                    withManagedCallResponse(
                        call = parked.call,
                        existingResponse = parked.response,
                        calls = calls,
                    ) { adoptedScope ->
                        run.canSoftPause = { true }
                        try {
                            worker(
                                singleSegment,
                                output,
                                run,
                                allowAsyncCommit = true,
                                allowRangeRetry = false,
                                softPauseSignal = run.softPauseSignal,
                            ).download(
                                initialResponse = adoptedScope.response,
                                sharedBuffer = sharedBuf,
                            )
                        } catch (_: StreamParkedException) {
                            parkStream(adoptedScope, singleSegment.currentOffset, run)
                            throw StreamParkedException()
                        } finally {
                            run.canSoftPause = { false }
                        }
                    }
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: StreamParkedException) {
                throw e
            } catch (e: java.io.IOException) {
                if (DownloadHttp.isStorageExhausted(e)) throw e
                // The server or network closed the idle stream while paused; fall back
                // transparently to normal HTTP Range resumption (or matching-200 restart).
                false
            } finally {
                if (primaryPermit) resolvedGlobalPermits.release()
            }
            if (adoptedCompleted) {
                finalize(output, run)
                return
            }
            if (item.metadata.validator == null || item.totalBytes <= 0) {
                throw UnsafeResumeException("Resource has no safe resume validator/length; partial data preserved")
            }
        }
        val remainingPending = synchronized(stateLock) { segments.filter { it.hasRemainingBytes } }
        if (remainingPending.isNotEmpty()) {
            val queue = ConcurrentLinkedQueue(remainingPending)
            val workerCount = minOf(remainingPending.size, maxWorkersPerDownload)
            val multiplexedProtocol = AtomicBoolean(false)
            val throttled = AtomicBoolean(false)
            val rangeConfirmed = AtomicBoolean(false)
            val fullRestartClaimed = AtomicBoolean(false)
            val targetWorkers = AtomicInteger(workerCount)
            val throttleUntilNanos = AtomicLong(0L)
            val nextSegId = AtomicInteger((synchronized(stateLock) { segments.maxOfOrNull { it.id } ?: 0 }) + 1)
            val queueLock = Any()
            val workerJobs = arrayOfNulls<Job>(workerCount)
            var liveWorkers = 0

            val onThrottle: (Long?) -> Unit = { retryAfterMs ->
                throttled.set(true)
                reduceTargetWorkers(targetWorkers)
                advanceThrottleCooldown(throttleUntilNanos, retryAfterMs)
            }
            val onProtocol: (Protocol) -> Unit = { proto ->
                if (isMultiplexedProtocol(proto) && multiplexedProtocol.compareAndSet(false, true)) {
                    capTargetWorkers(targetWorkers, HTTP2_MAX_STREAMS)
                }
            }

            coroutineScope {
                repeat(workerCount) { idx ->
                    if (fullRestartClaimed.get()) return@repeat
                    val isPrimary = idx == 0
                    val acquired = resolvedGlobalPermits.tryAcquire()
                    if (!isPrimary && !acquired) return@repeat
                    synchronized(queueLock) { liveWorkers++ }
                    val workerAccounted = AtomicBoolean(true)
                    val permitReleased = AtomicBoolean(false)
                    fun releaseWorkerCountLocked() {
                        if (workerAccounted.compareAndSet(true, false)) {
                            liveWorkers--
                        }
                    }
                    fun releaseAllResources() {
                        if (workerAccounted.compareAndSet(true, false)) {
                            synchronized(queueLock) { liveWorkers-- }
                        }
                        if (acquired && permitReleased.compareAndSet(false, true)) {
                            resolvedGlobalPermits.release()
                        }
                    }
                    val job = launch(start = CoroutineStart.LAZY) {
                        try {
                            resolvedBufferPool.useBuffer { sharedBuf ->
                                while (!fullRestartClaimed.get()) {
                                    awaitThrottleCooldown(throttleUntilNanos)
                                    val segment = synchronized(queueLock) {
                                        if (fullRestartClaimed.get()) {
                                            releaseWorkerCountLocked()
                                            return@synchronized null
                                        }
                                        if (!isPrimary &&
                                            liveWorkers > targetWorkers.get().coerceAtLeast(1) &&
                                            liveWorkers > 1
                                        ) {
                                            releaseWorkerCountLocked()
                                            return@synchronized null
                                        }
                                        queue.poll()?.let { return@synchronized it }
                                        val canSteal = !throttled.get() &&
                                            !multiplexedProtocol.get() &&
                                            !fullRestartClaimed.get() &&
                                            liveWorkers <= targetWorkers.get()
                                        if (canSteal) {
                                            tryStealStragglerTail(nextSegId)?.let { return@synchronized it }
                                        }
                                        releaseWorkerCountLocked()
                                        null
                                    } ?: break
                                    try {
                                        worker(
                                            segment,
                                            output,
                                            run,
                                            onRangeConfirmed = { rangeConfirmed.set(true) },
                                            onServerThrottle = onThrottle,
                                            onProtocolDetected = onProtocol,
                                            shouldYieldOnThrottle = {
                                                synchronized(queueLock) {
                                                    if (!isPrimary &&
                                                        segment.downloadedBytes == 0L &&
                                                        liveWorkers > targetWorkers.get().coerceAtLeast(1) &&
                                                        liveWorkers > 1
                                                    ) {
                                                        queue.offer(segment)
                                                        releaseWorkerCountLocked()
                                                        true
                                                    } else {
                                                        false
                                                    }
                                                }
                                            },
                                            onFullResponseOnRange = fullRestart@{ streamScope, directBuf ->
                                                if (rangeConfirmed.get()) {
                                                    return@fullRestart FullResponseOutcome.REJECT
                                                }
                                                if (!fullRestartClaimed.compareAndSet(false, true)) {
                                                    return@fullRestart FullResponseOutcome.CLAIMED_BY_OTHER
                                                }
                                                synchronized(queueLock) { queue.clear() }
                                                val siblings = synchronized(workerJobs) {
                                                    workerJobs.indices.filter { it != idx }.mapNotNull { workerJobs[it] }
                                                }
                                                siblings.forEach { it.cancel() }
                                                siblings.forEach { it.join() }

                                                val fullSegment = DownloadSegment(0, 0L, item.totalBytes - 1L)
                                                synchronized(stateLock) {
                                                    segments.forEach(DownloadSegment::close)
                                                    segments = listOf(fullSegment)
                                                    item.downloadedBytes = 0L
                                                    item.downloadSpeedBytesPerSecond = 0L
                                                    item.etaSeconds = -1L
                                                }
                                                verifiedRestoredFile = true
                                                speedTracker.reset(0L)
                                                onProgress(this@DownloadTask)
                                                run.canSoftPause = { true }
                                                try {
                                                    worker(
                                                        fullSegment,
                                                        output,
                                                        run,
                                                        onProtocolDetected = onProtocol,
                                                        allowAsyncCommit = true,
                                                        allowRangeRetry = false,
                                                        softPauseSignal = run.softPauseSignal,
                                                    ).download(initialResponse = streamScope.response, sharedBuffer = directBuf)
                                                } catch (_: StreamParkedException) {
                                                    parkStream(streamScope, fullSegment.currentOffset, run)
                                                    throw StreamParkedException()
                                                } finally {
                                                    run.canSoftPause = { false }
                                                }
                                                FullResponseOutcome.HANDLED
                                            },
                                        ).download(sharedBuffer = sharedBuf)
                                    } catch (_: ThrottleYieldException) {
                                        return@useBuffer
                                    } catch (_: FullRestartClaimedException) {
                                        return@useBuffer
                                    }
                                }
                            }
                        } finally {
                            releaseAllResources()
                        }
                    }
                    job.invokeOnCompletion { releaseAllResources() }
                    val shouldStart = synchronized(workerJobs) {
                        if (fullRestartClaimed.get()) {
                            false
                        } else {
                            workerJobs[idx] = job
                            true
                        }
                    }
                    if (shouldStart) {
                        job.start()
                    } else {
                        job.cancel()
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

    private fun tryStealStragglerTail(nextSegId: AtomicInteger): DownloadSegment? {
        val now = System.nanoTime()
        return synchronized(stateLock) {
            val donor = segments
                .asSequence()
                .filter {
                    it.status == SegmentStatus.DOWNLOADING &&
                        it.remainingBytes >= DownloadSegment.MIN_STEAL_DONOR_REMAINING_BYTES &&
                        it.estimatedRemainingMillis(now) >= MIN_STEAL_ETA_MILLIS
                }
                .maxByOrNull { it.remainingBytes }
                ?: return@synchronized null
            val stolen = donor.splitTailHalf(nextSegId.getAndIncrement()) ?: return@synchronized null
            segments = (segments + stolen).sortedBy { it.startByte }
            stolen
        }
    }

    private fun reduceTargetWorkers(targetWorkers: AtomicInteger) {
        while (true) {
            val cur = targetWorkers.get()
            val next = (cur / 2).coerceAtLeast(1)
            if (cur == next || targetWorkers.compareAndSet(cur, next)) return
        }
    }

    private fun capTargetWorkers(targetWorkers: AtomicInteger, cap: Int) {
        val boundedCap = cap.coerceAtLeast(1)
        while (true) {
            val cur = targetWorkers.get()
            if (cur <= boundedCap || targetWorkers.compareAndSet(cur, boundedCap)) return
        }
    }

    private fun advanceThrottleCooldown(throttleUntilNanos: AtomicLong, retryAfterMs: Long?) {
        val cooldownMs = (retryAfterMs ?: retryBaseDelayMillis.coerceAtMost(DEFAULT_THROTTLE_COOLDOWN_MS))
            .coerceIn(0L, MAX_THROTTLE_COOLDOWN_MS)
        if (cooldownMs <= 0L) return
        val deadline = System.nanoTime() + cooldownMs * 1_000_000L
        while (true) {
            val existing = throttleUntilNanos.get()
            if (deadline <= existing || throttleUntilNanos.compareAndSet(existing, deadline)) return
        }
    }

    private suspend fun awaitThrottleCooldown(throttleUntilNanos: AtomicLong) {
        val remainingNanos = throttleUntilNanos.get() - System.nanoTime()
        if (remainingNanos > 0L) {
            delay((remainingNanos + 999_999L) / 1_000_000L)
        }
    }

    private fun worker(
        segment: DownloadSegment,
        output: SegmentFileWriter,
        run: Run,
        onRangeConfirmed: () -> Unit = {},
        onServerThrottle: (Long?) -> Unit = {},
        shouldYieldOnThrottle: () -> Boolean = { false },
        onProtocolDetected: (Protocol) -> Unit = {},
        allowAsyncCommit: Boolean = false,
        allowRangeRetry: Boolean = true,
        onFullResponseOnRange: (suspend (StreamParkingScope, java.nio.ByteBuffer) -> FullResponseOutcome)? = null,
        softPauseSignal: SoftPauseSignal? = null,
    ) = SegmentDownloader(
        client,
        item,
        segment,
        output,
        bandwidthLimiter,
        stateLock,
        ProgressSink { delta, nowNanos -> progress(delta, nowNanos, run) },
        calls,
        bufferSize = resolvedBufferPool.bufferSize,
        retryBaseDelayMillis = retryBaseDelayMillis,
        onRangeConfirmed = onRangeConfirmed,
        bufferPool = resolvedBufferPool,
        onServerThrottle = onServerThrottle,
        shouldYieldOnThrottle = shouldYieldOnThrottle,
        onProtocolDetected = onProtocolDetected,
        allowAsyncCommit = allowAsyncCommit,
        allowRangeRetry = allowRangeRetry,
        onFullResponseOnRange = onFullResponseOnRange,
        softPauseSignal = softPauseSignal,
    )

    private fun progress(deltaBytes: Long, nowNanos: Long, run: Run) {
        if (run.cancelled || run.softPaused) return
        val snapshot = speedTracker.recordAndMaybeSample(deltaBytes, item.totalBytes, nowNanos) ?: return
        synchronized(stateLock) {
            if (run.cancelled || run.softPaused) return
            item.downloadedBytes = snapshot.totalBytes
            item.downloadSpeedBytesPerSecond = snapshot.speedBytesPerSecond
            item.etaSeconds = snapshot.etaSeconds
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
        if (run.cancelled || run.softPaused) return
        val bytes = synchronized(stateLock) { segments.sumOf { it.effectiveDownloadedBytes } }
        if (item.totalBytes >= 0 && bytes != item.totalBytes) throw IOException("Incomplete download: $bytes/${item.totalBytes}")
        output.force()
        output.close()
        writer = null
        coroutineContext.ensureActive()
        if (run.cancelled || run.softPaused) return
        if (partFile.length() != bytes) throw IOException("Output length mismatch")
        // No REPLACE_EXISTING: never delete an unrelated file that claimed the target name.
        synchronized(stateLock) {
            if (run.cancelled || run.softPaused) return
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
            if (run.cancelled || run.softPaused) return
            if (status == DownloadStatus.FAILED || status == DownloadStatus.COMPLETED) run.terminal = true
            item.status = status
            onStatusChange(this, status)
        }
    }
}
