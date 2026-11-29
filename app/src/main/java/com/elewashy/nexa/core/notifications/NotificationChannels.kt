package com.elewashy.nexa.core.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import com.elewashy.nexa.R

object NotificationChannels {
    const val DOWNLOADS = "download_channel"
    const val ADBLOCK = "adblock_channel"
    const val YOUTUBE_CONVERSION = "youtube_conversion"

    fun ensureDownloads(context: Context, manager: NotificationManager) = ensure(
        manager, DOWNLOADS, context.getString(R.string.download_notification_channel_name),
        NotificationManager.IMPORTANCE_LOW, context.getString(R.string.download_notification_channel_description),
        showBadge = false,
    )

    fun ensure(
        notificationManager: NotificationManager,
        id: String,
        name: String,
        importance: Int,
        description: String,
        showBadge: Boolean = true
    ) {
        val channel = NotificationChannel(id, name, importance).apply {
            this.description = description
            setShowBadge(showBadge)
            enableLights(false)
            enableVibration(false)
        }
        notificationManager.createNotificationChannel(channel)
    }
}

/** Losing notification permission must never fail the underlying operation. */
internal fun NotificationManager.postNotification(tag: String?, id: Int, notification: Notification) {
    try {
        notify(tag, id, notification)
    } catch (e: SecurityException) {
        Log.w("Notifications", "Notification permission denied", e)
    }
}
