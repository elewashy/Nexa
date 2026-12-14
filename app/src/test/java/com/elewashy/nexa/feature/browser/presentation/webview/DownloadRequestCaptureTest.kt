package com.elewashy.nexa.feature.browser.presentation.webview

import android.net.Uri
import android.webkit.WebResourceRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DownloadRequestCaptureTest {

    private fun fakeRequest(
        url: String,
        mainFrame: Boolean,
        headers: Map<String, String> = emptyMap(),
        method: String = "GET",
    ): WebResourceRequest = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame(): Boolean = mainFrame
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
        override fun getMethod(): String = method
        override fun getRequestHeaders(): Map<String, String> = headers
    }

    @Test
    fun `skips static subresources like images, css, scripts, and json`() {
        val capture = DownloadRequestCapture()
        capture.record(fakeRequest("https://cdn.example.com/a.png", false, mapOf("Accept" to "image/webp,*/*")))
        capture.record(fakeRequest("https://cdn.example.com/a.css", false, mapOf("Accept" to "text/css,*/*")))
        capture.record(fakeRequest("https://cdn.example.com/a.js", false, mapOf("Accept" to "application/javascript")))
        capture.record(fakeRequest("https://api.example.com/v1", false, mapOf("Accept" to "application/json")))

        assertNull(capture.take("https://cdn.example.com/a.png"))
        assertNull(capture.take("https://cdn.example.com/a.css"))
        assertNull(capture.take("https://cdn.example.com/a.js"))
        assertNull(capture.take("https://api.example.com/v1"))
    }

    @Test
    fun `captures main-frame and iframe download requests with headers`() {
        val capture = DownloadRequestCapture()
        val mainHeaders = mapOf("Accept" to "text/html", "Referer" to "https://example.com/")
        val iframeHeaders = mapOf("Accept" to "text/html,application/xhtml+xml", "Cookie" to "sid=1")

        capture.record(fakeRequest("https://example.com/file.zip", true, mainHeaders))
        capture.record(fakeRequest("https://dl.example.com/archive.tar.gz", false, iframeHeaders))

        val main = capture.take("https://example.com/file.zip")
        val iframe = capture.take("https://dl.example.com/archive.tar.gz")
        assertNotNull(main)
        assertEquals("https://example.com/", main!!.headers["Referer"])
        assertNotNull(iframe)
        assertEquals("sid=1", iframe!!.headers["Cookie"])
    }
}
