package com.elewashy.nexa.ui.components.common

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * One row of a compact action menu: a label, an optional leading icon, and a click.
 *
 * The description carries the data rather than a composable tree, so a caller can rebuild its list
 * every recomposition without allocating a new item tree — the reason the long-press and overflow
 * menus share one renderer without either paying for the other's layout.
 */
@Immutable
data class AppMenuItem(
    val text: String,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    /** Leading content, normally a 24dp icon, drawn before the label. */
    val leadingContent: (@Composable () -> Unit)? = null,
    /** Trailing content, for a state indicator or a shortcut hint. */
    val trailingContent: (@Composable () -> Unit)? = null,
)

/** Renders [items] as menu rows with the app's shared menu paddings and colors. */
@Composable
fun AppMenuItems(
    items: List<AppMenuItem>,
    modifier: Modifier = Modifier,
) {
    items.forEach { item ->
        AppMenuItemRow(item = item, modifier = modifier)
    }
}

/** Renders a single menu row; the unit [AppMenuItems] repeats and a one-row menu uses directly. */
@Composable
fun AppMenuItemRow(
    item: AppMenuItem,
    modifier: Modifier = Modifier,
) {
    DropdownMenuItem(
        text = { Text(item.text) },
        onClick = item.onClick,
        modifier = modifier,
        enabled = item.enabled,
        leadingIcon = item.leadingContent,
        trailingIcon = item.trailingContent,
        contentPadding = AppMenuItemPadding,
    )
}

/** Horizontal inset shared by every menu row in the app. */
private val AppMenuItemPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp)
