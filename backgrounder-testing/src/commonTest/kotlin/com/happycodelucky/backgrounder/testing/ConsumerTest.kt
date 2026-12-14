package com.happycodelucky.backgrounder.testing

import com.happycodelucky.backgrounder.ConflictPolicy
import com.happycodelucky.backgrounder.WorkInput
import com.happycodelucky.backgrounder.WorkRequest
import com.happycodelucky.backgrounder.WorkValue
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ConsumerTest {
    @Test
    fun isolatedManagersRecordRealRequests() =
        runTest {
            withFakeBackgroundTaskManager { fake ->
                val first = WorkRequest.OneTime("sync", ephemeral = true)
                val second = first.copy(ephemeral = false)
                fake.manager.schedule(first)
                fake.manager.schedule(second, ConflictPolicy.Keep)
                assertEquals(listOf(first), fake.requests)
                fake.manager.schedule(second)
                assertEquals(listOf(second), fake.requests)
                assertEquals(
                    testWorkerContext("sync").taskId,
                    fake.manager
                        .scheduled()
                        .single()
                        .taskId,
                )
                fake.manager.cancelAll()
                assertTrue(fake.requests.isEmpty())
            }
        }

    @Test
    fun inputRetainsItsValidatedSnapshot() {
        val bytes = byteArrayOf(1)
        val input = WorkInput.of("bytes" to WorkValue.BytesValue(bytes))
        val before = input.toJson()
        bytes[0] = 2
        (input["bytes"] as WorkValue.BytesValue).value[0] = 3
        (input.entries().single().value as WorkValue.BytesValue).value[0] = 4
        assertEquals(before, input.toJson())
        assertFailsWith<IllegalArgumentException> { WorkInput.of("bad" to WorkValue.DoubleValue(Double.NaN)) }
    }
}
