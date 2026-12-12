package com.elewashy.nexa.feature.browser.presentation.chrome

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenuPopupPositionProvider
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.elewashy.nexa.R
import com.elewashy.nexa.core.util.UrlDisplay
import com.elewashy.nexa.ui.adaptive.rememberAdaptiveLayoutInfo
import com.elewashy.nexa.ui.components.common.AppOverflowMenu
import com.elewashy.nexa.ui.components.common.AppOverflowMenuItem
import com.elewashy.nexa.ui.components.common.AppTabCountIcon
import com.elewashy.nexa.ui.components.common.SiteFavicon
import com.elewashy.nexa.ui.icons.Add
import com.elewashy.nexa.ui.icons.ArrowBack
import com.elewashy.nexa.ui.icons.ArrowForward
import com.elewashy.nexa.ui.icons.Bookmark
import com.elewashy.nexa.ui.icons.BookmarkBorder
import com.elewashy.nexa.ui.icons.Download
import com.elewashy.nexa.ui.icons.History
import com.elewashy.nexa.ui.icons.Incognito
import com.elewashy.nexa.ui.icons.Settings
import com.elewashy.nexa.ui.icons.Share
import com.elewashy.nexa.ui.icons.Shield

/**
 * Colors shared by every browser chrome surface (phone bottom bar, phone top bar, and the
 * Chrome-style tabbed chrome of medium and larger windows).
 *
 * [container] is the toolbar surface the controls sit on. [frame] is the surface *around* the
 * Chrome-style tabs — the tab strip — and is only a different tone in [tabbedChrome] mode, where
 * the active tab and the toolbar below it share [container] and the strip, the status bar, and the
 * address field sit one step up on [frame]. That inversion is what makes the tab read as one
 * continuous surface with the row underneath it, the way a desktop browser does it.
 *
 * The phone bars instead paint [container] and lift the address field onto [addressContainer] with
 * a hairline [addressBorder], so the field never blends into the toolbar around it.
 */
internal data class BrowserToolbarPalette(
    val container: Color,
    val frame: Color,
    val content: Color,
    val addressContainer: Color,
    val addressBorder: Color,
    val addressContent: Color,
    val addressIconContainer: Color,
    val tabActiveContainer: Color,
    val tabBorder: Color,
    val tabActiveContent: Color,
    val tabInactiveContent: Color,
)

/**
 * Not remembered on purpose: [MaterialTheme.colorScheme] fields are snapshot state that can be
 * updated in place, so caching would pin stale colors.
 *
 * [tabbedChrome] selects the palette of the Chrome-style tab strip, where the active tab merges
 * into the toolbar and the address field sits on the frame instead of on its own bordered step.
 */
@Composable
internal fun browserToolbarPalette(
    isPrivate: Boolean,
    tabbedChrome: Boolean = false,
): BrowserToolbarPalette {
    if (isPrivate) {
        // Private mode keeps a fixed dark palette regardless of theme.
        return BrowserToolbarPalette(
            container = PrivateToolbarContainer,
            frame = if (tabbedChrome) PrivateFrame else PrivateToolbarContainer,
            content = PrivateToolbarContent,
            addressContainer = if (tabbedChrome) PrivateFrame else PrivateAddressContainer,
            addressBorder = if (tabbedChrome) Color.Transparent else PrivateOutline,
            addressContent = PrivateToolbarContent,
            addressIconContainer = PrivateAddressIconContainer,
            tabActiveContainer = if (tabbedChrome) {
                PrivateToolbarContainer
            } else {
                PrivateAddressContainer
            },
            tabBorder = if (tabbedChrome) Color.Transparent else PrivateOutline,
            tabActiveContent = PrivateToolbarContent,
            tabInactiveContent = PrivateToolbarInactiveContent,
        )
    }
    val colors = MaterialTheme.colorScheme
    return BrowserToolbarPalette(
        container = if (tabbedChrome) colors.surfaceContainerLowest else colors.surfaceContainer,
        frame = colors.surfaceContainerHigh,
        content = if (tabbedChrome) colors.onSurface else colors.primary,
        addressContainer = if (tabbedChrome) {
            colors.surfaceContainerHigh
        } else {
            colors.surfaceContainerHighest
        },
        addressBorder = if (tabbedChrome) Color.Transparent else colors.outlineVariant,
        addressContent = colors.onSurface,
        addressIconContainer = if (tabbedChrome) {
            colors.surfaceContainerHighest
        } else {
            colors.surfaceContainerHigh
        },
        tabActiveContainer = if (tabbedChrome) {
            colors.surfaceContainerLowest
        } else {
            colors.surfaceContainerHighest
        },
        tabBorder = if (tabbedChrome) Color.Transparent else colors.outlineVariant,
        tabActiveContent = colors.onSurface,
        tabInactiveContent = colors.onSurfaceVariant,
    )
}

