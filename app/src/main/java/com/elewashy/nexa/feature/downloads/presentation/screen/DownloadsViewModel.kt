package com.elewashy.nexa.feature.downloads.presentation.screen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elewashy.nexa.core.common.ApplicationScope
import com.elewashy.nexa.core.storage.AppPreferences
import com.elewashy.nexa.feature.downloads.data.DownloadRepository
import com.elewashy.nexa.feature.downloads.data.RenameDownloadResult
import com.elewashy.nexa.feature.downloads.domain.model.DownloadFilterCategory
import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem
import com.elewashy.nexa.feature.downloads.domain.model.DownloadManagerLayout
import com.elewashy.nexa.feature.downloads.domain.model.DownloadSettingsDefaults
import com.elewashy.nexa.feature.downloads.domain.model.DownloadStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Presentation preferences shaping how the Download Manager renders its list. */
data class DownloadManagerPresentation(
    val layout: DownloadManagerLayout = DownloadManagerLayout.MediaGallery,
    val enabledFilters: Set<DownloadFilterCategory> =
        DownloadFilterCategory.fromStoredIds(DownloadSettingsDefaults.DEFAULT_FILTER_IDS),
    val visualVideoPresentation: Boolean = true,
    val showFilterCounts: Boolean = true,
)

@HiltViewModel
class DownloadsViewModel @Inject constructor(
    private val repository: DownloadRepository,
    appPreferences: AppPreferences,
    @param:ApplicationScope private val applicationScope: CoroutineScope,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DownloadsUiState())
    val uiState: StateFlow<DownloadsUiState> = _uiState.asStateFlow()

    val presentation: StateFlow<DownloadManagerPresentation?> = appPreferences.settings
        .map { settings ->
            DownloadManagerPresentation(
                layout = DownloadManagerLayout.fromStoredValue(settings.downloadManagerLayout),
                enabledFilters = DownloadFilterCategory.fromStoredIds(settings.downloadFilterIds),
                visualVideoPresentation = settings.visualVideoPresentation,
                showFilterCounts = settings.showDownloadFilterCounts,
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        viewModelScope.launch {
            repository.downloads.collect { snapshot ->
                _uiState.update { state ->
                    val validIds = snapshot.mapTo(HashSet()) { it.id }
                    val prunedSelection = state.selectedItems.filterTo(HashSet()) { it in validIds }
                    state.copy(
                        downloads = snapshot,
                        selectedItems = prunedSelection,
                        isMultiSelectMode = state.isMultiSelectMode && prunedSelection.isNotEmpty(),
                        cancelDialogItem = state.cancelDialogItem?.takeIf { it.id in validIds },
                        renameDialogItem = state.renameDialogItem?.takeIf { it.id in validIds },
                        deleteConfirmation = state.deleteConfirmation?.let { confirmation ->
                            val remaining = confirmation.items.filter { it.id in validIds }
                            if (remaining.isEmpty()) null else DeleteConfirmation(remaining)
                        },
                    )
                }
            }
        }
        viewModelScope.launch {
            repository.notificationsWarning.collect { warning ->
                _uiState.update { it.copy(notificationsWarning = warning) }
            }
        }
    }

    suspend fun refreshFileAvailability() = repository.refreshFileAvailability()

    fun dismissNotificationsWarning() = repository.dismissNotificationsWarning()

    fun onItemClick(item: DownloadItem): ItemClickAction {
        val state = _uiState.value
        return when {
            state.isMultiSelectMode -> {
                toggleSelection(item.id)
                ItemClickAction.Handled
            }
            item.status == DownloadStatus.COMPLETED -> ItemClickAction.OpenFile(item)
            else -> ItemClickAction.Handled
        }
    }

    fun onItemLongClick(item: DownloadItem) {
        if (!_uiState.value.isMultiSelectMode) {
            _uiState.update { it.copy(isMultiSelectMode = true) }
            toggleSelection(item.id)
        }
    }

    fun toggleSelection(itemId: Long) {
        _uiState.update { state ->
            val newSelection = if (itemId in state.selectedItems) {
                state.selectedItems - itemId
            } else {
                state.selectedItems + itemId
            }
            state.copy(
                selectedItems = newSelection,
                isMultiSelectMode = newSelection.isNotEmpty(),
            )
        }
    }

    fun clearSelection() {
        _uiState.update { it.copy(selectedItems = emptySet(), isMultiSelectMode = false) }
    }

    fun confirmCancel() {
        val target = _uiState.value.cancelDialogItem ?: return
        viewModelScope.launch { repository.cancel(target.id) }
        dismissCancelDialog()
    }

    fun showCancelDialog(item: DownloadItem) {
        _uiState.update { it.copy(cancelDialogItem = item) }
    }

    fun dismissCancelDialog() {
        _uiState.update { it.copy(cancelDialogItem = null) }
    }

    fun showRenameDialog(item: DownloadItem) {
        if (item.status == DownloadStatus.COMPLETED) {
            _uiState.update { it.copy(renameDialogItem = item) }
        }
    }

    fun dismissRenameDialog() {
        _uiState.update { it.copy(renameDialogItem = null) }
    }

    fun confirmRename(name: String, onResult: (RenameDownloadResult) -> Unit) {
        val target = _uiState.value.renameDialogItem ?: return
        dismissRenameDialog()
        viewModelScope.launch { onResult(repository.renameCompleted(target.id, name)) }
    }

    fun requestDelete(item: DownloadItem) = requestDelete(listOf(item))

    fun requestSelectedDelete() {
        val state = _uiState.value
        requestDelete(state.downloads.filter { it.id in state.selectedItems })
    }

    private fun requestDelete(items: List<DownloadItem>) {
        if (items.isEmpty()) return
        _uiState.update { it.copy(deleteConfirmation = DeleteConfirmation(items)) }
    }

    fun dismissDeleteConfirmation() {
        _uiState.update { it.copy(deleteConfirmation = null) }
    }

    /** Runs on [applicationScope] so leaving the screen mid-commit cannot partially delete files. */
    fun confirmDelete() {
        val confirmation = _uiState.value.deleteConfirmation ?: return
        val deletedIds = confirmation.items.mapTo(HashSet()) { it.id }
        _uiState.update { state ->
            val remainingSelection = state.selectedItems - deletedIds
            state.copy(
                deleteConfirmation = null,
                selectedItems = remainingSelection,
                isMultiSelectMode = remainingSelection.isNotEmpty(),
            )
        }
        applicationScope.launch {
            confirmation.items.forEach { item -> repository.cancel(item.id) }
        }
    }

    sealed class ItemClickAction {
        data object Handled : ItemClickAction()
        data class OpenFile(val item: DownloadItem) : ItemClickAction()
    }
}
