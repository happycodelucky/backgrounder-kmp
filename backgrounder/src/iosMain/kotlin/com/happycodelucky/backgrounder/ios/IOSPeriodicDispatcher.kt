package com.happycodelucky.backgrounder.ios

import com.happycodelucky.backgrounder.EphemeralRegistry
import com.happycodelucky.backgrounder.MonitorEvent
import com.happycodelucky.backgrounder.MonitorEventEmitter
import com.happycodelucky.backgrounder.PlatformCapabilities
import com.happycodelucky.backgrounder.ReachabilityGate
import com.happycodelucky.backgrounder.WorkResult
import com.happycodelucky.backgrounder.WorkerAttempt
import com.happycodelucky.backgrounder.WorkerContext
import com.happycodelucky.backgrounder.WorkerRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** Both feeds serialize work per id and share the same persisted deadline. */
internal class IOSPeriodicDispatcher(
    private val state: IOSStateStore,
    private val mutexes: IOSTaskMutexes,
    private val registry: WorkerRegistry,
    private val ephemeral: EphemeralRegistry,
    private val emitter: MonitorEventEmitter,
    private val gate: ReachabilityGate,
    // Injectable so tests can drive virtual time deterministically.
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val attempt = WorkerAttempt(registry, emitter, gate)

    private fun periodic(id: String) = state.read(id)?.takeIf { it.active && it.kind == IOSStateStore.Kind.Periodic }

    fun soonestUpcomingNextRun(): Long? = state.knownTaskIds().mapNotNull { periodic(it)?.nextRunEpochMs }.minOrNull()

    suspend fun dispatchDueWork(
        scope: CoroutineScope,
        capabilities: PlatformCapabilities,
    ) {
        val now = clock()
        state
            .knownTaskIds()
            .filter { (periodic(it)?.nextRunEpochMs ?: Long.MAX_VALUE) <= now }
            .map { id -> scope.launch { runOne(id, capabilities) } }
            .joinAll()
    }

    private suspend fun runOne(
        id: String,
        capabilities: PlatformCapabilities,
    ) {
        mutexes.withMutex(id) {
            val now = clock()
            val record =
                state.transaction {
                    val current = periodic(id)?.takeIf { it.nextRunEpochMs <= now } ?: return@transaction null
                    val interval = current.intervalMs
                    if (interval == null || interval <= 0) {
                        state.clear(id)
                        ephemeral.remove(id)
                        return@transaction null
                    }
                    // Advance before invoking application code. Expiration leaves a valid next deadline.
                    state.save(id, current.copy(nextRunEpochMs = now + interval, attempt = 0))
                    current
                } ?: return@withMutex
            val result =
                attempt.run(
                    WorkerContext(id, record.attempt, record.input, capabilities),
                    record.constraints.networkRequired,
                    record.backoff.maxAttempts,
                    Instant.fromEpochMilliseconds(record.nextRunEpochMs),
                )
            val event =
                state.transaction {
                    val current = periodic(id)?.takeIf { it.generation == record.generation } ?: return@transaction null
                    if (result == null) {
                        state.clear(id)
                        ephemeral.remove(id)
                    }
                    if (result != WorkResult.Retry) return@transaction null
                    val completed = clock()
                    val due = minOf(current.nextRunEpochMs, completed + record.backoff.delayFor(record.attempt).inWholeMilliseconds)
                    val next = record.attempt + 1
                    state.save(id, current.copy(nextRunEpochMs = due, attempt = next))
                    MonitorEvent.RetryScheduled(
                        id,
                        Clock.System.now(),
                        next,
                        (due - completed).coerceAtLeast(0).milliseconds,
                        Instant.fromEpochMilliseconds(due),
                    )
                }
            event?.let(emitter::emit)
        }
    }
}
