package com.elewashy.nexa.feature.adblock.data.engine

import com.elewashy.nexa.nativebridge.NexaNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Hermetic side-by-side benchmark comparing pure-Kotlin [FilterEngine] + [FilterEngineSnapshot]
 * against Rust [NativeFilterEngine] + zero-copy `mmap` `rkyv` snapshots on an identical 20,000-rule corpus.
 */
class AdBlockKotlinVsNativeBenchmarkTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildCorpus(): String = buildString(1024 * 1024) {
        append("! Hermetic 20k-rule benchmark corpus\n")
        for (i in 0 until 10_000) {
            append("||ad-host-").append(i).append(".tracker.example^\n")
        }
        for (i in 0 until 4_000) {
            append("||cdn-").append(i).append(".ads.example/banner/*.js\$script,third-party,domain=news")
                .append(i % 50).append(".example|~safe.example\n")
        }
        for (i in 0 until 800) {
            append("||redir-").append(i).append(".ads.example^\$script,redirect=noop.js\n")
        }
        for (i in 0 until 2_000) {
            append("@@||allow-").append(i).append(".cdn.example^\$script\n")
        }
        for (i in 0 until 1_800) {
            append("news").append(i % 40).append(".example##.promo-slot-").append(i).append('\n')
        }
        for (i in 0 until 1_000) {
            append("##.low-generic-ad-").append(i).append('\n')
        }
        for (i in 0 until 200) {
            append("##div[data-high-ad=\"").append(i).append("\"]\n")
        }
        for (i in 0 until 200) {
            append("news").append(i % 20).append(".example##+js(set-constant, adFlag").append(i).append(", false)\n")
        }
        append("\$removeparam=utm_source\n")
        append("||news1.example^\$csp=script-src 'self'\n")
    }

    @Test
    fun `measure Kotlin vs Rust compile, snapshot restore, matchRequest, cosmeticPayload, and genericCss`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val corpusText = buildCorpus()
        val listFile = File(tempFolder.root, "corpus.txt").apply { writeText(corpusText) }
        val key = "bench-v1"

        // ── 1. Compile ──────────────────────────────────────────────────
        val tCompileK0 = System.nanoTime()
        val kotlinEngine = FilterEngine.Builder(HeuristicRegistrableDomainResolver).apply {
            listFile.bufferedReader().use { addList(it, trusted = true, sourceKey = "corpus") }
        }.build()
        val kotlinCompileMs = (System.nanoTime() - tCompileK0) / 1_000_000.0

        val nativeSnapFile = File(tempFolder.root, "engine.rkyv")
        val tCompileN0 = System.nanoTime()
        val compileOutcome = NativeFilterEngine.compileFiles(
            lists = listOf(NativeFilterEngine.ListFileInput(listFile.absolutePath, trusted = true, sourceKey = "corpus")),
            customRules = emptyList(),
            trustCustomRules = false,
            customSourceKey = null,
            snapshotFile = nativeSnapFile,
            snapshotKey = key,
        )
        val nativeCompileMs = (System.nanoTime() - tCompileN0) / 1_000_000.0
        assertTrue(compileOutcome is NativeFilterEngine.CompileOutcome.Success)
        val nativeEngineCompiled = (compileOutcome as NativeFilterEngine.CompileOutcome.Success).engine
        assertEquals(kotlinEngine.stats, nativeEngineCompiled.stats)
        nativeEngineCompiled.close()

        // ── 2. Snapshot write + cold restore / mmap ─────────────────────
        val kotlinSnapFile = File(tempFolder.root, "engine.snapshot")
        kotlinSnapFile.outputStream().use { FilterEngineSnapshot.write(kotlinEngine, key, it) }

        val tRestoreK0 = System.nanoTime()
        val kotlinRestored = kotlinSnapFile.inputStream().use {
            FilterEngineSnapshot.read(it, key, HeuristicRegistrableDomainResolver)
        }
        val kotlinRestoreMs = (System.nanoTime() - tRestoreK0) / 1_000_000.0
        assertNotNull(kotlinRestored)

        val tRestoreN0 = System.nanoTime()
        val nativeRestored = NativeFilterEngine.openSnapshot(nativeSnapFile, key)
        val nativeRestoreMs = (System.nanoTime() - tRestoreN0) / 1_000_000.0
        assertNotNull(nativeRestored)

        val nativeEng = nativeRestored!!.activateAsSharedProxy()
        try {
            val kotlinEng = kotlinRestored!!
            // ── 3. matchRequest throughput (20,000 mixed requests) ──────
            val urls = Array(200) { i ->
                when (i % 4) {
                    0 -> "https://static.news1.example/assets/chunk-$i.js"
                    1 -> "https://sub.ad-host-${i * 40}.tracker.example/p.js"
                    2 -> "https://redir-${i * 3}.ads.example/sdk.js"
                    else -> "https://cdn-${i * 15}.ads.example/banner/slot-$i.js"
                }
            }
            val pageK = kotlinEng.pageContext("https://news1.example/article/42")
            val pageN = nativeEng.pageContext("https://news1.example/article/42")

            // Sanity parity across all 200 URLs
            for (u in urls) {
                val rk = kotlinEng.matchRequest(u, RequestType.SCRIPT, pageK)
                val rn = nativeEng.matchRequest(u, RequestType.SCRIPT, pageN)
                assertEquals("Decision mismatch for $u", rk.decision, rn.decision)
                assertEquals("Redirect mismatch for $u", rk.redirect, rn.redirect)
            }

            // Warmup
            repeat(20) { for (u in urls) { kotlinEng.matchRequest(u, RequestType.SCRIPT, pageK); nativeEng.matchRequest(u, RequestType.SCRIPT, pageN) } }

            val iterations = 100 // 20,000 requests
            val tMatchK0 = System.nanoTime()
            var kBlocks = 0
            repeat(iterations) {
                for (u in urls) {
                    if (kotlinEng.matchRequest(u, RequestType.SCRIPT, pageK).shouldBlock) kBlocks++
                }
            }
            val kotlinMatchNs = (System.nanoTime() - tMatchK0).toDouble() / (iterations * urls.size)

            val tMatchN0 = System.nanoTime()
            var nBlocks = 0
            repeat(iterations) {
                for (u in urls) {
                    if (nativeEng.matchRequest(u, RequestType.SCRIPT, pageN).shouldBlock) nBlocks++
                }
            }
            val nativeMatchNs = (System.nanoTime() - tMatchN0).toDouble() / (iterations * urls.size)
            assertEquals(kBlocks, nBlocks)

            // ── 4. cosmeticPayload & genericCssTokens ───────────────────
            val rawTokens = (0 until 256).joinToString(" ") { i ->
                if (i % 32 == 0) ".low-generic-ad-$i" else ".normal-cls-$i"
            }
            assertEquals(
                kotlinEng.cosmeticPayload("https://news1.example/article/42", null),
                nativeEng.cosmeticPayload("https://news1.example/article/42", null),
            )
            assertEquals(
                kotlinEng.genericCssTokens("https://news1.example/article/42", null, rawTokens),
                nativeEng.genericCssTokens("https://news1.example/article/42", null, rawTokens),
            )

            val cosmeticRuns = 200
            val tCosK0 = System.nanoTime()
            repeat(cosmeticRuns) { kotlinEng.cosmeticPayload("https://news1.example/article/42", null) }
            val kotlinCosUs = (System.nanoTime() - tCosK0) / 1000.0 / cosmeticRuns

            val tCosN0 = System.nanoTime()
            repeat(cosmeticRuns) { nativeEng.cosmeticPayload("https://news1.example/article/42", null) }
            val nativeCosUs = (System.nanoTime() - tCosN0) / 1000.0 / cosmeticRuns

            val tGenK0 = System.nanoTime()
            repeat(cosmeticRuns) { kotlinEng.genericCssTokens("https://news1.example/article/42", null, rawTokens) }
            val kotlinGenUs = (System.nanoTime() - tGenK0) / 1000.0 / cosmeticRuns

            val tGenN0 = System.nanoTime()
            repeat(cosmeticRuns) { nativeEng.genericCssTokens("https://news1.example/article/42", null, rawTokens) }
            val nativeGenUs = (System.nanoTime() - tGenN0) / 1000.0 / cosmeticRuns

            println(
                String.format(
                    "BENCHMARK_ADBLOCK_20K:\n" +
                        "  compile:  kotlin=%.1fms | rust+rkyv=%.1fms (%.2fx)\n" +
                        "  snapshot: kotlin=%dKB | rkyv=%dKB\n" +
                        "  restore:  kotlin=%.2fms | rust_mmap=%.2fms (%.2fx)\n" +
                        "  matchReq: kotlin=%.0fns/req | rust_jni=%.0fns/req (%.2fx)\n" +
                        "  cosmetic: kotlin=%.1fus/call | rust_jni=%.1fus/call (%.2fx)\n" +
                        "  genCss:   kotlin=%.1fus/call | rust_jni=%.1fus/call (%.2fx)",
                    kotlinCompileMs, nativeCompileMs, kotlinCompileMs / nativeCompileMs.coerceAtLeast(0.01),
                    kotlinSnapFile.length() / 1024, nativeSnapFile.length() / 1024,
                    kotlinRestoreMs, nativeRestoreMs, kotlinRestoreMs / nativeRestoreMs.coerceAtLeast(0.01),
                    kotlinMatchNs, nativeMatchNs, kotlinMatchNs / nativeMatchNs.coerceAtLeast(1.0),
                    kotlinCosUs, nativeCosUs, kotlinCosUs / nativeCosUs.coerceAtLeast(0.01),
                    kotlinGenUs, nativeGenUs, kotlinGenUs / nativeGenUs.coerceAtLeast(0.01),
                ),
            )
        } finally {
            NativeFilterEngine.resetActiveToEmpty()
        }
    }
}
