package com.happycodelucky.backgrounder.android

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import co.touchlab.kermit.Logger
import com.happycodelucky.backgrounder.BackoffPolicy
import com.happycodelucky.backgrounder.CancelOutcome
import com.happycodelucky.backgrounder.CancelSource
import com.happycodelucky.backgrounder.ConflictPolicy
import com.happycodelucky.backgrounder.EphemeralRegistry
import com.happycodelucky.backgrounder.ExecutionHint
import com.happycodelucky.backgrounder.MonitorEvent
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.QuotaPolicy
import com.happycodelucky.backgrounder.ScheduleOutcome
import com.happycodelucky.backgrounder.ScheduledTask
import com.happycodelucky.backgrounder.Scheduler
import com.happycodelucky.backgrounder.SchedulerGuarantees
import com.happycodelucky.backgrounder.WorkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import androidx.work.BackoffPolicy as AndroidBackoffPolicy
import androidx.work.WorkRequest as AndroidWorkRequest

/**
 * Android [Scheduler] backed by Jetpack `WorkManager`.
 *
 * One bridge worker class ([RegistryDispatchWorker]) handles every task id —
 * see plan §"Why one bridge worker for all task ids."
 */
internal class WorkManagerScheduler(
    private val workManagerProvider: () -> WorkManager,
    private val emitter: MonitorEventEmitter,
    private val scheduledTaskQuery: AndroidScheduledTaskQuery,
    private val scope: CoroutineScope,
    private val scheduledIds: ScheduledIdsTracker = ScheduledIdsTracker(),
) : Scheduler {
    /**
     * `WorkManager.getInstance(context)` is itself a fast singleton lookup once
     * the configuration is locked, so per-call invocation is cheap.
     */
    private val workManager: WorkManager get() = workManagerProvider()

    private val log = Logger.withTag("Backgrounder/WorkManagerScheduler")

    override fun schedule(
        request: WorkRequest,
        policy: ConflictPolicy,
    ): ScheduleOutcome {
        // ScheduleReplaced fires *before* Scheduled when Replace policy
        // displaces an existing tracked id. The was-tracked decision and the
        // add are ONE guarded operation — a snapshot-then-add pair would let
        // two racing schedule() calls emit inconsistent ScheduleReplaced
        // for the OS-side replacement.
        return try {
            val work =
                when (request) {
                    is WorkRequest.OneTime -> oneTime(request)
                    is WorkRequest.Periodic -> periodic(request)
                }
            val manager = workManager
            val id = request.taskId
            // Decide replacement synchronously before enqueue so the displaced request's
            // CANCELLED observer cannot race ahead of this observer and clear `scheduledIds`.
            val hadTracked = policy == ConflictPolicy.Replace && scheduledIds.contains(id)
            val operation =
                when (work) {
                    is OneTimeWorkRequest -> manager.enqueueUniqueWork(id, policy.toAndroidOneTimePolicy(), work)
                    is PeriodicWorkRequest -> manager.enqueueUniquePeriodicWork(id, policy.toAndroidPeriodicPolicy(), work)
                    else -> error("Unknown request kind")
                }
            // KEEP may be a successful no-op. Confirm the exact UUID before publishing events.
            scope.launch {
                try {
                    operation.await()
                    val updates = manager.getWorkInfoByIdFlow(work.id)
                    val first = updates.first() ?: return@launch
                    if (first.state == WorkInfo.State.CANCELLED) return@launch
                    val replaced = scheduledIds.accept(id, work.id) || hadTracked
                    if (replaced && policy == ConflictPolicy.Replace) {
                        emitter.emit(MonitorEvent.ScheduleReplaced(id, Clock.System.now(), policy, request))
                    }
                    emitter.emit(MonitorEvent.Scheduled(id, Clock.System.now(), request))
                    if (!first.state.isFinished) updates.first { it == null || it.state.isFinished }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emitter.emit(MonitorEvent.LibraryError(id, Clock.System.now(), "WorkManager enqueue or observation failed", e))
                } finally {
                    scheduledIds.finish(id, work.id)
                }
            }
            ScheduleOutcome.Scheduled
        } catch (e: IllegalArgumentException) {
            ScheduleOutcome.Rejected(e.message ?: "Invalid WorkManager request")
        } catch (e: IllegalStateException) {
            ScheduleOutcome.Rejected(e.message ?: "WorkManager unavailable")
        }
    }

    private fun oneTime(request: WorkRequest.OneTime): OneTimeWorkRequest {
        val idle = request.constraints.requiresDeviceIdle
        if (request.executionHint is ExecutionHint.Expedited) {
            require(!idle && !request.constraints.requiresCharging && request.initialDelay == Duration.ZERO) {
                "Expedited work cannot require charging, device idle or an initial delay"
            }
        }
        require(!idle || request.backoff == BackoffPolicy.exponential()) {
            "WorkManager cannot combine device idle with a custom backoff"
        }
        val builder =
            OneTimeWorkRequest
                .Builder(RegistryDispatchWorker::class.java)
                .setInputData(
                    AndroidWorkInputMapper.toData(
                        taskId = request.taskId,
                        input = request.input,
                        ephemeral = request.ephemeral,
                        maxAttempts = request.backoff.maxAttempts,
                    ),
                ).setConstraints(request.constraints.toWorkManagerConstraints())
                .setInitialDelay(request.initialDelay.toMillis(), TimeUnit.MILLISECONDS)
                .apply { if (!idle) applyBackoff(request.backoff) }
                .applyExecutionHint(request.executionHint)
                .applyTags(request, periodic = false)
        return builder.build()
    }

    private fun periodic(request: WorkRequest.Periodic): PeriodicWorkRequest {
        val intervalMs = request.interval.toMillis()
        val flexMs = request.flexWindow?.toMillis()

        val builder =
            if (flexMs != null) {
                PeriodicWorkRequest.Builder(
                    RegistryDispatchWorker::class.java,
                    intervalMs,
                    TimeUnit.MILLISECONDS,
                    flexMs,
                    TimeUnit.MILLISECONDS,
                )
            } else {
                PeriodicWorkRequest.Builder(
                    RegistryDispatchWorker::class.java,
                    intervalMs,
                    TimeUnit.MILLISECONDS,
                )
            }

        builder
            .setInputData(
                AndroidWorkInputMapper.toData(
                    taskId = request.taskId,
                    input = request.input,
                    ephemeral = request.ephemeral,
                    // Periodic work uses maxAttempts only as a per-cycle cap (plan §iOS,
                    // mirrored on Android via the same RegistryDispatchWorker logic).
                    maxAttempts = BackoffPolicy.DEFAULT_MAX_ATTEMPTS,
                ),
            ).setConstraints(request.constraints.toWorkManagerConstraints())
            .applyTags(request, periodic = true)
        return builder.build()
    }

    override fun cancel(taskId: String): CancelOutcome {
        workManager.cancelAllWorkByTag(AndroidScheduledTaskMapper.TASK_ID_TAG_PREFIX + taskId)
        val wasKnown = scheduledIds.removeIfPresent(taskId)
        if (wasKnown) {
            emitter.emit(
                MonitorEvent.Cancelled(
                    taskId = taskId,
                    at = Clock.System.now(),
                    source = CancelSource.User,
                ),
            )
            return CancelOutcome.Cancelled(pendingCleared = 1)
        }
        return CancelOutcome.NoSuchTask
    }

    override fun cancelAll(): CancelOutcome {
        workManager.cancelAllWorkByTag(AndroidScheduledTaskMapper.BACKGROUNDER_TAG)
        val priorIds = scheduledIds.drain()
        val cleared = priorIds.size
        if (cleared == 0) {
            log.d { "cancelAll(): nothing scheduled in this process" }
            return CancelOutcome.NoSuchTask
        }
        val now = Clock.System.now()
        priorIds.forEach { id ->
            emitter.emit(MonitorEvent.Cancelled(taskId = id, at = now, source = CancelSource.User))
        }
        log.i { "cancelAll(): cleared $cleared Backgrounder-tagged work item(s)" }
        return CancelOutcome.Cancelled(pendingCleared = cleared)
    }

    override suspend fun scheduled(): List<ScheduledTask> = scheduledTaskQuery.snapshot()

    override fun guarantees(): SchedulerGuarantees = ANDROID_GUARANTEES

    private fun OneTimeWorkRequest.Builder.applyBackoff(policy: BackoffPolicy): OneTimeWorkRequest.Builder {
        val initialDelayMs = policy.delayFor(0).toMillis()
        val type =
            when (policy) {
                is BackoffPolicy.Linear -> AndroidBackoffPolicy.LINEAR
                is BackoffPolicy.Exponential -> AndroidBackoffPolicy.EXPONENTIAL
            }
        return setBackoffCriteria(type, initialDelayMs, TimeUnit.MILLISECONDS)
    }

    private fun OneTimeWorkRequest.Builder.applyExecutionHint(hint: ExecutionHint): OneTimeWorkRequest.Builder =
        when (hint) {
            ExecutionHint.Standard -> this
            is ExecutionHint.Expedited -> setExpedited(hint.onQuotaExhausted.toAndroid())
        }
}

