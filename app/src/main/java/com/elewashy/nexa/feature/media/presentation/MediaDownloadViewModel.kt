package com.elewashy.nexa.feature.media.presentation

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elewashy.nexa.R
import com.elewashy.nexa.core.common.ApplicationScope
import com.elewashy.nexa.core.common.IoDispatcher
import com.elewashy.nexa.core.common.MainDispatcher
import com.elewashy.nexa.core.format.LocalizedFormatters
import com.elewashy.nexa.feature.downloads.domain.model.DownloadMetadata
import com.elewashy.nexa.feature.media.data.MediaPlatformDetector
import com.elewashy.nexa.feature.media.data.VideoExtractorRepository
import com.elewashy.nexa.feature.media.domain.model.ExtractionError
import com.elewashy.nexa.feature.media.domain.model.MediaImage
import com.elewashy.nexa.feature.media.domain.model.MediaLabel
import com.elewashy.nexa.feature.media.domain.model.VideoQuality
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

data class MediaDownloadUiState(
    val sourceUrl: String? = null,
    val platform: String = "",
    val qualities: List<VideoQuality> = emptyList(),
    val images: List<MediaImage> = emptyList(),
    val selectedImageUrls: Set<String> = emptySet(),
    val isLoading: Boolean = false,
    val sizeLoading: Boolean = false,
    val showSheet: Boolean = false,
)

sealed interface MediaDownloadEvent {
    data class Close(val message: String? = null) : MediaDownloadEvent
}

