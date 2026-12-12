package com.elewashy.nexa.feature.browser.presentation.contextmenu

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.core.app.ShareCompat
import com.elewashy.nexa.R
import com.elewashy.nexa.feature.browser.data.image.DataUrlImage
import com.elewashy.nexa.feature.browser.presentation.webview.DownloadHandler
import com.elewashy.nexa.feature.browser.presentation.webview.StartedDownload
import com.elewashy.nexa.feature.browser.domain.tabs.model.BrowsingMode

/** What the host must do after an action is picked. */
sealed interface ContextMenuCommand {
    data object None : ContextMenuCommand

    /** Opens [url] in a new tab of [mode]; see `BrowserViewModel.openLinkInNewTab`. */
    data class OpenTab(val url: String, val mode: BrowsingMode) : ContextMenuCommand

    /** Puts [text] on the clipboard, then confirms it with [confirmationRes]. */
    data class CopyText(val text: String, val confirmationRes: Int) : ContextMenuCommand

    /** Shows an inline image the page carries as a `data:` URL. */
    data class ShowInlineImage(val dataUrl: String) : ContextMenuCommand

    /** Saves an inline image to the gallery. */
    data class SaveInlineImage(val dataUrl: String) : ContextMenuCommand

    /** Saves an inline image, then offers the saved file through the system share sheet. */
    data class ShareInlineImage(val dataUrl: String) : ContextMenuCommand
}

/** What a long-press resolved to. */
sealed interface LongPressHandling {
    /** The hit has no menu of ours (an editable field, empty space); the WebView keeps it. */
    data object NotHandled : LongPressHandling

    /**
     * A hit this menu owns.
     *
     * @param target what the hit test resolved synchronously
     * @param probeId this press's node-data probe; the menu and its probe share one identity
     */
    class Handled(
        val target: BrowserContextMenuTarget,
        val probeId: Int,
    ) : LongPressHandling
}

/**
 * Resolves a WebView long-press into a [BrowserContextMenuTarget], and runs the action picked from
 * that menu.
 *
 * A long-press produces its data in two steps: [WebView.HitTestResult] answers synchronously,
 * and `requestFocusNodeHref` delivers the rest of the hit's node data on a later message. [begin]
 * therefore resolves the target and opens the menu straight away, handing back a probe id; the
 * delivered bundle comes back through `onNodeData` on the UI thread and the caller folds it in
 * with [BrowserContextMenuState.settleProbe]. Nothing here blocks, and every action works from the
 * values already resolved — an action whose value is missing is never offered.
 *
 * All methods except the node-data delivery run on the UI thread.
 */
class ContextMenuHandler {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var nodeDataThread: HandlerThread? = null

    // Off-UI looper keeps requestFocusNodeHref delivery off the UI thread queue; created lazily.
    private val nodeDataHandler by lazy {
        val thread = HandlerThread("ContextMenuNodeData").apply { start() }
        nodeDataThread = thread
        Handler(thread.looper) { message ->
            val probeId = message.arg1
            val link = message.data.toProbedLink()
            mainHandler.post { pending.remove(probeId)?.invoke(link) }
            true
        }
    }

    fun dispose() {
        pending.clear()
        nodeDataThread?.quitSafely()
        nodeDataThread = null
    }

    /** Node-data callbacks waiting for their delivery, keyed by probe id. UI thread only. */
    private val pending = HashMap<Int, (LinkInfo?) -> Unit>()

    private var nextProbeId = 0

    /**
     * Reads the hit test and starts the node-data probe for it.
     *
     * @param onNodeData invoked once, on the UI thread, with this probe's id and the hit's link
     *   (null when the WebView delivered nothing usable). A caller folds it in through
     *   [BrowserContextMenuState.settleProbe], which drops a delivery for a closed menu.
     */
    fun begin(
        webView: WebView,
        onNodeData: (probeId: Int, link: LinkInfo?) -> Unit,
    ): LongPressHandling {
        val hit = webView.hitTestResult
        val target = targetFor(hit.type, hit.extra) ?: return LongPressHandling.NotHandled
        nextProbeId += 1
        val probeId = nextProbeId
        pending[probeId] = { link -> onNodeData(probeId, link) }
        webView.requestFocusNodeHref(nodeDataHandler.obtainMessage().apply { arg1 = probeId })
        return LongPressHandling.Handled(target = target, probeId = probeId)
    }

