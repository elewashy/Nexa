package com.elewashy.nexa.feature.update.presentation

import com.elewashy.nexa.feature.update.domain.model.ReleaseHistoryEntry

sealed interface ChangelogsUiState {
    data object Loading : ChangelogsUiState
    data class Error(val message: String?) : ChangelogsUiState
    data class Loaded(val releases: List<ReleaseHistoryEntry>) : ChangelogsUiState
}
