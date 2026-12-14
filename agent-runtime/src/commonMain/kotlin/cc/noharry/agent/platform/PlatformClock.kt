package cc.noharry.agent.platform

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Multiplatform wall-clock and monotonic time helpers built on Kotlin 2.4 `kotlin.time`. */
object PlatformClock {
    private val monotonicOrigin: TimeMark = TimeSource.Monotonic.markNow()

    /** Wall-clock epoch time in milliseconds (replaces `System.currentTimeMillis()`). */
    fun currentTimeMillis(): Long = Clock.System.now().toEpochMilliseconds()

    /** Captures a monotonic mark for measuring elapsed durations without wall-clock jumps. */
    fun markNow(): TimeMark = TimeSource.Monotonic.markNow()

    /** Monotonic nanoseconds elapsed since process clock initialization (replaces `System.nanoTime()`). */
    fun monotonicNanos(): Long = monotonicOrigin.elapsedNow().inWholeNanoseconds

    /** Monotonic milliseconds elapsed since process clock initialization. */
    fun monotonicMillis(): Long = monotonicOrigin.elapsedNow().inWholeMilliseconds

    /** Elapsed monotonic duration since [mark]. */
    fun elapsedSince(mark: TimeMark): Duration = mark.elapsedNow()
}
