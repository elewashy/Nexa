package com.elewashy.nexa.feature.browser.presentation.chrome

import androidx.compose.runtime.Immutable

/** Immutable snapshot of everything the browser chrome renders. */
@Immutable
data class BrowserNavBarState(
    val toolbarVisible: Boolean,
    val backEnabled: Boolean,
    val forwardEnabled: Boolean,
    val addressPreviewVisible: Boolean,
    val urlText: String,
    val progressPercent: Int?,
    val currentUrl: String?,
    val tabCount: Int,
    val isPrivate: Boolean,
    val canBookmarkCurrentPage: Boolean,
    val isCurrentPageBookmarked: Boolean,
    val siteAdBlock: BrowserSiteAdBlockState? = null,
    val tabs: List<BrowserTabChip> = emptyList(),
    val activeTabId: Long? = null,
)

@Immutable
data class BrowserTabChip(
    val id: Long,
    val title: String,
    val url: String,
    val isPrivate: Boolean,
)
