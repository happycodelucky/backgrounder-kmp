package com.happycodelucky.backgrounder.android

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import java.util.UUID

/** Best-effort synchronous cancellation counts for requests confirmed in this process. */
internal class ScheduledIdsTracker {
    // MUST NOT call suspend functions inside this block
    private val lock = SynchronizedObject()
    private val active = mutableMapOf<String, MutableSet<UUID>>()

    fun contains(id: String): Boolean = synchronized(lock) { id in active }

    fun accept(
        id: String,
        uuid: UUID,
    ): Boolean =
        synchronized(lock) {
            val requests = active.getOrPut(id) { mutableSetOf() }
            val replaced = requests.isNotEmpty()
            requests.add(uuid)
            replaced
        }

    fun finish(
        id: String,
        uuid: UUID,
    ) = synchronized(lock) {
        val requests = active[id] ?: return@synchronized
        requests.remove(uuid)
        if (requests.isEmpty()) active.remove(id)
    }

    fun removeIfPresent(taskId: String): Boolean = synchronized(lock) { active.remove(taskId) != null }

    fun drain(): Set<String> = synchronized(lock) { active.keys.toSet().also { active.clear() } }
}
