package com.happycodelucky.backgrounder

import kotlin.experimental.ExperimentalObjCName
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC
import kotlin.native.ObjCName

/**
 * The process-wide [BackgroundTaskManager].
 *
 * ```kotlin
 * BackgroundTaskManager.shared.register(SyncWorker.ID) { SyncWorker(repo = graph.repository) }
 * BackgroundTaskManager.shared.start()
 * ```
 *
 * - **Android**: created lazily on first access from `AppContext.application`
 *   (`com.happycodelucky.appcontext:appcontext`, populated before
 *   `Application.onCreate` by `AppContextInitializer`). Call
 *   `BackgroundTaskManager.configure(...)` first if you need a custom
 *   `Application`, a [BackgrounderEventListener], or a pre-resolved
 *   `WorkManager` — or if your app removed `InitializationProvider` without
 *   calling `AppContext.install(application)`. Accessing `shared` before
 *   `AppContext` or `configure` has run throws [IllegalStateException].
 * - **iOS / macOS / JVM**: created lazily on first access. Call
 *   `BackgroundTaskManager.create(...)` first only if you need a
 *   [BackgrounderEventListener] or, on iOS, a custom tick identifier.
 *
 * Swift sees this as `BackgroundTaskManager.shared` through a wrapper bundled in the
 * framework. `@HiddenFromObjC` here because Kotlin/Native already exports
 * every companion object with a `shared` accessor of its own, so a Kotlin
 * property of the same name would collide; the wrapper calls [sharedInstance].
 *
 * `@OptIn(ExperimentalObjCRefinement::class)`: standard SKIE-recognised
 * refinement annotation; stable in practice (CLAUDE.md §8).
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
public val BackgroundTaskManager.Companion.shared: BackgroundTaskManager
    get() = SharedBackgroundTaskManager.get()

/**
 * Objective-C-visible accessor for [shared]. Swift callers use
 * `BackgroundTaskManager.shared`, a bundled wrapper over this function; Kotlin callers
 * use the [shared] property. Exists only because the property name collides
 * with Kotlin/Native's generated companion accessor.
 *
 * `@OptIn(ExperimentalObjCName::class)`: Swift-rename annotation for boundary
 * refinement. Stable in practice and required by SKIE (CLAUDE.md §8).
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "sharedInstance")
public fun BackgroundTaskManager.Companion.sharedInstance(): BackgroundTaskManager = SharedBackgroundTaskManager.get()
