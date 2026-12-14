package com.happycodelucky.backgrounder

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.SharedFlow

/** Coordinates platform setup and teardown without calling platform code under a lock. */
internal class BackgrounderEngine(
    val registry: WorkerRegistry,
    val scheduler: Scheduler,
    val instantRunner: InstantRunner,
    val emitter: MonitorEventEmitter,
    private val onStart: () -> Unit,
    private val onShutdown: () -> Unit,
    val diagnostics: (WorkerRegistry, Boolean) -> PlatformDiagnostics = ::platformDiagnostics,
) {
    /** Read-only event stream — surfaced as `BackgroundTaskManager.events()`. */
    val events: SharedFlow<MonitorEvent> get() = emitter.events

    private enum class State { Created, Starting, Ready, Failed, Closing, Closed }

    private val state = atomic(State.Created)
    val isStarted: Boolean get() = state.value == State.Ready
    val acceptsWork: Boolean get() =
        when (state.value) {
            State.Created, State.Starting, State.Ready -> true
            else -> false
        }

    fun start(owner: BackgroundTaskManager) {
        if (!state.compareAndSet(State.Created, State.Starting)) return
        var next = State.Failed
        try {
            registry.seal()
            onStart()
            next = State.Ready
        } finally {
            // A concurrent shutdown leaves cleanup to the thread finishing setup.
            if (!state.compareAndSet(State.Starting, next)) close(owner)
        }
    }

    fun shutdown(owner: BackgroundTaskManager) {
        while (true) {
            val before = state.value
            if (before == State.Closing || before == State.Closed) return
            if (state.compareAndSet(before, State.Closing)) {
                if (before != State.Starting) close(owner)
                return
            }
        }
    }

    private fun close(owner: BackgroundTaskManager) {
        registry.seal()
        try {
            onShutdown()
        } finally {
            state.value = State.Closed
            SharedBackgroundTaskManager.release(owner)
        }
    }
}
