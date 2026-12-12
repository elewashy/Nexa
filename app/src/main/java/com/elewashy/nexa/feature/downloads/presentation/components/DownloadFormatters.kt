package com.elewashy.nexa.feature.downloads.presentation.components

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import com.elewashy.nexa.R
import com.elewashy.nexa.core.format.LocalizedFormatters
import com.elewashy.nexa.feature.downloads.domain.model.DownloadFileClassifier
import com.elewashy.nexa.feature.downloads.domain.model.DownloadFilterCategory
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.elewashy.nexa.ui.icons.Android
import com.elewashy.nexa.ui.icons.AudioFile
import com.elewashy.nexa.ui.icons.Description
import com.elewashy.nexa.ui.icons.FolderZip
import com.elewashy.nexa.ui.icons.Image
import com.elewashy.nexa.ui.icons.InsertDriveFile
import com.elewashy.nexa.ui.icons.VideoFile

object DownloadFormatters {

    fun formatActiveStatusPrimary(context: Context, item: DownloadItem): String = when (item.status) {
        DownloadStatus.DOWNLOADING -> {
            val parts = buildList {
                val speed = LocalizedFormatters.speed(context, item.downloadSpeedBytesPerSecond)
                if (speed.isNotEmpty()) add(speed)
                val eta = LocalizedFormatters.eta(context, item.etaSeconds)
                if (eta.isNotEmpty()) add(eta)
            }
            parts.joinToString(" · ").ifEmpty { context.getString(R.string.starting) }
        }
        DownloadStatus.PAUSED -> context.getString(R.string.paused)
        DownloadStatus.PENDING -> context.getString(R.string.waiting)
        DownloadStatus.MISSING -> context.getString(R.string.downloaded_file_missing)
        DownloadStatus.FAILED -> context.getString(downloadErrorMessageResource(item.errorMessage))
        else -> ""
    }

    fun formatActiveStatusSecondary(context: Context, item: DownloadItem): String {
        if (item.status == DownloadStatus.FAILED || item.status == DownloadStatus.MISSING) return ""
        val progress = LocalizedFormatters.percent(context, item.progress)
        return if (item.totalBytes > 0) {
            "$progress · ${LocalizedFormatters.progressSize(context, item.downloadedBytes, item.totalBytes)}"
        } else {
            progress
        }
    }

    fun formatCompletedDownloadStatus(context: Context, item: DownloadItem): String = when (item.status) {
        DownloadStatus.COMPLETED -> {
            if (item.totalBytes > 0) {
                LocalizedFormatters.fileSize(context, item.totalBytes)
            } else {
                context.getString(R.string.completed)
            }
        }
        DownloadStatus.MISSING -> context.getString(R.string.downloaded_file_missing)
        DownloadStatus.FAILED -> context.getString(downloadErrorMessageResource(item.errorMessage))
        DownloadStatus.CANCELLED -> context.getString(R.string.cancelled)
        else -> ""
    }

    private enum class FileType { VIDEO, AUDIO, IMAGE, APK, DOCUMENT, ARCHIVE, GENERIC }

    private fun resolveFileType(item: DownloadItem): FileType = when (DownloadFileClassifier.category(item)) {
        DownloadFilterCategory.Videos -> FileType.VIDEO
        DownloadFilterCategory.Audio -> FileType.AUDIO
        DownloadFilterCategory.Images -> FileType.IMAGE
        DownloadFilterCategory.Apk -> FileType.APK
        DownloadFilterCategory.Pdf -> FileType.DOCUMENT
        DownloadFilterCategory.Archives -> FileType.ARCHIVE
        DownloadFilterCategory.Other -> {
            val mime = item.mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            val ext = item.fileName.substringAfterLast('.', "").lowercase()
            if (mime in DOCUMENT_MIMES || ext in DOCUMENT_EXTS) FileType.DOCUMENT else FileType.GENERIC
        }
    }

    fun isVideo(item: DownloadItem): Boolean = DownloadFileClassifier.category(item) == DownloadFilterCategory.Videos

    fun fileTypeIcon(item: DownloadItem): ImageVector = when (resolveFileType(item)) {
        FileType.VIDEO -> VideoFile
        FileType.AUDIO -> AudioFile
        FileType.IMAGE -> Image
        FileType.APK -> Android
        FileType.DOCUMENT -> Description
        FileType.ARCHIVE -> FolderZip
        FileType.GENERIC -> InsertDriveFile
    }

    fun fileTypeIconTint(item: DownloadItem, accentColor: Color): Color = when (resolveFileType(item)) {
        FileType.VIDEO -> Color(0xFF5E81F4)
        FileType.AUDIO -> Color(0xFFFF6B6B)
        FileType.IMAGE -> Color(0xFF34C759)
        FileType.APK -> Color(0xFF64B5F6)
        FileType.DOCUMENT -> Color(0xFFFFB74D)
        FileType.ARCHIVE -> Color(0xFFAB47BC)
        FileType.GENERIC -> accentColor
    }

    fun statusTint(status: DownloadStatus, accentColor: Color): Color = when (status) {
        DownloadStatus.FAILED -> Color(0xFFFF3B30)
        DownloadStatus.CANCELLED -> Color(0xFF8E8E93)
        DownloadStatus.COMPLETED -> Color(0xFF34C759)
        else -> accentColor
    }

    fun isActiveStatus(status: DownloadStatus): Boolean = status in ACTIVE_STATUSES

    private val DOCUMENT_EXTS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv")
    private val DOCUMENT_MIMES = setOf(
        "application/pdf",
        "application/msword",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.ms-excel",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "text/plain",
        "text/html",
    )
    private val ACTIVE_STATUSES = setOf(
        DownloadStatus.DOWNLOADING,
        DownloadStatus.PAUSED,
        DownloadStatus.PENDING,
        DownloadStatus.FAILED,
        DownloadStatus.MISSING,
    )
}
