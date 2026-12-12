package com.elewashy.nexa.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elewashy.nexa.core.display.RefreshRateManager
import com.elewashy.nexa.core.localization.AppLanguage
import com.elewashy.nexa.core.localization.AppLanguageManager
import com.elewashy.nexa.core.storage.AppPreferences
import com.elewashy.nexa.core.storage.AppSettings
import com.elewashy.nexa.core.theme.DEFAULT_THEME_COLOR_ARGB
import com.elewashy.nexa.feature.browser.domain.model.BrowserNavigationBarPosition
import com.elewashy.nexa.feature.browser.domain.model.HomePage
import com.elewashy.nexa.feature.browser.domain.model.SearchEngine
import com.elewashy.nexa.feature.browser.domain.usecase.ResolveHomePageUseCase
import com.elewashy.nexa.ui.theme.AppTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val appPreferences: AppPreferences,
    resolveHomePage: ResolveHomePageUseCase,
    refreshRateManager: RefreshRateManager,
) : ViewModel() {

    val settings: StateFlow<AppSettings?> = appPreferences.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val selectedSearchEngine: StateFlow<SearchEngine> =
        appPreferences.selectedSearchEngine
            .map(SearchEngine::fromStoredValue)
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SearchEngine.DEFAULT)

    /** The home page choice; null until read from storage. */
    val homePage: StateFlow<HomePage?> = resolveHomePage.homePage
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val highRefreshRateSupported: Boolean = refreshRateManager.isHighRefreshRateSupported()

    private val _currentLanguage = MutableStateFlow(AppLanguageManager.currentLanguage())
    val currentLanguage: StateFlow<AppLanguage> = _currentLanguage.asStateFlow()

    init {
        viewModelScope.launch {
            appPreferences.languageTag
                .distinctUntilChanged()
                .collect { tag ->
                    val language = AppLanguageManager.fromTag(tag)
                    _currentLanguage.value = language
                    if (AppLanguageManager.currentLanguage() != language) {
                        AppLanguageManager.setLanguageTag(tag)
                    }
                }
        }
    }

    fun setTheme(theme: AppTheme) {
        viewModelScope.launch { appPreferences.setThemeMode(theme.preferenceValue) }
    }

    fun setPureBlack(enabled: Boolean) {
        viewModelScope.launch { appPreferences.setPureBlack(enabled) }
    }

    fun setHighRefreshRate(enabled: Boolean) {
        viewModelScope.launch { appPreferences.setHighRefreshRate(enabled) }
    }

    fun setVideoDownloadButton(enabled: Boolean) {
        viewModelScope.launch { appPreferences.setVideoDownloadButton(enabled) }
    }

    fun setBrowserNavigationBarPosition(position: BrowserNavigationBarPosition) {
        viewModelScope.launch { appPreferences.setBrowserNavigationBarPosition(position.storedValue) }
    }

    fun setSelectedSearchEngine(engine: SearchEngine) {
        viewModelScope.launch { appPreferences.setSelectedSearchEngine(engine.storedValue) }
    }

    fun setHomePage(homePage: HomePage) {
        viewModelScope.launch {
            appPreferences.setHomePageUrl((homePage as? HomePage.Custom)?.url)
        }
    }

    fun setSelectedThemeColor(color: Int) {
        viewModelScope.launch {
            appPreferences.setSelectedThemeColor(color)
            appPreferences.setDynamicColor(color == DEFAULT_THEME_COLOR_ARGB)
        }
    }

    fun setLanguage(language: AppLanguage, onApplied: (() -> Unit)? = null) {
        val wasAlreadySelected = _currentLanguage.value == language
        _currentLanguage.value = language
        viewModelScope.launch {
            if (!wasAlreadySelected) {
                appPreferences.setLanguageTag(language.tag)
            }
            AppLanguageManager.setLanguage(language)
            onApplied?.invoke()
        }
    }
}
