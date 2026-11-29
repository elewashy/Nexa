package com.elewashy.nexa.feature.downloads.data.notification

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.core.app.ServiceCompat
import com.elewashy.nexa.R
import com.elewashy.nexa.core.files.DownloadedFileIntents
import com.elewashy.nexa.core.format.LocalizedFormatters
import com.elewashy.nexa.core.notifications.postNotification
import com.elewashy.nexa.core.notifications.NotificationChannels
import com.elewashy.nexa.feature.browser.presentation.MainActivity
import com.elewashy.nexa.feature.downloads.presentation.components.downloadErrorMessageResource
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.elewashy.nexa.feature.downloads.presentation.service.DownloadService
import java.io.File

/**
 * Single renderer for all download notifications.
 *
 * Android identifies children by (tag, id). The tag carries the full Room primary key.
 * All methods run on the main thread. Only foreground promotion needs a live service.
 */
class DownloadNotificationManager(private val context: Context) {
    private companion object {
        const val TAG = "DlNotifManager"
        const val CHANNEL_ID = NotificationChannels.DOWNLOADS
        const val SUMMARY_ID = 999999
        const val CHILD_ID = 1
        const val GROUP_KEY = "com.elewashy.nexa.DOWNLOADS"
        const val TAG_PREFIX = "download:"
    }

    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private var foregroundService: Service? = null

    val isForeground: Boolean get() = foregroundService != null

    init {
        NotificationChannels.ensureDownloads(context, notificationManager)
    }

    fun areNotificationsEnabled(): Boolean = notificationManager.areNotificationsEnabled() &&
        notificationManager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE

