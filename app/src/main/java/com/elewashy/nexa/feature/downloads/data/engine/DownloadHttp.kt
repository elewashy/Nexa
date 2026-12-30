package com.elewashy.nexa.feature.downloads.data.engine

import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal data class ContentRange(val start: Long, val end: Long, val total: Long) {
    companion object {
        private val pattern = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
        fun parse(value: String?): ContentRange? {
            val match = value?.let(pattern::matchEntire) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val end = match.groupValues[2].toLongOrNull() ?: return null
            val total = match.groupValues[3].toLongOrNull() ?: return null
            return if (start <= end && end < total) ContentRange(start, end, total) else null
        }
    }
}

internal object DownloadHttp {
    private const val MAX_RETRY_AFTER_MS = 300_000L
    private const val POSIX_EFBIG = 27
    private const val POSIX_ENOSPC = 28
    private const val POSIX_EDQUOT = 122

    fun request(item: DownloadItem, start: Long? = null, end: Long? = null): Request {
        val metadata = item.metadata
        require(metadata.method == "GET") { "WebView request body is unavailable; refusing to replay ${metadata.method} as GET" }
        val source = item.url.toHttpUrl()
        val resolved = metadata.resolvedUrl
        val target = if (resolved == null || resolved == item.url) source else resolved.toHttpUrl()
        val builder = Request.Builder().url(target)
            .tag(okhttp3.HttpUrl::class.java, source)
        val headers = metadata.headers
        if (headers.isNotEmpty()) {
            headers.forEach { (name, value) -> builder.addHeader(name, value) }
        }
        fun fallback(name: String, value: String?) {
            if (value != null && (headers.isEmpty() || headers.keys.none { it.equals(name, true) })) {
                builder.header(name, value)
            }
        }
        fallback("User-Agent", item.userAgent)
        fallback("Referer", item.referer)
        fallback("Origin", item.origin)
        fallback("Cookie", item.cookies)
        // Range positions refer to the identity representation, not a compressed wire body.
        if (source !== target && (source.scheme != target.scheme || source.host != target.host || source.port != target.port)) {
            builder.removeHeader("Authorization").removeHeader("Cookie").removeHeader("Proxy-Authorization")
        }
        builder.header("Accept-Encoding", "identity")
        builder.removeHeader("Range").removeHeader("If-Range")
            .removeHeader("If-None-Match").removeHeader("If-Modified-Since")
            .removeHeader("If-Match").removeHeader("If-Unmodified-Since")
            .removeHeader("Host").removeHeader("Connection").removeHeader("Content-Length")
            .removeHeader("Transfer-Encoding")
        if (start != null) {
            builder.header("Range", "bytes=$start-${end ?: ""}")
            metadata.validator?.let { builder.header("If-Range", it) }
        }
        return builder.get().build()
    }

    fun validate(response: Response, start: Long, end: Long, total: Long, validator: String?) {
        if (response.code == 200 || response.code == 416) throw UnsafeResumeException("Server rejected the saved representation/range")
        checkStatus(response)
        if (response.code != 206) throw UnsafeResumeException("Expected 206, got ${response.code}")
        val range = ContentRange.parse(response.header("Content-Range"))
            ?: throw UnsafeResumeException("Invalid Content-Range")
        if (range.start != start || range.end != end || range.total != total) throw UnsafeResumeException("Content-Range does not match requested bytes")
        val length = response.body.contentLength()
        if (length >= 0 && length != end - start + 1) throw UnsafeResumeException("Partial response length mismatch")
        checkEncoding(response)
        val returned = if (validator?.startsWith('"') == true) response.header("ETag") else response.header("Last-Modified")
        if (returned != null && returned != validator) throw UnsafeResumeException("Resource validator changed")
    }

