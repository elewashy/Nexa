package com.elewashy.nexa.ui.components.navigation

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.elewashy.nexa.R
import com.elewashy.nexa.ui.adaptive.rememberAdaptiveLayoutInfo
import com.elewashy.nexa.ui.components.common.rememberBottomBarOverflowMenuPositionProvider
import com.elewashy.nexa.ui.icons.Add
import com.elewashy.nexa.ui.icons.Close
import com.elewashy.nexa.ui.icons.Home
import com.elewashy.nexa.ui.icons.MoreHoriz
import com.elewashy.nexa.ui.icons.MoreVert
import com.elewashy.nexa.ui.icons.Refresh
import com.elewashy.nexa.ui.icons.Search

/**
 * Compact bottom action bar used by phones and other compact windows. The search action toggles an
 * inline address preview ([onToggleAddressPreview]); tapping the preview opens the omnibox via
 * [BrowserNavBarActions.onOpenSearch] and its close button calls [onDismissAddressPreview].
 */
@Composable
fun BrowserNavBar(
    state: BrowserNavBarState,
    pageFavicon: Bitmap?,
    actions: BrowserNavBarActions,
    onToggleAddressPreview: () -> Unit,
    onDismissAddressPreview: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!state.toolbarVisible) return

    val palette = browserToolbarPalette(state.isPrivate)
    val dimensions = rememberBrowserNavBarDimensions()
    val adaptiveInfo = rememberAdaptiveLayoutInfo()
    val bottomMenuPositionProvider = rememberBottomBarOverflowMenuPositionProvider()

    Column(
        modifier = modifier
            .widthIn(max = if (adaptiveInfo.isTvLike) 720.dp else adaptiveInfo.contentMaxWidth)
            .fillMaxWidth()
            .background(palette.container),
    ) {
        BrowserNavigationProgress(progressPercent = state.progressPercent)

        AnimatedContent(
            targetState = state.addressPreviewVisible,
            transitionSpec = {
                (fadeIn(tween(180)) + expandHorizontally(expandFrom = Alignment.CenterHorizontally))
                    .togetherWith(
                        fadeOut(tween(120)) + shrinkHorizontally(shrinkTowards = Alignment.CenterHorizontally)
                    )
                    .using(SizeTransform(clip = false))
            },
            contentAlignment = Alignment.Center,
            label = "browserAddressPreview",
            modifier = Modifier
                .fillMaxWidth()
                .height(dimensions.navBarHeight),
        ) { previewVisible ->
            if (previewVisible) {
                BrowserAddressPreview(
                    currentUrl = state.urlText,
                    pageFavicon = pageFavicon,
                    isPrivate = state.isPrivate,
                    palette = palette,
                    addressBarHeight = dimensions.addressBarHeight,
                    onUrlClick = actions.onOpenSearch,
                    onDismiss = onDismissAddressPreview,
                    modifier = Modifier.padding(horizontal = dimensions.horizontalPadding),
                )
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(dimensions.navBarHeight)
                        .padding(horizontal = dimensions.horizontalPadding),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceEvenly,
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
                        icon = Refresh,
                        contentDescription = stringResource(R.string.refresh_btn),
                        tint = palette.content,
                        visible = state.refreshVisible,
                        dimensions = dimensions,
                        onClick = actions.onRefresh,
                    )
                    NavAction(
                        icon = Search,
                        contentDescription = stringResource(R.string.search),
                        tint = palette.content,
                        visible = state.linkButtonVisible,
                        dimensions = dimensions,
                        onClick = onToggleAddressPreview,
                        // Long-press skips the address preview and opens the search bar directly.
                        onLongClick = actions.onOpenSearch,
                        onLongClickLabel = stringResource(R.string.search_or_enter_address),
                    )
                    TabCountAction(
                        tabCount = state.tabCount,
                        tint = palette.content,
                        dimensions = dimensions,
                        actions = actions,
                        menuPositionProvider = bottomMenuPositionProvider,
                    )
                    if (state.moreOptionsVisible) {
                        MoreOptionsAction(
                            state = state,
                            primary = palette.content,
                            dimensions = dimensions,
                            icon = MoreHoriz,
                            menuPositionProvider = bottomMenuPositionProvider,
                            actions = actions,
                        )
                    }
                }
            }
        }
    }
}

/** Compact top toolbar modeled after a conventional browser address row. */
@Composable
fun BrowserTopNavBar(
    state: BrowserNavBarState,
    pageFavicon: Bitmap?,
    actions: BrowserNavBarActions,
    modifier: Modifier = Modifier,
) {
    if (!state.toolbarVisible) return

    val dimensions = rememberBrowserNavBarDimensions()
    val palette = browserToolbarPalette(state.isPrivate)
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = palette.container,
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(dimensions.navBarHeight)
                    .padding(horizontal = dimensions.horizontalPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(BAR_ACTION_SPACING),
            ) {
                NavAction(
                    icon = Home,
                    contentDescription = stringResource(R.string.home_btn),
                    tint = palette.content,
                    dimensions = dimensions,
                    visible = state.homeVisible,
                    onClick = actions.onHome,
                )
                BrowserAddressBar(
                    currentUrl = state.urlText,
                    pageFavicon = pageFavicon,
                    palette = palette,
                    compactLabel = true,
                    height = dimensions.addressBarHeight,
                    allowFaviconLookup = !state.isPrivate,
                    onClick = actions.onOpenSearch,
                    modifier = Modifier.weight(1f),
                )
                NavAction(
                    icon = Add,
                    contentDescription = stringResource(R.string.new_tab),
                    tint = palette.content,
                    dimensions = dimensions,
                    onClick = actions.onNewTab,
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
                        pageActionsPlacement = BrowserMenuPageActionsPlacement.First,
                        actions = actions,
                    )
                }
            }
            BrowserNavigationProgress(progressPercent = state.progressPercent)
        }
    }
}

/** The inline address row the compact bottom bar shows after the search action. */
@Composable
private fun BrowserAddressPreview(
    currentUrl: String,
    pageFavicon: Bitmap?,
    isPrivate: Boolean,
    palette: BrowserToolbarPalette,
    addressBarHeight: Dp,
    onUrlClick: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BAR_ACTION_SPACING),
    ) {
        BrowserAddressBar(
            currentUrl = currentUrl,
            pageFavicon = pageFavicon,
            palette = palette,
            compactLabel = false,
            height = addressBarHeight,
            allowFaviconLookup = !isPrivate,
            onClick = onUrlClick,
            modifier = Modifier.weight(1f),
        )
        IconButton(
            onClick = onDismiss,
            modifier = Modifier.size(MIN_TOUCH_TARGET),
        ) {
            Icon(
                imageVector = Close,
                contentDescription = stringResource(R.string.close_search),
                tint = palette.content,
            )
        }
    }
}

/** Gap between an action button and the address field in both compact toolbars. */
private val BAR_ACTION_SPACING = 4.dp
