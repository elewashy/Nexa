package com.elewashy.nexa.feature.downloads.data.engine

import com.elewashy.nexa.feature.downloads.data.persistence.PersistedSegment
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadMetadata
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class DownloadTaskIntegrationTest {
    @get:Rule val temp = TemporaryFolder()
    private val payload = ByteArray(2 * 1024 * 1024) { (it * 31).toByte() }
    private fun hash(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun server(ignoreRange: Boolean = false, changed: Boolean = false, unknown: Boolean = false, slow: Boolean = false): Pair<HttpServer, MutableList<String>> {
        val requests = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.createContext("/file") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            requests.add("${exchange.requestMethod}:${range.orEmpty()}")
            exchange.responseHeaders.add("ETag", if (changed) "\"v2\"" else "\"v1\"")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            exchange.responseHeaders.add("Content-Disposition", "attachment; filename=\"My File.BIN\"")
            val matched = range?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
            val start = if (matched != null && !ignoreRange && !changed) matched.groupValues[1].toInt() else 0
            val end = if (matched != null && !ignoreRange && !changed) matched.groupValues[2].toInt() else payload.lastIndex
            val partial = matched != null && !ignoreRange && !changed
            if (partial) exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            exchange.sendResponseHeaders(if (partial) 206 else 200, if (unknown) 0 else (end - start + 1).toLong())
            try {
                exchange.responseBody.use { stream ->
                    if (!slow) stream.write(payload, start, end - start + 1)
                    else {
                        var position = start
                        while (position <= end) {
                            val count = minOf(16 * 1024, end - position + 1)
                            stream.write(payload, position, count)
                            stream.flush()
                            position += count
                            Thread.sleep(10)
                        }
                    }
                }
            }
            catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        return server to requests
    }

    private suspend fun runTask(
        item: DownloadItem,
        states: List<PersistedSegment> = emptyList(),
        retryBaseDelayMillis: Long = SegmentDownloader.DEFAULT_RETRY_BASE_DELAY_MILLIS,
    ): DownloadStatus = coroutineScope {
        val done = CompletableDeferred<DownloadStatus>()
        val task = DownloadTask(item, OkHttpClient(), restoredSegments = states, retryBaseDelayMillis = retryBaseDelayMillis,
            onStatusChange = { _, status ->
                if (status == DownloadStatus.COMPLETED || status == DownloadStatus.FAILED) done.complete(status)
            })
        task.start(this)
        withTimeout(15_000) { done.await() }
    }

    @Test fun `expired link refreshes once and downloads fresh URL`() = runBlocking {
        val (server, _) = server()
        server.createContext("/expired") { exchange ->
            exchange.sendResponseHeaders(403, -1)
            exchange.close()
        }
        try {
            val output = File(temp.newFolder(), "file")
            val base = "http://127.0.0.1:${server.address.port}"
            val item = DownloadItem(1, "$base/expired", "file", output.path)
            var refreshes = 0
            val task = DownloadTask(item, OkHttpClient(), refreshLink = {
                refreshes++
                com.elewashy.nexa.feature.downloads.domain.usecase.LinkRefreshResult.Success("$base/file")
            })
            withTimeout(15_000) { task.start(this@runBlocking).join() }
            assertEquals(DownloadStatus.COMPLETED, item.status)
            assertEquals(1, refreshes)
            assertArrayEquals(payload, output.readBytes())
        } finally { server.stop(0) }
    }

    @Test fun `rejected refreshed URL does not loop`() = runBlocking {
        val (server, _) = server()
        server.createContext("/expired") { exchange ->
            exchange.sendResponseHeaders(410, -1)
            exchange.close()
        }
        try {
            val output = File(temp.newFolder(), "file")
            val url = "http://127.0.0.1:${server.address.port}/expired"
            val item = DownloadItem(1, url, "file", output.path)
            var refreshes = 0
            val task = DownloadTask(item, OkHttpClient(), refreshLink = {
                refreshes++
                com.elewashy.nexa.feature.downloads.domain.usecase.LinkRefreshResult.Success(url)
            })
            withTimeout(15_000) { task.start(this@runBlocking).join() }
            assertEquals(DownloadStatus.FAILED, item.status)
            assertEquals(DownloadTask.ERROR_RESUME_URL_DEAD, item.errorMessage)
            assertEquals(1, refreshes)
            assertFalse(output.exists())
        } finally { server.stop(0) }
    }

    @Test fun `refresh failure and unavailable source report actionable errors`() = runBlocking {
        val (server, _) = server()
        server.createContext("/expired") { exchange ->
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        try {
            val cases = listOf(
                com.elewashy.nexa.feature.downloads.domain.usecase.LinkRefreshResult.Failed to DownloadTask.ERROR_LINK_REFRESH_FAILED,
                com.elewashy.nexa.feature.downloads.domain.usecase.LinkRefreshResult.Unavailable to DownloadTask.ERROR_SOURCE_UNAVAILABLE,
            )
            cases.forEach { (result, expected) ->
                val output = File(temp.newFolder(), "file")
                val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/expired", "file", output.path)
                val task = DownloadTask(item, OkHttpClient(), refreshLink = { result })
                withTimeout(15_000) { task.start(this@runBlocking).join() }
                assertEquals(DownloadStatus.FAILED, item.status)
                assertEquals(expected, item.errorMessage)
                assertFalse(output.exists())
            }
        } finally { server.stop(0) }
    }

    @Test fun `refreshed link cannot append a changed representation`() = runBlocking {
        val (server, _) = server(changed = true)
        server.createContext("/expired") { exchange ->
            exchange.sendResponseHeaders(403, -1)
            exchange.close()
        }
        try {
            val output = File(temp.newFolder(), "file")
            val bytes = payload.copyOf(1000)
            File(output.path + ".part").writeBytes(bytes)
            val base = "http://127.0.0.1:${server.address.port}"
            val item = DownloadItem(1, "$base/expired", "file", output.path,
                totalBytes = payload.size.toLong(), downloadedBytes = 1000, metadata = DownloadMetadata(etag = "\"v1\""))
            val task = DownloadTask(item, OkHttpClient(),
                restoredSegments = listOf(PersistedSegment(0, payload.lastIndex.toLong(), 1000, false, hash(bytes))),
                refreshLink = { com.elewashy.nexa.feature.downloads.domain.usecase.LinkRefreshResult.Success("$base/file") })
            withTimeout(15_000) { task.start(this@runBlocking).join() }
            assertEquals(DownloadTask.ERROR_UNSAFE_RESUME, item.errorMessage)
            assertArrayEquals(bytes, File(output.path + ".part").readBytes())
            assertFalse(output.exists())
        } finally { server.stop(0) }
    }

    @Test fun `fresh parallel download reuses initial GET and is byte exact`() = runBlocking {
        val (server, requests) = server()
        try {
            val output = File(temp.newFolder(), "file")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "file", output.path)
            assertEquals(DownloadStatus.COMPLETED, runTask(item))
            assertArrayEquals(payload, output.readBytes())
            assertTrue(requests.size in 1..3)
            assertEquals("GET:", requests.first())
            assertEquals(payload.size.toLong(), item.downloadedBytes)
            assertFalse(File(output.path + ".part").exists())
        } finally { server.stop(0) }
    }

    @Test fun `restart resumes disjoint ranges without treating holes as downloaded`() = runBlocking {
        val (server, requests) = server()
        try {
            val output = File(temp.newFolder(), "file")
            val half = payload.size / 2
            java.io.RandomAccessFile(output.path + ".part", "rw").use {
                it.setLength(payload.size.toLong())
                it.write(payload, 0, 1000)
                it.seek(half.toLong())
                it.write(payload, half, 2000)
            }
            val states = listOf(PersistedSegment(0, half - 1L, 1000, false, hash(payload.copyOf(1000))),
                PersistedSegment(half.toLong(), payload.lastIndex.toLong(), 2000, false, hash(payload.copyOfRange(half, half + 2000))))
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "file", output.path,
                totalBytes = payload.size.toLong(), downloadedBytes = 3000,
                metadata = DownloadMetadata(etag = "\"v1\""))
            assertEquals(DownloadStatus.COMPLETED, runTask(item, states))
            assertArrayEquals(payload, output.readBytes())
            assertEquals(2, requests.size)
            assertTrue(requests.all { it.startsWith("GET:bytes=") })
        } finally { server.stop(0) }
    }

    @Test fun `changed representation preserves existing partial bytes`() = runBlocking {
        val (server, _) = server(changed = true)
        try {
            val output = File(temp.newFolder(), "file")
            val partial = File(output.path + ".part")
            partial.writeBytes(payload.copyOf(1000))
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "file", output.path,
                totalBytes = payload.size.toLong(), downloadedBytes = 1000, metadata = DownloadMetadata(etag = "\"v1\""))
            assertEquals(DownloadStatus.FAILED, runTask(item, listOf(PersistedSegment(0, payload.lastIndex.toLong(), 1000, false, hash(payload.copyOf(1000))))))
            assertEquals(DownloadTask.ERROR_UNSAFE_RESUME, item.errorMessage)
            assertArrayEquals(payload.copyOf(1000), partial.readBytes())
            assertFalse(output.exists())
        } finally { server.stop(0) }
    }

    @Test fun `chunked response and empty output complete correctly`() = runBlocking {
        val (server, requests) = server(unknown = true)
        try {
            val output = File(temp.newFolder(), "file")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "file", output.path)
            assertEquals(DownloadStatus.COMPLETED, runTask(item))
            assertArrayEquals(payload, output.readBytes())
            assertEquals(1, requests.size)
        } finally { server.stop(0) }
    }

    @Test fun `range advertisement lies fall back using original GET`() = runBlocking {
        val (server, requests) = server(ignoreRange = true)
        try {
            val output = File(temp.newFolder(), "file")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "file", output.path)
            assertEquals(DownloadStatus.COMPLETED, runTask(item))
            assertArrayEquals(payload, output.readBytes())
            assertTrue(requests.size in 1..3)
        } finally { server.stop(0) }
    }

    @Test fun `corrupted partial file is rejected without network or deletion`() = runBlocking {
        val output = File(temp.newFolder(), "file")
        val partial = File(output.path + ".part")
        partial.writeBytes(byteArrayOf(9, 9, 9))
        val item = DownloadItem(1, "http://127.0.0.1:1/file", "file", output.path, totalBytes = 100, downloadedBytes = 3,
            metadata = DownloadMetadata(etag = "\"v1\""))
        assertEquals(DownloadStatus.FAILED, runTask(item, listOf(PersistedSegment(0, 99, 3, false, hash(byteArrayOf(1, 2, 3))))))
        assertEquals(DownloadTask.ERROR_UNSAFE_RESUME, item.errorMessage)
        assertArrayEquals(byteArrayOf(9, 9, 9), partial.readBytes())
    }

    @Test fun `rapid pause resume joins old writers and preserves byte integrity`() = runBlocking {
        val (server, _) = server(slow = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "file")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "file", output.path)
            val done = CompletableDeferred<Unit>()
            val task = DownloadTask(item, OkHttpClient(), onStatusChange = { _, status ->
                if (status == DownloadStatus.COMPLETED) done.complete(Unit)
                if (status == DownloadStatus.FAILED) done.completeExceptionally(IllegalStateException(item.errorMessage))
            })
            task.start(scope)
            withTimeout(5000) { while (item.downloadedBytes == 0L) delay(10) }
            repeat(3) {
                task.pause()
                task.resume(scope)
                delay(30)
            }
            withTimeout(15_000) { done.await() }
            assertArrayEquals(payload, output.readBytes())
        } finally { scope.cancel(); server.stop(0) }
    }

    @Test fun `cancel waits for workers and never resurrects partial output`() = runBlocking {
        val (server, _) = server(slow = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "file")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "file", output.path)
            val task = DownloadTask(item, OkHttpClient())
            task.start(scope)
            withTimeout(5000) { while (item.downloadedBytes == 0L) delay(10) }
            task.cancel(scope).join()
            delay(100)
            assertEquals(DownloadStatus.CANCELLED, item.status)
            assertFalse(File(output.path + ".part").exists())
            assertFalse(output.exists())
        } finally { scope.cancel(); server.stop(0) }
    }

    @Test fun `existing destination is not overwritten and finalization can retry`() = runBlocking {
        val (server, _) = server()
        try {
            val output = File(temp.newFolder(), "file")
            output.writeText("unrelated")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "file", output.path)
            assertEquals(DownloadStatus.FAILED, runTask(item))
            assertEquals("unrelated", output.readText())
            assertTrue(File(output.path + ".part").exists())
        } finally { server.stop(0) }
    }

    @Test fun `no validator never permits unsafe append`() = runBlocking {
        val output = File(temp.newFolder(), "file")
        val partial = File(output.path + ".part")
        partial.writeBytes(byteArrayOf(1, 2, 3))
        val item = DownloadItem(1, "http://127.0.0.1:1/file", "file", output.path, totalBytes = 100, downloadedBytes = 3)
        assertEquals(DownloadStatus.FAILED, runTask(item, listOf(PersistedSegment(0, 99, 3, false))))
        assertArrayEquals(byteArrayOf(1, 2, 3), partial.readBytes())
    }

    @Test fun `cancel during startup never lets status regress to DOWNLOADING`() = runBlocking {
        val (server, _) = server(slow = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val client = OkHttpClient()
            repeat(15) { attempt ->
                val output = File(temp.newFolder(), "cancel_race_$attempt")
                val item = DownloadItem(attempt.toLong() + 10L, "http://127.0.0.1:${server.address.port}/file", output.name, output.path)
                val observedStatuses = java.util.Collections.synchronizedList(mutableListOf<DownloadStatus>())
                val task = DownloadTask(
                    item = item,
                    client = client,
                    onStatusChange = { _, status -> observedStatuses.add(status) },
                )
                task.start(scope)
                delay((attempt % 5).toLong() * 5L)
                task.cancel(scope).join()
                assertEquals("Attempt $attempt must remain CANCELLED", DownloadStatus.CANCELLED, item.status)
                val cancelIndex = observedStatuses.indexOf(DownloadStatus.CANCELLED)
                assertTrue("CANCELLED callback must have fired", cancelIndex >= 0)
                assertEquals(
                    "No status transition may fire after CANCELLED (observed=$observedStatuses)",
                    observedStatuses.lastIndex,
                    cancelIndex,
                )
                assertFalse(File(output.path + ".part").exists())
            }
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test fun `in-process resume rebuilds hashers and keeps restart checkpoints valid`() = runBlocking {
        val server = CuttingServer(payload, maxChunkPerResponse = 64 * 1024)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "file")
            val item = DownloadItem(1, "http://127.0.0.1:${server.port}/file", "file", output.path)
            val terminals = kotlinx.coroutines.channels.Channel<DownloadStatus>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val task = DownloadTask(item, OkHttpClient(), retryBaseDelayMillis = 1L,
                onStatusChange = { _, status ->
                    if (status == DownloadStatus.COMPLETED || status == DownloadStatus.FAILED) terminals.trySend(status)
                })
            task.start(scope)
            assertEquals(DownloadStatus.FAILED, withTimeout(20_000) { terminals.receive() })
            assertTrue("Failure must leave partial progress", item.downloadedBytes > 0)
            // Resume in the same process while the server still cuts responses. The released
            // hashers must be rebuilt from disk so the checkpoint covers the whole prefix.
            task.resume(scope)
            assertEquals(DownloadStatus.FAILED, withTimeout(20_000) { terminals.receive() })
            val snapshot = task.snapshotProgress()
            assertTrue(snapshot.segments.any { it.downloadedBytes > 0 && it.sha256?.startsWith("b3:") == true })
            server.healthy = true
            val resumedItem = DownloadItem(2, item.url, "file", output.path,
                totalBytes = item.totalBytes, downloadedBytes = snapshot.downloadedBytes,
                metadata = item.metadata.copy())
            assertEquals(DownloadStatus.COMPLETED, runTask(resumedItem, snapshot.segments))
            assertArrayEquals(payload, output.readBytes())
        } finally {
            scope.cancel()
            server.close()
        }
    }

    @Test fun `insufficient free space fails fast with storage error`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.createContext("/huge") { exchange ->
            exchange.responseHeaders.add("ETag", "\"huge\"")
            exchange.sendResponseHeaders(200, Long.MAX_VALUE / 2)
            exchange.close()
        }
        server.start()
        try {
            val output = File(temp.newFolder(), "file")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/huge", "file", output.path)
            assertEquals(DownloadStatus.FAILED, runTask(item))
            assertEquals(DownloadTask.ERROR_INSUFFICIENT_STORAGE, item.errorMessage)
            assertFalse(File(output.path + ".part").exists())
        } finally { server.stop(0) }
    }

    @Test fun `long flaky transfer resets consecutive retry budget after progress`() = runBlocking {
        val payload4 = ByteArray(4 * 1024 * 1024) { (it * 17).toByte() }
        val server = CuttingServer(payload4, maxChunkPerResponse = SegmentDownloader.RETRY_PROGRESS_RESET_BYTES.toInt())
        try {
            val output = File(temp.newFolder(), "file")
            val item = DownloadItem(1, "http://127.0.0.1:${server.port}/file", "file", output.path)
            assertEquals(DownloadStatus.COMPLETED, runTask(item, retryBaseDelayMillis = 1L))
            assertArrayEquals(payload4, output.readBytes())
        } finally { server.close() }
    }

    @Test fun `mid-buffer disconnect commits received bytes and failure callback reports synced progress`() = runBlocking {
        // Server cuts every response at 60 KiB (< 128 KiB buffer size), with no Range support after first attempt
        val smallPayload = ByteArray(512 * 1024) { (it * 23).toByte() }
        val server = CuttingServer(smallPayload, maxChunkPerResponse = 60 * 1024, rejectRanges = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "mid_drop.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.port}/file", "mid_drop.bin", output.path)
            val failedBytesObserved = CompletableDeferred<Long>()
            val task = DownloadTask(
                item = item,
                client = OkHttpClient(),
                retryBaseDelayMillis = 1L,
                onStatusChange = { t, status ->
                    if (status == DownloadStatus.FAILED) failedBytesObserved.complete(t.item.downloadedBytes)
                },
            )
            task.start(scope)
            val reportedAtFailure = withTimeout(15_000) { failedBytesObserved.await() }
            assertEquals(
                "Mid-buffer 60 KiB must be committed before failing and visible inside FAILED callback",
                60 * 1024L,
                reportedAtFailure,
            )
            assertEquals(60 * 1024L, task.snapshotProgress().downloadedBytes)
        } finally {
            scope.cancel()
            server.close()
        }
    }

    @Test fun `early initial response cleanup stops tail transfer once range is confirmed`() = runBlocking {
        val bigPayload = ByteArray(8 * 1024 * 1024) { (it * 11).toByte() }
        val initialGetBytesSent = java.util.concurrent.atomic.AtomicLong(0L)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.createContext("/file") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            exchange.responseHeaders.add("ETag", "\"v1\"")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            val matched = range?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
            val start = matched?.groupValues?.get(1)?.toInt() ?: 0
            val end = matched?.groupValues?.get(2)?.toInt() ?: bigPayload.lastIndex
            val partial = matched != null
            if (partial) exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${bigPayload.size}")
            exchange.sendResponseHeaders(if (partial) 206 else 200, (end - start + 1).toLong())
            try {
                exchange.responseBody.use { stream ->
                    var pos = start
                    while (pos <= end) {
                        val n = minOf(16 * 1024, end - pos + 1)
                        stream.write(bigPayload, pos, n)
                        stream.flush()
                        if (!partial) initialGetBytesSent.addAndGet(n.toLong())
                        pos += n
                        // Throttle enough to trigger parallel split and make range workers finish later than Worker 0
                        Thread.sleep(if (partial) 4L else 2L)
                    }
                }
            } catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        try {
            val output = File(temp.newFolder(), "early_close.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "early_close.bin", output.path)
            assertEquals(DownloadStatus.COMPLETED, runTask(item))
            assertArrayEquals(bigPayload, output.readBytes())
            // With 2 parallel ranges on 8 MiB, Worker 0 owns ~4 MiB; early close must stop initial GET
            // well before sending the full 8 MiB.
            assertTrue(
                "Expected early close to stop initial GET well below 8 MiB (sent=${initialGetBytesSent.get()})",
                initialGetBytesSent.get() < 6L * 1024L * 1024L,
            )
        } finally { server.stop(0) }
    }

    @Test fun `slow stream flushes progress promptly via slow-flush timer`() = runBlocking {
        // Sends 8 KiB every 80 ms (~100 KiB/s, total 64 KiB < 128 KiB buffer).
        // Without a slow-flush timer, zero bytes would be committed until the entire 64 KiB finished (~640 ms).
        val slowPayload = ByteArray(64 * 1024) { (it * 5).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.createContext("/slow") { exchange ->
            exchange.responseHeaders.add("ETag", "\"slow1\"")
            exchange.sendResponseHeaders(200, slowPayload.size.toLong())
            try {
                exchange.responseBody.use { out ->
                    var pos = 0
                    while (pos < slowPayload.size) {
                        val n = minOf(8 * 1024, slowPayload.size - pos)
                        out.write(slowPayload, pos, n)
                        out.flush()
                        pos += n
                        Thread.sleep(80)
                    }
                }
            } catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        try {
            val output = File(temp.newFolder(), "slow.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/slow", "slow.bin", output.path)
            val intermediateBytes = CopyOnWriteArrayList<Long>()
            val done = CompletableDeferred<DownloadStatus>()
            val task = DownloadTask(
                item = item,
                client = OkHttpClient(),
                onProgress = { t -> intermediateBytes.add(t.item.downloadedBytes) },
                onStatusChange = { _, status ->
                    if (status == DownloadStatus.COMPLETED || status == DownloadStatus.FAILED) done.complete(status)
                },
            )
            task.start(this)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(15_000) { done.await() })
            assertArrayEquals(slowPayload, output.readBytes())
            assertTrue(
                "Expected at least one partial progress tick before 64 KiB completion (ticks=$intermediateBytes)",
                intermediateBytes.any { it in 1L until slowPayload.size.toLong() },
            )
        } finally { server.stop(0) }
    }

    @Test fun `low-RAM pool caps parallel ranges and retains zero idle buffers after task completion`() = runBlocking {
        val largePayload = ByteArray(16 * 1024 * 1024) { (it * 13).toByte() }
        val requestCount = java.util.concurrent.atomic.AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.createContext("/file") { exchange ->
            requestCount.incrementAndGet()
            val range = exchange.requestHeaders.getFirst("Range")
            exchange.responseHeaders.add("ETag", "\"lowram\"")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            val matched = range?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
            val start = matched?.groupValues?.get(1)?.toInt() ?: 0
            val end = matched?.groupValues?.get(2)?.toInt() ?: largePayload.lastIndex
            val partial = matched != null
            if (partial) exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${largePayload.size}")
            exchange.sendResponseHeaders(if (partial) 206 else 200, (end - start + 1).toLong())
            try {
                exchange.responseBody.use { out ->
                    var pos = start
                    while (pos <= end) {
                        val n = minOf(32 * 1024, end - pos + 1)
                        out.write(largePayload, pos, n)
                        pos += n
                        if (pos - start < 256 * 1024) Thread.sleep(1) // Slow enough during probe to trigger split
                    }
                }
            } catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        try {
            val lowRamPool = DownloadBufferPool.forDeviceProfile(
                isLowRamDevice = true,
                totalRamBytes = 2L * 1024 * 1024 * 1024,
            )
            val output = File(temp.newFolder(), "lowram.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "lowram.bin", output.path)
            val task = DownloadTask(item = item, client = OkHttpClient(), bufferPool = lowRamPool)
            withTimeout(20_000) { task.start(this@runBlocking).join() }
            assertEquals(DownloadStatus.COMPLETED, item.status)
            assertArrayEquals(largePayload, output.readBytes())
            assertTrue("Low-RAM pool must cap requests to <= 4 (was ${requestCount.get()})", requestCount.get() <= 4)
            assertTrue("Shared pool caches at most maxPooledBuffers", lowRamPool.cachedCount <= lowRamPool.maxPooledBuffers)
            lowRamPool.clear()
            assertEquals(0, lowRamPool.cachedCount)
        } finally { server.stop(0) }
    }

    @Test fun `server 429 concurrency limit triggers worker backoff and completes cleanly`() = runBlocking {
        val data = ByteArray(12 * 1024 * 1024) { (it * 29).toByte() }
        val inFlight = java.util.concurrent.atomic.AtomicInteger(0)
        val throttledResponses = java.util.concurrent.atomic.AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.createContext("/limited") { exchange ->
            val current = inFlight.incrementAndGet()
            try {
                val range = exchange.requestHeaders.getFirst("Range")
                if (range != null && current > 2) {
                    throttledResponses.incrementAndGet()
                    exchange.responseHeaders.add("Retry-After", "0")
                    exchange.sendResponseHeaders(429, -1)
                    exchange.close()
                    return@createContext
                }
                exchange.responseHeaders.add("ETag", "\"lim429\"")
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                val matched = range?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
                val start = matched?.groupValues?.get(1)?.toInt() ?: 0
                val end = matched?.groupValues?.get(2)?.toInt() ?: data.lastIndex
                val partial = matched != null
                if (partial) exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${data.size}")
                exchange.sendResponseHeaders(if (partial) 206 else 200, (end - start + 1).toLong())
                try {
                    exchange.responseBody.use { out ->
                        var pos = start
                        while (pos <= end) {
                            val n = minOf(16 * 1024, end - pos + 1)
                            out.write(data, pos, n)
                            out.flush()
                            pos += n
                            Thread.sleep(2)
                        }
                    }
                } catch (_: java.io.IOException) { }
                exchange.close()
            } finally {
                inFlight.decrementAndGet()
            }
        }
        server.start()
        try {
            val output = File(temp.newFolder(), "limited429.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/limited", "limited429.bin", output.path)
            assertEquals(DownloadStatus.COMPLETED, runTask(item, retryBaseDelayMillis = 5L))
            assertArrayEquals(data, output.readBytes())
            assertTrue("Expected server to emit at least one 429 during ramp", throttledResponses.get() >= 1)
        } finally { server.stop(0) }
    }

    @Test fun `HTTP2 protocol caps parallel segments to HTTP2_MAX_STREAMS`() = runBlocking {
        val data = ByteArray(16 * 1024 * 1024) { (it * 3).toByte() }
        val requestCount = java.util.concurrent.atomic.AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.createContext("/h2") { exchange ->
            requestCount.incrementAndGet()
            val range = exchange.requestHeaders.getFirst("Range")
            exchange.responseHeaders.add("ETag", "\"h2v1\"")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            val matched = range?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
            val start = matched?.groupValues?.get(1)?.toInt() ?: 0
            val end = matched?.groupValues?.get(2)?.toInt() ?: data.lastIndex
            val partial = matched != null
            if (partial) exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${data.size}")
            exchange.sendResponseHeaders(if (partial) 206 else 200, (end - start + 1).toLong())
            try {
                exchange.responseBody.use { out ->
                    var pos = start
                    while (pos <= end) {
                        val n = minOf(32 * 1024, end - pos + 1)
                        out.write(data, pos, n)
                        pos += n
                        if (pos - start < 256 * 1024) Thread.sleep(2) // Trigger split decision
                    }
                }
            } catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        try {
            // Simulate an HTTP/2 negotiated response via OkHttp application interceptor
            val h2Client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    chain.proceed(chain.request()).newBuilder()
                        .protocol(okhttp3.Protocol.HTTP_2)
                        .build()
                }
                .build()
            val output = File(temp.newFolder(), "h2.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/h2", "h2.bin", output.path)
            val task = DownloadTask(item = item, client = h2Client)
            withTimeout(20_000) { task.start(this@runBlocking).join() }
            assertEquals(DownloadStatus.COMPLETED, item.status)
            assertArrayEquals(data, output.readBytes())
            assertTrue(
                "HTTP/2 must cap requests to <= ${DownloadTask.HTTP2_MAX_STREAMS} (was ${requestCount.get()})",
                requestCount.get() <= DownloadTask.HTTP2_MAX_STREAMS,
            )
        } finally { server.stop(0) }
    }

    @Test fun `straggler tail work-stealing completes faster and preserves byte integrity`() = runBlocking {
        val data = ByteArray(16 * 1024 * 1024) { (it * 41).toByte() }
        val reqNum = java.util.concurrent.atomic.AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.createContext("/straggler") { exchange ->
            val id = reqNum.incrementAndGet()
            val range = exchange.requestHeaders.getFirst("Range")
            exchange.responseHeaders.add("ETag", "\"strag1\"")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            val matched = range?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
            val start = matched?.groupValues?.get(1)?.toInt() ?: 0
            val end = matched?.groupValues?.get(2)?.toInt() ?: data.lastIndex
            val partial = matched != null
            if (partial) exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${data.size}")
            exchange.sendResponseHeaders(if (partial) 206 else 200, (end - start + 1).toLong())
            try {
                exchange.responseBody.use { out ->
                    var pos = start
                    val isSlowStraggler = id == 2
                    while (pos <= end) {
                        val n = minOf(16 * 1024, end - pos + 1)
                        out.write(data, pos, n)
                        out.flush()
                        pos += n
                        // Connection #2 is a ~1 MiB/s straggler; others run ~16 MiB/s
                        Thread.sleep(if (isSlowStraggler) 16L else 1L)
                    }
                }
            } catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        try {
            val output = File(temp.newFolder(), "straggler.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/straggler", "straggler.bin", output.path)
            val startMs = System.nanoTime() / 1_000_000L
            assertEquals(DownloadStatus.COMPLETED, runTask(item))
            val elapsedMs = System.nanoTime() / 1_000_000L - startMs
            assertArrayEquals(data, output.readBytes())
            // Without stealing, a 4 MiB segment at 1 MiB/s takes ~4000 ms.
            // With stealing, it must issue >4 requests and finish well under 3000 ms.
            assertTrue("Expected tail stealing to issue >4 requests (was ${reqNum.get()})", reqNum.get() > 4)
            assertTrue("Expected straggler steal to finish < 3000 ms (was ${elapsedMs}ms)", elapsedMs < 3_000L)
        } finally { server.stop(0) }
    }

    @Test fun `engine onNetworkChanged is safe before and after client init`() {
        val engine = DownloadEngine()
        engine.onNetworkChanged()
        engine.trimIdleBuffers(0L)
        engine.close()
    }

    @Test fun `fast single stream probe continuation preserves single segment checksum across restart`() = runBlocking {
        val data = ByteArray(2 * 1024 * 1024) { ((it * 43) xor (it ushr 6)).toByte() }
        val paused = CompletableDeferred<Unit>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        val requestCount = java.util.concurrent.atomic.AtomicInteger(0)
        server.createContext("/fast") { exchange ->
            val req = requestCount.incrementAndGet()
            exchange.responseHeaders.add("ETag", "\"fast-cont\"")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            val range = exchange.requestHeaders.getFirst("Range")?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
            val start = range?.groupValues?.get(1)?.toInt() ?: 0
            val end = range?.groupValues?.get(2)?.toInt() ?: data.lastIndex
            if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${data.size}")
            exchange.sendResponseHeaders(if (range != null) 206 else 200, (end - start + 1).toLong())
            try {
                exchange.responseBody.use { out ->
                    if (req == 1) {
                        // Send first 512 KiB at full speed so the 256 KiB probe classifies as fast,
                        // then pause the stream briefly so the test can snapshot & pause mid-segment.
                        out.write(data, 0, 512 * 1024)
                        out.flush()
                        runBlocking { try { withTimeout(2_000) { paused.await() } } catch (_: Exception) {} }
                        out.write(data, 512 * 1024, data.size - 512 * 1024)
                        out.flush()
                    } else {
                        out.write(data, start, end - start + 1)
                        out.flush()
                    }
                }
            } catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "fast-cont.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/fast", "fast-cont.bin", output.path)
            val task = DownloadTask(item, OkHttpClient())
            val job = task.start(scope)
            withTimeout(10_000) {
                while (task.snapshotProgress().downloadedBytes < 512 * 1024L) delay(10)
            }
            task.pause()
            paused.complete(Unit)
            job.join()
            val snap = task.snapshotProgress()
            task.cleanup()?.join()
            assertEquals("Fast single-stream continuation should remain a single segment", 1, snap.segments.size)
            assertEquals(0L, snap.segments[0].startByte)
            assertEquals(data.size - 1L, snap.segments[0].endByte)
            assertTrue("Expected >= 512 KiB saved", snap.downloadedBytes >= 512 * 1024L)

            val restarted = DownloadItem(
                2, item.url, output.name, output.path,
                totalBytes = item.totalBytes,
                downloadedBytes = snap.downloadedBytes,
                metadata = item.metadata.copy(),
            )
            val done = CompletableDeferred<DownloadStatus>()
            DownloadTask(
                restarted,
                OkHttpClient(),
                restoredSegments = snap.segments,
                onStatusChange = { _, st ->
                    if (st == DownloadStatus.COMPLETED || st == DownloadStatus.FAILED) done.complete(st)
                },
            ).start(scope)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(15_000) { done.await() })
            assertArrayEquals(data, output.readBytes())
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test fun `bandwidth limited download avoids splitting when single connection saturates cap`() = runBlocking {
        val data = ByteArray(1536 * 1024) { ((it * 17) xor (it ushr 5)).toByte() }
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/limited") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.add("ETag", "\"lim-sat\"")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            val range = exchange.requestHeaders.getFirst("Range")?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
            val start = range?.groupValues?.get(1)?.toInt() ?: 0
            val end = range?.groupValues?.get(2)?.toInt() ?: data.lastIndex
            if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${data.size}")
            exchange.sendResponseHeaders(if (range != null) 206 else 200, (end - start + 1).toLong())
            try {
                exchange.responseBody.use { out ->
                    var pos = start
                    while (pos <= end) {
                        val c = minOf(32 * 1024, end - pos + 1)
                        out.write(data, pos, c)
                        out.flush()
                        pos += c
                        Thread.sleep(10L) // ~3.2 MiB/s server; easily saturates 512 KiB/s cap
                    }
                }
            } catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "lim-sat.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/limited", output.name, output.path)
            val done = CompletableDeferred<DownloadStatus>()
            DownloadTask(
                item = item,
                client = OkHttpClient(),
                bandwidthLimiter = BandwidthLimiter(512L * 1024),
                onStatusChange = { _, st ->
                    if (st == DownloadStatus.COMPLETED || st == DownloadStatus.FAILED) done.complete(st)
                },
            ).start(scope)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(15_000) { done.await() })
            assertArrayEquals(data, output.readBytes())
            assertEquals("Expected single request when 1 connection saturates bandwidth cap", 1, requests.get())
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test fun `bandwidth limited download still splits when single connection is slower than cap`() = runBlocking {
        val data = ByteArray(1536 * 1024) { ((it * 29) xor (it ushr 4)).toByte() }
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/slow-per-conn") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.add("ETag", "\"lim-split\"")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            val range = exchange.requestHeaders.getFirst("Range")?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
            val start = range?.groupValues?.get(1)?.toInt() ?: 0
            val end = range?.groupValues?.get(2)?.toInt() ?: data.lastIndex
            if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${data.size}")
            exchange.sendResponseHeaders(if (range != null) 206 else 200, (end - start + 1).toLong())
            try {
                exchange.responseBody.use { out ->
                    var pos = start
                    while (pos <= end) {
                        val c = minOf(8 * 1024, end - pos + 1)
                        out.write(data, pos, c)
                        out.flush()
                        pos += c
                        Thread.sleep(25L) // ~320 KiB/s per conn << 4 MiB/s user cap
                    }
                }
            } catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "lim-split.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/slow-per-conn", output.name, output.path)
            val done = CompletableDeferred<DownloadStatus>()
            DownloadTask(
                item = item,
                client = OkHttpClient(),
                bandwidthLimiter = BandwidthLimiter(4L * 1024 * 1024),
                onStatusChange = { _, st ->
                    if (st == DownloadStatus.COMPLETED || st == DownloadStatus.FAILED) done.complete(st)
                },
            ).start(scope)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(15_000) { done.await() })
            assertArrayEquals(data, output.readBytes())
            assertTrue("Expected parallel range requests when server per-conn speed << user cap (got ${requests.get()})", requests.get() >= 2)
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test fun `fast async commit recovers cleanly from mid-transfer socket drop with intact BLAKE3`() = runBlocking {
        // 6 MiB payload triggers async double-buffered commit (> 2 MiB remaining, fast localhost).
        val data = ByteArray(6 * 1024 * 1024) { ((it * 37) xor (it ushr 8)).toByte() }
        CuttingServer(data, maxChunkPerResponse = 3 * 1024 * 1024 + 13_337).use { cutting ->
            val output = File(temp.newFolder(), "async-drop.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${cutting.port}/file", output.name, output.path)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val done = CompletableDeferred<DownloadStatus>()
            try {
                // First request drops mid-buffer after ~3 MiB + 13 KiB; retry resumes seamlessly.
                cutting.healthy = false
                DownloadTask(
                    item = item,
                    client = OkHttpClient(),
                    retryBaseDelayMillis = 10L,
                    onProgress = { task ->
                        if (task.item.downloadedBytes >= 2 * 1024 * 1024L) {
                            cutting.healthy = true
                        }
                    },
                    onStatusChange = { _, st ->
                        if (st == DownloadStatus.COMPLETED || st == DownloadStatus.FAILED) done.complete(st)
                    },
                ).start(scope)
                assertEquals(DownloadStatus.COMPLETED, withTimeout(20_000) { done.await() })
                assertArrayEquals(data, output.readBytes())
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun `fast async commit drains cleanly when bandwidth limit enabled mid-transfer`() = runBlocking {
        val data = ByteArray(6 * 1024 * 1024) { ((it * 53) xor (it ushr 9)).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/toggle-limit") { exchange ->
            exchange.responseHeaders.add("ETag", "\"toggle-v1\"")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            exchange.sendResponseHeaders(200, data.size.toLong())
            try {
                exchange.responseBody.use { out ->
                    var pos = 0
                    while (pos < data.size) {
                        val c = minOf(128 * 1024, data.size - pos)
                        out.write(data, pos, c)
                        out.flush()
                        pos += c
                    }
                }
            } catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "async-toggle.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/toggle-limit", output.name, output.path)
            val limiter = BandwidthLimiter(0L)
            val pool = DownloadBufferPool.forDeviceProfile(isLowRamDevice = false, totalRamBytes = 8L * 1024 * 1024 * 1024)
            val done = CompletableDeferred<DownloadStatus>()
            DownloadTask(
                item = item,
                client = OkHttpClient(),
                bandwidthLimiter = limiter,
                bufferPool = pool,
                onProgress = { task ->
                    if (task.item.downloadedBytes >= 1024 * 1024L && !limiter.isLimited) {
                        limiter.updateLimit(8L * 1024 * 1024)
                    }
                },
                onStatusChange = { _, st ->
                    if (st == DownloadStatus.COMPLETED || st == DownloadStatus.FAILED) done.complete(st)
                },
            ).start(scope)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(20_000) { done.await() })
            assertArrayEquals(data, output.readBytes())
            assertTrue("Pooled buffers must be returned after completion", pool.cachedCount <= 4)
            pool.clear()
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test fun `low ram buffer pool skips async commit and completes fast transfer with bounded buffers`() = runBlocking {
        // 6 MiB single-stream (> ASYNC_COMMIT_MIN_REMAINING_BYTES = 4 MiB) deterministically enters
        // the allowAsyncCommit=true path so the test verifies low-RAM pool skips async commit.
        val data = ByteArray(6 * 1024 * 1024) { ((it * 61) xor (it ushr 7)).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/lowram") { exchange ->
            exchange.responseHeaders.add("ETag", "\"lowram-v1\"")
            exchange.sendResponseHeaders(200, data.size.toLong())
            try {
                exchange.responseBody.use { out -> out.write(data); out.flush() }
            } catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "lowram.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/lowram", output.name, output.path)
            val lowRamPool = DownloadBufferPool.forDeviceProfile(isLowRamDevice = true, totalRamBytes = 2L * 1024 * 1024 * 1024)
            val done = CompletableDeferred<DownloadStatus>()
            DownloadTask(
                item = item,
                client = OkHttpClient(),
                bufferPool = lowRamPool,
                onStatusChange = { _, st ->
                    if (st == DownloadStatus.COMPLETED || st == DownloadStatus.FAILED) done.complete(st)
                },
            ).start(scope)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(15_000) { done.await() })
            assertArrayEquals(data, output.readBytes())
            // Single-stream synchronous path acquires only 1 buffer, never 2.
            assertEquals("Low-RAM pool must not allocate a 2nd async buffer", 1, lowRamPool.cachedCount)
            lowRamPool.clear()
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test fun `ring async committer cancels cleanly mid-stream without leaking buffers or native hashers`() = runBlocking {
        val data = ByteArray(16 * 1024 * 1024) { ((it * 71) xor (it ushr 6)).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/cancel-ring") { exchange ->
            exchange.responseHeaders.add("ETag", "\"ring-cancel\"")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            exchange.sendResponseHeaders(200, data.size.toLong())
            try {
                exchange.responseBody.use { out ->
                    var pos = 0
                    while (pos < data.size) {
                        val c = minOf(256 * 1024, data.size - pos)
                        out.write(data, pos, c)
                        out.flush()
                        pos += c
                    }
                }
            } catch (_: java.io.IOException) { }
            exchange.close()
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "ring-cancel.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/cancel-ring", output.name, output.path)
            val pool = DownloadBufferPool.forDeviceProfile(isLowRamDevice = false, totalRamBytes = 8L * 1024 * 1024 * 1024)
            lateinit var task: DownloadTask
            task = DownloadTask(
                item = item,
                client = OkHttpClient(),
                bufferPool = pool,
                onProgress = { t ->
                    if (t.item.downloadedBytes >= 2 * 1024 * 1024L) {
                        task.cancel(scope)
                    }
                },
            )
            val job = task.start(scope)
            withTimeout(15_000) { job.join() }
            // Wait briefly for cancel cleanup job to finish deleting .part and closing hashers
            task.cancel(scope).join()
            assertTrue("All pooled buffers must be returned on cancel", pool.cachedCount in 1..4)
            pool.clear()
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test fun `pause and resume continues without losing progress when server ignores Range`() = runBlocking {
        val (server, requests) = server(ignoreRange = true, slow = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "file.apk")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "file.apk", output.path)
            val done = CompletableDeferred<DownloadStatus>()
            val minBytesAfterPause = java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE)
            val trackingMin = java.util.concurrent.atomic.AtomicBoolean(false)
            val task = DownloadTask(
                item,
                OkHttpClient(),
                onProgress = { t ->
                    if (trackingMin.get()) {
                        val b = t.item.downloadedBytes
                        minBytesAfterPause.accumulateAndGet(b, ::minOf)
                    }
                },
                onStatusChange = { _, status ->
                    if (status == DownloadStatus.COMPLETED || status == DownloadStatus.FAILED) done.complete(status)
                },
            )
            task.start(scope)
            // Wait until range refusal has settled and > 512 KiB has been downloaded.
            withTimeout(10_000) { while (item.downloadedBytes < 512 * 1024L) delay(20) }
            val requestsBeforePause = requests.size
            task.pause()
            assertEquals(DownloadStatus.PAUSED, item.status)
            val bytesAtFirstPause = item.downloadedBytes
            assertTrue("Partial progress must exist before pause", bytesAtFirstPause >= 512 * 1024L)
            delay(150)

            trackingMin.set(true)
            task.resume(scope)
            withTimeout(10_000) { while (item.downloadedBytes < bytesAtFirstPause + 256 * 1024L) delay(20) }

            // Pause and resume a second time on the same live stream!
            task.pause()
            assertEquals(DownloadStatus.PAUSED, item.status)
            val bytesAtSecondPause = item.downloadedBytes
            assertTrue(bytesAtSecondPause > bytesAtFirstPause)
            delay(150)

            task.resume(scope)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(30_000) { done.await() })
            assertNull(item.errorMessage)
            assertArrayEquals(payload, output.readBytes())
            assertFalse(File(output.path + ".part").exists())
            assertTrue(
                "Progress must continue monotonically without restarting from 0 (min=${minBytesAfterPause.get()}, pausedAt=$bytesAtFirstPause)",
                minBytesAfterPause.get() >= bytesAtFirstPause,
            )
            assertEquals(
                "No extra HTTP requests should be issued when resuming a parked live stream",
                requestsBeforePause,
                requests.size,
            )
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test fun `evicted parked stream falls back cleanly on range-ignoring server`() = runBlocking {
        val (server, _) = server(ignoreRange = true, slow = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "file.apk")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "file.apk", output.path)
            val done = CompletableDeferred<DownloadStatus>()
            val task = DownloadTask(item, OkHttpClient(), onStatusChange = { _, status ->
                if (status == DownloadStatus.COMPLETED || status == DownloadStatus.FAILED) done.complete(status)
            })
            task.start(scope)
            withTimeout(10_000) { while (item.downloadedBytes < 384 * 1024L) delay(20) }
            task.pause()
            delay(100)
            // Simulate network change or idle expiry closing the parked stream.
            task.evictParkedStream()
            task.resume(scope)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(30_000) { done.await() })
            assertNull(item.errorMessage)
            assertArrayEquals(payload, output.readBytes())
            assertFalse(File(output.path + ".part").exists())
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test fun `chunked unknown-length download pauses and resumes losslessly via parked stream`() = runBlocking {
        val (server, requests) = server(unknown = true, slow = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val output = File(temp.newFolder(), "chunked.bin")
            val item = DownloadItem(1, "http://127.0.0.1:${server.address.port}/file", "chunked.bin", output.path)
            val done = CompletableDeferred<DownloadStatus>()
            val task = DownloadTask(item, OkHttpClient(), onStatusChange = { _, status ->
                if (status == DownloadStatus.COMPLETED || status == DownloadStatus.FAILED) done.complete(status)
            })
            task.start(scope)
            withTimeout(10_000) { while (item.downloadedBytes < 256 * 1024L) delay(20) }
            task.pause()
            assertEquals(DownloadStatus.PAUSED, item.status)
            val pausedAt = item.downloadedBytes
            delay(100)
            task.resume(scope)
            assertEquals(DownloadStatus.COMPLETED, withTimeout(30_000) { done.await() })
            assertNull(item.errorMessage)
            assertArrayEquals(payload, output.readBytes())
            assertEquals("Chunked pause/resume must reuse single GET", 1, requests.size)
            assertTrue(pausedAt >= 256 * 1024L)
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test fun `restored multi-segment resume restarts cleanly when server ignores Range with same ETag`() = runBlocking {
        val (server, _) = server(ignoreRange = true)
        try {
            val output = File(temp.newFolder(), "file.apk")
            val half = payload.size / 2
            java.io.RandomAccessFile(output.path + ".part", "rw").use {
                it.setLength(payload.size.toLong())
                it.write(payload, 0, 1000)
                it.seek(half.toLong())
                it.write(payload, half, 2000)
            }
            val states = listOf(
                PersistedSegment(0, half - 1L, 1000, false, hash(payload.copyOf(1000))),
                PersistedSegment(half.toLong(), payload.lastIndex.toLong(), 2000, false, hash(payload.copyOfRange(half, half + 2000))),
            )
            val item = DownloadItem(
                1,
                "http://127.0.0.1:${server.address.port}/file",
                "file.apk",
                output.path,
                totalBytes = payload.size.toLong(),
                downloadedBytes = 3000,
                metadata = DownloadMetadata(etag = "\"v1\""),
            )
            val permits = java.util.concurrent.Semaphore(8)
            val pool = DownloadBufferPool(
                bufferSize = 64 * 1024,
                maxPooledBuffers = 8,
                maxWorkersPerDownload = 4,
                maxGlobalWorkers = 8,
            )
            val done = CompletableDeferred<DownloadStatus>()
            val task = DownloadTask(
                item,
                OkHttpClient(),
                restoredSegments = states,
                bufferPool = pool,
                globalWorkerPermits = permits,
                onStatusChange = { _, status ->
                    if (status == DownloadStatus.COMPLETED || status == DownloadStatus.FAILED) done.complete(status)
                },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                task.resume(scope)
                assertEquals(DownloadStatus.COMPLETED, withTimeout(15_000) { done.await() })
                assertNull(item.errorMessage)
                assertArrayEquals(payload, output.readBytes())
                assertEquals("All global permits must be released", 8, permits.availablePermits())
                assertFalse(File(output.path + ".part").exists())
            } finally {
                scope.cancel()
                pool.clear()
            }
        } finally {
            server.stop(0)
        }
    }

    /** Raw HTTP/1.1 server that closes each connection after at most [maxChunkPerResponse] bytes. */
    private class CuttingServer(
        private val body: ByteArray,
        private val maxChunkPerResponse: Int,
        private val rejectRanges: Boolean = false,
    ) : java.io.Closeable {
        private val serverSocket = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        @Volatile private var closed = false
        @Volatile var healthy = false
        val port get() = serverSocket.localPort

        init {
            executor.execute {
                while (!closed) {
                    val socket = try { serverSocket.accept() } catch (_: java.io.IOException) { break }
                    executor.execute { handle(socket) }
                }
            }
        }

        private fun handle(socket: java.net.Socket) {
            socket.use { s ->
                try {
                    val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val requestLine = input.readLine() ?: return
                    var rangeHeader: String? = null
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) rangeHeader = line.substringAfter(':').trim()
                    }
                    val matched = rangeHeader?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
                    val out = s.getOutputStream()
                    if (matched != null && rejectRanges) {
                        val reject = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        out.write(reject.toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                        return
                    }
                    val start = matched?.groupValues?.get(1)?.toInt() ?: 0
                    val end = matched?.groupValues?.get(2)?.toInt() ?: body.lastIndex
                    val length = end - start + 1
                    val headers = buildString {
                        append("HTTP/1.1 ${if (matched != null) "206 Partial Content" else "200 OK"}\r\n")
                        append("ETag: \"v1\"\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        if (matched != null) append("Content-Range: bytes $start-$end/${body.size}\r\n")
                        append("Content-Length: $length\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(Charsets.ISO_8859_1))
                    val send = if (healthy) length else minOf(length, maxChunkPerResponse)
                    out.write(body, start, send)
                    out.flush()
                } catch (_: java.io.IOException) { }
            }
        }

        override fun close() {
            closed = true
            try {
                serverSocket.close()
            } catch (_: Exception) {
            }
            executor.shutdownNow()
        }
    }
}