/**
 * The color a browser chrome surface paints behind its controls. Hosts that draw chrome-colored
 * areas themselves (the status-bar scrim) use it so the browser's top edge stays one color: the tab
 * strip on the tabbed chrome, the toolbar on the phone bars.
 */
@Composable
internal fun browserChromeContainerColor(
    isPrivate: Boolean,
    tabbedChrome: Boolean = false,
): Color {
    val palette = browserToolbarPalette(isPrivate, tabbedChrome)
    return if (tabbedChrome) palette.frame else palette.container
}

/**
 * The browser address field. Shared by the compact toolbars and the tabbed chrome so the label,
 * favicon policy, shape, and boundary treatment are identical on every screen size.
 *
 * [allowFaviconLookup] is false for private tabs, which must not touch the persistent favicon cache.
 */
@Composable
internal fun BrowserAddressBar(
    currentUrl: String,
    pageFavicon: Bitmap?,
    palette: BrowserToolbarPalette,
    compactLabel: Boolean,
    height: Dp,
    onClick: () -> Unit,
    allowFaviconLookup: Boolean,
    modifier: Modifier = Modifier,
) {
    val isBlank = currentUrl.isBlank()
    Surface(
        onClick = onClick,
        modifier = modifier.height(height),
        shape = MaterialTheme.shapes.extraLarge,
        color = palette.addressContainer,
        border = BorderStroke(1.dp, palette.addressBorder),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ADDRESS_BAR_HORIZONTAL_PADDING),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ADDRESS_BAR_CONTENT_SPACING),
        ) {
            SiteFavicon(
                pageUrl = currentUrl,
                runtimeBitmap = pageFavicon,
                allowPersistentLookup = allowFaviconLookup,
                size = 18.dp,
                shape = CircleShape,
                containerColor = palette.addressIconContainer,
            )
            Text(
                text = when {
                    isBlank -> stringResource(R.string.search_or_enter_address)
                    compactLabel -> remember(currentUrl) { UrlDisplay.hostAndPath(currentUrl) }
                    else -> currentUrl
                },
                modifier = Modifier.weight(1f),
                color = if (isBlank) {
                    palette.addressContent.copy(alpha = ADDRESS_PLACEHOLDER_ALPHA)
                } else {
                    palette.addressContent
                },
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** An icon button that also reacts to long-press. */
@Composable
internal fun NavIconButton(
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onLongClickLabel: String?,
    dimensions: BrowserNavBarDimensions,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .size(dimensions.actionSize)
            .clip(CircleShape)
            .combinedClickable(
                interactionSource = null,
                indication = ripple(),
                enabled = enabled,
                role = Role.Button,
                onLongClickLabel = onLongClickLabel,
                onLongClick = onLongClick,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
internal fun NavAction(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit,
    dimensions: BrowserNavBarDimensions,
    enabled: Boolean = true,
    visible: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
) {
    if (!visible) {
        return
    }
    val content: @Composable () -> Unit = {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(dimensions.iconSize),
        )
    }
    if (onLongClick == null) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier
                .size(dimensions.actionSize)
                .graphicsLayer { alpha = if (enabled) 1f else DISABLED_ALPHA },
            content = content,
        )
    } else {
        NavIconButton(
            onClick = onClick,
            onLongClick = onLongClick,
            onLongClickLabel = onLongClickLabel,
            dimensions = dimensions,
            enabled = enabled,
            modifier = Modifier.graphicsLayer { alpha = if (enabled) 1f else DISABLED_ALPHA },
            content = content,
        )
    }
}

/**
 * Tab switcher entry point: shows the workspace tab count inside a rounded outline (the classic
 * browser affordance). Long-press opens a menu to start a new regular or incognito tab, like
 * Chrome's tab button.
 */
@Composable
internal fun TabCountAction(
    tabCount: Int,
    tint: Color,
    dimensions: BrowserNavBarDimensions,
    actions: BrowserNavBarActions,
    menuPositionProvider: DropdownMenuPopupPositionProvider? = null,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val accessibilityLabel = stringResource(R.string.tabs_count_accessibility, tabCount)
    Box {
        NavIconButton(
            onClick = actions.onTabs,
            onLongClick = { menuExpanded = true },
            onLongClickLabel = stringResource(R.string.tab_actions),
            dimensions = dimensions,
            modifier = Modifier.semantics { contentDescription = accessibilityLabel },
        ) {
            AppTabCountIcon(
                count = tabCount,
                color = tint,
                size = dimensions.iconSize,
            )
        }
        AppOverflowMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            popupPositionProvider = menuPositionProvider,
        ) {
            AppOverflowMenuItem(
                text = stringResource(R.string.new_tab),
                leadingIcon = { Icon(Add, contentDescription = null) },
                onClick = {
                    menuExpanded = false
                    actions.onNewRegularTab()
                },
            )
            actions.onNewPrivateTab?.let { onNewPrivateTab ->
                AppOverflowMenuItem(
                    text = stringResource(R.string.new_private_tab),
                    leadingIcon = { Icon(Incognito, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onNewPrivateTab()
                    },
                )
            }
        }
    }
}

@Composable
internal fun MoreOptionsAction(
    state: BrowserNavBarState,
    primary: Color,
    dimensions: BrowserNavBarDimensions,
    icon: ImageVector,
    actions: BrowserNavBarActions,
    pageActionsPlacement: BrowserMenuPageActionsPlacement = BrowserMenuPageActionsPlacement.Last,
    menuPositionProvider: DropdownMenuPopupPositionProvider? = null,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(state.toolbarVisible, state.currentUrl) {
        menuExpanded = false
    }
    Box {
        IconButton(
            onClick = { menuExpanded = true },
            modifier = Modifier.size(dimensions.actionSize),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = stringResource(R.string.more_options),
                tint = primary,
                modifier = Modifier.size(dimensions.iconSize),
            )
        }
        BrowserMoreOptionsMenu(
            expanded = menuExpanded,
            state = state,
            pageActionsPlacement = pageActionsPlacement,
            menuPositionProvider = menuPositionProvider,
            onDismiss = { menuExpanded = false },
            onBackClick = { menuExpanded = false; actions.onBack() },
            onForwardClick = { menuExpanded = false; actions.onForward() },
            onShareClick = {
                menuExpanded = false
                state.currentUrl?.let(actions.onShare)
            },
            onNewTabClick = { menuExpanded = false; actions.onNewTab() },
            onNewPrivateTabClick = actions.onNewPrivateTab?.let { onNewPrivateTab ->
                {
                    menuExpanded = false
                    onNewPrivateTab()
                }
            },
            onBookmarksClick = { menuExpanded = false; actions.onBookmarks() },
            onToggleBookmarkClick = { menuExpanded = false; actions.onToggleBookmark() },
            onDownloadsClick = { menuExpanded = false; actions.onDownloads() },
            onHistoryClick = { menuExpanded = false; actions.onHistory() },
            onSettingsClick = { menuExpanded = false; actions.onSettings() },
            onAdBlockerClick = { menuExpanded = false; actions.onAdBlocker() },
            onSetSiteAdBlocking = { enabled -> menuExpanded = false; actions.onSetSiteAdBlocking(enabled) },
        )
    }
}

