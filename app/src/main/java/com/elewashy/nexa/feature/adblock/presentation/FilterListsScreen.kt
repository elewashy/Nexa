package com.elewashy.nexa.feature.adblock.presentation

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elewashy.nexa.R
import com.elewashy.nexa.core.util.relativeTime
import com.elewashy.nexa.feature.adblock.domain.model.AdBlockStatus
import com.elewashy.nexa.feature.adblock.domain.model.FilterListCategory
import com.elewashy.nexa.feature.adblock.domain.model.FilterListInfo
import com.elewashy.nexa.feature.adblock.domain.model.FilterListState
import com.elewashy.nexa.feature.adblock.presentation.components.AdBlockPageScaffold
import com.elewashy.nexa.feature.adblock.presentation.components.ImportFilterListDialog
import com.elewashy.nexa.feature.adblock.presentation.components.RemoveFilterListDialog
import com.elewashy.nexa.feature.adblock.presentation.components.SectionFooter
import com.elewashy.nexa.feature.adblock.presentation.components.adBlockListWidth
import com.elewashy.nexa.feature.adblock.presentation.components.labelRes
import com.elewashy.nexa.feature.adblock.presentation.components.message
import com.elewashy.nexa.feature.adblock.presentation.components.rememberCountFormat
import com.elewashy.nexa.ui.icons.Add
import com.elewashy.nexa.ui.icons.Check
import com.elewashy.nexa.ui.icons.Close
import com.elewashy.nexa.ui.icons.Delete
import com.elewashy.nexa.ui.icons.Refresh
import java.time.Instant

