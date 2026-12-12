package com.elewashy.nexa.feature.browser.presentation.webview

import android.content.Context
import com.elewashy.nexa.feature.downloads.data.filename.FileNameResolver
import com.elewashy.nexa.feature.downloads.domain.model.DownloadMetadata
import android.webkit.CookieManager
import com.elewashy.nexa.ui.components.common.AppMessages
import androidx.core.net.toUri
import com.elewashy.nexa.R
import com.elewashy.nexa.feature.downloads.presentation.service.DownloadService

/**
 * DownloadHandler — Centralizes download-start logic.
 *
 * Converts a URL + metadata into a [DownloadService] intent and starts the
 * service.  All callers (WebView download listener, auto-download trigger)
 * go through the same path, eliminating duplication.
 */
data class StartedDownload(
    val url: String,
    val startedAt: Long,
)

object DownloadHandler {

    /** Source tag for normal browser downloads. */
    const val SOURCE_BROWSER = "BROWSER"

    fun startDownload(
        context: Context,
        url: String,
        mimeType: String?,
        contentDisposition: String? = null,
        userAgent: String,
        cookieManager: CookieManager = CookieManager.getInstance(),
        source: String = SOURCE_BROWSER,
        onDownloadStarted: ((StartedDownload) -> Unit)? = null,
        metadata: DownloadMetadata = DownloadMetadata(),
        capturedCookies: String? = null,
    ) {
        try {
            // Do NOT decode the URL. OkHttp expects the raw encoded URL.
            // Decoding can break signatures (e.g. '+' becoming ' ').
            val finalUrl = url
            val downloadUri = finalUrl.toUri()
            val scheme = downloadUri.scheme?.lowercase()
            if (scheme == "blob") {
                // blob: payloads need a blob reader that isn't wired up yet;
                // say so instead of claiming the link is invalid.
                AppMessages.show(context.getString(R.string.file_type_not_downloadable))
                return
            }
            if (scheme != "http" && scheme != "https" || downloadUri.host.isNullOrBlank()) {
                AppMessages.show(context.getString(R.string.invalid_link))
                return
            }

            if (metadata.method != "GET") {
                AppMessages.show(context.getString(R.string.file_type_not_downloadable))
                return
            }
            val initialFileName = FileNameResolver.fromSource(finalUrl, contentDisposition)
            val startedAt = System.currentTimeMillis()
            val cookies = capturedCookies ?: cookieManager.getCookie(finalUrl)
            fun header(name: String) = metadata.headers.entries.firstOrNull { it.key.equals(name, true) }?.value
            val origin = header("Origin")
            val referer = header("Referer")

            val intent = DownloadService.createStartIntent(
                context = context,
                url = finalUrl,
                fileName = initialFileName,
                mimeType = mimeType,
                userAgent = userAgent,
                referer = referer,
                origin = origin,
                cookies = cookies,
                source = source,
                metadata = metadata,
            )
            context.startForegroundService(intent)

            if (onDownloadStarted != null) {
                onDownloadStarted(StartedDownload(finalUrl, startedAt))
            } else {
                AppMessages.show(context.getString(R.string.download_starting))
            }
        } catch (e: Exception) {
            AppMessages.show(context.getString(R.string.error_starting_download, e.message.orEmpty()))
        }
    }
}
