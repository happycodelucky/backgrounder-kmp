// ExperimentalForeignApi: required for cinterop FFI types
// (NSBackgroundActivityScheduler, NSBackgroundActivityResult). Stable in practice.
@file:OptIn(ExperimentalForeignApi::class)

package com.happycodelucky.backgrounder.macos

import com.happycodelucky.backgrounder.BackoffPolicy
import com.happycodelucky.backgrounder.CancelOutcome
import com.happycodelucky.backgrounder.CancelSource
import com.happycodelucky.backgrounder.CompletionGuard
import com.happycodelucky.backgrounder.ConflictPolicy
import com.happycodelucky.backgrounder.MonitorEvent
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.PlatformCapabilities
import com.happycodelucky.backgrounder.ReachabilityGate
import com.happycodelucky.backgrounder.ScheduleOutcome
import com.happycodelucky.backgrounder.ScheduledTask
import com.happycodelucky.backgrounder.Scheduler
import com.happycodelucky.backgrounder.SchedulerGuarantees
import com.happycodelucky.backgrounder.WorkRequest
import com.happycodelucky.backgrounder.WorkResult
import com.happycodelucky.backgrounder.WorkerAttempt
import com.happycodelucky.backgrounder.WorkerContext
import com.happycodelucky.backgrounder.WorkerRegistry
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import platform.Foundation.NSBackgroundActivityResultDeferred
import platform.Foundation.NSBackgroundActivityResultFinished
import platform.Foundation.NSBackgroundActivityScheduler
import platform.Foundation.NSQualityOfServiceUtility
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** The Foundation boundary is injectable so tests control delivery, completion and invalidation. */
internal interface Activity {
    fun schedule(handler: ((Boolean) -> Unit) -> Unit)

    val shouldDefer: Boolean get() = false

    fun invalidate()
}

private class FoundationActivity(request: WorkRequest, delay: Duration) : Activity {
    private val activity =
        NSBackgroundActivityScheduler(request.taskId).apply {
            qualityOfService = NSQualityOfServiceUtility
            repeats = request is WorkRequest.Periodic
            interval = (delay.inWholeMilliseconds / 1000.0).coerceAtLeast(1.0)
            val flex = (request as? WorkRequest.Periodic)?.flexWindow
            tolerance = (flex?.let { it.inWholeMilliseconds / 1000.0 } ?: interval * 0.1).coerceAtMost(interval)
        }

    override fun schedule(handler: ((Boolean) -> Unit) -> Unit) {
        activity.scheduleWithBlock { completion ->
            handler { deferred ->
                completion?.invoke(if (deferred) NSBackgroundActivityResultDeferred else NSBackgroundActivityResultFinished)
            }
        }
    }

    override val shouldDefer: Boolean get() = activity.shouldDefer

    override fun invalidate() = activity.invalidate()
}

