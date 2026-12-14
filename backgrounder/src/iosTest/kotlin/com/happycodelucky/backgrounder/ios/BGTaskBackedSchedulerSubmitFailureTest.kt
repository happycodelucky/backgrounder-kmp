// ExperimentalForeignApi: the injected submit seam's signature references the
// cinterop type `BGTaskRequest`. Stable in practice (see BGSubmitResult.kt).
@file:OptIn(ExperimentalForeignApi::class)

package com.happycodelucky.backgrounder.ios

import com.happycodelucky.backgrounder.BackgroundWorker
import com.happycodelucky.backgrounder.BackgrounderEventListener
import com.happycodelucky.backgrounder.BackoffPolicy
import com.happycodelucky.backgrounder.ConflictPolicy
import com.happycodelucky.backgrounder.EphemeralRegistry
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.PlatformCapabilities
import com.happycodelucky.backgrounder.ReachabilityGate
import com.happycodelucky.backgrounder.ScheduleOutcome
import com.happycodelucky.backgrounder.WorkConstraints
import com.happycodelucky.backgrounder.WorkRequest
import com.happycodelucky.backgrounder.WorkResult
import com.happycodelucky.backgrounder.WorkerRegistry
import com.happycodelucky.reachable.ReachabilityStatus
import com.happycodelucky.reachable.Transport
import com.happycodelucky.reachable.testing.FakeReachability
import com.russhwolf.settings.MapSettings
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import platform.BackgroundTasks.BGProcessingTaskRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A failed `BGTaskScheduler.submit` must roll back *both*
 * halves of the speculative schedule — the [IOSStateStore] record AND the
 * [EphemeralRegistry] entry. Before the fix, the failure branch cleared state
 * but left the ephemeral marker, so `scheduled()` / `diagnostics()` reported a
 * ghost task until the next cold-launch sweep.
 *
 * Uses the injected `submitRequest` seam — the real submit needs a live app
 * host, which unit tests don't have (see BGSubmitResult.kt).
 */
class BGTaskBackedSchedulerSubmitFailureTest {
    private val taskId = "com.happycodelucky.backgrounder.test.submitfail"

    private class NoopListener : BackgrounderEventListener {
        override fun onScheduled(
            taskId: String,
            request: WorkRequest,
        ) = Unit

        override fun onStarted(
            taskId: String,
            attempt: Int,
        ) = Unit

        override fun onCompleted(
            taskId: String,
            attempt: Int,
            result: WorkResult,
        ) = Unit

        override fun onCancelled(taskId: String) = Unit
    }

    private class Rig(
        val scheduler: BGTaskBackedScheduler,
        val ephemeral: EphemeralRegistry,
        val store: IOSStateStore,
        val bridge: (CoroutineScope) -> IOSCoroutineBridge,
        val registry: WorkerRegistry,
        val cancelled: MutableList<String>,
    )

    private fun newRig(submit: (platform.BackgroundTasks.BGTaskRequest) -> BGSubmitResult): Rig {
        val store = IOSStateStore(MapSettings())
        val mutexes = IOSTaskMutexes()
        val ephemeral = EphemeralRegistry(MapSettings())
        val registry = WorkerRegistry()
        val emitter = MonitorEventEmitter(NoopListener())
        val gate =
            ReachabilityGate(
                FakeReachability(
                    ReachabilityStatus(isReachable = true, transport = Transport.Wifi, isDataMetered = false),
                ),
            )
        val dispatcher =
            IOSPeriodicDispatcher(
                state = store,
                mutexes = mutexes,
                registry = registry,
                ephemeral = ephemeral,
                emitter = emitter,
                gate = gate,
                clock = { 1_767_225_600_000L },
            )
        val cancelled = mutableListOf<String>()
        val scheduler =
            BGTaskBackedScheduler(
                state = store,
                ephemeral = ephemeral,
                emitter = emitter,
                backgroundFeed = IOSBackgroundFeed("com.happycodelucky.backgrounder.test.tick", dispatcher),
                foregroundFeed = IOSForegroundFeed(dispatcher),
                submitRequest = submit,
                cancelRequest = { cancelled.add(it) },
            )
        return Rig(scheduler, ephemeral, store, { scope ->
            IOSCoroutineBridge(registry, store, mutexes, emitter, gate, scheduler::finishOneShot, scope)
        }, registry, cancelled)
    }

    @Test
    fun submitFailureRollsBackEphemeralEntryAndState() {
        val rig = newRig { BGSubmitResult.Failure("simulated: not permitted") }

        val outcome =
            rig.scheduler.schedule(
                WorkRequest.OneTime(taskId = taskId, ephemeral = true),
                ConflictPolicy.Replace,
            )

        assertIs<ScheduleOutcome.Rejected>(outcome)
        assertTrue(
            rig.ephemeral.snapshot().isEmpty(),
            "failed submit must not leave a ghost ephemeral entry",
        )
        assertFalse(rig.store.readActive(taskId), "failed submit must clear the active state record")
    }

