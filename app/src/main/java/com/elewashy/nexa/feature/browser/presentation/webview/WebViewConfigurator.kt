package com.elewashy.nexa.feature.browser.presentation.webview

import android.annotation.SuppressLint
import android.os.Build
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView

/** Applies security, performance, and mobile defaults to a newly created [WebView]. */
object WebViewConfigurator {

    // Web browsing requires page scripts; file and content access remain disabled below.
    @SuppressLint("SetJavaScriptEnabled")
    fun configure(webView: WebView, isPrivate: Boolean = false) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true

            cacheMode = if (isPrivate) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false

            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false

            blockNetworkImage = false
            mediaPlaybackRequiresUserGesture = false
            loadsImagesAutomatically = true

            javaScriptCanOpenWindowsAutomatically = false
            safeBrowsingEnabled = true

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
            }
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

            // Remove the "; wv" WebView marker so sites serve standard mobile pages.
            userAgentString = userAgentString
                ?.replace("; wv", "")
                ?.replace(Regex("Version/\\d+\\.\\d+\\s?"), "")

            setNeedInitialFocus(false)
            // Route new windows through onCreateWindow (PopupWindowHandler) so allowed popups open as tabs.
            setSupportMultipleWindows(true)
            setGeolocationEnabled(false)
            textZoom = 100
            minimumFontSize = 8
            minimumLogicalFontSize = 8
        }

        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.isVerticalScrollBarEnabled = true
        webView.isHorizontalScrollBarEnabled = true

        // Keep visible rendering bound to the app while allowing eviction of unattached renderers.
        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true)
    }
}
