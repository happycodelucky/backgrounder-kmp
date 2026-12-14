package com.happycodelucky.backgrounder.android

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScheduledIdsTrackerTest {
    @Test
    fun terminalRemovalCannotDropReplacement() {
        val tracker = ScheduledIdsTracker()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        assertFalse(tracker.contains("sync"))
        assertFalse(tracker.accept("sync", first))
        assertTrue(tracker.contains("sync"))
        assertTrue(tracker.accept("sync", second))
        tracker.finish("sync", first)
        assertTrue(tracker.contains("sync"))
        assertTrue(tracker.removeIfPresent("sync"))
        assertFalse(tracker.contains("sync"))
        assertFalse(tracker.removeIfPresent("sync"))
        assertFalse(tracker.accept("sync", first))
        tracker.finish("sync", first)
        assertTrue(tracker.drain().isEmpty())
        tracker.accept("sync", first)
        tracker.accept("second", second)
        assertEquals(setOf("sync", "second"), tracker.drain())
        assertTrue(tracker.drain().isEmpty())
    }
}