    /**
     * Returns `true` when a `Range` request received an HTTP `200 OK` full-body response for the
     * exact same identity representation (same strong validator and matching length). This
     * distinguishes servers/CDNs that ignore `Range` (even when advertising `Accept-Ranges: bytes`)
     * from servers that returned `200 OK` because `If-Range` failed after the file changed.
     */
    fun isSameRepresentationFullResponse(
        response: Response,
        expectedTotal: Long,
        validator: String?,
    ): Boolean {
        if (response.code != 200) return false
        if (response.header("Content-Encoding")?.let { !it.equals("identity", true) } == true) return false
        val expectedValidator = validator ?: return false
        val returned = if (expectedValidator.startsWith('"')) {
            response.header("ETag")
        } else {
            response.header("Last-Modified")
        }
        if (returned != expectedValidator) return false
        val length = response.body.contentLength()
        if (expectedTotal > 0L && length != expectedTotal) return false
        return true
    }

    val redirectCredentials = okhttp3.Interceptor { chain ->
        val request = chain.request()
        val original = request.tag(okhttp3.HttpUrl::class.java)
        val crossOrigin = original != null && (original.scheme != request.url.scheme ||
            original.host != request.url.host || original.port != request.url.port)
        chain.proceed(if (crossOrigin) request.newBuilder().removeHeader("Cookie")
            .removeHeader("Authorization").removeHeader("Proxy-Authorization").build() else request)
    }

    fun strongLastModified(response: Response): String? {
        val modified = response.header("Last-Modified") ?: return null
        val date = response.header("Date") ?: return null
        return runCatching {
            val age = ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond() -
                ZonedDateTime.parse(modified, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()
            modified.takeIf { age >= 60 }
        }.getOrNull()
    }

    /**
     * Parses RFC 9110 §10.2.3 `Retry-After` in either delta-seconds or HTTP-date form,
     * clamped to `[0, 300_000]` ms. Returns `null` if absent or unparseable.
     */
    fun parseRetryAfterMs(header: String?, nowEpochMs: Long = System.currentTimeMillis()): Long? {
        val trimmed = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        trimmed.toLongOrNull()?.let { seconds ->
            return (seconds.coerceAtLeast(0L) * 1000L).coerceAtMost(MAX_RETRY_AFTER_MS)
        }
        return runCatching {
            val targetMs = OffsetDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .toEpochMilli()
            (targetMs - nowEpochMs).coerceIn(0L, MAX_RETRY_AFTER_MS)
        }.getOrNull()
    }

    fun checkStatus(response: Response) {
        if (!response.isSuccessful) throw HttpDownloadException(response.code, response.header("Retry-After"))
    }

    fun checkEncoding(response: Response) {
        if (response.header("Content-Encoding")?.let { !it.equals("identity", true) } == true) {
            throw UnsafeResumeException("Server ignored identity encoding")
        }
    }

    /** Detects storage exhaustion (`ENOSPC`, `EDQUOT`, `EFBIG`) across Android `ErrnoException` and JVM chains. */
    fun isStorageExhausted(error: Throwable?): Boolean {
        var current = error
        var depth = 0
        while (current != null && depth < 16) {
            if (current is InsufficientStorageException) return true
            if (isStorageErrno(current)) return true
            val message = current.message.orEmpty()
            if (message.contains("No space left on device", ignoreCase = true) ||
                message.contains("ENOSPC", ignoreCase = true) ||
                message.contains("EDQUOT", ignoreCase = true) ||
                message.contains("Disk quota exceeded", ignoreCase = true) ||
                message.contains("Quota exceeded", ignoreCase = true)
            ) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun isStorageErrno(error: Throwable): Boolean = try {
        if (error is android.system.ErrnoException) {
            val errno = error.errno
            errno != 0 && (
                errno == android.system.OsConstants.ENOSPC ||
                    errno == android.system.OsConstants.EDQUOT ||
                    errno == android.system.OsConstants.EFBIG ||
                    errno == POSIX_ENOSPC ||
                    errno == POSIX_EDQUOT ||
                    errno == POSIX_EFBIG
                )
        } else {
            false
        }
    } catch (_: Throwable) {
        false
    }
}

internal class UnsafeResumeException(message: String) : IOException(message)
internal class HttpDownloadException(val code: Int, val retryAfter: String?) : IOException("HTTP $code") {
    val retryable get() = code == 408 || code == 429 || code in 500..599
    val isServerThrottle get() = code == 429 || code == 503
}
