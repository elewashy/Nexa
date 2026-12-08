package com.elewashy.nexa.feature.browser.presentation.contextmenu

import com.elewashy.nexa.feature.tabs.domain.model.BrowsingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The menu's state machine: what it publishes when it opens, how the asynchronous node data folds
 * in, and how a dismissed menu rejects the delivery that follows it.
 *
 * Robolectric, like the Compose surfaces that consume this state: the holder publishes through
 * Compose snapshot state.
 */
@RunWith(RobolectricTestRunner::class)
class BrowserContextMenuStateTest {

    private val webLink = LinkInfo(url = "https://example.com/article")
    private val image = ImageInfo("https://example.com/photo.png")

    private fun BrowserContextMenuState.actions() = sections.flatMap { it.actions }

    @Test
    fun `opening publishes the action list and tracks the tab mode`() {
        val state = BrowserContextMenuState()

        val probeId = 1
        state.show(
            probeId = probeId,
            target = BrowserContextMenuTarget.Link(webLink),
            mode = BrowsingMode.Private,
            privateBrowsingAvailable = true,
        )

        assertTrue(state.isVisible)
        assertEquals(BrowsingMode.Private, state.mode)
        assertEquals(webLink, state.target?.link)
        // Private browsing keeps the page open-able and shareable; only incognito is withheld.
        assertEquals(
            listOf(
                ContextMenuAction.OPEN_IN_NEW_TAB,
                ContextMenuAction.COPY_LINK_ADDRESS,
                ContextMenuAction.DOWNLOAD_LINK,
                ContextMenuAction.SHARE,
            ),
            state.actions(),
        )
    }

    @Test
    fun `a lone image hit has no address to copy`() {
        val state = BrowserContextMenuState()

        val probeId = 1
        state.show(
            probeId = probeId,
            target = BrowserContextMenuTarget.Image(image),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )

        assertNull(state.target?.link)
        assertEquals(image, state.target?.image)
        assertEquals(
            listOf(
                ContextMenuAction.OPEN_IMAGE_IN_NEW_TAB,
                ContextMenuAction.SAVE_IMAGE,
                ContextMenuAction.COPY_IMAGE_ADDRESS,
                ContextMenuAction.SHARE,
            ),
            state.actions(),
        )
    }

    @Test
    fun `probed node data turns a linked image into a two-section menu`() {
        val state = BrowserContextMenuState()
        val probeId = 1
        state.show(
            probeId = probeId,
            target = BrowserContextMenuTarget.Image(image),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )

        state.settleProbe(probeId, webLink.copy(image = image))

        assertEquals(webLink.copy(image = image), state.target?.link)
        assertEquals(2, state.sections.size)
        assertTrue(ContextMenuAction.OPEN_IN_NEW_TAB in state.actions())
        assertTrue(ContextMenuAction.COPY_IMAGE_ADDRESS in state.actions())
    }

    @Test
    fun `a probe for the anchor the hit already named changes nothing`() {
        val state = BrowserContextMenuState()
        val probeId = 1
        state.show(
            probeId = probeId,
            target = BrowserContextMenuTarget.Link(webLink),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )

        state.settleProbe(probeId, webLink.copy(text = "Read the article"))

        assertEquals(webLink, state.target?.link)
        assertEquals(1, state.sections.size)
    }

    @Test
    fun `a delivery for a dismissed menu is dropped`() {
        val state = BrowserContextMenuState()
        val probeId = 1
        state.show(
            probeId = probeId,
            target = BrowserContextMenuTarget.Image(image),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )
        state.dismiss()

        state.settleProbe(probeId, webLink)

        assertFalse(state.isVisible)
        assertNull(state.target)
        assertTrue(state.sections.isEmpty())
    }

    @Test
    fun `a delivery for a replaced menu is dropped`() {
        val state = BrowserContextMenuState()
        val staleId = 1
        state.show(
            probeId = staleId,
            target = BrowserContextMenuTarget.Image(image),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )
        val probeId = 2
        state.show(
            probeId = probeId,
            target = BrowserContextMenuTarget.Link(webLink),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )

        state.settleProbe(staleId, LinkInfo("https://stale.example/"))

        assertEquals(webLink, state.target?.link)
        assertEquals(1, state.sections.size)
    }

    @Test
    fun `a menu opened after a dismissal still accepts its own probe`() {
        val state = BrowserContextMenuState()
        state.show(
            probeId = 1,
            target = BrowserContextMenuTarget.Image(image),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )
        state.dismiss()
        state.show(
            probeId = 2,
            target = BrowserContextMenuTarget.Image(image),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )

        state.settleProbe(2, webLink.copy(image = image))

        // Numbering belongs to the handler, so a dismissal cannot desynchronise it from the menu.
        assertEquals(2, state.sections.size)
        assertEquals(webLink.copy(image = image), state.target?.link)
    }

    @Test
    fun `an empty delivery leaves the menu as the hit test resolved it`() {
        val state = BrowserContextMenuState()
        val probeId = 1
        state.show(
            probeId = probeId,
            target = BrowserContextMenuTarget.Link(webLink),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )

        state.settleProbe(probeId, null)

        assertEquals(webLink, state.target?.link)
        assertEquals(1, state.sections.size)
    }

    @Test
    fun `the menu remembers the tab mode it was opened for`() {
        val state = BrowserContextMenuState()

        val probeId = 1
        state.show(
            probeId = probeId,
            target = BrowserContextMenuTarget.Link(webLink),
            mode = BrowsingMode.Private,
            privateBrowsingAvailable = true,
        )

        // Dispatch reads this mode, so a private page's link can never open a normal tab.
        assertEquals(BrowsingMode.Private, state.mode)
    }
}
