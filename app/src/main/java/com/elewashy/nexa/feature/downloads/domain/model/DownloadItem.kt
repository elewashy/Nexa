package com.elewashy.nexa.feature.downloads.domain.model

data class DownloadItem(
    val id: Long,
    val url: String,
    var fileName: String,
    var filePath: String,
    @Volatile var totalBytes: Long = -1,
    @Volatile var downloadedBytes: Long = 0,
    @Volatile var status: DownloadStatus = DownloadStatus.PENDING,
    val mimeType: String? = null,
    val userAgent: String? = null,
    val referer: String? = null,
    val origin: String? = null,
    val cookies: String? = null,
    val source: String = "UNKNOWN",
    val createdAt: Long = System.currentTimeMillis(),
    @Volatile var downloadSpeedBytesPerSecond: Long = 0,
    @Volatile var etaSeconds: Long = -1,
    @Volatile var wasWaitingForNetwork: Boolean = false,
    @Volatile var errorMessage: String? = null,
    @Volatile var metadata: DownloadMetadata = DownloadMetadata(),
) {
    val progress: Int
        get() = when {
            status == DownloadStatus.COMPLETED -> 100
            totalBytes > 0 -> (downloadedBytes.toDouble() / totalBytes * 100).toInt().coerceIn(0, 100)
            else -> 0
        }
}
