package com.elewashy.nexa.feature.browser.presentation.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.elewashy.nexa.feature.browser.data.image.DataUrlImage
import com.elewashy.nexa.ui.adaptive.rememberAdaptiveLayoutInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Longest side, in pixels, an inline image is decoded at for the preview dialog. */
private const val PREVIEW_MAX_DIMENSION_PX = 2048

/** Shows the inline `data:` image a page carried, decoded at most at [PREVIEW_MAX_DIMENSION_PX]. */
@Composable
fun InlineImagePreviewDialog(
    dataUrl: String,
    onDismiss: () -> Unit,
) {
    // Decoding is proportional to the page-supplied payload: keep it off the main thread and
    // subsample it, so a large image can neither stall a frame nor exhaust the heap.
    val bitmap by produceState<ImageBitmap?>(initialValue = null, dataUrl) {
        value = withContext(Dispatchers.Default) {
            DataUrlImage.decode(dataUrl, PREVIEW_MAX_DIMENSION_PX)?.asImageBitmap()
        }
    }
    val adaptiveInfo = rememberAdaptiveLayoutInfo()

    Dialog(onDismissRequest = onDismiss) {
        bitmap?.let {
            Box(
                modifier = Modifier
                    .widthIn(max = adaptiveInfo.dialogMaxWidth)
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .clip(MaterialTheme.shapes.extraLarge)
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(8.dp),
            ) {
                Image(
                    bitmap = it,
                    contentDescription = null,
                    modifier = Modifier.fillMaxWidth(),
                    contentScale = ContentScale.Fit,
                )
            }
        }
    }
}
