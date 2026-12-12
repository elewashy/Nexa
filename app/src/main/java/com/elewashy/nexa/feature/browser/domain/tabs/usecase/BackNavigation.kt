package com.elewashy.nexa.feature.browser.domain.tabs.usecase

import com.elewashy.nexa.feature.browser.domain.tabs.model.TabWorkspaceState

/** What a system/toolbar Back press must do in the browser. */
sealed interface BackNavigation {
    data object PageHistory : BackNavigation
    data class ReturnToOpener(val closingTabId: Long, val openerTabId: Long) : BackNavigation
    data object Exit : BackNavigation
}

/** Resolves Back against one consistent workspace snapshot at the moment of the press. */
fun resolveBackNavigation(workspace: TabWorkspaceState, canGoBackInPage: Boolean): BackNavigation {
    if (canGoBackInPage) return BackNavigation.PageHistory
    val active = workspace.activeTab ?: return BackNavigation.Exit
    val opener = workspace.openerOf(active.id) ?: return BackNavigation.Exit
    return BackNavigation.ReturnToOpener(closingTabId = active.id, openerTabId = opener.id)
}
