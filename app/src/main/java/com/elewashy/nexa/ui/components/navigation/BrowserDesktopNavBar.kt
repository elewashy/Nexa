package com.elewashy.nexa.ui.components.navigation

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.elewashy.nexa.R
import com.elewashy.nexa.core.util.UrlDisplay
import com.elewashy.nexa.ui.components.common.SiteFavicon
import com.elewashy.nexa.ui.icons.Add
import com.elewashy.nexa.ui.icons.ArrowBack
import com.elewashy.nexa.ui.icons.ArrowForward
import com.elewashy.nexa.ui.icons.Bookmark
import com.elewashy.nexa.ui.icons.BookmarkBorder
import com.elewashy.nexa.ui.icons.Close
import com.elewashy.nexa.ui.icons.Home
import com.elewashy.nexa.ui.icons.MoreVert
import com.elewashy.nexa.ui.icons.Refresh
import com.elewashy.nexa.ui.icons.Share
import kotlin.math.floor
import kotlin.math.min

/**
 * Desktop-browser chrome for tablets and larger windows: a Chrome-style tab strip above the address
 * toolbar, in place of the phone toolbars and of the former side rail.
 *
 * The tabs and the toolbar share one surface, so the active tab reads as part of the row below it,
 * while the strip around the tabs, the status bar, and the address field sit one tonal step up.
 */
@Composable
fun BrowserDesktopNavBar(
    state: BrowserNavBarState,
    pageFavicon: Bitmap?,
    actions: BrowserNavBarActions,
    runtimeFaviconFor: (Long) -> Bitmap?,
    modifier: Modifier = Modifier,
) {
    if (!state.toolbarVisible) return

    val palette = browserToolbarPalette(isPrivate = state.isPrivate, tabbedChrome = true)
    val dimensions = rememberBrowserNavBarDimensions()

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = palette.frame,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            BrowserTabStrip(
                state = state,
                palette = palette,
                dimensions = dimensions,
                actions = actions,
                runtimeFaviconFor = runtimeFaviconFor,
            )
            // The active tab and this band share one surface, so the tab reads as part of the row
            // below it. The band spans the window; capping it would leave the strip color at the
            // edges of a wide display.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.container),
            ) {
                BrowserToolbarRow(
                    state = state,
                    pageFavicon = pageFavicon,
                    palette = palette,
                    dimensions = dimensions,
                    actions = actions,
                )
                BrowserNavigationProgress(progressPercent = state.progressPercent)
            }
        }
    }
}

/**
 * Address row: page navigation, reload, the address field, bookmarking, sharing, the tab overview,
 * and the overflow menu.
 *
 * The order matches a desktop browser's toolbar — home, back, forward, reload, address field — so
 * the pointer and the eye find the same controls in the same places as on the desktop.
 */
