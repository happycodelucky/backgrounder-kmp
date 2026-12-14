package com.happycodelucky.backgrounder

import android.app.Application
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import com.happycodelucky.appcontext.AppContext
import com.happycodelucky.backgrounder.android.AndroidBackgrounderBuilder
import com.happycodelucky.backgrounder.android.AndroidBackgrounderInternals

/**
 * Android entry point: builds the process-wide [BackgroundTaskManager] and installs it
 * as `BackgroundTaskManager.shared`.
 *
 * Normally you never need to call this: on first access, `BackgroundTaskManager.shared`
 * builds itself lazily using `AppContext.application` (captured before
 * `Application.onCreate` by `com.happycodelucky.appcontext:appcontext`). Call
 * `configure` yourself when you want to supply a custom [application], a
 * [BackgrounderEventListener], or a pre-resolved [WorkManager] — or if your app
 * removed `androidx.startup`'s `InitializationProvider` without calling
 * `AppContext.install(application)`. Call it first thing in `Application.onCreate`,
 * before anything touches `BackgroundTaskManager.shared`.
 *
 * Idempotent when an instance already exists and no listener or `WorkManager` is
 * passed (returning the existing instance). Passing a listener or `WorkManager`
 * while an instance already exists throws, because the live instance was built
 * without them.
 *
 * ```kotlin
 * class MyApp : Application(), Configuration.Provider {
 *     override fun onCreate() {
 *         super.onCreate()
 *         BackgroundTaskManager.shared.register(SyncWorker.ID) { SyncWorker(repo = …) }
 *         BackgroundTaskManager.shared.start()
 *     }
 *
 *     override val workManagerConfiguration: Configuration get() =
 *         Configuration.Builder()
 *             .setWorkerFactory(BackgroundTaskManager.shared.androidWorkerFactory())
 *             .build()
 * }
 * ```
 *
 * Plan §"DI-free initialization" §1.3 / §2.3 for the full sequencing
 * argument and the `Configuration.Provider` chicken-and-egg note.
 *
 * @param application your `Application`. Defaults to `AppContext.application`
 *   when not passed explicitly. The library uses it for `getSharedPreferences`,
 *   the ephemeral sweep, and (lazily) `WorkManager.getInstance(application)`.
 * @param eventListener observability hook. Defaults to
 *   [BackgrounderEventListener.Noop].
 * @param workManager an optional pre-resolved `WorkManager` instance. Use this
 *   only if you have one already and want to skip the lazy
 *   `WorkManager.getInstance(application)` lookup. Most callers leave this
 *   `null` and let the library resolve via `getInstance` on first use.
 * @throws IllegalStateException if a [BackgroundTaskManager] is already live and a
 *   listener or `WorkManager` was passed, or if [application] is defaulted while
 *   `AppContext` is not initialized.
 */
@Throws(IllegalStateException::class)
public fun BackgroundTaskManager.Companion.configure(
    application: Application = AppContext.application,
    eventListener: BackgrounderEventListener = BackgrounderEventListener.Noop,
    workManager: WorkManager? = null,
): BackgroundTaskManager {
    val existing = SharedBackgroundTaskManager.peek()
    if (existing != null && eventListener === BackgrounderEventListener.Noop && workManager == null) {
        return existing
    }
    return AndroidBackgrounderBuilder.build(
        application = application,
        eventListener = eventListener,
        suppliedWorkManager = workManager,
    )
}

/**
 * Lazily builds the default Android [BackgroundTaskManager] from
 * `AppContext.application` (`com.happycodelucky.appcontext:appcontext`).
 * Throws with actionable instructions if `AppContext` has not been initialized
 * (e.g. `InitializationProvider` was removed without calling `AppContext.install`
 * or `BackgroundTaskManager.configure(application)`).
 */
internal actual fun createDefaultBackgrounder(): BackgroundTaskManager {
    val application =
        AppContext.applicationOrNull ?: throw IllegalStateException(
            "BackgroundTaskManager.shared is not configured. On Android it reads AppContext.application " +
                "(populated by androidx.startup InitializationProvider before Application.onCreate); " +
                "if your manifest removes that provider, call AppContext.install(application) or " +
                "BackgroundTaskManager.configure(application) in Application.onCreate before first use.",
        )
    return AndroidBackgrounderBuilder.build(
        application = application,
        eventListener = BackgrounderEventListener.Noop,
        suppliedWorkManager = null,
    )
}

/**
 * The `WorkerFactory` to install in your `WorkManager.Configuration`. Compose
 * with `DelegatingWorkerFactory` if you also use Hilt's `HiltWorkerFactory` or
 * any other custom factory.
 *
 * ```kotlin
 * override val workManagerConfiguration: Configuration get() =
 *     Configuration.Builder()
 *         .setWorkerFactory(backgrounder.androidWorkerFactory())
 *         .build()
 * ```
 *
 * Or chained with Hilt:
 * ```kotlin
 * Configuration.Builder()
 *     .setWorkerFactory(DelegatingWorkerFactory().apply {
 *         addFactory(hiltWorkerFactory)
 *         addFactory(backgrounder.androidWorkerFactory())
 *     })
 *     .build()
 * ```
 *
 * @throws IllegalStateException if this is not the live `BackgroundTaskManager.shared`
 *   instance (e.g. constructed directly via `BackgroundTaskManager(engine)` — not
 *   normally possible since the constructor is `internal`, but tests
 *   sometimes find a way).
 */
public fun BackgroundTaskManager.androidWorkerFactory(): WorkerFactory = AndroidBackgrounderInternals.workerFactory(this)
