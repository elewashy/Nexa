package com.elewashy.nexa.feature.media.data.platform

import android.util.Log
import com.elewashy.nexa.feature.media.data.ExtractionException
import com.elewashy.nexa.feature.media.domain.model.MediaPlatform
import com.elewashy.nexa.feature.media.data.platform.YouTubeExtractor
import com.elewashy.nexa.feature.media.data.platform.MediaExtractionSupport.Companion.labelWithSize
import com.elewashy.nexa.feature.media.domain.model.ExtractionResult
import com.elewashy.nexa.feature.media.domain.model.MediaLabel
import javax.inject.Inject

/**
 * Adapts [YouTubeExtractor] to the platform-extractor contract. Non-direct
 * formats carry a [MediaLabel.CONVERT_PREFIX] placeholder that the repository
 * resolves on demand when the user picks that quality.
 */
internal class YouTubeVideoExtractor @Inject constructor(
    private val backend: YouTubeExtractor
) : PlatformVideoExtractor {

    override val platform = MediaPlatform.YOUTUBE

    override suspend fun extract(url: String): ExtractionResult {
        val result = backend.extract(url)
        if (!result.success) {
            throw ExtractionException(result.error ?: "Failed to extract YouTube video")
        }

        val videos = result.videos.entries.associateTo(LinkedHashMap()) { (label, option) ->
            val target = if (option.isDirect) {
                option.url
            } else {
                MediaLabel.conversion(option.resourceContent.orEmpty())
            }
            labelWithSize(label, option.sizeBytes) to target
        }

        Log.d(TAG, "Found ${videos.size} video/audio options")
        return ExtractionResult.success("YouTube", videos)
    }

    private companion object {
        const val TAG = "YouTubeVideoExtractor"
    }
}
