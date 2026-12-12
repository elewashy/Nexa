package com.elewashy.nexa.feature.update.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elewashy.nexa.R
import com.elewashy.nexa.core.storage.AppPreferences
import com.elewashy.nexa.feature.update.data.GitHubRateLimitedException
import com.elewashy.nexa.feature.update.domain.AppUpdateRepository
import com.elewashy.nexa.feature.update.domain.model.UpdateInstallationMode
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * App updates only. Filter-list updates are managed on the Ad blocker page
 * (`feature.adblock.presentation`).
 */
@HiltViewModel
class UpdatesSettingsViewModel @Inject constructor(
    @param:ApplicationContext private val appContext: Context,
    private val appUpdateRepository: AppUpdateRepository,
    private val appPreferences: AppPreferences,
) : ViewModel() {

    val choices = appUpdateRepository.choices

    val appVersion: StateFlow<String?> = appUpdateRepository.version
    val hasUpdate: StateFlow<Boolean> = appUpdateRepository.hasUpdate
    val updateReleasedAt = appUpdateRepository.releasedAt

    val preferencesState: StateFlow<UpdatesPreferencesState?> = appPreferences.settings
        .map { settings ->
            UpdatesPreferencesState(
                autoUpdateCheck = settings.autoUpdateCheck,
                showUpdateDialogOnLaunch = settings.showUpdateDialogOnLaunch,
                includePreReleaseUpdates = settings.includePreReleaseUpdates,
                preReleaseInstallationMode = UpdateInstallationMode.fromStoredValue(
                    settings.preReleaseInstallationMode
                ),
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private val _checkResult = MutableStateFlow<CheckUpdateResult?>(null)
    val checkResult: StateFlow<CheckUpdateResult?> = _checkResult.asStateFlow()

    fun checkUpdates() {
        if (_isChecking.value) return
        _isChecking.value = true
        viewModelScope.launch {
            try {
                _checkResult.value = try {
                    if (appUpdateRepository.getUpdateOrNull(refetch = true) != null) {
                        CheckUpdateResult.UpdateAvailable
                    } else {
                        CheckUpdateResult.UpToDate
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: GitHubRateLimitedException) {
                    CheckUpdateResult.RateLimited(appContext.getString(R.string.github_rate_limit_reached))
                } catch (_: Exception) {
                    CheckUpdateResult.Failed
                }
            } finally {
                _isChecking.value = false
            }
        }
    }

    fun onCheckResultHandled() {
        _checkResult.value = null
    }

    fun setAutoUpdateCheck(enabled: Boolean) {
        viewModelScope.launch { appPreferences.setAutoUpdateCheck(enabled) }
    }

    fun setShowUpdateDialogOnLaunch(enabled: Boolean) {
        viewModelScope.launch { appPreferences.setShowUpdateDialogOnLaunch(enabled) }
    }

    fun setIncludePreReleaseUpdates(enabled: Boolean) {
        viewModelScope.launch {
            appPreferences.setIncludePreReleaseUpdates(enabled)
            appUpdateRepository.invalidate()
        }
    }

    fun setPreReleaseInstallationMode(mode: UpdateInstallationMode) {
        viewModelScope.launch {
            appPreferences.setPreReleaseInstallationMode(mode.storedValue)
            appUpdateRepository.invalidate()
        }
    }

    data class UpdatesPreferencesState(
        val autoUpdateCheck: Boolean,
        val showUpdateDialogOnLaunch: Boolean,
        val includePreReleaseUpdates: Boolean,
        val preReleaseInstallationMode: UpdateInstallationMode,
    )

    sealed interface CheckUpdateResult {
        data object UpdateAvailable : CheckUpdateResult
        data object UpToDate : CheckUpdateResult
        data object Failed : CheckUpdateResult

        /** GitHub rejected the check with 403/429; [message] is user-facing. */
        data class RateLimited(val message: String) : CheckUpdateResult
    }
}
