package com.happycodelucky.backgrounder

import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration

class ManagerLifecycleTest {
    private fun manager(
        start: () -> Unit = {},
        stop: () -> Unit = {},
    ): BackgroundTaskManager =
        BackgroundTaskManager(
            BackgrounderEngine(
                WorkerRegistry(),
                FakeScheduler(EphemeralRegistry(MapSettings())),
                FakeInstantRunner(),
                MonitorEventEmitter(BackgrounderEventListener.Noop),
                start,
                stop,
            ),
        )

    @Test
    fun shutdownDuringSetupWaitsForSetupAndRunsOnce() =
        runTest {
            var stops = 0
            lateinit var instance: BackgroundTaskManager
            instance =
                manager(
                    start = {
                        instance.shutdown()
                        assertEquals(0, stops)
                    },
                    stop = { stops++ },
                )
            instance.start()
            instance.start()
            instance.shutdown()
            assertEquals(1, stops)
            assertIs<ScheduleOutcome.Rejected>(instance.schedule(WorkRequest.OneTime("test")))
            assertFailsWith<IllegalStateException> { instance.runNow("test") { Unit } }
        }

    @Test
    fun failedSetupDoesNotPublishReadiness() =
        runTest {
            val instance = manager(start = { error("setup") })
            assertFailsWith<IllegalStateException> { instance.start() }
            var called = false
            assertFailsWith<IllegalStateException> { instance.runNow("test") { called = true } }
            assertFalse(called)
            instance.shutdown()
        }

    @Test
    fun cancelledScopeResolvesWaiterWithoutEnteringBody() =
        runTest {
            val pending = PendingInstantCalls()
            val runner = LibraryScopeInstantRunner(pending, "test")
            runner.shutdown()
            assertFailsWith<CancellationException> { runner.run("test") { error("unexpected invocation") } }
            assertNull(pending.peek("test"))
        }

    @Test
    fun registrationSnapshotsMutableIds() {
        val ids = mutableSetOf("first")
        val registry = WorkerRegistry()
        registry.register(
            object : BackgroundWorkerFactory {
                override val taskIds = ids

                override fun create(taskId: String): BackgroundWorker? = null
            },
        )
        ids.add("another")
        assertEquals(setOf("first"), registry.registeredIds())
        assertEquals(setOf("first"), registry.factoryDescriptors().single().taskIds)
        assertFailsWith<WorkerRegistry.NoFactoryRegisteredException> { registry.create("another") }
    }

    @Test
    fun structuralFailureDoesNotInvokeWorkerAndExhaustionIsTerminal() =
        runTest {
            val registry = WorkerRegistry()
            val context = WorkerContext("task", 0, WorkInput.empty(), PlatformCapabilities(Duration.INFINITE, true))
            val attempt = WorkerAttempt(registry, MonitorEventEmitter(BackgrounderEventListener.Noop))
            assertNull(attempt.run(context, NetworkRequirement.None, 1, null))
            registry.register("task") {
                object : BackgroundWorker {
                    override suspend fun execute(context: WorkerContext): WorkResult = WorkResult.Retry
                }
            }
            assertIs<WorkResult.Failure>(attempt.run(context, NetworkRequirement.None, 1, null))
            assertEquals(WorkResult.Retry, attempt.run(context, NetworkRequirement.None, 2, null))
        }
}
