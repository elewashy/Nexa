package com.elewashy.nexa.core.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.elewashy.nexa.core.theme.DEFAULT_THEME_COLOR_ARGB
import com.elewashy.nexa.feature.browser.domain.model.BrowserNavigationBarPosition
import com.elewashy.nexa.feature.adblock.domain.model.FilterUpdateInterval
import com.elewashy.nexa.feature.browser.domain.model.HomePageUrls
import com.elewashy.nexa.feature.browser.domain.model.SearchEngine
import com.elewashy.nexa.feature.downloads.domain.model.DownloadFilterCategory
import com.elewashy.nexa.feature.downloads.domain.model.DownloadSettingsDefaults
import com.elewashy.nexa.ui.theme.AppThemeMode
import com.elewashy.nexa.feature.update.domain.model.UpdateInstallationMode
import com.elewashy.nexa.core.common.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** DataStore-backed implementation of [AppPreferences]. */
@Singleton
class DataStoreAppPreferences @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    @param:ApplicationContext private val context: Context,
    @param:ApplicationScope private val appScope: CoroutineScope,
) : AppPreferences {

    override val settings: Flow<AppSettings> = dataStore.data.map { prefs -> prefs.toAppSettings() }
        .distinctUntilChanged()

    init {
        appScope.launch {
            // One-time migration: seed DataStore from legacy SharedPrefs on pre-DataStore installs.
            if (!hasStoredThemeMode.first()) {
                setThemeMode(ThemeModeSeed.readThemeAppearance(context).themeMode)
            }
            dataStore.data
                .map { prefs ->
                    ThemeAppearance(
                        themeMode = prefs[KEY_THEME_MODE] ?: AppThemeMode.SYSTEM,
                        dynamicColor = prefs[KEY_DYNAMIC_COLOR] ?: true,
                        pureBlack = prefs[KEY_PURE_BLACK] ?: false,
                        selectedThemeColor = prefs[KEY_SELECTED_THEME_COLOR] ?: DEFAULT_THEME_COLOR_ARGB,
                    )
                }
                .distinctUntilChanged()
                .collect { appearance ->
                    ThemeModeSeed.mirrorAll(
                        context = context,
                        themeMode = appearance.themeMode,
                        dynamicColor = appearance.dynamicColor,
                        pureBlack = appearance.pureBlack,
                        selectedThemeColor = appearance.selectedThemeColor,
                    )
                }
        }
    }

    override val themeMode: Flow<Int> =
        dataStore.data.map { it[KEY_THEME_MODE] ?: AppThemeMode.SYSTEM }.distinctUntilChanged()
    override val hasStoredThemeMode: Flow<Boolean> =
        dataStore.data.map { it.contains(KEY_THEME_MODE) }.distinctUntilChanged()
    override val dynamicColor: Flow<Boolean> =
        dataStore.data.map { it[KEY_DYNAMIC_COLOR] ?: true }.distinctUntilChanged()
    override val pureBlack: Flow<Boolean> =
        dataStore.data.map { it[KEY_PURE_BLACK] ?: false }.distinctUntilChanged()
    override val highRefreshRate: Flow<Boolean> =
        dataStore.data.map { it[KEY_HIGH_REFRESH_RATE] ?: true }.distinctUntilChanged()
    override val selectedThemeColor: Flow<Int> =
        dataStore.data.map { it[KEY_SELECTED_THEME_COLOR] ?: DEFAULT_THEME_COLOR_ARGB }.distinctUntilChanged()
    override val onboardingCompleted: Flow<Boolean> =
        dataStore.data.map { it[KEY_ONBOARDING_COMPLETED] ?: false }.distinctUntilChanged()
    override val languageTag: Flow<String?> =
        dataStore.data.map { it[KEY_LANGUAGE_TAG] }.distinctUntilChanged()
    override val autoUpdateCheck: Flow<Boolean> =
        dataStore.data.map { it[KEY_AUTO_UPDATE_CHECK] ?: true }.distinctUntilChanged()
    override val showUpdateDialogOnLaunch: Flow<Boolean> =
        dataStore.data.map { it[KEY_SHOW_UPDATE_DIALOG_ON_LAUNCH] ?: true }.distinctUntilChanged()
    override val videoDownloadButton: Flow<Boolean> =
        dataStore.data.map { it[KEY_VIDEO_DOWNLOAD_BUTTON] ?: true }.distinctUntilChanged()
    override val browserNavigationBarPosition: Flow<Int> =
        dataStore.data.map {
            BrowserNavigationBarPosition.fromStoredValue(
                it[KEY_BROWSER_NAVIGATION_BAR_POSITION] ?: BrowserNavigationBarPosition.Bottom.storedValue
            ).storedValue
        }.distinctUntilChanged()
    override val selectedSearchEngine: Flow<Int> =
        dataStore.data.map {
            SearchEngine.fromStoredValue(
                it[KEY_SELECTED_SEARCH_ENGINE] ?: SearchEngine.DEFAULT.storedValue
            ).storedValue
        }.distinctUntilChanged()
    override val homePageUrl: Flow<String?> =
        dataStore.data.map { it[KEY_HOME_PAGE_URL]?.let(HomePageUrls::normalize) }.distinctUntilChanged()
    override val downloadManagerLayout: Flow<Int> =
        dataStore.data.map { it[KEY_DOWNLOAD_MANAGER_LAYOUT] ?: 0 }.distinctUntilChanged()
    override val bookmarkSort: Flow<String?> =
        dataStore.data.map { it[KEY_BOOKMARK_SORT] }.distinctUntilChanged()
    override val bookmarkViewMode: Flow<String?> =
        dataStore.data.map { it[KEY_BOOKMARK_VIEW_MODE] }.distinctUntilChanged()
    override val maxConcurrentDownloads: Flow<Int> =
        dataStore.data.map {
            DownloadSettingsDefaults.clampConcurrentDownloads(
                it[KEY_MAX_CONCURRENT_DOWNLOADS] ?: DownloadSettingsDefaults.DEFAULT_CONCURRENT_DOWNLOADS
            )
        }.distinctUntilChanged()
    override val downloadFilterIds: Flow<Set<String>> =
        dataStore.data.map { prefs ->
            (prefs[KEY_DOWNLOAD_FILTER_IDS] ?: DownloadSettingsDefaults.DEFAULT_FILTER_IDS)
                .filterTo(linkedSetOf()) { it in KNOWN_DOWNLOAD_FILTER_IDS }
        }.distinctUntilChanged()
    override val downloadSpeedLimitBytesPerSecond: Flow<Long> =
        dataStore.data.map {
            DownloadSettingsDefaults.sanitizeSpeedLimit(
                it[KEY_DOWNLOAD_SPEED_LIMIT] ?: DownloadSettingsDefaults.UNLIMITED_SPEED_BYTES_PER_SECOND
            )
        }.distinctUntilChanged()
    override val autoRetryDownloads: Flow<Boolean> =
        dataStore.data.map { it[KEY_AUTO_RETRY_DOWNLOADS] ?: true }.distinctUntilChanged()
    override val visualVideoPresentation: Flow<Boolean> =
        dataStore.data.map { it[KEY_VISUAL_VIDEO_PRESENTATION] ?: true }.distinctUntilChanged()
    override val showDownloadFilterCounts: Flow<Boolean> =
        dataStore.data.map { it[KEY_SHOW_DOWNLOAD_FILTER_COUNTS] ?: true }.distinctUntilChanged()
    override val filterUpdateIntervalHours: Flow<Int> =
        dataStore.data.map {
            FilterUpdateInterval.fromStoredValue(
                it[KEY_FILTER_UPDATE_INTERVAL_HOURS] ?: FilterUpdateInterval.DEFAULT.hours
            ).hours
        }.distinctUntilChanged()
    override val adBlockEnabled: Flow<Boolean> =
        dataStore.data.map { it[KEY_ADBLOCK_ENABLED] ?: true }.distinctUntilChanged()
    override val adBlockTrustCustomRules: Flow<Boolean> =
        dataStore.data.map { it[KEY_ADBLOCK_TRUST_CUSTOM_RULES] ?: false }.distinctUntilChanged()

    override suspend fun setThemeMode(mode: Int) {
        ThemeModeSeed.mirrorThemeMode(context, mode)
        dataStore.edit { prefs -> prefs[KEY_THEME_MODE] = mode }
    }

    override suspend fun setDynamicColor(enabled: Boolean) {
        ThemeModeSeed.mirrorDynamicColor(context, enabled)
        dataStore.edit { prefs -> prefs[KEY_DYNAMIC_COLOR] = enabled }
    }

    override suspend fun setPureBlack(enabled: Boolean) {
        ThemeModeSeed.mirrorPureBlack(context, enabled)
        dataStore.edit { prefs -> prefs[KEY_PURE_BLACK] = enabled }
    }

    override suspend fun setHighRefreshRate(enabled: Boolean) {
        dataStore.edit { it[KEY_HIGH_REFRESH_RATE] = enabled }
    }

    override suspend fun setSelectedThemeColor(color: Int) {
        ThemeModeSeed.mirrorSelectedThemeColor(context, color)
        dataStore.edit { prefs -> prefs[KEY_SELECTED_THEME_COLOR] = color }
    }

    override suspend fun setOnboardingCompleted() {
        dataStore.edit { it[KEY_ONBOARDING_COMPLETED] = true }
    }

    override suspend fun setLanguageTag(tag: String?) {
        dataStore.edit { prefs -> if (tag == null) prefs.remove(KEY_LANGUAGE_TAG) else prefs[KEY_LANGUAGE_TAG] = tag }
    }

    override suspend fun setAutoUpdateCheck(enabled: Boolean) {
        dataStore.edit { it[KEY_AUTO_UPDATE_CHECK] = enabled }
    }

    override suspend fun setShowUpdateDialogOnLaunch(enabled: Boolean) {
        dataStore.edit { it[KEY_SHOW_UPDATE_DIALOG_ON_LAUNCH] = enabled }
    }

    override suspend fun setIncludePreReleaseUpdates(enabled: Boolean) {
        dataStore.edit { it[KEY_INCLUDE_PRERELEASE_UPDATES] = enabled }
    }

    override suspend fun setPreReleaseInstallationMode(mode: Int) {
        dataStore.edit { it[KEY_PRERELEASE_INSTALLATION_MODE] = UpdateInstallationMode.fromStoredValue(mode).storedValue }
    }

    override suspend fun setVideoDownloadButton(enabled: Boolean) {
        dataStore.edit { it[KEY_VIDEO_DOWNLOAD_BUTTON] = enabled }
    }

    override suspend fun setBrowserNavigationBarPosition(position: Int) {
        dataStore.edit { it[KEY_BROWSER_NAVIGATION_BAR_POSITION] = BrowserNavigationBarPosition.fromStoredValue(position).storedValue }
    }

    override suspend fun setSelectedSearchEngine(engine: Int) {
        dataStore.edit { it[KEY_SELECTED_SEARCH_ENGINE] = SearchEngine.fromStoredValue(engine).storedValue }
    }

    override suspend fun setHomePageUrl(url: String?) {
        // Stored normalized; anything that is not a web address resets to the engine's home page.
        val normalized = url?.let(HomePageUrls::normalize)
        dataStore.edit { prefs ->
            if (normalized == null) prefs.remove(KEY_HOME_PAGE_URL) else prefs[KEY_HOME_PAGE_URL] = normalized
        }
    }

    override suspend fun setDownloadManagerLayout(layout: Int) {
        dataStore.edit { it[KEY_DOWNLOAD_MANAGER_LAYOUT] = layout }
    }

    override suspend fun setBookmarkSort(name: String) {
        dataStore.edit { it[KEY_BOOKMARK_SORT] = name }
    }

    override suspend fun setBookmarkViewMode(name: String) {
        dataStore.edit { it[KEY_BOOKMARK_VIEW_MODE] = name }
    }

    override suspend fun setMaxConcurrentDownloads(value: Int) {
        dataStore.edit { it[KEY_MAX_CONCURRENT_DOWNLOADS] = DownloadSettingsDefaults.clampConcurrentDownloads(value) }
    }

    override suspend fun setDownloadFilterIds(ids: Set<String>) {
        dataStore.edit { it[KEY_DOWNLOAD_FILTER_IDS] = ids.filterTo(linkedSetOf()) { id -> id in KNOWN_DOWNLOAD_FILTER_IDS } }
    }

    override suspend fun setDownloadSpeedLimitBytesPerSecond(value: Long) {
        dataStore.edit { it[KEY_DOWNLOAD_SPEED_LIMIT] = DownloadSettingsDefaults.sanitizeSpeedLimit(value) }
    }

    override suspend fun setAutoRetryDownloads(enabled: Boolean) {
        dataStore.edit { it[KEY_AUTO_RETRY_DOWNLOADS] = enabled }
    }

    override suspend fun setVisualVideoPresentation(enabled: Boolean) {
        dataStore.edit { it[KEY_VISUAL_VIDEO_PRESENTATION] = enabled }
    }

    override suspend fun setShowDownloadFilterCounts(show: Boolean) {
        dataStore.edit { it[KEY_SHOW_DOWNLOAD_FILTER_COUNTS] = show }
    }

    override suspend fun setFilterUpdateIntervalHours(hours: Int) {
        dataStore.edit { it[KEY_FILTER_UPDATE_INTERVAL_HOURS] = FilterUpdateInterval.fromStoredValue(hours).hours }
    }

    override suspend fun setAdBlockEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_ADBLOCK_ENABLED] = enabled }
    }

    override suspend fun setAdBlockTrustCustomRules(trusted: Boolean) {
        dataStore.edit { it[KEY_ADBLOCK_TRUST_CUSTOM_RULES] = trusted }
    }

    private fun Preferences.toAppSettings(): AppSettings = AppSettings(
            themeMode = this[KEY_THEME_MODE] ?: AppThemeMode.SYSTEM,
            hasStoredThemeMode = contains(KEY_THEME_MODE),
            dynamicColor = this[KEY_DYNAMIC_COLOR] ?: true,
            pureBlack = this[KEY_PURE_BLACK] ?: false,
            highRefreshRate = this[KEY_HIGH_REFRESH_RATE] ?: true,
            selectedThemeColor = this[KEY_SELECTED_THEME_COLOR] ?: DEFAULT_THEME_COLOR_ARGB,
            onboardingCompleted = this[KEY_ONBOARDING_COMPLETED] ?: false,
            languageTag = this[KEY_LANGUAGE_TAG],
            autoUpdateCheck = this[KEY_AUTO_UPDATE_CHECK] ?: true,
            showUpdateDialogOnLaunch = this[KEY_SHOW_UPDATE_DIALOG_ON_LAUNCH] ?: true,
            includePreReleaseUpdates = this[KEY_INCLUDE_PRERELEASE_UPDATES] ?: (com.elewashy.nexa.BuildConfig.UPDATE_CHANNEL != "stable"),
            preReleaseInstallationMode = UpdateInstallationMode.fromStoredValue(
                this[KEY_PRERELEASE_INSTALLATION_MODE] ?: UpdateInstallationMode.MainApp.storedValue
            ).storedValue,
            videoDownloadButton = this[KEY_VIDEO_DOWNLOAD_BUTTON] ?: true,
            browserNavigationBarPosition = BrowserNavigationBarPosition.fromStoredValue(
                this[KEY_BROWSER_NAVIGATION_BAR_POSITION] ?: BrowserNavigationBarPosition.Bottom.storedValue
            ).storedValue,
            selectedSearchEngine = SearchEngine.fromStoredValue(
                this[KEY_SELECTED_SEARCH_ENGINE] ?: SearchEngine.DEFAULT.storedValue
            ).storedValue,
            homePageUrl = this[KEY_HOME_PAGE_URL]?.let(HomePageUrls::normalize),
            downloadManagerLayout = this[KEY_DOWNLOAD_MANAGER_LAYOUT] ?: 0,
            bookmarkSort = this[KEY_BOOKMARK_SORT],
            bookmarkViewMode = this[KEY_BOOKMARK_VIEW_MODE],
            maxConcurrentDownloads = DownloadSettingsDefaults.clampConcurrentDownloads(
                this[KEY_MAX_CONCURRENT_DOWNLOADS] ?: DownloadSettingsDefaults.DEFAULT_CONCURRENT_DOWNLOADS
            ),
            downloadFilterIds = (this[KEY_DOWNLOAD_FILTER_IDS] ?: DownloadSettingsDefaults.DEFAULT_FILTER_IDS)
                .filterTo(linkedSetOf()) { it in KNOWN_DOWNLOAD_FILTER_IDS },
            downloadSpeedLimitBytesPerSecond = DownloadSettingsDefaults.sanitizeSpeedLimit(
                this[KEY_DOWNLOAD_SPEED_LIMIT] ?: DownloadSettingsDefaults.UNLIMITED_SPEED_BYTES_PER_SECOND
            ),
            autoRetryDownloads = this[KEY_AUTO_RETRY_DOWNLOADS] ?: true,
            visualVideoPresentation = this[KEY_VISUAL_VIDEO_PRESENTATION] ?: true,
            showDownloadFilterCounts = this[KEY_SHOW_DOWNLOAD_FILTER_COUNTS] ?: true,
            filterUpdateIntervalHours = FilterUpdateInterval.fromStoredValue(
                this[KEY_FILTER_UPDATE_INTERVAL_HOURS] ?: FilterUpdateInterval.DEFAULT.hours
            ).hours,
            adBlockEnabled = this[KEY_ADBLOCK_ENABLED] ?: true,
            adBlockTrustCustomRules = this[KEY_ADBLOCK_TRUST_CUSTOM_RULES] ?: false,
        )

    companion object Keys {
        private val KNOWN_DOWNLOAD_FILTER_IDS: Set<String> =
            DownloadFilterCategory.entries.mapTo(HashSet()) { it.storedId }
        val KEY_THEME_MODE = intPreferencesKey("theme_mode")
        val KEY_DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val KEY_PURE_BLACK = booleanPreferencesKey("pure_black")
        val KEY_HIGH_REFRESH_RATE = booleanPreferencesKey("high_refresh_rate")
        val KEY_SELECTED_THEME_COLOR = intPreferencesKey("selected_theme_color")
        /** Same key as releases up to 1.3.1, so users who already finished onboarding never see it again. */
        val KEY_ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val KEY_LANGUAGE_TAG = stringPreferencesKey("language_tag")
        val KEY_AUTO_UPDATE_CHECK = booleanPreferencesKey("auto_update_check")
        val KEY_SHOW_UPDATE_DIALOG_ON_LAUNCH = booleanPreferencesKey("show_update_dialog_on_launch")
        val KEY_INCLUDE_PRERELEASE_UPDATES = booleanPreferencesKey("include_prerelease_updates")
        val KEY_PRERELEASE_INSTALLATION_MODE = intPreferencesKey("prerelease_installation_mode")
        val KEY_VIDEO_DOWNLOAD_BUTTON = booleanPreferencesKey("video_download_button")
        val KEY_BROWSER_NAVIGATION_BAR_POSITION = intPreferencesKey("browser_navigation_bar_position")
        val KEY_SELECTED_SEARCH_ENGINE = intPreferencesKey("selected_search_engine")
        val KEY_HOME_PAGE_URL = stringPreferencesKey("home_page_url")
        val KEY_DOWNLOAD_MANAGER_LAYOUT = intPreferencesKey("download_manager_layout")
        val KEY_BOOKMARK_SORT = stringPreferencesKey("bookmark_sort")
        val KEY_BOOKMARK_VIEW_MODE = stringPreferencesKey("bookmark_view_mode")
        val KEY_MAX_CONCURRENT_DOWNLOADS = intPreferencesKey("download_max_concurrent")
        val KEY_DOWNLOAD_FILTER_IDS = stringSetPreferencesKey("download_filter_ids")
        val KEY_DOWNLOAD_SPEED_LIMIT = longPreferencesKey("download_speed_limit_bytes_per_second")
        val KEY_AUTO_RETRY_DOWNLOADS = booleanPreferencesKey("download_auto_retry")
        val KEY_VISUAL_VIDEO_PRESENTATION = booleanPreferencesKey("download_visual_video_presentation")
        val KEY_SHOW_DOWNLOAD_FILTER_COUNTS = booleanPreferencesKey("download_show_filter_counts")
        val KEY_FILTER_UPDATE_INTERVAL_HOURS = intPreferencesKey("filter_update_interval_hours")
        val KEY_ADBLOCK_ENABLED = booleanPreferencesKey("adblock_enabled")
        val KEY_ADBLOCK_TRUST_CUSTOM_RULES = booleanPreferencesKey("adblock_trust_custom_rules")
    }
}