    fun ensureForegroundForActiveWork(service: Service): Boolean {
        if (foregroundService === service) return true
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            ServiceCompat.startForeground(service, SUMMARY_ID, buildGroupSummary(true), type)
            foregroundService = service
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Cannot enter foreground", e)
            false
        }
    }

    fun detachService() {
        val service = foregroundService ?: return
        service.stopForeground(Service.STOP_FOREGROUND_DETACH)
        foregroundService = null
        updateSummary()
    }

    /** Restore only children still in the shade, including untagged children from older releases. */
    fun syncNotifications(items: Map<Long, DownloadItem>) {
        val children = notificationManager.activeNotifications.filter {
            it.notification.group == GROUP_KEY && it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
        }
        // Older versions folded Long keys into an Int. Only migrate unambiguous matches.
        val legacyItems by lazy { items.values.groupBy { legacyNotificationId(it.id) } }
        for (child in children) {
            val tag = child.tag
            val item = if (tag == null) {
                legacyItems[child.id]?.singleOrNull()
            } else {
                tag.removePrefix(TAG_PREFIX).toLongOrNull()?.let(items::get)
            }
            if (item != null) renderChild(item)
            if (tag == null || item == null) notificationManager.cancel(tag, child.id)
        }
        updateSummary()
    }

    private fun legacyNotificationId(id: Long): Int {
        if (id in 1 until Int.MAX_VALUE && id.toInt() != SUMMARY_ID) return id.toInt()
        val base = 1_000_000
        return base + ((id.hashCode() and Int.MAX_VALUE) % (Int.MAX_VALUE - base - 1))
    }

    fun cancelNotification(itemId: Long) {
        notificationManager.cancel("$TAG_PREFIX$itemId", CHILD_ID)
    }

    fun updateIfVisible(item: DownloadItem) {
        if (notificationManager.activeNotifications.any { it.tag == "$TAG_PREFIX${item.id}" }) renderChild(item)
    }

    fun renderChild(item: DownloadItem) {
        val notification = when (item.status) {
            DownloadStatus.PENDING -> buildPending(item)
            DownloadStatus.DOWNLOADING -> buildDownloading(item)
            DownloadStatus.PAUSED -> buildPaused(item)
            DownloadStatus.FAILED, DownloadStatus.MISSING -> buildRetryable(item)
            DownloadStatus.COMPLETED -> buildCompleted(item)
            DownloadStatus.CANCELLED -> return cancelNotification(item.id)
        }
        notificationManager.postNotification("$TAG_PREFIX${item.id}", CHILD_ID, notification)
    }

    fun updateSummary() {
        if (foregroundService != null) return // startForeground owns the ongoing summary.
        val group = notificationManager.activeNotifications.filter { it.notification.group == GROUP_KEY }
        val summary = group.firstOrNull { it.id == SUMMARY_ID && it.tag == null }
        if (group.none { it.tag?.startsWith(TAG_PREFIX) == true }) {
            if (summary != null) notificationManager.cancel(SUMMARY_ID)
        } else if (summary == null || summary.isOngoing) {
            notificationManager.postNotification(null, SUMMARY_ID, buildGroupSummary(false))
        }
    }

    private fun buildDownloading(item: DownloadItem): Notification {
        val progress = item.progress
        val totalSize = if (item.totalBytes > 0) LocalizedFormatters.fileSize(context, item.totalBytes) else context.getString(R.string.unknown)
        val downloadedSize = LocalizedFormatters.fileSize(context, item.downloadedBytes)
        val speed = LocalizedFormatters.speed(context, item.downloadSpeedBytesPerSecond)
        val base = context.getString(R.string.download_progress_size, downloadedSize, totalSize)
        val text = if (speed.isNotEmpty()) "$base  $speed" else base

        return baseBuilder(item, R.drawable.ic_stat_download)
            .setContentText(text)
            .setSubText(formatNotificationEta(item))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setProgress(100, progress, item.totalBytes <= 0)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSortKey(getSortKey(DownloadStatus.DOWNLOADING))
            .addAction(
                R.drawable.ic_stat_pause,
                context.getString(R.string.pause),
                controlPendingIntent(DownloadService.ACTION_PAUSE_DOWNLOAD, item.id)
            )
            .addAction(
                R.drawable.ic_stat_cancel,
                context.getString(R.string.cancel),
                controlPendingIntent(DownloadService.ACTION_CANCEL_DOWNLOAD, item.id)
            )
            .build()
    }

    private fun buildPending(item: DownloadItem): Notification =
        baseBuilder(item, R.drawable.ic_stat_download)
            .setContentText(context.getString(R.string.waiting))
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSortKey(getSortKey(DownloadStatus.PENDING))
            .addAction(
                R.drawable.ic_stat_cancel,
                context.getString(R.string.cancel),
                controlPendingIntent(DownloadService.ACTION_CANCEL_DOWNLOAD, item.id)
            )
            .build()

    private fun buildPaused(item: DownloadItem): Notification {
        val text = if (item.wasWaitingForNetwork) {
            context.getString(R.string.waiting_for_connection)
        } else {
            context.getString(R.string.paused_progress, item.progress)
        }
        val builder = baseBuilder(item, R.drawable.ic_stat_pause)
            .setContentText(text)
            .setProgress(100, item.progress, false)
            .setOngoing(item.wasWaitingForNetwork)
            .setSilent(!item.wasWaitingForNetwork)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSortKey(getSortKey(DownloadStatus.PAUSED))
            .addAction(
                R.drawable.ic_stat_resume,
                context.getString(R.string.resume),
                controlPendingIntent(DownloadService.ACTION_RESUME_DOWNLOAD, item.id)
            )
            .addAction(
                R.drawable.ic_stat_cancel,
                context.getString(R.string.cancel),
                controlPendingIntent(DownloadService.ACTION_CANCEL_DOWNLOAD, item.id)
            )
        if (item.wasWaitingForNetwork) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.download_waiting_network_details)))
        }
        return builder.build()
    }

    private fun buildCompleted(item: DownloadItem): Notification {
        val file = File(item.filePath)
        val viewIntent = try {
            DownloadedFileIntents.createViewIntent(context, file, item.mimeType)
        } catch (_: IllegalArgumentException) {
            Intent(context, MainActivity::class.java).apply {
                action = DownloadService.ACTION_OPEN_DOWNLOADS
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val size = LocalizedFormatters.fileSize(context, item.totalBytes)
        return baseBuilder(item, R.drawable.ic_stat_check)
            .setContentText(context.getString(R.string.download_complete_size, size))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(PendingIntent.getActivity(context, 0, viewIntent, pendingIntentFlags()))
            .setAutoCancel(true)
            .setSortKey(getSortKey(DownloadStatus.COMPLETED))
            .build()
    }

    private fun buildRetryable(item: DownloadItem): Notification {
        val missing = item.status == DownloadStatus.MISSING
        val errorResource = downloadErrorMessageResource(item.errorMessage)
        val text = when {
            missing -> context.getString(R.string.downloaded_file_missing)
            errorResource != R.string.download_failed -> context.getString(errorResource)
            item.errorMessage != null -> item.errorMessage
            item.downloadedBytes > 0 -> context.getString(R.string.failed_progress, item.progress)
            else -> context.getString(R.string.download_failed)
        }
        return baseBuilder(item, R.drawable.ic_stat_error)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .setSortKey(getSortKey(DownloadStatus.FAILED))
            .addAction(
                R.drawable.ic_stat_resume,
                context.getString(if (missing) R.string.download_again else R.string.retry),
                controlPendingIntent(DownloadService.ACTION_RETRY_DOWNLOAD, item.id)
            )
            .addAction(
                R.drawable.ic_stat_cancel,
                context.getString(R.string.cancel),
                controlPendingIntent(DownloadService.ACTION_CANCEL_DOWNLOAD, item.id)
            )
            .build()
    }

    private fun baseBuilder(item: DownloadItem, icon: Int): NotificationCompat.Builder =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(item.fileName)
            .setShowWhen(true).setWhen(item.createdAt)
            .setContentIntent(activityPendingIntent())
            .setOnlyAlertOnce(true)
            .setGroup(GROUP_KEY)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)

    private fun buildGroupSummary(isOngoing: Boolean): Notification {
        val text = if (isOngoing) context.getString(R.string.downloads_in_progress) else context.getString(R.string.downloads)
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setShowWhen(false)
            .setGroup(GROUP_KEY)
            .setGroupSummary(true)
            .setContentIntent(activityPendingIntent())
            .setAutoCancel(!isOngoing)
            .setOngoing(isOngoing)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
    }

    private fun formatNotificationEta(item: DownloadItem): String? =
        if (item.status == DownloadStatus.DOWNLOADING && item.etaSeconds >= 0) {
            LocalizedFormatters.eta(context, item.etaSeconds)
        } else null

    private fun getSortKey(status: DownloadStatus): String = when (status) {
        DownloadStatus.DOWNLOADING -> "1_active"
        DownloadStatus.PENDING -> "2_pending"
        DownloadStatus.PAUSED -> "3_paused"
        DownloadStatus.COMPLETED -> "4_completed"
        DownloadStatus.FAILED -> "5_failed"
        else -> "9_other"
    }

    private fun pendingIntentFlags(): Int = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    private fun activityPendingIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = DownloadService.ACTION_OPEN_DOWNLOADS
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        return PendingIntent.getActivity(context, 0, intent, pendingIntentFlags())
    }

    private fun controlPendingIntent(action: String, downloadId: Long): PendingIntent =
        PendingIntent.getForegroundService(
            context,
            0,
            DownloadService.createControlIntent(context, action, downloadId).setData(
                "nexa://download/$downloadId".toUri()
            ),
            pendingIntentFlags()
        )
}
