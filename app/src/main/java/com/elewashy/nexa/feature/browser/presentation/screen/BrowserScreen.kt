package com.elewashy.nexa.feature.browser.presentation.screen

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ShareCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.elewashy.nexa.R
import com.elewashy.nexa.core.storage.AppPreferences
import com.elewashy.nexa.feature.adblock.presentation.SiteAdBlockMenuViewModel
import com.elewashy.nexa.feature.browser.data.image.InlineImagePurpose
import com.elewashy.nexa.feature.browser.data.image.InlineImageRepository
import com.elewashy.nexa.feature.browser.domain.model.BrowserNavigationBarPosition
import com.elewashy.nexa.feature.browser.domain.tabs.usecase.BackNavigation
import com.elewashy.nexa.feature.browser.presentation.BrowserDownloadButton
import com.elewashy.nexa.feature.browser.presentation.BrowserOmniboxMode
import com.elewashy.nexa.feature.browser.presentation.BrowserViewModel
import com.elewashy.nexa.feature.browser.presentation.ProgressState
import com.elewashy.nexa.feature.browser.presentation.chrome.BrowserDesktopNavBar
import com.elewashy.nexa.feature.browser.presentation.chrome.BrowserNavBar
import com.elewashy.nexa.feature.browser.presentation.chrome.BrowserNavBarActions
import com.elewashy.nexa.feature.browser.presentation.chrome.BrowserOmniboxOverlay
import com.elewashy.nexa.feature.browser.presentation.chrome.BrowserSiteAdBlockState
import com.elewashy.nexa.feature.browser.presentation.chrome.BrowserTopNavBar
import com.elewashy.nexa.feature.browser.presentation.chrome.browserChromeContainerColor
import com.elewashy.nexa.feature.browser.presentation.components.InlineImagePreviewDialog
import com.elewashy.nexa.feature.browser.presentation.contextmenu.BrowserContextMenu
import com.elewashy.nexa.feature.browser.presentation.contextmenu.BrowserContextMenuState
import com.elewashy.nexa.feature.browser.presentation.contextmenu.ContextMenuAction
import com.elewashy.nexa.feature.browser.presentation.contextmenu.ContextMenuCommand
import com.elewashy.nexa.feature.browser.presentation.contextmenu.ContextMenuHandler
import com.elewashy.nexa.feature.browser.presentation.error.BrowserErrorPage
import com.elewashy.nexa.feature.browser.presentation.error.ErrorPageAction
import com.elewashy.nexa.feature.browser.presentation.toNavBarState
import com.elewashy.nexa.feature.browser.presentation.webview.BROWSER_REFRESH_TRIGGER_DP
import com.elewashy.nexa.feature.browser.presentation.webview.BrowserWebViewPool
import com.elewashy.nexa.feature.browser.presentation.webview.NexaWebChromeClient
import com.elewashy.nexa.feature.browser.presentation.webview.PullToRefreshTouchBridge
import com.elewashy.nexa.feature.browser.presentation.webview.StartedDownload
import com.elewashy.nexa.feature.downloads.data.DownloadRepository
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import com.elewashy.nexa.feature.downloads.presentation.screen.openDownloadedFile
import com.elewashy.nexa.feature.media.presentation.MediaDownloadSheetHost
import com.elewashy.nexa.feature.media.presentation.MediaDownloadViewModel
import com.elewashy.nexa.ui.adaptive.rememberAdaptiveLayoutInfo
import com.elewashy.nexa.ui.components.common.AppSnackbarHost
import com.elewashy.nexa.ui.navigation.AppRoute
import com.elewashy.nexa.ui.permissions.DownloadPermissionRationale
import com.elewashy.nexa.ui.permissions.rememberDownloadPermissionGate
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

