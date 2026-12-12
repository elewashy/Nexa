package com.elewashy.nexa.feature.downloads.presentation.screen

import com.elewashy.nexa.feature.downloads.domain.model.DownloadItem

data class DownloadsUiState(
    val downloads: List<DownloadItem> = emptyList(),
    val selectedItems: Set<Long> = emptySet(),
    val isMultiSelectMode: Boolean = false,
    val cancelDialogItem: DownloadItem? = null,
    val renameDialogItem: DownloadItem? = null,
    val deleteConfirmation: DeleteConfirmation? = null,
    val notificationsWarning: String? = null,
)

/** Items awaiting explicit confirmation before both the record and file are deleted. */
data class DeleteConfirmation(val items: List<DownloadItem>) {
    val count: Int get() = items.size
    val singleFileName: String? get() = items.singleOrNull()?.fileName
}
