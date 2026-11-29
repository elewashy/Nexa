package com.elewashy.nexa.feature.browser.presentation.webview

/**
 * Decides whether a WebView touch stream belongs to browser pull-to-refresh.
 *
 * The decision is made from the state at ACTION_DOWN. A gesture that starts in
 * a scrolling child, starts away from the top-level document, or becomes
 * horizontal remains owned by the WebView for its entire lifetime.
 */
internal class PullToRefreshGesture(
    private val touchSlop: Float,
    private val triggerDistance: Float,
) {
    private var startY = 0f
    private var startX = 0f
    private var topLevelWasAtTop = false
    private var nestedTouchOwner = false
    private var pulling = false
    private var adjustedDistance = 0f
    private var moveCount = 0
    private var blocked = false

    fun onDown(x: Float, y: Float, topLevelCanScrollUp: Boolean, nestedTouchOwner: Boolean) {
        startX = x
        startY = y
        topLevelWasAtTop = !topLevelCanScrollUp
        this.nestedTouchOwner = nestedTouchOwner
        pulling = false
        adjustedDistance = 0f
        moveCount = 0
        blocked = false
    }

    fun markNestedTouchOwner() {
        nestedTouchOwner = true
        pulling = false
        adjustedDistance = 0f
        blocked = true
    }

    fun onMove(x: Float, y: Float): Decision {
        moveCount++
        if (pulling) {
            val distance = y - startY
            if (distance <= 0f || kotlin.math.abs(x - startX) > distance) {
                pulling = false
                adjustedDistance = 0f
                blocked = true
                return Decision.CancelPull
            }
            adjustedDistance = (distance - touchSlop).coerceAtLeast(0f) * PULL_RESISTANCE
            return Decision.Pull(adjustedDistance)
        }

        val distanceY = y - startY
        val distanceX = kotlin.math.abs(x - startX)
        if (
            moveCount < MIN_MOVES_BEFORE_CLAIM ||
            !topLevelWasAtTop ||
            nestedTouchOwner ||
            blocked ||
            distanceY <= touchSlop
        ) {
            if (distanceX > touchSlop && distanceX > distanceY) blocked = true
            return Decision.Pass
        }

        pulling = true
        adjustedDistance = (distanceY - touchSlop).coerceAtLeast(0f) * PULL_RESISTANCE
        return Decision.Pull(adjustedDistance)
    }

    fun onUp(): Decision {
        val result = if (pulling && adjustedDistance > triggerDistance) {
            Decision.Refresh
        } else if (pulling) {
            Decision.CancelPull
        } else {
            Decision.Pass
        }
        reset()
        return result
    }

    fun onCancel(): Decision {
        val result = if (pulling) Decision.CancelPull else Decision.Pass
        reset()
        return result
    }

    private fun reset() {
        pulling = false
        adjustedDistance = 0f
        moveCount = 0
        blocked = false
    }

    sealed interface Decision {
        data object Pass : Decision
        data object CancelPull : Decision
        data object Refresh : Decision
        data class Pull(val distance: Float) : Decision
    }

    private companion object {
        const val PULL_RESISTANCE = 0.5f
        const val MIN_MOVES_BEFORE_CLAIM = 2
    }
}
