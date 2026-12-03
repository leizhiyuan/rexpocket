package me.leaver.rexpocket.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalCoordinatorTest {
    @Test
    fun retirementDoesNotDependOnTheUiCollectorBeingDisposed(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        try {
            val coordinator = TerminalCoordinator(scope)
            val entered = CompletableDeferred<Unit>()
            val order = mutableListOf<String>()
            val first = coordinator.startStream {
                try {
                    entered.complete(Unit)
                    awaitCancellation()
                } finally {
                    order += "stream stopped"
                }
            }
            withTimeout(1_000) { entered.await() }
            val retired = coordinator.retire { order += "released" }
            val second = coordinator.startStream { order += "new stream" }
            withTimeout(1_000) { retired.join(); second.join() }
            assertFalse(first.isActive)
            assertEquals(listOf("stream stopped", "released", "new stream"), order)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun rapidReplacementCannotSkipAnEarlierNonCancellableRelease(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        val allowRelease = CompletableDeferred<Unit>()
        try {
            val coordinator = TerminalCoordinator(scope)
            val entered = CompletableDeferred<Unit>()
            val releasing = CompletableDeferred<Unit>()
            val newest = CompletableDeferred<Unit>()
            coordinator.startStream {
                try {
                    entered.complete(Unit)
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        releasing.complete(Unit)
                        allowRelease.await()
                    }
                }
            }
            withTimeout(1_000) { entered.await() }
            val middle = coordinator.startStream { error("superseded stream must not open") }
            withTimeout(1_000) { releasing.await() }
            val last = coordinator.startStream { newest.complete(Unit) }
            yield()
            assertFalse(newest.isCompleted)
            allowRelease.complete(Unit)
            withTimeout(1_000) { middle.join(); last.join() }
            assertEquals(Unit, newest.await())
        } finally {
            // A failed assertion must not strand the deliberately non-cancellable release.
            allowRelease.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun aLateCollectorCannotForgetItsReplacement(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        try {
            val coordinator = TerminalCoordinator(scope)
            val started = CompletableDeferred<Unit>()
            val replacementStarted = CompletableDeferred<Unit>()
            val first = coordinator.startStream { started.complete(Unit); awaitCancellation() }
            withTimeout(1_000) { started.await() }
            val second = coordinator.startStream { replacementStarted.complete(Unit); awaitCancellation() }
            withTimeout(1_000) { replacementStarted.await() }
            assertEquals(null, coordinator.finishStream(first))
            withTimeout(1_000) { coordinator.retire { }.join() }
            assertFalse(second.isActive)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun collectorDisposalWaitsForActionsBeforeReleasingClaims(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        val allowAction = CompletableDeferred<Unit>()
        try {
            val coordinator = TerminalCoordinator(scope)
            val entered = CompletableDeferred<Unit>()
            val actionStarted = CompletableDeferred<Unit>()
            val actionCancelling = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            val stream = coordinator.startStream(release = { released.complete(Unit) }) {
                entered.complete(Unit)
                awaitCancellation()
            }
            withTimeout(1_000) { entered.await() }
            coordinator.launchAction {
                try {
                    actionStarted.complete(Unit)
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        actionCancelling.complete(Unit)
                        allowAction.await()
                    }
                }
            }
            withTimeout(1_000) { actionStarted.await() }
            val retirement = checkNotNull(coordinator.finishStream(stream))
            withTimeout(1_000) { actionCancelling.await() }
            assertFalse(released.isCompleted)
            allowAction.complete(Unit)
            withTimeout(1_000) { retirement.await() }
            assertTrue(released.isCompleted)
        } finally {
            allowAction.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun retirementCancelsAnOpeningAndAnActionBeforeRelease(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        try {
            val coordinator = TerminalCoordinator(scope)
            val actionStarted = CompletableDeferred<Unit>()
            val order = mutableListOf<String>()
            coordinator.launchAction {
                try {
                    actionStarted.complete(Unit)
                    awaitCancellation()
                } finally {
                    order += "action stopped"
                }
            }
            withTimeout(1_000) { actionStarted.await() }
            val opening = Job()
            withTimeout(1_000) {
                coordinator.retire(opening) {
                    assertFalse(opening.isActive)
                    order += "released"
                }.join()
            }
            assertEquals(listOf("action stopped", "released"), order)
        } finally {
            scope.cancel()
        }
    }
}