internal class NSBackgroundActivityBackedScheduler(
    registry: WorkerRegistry,
    private val emitter: MonitorEventEmitter,
    gate: ReachabilityGate,
    private val create: (WorkRequest, Duration) -> Activity = ::FoundationActivity,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("Backgrounder.macOS")),
) : Scheduler {
    private class Slot(val request: WorkRequest, val activity: Activity, var attempt: Int = 0) {
        var job: Job? = null

        fun stop() {
            job?.cancel()
            activity.invalidate()
        }
    }

    private val attempts = WorkerAttempt(registry, emitter, gate)

    // MUST NOT call suspend functions inside this block
    private val lock = SynchronizedObject()
    private val slots = mutableMapOf<String, Slot>()
    private var closed = false

    override fun schedule(
        request: WorkRequest,
        policy: ConflictPolicy,
    ): ScheduleOutcome {
        val id = request.taskId
        val delay =
            when (request) {
                is WorkRequest.OneTime -> request.initialDelay
                is WorkRequest.Periodic -> request.interval
            }
        val slot = Slot(request, create(request, delay))
        var old: Slot? = null
        val accepted =
            synchronized(lock) {
                when {
                    closed -> {
                        ScheduleOutcome.Rejected("Scheduler is shut down")
                    }

                    policy == ConflictPolicy.Keep && id in slots -> {
                        ScheduleOutcome.Scheduled
                    }

                    else -> {
                        old = slots.put(id, slot)
                        null
                    }
                }
            }
        if (accepted != null) {
            slot.activity.invalidate()
            return accepted
        }
        old?.stop()
        if (old != null) emitter.emit(MonitorEvent.ScheduleReplaced(id, Clock.System.now(), policy, request))
        emitter.emit(MonitorEvent.Scheduled(id, Clock.System.now(), request))
        arm(slot)
        return ScheduleOutcome.Scheduled
    }

    private fun arm(slot: Slot) {
        val id = slot.request.taskId
        if (synchronized(lock) { slots[id] !== slot }) return
        slot.activity.schedule { completion -> deliver(slot, completion) }
        if (synchronized(lock) { slots[id] !== slot }) slot.activity.invalidate()
    }

    private fun deliver(
        slot: Slot,
        completion: (Boolean) -> Unit,
    ) {
        val request = slot.request
        val id = request.taskId
        if (slot.activity.shouldDefer && synchronized(lock) { slots[id] === slot }) {
            completion(true)
            return
        }
        val guard = CompletionGuard()
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val index = synchronized(lock) { slot.attempt }
                val backoff = (request as? WorkRequest.OneTime)?.backoff ?: BackoffPolicy.exponential()
                val result =
                    attempts.run(
                        WorkerContext(id, index, request.input, PlatformCapabilities(5.minutes, true)),
                        request.constraints.networkRequired,
                        backoff.maxAttempts,
                        null,
                    )
                ensureActive()
                val retry = result == WorkResult.Retry
                val delay = backoff.delayFor(index)
                val next = if (retry && request is WorkRequest.OneTime) Slot(request, create(request, delay), index + 1) else null
                val repeat = request is WorkRequest.Periodic && result != null
                val owned =
                    synchronized(lock) {
                        if (slots[id] !== slot) return@synchronized false
                        when {
                            next != null -> {
                                slots[id] = next
                            }

                            repeat -> {
                                slot.attempt = if (retry) index + 1 else 0
                                slot.job = null
                            }

                            else -> {
                                slots.remove(id)
                            }
                        }
                        true
                    }
                guard.runOnce { completion(owned && repeat && retry) }
                if (!owned) {
                    next?.activity?.invalidate()
                    return@launch
                }
                if (!repeat) slot.activity.invalidate()
                if (next != null) {
                    val now = Clock.System.now()
                    emitter.emit(MonitorEvent.RetryScheduled(id, now, next.attempt, delay, now + delay))
                    arm(next)
                }
            }
        val acquired =
            synchronized(lock) {
                if (slots[id] !== slot || slot.job != null) return@synchronized false
                slot.job = job
                true
            }
        job.invokeOnCompletion {
            guard.runOnce {
                val remove =
                    synchronized(lock) {
                        if (slots[id] === slot && slot.job === job) slots.remove(id) != null else false
                    }
                completion(false)
                if (remove) slot.activity.invalidate()
            }
        }
        if (acquired) job.start() else job.cancel()
    }

    override fun cancel(taskId: String): CancelOutcome = remove(taskId, CancelSource.User)

    override fun cancelAll(): CancelOutcome = remove(null, CancelSource.User)

    private fun remove(
        id: String?,
        source: CancelSource,
    ): CancelOutcome {
        val removed =
            synchronized(lock) {
                if (source == CancelSource.Shutdown) closed = true
                if (id == null) slots.values.toList().also { slots.clear() } else listOfNotNull(slots.remove(id))
            }
        removed.forEach {
            it.stop()
            emitter.emit(MonitorEvent.Cancelled(it.request.taskId, Clock.System.now(), source))
        }
        return if (removed.isEmpty()) CancelOutcome.NoSuchTask else CancelOutcome.Cancelled(removed.size)
    }

    override suspend fun scheduled(): List<ScheduledTask> =
        synchronized(lock) {
            slots.map { (id, slot) ->
                val kind = if (slot.request is WorkRequest.OneTime) ScheduledTask.Kind.OneTime else ScheduledTask.Kind.Periodic
                val state =
                    when {
                        slot.job != null -> ScheduledTask.State.Running
                        slot.attempt > 0 -> ScheduledTask.State.Backoff
                        else -> ScheduledTask.State.Pending
                    }
                ScheduledTask(id, kind, state, null, slot.attempt, slot.request.ephemeral)
            }
        }

    override fun guarantees(): SchedulerGuarantees =
        SchedulerGuarantees(
            survivesProcessDeath = false,
            survivesReboot = false,
            survivesForceQuit = false,
            honoursWallClock = true,
            supportsRetryBackoff = true,
            cancelsInFlight = true,
            minimumPeriodicInterval = WorkRequest.MIN_RECOMMENDED_INTERVAL,
            maxConcurrentTasks = null,
        )

    fun shutdown() {
        remove(null, CancelSource.Shutdown)
        scope.cancel()
    }
}
