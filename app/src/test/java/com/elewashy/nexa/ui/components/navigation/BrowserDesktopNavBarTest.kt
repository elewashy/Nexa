package com.elewashy.nexa.ui.components.navigation

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.elewashy.nexa.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Chrome-style tabbed chrome used by tablets and larger windows. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1280dp-h800dp")
class BrowserDesktopNavBarTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun string(id: Int, vararg args: Any): String = compose.activity.getString(id, *args)

    private val calls = mutableListOf<String>()

    private fun tab(id: Long, title: String) = BrowserTabChip(
        id = id,
        title = title,
        url = "https://tab$id.example/",
        isPrivate = false,
    )

    private val state = BrowserNavBarState(
        toolbarVisible = true,
        backEnabled = false,
        forwardEnabled = false,
        refreshVisible = true,
        homeVisible = true,
        moreOptionsVisible = true,
        linkButtonVisible = true,
        addressPreviewVisible = false,
        urlText = "https://search.example/page",
        pageTitle = "Search",
        progressPercent = null,
        currentUrl = "https://search.example/page",
        tabCount = 3,
        isPrivate = false,
        canBookmarkCurrentPage = true,
        isCurrentPageBookmarked = false,
        tabs = listOf(tab(1, "First tab"), tab(2, "Second tab"), tab(3, "Third tab")),
        activeTabId = 2,
    )

    private fun actions() = BrowserNavBarActions(
        onRefresh = { calls += "refresh" },
        onOpenSearch = { calls += "openSearch" },
        onHome = { calls += "home" },
        onTabs = { calls += "tabs" },
        onSelectTab = { calls += "selectTab$it" },
        onCloseTab = { calls += "closeTab$it" },
        onBack = { calls += "back" },
        onForward = { calls += "forward" },
        onShare = { calls += "share" },
        onNewTab = { calls += "newTab" },
        onNewRegularTab = { calls += "newRegularTab" },
        onNewPrivateTab = { calls += "newPrivateTab" },
        onBookmarks = { calls += "bookmarks" },
        onToggleBookmark = { calls += "toggleBookmark" },
        onDownloads = { calls += "downloads" },
        onHistory = { calls += "history" },
        onSettings = { calls += "settings" },
        onAdBlocker = { calls += "adBlocker" },
        onSetSiteAdBlocking = { calls += "siteAdBlocking" },
    )

    private fun setChrome(navBarState: BrowserNavBarState = state) {
        compose.setContent {
            MaterialTheme {
                BrowserDesktopNavBar(
                    state = navBarState,
                    pageFavicon = null,
                    actions = actions(),
                    runtimeFaviconFor = { null },
                )
            }
        }
    }

    @Test
    fun `the strip lists every tab of the window and marks the active one`() {
        setChrome()

        compose.onNodeWithText("First tab").assertIsDisplayed()
        compose.onNodeWithText("Second tab").assertIsDisplayed().assertIsSelected()
        compose.onNodeWithText("Third tab").assertIsDisplayed()
    }

    @Test
    fun `tapping a tab switches the page area to it`() {
        setChrome()

        compose.onNodeWithText("Third tab").performClick()

        assertEquals(listOf("selectTab3"), calls)
    }

    @Test
    fun `closing a tab closes that tab only`() {
        setChrome()

        compose.onNodeWithContentDescription(string(R.string.close_tab_named, "First tab"))
            .performClick()

        assertEquals(listOf("closeTab1"), calls)
    }

    @Test
    fun `the strip offers a new tab next to the last one`() {
        setChrome()

        compose.onNodeWithContentDescription(string(R.string.new_tab)).performClick()

        assertEquals(listOf("newTab"), calls)
    }

    @Test
    fun `a tab without a title falls back to its host`() {
        setChrome(
            state.copy(
                tabs = listOf(BrowserTabChip(7, "", "https://untitled.example/guide", false)),
                activeTabId = 7,
            ),
        )

        compose.onNodeWithText("untitled.example/guide").assertIsDisplayed()
    }

    @Test
    fun `the address row keeps browser history and reload one tap away`() {
        setChrome()

        compose.onNodeWithContentDescription(string(R.string.back)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(string(R.string.forward)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(string(R.string.refresh_btn)).performClick()

        assertEquals(listOf("refresh"), calls)
    }

    @Test
    fun `the address field shows host and path and opens the omnibox`() {
        setChrome()

        // The wide row abbreviates the scheme away; the URL editor shows the full address.
        compose.onNodeWithText("search.example/page").performClick()

        assertEquals(listOf("openSearch"), calls)
    }

    @Test
    fun `bookmarking and sharing stay on the address row`() {
        setChrome()

        compose.onNodeWithContentDescription(string(R.string.bookmark_this_page)).performClick()
        compose.onNodeWithContentDescription(string(R.string.share)).performClick()

        assertEquals(listOf("toggleBookmark", "share"), calls)
    }

    @Test
    fun `the overflow menu keeps the workspace entry points`() {
        setChrome()

        compose.onNodeWithContentDescription(string(R.string.more_options)).performClick()
        compose.onNodeWithText(string(R.string.downloads)).assertIsDisplayed().performClick()

        assertEquals(listOf("downloads"), calls)
    }

    @Test
    fun `the tab count still opens the tab overview`() {
        setChrome()

        compose.onNodeWithContentDescription(string(R.string.tabs_count_accessibility, 3))
            .performClick()

        assertEquals(listOf("tabs"), calls)
    }

    @Test
    fun `the tab strip sits directly above the toolbar`() {
        setChrome()

        val tab = compose.onNodeWithText("Second tab").getUnclippedBoundsInRoot()
        val address = compose.onNodeWithContentDescription(string(R.string.more_options))
            .getUnclippedBoundsInRoot()

        // The active tab and the row of controls below it are one continuous surface.
        assertEquals(address.top, tab.bottom)
    }

    @Test
    fun `the toolbar keeps the desktop order of controls`() {
        setChrome()

        val home = compose.onNodeWithContentDescription(string(R.string.home_btn))
            .getUnclippedBoundsInRoot()
        val back = compose.onNodeWithContentDescription(string(R.string.back))
            .getUnclippedBoundsInRoot()
        val forward = compose.onNodeWithContentDescription(string(R.string.forward))
            .getUnclippedBoundsInRoot()
        val reload = compose.onNodeWithContentDescription(string(R.string.refresh_btn))
            .getUnclippedBoundsInRoot()
        val address = compose.onNodeWithText("search.example/page").getUnclippedBoundsInRoot()

        assertTrue(home.left < back.left)
        assertTrue(back.left < forward.left)
        assertTrue(forward.left < reload.left)
        assertTrue(reload.right <= address.left)
    }

    @Test
    fun `the active tab merges into the toolbar while the strip sits a step above it`() {
        var palette: BrowserToolbarPalette? = null
        compose.setContent {
            MaterialTheme {
                palette = browserToolbarPalette(isPrivate = false, tabbedChrome = true)
            }
        }

        val chrome = requireNotNull(palette)
        assertEquals(chrome.container, chrome.tabActiveContainer)
        assertEquals(chrome.frame, chrome.addressContainer)
        assertNotEquals(chrome.container, chrome.frame)
    }

    @Test
    fun `a hidden toolbar renders nothing`() {
        setChrome(state.copy(toolbarVisible = false))

        compose.onNodeWithText("First tab").assertDoesNotExist()
        compose.onNodeWithContentDescription(string(R.string.more_options)).assertDoesNotExist()
    }
}
