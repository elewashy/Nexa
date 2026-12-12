package com.elewashy.nexa.feature.browser.presentation.webview

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.lifecycle.Lifecycle
import com.elewashy.nexa.core.common.BrowserUrls
import com.elewashy.nexa.core.network.NetworkMonitor
import com.elewashy.nexa.core.util.SafeUrls.isSafeLoadableUrl
import com.elewashy.nexa.feature.adblock.data.AdBlockAssets
import com.elewashy.nexa.feature.adblock.data.AdBlockPolicyStore
import com.elewashy.nexa.feature.adblock.data.AdBlockRepository
import com.elewashy.nexa.feature.adblock.data.AdBlockStatsRecorder
import com.elewashy.nexa.feature.browser.data.favicon.FaviconRepository
import com.elewashy.nexa.feature.browser.domain.tabs.model.BrowsingMode
import com.elewashy.nexa.feature.browser.domain.tabs.model.TabItem
import com.elewashy.nexa.feature.browser.presentation.BrowserViewModel
import com.elewashy.nexa.feature.downloads.domain.model.DownloadMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Activity-injected dependencies needed to create and configure runtime WebViews. */
class BrowserWebViewDependencies @Inject constructor(
    val adBlockRepository: AdBlockRepository,
    val adBlockAssets: AdBlockAssets,
    val adBlockPolicyStore: AdBlockPolicyStore,
    val adBlockStatsRecorder: AdBlockStatsRecorder,
    val pageMediaProbe: PageMediaProbe,
    val networkMonitor: NetworkMonitor,
    val faviconRepository: dagger.Lazy<FaviconRepository>,
)

/**
 * Owns runtime [WebView] instances, LRU eviction, session-state capture, tab thumbnails,
 * private favicons, and WebView navigation actions for an Activity instance.
 */
