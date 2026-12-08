package com.elewashy.nexa.feature.browser.presentation.contextmenu

import androidx.annotation.StringRes
import com.elewashy.nexa.R
import com.elewashy.nexa.core.util.UrlDisplay

/**
 * The element a WebView long-press hit, with everything the hit test can tell us about it.
 *
 * WebView reports a hit's anchor `href` and image `src` through two different sources
 * ([android.webkit.WebView.HitTestResult] immediately, `requestFocusNodeHref` on a later
 * message), so both may be missing here: a null [link] or [image] simply means the menu has no
 * action for that element. Nothing in this type infers a value it was not given.
 */
sealed interface BrowserContextMenuTarget {

    /** The link under the finger, or null when the hit is not inside an anchor. */
    val link: LinkInfo?

    /** The image under the finger, or null when the hit is not an image. */
    val image: ImageInfo?

    /** Header label describing the hit. */
    @get:StringRes
    val titleRes: Int

    /** Header detail: the link text, the image description, or the address. */
    val detail: String?
        get() = link?.text ?: image?.description ?: displayAddress

    /** The hit's address, ready to show. */
    val displayAddress: String?
        get() = link?.displayUrl ?: image?.displayUrl?.takeIf { it.isNotBlank() }

    /** A link, and the image it wraps when the hit landed on a linked image. */
    data class Link(
        override val link: LinkInfo,
        override val image: ImageInfo? = null,
    ) : BrowserContextMenuTarget {
        override val titleRes: Int
            get() = if (image != null) {
                R.string.context_menu_linked_image_title
            } else {
                R.string.context_menu_link_title
            }
    }

    /** A plain image that is not inside a link. */
    data class Image(
        override val image: ImageInfo,
    ) : BrowserContextMenuTarget {
        override val link: LinkInfo? get() = null
        override val titleRes: Int = R.string.context_menu_image_title
    }
}

/** A link hit: its [url], its visible [text], and the image it wraps, if any. */
data class LinkInfo(
    val url: String,
    val text: String? = null,
    val image: ImageInfo? = null,
) {
    /** Host shown in the header, falling back to the raw URL for non-web schemes. */
    val displayUrl: String get() = UrlDisplay.hostOrUrl(url)
}

/** An image hit: its [url], plus the description (`alt`, then `title`) WebView reports. */
data class ImageInfo(
    val url: String,
    val description: String? = null,
) {
    /** Inline `data:` images have no address worth showing or copying. */
    val isInline: Boolean get() = url.startsWith("data:")

    /** Host shown in the header; empty for inline images. */
    val displayUrl: String get() = if (isInline) "" else UrlDisplay.hostOrUrl(url)
}
