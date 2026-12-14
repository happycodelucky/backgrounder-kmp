package com.happycodelucky.backgrounder.monitor

import com.happycodelucky.backgrounder.MonitorEvent
import com.happycodelucky.backgrounder.WorkRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// Virtual time drives the actual production collector without waiting for a test-only subscription.
@OptIn(ExperimentalCoroutinesApi::class)
class MonitorAttachTest {
    private val taskId = "com.example.task"

    private fun event(now: Instant = Instant.fromEpochMilliseconds(0)): MonitorEvent =
        MonitorEvent.Scheduled(
            taskId = taskId,
            at = now,
            request = WorkRequest.OneTime(taskId = taskId, initialDelay = 0.seconds),
        )

    @Test
    fun attached_monitor_receives_events() =
        runTest {
            val source = newSource()
            val monitor = RecordingMonitor()
            val attached = subscribe(this, source, monitor)

            source.tryEmit(event())
            source.tryEmit(event())
            testScheduler.advanceUntilIdle()

            assertEquals(2, monitor.received.size)
            assertTrue(attached.isActive)
            attached.detach()
        }

    @Test
    fun detach_stops_further_delivery() =
        runTest {
            val source = newSource()
            val monitor = RecordingMonitor()
            val attached = subscribe(this, source, monitor)

            source.tryEmit(event())
            testScheduler.advanceUntilIdle()
            attached.detach()
            testScheduler.advanceUntilIdle()
            source.tryEmit(event())
            testScheduler.advanceUntilIdle()

            assertEquals(1, monitor.received.size)
            assertTrue(!attached.isActive)
        }

    @Test
    fun multiple_monitors_each_see_every_event() =
        runTest {
            val source = newSource()
            val m1 = RecordingMonitor()
            val m2 = RecordingMonitor()
            val a1 = subscribe(this, source, m1)
            val a2 = subscribe(this, source, m2)

            source.tryEmit(event())
            testScheduler.advanceUntilIdle()
            source.tryEmit(event())
            testScheduler.advanceUntilIdle()

            assertEquals(2, m1.received.size)
            assertEquals(2, m2.received.size)
            a1.detach()
            a2.detach()
        }

    @Test
    fun detach_is_idempotent() =
        runTest {
            val source = newSource()
            val attached = subscribe(this, source, RecordingMonitor())
            attached.detach()
            attached.detach() // must not throw
            assertTrue(!attached.isActive)
        }

    @Test
    fun isActive_flips_false_after_detach() =
        runTest {
            val source = newSource()
            val attached = subscribe(this, source, RecordingMonitor())
            assertTrue(attached.isActive)
            attached.detach()
            testScheduler.advanceUntilIdle()
            assertTrue(!attached.isActive)
        }

    @Test
    fun listenerFailureDoesNotLoseTheNextEvent() =
        runTest {
            val source = newSource()
            var calls = 0
            val handle =
                subscribe(
                    this,
                    source,
                    Monitor {
                        calls++
                        if (calls == 1) error("listener failed")
                    },
                )
            source.tryEmit(event())
            source.tryEmit(event())
            testScheduler.runCurrent()
            assertEquals(2, calls)
            handle.close()
            assertTrue(!handle.isActive)
        }

    private fun newSource(): MutableSharedFlow<MonitorEvent> =
        MutableSharedFlow(
            replay = 0,
            extraBufferCapacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    private class RecordingMonitor : Monitor {
        val received: MutableList<MonitorEvent> = mutableListOf()

        override suspend fun onEvent(event: MonitorEvent) {
            received.add(event)
        }
    }
}
