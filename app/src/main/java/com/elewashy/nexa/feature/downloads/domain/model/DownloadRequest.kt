package com.elewashy.nexa.feature.downloads.domain.model

data class DownloadRequest(
    val url: String,
    val fileName: String,
    val mimeType: String?,
    val userAgent: String?,
    val referer: String?,
    val origin: String?,
    val cookies: String?,
    val source: String,
    val forceExtension: String? = null,
    val metadata: DownloadMetadata = DownloadMetadata(),
)
