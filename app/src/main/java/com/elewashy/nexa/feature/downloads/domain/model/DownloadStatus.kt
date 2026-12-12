package com.elewashy.nexa.feature.downloads.domain.model

enum class DownloadStatus {
    PENDING,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED,
    MISSING,
}
