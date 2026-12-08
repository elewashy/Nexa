package com.elewashy.nexa.feature.browser.presentation.contextmenu

import com.elewashy.nexa.feature.tabs.domain.model.BrowsingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The long-press menu's action policy: which actions each kind of hit offers, and how browsing
 * mode and platform support narrow them. The policy is pure, so this covers the whole matrix
 * without a WebView.
 */
@RunWith(RobolectricTestRunner::class)
class BrowserContextMenuActionsTest {

    private val webLink = LinkInfo(url = "https://example.com/article")

    private fun sections(
        target: BrowserContextMenuTarget,
        mode: BrowsingMode = BrowsingMode.Normal,
        privateBrowsingAvailable: Boolean = true,
    ) = BrowserContextMenuActions.sections(target, mode, privateBrowsingAvailable)

    private fun actions(
        target: BrowserContextMenuTarget,
        mode: BrowsingMode = BrowsingMode.Normal,
        privateBrowsingAvailable: Boolean = true,
    ): List<ContextMenuAction> = sections(target, mode, privateBrowsingAvailable)
        .flatMap { it.actions }

    // ── Links ────────────────────────────────────────────────────────────

    @Test
    fun `a web link offers opening, copying, downloading and sharing`() {
        val target = BrowserContextMenuTarget.Link(webLink)

        assertEquals(
            listOf(
                ContextMenuAction.OPEN_IN_NEW_TAB,
                ContextMenuAction.OPEN_IN_INCOGNITO_TAB,
                ContextMenuAction.COPY_LINK_ADDRESS,
                ContextMenuAction.DOWNLOAD_LINK,
                ContextMenuAction.SHARE,
            ),
            actions(target),
        )
        // Every link action works on the link itself: no section header needed for a lone group.
        assertTrue(sections(target).all { it.titleRes == null })
    }

    @Test
    fun `a private tab never offers to leave private browsing`() {
        val target = BrowserContextMenuTarget.Link(webLink)

        val actions = actions(target, mode = BrowsingMode.Private)

        assertFalse(ContextMenuAction.OPEN_IN_INCOGNITO_TAB in actions)
        assertTrue(ContextMenuAction.OPEN_IN_NEW_TAB in actions)
    }

    @Test
    fun `an incognito entry requires platform support`() {
        val target = BrowserContextMenuTarget.Link(webLink)

        val actions = actions(target, privateBrowsingAvailable = false)

        assertFalse(ContextMenuAction.OPEN_IN_INCOGNITO_TAB in actions)
        assertTrue(ContextMenuAction.OPEN_IN_NEW_TAB in actions)
    }

    @Test
    fun `a non-web link is copied but never opened, downloaded or shared`() {
        val target = BrowserContextMenuTarget.Link(LinkInfo("mailto:team@example.com"))

        assertEquals(listOf(ContextMenuAction.COPY_LINK_ADDRESS), actions(target))
    }

    // ── Images ───────────────────────────────────────────────────────────

    @Test
    fun `a web image offers opening, saving, copying and sharing`() {
        val target = BrowserContextMenuTarget.Image(ImageInfo("https://example.com/a.png"))

        assertEquals(
            listOf(
                ContextMenuAction.OPEN_IMAGE_IN_NEW_TAB,
                ContextMenuAction.SAVE_IMAGE,
                ContextMenuAction.COPY_IMAGE_ADDRESS,
                ContextMenuAction.SHARE,
            ),
            actions(target),
        )
        assertTrue(sections(target).all { it.titleRes == null })
    }

    @Test
    fun `an inline image is viewed and saved, never opened or copied`() {
        val target = BrowserContextMenuTarget.Image(
            ImageInfo("data:image/png;base64,iVBORw0KGgo="),
        )

        assertEquals(
            listOf(
                ContextMenuAction.VIEW_IMAGE,
                ContextMenuAction.SAVE_IMAGE,
                ContextMenuAction.SHARE,
            ),
            actions(target),
        )
    }

    @Test
    fun `a blob image is saved without being opened, copied or shared`() {
        val target = BrowserContextMenuTarget.Image(ImageInfo("blob:https://example.com/8f"))

        val actions = actions(target)

        // A blob: address means nothing outside the page's own document.
        assertFalse(ContextMenuAction.OPEN_IMAGE_IN_NEW_TAB in actions)
        assertFalse(ContextMenuAction.COPY_IMAGE_ADDRESS in actions)
        assertFalse(ContextMenuAction.SHARE in actions)
        assertTrue(ContextMenuAction.SAVE_IMAGE in actions)
    }

    // ── Linked images ────────────────────────────────────────────────────

    @Test
    fun `a linked image offers both groups with their own headers`() {
        val image = ImageInfo("https://example.com/a.png")
        val target = BrowserContextMenuTarget.Link(
            link = webLink.copy(image = image),
            image = image,
        )

        val sections = sections(target)

        assertEquals(2, sections.size)
        assertEquals(
            listOf(
                ContextMenuAction.OPEN_IN_NEW_TAB,
                ContextMenuAction.OPEN_IN_INCOGNITO_TAB,
                ContextMenuAction.COPY_LINK_ADDRESS,
                ContextMenuAction.DOWNLOAD_LINK,
                ContextMenuAction.SHARE,
            ),
            sections[0].actions,
        )
        assertEquals(
            listOf(
                ContextMenuAction.OPEN_IMAGE_IN_NEW_TAB,
                ContextMenuAction.SAVE_IMAGE,
                ContextMenuAction.COPY_IMAGE_ADDRESS,
                ContextMenuAction.SHARE,
            ),
            sections[1].actions,
        )
        assertTrue(sections.all { it.titleRes != null })
    }

    @Test
    fun `an empty target offers no menu at all`() {
        val sections = BrowserContextMenuActions.sections(
            target = BrowserContextMenuTarget.Image(ImageInfo("")),
            mode = BrowsingMode.Normal,
            privateBrowsingAvailable = true,
        )

        assertTrue(sections.isEmpty())
    }
}
