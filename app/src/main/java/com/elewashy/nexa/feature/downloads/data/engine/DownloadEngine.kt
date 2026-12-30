package com.elewashy.nexa.feature.downloads.data.engine

import android.os.Looper
import com.elewashy.nexa.feature.downloads.data.persistence.PersistedSegment
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.elewashy.nexa.feature.downloads.domain.usecase.LinkRefreshResult
import kotlinx.coroutines.*
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Main-thread command ownership; each permit covers the entire task and its cleanup. */
class DownloadEngine(
    maxConcurrentDownloads: Int = 3,
    private val onProgress: (DownloadItem) -> Unit = {},
    private val onStatusChange: (DownloadItem, DownloadStatus) -> Unit = { _, _ -> },
    private val onMetadata: suspend (DownloadItem, String?) -> Unit = { _, _ -> },
    private val refreshLink: suspend (DownloadItem) -> LinkRefreshResult = { LinkRefreshResult.Unsupported },
    private val bufferSizeBytes: Int = SegmentDownloader.DEFAULT_BUFFER_BYTES,
    bufferPool: DownloadBufferPool? = null,
) {
    private val resolvedBufferPool = bufferPool ?: DownloadBufferPool.forBufferSize(bufferSizeBytes)
    private val globalWorkerPermits = Semaphore(resolvedBufferPool.maxGlobalWorkers)
    private val activeDownloads = AtomicInteger(0)
    private val clientDelegate = lazy {
        OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 24 })
            .connectionPool(ConnectionPool(24, 2, TimeUnit.MINUTES))
            .addNetworkInterceptor(DownloadHttp.redirectCredentials)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
    private val client by clientDelegate
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val limiter = AdjustableConcurrencyLimiter(maxConcurrentDownloads)
    private val bandwidth = BandwidthLimiter()
    private val tasks = ConcurrentHashMap<Long, DownloadTask>()
    private val jobs = ConcurrentHashMap<Long, Job>()
    private val softPausingJobs = ConcurrentHashMap.newKeySet<Job>()

    private fun assertMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "DownloadEngine command must run on main" }
    }

    fun enqueue(item: DownloadItem) {
        assertMainThread()
        if (tasks.containsKey(item.id)) return
        tasks[item.id] = createTask(item)
        run(item.id)
    }

    fun resume(id: Long) {
        assertMainThread()
        run(id)
    }

    private fun run(id: Long) {
        val current = jobs[id]
        if (current?.isActive == true && current !in softPausingJobs) return
        val task = tasks[id] ?: return
        val previous = current
        val job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            limiter.withPermit {
                activeDownloads.incrementAndGet()
                try {
                    if (tasks[id] !== task) return@withPermit
                    task.resume(this@launch).join()
                } finally {
                    if (activeDownloads.decrementAndGet() == 0) {
                        resolvedBufferPool.clear()
                    }
                }
            }
        }
        jobs[id] = job
        job.start()
    }

    fun pause(id: Long) {
        assertMainThread()
        val softPaused = tasks[id]?.pauseAndReportSoftPark() == true
        val current = jobs[id]
        if (softPaused && current != null && current.isActive) {
            softPausingJobs.add(current)
            current.invokeOnCompletion { softPausingJobs.remove(current) }
        } else {
            current?.cancel()
        }
    }

    suspend fun cancel(id: Long) {
        assertMainThread()
        val cleanup = tasks.remove(id)?.cancel(scope)
        val previous = jobs.remove(id)
        previous?.cancelAndJoin()
        cleanup?.join()
    }

    suspend fun remove(id: Long) {
        assertMainThread()
        val cleanup = tasks.remove(id)?.cleanup()
        jobs.remove(id)?.cancelAndJoin()
        cleanup?.join()
    }

    fun evictFinished(id: Long) {
        assertMainThread()
        tasks.remove(id)
        jobs.remove(id)
    }

    fun updateMaxConcurrentDownloads(value: Int) {
        scope.launch { limiter.updateLimit(value) }
    }

    fun updateSpeedLimit(bytesPerSecond: Long) = bandwidth.updateLimit(bytesPerSecond)

    /**
     * Evicts idle pooled sockets after a network interface switch (e.g. Wi-Fi <-> cellular) so
     * subsequent segment requests do not stall on half-open sockets bound to the previous interface.
     */
    fun onNetworkChanged() {
        tasks.values.forEach { it.evictParkedStream() }
        if (clientDelegate.isInitialized()) {
            client.connectionPool.evictAll()
        }
    }

    fun restoreTask(item: DownloadItem, restoredSegments: List<PersistedSegment> = emptyList()) {
        tasks.putIfAbsent(item.id, createTask(item, restoredSegments))
    }

    fun snapshotProgress(downloadId: Long, itemStatus: DownloadStatus): DownloadTask.ProgressSnapshot? =
        tasks[downloadId]?.snapshotProgress(
            itemStatus in setOf(
                DownloadStatus.PENDING,
                DownloadStatus.DOWNLOADING,
                DownloadStatus.PAUSED,
                DownloadStatus.FAILED,
            ),
        )

    fun dropRestoredTasks() {
        tasks.keys.toList().forEach { id -> if (jobs[id] == null) tasks.remove(id) }
    }

    fun hasTask(downloadId: Long) = tasks.containsKey(downloadId)

    /** Releases idle pooled buffers under OS memory pressure. */
    fun trimMemory(level: Int) {
        resolvedBufferPool.onTrimMemory(level)
    }

    /** Releases pooled buffers that have remained idle longer than [maxIdleNanos]. */
    fun trimIdleBuffers(maxIdleNanos: Long = DownloadBufferPool.DEFAULT_IDLE_EVICT_NANOS): Int =
        resolvedBufferPool.trimIdle(maxIdleNanos)

    internal val cachedBufferCount: Int get() = resolvedBufferPool.cachedCount

    fun close() {
        tasks.values.forEach { it.cleanup() }
        tasks.clear()
        jobs.clear()
        scope.cancel()
        resolvedBufferPool.clear()
        if (clientDelegate.isInitialized()) {
            client.dispatcher.cancelAll()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun createTask(item: DownloadItem, restoredSegments: List<PersistedSegment> = emptyList()) =
        DownloadTask(
            item = item,
            client = client,
            onProgress = { onProgress(it.item) },
            onStatusChange = { task, status -> onStatusChange(task.item, status) },
            restoredSegments = restoredSegments,
            bandwidthLimiter = bandwidth,
            onMetadata = onMetadata,
            refreshLink = refreshLink,
            bufferSizeBytes = resolvedBufferPool.bufferSize,
            bufferPool = resolvedBufferPool,
            globalWorkerPermits = globalWorkerPermits,
        )
}
