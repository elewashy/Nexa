package com.elewashy.nexa.feature.browser.presentation.contextmenu

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.elewashy.nexa.R
import com.elewashy.nexa.feature.browser.domain.tabs.model.BrowsingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The rendered long-press menu: its header, its actions, and the tap that dispatches one. */
@RunWith(RobolectricTestRunner::class)
class BrowserContextMenuTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun string(id: Int): String = compose.activity.getString(id)

    @Test
    fun `a link menu shows the host and every link action`() {
        val state = BrowserContextMenuState()
        state.show(
            probeId = 1,
            target = BrowserContextMenuTarget.Link(
                LinkInfo("https://example.com/article", text = "Read more"),
            ),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )

        compose.setContent {
            MaterialTheme {
                BrowserContextMenu(state = state, onAction = {}, onDismiss = {})
            }
        }

        compose.onNodeWithText(string(R.string.context_menu_link_title)).assertExists()
        // The header shows the anchor text the hit reported, which is what the user aimed at.
        compose.onNodeWithText("Read more").assertExists()
        compose.onNodeWithText(string(R.string.context_menu_open_in_new_tab)).assertExists()
        compose.onNodeWithText(string(R.string.context_menu_open_in_incognito_tab))
            .assertExists()
        compose.onNodeWithText(string(R.string.context_menu_copy_link_address)).assertExists()
        compose.onNodeWithText(string(R.string.context_menu_download_link)).assertExists()
        compose.onNodeWithText(string(R.string.share)).assertExists()
    }

    @Test
    fun `tapping an action reports it and leaves dismissal to the host`() {
        val state = BrowserContextMenuState()
        state.show(
            probeId = 1,
            target = BrowserContextMenuTarget.Link(LinkInfo("https://example.com/article")),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )
        val actions = mutableListOf<ContextMenuAction>()
        var dismissed = false

        compose.setContent {
            MaterialTheme {
                BrowserContextMenu(
                    state = state,
                    onAction = { actions += it },
                    onDismiss = { dismissed = true },
                )
            }
        }
        compose.onNodeWithText(string(R.string.context_menu_copy_link_address)).performClick()

        assertEquals(listOf(ContextMenuAction.COPY_LINK_ADDRESS), actions)
        assertTrue(!dismissed)
        assertTrue(state.isVisible)
    }

    @Test
    fun `a linked image renders both groups`() {
        val image = ImageInfo("https://example.com/photo.png")
        val state = BrowserContextMenuState()
        state.show(
            probeId = 1,
            target = BrowserContextMenuTarget.Link(
                link = LinkInfo("https://example.com/article", image = image),
                image = image,
            ),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )

        compose.setContent {
            MaterialTheme {
                BrowserContextMenu(state = state, onAction = {}, onDismiss = {})
            }
        }

        compose.onNodeWithText(string(R.string.context_menu_section_link)).assertExists()
        compose.onNodeWithText(string(R.string.context_menu_section_image)).assertExists()
        compose.onNodeWithText(string(R.string.context_menu_copy_link_address)).assertExists()
        compose.onNodeWithText(string(R.string.context_menu_copy_image_address)).assertExists()
    }

    @Test
    fun `the close button dismisses the menu`() {
        val state = BrowserContextMenuState()
        state.show(
            probeId = 1,
            target = BrowserContextMenuTarget.Link(LinkInfo("https://example.com/article")),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )
        var dismissed = false

        compose.setContent {
            MaterialTheme {
                BrowserContextMenu(state = state, onAction = {}, onDismiss = { dismissed = true })
            }
        }
        compose.onNodeWithContentDescription(string(R.string.close)).performClick()

        assertTrue(dismissed)
    }
}
