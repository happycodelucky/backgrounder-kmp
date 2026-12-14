package com.happycodelucky.backgrounder

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.time.Clock
import kotlin.time.Instant

/** Shared execution policy. A missing or broken factory never consumes a retry. */
internal class WorkerAttempt(
    private val registry: WorkerRegistry,
    private val emitter: MonitorEventEmitter,
    private val gate: ReachabilityGate? = null,
    private val clock: Clock = Clock.System,
) {
    internal sealed interface Outcome {
        data class Completed(
            val result: WorkResult,
        ) : Outcome

        data object NotRegistered : Outcome

        data object FactoryDeclined : Outcome

        data object FactoryThrew : Outcome
    }

    /** A null result means no worker could be built. No attempt started. */
    suspend fun run(
        context: WorkerContext,
        network: NetworkRequirement,
        maxAttempts: Int,
        expectedAt: Instant?,
    ): WorkResult? = (runOutcome(context, network, maxAttempts, expectedAt) as? Outcome.Completed)?.result

    suspend fun runOutcome(
        context: WorkerContext,
        network: NetworkRequirement,
        maxAttempts: Int,
        expectedAt: Instant?,
    ): Outcome {
        currentCoroutineContext().ensureActive()
        val id = context.taskId
        val index = context.attempt
        val worker =
            try {
                registry.create(id)
            } catch (e: WorkerRegistry.NoFactoryRegisteredException) {
                emitter.emit(MonitorEvent.Skipped(id, clock.now(), SkipReason.NotRegistered))
                return Outcome.NotRegistered
            } catch (e: WorkerRegistry.FactoryDeclinedException) {
                emitter.emit(MonitorEvent.Skipped(id, clock.now(), SkipReason.FactoryDeclined))
                return Outcome.FactoryDeclined
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emitter.emit(MonitorEvent.AttemptFailed(id, clock.now(), index, AttemptFailureReason.FactoryThrew(e)))
                return Outcome.FactoryThrew
            }

        val start = clock.now()
        emitter.emit(MonitorEvent.WorkStarted(id, start, index, expectedAt))
        val wait = gate?.awaitReachable(network, context.capabilities.maxExecutionTime)
        val raw =
            if (wait is ReachabilityGate.GateResult.TimedOut) {
                val reason = DeferralReason.ReachabilityTimeout(network, wait.waited)
                emitter.emit(MonitorEvent.AttemptDeferred(id, clock.now(), index, reason))
                WorkResult.Retry
            } else {
                try {
                    currentCoroutineContext().ensureActive()
                    worker.execute(context)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emitter.emit(MonitorEvent.AttemptFailed(id, clock.now(), index, AttemptFailureReason.WorkerThrew(e)))
                    WorkResult.Retry
                }
            }
        val result =
            if (raw == WorkResult.Retry && index >= maxAttempts - 1) {
                WorkResult.Failure("Maximum attempts reached ($maxAttempts)")
            } else {
                raw
            }
        val end = clock.now()
        emitter.emit(MonitorEvent.WorkCompleted(id, end, index, result, end - start))
        return Outcome.Completed(result)
    }
}
