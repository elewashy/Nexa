package com.elewashy.nexa.feature.browser.presentation.contextmenu

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.elewashy.nexa.feature.tabs.domain.model.BrowsingMode

/**
 * What the browser's long-press menu is showing, if anything.
 *
 * One holder spans the whole long-press: it opens with the target the synchronous hit test
 * resolved, folds in the node data the WebView delivers a moment later, and keeps the settled
 * result so a tapped action never queries the WebView again.
 *
 * Mutated on the UI thread only, like the rest of the browser chrome state.
 */
class BrowserContextMenuState {

    /** The element the menu acts on, or null while no menu is open. */
    var target by mutableStateOf<BrowserContextMenuTarget?>(null)
        private set

    /** The actions to render, derived from [target] by [BrowserContextMenuActions]. */
    var sections by mutableStateOf<List<ContextMenuSection>>(emptyList())
        private set

    /** The browsing mode of the long-pressed tab; opening a tab keeps this mode. */
    var mode by mutableStateOf(BrowsingMode.Normal)
        private set

    /**
     * The node-data probe of the open menu, as numbered by [ContextMenuHandler]. The handler owns
     * the numbering, so a menu and its probe can never disagree about which delivery is theirs.
     */
    private var probeId = NO_PROBE

    /** Whether an incognito entry is offered; fixed when the menu opens. */
    private var privateBrowsingAvailable = false

    val isVisible: Boolean get() = target != null

    /** Opens the menu on [target] for a tab in [mode], identified by [probeId]. */
    fun show(
        probeId: Int,
        target: BrowserContextMenuTarget,
        mode: BrowsingMode,
        privateBrowsingAvailable: Boolean,
    ) {
        this.probeId = probeId
        this.target = target
        this.mode = mode
        this.privateBrowsingAvailable = privateBrowsingAvailable
        publish()
    }

    /**
     * Folds the node data WebView delivered for [id] into the open menu. It supplies the href of a
     * linked image, which the hit test reports as an image only. Ignored when the menu has moved
     * on since that probe started, so a late delivery can never retarget a newer menu.
     */
    fun settleProbe(id: Int, link: LinkInfo?) {
        if (id != probeId) return
        val current = target ?: return
        // The hit test already named this anchor, so the menu has nothing left to learn from it.
        if (link == null || link.url == current.link?.url) return
        target = current.withLink(link)
        publish()
    }

    /** Closes the menu. A probe still in flight for it is dropped by the id check above. */
    fun dismiss() {
        target = null
        sections = emptyList()
        probeId = NO_PROBE
    }

    private fun publish() {
        val current = target ?: return
        sections = BrowserContextMenuActions.sections(
            target = current,
            mode = mode,
            privateBrowsingAvailable = privateBrowsingAvailable,
        )
    }

    private companion object {
        /** No probe belongs to the open menu. */
        const val NO_PROBE = -1
    }
}

/** Attaches a probed [link] to the target, keeping the image the hit already reported. */
internal fun BrowserContextMenuTarget.withLink(link: LinkInfo): BrowserContextMenuTarget {
    val image = image ?: link.image
    return when (this) {
        is BrowserContextMenuTarget.Link -> BrowserContextMenuTarget.Link(
            link = link.copy(image = image),
            image = image,
        )
        is BrowserContextMenuTarget.Image -> BrowserContextMenuTarget.Link(
            link = link.copy(image = image),
            image = image,
        )
    }
}
