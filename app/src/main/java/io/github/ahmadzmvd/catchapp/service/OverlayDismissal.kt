package io.github.ahmadzmvd.catchapp.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Both Back actions run on the service scope, including requests made by the worker thread. */
internal class OverlayDismissal(
    private val scope: CoroutineScope,
    private val currentSessionId: () -> Long,
    private val ownsForeground: () -> Boolean,
    private val pressBack: () -> Boolean
) {
    private var generation = 0L
    private var pendingBackDismissJob: Job? = null

    @Synchronized
    fun cancel() {
        generation++
        pendingBackDismissJob?.cancel()
        pendingBackDismissJob = null
    }

    @Synchronized
    fun observeWindowChange() {
        if (pendingBackDismissJob?.isActive == true && !ownsForeground()) cancel()
    }

    @Synchronized
    fun dismiss(sessionId: Long) {
        if (sessionId != currentSessionId()) return
        cancel()
        val token = generation
        pendingBackDismissJob = scope.launch {
            if (!tryBack(sessionId, token)) return@launch
            delay(180L)
            tryBack(sessionId, token)
        }
    }

    @Synchronized
    private fun tryBack(sessionId: Long, token: Long): Boolean =
        token == generation && ownsForeground() && sessionId == currentSessionId() && pressBack()
}
