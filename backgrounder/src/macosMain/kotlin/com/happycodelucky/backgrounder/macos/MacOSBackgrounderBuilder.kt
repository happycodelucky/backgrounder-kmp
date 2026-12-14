package com.happycodelucky.backgrounder.macos

import com.happycodelucky.backgrounder.BackgroundTaskManager
import com.happycodelucky.backgrounder.BackgrounderEngine
import com.happycodelucky.backgrounder.BackgrounderEventListener
import com.happycodelucky.backgrounder.LibraryScopeInstantRunner
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.PendingInstantCalls
import com.happycodelucky.backgrounder.ReachabilityGate
import com.happycodelucky.backgrounder.SharedBackgroundTaskManager
import com.happycodelucky.backgrounder.WorkerRegistry
import com.happycodelucky.reachable.Reachability

/** Desktop schedules exist only for the lifetime of the manager. */
internal object MacOSBackgrounderBuilder {
    fun build(eventListener: BackgrounderEventListener): BackgroundTaskManager {
        val registry = WorkerRegistry()

        // Pre-execution network gate. Driven by `Reachability.shared` —
        // process-lifetime singleton. Tests override the singleton via
        // the `:reachable-testing` artifact's `withFakeReachability { }`
        // install hook; no Backgrounder-side parameter is needed.
        //
        // Warm up the platform observer now by reading isReachable once —
        // Reachability.shared lazily constructs its nw_path_monitor on
        // first access (cold-read cost ~10–100ms on Apple); forcing it
        // here keeps the first scheduled worker out of the cold path.
        val gate = ReachabilityGate(Reachability.shared)
        Reachability.shared.isReachable // discarded — read is the warmup side-effect

        // Shared emitter — feeds both the v1 listener (for the four v1-shape
        // events) and the SharedFlow exposed via BackgroundTaskManager.events().
        val emitter = MonitorEventEmitter(eventListener)

        val scheduler =
            NSBackgroundActivityBackedScheduler(
                registry = registry,
                emitter = emitter,
                gate = gate,
            )

        // The instant runner is owned by Backgrounder, not Scheduler — see plan
        // §"Why a separate runner type rather than reusing Scheduler". macOS's
        // runner runs the lambda directly on a library scope; no platform
        // scheduler is involved. (Shared with JVM — the runner lives in
        // commonMain; the label keeps macOS log tags unchanged.)
        val pendingInstantCalls = PendingInstantCalls()
        val instantRunner = LibraryScopeInstantRunner(pendingInstantCalls, platformLabel = "macOS")

        val backgrounder =
            BackgroundTaskManager(
                BackgrounderEngine(
                    registry = registry,
                    scheduler = scheduler,
                    instantRunner = instantRunner,
                    emitter = emitter,
                    onStart = {},
                    onShutdown = {
                        scheduler.shutdown()
                        instantRunner.shutdown()
                    },
                ),
            )
        SharedBackgroundTaskManager.install(backgrounder)
        return backgrounder
    }
}