@Composable
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun BrowserMoreOptionsMenu(
    expanded: Boolean,
    state: BrowserNavBarState,
    pageActionsPlacement: BrowserMenuPageActionsPlacement,
    menuPositionProvider: DropdownMenuPopupPositionProvider?,
    onDismiss: () -> Unit,
    onBackClick: () -> Unit,
    onForwardClick: () -> Unit,
    onShareClick: () -> Unit,
    onNewTabClick: () -> Unit,
    onNewPrivateTabClick: (() -> Unit)?,
    onBookmarksClick: () -> Unit,
    onToggleBookmarkClick: () -> Unit,
    onDownloadsClick: () -> Unit,
    onHistoryClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onAdBlockerClick: () -> Unit,
    onSetSiteAdBlocking: (Boolean) -> Unit,
) {
    AppOverflowMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.width(BrowserMoreMenuWidth),
        popupPositionProvider = menuPositionProvider,
    ) {
        if (pageActionsPlacement == BrowserMenuPageActionsPlacement.First) {
            BrowserPageActionsRow(
                state = state,
                onBackClick = onBackClick,
                onForwardClick = onForwardClick,
                onToggleBookmarkClick = onToggleBookmarkClick,
                onShareClick = onShareClick,
            )
            HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
        }
        state.siteAdBlock?.let { siteAdBlock ->
            SiteAdBlockMenuItem(state = siteAdBlock, onToggle = onSetSiteAdBlocking)
            HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
        }
        AppOverflowMenuItem(
            text = stringResource(R.string.new_tab),
            leadingIcon = { Icon(Add, contentDescription = null) },
            onClick = onNewTabClick,
        )
        if (onNewPrivateTabClick != null) {
            AppOverflowMenuItem(
                text = stringResource(R.string.new_private_tab),
                leadingIcon = { Icon(Incognito, contentDescription = null) },
                onClick = onNewPrivateTabClick,
            )
        }
        AppOverflowMenuItem(
            text = stringResource(R.string.bookmarks),
            leadingIcon = { Icon(BookmarkBorder, contentDescription = null) },
            onClick = onBookmarksClick,
        )
        AppOverflowMenuItem(
            text = stringResource(R.string.history),
            leadingIcon = { Icon(History, contentDescription = null) },
            onClick = onHistoryClick,
        )
        AppOverflowMenuItem(
            text = stringResource(R.string.downloads),
            leadingIcon = { Icon(Download, contentDescription = null) },
            onClick = onDownloadsClick,
        )
        AppOverflowMenuItem(
            text = stringResource(R.string.adblock_title),
            leadingIcon = { Icon(Shield, contentDescription = null) },
            onClick = onAdBlockerClick,
        )
        AppOverflowMenuItem(
            text = stringResource(R.string.settings),
            leadingIcon = { Icon(Settings, contentDescription = null) },
            onClick = onSettingsClick,
        )
        if (pageActionsPlacement == BrowserMenuPageActionsPlacement.Last) {
            HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            BrowserPageActionsRow(
                state = state,
                onBackClick = onBackClick,
                onForwardClick = onForwardClick,
                onToggleBookmarkClick = onToggleBookmarkClick,
                onShareClick = onShareClick,
            )
        }
    }
}

