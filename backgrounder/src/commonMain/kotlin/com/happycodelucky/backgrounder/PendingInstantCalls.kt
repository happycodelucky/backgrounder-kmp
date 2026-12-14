package com.happycodelucky.backgrounder

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job

/** An entry stays cancellable through execution. Android claims the exact WorkManager request once. */
internal class PendingInstantCalls {
    /**
     * One in-flight `runNow` invocation. Entries are unique per task id; the
     * type-erased `Any` payload of [deferred] is safe because each entry is
     * created and consumed inside a single generic `runNow<R>` call frame —
     * the `R` type is never lost across boundaries.
     */
    internal class Entry(
        val taskId: String,
        val task: suspend () -> Any?,
        val deferred: CompletableDeferred<Any?>,
    ) {
        // `kotlinx.atomicfu.atomic` rather than `@Volatile`: the JVM @Volatile
        // annotation does not exist on Kotlin/Native, and CLAUDE.md §3 forbids
        // volatile across the codebase. atomicfu lowers to the right primitive
        // on each target.
        private val jobRef = atomic<Job?>(null)
        private val platformHandleRef = atomic<Any?>(null)

        /**
         * The platform-side job that runs [task]. Set by the platform handler
         * once it has launched the worker. Used by `cancelInFlight`-style
         * paths to interrupt an executing lambda.
         *
         * Non-`null` only between platform-handler-launch and lambda-completion.
         */
        var job: Job?
            get() = jobRef.value
            set(value) {
                jobRef.value = value
            }

        /**
         * Optional platform handle for cancelling the OS-level request
         * (Android: `WorkManager` `workId` as `String`; iOS: the
         * `BGTaskRequest` identifier; macOS: nothing). Stored opaquely so the
         * platform layer can carry whatever it needs without leaking platform
         * types into [PendingInstantCalls].
         */
        var platformHandle: Any?
            get() = platformHandleRef.value
            set(value) {
                platformHandleRef.value = value
            }
    }

    // MUST NOT call suspend functions inside this block — see CLAUDE.md §3.
    private val lock = SynchronizedObject()
    private val slots: MutableMap<String, Entry> = mutableMapOf()
    private var closed = false

    fun claim(
        id: String,
        handle: Any,
        job: Job,
    ): Entry? =
        synchronized(lock) {
            slots[id]?.takeIf { it.platformHandle == handle && it.job == null && it.deferred.isActive }?.also { it.job = job }
        }

    fun close(): List<Entry> =
        synchronized(lock) {
            closed = true
            slots.values.toList().also { slots.clear() }
        }

    /**
     * Insert [entry] for `entry.taskId`, returning any prior entry that was
     * displaced. The caller is responsible for cancelling the displaced
     * entry's deferred *outside* the lock.
     */
    fun put(entry: Entry): Entry? =
        synchronized(lock) {
            check(!closed) { "BackgroundTaskManager is shut down" }
            slots.put(entry.taskId, entry)
        }

    /**
     * Remove and return the entry for [taskId], or `null` if none.
     * Used by cancellation to take ownership of cleanup.
     */
    fun take(taskId: String): Entry? =
        synchronized(lock) {
            slots.remove(taskId)
        }

    /**
     * Read the entry for [taskId] without removing it. Used by handler code
     * that wants to inspect the entry before deciding to take it.
     */
    fun peek(taskId: String): Entry? =
        synchronized(lock) {
            slots[taskId]
        }

    /**
     * Remove the entry for [taskId] iff it is the same instance as `entry`.
     * Used by `runNow`'s `try/finally` cleanup so a late-arriving
     * pre-emption-already-replaced-us entry isn't wiped by accident.
     *
     * @return `true` if the entry was removed.
     */
    fun removeIfSame(
        taskId: String,
        entry: Entry,
    ): Boolean =
        synchronized(lock) {
            if (slots[taskId] === entry) {
                slots.remove(taskId)
                true
            } else {
                false
            }
        }
}
