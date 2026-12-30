package com.elewashy.nexa.feature.downloads.data.engine

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded, memory-adaptive pool of direct [ByteBuffer]s shared across download workers.
 *
 * Sizing uses Android's physical memory signals ([ActivityManager.isLowRamDevice] and
 * [ActivityManager.MemoryInfo.totalMem]) rather than relying on `Runtime.maxMemory()`, because
 * apps without `android:largeHeap="true"` often report a 256 MiB heap ceiling even on 4–8 GB
 * devices. Low-RAM devices keep a 64 KiB buffer and tighter worker/pool caps so they never
 * experience increased off-heap pressure.
 *
 * Pooled buffers are actively evicted when idle (via [trimIdle], [clear] when all downloads stop,
 * and [onTrimMemory] under OS memory pressure), ensuring 0 bytes of idle off-heap retention.
 */
class DownloadBufferPool(
    val bufferSize: Int,
    val maxPooledBuffers: Int,
    val maxWorkersPerDownload: Int,
    val maxGlobalWorkers: Int,
    private val nanoTimeProvider: () -> Long = System::nanoTime,
) {
    init {
        require(bufferSize >= SegmentDownloader.MIN_BUFFER_BYTES) {
            "bufferSize must be >= ${SegmentDownloader.MIN_BUFFER_BYTES}"
        }
        require(maxPooledBuffers >= 0) { "maxPooledBuffers must be >= 0" }
        require(maxWorkersPerDownload >= 1) { "maxWorkersPerDownload must be >= 1" }
        require(maxGlobalWorkers >= 1) { "maxGlobalWorkers must be >= 1" }
    }

    private class PooledEntry(
        val buffer: ByteBuffer,
        val releasedAtNanos: Long,
    )

    private val pool = ConcurrentLinkedQueue<PooledEntry>()
    private val pooledCount = AtomicInteger(0)

    fun acquire(): ByteBuffer {
        val existing = pool.poll()
        if (existing != null) {
            pooledCount.decrementAndGet()
            existing.buffer.clear()
            return existing.buffer
        }
        return ByteBuffer.allocateDirect(bufferSize)
    }

    fun release(buffer: ByteBuffer) {
        if (maxPooledBuffers <= 0 || !buffer.isDirect || buffer.capacity() != bufferSize) return
        while (true) {
            val current = pooledCount.get()
            if (current >= maxPooledBuffers) return
            if (pooledCount.compareAndSet(current, current + 1)) {
                buffer.clear()
                pool.offer(PooledEntry(buffer, nanoTimeProvider()))
                return
            }
        }
    }

    inline fun <T> useBuffer(block: (ByteBuffer) -> T): T {
        val buffer = acquire()
        return try {
            block(buffer)
        } finally {
            release(buffer)
        }
    }

    /** Current number of idle direct buffers retained in the pool (for tests/diagnostics). */
    val cachedCount: Int get() = pooledCount.get().coerceAtLeast(0)

    /** Approximate idle off-heap bytes currently retained in the pool. */
    val cachedBytes: Long get() = cachedCount.toLong() * bufferSize.toLong()

    /**
     * Evicts pooled buffers that have been idle for at least [maxIdleNanos].
     * Entries are FIFO-ordered by release time, so scanning stops at the first fresh entry.
     */
    fun trimIdle(maxIdleNanos: Long = DEFAULT_IDLE_EVICT_NANOS): Int {
        if (maxIdleNanos <= 0L) {
            val before = cachedCount
            clear()
            return before
        }
        val cutoff = nanoTimeProvider() - maxIdleNanos
        var evicted = 0
        while (true) {
            val head = pool.peek() ?: break
            if (head.releasedAtNanos > cutoff) break
            if (pool.remove(head)) {
                pooledCount.decrementAndGet()
                evicted++
            }
        }
        return evicted
    }

    /** Responds to Android [ComponentCallbacks2.onTrimMemory] levels by dropping cached buffers. */
    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            clear()
        }
    }

    fun clear() {
        while (pool.poll() != null) {
            pooledCount.decrementAndGet()
        }
        pooledCount.set(0)
    }

    companion object {
        private const val MIB = 1024L * 1024L
        private const val GIB = 1024L * MIB
        const val LOW_RAM_BUFFER_BYTES = 64 * 1024
        const val DEFAULT_IDLE_EVICT_NANOS = 30_000_000_000L

        /**
         * Creates a pool tuned for the running Android device using [ActivityManager.isLowRamDevice]
         * and [ActivityManager.MemoryInfo.totalMem]. Safe to call on JVM unit tests where Android
         * services may be absent or return default values.
         */
        fun forAndroidContext(context: Context): DownloadBufferPool {
            val am = runCatching {
                context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            }.getOrNull()
            val isLowRam = runCatching { am?.isLowRamDevice == true }.getOrDefault(false)
            val totalRamBytes = runCatching {
                if (am != null) {
                    val info = ActivityManager.MemoryInfo()
                    am.getMemoryInfo(info)
                    info.totalMem.takeIf { it > 0L }
                } else {
                    null
                }
            }.getOrNull()
            return forDeviceProfile(
                isLowRamDevice = isLowRam,
                totalRamBytes = totalRamBytes,
            )
        }

        /**
         * Pure, unit-testable tier selection:
         * - Low-RAM (`isLowRamDevice` or `< 3 GiB` total RAM): 64 KiB buffer, max 4 pooled (256 KiB),
         *   4 workers/download, 8 global workers.
         * - Standard (`3..6 GiB` total RAM, or JVM fallback `<= 512 MiB` heap): 128 KiB buffer,
         *   max 8 pooled (1 MiB), up to 8 workers/download, 16 global workers.
         * - High-RAM (`> 6 GiB` total RAM, or JVM fallback `> 512 MiB` heap): 128 KiB buffer,
         *   max 12 pooled (1.5 MiB), 8 workers/download, 20 global workers.
         */
        fun forDeviceProfile(
            isLowRamDevice: Boolean,
            totalRamBytes: Long?,
            maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
            cpuCores: Int = Runtime.getRuntime().availableProcessors(),
            nanoTimeProvider: () -> Long = System::nanoTime,
        ): DownloadBufferPool {
            val cores = cpuCores.coerceAtLeast(2)
            val lowRam = isLowRamDevice ||
                (totalRamBytes != null && totalRamBytes in 1L..(3L * GIB)) ||
                (totalRamBytes == null && maxHeapBytes in 1L..(192L * MIB))
            if (lowRam) {
                return DownloadBufferPool(
                    bufferSize = LOW_RAM_BUFFER_BYTES,
                    maxPooledBuffers = 4,
                    maxWorkersPerDownload = 4,
                    maxGlobalWorkers = 8,
                    nanoTimeProvider = nanoTimeProvider,
                )
            }
            val highRam = (totalRamBytes != null && totalRamBytes > 6L * GIB) ||
                (totalRamBytes == null && maxHeapBytes > 512L * MIB)
            return if (highRam) {
                DownloadBufferPool(
                    bufferSize = SegmentDownloader.DEFAULT_BUFFER_BYTES,
                    maxPooledBuffers = 12,
                    maxWorkersPerDownload = SegmentPlan.MAX_SEGMENTS,
                    maxGlobalWorkers = 20,
                    nanoTimeProvider = nanoTimeProvider,
                )
            } else {
                DownloadBufferPool(
                    bufferSize = SegmentDownloader.DEFAULT_BUFFER_BYTES,
                    maxPooledBuffers = 8,
                    maxWorkersPerDownload = minOf(SegmentPlan.MAX_SEGMENTS, maxOf(4, cores)),
                    maxGlobalWorkers = 16,
                    nanoTimeProvider = nanoTimeProvider,
                )
            }
        }

        /** Creates a pool honoring an explicit buffer size (e.g. from legacy constructors/tests). */
        fun forBufferSize(
            bufferSizeBytes: Int,
            nanoTimeProvider: () -> Long = System::nanoTime,
        ): DownloadBufferPool {
            val size = bufferSizeBytes.coerceAtLeast(SegmentDownloader.MIN_BUFFER_BYTES)
            val lowRam = size <= LOW_RAM_BUFFER_BYTES
            return DownloadBufferPool(
                bufferSize = size,
                maxPooledBuffers = if (lowRam) 4 else 8,
                maxWorkersPerDownload = if (lowRam) 4 else SegmentPlan.MAX_SEGMENTS,
                maxGlobalWorkers = if (lowRam) 8 else 16,
                nanoTimeProvider = nanoTimeProvider,
            )
        }
    }
}
