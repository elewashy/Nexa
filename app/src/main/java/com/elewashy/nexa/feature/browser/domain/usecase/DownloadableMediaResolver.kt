package com.elewashy.nexa.feature.browser.domain.usecase

import com.elewashy.nexa.feature.browser.domain.model.PageMediaProbeResult
import com.elewashy.nexa.feature.media.domain.model.MediaPage
import com.elewashy.nexa.feature.media.domain.model.MediaPresence

/**
 * Decides whether a classified page offers downloadable media, using the platform report when
 * available and otherwise the in-page probe for the exact content key.
 */
fun resolveDownloadableMedia(
    page: MediaPage?,
    probe: PageMediaProbeResult?,
    platformReport: Boolean?,
): Boolean {
    page ?: return false
    return when (page.presence) {
        MediaPresence.GUARANTEED -> true
        MediaPresence.REQUIRES_PAGE_CHECK -> platformReport ?: when (probe) {
            PageMediaProbeResult.Unavailable -> true
            is PageMediaProbeResult.Reported -> probe.hasMedia && probe.contentKey == page.contentKey
            null -> false
        }
    }
}
