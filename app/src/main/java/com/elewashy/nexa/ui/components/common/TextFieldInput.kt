package com.elewashy.nexa.ui.components.common

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow

/** Keep the accepted prefix when a paste exceeds the field's character limit. */
internal fun truncateInput(limit: (String) -> String) = InputTransformation {
    val accepted = limit(asCharSequence().toString())
    if (accepted.length < length) replace(accepted.length, length, "")
}

@Composable
internal fun rememberSearchQueryState(query: String, onQueryChange: (String) -> Unit): TextFieldState {
    val state = rememberTextFieldState(query)
    val currentQuery by rememberUpdatedState(query)
    val reportChange by rememberUpdatedState(onQueryChange)
    LaunchedEffect(query) {
        if (query != state.text.toString()) state.setTextAndPlaceCursorAtEnd(query)
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.collect { if (it != currentQuery) reportChange(it) }
    }
    return state
}
