package com.elewashy.nexa.ui.common

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.elewashy.nexa.core.display.RefreshRateManager
import com.elewashy.nexa.core.localization.AppLanguageManager
import com.elewashy.nexa.core.storage.AppPreferences
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Applies persisted refresh-rate and locale preferences to an activity window while started. */
fun AppCompatActivity.observeWindowPolicies(
    appPreferences: AppPreferences,
    refreshRateManager: RefreshRateManager,
) {
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch {
                appPreferences.highRefreshRate
                    .distinctUntilChanged()
                    .collect { enabled -> refreshRateManager.apply(window, enabled) }
            }
            launch {
                // Only apply when different from AppCompatDelegate's active locale to avoid redundant recreation.
                appPreferences.languageTag
                    .distinctUntilChanged()
                    .collect { tag ->
                        if (AppLanguageManager.currentLanguage() != AppLanguageManager.fromTag(tag)) {
                            AppLanguageManager.setLanguageTag(tag)
                        }
                    }
            }
        }
    }
}
