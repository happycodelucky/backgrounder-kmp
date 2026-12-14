# Android launch sequence

The Android launch sequence is **two steps** — `register`, then `start` — plus one mandatory wiring: tell `WorkManager` to use Backgrounder's `WorkerFactory` via `Configuration.Provider`. Construction is automatic: `BackgroundTaskManager.shared` builds lazily on first access using `AppContext.application` (from `com.happycodelucky.appcontext:appcontext`, captured before `Application.onCreate`).

```kotlin
import androidx.work.Configuration
import com.happycodelucky.backgrounder.BackgroundTaskManager
import com.happycodelucky.backgrounder.androidWorkerFactory
import com.happycodelucky.backgrounder.shared

class MyApp : Application(), Configuration.Provider {
    override fun onCreate() {
        super.onCreate()

        // 1. BackgroundTaskManager.shared builds lazily on first access from
        //    AppContext.application (captured by appcontext before onCreate).
        //    If your manifest removes InitializationProvider entirely, call
        //    AppContext.install(this) or BackgroundTaskManager.configure(application = this) here first.

        // 2. Register every worker factory. The closure is yours — resolve
        //    dependencies however you like (Koin, Hilt, hand-wired).
        BackgroundTaskManager.shared.register(SyncWorker.ID) {
            SyncWorker(repo = appGraph.repository)
        }

        // 3. Start. Sweeps ephemeral work left over from the previous process,
        //    seals the registry, and flips the ready gate so workers enqueued
        //    before this point may now dispatch.
        BackgroundTaskManager.shared.start()
    }

    // Tell WorkManager to use Backgrounder's WorkerFactory. Required.
    override val workManagerConfiguration: Configuration get() =
        Configuration.Builder()
            .setWorkerFactory(BackgroundTaskManager.shared.androidWorkerFactory())
            .build()
}
```

## AndroidManifest

Disable WorkManager's default auto-init, which is mandatory whenever you implement `Configuration.Provider`. Remove only WorkManager's `meta-data` entry, not the provider: `appcontext`'s `AppContextInitializer` is registered on the same provider and supplies `AppContext.application` to `BackgroundTaskManager.shared`. If your app removes the provider altogether, call `AppContext.install(this)` or `BackgroundTaskManager.configure(application = this)` at the top of `onCreate` instead.

```xml
<provider
    android:name="androidx.startup.InitializationProvider"
    android:authorities="${applicationId}.androidx-startup"
    tools:node="merge">
    <meta-data
        android:name="androidx.work.WorkManagerInitializer"
        android:value="androidx.startup"
        tools:node="remove" />
</provider>
```

Without this, WorkManager's auto-init content provider runs before `Application.onCreate` and locks the `Configuration` to its defaults — your `workManagerConfiguration` override would never be consulted.

## Construction order

`Configuration.Provider.workManagerConfiguration` is invoked the *first time anyone* calls `WorkManager.getInstance(context)`, and it reads `BackgroundTaskManager.shared.androidWorkerFactory()`. Because `AppContextInitializer` captures the `Application` before `Application.onCreate`, `BackgroundTaskManager.shared` builds cleanly on first access — even if `workManagerConfiguration` runs first. Construction itself never touches `WorkManager`; the ephemeral sweep that does runs inside `start()`.

If you call `BackgroundTaskManager.configure(...)` yourself (to supply a custom `Application`, a `BackgrounderEventListener`, or a pre-resolved `WorkManager`), do it at the top of `onCreate`, before anything touches `BackgroundTaskManager.shared` or `WorkManager.getInstance`.

## What runs where

- `RegistryDispatchWorker` (the single Worker class registered with WorkManager) is dispatched on WorkManager's executor — effectively `Dispatchers.Default`.
- The worker's `execute()` runs on a coroutine that inherits that dispatcher; switch with `withContext(Dispatchers.IO)` for blocking IO.
- Logs from inside the worker are tagged `Backgrounder/<taskId>` and the thread is named `Backgrounder/<taskId>` for the duration of `execute()`. This is the mitigation for the single-bridge-worker design — every log includes the task id even though the Worker class is the same for every task.

## Constraints are native

Android is the platform where `WorkConstraints` carries real OS weight. `networkRequired`, `requiresCharging`, and `requiresDeviceIdle` all map straight onto `androidx.work.Constraints` and are enforced by `JobScheduler` — WorkManager will not dispatch the worker until every constraint holds, holding it indefinitely if needed.

`requiresDeviceIdle = true` in particular has no equivalent on the other targets: it maps to `Constraints.Builder.setRequiresDeviceIdle(true)`, so the work runs only when the device enters idle / a Doze maintenance window. A task waiting on it reports `PendingPredicate.RequiresDeviceIdle` from `backgrounder.scheduled()`. On iOS / macOS / JVM the same flag is advisory and ignored — see [Opportunistic dispatch](../concepts/opportunistic-dispatch.md) and [Require the device to be idle](../recipes/network-required.md#require-the-device-to-be-idle).

## Multi-process apps

The `androidx.startup` provider runs only in the main process, so in a `:remote` process `AppContext` is not populated automatically. Call `AppContext.install(this)` or `BackgroundTaskManager.configure(application = this)` at the top of `Application.onCreate`, which runs in *every* process. Both are idempotent. Each process holds its own `BackgroundTaskManager`, but they share the same `WorkManager` database, so scheduled work is consistent across processes.
