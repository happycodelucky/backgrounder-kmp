// ExperimentalForeignApi: required for cinterop FFI types (UIBackgroundTaskIdentifier).
// Stable in practice — UIKit interop has been part of Kotlin/Native since 1.3.
@file:OptIn(ExperimentalForeignApi::class)

package com.happycodelucky.backgrounder.ios

import kotlinx.atomicfu.atomic
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import platform.UIKit.UIApplication
import platform.UIKit.UIBackgroundTaskIdentifier
import platform.UIKit.UIBackgroundTaskInvalid
import kotlin.coroutines.cancellation.CancellationException

/** UIKit may expire a grant before the worker starts or while its cancellation cleanup is suspended. */
internal class BackgroundGrant(
    private val begin: (String, () -> Unit) -> UIBackgroundTaskIdentifier = { name, expire ->
        UIApplication.sharedApplication.beginBackgroundTaskWithName(name, expire)
    },
    private val end: (UIBackgroundTaskIdentifier) -> Unit = { UIApplication.sharedApplication.endBackgroundTask(it) },
) {
    fun protect(
        name: String,
        job: Job,
        onExpire: (CancellationException) -> Unit = { job.cancel(it) },
    ) {
        val handle = atomic(UIBackgroundTaskInvalid)
        val expired = atomic(false)

        fun release() {
            val id = handle.getAndSet(UIBackgroundTaskInvalid)
            if (id != UIBackgroundTaskInvalid) end(id)
        }
        handle.value =
            begin(name) {
                expired.value = true
                release()
                onExpire(CancellationException("UIKit background time expired"))
            }
        if (expired.value) release()
        job.invokeOnCompletion { release() }
    }
}
