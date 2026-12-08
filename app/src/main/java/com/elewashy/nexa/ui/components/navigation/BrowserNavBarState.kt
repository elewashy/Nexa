package com.elewashy.nexa.ui.components.navigation

import androidx.compose.runtime.Immutable

/**
 * Immutable snapshot of everything the browser chrome renders. Hosts rebuild it from the UI state
 * and the workspace, so the chrome never reads a ViewModel and stays previewable.
 */
@Immutable
data class BrowserNavBarState(
    val toolbarVisible: Boolean,
    val backEnabled: Boolean,
    val forwardEnabled: Boolean,
    val refreshVisible: Boolean,
    val homeVisible: Boolean,
    val moreOptionsVisible: Boolean,
    val linkButtonVisible: Boolean,
    val addressPreviewVisible: Boolean,
    val urlText: String,
    val pageTitle: String,
    val progressPercent: Int?,
    val currentUrl: String?,
    val tabCount: Int,
    val isPrivate: Boolean,
    val canBookmarkCurrentPage: Boolean,
    val isCurrentPageBookmarked: Boolean,
    /** Ad blocking for the current page; null when the page is not a web site. */
    val siteAdBlock: BrowserSiteAdBlockState? = null,
    /** Tabs of the active browsing mode, in workspace order; drawn by the wide-layout tab strip. */
    val tabs: List<BrowserTabChip> = emptyList(),
    /** The tab the page area shows; null while the workspace is still restoring. */
    val activeTabId: Long? = null,
)

/**
 * One tab strip entry. Metadata only: the strip renders tabs without touching a WebView, and a
 * favicon is either resolved from the shared cache by [url] or supplied by the host.
 */
@Immutable
data class BrowserTabChip(
    val id: Long,
    val title: String,
    val url: String,
    val isPrivate: Boolean,
)
