# The `ephemeral` flag

## What it solves

A persisted background job can fire **before your app's init is finished** — especially on Android, where `JobScheduler` may dispatch a worker as soon as constraints are satisfied, including during the brief window between the OS launching your process and `Application.onCreate` finishing.

Without protection, the worker tries to resolve dependencies against a half-initialised app graph, or worse, runs with stale state from a previous version of the app schema. Either is a foot-gun.

`WorkRequest.ephemeral = true` declares: *this work must be re-scheduled by app code after init; do not run it from a state I didn't deliberately put it in.*

## Contract

An ephemeral request belongs to the process that submitted it. Schedule it again once your app is ready. Use `Replace` when the same task ID might still be queued from a previous launch.

| Platform | What happens on relaunch |
| --- | --- |
| Android | Each new request carries a process tag. The worker refuses stale ephemeral work even before startup cleanup runs. At startup the library asynchronously cancels expired requests by UUID. Older untagged requests use the legacy marker for cleanup. |
| iOS | Before registering handlers, startup removes old ephemeral records whose submission identity still matches. A replacement scheduled before startup survives. |
| macOS and JVM | All schedules disappear with the process. No persistent cleanup runs. |

On Android and iOS, durable requests remain subject to the platform's normal [scheduling guarantees](guarantees.md). Setting `ephemeral = false` on a replacement removes the previous request's ephemeral policy.

## When to use it

- Worker depends on app state initialised after `Application.onCreate` (typical: anything resolved through your DI graph that itself requires initialised dependencies).
- Worker reads from a database whose schema may have changed across app updates and you'd rather have user code re-schedule with the migrated state.
- Worker uses input data whose interpretation has changed across app versions.

When **not** to use it: workers that are genuinely self-contained (e.g. POSTing a queued event payload to a server) — those should survive process death and reboot, and `ephemeral = false` is the right default.

```kotlin
backgrounder.schedule(
    WorkRequest.OneTime(
        taskId = SyncWorker.ID,
        ephemeral = true,         // re-scheduled after init each cold start
    ),
)
```
