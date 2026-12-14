package com.elewashy.nexa.feature.media.data.platform

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FacebookVideoExtractorScanTest {

    @Test
    fun `finds HD and SD video URLs straddling a 64 KiB chunk boundary`() {
        val padding = "x".repeat(64 * 1024 - 16)
        val html = "<html><head><title>Post</title></head><body>$padding" +
            "\"playable_url_quality_hd\":\"https:\\/\\/video.fbcdn.net\\/hd_720p.mp4\"," +
            "\"playable_url\":\"https:\\/\\/video.fbcdn.net\\/sd_360p.mp4\"</body></html>"

        val result = FacebookVideoExtractor.scanPage(Buffer().writeUtf8(html))

        assertEquals("https:\\/\\/video.fbcdn.net\\/hd_720p.mp4", result.hd)
        assertEquals("https:\\/\\/video.fbcdn.net\\/sd_360p.mp4", result.sd)
    }

    @Test
    fun `captures head HTML for OpenGraph photo fallback without buffering large body`() {
        val head = "<html><head><meta property=\"og:image\" content=\"https://scontent.fbcdn.net/photo.jpg\" /></head>"
        val largeBody = "<body>" + "a".repeat(256 * 1024) + "</body></html>"

        val result = FacebookVideoExtractor.scanPage(Buffer().writeUtf8(head + largeBody))

        assertNull(result.hd)
        assertNull(result.sd)
        assertTrue(result.native.isEmpty())
        assertTrue(result.headHtml.length <= head.length + 16)
        val og = OpenGraph.parse(result.headHtml)
        assertEquals("https://scontent.fbcdn.net/photo.jpg", og.image(setOf("fbcdn.net"))?.url)
    }

    @Test
    fun `deduplicates native URLs appearing in overlap window`() {
        val padding = "a".repeat(64 * 1024 - 50)
        val html = "<html><head></head><body>$padding" +
            "\"browser_native_hd_url\":\"https:\\/\\/video.fbcdn.net\\/native.mp4\"</body></html>"

        val result = FacebookVideoExtractor.scanPage(Buffer().writeUtf8(html))

        assertEquals(1, result.native.size)
        assertEquals("browser_native_hd_url", result.native[0].first)
    }
}
