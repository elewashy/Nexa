package com.elewashy.nexa.feature.bookmarks.domain.model

import com.elewashy.nexa.core.text.limitCodePoints

/** User-editable bookmark and folder title limit, measured in Unicode code points. */
const val MAX_BOOKMARK_TITLE_CODE_POINTS = 100

fun String.limitBookmarkTitle(): String = limitCodePoints(MAX_BOOKMARK_TITLE_CODE_POINTS)
