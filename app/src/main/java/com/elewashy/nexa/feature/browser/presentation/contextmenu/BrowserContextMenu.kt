package com.elewashy.nexa.feature.browser.presentation.contextmenu

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.elewashy.nexa.R
import com.elewashy.nexa.ui.components.common.AppMenuItem
import com.elewashy.nexa.ui.components.common.AppMenuItems
import com.elewashy.nexa.ui.icons.Close

/**
 * The browser's long-press menu, presented as a centered surface.
 *
 * A long-press is a deliberate, two-handed gesture on a large screen and a momentary intent on a
 * phone; a centered panel keeps the actions under the eye in both cases, leaves the page visible
 * around it, and — unlike a bottom sheet — never competes with the browser's own bottom bar for
 * the same edge. The panel is deliberately narrow and scrollable so it stays comfortable on a
 * tablet or a desktop window, where a full-width sheet would strand the labels far from the
 * pointer.
 *
 * @param state the open menu: its header describes the hit, its sections the available actions
 * @param onAction invoked with the tapped action, while the menu is still open
 * @param onDismiss closes the menu without acting
 */
@Composable
fun BrowserContextMenu(
    state: BrowserContextMenuState,
    onAction: (ContextMenuAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val target = state.target ?: return
    val title = stringResource(target.titleRes)
    val detail = target.detail?.takeIf { it.isNotBlank() && it != title }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            // The menu is a set of actions on the page behind it, not a task of its own: back
            // and a tap outside both close it, and nothing else intercepts the page.
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
        ),
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 0.dp,
        ) {
            Column(modifier = Modifier.widthIn(max = ContextMenuMaxWidth)) {
                ContextMenuHeader(title = title, detail = detail, onDismiss = onDismiss)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 8.dp),
                ) {
                    state.sections.forEachIndexed { index, section ->
                        // A group label that only repeats the header is noise, so it is shown
                        // only where it distinguishes one hit's actions from another's.
                        val sectionTitle = section.titleRes
                            ?.let { stringResource(it) }
                            ?.takeIf { it != title }
                        if (index > 0) {
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )
                        }
                        if (sectionTitle != null) {
                            Text(
                                text = sectionTitle,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 24.dp, top = 8.dp, bottom = 4.dp),
                            )
                        }
                        AppMenuItems(
                            items = section.actions.map { action ->
                                AppMenuItem(
                                    text = stringResource(action.labelRes),
                                    onClick = { onAction(action) },
                                    leadingContent = { Icon(action.icon, contentDescription = null) },
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextMenuHeader(
    title: String,
    detail: String?,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = Close,
                contentDescription = stringResource(R.string.close),
            )
        }
    }
}

/** Widest the menu grows, so a tablet or desktop window keeps it near the pointer. */
private val ContextMenuMaxWidth = 360.dp