private const val TAG = "BrowserScreen"
private const val BROWSER_REFRESH_MIN_VISIBLE_MS = 300L
private const val DOWNLOAD_MATCH_TOLERANCE_MS = 2_000L
private val SNACKBAR_CLEARANCE = 116.dp
private val SNACKBAR_EDGE_MARGIN = 8.dp
private val SNACKBAR_OFFSET_WITH_NAV_BAR = 60.dp

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BrowserRoute(
    isTopDestination: Boolean,
    browserViewModel: BrowserViewModel,
    siteAdBlockMenuViewModel: SiteAdBlockMenuViewModel,
    webViewPool: BrowserWebViewPool,
    contextMenu: BrowserContextMenuState,
    contextMenuHandler: ContextMenuHandler,
    appPreferences: AppPreferences,
    inlineImageRepository: InlineImageRepository,
    downloadRepository: dagger.Lazy<DownloadRepository>,
    onSystemBack: () -> Unit,
    onMoveTaskToBack: () -> Unit,
    onNavigate: (AppRoute) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resources = LocalResources.current

    DisposableEffect(webViewPool) {
        webViewPool.browserRouteShown = true
        webViewPool.attachedWebView()?.onResume()
        onDispose {
            webViewPool.browserRouteShown = false
            webViewPool.attachedWebView()?.onPause()
            contextMenu.dismiss()
        }
    }

    val state by browserViewModel.uiState.collectAsStateWithLifecycle()
    val omniboxState by browserViewModel.omniboxState.collectAsStateWithLifecycle()
    val workspace by browserViewModel.workspace.collectAsStateWithLifecycle()
    val bookmarkedUrls by browserViewModel.bookmarkedUrls.collectAsStateWithLifecycle()
    val tabs = workspace.tabs
    val activeTabId = workspace.activeTabId
    val tabsRestored = workspace.isRestored
    var isRefreshing by remember { mutableStateOf(false) }
    val pullDistanceState = remember { mutableFloatStateOf(0f) }
    var imageDialogDataUrl by remember { mutableStateOf<String?>(null) }
    var showTabSwitcher by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(showTabSwitcher) {
        webViewPool.tabSwitcherVisible = showTabSwitcher
        if (showTabSwitcher) webViewPool.attachedWebView()?.onPause()
    }

    val snackbarHostState = remember { SnackbarHostState() }
    val composableScope = rememberCoroutineScope()
    val downloadPermissionGate = rememberDownloadPermissionGate()
    val downloadSnackbarTitle = stringResource(R.string.browser_download_snackbar_title)
    val downloadSnackbarAction = stringResource(R.string.details)
    val downloadCompleteSnackbarTitle = stringResource(R.string.browser_download_complete_snackbar_title)
    val openDownloadAction = stringResource(R.string.open_file)
    val bookmarkAddedMessage = stringResource(R.string.bookmark_added)
    val bookmarkRemovedMessage = stringResource(R.string.bookmark_removed)
    val tabLimitMessage = stringResource(R.string.tab_limit_reached)
    val tabOpenedMessage = stringResource(R.string.context_menu_tab_opened)
    val switchToTabAction = stringResource(R.string.switch_to_tab)
    val urlCopiedMessage = stringResource(R.string.url_copied)
    val adaptiveInfo = rememberAdaptiveLayoutInfo()
    val useTabbedChrome = adaptiveInfo.useTabbedBrowserChrome
    val navigationBarPositionValue by appPreferences.browserNavigationBarPosition
        .collectAsStateWithLifecycle(initialValue = BrowserNavigationBarPosition.Bottom.storedValue)
    val navigationBarPosition = BrowserNavigationBarPosition.fromStoredValue(navigationBarPositionValue)

    val activePageUrl = state.currentUrl.ifBlank { null }
    LaunchedEffect(activePageUrl) { siteAdBlockMenuViewModel.onPageUrlChanged(activePageUrl) }
    val siteAdBlock by siteAdBlockMenuViewModel.state.collectAsStateWithLifecycle()
    val blockedOnPage = webViewPool.blockedOnPageFlow(activeTabId).collectAsStateWithLifecycle()
    val navigationState = state.toNavBarState(
        addressPreviewVisible = omniboxState.mode == BrowserOmniboxMode.Preview,
        workspace = workspace,
    ).copy(
        siteAdBlock = siteAdBlock?.let {
            BrowserSiteAdBlockState(
                site = it.site,
                globalEnabled = it.globalEnabled,
                siteEnabled = it.siteEnabled,
                blockedOnPage = blockedOnPage,
            )
        },
    )

    LaunchedEffect(Unit) {
        siteAdBlockMenuViewModel.changes.collect { change ->
            webViewPool.refreshCurrentPage()
            snackbarHostState.showSnackbar(
                resources.getString(
                    if (change.enabled) R.string.adblock_site_enabled_message else R.string.adblock_site_disabled_message,
                    change.site,
                ),
            )
        }
    }
    LaunchedEffect(Unit) {
        browserViewModel.bookmarkToggleEvent.collect { added ->
            snackbarHostState.showSnackbar(if (added) bookmarkAddedMessage else bookmarkRemovedMessage)
        }
    }
    LaunchedEffect(Unit) {
        browserViewModel.tabLimitEvent.collect { snackbarHostState.showSnackbar(tabLimitMessage) }
    }
    LaunchedEffect(Unit) {
        browserViewModel.backgroundTabEvent.collect { tab ->
            val result = snackbarHostState.showSnackbar(
                message = tabOpenedMessage,
                actionLabel = switchToTabAction,
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) browserViewModel.switchTab(tab.id)
        }
    }

    val pageLoadError by browserViewModel.activePageLoadError.collectAsStateWithLifecycle()
    val canLeaveByBack = state.backButtonEnabled ||
        workspace.activeTab?.let { workspace.openerOf(it.id) } != null

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            browserViewModel.autoReloadEvents.collect { tabId ->
                if (tabId == webViewPool.attachedTabId) {
                    webViewPool.reloadErroredPage(allowFormResubmission = false)
                }
            }
        }
    }

    val downloadableMediaUrl by browserViewModel.downloadableMediaUrl.collectAsStateWithLifecycle()
    var dismissedDownloadButtonKey by rememberSaveable { mutableStateOf<String?>(null) }
    val downloadButtonKey = "${state.pageLoadId}:${state.currentUrl}"
    var mediaDownloadUrl by rememberSaveable { mutableStateOf<String?>(null) }
    val downloadButtonVisible = state.toolbarVisible &&
        !omniboxState.mode.isOverlayVisible &&
        downloadableMediaUrl != null &&
        pageLoadError == null &&
        mediaDownloadUrl == null &&
        dismissedDownloadButtonKey != downloadButtonKey
    val downloadButtonHiddenMessage = stringResource(R.string.download_button_hidden)
    val undoLabel = stringResource(R.string.undo)

    fun showDownloadSnackbar(started: StartedDownload) {
        composableScope.launch {
            coroutineScope {
                val initialSnackbar = async {
                    snackbarHostState.showSnackbar(
                        message = downloadSnackbarTitle,
                        actionLabel = downloadSnackbarAction,
                        duration = SnackbarDuration.Long,
                    )
                }
                val terminalDownload = async {
                    downloadRepository.get().downloads
                        .map { downloads ->
                            downloads.firstOrNull { item ->
                                item.url == started.url &&
                                    item.createdAt >= started.startedAt - DOWNLOAD_MATCH_TOLERANCE_MS &&
                                    (item.status == DownloadStatus.COMPLETED ||
                                        item.status == DownloadStatus.FAILED ||
                                        item.status == DownloadStatus.MISSING ||
                                        item.status == DownloadStatus.CANCELLED)
                            }
                        }
                        .filterNotNull()
                        .first()
                }

                val completedItem = select<DownloadItem?> {
                    initialSnackbar.onAwait { result ->
                        terminalDownload.cancel()
                        if (result == SnackbarResult.ActionPerformed) onNavigate(AppRoute.Downloads())
                        null
                    }
                    terminalDownload.onAwait { terminalItem ->
                        initialSnackbar.cancelAndJoin()
                        terminalItem.takeIf { it.status == DownloadStatus.COMPLETED }
                    }
                }
                if (completedItem != null) {
                    val result = snackbarHostState.showSnackbar(
                        message = downloadCompleteSnackbarTitle,
                        actionLabel = openDownloadAction,
                        duration = SnackbarDuration.Long,
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        context.openDownloadedFile(completedItem) { message, duration ->
                            composableScope.launch {
                                snackbarHostState.showSnackbar(message, duration = duration)
                            }
                        }
                    }
                }
            }
        }
    }

    fun dismissTabSwitcher() {
        showTabSwitcher = false
    }

    fun startBrowserRefresh() {
        if (!isRefreshing) isRefreshing = true
        pullDistanceState.floatValue = 0f
        webViewPool.refreshCurrentPage()
    }

    fun onErrorPageAction(action: ErrorPageAction) {
        when (action) {
            ErrorPageAction.Reload -> webViewPool.reloadErroredPage(allowFormResubmission = false)
            ErrorPageAction.Resend -> webViewPool.reloadErroredPage(allowFormResubmission = true)
            ErrorPageAction.GoBack -> onSystemBack()
            ErrorPageAction.GoHome -> webViewPool.navigateToHome()
            ErrorPageAction.BackToSafety -> if (canLeaveByBack) onSystemBack() else webViewPool.navigateToHome()
            ErrorPageAction.NetworkSettings -> context.openInternetSettings()
        }
    }

    fun hideDownloadButtonForPage() {
        val hiddenKey = downloadButtonKey
        dismissedDownloadButtonKey = hiddenKey
        composableScope.launch {
            val result = snackbarHostState.showSnackbar(
                message = downloadButtonHiddenMessage,
                actionLabel = undoLabel,
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed && dismissedDownloadButtonKey == hiddenKey) {
                dismissedDownloadButtonKey = null
            }
        }
    }

    fun handleContextMenuAction(action: ContextMenuAction) {
        val target = contextMenu.target ?: return
        val command = webViewPool.attachedWebView()?.let { webView ->
            contextMenuHandler.startAction(
                context = context,
                action = action,
                target = target,
                mode = contextMenu.mode,
                webView = webView,
                cookieManager = webViewPool.cookieManagerFor(webView, contextMenu.mode),
                onDownloadStarted = ::showDownloadSnackbar,
                launchDownload = downloadPermissionGate::launch,
            )
        } ?: ContextMenuCommand.None
        contextMenu.dismiss()

        when (command) {
            ContextMenuCommand.None -> Unit
            is ContextMenuCommand.OpenTab ->
                browserViewModel.openLinkInNewTab(command.url, command.mode)
            is ContextMenuCommand.CopyText -> {
                context.copyToClipboard(command.text)
                composableScope.launch { snackbarHostState.showSnackbar(resources.getString(command.confirmationRes)) }
            }
            is ContextMenuCommand.ShowInlineImage -> imageDialogDataUrl = command.dataUrl
            is ContextMenuCommand.SaveInlineImage -> {
                composableScope.launch {
                    val saved = inlineImageRepository.saveToGallery(command.dataUrl, InlineImagePurpose.SAVE) != null
                    snackbarHostState.showSnackbar(
                        resources.getString(if (saved) R.string.image_saved_to_gallery else R.string.failed_to_save_image),
                    )
                }
            }
            is ContextMenuCommand.ShareInlineImage -> {
                composableScope.launch {
                    val uri = inlineImageRepository.saveToGallery(command.dataUrl, InlineImagePurpose.SHARE)
                    if (uri == null) {
                        snackbarHostState.showSnackbar(resources.getString(R.string.failed_to_save_image_for_sharing))
                        return@launch
                    }
                    ShareCompat.IntentBuilder(context)
                        .setChooserTitle(resources.getString(R.string.sharing_image))
                        .setType("image/*")
                        .setStream(uri)
                        .startChooser()
                }
            }
        }
    }

    val privateBrowsingSupported = remember(webViewPool) { webViewPool.privateWebViewProfile.isSupported }
    val currentOnSystemBack by rememberUpdatedState(onSystemBack)
    val currentOnNavigate by rememberUpdatedState(onNavigate)
    val currentContext by rememberUpdatedState(context)
    val currentActiveTabIsPrivate by rememberUpdatedState(workspace.activeTab?.isPrivate == true)
    val navBarActions = remember(browserViewModel, webViewPool, siteAdBlockMenuViewModel, privateBrowsingSupported) {
        BrowserNavBarActions(
            onRefresh = {
                if (!isRefreshing) isRefreshing = true
                pullDistanceState.floatValue = 0f
                webViewPool.refreshCurrentPage()
            },
            onOpenSearch = browserViewModel::openOmniboxSearch,
            onHome = webViewPool::navigateToHome,
            onTabs = {
                contextMenu.dismiss()
                browserViewModel.dismissOmnibox()
                webViewPool.captureAttachedTabThumbnail()
                webViewPool.persistAttachedSessionState()
                showTabSwitcher = true
            },
            onSelectTab = { tabId -> browserViewModel.switchTab(tabId) },
            onCloseTab = browserViewModel::closeTab,
            onBack = { currentOnSystemBack() },
            onForward = webViewPool::goForward,
            onShare = { url -> currentContext.shareTextUrl(url) },
            onNewTab = {
                if (currentActiveTabIsPrivate) browserViewModel.newPrivateTab()
                else browserViewModel.newTab()
            },
            onNewRegularTab = { browserViewModel.newTab() },
            onNewPrivateTab = if (privateBrowsingSupported) {
                { browserViewModel.newPrivateTab() }
            } else {
                null
            },
            onBookmarks = { currentOnNavigate(AppRoute.Bookmarks) },
            onToggleBookmark = { browserViewModel.toggleBookmark() },
            onDownloads = { currentOnNavigate(AppRoute.Downloads()) },
            onHistory = { currentOnNavigate(AppRoute.History) },
            onSettings = { currentOnNavigate(AppRoute.Settings()) },
            onAdBlocker = { currentOnNavigate(AppRoute.AdBlock()) },
            onSetSiteAdBlocking = siteAdBlockMenuViewModel::setSiteEnabled,
        )
    }

    val browserConsumesBack = isTopDestination && (
        !state.toolbarVisible ||
            state.backButtonEnabled ||
            workspace.activeTab?.let { workspace.openerOf(it.id) } != null
        )
    BackHandler(enabled = browserConsumesBack) {
        if (webViewPool.exitFullscreenIfActive()) return@BackHandler
        when (browserViewModel.onBackPressed(webViewPool.canGoBackInPage())) {
            BackNavigation.PageHistory -> webViewPool.goBackInPage()
            is BackNavigation.ReturnToOpener -> Unit
            BackNavigation.Exit -> onMoveTaskToBack()
        }
    }

    val bottomBarVisible = !useTabbedChrome &&
        state.toolbarVisible &&
        navigationBarPosition == BrowserNavigationBarPosition.Bottom

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars),
        ) {
            if (state.toolbarVisible) {
                if (useTabbedChrome) {
                    BrowserDesktopNavBar(
                        state = navigationState,
                        pageFavicon = activeTabId?.let(webViewPool.privateTabFavicons::get),
                        actions = navBarActions,
                        runtimeFaviconFor = webViewPool.privateTabFavicons::get,
                    )
                } else if (navigationBarPosition == BrowserNavigationBarPosition.Top) {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        BrowserTopNavBar(
                            state = navigationState,
                            pageFavicon = activeTabId?.let(webViewPool.privateTabFavicons::get),
                            actions = navBarActions,
                            modifier = Modifier.widthIn(max = adaptiveInfo.contentMaxWidth),
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    if (tabsRestored && activeTabId != null && !showTabSwitcher) {
                        key(activeTabId, webViewPool.webViewGeneration.intValue) {
                            val restoreSnapshot by produceState(
                                initialValue = if (webViewPool.hasWebView(activeTabId)) {
                                    SessionSnapshot.Retained
                                } else {
                                    null
                                },
                            ) {
                                if (value == null) {
                                    value = SessionSnapshot(browserViewModel.tabSessionState(activeTabId))
                                }
                            }
                            val snapshot = restoreSnapshot
                            if (snapshot != null) {
                                var tabEntered by remember { mutableStateOf(false) }
                                LaunchedEffect(Unit) { tabEntered = true }
                                val tabContentAlpha by animateFloatAsState(
                                    targetValue = if (tabEntered) 1f else 0f,
                                    animationSpec = tween(180),
                                    label = "activeTabContentAlpha",
                                )
                                WebViewContent(
                                    tabId = activeTabId,
                                    sessionState = snapshot.state,
                                    isRefreshing = isRefreshing,
                                    webViewPool = webViewPool,
                                    browserViewModel = browserViewModel,
                                    modifier = Modifier.graphicsLayer {
                                        alpha = tabContentAlpha
                                        translationY = (1f - tabContentAlpha) * 8.dp.toPx()
                                    },
                                    onPullDistanceChange = { pullDistanceState.floatValue = it },
                                    onPullRefresh = ::startBrowserRefresh,
                                    onRefreshComplete = {
                                        composableScope.launch {
                                            delay(BROWSER_REFRESH_MIN_VISIBLE_MS)
                                            isRefreshing = false
                                            pullDistanceState.floatValue = 0f
                                        }
                                    },
                                    onDownloadStarted = ::showDownloadSnackbar,
                                    launchDownload = downloadPermissionGate::launch,
                                    inputBlocked = mediaDownloadUrl != null,
                                )
                            }
                        }
                    }

                    AndroidView(
                        factory = {
                            (webViewPool.customViewContainer.parent as? ViewGroup)
                                ?.removeView(webViewPool.customViewContainer)
                            webViewPool.customViewContainer
                        },
                        modifier = Modifier.fillMaxSize(),
                    )

                    BrowserRefreshIndicator(
                        isRefreshing = isRefreshing,
                        pullDistancePx = { pullDistanceState.floatValue },
                    )

                    AnimatedContent(
                        targetState = pageLoadError.takeUnless { showTabSwitcher },
                        transitionSpec = { EnterTransition.None togetherWith fadeOut() },
                        contentKey = { it != null },
                        label = "browserErrorPage",
                    ) { error ->
                        if (error != null) {
                            BrowserErrorPage(
                                error = error,
                                canGoBack = canLeaveByBack,
                                isReloading = state.progress is ProgressState.Loading,
                                onAction = ::onErrorPageAction,
                            )
                        }
                    }
                }
            }

            if (bottomBarVisible) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    BrowserNavBar(
                        state = navigationState,
                        pageFavicon = activeTabId?.let(webViewPool.privateTabFavicons::get),
                        actions = navBarActions,
                        onToggleAddressPreview = browserViewModel::toggleAddressPreview,
                        onDismissAddressPreview = browserViewModel::dismissOmnibox,
                    )
                }
            }
        }

        BrowserOmniboxOverlay(
            state = omniboxState,
            currentUrl = state.currentUrl,
            currentTitle = state.pageTitle,
            isPrivate = navigationState.isPrivate,
            searchEngine = browserViewModel.selectedSearchEngine.collectAsStateWithLifecycle().value,
            onQueryChange = browserViewModel::updateOmniboxQuery,
            onCommit = browserViewModel::onUrlCommitted,
            onEditCurrentUrl = browserViewModel::openOmniboxUrlEditor,
            onShareCurrentUrl = context::shareTextUrl,
            onCopyCurrentUrl = { url ->
                context.copyToClipboard(url)
                composableScope.launch { snackbarHostState.showSnackbar(urlCopiedMessage) }
            },
            onDismiss = browserViewModel::dismissOmnibox,
            modifier = Modifier.fillMaxSize(),
        )

        AppSnackbarHost(
            hostState = snackbarHostState,
            bottomPadding = if (bottomBarVisible) SNACKBAR_OFFSET_WITH_NAV_BAR else SNACKBAR_EDGE_MARGIN,
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        AnimatedVisibility(
            visible = downloadButtonVisible,
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it },
            modifier = Modifier.align(Alignment.BottomEnd),
        ) {
            BrowserDownloadButton(
                pageKey = downloadButtonKey,
                onClick = { downloadableMediaUrl?.let { mediaDownloadUrl = it } },
                onHide = ::hideDownloadButtonForPage,
                modifier = Modifier.padding(
                    end = 16.dp,
                    bottom = (if (bottomBarVisible) 76.dp else 16.dp) +
                        if (snackbarHostState.currentSnackbarData != null) SNACKBAR_CLEARANCE else 0.dp,
                ),
            )
        }

        if (state.toolbarVisible) {
            BrowserStatusBarScrim(
                isPrivate = navigationState.isPrivate,
                tabbedChrome = useTabbedChrome,
            )
        }

        DownloadPermissionRationale(downloadPermissionGate)

        mediaDownloadUrl?.let { url ->
            MediaDownloadSheetHost(
                url = url,
                viewModel = hiltViewModel<MediaDownloadViewModel>(),
                downloadPermissionGate = downloadPermissionGate,
                onMessage = { message ->
                    composableScope.launch { snackbarHostState.showSnackbar(message) }
                },
                onClose = { mediaDownloadUrl = null },
            )
        }

        imageDialogDataUrl?.let { dataUrl ->
            InlineImagePreviewDialog(
                dataUrl = dataUrl,
                onDismiss = { imageDialogDataUrl = null },
            )
        }

        if (contextMenu.isVisible) {
            BrowserContextMenu(
                state = contextMenu,
                onAction = ::handleContextMenuAction,
                onDismiss = contextMenu::dismiss,
            )
        }

        AnimatedVisibility(
            visible = showTabSwitcher,
            enter = fadeIn() + scaleIn(initialScale = 0.98f),
            exit = fadeOut() + scaleOut(targetScale = 0.98f),
        ) {
            val tabPageLoadErrors by browserViewModel.tabPageLoadErrors.collectAsStateWithLifecycle()
            TabSwitcherSheet(
                tabs = tabs,
                activeTabId = activeTabId,
                bookmarkedUrls = bookmarkedUrls,
                privateBrowsingAvailable = webViewPool.privateWebViewProfile.isSupported,
                thumbnailFor = webViewPool.tabThumbnails::get,
                pageLoadErrorFor = tabPageLoadErrors::get,
                runtimeFaviconFor = webViewPool.privateTabFavicons::get,
                onTabClick = { tabId ->
                    composableScope.launch {
                        browserViewModel.switchTab(tabId).join()
                        dismissTabSwitcher()
                    }
                },
                onCloseTab = browserViewModel::closeTab,
                onCloseSelectedTabs = browserViewModel::closeTabs,
                onSetTabPinned = browserViewModel::setTabPinned,
                onSetTabsPinned = browserViewModel::setTabsPinned,
                onReorderTab = browserViewModel::reorderTab,
                onBookmarkTab = { tab -> browserViewModel.toggleBookmark(tab.url, tab.title) },
                onSetTabsBookmarked = browserViewModel::setTabsBookmarked,
                onShareTab = { tab -> context.shareTextUrl(tab.url) },
                onCloseTabs = browserViewModel::closeTabs,
                onNewTab = {
                    composableScope.launch {
                        browserViewModel.newTab().join()
                        dismissTabSwitcher()
                    }
                },
                onNewPrivateTab = {
                    composableScope.launch {
                        browserViewModel.newPrivateTab().join()
                        dismissTabSwitcher()
                    }
                },
                onReopenTab = browserViewModel::reopenTab,
                onDismiss = ::dismissTabSwitcher,
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebViewContent(
    tabId: Long,
    sessionState: ByteArray?,
    isRefreshing: Boolean,
    webViewPool: BrowserWebViewPool,
    browserViewModel: BrowserViewModel,
    modifier: Modifier = Modifier,
    onPullDistanceChange: (Float) -> Unit,
    onPullRefresh: () -> Unit,
    onRefreshComplete: () -> Unit,
    onDownloadStarted: (StartedDownload) -> Unit,
    launchDownload: (download: () -> Unit) -> Unit,
    inputBlocked: Boolean,
) {
    val currentIsRefreshing by rememberUpdatedState(isRefreshing)
    val currentInputBlocked by rememberUpdatedState(inputBlocked)
    val currentOnPullDistanceChange by rememberUpdatedState(onPullDistanceChange)
    val currentOnPullRefresh by rememberUpdatedState(onPullRefresh)
    val currentOnRefreshComplete by rememberUpdatedState(onRefreshComplete)
    val currentOnDownloadStarted by rememberUpdatedState(onDownloadStarted)
    val currentLaunchDownload by rememberUpdatedState(launchDownload)

    val pullBridge = remember {
        PullToRefreshTouchBridge().also { bridge ->
            bridge.isRefreshing = { currentIsRefreshing }
            bridge.isInputBlocked = { currentInputBlocked }
            bridge.onPullDistanceChange = { currentOnPullDistanceChange(it) }
            bridge.onPullRefresh = { currentOnPullRefresh() }
        }
    }
    var boundWebView by remember { mutableStateOf<android.webkit.WebView?>(null) }

    AndroidView(
        factory = { ctx -> webViewPool.attachTab(ctx, tabId, sessionState, pullBridge) },
        modifier = modifier.fillMaxSize(),
        update = { view ->
            if (!webViewPool.isOwned(view) || boundWebView === view) return@AndroidView
            boundWebView = view
            webViewPool.bindDownloadListener(
                webView = view,
                onDownloadStarted = { currentOnDownloadStarted(it) },
                launchDownload = { currentLaunchDownload(it) },
            )
            (view.webChromeClient as? NexaWebChromeClient)?.let { client ->
                client.updateCallbacks(
                    onProgressChangedEvent = { browserViewModel.onProgressChanged(tabId, it) },
                    onFullscreenEnter = { browserViewModel.onFullscreenEnter(tabId) },
                    onFullscreenExit = { browserViewModel.onFullscreenExit(tabId) },
                    onProgressComplete = { currentOnRefreshComplete() },
                    onReceivedTitleEvent = { url, title ->
                        browserViewModel.onReceivedTitle(tabId, url, title)
                    },
                )
                client.updateFileChooserLauncher { intent -> webViewPool.requestFileChooser(client, intent) }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BoxScope.BrowserRefreshIndicator(
    isRefreshing: Boolean,
    pullDistancePx: () -> Float,
) {
    val state = rememberPullToRefreshState()
    val density = LocalDensity.current
    val triggerPx = with(density) { BROWSER_REFRESH_TRIGGER_DP.dp.toPx() }

    LaunchedEffect(isRefreshing) {
        if (isRefreshing) state.animateToThreshold() else state.animateToHidden()
    }

    LaunchedEffect(isRefreshing, triggerPx) {
        if (isRefreshing) return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow(pullDistancePx).collect { distance ->
            state.snapTo((distance / triggerPx).coerceAtLeast(0f))
        }
    }

    PullToRefreshDefaults.LoadingIndicator(
        state = state,
        isRefreshing = isRefreshing,
        modifier = Modifier.align(Alignment.TopCenter),
    )
}

@Composable
private fun BoxScope.BrowserStatusBarScrim(isPrivate: Boolean, tabbedChrome: Boolean) {
    Spacer(
        modifier = Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .windowInsetsTopHeight(WindowInsets.statusBars)
            .background(browserChromeContainerColor(isPrivate, tabbedChrome)),
    )
}

private class SessionSnapshot(val state: ByteArray?) {
    companion object {
        val Retained = SessionSnapshot(null)
    }
}

private fun Context.copyToClipboard(text: String) {
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.website_url), text))
}

private fun Context.shareTextUrl(url: String) {
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, url)
    }
    startActivity(Intent.createChooser(shareIntent, null))
}

private fun Context.openInternetSettings() {
    val panel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
    } else {
        Intent(Settings.ACTION_WIRELESS_SETTINGS)
    }
    try {
        startActivity(panel)
    } catch (e: ActivityNotFoundException) {
        Log.w(TAG, "No connectivity settings screen", e)
        try {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        } catch (fallbackError: ActivityNotFoundException) {
            Log.w(TAG, "No system settings screen", fallbackError)
        }
    }
}
