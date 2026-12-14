package com.happycodelucky.backgrounder.ios

import com.happycodelucky.backgrounder.EphemeralRegistry
import platform.BackgroundTasks.BGTaskScheduler

/**
 * Cancels every iOS-side ephemeral request before any handler is registered.
 *
 * Run as the *first* thing inside `BackgroundTaskManager.registerHandlers()`. Because
 * iOS dispatches a registered handler only after `register(...)` is called
 * for that identifier — and that happens *after* this sweep — no ephemeral
 * handler can ever fire before the sweep completes (stronger guarantee than
 * Android's same-named operation).
 */
internal class IOSEphemeralSweep(
    private val ephemeral: EphemeralRegistry,
    private val state: IOSStateStore,
) {
    private val candidates =
        state.knownTaskIds().mapNotNull { id ->
            state.read(id)?.takeIf { it.ephemeral }?.let { id to it.generation }
        }

    fun run() {
        candidates.forEach { (id, generation) ->
            state.transaction {
                val current = state.read(id)
                if (current?.generation == generation) {
                    if (current.kind == IOSStateStore.Kind.OneShot) {
                        BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(id)
                    }
                    state.clear(id)
                    ephemeral.remove(id)
                }
            }
        }
    }
}
