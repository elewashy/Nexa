package com.elewashy.nexa.feature.downloads.data.notification

import android.app.Notification
import android.app.Service
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.elewashy.nexa.R
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
class DownloadNotificationManagerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val system = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val renderer = DownloadNotificationManager(context)

    private fun item(id: Long, status: DownloadStatus) = DownloadItem(
        id, "https://example.com/$id", "$id.bin", "${context.filesDir}/$id.bin", status = status,
    )

    private val children get() = system.activeNotifications.filter { it.tag != null }

    @Test fun `restoration updates visible children and respects dismissal across new downloads`() {
        val visible = item(1, DownloadStatus.COMPLETED)
        val dismissed = item(2, DownloadStatus.FAILED)
        val historical = item(3, DownloadStatus.MISSING)
        renderer.renderChild(visible)
        renderer.renderChild(dismissed)
        val dismissedChild = children.single { it.notification.extras.getString(Notification.EXTRA_TITLE) == dismissed.fileName }
        system.cancel(dismissedChild.tag, dismissedChild.id)
        visible.status = DownloadStatus.MISSING
        val restored = DownloadNotificationManager(context)
        restored.syncNotifications(listOf(visible, dismissed, historical).associateBy { it.id })
        val missing = children.single()
        assertEquals(context.getString(R.string.download_again), missing.notification.actions.first().title)
        restored.renderChild(item(4, DownloadStatus.PENDING))
        assertEquals(2, children.size)
        restored.renderChild(visible.copy(status = DownloadStatus.DOWNLOADING))
        assertEquals(2, children.size)
        val retry = children.single { it.key == missing.key }
        assertEquals(context.getString(R.string.pause), retry.notification.actions.first().title)
    }

    class HostService : Service() {
        override fun onBind(intent: Intent?) = null
    }

    @Test fun `foreground summary demotes after pause and disappears with the last child`() {
        val host = Robolectric.buildService(HostService::class.java).create()
        try {
            val active = item(7, DownloadStatus.DOWNLOADING)
            assertTrue(renderer.ensureForegroundForActiveWork(host.get()))
            renderer.renderChild(active)
            assertTrue(system.activeNotifications.single { it.tag == null }.isOngoing)
            renderer.renderChild(active.copy(status = DownloadStatus.PAUSED))
            renderer.detachService()
            assertFalse(system.activeNotifications.single { it.tag == null }.isOngoing)
            assertEquals(context.getString(R.string.resume), children.single().notification.actions.first().title)
            renderer.cancelNotification(active.id)
            renderer.updateSummary()
            assertTrue(system.activeNotifications.isEmpty())
        } finally {
            host.destroy()
        }
    }

    @Test fun `legacy visible child migrates in place and orphan is removed`() {
        val record = item(17, DownloadStatus.FAILED)
        renderer.renderChild(record)
        val oldNotification = children.single().notification
        renderer.cancelNotification(record.id)
        system.notify(17, oldNotification)
        system.notify(18, oldNotification)
        renderer.syncNotifications(mapOf(record.id to record))
        assertEquals(1, children.size)
        assertFalse(system.activeNotifications.any { it.id == 17 || it.id == 18 })
    }

    @Test fun `concurrent transfers keep independent keys and actions through failure retry and cancellation`() {
        val first = item(1, DownloadStatus.FAILED)
        val second = item(1L shl 32, DownloadStatus.FAILED) // Same Long.hashCode().
        renderer.renderChild(first)
        renderer.renderChild(second)
        val failed = children.single { it.notification.extras.getString(Notification.EXTRA_TITLE) == first.fileName }
        val other = children.single { it.key != failed.key }
        assertNotEquals(other.notification.actions.first().actionIntent, failed.notification.actions.first().actionIntent)
        assertEquals(context.getString(R.string.retry), failed.notification.actions.first().title)
        for (status in listOf(DownloadStatus.PENDING, DownloadStatus.DOWNLOADING, DownloadStatus.PAUSED, DownloadStatus.COMPLETED)) {
            renderer.renderChild(first.copy(status = status))
            assertEquals(setOf(failed.key, other.key), children.map { it.key }.toSet())
            assertEquals(status == DownloadStatus.PENDING || status == DownloadStatus.DOWNLOADING, children.single { it.key == failed.key }.isOngoing)
        }
        renderer.renderChild(first.copy(status = DownloadStatus.CANCELLED))
        renderer.updateSummary()
        assertEquals(other.key, children.single().key)
        renderer.cancelNotification(second.id)
        renderer.updateSummary()
        assertTrue(system.activeNotifications.isEmpty())
    }
}
