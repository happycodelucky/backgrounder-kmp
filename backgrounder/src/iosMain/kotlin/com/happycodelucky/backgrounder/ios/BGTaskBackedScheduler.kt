// ExperimentalForeignApi: required for cinterop FFI types (NSDate, BGTask, etc.).
// The cinterop surface has been stable across multiple Kotlin releases.
@file:OptIn(ExperimentalForeignApi::class)

package com.happycodelucky.backgrounder.ios

import co.touchlab.kermit.Logger
import com.happycodelucky.backgrounder.CancelOutcome
import com.happycodelucky.backgrounder.CancelSource
import com.happycodelucky.backgrounder.ConflictPolicy
import com.happycodelucky.backgrounder.EphemeralRegistry
import com.happycodelucky.backgrounder.ExecutionHint
import com.happycodelucky.backgrounder.MonitorEvent
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.ScheduleOutcome
import com.happycodelucky.backgrounder.ScheduledTask
import com.happycodelucky.backgrounder.Scheduler
import com.happycodelucky.backgrounder.SchedulerGuarantees
import com.happycodelucky.backgrounder.WorkRequest
import com.happycodelucky.backgrounder.WorkResult
import kotlinx.cinterop.ExperimentalForeignApi
import platform.BackgroundTasks.BGAppRefreshTaskRequest
import platform.BackgroundTasks.BGProcessingTaskRequest
import platform.BackgroundTasks.BGTask
import platform.BackgroundTasks.BGTaskRequest
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.NSDate
import platform.Foundation.dateWithTimeIntervalSinceNow
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * iOS [Scheduler] backed by `BGTaskScheduler`.
 *
 * Periodic semantics are library-emulated — see plan §"iOS implementation"
 * step 2 (state machine). Retry/backoff is also emulated via [IOSStateStore]
 * and [IOSBackoffEmulation].
 */
