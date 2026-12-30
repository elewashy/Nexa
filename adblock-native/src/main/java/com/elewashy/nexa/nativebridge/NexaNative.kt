package com.elewashy.nexa.nativebridge

import java.io.File

/**
 * Loads `libnexa_native` once per process and exposes low-level JNI entry points for
 * Nexa's Rust AdBlock core (`nexa-adblock-core`) and native I/O utilities.
 *
 * On Android, `System.loadLibrary("nexa_native")` loads the ABI-matched `.so` from `jniLibs`.
 * On JVM unit tests, the host-compiled library is loaded from `-Dnexa.native.lib.dir` when present.
 * Callers must check [isAvailable] and fall back cleanly to the Kotlin implementation when native
 * loading is unavailable (e.g., `-PdisableNativeBuild=true`).
 */
object NexaNative {
    const val EXPECTED_ABI_VERSION = 1

    /** Packed decision codes returned by [matchRequest], [matchDocument], and [matchPopup]. */
    const val DECISION_NO_MATCH = 0
    const val DECISION_ALLOW = 1
    const val DECISION_BLOCK = 2
    const val DECISION_REDIRECT = 3

    const val NO_REDIRECT_ID = 0xFFFF
    const val NO_FILTER_INDEX = -1

    /** Compile return codes. */
    const val COMPILE_ERROR = -1L
    const val COMPILE_CANCELLED = -2L

    /** Sentinel error codes returned in a 1-element array from [verifyBlake3Segments]. */
    const val VERIFY_ERR_EOF = -1L
    const val VERIFY_ERR_MISMATCH = -2L
    const val VERIFY_ERR_IO = -3L
    const val VERIFY_ERR_CANCELLED = -4L

    private const val LIB_NAME = "nexa_native"
    private const val HOST_DIR_PROPERTY = "nexa.native.lib.dir"

    @Volatile
    private var loaded: Boolean? = null

    /** True once `libnexa_native` is loaded and reports [EXPECTED_ABI_VERSION]. */
    val isAvailable: Boolean
        get() {
            loaded?.let { return it }
            return synchronized(this) {
                loaded?.let { return it }
                val ok = tryLoad() && runCatching { nativeAbiVersion() == EXPECTED_ABI_VERSION }.getOrDefault(false)
                loaded = ok
                ok
            }
        }

    fun abiVersion(): Int = if (isAvailable) nativeAbiVersion() else -1

    fun unpackDecision(packed: Long): Int = (packed and 0x3L).toInt()
    fun unpackPageAllowlisted(packed: Long): Boolean = ((packed ushr 2) and 0x1L) != 0L
    fun unpackRedirectId(packed: Long): Int = ((packed ushr 3) and 0xFFFFL).toInt()
    fun unpackFilterIndex(packed: Long): Int = ((packed ushr 19) and 0xFFFFFFFFL).toInt()

    fun createEmptyEngine(): Long = nativeCreateEmptyEngine()
    fun activateEngine(handle: Long): Boolean = nativeActivateEngine(handle)
    fun releaseEngine(handle: Long) = nativeReleaseEngine(handle)

    fun createCancelToken(): Long = nativeCreateCancelToken()
    fun cancelToken(token: Long) = nativeCancelToken(token)
    fun releaseCancelToken(token: Long) = nativeReleaseCancelToken(token)

    fun openSnapshot(path: String, key: String): Long = nativeOpenSnapshot(path, key)

    fun compileFiles(
        listPaths: Array<String>,
        listTrusted: IntArray,
        listKeys: Array<String>,
        customRules: Array<String>,
        trustCustom: Boolean,
        customSourceKey: String?,
        snapshotPath: String?,
        snapshotKey: String?,
        cancelToken: Long = 0L,
    ): Long = nativeCompileFiles(
        listPaths, listTrusted, listKeys, customRules, trustCustom, customSourceKey, snapshotPath, snapshotKey, cancelToken,
    )

    fun compileStrings(
        listTexts: Array<String>,
        listTrusted: IntArray,
        listKeys: Array<String>,
    ): Long = nativeCompileStrings(listTexts, listTrusted, listKeys)

    fun pageOptions(handle: Long, pageUrl: String): Int = nativePageOptions(handle, pageUrl)

    fun matchRequest(
        handle: Long,
        url: String,
        type: Int,
        altTypes: Int,
        pageHost: String?,
        pageOptions: Int,
        method: String,
    ): Long = nativeMatchRequest(handle, url, type, altTypes, pageHost, pageOptions, methodBit(method))

