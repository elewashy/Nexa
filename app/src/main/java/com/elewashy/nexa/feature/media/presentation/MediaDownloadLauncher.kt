package com.elewashy.nexa.feature.media.presentation

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import com.elewashy.nexa.R
import com.elewashy.nexa.core.notifications.NotificationChannels
import com.elewashy.nexa.core.notifications.postNotification
import com.elewashy.nexa.feature.downloads.domain.model.DownloadMetadata
import com.elewashy.nexa.feature.downloads.presentation.service.DownloadService
import com.elewashy.nexa.feature.media.data.platform.MediaExtractionSupport
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Starts foreground downloads for extracted media and manages conversion / FGS-fallback notifications.
 */
@Singleton
class MediaDownloadLauncher @Inject constructor(
    @param:ApplicationContext private val appContext: Context,
) {

    /**
     * Returns `true` when [DownloadService] started, or `false` when start failed (e.g. Android 12+
     * background FGS restriction) and a tap-to-download fallback notification was posted instead.
     */
    fun startDownload(
        url: String,
        fileName: String,
        mimeType: String,
        forceExtension: String?,
        referer: String?,
        metadata: DownloadMetadata = DownloadMetadata(),
    ): Boolean {
        val intent = DownloadService.createStartIntent(
            context = appContext,
            url = url,
            fileName = fileName,
            mimeType = mimeType,
            userAgent = MediaExtractionSupport.USER_AGENT_DESKTOP,
            referer = referer,
            origin = null,
            cookies = null,
            source = DOWNLOAD_SOURCE,
            forceExtension = forceExtension,
            metadata = metadata,
        )
        return try {
            appContext.startForegroundService(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForegroundService failed", e)
            postTapToDownloadNotification(intent, fileName)
            false
        }
    }

    fun showConversionNotification(conversionTag: String, quality: String) {
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureConversionChannel(manager)
        val notification = NotificationCompat.Builder(appContext, NotificationChannels.YOUTUBE_CONVERSION)
            .setSmallIcon(R.drawable.ic_stat_update)
            .setContentTitle(appContext.getString(R.string.converting_youtube_video))
            .setContentText(appContext.getString(R.string.converting_quality_message, quality))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .build()
        manager.postNotification(conversionTag, CONVERSION_NOTIFICATION_ID, notification)
    }

    fun cancelConversionNotification(conversionTag: String) {
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(conversionTag, CONVERSION_NOTIFICATION_ID)
    }

    fun showConversionFailedNotification(conversionTag: String, quality: String, error: String?) {
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureConversionChannel(manager)
        val notification = NotificationCompat.Builder(appContext, NotificationChannels.YOUTUBE_CONVERSION)
            .setSmallIcon(R.drawable.ic_stat_error)
            .setContentTitle(appContext.getString(R.string.conversion_failed))
            .setContentText(
                appContext.getString(
                    R.string.conversion_failed_message,
                    quality,
                    error ?: appContext.getString(R.string.unknown_error),
                ),
            )
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .build()
        manager.postNotification(conversionTag, CONVERSION_NOTIFICATION_ID, notification)
    }

    // Notification tap is an FGS-start exemption; launching DownloadService directly is intentional.
    @SuppressLint("LaunchActivityFromNotification")
    private fun postTapToDownloadNotification(startIntent: Intent, fileName: String) {
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!NotificationManagerCompat.from(appContext).areNotificationsEnabled()) {
            Log.w(TAG, "Cannot offer tap-to-download fallback — notifications are disabled")
            return
        }
        try {
            NotificationChannels.ensureDownloads(appContext, manager)
            val token = UUID.randomUUID().toString()
            startIntent.data = "nexa://shared-download/$token".toUri()
            val notification = NotificationCompat.Builder(appContext, NotificationChannels.DOWNLOADS)
                .setSmallIcon(R.drawable.ic_stat_download)
                .setContentTitle(fileName)
                .setContentText(appContext.getString(R.string.tap_to_start_download))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getForegroundService(
                        appContext,
                        0,
                        startIntent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                )
                .build()
            manager.postNotification("shared-download:$token", 1, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to post tap-to-download notification", e)
        }
    }

    private fun ensureConversionChannel(manager: NotificationManager) {
        NotificationChannels.ensure(
            notificationManager = manager,
            id = NotificationChannels.YOUTUBE_CONVERSION,
            name = appContext.getString(R.string.youtube_conversion_channel_name),
            importance = NotificationManager.IMPORTANCE_LOW,
            description = appContext.getString(R.string.youtube_conversion_channel_description),
            showBadge = false,
        )
    }

    private companion object {
        const val TAG = "MediaDownloadLauncher"
        const val DOWNLOAD_SOURCE = "SHARE_FROM_APP"
        const val CONVERSION_NOTIFICATION_ID = 9999
    }
}
