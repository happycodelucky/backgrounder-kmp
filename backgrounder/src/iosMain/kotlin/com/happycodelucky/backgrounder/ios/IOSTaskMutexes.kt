package com.happycodelucky.backgrounder.ios

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Waiters retain the same cell even when a concurrent cancel removes the persisted record. */
internal class IOSTaskMutexes {
    private class Cell(val mutex: Mutex = Mutex(), var references: Int = 0)

    // MUST NOT call suspend functions inside this block
    private val lock = SynchronizedObject()
    private val cells = mutableMapOf<String, Cell>()

    suspend fun <T> withMutex(
        taskId: String,
        block: suspend () -> T,
    ): T {
        val cell = synchronized(lock) { cells.getOrPut(taskId) { Cell() }.also { it.references++ } }
        try {
            return cell.mutex.withLock { block() }
        } finally {
            synchronized(lock) {
                if (--cell.references == 0) cells.remove(taskId)
            }
        }
    }

    internal fun trackedCount(): Int = synchronized(lock) { cells.size }
}