/**
 * Filter-list selection, grouped by purpose like uBO's "Filter lists"
 * pane: switch lists on or off, see each list's state, update them, and
 * import or remove third-party lists.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun FilterListsScreen(
    onBackClick: () -> Unit,
    viewModel: FilterListsViewModel = hiltViewModel(),
) {
    val resources = LocalResources.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val updating by viewModel.updating.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val importResult by viewModel.importResult.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showImport by rememberSaveable { mutableStateOf(false) }
    var removeKey by rememberSaveable { mutableStateOf<String?>(null) }
    var regionalExpanded by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(message) {
        val current = message ?: return@LaunchedEffect
        try {
            val text = when (current) {
                is FilterListsMessage.Update -> current.outcome.message(resources)
                FilterListsMessage.Imported -> resources.getString(R.string.adblock_import_added)
                FilterListsMessage.Removed -> resources.getString(R.string.adblock_list_removed)
            }
            snackbarHostState.showSnackbar(text)
        } finally {
            viewModel.onMessageShown()
        }
    }

    val loaded = state
    val busy = updating || loaded?.status?.phase == AdBlockStatus.Phase.Updating
    val canUpdate = loaded != null && loaded.status.phase != AdBlockStatus.Phase.Disabled && !busy
    AdBlockPageScaffold(
        title = stringResource(R.string.adblock_filter_lists),
        onBackClick = onBackClick,
        snackbarHostState = snackbarHostState,
        itemSpacing = ListItemDefaults.SegmentedGap,
        actions = {
            if (busy) {
                LoadingIndicator(modifier = Modifier.padding(horizontal = 12.dp).size(24.dp))
            } else {
                IconButton(onClick = viewModel::updateNow, enabled = canUpdate) {
                    Icon(Refresh, contentDescription = stringResource(R.string.adblock_update_now))
                }
            }
            IconButton(onClick = { showImport = true }, enabled = loaded != null) {
                Icon(Add, contentDescription = stringResource(R.string.adblock_import_list))
            }
        },
        content = loaded?.let { ui ->
            {
                if (ui.status.phase == AdBlockStatus.Phase.Disabled) {
                    item(key = "disabled") {
                        SectionFooter(stringResource(R.string.adblock_update_requires_enabled), Modifier.adBlockListWidth())
                    }
                }
                for (group in ui.groups) {
                    val collapsible = group.category == FilterListCategory.Regional
                    val visible = if (collapsible && !regionalExpanded) {
                        group.lists.filter { it.enabled }
                    } else {
                        group.lists
                    }
                    val hidden = group.lists.size - visible.size
                    val showToggle = collapsible && (hidden > 0 || regionalExpanded)
                    val rowCount = visible.size + if (showToggle) 1 else 0

                    item(key = "header:${group.category.name}") {
                        Text(
                            text = stringResource(group.category.labelRes()),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier
                                .adBlockListWidth()
                                .padding(start = 32.dp, end = 16.dp, top = 18.dp, bottom = 6.dp)
                                .semantics { heading() },
                        )
                    }
                    itemsIndexed(
                        items = visible,
                        key = { _, list -> list.key },
                    ) { index, list ->
                        FilterListRow(
                            list = list,
                            shapes = ListItemDefaults.segmentedShapes(index = index, count = rowCount),
                            onToggle = { viewModel.setEnabled(list.key, it) },
                            onRemove = if (list.category == FilterListCategory.Imported) {
                                { removeKey = list.key }
                            } else {
                                null
                            },
                            modifier = Modifier
                                .adBlockListWidth()
                                .padding(horizontal = 16.dp),
                        )
                    }
                    if (showToggle) {
                        item(key = "toggle:${group.category.name}") {
                            SegmentedListItem(
                                onClick = { regionalExpanded = !regionalExpanded },
                                shapes = ListItemDefaults.segmentedShapes(index = visible.size, count = rowCount),
                                colors = ListItemDefaults.colors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                ),
                                modifier = Modifier
                                    .adBlockListWidth()
                                    .padding(horizontal = 16.dp),
                            ) {
                                Text(
                                    text = if (regionalExpanded) {
                                        stringResource(R.string.adblock_show_fewer_lists)
                                    } else {
                                        pluralStringResource(R.plurals.adblock_show_more_lists, hidden, hidden)
                                    },
                                )
                            }
                        }
                    }
                }
                item(key = "footer") {
                    SectionFooter(
                        stringResource(R.string.adblock_import_list_description),
                        Modifier.adBlockListWidth().padding(top = 12.dp),
                    )
                }
            }
        },
    )

    if (showImport) {
        ImportFilterListDialog(
            result = importResult,
            onImport = viewModel::import,
            onResultHandled = viewModel::onImportResultHandled,
            onDismiss = {
                showImport = false
                viewModel.onImportResultHandled()
            },
        )
    }
    val removing = removeKey?.let { key -> loaded?.groups?.flatMap { it.lists }?.firstOrNull { it.key == key } }
    if (removing != null) {
        RemoveFilterListDialog(
            list = removing,
            onConfirm = {
                viewModel.remove(removing.key)
                removeKey = null
            },
            onDismiss = { removeKey = null },
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FilterListRow(
    list: FilterListInfo,
    shapes: ListItemShapes,
    onToggle: (Boolean) -> Unit,
    onRemove: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val status = listStatusText(list)
    val isError = list.state == FilterListState.UpdateFailed || list.state == FilterListState.Unavailable
    val stateLabel = stringResource(if (list.enabled) R.string.adblock_list_enabled else R.string.adblock_list_disabled)
    SegmentedListItem(
        onClick = { onToggle(!list.enabled) },
        shapes = shapes,
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = modifier.semantics {
            role = Role.Switch
            stateDescription = stateLabel
        },
        supportingContent = status?.let {
            {
                Text(
                    text = it,
                    color = if (isError && list.enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onRemove != null) {
                    IconButton(onClick = onRemove) {
                        Icon(Delete, contentDescription = stringResource(R.string.adblock_remove_list))
                    }
                }
                Switch(
                    checked = list.enabled,
                    onCheckedChange = null,
                    thumbContent = {
                        Icon(
                            imageVector = if (list.enabled) Check else Close,
                            contentDescription = null,
                            modifier = Modifier.size(SwitchDefaults.IconSize),
                        )
                    },
                )
            }
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(list.title)
    }
}

/** "123,456 rules · updated 2 hours ago", or what is wrong with the list. */
@Composable
private fun listStatusText(list: FilterListInfo): String? {
    val context = LocalContext.current
    val counts = rememberCountFormat()
    return when (list.state) {
        FilterListState.Disabled -> list.regions.takeIf { it.isNotEmpty() }
        FilterListState.Downloading -> stringResource(R.string.adblock_list_downloading)
        FilterListState.UpdateFailed -> stringResource(R.string.adblock_list_update_failed)
        FilterListState.Unavailable -> stringResource(R.string.adblock_list_unavailable)
        FilterListState.Active -> buildList {
            list.ruleCount?.let { add(stringResource(R.string.adblock_list_rules, counts.format(it))) }
            if (list.lastUpdatedAt > 0L) {
                add(stringResource(R.string.adblock_list_updated, Instant.ofEpochMilli(list.lastUpdatedAt).relativeTime(context)))
            }
        }.joinToString(" · ").ifEmpty { null }
    }
}
