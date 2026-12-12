package com.elewashy.nexa.feature.media.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elewashy.nexa.feature.media.domain.model.VideoQuality
import com.elewashy.nexa.ui.permissions.DownloadPermissionGate

/**
 * Extracts media for [url] and presents a quality/image picker sheet.
 * Shared by the in-browser download button and [com.elewashy.nexa.ShareActivity].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaDownloadSheetHost(
    url: String?,
    viewModel: MediaDownloadViewModel,
    downloadPermissionGate: DownloadPermissionGate,
    onMessage: (String) -> Unit,
    onClose: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val currentOnMessage by rememberUpdatedState(onMessage)
    val currentOnClose by rememberUpdatedState(onClose)

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is MediaDownloadEvent.Close -> {
                    event.message?.let(currentOnMessage)
                    currentOnClose()
                }
            }
        }
    }

    LaunchedEffect(url) { viewModel.handleUrl(url) }

    if (state.showSheet) {
        val audioQualities = remember(state.qualities) {
            state.qualities.filter { it.type == VideoQuality.MediaType.AUDIO }
        }
        val videoQualities = remember(state.qualities) {
            state.qualities.filter { it.type == VideoQuality.MediaType.VIDEO }
        }
        val sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
        val dismiss = {
            viewModel.onSheetDismissed()
            currentOnClose()
        }

        ModalBottomSheet(
            onDismissRequest = dismiss,
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                QualitySelectionScreen(
                    modifier = Modifier.fillMaxWidth(),
                    platform = state.platform,
                    audioQualities = audioQualities,
                    videoQualities = videoQualities,
                    isLoading = state.isLoading,
                    images = state.images,
                    selectedImageUrls = state.selectedImageUrls,
                    sizeLoading = state.sizeLoading,
                    onDownload = { quality ->
                        downloadPermissionGate.launch { viewModel.onQualitySelected(quality) }
                    },
                    onImageToggled = viewModel::onImageSelectionToggled,
                    onAllImagesToggled = viewModel::onAllImagesSelectionToggled,
                    onDownloadImages = {
                        downloadPermissionGate.launch(viewModel::onDownloadSelectedImages)
                    },
                    onCancel = dismiss,
                )
            }
        }
    }
}
