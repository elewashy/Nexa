package com.elewashy.nexa.feature.media.data.platform

import com.elewashy.nexa.feature.media.data.ExtractionException
import com.elewashy.nexa.feature.media.domain.model.MediaPlatform
import com.elewashy.nexa.feature.media.domain.model.ExtractionResult
import okio.BufferedSource
import javax.inject.Inject

internal class FacebookVideoExtractor @Inject constructor(
    support: MediaExtractionSupport
) : PageScraper(platformName = "Facebook", tag = "FacebookVideoExtractor", support = support) {

    override val platform = MediaPlatform.FACEBOOK

    override suspend fun extract(url: String): ExtractionResult {
        val scan = readPage(url, read = ::scanPage)

        val videos = linkedMapOf<String, String>()
        scan.hd?.let { videos.addVideo(it, defaultLabel = "HD") }
        scan.sd?.let { videos.addVideo(it, defaultLabel = "SD") }
        scan.native.forEach { (key, value) ->
            videos.addVideo(value, if (key == KEY_NATIVE_HD) "HD" else "SD")
        }

        if (videos.isNotEmpty()) return success(videos)

        // Photo pages and photo posts expose their image as og:image. Skipped
        // for video pages, where it would only be the video's thumbnail.
        val openGraph = OpenGraph.parse(scan.headHtml)
        val image = openGraph.image(CDN_HOSTS)?.takeUnless { openGraph.hasVideo }
            ?: throw ExtractionException("No media found in the page")
        return success(videos, listOf(image))
    }

    private fun MutableMap<String, String>.addVideo(encodedUrl: String, defaultLabel: String) {
        val videoUrl = MediaExtractionSupport.decodeUrl(encodedUrl)
        val label = MediaExtractionSupport.extractQuality(videoUrl) ?: defaultLabel
        putIfAbsent(label, videoUrl)
    }

    internal data class ScanResult(
        val hd: String?,
        val sd: String?,
        val native: List<Pair<String, String>>,
        val headHtml: String,
    )

    internal companion object {
        /** Hosts serving Facebook media; anything else in og:image is a site logo. */
        val CDN_HOSTS = setOf("fbcdn.net")

        const val KEY_HD = "playable_url_quality_hd"
        const val KEY_SD = "playable_url"
        const val KEY_NATIVE_HD = "browser_native_hd_url"
        private const val CHUNK_BYTES = 64L * 1024
        private const val OVERLAP_CHARS = 4096
        private const val MAX_HEAD_CHARS = 128 * 1024
        val VIDEO_URL_RE = Regex(""""(playable_url_quality_hd|playable_url|browser_native_hd_url|browser_native_sd_url)":"([^"]+)"""")

        /**
         * Streams the HTML body in bounded chunks (capped at [MediaExtractionSupport.MAX_PAGE_BYTES])
         * instead of materializing a multi-megabyte full-page String, keeping only a small overlap
         * tail across chunk boundaries and the `<head>` slice for OpenGraph fallback.
         */
        fun scanPage(source: BufferedSource, maxBytes: Long = MediaExtractionSupport.MAX_PAGE_BYTES): ScanResult {
            var hd: String? = null
            var sd: String? = null
            val native = ArrayList<Pair<String, String>>()
            val seenNative = HashSet<String>()
            val headBuffer = StringBuilder(16 * 1024)
            var headDone = false
            var tail = ""
            var totalRead = 0L

            while (totalRead < maxBytes) {
                val toRequest = minOf(CHUNK_BYTES, maxBytes - totalRead)
                source.request(toRequest)
                val available = minOf(source.buffer.size, maxBytes - totalRead)
                if (available <= 0L) break
                val chunk = source.readUtf8(available)
                totalRead += available

                if (!headDone && headBuffer.length < MAX_HEAD_CHARS) {
                    val remaining = MAX_HEAD_CHARS - headBuffer.length
                    if (chunk.length <= remaining) headBuffer.append(chunk) else headBuffer.append(chunk, 0, remaining)
                    val headEnd = headBuffer.indexOf("</head>", ignoreCase = true)
                    if (headEnd >= 0) {
                        headBuffer.setLength(headEnd + 7)
                        headDone = true
                    }
                }

                val window = if (tail.isEmpty()) chunk else tail + chunk
                for (match in VIDEO_URL_RE.findAll(window)) {
                    val key = match.groupValues[1]
                    val value = match.groupValues[2]
                    when (key) {
                        KEY_HD -> if (hd == null) hd = value
                        KEY_SD -> if (sd == null) sd = value
                        else -> if (seenNative.add("$key:$value")) native += key to value
                    }
                }
                tail = if (window.length > OVERLAP_CHARS) window.substring(window.length - OVERLAP_CHARS) else window
            }
            return ScanResult(hd, sd, native, headBuffer.toString())
        }
    }
}
