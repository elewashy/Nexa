package com.elewashy.nexa.feature.update.presentation

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elewashy.nexa.R
import com.elewashy.nexa.core.common.IoDispatcher
import com.elewashy.nexa.core.storage.AppPreferences
import com.elewashy.nexa.feature.update.data.UpdateApkDownloader
import com.elewashy.nexa.feature.update.data.UpdateMetadataException
import com.elewashy.nexa.feature.update.data.UpdateRepository
import com.elewashy.nexa.feature.update.data.UpdateVerificationException
import com.elewashy.nexa.feature.update.domain.AppUpdateRepository
import com.elewashy.nexa.feature.update.domain.model.ReleaseInfo
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

@HiltViewModel
class UpdateViewModel @Inject constructor(
    @param:ApplicationContext private val appContext: Context,
    private val appUpdateRepository: AppUpdateRepository,
    private val updateRepository: UpdateRepository,
    private val appPreferences: AppPreferences,
    private val downloader: UpdateApkDownloader,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    var downloadedSize by mutableLongStateOf(0L)
        private set

    var totalSize by mutableLongStateOf(0L)
        private set

    val downloadProgress by derivedStateOf {
        if (downloadedSize == 0L || totalSize == 0L) 0f
        else (downloadedSize.toFloat() / totalSize.toFloat()).coerceIn(0f, 1f)
    }

    var state by mutableStateOf(State.CAN_DOWNLOAD)
        private set

    var releaseInfo by mutableStateOf<ReleaseInfo?>(null)
        private set

    var errorMessage by mutableStateOf<String?>(null)
        private set

    var changelogsState by mutableStateOf<ChangelogsUiState>(ChangelogsUiState.Loading)
        private set

    private var downloadJob: Job? = null
    private var cleanupJob: Job? = null
    private var initialized = false
    private var requestedAsset: String? = null

    fun load(assetName: String?) {
        if (initialized) return
        initialized = true
        requestedAsset = assetName
        fetchUpdate()
        loadChangelogs()
    }

    private fun fetchUpdate() {
        state = State.CAN_DOWNLOAD
        errorMessage = null
        viewModelScope.launch {
            try {
                val release = appUpdateRepository.getUpdateOrNull(assetName = requestedAsset)
                    ?: throw Exception(appContext.getString(R.string.app_up_to_date))
                releaseInfo = release

                val readyToInstall = withContext(ioDispatcher) {
                    downloader.cleanOrphanFiles(release)
                    downloader.verifyStoredUpdate(release)
                }
                state = if (readyToInstall) State.CAN_INSTALL else State.CAN_DOWNLOAD
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to fetch update info", e)
                state = State.FAILED
                errorMessage = e.message
            }
        }
    }

    private fun loadChangelogs() {
        viewModelScope.launch {
            changelogsState = ChangelogsUiState.Loading
            changelogsState = try {
                val includePrereleases = appPreferences.settings.first().includePreReleaseUpdates
                ChangelogsUiState.Loaded(updateRepository.getReleases(includePrereleases))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load changelogs", e)
                ChangelogsUiState.Error(e.message)
            }
        }
    }

    fun downloadUpdate() {
        val release = releaseInfo ?: return
        if (state == State.DOWNLOADING || downloadJob?.isActive == true) return

        state = State.DOWNLOADING
        errorMessage = null
        downloadedSize = 0L
        totalSize = release.fileSize.takeIf { it > 0 } ?: 0L

        downloadJob = viewModelScope.launch {
            try {
                cleanupJob?.join()
                withContext(ioDispatcher) {
                    downloader.downloadAndVerify(release) { downloaded, total ->
                        downloadedSize = downloaded
                        if (total > 0L) totalSize = total
                    }
                }
                currentCoroutineContext().ensureActive()
                state = State.CAN_INSTALL
            } catch (e: CancellationException) {
                throw e
            } catch (e: UpdateVerificationException) {
                Log.e(TAG, "Update verification failed", e)
                withContext(ioDispatcher) { downloader.deleteAllFiles(release) }
                state = State.FAILED
                errorMessage = e.message
            } catch (e: UpdateMetadataException) {
                Log.e(TAG, "Failed to write update metadata", e)
                state = State.FAILED
                errorMessage = appContext.getString(R.string.download_update_failed)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to download update", e)
                if (!currentCoroutineContext().isActive) return@launch
                withContext(ioDispatcher) { downloader.deleteFinalizedFiles(release) }
                state = State.FAILED
                errorMessage = appContext.getString(R.string.download_update_failed)
            }
        }
    }

    fun retryDownload() {
        if (releaseInfo == null) fetchUpdate() else downloadUpdate()
    }

    fun cancelUpdate() {
        val job = downloadJob
        val release = releaseInfo
        job?.cancel()
        downloader.cancelActiveCall()

        downloadedSize = 0L
        totalSize = 0L
        state = State.CAN_DOWNLOAD

        val previousCleanup = cleanupJob
        cleanupJob = viewModelScope.launch(ioDispatcher) {
            previousCleanup?.join()
            job?.join()
            release?.let(downloader::deleteFinalizedFiles)
        }
    }

    fun getDownloadedApkFile(): File? {
        val release = releaseInfo ?: return null
        val file = downloader.apkFile(release)
        return if (state == State.CAN_INSTALL && file.exists() && file.length() > 0) file else null
    }

    override fun onCleared() {
        downloadJob?.cancel()
        downloader.cancelActiveCall()
    }

    enum class State(@param:StringRes val title: Int) {
        CAN_DOWNLOAD(R.string.update_available),
        DOWNLOADING(R.string.downloading_update),
        CAN_INSTALL(R.string.ready_to_install_update),
        FAILED(R.string.update_failed),
    }

    private companion object {
        const val TAG = "UpdateViewModel"
    }
}
