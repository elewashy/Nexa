package com.elewashy.nexa

import android.os.Build
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.elewashy.nexa.feature.adblock.data.PublicSuffixDomainResolver
import com.elewashy.nexa.feature.adblock.data.engine.CachingRegistrableDomainResolver
import com.elewashy.nexa.feature.adblock.data.engine.FilterEngine
import com.elewashy.nexa.feature.adblock.data.engine.FilterEngineSnapshot
import com.elewashy.nexa.feature.adblock.data.engine.FilterRuleSyntax
import com.elewashy.nexa.feature.adblock.data.engine.MatchResult
import com.elewashy.nexa.feature.adblock.data.engine.NativeFilterEngine
import com.elewashy.nexa.feature.adblock.data.engine.RedirectResources
import com.elewashy.nexa.feature.adblock.data.engine.RequestType
import com.elewashy.nexa.feature.downloads.data.engine.DownloadSegment
import com.elewashy.nexa.feature.downloads.data.engine.DownloadTask
import com.elewashy.nexa.feature.downloads.data.engine.NativeBlake3SegmentHasher
import com.elewashy.nexa.feature.downloads.data.engine.SegmentHasher
import com.elewashy.nexa.feature.downloads.data.persistence.PersistedSegment
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadMetadata
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.elewashy.nexa.nativebridge.NexaNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Real-device Android ART end-to-end validation and profiling suite covering:
 *  - Native library loading across ABIs (`arm64-v8a`, `armeabi-v7a`, `x86_64`)
 *  - AdBlock differential parity, zero-copy `mmap` snapshots, corruption safety, cancellation,
 *    and concurrent `ArcSwap` stress
 *  - Downloads: multi-segment fresh download, pause/resume, simulated process restart,
 *    large 32 MiB file transfer + resume, legacy SHA-256 compatibility, corruption rejection,
 *    and cancellation cleanup
 *  - On-device Kotlin vs Rust AdBlock and Download Resume benchmarks + memory telemetry
 */
