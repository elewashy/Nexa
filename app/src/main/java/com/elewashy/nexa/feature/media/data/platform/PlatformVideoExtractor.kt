package com.elewashy.nexa.feature.media.data.platform

import com.elewashy.nexa.feature.media.domain.model.MediaPlatform
import com.elewashy.nexa.feature.media.domain.model.ExtractionResult

/**
 * Extracts downloadable media for one [platform].
 *
 * Implementations are called on an IO dispatcher by `VideoExtractor`, which
 * also maps their exceptions: throw `ExtractionException` for expected
 * failures; `IOException`s are reported as network failures.
 */
internal interface PlatformVideoExtractor {
    val platform: MediaPlatform
    suspend fun extract(url: String): ExtractionResult
}
