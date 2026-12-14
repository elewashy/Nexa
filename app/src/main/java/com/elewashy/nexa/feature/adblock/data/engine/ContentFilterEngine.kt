package com.elewashy.nexa.feature.adblock.data.engine

import java.io.Closeable

/**
 * Immutable, thread-safe content-filtering engine contract implemented by both
 * the Rust native engine ([NativeFilterEngine]) and the pure-Kotlin fallback ([FilterEngine]).
 */
interface ContentFilterEngine : Closeable {
    val stats: FilterEngineStats

    /** Rules each source (filter list key, custom rules) added; duplicates of earlier sources are not counted. */
    val sourceRuleCounts: Map<String, Int>

    /** Builds the [PageContext] for a top-level document URL. */
    fun pageContext(pageUrl: String?): PageContext

    /** Evaluates a subresource request issued by [page]. */
    fun matchRequest(
        url: String,
        type: Int,
        page: PageContext?,
        method: String = "GET",
        alternativeTypes: Int = 0,
    ): MatchResult

    /** Evaluates a top-level document load (explicit `$document` + strict `||host^` blocking). */
    fun matchDocument(url: String, method: String = "GET"): MatchResult

    /** Whether an exception explicitly allows popups to [url] from [opener]. */
    fun isPopupAllowlisted(url: String, opener: PageContext): Boolean

    /** Whether two http(s) URLs share a registrable domain (or exact host for IPs / public suffixes). */
    fun isSameSite(urlA: String, urlB: String): Boolean

    /** Evaluates a popup or page-initiated cross-site navigation to [url] opened by [opener]. */
    fun matchPopup(url: String, opener: PageContext, userGesture: Boolean): MatchResult

    /** Strips `$removeparam` query parameters from [url], or returns null when unchanged. */
    fun removeParams(url: String): String?

    /** Content-script JSON payload for a frame (specific + high-generic CSS, procedural, scriptlets, `$csp`). */
    fun cosmeticPayload(frameUrl: String, topUrl: String?, cosmeticFiltering: Boolean = true): String

    /** CSS for low-generic selectors keyed by `.class` / `#id` tokens. */
    fun genericCss(frameUrl: String, topUrl: String?, tokens: List<String>): String

    /**
     * CSS for low-generic selectors from a space-separated token string produced by the
     * content script. Avoids intermediate Kotlin list splitting when backed by native code.
     */
    fun genericCssTokens(
        frameUrl: String,
        topUrl: String?,
        tokens: String,
        maxTokens: Int = MAX_GENERIC_CSS_TOKENS,
    ): String {
        val list = tokens.split(' ').filter { it.length > 1 }.take(maxTokens)
        return genericCss(frameUrl, topUrl, list)
    }

    /** Scriptlets to inject at document start for documents on [host]. */
    fun scriptletsForHost(host: String): List<ScriptletCall>

    override fun close() = Unit

    companion object {
        const val MAX_GENERIC_CSS_TOKENS = 2048
    }
}
