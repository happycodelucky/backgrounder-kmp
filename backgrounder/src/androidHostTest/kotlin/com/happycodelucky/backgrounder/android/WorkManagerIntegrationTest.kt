package com.happycodelucky.backgrounder.android

import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.happycodelucky.backgrounder.BackgrounderEventListener
import com.happycodelucky.backgrounder.ConflictPolicy
import com.happycodelucky.backgrounder.EphemeralRegistry
import com.happycodelucky.backgrounder.ExecutionHint
import com.happycodelucky.backgrounder.MonitorEvent
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.PendingInstantCalls
import com.happycodelucky.backgrounder.QuotaPolicy
import com.happycodelucky.backgrounder.ScheduleOutcome
import com.happycodelucky.backgrounder.WorkConstraints
import com.happycodelucky.backgrounder.WorkInput
import com.happycodelucky.backgrounder.WorkRequest
import com.happycodelucky.backgrounder.WorkerRegistry
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
class WorkManagerIntegrationTest {
    @Test
    fun idleKeepReplacementAndRejectedExpeditedWork() {
        val app = RuntimeEnvironment.getApplication()
        val config = Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, config)
        val manager = WorkManager.getInstance(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val emitter = MonitorEventEmitter(BackgrounderEventListener.Noop)
            val events = mutableListOf<MonitorEvent>()
            val collector = scope.launch(start = CoroutineStart.UNDISPATCHED) { emitter.events.collect(events::add) }
            val query = AndroidScheduledTaskQuery({ manager }, EphemeralRegistry(MapSettings()))
            val scheduler = WorkManagerScheduler({ manager }, emitter, query, scope)
            val idle = WorkRequest.OneTime("sync", WorkConstraints(requiresDeviceIdle = true), ephemeral = true)
            val expedited = ExecutionHint.Expedited(QuotaPolicy.Drop)
            for (bad in listOf(
                idle,
                WorkRequest.OneTime("sync", WorkConstraints(requiresCharging = true)),
                WorkRequest.OneTime("sync", initialDelay = 1.minutes),
            )) {
                assertIs<ScheduleOutcome.Rejected>(scheduler.schedule(bad.copy(executionHint = expedited), ConflictPolicy.Replace))
            }

            fun current() = manager.getWorkInfosForUniqueWork("sync").get().filterNot { it.state.isFinished }
            assertTrue(current().isEmpty())
            assertEquals(ScheduleOutcome.Scheduled, scheduler.schedule(idle, ConflictPolicy.Replace))
            val original = current().single()
            assertTrue(original.constraints.requiresDeviceIdle())
            val durable = idle.copy(ephemeral = false)
            scheduler.schedule(durable, ConflictPolicy.Keep)
            assertEquals(original.id, current().single().id)
            assertTrue(runBlocking { query.snapshot().single().ephemeral })
            events.clear()
            scheduler.schedule(durable, ConflictPolicy.Replace)
            assertFalse(runBlocking { query.snapshot().single().ephemeral })
            assertEquals(1, events.count { it is MonitorEvent.ScheduleReplaced && it.taskId == "sync" })
            assertEquals(1, events.count { it is MonitorEvent.Scheduled && it.taskId == "sync" })
            scheduler.cancel("sync")
            assertTrue(current().isEmpty())
            assertTrue(runBlocking { query.snapshot().isEmpty() })
            collector.cancel()
        } finally {
            scope.cancel()
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test
    fun periodicCancelledOnlyWhenSealedAndUnregistered() =
        runBlocking {
            val app = RuntimeEnvironment.getApplication()
            val config = Configuration.Builder().setExecutor(SynchronousExecutor()).build()
            WorkManagerTestInitHelper.initializeTestWorkManager(app, config)
            val manager = WorkManager.getInstance(app)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val emitter = MonitorEventEmitter(BackgrounderEventListener.Noop)
                val query = AndroidScheduledTaskQuery({ manager }, EphemeralRegistry(MapSettings()))
                val scheduler = WorkManagerScheduler({ manager }, emitter, query, scope)
                val periodic = WorkRequest.Periodic("sync", interval = 15.minutes)
                assertEquals(ScheduleOutcome.Scheduled, scheduler.schedule(periodic, ConflictPolicy.Replace))
                val enqueued = manager.getWorkInfosForUniqueWork("sync").get().single()

                fun runWorker(registry: WorkerRegistry): ListenableWorker.Result {
                    val worker =
                        TestListenableWorkerBuilder<RegistryDispatchWorker>(app)
                            .setId(enqueued.id)
                            .setInputData(AndroidWorkInputMapper.toData("sync", WorkInput.empty(), false, 3))
                            .setTags(
                                listOf(
                                    AndroidScheduledTaskMapper.BACKGROUNDER_TAG,
                                    "${AndroidScheduledTaskMapper.TASK_ID_TAG_PREFIX}sync",
                                    AndroidScheduledTaskMapper.DURABLE_TAG,
                                    AndroidScheduledTaskMapper.KIND_PERIODIC_TAG,
                                ),
                            ).setWorkerFactory(BackgrounderWorkerFactory(registry, emitter, { manager }, PendingInstantCalls()))
                            .build()
                    return runBlocking { worker.doWork() }
                }

                // Unsealed registry (early WorkManager dispatch before start()): retry, do not cancel.
                val unsealed = WorkerRegistry()
                assertEquals(ListenableWorker.Result.retry(), runWorker(unsealed))
                assertEquals(WorkInfo.State.ENQUEUED, manager.getWorkInfoById(enqueued.id).get()?.state)

                // Transient factory exception: retry, do not cancel.
                val throwing = WorkerRegistry()
                throwing.register("sync") { error("DI not ready") }
                throwing.seal()
                assertEquals(ListenableWorker.Result.retry(), runWorker(throwing))
                assertEquals(WorkInfo.State.ENQUEUED, manager.getWorkInfoById(enqueued.id).get()?.state)

                // Sealed registry without registration: cancel retired periodic.
                unsealed.seal()
                assertEquals(ListenableWorker.Result.failure(), runWorker(unsealed))
                assertEquals(WorkInfo.State.CANCELLED, manager.getWorkInfoById(enqueued.id).get()?.state)
            } finally {
                scope.cancel()
                WorkManagerTestInitHelper.closeWorkDatabase()
            }
        }
}
