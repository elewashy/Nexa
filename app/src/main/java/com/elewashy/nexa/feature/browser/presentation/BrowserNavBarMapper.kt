package com.elewashy.nexa.feature.browser.presentation

import com.elewashy.nexa.core.util.SafeUrls.isSafeLoadableUrl
import com.elewashy.nexa.feature.tabs.domain.model.BrowsingMode
import com.elewashy.nexa.feature.tabs.domain.model.TabWorkspaceState
import com.elewashy.nexa.ui.components.navigation.BrowserNavBarState
import com.elewashy.nexa.ui.components.navigation.BrowserTabChip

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
        refreshVisible = refreshButtonVisible,
        homeVisible = goButtonVisible,
        moreOptionsVisible = moreOptionsVisible,
        linkButtonVisible = linkButtonVisible,
        addressPreviewVisible = addressPreviewVisible,
        urlText = topSearchBarText,
        pageTitle = pageTitle,
        progressPercent = (progress as? ProgressState.Loading)
            ?.percent
            ?.takeIf { it in 1..99 },
        currentUrl = topSearchBarText.ifBlank { null },
        tabCount = workspace.tabs.count { it.browsingMode == activeMode }.coerceAtLeast(1),
        isPrivate = activeMode == BrowsingMode.Private,
        canBookmarkCurrentPage = isSafeLoadableUrl(topSearchBarText),
        isCurrentPageBookmarked = isCurrentPageBookmarked,
        // The tab strip mirrors the tab counter: only tabs of the mode on screen.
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
