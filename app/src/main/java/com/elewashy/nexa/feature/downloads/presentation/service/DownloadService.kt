package com.elewashy.nexa.feature.downloads.presentation.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.elewashy.nexa.core.common.ApplicationScope
import com.elewashy.nexa.feature.downloads.data.DownloadRepository
import com.elewashy.nexa.feature.downloads.domain.model.DownloadMetadata
import com.elewashy.nexa.feature.downloads.domain.model.DownloadRequest
import com.google.gson.Gson
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Thin foreground-service shell that routes download intents to [DownloadRepository]. */
@AndroidEntryPoint
class DownloadService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    @Inject lateinit var repository: DownloadRepository
    @Inject @ApplicationScope lateinit var appScope: CoroutineScope

    companion object {
        private const val TAG = "DownloadService"
        private val metadataGson = Gson()

        const val ACTION_START_DOWNLOAD = "com.elewashy.nexa.ACTION_START_DOWNLOAD"
        const val ACTION_PAUSE_DOWNLOAD = "com.elewashy.nexa.ACTION_PAUSE_DOWNLOAD"
        const val ACTION_RESUME_DOWNLOAD = "com.elewashy.nexa.ACTION_RESUME_DOWNLOAD"
        const val ACTION_CANCEL_DOWNLOAD = "com.elewashy.nexa.ACTION_CANCEL_DOWNLOAD"
        const val ACTION_RETRY_DOWNLOAD = "com.elewashy.nexa.ACTION_RETRY_DOWNLOAD"
        const val ACTION_OPEN_DOWNLOADS = "com.elewashy.nexa.ACTION_OPEN_DOWNLOADS"

        const val EXTRA_URL = "extra_url"
        const val EXTRA_FILE_NAME = "extra_file_name"
        const val EXTRA_MIME_TYPE = "extra_mime_type"
        const val EXTRA_USER_AGENT = "extra_user_agent"
        const val EXTRA_REFERER = "extra_referer"
        const val EXTRA_ORIGIN = "extra_origin"
        const val EXTRA_COOKIES = "extra_cookies"
        const val EXTRA_DOWNLOAD_ID = "extra_download_id"
        const val EXTRA_SOURCE = "extra_source"
        const val EXTRA_FORCE_EXTENSION = "extra_force_extension"
        const val EXTRA_METADATA = "extra_request_metadata"

        fun createStartIntent(
            context: Context,
            url: String,
            fileName: String,
            mimeType: String?,
            userAgent: String?,
            referer: String?,
            origin: String?,
            cookies: String?,
            source: String,
            forceExtension: String? = null,
            metadata: DownloadMetadata = DownloadMetadata(),
        ): Intent = Intent(context, DownloadService::class.java).apply {
            action = ACTION_START_DOWNLOAD
            putExtra(EXTRA_URL, url)
            putExtra(EXTRA_FILE_NAME, fileName)
            putExtra(EXTRA_MIME_TYPE, mimeType)
            putExtra(EXTRA_USER_AGENT, userAgent)
            putExtra(EXTRA_REFERER, referer)
            putExtra(EXTRA_ORIGIN, origin)
            putExtra(EXTRA_COOKIES, cookies)
            putExtra(EXTRA_SOURCE, source)
            putExtra(EXTRA_FORCE_EXTENSION, forceExtension)
            putExtra(EXTRA_METADATA, metadataGson.toJson(metadata))
        }

        fun createControlIntent(context: Context, action: String, downloadId: Long): Intent =
            Intent(context, DownloadService::class.java).apply {
                this.action = action
                putExtra(EXTRA_DOWNLOAD_ID, downloadId)
            }
    }

    private var attached = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!repository.attachService(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        attached = true
        if (intent == null) {
            repository.stopServiceIfIdle()
            return START_STICKY
        }
        when (intent.action) {
            ACTION_START_DOWNLOAD -> handleStartDownload(intent)
            ACTION_PAUSE_DOWNLOAD -> handleControlIntent(intent, Control.PAUSE)
            ACTION_RESUME_DOWNLOAD -> handleControlIntent(intent, Control.RESUME)
            ACTION_CANCEL_DOWNLOAD -> handleControlIntent(intent, Control.CANCEL)
            ACTION_RETRY_DOWNLOAD -> handleControlIntent(intent, Control.RETRY)
            else -> repository.stopServiceIfIdle()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (attached) repository.detachService()
        super.onDestroy()
    }

    // Android 15+ dataSync FGS 6-hour quota exhausted: pause active downloads and leave foreground promptly.
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "dataSync FGS quota exhausted (startId=$startId) — pausing downloads")
        repository.handleForegroundTimeout()
        stopSelf()
    }

    private enum class Control { PAUSE, RESUME, CANCEL, RETRY }

    private fun handleStartDownload(intent: Intent) {
        val url = intent.getStringExtra(EXTRA_URL) ?: run {
            repository.stopServiceIfIdle()
            return
        }
        val request = DownloadRequest(
            url = url,
            fileName = intent.getStringExtra(EXTRA_FILE_NAME)
                ?: "download_${System.currentTimeMillis()}",
            mimeType = intent.getStringExtra(EXTRA_MIME_TYPE),
            userAgent = intent.getStringExtra(EXTRA_USER_AGENT),
            referer = intent.getStringExtra(EXTRA_REFERER),
            origin = intent.getStringExtra(EXTRA_ORIGIN),
            cookies = intent.getStringExtra(EXTRA_COOKIES),
            source = intent.getStringExtra(EXTRA_SOURCE) ?: "UNKNOWN",
            forceExtension = intent.getStringExtra(EXTRA_FORCE_EXTENSION),
            metadata = intent.getStringExtra(EXTRA_METADATA)?.let {
                runCatching { metadataGson.fromJson(it, DownloadMetadata::class.java) }.getOrNull()
            } ?: DownloadMetadata(),
        )
        appScope.launch(Dispatchers.Main.immediate) { repository.start(request) }
    }

    private fun handleControlIntent(intent: Intent, control: Control) {
        val id = intent.getLongExtra(EXTRA_DOWNLOAD_ID, -1L)
        if (id == -1L) {
            repository.stopServiceIfIdle()
            return
        }
        appScope.launch(Dispatchers.Main.immediate) {
            when (control) {
                Control.PAUSE -> repository.pause(id)
                Control.RESUME, Control.RETRY -> repository.resume(id)
                Control.CANCEL -> repository.cancel(id)
            }
        }
    }
}
