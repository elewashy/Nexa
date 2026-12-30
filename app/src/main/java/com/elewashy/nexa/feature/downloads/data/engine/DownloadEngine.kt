package com.elewashy.nexa.feature.downloads.data.engine

import android.content.ComponentCallbacks2
import android.os.Looper
import com.elewashy.nexa.feature.downloads.data.persistence.PersistedSegment
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.elewashy.nexa.feature.downloads.domain.usecase.LinkRefreshResult
import kotlinx.coroutines.*
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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

    private data class ParkedEntry(
        val task: DownloadTask,
        val host: String,
        val isMultiplexed: Boolean,
    )

    private val parkedLock = Any()
    private val parkedEntries = LinkedHashMap<Long, ParkedEntry>()
    private val isLowRamTier = resolvedBufferPool.maxPooledBuffers <= 4
    private val maxParkedStreams = if (isLowRamTier) 1 else 3
    private val maxParkedMultiplexedStreams = if (isLowRamTier) 1 else 2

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
        val host = resolveTaskHost(task)
        if (host != null) {
            evictParkedMultiplexedForHost(host, excludeId = id)
        }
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

    fun pause(id: Long, allowStreamPark: Boolean = true) {
        assertMainThread()
        val softPaused = tasks[id]?.pauseAndReportSoftPark(allowStreamPark) == true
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
        evictAllParkedStreams()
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

    /** Releases idle pooled buffers and parked streams under OS memory pressure. */
    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        resolvedBufferPool.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            evictAllParkedStreams()
        }
    }

    internal val parkedStreamCount: Int get() = synchronized(parkedLock) { parkedEntries.size }

    private fun resolveTaskHost(task: DownloadTask): String? =
        task.activeHost
            ?: (task.item.metadata.resolvedUrl ?: task.item.url).toHttpUrlOrNull()?.host

    private fun hasOtherActiveTaskForHost(excludeId: Long, host: String): Boolean {
        for ((id, otherTask) in tasks) {
            if (id == excludeId) continue
            val job = jobs[id] ?: continue
            if (!job.isActive || job in softPausingJobs) continue
            val otherHost = resolveTaskHost(otherTask) ?: continue
            if (otherHost.equals(host, ignoreCase = true)) return true
        }
        return false
    }

    private fun evictParkedMultiplexedForHost(host: String, excludeId: Long) {
        val victims = synchronized(parkedLock) {
            val matches = parkedEntries.entries
                .filter { (id, entry) ->
                    id != excludeId && entry.isMultiplexed && entry.host.equals(host, ignoreCase = true)
                }
                .map { it.key to it.value.task }
            matches.forEach { (id, _) -> parkedEntries.remove(id) }
            matches.map { it.second }
        }
        victims.forEach { it.evictParkedStream() }
    }

    private fun evictAllParkedStreams() {
        val all = synchronized(parkedLock) {
            val list = parkedEntries.values.map { it.task }
            parkedEntries.clear()
            list
        }
        all.forEach { it.evictParkedStream() }
        tasks.values.forEach { it.evictParkedStream() }
    }

    private fun registerParkedStream(task: DownloadTask, host: String, isMultiplexed: Boolean): Boolean {
        // Never hold a parked HTTP/2 stream while another active download uses the same host:
        // OkHttp's 16 MiB FramingSource readBuffer can exhaust the shared connection window
        // and starve sibling streams on the same Http2Connection.
        if (isMultiplexed && hasOtherActiveTaskForHost(task.item.id, host)) {
            return false
        }
        val victims = ArrayList<DownloadTask>()
        synchronized(parkedLock) {
            parkedEntries.remove(task.item.id)
            if (isMultiplexed) {
                val sameHostIds = parkedEntries.entries
                    .filter { (_, entry) -> entry.isMultiplexed && entry.host.equals(host, ignoreCase = true) }
                    .map { it.key }
                sameHostIds.forEach { id -> parkedEntries.remove(id)?.let { victims.add(it.task) } }
                while (parkedEntries.values.count { it.isMultiplexed } >= maxParkedMultiplexedStreams) {
                    val oldestH2 = parkedEntries.entries.firstOrNull { it.value.isMultiplexed } ?: break
                    parkedEntries.remove(oldestH2.key)
                    victims.add(oldestH2.value.task)
                }
            }
            while (parkedEntries.size >= maxParkedStreams) {
                val oldest = parkedEntries.entries.firstOrNull() ?: break
                parkedEntries.remove(oldest.key)
                victims.add(oldest.value.task)
            }
            parkedEntries[task.item.id] = ParkedEntry(task, host, isMultiplexed)
        }
        victims.forEach { it.evictParkedStream() }
        return true
    }

    private fun unregisterParkedStream(task: DownloadTask) {
        synchronized(parkedLock) { parkedEntries.remove(task.item.id) }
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
            onWillParkStream = ::registerParkedStream,
            onStreamUnparked = ::unregisterParkedStream,
        )
}
