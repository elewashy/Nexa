package com.elewashy.nexa.feature.browser.presentation.chrome

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * The tab silhouette is what makes the strip read as a desktop browser's: it has to be narrow at the
 * top, straight along the sides, and open out to the full width exactly at the bottom, where the tab
 * merges into the toolbar.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChromeTabShapeTest {

    /** Rasterized silhouette: the covered span of each row, in shape units. */
    private class Silhouette(val leading: List<Float?>, val trailing: List<Float?>) {
        fun leadingAt(row: Int) = leading[row]
        fun trailingAt(row: Int) = trailing[row]
    }

    private fun silhouette(
        width: Int = 220,
        height: Int = 44,
        top: Dp = 8.dp,
        flareWidth: Dp = 8.dp,
        flareHeight: Dp = 12.dp,
    ): Silhouette {
        val outline = chromeTabShape(top, flareWidth, flareHeight)
            .createOutline(Size(width.toFloat(), height.toFloat()), LayoutDirection.Ltr, Density(1f))
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            color = android.graphics.Color.BLACK
            isAntiAlias = false
        }
        Canvas(bitmap).drawPath((outline as Outline.Generic).path.asAndroidPath(), paint)

        val leading = ArrayList<Float?>(height)
        val trailing = ArrayList<Float?>(height)
        for (y in 0 until height) {
            var first: Float? = null
            var last: Float? = null
            for (x in 0 until width) {
                if (bitmap.getPixel(x, y) != 0) {
                    if (first == null) first = x.toFloat()
                    last = x.toFloat()
                }
            }
            leading += first
            trailing += last
        }
        return Silhouette(leading, trailing)
    }

    @Test
    fun `the tab fills its box top to bottom`() {
        val shape = silhouette()

        // The tab merges into the toolbar, so it may not leave a gap along either edge.
        assertTrue(shape.leadingAt(0) != null)
        assertTrue(shape.leadingAt(43) != null)
    }

    @Test
    fun `the sides are inset by the flare`() {
        val shape = silhouette()

        assertEquals(8f, requireNotNull(shape.leadingAt(22)), 0.6f)
        // The last covered pixel of the right side, mirrored.
        assertEquals(211f, requireNotNull(shape.trailingAt(22)), 0.6f)
    }

    @Test
    fun `the top corners are rounded inside the sides`() {
        val shape = silhouette()
        val side = requireNotNull(shape.leadingAt(22))
        val nearTop = requireNotNull(shape.leadingAt(0))

        assertTrue("top corner should be inside the side, was $nearTop", nearTop > side)
    }

    @Test
    fun `the tab flares out to its full width at the bottom`() {
        val shape = silhouette()
        val side = requireNotNull(shape.leadingAt(22))
        val justAboveBottom = requireNotNull(shape.leadingAt(43))

        assertTrue("bottom should flare past the side, was $justAboveBottom", justAboveBottom < side)
        assertTrue(
            "the flare should reach the box edge, was $justAboveBottom",
            justAboveBottom <= 2.5f,
        )
    }

    @Test
    fun `the silhouette is symmetric`() {
        val shape = silhouette()

        listOf(0, 22, 43).forEach { row ->
            val leading = requireNotNull(shape.leadingAt(row))
            val trailing = requireNotNull(shape.trailingAt(row))
            assertEquals(219f - leading, trailing, 0.6f)
        }
    }

    @Test
    fun `a strip squeezed under the radii still draws a closed tab`() {
        // A minimum-width tab on a short strip must not fold the outline over itself.
        val shape = silhouette(width = 12, height = 10)

        listOf(0, 5, 9).forEach { row ->
            val leading = requireNotNull(shape.leadingAt(row)) { "row $row is empty" }
            val trailing = requireNotNull(shape.trailingAt(row)) { "row $row is empty" }
            assertTrue(leading >= 0f)
            assertTrue(trailing <= 11f)
            assertTrue(trailing >= leading)
        }
    }

    @Test
    fun `zero radii give a plain rectangle`() {
        val shape = silhouette(top = 0.dp, flareWidth = 0.dp, flareHeight = 0.dp)

        assertEquals(0f, requireNotNull(shape.leadingAt(22)), 0.01f)
        assertEquals(219f, requireNotNull(shape.trailingAt(22)), 0.51f)
    }
}
