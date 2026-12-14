package com.happycodelucky.backgrounder

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Converts between Swift time intervals and the opaque duration values used by the Objective-C bridge. */
public object BackgrounderTime {
    /** Converts seconds to a Kotlin duration. Throws [IllegalArgumentException] for NaN. */
    @Throws(IllegalArgumentException::class)
    public fun duration(seconds: Double): Duration = seconds.seconds

    /** Converts a Kotlin duration to seconds, including fractional seconds. */
    public fun seconds(duration: Duration): Double = duration.toDouble(kotlin.time.DurationUnit.SECONDS)
}
