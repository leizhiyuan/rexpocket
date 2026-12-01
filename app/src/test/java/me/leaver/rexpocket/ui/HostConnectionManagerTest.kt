package me.leaver.rexpocket.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.leaver.rexpocket.core.Phase
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.data.SavedHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostConnectionManagerTest {
    private fun host(id: String) = SavedHost(id, id, "127.0.0.1", 7297, true)

    @Test
    fun replacementCannotPublishOldStateAndDoesNotAffectAnotherHost(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        try {
            val manager = HostConnectionManager(scope, scope)
            val a = manager.add(host("a"), emptyList())
            val b = manager.add(host("b"), emptyList())
            manager.publish(a, PocketState(phase = Phase.Live))
            manager.publish(b, PocketState(phase = Phase.Live))
            val release = Job()
            val teardown = checkNotNull(manager.remove(a, release))
            val replacement = manager.add(host("a"), emptyList())
            manager.publish(replacement, PocketState(phase = Phase.Connecting))
            assertFalse(manager.publish(a, PocketState(phase = Phase.Failed)))
            assertEquals(Phase.Connecting, manager.states.value["a"]?.phase)
            assertEquals(Phase.Live, manager.states.value["b"]?.phase)
            assertFalse(teardown.isCompleted)
            release.complete()
            withTimeout(1_000) { assertTrue(manager.awaitPriorTeardown(replacement)) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deletionAndReadditionWaitForTheOldConnection(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        try {
            val manager = HostConnectionManager(scope, scope)
            val first = manager.add(host("a"), emptyList())
            val release = Job()
            manager.remove(first, release)
            val second = manager.add(host("a"), emptyList())
            manager.remove(second, null)
            val third = manager.add(host("a"), emptyList())
            val entered = CompletableDeferred<Boolean>()
            val check = scope.launch { entered.complete(manager.awaitPriorTeardown(third)) }
            yield()
            assertFalse(entered.isCompleted)
            release.complete()
            withTimeout(1_000) { assertTrue(entered.await()); check.join() }
        } finally {
            scope.cancel()
        }
    }
}
