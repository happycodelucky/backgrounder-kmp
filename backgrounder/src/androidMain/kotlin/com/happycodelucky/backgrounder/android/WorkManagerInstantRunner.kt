package com.happycodelucky.backgrounder.android

import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import com.happycodelucky.backgrounder.InstantRunner
import com.happycodelucky.backgrounder.PendingInstantCalls
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/** Instant work has no persistent unique name. Its UUID is the only cancellation and claim key. */
internal class InstantSubmission(
    val id: UUID,
    val submitAndObserve: suspend () -> WorkInfo.State?,
    val cancel: () -> Unit,
)

internal class WorkManagerInstantRunner(
    private val pending: PendingInstantCalls,
    private val prepare: (String) -> InstantSubmission,
) : InstantRunner {
    constructor(provider: () -> WorkManager, pending: PendingInstantCalls) : this(pending, { taskId ->
        val manager = provider()
        val request =
            OneTimeWorkRequestBuilder<InstantDispatchWorker>()
                .setInputData(AndroidWorkInputMapper.toInstantData(taskId))
                .build()
        InstantSubmission(
            request.id,
            {
                manager.enqueue(request).await()
                manager.getWorkInfoByIdFlow(request.id).first { it == null || it.state.isFinished }?.state
            },
            { manager.cancelWorkById(request.id) },
        )
    })

    override suspend fun <R> run(
        taskId: String,
        task: suspend () -> R,
    ): R =
        coroutineScope {
            val submission = prepare(taskId)
            val entry = PendingInstantCalls.Entry(taskId, task, CompletableDeferred())
            entry.platformHandle = submission.id
            pending.put(entry)?.let(::cancel)
            val observer =
                launch {
                    try {
                        val state = if (entry.deferred.isActive) submission.submitAndObserve() else null
                        // A worker normally resolves its deferred before WorkManager sees the result.
                        if (entry.deferred.isActive) {
                            when (state) {
                                WorkInfo.State.CANCELLED -> {
                                    cancel(entry)
                                }

                                else -> {
                                    val detail = state?.name ?: "MISSING"
                                    val error =
                                        IllegalStateException(
                                            "WorkManager finished instant request '$taskId' ($detail) " +
                                                "without running the task; verify BackgroundTaskManager." +
                                                "androidWorkerFactory() is installed in WorkManager.Configuration.",
                                        )
                                    entry.deferred.completeExceptionally(error)
                                    entry.job?.cancel(CancellationException(error.message, error))
                                }
                            }
                        }
                    } catch (e: Exception) {
                        entry.deferred.completeExceptionally(e)
                    }
                }
            try {
                @Suppress("UNCHECKED_CAST")
                entry.deferred.await() as R
            } finally {
                observer.cancel()
                pending.removeIfSame(taskId, entry)
                if (!entry.deferred.isCompleted || entry.deferred.isCancelled) {
                    cancel(entry)
                    runCatching { submission.cancel() }
                }
            }
        }

    private fun cancel(entry: PendingInstantCalls.Entry) {
        val reason = CancellationException("Instant call cancelled: ${entry.taskId}")
        entry.deferred.cancel(reason)
        entry.job?.cancel(reason)
    }

    override fun cancelInFlight(taskId: String): Boolean {
        cancel(pending.take(taskId) ?: return false)
        return true
    }

    fun shutdown() = pending.close().forEach(::cancel)
}