@Composable
private fun BrowserPageActionsRow(
    state: BrowserNavBarState,
    onBackClick: () -> Unit,
    onForwardClick: () -> Unit,
    onToggleBookmarkClick: () -> Unit,
    onShareClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OverflowActionButton(
            icon = ArrowBack,
            label = stringResource(R.string.back),
            enabled = state.backEnabled,
            onClick = onBackClick,
        )
        OverflowActionButton(
            icon = ArrowForward,
            label = stringResource(R.string.forward),
            enabled = state.forwardEnabled,
            onClick = onForwardClick,
        )
        OverflowActionButton(
            icon = if (state.isCurrentPageBookmarked) Bookmark else BookmarkBorder,
            label = stringResource(
                if (state.isCurrentPageBookmarked) R.string.remove_bookmark
                else R.string.bookmark_this_page
            ),
            enabled = state.canBookmarkCurrentPage,
            onClick = onToggleBookmarkClick,
        )
        OverflowActionButton(
            icon = Share,
            label = stringResource(R.string.share),
            enabled = state.currentUrl != null,
            onClick = onShareClick,
        )
    }
}

@Composable
private fun OverflowActionButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    FilledTonalIconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(MIN_TOUCH_TARGET)
            .graphicsLayer { alpha = if (enabled) 1f else DISABLED_ALPHA },
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
internal fun BrowserNavigationProgress(
    progressPercent: Int?,
    modifier: Modifier = Modifier,
) {
    val percent = progressPercent?.coerceIn(1, 99) ?: return
    val dimensions = rememberBrowserNavBarDimensions()
    val primary = MaterialTheme.colorScheme.primary
    val animatedProgress by animateFloatAsState(
        targetValue = percent / 100f,
        animationSpec = tween(durationMillis = 120),
        label = "pageLoadProgress",
    )
    LinearProgressIndicator(
        progress = { animatedProgress },
        modifier = Modifier
            .then(modifier)
            .fillMaxWidth()
            .height(dimensions.progressHeight),
        color = primary,
        trackColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
        gapSize = 0.dp,
        drawStopIndicator = {},
        strokeCap = ProgressIndicatorDefaults.LinearStrokeCap,
    )
}

