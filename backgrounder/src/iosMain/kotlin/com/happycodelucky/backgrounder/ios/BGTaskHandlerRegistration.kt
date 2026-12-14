// ExperimentalForeignApi: required for cinterop FFI types. Stable in practice.
@file:OptIn(ExperimentalForeignApi::class)

package com.happycodelucky.backgrounder.ios

import co.touchlab.kermit.Logger
import com.happycodelucky.backgrounder.WorkerRegistry
import kotlinx.cinterop.ExperimentalForeignApi
import platform.BackgroundTasks.BGTask
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.NSBundle

/** Registers the shared tick and permitted one-shot IDs during app launch, after the registry is sealed. */
internal class BGTaskHandlerRegistration(
    private val registry: WorkerRegistry,
    private val state: IOSStateStore,
    private val bridge: IOSCoroutineBridge,
    // The library-owned `BGAppRefreshTaskRequest` identifier supplied by the
    // user at `BackgroundTaskManager.create(tickIdentifier:)`. Used both for plist
    // validation and to register the background feed's launch handler.
    private val tickIdentifier: String,
    private val backgroundFeed: IOSBackgroundFeed,
) {
    private val log = Logger.withTag("Backgrounder/iOS/Registration")

    fun run() {
        val ids = registry.registeredIds()
        val permitted =
            (NSBundle.mainBundle.objectForInfoDictionaryKey(PLIST_KEY) as? List<*>)
                .orEmpty()
                .filterIsInstance<String>()
                .toSet()
        if (tickIdentifier in permitted) {
            backgroundFeed.register()
            resurrectActivePeriodics()
        } else if (ids.isNotEmpty()) {
            log.w { "Missing $tickIdentifier in $PLIST_KEY. Only foreground periodic dispatch is available." }
        }
        // Periodic-only workers do not need an individual entry.
        ids.filter { it in permitted }.forEach(::registerOne)
    }

    private fun registerOne(taskId: String) {
        val ok =
            BGTaskScheduler.sharedScheduler.registerForTaskWithIdentifier(
                identifier = taskId,
                usingQueue = null,
            ) { task: BGTask? ->
                val real =
                    task ?: run {
                        log.e { "BGTaskScheduler launch handler called with null task for $taskId" }
                        return@registerForTaskWithIdentifier
                    }
                bridge.handle(real, taskId)
            }
        if (!ok) {
            log.w { "BGTaskScheduler.register(forTaskWithIdentifier:) returned false for $taskId" }
        }
    }

    private fun resurrectActivePeriodics() {
        // Step 6 cut-over: periodics no longer have per-task id BGTaskRequests.
        // Resurrection collapses to two operations:
        //  1. Re-anchor each active periodic's `nextRunEpochMs` so it's at least
        //     one full interval past `lastRunEpochMs` and never in the past
        //     (the "don't catch up missed cycles" coalescing rule lives here).
        //  2. Have the background feed queue a single tick request for the
        //     soonest of those next-runs. iOS coalesces by identifier, so this
        //     is idempotent across multiple cold starts.
        // Keep the persisted deadline across launches, including an outstanding backoff.
        if (state.knownTaskIds().any { state.read(it)?.run { active && kind == IOSStateStore.Kind.Periodic } == true }) {
            backgroundFeed.submitNextTick()
        }
    }

    internal companion object {
        internal const val PLIST_KEY: String = "BGTaskSchedulerPermittedIdentifiers"
    }
}