    fun matchDocument(handle: Long, url: String, method: String): Long =
        nativeMatchDocument(handle, url, methodBit(method))

    private fun methodBit(method: String): Int = when {
        method == "GET" || method.equals("GET", ignoreCase = true) -> 1
        method == "POST" || method.equals("POST", ignoreCase = true) -> 1 shl 1
        method.equals("PUT", ignoreCase = true) -> 1 shl 2
        method.equals("DELETE", ignoreCase = true) -> 1 shl 3
        method.equals("HEAD", ignoreCase = true) -> 1 shl 4
        method.equals("OPTIONS", ignoreCase = true) -> 1 shl 5
        method.equals("PATCH", ignoreCase = true) -> 1 shl 6
        method.equals("CONNECT", ignoreCase = true) -> 1 shl 7
        method.equals("TRACE", ignoreCase = true) -> 1 shl 8
        else -> 1
    }

    fun matchPopup(
        handle: Long,
        url: String,
        openerHost: String,
        openerOptions: Int,
        userGesture: Boolean,
    ): Long = nativeMatchPopup(handle, url, openerHost, openerOptions, userGesture)

    fun isPopupAllowlisted(handle: Long, url: String, openerHost: String, openerOptions: Int): Boolean =
        nativeIsPopupAllowlisted(handle, url, openerHost, openerOptions)

    fun isSameSite(handle: Long, urlA: String, urlB: String): Boolean = nativeIsSameSite(handle, urlA, urlB)

    fun filterText(handle: Long, filterIndex: Int): String? = nativeFilterText(handle, filterIndex)

    fun pureHostnameRule(handle: Long, url: String): String? = nativePureHostnameRule(handle, url)

    fun removeParams(handle: Long, url: String): String? = nativeRemoveParams(handle, url)

    fun cosmeticPayload(handle: Long, frameUrl: String, topUrl: String?, cosmeticFiltering: Boolean): String =
        nativeCosmeticPayload(handle, frameUrl, topUrl, cosmeticFiltering)

    fun genericCss(handle: Long, frameUrl: String, topUrl: String?, tokens: String): String =
        nativeGenericCss(handle, frameUrl, topUrl, tokens)

    fun scriptletsForHostJson(handle: Long, host: String): String = nativeScriptletsForHost(handle, host)

    fun statsAndCounts(handle: Long): String = nativeStatsAndCounts(handle)

    fun classifyRule(rule: String, trusted: Boolean): Int = nativeClassifyRule(rule, trusted)

    fun normalizeRule(input: String, allow: Boolean): String? = nativeNormalizeRule(input, allow)

    fun blake3Create(): Long = nativeBlake3Create()

    fun blake3UpdateDirect(handle: Long, buffer: java.nio.ByteBuffer, offset: Int, length: Int): Boolean =
        nativeBlake3UpdateDirect(handle, buffer, offset, length)

    fun blake3DigestHex(handle: Long): String? = nativeBlake3DigestHex(handle)

    fun blake3Release(handle: Long) = nativeBlake3Release(handle)

    fun verifyBlake3Segments(
        path: String,
        starts: LongArray,
        lengths: LongArray,
        expectedHexes: Array<String>,
        keepHasherFlags: IntArray,
        cancelToken: Long = 0L,
    ): LongArray? = if (cancelToken > 0L) {
        nativeVerifyBlake3SegmentsCancellable(
            path, starts, lengths, expectedHexes, keepHasherFlags, cancelToken,
        )
    } else {
        nativeVerifyBlake3Segments(path, starts, lengths, expectedHexes, keepHasherFlags)
    }

    /** Debug/test-only PSL helper; returns null when built without the `diagnostics` Rust feature. */
    fun registrableDomain(host: String): String? = try {
        nativeRegistrableDomain(host)
    } catch (_: UnsatisfiedLinkError) {
        null
    }

    /**
     * Debug/test-only handle counts `[standaloneEngines, cancelTokens, blake3Hashers]`.
     * Returns `[-1, -1, -1]` on release builds where the `diagnostics` feature is excluded.
     */
    fun debugHandleCounts(): LongArray = try {
        nativeDebugHandleCounts() ?: longArrayOf(-1, -1, -1)
    } catch (_: UnsatisfiedLinkError) {
        longArrayOf(-1, -1, -1)
    }

