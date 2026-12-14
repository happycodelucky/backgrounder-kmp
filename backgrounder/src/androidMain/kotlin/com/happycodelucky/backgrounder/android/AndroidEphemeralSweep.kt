package com.happycodelucky.backgrounder.android

import androidx.work.WorkManager
import androidx.work.await
import com.happycodelucky.backgrounder.EphemeralRegistry
import com.happycodelucky.backgrounder.MonitorEvent
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.SkipReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

/** Sweep by UUID so concurrent durable replacements are safe. Old untagged records use the legacy mirror once. */
internal class AndroidEphemeralSweep(
    private val provider: () -> WorkManager,
    private val legacy: EphemeralRegistry,
    private val emitter: MonitorEventEmitter,
    private val scope: CoroutineScope,
) {
    fun run() {
        scope.launch {
            val mapper = AndroidScheduledTaskMapper
            val ids = legacy.snapshot()
            try {
                val manager = provider()
                val work = manager.getWorkInfosByTagFlow(mapper.BACKGROUNDER_TAG).first()
                for (info in work) {
                    if (info.state.isFinished || mapper.sessionTag in info.tags) continue
                    val task = mapper.toScheduledTask(info, ids) ?: continue
                    if (!task.ephemeral) continue
                    manager.cancelWorkById(info.id).await()
                    emitter.emit(MonitorEvent.Skipped(task.taskId, Clock.System.now(), SkipReason.EphemeralExpired))
                }
                legacy.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emitter.emit(MonitorEvent.LibraryError("backgrounder.sweep", Clock.System.now(), "Ephemeral sweep failed", e))
            }
        }
    }
}
