package com.elewashy.nexa.feature.browser.presentation.webview

import android.webkit.WebResourceRequest
import com.elewashy.nexa.feature.downloads.domain.model.DownloadMetadata

/** Per-WebView bounded cache. WebView does not expose POST bodies or redirect request headers. */
class DownloadRequestCapture {
    private val requests = object : LinkedHashMap<String, Pair<Long, DownloadMetadata>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, DownloadMetadata>>?) = size > 64
    }

    @Synchronized
    fun record(request: WebResourceRequest, url: String = request.url.toString()) {
        if (!shouldCapture(request, url)) return
        requests[url] = System.nanoTime() to DownloadMetadata(
            headers = request.requestHeaders.toMap(), method = request.method,
        )
    }

    @Synchronized
    fun take(url: String): DownloadMetadata? = requests.remove(url)?.let { (time, metadata) ->
        metadata.takeIf { System.nanoTime() - time < 60_000_000_000 }
    }

    private companion object {
        /**
         * Avoids cloning header maps for static subresources (images, scripts, stylesheets,
         * fonts, JSON) that cannot trigger `WebView.DownloadListener`, while keeping all
         * main-frame navigations and download-capable iframe/document requests.
         */
        fun shouldCapture(request: WebResourceRequest, url: String): Boolean {
            if (!url.startsWith("http://") && !url.startsWith("https://")) return false
            if (request.isForMainFrame) return true
            val headers = request.requestHeaders
            for ((name, value) in headers) {
                if (name.equals("Accept", ignoreCase = true)) {
                    if (value.startsWith("image/") ||
                        value.startsWith("text/css") ||
                        value.startsWith("font/") ||
                        value.startsWith("application/javascript") ||
                        value.startsWith("text/javascript") ||
                        value.startsWith("application/json")
                    ) {
                        return false
                    }
                    break
                }
            }
            return true
        }
    }
}
