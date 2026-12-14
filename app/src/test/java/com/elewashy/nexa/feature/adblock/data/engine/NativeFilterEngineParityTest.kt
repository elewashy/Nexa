package com.elewashy.nexa.feature.adblock.data.engine

import com.elewashy.nexa.feature.adblock.data.engine.FilterRuleSyntax.Intent
import com.elewashy.nexa.nativebridge.NexaNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Differential parity, zero-copy `mmap` snapshot, concurrency, and cancellation tests
 * verifying [NativeFilterEngine] against the pure-Kotlin [FilterEngine] oracle.
 */
class NativeFilterEngineParityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun compileBoth(
        vararg lists: Triple<String, Boolean, String>,
    ): Pair<FilterEngine, NativeFilterEngine> {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val kotlinBuilder = FilterEngine.Builder(HeuristicRegistrableDomainResolver)
        for ((text, trusted, key) in lists) {
            kotlinBuilder.addList(text.reader().buffered(), trusted, sourceKey = key)
        }
        val kotlin = kotlinBuilder.build()
        val native = NativeFilterEngine.compileStrings(lists.toList())
        return kotlin to native
    }

    @Test
    fun `native bridge loads with expected ABI version`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        assertEquals(NexaNative.EXPECTED_ABI_VERSION, NexaNative.abiVersion())
    }

    @Test
    fun `network matching, precedence, options, popups, and badfilter match Kotlin oracle`() {
        val rules = """
            ! Base list
            ||ads.example^
            ||tracker.example/pixel.gif${'$'}image,third-party
            ||strict-blocked.example^
            @@||strict-allowed.example^
            ||strict-allowed.example^
            ||important-ad.example^${'$'}important
            @@||important-ad.example/ok.js
            @@||important-ad.example/really-ok.js${'$'}important
            ||disabled-by-badfilter.example^
            ||disabled-by-badfilter.example^${'$'}badfilter
            ||only-post.example/api${'$'}method=post
            ||case.example/AdBanner.js${'$'}match-case
            ||domain-scoped.example/x.js${'$'}domain=news.example|~sub.news.example
            ||denyallow.example^${'$'}domain=hub.example,denyallow=good.denyallow.example
            ||pop-target.example^${'$'}popup
            @@||allow-pop.example^${'$'}popup
            @@||allowlisted-page.example^${'$'}document
            ||generic-script.example/a.js${'$'}script
            @@||no-generic.example^${'$'}genericblock
            /\/ad-regex-[0-9]+\.js/${'$'}script
        """.trimIndent()

        val (kotlin, native) = compileBoth(Triple(rules, true, "base"))
        native.use {
            assertEquals(kotlin.stats, native.stats)
            assertEquals(kotlin.sourceRuleCounts, native.sourceRuleCounts)

            val newsK = kotlin.pageContext("https://news.example/article")
            val newsN = native.pageContext("https://news.example/article")
            assertEquals(newsK.host, newsN.host)
            assertEquals(newsK.pageOptions, newsN.pageOptions)

            val subNewsK = kotlin.pageContext("https://sub.news.example/")
            val subNewsN = native.pageContext("https://sub.news.example/")

            val allowPageK = kotlin.pageContext("https://allowlisted-page.example/")
            val allowPageN = native.pageContext("https://allowlisted-page.example/")
            assertTrue(allowPageN.isAllowlisted)
            assertEquals(allowPageK.pageOptions, allowPageN.pageOptions)

            val noGenK = kotlin.pageContext("https://no-generic.example/")
            val noGenN = native.pageContext("https://no-generic.example/")
            assertEquals(noGenK.pageOptions, noGenN.pageOptions)

            val hubK = kotlin.pageContext("https://hub.example/")
            val hubN = native.pageContext("https://hub.example/")

            data class ReqCase(
                val url: String,
                val type: Int,
                val pageK: PageContext?,
                val pageN: PageContext?,
                val method: String = "GET",
                val altTypes: Int = 0,
            )

            val cases = listOf(
                ReqCase("https://sub.ads.example/banner.js", RequestType.SCRIPT, newsK, newsN),
                ReqCase("https://ads.example/banner.js", RequestType.SCRIPT, allowPageK, allowPageN),
                ReqCase("https://tracker.example/pixel.gif", RequestType.IMAGE, newsK, newsN),
                ReqCase("https://tracker.example/pixel.gif", RequestType.IMAGE, kotlin.pageContext("https://tracker.example/"), native.pageContext("https://tracker.example/")),
                ReqCase("https://important-ad.example/ok.js", RequestType.SCRIPT, newsK, newsN),
                ReqCase("https://important-ad.example/really-ok.js", RequestType.SCRIPT, newsK, newsN),
                ReqCase("https://disabled-by-badfilter.example/a.js", RequestType.SCRIPT, newsK, newsN),
                ReqCase("https://only-post.example/api", RequestType.XHR, newsK, newsN, method = "GET"),
                ReqCase("https://only-post.example/api", RequestType.XHR, newsK, newsN, method = "POST"),
                ReqCase("https://case.example/AdBanner.js", RequestType.SCRIPT, newsK, newsN),
                ReqCase("https://case.example/adbanner.js", RequestType.SCRIPT, newsK, newsN),
                ReqCase("https://domain-scoped.example/x.js", RequestType.SCRIPT, newsK, newsN),
                ReqCase("https://domain-scoped.example/x.js", RequestType.SCRIPT, subNewsK, subNewsN),
                ReqCase("https://bad.denyallow.example/a.js", RequestType.SCRIPT, hubK, hubN),
                ReqCase("https://good.denyallow.example/a.js", RequestType.SCRIPT, hubK, hubN),
                ReqCase("https://generic-script.example/a.js", RequestType.SCRIPT, noGenK, noGenN),
                ReqCase("https://generic-script.example/a.js", RequestType.SCRIPT, newsK, newsN),
                ReqCase("https://cdn.example/ad-regex-42.js", RequestType.SCRIPT, newsK, newsN),
                ReqCase("https://cdn.example/ad-regex-zz.js", RequestType.SCRIPT, newsK, newsN),
                ReqCase("https://clean.example/app.js", RequestType.SCRIPT, newsK, newsN),
            )

            for (c in cases) {
                val rk = kotlin.matchRequest(c.url, c.type, c.pageK, c.method, c.altTypes)
                val rn = native.matchRequest(c.url, c.type, c.pageN, c.method, c.altTypes)
                assertEquals("Decision mismatch for ${c.url} (${c.method})", rk.decision, rn.decision)
                assertEquals("Redirect mismatch for ${c.url}", rk.redirect, rn.redirect)
                assertEquals("FilterText mismatch for ${c.url}", rk.filterText, rn.filterText)
            }

            // Document strict blocking & exceptions
            for (docUrl in listOf(
                "https://strict-blocked.example/page",
                "https://strict-allowed.example/page",
                "https://allowlisted-page.example/page",
                "https://clean.example/",
            )) {
                val dk = kotlin.matchDocument(docUrl)
                val dn = native.matchDocument(docUrl)
                assertEquals("Document decision mismatch for $docUrl", dk.decision, dn.decision)
                assertEquals("Document filterText mismatch for $docUrl", dk.filterText, dn.filterText)
            }

            // Popup matching & allowlisting
            for (gesture in listOf(false, true)) {
                val pk = kotlin.matchPopup("https://pop-target.example/landing", newsK, gesture)
                val pn = native.matchPopup("https://pop-target.example/landing", newsN, gesture)
                assertEquals(pk.decision, pn.decision)
                assertEquals(pk.filterText, pn.filterText)
            }
            assertEquals(
                kotlin.isPopupAllowlisted("https://allow-pop.example/x", newsK),
                native.isPopupAllowlisted("https://allow-pop.example/x", newsN),
            )
            assertTrue(native.isPopupAllowlisted("https://allow-pop.example/x", newsN))
            assertFalse(native.isPopupAllowlisted("https://pop-target.example/x", newsN))

            // Same-site checks including multi-part public suffix (co.uk), bare public suffixes, wildcards, and exceptions
            assertTrue(native.isSameSite("https://a.example.com/", "https://b.example.com/"))
            assertFalse(native.isSameSite("https://a.example.co.uk/", "https://b.other.co.uk/"))
            assertTrue(native.isSameSite("https://a.example.co.uk/", "https://b.example.co.uk/"))
            assertFalse(native.isSameSite("https://co.uk/", "https://example.co.uk/"))
            assertTrue(native.isSameSite("https://sub.www.ck/", "https://www.ck/"))
            assertFalse(native.isSameSite("https://a.b.ck/", "https://c.d.ck/"))
        }
    }

    @Test
    fun `pure hostname filter text is accurate even when document exception also exists`() {
        val rules = """
            ||both-doc-and-sub.example^
            @@||both-doc-and-sub.example^${'$'}document
        """.trimIndent()
        val (kotlin, native) = compileBoth(Triple(rules, true, "edge"))
        native.use {
            val pageK = kotlin.pageContext("https://news.example/")
            val pageN = native.pageContext("https://news.example/")
            val rk = kotlin.matchRequest("https://both-doc-and-sub.example/ad.js", RequestType.SCRIPT, pageK)
            val rn = native.matchRequest("https://both-doc-and-sub.example/ad.js", RequestType.SCRIPT, pageN)
            assertEquals(MatchResult.Decision.BLOCK, rn.decision)
            assertEquals("||both-doc-and-sub.example^", rk.filterText)
            assertEquals(rk.filterText, rn.filterText)
        }
    }

    @Test
    fun `all 47 canonical redirect resource ids match exact Kotlin RedirectResources order`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val rules = RedirectResources.CANONICAL_NAMES.mapIndexed { idx, name ->
            "||r$idx.ads.example^\$redirect=$name"
        }.joinToString("\n")

        val (kotlin, native) = compileBoth(Triple(rules, true, "redirects"))
        native.use {
            val pageK = kotlin.pageContext("https://news.example/")
            val pageN = native.pageContext("https://news.example/")
            RedirectResources.CANONICAL_NAMES.forEachIndexed { idx, expectedName ->
                val url = "https://r$idx.ads.example/res"
                val rk = kotlin.matchRequest(url, RequestType.SCRIPT, pageK)
                val rn = native.matchRequest(url, RequestType.SCRIPT, pageN)
                assertEquals("Expected REDIRECT for $expectedName", MatchResult.Decision.REDIRECT, rn.decision)
                assertEquals("Redirect canonical name mismatch at index $idx", expectedName, rn.redirect)
                assertEquals("Kotlin vs Native redirect mismatch at index $idx", rk.redirect, rn.redirect)
            }
        }
    }

    @Test
    fun `redirect priority, redirect-rule none, removeparam, csp, cosmetics, site-ancestor, regex hosts, and scriptlets match Kotlin`() {
        val rules = """
            ||redir.example^${'$'}script
            ||redir.example^${'$'}script,redirect-rule=noopjs:5
            ||redir.example^${'$'}script,redirect-rule=noop.txt:10,domain=hi.example
            ||redir.example^${'$'}script,redirect-rule=none:20,domain=plain.example
            ${'$'}removeparam=utm_source
            ${'$'}removeparam=/^fbclid=/
            ||keep.example^${'$'}removeparam=~id
            @@||partner.example^${'$'}removeparam=utm_source
            ||site.example^${'$'}csp=script-src 'self'
            ||site.example^${'$'}csp=worker-src 'none'
            @@||site.example/app${'$'}csp=worker-src 'none'
            site.example##.ad-banner
            site.example##.blocked-item
            #@#.blocked-item
            ##.low-generic-ad
            ##div[data-ad="high"]
            embedder.example>>##.embed-overlay
            embedder.example>>##+js(nowoif)
            /^www\.sports[a-z0-9-]+\.xyz$/##.regex-banner
            site.example##+js(set-constant, ads, false)
            site.example##+js(trusted-set-cookie, a, b)
            site.example##.card:has(.sponsored)
        """.trimIndent()

        val (kotlin, native) = compileBoth(Triple(rules, true, "ext"))
        native.use {
            // Redirect priority & none cancellation
            for (site in listOf("https://news.example/", "https://hi.example/", "https://plain.example/")) {
                val rk = kotlin.matchRequest("https://redir.example/a.js", RequestType.SCRIPT, kotlin.pageContext(site))
                val rn = native.matchRequest("https://redir.example/a.js", RequestType.SCRIPT, native.pageContext(site))
                assertEquals("Redirect decision on $site", rk.decision, rn.decision)
                assertEquals("Redirect resource on $site", rk.redirect, rn.redirect)
            }

            // $removeparam
            for (u in listOf(
                "https://news.example/a?utm_source=x&id=1&fbclid=abc#top",
                "https://keep.example/p?a=1&id=7&b=2",
                "https://partner.example/?utm_source=a&fbclid=1",
                "https://news.example/clean?id=1",
            )) {
                assertEquals("removeParams($u)", kotlin.removeParams(u), native.removeParams(u))
            }

            // Cosmetics + $csp + procedural + scriptlets + ancestor + regex host
            val payloadPairs = listOf(
                "https://site.example/app" to null,
                "https://site.example/home" to null,
                "https://player.cdn.example/e/1" to "https://www.embedder.example/",
                "https://www.sportshd12.xyz/" to null,
                "https://www.other.xyz/" to null,
            )
            for ((frame, top) in payloadPairs) {
                val pk = kotlin.cosmeticPayload(frame, top, cosmeticFiltering = true)
                val pn = native.cosmeticPayload(frame, top, cosmeticFiltering = true)
                assertEquals("cosmeticPayload($frame, $top)", pk, pn)
            }

            // cosmeticFiltering = false still returns $csp only
            assertEquals(
                kotlin.cosmeticPayload("https://site.example/app", null, cosmeticFiltering = false),
                native.cosmeticPayload("https://site.example/app", null, cosmeticFiltering = false),
            )

            // Low-generic CSS (list & raw space-separated tokens)
            val tokens = listOf(".low-generic-ad", ".unrelated")
            assertEquals(
                kotlin.genericCss("https://site.example/", null, tokens),
                native.genericCss("https://site.example/", null, tokens),
            )
            assertEquals(
                kotlin.genericCssTokens("https://site.example/", null, ".low-generic-ad .unrelated"),
                native.genericCssTokens("https://site.example/", null, ".low-generic-ad .unrelated"),
            )

            // Scriptlets for host
            assertEquals(
                kotlin.scriptletsForHost("site.example").map { it.name to it.args },
                native.scriptletsForHost("site.example").map { it.name to it.args },
            )
        }
    }

    @Test
    fun `FilterRuleSyntax native matches Kotlin implementation across representative inputs`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val classifySamples = listOf(
            "||ads.example^",
            "||ads.example^\$important",
            "@@||ads.example^",
            "||ads.example^\$badfilter",
            "||ads.example^\$removeparam=utm_source",
            "||ads.example^\$csp=script-src 'self'",
            "||ads.example^\$redirect-rule=noop.js",
            "example.com##.ad",
            "example.com#@#.ad",
            "example.com##+js(set-constant, a, b)",
            "example.com##+js(trusted-set-cookie, a, b)",
            "0.0.0.0 ads.example",
            "ads.example.com",
            "! comment line",
            "[Adblock Plus 2.0]",
            "# hash comment",
            "   ",
            "||" + "a".repeat(FilterRuleSyntax.MAX_RULE_LENGTH) + ".example^",
        )
        for (rule in classifySamples) {
            for (trusted in listOf(false, true)) {
                assertEquals(
                    "classify('$rule', trusted=$trusted)",
                    FilterRuleSyntax.classifyKotlin(rule, trusted),
                    FilterRuleSyntax.classify(rule, trusted),
                )
            }
        }

        val normalizeSamples = listOf(
            "ads.example.com",
            "https://ads.example.com/",
            "https://ads.example.com:443/x.js?a=1#frag",
            "example.com##.banner",
            "example.com#?#.card:has(.ad)",
            "@@||already.example^",
            "! note",
            "   ",
        )
        for (input in normalizeSamples) {
            for (intent in Intent.entries) {
                assertEquals(
                    "normalize('$input', $intent)",
                    FilterRuleSyntax.normalizeKotlin(input, intent),
                    FilterRuleSyntax.normalize(input, intent),
                )
            }
        }
    }

    @Test
    fun `mmap rkyv snapshot persists, restores, and rejects wrong key or corrupt bytes`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val listFile = File(tempFolder.root, "easylist.txt").apply {
            writeText(
                """
                ||ads.snapshot.example^
                ||tracker.snapshot.example^${'$'}script,redirect=noop.js
                snapshot.example##.sponsored
                """.trimIndent(),
            )
        }
        val snapshotFile = File(tempFolder.root, "adblock/engine.rkyv")
        val key = "build-123|sig-abc"

        val compiled = NativeFilterEngine.compileFiles(
            lists = listOf(NativeFilterEngine.ListFileInput(listFile.absolutePath, trusted = true, sourceKey = "easy")),
            customRules = listOf("||custom.snapshot.example^"),
            trustCustomRules = false,
            customSourceKey = "custom-rules",
            snapshotFile = snapshotFile,
            snapshotKey = key,
        )
        assertTrue(compiled is NativeFilterEngine.CompileOutcome.Success)
        val original = (compiled as NativeFilterEngine.CompileOutcome.Success).engine
        assertTrue("Snapshot file should be created", snapshotFile.isFile && snapshotFile.length() > 32)
        val expectedStats = original.stats
        val expectedCounts = original.sourceRuleCounts
        original.close()

        // Valid reopen via zero-copy mmap
        val restored = NativeFilterEngine.openSnapshot(snapshotFile, key)
        assertNotNull("Valid snapshot should open via mmap", restored)
        restored!!.use { eng ->
            assertEquals(expectedStats, eng.stats)
            assertEquals(expectedCounts, eng.sourceRuleCounts)
            val page = eng.pageContext("https://snapshot.example/")
            assertTrue(eng.matchRequest("https://ads.snapshot.example/a.js", RequestType.SCRIPT, page).shouldBlock)
            assertTrue(eng.matchRequest("https://custom.snapshot.example/a.js", RequestType.SCRIPT, page).shouldBlock)
            val redir = eng.matchRequest("https://tracker.snapshot.example/t.js", RequestType.SCRIPT, page)
            assertEquals(MatchResult.Decision.REDIRECT, redir.decision)
            assertEquals("noop.js", redir.redirect)
            assertTrue(eng.cosmeticPayload("https://snapshot.example/", null).contains(".sponsored{"))
        }

        // Wrong key rejected
        assertNull("Wrong key must return null", NativeFilterEngine.openSnapshot(snapshotFile, "wrong-key"))

        // Corrupted byte rejected via CRC32
        val corruptFile = File(tempFolder.root, "corrupt.rkyv")
        val bytes = snapshotFile.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0xFF).toByte()
        corruptFile.writeBytes(bytes)
        assertNull("Corrupted snapshot must return null", NativeFilterEngine.openSnapshot(corruptFile, key))

        // Truncated file rejected
        val truncatedFile = File(tempFolder.root, "truncated.rkyv")
        truncatedFile.writeBytes(bytes.copyOf(24))
        assertNull("Truncated snapshot must return null", NativeFilterEngine.openSnapshot(truncatedFile, key))
    }

    @Test
    fun `ArcSwap shared active proxy handles concurrent readers across live engine swaps`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val engineA = NativeFilterEngine.compileStrings(listOf(Triple("||block-a.example^", true, "a")))
        val proxyA = engineA.activateAsSharedProxy()
        assertTrue(proxyA.isSharedActiveProxy)

        val running = AtomicBoolean(true)
        val failure = AtomicReference<Throwable?>(null)
        val started = CountDownLatch(4)
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(4) {
                pool.submit {
                    started.countDown()
                    try {
                        val page = proxyA.pageContext("https://news.example/")
                        while (running.get()) {
                            proxyA.matchRequest("https://block-a.example/x.js", RequestType.SCRIPT, page)
                            proxyA.matchRequest("https://block-b.example/x.js", RequestType.SCRIPT, page)
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            }
            started.await()

            // Perform several live atomic swaps while readers hammer slot 0
            repeat(10) { i ->
                val rule = if (i % 2 == 0) "||block-b.example^" else "||block-a.example^"
                val next = NativeFilterEngine.compileStrings(listOf(Triple(rule, true, "swap-$i")))
                next.activateAsSharedProxy()
            }
            val emptyProxy = NativeFilterEngine.resetActiveToEmpty()
            assertEquals(0, emptyProxy.stats.networkFilters)
        } finally {
            running.set(false)
            pool.shutdownNow()
        }
        assertNull("Concurrent readers must never fail during ArcSwap", failure.get())
    }

    @Test
    fun `compileFiles respects cooperative cancel token`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val listFile = File(tempFolder.root, "large.txt").apply {
            bufferedWriter().use { w ->
                repeat(10_000) { i ->
                    w.write("||ad-$i.example^\n")
                }
            }
        }
        val token = NexaNative.createCancelToken()
        try {
            NexaNative.cancelToken(token)
            val outcome = NativeFilterEngine.compileFiles(
                lists = listOf(NativeFilterEngine.ListFileInput(listFile.absolutePath, false, "large")),
                customRules = emptyList(),
                trustCustomRules = false,
                customSourceKey = null,
                cancelToken = token,
            )
            assertEquals(NativeFilterEngine.CompileOutcome.Cancelled, outcome)
        } finally {
            NexaNative.releaseCancelToken(token)
        }
    }

    @Test
    fun `native Public Suffix List resolves exceptions, wildcards, IDNs, and edge cases accurately`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val cases = listOf(
            "com" to null,
            "example.com" to "example.com",
            "www.example.com" to "example.com",
            "co.uk" to null,
            "news.bbc.co.uk" to "bbc.co.uk",
            "github.io" to null,
            "sub.nexa.github.io" to "nexa.github.io",
            // All 8 Mozilla PSL exceptions + wildcard siblings
            "foo.ck" to null,
            "a.foo.ck" to "a.foo.ck",
            "www.ck" to "www.ck",
            "sub.www.ck" to "www.ck",
            "ward.kobe.jp" to null,
            "a.ward.kobe.jp" to "a.ward.kobe.jp",
            "city.kobe.jp" to "city.kobe.jp",
            "a.city.kobe.jp" to "city.kobe.jp",
            "city.kawasaki.jp" to "city.kawasaki.jp",
            "city.kitakyushu.jp" to "city.kitakyushu.jp",
            "city.nagoya.jp" to "city.nagoya.jp",
            "city.sapporo.jp" to "city.sapporo.jp",
            "city.sendai.jp" to "city.sendai.jp",
            "city.yokohama.jp" to "city.yokohama.jp",
            // IDN punycode public suffixes
            "xn--andy-ira.no" to null,
            "sub.foo.xn--andy-ira.no" to "foo.xn--andy-ira.no",
            "xn--p1ai" to null,
            "www.site.xn--p1ai" to "site.xn--p1ai",
            "xn--fiqs8s" to null,
            "sub.site.xn--fiqs8s" to "site.xn--fiqs8s",
            // Edge cases
            "localhost" to null,
            "" to null,
            "127.0.0.1" to null,
            "[::1]" to null,
            "sub.ads.example" to "ads.example",
        )
        repeat(2) { pass ->
            for ((host, expected) in cases) {
                assertEquals("PSL mismatch (pass=$pass) for '$host'", expected, NexaNative.registrableDomain(host))
            }
        }
    }

    @Test
    fun `compileFiles handles 1200 custom rules without JNI local reference overflow`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val rules = List(1_200) { idx -> "||bulk-custom-$idx.ads.example^" }
        val snap = File(tempFolder.root, "bulk_custom.rkyv")
        val outcome = NativeFilterEngine.compileFiles(
            lists = emptyList(),
            customRules = rules,
            trustCustomRules = false,
            customSourceKey = "custom",
            snapshotFile = snap,
            snapshotKey = "bulk-1200",
        )
        assertTrue(outcome is NativeFilterEngine.CompileOutcome.Success)
        (outcome as NativeFilterEngine.CompileOutcome.Success).engine.use { eng ->
            assertEquals(1_200, eng.sourceRuleCounts["custom"])
            val page = eng.pageContext("https://news.example/")
            assertEquals(
                MatchResult.Decision.BLOCK,
                eng.matchRequest("https://bulk-custom-0.ads.example/a.js", RequestType.SCRIPT, page).decision,
            )
            assertEquals(
                MatchResult.Decision.BLOCK,
                eng.matchRequest("https://bulk-custom-1199.ads.example/a.js", RequestType.SCRIPT, page).decision,
            )
        }
    }

    @Test
    fun `parseScriptletCallsJson handles malformed unicode escapes without throwing`() {
        assertEquals(emptyList<ScriptletCall>(), NativeFilterEngine.parseScriptletCallsJson("""[["bad\uZZZZ",[]]]"""))
        assertEquals(emptyList<ScriptletCall>(), NativeFilterEngine.parseScriptletCallsJson("""[["trunc\u12",[]]]"""))
        val valid = NativeFilterEngine.parseScriptletCallsJson("""[["set-constant",["a\u0020b"]]]""")
        assertEquals(1, valid.size)
        assertEquals("set-constant", valid[0].name)
        assertEquals(listOf("a b"), valid[0].args)
    }

    @Test
    fun `verifyBlake3Segments rejects mismatched array lengths and oversized segment counts cleanly`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val tmp = tempFolder.newFile("seg.bin").apply { writeBytes(ByteArray(16)) }
        val mismatched = NexaNative.verifyBlake3Segments(
            path = tmp.absolutePath,
            starts = longArrayOf(0L, 8L),
            lengths = longArrayOf(8L),
            expectedHexes = arrayOf("00", "00"),
            keepHasherFlags = intArrayOf(0, 0),
        )
        assertNotNull(mismatched)
        assertEquals(1, mismatched!!.size)
        assertEquals(-3L, mismatched[0])

        val oversized = NexaNative.verifyBlake3Segments(
            path = tmp.absolutePath,
            starts = LongArray(1025),
            lengths = LongArray(1025),
            expectedHexes = Array(1025) { "" },
            keepHasherFlags = IntArray(1025),
        )
        assertNotNull(oversized)
        assertEquals(1, oversized!!.size)
        assertEquals(-3L, oversized[0])
    }
}