internal class BGTaskBackedScheduler(
    private val state: IOSStateStore,
    private val cancelRequest: (String) -> Unit = { BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(it) },
    private val ephemeral: EphemeralRegistry,
    private val emitter: MonitorEventEmitter,
    // Step 6 cut-over: Periodics no longer have per-task id BGTaskRequests.
    // Instead, scheduling a Periodic writes to state and signals both feeds:
    //  - backgroundFeed.submitNextTick() so iOS's tick request gets refreshed
    //    if this Periodic is now the soonest upcoming nextRunEpochMs;
    //  - foregroundFeed.kick() so the in-process loop re-evaluates its delay.
    // OneShot scheduling is unchanged — still per-task id BGTaskRequests.
    private val backgroundFeed: IOSBackgroundFeed,
    private val foregroundFeed: IOSForegroundFeed,
    // Injectable so tests can simulate BGTaskScheduler.submit failures —
    // the real scheduler needs a live app host. Production uses the default.
    private val submitRequest: (BGTaskRequest) -> BGSubmitResult = ::submitBGTaskRequest,
    // Injectable so tests can drive virtual time. All schedule
    // and retry timestamp math goes through this; production reads wall-clock.
    // Event `at` timestamps and the NSDate FFI conversion stay wall-clock.
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : Scheduler {
    private val log = Logger.withTag("Backgrounder/iOS/Scheduler")

    /** The bridge already owns the execution mutex. Only serialize the short state transition here. */
    fun finishOneShot(
        id: String,
        record: IOSStateStore.Record,
        result: WorkResult?,
    ): Boolean {
        var event: MonitorEvent? = null
        val success =
            state.transaction {
                if (state.read(id) != record) return@transaction false
                if (result == WorkResult.Retry) {
                    val delay = record.backoff.delayFor(record.attempt)
                    val due = IOSBackoffEmulation.epochMillisAt(delay, clock())
                    val next = record.copy(attempt = record.attempt + 1, nextRunEpochMs = due)
                    val failure = submit(id, next)
                    if (failure == null) {
                        state.save(id, next)
                        event = MonitorEvent.RetryScheduled(id, Clock.System.now(), next.attempt, delay, Instant.fromEpochMilliseconds(due))
                        return@transaction true
                    }
                    event = MonitorEvent.LibraryError(id, Clock.System.now(), failure, null)
                }
                state.clear(id)
                ephemeral.remove(id)
                result == WorkResult.Success
            }
        event?.let(emitter::emit)
        return success
    }

    override fun schedule(
        request: WorkRequest,
        policy: ConflictPolicy,
    ): ScheduleOutcome {
        val id = request.taskId
        if (id == backgroundFeed.tickIdentifier) return ScheduleOutcome.Rejected("Reserved tick identifier")
        var replaced = false
        var refresh = false
        var accepted = false
        val failure =
            state.transaction {
                val old = state.read(id)
                replaced = old?.active == true
                if (replaced && policy == ConflictPolicy.Keep) return@transaction null
                val record =
                    when (request) {
                        is WorkRequest.OneTime -> {
                            IOSStateStore.Record(
                                IOSStateStore.Kind.OneShot,
                                request.input,
                                request.ephemeral,
                                null,
                                IOSBackoffEmulation.epochMillisAt(request.initialDelay, clock()),
                                request.constraints,
                                request.backoff,
                                request.executionHint,
                            )
                        }

                        is WorkRequest.Periodic -> {
                            IOSStateStore.Record(
                                IOSStateStore.Kind.Periodic,
                                request.input,
                                request.ephemeral,
                                request.interval.inWholeMilliseconds,
                                IOSBackoffEmulation.epochMillisAt(request.interval, clock()),
                                request.constraints,
                            )
                        }
                    }
                if (record.kind == IOSStateStore.Kind.OneShot) {
                    submit(id, record)?.let { return@transaction it }
                } else if (old?.kind == IOSStateStore.Kind.OneShot) {
                    cancelRequest(id)
                }
                state.save(id, record)
                if (request.ephemeral) ephemeral.add(id) else ephemeral.remove(id)
                refresh = old?.kind == IOSStateStore.Kind.Periodic || request is WorkRequest.Periodic
                accepted = true
                null
            }
        if (failure != null) {
            emitter.emit(MonitorEvent.LibraryError(id, Clock.System.now(), failure, null))
            return ScheduleOutcome.Rejected(failure)
        }
        if (refresh) refreshFeeds()
        if (accepted) {
            if (replaced) emitter.emit(MonitorEvent.ScheduleReplaced(id, Clock.System.now(), policy, request))
            emitter.emit(MonitorEvent.Scheduled(id, Clock.System.now(), request))
        }
        return ScheduleOutcome.Scheduled
    }

    private fun refreshFeeds() {
        backgroundFeed.submitNextTick()
        foregroundFeed.kick()
    }

    private fun submit(
        id: String,
        record: IOSStateStore.Record,
    ): String? {
        val request =
            newOSRequest(id, record.hint).apply {
                earliestBeginDate = epochMsToNSDate(record.nextRunEpochMs)
                applyConstraints(record.constraints, record.hint)
            }
        return (submitRequest(request) as? BGSubmitResult.Failure)?.let { "BGTaskScheduler.submit failed: ${it.message}" }
    }

    private fun newOSRequest(
        taskId: String,
        hint: ExecutionHint,
    ): BGTaskRequest =
        when (hint) {
            ExecutionHint.Standard -> BGProcessingTaskRequest(taskId)
            is ExecutionHint.Expedited -> BGAppRefreshTaskRequest(taskId)
        }

    override fun cancel(taskId: String): CancelOutcome = cancelOwned(taskId)

    override fun cancelAll(): CancelOutcome = cancelOwned(null)

    private fun cancelOwned(taskId: String?): CancelOutcome {
        var periodic = false
        val removed =
            state.transaction {
                (taskId?.let { setOf(it) } ?: state.knownTaskIds()).filter { id ->
                    val current = state.read(id) ?: return@filter false
                    if (current.kind == IOSStateStore.Kind.OneShot) cancelRequest(id) else periodic = true
                    state.clear(id)
                    ephemeral.remove(id)
                    true
                }
            }
        if (periodic) refreshFeeds()
        removed.forEach { emitter.emit(MonitorEvent.Cancelled(it, Clock.System.now(), CancelSource.User)) }
        return if (removed.isEmpty()) CancelOutcome.NoSuchTask else CancelOutcome.Cancelled(removed.size)
    }

    override suspend fun scheduled(): List<ScheduledTask> = IOSScheduledTaskQuery(state).snapshot()

    override fun guarantees(): SchedulerGuarantees = IOS_GUARANTEES

    private fun BGProcessingTaskRequest.applyConstraints(
        constraints: com.happycodelucky.backgrounder.WorkConstraints,
        hint: ExecutionHint,
    ) {
        // BGAppRefreshTaskRequest has no constraint fields; only BGProcessingTaskRequest does.
        // Caller already chose the right subclass via newOSRequest. This @apply method only
        // runs when we built a BGProcessingTaskRequest.
        when (constraints.networkRequired) {
            com.happycodelucky.backgrounder.NetworkRequirement.None -> {
                requiresNetworkConnectivity = false
            }

            com.happycodelucky.backgrounder.NetworkRequirement.Any -> {
                requiresNetworkConnectivity = true
            }

            com.happycodelucky.backgrounder.NetworkRequirement.Unmetered -> {
                requiresNetworkConnectivity = true
                log.w {
                    "NetworkRequirement.Unmetered is not honored on iOS; treating as Any. " +
                        "(hint=$hint)"
                }
            }
        }
        requiresExternalPower = constraints.requiresCharging
        // BGProcessingTaskRequest has no device-idle knob — the OS already prefers
        // idle moments when it fires background tasks. Log once so consumers know
        // the constraint was accepted but is not OS-enforced on iOS.
        if (constraints.requiresDeviceIdle) {
            log.w {
                "WorkConstraints.requiresDeviceIdle is not honored on iOS; ignored. " +
                    "BGProcessingTaskRequest has no device-idle field — the OS schedules " +
                    "background tasks at opportune (typically idle) moments regardless. " +
                    "(hint=$hint)"
            }
        }
    }

    /** Helper so BGAppRefreshTaskRequest can also call applyConstraints() — it's a no-op. */
    private fun BGAppRefreshTaskRequest.applyConstraints(
        @Suppress("UNUSED_PARAMETER") constraints: com.happycodelucky.backgrounder.WorkConstraints,
        @Suppress("UNUSED_PARAMETER") hint: ExecutionHint,
    ) {
        // BGAppRefreshTaskRequest doesn't expose constraints. Documented in plan.
        // requiresDeviceIdle is likewise unsupported on this request type.
    }

    private fun BGTaskRequest.applyConstraints(
        constraints: com.happycodelucky.backgrounder.WorkConstraints,
        hint: ExecutionHint,
    ) {
        when (this) {
            is BGProcessingTaskRequest -> applyConstraints(constraints, hint)
            is BGAppRefreshTaskRequest -> applyConstraints(constraints, hint)
        }
    }
}

/**
 * Convert epoch millis to an NSDate. Deliberately wall-clock:
 * this is the FFI boundary to an absolute-time OS API — `earliestBeginDate` is
 * only meaningful against the device's real clock. All *decision* math happens
 * upstream against the injected clock; this is presentation only.
 */
internal fun epochMsToNSDate(epochMs: Long): NSDate {
    val seconds = (epochMs - Clock.System.now().toEpochMilliseconds()) / 1000.0
    return NSDate.dateWithTimeIntervalSinceNow(seconds)
}

private val IOS_GUARANTEES =
    SchedulerGuarantees(
        survivesProcessDeath = true,
        survivesReboot = true,
        survivesForceQuit = false,
        honoursWallClock = false,
        supportsRetryBackoff = true,
        cancelsInFlight = false,
        minimumPeriodicInterval = WorkRequest.MIN_RECOMMENDED_INTERVAL,
        maxConcurrentTasks = 1000,
    )
