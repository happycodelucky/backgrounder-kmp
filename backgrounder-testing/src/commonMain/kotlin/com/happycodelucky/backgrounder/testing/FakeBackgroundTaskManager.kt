package com.happycodelucky.backgrounder.testing

import com.happycodelucky.backgrounder.BackgroundTaskManager
import com.happycodelucky.backgrounder.CancelOutcome
import com.happycodelucky.backgrounder.ConflictPolicy
import com.happycodelucky.backgrounder.PlatformCapabilities
import com.happycodelucky.backgrounder.ScheduleOutcome
import com.happycodelucky.backgrounder.ScheduledTask
import com.happycodelucky.backgrounder.Scheduler
import com.happycodelucky.backgrounder.SchedulerGuarantees
import com.happycodelucky.backgrounder.WorkInput
import com.happycodelucky.backgrounder.WorkRequest
import com.happycodelucky.backgrounder.WorkerContext
import com.happycodelucky.backgrounder.isolated
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Duration.Companion.minutes

/** A recorder for scheduling tests. It never submits OS work or runs scheduled workers. */
public class FakeBackgroundTaskManager : AutoCloseable {
    private val recorder = Recorder()

    /** Inject this isolated instance into the code under test. Register workers and start it before calling runNow. */
    public val manager: BackgroundTaskManager = BackgroundTaskManager.isolated(recorder)

    /** A detached snapshot of the latest pending request per task id, in insertion order. */
    public val requests: List<WorkRequest> get() = recorder.snapshot()

    /** Cancel instant jobs and clear recorded requests. */
    public override fun close() {
        manager.shutdown()
        recorder.cancelAll()
    }
}

/** Run [block] with an isolated recorder, closing the manager even when an assertion fails. */
public suspend fun <T> withFakeBackgroundTaskManager(block: suspend (FakeBackgroundTaskManager) -> T): T =
    FakeBackgroundTaskManager().use { block(it) }

/** Build a worker context without a platform scheduler. */
public fun testWorkerContext(
    taskId: String,
    attempt: Int = 0,
    input: WorkInput = WorkInput.empty(),
    capabilities: PlatformCapabilities = PlatformCapabilities(10.minutes, true),
): WorkerContext = WorkerContext(taskId, attempt, input, capabilities)

private class Recorder : Scheduler {
    // MUST NOT call suspend functions inside this block
    private val lock = SynchronizedObject()
    private val pending = linkedMapOf<String, WorkRequest>()

    fun snapshot(): List<WorkRequest> = synchronized(lock) { pending.values.toList() }

    override fun schedule(
        request: WorkRequest,
        policy: ConflictPolicy,
    ): ScheduleOutcome =
        synchronized(lock) {
            if (policy == ConflictPolicy.Replace || request.taskId !in pending) pending[request.taskId] = request
            ScheduleOutcome.Scheduled
        }

    override fun cancel(taskId: String): CancelOutcome =
        synchronized(lock) {
            if (pending.remove(taskId) == null) CancelOutcome.NoSuchTask else CancelOutcome.Cancelled(1)
        }

    override fun cancelAll(): CancelOutcome =
        synchronized(lock) {
            val count = pending.size
            pending.clear()
            if (count == 0) CancelOutcome.NoSuchTask else CancelOutcome.Cancelled(count)
        }

    override suspend fun scheduled(): List<ScheduledTask> =
        snapshot().map {
            val kind = if (it is WorkRequest.OneTime) ScheduledTask.Kind.OneTime else ScheduledTask.Kind.Periodic
            ScheduledTask(it.taskId, kind, ScheduledTask.State.Pending, null, 0, it.ephemeral)
        }

    override fun guarantees(): SchedulerGuarantees =
        SchedulerGuarantees(
            survivesProcessDeath = false,
            survivesReboot = false,
            survivesForceQuit = false,
            honoursWallClock = false,
            supportsRetryBackoff = false,
            cancelsInFlight = false,
            minimumPeriodicInterval = WorkRequest.MIN_RECOMMENDED_INTERVAL,
            maxConcurrentTasks = null,
        )
}