    /**
     * Runs [action] for [target] and returns what the host still has to do.
     *
     * @param mode the long-pressed tab's browsing mode: a tab opened for a private page stays
     *   private unless the user explicitly asks otherwise
     * @param launchDownload runs [download] once the app's download permission gate allows it
     */
    fun startAction(
        context: Context,
        action: ContextMenuAction,
        target: BrowserContextMenuTarget,
        mode: BrowsingMode,
        webView: WebView,
        cookieManager: CookieManager? = null,
        onDownloadStarted: ((StartedDownload) -> Unit)? = null,
        launchDownload: (download: () -> Unit) -> Unit = { it() },
    ): ContextMenuCommand {
        val link = target.link
        val image = target.image
        fun download(url: String?, mimeType: String?): ContextMenuCommand {
            url ?: return ContextMenuCommand.None
            launchDownload {
                DownloadHandler.startDownload(
                    context = context,
                    url = url,
                    mimeType = mimeType,
                    userAgent = webView.settings.userAgentString,
                    cookieManager = cookieManager ?: CookieManager.getInstance(),
                    onDownloadStarted = onDownloadStarted,
                )
            }
            return ContextMenuCommand.None
        }

        return when (action) {
            ContextMenuAction.OPEN_IN_NEW_TAB -> openTab(link?.url, mode)
            ContextMenuAction.OPEN_IN_INCOGNITO_TAB -> openTab(link?.url, BrowsingMode.Private)
            // A private page's image opens private too: the page's mode travels with the click.
            ContextMenuAction.OPEN_IMAGE_IN_NEW_TAB -> openTab(image?.url, mode)

            ContextMenuAction.COPY_LINK_ADDRESS -> copy(link?.url)
            ContextMenuAction.COPY_IMAGE_ADDRESS -> copy(image?.url)
            ContextMenuAction.DOWNLOAD_LINK -> download(link?.url, mimeType = null)

            ContextMenuAction.VIEW_IMAGE -> {
                val url = image?.url
                if (url != null && DataUrlImage.isBase64Image(url)) {
                    ContextMenuCommand.ShowInlineImage(url)
                } else {
                    ContextMenuCommand.None
                }
            }

            ContextMenuAction.SAVE_IMAGE -> {
                val url = image?.url
                if (url != null && DataUrlImage.isBase64Image(url)) {
                    ContextMenuCommand.SaveInlineImage(url)
                } else {
                    download(url, mimeType = null)
                }
            }

            ContextMenuAction.SHARE -> share(link = link, image = image, context = context)
        }
    }

    // ── Hit-test resolution ──────────────────────────────────────────────

    /**
     * The target a hit resolves to. `extra` is the anchor href for link hits and the image src
     * for image hits.
     *
     * IMAGE and SRC_IMAGE_ANCHOR both start as image menus: for a linked image the href arrives
     * with the node data, and the menu grows its link section when it does.
     */
    internal fun targetFor(type: Int, extra: String?): BrowserContextMenuTarget? {
        val address = extra?.takeIf { it.isNotBlank() }
        return when (type) {
            // Editable fields keep WebView's own text menu; blank space has nothing to act on.
            WebView.HitTestResult.EDIT_TEXT_TYPE,
            WebView.HitTestResult.UNKNOWN_TYPE,
            -> null

            WebView.HitTestResult.IMAGE_TYPE,
            WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE,
            -> address?.let { BrowserContextMenuTarget.Image(ImageInfo(it)) }

            // SRC_ANCHOR_TYPE, and the PHONE, EMAIL, GEO and MAP address types: the hit names an
            // address, so the menu offers what can be done with that address itself.
            else -> address?.let { BrowserContextMenuTarget.Link(LinkInfo(it)) }
        }
    }

    private fun Bundle?.toProbedLink(): LinkInfo? {
        val url = this?.getString(NODE_URL)?.takeIf { it.isNotBlank() } ?: return null
        val src = getString(NODE_SRC)?.takeIf { it.startsWith("data:") || it.startsWith("http") }
        return LinkInfo(url = url, image = src?.let(::ImageInfo))
    }

    private fun openTab(url: String?, mode: BrowsingMode): ContextMenuCommand {
        url ?: return ContextMenuCommand.None
        return ContextMenuCommand.OpenTab(url, mode)
    }

    private fun copy(text: String?): ContextMenuCommand {
        text ?: return ContextMenuCommand.None
        return ContextMenuCommand.CopyText(text, R.string.url_copied)
    }

    private fun share(link: LinkInfo?, image: ImageInfo?, context: Context): ContextMenuCommand {
        val text = link?.url ?: image?.url ?: return ContextMenuCommand.None
        if (DataUrlImage.isBase64Image(text)) return ContextMenuCommand.ShareInlineImage(text)
        ShareCompat.IntentBuilder(context)
            .setChooserTitle(context.getString(R.string.sharing_url))
            .setType("text/plain")
            .setText(text)
            .startChooser()
        return ContextMenuCommand.None
    }

    private companion object {
        const val NODE_URL = "url"
        const val NODE_SRC = "src"
    }
}
