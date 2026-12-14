package com.elewashy.nexa

import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.elewashy.nexa.feature.adblock.data.PublicSuffixDomainResolver
import com.elewashy.nexa.feature.adblock.data.engine.CachingRegistrableDomainResolver
import com.elewashy.nexa.feature.adblock.data.engine.FilterEngine
import com.elewashy.nexa.feature.adblock.data.engine.NativeFilterEngine
import com.elewashy.nexa.feature.adblock.data.engine.RequestType
import com.elewashy.nexa.feature.downloads.data.engine.DownloadSegment
import com.elewashy.nexa.feature.downloads.data.engine.DownloadTask
import com.elewashy.nexa.feature.downloads.data.engine.SegmentHasher
import com.elewashy.nexa.feature.downloads.data.persistence.PersistedSegment
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadMetadata
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.elewashy.nexa.nativebridge.NexaNative
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Production-readiness stress, leak-detection, PSL differential, and heavy-workload
 * PSS/RSS memory profiling suite executed on real Android ART devices.
 */
@RunWith(AndroidJUnit4::class)
class ProductionStressInstrumentedTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val workDir: File
        get() = File(context.noBackupFilesDir, "prod_stress_tests").apply { mkdirs() }

    private fun logStatus(message: String) {
        val tag = "NexaProdAudit[${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"}/API${Build.VERSION.SDK_INT}]"
        Log.i(tag, message)
        InstrumentationRegistry.getInstrumentation().sendStatus(
            0,
            Bundle().apply { putString("stream", "\n$message\n") },
        )
    }

    @Test
    fun s01_exhaustivePslDifferentialAgainstOkHttpOnDevice() {
        assumeTrue("Requires native build", NexaNative.isAvailable)
        val hosts = listOf(
            "com", "example.com", "www.example.com", "a.b.c.d.example.com",
            "co.uk", "bbc.co.uk", "news.bbc.co.uk", "org.uk", "gov.uk", "ac.uk", "ox.ac.uk",
            "com.au", "abc.com.au", "co.jp", "yahoo.co.jp", "com.br", "uol.com.br",
            "com.cn", "sina.com.cn", "net.nz", "co.za", "com.tw",
            "github.io", "nexa.github.io", "sub.nexa.github.io",
            "blogspot.com", "myblog.blogspot.com", "s3.amazonaws.com", "bucket.s3.amazonaws.com",
            "cloudfront.net", "d1234.cloudfront.net", "herokuapp.com", "app.herokuapp.com",
            "pages.dev", "site.pages.dev", "workers.dev", "fn.workers.dev",
            "0emm.com", "foo.0emm.com", "bar.foo.0emm.com",
            "compute.amazonaws.com", "ec2.us-east-1.compute.amazonaws.com",
            "alces.network", "node.alces.network", "sub.node.alces.network",
            // All 8 Mozilla PSL exceptions + wildcard siblings
            "ck", "foo.ck", "a.foo.ck", "www.ck", "sub.www.ck",
            "kawasaki.jp", "ward.kawasaki.jp", "sub.ward.kawasaki.jp", "city.kawasaki.jp", "a.city.kawasaki.jp",
            "kitakyushu.jp", "ward.kitakyushu.jp", "sub.ward.kitakyushu.jp", "city.kitakyushu.jp", "a.city.kitakyushu.jp",
            "kobe.jp", "ward.kobe.jp", "sub.ward.kobe.jp", "city.kobe.jp", "a.city.kobe.jp",
            "nagoya.jp", "ward.nagoya.jp", "sub.ward.nagoya.jp", "city.nagoya.jp", "a.city.nagoya.jp",
            "sapporo.jp", "ward.sapporo.jp", "sub.ward.sapporo.jp", "city.sapporo.jp", "a.city.sapporo.jp",
            "sendai.jp", "ward.sendai.jp", "sub.ward.sendai.jp", "city.sendai.jp", "a.city.sendai.jp",
            "yokohama.jp", "ward.yokohama.jp", "sub.ward.yokohama.jp", "city.yokohama.jp", "a.city.yokohama.jp",
            "bd", "foo.bd", "sub.foo.bd", "kh", "foo.kh", "sub.foo.kh", "mm", "foo.mm", "sub.foo.mm",
            // IDN punycode suffixes
            "xn--andy-ira.no", "foo.xn--andy-ira.no", "sub.foo.xn--andy-ira.no",
            "xn--aroport-bya.ci", "site.xn--aroport-bya.ci", "a.site.xn--aroport-bya.ci",
            "xn--p1ai", "site.xn--p1ai", "www.site.xn--p1ai",
            "xn--fiqs8s", "site.xn--fiqs8s", "sub.site.xn--fiqs8s",
            "xn--j1amh", "site.xn--j1amh", "sub.site.xn--j1amh",
            "xn--o3cw4h", "site.xn--o3cw4h", "sub.site.xn--o3cw4h",
            "localhost", "intranet", "", "example", "ads.example", "sub.ads.example",
            "127.0.0.1", "192.168.1.1", "[::1]",
        )
        repeat(2) { pass ->
            for (h in hosts) {
                assertEquals(
                    "On-device PSL mismatch (pass=$pass) for '$h'",
                    PublicSuffixDomainResolver.registrableDomain(h),
                    NexaNative.registrableDomain(h),
                )
            }
        }
        logStatus("PSL_OKHTTP_PARITY [${Build.MODEL}]: ${hosts.size * 2} lookups 100% matched OkHttp")
    }

    @Test
    fun s02_heavyMemoryProfilePssRss100kRules() {
        assumeTrue("Requires native build", NexaNative.isAvailable)
        val dir = File(workDir, "mem_profile").apply { deleteRecursively(); mkdirs() }
        NativeFilterEngine.resetActiveToEmpty()
        System.gc()
        Thread.sleep(100)

        val snapIdle = captureMemSnapshot()

        // Generate 50k corpus (Kotlin vs Rust comparison) and 100k corpus (heavy full-lists Rust profile)
        val list50k = File(dir, "rules_50k.txt").apply { writeText(generateRealisticCorpus(50_000)) }
        val list100k = File(dir, "rules_100k.txt").apply { writeText(generateRealisticCorpus(100_000)) }

        // 1. Kotlin FilterEngine on 50k rules (scoped in a helper call so the reference is GC-eligible afterwards)
        val snapKotlin50k = measureKotlin50kMemory(list50k)
        System.gc()
        Thread.sleep(150)

        // 2. Rust mmap engine on 50k rules
        val rkyv50k = File(dir, "engine_50k.rkyv")
        val c50 = NativeFilterEngine.compileFiles(
            lists = listOf(NativeFilterEngine.ListFileInput(list50k.absolutePath, true, "50k")),
            customRules = emptyList(),
            trustCustomRules = false,
            customSourceKey = null,
            snapshotFile = rkyv50k,
            snapshotKey = "mem-50k",
        ) as NativeFilterEngine.CompileOutcome.Success
        val proxy50 = c50.engine.activateAsSharedProxy()
        val np50 = proxy50.pageContext("https://news1.example/story")
        repeat(500) { i ->
            proxy50.matchRequest("https://sub.ad-host-${i * 10}.tracker.example/x.js", RequestType.SCRIPT, np50)
        }
        System.gc()
        Thread.sleep(100)
        val snapRust50k = captureMemSnapshot()

        // 3. Rust mmap engine on 100k rules (heavy full-list workload)
        val rkyv100k = File(dir, "engine_100k.rkyv")
        val tCompile100 = System.nanoTime()
        val c100 = NativeFilterEngine.compileFiles(
            lists = listOf(NativeFilterEngine.ListFileInput(list100k.absolutePath, true, "100k")),
            customRules = emptyList(),
            trustCustomRules = false,
            customSourceKey = null,
            snapshotFile = rkyv100k,
            snapshotKey = "mem-100k",
        ) as NativeFilterEngine.CompileOutcome.Success
        val compile100Ms = (System.nanoTime() - tCompile100) / 1_000_000.0
        val proxy100 = c100.engine.activateAsSharedProxy()

        val tMmap100 = System.nanoTime()
        val reopened100 = NativeFilterEngine.openSnapshot(rkyv100k, "mem-100k")!!
        val mmap100Ms = (System.nanoTime() - tMmap100) / 1_000_000.0
        val proxy100Mapped = reopened100.activateAsSharedProxy()

        // Heavy steady-state query pass (10,000 matchRequest + 100 cosmeticPayload)
        val np100 = proxy100Mapped.pageContext("https://news1.example/story")
        repeat(10_000) { i ->
            proxy100Mapped.matchRequest("https://sub.ad-host-${i * 3}.tracker.example/a.js", RequestType.SCRIPT, np100)
        }
        repeat(100) { i ->
            proxy100Mapped.cosmeticPayload("https://news${i % 40}.example/article", null)
        }
        System.gc()
        Thread.sleep(100)
        val snapRust100k = captureMemSnapshot()

        // 4. Reset to empty and verify clean release
        NativeFilterEngine.resetActiveToEmpty()
        System.gc()
        Thread.sleep(100)
        val snapAfterReset = captureMemSnapshot()
        val handles = NexaNative.debugHandleCounts()

        assertArrayEquals("No leaked native handles after memory profile", longArrayOf(0L, 0L, 0L), handles)
        assertTrue(
            "Open FD count must not leak (idle=${snapIdle.fdCount}, after=${snapAfterReset.fdCount})",
            snapAfterReset.fdCount <= snapIdle.fdCount + 4,
        )

        val report = String.format(
            "MEMORY_PROFILE [%s | API %d | %s]:\n" +
                "  idle:       PSS=%dKB (dalvik=%dKB native=%dKB other=%dKB) RSS=%dKB javaHeap=%dKB nativeAlloc=%dKB fds=%d\n" +
                "  kotlin_50k: PSS=%dKB (dalvik=%dKB native=%dKB other=%dKB) RSS=%dKB javaHeap=%dKB nativeAlloc=%dKB fds=%d\n" +
                "  rust_50k:   PSS=%dKB (dalvik=%dKB native=%dKB other=%dKB) RSS=%dKB javaHeap=%dKB nativeAlloc=%dKB fds=%d snap=%dKB\n" +
                "  rust_100k:  PSS=%dKB (dalvik=%dKB native=%dKB other=%dKB) RSS=%dKB javaHeap=%dKB nativeAlloc=%dKB fds=%d snap=%dKB compile=%.1fms mmap=%.2fms\n" +
                "  after_rst:  PSS=%dKB (dalvik=%dKB native=%dKB other=%dKB) RSS=%dKB javaHeap=%dKB nativeAlloc=%dKB fds=%d handles=%s",
            Build.MODEL, Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.firstOrNull() ?: "?",
            snapIdle.totalPssKb, snapIdle.dalvikPssKb, snapIdle.nativePssKb, snapIdle.otherPssKb, snapIdle.vmRssKb, snapIdle.javaHeapKb, snapIdle.nativeAllocKb, snapIdle.fdCount,
            snapKotlin50k.totalPssKb, snapKotlin50k.dalvikPssKb, snapKotlin50k.nativePssKb, snapKotlin50k.otherPssKb, snapKotlin50k.vmRssKb, snapKotlin50k.javaHeapKb, snapKotlin50k.nativeAllocKb, snapKotlin50k.fdCount,
            snapRust50k.totalPssKb, snapRust50k.dalvikPssKb, snapRust50k.nativePssKb, snapRust50k.otherPssKb, snapRust50k.vmRssKb, snapRust50k.javaHeapKb, snapRust50k.nativeAllocKb, snapRust50k.fdCount, rkyv50k.length() / 1024,
            snapRust100k.totalPssKb, snapRust100k.dalvikPssKb, snapRust100k.nativePssKb, snapRust100k.otherPssKb, snapRust100k.vmRssKb, snapRust100k.javaHeapKb, snapRust100k.nativeAllocKb, snapRust100k.fdCount, rkyv100k.length() / 1024, compile100Ms, mmap100Ms,
            snapAfterReset.totalPssKb, snapAfterReset.dalvikPssKb, snapAfterReset.nativePssKb, snapAfterReset.otherPssKb, snapAfterReset.vmRssKb, snapAfterReset.javaHeapKb, snapAfterReset.nativeAllocKb, snapAfterReset.fdCount, handles.contentToString(),
        )
        logStatus(report)
        dir.deleteRecursively()
    }

    @Test
    fun s03_longDurationAdBlockReloadConcurrentAndCancelStress() {
        assumeTrue("Requires native build", NexaNative.isAvailable)
        val dir = File(workDir, "adblock_stress").apply { deleteRecursively(); mkdirs() }
        val listFile = File(dir, "stress_list.txt").apply { writeText(generateRealisticCorpus(10_000)) }
        val snapFile = File(dir, "engine.rkyv")
        val corruptFile = File(dir, "corrupt.rkyv").apply { writeBytes(ByteArray(128) { it.toByte() }) }

        NativeFilterEngine.resetActiveToEmpty()
        val fdsBefore = countOpenFds()
        val nativeAllocBefore = Debug.getNativeHeapAllocatedSize() / 1024

        // Activate initial engine (also exercises 1,200 custom rules across JNI to verify no local-ref overflow)
        val largeCustomRules = List(1_200) { idx -> "||custom-init-$idx.tracker.example^" }
        val init = NativeFilterEngine.compileFiles(
            lists = listOf(NativeFilterEngine.ListFileInput(listFile.absolutePath, true, "stress")),
            customRules = largeCustomRules,
            trustCustomRules = false,
            customSourceKey = "custom",
            snapshotFile = snapFile,
            snapshotKey = "stress-0",
        ) as NativeFilterEngine.CompileOutcome.Success
        val sharedProxy = init.engine.activateAsSharedProxy()
        assertEquals(
            com.elewashy.nexa.feature.adblock.data.engine.MatchResult.Decision.BLOCK,
            sharedProxy.matchRequest("https://custom-init-1199.tracker.example/ad.js", RequestType.SCRIPT, sharedProxy.pageContext("https://news1.example/")).decision,
        )

        val running = AtomicBoolean(true)
        val ops = AtomicLong(0L)
        val failure = AtomicReference<Throwable?>(null)
        val readersStarted = CountDownLatch(8)
        val pool = Executors.newFixedThreadPool(8)
        val t0 = System.nanoTime()

        try {
            repeat(8) { tid ->
                pool.submit {
                    readersStarted.countDown()
                    try {
                        var i = 0
                        while (running.get()) {
                            val page = sharedProxy.pageContext("https://news${(i + tid) % 40}.example/p")
                            sharedProxy.matchRequest(
                                "https://sub.ad-host-${(i * 7 + tid) % 5000}.tracker.example/s.js",
                                RequestType.SCRIPT,
                                page,
                            )
                            sharedProxy.matchRequest(
                                "https://clean.news${tid}.example/app.js",
                                RequestType.SCRIPT,
                                page,
                            )
                            if (i % 20 == 0) {
                                sharedProxy.matchDocument("https://ad-host-${i % 100}.tracker.example/")
                                sharedProxy.removeParams("https://news1.example/a?utm_source=x&id=$i")
                                sharedProxy.cosmeticPayload("https://news${i % 40}.example/", null)
                                sharedProxy.genericCssTokens("https://news1.example/", null, ".low-generic-ad-0 .cls-$i")
                            }
                            ops.incrementAndGet()
                            i++
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            }
            assertTrue(readersStarted.await(5, TimeUnit.SECONDS))

            // 40 live reload cycles mixing atomic mmap swaps, mid-compile cancellations, corruption rejections, and empty resets
            var swaps = 0
            var cancellations = 0
            for (cycle in 1..40) {
                when {
                    cycle % 5 == 0 -> {
                        // Cooperative cancel mid-compile
                        val token = NexaNative.createCancelToken()
                        try {
                            NexaNative.cancelToken(token)
                            val cancelled = NativeFilterEngine.compileFiles(
                                lists = listOf(NativeFilterEngine.ListFileInput(listFile.absolutePath, true, "stress")),
                                customRules = listOf("||custom-$cycle.example^"),
                                trustCustomRules = false,
                                customSourceKey = "custom",
                                snapshotFile = snapFile,
                                snapshotKey = "cancel-$cycle",
                                cancelToken = token,
                            )
                            assertEquals(NativeFilterEngine.CompileOutcome.Cancelled, cancelled)
                            cancellations++
                        } finally {
                            NexaNative.releaseCancelToken(token)
                        }
                    }
                    cycle % 7 == 0 -> {
                        // Corrupt snapshot rejection while readers run
                        assertNull(NativeFilterEngine.openSnapshot(corruptFile, "stress-0"))
                        NativeFilterEngine.resetActiveToEmpty()
                    }
                    else -> {
                        val key = "stress-$cycle"
                        val outcome = NativeFilterEngine.compileFiles(
                            lists = listOf(NativeFilterEngine.ListFileInput(listFile.absolutePath, true, "stress")),
                            customRules = listOf("||custom-$cycle.example^"),
                            trustCustomRules = false,
                            customSourceKey = "custom",
                            snapshotFile = snapFile,
                            snapshotKey = key,
                        )
                        assertTrue("Cycle $cycle compile must succeed", outcome is NativeFilterEngine.CompileOutcome.Success)
                        (outcome as NativeFilterEngine.CompileOutcome.Success).engine.activateAsSharedProxy()
                        swaps++
                    }
                }
            }
            NativeFilterEngine.resetActiveToEmpty()
            val elapsedSec = (System.nanoTime() - t0) / 1_000_000_000.0
            running.set(false)
            pool.shutdown()
            assertTrue("Readers must terminate promptly", pool.awaitTermination(10, TimeUnit.SECONDS))

            assertNull("Stress readers must never throw", failure.get())
            val handlesAfter = NexaNative.debugHandleCounts()
            val fdsAfter = countOpenFds()
            val nativeAllocAfter = Debug.getNativeHeapAllocatedSize() / 1024
            assertArrayEquals("Zero leaked handles after 40 reload cycles", longArrayOf(0L, 0L, 0L), handlesAfter)
            assertTrue(
                "Zero FD leaks expected (before=$fdsBefore, after=$fdsAfter)",
                fdsAfter <= fdsBefore + 4,
            )
            logStatus(
                String.format(
                    "ADBLOCK_STRESS_PASS [%s]: 8 readers x %.2fs | ops=%d | swaps=%d | cancels=%d | handles=%s | fds=%d->%d | nativeHeap=%dKB->%dKB",
                    Build.MODEL, elapsedSec, ops.get(), swaps, cancellations,
                    handlesAfter.contentToString(), fdsBefore, fdsAfter, nativeAllocBefore, nativeAllocAfter,
                ),
            )
        } finally {
            running.set(false)
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun s04_longDurationDownloadPauseResumeCancelRestartAndLeakStress() {
        runBlocking {
            val dir = File(workDir, "dl_stress").apply { deleteRecursively(); mkdirs() }
            val fdsBeforeMap = snapshotFds()
            val fdsBefore = fdsBeforeMap.size
            val payloadSize = 8 * 1024 * 1024 // 8 MiB per download
            val payload = ByteArray(payloadSize) { i -> ((i * 29) xor (i ushr 6) xor (i ushr 14)).toByte() }
            val expectedSha = sha256(payload)

            LocalRangeServer(payload, etag = "\"etag-stress\"", throttleChunkDelayMs = 1L).use { server ->
                val client = OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .build()
                try {

                // 1. 4 repeated pause -> simulated process restart -> resume cycles
                for (round in 1..4) {
                    val target = File(dir, "restart_$round.bin")
                    val item = DownloadItem(
                        id = 200L + round,
                        url = server.url("/restart_$round.bin"),
                        fileName = target.name,
                        filePath = target.absolutePath,
                    )
                    val paused = AtomicBoolean(false)
                    lateinit var t1: DownloadTask
                    t1 = DownloadTask(
                        item = item,
                        client = client,
                        onProgress = { task ->
                            if (task.item.downloadedBytes >= 1536 * 1024 && paused.compareAndSet(false, true)) {
                                task.pause()
                            }
                        },
                    )
                    t1.start(this).join()
                    val persisted = t1.snapshotProgress()
                    t1.cleanup()
                    if (item.status != DownloadStatus.COMPLETED) {
                        val restarted = DownloadItem(
                            id = 200L + round,
                            url = server.url("/restart_$round.bin"),
                            fileName = target.name,
                            filePath = target.absolutePath,
                            totalBytes = persisted.totalBytes,
                            downloadedBytes = persisted.downloadedBytes,
                            status = DownloadStatus.PAUSED,
                            metadata = item.metadata,
                        )
                        val t2 = DownloadTask(item = restarted, client = client, restoredSegments = persisted.segments)
                        t2.resume(this).join()
                        assertEquals("Round $round resumed download must complete", DownloadStatus.COMPLETED, restarted.status)
                    }
                    assertEquals(payloadSize.toLong(), target.length())
                    assertEquals(expectedSha, sha256(target))
                    target.delete()
                }

                // 2. 2 concurrent simultaneous multi-segment downloads (16 MiB total)
                val concurrentFiles = listOf(File(dir, "conc_1.bin"), File(dir, "conc_2.bin"))
                val concurrentItems = concurrentFiles.mapIndexed { idx, f ->
                    DownloadItem(
                        id = 300L + idx,
                        url = server.url("/conc_$idx.bin"),
                        fileName = f.name,
                        filePath = f.absolutePath,
                    )
                }
                concurrentItems.map { item ->
                    async {
                        val task = DownloadTask(item = item, client = client)
                        task.start(this).join()
                    }
                }.awaitAll()
                for (i in concurrentItems.indices) {
                    assertEquals(DownloadStatus.COMPLETED, concurrentItems[i].status)
                    assertEquals(expectedSha, sha256(concurrentFiles[i]))
                    concurrentFiles[i].delete()
                }

                // 3. 2 abrupt cancellations
                for (c in 1..2) {
                    val f = File(dir, "cancel_$c.bin")
                    val item = DownloadItem(
                        id = 400L + c,
                        url = server.url("/cancel_$c.bin"),
                        fileName = f.name,
                        filePath = f.absolutePath,
                    )
                    val task = DownloadTask(item = item, client = client)
                    task.start(this)
                    delay(25)
                    task.cancel(this).join()
                    assertEquals(DownloadStatus.CANCELLED, item.status)
                    assertFalse(File(f.path + DownloadTask.PART_SUFFIX).exists())
                }

                // 4. Legacy SHA-256 + b3 corruption check
                val slice = payload.copyOfRange(0, 256 * 1024)
                val legFile = File(dir, "leg.bin")
                File(legFile.path + DownloadTask.PART_SUFFIX).writeBytes(slice)
                val legItem = DownloadItem(
                    id = 500L,
                    url = server.url("/leg.bin"),
                    fileName = legFile.name,
                    filePath = legFile.absolutePath,
                    totalBytes = slice.size.toLong(),
                    downloadedBytes = slice.size.toLong(),
                    status = DownloadStatus.PAUSED,
                    metadata = DownloadMetadata(etag = "\"etag-stress\""),
                )
                DownloadTask(
                    item = legItem,
                    client = client,
                    restoredSegments = listOf(
                        PersistedSegment(0L, slice.size.toLong() - 1L, slice.size.toLong(), true, sha256(slice)),
                    ),
                ).resume(this).join()
                assertEquals(DownloadStatus.COMPLETED, legItem.status)
                legFile.delete()

                if (NexaNative.isAvailable) {
                    val badFile = File(dir, "bad.bin")
                    val part = File(badFile.path + DownloadTask.PART_SUFFIX).apply { writeBytes(slice) }
                    val seg = DownloadSegment(0, 0L, slice.size.toLong() - 1L)
                    val direct = ByteBuffer.allocateDirect(slice.size).apply { put(slice); flip() }
                    seg.updateDigestAndAdvance(direct, slice.size)
                    val validB3 = seg.checksum()!!
                    seg.close()
                    part.writeBytes(slice.copyOf().also { it[512] = (it[512].toInt() xor 0xFF).toByte() })
                    val badItem = DownloadItem(
                        id = 501L,
                        url = server.url("/bad.bin"),
                        fileName = badFile.name,
                        filePath = badFile.absolutePath,
                        totalBytes = slice.size.toLong(),
                        downloadedBytes = slice.size.toLong(),
                        status = DownloadStatus.PAUSED,
                        metadata = DownloadMetadata(etag = "\"etag-stress\""),
                    )
                    val badTask = DownloadTask(
                        item = badItem,
                        client = client,
                        restoredSegments = listOf(
                            PersistedSegment(0L, slice.size.toLong() - 1L, slice.size.toLong(), true, validB3),
                        ),
                    )
                    badTask.resume(this).join()
                    badTask.cleanup()
                    assertEquals(DownloadStatus.FAILED, badItem.status)
                    assertEquals(DownloadTask.ERROR_UNSAFE_RESUME, badItem.errorMessage)
                    part.delete()
                }
                } finally {
                    client.connectionPool.evictAll()
                    client.dispatcher.executorService.shutdown()
                    client.dispatcher.executorService.awaitTermination(2, TimeUnit.SECONDS)
                }
            }

            if (NexaNative.isAvailable) {
                val handles = NexaNative.debugHandleCounts()
                assertArrayEquals("Zero leaked native handles after download stress", longArrayOf(0L, 0L, 0L), handles)
            }
            val fdsAfterMap = snapshotFds()
            val fdsAfter = fdsAfterMap.size
            val addedFds = fdsAfterMap.filterKeys { it !in fdsBeforeMap }
            assertTrue("No FD leak in download stress (before=$fdsBefore, after=$fdsAfter, added=$addedFds)", fdsAfter <= fdsBefore + 8)
            logStatus(
                "DOWNLOAD_STRESS_PASS [${Build.MODEL}]: 4 pause/restart + 2 concurrent + 2 cancel + legacy SHA + corruption | " +
                    "handles=${if (NexaNative.isAvailable) NexaNative.debugHandleCounts().contentToString() else "kotlin"} | fds=$fdsBefore->$fdsAfter added=$addedFds",
            )
            dir.deleteRecursively()
        }
    }

    private data class MemSnapshot(
        val totalPssKb: Int,
        val dalvikPssKb: Int,
        val nativePssKb: Int,
        val otherPssKb: Int,
        val vmRssKb: Long,
        val javaHeapKb: Long,
        val nativeAllocKb: Long,
        val fdCount: Int,
    )

    private fun measureKotlin50kMemory(listFile: File): MemSnapshot {
        val resolver = CachingRegistrableDomainResolver(PublicSuffixDomainResolver)
        val engine = FilterEngine.Builder(resolver).apply {
            listFile.bufferedReader().use { addList(it, trusted = true, sourceKey = "50k") }
        }.build()
        val page = engine.pageContext("https://news1.example/story")
        repeat(500) { i ->
            engine.matchRequest("https://sub.ad-host-${i * 10}.tracker.example/x.js", RequestType.SCRIPT, page)
        }
        System.gc()
        Thread.sleep(100)
        val snap = captureMemSnapshot()
        // Keep `engine` strongly reachable until after memory snapshot is captured.
        assertTrue(engine.stats.networkFilters > 0)
        return snap
    }

    private fun captureMemSnapshot(): MemSnapshot {
        val mi = Debug.MemoryInfo()
        Debug.getMemoryInfo(mi)
        val rt = Runtime.getRuntime()
        val javaHeapKb = (rt.totalMemory() - rt.freeMemory()) / 1024
        val nativeAllocKb = Debug.getNativeHeapAllocatedSize() / 1024
        val vmRssKb = readVmRssKb()
        return MemSnapshot(
            totalPssKb = mi.totalPss,
            dalvikPssKb = mi.dalvikPss,
            nativePssKb = mi.nativePss,
            otherPssKb = mi.otherPss,
            vmRssKb = vmRssKb,
            javaHeapKb = javaHeapKb,
            nativeAllocKb = nativeAllocKb,
            fdCount = countOpenFds(),
        )
    }

    private fun readVmRssKb(): Long = try {
        File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }
                ?.substringAfter(':')
                ?.trim()
                ?.substringBefore(' ')
                ?.toLongOrNull() ?: -1L
        }
    } catch (_: Exception) {
        -1L
    }

    private fun countOpenFds(): Int = File("/proc/self/fd").listFiles()?.size ?: -1

    private fun snapshotFds(): Map<String, String> {
        val dir = File("/proc/self/fd")
        val files = dir.listFiles() ?: return emptyMap()
        val out = LinkedHashMap<String, String>(files.size)
        for (f in files) {
            val target = try {
                android.system.Os.readlink(f.absolutePath)
            } catch (_: Exception) {
                "?"
            }
            out[f.name] = target
        }
        return out
    }

    private fun generateRealisticCorpus(totalRules: Int): String = buildString(totalRules * 44) {
        val hostCount = (totalRules * 50) / 100
        val netCount = (totalRules * 20) / 100
        val redirCount = (totalRules * 4) / 100
        val excCount = (totalRules * 10) / 100
        val cosCount = (totalRules * 10) / 100
        val lowGenCount = (totalRules * 5) / 100
        val scrCount = totalRules - hostCount - netCount - redirCount - excCount - cosCount - lowGenCount
        append("! Synthetic ").append(totalRules).append("-rule corpus\n")
        for (i in 0 until hostCount) append("||ad-host-").append(i).append(".tracker.example^\n")
        for (i in 0 until netCount) append("||cdn-").append(i).append(".ads.example/banner/*.js\$script,third-party,domain=news").append(i % 50).append(".example|~safe.example\n")
        for (i in 0 until redirCount) append("||redir-").append(i).append(".ads.example^\$script,redirect=noop.js\n")
        for (i in 0 until excCount) append("@@||allow-").append(i).append(".cdn.example^\$script\n")
        for (i in 0 until cosCount) append("news").append(i % 40).append(".example##.promo-slot-").append(i).append('\n')
        for (i in 0 until lowGenCount) append("##.low-generic-ad-").append(i).append('\n')
        for (i in 0 until scrCount) append("news").append(i % 20).append(".example##+js(set-constant, adFlag").append(i).append(", false)\n")
        append("\$removeparam=utm_source\n||news1.example^\$csp=script-src 'self'\n")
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
}