class BrowserWebViewPool(
    private val activity: Activity,
    private val lifecycleScope: CoroutineScope,
    private val lifecycle: Lifecycle,
    private val browserViewModel: BrowserViewModel,
    private val deps: BrowserWebViewDependencies,
    private val onLongPress: (WebView) -> Boolean,
    private val onDismissContextMenu: () -> Unit,
    private val launchFileChooser: (Intent) -> Boolean,
) {
    private val webViews = LinkedHashMap<Long, WebView>()
    val tabThumbnails = mutableStateMapOf<Long, Bitmap>()
    val privateTabFavicons = mutableStateMapOf<Long, Bitmap>()
    val contentBlockers = mutableStateMapOf<Long, WebViewContentBlocker>()
    val privateWebViewProfile = PrivateWebViewProfile()

    /** Bumped after renderer death so the Compose AndroidView factory recreates the WebView. */
    val webViewGeneration = mutableIntStateOf(0)

    val customViewContainer: FrameLayout = FrameLayout(activity).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        visibility = View.GONE
    }

    var attachedTabId: Long? = null
        private set

    var browserRouteShown: Boolean = false
    var tabSwitcherVisible: Boolean = false

    private var pendingFileChooserClient: NexaWebChromeClient? = null
    private val sessionCaptureJobs = HashMap<Long, Job>()

    fun hasWebView(tabId: Long): Boolean = webViews.containsKey(tabId)

    fun attachedWebView(): WebView? = attachedTabId?.let { webViews[it] }

    fun isOwned(view: WebView): Boolean = webViews[tabIdOf(view)] === view

    fun tabIdOf(view: View): Long =
        webViews.entries.firstOrNull { it.value === view }?.key ?: attachedTabId ?: -1L

    fun tabItem(tabId: Long): TabItem? =
        browserViewModel.workspace.value.tabs.firstOrNull { it.id == tabId }

    fun blockedOnPageFlow(tabId: Long?): StateFlow<Int> =
        tabId?.let { contentBlockers[it]?.blockedOnPage } ?: NO_BLOCKED_REQUESTS

    fun onFileChooserResult(data: Intent?, resultCode: Int) {
        pendingFileChooserClient?.onFileChooserResult(data, resultCode)
        pendingFileChooserClient = null
    }

    fun requestFileChooser(client: NexaWebChromeClient, intent: Intent): Boolean {
        pendingFileChooserClient = client
        return launchFileChooser(intent)
    }

    internal fun attachTab(
        context: Context,
        tabId: Long,
        sessionState: ByteArray?,
        pullBridge: PullToRefreshTouchBridge,
    ): WebView {
        val previousId = attachedTabId
        val retainedWebView = webViews.remove(tabId)
        val webView = retainedWebView?.also {
            webViews[tabId] = it
            (it.parent as? ViewGroup)?.removeView(it)
            it.installPullToRefreshTouchBridge(pullBridge)
        } ?: createWebView(context, tabId, sessionState, pullBridge)

        if (previousId != null && previousId != tabId) {
            onDismissContextMenu()
            webViews[previousId]?.apply {
                persistSessionState(previousId, this)
                (webChromeClient as? NexaWebChromeClient)
                    ?.takeIf { it.isFullscreen }
                    ?.onHideCustomView()
                onPause()
            }
        }
        attachedTabId = tabId
        evictBackgroundWebViews(maxRetained = MAX_MATERIALIZED_WEBVIEWS)

        val tab = tabItem(tabId)
        browserViewModel.onActiveTabAttached(
            url = webView.url ?: tab?.url,
            title = webView.title ?: tab?.title,
            canGoBack = webView.canGoBack(),
            canGoForward = webView.canGoForward(),
        )
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            webView.onResume()
        }
        return webView
    }

    fun cookieManagerFor(webView: WebView, mode: BrowsingMode): CookieManager =
        if (mode == BrowsingMode.Private) privateWebViewProfile.cookieManager(webView)
        else CookieManager.getInstance()

    fun bindDownloadListener(
        webView: WebView,
        onDownloadStarted: (StartedDownload) -> Unit,
        launchDownload: (download: () -> Unit) -> Unit,
    ) {
        webView.setDownloadListener { url, listenerUserAgent, contentDisposition, mimeType, _ ->
            val userAgent = listenerUserAgent ?: webView.settings.userAgentString
            val metadata = (webView.webViewClient as? NexaWebViewClient)?.downloadRequests?.take(url)
                ?: DownloadMetadata()
            val capturedCookies = metadata.headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
            val mode = tabItem(tabIdOf(webView))?.browsingMode ?: BrowsingMode.Normal
            val cookieManager = cookieManagerFor(webView, mode)
            val cookieSnapshot = capturedCookies ?: cookieManager.getCookie(url)
            launchDownload {
                DownloadHandler.startDownload(
                    context = webView.context,
                    url = url,
                    mimeType = mimeType,
                    contentDisposition = contentDisposition,
                    userAgent = userAgent,
                    cookieManager = cookieManager,
                    metadata = metadata,
                    capturedCookies = cookieSnapshot,
                    onDownloadStarted = onDownloadStarted,
                )
            }
        }
    }

    fun captureAttachedTabThumbnail() {
        val tabId = attachedTabId ?: return
        val webView = webViews[tabId] ?: return
        if (tabId in browserViewModel.tabPageLoadErrors.value) {
            tabThumbnails.remove(tabId)
            return
        }
        if (webView.width <= 0 || webView.height <= 0) return
        runCatching {
            val scale = minOf(
                1f,
                THUMBNAIL_MAX_WIDTH_PX.toFloat() / webView.width,
                THUMBNAIL_MAX_HEIGHT_PX.toFloat() / webView.height,
            )
            val width = (webView.width * scale).toInt().coerceAtLeast(1)
            val height = (webView.height * scale).toInt().coerceAtLeast(1)
            val bitmap = createBitmap(width, height, Bitmap.Config.RGB_565)
            Canvas(bitmap).apply {
                scale(width.toFloat() / webView.width, height.toFloat() / webView.height)
                webView.draw(this)
            }
            // Do not call recycle() synchronously: Compose RenderThread or exit animations may still draw the old bitmap.
            tabThumbnails[tabId] = bitmap
        }.onFailure { Log.w(TAG, "Unable to capture tab thumbnail", it) }
    }

    fun persistAttachedSessionState() {
        attachedTabId?.let { id -> webViews[id]?.let { persistSessionState(id, it) } }
    }

    fun persistAllSessionStates() {
        webViews.forEach { (tabId, webView) -> persistSessionState(tabId, webView) }
    }

    fun reconcileWebViews(liveTabIds: Set<Long>) {
        webViews.keys.filter { it !in liveTabIds }.forEach { destroyWebView(it) }
        tabThumbnails.keys.removeAll { it !in liveTabIds }
        privateTabFavicons.keys.removeAll { it !in liveTabIds }
        if (liveTabIds.none { it < 0L }) {
            privateWebViewProfile.clearSession()
        }
    }

    fun onActivityResume() {
        if (browserRouteShown && !tabSwitcherVisible) attachedWebView()?.onResume()
    }

    fun onActivityPause() {
        webViews.values.forEach { it.onPause() }
    }

    fun onMemoryPressure() {
        clearTabThumbnails()
        evictBackgroundWebViews(maxRetained = 1)
    }

    fun onActivityDestroy(isChangingConfigurations: Boolean) {
        persistAllSessionStates()
        browserViewModel.flushTabs()
        sessionCaptureJobs.values.forEach(Job::cancel)
        sessionCaptureJobs.clear()
        cleanUpAllWebViews()
        if (!isChangingConfigurations) {
            browserViewModel.closeTabs(BrowsingMode.Private)
            privateWebViewProfile.clearSession()
        }
    }

    // ── Navigation operations ────────────────────────────────────────────

    fun loadUrlInActiveTab(url: String) {
        if (!isSafeLoadableUrl(url)) {
            Log.w(TAG, "Blocked unsafe programmatic URL")
            return
        }
        safeWebViewOperation { wv ->
            wv.post {
                wv.prepareProgrammaticNavigation(recordVisit = true)
                wv.loadUrl(url)
            }
        }
    }

    fun navigateToHome() {
        safeWebViewOperation { wv -> wv.post { loadHomePage(wv) } }
    }

    fun reloadErroredPage(allowFormResubmission: Boolean) {
        val tabId = attachedTabId ?: return
        browserViewModel.onReloadRequested(tabId)
        safeWebViewOperation { wv ->
            val client = wv.webViewClient as? NexaWebViewClient
            client?.onProgrammaticNavigation()
            if (allowFormResubmission) client?.allowNextFormResubmission()
            wv.reload()
        }
    }

    fun refreshCurrentPage() {
        safeWebViewOperation { wv ->
            val currentUrl = wv.url
            val hasLoadedPage = !currentUrl.isNullOrBlank() &&
                !currentUrl.equals("about:blank", ignoreCase = true)
            if (hasLoadedPage) {
                (wv.webViewClient as? NexaWebViewClient)?.onProgrammaticNavigation()
                wv.reload()
            } else {
                val targetUrl = tabItem(tabIdOf(wv))?.url ?: BrowserUrls.HOME
                if (URLUtil.isValidUrl(targetUrl)) {
                    wv.post {
                        wv.prepareProgrammaticNavigation(recordVisit = false)
                        wv.loadUrl(targetUrl)
                    }
                }
            }
        }
    }

    fun goForward() {
        safeWebViewOperation { wv ->
            if (wv.canGoForward()) {
                wv.prepareProgrammaticNavigation(recordVisit = false)
                wv.goForward()
            }
        }
    }

    fun exitFullscreenIfActive(): Boolean {
        val activeChromeClient = attachedWebView()?.webChromeClient as? NexaWebChromeClient
        if (activeChromeClient?.isFullscreen == true) {
            activeChromeClient.onHideCustomView()
            return true
        }
        return false
    }

    fun canGoBackInPage(): Boolean =
        attachedWebView()?.let { runCatching { it.canGoBack() }.getOrDefault(false) } == true

    fun goBackInPage() {
        safeWebViewOperation { wv ->
            wv.prepareProgrammaticNavigation(recordVisit = false)
            wv.goBack()
        }
    }

    // ── Internals ────────────────────────────────────────────────────────

    private fun createWebView(
        context: Context,
        tabId: Long,
        sessionState: ByteArray?,
        pullBridge: PullToRefreshTouchBridge,
    ): WebView {
        val tab = tabItem(tabId)
        val persistedUrl = tab?.url?.takeIf { isSafeLoadableUrl(it) } ?: BrowserUrls.HOME

        val webView = WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )

            if (tab?.isPrivate == true && !privateWebViewProfile.attach(this)) {
                destroy()
                throw IllegalStateException("Private WebView profiles are unavailable")
            }

            WebViewConfigurator.configure(this, isPrivate = tab?.isPrivate == true)
            installPullToRefreshTouchBridge(pullBridge)
            installPullToRefreshFrameObserver()
            setOnLongClickListener { onLongPress(this) }
            bindDownloadListener(this, onDownloadStarted = {}, launchDownload = { it() })

            val contentBlocker = WebViewContentBlocker(
                repository = deps.adBlockRepository,
                policyStore = deps.adBlockPolicyStore,
                stats = deps.adBlockStatsRecorder,
                assets = deps.adBlockAssets,
                blockPage = BlockedPageRenderer(context),
                isPrivate = tab?.isPrivate == true,
            )
            contentBlocker.install(this)
            contentBlockers[tabId] = contentBlocker

            val mediaProbeInstalled = deps.pageMediaProbe.install(this) { url, hasMedia ->
                browserViewModel.onPageMediaReported(tabId, url, hasMedia)
            }
            if (!mediaProbeInstalled) browserViewModel.onPageMediaProbeUnavailable(tabId)

            val historyClient = NexaWebViewClient(
                appContext = context.applicationContext,
                contentBlocker = contentBlocker,
                onPageStartedEvent = { url -> browserViewModel.onPageStarted(tabId, url) },
                onPageFinishedEvent = {
                    browserViewModel.onPageFinished(tabId, canGoBack(), canGoForward())
                },
                onNavigationConsumedEvent = {
                    browserViewModel.onPageFinished(tabId, canGoBack(), canGoForward())
                },
                onUrlUpdatedEvent = { browserViewModel.onUrlUpdated(tabId, it) },
                onPageLoadErrorChanged = { error -> browserViewModel.onPageLoadErrorChanged(tabId, error) },
                hasNetwork = deps.networkMonitor::hasAnyNetwork,
                onBlockPageBackUnavailable = { loadHomePage(this) },
                onVisitCommittedEvent = { url, isReload ->
                    browserViewModel.onVisitCommitted(tabId, url, isReload)
                    scheduleSessionCapture(tabId)
                },
                onRenderProcessGoneEvent = { handleRenderProcessGone(tabId) },
                onHistoryUpdatedEvent = {
                    browserViewModel.onHistoryUpdated(tabId, canGoBack(), canGoForward())
                },
            )
            webViewClient = historyClient

            lateinit var chromeClient: NexaWebChromeClient
            chromeClient = NexaWebChromeClient(
                activity = activity,
                webView = this,
                customViewContainer = customViewContainer,
                rootView = this,
                onProgressChangedEvent = { browserViewModel.onProgressChanged(tabId, it) },
                onFullscreenEnter = { browserViewModel.onFullscreenEnter(tabId) },
                onFullscreenExit = { browserViewModel.onFullscreenExit(tabId) },
                onProgressComplete = {},
                fileChooserLauncher = { intent -> requestFileChooser(chromeClient, intent) },
                onReceivedTitleEvent = { url, title ->
                    browserViewModel.onReceivedTitle(tabId, url, title)
                },
                onReceivedIconEvent = { url, icon ->
                    if (tabId < 0L) {
                        storePrivateTabFavicon(tabId, icon)
                    } else {
                        deps.faviconRepository.get().store(url, icon)
                    }
                },
                isAttachedToUi = { attachedTabId == tabId },
                popupWindowHandler = PopupWindowHandler(
                    contentBlocker = contentBlocker,
                    createProbeWebView = {
                        WebView(context).also { probe ->
                            if (tab?.isPrivate == true && !privateWebViewProfile.attach(probe)) {
                                probe.destroy()
                                throw IllegalStateException("Private WebView profiles are unavailable")
                            }
                        }
                    },
                    openInNewTab = { url -> browserViewModel.openPopupTab(url, openerTabId = tabId) },
                ),
                onCloseWindowEvent = { browserViewModel.closeTab(tabId) },
            )
            webChromeClient = chromeClient

            prepareProgrammaticNavigation(recordVisit = false)
            val restored = sessionState?.let { WebViewSessionState.restore(this, it) }
            when {
                restored == null -> loadUrl(persistedUrl)
                !isSafeLoadableUrl(restored.currentItem?.url) -> {
                    clearHistory()
                    historyClient.suppressNextVisitCommit = true
                    loadUrl(persistedUrl)
                }
            }
        }

        webViews[tabId] = webView
        return webView
    }

    private fun loadHomePage(webView: WebView) {
        webView.prepareProgrammaticNavigation(recordVisit = false)
        webView.loadUrl(browserViewModel.homePageUrl.value)
    }

    private fun WebView.prepareProgrammaticNavigation(recordVisit: Boolean) {
        val client = webViewClient as? NexaWebViewClient ?: return
        client.onProgrammaticNavigation()
        if (!recordVisit) client.suppressNextVisitCommit = true
    }

    private fun safeWebViewOperation(operation: (WebView) -> Unit) {
        try {
            val wv = attachedWebView() ?: return
            operation(wv)
        } catch (e: Exception) {
            Log.e(TAG, "WebView operation failed: ${e.message}", e)
        }
    }

    private fun storePrivateTabFavicon(tabId: Long, source: Bitmap?) {
        source ?: return
        runCatching {
            val ratio = minOf(
                1f,
                PRIVATE_FAVICON_MAX_SIZE_PX.toFloat() / maxOf(source.width, source.height),
            )
            val width = (source.width * ratio).toInt().coerceAtLeast(1)
            val height = (source.height * ratio).toInt().coerceAtLeast(1)
            val scaled = source.scale(width, height)
            val ownedCopy = scaled.copy(Bitmap.Config.ARGB_8888, false)
            if (scaled !== source && scaled !== ownedCopy && !scaled.isRecycled) scaled.recycle()
            privateTabFavicons[tabId] = ownedCopy
        }.onFailure { Log.w(TAG, "Unable to retain private favicon", it) }
    }

    private fun clearTabThumbnails() {
        tabThumbnails.clear()
    }

    private fun clearPrivateTabFavicons() {
        privateTabFavicons.clear()
    }

    private fun cleanUpAllWebViews() {
        webViews.keys.toList().forEach { destroyWebView(it) }
        webViews.clear()
        contentBlockers.clear()
        attachedTabId = null
        customViewContainer.removeAllViews()
        clearTabThumbnails()
        clearPrivateTabFavicons()
    }

    private fun evictBackgroundWebViews(maxRetained: Int) {
        val protectedId = attachedTabId
        while (webViews.size > maxRetained.coerceAtLeast(1)) {
            val candidate = webViews.keys.firstOrNull { it != protectedId } ?: break
            webViews[candidate]?.let { persistSessionState(candidate, it) }
            destroyWebView(candidate, removeVisuals = false)
        }
    }

    private fun persistSessionState(tabId: Long, webView: WebView) {
        sessionCaptureJobs.remove(tabId)?.cancel()
        WebViewSessionState.capture(webView)?.let { browserViewModel.saveTabSessionState(tabId, it) }
    }

    private fun scheduleSessionCapture(tabId: Long) {
        sessionCaptureJobs.remove(tabId)?.cancel()
        sessionCaptureJobs[tabId] = lifecycleScope.launch {
            delay(SESSION_CAPTURE_DEBOUNCE_MS)
            sessionCaptureJobs.remove(tabId)
            webViews[tabId]?.let { persistSessionState(tabId, it) }
        }
    }

    private fun destroyWebView(tabId: Long, removeVisuals: Boolean = true) {
        if (removeVisuals) {
            tabThumbnails.remove(tabId)
            privateTabFavicons.remove(tabId)
        }
        sessionCaptureJobs.remove(tabId)?.cancel()
        contentBlockers.remove(tabId)
        val webView = webViews.remove(tabId) ?: return
        try {
            if (pendingFileChooserClient === webView.webChromeClient) {
                pendingFileChooserClient = null
            }
            (webView.webChromeClient as? NexaWebChromeClient)?.dispose()
            webView.apply {
                stopLoading()
                webViewClient = DESTROYING_WEB_VIEW_CLIENT
                webChromeClient = WebChromeClient()
                clearHistory()
                onPause()
                (parent as? ViewGroup)?.removeView(this)
                destroy()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error destroying WebView for tab $tabId: ${e.message}", e)
        }
        if (attachedTabId == tabId) attachedTabId = null
    }

    private fun handleRenderProcessGone(tabId: Long) {
        Log.w(TAG, "Recreating WebView for tab $tabId after renderer death")
        destroyWebView(tabId)
        webViewGeneration.intValue++
    }

    private companion object {
        const val TAG = "BrowserWebViewPool"
        val NO_BLOCKED_REQUESTS: StateFlow<Int> = MutableStateFlow(0)
        const val SESSION_CAPTURE_DEBOUNCE_MS = 1_500L
        const val THUMBNAIL_MAX_WIDTH_PX = 240
        const val THUMBNAIL_MAX_HEIGHT_PX = 360
        const val PRIVATE_FAVICON_MAX_SIZE_PX = 64
        const val MAX_MATERIALIZED_WEBVIEWS = 4

        @SuppressLint("MissingOnRenderProcessGone")
        val DESTROYING_WEB_VIEW_CLIENT = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean = true
        }
    }
}
