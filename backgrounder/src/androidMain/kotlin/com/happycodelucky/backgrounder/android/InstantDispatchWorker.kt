package com.happycodelucky.backgrounder.android

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import co.touchlab.kermit.Logger
import com.happycodelucky.backgrounder.PendingInstantCalls
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import androidx.work.ListenableWorker.Result as AndroidResult

/** Executes an in-process lambda only for the WorkRequest that published it. */
internal class InstantDispatchWorker(
    context: Context,
    params: WorkerParameters,
    private val pending: PendingInstantCalls,
) : CoroutineWorker(context, params) {
    private val log = Logger.withTag("Backgrounder/InstantWorker")

    override suspend fun doWork(): AndroidResult {
        val taskId =
            AndroidWorkInputMapper.readTaskId(inputData) ?: run {
                log.e { "InstantDispatchWorker fired without a task id in inputData" }
                return AndroidResult.failure()
            }

        return if (dispatchInstant(pending, taskId, id)) AndroidResult.success() else AndroidResult.failure()
    }
}

internal suspend fun dispatchInstant(
    pending: PendingInstantCalls,
    taskId: String,
    id: UUID,
): Boolean {
    val entry = pending.claim(taskId, id, currentCoroutineContext().job) ?: return true
    return try {
        currentCoroutineContext().ensureActive()
        entry.deferred.complete(entry.task())
        true
    } catch (e: CancellationException) {
        entry.deferred.cancel(e)
        throw e
    } catch (t: Throwable) {
        entry.deferred.completeExceptionally(t)
        false
    }
}
