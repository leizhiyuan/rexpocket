package me.leaver.rexpocket.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * Owns the one interactive terminal. Calls are confined to the UI dispatcher.
 * Stream disposal, navigation and foreground changes all use the same retirement barrier.
 * Stop the stream AND its actions before releasing claims. An exceptional retirement blocks
 * subsequent interaction rather than allowing a new terminal to bypass the failed cleanup.
 */
internal class TerminalCoordinator(
    private val scope: CoroutineScope,
    private val cleanupScope: CoroutineScope = scope,
) {
    private data class Stream(val job: Deferred<Unit>, val release: (suspend () -> Unit)?)
    private var stream: Stream? = null
    private var actions: Job? = null
    private var retirement: Deferred<Unit>? = null

    fun retire(opening: Job? = null, release: suspend () -> Unit): Deferred<Unit> =
        retireInternal(opening, release)

    private fun retireInternal(opening: Job?, fallback: (suspend () -> Unit)?): Deferred<Unit> {
        val old = stream
        val oldActions = actions
        val previous = retirement
        stream = null
        actions = null
        opening?.cancel()
        old?.job?.cancel()
        oldActions?.cancel()
        // Use a separate scope in the Activity: onCleared cancels viewModelScope before
        // its cleanup hook runs. Retirement still has to join cancelled jobs.
        val barrier = cleanupScope.async(start = CoroutineStart.LAZY) {
            previous?.join()
            opening?.join()
            old?.job?.join()
            oldActions?.join()
            (old?.release ?: fallback)?.invoke()
            previous?.await()
            Unit
        }
        retirement = barrier
        barrier.start()
        return barrier
    }

    fun startStream(release: (suspend () -> Unit)? = null, collect: suspend () -> Unit): Deferred<Unit> {
        val barrier = if (stream != null) retireInternal(null, null) else retirement
        val job = scope.async(start = CoroutineStart.LAZY) {
            barrier?.await()
            collect()
        }
        stream = Stream(job, release)
        job.start()
        return job
    }

    /** A disposed collector must never retire its replacement. */
    fun finishStream(job: Job): Deferred<Unit>? =
        if (stream?.job === job) retireInternal(null, null) else null

    fun launchAction(action: suspend () -> Unit): Job {
        val parent = actions?.takeIf { it.isActive }
            ?: SupervisorJob(scope.coroutineContext[Job]).also { actions = it }
        val cleanup = retirement
        return scope.async(parent) {
            cleanup?.await()
            action()
        }
    }
}
