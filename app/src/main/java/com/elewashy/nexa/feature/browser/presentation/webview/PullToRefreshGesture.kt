package com.elewashy.nexa.feature.browser.presentation.webview

import android.annotation.SuppressLint
import android.util.Log
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

internal const val BROWSER_REFRESH_TRIGGER_DP = 80f
private const val PULL_TO_REFRESH_BRIDGE_NAME = "__NEXA_PULL_TO_REFRESH__"
private const val PULL_TO_REFRESH_TAG = "PullToRefresh"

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

/**
 * Holds mutable mid-gesture state and latest callbacks across Compose recompositions so
 * reinstalling callbacks never resets an active pull gesture.
 */
internal class PullToRefreshTouchBridge {
    var isRefreshing: () -> Boolean = { false }
    var isInputBlocked: () -> Boolean = { false }
    var swallowGesture = false
    var onPullDistanceChange: (Float) -> Unit = {}
    var onPullRefresh: () -> Unit = {}

    @Volatile
    var nestedTouchOwner = false

    var webViewGestureCancelled = false

    @JavascriptInterface
    fun onTouchStartedInFrame(isNestedFrame: Boolean) {
        if (isNestedFrame) nestedTouchOwner = true
    }
}

// Intercepts only actual pull gestures; returning false delegates clicks/accessibility to WebView.
@SuppressLint("ClickableViewAccessibility")
internal fun WebView.installPullToRefreshTouchBridge(bridge: PullToRefreshTouchBridge) {
    val gesture = PullToRefreshGesture(
        touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        triggerDistance = BROWSER_REFRESH_TRIGGER_DP * resources.displayMetrics.density,
    )

    removeJavascriptInterface(PULL_TO_REFRESH_BRIDGE_NAME)
    addJavascriptInterface(bridge, PULL_TO_REFRESH_BRIDGE_NAME)

    setOnTouchListener { _, event ->
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            bridge.swallowGesture = bridge.isInputBlocked() || bridge.isRefreshing()
            bridge.nestedTouchOwner = false
            gesture.onDown(
                x = event.rawX,
                y = event.rawY,
                topLevelCanScrollUp = canScrollVertically(-1),
                nestedTouchOwner = false,
            )
        }
        if (bridge.swallowGesture) {
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                bridge.swallowGesture = false
            }
            return@setOnTouchListener true
        }
        if (bridge.isRefreshing()) return@setOnTouchListener false

        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (bridge.nestedTouchOwner) gesture.markNestedTouchOwner()
                when (val decision = gesture.onMove(event.rawX, event.rawY)) {
                    is PullToRefreshGesture.Decision.Pull -> {
                        if (!bridge.webViewGestureCancelled) {
                            cancelActiveWebViewGesture(event)
                            bridge.webViewGestureCancelled = true
                        }
                        bridge.onPullDistanceChange(
                            calculatePullToRefreshOffset(
                                adjustedDistancePulled = decision.distance,
                                thresholdPx = BROWSER_REFRESH_TRIGGER_DP * resources.displayMetrics.density,
                            ),
                        )
                        true
                    }
                    PullToRefreshGesture.Decision.CancelPull -> {
                        bridge.webViewGestureCancelled = false
                        bridge.onPullDistanceChange(0f)
                        false
                    }
                    PullToRefreshGesture.Decision.Pass,
                    PullToRefreshGesture.Decision.Refresh -> false
                }
            }

            MotionEvent.ACTION_UP -> when (gesture.onUp()) {
                PullToRefreshGesture.Decision.CancelPull -> {
                    bridge.webViewGestureCancelled = false
                    bridge.onPullDistanceChange(0f)
                    true
                }
                PullToRefreshGesture.Decision.Refresh -> {
                    bridge.webViewGestureCancelled = false
                    bridge.onPullDistanceChange(0f)
                    bridge.onPullRefresh()
                    true
                }
                else -> false
            }

            MotionEvent.ACTION_CANCEL -> {
                val wasPulling = gesture.onCancel()
                bridge.webViewGestureCancelled = false
                if (wasPulling == PullToRefreshGesture.Decision.CancelPull) {
                    bridge.onPullDistanceChange(0f)
                    true
                } else {
                    false
                }
            }

            else -> false
        }
    }
}

internal fun WebView.installPullToRefreshFrameObserver() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    try {
        WebViewCompat.addDocumentStartJavaScript(
            this,
            """
            (function () {
              var bridge = window.__NEXA_PULL_TO_REFRESH__;
              if (!bridge || typeof bridge.onTouchStartedInFrame !== 'function') return;
              var nested = window !== window.top;
              var report = function () {
                try { bridge.onTouchStartedInFrame(nested); } catch (ignored) {}
              };
              window.addEventListener('touchstart', report, true);
              window.addEventListener('pointerdown', report, true);
            })();
            """.trimIndent(),
            setOf("*"),
        )
    } catch (e: RuntimeException) {
        Log.w(PULL_TO_REFRESH_TAG, "Pull-to-refresh frame observer unavailable", e)
    }
}

private fun WebView.cancelActiveWebViewGesture(event: MotionEvent) {
    val cancelEvent = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
    try {
        onTouchEvent(cancelEvent)
    } finally {
        cancelEvent.recycle()
    }
}

private fun calculatePullToRefreshOffset(adjustedDistancePulled: Float, thresholdPx: Float): Float {
    if (adjustedDistancePulled <= thresholdPx) return adjustedDistancePulled

    val progress = adjustedDistancePulled / thresholdPx
    val overshootPercent = progress - 1f
    val linearTension = overshootPercent.coerceIn(0f, 2f)
    val tensionPercent = linearTension - linearTension * linearTension / 4f
    return thresholdPx + thresholdPx * tensionPercent
}