private fun ConflictPolicy.toAndroidOneTimePolicy(): ExistingWorkPolicy =
    when (this) {
        ConflictPolicy.Replace -> ExistingWorkPolicy.REPLACE
        ConflictPolicy.Keep -> ExistingWorkPolicy.KEEP
    }

// New UUIDs prevent a late cancellation of the old periodic from cancelling its replacement.
private fun ConflictPolicy.toAndroidPeriodicPolicy(): ExistingPeriodicWorkPolicy =
    when (this) {
        ConflictPolicy.Replace -> ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE
        ConflictPolicy.Keep -> ExistingPeriodicWorkPolicy.KEEP
    }

private fun QuotaPolicy.toAndroid(): OutOfQuotaPolicy =
    when (this) {
        QuotaPolicy.RunAsRegular -> OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST
        QuotaPolicy.Drop -> OutOfQuotaPolicy.DROP_WORK_REQUEST
    }

private fun <B : AndroidWorkRequest.Builder<B, *>> B.applyTags(
    request: WorkRequest,
    periodic: Boolean,
): B {
    addTag(AndroidScheduledTaskMapper.BACKGROUNDER_TAG)
    addTag("${AndroidScheduledTaskMapper.TASK_ID_TAG_PREFIX}${request.taskId}")
    addTag(if (request.ephemeral) AndroidScheduledTaskMapper.sessionTag else AndroidScheduledTaskMapper.DURABLE_TAG)
    if (periodic) addTag(AndroidScheduledTaskMapper.KIND_PERIODIC_TAG)
    return this
}

private fun Duration.toMillis(): Long = inWholeMilliseconds

private val ANDROID_GUARANTEES =
    SchedulerGuarantees(
        survivesProcessDeath = true,
        survivesReboot = true,
        survivesForceQuit = true,
        honoursWallClock = true, // approximately — Doze / App Standby may delay.
        supportsRetryBackoff = true,
        cancelsInFlight = true,
        minimumPeriodicInterval = WorkRequest.MIN_RECOMMENDED_INTERVAL,
        maxConcurrentTasks = null,
    )