    private fun tryLoad(): Boolean {
        val hostDir = System.getProperty(HOST_DIR_PROPERTY)?.takeIf(String::isNotBlank)
        if (hostDir != null) {
            val candidates = listOf("lib$LIB_NAME.so", "lib$LIB_NAME.dylib", "$LIB_NAME.dll")
            for (name in candidates) {
                val file = File(hostDir, name)
                if (file.isFile) {
                    return try {
                        @Suppress("UnsafeDynamicallyLoadedCode")
                        System.load(file.absolutePath)
                        true
                    } catch (_: UnsatisfiedLinkError) {
                        false
                    }
                }
            }
        }
        return try {
            System.loadLibrary(LIB_NAME)
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    @JvmStatic private external fun nativeAbiVersion(): Int
    @JvmStatic private external fun nativeCreateEmptyEngine(): Long
    @JvmStatic private external fun nativeActivateEngine(handle: Long): Boolean
    @JvmStatic private external fun nativeReleaseEngine(handle: Long)
    @JvmStatic private external fun nativeCreateCancelToken(): Long
    @JvmStatic private external fun nativeCancelToken(token: Long)
    @JvmStatic private external fun nativeReleaseCancelToken(token: Long)
    @JvmStatic private external fun nativeOpenSnapshot(path: String, key: String): Long
    @JvmStatic private external fun nativeCompileFiles(
        listPaths: Array<String>,
        listTrusted: IntArray,
        listKeys: Array<String>,
        customRules: Array<String>,
        trustCustom: Boolean,
        customSourceKey: String?,
        snapshotPath: String?,
        snapshotKey: String?,
        cancelToken: Long,
    ): Long
    @JvmStatic private external fun nativeCompileStrings(
        listTexts: Array<String>,
        listTrusted: IntArray,
        listKeys: Array<String>,
    ): Long
    @JvmStatic private external fun nativePageOptions(handle: Long, pageUrl: String): Int
    @JvmStatic private external fun nativeMatchRequest(
        handle: Long,
        url: String,
        type: Int,
        altTypes: Int,
        pageHost: String?,
        pageOptions: Int,
        methodBit: Int,
    ): Long
    @JvmStatic private external fun nativeMatchDocument(handle: Long, url: String, methodBit: Int): Long
    @JvmStatic private external fun nativeMatchPopup(
        handle: Long,
        url: String,
        openerHost: String,
        openerOptions: Int,
        userGesture: Boolean,
    ): Long
    @JvmStatic private external fun nativeIsPopupAllowlisted(
        handle: Long,
        url: String,
        openerHost: String,
        openerOptions: Int,
    ): Boolean
    @JvmStatic private external fun nativeIsSameSite(handle: Long, urlA: String, urlB: String): Boolean
    @JvmStatic private external fun nativeFilterText(handle: Long, filterIndex: Int): String?
    @JvmStatic private external fun nativePureHostnameRule(handle: Long, url: String): String?
    @JvmStatic private external fun nativeRemoveParams(handle: Long, url: String): String?
    @JvmStatic private external fun nativeCosmeticPayload(
        handle: Long,
        frameUrl: String,
        topUrl: String?,
        cosmeticFiltering: Boolean,
    ): String
    @JvmStatic private external fun nativeGenericCss(
        handle: Long,
        frameUrl: String,
        topUrl: String?,
        tokens: String,
    ): String
    @JvmStatic private external fun nativeScriptletsForHost(handle: Long, host: String): String
    @JvmStatic private external fun nativeStatsAndCounts(handle: Long): String
    @JvmStatic private external fun nativeClassifyRule(rule: String, trusted: Boolean): Int
    @JvmStatic private external fun nativeNormalizeRule(input: String, allow: Boolean): String?
    @JvmStatic private external fun nativeBlake3Create(): Long
    @JvmStatic private external fun nativeBlake3UpdateDirect(
        handle: Long,
        buffer: java.nio.ByteBuffer,
        offset: Int,
        length: Int,
    ): Boolean
    @JvmStatic private external fun nativeBlake3DigestHex(handle: Long): String?
    @JvmStatic private external fun nativeBlake3Release(handle: Long)
    @JvmStatic private external fun nativeVerifyBlake3Segments(
        path: String,
        starts: LongArray,
        lengths: LongArray,
        expectedHexes: Array<String>,
        keepHasherFlags: IntArray,
    ): LongArray?
    @JvmStatic private external fun nativeVerifyBlake3SegmentsCancellable(
        path: String,
        starts: LongArray,
        lengths: LongArray,
        expectedHexes: Array<String>,
        keepHasherFlags: IntArray,
        cancelToken: Long,
    ): LongArray?
    @JvmStatic private external fun nativeRegistrableDomain(host: String): String?
    @JvmStatic private external fun nativeDebugHandleCounts(): LongArray?
}
