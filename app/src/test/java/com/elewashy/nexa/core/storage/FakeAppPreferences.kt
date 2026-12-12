package com.elewashy.nexa.core.storage

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** In-memory [AppPreferences] test double backed by a single [MutableStateFlow]. */
class FakeAppPreferences(initial: AppSettings = AppSettings()) : AppPreferences {

    private val state = MutableStateFlow(initial)
    override val settings: Flow<AppSettings> = state

    override val themeMode: Flow<Int> = state.map { it.themeMode }.distinctUntilChanged()
    override val hasStoredThemeMode: Flow<Boolean> = state.map { it.hasStoredThemeMode }.distinctUntilChanged()
    override val dynamicColor: Flow<Boolean> = state.map { it.dynamicColor }.distinctUntilChanged()
    override val pureBlack: Flow<Boolean> = state.map { it.pureBlack }.distinctUntilChanged()
    override val highRefreshRate: Flow<Boolean> = state.map { it.highRefreshRate }.distinctUntilChanged()
    override val selectedThemeColor: Flow<Int> = state.map { it.selectedThemeColor }.distinctUntilChanged()
    override val onboardingCompleted: Flow<Boolean> = state.map { it.onboardingCompleted }.distinctUntilChanged()
    override val languageTag: Flow<String?> = state.map { it.languageTag }.distinctUntilChanged()
    override val autoUpdateCheck: Flow<Boolean> = state.map { it.autoUpdateCheck }.distinctUntilChanged()
    override val showUpdateDialogOnLaunch: Flow<Boolean> = state.map { it.showUpdateDialogOnLaunch }.distinctUntilChanged()
    override val videoDownloadButton: Flow<Boolean> = state.map { it.videoDownloadButton }.distinctUntilChanged()
    override val browserNavigationBarPosition: Flow<Int> = state.map { it.browserNavigationBarPosition }.distinctUntilChanged()
    override val selectedSearchEngine: Flow<Int> = state.map { it.selectedSearchEngine }.distinctUntilChanged()
    override val homePageUrl: Flow<String?> = state.map { it.homePageUrl }.distinctUntilChanged()
    override val downloadManagerLayout: Flow<Int> = state.map { it.downloadManagerLayout }.distinctUntilChanged()
    override val bookmarkSort: Flow<String?> = state.map { it.bookmarkSort }.distinctUntilChanged()
    override val bookmarkViewMode: Flow<String?> = state.map { it.bookmarkViewMode }.distinctUntilChanged()
    override val maxConcurrentDownloads: Flow<Int> = state.map { it.maxConcurrentDownloads }.distinctUntilChanged()
    override val downloadFilterIds: Flow<Set<String>> = state.map { it.downloadFilterIds }.distinctUntilChanged()
    override val downloadSpeedLimitBytesPerSecond: Flow<Long> = state.map { it.downloadSpeedLimitBytesPerSecond }.distinctUntilChanged()
    override val autoRetryDownloads: Flow<Boolean> = state.map { it.autoRetryDownloads }.distinctUntilChanged()
    override val visualVideoPresentation: Flow<Boolean> = state.map { it.visualVideoPresentation }.distinctUntilChanged()
    override val showDownloadFilterCounts: Flow<Boolean> = state.map { it.showDownloadFilterCounts }.distinctUntilChanged()
    override val filterUpdateIntervalHours: Flow<Int> = state.map { it.filterUpdateIntervalHours }.distinctUntilChanged()
    override val adBlockEnabled: Flow<Boolean> = state.map { it.adBlockEnabled }.distinctUntilChanged()
    override val adBlockTrustCustomRules: Flow<Boolean> = state.map { it.adBlockTrustCustomRules }.distinctUntilChanged()

    override suspend fun setThemeMode(mode: Int) = state.update { it.copy(themeMode = mode, hasStoredThemeMode = true) }
    override suspend fun setDynamicColor(enabled: Boolean) = state.update { it.copy(dynamicColor = enabled) }
    override suspend fun setPureBlack(enabled: Boolean) = state.update { it.copy(pureBlack = enabled) }
    override suspend fun setHighRefreshRate(enabled: Boolean) = state.update { it.copy(highRefreshRate = enabled) }
    override suspend fun setSelectedThemeColor(color: Int) = state.update { it.copy(selectedThemeColor = color) }
    override suspend fun setOnboardingCompleted() = state.update { it.copy(onboardingCompleted = true) }
    override suspend fun setLanguageTag(tag: String?) = state.update { it.copy(languageTag = tag) }
    override suspend fun setAutoUpdateCheck(enabled: Boolean) = state.update { it.copy(autoUpdateCheck = enabled) }
    override suspend fun setShowUpdateDialogOnLaunch(enabled: Boolean) = state.update { it.copy(showUpdateDialogOnLaunch = enabled) }
    override suspend fun setIncludePreReleaseUpdates(enabled: Boolean) = state.update { it.copy(includePreReleaseUpdates = enabled) }
    override suspend fun setPreReleaseInstallationMode(mode: Int) = state.update { it.copy(preReleaseInstallationMode = mode) }
    override suspend fun setVideoDownloadButton(enabled: Boolean) = state.update { it.copy(videoDownloadButton = enabled) }
    override suspend fun setBrowserNavigationBarPosition(position: Int) = state.update { it.copy(browserNavigationBarPosition = position) }
    override suspend fun setSelectedSearchEngine(engine: Int) = state.update { it.copy(selectedSearchEngine = engine) }
    override suspend fun setHomePageUrl(url: String?) = state.update { it.copy(homePageUrl = url) }
    override suspend fun setDownloadManagerLayout(layout: Int) = state.update { it.copy(downloadManagerLayout = layout) }
    override suspend fun setBookmarkSort(name: String) = state.update { it.copy(bookmarkSort = name) }
    override suspend fun setBookmarkViewMode(name: String) = state.update { it.copy(bookmarkViewMode = name) }
    override suspend fun setMaxConcurrentDownloads(value: Int) = state.update { it.copy(maxConcurrentDownloads = value) }
    override suspend fun setDownloadFilterIds(ids: Set<String>) = state.update { it.copy(downloadFilterIds = ids) }
    override suspend fun setDownloadSpeedLimitBytesPerSecond(value: Long) = state.update { it.copy(downloadSpeedLimitBytesPerSecond = value) }
    override suspend fun setAutoRetryDownloads(enabled: Boolean) = state.update { it.copy(autoRetryDownloads = enabled) }
    override suspend fun setVisualVideoPresentation(enabled: Boolean) = state.update { it.copy(visualVideoPresentation = enabled) }
    override suspend fun setShowDownloadFilterCounts(show: Boolean) = state.update { it.copy(showDownloadFilterCounts = show) }
    override suspend fun setFilterUpdateIntervalHours(hours: Int) = state.update { it.copy(filterUpdateIntervalHours = hours) }
    override suspend fun setAdBlockEnabled(enabled: Boolean) = state.update { it.copy(adBlockEnabled = enabled) }
    override suspend fun setAdBlockTrustCustomRules(trusted: Boolean) = state.update { it.copy(adBlockTrustCustomRules = trusted) }
}
