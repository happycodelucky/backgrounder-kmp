package com.happycodelucky.backgrounder.android

import android.app.Application
import android.content.Context
import androidx.work.WorkManager
import com.happycodelucky.backgrounder.BackgroundTaskManager
import com.happycodelucky.backgrounder.BackgrounderEngine
import com.happycodelucky.backgrounder.BackgrounderEventListener
import com.happycodelucky.backgrounder.EphemeralRegistry
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.PendingInstantCalls
import com.happycodelucky.backgrounder.SharedBackgroundTaskManager
import com.happycodelucky.backgrounder.WorkerRegistry
import com.russhwolf.settings.SharedPreferencesSettings
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Constructor-injection wiring for the Android [BackgroundTaskManager] graph.
 *
 * Plan §"DI-free initialization" §2.3. Two notable differences from the
 * iOS / macOS builders:
 *
 *  1. The `WorkManager` resolution is **lazy** — eager-resolving here would
 *     trigger `WorkManager.getInstance(context)` before the user's
 *     `Configuration.Provider.workManagerConfiguration` had a chance to
 *     install our [BackgrounderWorkerFactory]. The provider is called on
 *     every `schedule` / `cancel` instead.
 *  2. The ephemeral sweep runs **eagerly** at construction time — it must
 *     happen before any worker can dispatch (plan §2.3).
 *
 * Each [BackgroundTaskManager] owns its own ready-gate `AtomicBoolean`. The
 * gate is shared with the [BackgrounderWorkerFactory] (and therefore with
 * any [RegistryDispatchWorker] WorkManager spins up via that factory), so
 * the worker's "fired before markReady" check sees the same flag the
 * builder controls. `start()` flips it `true`; the gate persists for the
 * process lifetime of this `BackgroundTaskManager`.
 */
internal object AndroidBackgrounderBuilder {
    fun build(
        application: Application,
        eventListener: BackgrounderEventListener,
        suppliedWorkManager: WorkManager?,
    ): BackgroundTaskManager {
        val settings =
            SharedPreferencesSettings(
                application.getSharedPreferences("backgrounder.prefs", Context.MODE_PRIVATE),
            )
        val ephemeral = EphemeralRegistry(settings)
        val registry = WorkerRegistry()

        // Eager ephemeral sweep — first thing we do, before any worker can fire.
        // Snapshots the ephemeral ids now; cancels them inside start(), once
        // Configuration.Provider has been able to install our WorkerFactory.
        // (Construction may run before Configuration.Provider has had a chance
        // to install our WorkerFactory — touching WorkManager here would lock
        // in the default Configuration.)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("Backgrounder.WorkManager"))
        val workManagerProvider: () -> WorkManager = { suppliedWorkManager ?: WorkManager.getInstance(application) }

        // Single emitter — shared between the WorkManager-side scheduler and
        // the per-dispatch RegistryDispatchWorker (via the factory) so every
        // emit site funnels through one fan-out point. The four v1 listener
        // callbacks are dispatched from inside the emitter; richer
        // MonitorEvent cases land only on the SharedFlow.
        val emitter = MonitorEventEmitter(eventListener)

        val sweep = AndroidEphemeralSweep(workManagerProvider, ephemeral, emitter, scope)
        val scheduledTaskQuery = AndroidScheduledTaskQuery(workManagerProvider, ephemeral)
        val scheduler =
            WorkManagerScheduler(
                workManagerProvider = workManagerProvider,
                scope = scope,
                emitter = emitter,
                scheduledTaskQuery = scheduledTaskQuery,
            )

        // The instant-runNow path: a process-singleton single-slot map plus the
        // WorkManager-backed runner. The factory below also routes
        // `InstantDispatchWorker` instantiations to construct it with the
        // same `PendingInstantCalls` instance.
        val pendingInstantCalls = PendingInstantCalls()
        val instantRunner = WorkManagerInstantRunner(workManagerProvider, pendingInstantCalls)

        val factory = BackgrounderWorkerFactory(registry, emitter, workManagerProvider, pendingInstantCalls)

        val backgrounder =
            BackgroundTaskManager(
                BackgrounderEngine(
                    registry = registry,
                    scheduler = scheduler,
                    instantRunner = instantRunner,
                    emitter = emitter,
                    onStart = {
                        sweep.run()
                    },
                    onShutdown = {
                        scope.cancel()
                        instantRunner.shutdown()
                        AndroidBackgrounderInternals.detach(registry)
                    },
                ),
            )
        // Claim the process-wide slot first: if another instance is live this
        // throws before WorkManager is handed a second factory.
        SharedBackgroundTaskManager.install(backgrounder) {
            AndroidBackgrounderInternals.attach(backgrounder, factory, application, registry)
        }
        return backgrounder
    }
}
