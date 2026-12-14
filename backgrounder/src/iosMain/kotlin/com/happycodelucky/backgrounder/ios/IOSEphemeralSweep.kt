package com.happycodelucky.backgrounder.ios

import com.happycodelucky.backgrounder.EphemeralRegistry
import com.happycodelucky.backgrounder.MonitorEvent
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.SkipReason
import platform.BackgroundTasks.BGTaskScheduler
import kotlin.time.Clock

/** Retire records from the previous manager only if the same submission is still present. */
internal class IOSEphemeralSweep(
    private val ephemeral: EphemeralRegistry,
    private val state: IOSStateStore,
    private val emitter: MonitorEventEmitter,
) {
    private val candidates =
        state.knownTaskIds().mapNotNull { id ->
            state.read(id)?.takeIf { it.ephemeral }?.let { id to it.generation }
        }

    fun run() {
        candidates.forEach { (id, generation) ->
            val removed =
                state.transaction {
                    val current = state.read(id)
                    if (current?.generation != generation) return@transaction false
                    if (current.kind == IOSStateStore.Kind.OneShot) {
                        BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(id)
                    }
                    state.clear(id)
                    ephemeral.remove(id)
                    true
                }
            if (removed) emitter.emit(MonitorEvent.Skipped(id, Clock.System.now(), SkipReason.EphemeralExpired))
        }
    }
}
