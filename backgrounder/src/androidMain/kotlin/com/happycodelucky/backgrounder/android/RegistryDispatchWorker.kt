package com.happycodelucky.backgrounder.android

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import co.touchlab.kermit.Logger
import com.happycodelucky.backgrounder.MonitorEvent
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.NetworkRequirement
import com.happycodelucky.backgrounder.PlatformCapabilities
import com.happycodelucky.backgrounder.SkipReason
import com.happycodelucky.backgrounder.WorkResult
import com.happycodelucky.backgrounder.WorkerAttempt
import com.happycodelucky.backgrounder.WorkerContext
import com.happycodelucky.backgrounder.WorkerRegistry
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import androidx.work.ListenableWorker.Result as AndroidResult

/** WorkManager owns constraints and retry timing. The shared attempt owns factory and worker outcomes. */
internal class RegistryDispatchWorker(
    context: Context,
    params: WorkerParameters,
    private val registry: WorkerRegistry,
    private val emitter: MonitorEventEmitter,
    private val workManagerProvider: () -> WorkManager,
) : CoroutineWorker(context, params) {
    private val log = Logger.withTag("Backgrounder")

    override suspend fun doWork(): AndroidResult {
        val taskId =
            AndroidWorkInputMapper.readTaskId(inputData) ?: run {
                log.e { "RegistryDispatchWorker fired without a task id in inputData" }
                return AndroidResult.failure()
            }

        return withContext(CoroutineName("Backgrounder/$taskId")) {
            if (AndroidWorkInputMapper.readEphemeral(inputData) && AndroidScheduledTaskMapper.sessionTag !in tags) {
                emitter.emit(MonitorEvent.Skipped(taskId, Clock.System.now(), SkipReason.EphemeralExpired))
                return@withContext terminalFailure()
            }
            val input =
                try {
                    AndroidWorkInputMapper.readInput(inputData)
                } catch (e: IllegalArgumentException) {
                    emitter.emit(MonitorEvent.LibraryError(taskId, Clock.System.now(), "Invalid WorkInput", e))
                    return@withContext terminalFailure()
                }
            val attempt = runAttemptCount
            val maxAttempts = AndroidWorkInputMapper.readMaxAttempts(inputData)
            val context = WorkerContext(taskId, attempt, input, PlatformCapabilities(10.minutes, true))
            val outcome =
                WorkerAttempt(registry, emitter).runOutcome(
                    context,
                    NetworkRequirement.None,
                    maxAttempts,
                    null,
                )
            when (outcome) {
                WorkerAttempt.Outcome.NotRegistered -> {
                    // Only cancel a periodic once startup registration has finished; an early
                    // WorkManager dispatch before start() must retry rather than kill the schedule.
                    if (registry.isSealed()) {
                        terminalFailure()
                    } else {
                        AndroidResult.retry()
                    }
                }

                WorkerAttempt.Outcome.FactoryDeclined -> {
                    AndroidResult.failure()
                }

                WorkerAttempt.Outcome.FactoryThrew -> {
                    if (attempt + 1 < maxAttempts) {
                        AndroidResult.retry()
                    } else {
                        AndroidResult.failure()
                    }
                }

                is WorkerAttempt.Outcome.Completed -> {
                    when (outcome.result) {
                        WorkResult.Success -> {
                            AndroidResult.success()
                        }

                        is WorkResult.Failure -> {
                            AndroidResult.failure()
                        }

                        WorkResult.Retry -> {
                            emitter.emit(
                                MonitorEvent.RetryScheduled(taskId, Clock.System.now(), attempt + 1, Duration.ZERO, null),
                            )
                            AndroidResult.retry()
                        }
                    }
                }
            }
        }
    }

    private fun terminalFailure(): AndroidResult {
        // WorkManager repeats periodic requests even after Result.failure().
        if (AndroidScheduledTaskMapper.KIND_PERIODIC_TAG in tags) workManagerProvider().cancelWorkById(id)
        return AndroidResult.failure()
    }
}
