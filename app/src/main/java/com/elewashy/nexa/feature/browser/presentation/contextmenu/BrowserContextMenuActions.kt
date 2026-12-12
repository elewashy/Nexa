package com.elewashy.nexa.feature.browser.presentation.contextmenu

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import com.elewashy.nexa.R
import com.elewashy.nexa.core.util.SafeUrls
import com.elewashy.nexa.feature.browser.data.image.DataUrlImage
import com.elewashy.nexa.feature.browser.domain.tabs.model.BrowsingMode
import com.elewashy.nexa.ui.icons.Add
import com.elewashy.nexa.ui.icons.Download
import com.elewashy.nexa.ui.icons.Incognito
import com.elewashy.nexa.ui.icons.Image as ImageIcon
import com.elewashy.nexa.ui.icons.Link
import com.elewashy.nexa.ui.icons.Save
import com.elewashy.nexa.ui.icons.Share

/** Every action the browser's long-press menu can offer. */
enum class ContextMenuAction(
    @param:StringRes val labelRes: Int,
    val icon: ImageVector,
) {
    OPEN_IN_NEW_TAB(R.string.context_menu_open_in_new_tab, Add),
    OPEN_IN_INCOGNITO_TAB(R.string.context_menu_open_in_incognito_tab, Incognito),
    COPY_LINK_ADDRESS(R.string.context_menu_copy_link_address, Link),
    DOWNLOAD_LINK(R.string.context_menu_download_link, Download),
    VIEW_IMAGE(R.string.view_image, ImageIcon),
    OPEN_IMAGE_IN_NEW_TAB(R.string.context_menu_open_image_in_new_tab, ImageIcon),
    SAVE_IMAGE(R.string.save_image, Save),
    COPY_IMAGE_ADDRESS(R.string.context_menu_copy_image_address, Link),
    SHARE(R.string.share, Share),
}

/**
 * A group of menu actions. [titleRes] labels the group, and is rendered only when the menu holds
 * more than one group (a linked image), so a single-purpose menu stays a plain list.
 */
data class ContextMenuSection(
    val actions: List<ContextMenuAction>,
    @param:StringRes val titleRes: Int? = null,
)

/**
 * Decides which actions the long-press menu offers for a hit.
 *
 * Pure and WebView-free, so the policy is unit-testable and the UI only renders what it returns.
 * An action appears only when the data it needs is known, which is what keeps the menu honest
 * while the asynchronous `href`/`src` probe is still in flight: the remaining actions join as soon
 * as the value arrives.
 */
object BrowserContextMenuActions {

    /**
     * @param target what the long-press hit
     * @param mode the long-pressed tab's browsing mode; a new tab keeps that mode, and a private
     *   tab offers no incognito entry because it is already private
     * @param privateBrowsingAvailable whether this WebView can isolate an incognito tab
     */
    fun sections(
        target: BrowserContextMenuTarget,
        mode: BrowsingMode,
        privateBrowsingAvailable: Boolean,
    ): List<ContextMenuSection> {
        // A hit that resolved to no address (an empty anchor, a broken image) has nothing to act on.
        val sections = buildList {
            linkSection(target.link.usable(), mode, privateBrowsingAvailable)?.let(::add)
            imageSection(target.image.usable())?.let(::add)
        }
        // A lone group needs no header: its title repeats what the menu header already says.
        return if (sections.size > 1) sections else sections.map { it.copy(titleRes = null) }
    }

    private fun linkSection(
        link: LinkInfo?,
        mode: BrowsingMode,
        privateBrowsingAvailable: Boolean,
    ): ContextMenuSection? {
        link ?: return null
        val isWebUrl = SafeUrls.isSafeLoadableUrl(link.url)
        val actions = buildList {
            if (isWebUrl) {
                add(ContextMenuAction.OPEN_IN_NEW_TAB)
                val incognitoAllowed = mode != BrowsingMode.Private && privateBrowsingAvailable
                if (incognitoAllowed) add(ContextMenuAction.OPEN_IN_INCOGNITO_TAB)
            }
            add(ContextMenuAction.COPY_LINK_ADDRESS)
            if (isWebUrl) {
                add(ContextMenuAction.DOWNLOAD_LINK)
                // Sharing a non-web scheme would hand another app a `javascript:` payload.
                add(ContextMenuAction.SHARE)
            }
        }
        return ContextMenuSection(actions, R.string.context_menu_section_link)
    }

    private fun imageSection(image: ImageInfo?): ContextMenuSection? {
        image ?: return null
        val isWebUrl = SafeUrls.isSafeLoadableUrl(image.url)
        val actions = buildList {
            if (image.isInline) {
                // Inline images exist only inside this page: act on the bytes, never on an address.
                // Only a base64 payload can be decoded for display.
                if (DataUrlImage.isBase64Image(image.url)) add(ContextMenuAction.VIEW_IMAGE)
                add(ContextMenuAction.SAVE_IMAGE)
                add(ContextMenuAction.SHARE)
            } else {
                // An address only means something outside this page when it is a page address.
                if (isWebUrl) add(ContextMenuAction.OPEN_IMAGE_IN_NEW_TAB)
                add(ContextMenuAction.SAVE_IMAGE)
                if (isWebUrl) {
                    add(ContextMenuAction.COPY_IMAGE_ADDRESS)
                    add(ContextMenuAction.SHARE)
                }
            }
        }
        return ContextMenuSection(actions, R.string.context_menu_section_image)
    }

    private fun LinkInfo?.usable(): LinkInfo? = this?.takeIf { it.url.isNotBlank() }

    private fun ImageInfo?.usable(): ImageInfo? = this?.takeIf { it.url.isNotBlank() }
}
