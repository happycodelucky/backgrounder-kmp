# Test workers

## Unit-testing the worker itself

A `BackgroundWorker` is just a class with one `suspend fun`. Test it like any other suspending function:

```kotlin
import com.happycodelucky.backgrounder.PlatformCapabilities
import com.happycodelucky.backgrounder.WorkInput
import com.happycodelucky.backgrounder.WorkResult
import com.happycodelucky.backgrounder.WorkerContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

class SyncWorkerTest {
    @Test
    fun successfulSyncReturnsSuccess() = runTest {
        val repo = FakeRepository(syncSucceeds = true)
        val worker = SyncWorker(repo)

        val ctx = WorkerContext(
            taskId = SyncWorker.ID,
            attempt = 0,
            input = WorkInput.empty(),
            capabilities = PlatformCapabilities(
                maxExecutionTime = 10.minutes,
                cancelsInFlight = true,
            ),
        )

        assertEquals(WorkResult.Success, worker.execute(ctx))
    }
}
```

`runTest` from `kotlinx-coroutines-test` runs the suspending body with virtual time, so anything the worker `delay`s skips instantly.

## Asserting against scheduling logic

Add `com.happycodelucky.backgrounder:backgrounder-testing` to `commonTest` at the same version as the core library. Inject the isolated manager into your application code. The recorder keeps one pending request per ID and never submits work to the OS.

```kotlin
import com.happycodelucky.backgrounder.WorkRequest
import com.happycodelucky.backgrounder.testing.withFakeBackgroundTaskManager
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ScheduleTest {
    @Test
    fun recordsSync() = runTest {
        withFakeBackgroundTaskManager { fake ->
            fake.manager.schedule(WorkRequest.OneTime("sync"))
            assertEquals("sync", fake.requests.single().taskId)
        }
    }
}
```

The helper closes the manager after the block. Use `testWorkerContext("sync")` to test a worker with default input and capabilities.

## Testing on Android with `WorkManagerTestInitHelper`

The `androidx.work:work-testing` library provides `WorkManagerTestInitHelper` for end-to-end testing on the Android JVM (Robolectric required). Backgrounder's own Android tests use it; see the [`WorkManagerIntegrationTest`](https://github.com/happycodelucky/backgrounder-kmp/blob/main/backgrounder/src/androidHostTest/kotlin/com/happycodelucky/backgrounder/android/WorkManagerIntegrationTest.kt) for a worked example.

## Testing on iOS

`BGTaskScheduler` doesn't fire automatically in the iOS Simulator. Drive it from LLDB while paused at a breakpoint:

```
(lldb) e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateLaunchForTaskWithIdentifier:@"dev.example.app.sync"]
(lldb) e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateExpirationForTaskWithIdentifier:@"dev.example.app.sync"]
```

The simulate-launch hook is private (the leading underscore is intentional) and only available on Simulator builds. On device, you wait for the system to dispatch — which can take hours.
