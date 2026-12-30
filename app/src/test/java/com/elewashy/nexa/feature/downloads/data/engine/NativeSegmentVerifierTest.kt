package com.elewashy.nexa.feature.downloads.data.engine

import com.elewashy.nexa.feature.downloads.data.persistence.PersistedSegment
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadMetadata
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.elewashy.nexa.nativebridge.NexaNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * Verifies Phase 3 native BLAKE3 streaming & parallel `pread` download resume verification,
 * legacy SHA-256 backwards compatibility, corruption detection, and throughput benchmark.
 */
class NativeSegmentVerifierTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `native streaming blake3 checkpoint verifies via parallel pread and resumes incrementally`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val payload = ByteArray(2 * 1024 * 1024) { ((it * 31) xor (it ushr 7)).toByte() }
        val file = File(tempFolder.root, "partial.bin").apply { writeBytes(payload) }

        val seg0 = DownloadSegment(0, 0L, 1024L * 1024L - 1L)
        val seg1 = DownloadSegment(1, 1024L * 1024L, 2L * 1024L * 1024L - 1L)
        val buf = ByteBuffer.allocateDirect(64 * 1024)

        // Feed full seg0 (completed) and first half of seg1 (incomplete)
        var off = 0
        while (off < 1024 * 1024) {
            buf.clear()
            buf.put(payload, off, 64 * 1024)
            buf.flip()
            seg0.updateDigestAndAdvance(buf, 64 * 1024)
            off += 64 * 1024
        }
        val seg1Half = 512 * 1024
        off = 1024 * 1024
        while (off < 1024 * 1024 + seg1Half) {
            buf.clear()
            buf.put(payload, off, 64 * 1024)
            buf.flip()
            seg1.updateDigestAndAdvance(buf, 64 * 1024)
            off += 64 * 1024
        }

        val c0 = seg0.checksum()
        val c1 = seg1.checksum()
        assertNotNull(c0)
        assertNotNull(c1)
        assertTrue("Expected b3: prefix", c0!!.startsWith(SegmentHasher.BLAKE3_PREFIX))
        assertTrue("Expected b3: prefix", c1!!.startsWith(SegmentHasher.BLAKE3_PREFIX))
        seg0.close()
        seg1.close()

        // Verify both segments in one parallel native pread call (keep hasher only for incomplete seg1)
        val handles = NexaNative.verifyBlake3Segments(
            path = file.absolutePath,
            starts = longArrayOf(0L, 1024L * 1024L),
            lengths = longArrayOf(1024L * 1024L, seg1Half.toLong()),
            expectedHexes = arrayOf(
                SegmentHasher.stripBlake3Prefix(c0),
                SegmentHasher.stripBlake3Prefix(c1),
            ),
            keepHasherFlags = intArrayOf(0, 1),
        )!!
        assertEquals(2, handles.size)
        assertEquals(0L, handles[0])
        assertTrue("Incomplete segment must return live hasher handle", handles[1] > 0L)

        // Continue feeding the remaining half of seg1 into the restored native hasher
        val restored = NativeBlake3SegmentHasher.fromHandle(handles[1])
        restored.use { hasher ->
            var pos = 1024 * 1024 + seg1Half
            while (pos < 2 * 1024 * 1024) {
                buf.clear()
                buf.put(payload, pos, 64 * 1024)
                buf.flip()
                hasher.update(buf)
                pos += 64 * 1024
            }
            val resumedFullChecksum = hasher.checksum()

            // Compare against a fresh single-pass native hasher over all of seg1
            val reference = NativeBlake3SegmentHasher.createOrNull()!!
            reference.use { ref ->
                var p = 1024 * 1024
                while (p < 2 * 1024 * 1024) {
                    buf.clear()
                    buf.put(payload, p, 64 * 1024)
                    buf.flip()
                    ref.update(buf)
                    p += 64 * 1024
                }
                assertEquals(ref.checksum(), resumedFullChecksum)
            }
        }
    }

    @Test
    fun `legacy unprefixed SHA-256 restored segments still verify and complete cleanly`() = runBlocking {
        val data = ByteArray(128 * 1024) { (it * 13).toByte() }
        val finalFile = File(tempFolder.root, "legacy.bin")
        val partFile = File(finalFile.path + DownloadTask.PART_SUFFIX).apply { writeBytes(data) }
        val sha256Hex = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

        val item = DownloadItem(
            id = 1L,
            url = "https://example.test/legacy.bin",
            fileName = "legacy.bin",
            filePath = finalFile.path,
            totalBytes = data.size.toLong(),
            downloadedBytes = data.size.toLong(),
            status = DownloadStatus.PAUSED,
            metadata = DownloadMetadata(etag = "\"v1\""),
        )
        val restored = listOf(
            PersistedSegment(
                startByte = 0L,
                endByte = data.size.toLong() - 1L,
                downloadedBytes = data.size.toLong(),
                completed = true,
                sha256 = sha256Hex,
            ),
        )
        val task = DownloadTask(item = item, client = OkHttpClient(), restoredSegments = restored)
        task.resume(this).join()

        assertEquals(DownloadStatus.COMPLETED, item.status)
        assertTrue(finalFile.isFile)
        assertTrue(!partFile.exists())
        assertArrayEquals(data, finalFile.readBytes())
    }

    @Test
    fun `corrupted b3 segment fails with ERROR_UNSAFE_RESUME`() = runBlocking {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val data = ByteArray(128 * 1024) { (it * 7).toByte() }
        val finalFile = File(tempFolder.root, "corrupt.bin")
        val partFile = File(finalFile.path + DownloadTask.PART_SUFFIX).apply { writeBytes(data) }

        val seg = DownloadSegment(0, 0L, data.size.toLong() - 1L)
        val buf = ByteBuffer.allocateDirect(data.size).apply { put(data); flip() }
        seg.updateDigestAndAdvance(buf, data.size)
        val validB3 = seg.checksum()!!
        seg.close()

        // Flip a byte on disk after checkpointing
        val mutated = data.copyOf()
        mutated[4096] = (mutated[4096].toInt() xor 0xFF).toByte()
        partFile.writeBytes(mutated)

        val item = DownloadItem(
            id = 2L,
            url = "https://example.test/corrupt.bin",
            fileName = "corrupt.bin",
            filePath = finalFile.path,
            totalBytes = data.size.toLong(),
            downloadedBytes = data.size.toLong(),
            status = DownloadStatus.PAUSED,
            metadata = DownloadMetadata(etag = "\"v1\""),
        )
        val task = DownloadTask(
            item = item,
            client = OkHttpClient(),
            restoredSegments = listOf(
                PersistedSegment(0L, data.size.toLong() - 1L, data.size.toLong(), true, validB3),
            ),
        )
        task.resume(this).join()

        assertEquals(DownloadStatus.FAILED, item.status)
        assertEquals(DownloadTask.ERROR_UNSAFE_RESUME, item.errorMessage)
        assertEquals(0L, NexaNative.debugHandleCounts()[2])
    }

    @Test
    fun `SegmentPlan and unstarted DownloadSegments allocate zero native BLAKE3 handles`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val before = NexaNative.debugHandleCounts()[2]
        val planned = SegmentPlan.createSegments(100L * 1024L * 1024L, startOffset = 256 * 1024L, startId = 1)
        assertEquals(8, planned.size)
        assertEquals(256 * 1024L, planned.first().startByte)
        assertEquals(256 * 1024L + 100L * 1024L * 1024L - 1L, planned.last().endByte)
        assertEquals(before, NexaNative.debugHandleCounts()[2])
    }

    @Test
    fun `benchmark parallel native pread BLAKE3 vs Kotlin FileChannel SHA-256 on 64 MiB`() = runBlocking {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val totalSize = 64 * 1024 * 1024
        val segments = 4
        val segLen = (totalSize / segments).toLong()
        val file = File(tempFolder.root, "bench64.bin")
        val chunk = ByteArray(1024 * 1024) { ((it * 17) and 0xFF).toByte() }
        file.outputStream().buffered().use { out ->
            repeat(64) { out.write(chunk) }
        }

        // Precompute expected SHA-256 and BLAKE3 hashes per segment
        val starts = LongArray(segments) { it * segLen }
        val lengths = LongArray(segments) { segLen }
        val expectedSha = Array(segments) {
            val md = MessageDigest.getInstance("SHA-256")
            repeat(16) { md.update(chunk) }
            md.digest().joinToString("") { "%02x".format(it) }
        }
        val expectedB3 = Array(segments) {
            val h = NativeBlake3SegmentHasher.createOrNull()!!
            val direct = ByteBuffer.allocateDirect(chunk.size)
            h.use { hasher ->
                repeat(16) {
                    direct.clear(); direct.put(chunk); direct.flip()
                    hasher.update(direct)
                }
                SegmentHasher.stripBlake3Prefix(hasher.checksum()!!)
            }
        }
        val keepNone = IntArray(segments) { 0 }

        // Warmup
        NexaNative.verifyBlake3Segments(file.absolutePath, starts, lengths, expectedB3, keepNone)

        val t0 = System.nanoTime()
        val nativeRes = NexaNative.verifyBlake3Segments(file.absolutePath, starts, lengths, expectedB3, keepNone)!!
        val nativeMs = (System.nanoTime() - t0) / 1_000_000.0
        assertEquals(segments, nativeRes.size)

        val t1 = System.nanoTime()
        FileChannel.open(file.toPath(), StandardOpenOption.READ).use { ch ->
            coroutineScope {
                (0 until segments).map { i ->
                    async(Dispatchers.IO) {
                        val md = MessageDigest.getInstance("SHA-256")
                        val buf = ByteBuffer.allocateDirect(64 * 1024)
                        var pos = starts[i]
                        var rem = lengths[i]
                        while (rem > 0) {
                            buf.clear()
                            buf.limit(minOf(buf.capacity().toLong(), rem).toInt())
                            val r = ch.read(buf, pos)
                            buf.flip()
                            md.update(buf)
                            pos += r
                            rem -= r
                        }
                        val hex = md.digest().joinToString("") { "%02x".format(it) }
                        assertEquals(expectedSha[i], hex)
                    }
                }.awaitAll()
            }
        }
        val kotlinMs = (System.nanoTime() - t1) / 1_000_000.0
        val speedup = kotlinMs / nativeMs.coerceAtLeast(0.01)
        println(
            String.format(
                "BENCHMARK_RESUME_64MIB: kotlin_sha256=%.2fms (%.0f MiB/s) | rust_pread_blake3=%.2fms (%.0f MiB/s) | speedup=%.2fx",
                kotlinMs, 64.0 / (kotlinMs / 1000.0), nativeMs, 64.0 / (nativeMs / 1000.0), speedup,
            ),
        )
    }

    @Test
    fun `cancellable native verification aborts immediately without leaking handles or tokens`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val before = NexaNative.debugHandleCounts()
        val data = ByteArray(256 * 1024) { (it * 19).toByte() }
        val file = File(tempFolder.root, "cancel_verify.bin").apply { writeBytes(data) }

        val token = NexaNative.createCancelToken()
        assertTrue("Cancel token must be positive", token > 0L)
        try {
            NexaNative.cancelToken(token)
            val result = NexaNative.verifyBlake3Segments(
                path = file.absolutePath,
                starts = longArrayOf(0L),
                lengths = longArrayOf(data.size.toLong()),
                expectedHexes = arrayOf("0".repeat(64)),
                keepHasherFlags = intArrayOf(1),
                cancelToken = token,
            )!!
            assertEquals(1, result.size)
            assertEquals(NexaNative.VERIFY_ERR_CANCELLED, result[0])
        } finally {
            NexaNative.releaseCancelToken(token)
        }
        val after = NexaNative.debugHandleCounts()
        assertEquals("Cancel token count must not leak", before[1], after[1])
        assertEquals("Hasher count must not leak", before[2], after[2])
    }
}
