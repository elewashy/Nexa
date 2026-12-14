package com.elewashy.nexa.feature.adblock.data.engine

import com.elewashy.nexa.nativebridge.NexaNative
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rust-backed [ContentFilterEngine] using `libnexa_native.so` (`nexa-adblock-core` + `rkyv` `mmap`).
 *
 * Two ownership modes:
 * - **Standalone** (`handle > 0`): owns a handle in the native engine table. Callers must call
 *   [close] when finished (or promote via [activateAsSharedProxy]).
 * - **Shared active proxy** (`handle == 0L`): reads wait-free from the native `ArcSwap` active
 *   slot. Swapping the active slot automatically unmaps the previous snapshot once all in-flight
 *   WebView readers finish; [close] is a no-op on proxy instances.
 */
class NativeFilterEngine private constructor(
    private val handle: Long,
    override val stats: FilterEngineStats,
    override val sourceRuleCounts: Map<String, Int>,
) : ContentFilterEngine {

    private val closed = AtomicBoolean(false)

    val isSharedActiveProxy: Boolean get() = handle == ACTIVE_SLOT_HANDLE

    override fun pageContext(pageUrl: String?): PageContext {
        if (pageUrl.isNullOrEmpty()) return PageContext("", 0)
        val host = Hostnames.hostOf(pageUrl).orEmpty()
        val options = NexaNative.pageOptions(handle, pageUrl)
        return PageContext(host, options)
    }

    override fun matchRequest(
        url: String,
        type: Int,
        page: PageContext?,
        method: String,
        alternativeTypes: Int,
    ): MatchResult {
        if (page != null && page.isAllowlisted) return MatchResult.PAGE_ALLOWLISTED
        val packed = NexaNative.matchRequest(
            handle = handle,
            url = url,
            type = type,
            altTypes = alternativeTypes,
            pageHost = page?.host?.takeIf(String::isNotEmpty),
            pageOptions = page?.pageOptions ?: 0,
            method = method,
        )
        return unpackMatchResult(packed, url)
    }

    override fun matchDocument(url: String, method: String): MatchResult {
        val packed = NexaNative.matchDocument(handle, url, method)
        return unpackMatchResult(packed, url)
    }

    override fun isPopupAllowlisted(url: String, opener: PageContext): Boolean {
        if (opener.isAllowlisted) return true
        return NexaNative.isPopupAllowlisted(handle, url, opener.host, opener.pageOptions)
    }

    override fun isSameSite(urlA: String, urlB: String): Boolean =
        NexaNative.isSameSite(handle, urlA, urlB)

    override fun matchPopup(url: String, opener: PageContext, userGesture: Boolean): MatchResult {
        if (opener.isAllowlisted) return MatchResult.PAGE_ALLOWLISTED
        val packed = NexaNative.matchPopup(handle, url, opener.host, opener.pageOptions, userGesture)
        return unpackMatchResult(packed, url)
    }

    override fun removeParams(url: String): String? {
        if (url.indexOf('?') == -1) return null
        return NexaNative.removeParams(handle, url)
    }

    override fun cosmeticPayload(frameUrl: String, topUrl: String?, cosmeticFiltering: Boolean): String =
        NexaNative.cosmeticPayload(handle, frameUrl, topUrl, cosmeticFiltering)

    override fun genericCss(frameUrl: String, topUrl: String?, tokens: List<String>): String {
        if (tokens.isEmpty()) return ""
        return NexaNative.genericCss(handle, frameUrl, topUrl, tokens.joinToString(" "))
    }

    override fun genericCssTokens(
        frameUrl: String,
        topUrl: String?,
        tokens: String,
        maxTokens: Int,
    ): String {
        if (tokens.isEmpty()) return ""
        return NexaNative.genericCss(handle, frameUrl, topUrl, tokens)
    }

    override fun scriptletsForHost(host: String): List<ScriptletCall> {
        if (host.isEmpty() || stats.scriptletFilters == 0) return emptyList()
        val json = NexaNative.scriptletsForHostJson(handle, host)
        return parseScriptletCallsJson(json)
    }

    /**
     * Promotes this standalone engine into the native wait-free `ArcSwap` active slot, releases
     * its standalone handle table entry, and returns a fresh proxy instance pointing at slot `0L`.
     */
    fun activateAsSharedProxy(): NativeFilterEngine {
        check(handle != ACTIVE_SLOT_HANDLE) { "Already a shared active proxy" }
        check(!closed.get()) { "Cannot activate a closed NativeFilterEngine" }
        check(NexaNative.activateEngine(handle)) { "Failed to activate native engine handle $handle" }
        close()
        return NativeFilterEngine(ACTIVE_SLOT_HANDLE, stats, sourceRuleCounts)
    }

    override fun close() {
        if (handle > 0L && closed.compareAndSet(false, true)) {
            NexaNative.releaseEngine(handle)
        }
    }

    private fun unpackMatchResult(packed: Long, url: String): MatchResult {
        val decisionCode = NexaNative.unpackDecision(packed)
        if (decisionCode == NexaNative.DECISION_NO_MATCH) return MatchResult.NO_MATCH
        if (decisionCode == NexaNative.DECISION_ALLOW && NexaNative.unpackPageAllowlisted(packed)) {
            return MatchResult.PAGE_ALLOWLISTED
        }
        val filterIndex = NexaNative.unpackFilterIndex(packed)
        val engineHandle = handle
        val textProvider: () -> String? = {
            if (filterIndex != NexaNative.NO_FILTER_INDEX) {
                NexaNative.filterText(engineHandle, filterIndex)
            } else {
                NexaNative.pureHostnameRule(engineHandle, url)
            }
        }
        return when (decisionCode) {
            NexaNative.DECISION_ALLOW -> MatchResult.native(MatchResult.Decision.ALLOW, null, textProvider)
            NexaNative.DECISION_BLOCK -> MatchResult.native(MatchResult.Decision.BLOCK, null, textProvider)
            NexaNative.DECISION_REDIRECT -> {
                val redirectId = NexaNative.unpackRedirectId(packed)
                val resource = RedirectResources.canonicalById(redirectId)
                if (resource != null) {
                    MatchResult.native(MatchResult.Decision.REDIRECT, resource, textProvider)
                } else {
                    MatchResult.native(MatchResult.Decision.BLOCK, null, textProvider)
                }
            }
            else -> MatchResult.NO_MATCH
        }
    }

    /** Result of compiling filter lists natively on disk. */
    sealed class CompileOutcome {
        class Success(val engine: NativeFilterEngine) : CompileOutcome()
        data object Cancelled : CompileOutcome()
        data object Failed : CompileOutcome()
    }

    /** Source file descriptor passed to [compileFiles]. */
    data class ListFileInput(
        val path: String,
        val trusted: Boolean,
        val sourceKey: String,
    )

    companion object {
        private const val ACTIVE_SLOT_HANDLE = 0L

        /** Opens an empty native engine backed by an in-memory archived payload. */
        fun empty(): NativeFilterEngine {
            val handle = NexaNative.createEmptyEngine()
            check(handle > 0L) { "Failed to allocate empty native engine" }
            return fromHandle(handle)
        }

        /**
         * Replaces the native `ArcSwap` active slot with a minimal empty engine so any previous
         * `mmap` snapshot unmaps immediately once in-flight readers complete.
         */
        fun resetActiveToEmpty(): NativeFilterEngine = empty().activateAsSharedProxy()

        /**
         * Opens a previously written `rkyv` snapshot via zero-copy `mmap` after validating magic,
         * format version, key, CRC32, and `bytecheck`. Returns null on missing/stale/corrupt files.
         */
        fun openSnapshot(file: File, key: String): NativeFilterEngine? {
            if (!file.isFile) return null
            val handle = NexaNative.openSnapshot(file.absolutePath, key)
            if (handle <= 0L) return null
            return fromHandle(handle)
        }

        /**
         * Streams filter lists directly from disk in Rust, optionally writes an atomic `rkyv`
         * snapshot to [snapshotFile], and returns the compiled engine (or cancellation/failure).
         */
        fun compileFiles(
            lists: List<ListFileInput>,
            customRules: List<String>,
            trustCustomRules: Boolean,
            customSourceKey: String?,
            snapshotFile: File? = null,
            snapshotKey: String? = null,
            cancelToken: Long = 0L,
        ): CompileOutcome {
            val paths = Array(lists.size) { lists[it].path }
            val trusted = IntArray(lists.size) { if (lists[it].trusted) 1 else 0 }
            val keys = Array(lists.size) { lists[it].sourceKey }
            val custom = customRules.toTypedArray()
            val handle = NexaNative.compileFiles(
                listPaths = paths,
                listTrusted = trusted,
                listKeys = keys,
                customRules = custom,
                trustCustom = trustCustomRules,
                customSourceKey = customSourceKey,
                snapshotPath = snapshotFile?.absolutePath,
                snapshotKey = snapshotKey,
                cancelToken = cancelToken,
            )
            return when {
                handle > 0L -> CompileOutcome.Success(fromHandle(handle))
                handle == NexaNative.COMPILE_CANCELLED -> CompileOutcome.Cancelled
                else -> CompileOutcome.Failed
            }
        }

        /** Compiles in-memory filter list strings (primarily for unit tests and benchmarks). */
        fun compileStrings(
            lists: List<Triple<String, Boolean, String>>,
        ): NativeFilterEngine {
            val texts = Array(lists.size) { lists[it].first }
            val trusted = IntArray(lists.size) { if (lists[it].second) 1 else 0 }
            val keys = Array(lists.size) { lists[it].third }
            val handle = NexaNative.compileStrings(texts, trusted, keys)
            check(handle > 0L) { "Native string compilation failed (code $handle)" }
            return fromHandle(handle)
        }

        private fun fromHandle(handle: Long): NativeFilterEngine {
            val raw = NexaNative.statsAndCounts(handle)
            val lines = raw.split('\n')
            val header = lines.firstOrNull().orEmpty().split('|')
            val stats = FilterEngineStats(
                networkFilters = header.getOrNull(0)?.toIntOrNull() ?: 0,
                cosmeticFilters = header.getOrNull(1)?.toIntOrNull() ?: 0,
                scriptletFilters = header.getOrNull(2)?.toIntOrNull() ?: 0,
            )
            val counts = LinkedHashMap<String, Int>(maxOf(0, lines.size - 1))
            for (i in 1 until lines.size) {
                val line = lines[i]
                val tab = line.indexOf('\t')
                if (tab > 0) {
                    val key = line.substring(0, tab)
                    val value = line.substring(tab + 1).toIntOrNull() ?: continue
                    counts[key] = value
                }
            }
            return NativeFilterEngine(handle, stats, counts)
        }

        /**
         * Pure-Kotlin parser for `[["name",["arg1","arg2"]],...]` emitted by Rust `nativeScriptletsForHost`.
         * Avoids `org.json.JSONArray` so it runs identically on Android and pure JVM unit tests.
         */
        internal fun parseScriptletCallsJson(json: String): List<ScriptletCall> {
            if (json.length <= 2) return emptyList()
            val out = ArrayList<ScriptletCall>()
            val parser = SimpleJsonReader(json)
            if (!parser.consume('[')) return emptyList()
            while (!parser.eof()) {
                parser.skipWs()
                if (parser.peek() == ']') break
                if (!parser.consume('[')) break
                val name = parser.readString() ?: break
                if (!parser.consume(',')) break
                if (!parser.consume('[')) break
                val args = ArrayList<String>()
                while (!parser.eof()) {
                    parser.skipWs()
                    if (parser.peek() == ']') {
                        parser.pos++
                        break
                    }
                    val arg = parser.readString() ?: break
                    args.add(arg)
                    parser.skipWs()
                    if (parser.peek() == ',') parser.pos++
                }
                parser.consume(']')
                out.add(ScriptletCall(name, args))
                parser.skipWs()
                if (parser.peek() == ',') parser.pos++
            }
            return out
        }

        private class SimpleJsonReader(private val s: String) {
            var pos = 0

            fun eof(): Boolean = pos >= s.length
            fun peek(): Char = if (pos < s.length) s[pos] else '\u0000'

            fun skipWs() {
                while (pos < s.length && s[pos] <= ' ') pos++
            }

            fun consume(expected: Char): Boolean {
                skipWs()
                if (pos < s.length && s[pos] == expected) {
                    pos++
                    return true
                }
                return false
            }

            fun readString(): String? {
                if (!consume('"')) return null
                val sb = StringBuilder()
                while (pos < s.length) {
                    val c = s[pos++]
                    if (c == '"') return sb.toString()
                    if (c == '\\' && pos < s.length) {
                        when (val esc = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> if (pos + 4 <= s.length) {
                                val code = s.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                pos += 4
                            } else {
                                return null
                            }
                            else -> sb.append(esc)
                        }
                    } else {
                        sb.append(c)
                    }
                }
                return null
            }
        }
    }
}
