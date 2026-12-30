package com.elewashy.nexa.feature.downloads.data.engine

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

class DownloadBufferPoolTest {
    private val gib = 1024L * 1024L * 1024L
    private val mib = 1024L * 1024L

    @Test
    fun `low-RAM flag selects 64 KiB tier with tight worker and pool caps`() {
        val pool = DownloadBufferPool.forDeviceProfile(
            isLowRamDevice = true,
            totalRamBytes = 4L * gib,
            maxHeapBytes = 512L * mib,
            cpuCores = 8,
        )
        assertEquals(64 * 1024, pool.bufferSize)
        assertEquals(4, pool.maxPooledBuffers)
        assertEquals(4, pool.maxWorkersPerDownload)
        assertEquals(8, pool.maxGlobalWorkers)
    }

    @Test
    fun `sub-3GiB physical RAM selects low-RAM tier even when isLowRamDevice is false`() {
        val pool = DownloadBufferPool.forDeviceProfile(
            isLowRamDevice = false,
            totalRamBytes = 2L * gib,
            maxHeapBytes = 256L * mib,
            cpuCores = 4,
        )
        assertEquals(64 * 1024, pool.bufferSize)
        assertEquals(4, pool.maxWorkersPerDownload)
        assertEquals(8, pool.maxGlobalWorkers)
    }

    @Test
    fun `standard and high-RAM phones without largeHeap are not misclassified by 256 MiB maxHeap`() {
        val midPhone = DownloadBufferPool.forDeviceProfile(
            isLowRamDevice = false,
            totalRamBytes = 4L * gib,
            maxHeapBytes = 256L * mib,
            cpuCores = 8,
        )
        assertEquals(128 * 1024, midPhone.bufferSize)
        assertEquals(8, midPhone.maxWorkersPerDownload)
        assertEquals(16, midPhone.maxGlobalWorkers)

        val flagship = DownloadBufferPool.forDeviceProfile(
            isLowRamDevice = false,
            totalRamBytes = 8L * gib,
            maxHeapBytes = 256L * mib,
            cpuCores = 8,
        )
        assertEquals(128 * 1024, flagship.bufferSize)
        assertEquals(12, flagship.maxPooledBuffers)
        assertEquals(8, flagship.maxWorkersPerDownload)
        assertEquals(20, flagship.maxGlobalWorkers)
    }

    @Test
    fun `pool reuses direct buffers, enforces capacity bound, and rejects wrong-size buffers`() {
        val pool = DownloadBufferPool(
            bufferSize = 64 * 1024,
            maxPooledBuffers = 2,
            maxWorkersPerDownload = 4,
            maxGlobalWorkers = 8,
        )
        val b1 = pool.acquire()
        val b2 = pool.acquire()
        val b3 = pool.acquire()
        assertTrue(b1.isDirect)
        pool.release(b1)
        pool.release(b2)
        pool.release(b3) // Exceeds maxPooledBuffers = 2; dropped.
        assertEquals(2, pool.cachedCount)
        assertEquals(128L * 1024L, pool.cachedBytes)

        // Wrong-size or heap buffers are ignored
        pool.clear()
        pool.release(ByteBuffer.allocate(64 * 1024))
        pool.release(ByteBuffer.allocateDirect(128 * 1024))
        assertEquals(0, pool.cachedCount)

        // Reacquire returns the exact pooled buffer cleared
        b1.put(42)
        pool.release(b1)
        val reused = pool.acquire()
        assertSame(b1, reused)
        assertEquals(0, reused.position())
        assertEquals(64 * 1024, reused.limit())
        assertEquals(0, pool.cachedCount)
    }

    @Test
    fun `trimIdle evicts only stale buffers and onTrimMemory drops all cached buffers`() {
        val clock = AtomicLong(1_000_000_000L)
        val pool = DownloadBufferPool(
            bufferSize = 64 * 1024,
            maxPooledBuffers = 4,
            maxWorkersPerDownload = 4,
            maxGlobalWorkers = 8,
            nanoTimeProvider = clock::get,
        )
        val b1 = pool.acquire()
        val b2 = pool.acquire()
        pool.release(b1) // released at t = 1s
        clock.addAndGet(20_000_000_000L) // t = 21s
        pool.release(b2) // released at t = 21s
        clock.addAndGet(15_000_000_000L) // t = 36s -> b1 idle 35s (>30s), b2 idle 15s (<30s)

        val evicted = pool.trimIdle(30_000_000_000L)
        assertEquals(1, evicted)
        assertEquals(1, pool.cachedCount)

        pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(0, pool.cachedCount)
        assertEquals(0L, pool.cachedBytes)
    }
}
