package com.elewashy.nexa.feature.browser.presentation.chrome

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserNavBarDimensionsTest {
    private val phone = browserNavBarDimensionsFor(
        screenWidthDp = 360,
        screenHeightDp = 800,
        isTvLike = false,
    )
    private val tablet = browserNavBarDimensionsFor(
        screenWidthDp = 1280,
        screenHeightDp = 800,
        isTvLike = false,
    )
    private val shortWindow = browserNavBarDimensionsFor(
        screenWidthDp = 700,
        screenHeightDp = 500,
        isTvLike = false,
    )

    @Test
    fun `compact top and bottom toolbars consume the same shared row height`() {
        assertEquals(52.dp, phone.navBarHeight)
        assertTrue(phone.actionSize >= 48.dp)
    }

    @Test
    fun `the wide chrome keeps its address field inside the toolbar row`() {
        assertTrue(tablet.addressBarHeight < tablet.navBarHeight)
        assertTrue(tablet.addressBarHeight >= 40.dp)
    }

    @Test
    fun `the tab strip is shorter than the toolbar it sits on`() {
        assertTrue(tablet.tabStripHeight < tablet.navBarHeight)
        assertEquals(40.dp, tablet.tabStripHeight)
    }

    @Test
    fun `a tab fits the strip without overflowing into the toolbar`() {
        // The active tab fills the strip edge to edge, so a taller button inside it would spill
        // over the row of controls below.
        assertTrue(tablet.tabStripHeight <= tablet.actionSize)
    }

    @Test
    fun `every chrome keeps its controls at a touchable size`() {
        assertEquals(48.dp, phone.actionSize)
        assertEquals(48.dp, tablet.actionSize)
        assertEquals(48.dp, shortWindow.actionSize)
    }

    @Test
    fun `medium and expanded windows share one chrome height`() {
        val medium = browserNavBarDimensionsFor(700, 1200, isTvLike = false)

        // Rotating a tablet, or resizing a freeform window, must not resize the chrome.
        assertEquals(tablet.navBarHeight, medium.navBarHeight)
        assertEquals(tablet.tabStripHeight, medium.tabStripHeight)
        assertEquals(tablet.addressBarHeight, medium.addressBarHeight)
    }

    @Test
    fun `a short window compresses the icon without shrinking the touch target`() {
        assertEquals(48.dp, shortWindow.navBarHeight)
        assertEquals(20.dp, shortWindow.iconSize)
        assertEquals(48.dp, shortWindow.actionSize)
    }

    @Test
    fun `the tv layout keeps roomier controls`() {
        val tv = browserNavBarDimensionsFor(1920, 1080, isTvLike = true)

        assertEquals(56.dp, tv.navBarHeight)
        assertEquals(56.dp, tv.actionSize)
        assertTrue(tv.addressBarHeight < tv.navBarHeight)
    }
}
