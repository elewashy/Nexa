package com.elewashy.nexa.feature.browser.presentation.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PullToRefreshGestureTest {
    private val gesture = PullToRefreshGesture(touchSlop = 10f, triggerDistance = 40f)

    @Test
    fun iframeTouchNeverBecomesPullToRefresh() {
        gesture.onDown(x = 20f, y = 100f, topLevelCanScrollUp = false, nestedTouchOwner = true)

        assertEquals(PullToRefreshGesture.Decision.Pass, gesture.onMove(20f, 180f))
        assertEquals(PullToRefreshGesture.Decision.Pass, gesture.onUp())
    }

    @Test
    fun reachingTopDuringAnExistingScrollDoesNotStartRefresh() {
        gesture.onDown(x = 20f, y = 100f, topLevelCanScrollUp = true, nestedTouchOwner = false)

        gesture.onMove(20f, 140f)
        assertEquals(PullToRefreshGesture.Decision.Pass, gesture.onMove(20f, 190f))
        assertEquals(PullToRefreshGesture.Decision.Pass, gesture.onUp())
    }

    @Test
    fun horizontalDragRemainsOwnedByWebView() {
        gesture.onDown(x = 20f, y = 100f, topLevelCanScrollUp = false, nestedTouchOwner = false)

        assertEquals(PullToRefreshGesture.Decision.Pass, gesture.onMove(80f, 115f))
        assertEquals(PullToRefreshGesture.Decision.Pass, gesture.onUp())
    }

    @Test
    fun downwardTopLevelDragRefreshesAfterThreshold() {
        gesture.onDown(x = 20f, y = 100f, topLevelCanScrollUp = false, nestedTouchOwner = false)

        gesture.onMove(20f, 120f)
        val pull = gesture.onMove(20f, 210f)

        assertTrue(pull is PullToRefreshGesture.Decision.Pull)
        assertEquals(PullToRefreshGesture.Decision.Refresh, gesture.onUp())
    }

    @Test
    fun cancellationResetsTheNextGesture() {
        gesture.onDown(x = 20f, y = 100f, topLevelCanScrollUp = false, nestedTouchOwner = false)
        gesture.onMove(20f, 120f)
        gesture.onMove(20f, 150f)
        assertEquals(PullToRefreshGesture.Decision.CancelPull, gesture.onCancel())

        gesture.onDown(x = 20f, y = 100f, topLevelCanScrollUp = false, nestedTouchOwner = false)
        assertEquals(PullToRefreshGesture.Decision.Pass, gesture.onMove(20f, 105f))
    }
}
