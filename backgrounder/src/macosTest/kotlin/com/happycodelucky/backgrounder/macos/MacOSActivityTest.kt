package com.happycodelucky.backgrounder.macos

import com.happycodelucky.backgrounder.BackgroundWorker
import com.happycodelucky.backgrounder.BackgrounderEventListener
import com.happycodelucky.backgrounder.ConflictPolicy
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.ReachabilityGate
import com.happycodelucky.backgrounder.WorkRequest
import com.happycodelucky.backgrounder.WorkResult
import com.happycodelucky.backgrounder.WorkerRegistry
import com.happycodelucky.reachable.ReachabilityStatus
import com.happycodelucky.reachable.Transport
import com.happycodelucky.reachable.testing.FakeReachability
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MacOSActivityTest {
    private class FakeActivity : Activity {
        lateinit var deliver: ((Boolean) -> Unit) -> Unit
        val results = mutableListOf<Boolean>()
        override var shouldDefer = false
        var invalid = false

        override fun schedule(handler: ((Boolean) -> Unit) -> Unit) {
            deliver = handler
        }

        override fun invalidate() {
            invalid = true
        }

        fun fire() = deliver { results.add(it) }
    }

    private val activities = mutableListOf<FakeActivity>()
    private val registry = WorkerRegistry()

    private fun TestScope.scheduler() =
        NSBackgroundActivityBackedScheduler(
            registry,
            MonitorEventEmitter(BackgrounderEventListener.Noop),
            ReachabilityGate(FakeReachability(ReachabilityStatus(isReachable = true, transport = Transport.Wifi, isDataMetered = false))),
            { _, _ -> FakeActivity().also(activities::add) },
            backgroundScope,
        )

    @Test
    fun terminalOneShotReleasesIdAndStaleCallbacksCannotStealReplacement() =
        runTest {
            val scheduler = scheduler()
            var calls = 0
            registry.register("sync") {
                BackgroundWorker {
                    calls++
                    WorkResult.Success
                }
            }
            val request = WorkRequest.OneTime("sync", ephemeral = true)
            scheduler.schedule(request, ConflictPolicy.Replace)
            val old = activities.single()
            assertTrue(scheduler.scheduled().single().ephemeral)
            old.shouldDefer = true
            old.fire()
            assertEquals(0, calls)
            old.shouldDefer = false
            old.fire()
            testScheduler.runCurrent()
            assertTrue(old.invalid)
            assertTrue(scheduler.scheduled().isEmpty())
            scheduler.schedule(request.copy(ephemeral = false), ConflictPolicy.Keep)
            old.fire()
            testScheduler.runCurrent()
            assertEquals(1, calls)
            assertFalse(scheduler.scheduled().single().ephemeral)
            assertEquals(listOf(true, false, false), old.results)
            scheduler.shutdown()
        }

    @Test
    fun cancellationAndShutdownCompleteNativeCallbackOnce() =
        runTest {
            val scheduler = scheduler()
            var stopped = false
            registry.register("sync") {
                BackgroundWorker {
                    try {
                        awaitCancellation()
                    } finally {
                        stopped = true
                    }
                }
            }
            scheduler.schedule(WorkRequest.OneTime("sync"), ConflictPolicy.Replace)
            val activity = activities.single()
            activity.fire()
            testScheduler.runCurrent()
            scheduler.cancel("sync")
            testScheduler.runCurrent()
            assertTrue(stopped)
            assertEquals(listOf(false), activity.results)
            scheduler.schedule(WorkRequest.OneTime("sync"), ConflictPolicy.Replace)
            activities.last().fire()
            scheduler.shutdown()
            testScheduler.runCurrent()
            assertEquals(listOf(false), activities.last().results)
        }
}
