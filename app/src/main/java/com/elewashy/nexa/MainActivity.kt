package com.elewashy.nexa

import android.app.UiModeManager
import android.content.ActivityNotFoundException
import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.webkit.WebView
import androidx.activity.compose.ReportDrawn
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.elewashy.nexa.core.display.RefreshRateManager
import com.elewashy.nexa.core.storage.AppPreferences
import com.elewashy.nexa.feature.adblock.data.FilterUpdateScheduler
import com.elewashy.nexa.feature.adblock.presentation.SiteAdBlockMenuViewModel
import com.elewashy.nexa.feature.adblock.presentation.adBlockEntries
import com.elewashy.nexa.feature.bookmarks.presentation.BookmarksRoute
import com.elewashy.nexa.feature.browser.data.image.InlineImageRepository
import com.elewashy.nexa.feature.browser.presentation.BrowserViewModel
import com.elewashy.nexa.feature.browser.presentation.contextmenu.BrowserContextMenuState
import com.elewashy.nexa.feature.browser.presentation.contextmenu.ContextMenuHandler
import com.elewashy.nexa.feature.browser.presentation.contextmenu.LongPressHandling
import com.elewashy.nexa.feature.browser.presentation.screen.BrowserRoute
import com.elewashy.nexa.feature.browser.presentation.webview.BrowserWebViewDependencies
import com.elewashy.nexa.feature.browser.presentation.webview.BrowserWebViewPool
import com.elewashy.nexa.feature.downloads.data.DownloadRepository
import com.elewashy.nexa.feature.downloads.presentation.downloadsEntries
import com.elewashy.nexa.feature.downloads.presentation.service.DownloadService
import com.elewashy.nexa.feature.history.presentation.HistoryRoute
import com.elewashy.nexa.feature.onboarding.presentation.OnboardingFlow
import com.elewashy.nexa.feature.settings.presentation.settingsEntries
import com.elewashy.nexa.feature.update.presentation.UpdateCheckViewModel
import com.elewashy.nexa.feature.update.presentation.UpdateScreen
import com.elewashy.nexa.feature.update.presentation.components.AvailableUpdateDialog
import com.elewashy.nexa.ui.common.observeWindowPolicies
import com.elewashy.nexa.ui.navigation.AppNavDisplay
import com.elewashy.nexa.ui.navigation.AppRoute
import com.elewashy.nexa.ui.navigation.BrowserEntryMetadata
import com.elewashy.nexa.ui.navigation.rememberAppNavigator
import com.elewashy.nexa.ui.startup.StartupDestination
import com.elewashy.nexa.ui.startup.StartupHost
import com.elewashy.nexa.ui.startup.StartupViewModel
import com.elewashy.nexa.ui.theme.AppTheme
import com.elewashy.nexa.ui.theme.NexaTheme
import com.elewashy.nexa.ui.theme.toUiModeNightMode
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Single Compose host Activity for startup, app-wide navigation, and WebView lifecycle. */
@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    private val startupViewModel: StartupViewModel by viewModels()
    private val browserViewModel: BrowserViewModel by viewModels()
    private val updateCheckViewModel: UpdateCheckViewModel by viewModels()
    private val siteAdBlockMenuViewModel: SiteAdBlockMenuViewModel by viewModels()

    @Inject lateinit var webViewDependencies: BrowserWebViewDependencies
    @Inject lateinit var filterUpdateScheduler: FilterUpdateScheduler
    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var refreshRateManager: RefreshRateManager
    @Inject lateinit var inlineImageRepository: InlineImageRepository
    @Inject lateinit var downloadRepository: dagger.Lazy<DownloadRepository>

    private val contextMenu = BrowserContextMenuState()
    private val contextMenuHandler = ContextMenuHandler()
    private lateinit var webViewPool: BrowserWebViewPool
    private lateinit var fileChooserLauncher: ActivityResultLauncher<Intent>
    private var requestedRoute by mutableStateOf<AppRoute?>(null)
    private var appliedNightMode: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        installSplashPolicy(splashScreen)
        filterUpdateScheduler.start()
        lifecycleScope.launch(Dispatchers.IO) {
            webViewDependencies.adBlockAssets.warmUp()
            webViewDependencies.pageMediaProbe.warmUp()
        }
        enableEdgeToEdge()

        fileChooserLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            webViewPool.onFileChooserResult(result.data, result.resultCode)
        }

        webViewPool = BrowserWebViewPool(
            activity = this,
            lifecycleScope = lifecycleScope,
            lifecycle = lifecycle,
            browserViewModel = browserViewModel,
            deps = webViewDependencies,
            onLongPress = ::openContextMenu,
            onDismissContextMenu = contextMenu::dismiss,
            launchFileChooser = ::launchFileChooser,
        )

        observeWindowPolicies(appPreferences, refreshRateManager)
        observeThemeModeForSystemWindows()
        observeKeepScreenOn()
        observeNavigationEvents()
        observeTabListForWebViewCleanup()

        setContent {
            NexaTheme {
                val destination by startupViewModel.destination.collectAsStateWithLifecycle()
                StartupHost(
                    destination = destination,
                    modifier = Modifier.fillMaxSize(),
                    onboarding = {
                        ReportDrawn()
                        OnboardingFlow()
                    },
                    browser = { BrowserApp() },
                )
            }
        }

        if (savedInstanceState == null) handleIntent(intent)
    }

    @Composable
    private fun BrowserApp() {
        val workspaceRestored by remember {
            browserViewModel.workspace.map { it.isRestored }.distinctUntilChanged()
        }.collectAsStateWithLifecycle(initialValue = false)
        ReportDrawnWhen { workspaceRestored }

        val navigator = rememberAppNavigator()
        val currentRoute = navigator.currentRoute

        LaunchedEffect(requestedRoute) {
            val route = requestedRoute ?: return@LaunchedEffect
            navigator.navigate(route)
            requestedRoute = null
        }

        AppNavDisplay(
            navigator = navigator,
            modifier = Modifier.fillMaxSize(),
        ) {
            entry<AppRoute.Browser>(metadata = BrowserEntryMetadata) {
                BrowserRoute(
                    isTopDestination = currentRoute == AppRoute.Browser,
                    browserViewModel = browserViewModel,
                    siteAdBlockMenuViewModel = siteAdBlockMenuViewModel,
                    webViewPool = webViewPool,
                    contextMenu = contextMenu,
                    contextMenuHandler = contextMenuHandler,
                    appPreferences = appPreferences,
                    inlineImageRepository = inlineImageRepository,
                    downloadRepository = downloadRepository,
                    onSystemBack = { onBackPressedDispatcher.onBackPressed() },
                    onMoveTaskToBack = { moveTaskToBack(true) },
                    onNavigate = navigator::navigate,
                )
            }

            entry<AppRoute.History> {
                HistoryRoute(
                    onBackClick = navigator::back,
                    onOpenUrl = { url ->
                        webViewPool.loadUrlInActiveTab(url)
                        navigator.back()
                    },
                )
            }

            entry<AppRoute.Bookmarks> {
                BookmarksRoute(
                    onBackClick = navigator::back,
                    onOpenUrl = { url ->
                        webViewPool.loadUrlInActiveTab(url)
                        navigator.back()
                    },
                )
            }

            entry<AppRoute.Update> { route ->
                UpdateScreen(
                    assetName = route.assetName,
                    viewModel = hiltViewModel(),
                    onBackClick = navigator::back,
                )
            }

            downloadsEntries(navigator)
            adBlockEntries(navigator)
            settingsEntries(
                navigator = navigator,
                onUpdateClick = { asset -> navigator.navigate(AppRoute.Update(asset)) },
            )
        }

        if (currentRoute == AppRoute.Browser) {
            val showUpdateDialog by updateCheckViewModel.showUpdateDialog.collectAsStateWithLifecycle()
            val updateVersion by updateCheckViewModel.version.collectAsStateWithLifecycle()
            val availableVersion = updateVersion
            if (showUpdateDialog && availableVersion != null) {
                AvailableUpdateDialog(
                    onDismiss = updateCheckViewModel::dismissDialog,
                    onConfirm = { navigator.navigate(AppRoute.Update()) },
                    setShowUpdateDialogOnLaunch = updateCheckViewModel::setShowUpdateDialogOnLaunch,
                    newVersion = availableVersion,
                )
            }
        }
    }

    private fun installSplashPolicy(splashScreen: SplashScreen) {
        val holdUntil = SystemClock.uptimeMillis() + SPLASH_MAX_HOLD_MS
        val destination = startupViewModel.destination
        splashScreen.setKeepOnScreenCondition {
            SystemClock.uptimeMillis() < holdUntil && when (destination.value) {
                StartupDestination.Loading -> true
                StartupDestination.Onboarding -> false
                StartupDestination.Browser -> !browserViewModel.workspace.value.isRestored
            }
        }
        splashScreen.setOnExitAnimationListener { provider ->
            provider.view.animate()
                .alpha(0f)
                .setDuration(SPLASH_EXIT_DURATION_MS)
                .setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f))
                .withEndAction(provider::remove)
                .start()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        webViewPool.onActivityResume()
    }

    override fun onPause() {
        super.onPause()
        webViewPool.onActivityPause()
    }

    override fun onStop() {
        super.onStop()
        webViewPool.persistAllSessionStates()
        browserViewModel.flushTabs()
        webViewDependencies.adBlockStatsRecorder.flushNow()
    }

    override fun onDestroy() {
        contextMenuHandler.dispose()
        webViewPool.onActivityDestroy(isChangingConfigurations)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onDestroy()
    }

    @Suppress("DEPRECATION") // Foreground trim levels still fire on API 26–33.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            webViewPool.onMemoryPressure()
        }
    }

    override fun onLowMemory() {
        webViewPool.onMemoryPressure()
        super.onLowMemory()
    }

    private fun openContextMenu(webView: WebView): Boolean {
        val mode = webViewPool.tabItem(webViewPool.tabIdOf(webView))?.browsingMode ?: return false
        val handling = contextMenuHandler.begin(webView) { probeId, link ->
            contextMenu.settleProbe(probeId, link)
        }
        return when (handling) {
            LongPressHandling.NotHandled -> false
            is LongPressHandling.Handled -> {
                contextMenu.show(
                    probeId = handling.probeId,
                    target = handling.target,
                    mode = mode,
                    privateBrowsingAvailable = webViewPool.privateWebViewProfile.isSupported,
                )
                true
            }
        }
    }

    private fun launchFileChooser(chooserIntent: Intent): Boolean = try {
        fileChooserLauncher.launch(chooserIntent)
        true
    } catch (e: ActivityNotFoundException) {
        Log.w(TAG, "No app available to pick files", e)
        false
    } catch (e: Exception) {
        Log.e(TAG, "Failed to launch file chooser: ${e.message}", e)
        false
    }

    private fun observeNavigationEvents() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                browserViewModel.navigationEvent.collect { url ->
                    webViewPool.loadUrlInActiveTab(url)
                }
            }
        }
    }

    private fun observeTabListForWebViewCleanup() {
        lifecycleScope.launch {
            browserViewModel.workspace.collect { workspace ->
                webViewPool.reconcileWebViews(workspace.tabs.map { it.id }.toSet())
            }
        }
    }

    private fun observeThemeModeForSystemWindows() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val uiModeManager = getSystemService(UiModeManager::class.java) ?: return
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                appPreferences.themeMode
                    .map { AppTheme.fromPreferenceValue(it).toUiModeNightMode() }
                    .distinctUntilChanged()
                    .collect { nightMode ->
                        if (appliedNightMode != nightMode) {
                            uiModeManager.setApplicationNightMode(nightMode)
                            appliedNightMode = nightMode
                        }
                    }
            }
        }
    }

    private fun observeKeepScreenOn() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                browserViewModel.uiState
                    .map { it.keepScreenOn }
                    .distinctUntilChanged()
                    .collect { keepScreenOn ->
                        if (keepScreenOn) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                    }
            }
        }
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == DownloadService.ACTION_OPEN_DOWNLOADS) {
            requestedRoute = AppRoute.Downloads()
        }
    }

    private companion object {
        const val TAG = "MainActivity"
        const val SPLASH_MAX_HOLD_MS = 500L
        const val SPLASH_EXIT_DURATION_MS = 180L
    }
}
