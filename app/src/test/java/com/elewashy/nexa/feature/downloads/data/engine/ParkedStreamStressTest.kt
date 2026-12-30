package com.elewashy.nexa.feature.downloads.data.engine

import android.content.ComponentCallbacks2
import android.os.Looper
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.elewashy.nexa.nativebridge.NexaNative
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class ParkedStreamStressTest {

    @get:Rule val temp = TemporaryFolder()
    private val payload = ByteArray(1536 * 1024) { ((it * 29) xor (it ushr 7)).toByte() }

    private fun startSlowRangeIgnoringServer(): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.createContext("/file") { exchange ->
            exchange.responseHeaders.add("ETag", "\"stress-v1\"")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            exchange.sendResponseHeaders(200, payload.size.toLong())
            try {
                exchange.responseBody.use { out ->
                    var pos = 0
                    while (pos < payload.size) {
                        val n = minOf(16 * 1024, payload.size - pos)
                        out.write(payload, pos, n)
                        out.flush()
                        pos += n
                        Thread.sleep(6)
                    }
                }
            } catch (_: java.io.IOException) {
            }
            exchange.close()
        }
        server.start()
        return server
    }

    @Suppress("DEPRECATION")
    @Test
    fun `many simultaneously paused downloads respect global and low-RAM parked stream caps`() = runBlocking {
        val server = startSlowRangeIgnoringServer()
        val beforeHandles = if (NexaNative.isAvailable) NexaNative.debugHandleCounts()[2] else 0L
        fun pumpMain() = shadowOf(Looper.getMainLooper()).idle()
        try {
            // 1. Standard tier: max 3 parked streams globally across 8 paused downloads.
            val standardPool = DownloadBufferPool(
                bufferSize = 128 * 1024,
                maxPooledBuffers = 8,
                maxWorkersPerDownload = 4,
                maxGlobalWorkers = 12,
            )
            val stdCompleted = CopyOnWriteArrayList<Long>()
            val stdEngine = DownloadEngine(
                maxConcurrentDownloads = 8,
                bufferPool = standardPool,
                onStatusChange = { item, status ->
                    if (status == DownloadStatus.COMPLETED) stdCompleted.add(item.id)
                },
            )
            try {
                val items = (1L..8L).map { id ->
                    val out = File(temp.newFolder(), "std_$id.bin")
                    DownloadItem(id, "http://127.0.0.1:${server.address.port}/file?id=$id", out.name, out.path)
                }
                items.forEach { stdEngine.enqueue(it) }
                withTimeout(15_000) {
                    while (items.any { it.downloadedBytes < 256 * 1024L }) {
                        pumpMain()
                        delay(20)
                    }
                }
                items.forEach { stdEngine.pause(it.id) }
                repeat(15) {
                    pumpMain()
                    delay(25)
                }
                assertTrue(
                    "Standard tier must cap parked streams to <= 3 (actual=${stdEngine.parkedStreamCount})",
                    stdEngine.parkedStreamCount in 1..3,
                )

                // Network switch must evict all parked streams immediately.
                stdEngine.onNetworkChanged()
                assertEquals(0, stdEngine.parkedStreamCount)

                // Resume, pause again, then trimMemory must evict all parked streams & cached buffers.
                items.take(4).forEach { stdEngine.resume(it.id) }
                withTimeout(15_000) {
                    while (items.take(4).any { it.status != DownloadStatus.DOWNLOADING }) {
                        pumpMain()
                        delay(20)
                    }
                }
                delay(200)
                items.take(4).forEach { stdEngine.pause(it.id) }
                repeat(10) {
                    pumpMain()
                    delay(25)
                }
                stdEngine.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
                assertEquals(0, stdEngine.parkedStreamCount)
                assertEquals(0, stdEngine.cachedBufferCount)

                // Resuming all 8 must complete every single file byte-exact.
                items.forEach { stdEngine.resume(it.id) }
                withTimeout(45_000) {
                    while (stdCompleted.size < items.size) {
                        pumpMain()
                        delay(30)
                    }
                }
                items.forEach { item ->
                    assertEquals(DownloadStatus.COMPLETED, item.status)
                    assertArrayEquals(payload, File(item.filePath).readBytes())
                }
            } finally {
                stdEngine.close()
                pumpMain()
            }

            // 2. Low-RAM tier: max 1 parked stream globally across 4 paused downloads.
            val lowRamPool = DownloadBufferPool.forDeviceProfile(
                isLowRamDevice = true,
                totalRamBytes = 2L * 1024L * 1024L * 1024L,
            )
            val lowEngine = DownloadEngine(maxConcurrentDownloads = 4, bufferPool = lowRamPool)
            try {
                val items = (101L..104L).map { id ->
                    val out = File(temp.newFolder(), "low_$id.bin")
                    DownloadItem(id, "http://127.0.0.1:${server.address.port}/file?id=$id", out.name, out.path)
                }
                items.forEach { lowEngine.enqueue(it) }
                withTimeout(15_000) {
                    while (items.any { it.downloadedBytes < 256 * 1024L }) {
                        pumpMain()
                        delay(20)
                    }
                }
                items.forEach { lowEngine.pause(it.id) }
                repeat(15) {
                    pumpMain()
                    delay(25)
                }
                assertTrue(
                    "Low-RAM tier must cap parked streams to <= 1 (actual=${lowEngine.parkedStreamCount})",
                    lowEngine.parkedStreamCount <= 1,
                )
                items.forEach { lowEngine.cancel(it.id) }
                pumpMain()
                assertEquals(0, lowEngine.parkedStreamCount)
            } finally {
                lowEngine.close()
                pumpMain()
            }

            if (NexaNative.isAvailable) {
                assertEquals(beforeHandles, NexaNative.debugHandleCounts()[2])
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `idle timeout expiration closes parked stream automatically and resume still completes`() = runBlocking {
        val server = startSlowRangeIgnoringServer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val beforeHandles = if (NexaNative.isAvailable) NexaNative.debugHandleCounts()[2] else 0L
        try {
            val out = File(temp.newFolder(), "idle_expire.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", out.name, out.path)
            val done = CompletableDeferred<DownloadStatus>()
            val task = DownloadTask(
                item = item,
                client = OkHttpClient(),
                parkedStreamIdleTimeoutMillis = 120L,
                onStatusChange = { _, st ->
                    if (st == DownloadStatus.COMPLETED || st == DownloadStatus.FAILED) done.complete(st)
                },
            )
            task.start(scope)
            withTimeout(10_000) { while (item.downloadedBytes < 320 * 1024L) delay(20) }
            task.pause()
            withTimeout(2_000) { while (!task.hasParkedStream) delay(10) }
            assertTrue("Stream should be parked initially", task.hasParkedStream)

            // Wait past the 120 ms idle timeout.
            withTimeout(3_000) { while (task.hasParkedStream) delay(20) }
            assertFalse("Idle timer must automatically close parked stream", task.hasParkedStream)

            task.resume(scope)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(30_000) { done.await() })
            assertArrayEquals(payload, out.readBytes())
            if (NexaNative.isAvailable) {
                assertEquals(beforeHandles, NexaNative.debugHandleCounts()[2])
            }
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun `server-side connection closure while paused falls back cleanly to exact completion`() = runBlocking {
        val activeSockets = CopyOnWriteArrayList<Socket>()
        val requestCount = AtomicInteger(0)
        val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        executor.execute {
            while (!stopped.get()) {
                val socket = try { serverSocket.accept() } catch (_: java.io.IOException) { break }
                activeSockets.add(socket)
                executor.execute {
                    socket.use { s ->
                        try {
                            val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            requestCount.incrementAndGet()
                            val out = s.getOutputStream()
                            val hdr = "HTTP/1.1 200 OK\r\n" +
                                "ETag: \"cut-v1\"\r\n" +
                                "Accept-Ranges: bytes\r\n" +
                                "Content-Length: ${payload.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                            var pos = 0
                            while (pos < payload.size) {
                                val n = minOf(16 * 1024, payload.size - pos)
                                out.write(payload, pos, n)
                                out.flush()
                                pos += n
                                Thread.sleep(5)
                            }
                        } catch (_: java.io.IOException) {
                        }
                    }
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val out = File(temp.newFolder(), "server_cut.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${serverSocket.localPort}/file", out.name, out.path)
            val done = CompletableDeferred<DownloadStatus>()
            val task = DownloadTask(
                item = item,
                client = OkHttpClient(),
                onStatusChange = { _, st ->
                    if (st == DownloadStatus.COMPLETED || st == DownloadStatus.FAILED) done.complete(st)
                },
            )
            task.start(scope)
            withTimeout(10_000) { while (item.downloadedBytes < 320 * 1024L) delay(20) }
            task.pause()
            withTimeout(2_000) { while (!task.hasParkedStream) delay(10) }

            // Forcibly kill the server-side socket while the stream is parked!
            activeSockets.forEach { try { it.close() } catch (_: Exception) {} }
            delay(50)

            task.resume(scope)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(30_000) { done.await() })
            assertArrayEquals(payload, out.readBytes())
            assertTrue("Expected fallback request after server closed parked socket", requestCount.get() >= 2)
        } finally {
            stopped.set(true)
            try { serverSocket.close() } catch (_: Exception) {}
            executor.shutdownNow()
            scope.cancel()
        }
    }

    @Test
    fun `HTTP2 shared-host policy evicts parked stream when peer download runs and avoids starvation`() = runBlocking {
        val server = startSlowRangeIgnoringServer()
        val h2Client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.proceed(chain.request()).newBuilder()
                    .protocol(Protocol.HTTP_2)
                    .build()
            }
            .build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // Simulate DownloadEngine's exact HTTP/2 same-host policy with two tasks on the same host.
            val parked = linkedMapOf<Long, DownloadTask>()
            val activeIds = mutableSetOf<Long>()
            val lock = Any()
            fun willPark(task: DownloadTask, host: String, isMultiplexed: Boolean): Boolean {
                synchronized(lock) {
                    if (isMultiplexed && activeIds.any { it != task.item.id }) return false
                    parked[task.item.id] = task
                    return true
                }
            }
            fun unpark(task: DownloadTask) = synchronized(lock) { parked.remove(task.item.id) }

            val out1 = File(temp.newFolder(), "h2_1.bin")
            val out2 = File(temp.newFolder(), "h2_2.bin")
            val item1 = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file?n=1", out1.name, out1.path)
            val item2 = DownloadItem(2, "http://127.0.0.1:${server.address.port}/file?n=2", out2.name, out2.path)
            val done1 = CompletableDeferred<DownloadStatus>()
            val done2 = CompletableDeferred<DownloadStatus>()
            val task1 = DownloadTask(
                item1, h2Client,
                onStatusChange = { _, st -> if (st == DownloadStatus.COMPLETED || st == DownloadStatus.FAILED) done1.complete(st) },
                onWillParkStream = ::willPark,
                onStreamUnparked = ::unpark,
            )
            val task2 = DownloadTask(
                item2, h2Client,
                onStatusChange = { _, st -> if (st == DownloadStatus.COMPLETED || st == DownloadStatus.FAILED) done2.complete(st) },
                onWillParkStream = ::willPark,
                onStreamUnparked = ::unpark,
            )

            // Case A: Both running concurrently on same HTTP/2 host -> pausing task1 must decline parking!
            synchronized(lock) { activeIds.addAll(listOf(1L, 2L)) }
            task1.start(scope)
            task2.start(scope)
            withTimeout(10_000) {
                while (item1.downloadedBytes < 320 * 1024L || item2.downloadedBytes < 320 * 1024L) delay(20)
            }
            task1.pause()
            delay(150)
            assertFalse("HTTP/2 stream must NOT stay parked while sibling download is active on same host", task1.hasParkedStream)

            assertEquals(DownloadStatus.COMPLETED, withTimeout(30_000) { done2.await() })
            synchronized(lock) { activeIds.remove(2L) }
            assertArrayEquals(payload, out2.readBytes())

            // Case B: Resume task1 alone -> now it CAN park and resume cleanly to completion!
            val bytesBeforeResume = item1.downloadedBytes
            task1.resume(scope)
            withTimeout(10_000) {
                while (item1.status != DownloadStatus.DOWNLOADING || item1.downloadedBytes == bytesBeforeResume) delay(15)
            }
            withTimeout(10_000) { while (item1.downloadedBytes < 320 * 1024L) delay(20) }
            task1.pause()
            withTimeout(2_000) { while (!task1.hasParkedStream) delay(10) }
            assertTrue("Solo HTTP/2 stream should park cleanly", task1.hasParkedStream)
            task1.resume(scope)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(30_000) { done1.await() })
            assertArrayEquals(payload, out1.readBytes())
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun `rapid pause resume cancel and repeated eviction release all permits buffers and handles`() = runBlocking {
        val server = startSlowRangeIgnoringServer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val permits = Semaphore(8)
        val pool = DownloadBufferPool(64 * 1024, maxPooledBuffers = 8, maxWorkersPerDownload = 4, maxGlobalWorkers = 8)
        val beforeHandles = if (NexaNative.isAvailable) NexaNative.debugHandleCounts()[2] else 0L
        try {
            // 1. Repeated pause -> evict -> resume -> complete (3 cycles)
            val out = File(temp.newFolder(), "repeated_evict.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", out.name, out.path)
            val done = CompletableDeferred<DownloadStatus>()
            val task = DownloadTask(
                item, OkHttpClient(), bufferPool = pool, globalWorkerPermits = permits,
                onStatusChange = { _, st ->
                    if (st == DownloadStatus.COMPLETED || st == DownloadStatus.FAILED) done.complete(st)
                },
            )
            task.start(scope)
            repeat(3) {
                withTimeout(10_000) { while (item.downloadedBytes < 128 * 1024L) delay(15) }
                task.pause()
                delay(40)
                task.evictParkedStream()
                assertFalse(task.hasParkedStream)
                task.resume(scope)
            }
            assertEquals(DownloadStatus.COMPLETED, withTimeout(30_000) { done.await() })
            assertArrayEquals(payload, out.readBytes())

            // 2. Rapid pause/resume/cancel storm across 10 tasks
            repeat(10) { idx ->
                val f = File(temp.newFolder(), "storm_$idx.bin")
                val stormItem = DownloadItem(100L + idx, "http://127.0.0.1:${server.address.port}/file?s=$idx", f.name, f.path)
                val stormTask = DownloadTask(stormItem, OkHttpClient(), bufferPool = pool, globalWorkerPermits = permits)
                stormTask.start(scope)
                delay(35L + (idx % 4) * 15L)
                stormTask.pause()
                delay(15L)
                stormTask.resume(scope)
                delay(20L)
                stormTask.cancel(scope).join()
                assertEquals(DownloadStatus.CANCELLED, stormItem.status)
                assertFalse(stormTask.hasParkedStream)
                assertFalse(File(f.path + DownloadTask.PART_SUFFIX).exists())
            }

            assertEquals("All global permits must be returned", 8, permits.availablePermits())
            pool.clear()
            assertEquals(0, pool.cachedCount)
            if (NexaNative.isAvailable) {
                assertEquals("Zero native BLAKE3 handles may leak", beforeHandles, NexaNative.debugHandleCounts()[2])
            }
        } finally {
            scope.cancel()
            pool.clear()
            server.stop(0)
        }
    }
}
