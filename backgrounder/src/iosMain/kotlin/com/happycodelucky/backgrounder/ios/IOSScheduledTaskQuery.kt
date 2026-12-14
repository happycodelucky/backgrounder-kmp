// ExperimentalForeignApi: required for cinterop FFI types. Stable in practice.
@file:OptIn(ExperimentalForeignApi::class)

package com.happycodelucky.backgrounder.ios

import com.happycodelucky.backgrounder.NetworkRequirement
import com.happycodelucky.backgrounder.PendingPredicate
import com.happycodelucky.backgrounder.ScheduledTask
import kotlinx.cinterop.ExperimentalForeignApi
import platform.BackgroundTasks.BGTaskRequest
import platform.BackgroundTasks.BGTaskScheduler
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Cross-references the persistent [IOSStateStore] with iOS's
 * `BGTaskScheduler.getPendingTaskRequests` to produce [ScheduledTask]
 * snapshots. Best-effort — see plan §iOS step 6 for the state mapping.
 */
internal class IOSScheduledTaskQuery(
    private val state: IOSStateStore,
) {
    suspend fun snapshot(): List<ScheduledTask> = snapshot(pendingByIdentifier().keys)

    internal fun snapshot(pending: Set<String>): List<ScheduledTask> =
        state.knownTaskIds().mapNotNull { id ->
            val record = state.read(id)?.takeIf { it.active } ?: return@mapNotNull null
            val kind =
                when (record.kind) {
                    IOSStateStore.Kind.OneShot -> ScheduledTask.Kind.OneTime
                    IOSStateStore.Kind.Periodic -> ScheduledTask.Kind.Periodic
                }
            val attempt = record.attempt
            val state0 =
                when {
                    attempt > 0 -> ScheduledTask.State.Backoff
                    kind == ScheduledTask.Kind.Periodic || id in pending -> ScheduledTask.State.Pending
                    else -> ScheduledTask.State.Blocked
                }
            val nextRunHint = Instant.fromEpochMilliseconds(record.nextRunEpochMs)
            ScheduledTask(
                taskId = id,
                kind = kind,
                state = state0,
                nextRunHint = nextRunHint,
                attempt = attempt,
                ephemeral = record.ephemeral,
                pendingPredicates = derivePredicates(record.constraints.networkRequired, state0, nextRunHint),
            )
        }

    private fun derivePredicates(
        req: NetworkRequirement,
        state0: ScheduledTask.State,
        nextRunHint: Instant?,
    ): List<PendingPredicate> {
        val result = mutableListOf<PendingPredicate>()

        if (req != NetworkRequirement.None) {
            result.add(PendingPredicate.NetworkRequired(requirement = req))
        }
        if (nextRunHint != null && nextRunHint > Clock.System.now()) {
            when (state0) {
                ScheduledTask.State.Backoff -> {
                    result.add(PendingPredicate.WaitingForBackoff(until = nextRunHint))
                }

                ScheduledTask.State.Pending -> {
                    result.add(PendingPredicate.WaitingForEarliestBeginDate(at = nextRunHint))
                }

                ScheduledTask.State.Running,
                ScheduledTask.State.Blocked,
                -> {}
            }
        }
        return result
    }

    // `suspendCoroutine`, not `suspendCancellableCoroutine`: the OS call cannot
    // be cancelled in flight, and the callback always arrives promptly — a
    // brief non-cancellable wait states the truth, instead of relying on
    // "resume after cancellation is a silent no-op" (an implementation detail
    // of kotlinx.coroutines, not a contract). Caller cancellation is processed
    // at the next suspension point after resume.
    private suspend fun pendingByIdentifier(): Map<String, BGTaskRequest> =
        suspendCoroutine { cont ->
            BGTaskScheduler.sharedScheduler.getPendingTaskRequestsWithCompletionHandler { list ->
                // Defensive: K/N stubs the callback as `List<*>?` and the element
                // type isn't checked until access. filterIsInstance drops any
                // stray non-BGTaskRequest entry rather than crashing later.
                val requests = list.orEmpty().filterIsInstance<BGTaskRequest>()
                cont.resume(requests.associateBy { it.identifier })
            }
        }
}
