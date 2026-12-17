/*
 * Copyright 2026 Amazon.com, Inc. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may not use this file except in compliance with the License.
 * A copy of the License is located at
 *
 *  http://aws.amazon.com/apache2.0
 *
 * or in the "license" file accompanying this file. This file is distributed
 * on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */
package com.amplifyframework.storage.s3.client.internal.policy

import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3StallTimeout
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * One upload's progress stall watchdog (§5.19), Swift's arithmetic. Armed, it waits [interval] less its [window], at
 * most 10 s, then watches the window. The waiting part's end only opens the window; the window's end is a stall if
 * its tick comes at most 1 s late, and a later tick, such as a frozen process's, opens another window. Arming starts a
 * full interval and disarming forgets an open window, so a pause and a resume never leave a short one. Times are the
 * clock's monotonic nanoseconds; a machine owns it, on its pump.
 */
internal class StallWatchdog private constructor(
    /** How long an upload may make no progress, in nanoseconds; more than 0. */
    val interval: Long,
    deadline: Long?,
    observing: Boolean
) {
    constructor(interval: Long) : this(interval, null, false) {
        require(interval > 0) { "A stall interval is more than 0 ns." }
    }

    /** When it decides next; null while disarmed. */
    var deadline: Long? = deadline
        private set

    /** Whether the observation window is open. */
    var isObserving: Boolean = observing
        private set

    /** The interval's last part, which it watches: at most [MAXIMUM_WINDOW]. */
    val window: Long
        get() = minOf(interval, MAXIMUM_WINDOW)

    /** Starts a full interval at [now]: when a data request starts or resumes, and on progress. */
    fun arm(now: Long) {
        val waiting = interval - window
        isObserving = waiting == 0L
        deadline = now.plusSaturating(if (isObserving) window else waiting)
    }

    /** Stops watching, forgetting an open window: when the upload pauses, backs off, waits or ends. */
    fun disarm() {
        deadline = null
        isObserving = false
    }

    /** Decides at [now], a tick's time, whether the upload stalled; a stall disarms it. */
    fun check(now: Long): Boolean {
        val due = deadline ?: return false
        if (now < due) return false
        if (!isObserving || now - due > LATE_TOLERANCE) {
            isObserving = true
            deadline = now.plusSaturating(window)
            return false
        }
        disarm()
        return true
    }

    /** A copy that shares nothing with this one, for a machine's `deepCopy`. */
    fun copy(): StallWatchdog = StallWatchdog(interval, deadline, isObserving)

    /** The error an upload this watchdog stalled fails with. */
    fun stalled(): AmplifyS3TransferException = stallError(interval)

    companion object {
        /** The longest observation window: 10 s. */
        const val MAXIMUM_WINDOW = 10_000_000_000L

        /** How late a window's tick may come and still be a stall: 1 s. */
        const val LATE_TOLERANCE = 1_000_000_000L

        // Below this a timeout is named to the nanosecond, so a valid one never reads "0 seconds".
        private const val HALF_A_MILLISECOND = 500_000L

        /** A watchdog for [timeout], or null for none: [S3StallTimeout.Disabled], or an interval that isn't valid. */
        fun of(timeout: S3StallTimeout): StallWatchdog? = when (timeout) {
            S3StallTimeout.Disabled -> null
            is S3StallTimeout.Interval -> timeout.duration.takeIf { it.isPositive() && it.isFinite() }
                ?.let { StallWatchdog(it.deadlineNanos.coerceAtLeast(1)) }
        }

        /**
         * An upload's watchdog (D15): its own timeout, the record's after a relaunch, else its client's; null inherits
         * the client's, and [S3StallTimeout.Disabled] builds none.
         */
        fun resolve(upload: S3StallTimeout?, client: S3StallTimeout): StallWatchdog? = of(upload ?: client)

        /** The error of an upload that made no progress for [interval] nanoseconds; no key, no path. */
        fun stallError(interval: Long) = AmplifyS3TransferException(
            "The upload made no progress for ${describe(interval)}, so it was stopped.",
            "Check the network connection, then upload again. progressStallTimeout sets how long an upload may go " +
                "without progress."
        )

        /** "1 second", "0.25 seconds" or "90 seconds": to the millisecond, below half a millisecond to the nanosecond. */
        internal fun describe(nanos: Long): String {
            val exact = BigDecimal.valueOf(nanos, 9)
            val shown = if (nanos < HALF_A_MILLISECOND) exact else exact.setScale(3, RoundingMode.HALF_UP)
            val number = shown.stripTrailingZeros().toPlainString()
            return if (number == "1") "1 second" else "$number seconds"
        }
    }
}
