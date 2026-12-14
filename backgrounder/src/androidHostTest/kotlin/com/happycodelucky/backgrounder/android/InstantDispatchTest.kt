package com.happycodelucky.backgrounder.android

import androidx.work.WorkInfo
import com.happycodelucky.backgrounder.PendingInstantCalls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InstantDispatchTest {
    @Test
    fun replacementCannotBeStolenAndCancellationReachesRunningWorker() =
        runTest {
            val slots = PendingInstantCalls()
            val ids = mutableListOf<UUID>()
            val cancelled = mutableListOf<UUID>()
            val runner =
                WorkManagerInstantRunner(slots) {
                    val id = UUID.randomUUID()
                    ids.add(id)
                    InstantSubmission(id, { awaitCancellation() }, { cancelled.add(id) })
                }
            val old = async { runner.run("id") { error("stale") } }
            testScheduler.runCurrent()
            var calls = 0
            val fresh =
                async {
                    runner.run("id") {
                        calls++
                        awaitCancellation()
                    }
                }
            testScheduler.runCurrent()
            assertTrue(old.isCancelled)
            assertTrue(dispatchInstant(slots, "id", ids.first()))
            assertEquals(0, calls)
            val worker = launch { dispatchInstant(slots, "id", ids.last()) }
            testScheduler.runCurrent()
            assertTrue(dispatchInstant(slots, "id", ids.last()))
            assertEquals(1, calls)
            assertTrue(runner.cancelInFlight("id"))
            testScheduler.runCurrent()
            assertTrue(worker.isCancelled && fresh.isCancelled)
            assertEquals(ids, cancelled)
            assertNull(slots.peek("id"))
        }

    @Test
    fun failedEnqueueReleasesSlotAndShutdownCancelsUndeliveredCall() =
        runTest {
            val slots = PendingInstantCalls()
            val runner =
                WorkManagerInstantRunner(slots) { taskId ->
                    InstantSubmission(
                        UUID.randomUUID(),
                        {
                            when (taskId) {
                                "fail" -> error("enqueue")
                                "misconfigured" -> WorkInfo.State.FAILED
                                "cancelled" -> WorkInfo.State.CANCELLED
                                else -> awaitCancellation()
                            }
                        },
                        {},
                    )
                }
            assertFailsWith<IllegalStateException> { runner.run("fail") { 1 } }
            assertNull(slots.peek("fail"))
            val misconfigured = assertFailsWith<IllegalStateException> { runner.run("misconfigured") { 1 } }
            assertTrue(misconfigured.message.orEmpty().contains("androidWorkerFactory"))
            assertNull(slots.peek("misconfigured"))
            assertFailsWith<CancellationException> { runner.run("cancelled") { 1 } }
            assertNull(slots.peek("cancelled"))
            val pending = async { runner.run("wait") { 2 } }
            testScheduler.runCurrent()
            runner.shutdown()
            testScheduler.runCurrent()
            assertTrue(pending.isCancelled)
            assertFailsWith<IllegalStateException> { runner.run("closed") { 3 } }
        }
}
