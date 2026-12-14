package com.happycodelucky.backgrounder

import kotlin.native.HiddenFromObjC

/**
 * Kotlin scheduling adapter for isolated manager instances. Production apps normally use [BackgroundTaskManager.shared].
 * Hidden from Objective-C so the public Swift surface remains on the manager.
 *
 * `@OptIn(ExperimentalObjCRefinement::class)`: hides this Kotlin-only testing adapter from ObjC/Swift
 * (`@HiddenFromObjC` is marked experimental in stdlib but stable in practice); rollback is removing
 * `@HiddenFromObjC` if the annotation changes.
 */
@OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)
@HiddenFromObjC
public interface Scheduler {
    /**
     * Schedule a [WorkRequest]. If a request with the same [WorkRequest.taskId]
     * is already pending, [policy] decides what happens.
     */
    public fun schedule(
        request: WorkRequest,
        policy: ConflictPolicy = ConflictPolicy.Replace,
    ): ScheduleOutcome

    /**
     * Cancel the pending request for [taskId]. Does not interrupt an
     * already-running worker on iOS — see [SchedulerGuarantees.cancelsInFlight].
     */
    public fun cancel(taskId: String): CancelOutcome

    /** Cancel every pending request the library knows about. */
    public fun cancelAll(): CancelOutcome

    /**
     * Snapshot of currently-scheduled (pending or running) tasks the library
     * knows about. The snapshot is best effort on each platform.
     */
    @Throws(IllegalStateException::class)
    public suspend fun scheduled(): List<ScheduledTask>

    /** What this platform's scheduler actually guarantees. */
    public fun guarantees(): SchedulerGuarantees
}
