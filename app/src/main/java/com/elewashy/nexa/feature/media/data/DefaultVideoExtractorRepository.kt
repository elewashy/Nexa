package com.elewashy.nexa.feature.media.data

import com.elewashy.nexa.feature.media.data.platform.MediaExtractionSupport
import com.elewashy.nexa.feature.media.data.platform.YouTubeExtractor
import com.elewashy.nexa.feature.media.domain.model.ExtractionResult
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class DefaultVideoExtractorRepository @Inject constructor(
    private val videoExtractor: VideoExtractor,
    private val youTubeExtractor: YouTubeExtractor,
    private val support: MediaExtractionSupport
) : VideoExtractorRepository {

    override suspend fun extract(url: String): ExtractionResult = videoExtractor.extract(url)

    override suspend fun fetchFileSize(url: String, referer: String): Long? = support.fetchFileSize(url, referer)

    override suspend fun convertYouTubeVideo(resourceContent: String): String =
        youTubeExtractor.convertVideo(resourceContent)
}
