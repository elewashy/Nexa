package com.elewashy.nexa.feature.browser.presentation.contextmenu

import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** How a WebView hit test maps to the menu's target, and which hits produce no menu at all. */
@RunWith(RobolectricTestRunner::class)
class ContextMenuHandlerTargetTest {

    private val handler = ContextMenuHandler()

    @Test
    fun `a link hit resolves to its href`() {
        val target = handler.targetFor(WebView.HitTestResult.SRC_ANCHOR_TYPE, "https://example.com/a")

        assertEquals(
            BrowserContextMenuTarget.Link(LinkInfo("https://example.com/a")),
            target,
        )
    }

    @Test
    fun `an image hit resolves to its source`() {
        val target = handler.targetFor(WebView.HitTestResult.IMAGE_TYPE, "https://example.com/a.png")

        assertEquals(
            BrowserContextMenuTarget.Image(ImageInfo("https://example.com/a.png")),
            target,
        )
    }

    @Test
    fun `a linked image starts as an image and grows its link later`() {
        val target = handler.targetFor(
            WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE,
            "https://example.com/a.png",
        )

        assertEquals(BrowserContextMenuTarget.Image(ImageInfo("https://example.com/a.png")), target)
    }

    @Test
    fun `an editable field keeps the WebView's own menu`() {
        assertNull(handler.targetFor(WebView.HitTestResult.EDIT_TEXT_TYPE, null))
    }

    @Test
    fun `an empty hit keeps the WebView's own handling`() {
        assertNull(handler.targetFor(WebView.HitTestResult.UNKNOWN_TYPE, null))
    }

    @Test
    fun `a hit with no address has nothing to act on`() {
        assertNull(handler.targetFor(WebView.HitTestResult.SRC_ANCHOR_TYPE, null))
        assertNull(handler.targetFor(WebView.HitTestResult.SRC_ANCHOR_TYPE, "   "))
        assertNull(handler.targetFor(WebView.HitTestResult.IMAGE_TYPE, ""))
    }

    @Test
    fun `a phone, email or map hit becomes an address target`() {
        listOf(
            WebView.HitTestResult.PHONE_TYPE to "tel:+15555550100",
            WebView.HitTestResult.EMAIL_TYPE to "mailto:team@example.com",
            WebView.HitTestResult.GEO_TYPE to "geo:0,0?q=Nexa",
        ).forEach { (type, address) ->
            assertTrue(
                "hit type $type should give an address target",
                handler.targetFor(type, address) is BrowserContextMenuTarget.Link,
            )
        }
    }
}