internal data class BrowserNavBarDimensions(
    val navBarHeight: Dp,
    val actionSize: Dp,
    val iconSize: Dp,
    val progressHeight: Dp,
    val horizontalPadding: Dp,
    /** Height of the Chrome-style tab strip that sits above the wide-layout toolbar. */
    val tabStripHeight: Dp,
    /** Height of the address field, inset from the toolbar row so the row breathes. */
    val addressBarHeight: Dp,
)

@Composable
internal fun rememberBrowserNavBarDimensions(): BrowserNavBarDimensions {
    val adaptiveInfo = rememberAdaptiveLayoutInfo()

    return remember(adaptiveInfo.widthDp, adaptiveInfo.heightDp, adaptiveInfo.isTvLike) {
        browserNavBarDimensionsFor(
            screenWidthDp = adaptiveInfo.widthDp,
            screenHeightDp = adaptiveInfo.heightDp,
            isTvLike = adaptiveInfo.isTvLike,
        )
    }
}

internal fun browserNavBarDimensionsFor(
    screenWidthDp: Int,
    screenHeightDp: Int,
    isTvLike: Boolean,
): BrowserNavBarDimensions {
    val compactHeight = screenHeightDp < COMPACT_HEIGHT_DP
    val expandedWidth = screenWidthDp >= EXPANDED_WIDTH_DP
    return BrowserNavBarDimensions(
        navBarHeight = when {
            isTvLike -> 56.dp
            expandedWidth -> 48.dp
            else -> 52.dp
        },
        actionSize = when {
            isTvLike -> 56.dp
            else -> MIN_TOUCH_TARGET
        },
        iconSize = when {
            compactHeight -> 20.dp
            isTvLike -> 26.dp
            expandedWidth -> 24.dp
            else -> 22.dp
        },
        progressHeight = if (expandedWidth) 3.dp else 2.dp,
        horizontalPadding = when {
            expandedWidth -> 12.dp
            compactHeight -> 6.dp
            else -> 8.dp
        },
        // Chrome's own tab strip: the tabs fill it edge to edge and merge into the toolbar below.
        tabStripHeight = if (isTvLike) 44.dp else 40.dp,
        addressBarHeight = when {
            isTvLike -> 44.dp
            expandedWidth -> 40.dp
            else -> 44.dp
        },
    )
}

internal enum class BrowserMenuPageActionsPlacement { First, Last, None }

internal val MIN_TOUCH_TARGET = 48.dp
internal val BrowserMoreMenuWidth = 248.dp
internal const val DISABLED_ALPHA = 0.35f
internal const val ADDRESS_PLACEHOLDER_ALPHA = 0.65f

private val ADDRESS_BAR_HORIZONTAL_PADDING = 14.dp
private val ADDRESS_BAR_CONTENT_SPACING = 10.dp
private const val COMPACT_HEIGHT_DP = 600
private const val EXPANDED_WIDTH_DP = 600

private val PrivateToolbarContainer = Color(0xFF202124)
private val PrivateFrame = Color(0xFF303134)
private val PrivateAddressContainer = Color(0xFF303134)
private val PrivateAddressIconContainer = Color(0xFF3C4043)
private val PrivateToolbarContent = Color(0xFFE8EAED)
private val PrivateToolbarInactiveContent = Color(0xFF9AA0A6)
private val PrivateOutline = Color(0xFF5F6368)
