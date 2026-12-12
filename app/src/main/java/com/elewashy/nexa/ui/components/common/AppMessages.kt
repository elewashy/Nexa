package com.elewashy.nexa.ui.components.common

import androidx.compose.material3.SnackbarDuration
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Process-local bridge for transient messages emitted outside Compose UI boundaries.
 * Prefer a screen-owned [androidx.compose.material3.SnackbarHostState] when one is available.
 */
object AppMessages {
    internal data class Message(
        val message: String,
        val actionLabel: String? = null,
        val duration: SnackbarDuration = SnackbarDuration.Long,
    )

    private val channel = Channel<Message>(
        capacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val hostLock = Any()
    private val activeHosts = ArrayDeque<Any>()
    private val _activeHost = MutableStateFlow<Any?>(null)

    internal val activeHost: StateFlow<Any?> = _activeHost.asStateFlow()
    internal val messages = channel.receiveAsFlow()

    internal fun registerHost(token: Any) {
        synchronized(hostLock) {
            activeHosts.remove(token)
            activeHosts.addLast(token)
            _activeHost.value = activeHosts.lastOrNull()
        }
    }

    internal fun unregisterHost(token: Any) {
        synchronized(hostLock) {
            activeHosts.remove(token)
            _activeHost.value = activeHosts.lastOrNull()
        }
    }

    fun show(
        message: String,
        actionLabel: String? = null,
        duration: SnackbarDuration = SnackbarDuration.Long,
    ) {
        if (message.isNotBlank()) channel.trySend(Message(message, actionLabel, duration))
    }
}