@Composable
private fun BrowserToolbarRow(
    state: BrowserNavBarState,
    pageFavicon: Bitmap?,
    palette: BrowserToolbarPalette,
    dimensions: BrowserNavBarDimensions,
    actions: BrowserNavBarActions,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(dimensions.navBarHeight)
            .padding(horizontal = dimensions.horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NavAction(
            icon = Home,
            contentDescription = stringResource(R.string.home_btn),
            tint = palette.content,
            visible = state.homeVisible,
            dimensions = dimensions,
            onClick = actions.onHome,
        )
        NavAction(
            icon = ArrowBack,
            contentDescription = stringResource(R.string.back),
            tint = palette.content,
            enabled = state.backEnabled,
            dimensions = dimensions,
            onClick = actions.onBack,
        )
        NavAction(
            icon = ArrowForward,
            contentDescription = stringResource(R.string.forward),
            tint = palette.content,
            enabled = state.forwardEnabled,
            dimensions = dimensions,
            onClick = actions.onForward,
        )
        NavAction(
            icon = Refresh,
            contentDescription = stringResource(R.string.refresh_btn),
            tint = palette.content,
            visible = state.refreshVisible,
            dimensions = dimensions,
            onClick = actions.onRefresh,
        )
        BrowserAddressBar(
            currentUrl = state.urlText,
            pageFavicon = pageFavicon,
            palette = palette,
            // Host and path, without the scheme: the wide row is not the place to spend width on
            // "https://", and the URL editor shows the full address when it is opened.
            compactLabel = true,
            height = dimensions.addressBarHeight,
            allowFaviconLookup = !state.isPrivate,
            onClick = actions.onOpenSearch,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = TOOLBAR_SPACING),
        )
        NavAction(
            icon = if (state.isCurrentPageBookmarked) Bookmark else BookmarkBorder,
            contentDescription = stringResource(
                if (state.isCurrentPageBookmarked) R.string.remove_bookmark
                else R.string.bookmark_this_page
            ),
            tint = palette.content,
            enabled = state.canBookmarkCurrentPage,
            dimensions = dimensions,
            onClick = actions.onToggleBookmark,
        )
        NavAction(
            icon = Share,
            contentDescription = stringResource(R.string.share),
            tint = palette.content,
            enabled = state.currentUrl != null,
            dimensions = dimensions,
            onClick = { state.currentUrl?.let(actions.onShare) },
        )
        TabCountAction(
            tabCount = state.tabCount,
            tint = palette.content,
            dimensions = dimensions,
            actions = actions,
        )
        if (state.moreOptionsVisible) {
            MoreOptionsAction(
                state = state,
                primary = palette.content,
                dimensions = dimensions,
                icon = MoreVert,
                // Back, forward, bookmark, and share are already on this row.
                pageActionsPlacement = BrowserMenuPageActionsPlacement.None,
                actions = actions,
            )
        }
    }
}

/**
 * Horizontal tab strip. Tabs share the available width while they fit and switch to a scrolling
 * row of [MIN_TAB_WIDTH] tabs once they do not, so the strip stays usable from a single tab to a
 * full workspace.
 */