@RunWith(AndroidJUnit4::class)
class NativeEndToEndInstrumentedTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val testDir: File
        get() = File(context.noBackupFilesDir, "e2e_native_tests").apply { mkdirs() }

    private fun tag(): String = "NexaE2E[${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"}/API${Build.VERSION.SDK_INT}]"

    @Test
    fun t01_nativeLibraryLoadsAndMatchesExpectedAbiVersion() {
        Log.i(tag(), "NexaNative.isAvailable=${NexaNative.isAvailable}, abiVersion=${NexaNative.abiVersion()}, primaryAbi=${Build.SUPPORTED_ABIS.joinToString()}")
        assertTrue("libnexa_native.so must load on device", NexaNative.isAvailable)
        assertEquals(NexaNative.EXPECTED_ABI_VERSION, NexaNative.abiVersion())
    }

    @Test
    fun t02_adblockParitySnapshotCorruptionCancelAndArcSwapStressOnDevice() {
        assumeTrue("Requires native build", NexaNative.isAvailable)
        val dir = File(testDir, "adblock").apply { deleteRecursively(); mkdirs() }
        val rules = buildString {
            append("! Device E2E filter list\n")
            append("||ads.device.example^\n")
            append("||tracker.device.example/px.gif\$image,third-party\n")
            append("||important.device.example^\$important\n")
            append("@@||important.device.example/soft.js\n")
            append("@@||important.device.example/hard.js\$important\n")
            append("||redir.device.example^\$script,redirect=noop.js\n")
            append("\$removeparam=utm_source\n")
            append("||news.device.example^\$csp=script-src 'self'\n")
            append("news.device.example##.ad-card\n")
            append("##.low-generic-device\n")
            append("embedder.device.example>>##+js(nowoif)\n")
            append("news.device.example##+js(set-constant, adFlag, false)\n")
            RedirectResources.CANONICAL_NAMES.forEachIndexed { idx, name ->
                append("||r").append(idx).append(".redir.example^\$redirect=").append(name).append('\n')
            }
        }
        val listFile = File(dir, "list.txt").apply { writeText(rules) }
        val snapFile = File(dir, "engine.rkyv")
        val key = "device-key-v1"

        // Compile via streaming disk reader -> atomic rkyv snapshot
        val outcome = NativeFilterEngine.compileFiles(
            lists = listOf(NativeFilterEngine.ListFileInput(listFile.absolutePath, trusted = true, sourceKey = "dev")),
            customRules = listOf("||custom.device.example^"),
            trustCustomRules = false,
            customSourceKey = "custom",
            snapshotFile = snapFile,
            snapshotKey = key,
        )
        assertTrue("Expected native compile success", outcome is NativeFilterEngine.CompileOutcome.Success)
        val compiled = (outcome as NativeFilterEngine.CompileOutcome.Success).engine
        assertTrue("Snapshot file must exist", snapFile.isFile && snapFile.length() > 64)
        compiled.close()

        // Reopen via zero-copy mmap
        val mapped = NativeFilterEngine.openSnapshot(snapFile, key)
        assertNotNull("Valid snapshot must mmap on device", mapped)

        // Compare against Kotlin oracle using real OkHttp PublicSuffixDomainResolver
        val resolver = CachingRegistrableDomainResolver(PublicSuffixDomainResolver)
        val kotlinEngine = FilterEngine.Builder(resolver).apply {
            listFile.bufferedReader().use { addList(it, trusted = true, sourceKey = "dev") }
            addRules(listOf("||custom.device.example^"), trusted = false, sourceKey = "custom")
        }.build()

        mapped!!.use { nativeEng ->
            assertEquals(kotlinEngine.stats, nativeEng.stats)
            assertEquals(kotlinEngine.sourceRuleCounts, nativeEng.sourceRuleCounts)
            val pageK = kotlinEngine.pageContext("https://news.device.example/story")
            val pageN = nativeEng.pageContext("https://news.device.example/story")

            for (url in listOf(
                "https://sub.ads.device.example/a.js",
                "https://custom.device.example/b.js",
                "https://tracker.device.example/px.gif",
                "https://important.device.example/soft.js",
                "https://important.device.example/hard.js",
                "https://redir.device.example/sdk.js",
                "https://clean.device.example/app.js",
            )) {
                val type = if (url.endsWith(".gif")) RequestType.IMAGE else RequestType.SCRIPT
                val rk = kotlinEngine.matchRequest(url, type, pageK)
                val rn = nativeEng.matchRequest(url, type, pageN)
                assertEquals("Decision mismatch for $url", rk.decision, rn.decision)
                assertEquals("Redirect mismatch for $url", rk.redirect, rn.redirect)
                assertEquals("FilterText mismatch for $url", rk.filterText, rn.filterText)
            }
            RedirectResources.CANONICAL_NAMES.forEachIndexed { idx, expected ->
                val res = nativeEng.matchRequest("https://r$idx.redir.example/x.js", RequestType.SCRIPT, pageN)
                assertEquals(MatchResult.Decision.REDIRECT, res.decision)
                assertEquals(expected, res.redirect)
            }
            assertEquals(
                kotlinEngine.removeParams("https://news.device.example/p?utm_source=x&id=7"),
                nativeEng.removeParams("https://news.device.example/p?utm_source=x&id=7"),
            )
            assertEquals(
                kotlinEngine.cosmeticPayload("https://news.device.example/", null),
                nativeEng.cosmeticPayload("https://news.device.example/", null),
            )
            assertEquals(
                kotlinEngine.cosmeticPayload("https://cdn.other.example/frame", "https://embedder.device.example/"),
                nativeEng.cosmeticPayload("https://cdn.other.example/frame", "https://embedder.device.example/"),
            )
            assertEquals(
                kotlinEngine.genericCssTokens("https://news.device.example/", null, ".low-generic-device .other"),
                nativeEng.genericCssTokens("https://news.device.example/", null, ".low-generic-device .other"),
            )
            assertEquals(
                FilterRuleSyntax.classifyKotlin("||ads.example^\$important", false),
                FilterRuleSyntax.classify("||ads.example^\$important", false),
            )
        }

        // Corruption / wrong-key / truncation safety (no SIGSEGV/SIGBUS)
        assertNull(NativeFilterEngine.openSnapshot(snapFile, "wrong-key"))
        val badBytes = snapFile.readBytes().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        val corruptFile = File(dir, "corrupt.rkyv").apply { writeBytes(badBytes) }
        assertNull(NativeFilterEngine.openSnapshot(corruptFile, key))
        val truncFile = File(dir, "trunc.rkyv").apply { writeBytes(badBytes.copyOf(20)) }
        assertNull(NativeFilterEngine.openSnapshot(truncFile, key))

        // Cooperative cancel token
        val token = NexaNative.createCancelToken()
        try {
            NexaNative.cancelToken(token)
            val cancelled = NativeFilterEngine.compileFiles(
                lists = listOf(NativeFilterEngine.ListFileInput(listFile.absolutePath, false, "dev")),
                customRules = emptyList(),
                trustCustomRules = false,
                customSourceKey = null,
                cancelToken = token,
            )
            assertEquals(NativeFilterEngine.CompileOutcome.Cancelled, cancelled)
        } finally {
            NexaNative.releaseCancelToken(token)
        }

        // Concurrent ArcSwap reader/writer stress on device
        val proxy = NativeFilterEngine.openSnapshot(snapFile, key)!!.activateAsSharedProxy()
        val running = AtomicBoolean(true)
        val err = AtomicReference<Throwable?>(null)
        val started = CountDownLatch(6)
        val pool = Executors.newFixedThreadPool(6)
        try {
            repeat(6) {
                pool.submit {
                    started.countDown()
                    try {
                        val page = proxy.pageContext("https://news.device.example/")
                        while (running.get()) {
                            proxy.matchRequest("https://ads.device.example/x.js", RequestType.SCRIPT, page)
                            proxy.matchRequest("https://clean.device.example/y.js", RequestType.SCRIPT, page)
                        }
                    } catch (t: Throwable) {
                        err.compareAndSet(null, t)
                    }
                }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            repeat(8) { i ->
                NativeFilterEngine.compileStrings(listOf(Triple("||swap-$i.example^", true, "s$i")))
                    .activateAsSharedProxy()
            }
            NativeFilterEngine.resetActiveToEmpty()
        } finally {
            running.set(false)
            pool.shutdownNow()
        }
        assertNull("ArcSwap concurrent stress threw", err.get())
        dir.deleteRecursively()
    }

    @Test
    fun t03_downloadsFreshPauseResumeProcessRestartLegacyShaCorruptionAndCancelOnDevice() {
        runBlocking {
        val dir = File(testDir, "downloads").apply { deleteRecursively(); mkdirs() }
        val payloadSize = 12 * 1024 * 1024 // 12 MiB multi-segment test
        val payload = ByteArray(payloadSize) { i -> ((i * 31) xor (i ushr 7) xor (i ushr 13)).toByte() }
        val expectedSha256 = sha256(payload)

        LocalRangeServer(payload, throttleChunkDelayMs = 2L).use { server ->
            val client = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()

            // 1. Fresh multi-segment download
            val freshFile = File(dir, "fresh.bin")
            val freshItem = DownloadItem(
                id = 101L,
                url = server.url("/fresh.bin"),
                fileName = freshFile.name,
                filePath = freshFile.absolutePath,
            )
            val freshTask = DownloadTask(item = freshItem, client = client)
            freshTask.start(this).join()
            assertEquals("Fresh download must complete", DownloadStatus.COMPLETED, freshItem.status)
            assertEquals(payloadSize.toLong(), freshFile.length())
            assertEquals(expectedSha256, sha256(freshFile))
            val snapAfterFresh = freshTask.snapshotProgress()
            if (NexaNative.isAvailable) {
                assertTrue(
                    "Native build must emit b3: checkpoints",
                    snapAfterFresh.segments.all { it.sha256?.startsWith(SegmentHasher.BLAKE3_PREFIX) == true },
                )
            }

            // 2. Pause mid-download -> simulate process restart (brand new DownloadTask from PersistedSegments) -> resume & verify
            val resumeFile = File(dir, "resumed.bin")
            val resumeItem = DownloadItem(
                id = 102L,
                url = server.url("/resumed.bin"),
                fileName = resumeFile.name,
                filePath = resumeFile.absolutePath,
            )
            val pausedOnce = AtomicBoolean(false)
            lateinit var firstTask: DownloadTask
            firstTask = DownloadTask(
                item = resumeItem,
                client = client,
                onProgress = { task ->
                    if (task.item.downloadedBytes >= 2 * 1024 * 1024 && pausedOnce.compareAndSet(false, true)) {
                        task.pause()
                    }
                },
            )
            firstTask.start(this).join()
            // Wait briefly if pause triggered right at boundary
            val persisted = firstTask.snapshotProgress()
            firstTask.cleanup()
            assertTrue("Expected partial progress before restart", persisted.downloadedBytes > 0L)

            if (resumeItem.status != DownloadStatus.COMPLETED) {
                val restartedItem = DownloadItem(
                    id = 102L,
                    url = server.url("/resumed.bin"),
                    fileName = resumeFile.name,
                    filePath = resumeFile.absolutePath,
                    totalBytes = persisted.totalBytes,
                    downloadedBytes = persisted.downloadedBytes,
                    status = DownloadStatus.PAUSED,
                    metadata = resumeItem.metadata,
                )
                val secondTask = DownloadTask(
                    item = restartedItem,
                    client = client,
                    restoredSegments = persisted.segments,
                )
                secondTask.resume(this).join()
                assertEquals("Resumed task after simulated process restart must complete", DownloadStatus.COMPLETED, restartedItem.status)
            }
            assertEquals(payloadSize.toLong(), resumeFile.length())
            assertEquals(expectedSha256, sha256(resumeFile))

            // 3. Legacy unprefixed SHA-256 checkpoint compatibility
            val legacyBytes = payload.copyOfRange(0, 512 * 1024)
            val legacyFile = File(dir, "legacy.bin")
            File(legacyFile.path + DownloadTask.PART_SUFFIX).writeBytes(legacyBytes)
            val legacyItem = DownloadItem(
                id = 103L,
                url = server.url("/legacy.bin"),
                fileName = legacyFile.name,
                filePath = legacyFile.absolutePath,
                totalBytes = legacyBytes.size.toLong(),
                downloadedBytes = legacyBytes.size.toLong(),
                status = DownloadStatus.PAUSED,
                metadata = DownloadMetadata(etag = "\"etag-v1\""),
            )
            val legacyTask = DownloadTask(
                item = legacyItem,
                client = client,
                restoredSegments = listOf(
                    PersistedSegment(
                        startByte = 0L,
                        endByte = legacyBytes.size.toLong() - 1L,
                        downloadedBytes = legacyBytes.size.toLong(),
                        completed = true,
                        sha256 = sha256(legacyBytes),
                    ),
                ),
            )
            legacyTask.resume(this).join()
            assertEquals(DownloadStatus.COMPLETED, legacyItem.status)
            assertArrayEquals(legacyBytes, legacyFile.readBytes())

            // 4. Corrupted .part file detection
            if (NexaNative.isAvailable) {
                val corruptFile = File(dir, "corrupt.bin")
                val part = File(corruptFile.path + DownloadTask.PART_SUFFIX).apply { writeBytes(legacyBytes) }
                val seg = DownloadSegment(0, 0L, legacyBytes.size.toLong() - 1L)
                val direct = ByteBuffer.allocateDirect(legacyBytes.size).apply { put(legacyBytes); flip() }
                seg.updateDigestAndAdvance(direct, legacyBytes.size)
                val validB3 = seg.checksum()!!
                seg.close()
                // Mutate 1 byte
                val mutated = legacyBytes.copyOf().also { it[1024] = (it[1024].toInt() xor 0xFF).toByte() }
                part.writeBytes(mutated)
                val corruptItem = DownloadItem(
                    id = 104L,
                    url = server.url("/corrupt.bin"),
                    fileName = corruptFile.name,
                    filePath = corruptFile.absolutePath,
                    totalBytes = legacyBytes.size.toLong(),
                    downloadedBytes = legacyBytes.size.toLong(),
                    status = DownloadStatus.PAUSED,
                    metadata = DownloadMetadata(etag = "\"etag-v1\""),
                )
                val corruptTask = DownloadTask(
                    item = corruptItem,
                    client = client,
                    restoredSegments = listOf(
                        PersistedSegment(0L, legacyBytes.size.toLong() - 1L, legacyBytes.size.toLong(), true, validB3),
                    ),
                )
                corruptTask.resume(this).join()
                assertEquals(DownloadStatus.FAILED, corruptItem.status)
                assertEquals(DownloadTask.ERROR_UNSAFE_RESUME, corruptItem.errorMessage)
            }

            // 5. Cancellation cleans up .part file
            val cancelFile = File(dir, "cancelled.bin")
            val cancelItem = DownloadItem(
                id = 105L,
                url = server.url("/cancelled.bin"),
                fileName = cancelFile.name,
                filePath = cancelFile.absolutePath,
            )
            val cancelTask = DownloadTask(item = cancelItem, client = client)
            cancelTask.start(this)
            delay(40)
            cancelTask.cancel(this).join()
            assertEquals(DownloadStatus.CANCELLED, cancelItem.status)
            assertFalse("Part file must be deleted on cancel", File(cancelFile.path + DownloadTask.PART_SUFFIX).exists())
        }
        dir.deleteRecursively()
        }
    }

    @Test
    fun t04_onDeviceBenchmarksAdblock20kAndResume32MiB() {
        runBlocking {
        assumeTrue("Requires native build", NexaNative.isAvailable)
        val dir = File(testDir, "bench").apply { deleteRecursively(); mkdirs() }

        // ── A. AdBlock 20k-rule Kotlin vs Rust benchmark on real ART ────
        val corpus = buildString(1024 * 1024) {
            append("! 20k on-device benchmark corpus\n")
            for (i in 0 until 10_000) append("||ad-host-").append(i).append(".tracker.example^\n")
            for (i in 0 until 4_000) append("||cdn-").append(i).append(".ads.example/banner/*.js\$script,third-party,domain=news").append(i % 50).append(".example|~safe.example\n")
            for (i in 0 until 800) append("||redir-").append(i).append(".ads.example^\$script,redirect=noop.js\n")
            for (i in 0 until 2_000) append("@@||allow-").append(i).append(".cdn.example^\$script\n")
            for (i in 0 until 1_800) append("news").append(i % 40).append(".example##.promo-slot-").append(i).append('\n')
            for (i in 0 until 1_000) append("##.low-generic-ad-").append(i).append('\n')
            for (i in 0 until 200) append("##div[data-high-ad=\"").append(i).append("\"]\n")
            for (i in 0 until 200) append("news").append(i % 20).append(".example##+js(set-constant, adFlag").append(i).append(", false)\n")
            append("\$removeparam=utm_source\n||news1.example^\$csp=script-src 'self'\n")
        }
        val listFile = File(dir, "corpus.txt").apply { writeText(corpus) }
        val resolver = CachingRegistrableDomainResolver(PublicSuffixDomainResolver)
        val key = "device-bench-v1"

        System.gc()
        val javaBeforeK = usedJavaHeapKb()
        val tCompileK0 = System.nanoTime()
        val kotlinEngine = FilterEngine.Builder(resolver).apply {
            listFile.bufferedReader().use { addList(it, trusted = true, sourceKey = "c") }
        }.build()
        val kotlinCompileMs = (System.nanoTime() - tCompileK0) / 1_000_000.0
        val kotlinSnapFile = File(dir, "engine.snapshot")
        kotlinSnapFile.outputStream().use { FilterEngineSnapshot.write(kotlinEngine, key, it) }

        val tRestoreK0 = System.nanoTime()
        val kotlinRestored = kotlinSnapFile.inputStream().use { FilterEngineSnapshot.read(it, key, resolver) }!!
        val kotlinRestoreMs = (System.nanoTime() - tRestoreK0) / 1_000_000.0
        System.gc()
        val javaDeltaKotlinKb = usedJavaHeapKb() - javaBeforeK

        val nativeSnapFile = File(dir, "engine.rkyv")
        val nativeBeforeN = Debug.getNativeHeapAllocatedSize() / 1024
        val javaBeforeN = usedJavaHeapKb()
        val tCompileN0 = System.nanoTime()
        val compileOutcome = NativeFilterEngine.compileFiles(
            lists = listOf(NativeFilterEngine.ListFileInput(listFile.absolutePath, trusted = true, sourceKey = "c")),
            customRules = emptyList(),
            trustCustomRules = false,
            customSourceKey = null,
            snapshotFile = nativeSnapFile,
            snapshotKey = key,
        ) as NativeFilterEngine.CompileOutcome.Success
        val nativeCompileMs = (System.nanoTime() - tCompileN0) / 1_000_000.0
        compileOutcome.engine.close()

        val tRestoreN0 = System.nanoTime()
        val nativeProxy = NativeFilterEngine.openSnapshot(nativeSnapFile, key)!!.activateAsSharedProxy()
        val nativeRestoreMs = (System.nanoTime() - tRestoreN0) / 1_000_000.0
        System.gc()
        val javaDeltaNativeKb = usedJavaHeapKb() - javaBeforeN
        val nativeHeapDeltaKb = (Debug.getNativeHeapAllocatedSize() / 1024) - nativeBeforeN

        val urls = Array(200) { i ->
            when (i % 4) {
                0 -> "https://static.news1.example/assets/chunk-$i.js"
                1 -> "https://sub.ad-host-${i * 40}.tracker.example/p.js"
                2 -> "https://redir-${i * 3}.ads.example/sdk.js"
                else -> "https://cdn-${i * 15}.ads.example/banner/slot-$i.js"
            }
        }
        val pageK = kotlinRestored.pageContext("https://news1.example/article/42")
        val pageN = nativeProxy.pageContext("https://news1.example/article/42")
        // Warmup
        repeat(10) { for (u in urls) { kotlinRestored.matchRequest(u, RequestType.SCRIPT, pageK); nativeProxy.matchRequest(u, RequestType.SCRIPT, pageN) } }

        val runs = 50 // 10,000 requests
        val tMK0 = System.nanoTime()
        var kb = 0
        repeat(runs) { for (u in urls) if (kotlinRestored.matchRequest(u, RequestType.SCRIPT, pageK).shouldBlock) kb++ }
        val kotlinMatchNs = (System.nanoTime() - tMK0).toDouble() / (runs * urls.size)

        val tMN0 = System.nanoTime()
        var nb = 0
        repeat(runs) { for (u in urls) if (nativeProxy.matchRequest(u, RequestType.SCRIPT, pageN).shouldBlock) nb++ }
        val nativeMatchNs = (System.nanoTime() - tMN0).toDouble() / (runs * urls.size)
        assertEquals(kb, nb)

        val rawTokens = (0 until 256).joinToString(" ") { if (it % 32 == 0) ".low-generic-ad-$it" else ".cls-$it" }
        val cRuns = 100
        val tCK0 = System.nanoTime(); repeat(cRuns) { kotlinRestored.cosmeticPayload("https://news1.example/article/42", null) }
        val kotlinCosUs = (System.nanoTime() - tCK0) / 1000.0 / cRuns
        val tCN0 = System.nanoTime(); repeat(cRuns) { nativeProxy.cosmeticPayload("https://news1.example/article/42", null) }
        val nativeCosUs = (System.nanoTime() - tCN0) / 1000.0 / cRuns

        val tGK0 = System.nanoTime(); repeat(cRuns) { kotlinRestored.genericCssTokens("https://news1.example/article/42", null, rawTokens) }
        val kotlinGenUs = (System.nanoTime() - tGK0) / 1000.0 / cRuns
        val tGN0 = System.nanoTime(); repeat(cRuns) { nativeProxy.genericCssTokens("https://news1.example/article/42", null, rawTokens) }
        val nativeGenUs = (System.nanoTime() - tGN0) / 1000.0 / cRuns

        NativeFilterEngine.resetActiveToEmpty()

        // ── B. Large 32 MiB 4-segment resume verification benchmark ─────
        val file32 = File(dir, "large32.bin")
        val chunk1m = ByteArray(1024 * 1024) { ((it * 17) and 0xFF).toByte() }
        file32.outputStream().buffered().use { out -> repeat(32) { out.write(chunk1m) } }
        val segLen = 8L * 1024L * 1024L
        val starts = LongArray(4) { it * segLen }
        val lengths = LongArray(4) { segLen }
        val expSha = Array(4) {
            val md = MessageDigest.getInstance("SHA-256")
            repeat(8) { md.update(chunk1m) }
            md.digest().joinToString("") { "%02x".format(it) }
        }
        val expB3 = Array(4) {
            val h = NativeBlake3SegmentHasher.createOrNull()!!
            val direct = ByteBuffer.allocateDirect(chunk1m.size)
            h.use { hasher ->
                repeat(8) { direct.clear(); direct.put(chunk1m); direct.flip(); hasher.update(direct) }
                SegmentHasher.stripBlake3Prefix(hasher.checksum()!!)
            }
        }
        val keepNone = IntArray(4) { 0 }
        // Warmup page cache
        NexaNative.verifyBlake3Segments(file32.absolutePath, starts, lengths, expB3, keepNone)

        val tResN0 = System.nanoTime()
        val nativeRes = NexaNative.verifyBlake3Segments(file32.absolutePath, starts, lengths, expB3, keepNone)!!
        val resNativeMs = (System.nanoTime() - tResN0) / 1_000_000.0
        assertEquals(4, nativeRes.size)

        val tResK0 = System.nanoTime()
        FileChannel.open(file32.toPath(), StandardOpenOption.READ).use { ch ->
            coroutineScope {
                (0 until 4).map { i ->
                    async(Dispatchers.IO) {
                        val md = MessageDigest.getInstance("SHA-256")
                        val buf = ByteBuffer.allocateDirect(64 * 1024)
                        var pos = starts[i]; var rem = lengths[i]
                        while (rem > 0) {
                            buf.clear(); buf.limit(minOf(buf.capacity().toLong(), rem).toInt())
                            val r = ch.read(buf, pos); buf.flip(); md.update(buf); pos += r; rem -= r
                        }
                        assertEquals(expSha[i], md.digest().joinToString("") { "%02x".format(it) })
                    }
                }.awaitAll()
            }
        }
        val resKotlinMs = (System.nanoTime() - tResK0) / 1_000_000.0

        val summary = String.format(
            "DEVICE_BENCH_RESULTS [%s | API %d | %s]:\n" +
                "  adblock_compile:  kotlin=%.1fms | rust+rkyv=%.1fms (%.2fx)\n" +
                "  adblock_restore:  kotlin=%.2fms | rust_mmap=%.2fms (%.2fx)\n" +
                "  adblock_snap_kb:  kotlin=%dKB | rkyv=%dKB\n" +
                "  adblock_mem_kb:   kotlin_java_delta=%+dKB | rust_java_delta=%+dKB | rust_native_heap_delta=%+dKB\n" +
                "  adblock_matchReq: kotlin=%.0fns | rust_jni=%.0fns (%.2fx)\n" +
                "  adblock_cosmetic: kotlin=%.1fus | rust_jni=%.1fus (%.2fx)\n" +
                "  adblock_genCss:   kotlin=%.1fus | rust_jni=%.1fus (%.2fx)\n" +
                "  resume_32mib:     kotlin_sha256=%.2fms (%.0f MiB/s) | rust_blake3=%.2fms (%.0f MiB/s) (%.2fx)",
            Build.MODEL, Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.firstOrNull() ?: "?",
            kotlinCompileMs, nativeCompileMs, kotlinCompileMs / nativeCompileMs.coerceAtLeast(0.01),
            kotlinRestoreMs, nativeRestoreMs, kotlinRestoreMs / nativeRestoreMs.coerceAtLeast(0.01),
            kotlinSnapFile.length() / 1024, nativeSnapFile.length() / 1024,
            javaDeltaKotlinKb, javaDeltaNativeKb, nativeHeapDeltaKb,
            kotlinMatchNs, nativeMatchNs, kotlinMatchNs / nativeMatchNs.coerceAtLeast(1.0),
            kotlinCosUs, nativeCosUs, kotlinCosUs / nativeCosUs.coerceAtLeast(0.01),
            kotlinGenUs, nativeGenUs, kotlinGenUs / nativeGenUs.coerceAtLeast(0.01),
            resKotlinMs, 32.0 / (resKotlinMs / 1000.0), resNativeMs, 32.0 / (resNativeMs / 1000.0),
            resKotlinMs / resNativeMs.coerceAtLeast(0.01),
        )
        Log.i(tag(), summary)
        InstrumentationRegistry.getInstrumentation().sendStatus(
            0,
            android.os.Bundle().apply { putString("stream", "\n$summary\n") },
        )
        dir.deleteRecursively()
        }
    }

    private fun usedJavaHeapKb(): Long {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / 1024
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { inp ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Minimal deterministic HTTP/1.1 Range server bound to loopback for on-device download tests. */
    private class LocalRangeServer(
        private val data: ByteArray,
        private val throttleChunkDelayMs: Long = 0L,
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val pool = Executors.newCachedThreadPool()
        private val requestCount = AtomicInteger(0)

        init {
            pool.submit {
                while (running.get()) {
                    val conn = try {
                        socket.accept()
                    } catch (_: SocketException) {
                        break
                    } catch (_: Exception) {
                        continue
                    }
                    pool.submit { handle(conn) }
                }
            }
        }

        fun url(path: String): String = "http://127.0.0.1:${socket.localPort}$path"

        private fun handle(conn: java.net.Socket) {
            conn.use { s ->
                s.soTimeout = 10_000
                val inp = BufferedInputStream(s.getInputStream())
                val out = BufferedOutputStream(s.getOutputStream())
                val headerBytes = readHeaders(inp) ?: return
                val lines = String(headerBytes, Charsets.ISO_8859_1).split("\r\n")
                val rangeHeader = lines.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim()
                requestCount.incrementAndGet()

                var start = 0
                var end = data.size - 1
                var partial = false
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    val spec = rangeHeader.removePrefix("bytes=")
                    val parts = spec.split('-')
                    start = parts[0].toIntOrNull() ?: 0
                    end = parts.getOrNull(1)?.takeIf(String::isNotEmpty)?.toIntOrNull() ?: (data.size - 1)
                    end = minOf(end, data.size - 1)
                    partial = true
                }
                val length = (end - start + 1).coerceAtLeast(0)
                val status = if (partial) "206 Partial Content" else "200 OK"
                val headers = buildString {
                    append("HTTP/1.1 ").append(status).append("\r\n")
                    append("Content-Type: application/octet-stream\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("ETag: \"etag-v1\"\r\n")
                    append("Content-Length: ").append(length).append("\r\n")
                    if (partial) {
                        append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(data.size).append("\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray(Charsets.ISO_8859_1))
                out.flush()
                var pos = start
                val chunkSize = 64 * 1024
                while (pos <= end && running.get()) {
                    val n = minOf(chunkSize, end - pos + 1)
                    out.write(data, pos, n)
                    out.flush()
                    pos += n
                    if (throttleChunkDelayMs > 0L) {
                        try { Thread.sleep(throttleChunkDelayMs) } catch (_: InterruptedException) { break }
                    }
                }
            }
        }

        private fun readHeaders(inp: BufferedInputStream): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            var state = 0
            while (out.size() < 16_384) {
                val b = inp.read()
                if (b < 0) return null
                out.write(b)
                state = when {
                    b == '\r'.code && (state == 0 || state == 2) -> state + 1
                    b == '\n'.code && (state == 1 || state == 3) -> state + 1
                    else -> 0
                }
                if (state == 4) return out.toByteArray()
            }
            return null
        }

        override fun close() {
            running.set(false)
            try { socket.close() } catch (_: Exception) {}
            pool.shutdownNow()
        }
    }
}