    @Test
    fun submitSuccessKeepsEphemeralEntryAndState() {
        val rig = newRig { BGSubmitResult.Success }

        val outcome =
            rig.scheduler.schedule(
                WorkRequest.OneTime(taskId = taskId, ephemeral = true),
                ConflictPolicy.Replace,
            )

        assertIs<ScheduleOutcome.Scheduled>(outcome)
        assertTrue(taskId in rig.ephemeral.snapshot(), "successful submit keeps the ephemeral entry")
        assertTrue(rig.store.readActive(taskId), "successful submit keeps the active state record")
    }

    @Test
    fun bridgeCompletesWithoutExpirationAndPreservesRetryPolicy() =
        runTest {
            val requests = mutableListOf<BGProcessingTaskRequest>()
            val rig =
                newRig {
                    requests.add(it as BGProcessingTaskRequest)
                    BGSubmitResult.Success
                }
            val bridge = rig.bridge(this)
            val completions = mutableListOf<Boolean>()
            rig.registry.register(taskId) { BackgroundWorker { WorkResult.Retry } }
            val request =
                WorkRequest.OneTime(
                    taskId,
                    constraints = WorkConstraints(requiresCharging = true),
                    backoff = BackoffPolicy.linear(60.seconds, maxAttempts = 2),
                )
            rig.scheduler.schedule(request, ConflictPolicy.Replace)
            repeat(2) {
                var expire: (() -> Unit)? = null
                bridge.dispatch(taskId, PlatformCapabilities(5.minutes, false), { expire = it }, { ok -> completions.add(ok) })
                testScheduler.runCurrent()
                assertEquals(it + 1, completions.size)
                expire?.invoke()
            }
            assertEquals(listOf(true, false), completions)
            assertEquals(2, requests.size)
            assertTrue(requests.last().requiresExternalPower)
            assertFalse(rig.store.readActive(taskId))
        }

    @Test
    fun expirationBeforeEntryAndLateCompletionCannotClearReplacement() =
        runTest {
            val rig = newRig { BGSubmitResult.Success }
            val request = WorkRequest.OneTime(taskId)
            rig.scheduler.schedule(request, ConflictPolicy.Replace)
            val complete = mutableListOf<Boolean>()
            rig.bridge(this).dispatch(taskId, PlatformCapabilities(5.minutes, false), { expire ->
                rig.scheduler.schedule(request, ConflictPolicy.Replace)
                expire()
                expire()
            }, { complete.add(it) })
            testScheduler.runCurrent()
            assertEquals(listOf(false), complete)
            assertTrue(rig.store.readActive(taskId))
        }

    @Test
    fun rejectedReplacementRetainsPriorRequestAndOnlyOwnedIdsAreCancelled() {
        var reject = false
        val rig = newRig { if (reject) BGSubmitResult.Failure("full") else BGSubmitResult.Success }
        rig.scheduler.cancelAll()
        assertTrue(rig.cancelled.isEmpty())
        val request = WorkRequest.OneTime(taskId, ephemeral = true)
        rig.scheduler.schedule(request, ConflictPolicy.Replace)
        val old = rig.store.read(taskId)
        reject = true
        assertIs<ScheduleOutcome.Rejected>(rig.scheduler.schedule(request.copy(ephemeral = false), ConflictPolicy.Replace))
        assertEquals(old, rig.store.read(taskId))
        assertTrue(taskId in rig.ephemeral.snapshot())
        rig.scheduler.cancelAll()
        assertEquals(listOf(taskId), rig.cancelled)
    }

    @Test
    fun successAndFailureCompleteOnceEvenWithLateExpiration() =
        runTest {
            for (result in listOf(WorkResult.Success, WorkResult.Failure("terminal"))) {
                val rig = newRig { BGSubmitResult.Success }
                rig.registry.register(taskId) { BackgroundWorker { result } }
                rig.scheduler.schedule(WorkRequest.OneTime(taskId), ConflictPolicy.Replace)
                val completions = mutableListOf<Boolean>()
                var expire: (() -> Unit)? = null
                rig.bridge(this).dispatch(taskId, PlatformCapabilities(5.minutes, false), { expire = it }, { completions.add(it) })
                testScheduler.runCurrent()
                assertEquals(listOf(result == WorkResult.Success), completions)
                expire?.invoke()
                assertEquals(1, completions.size)
                assertFalse(rig.store.readActive(taskId))
            }
        }

    @Test
    fun retrySubmissionFailureRetiresOnlyTheFailedGeneration() =
        runTest {
            var submissions = 0
            val rig = newRig { if (++submissions == 1) BGSubmitResult.Success else BGSubmitResult.Failure("full") }
            rig.registry.register(taskId) { BackgroundWorker { WorkResult.Retry } }
            rig.scheduler.schedule(WorkRequest.OneTime(taskId, ephemeral = true), ConflictPolicy.Replace)
            val results = mutableListOf<Boolean>()
            rig.bridge(this).dispatch(taskId, PlatformCapabilities(5.minutes, false), {}, { results.add(it) })
            testScheduler.runCurrent()
            assertEquals(listOf(false), results)
            assertFalse(rig.store.readActive(taskId))
            assertTrue(rig.ephemeral.snapshot().isEmpty())
        }
}