@HiltViewModel
class MediaDownloadViewModel @Inject constructor(
    @param:ApplicationContext private val appContext: Context,
    private val videoExtractorRepository: VideoExtractorRepository,
    private val launcher: MediaDownloadLauncher,
    @param:ApplicationScope private val applicationScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:MainDispatcher private val mainDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val _uiState = MutableStateFlow(MediaDownloadUiState())
    val uiState: StateFlow<MediaDownloadUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<MediaDownloadEvent>(extraBufferCapacity = 1)
    val events: SharedFlow<MediaDownloadEvent> = _events.asSharedFlow()

    private val downloadStarted = AtomicBoolean(false)
    private var sessionJob: Job? = null

    /** Opens the sheet for the first URL in [text], starting a new extraction session. */
    fun handleUrl(text: String?) {
        val url = text?.let(MediaPlatformDetector::extractFirstUrl)
        if (url == null) {
            closeWithMessage(appContext.getString(R.string.no_url_found_in_shared_content))
            return
        }

        // A recreated host (e.g. locale change) re-delivers the same URL to this retained ViewModel.
        val current = _uiState.value
        if (current.sourceUrl == url && current.showSheet) return
        sessionJob?.cancel()
        downloadStarted.set(false)
        _uiState.value = MediaDownloadUiState(sourceUrl = url, isLoading = true, showSheet = true)
        sessionJob = viewModelScope.launch {
            val result = videoExtractorRepository.extract(url)
            if (!result.success || !result.hasMedia) {
                Log.w(TAG, "Extraction failed (${result.failure}): ${result.error}")
                closeWithMessage(failureMessage(result.failure))
                return@launch
            }

            val qualities = result.videos
                .map { (quality, videoUrl) -> parseVideoQuality(quality, videoUrl).copy(sourceKey = quality) }
                .sortedByDescending { it.getSortPriority() }

            _uiState.update {
                it.copy(
                    platform = result.platform ?: PLATFORM_DEFAULT,
                    qualities = qualities,
                    images = result.images,
                    selectedImageUrls = result.images.mapTo(LinkedHashSet()) { image -> image.url },
                    isLoading = false,
                    showSheet = true,
                )
            }

            fetchFileSizes(qualities, referer = url)
        }
    }

    fun onSheetDismissed() {
        sessionJob?.cancel()
        sessionJob = null
        _uiState.value = MediaDownloadUiState()
    }

    private fun failureMessage(failure: ExtractionError?): String = appContext.getString(
        when (failure) {
            ExtractionError.NETWORK -> R.string.share_error_network
            ExtractionError.UNSUPPORTED -> R.string.share_error_unsupported
            ExtractionError.NO_MEDIA, null -> R.string.share_error_no_media
        },
    )

    private suspend fun fetchFileSizes(qualities: List<VideoQuality>, referer: String) {
        val urlsToFetch = qualities
            .filter {
                it.size == null &&
                    !it.url.startsWith(MediaLabel.CONVERT_PREFIX) &&
                    it.getDisplayLabels().metadata == null
            }
            .map { it.url }
            .distinct()

        if (urlsToFetch.isEmpty()) return

        _uiState.update { it.copy(sizeLoading = true) }

        coroutineScope {
            urlsToFetch.map { url ->
                async(ioDispatcher) {
                    url to videoExtractorRepository.fetchFileSize(url, referer)
                }
            }.forEach { deferred ->
                val (url, sizeBytes) = deferred.await()
                if (sizeBytes != null && sizeBytes > 0) {
                    val sizeText = LocalizedFormatters.fileSize(appContext, sizeBytes)
                    _uiState.update { state ->
                        state.copy(
                            qualities = state.qualities.map { q ->
                                if (q.url == url && q.size == null) q.copy(size = sizeText) else q
                            },
                        )
                    }
                }
            }
        }
        _uiState.update { it.copy(sizeLoading = false) }
    }

    fun onQualitySelected(quality: VideoQuality) {
        if (!downloadStarted.compareAndSet(false, true)) return
        sessionJob?.cancel()
        sessionJob = null
        val snapshot = _uiState.value
        _uiState.update { it.copy(showSheet = false, sizeLoading = false) }

        if (quality.url.startsWith(MediaLabel.CONVERT_PREFIX)) {
            startConversion(quality, referer = snapshot.sourceUrl, platform = snapshot.platform)
        } else {
            val started = startQualityDownload(quality, referer = snapshot.sourceUrl, platform = snapshot.platform)
            closeWithMessage(
                appContext.getString(
                    if (started) R.string.download_started else R.string.download_queued_tap_to_start,
                ),
            )
        }
    }

    fun onImageSelectionToggled(image: MediaImage) {
        _uiState.update { state ->
            val selected = state.selectedImageUrls
            state.copy(selectedImageUrls = if (image.url in selected) selected - image.url else selected + image.url)
        }
    }

    fun onAllImagesSelectionToggled() {
        _uiState.update { state ->
            val all = state.images.mapTo(LinkedHashSet()) { it.url }
            state.copy(selectedImageUrls = if (state.selectedImageUrls.containsAll(all)) emptySet() else all)
        }
    }

    fun onDownloadSelectedImages() {
        val state = uiState.value
        val selected = state.images.withIndex().filter { (_, image) -> image.url in state.selectedImageUrls }
        if (selected.isEmpty() || !downloadStarted.compareAndSet(false, true)) return
        sessionJob?.cancel()
        sessionJob = null
        _uiState.update { it.copy(showSheet = false, sizeLoading = false) }

        val timestamp = System.currentTimeMillis()
        val allStarted = selected
            .map { (index, image) -> startImageDownload(image, state, position = index + 1, timestamp = timestamp) }
            .all { it }
        closeWithMessage(
            if (allStarted) {
                appContext.resources.getQuantityString(R.plurals.image_downloads_started, selected.size, selected.size)
            } else {
                appContext.getString(R.string.download_queued_tap_to_start)
            },
        )
    }

    private fun startImageDownload(
        image: MediaImage,
        state: MediaDownloadUiState,
        position: Int,
        timestamp: Long,
    ): Boolean {
        val format = image.format
        val platform = state.platform.ifBlank { PLATFORM_DEFAULT }
        return launcher.startDownload(
            url = image.url,
            fileName = "${platform}_image_${position}_$timestamp.${format.extension}",
            mimeType = format.mimeType,
            forceExtension = null,
            referer = state.sourceUrl,
            metadata = DownloadMetadata(
                sourcePageUrl = state.sourceUrl,
                imageIndex = position - 1,
                imageCount = state.images.size,
            ),
        )
    }

    private fun parseVideoQuality(rawLabel: String, videoUrl: String): VideoQuality {
        val (kind, label) = MediaLabel.parse(rawLabel)
        return when (kind) {
            MediaLabel.Kind.AUDIO -> VideoQuality(
                quality = label,
                url = videoUrl,
                type = VideoQuality.MediaType.AUDIO,
                hasWatermark = false,
            )
            MediaLabel.Kind.WATERMARKED_VIDEO -> VideoQuality(
                quality = label,
                url = videoUrl,
                type = VideoQuality.MediaType.VIDEO,
                hasWatermark = true,
            )
            MediaLabel.Kind.VIDEO -> VideoQuality(
                quality = label,
                url = videoUrl,
                type = VideoQuality.MediaType.VIDEO,
                hasWatermark = false,
            )
        }
    }

    private fun startConversion(quality: VideoQuality, referer: String?, platform: String) {
        val conversionTag = "conversion:${UUID.randomUUID()}"
        val resourceContent = quality.url.removePrefix(MediaLabel.CONVERT_PREFIX)
        val feedbackMessage = appContext.getString(R.string.converting_quality_message, quality.quality)

        applicationScope.launch(
            ioDispatcher + CoroutineExceptionHandler { _, e ->
                Log.e(TAG, "Conversion coroutine error", e)
            },
        ) {
            try {
                withContext(mainDispatcher) { launcher.showConversionNotification(conversionTag, quality.quality) }
                val downloadUrl = videoExtractorRepository.convertYouTubeVideo(resourceContent)
                withContext(mainDispatcher) {
                    launcher.cancelConversionNotification(conversionTag)
                    startQualityDownload(quality.copy(url = downloadUrl), referer = referer, platform = platform)
                }
            } catch (cancellation: CancellationException) {
                launcher.cancelConversionNotification(conversionTag)
                throw cancellation
            } catch (e: Exception) {
                Log.e(TAG, "Conversion failed", e)
                withContext(mainDispatcher) {
                    launcher.showConversionFailedNotification(conversionTag, quality.quality, e.message)
                }
            }
        }
        closeWithMessage(feedbackMessage)
    }

    private fun startQualityDownload(
        quality: VideoQuality,
        referer: String?,
        platform: String,
    ): Boolean {
        val (mimeType, forceExtension) = getFileProperties(quality)
        return launcher.startDownload(
            url = quality.url,
            fileName = generateFileName(quality, platform),
            mimeType = mimeType,
            forceExtension = forceExtension,
            referer = referer,
            metadata = DownloadMetadata(sourcePageUrl = referer, mediaKey = quality.sourceKey),
        )
    }

    private fun generateFileName(quality: VideoQuality, platformName: String): String {
        val platform = platformName.ifBlank { PLATFORM_DEFAULT }
        val cleanQuality = quality.quality.replace(" ", "_")
        val extension = if (quality.type == VideoQuality.MediaType.AUDIO) EXTENSION_MP3 else EXTENSION_MP4
        return "${platform}_${cleanQuality}_${System.currentTimeMillis()}$extension"
    }

    private fun getFileProperties(quality: VideoQuality): Pair<String, String?> =
        if (quality.type == VideoQuality.MediaType.AUDIO) MIME_AUDIO_MP3 to "mp3" else MIME_VIDEO_MP4 to null

    private fun closeWithMessage(message: String? = null) {
        _events.tryEmit(MediaDownloadEvent.Close(message))
    }

    private companion object {
        const val TAG = "MediaDownloadViewModel"
        const val PLATFORM_DEFAULT = "video"
        const val EXTENSION_MP4 = ".mp4"
        const val EXTENSION_MP3 = ".mp3"
        const val MIME_VIDEO_MP4 = "video/mp4"
        const val MIME_AUDIO_MP3 = "audio/mpeg"
    }
}
