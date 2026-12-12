package com.elewashy.nexa.feature.browser.presentation

import com.elewashy.nexa.core.util.SafeUrls.isSafeLoadableUrl
import com.elewashy.nexa.feature.browser.domain.tabs.model.BrowsingMode
import com.elewashy.nexa.feature.browser.domain.tabs.model.TabWorkspaceState
import com.elewashy.nexa.feature.browser.presentation.chrome.BrowserNavBarState
import com.elewashy.nexa.feature.browser.presentation.chrome.BrowserTabChip

internal fun BrowserUiState.toNavBarState(
    addressPreviewVisible: Boolean,
    workspace: TabWorkspaceState = TabWorkspaceState(),
): BrowserNavBarState {
    val activeMode = workspace.activeTab?.browsingMode ?: BrowsingMode.Normal
    return BrowserNavBarState(
        toolbarVisible = toolbarVisible,
        // At the start of a popup tab's history Back still works: it returns to the opener.
        backEnabled = backButtonEnabled ||
            workspace.activeTabId?.let(workspace::openerOf) != null,
        forwardEnabled = forwardButtonEnabled,
        addressPreviewVisible = addressPreviewVisible,
        urlText = currentUrl,
        progressPercent = (progress as? ProgressState.Loading)
            ?.percent
            ?.takeIf { it in 1..99 },
        currentUrl = currentUrl.ifBlank { null },
        tabCount = workspace.tabs.count { it.browsingMode == activeMode }.coerceAtLeast(1),
        isPrivate = activeMode == BrowsingMode.Private,
        canBookmarkCurrentPage = isSafeLoadableUrl(currentUrl),
        isCurrentPageBookmarked = isCurrentPageBookmarked,
        tabs = workspace.tabs
            .filter { it.browsingMode == activeMode }
            .map { tab ->
                BrowserTabChip(
                    id = tab.id,
                    title = tab.title,
                    url = tab.url,
                    isPrivate = tab.isPrivate,
                )
            },
        activeTabId = workspace.activeTabId,
    )
}
