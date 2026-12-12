package com.elewashy.nexa.feature.browser.presentation.contextmenu

import android.content.Context
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.elewashy.nexa.R
import com.elewashy.nexa.feature.browser.domain.tabs.model.BrowsingMode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What picking an action produces: which address it acts on, and which browsing mode a new tab
 * inherits. The WebView is only read for its settings during a download, which these cases avoid.
 */
@RunWith(RobolectricTestRunner::class)
class ContextMenuHandlerActionTest {

    private val handler = ContextMenuHandler()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val webView = WebView(context)

    private val link = LinkInfo("https://example.com/article")
    private val image = ImageInfo("https://example.com/photo.png")
    private val linkedImage = BrowserContextMenuTarget.Link(link.copy(image = image), image = image)

    private fun start(
        action: ContextMenuAction,
        target: BrowserContextMenuTarget,
        mode: BrowsingMode = BrowsingMode.Normal,
    ): ContextMenuCommand = handler.startAction(
        context = context,
        action = action,
        target = target,
        mode = mode,
        webView = webView,
    )

    @Test
    fun `open in new tab keeps the tab's mode`() {
        assertEquals(
            ContextMenuCommand.OpenTab(link.url, BrowsingMode.Normal),
            start(ContextMenuAction.OPEN_IN_NEW_TAB, linkedImage),
        )
        assertEquals(
            ContextMenuCommand.OpenTab(link.url, BrowsingMode.Private),
            start(ContextMenuAction.OPEN_IN_NEW_TAB, linkedImage, BrowsingMode.Private),
        )
    }

    @Test
    fun `open in incognito tab always asks for a private tab`() {
        assertEquals(
            ContextMenuCommand.OpenTab(link.url, BrowsingMode.Private),
            start(ContextMenuAction.OPEN_IN_INCOGNITO_TAB, linkedImage),
        )
    }

    @Test
    fun `opening a private page's image stays private`() {
        assertEquals(
            ContextMenuCommand.OpenTab(image.url, BrowsingMode.Private),
            start(ContextMenuAction.OPEN_IMAGE_IN_NEW_TAB, linkedImage, BrowsingMode.Private),
        )
    }

    @Test
    fun `copying uses the address of the element the action names`() {
        val confirm = R.string.url_copied
        assertEquals(
            ContextMenuCommand.CopyText(link.url, confirm),
            start(ContextMenuAction.COPY_LINK_ADDRESS, linkedImage),
        )
        assertEquals(
            ContextMenuCommand.CopyText(image.url, confirm),
            start(ContextMenuAction.COPY_IMAGE_ADDRESS, linkedImage),
        )
    }

    @Test
    fun `an inline image is shown, saved, and shared via inline commands`() {
        val dataUrl = "data:image/png;base64,iVBORw0KGgo="
        val target = BrowserContextMenuTarget.Image(ImageInfo(dataUrl))

        assertEquals(
            ContextMenuCommand.ShowInlineImage(dataUrl),
            start(ContextMenuAction.VIEW_IMAGE, target),
        )
        assertEquals(
            ContextMenuCommand.SaveInlineImage(dataUrl),
            start(ContextMenuAction.SAVE_IMAGE, target),
        )
        assertEquals(
            ContextMenuCommand.ShareInlineImage(dataUrl),
            start(ContextMenuAction.SHARE, target),
        )
    }

    @Test
    fun `an action with no value for the open menu does nothing`() {
        assertEquals(
            ContextMenuCommand.None,
            start(ContextMenuAction.OPEN_IN_NEW_TAB, BrowserContextMenuTarget.Image(image)),
        )
        assertEquals(
            ContextMenuCommand.None,
            start(ContextMenuAction.VIEW_IMAGE, linkedImage),
        )
    }
}