@Composable
private fun BrowserTabStrip(
    state: BrowserNavBarState,
    palette: BrowserToolbarPalette,
    dimensions: BrowserNavBarDimensions,
    actions: BrowserNavBarActions,
    runtimeFaviconFor: (Long) -> Bitmap?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(dimensions.tabStripHeight)
            .padding(horizontal = dimensions.horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // fill = false keeps the new-tab action next to the last tab while the tabs fit, and
        // pins it to the end of the strip once they overflow.
        BoxWithConstraints(modifier = Modifier.weight(1f, fill = false)) {
            val layout = remember(maxWidth, state.tabs.size) {
                browserTabStripLayoutFor(
                    availableWidth = maxWidth,
                    tabCount = state.tabs.size,
                )
            }
            val scrollState = rememberScrollState()
            val density = LocalDensity.current
            // Keep the tab the page area shows in view, scrolling only as far as needed so a tap on
            // a visible tab never moves the strip.
            LaunchedEffect(
                state.activeTabId,
                layout.isScrollable,
                layout.tabWidth,
                scrollState.viewportSize,
            ) {
                if (!layout.isScrollable) return@LaunchedEffect
                val index = state.tabs.indexOfFirst { it.id == state.activeTabId }
                if (index < 0) return@LaunchedEffect
                val tabWidthPx = with(density) { layout.tabWidth.toPx() }
                val viewport = scrollState.viewportSize
                if (viewport <= 0) return@LaunchedEffect
                val start = floor(index * tabWidthPx).toInt()
                val end = (start + tabWidthPx).toInt()
                when {
                    start < scrollState.value -> scrollState.scrollTo(start)
                    end > scrollState.value + viewport -> scrollState.scrollTo(end - viewport)
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(
                    state = scrollState,
                    enabled = layout.isScrollable,
                ),
                verticalAlignment = Alignment.Bottom,
            ) {
                state.tabs.forEachIndexed { index, tab ->
                    val next = state.tabs.getOrNull(index + 1)
                    TabStripChip(
                        tab = tab,
                        active = tab.id == state.activeTabId,
                        // Two inactive tabs of the same tone need a hairline to stay distinguishable.
                        trailingDivider = next != null &&
                            next.id != state.activeTabId &&
                            tab.id != state.activeTabId,
                        palette = palette,
                        width = layout.tabWidth,
                        height = dimensions.tabStripHeight,
                        runtimeFavicon = runtimeFaviconFor(tab.id),
                        onSelect = { actions.onSelectTab(tab.id) },
                        onClose = { actions.onCloseTab(tab.id) },
                    )
                }
            }
        }
        // Outside the scrolling tabs, so a long strip never hides the way to start a new one. It is
        // smaller than the toolbar's buttons so it fits the strip without overflowing into the row
        // of controls below; Material still gives it a full touch target.
        IconButton(
            onClick = actions.onNewTab,
            modifier = Modifier.size(NEW_TAB_BUTTON_SIZE),
        ) {
            Icon(
                imageVector = Add,
                contentDescription = stringResource(R.string.new_tab),
                tint = palette.content,
                modifier = Modifier.size(NEW_TAB_ICON_SIZE),
            )
        }
    }
}

/**
 * One tab, in Chrome's silhouette: rounded top corners and sides that flare outward into the
 * toolbar, so the active tab and the row below it read as a single surface. Tapping it switches the
 * page area to it; the close affordance closes it.
 */
@Composable
private fun TabStripChip(
    tab: BrowserTabChip,
    active: Boolean,
    trailingDivider: Boolean,
    palette: BrowserToolbarPalette,
    width: Dp,
    height: Dp,
    runtimeFavicon: Bitmap?,
    onSelect: () -> Unit,
    onClose: () -> Unit,
) {
    val title = remember(tab.title, tab.url) {
        tab.title.trim().ifBlank { UrlDisplay.hostAndPath(tab.url).trim() }
    }
    val untitledLabel = stringResource(R.string.new_tab)
    val label = title.ifBlank { untitledLabel }
    val contentColor = if (active) palette.tabActiveContent else palette.tabInactiveContent
    Box(
        modifier = Modifier
            .width(width)
            .height(height),
    ) {
        Surface(
            onClick = onSelect,
            modifier = Modifier
                .fillMaxWidth()
                .height(height)
                .semantics {
                    selected = active
                    role = Role.Tab
                },
            shape = ChromeTabShape,
            color = if (active) palette.tabActiveContainer else palette.frame,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = TAB_CONTENT_START_PADDING, end = TAB_CONTENT_END_PADDING),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TAB_CONTENT_SPACING),
            ) {
                SiteFavicon(
                    pageUrl = tab.url,
                    runtimeBitmap = runtimeFavicon,
                    allowPersistentLookup = !tab.isPrivate,
                    size = 16.dp,
                    shape = CircleShape,
                    containerColor = if (active) palette.addressIconContainer else palette.frame,
                )
                Text(
                    text = label,
                    modifier = Modifier.weight(1f),
                    color = contentColor,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.size(TAB_CLOSE_TARGET_SIZE),
                ) {
                    Icon(
                        imageVector = Close,
                        contentDescription = stringResource(R.string.close_tab_named, label),
                        tint = contentColor,
                        modifier = Modifier.size(TAB_CLOSE_ICON_SIZE),
                    )
                }
            }
        }
        if (trailingDivider) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(1.dp)
                    .fillMaxHeight(TAB_DIVIDER_HEIGHT_FRACTION)
                    .background(palette.content.copy(alpha = TAB_DIVIDER_ALPHA)),
            )
        }
    }
}

/**
 * Chrome's tab outline: rounded top corners, straight sides, and a flare at each bottom corner that
 * opens the side out to the full width of the tab.
 *
 * The flare is a quarter ellipse whose centre sits on the tab's own edge: it leaves the bottom edge
 * horizontally and turns vertical where it meets the side, so the tab melts into the toolbar below
 * it instead of ending in a rounded foot. The flare is narrower than it is tall ([flareWidth] <
 * [flareHeight]), which is what gives Chrome's tab its long, gradual sweep.
 *
 * All radii collapse on a tab too narrow or too short to hold them, so a squeezed strip never draws
 * a self-intersecting path.
 */
