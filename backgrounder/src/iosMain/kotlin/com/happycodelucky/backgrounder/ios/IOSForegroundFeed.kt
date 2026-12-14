// ExperimentalForeignApi: required for cinterop FFI types (NSNotificationCenter,
// UIApplication, NSNotification, UIBackgroundTaskIdentifier, etc.). Stable in
// practice across multiple Kotlin releases.
//
// CLAUDE.md §1 says the shared module is "headless... not UI." This file is
// the deliberate exception: it observes `UIApplication` *lifecycle*
// (foreground/background transitions) and reserves a slice of OS-granted
// background runway via `beginBackgroundTaskWithName:`. Neither is UI
// rendering; both are app-lifecycle concerns that the dispatcher needs to
// react to. The rule's intent — keep UI framework dependencies (UIKit views,
// SwiftUI, AppKit views) out of headless logic — isn't violated. If a future
// reader sees `import platform.UIKit.*` in iosMain and wonders, this comment
// is the why.
@file:OptIn(ExperimentalForeignApi::class)

package com.happycodelucky.backgrounder.ios

import co.touchlab.kermit.Logger
import com.happycodelucky.backgrounder.PlatformCapabilities
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.darwin.NSObjectProtocol
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.toDuration

internal class IOSForegroundFeed(
    private val dispatcher: IOSPeriodicDispatcher,
    // Injectable so tests can drive virtual time. Production reads wall-clock.
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val log = Logger.withTag("Backgrounder/iOS/ForegroundFeed")

    private val scope: CoroutineScope =
        CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineName("Backgrounder.iOS.ForegroundFeed"),
        )

    private val kickChannel = Channel<Unit>(capacity = Channel.CONFLATED)

    private val capabilities = PlatformCapabilities(maxExecutionTime = Duration.INFINITE, cancelsInFlight = true)

    // Observer handles from NSNotificationCenter.addObserverForName(...).
    // Held for the lifetime of the feed so removeObserver can untie them on
    // shutdown. Marked atomic so start()/shutdown() can sequence cleanly even
    // if invoked from different threads (defensive — both should run on the
    // main thread today).
    private val foregroundObserver = atomic<NSObjectProtocol?>(null)
    private val backgroundObserver = atomic<NSObjectProtocol?>(null)

    // The currently-running loop job. null when backgrounded. Replaced
    // atomically when the foreground observer launches a new loop.
    private val loopJob = atomic<Job?>(null)

    private val started = atomic(false)

    fun start() {
        if (!started.compareAndSet(expect = false, update = true)) {
            log.d { "start: already started; ignoring" }
            return
        }
        val center = NSNotificationCenter.defaultCenter

        foregroundObserver.value =
            center.addObserverForName(
                name = UIApplicationDidBecomeActiveNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ ->
                log.d { "foreground notification: launching loop" }
                launchLoop()
            }

        backgroundObserver.value =
            center.addObserverForName(
                name = UIApplicationDidEnterBackgroundNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ ->
                log.d { "background notification: cancelling loop" }
                loopJob.getAndSet(null)?.cancel(CancellationException("app backgrounded"))
            }

        // If we're already foregrounded at start time (the typical case when
        // start() is called from application:didFinishLaunchingWithOptions:),
        // launch the loop right away instead of waiting for the next
        // foreground transition.
        scope.launch(Dispatchers.Main.immediate) {
            if (UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive) launchLoop()
        }
    }

    fun kick() {
        // Conflated channel: trySend either delivers or replaces a pending
        // sentinel. Either way the loop's `select` will observe it.
        kickChannel.trySend(Unit)
    }

    fun shutdown() {
        if (!started.compareAndSet(expect = true, update = false)) {
            log.d { "shutdown: not started; ignoring" }
            return
        }
        val center = NSNotificationCenter.defaultCenter
        foregroundObserver.getAndSet(null)?.let { center.removeObserver(it) }
        backgroundObserver.getAndSet(null)?.let { center.removeObserver(it) }
        log.i { "shutdown: cancelling foreground feed scope" }
        scope.cancel(CancellationException("IOSForegroundFeed.shutdown"))
    }

    private fun launchLoop() {
        // Replace any existing loop atomically: getAndSet wins the slot first,
        // then the displaced loop (if alive) is cancelled. The read-check-write
        // version of this raced with itself when start() was called off the
        // main thread, leaking an uncancellable loop. LAZY start keeps the new
        // loop from dispatching while the old one is still being retired.
        val job = scope.launch(start = CoroutineStart.LAZY) { runLoop() }
        val previous = loopJob.getAndSet(job)
        if (previous?.isActive == true) {
            log.w { "launchLoop: previous loop still active; cancelling" }
            previous.cancel(CancellationException("loop replaced"))
        }
        job.start()
    }

    private suspend fun runLoop() {
        log.d { "loop: started" }
        try {
            while (true) {
                val soonest = dispatcher.soonestUpcomingNextRun()
                val now = clock()
                val delayMs = soonest?.let { (it - now).coerceAtLeast(0L) }
                // If no active periodics, sleep indefinitely until either
                // a kick (someone scheduled one) or cancellation.
                val dispatched =
                    if (delayMs == null) {
                        log.d { "loop: no active periodics; awaiting kick" }
                        select {
                            kickChannel.onReceive { false }
                        }
                    } else if (delayMs == 0L) {
                        // Already due — dispatch without sleeping.
                        true
                    } else {
                        log.d { "loop: sleeping ${delayMs}ms until next due (or kick)" }
                        // Race a kick against the deadline. withTimeoutOrNull returns null on
                        // timeout (-> dispatch), or false if the channel delivers first (-> recompute).
                        withTimeoutOrNull(delayMs.toDuration(DurationUnit.MILLISECONDS)) {
                            kickChannel.receive()
                            false
                        } ?: true
                    }
                if (dispatched) {
                    // Backgrounding stops future polling. The feed owns work already under UIKit protection.
                    val dispatch =
                        scope.launch(start = CoroutineStart.LAZY) {
                            dispatcher.dispatchDueWork(this, capabilities)
                        }
                    BackgroundGrant().protect("Backgrounder.iOS.ForegroundFeed.dispatch", dispatch)
                    dispatch.start()
                    dispatch.join()
                }
                // Loop iteration: kick wakes us early to recompute soonest;
                // timeout wakes us at the right moment to dispatch.
            }
        } catch (e: CancellationException) {
            log.d { "loop: cancelled (${e.message})" }
            throw e
        } finally {
            log.d { "loop: exited" }
        }
    }
}
