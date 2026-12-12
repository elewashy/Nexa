package com.elewashy.nexa.feature.browser.presentation.chrome

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserTabStripLayoutTest {

    @Test
    fun `tabs share the strip while they fit`() {
        val layout = browserTabStripLayoutFor(
            availableWidth = 700.dp,
            tabCount = 5,
        )

        // Tabs sit edge to edge in Chrome's strip, so the width divides evenly.
        assertEquals(140.dp, layout.tabWidth)
        assertFalse(layout.isScrollable)
    }

    @Test
    fun `a lone tab stops growing so it never spans the window`() {
        val layout = browserTabStripLayoutFor(
            availableWidth = 1200.dp,
            tabCount = 1,
        )

        assertEquals(220.dp, layout.tabWidth)
        assertFalse(layout.isScrollable)
    }

    @Test
    fun `many tabs keep the minimum width and scroll`() {
        val layout = browserTabStripLayoutFor(
            availableWidth = 460.dp,
            tabCount = 20,
        )

        assertEquals(120.dp, layout.tabWidth)
        assertTrue(layout.isScrollable)
    }

    @Test
    fun `a narrow strip is still scrollable instead of squeezing tabs away`() {
        val layout = browserTabStripLayoutFor(
            availableWidth = 120.dp,
            tabCount = 2,
        )

        assertEquals(120.dp, layout.tabWidth)
        assertTrue(layout.isScrollable)
    }

    @Test
    fun `an empty strip has no width to distribute`() {
        val layout = browserTabStripLayoutFor(
            availableWidth = 700.dp,
            tabCount = 0,
        )

        assertEquals(220.dp, layout.tabWidth)
        assertFalse(layout.isScrollable)
    }
}