internal fun chromeTabShape(
    topRadius: Dp,
    flareWidth: Dp,
    flareHeight: Dp,
): Shape = object : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val width = size.width
        val height = size.height
        val half = min(width / 2f, height)
        val top = with(density) { topRadius.toPx() }.coerceIn(0f, half)
        // The flare may not eat into the straight side above it, nor overflow the tab's height.
        val room = min(width / 2f - top, height / 2f).coerceAtLeast(0f)
        val flareW = with(density) { flareWidth.toPx() }.coerceIn(0f, room)
        val flareH = with(density) { flareHeight.toPx() }.coerceIn(0f, room)
        val path = Path().apply {
            moveTo(0f, height)
            arcTo(
                rect = Rect(-flareW, height - 2f * flareH, flareW, height),
                startAngleDegrees = 90f,
                sweepAngleDegrees = -90f,
                forceMoveTo = false,
            )
            lineTo(flareW, top)
            arcTo(
                rect = Rect(flareW, 0f, flareW + 2f * top, 2f * top),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false,
            )
            lineTo(width - flareW - top, 0f)
            arcTo(
                rect = Rect(width - flareW - 2f * top, 0f, width - flareW, 2f * top),
                startAngleDegrees = 270f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false,
            )
            lineTo(width - flareW, height - flareH)
            arcTo(
                rect = Rect(width - flareW, height - 2f * flareH, width + flareW, height),
                startAngleDegrees = 180f,
                sweepAngleDegrees = -90f,
                forceMoveTo = false,
            )
            close()
        }
        return Outline.Generic(path)
    }
}

/** Width assigned to every tab and whether the strip must scroll to reach them all. */
internal data class BrowserTabStripLayout(
    val tabWidth: Dp,
    val isScrollable: Boolean,
)

/**
 * Fits every tab into [availableWidth], the width of the scrolling tab area. The new-tab action
 * sits outside that area, so a full strip never hides it.
 *
 * Tabs shrink with the strip until [minTabWidth]; past that point every tab keeps the minimum and
 * the strip scrolls. Few tabs stop growing at [maxTabWidth] so a single tab never spans the window.
 */
internal fun browserTabStripLayoutFor(
    availableWidth: Dp,
    tabCount: Int,
    minTabWidth: Dp = MIN_TAB_WIDTH,
    maxTabWidth: Dp = MAX_TAB_WIDTH,
): BrowserTabStripLayout {
    if (tabCount <= 0) return BrowserTabStripLayout(maxTabWidth, isScrollable = false)

    val fittedWidth = availableWidth / tabCount
    return if (fittedWidth >= minTabWidth) {
        BrowserTabStripLayout(fittedWidth.coerceAtMost(maxTabWidth), isScrollable = false)
    } else {
        BrowserTabStripLayout(minTabWidth, isScrollable = true)
    }
}

private val TOOLBAR_SPACING = 4.dp
private val TAB_CONTENT_START_PADDING = 20.dp
private val TAB_CONTENT_END_PADDING = 6.dp
private val TAB_CONTENT_SPACING = 8.dp
private val TAB_CLOSE_TARGET_SIZE = 32.dp
private val TAB_CLOSE_ICON_SIZE = 16.dp
private val NEW_TAB_BUTTON_SIZE = 32.dp
private val NEW_TAB_ICON_SIZE = 18.dp
private val MIN_TAB_WIDTH = 120.dp
private val MAX_TAB_WIDTH = 220.dp
private const val TAB_DIVIDER_HEIGHT_FRACTION = 0.45f
private const val TAB_DIVIDER_ALPHA = 0.16f

/** The tab silhouette: rounded top corners and the long flare into the toolbar below. */
private val ChromeTabShape = chromeTabShape(
    topRadius = 8.dp,
    flareWidth = 8.dp,
    flareHeight = 12.dp,
)
