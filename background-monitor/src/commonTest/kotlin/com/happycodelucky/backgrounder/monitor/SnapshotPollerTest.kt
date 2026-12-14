package com.happycodelucky.backgrounder.monitor

import com.happycodelucky.backgrounder.PlatformDiagnostics
import com.happycodelucky.backgrounder.ScheduledTask
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class SnapshotPollerTest {
    @Test
    fun invalidPollingIntervalsFailAtConstruction() {
        for (interval in listOf(Duration.ZERO, (-1).seconds)) {
            assertFailsWith<IllegalArgumentException> { SnapshotPoller(interval, { emptyList() }, { PlatformDiagnostics.Healthy }) }
        }
    }

    @Test
    fun staleNonCancellableReadCannotOverwriteRestartedPoll() =
        runTest {
            var waiting: Continuation<List<ScheduledTask>>? = null
            val poller =
                SnapshotPoller(1.seconds, {
                    if (waiting == null) suspendCoroutine { waiting = it } else emptyList()
                }, { PlatformDiagnostics.Healthy })
            assertSame(poller.scheduled, poller.scheduled)
            poller.start(this)
            testScheduler.runCurrent()
            poller.start(this)
            testScheduler.runCurrent()
            requireNotNull(waiting).resume(
                listOf(
                    ScheduledTask("old", ScheduledTask.Kind.OneTime, ScheduledTask.State.Pending, null, 0, false),
                ),
            )
            testScheduler.runCurrent()
            assertEquals(emptyList(), poller.scheduled.value)
            poller.stop()
        }
}
