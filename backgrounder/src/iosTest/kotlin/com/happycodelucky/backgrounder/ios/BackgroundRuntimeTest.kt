package com.happycodelucky.backgrounder.ios

import com.happycodelucky.backgrounder.LibraryScopeInstantRunner
import com.happycodelucky.backgrounder.PendingInstantCalls
import com.happycodelucky.backgrounder.ScheduledTask
import com.happycodelucky.backgrounder.WorkConstraints
import com.happycodelucky.backgrounder.WorkInput
import com.happycodelucky.backgrounder.inspectIdentifiers
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BackgroundRuntimeTest {
    @Test
    fun grantEndsOnceForExpirationBeforeAndAfterPublication() {
        for (early in listOf(true, false)) {
            var expire: (() -> Unit)? = null
            var ended = 0
            val job = Job()
            val grant =
                BackgroundGrant({ _, callback ->
                    expire = callback
                    if (early) callback()
                    42uL
                }, { ended++ })
            grant.protect("test", job)
            expire?.invoke()
            assertTrue(job.isCancelled)
            assertEquals(1, ended)
        }
    }

    @Test
    fun grantExpirationCancelsDeferredEvenWhenTaskIgnoresJobCancellation() =
        runTest {
            var expire: (() -> Unit)? = null
            var ended = 0
            val started = CompletableDeferred<Unit>()
            val unblock = CompletableDeferred<Unit>()
            val grant =
                BackgroundGrant({ _, callback ->
                    expire = callback
                    99uL
                }, { ended++ })
            val runner = LibraryScopeInstantRunner(PendingInstantCalls(), "iOS", grant::protect)
            try {
                val call =
                    async {
                        runner.run("sync") {
                            started.complete(Unit)
                            withContext(NonCancellable) { unblock.await() }
                        }
                    }
                started.await()
                expire?.invoke()
                assertFailsWith<CancellationException> { call.await() }
                assertEquals(1, ended)
            } finally {
                unblock.complete(Unit)
                runner.shutdown()
            }
        }

    @Test
    fun tickFailureAndExpirationEachRearmAndFailOnce() =
        runTest {
            val owner = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                for (early in listOf(true, false)) {
                    val results = mutableListOf<Boolean>()
                    var rearmed = 0
                    runTick(owner, { if (early) it() }, { results.add(it) }, { rearmed++ }) { error("dispatch") }
                    testScheduler.runCurrent()
                    assertEquals(listOf(false), results)
                    assertEquals(1, rearmed)
                }
            } finally {
                owner.cancel()
            }
        }

    @Test
    fun periodicNeedsOnlyTheTick() {
        val store = IOSStateStore(MapSettings())
        store.save("sync", IOSStateStore.Record(IOSStateStore.Kind.Periodic, WorkInput.empty(), false, 900000L, 10L, WorkConstraints()))
        assertEquals(ScheduledTask.State.Pending, IOSScheduledTaskQuery(store).snapshot(emptySet()).single().state)
        assertTrue(inspectIdentifiers(true, listOf("tick"), setOf("tick")).isHealthy)
        assertEquals(1, inspectIdentifiers(true, listOf("tick"), emptySet()).diagnostics.size)
    }
}
