package com.happycodelucky.backgrounder.ios

import com.happycodelucky.backgrounder.AttemptFailureReason
import com.happycodelucky.backgrounder.CompletionGuard
import com.happycodelucky.backgrounder.MonitorEvent
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.PlatformCapabilities
import com.happycodelucky.backgrounder.ReachabilityGate
import com.happycodelucky.backgrounder.WorkResult
import com.happycodelucky.backgrounder.WorkerAttempt
import com.happycodelucky.backgrounder.WorkerContext
import com.happycodelucky.backgrounder.WorkerRegistry
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import platform.BackgroundTasks.BGAppRefreshTask
import platform.BackgroundTasks.BGTask
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Claims one persisted submission and owns its OS completion through cancellation. */
internal class IOSCoroutineBridge(
    private val registry: WorkerRegistry,
    private val state: IOSStateStore,
    private val mutexes: IOSTaskMutexes,
    private val emitter: MonitorEventEmitter,
    private val gate: ReachabilityGate,
    private val applyResult: (String, IOSStateStore.Record, WorkResult?) -> Boolean,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("Backgrounder.iOS")),
) {
    private val attempt = WorkerAttempt(registry, emitter, gate)

    fun handle(
        task: BGTask,
        taskId: String,
    ) {
        dispatch(taskId, capabilitiesFor(task), { task.setExpirationHandler(it) }, { task.setTaskCompletedWithSuccess(it) })
    }

    internal fun dispatch(
        taskId: String,
        capabilities: PlatformCapabilities,
        onExpiration: (() -> Unit) -> Unit,
        complete: (Boolean) -> Unit,
    ) {
        val record = state.claim(taskId)
        if (record == null) {
            complete(false)
            return
        }
        val guard = CompletionGuard()
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                mutexes.withMutex(taskId) {
                    if (state.read(taskId) != record) return@withMutex
                    val result =
                        attempt.run(
                            WorkerContext(taskId, record.attempt, record.input, capabilities),
                            record.constraints.networkRequired,
                            record.backoff.maxAttempts,
                            Instant.fromEpochMilliseconds(record.nextRunEpochMs),
                        )
                    ensureActive()
                    guard.runOnce { complete(applyResult(taskId, record, result)) }
                }
            }
        job.invokeOnCompletion {
            state.release(record)
            guard.runOnce {
                applyResult(taskId, record, null)
                complete(false)
            }
        }
        onExpiration {
            guard.runOnce {
                job.cancel(CancellationException("BGTask expired"))
                applyResult(taskId, record, null)
                complete(false)
                emitter.emit(MonitorEvent.AttemptFailed(taskId, Clock.System.now(), record.attempt, AttemptFailureReason.ExpiredByOS))
            }
        }
        job.start()
    }

    fun shutdown() {
        scope.cancel(CancellationException("IOSCoroutineBridge.shutdown"))
    }

    private fun capabilitiesFor(task: BGTask): PlatformCapabilities =
        when (task) {
            // BGAppRefreshTask gets ~30 seconds. Other BGTask subclasses (BGProcessingTask)
            // get "several minutes" — we report a conservative 5-minute hint.
            is BGAppRefreshTask -> {
                PlatformCapabilities(
                    maxExecutionTime = 30.seconds,
                    cancelsInFlight = false,
                )
            }

            else -> {
                PlatformCapabilities(
                    maxExecutionTime = 5.minutes,
                    cancelsInFlight = false,
                )
            }
        }
}
