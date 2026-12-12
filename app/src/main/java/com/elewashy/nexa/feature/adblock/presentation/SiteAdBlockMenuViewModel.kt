package com.elewashy.nexa.feature.adblock.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elewashy.nexa.feature.adblock.data.AdBlockPolicy
import com.elewashy.nexa.feature.adblock.data.AdBlockPolicyStore
import com.elewashy.nexa.feature.adblock.data.SiteSettingsRepository
import com.elewashy.nexa.feature.adblock.domain.model.SiteAdBlockSettings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SiteAdBlockMenuState(
    val site: String,
    val globalEnabled: Boolean,
    val siteEnabled: Boolean,
)

data class SiteAdBlockChanged(val site: String, val enabled: Boolean)

@HiltViewModel
class SiteAdBlockMenuViewModel @Inject constructor(
    private val policyStore: AdBlockPolicyStore,
) : ViewModel() {

    private val pageUrl = MutableStateFlow<String?>(null)

    /** Null for pages that are not web sites (start page, files, data URLs). */
    val state: StateFlow<SiteAdBlockMenuState?> = combine(pageUrl, policyStore.policy, ::menuState)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    private val _changes = Channel<SiteAdBlockChanged>(Channel.BUFFERED)
    val changes: Flow<SiteAdBlockChanged> = _changes.receiveAsFlow()

    fun onPageUrlChanged(url: String?) {
        pageUrl.value = url
    }

    /** Edits the setting currently governing the active page (site or parent domain), or creates one. */
    fun setSiteEnabled(enabled: Boolean) {
        val url = pageUrl.value ?: return
        viewModelScope.launch {
            val pageHost = SiteSettingsRepository.siteKey(url) ?: return@launch
            val governing = policyStore.current().governingSettings(pageHost)
            val updated = governing?.copy(blockingEnabled = enabled)
                ?: SiteAdBlockSettings(host = pageHost, blockingEnabled = enabled)
            policyStore.saveSite(updated)
            _changes.send(SiteAdBlockChanged(updated.host, enabled))
        }
    }

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L

        internal fun menuState(url: String?, policy: AdBlockPolicy): SiteAdBlockMenuState? {
            if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) return null
            val pageSite = SiteSettingsRepository.siteKey(url) ?: return null
            val governing = policy.governingSettings(pageSite)
            return SiteAdBlockMenuState(
                site = governing?.host ?: pageSite,
                globalEnabled = policy.globalEnabled,
                siteEnabled = policy.forUrl(url).filtering,
            )
        }
    }
}
