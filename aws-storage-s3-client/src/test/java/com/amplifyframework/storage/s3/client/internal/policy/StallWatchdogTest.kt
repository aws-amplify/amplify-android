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
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import org.junit.Test

/** The stall watchdog's arithmetic, Swift's StallWatchdogTests ported by name, and what the run gate does to it. */
class StallWatchdogTest {
    private fun seconds(value: Long): Long = value * 1_000_000_000

    @Test
    fun `an armed watchdog opens its window then stalls`() {
        // Given: a watchdog with a 60 s interval, armed at 0 s
        val watchdog = StallWatchdog(seconds(60))
        watchdog.window shouldBe seconds(10)
        watchdog.arm(now = 0)
        watchdog.deadline shouldBe seconds(50)
        watchdog.isObserving.shouldBeFalse()

        // When / Then: nothing happens before 50 s; at 50 s the 10 s window opens; at 60 s, on time, the upload
        // stalled and the watchdog is disarmed
        watchdog.check(now = seconds(50) - 1).shouldBeFalse()
        watchdog.deadline shouldBe seconds(50)
        watchdog.check(now = seconds(50)).shouldBeFalse()
        watchdog.isObserving.shouldBeTrue()
        watchdog.deadline shouldBe seconds(60)
        watchdog.check(now = seconds(60) - 1).shouldBeFalse()
        watchdog.check(now = seconds(60)).shouldBeTrue()
        watchdog.deadline.shouldBeNull()
        watchdog.isObserving.shouldBeFalse()
    }

    @Test
    fun `a window tick more than a second late opens another window`() {
        // Given: two watchdogs whose windows end at 60 s
        val onTime = StallWatchdog(seconds(60)).apply {
            arm(now = 0)
            check(now = seconds(50))
        }
        val late = StallWatchdog(seconds(60)).apply {
            arm(now = 0)
            check(now = seconds(50))
        }

        // When / Then: the one checked exactly a second late stalled; the one checked a nanosecond more than that
        // opened another window from its tick, and stalls at that window's end
        onTime.check(now = seconds(61)).shouldBeTrue()
        late.check(now = seconds(61) + 1).shouldBeFalse()
        late.isObserving.shouldBeTrue()
        late.deadline shouldBe seconds(71) + 1
        late.check(now = seconds(71) + 1).shouldBeTrue()
    }

    @Test
    fun `a late waiting tick only opens the window`() {
        // Given: a watchdog with a 60 s interval, armed at 0 s
        val watchdog = StallWatchdog(seconds(60))
        watchdog.arm(now = 0)

        // When: its first check comes at 500 s, as a frozen process's late tick would
        val stalled = watchdog.check(now = seconds(500))

        // Then: it opens the window until 510 s rather than stalling
        stalled.shouldBeFalse()
        watchdog.isObserving.shouldBeTrue()
        watchdog.deadline shouldBe seconds(510)
    }

    @Test
    fun `a short interval is all window`() {
        // Given: watchdogs with 5 s and 10 s intervals
        listOf(5L, 10L).forEach { interval ->
            withClue("$interval s") {
                val watchdog = StallWatchdog(seconds(interval))

                // When: each is armed at 1 s
                watchdog.arm(now = seconds(1))

                // Then: each observes at once, until its interval has passed, and stalls then
                watchdog.isObserving.shouldBeTrue()
                watchdog.deadline shouldBe seconds(1 + interval)
                watchdog.check(now = seconds(1 + interval)).shouldBeTrue()
            }
        }
    }

    @Test
    fun `disarming forgets the window and arming starts a full interval`() {
        // Given: a watchdog with a 60 s interval whose window opened at 50 s
        val watchdog = StallWatchdog(seconds(60))
        watchdog.arm(now = 0)
        watchdog.check(now = seconds(50))
        watchdog.isObserving.shouldBeTrue()

        // When: it is disarmed at 55 s, as for a pause, checked, and armed again, as for a resume
        watchdog.disarm()

        // Then: disarmed it never stalls; armed again it waits until 105 s before opening another window
        watchdog.deadline.shouldBeNull()
        watchdog.isObserving.shouldBeFalse()
        watchdog.check(now = seconds(1_000)).shouldBeFalse()
        watchdog.arm(now = seconds(55))
        watchdog.isObserving.shouldBeFalse()
        watchdog.deadline shouldBe seconds(105)
    }

    @Test
    fun `progress arms a full interval again`() {
        // Given: a watchdog with a 60 s interval, armed at 0 s, whose window is open
        val watchdog = StallWatchdog(seconds(60))
        watchdog.arm(now = 0)
        watchdog.check(now = seconds(50))

        // When: progress arms it at 52 s
        watchdog.arm(now = seconds(52))

        // Then: the window is closed, and the next deadline is 102 s
        watchdog.isObserving.shouldBeFalse()
        watchdog.deadline shouldBe seconds(102)
    }

    @Test
    fun `a timeout that turns the watchdog off builds none`() {
        // Given: timeouts that turn the watchdog off or aren't valid, a 60 s one, a nanosecond, and pairs of an
        // upload's and its client's timeouts
        val off = listOf(
            S3StallTimeout.Disabled,
            S3StallTimeout.Interval(Duration.ZERO),
            S3StallTimeout.Interval((-1).seconds),
            S3StallTimeout.Interval(Duration.INFINITE)
        )
        val sixty = S3StallTimeout.Interval(60.seconds)
        val thirty = S3StallTimeout.Interval(30.seconds)

        // When / Then: only a positive, finite interval builds one, with its interval; an upload's null takes the
        // client's timeout, its own replaces it, and its Disabled turns the watchdog off; a client's Disabled leaves an
        // upload without one unless it sets one (D15)
        off.forEach { withClue(it) { StallWatchdog.of(it).shouldBeNull() } }
        StallWatchdog.of(sixty)?.interval shouldBe seconds(60)
        StallWatchdog.of(S3StallTimeout.Interval(1.nanoseconds))?.interval shouldBe 1
        StallWatchdog.resolve(upload = null, client = sixty)?.interval shouldBe seconds(60)
        StallWatchdog.resolve(upload = thirty, client = sixty)?.interval shouldBe seconds(30)
        StallWatchdog.resolve(upload = S3StallTimeout.Disabled, client = sixty).shouldBeNull()
        StallWatchdog.resolve(upload = null, client = S3StallTimeout.Disabled).shouldBeNull()
        StallWatchdog.resolve(upload = thirty, client = S3StallTimeout.Disabled)?.interval shouldBe seconds(30)
    }

    @Test
    fun `the stall error names its timeout in plain seconds`() {
        // Given: timeouts of 1, 60, 0.25, 1.5 and 1,000,000 seconds, and ones under half a millisecond
        val texts = listOf(
            1.seconds to "1 second",
            60.seconds to "60 seconds",
            250.milliseconds to "0.25 seconds",
            1_500.milliseconds to "1.5 seconds",
            1_000_000.seconds to "1000000 seconds",
            1_000_400.microseconds to "1 second",
            400.microseconds to "0.0004 seconds",
            1.nanoseconds to "0.000000001 seconds"
        )

        // When / Then: the description says "1 second", and otherwise the number of seconds, to the millisecond and
        // never with an exponent, or to the nanosecond under half a millisecond, so a valid timeout never reads 0
        texts.forEach { (timeout, text) ->
            withClue(timeout) {
                val error = StallWatchdog.stallError(timeout.inWholeNanoseconds)
                error.shouldBeInstanceOf<AmplifyS3TransferException>()
                error.message shouldBe "The upload made no progress for $text, so it was stopped."
                error.recoverySuggestion shouldBe "Check the network connection, then upload again. " +
                    "progressStallTimeout sets how long an upload may go without progress."
                error.cause.shouldBeNull()
            }
        }
        StallWatchdog(seconds(60)).stalled().message shouldBe
            "The upload made no progress for 60 seconds, so it was stopped."
    }

    @Test
    fun `a huge interval saturates`() {
        // Given: a watchdog with the largest interval
        val watchdog = StallWatchdog(Long.MAX_VALUE)

        // When: it is armed late in the clock's range
        watchdog.arm(now = Long.MAX_VALUE - 5)

        // Then: its deadline is the largest time, which never comes
        watchdog.deadline shouldBe Long.MAX_VALUE
        watchdog.check(now = Long.MAX_VALUE - 1).shouldBeFalse()
    }

    @Test
    fun `a copy shares nothing with its watchdog, as a machine's deepCopy needs`() {
        // Given: a watchdog whose window is open, and its copy; and a watchdog the closed gate holds, and its copy
        val watchdog = StallWatchdog(seconds(60)).apply {
            arm(now = 0)
            check(now = seconds(50))
        }
        val copy = watchdog.copy()
        val held = StallWatchdog(seconds(60)).apply {
            arm(now = 0)
            gateChanged(GateChange.CLOSED, now = seconds(1))
        }
        val heldCopy = held.copy()

        // When: the copy stalls, and the held one's copy hears the gate open
        copy.check(now = seconds(60)).shouldBeTrue()
        heldCopy.gateChanged(GateChange.OPENED, now = seconds(2))

        // Then: the originals are as they were, and the copies started from their states
        watchdog.isObserving.shouldBeTrue()
        watchdog.deadline shouldBe seconds(60)
        copy.deadline.shouldBeNull()
        copy.interval shouldBe watchdog.interval
        held.isHeld.shouldBeTrue()
        held.deadline.shouldBeNull()
        heldCopy.isHeld.shouldBeFalse()
        heldCopy.isInterrupted.shouldBeTrue()
        heldCopy.deadline shouldBe seconds(52)
    }

    @Test
    fun `a closed gate holds the watchdog disarmed until it opens, which arms a full interval`() {
        // Given: a watchdog with a 60 s interval, armed at 0 s as its upload's request starts
        val watchdog = StallWatchdog(seconds(60))
        watchdog.arm(now = 0)

        // When: the gate closes under the request at 30 s, as a block or a lost grant closes it, and progress comes
        // behind it at 40 s
        watchdog.gateChanged(GateChange.CLOSED, now = seconds(30))
        watchdog.arm(now = seconds(40))

        // Then: it is held disarmed, so the progress armed nothing and no check stalls it, however late (spike S6)
        watchdog.isHeld.shouldBeTrue()
        watchdog.deadline.shouldBeNull()
        watchdog.check(now = seconds(1_000)).shouldBeFalse()

        // When: the gate opens again at 1,000 s
        watchdog.gateChanged(GateChange.OPENED, now = seconds(1_000))

        // Then: a full interval runs from then: the window opens at 1,050 s, and the stall at 1,060 s is an
        // interruption, which the machine reads once the stall has disarmed the watchdog
        watchdog.isHeld.shouldBeFalse()
        watchdog.deadline shouldBe seconds(1_050)
        watchdog.check(now = seconds(1_050)).shouldBeFalse()
        watchdog.check(now = seconds(1_060)).shouldBeTrue()
        watchdog.deadline.shouldBeNull()
        watchdog.isInterrupted.shouldBeTrue()
    }

    @Test
    fun `an epoch that grows under an open gate makes a stall an interruption`() {
        // Given: two watchdogs with a 60 s interval, armed at 0 s
        val network = StallWatchdog(seconds(60)).apply { arm(now = 0) }
        val grant = StallWatchdog(seconds(60)).apply { arm(now = 0) }

        // When: at 30 s the network's epoch grows under the first one's request, and the grant's under the second's,
        // the gate staying open
        network.gateChanged(GateChange.NETWORK_CHANGED, now = seconds(30))
        grant.gateChanged(GateChange.GRANT_CHANGED, now = seconds(30))

        // Then: the network's change armed a full interval, until 80 s, and the grant's left the first one running,
        // until 50 s; both now stall as interruptions
        network.deadline shouldBe seconds(80)
        grant.deadline shouldBe seconds(50)
        listOf(network, grant).forEach { watchdog ->
            watchdog.isHeld.shouldBeFalse()
            watchdog.isInterrupted.shouldBeTrue()
        }
        grant.check(now = seconds(50)).shouldBeFalse()
        grant.check(now = seconds(60)).shouldBeTrue()
        grant.isInterrupted.shouldBeTrue()
    }

    @Test
    fun `a watchdog armed from disarmed starts clean, and the gate leaves a disarmed one as it is`() {
        // Given: a watchdog with a 10 s interval, all window, that a closure and a reopening interrupted, then stalled
        val watchdog = StallWatchdog(seconds(10))
        watchdog.arm(now = 0)
        watchdog.gateChanged(GateChange.CLOSED, now = seconds(1))
        watchdog.gateChanged(GateChange.OPENED, now = seconds(2))
        watchdog.check(now = seconds(12)).shouldBeTrue()

        // When: the gate closes while it is disarmed, with no request of its upload in flight
        watchdog.gateChanged(GateChange.CLOSED, now = seconds(13))

        // Then: nothing holds it
        watchdog.isHeld.shouldBeFalse()
        watchdog.deadline.shouldBeNull()

        // When: the upload's next attempt arms it
        watchdog.arm(now = seconds(14))

        // Then: that run starts clean, so its stall fails the upload
        watchdog.isInterrupted.shouldBeFalse()
        watchdog.deadline shouldBe seconds(24)
        watchdog.check(now = seconds(24)).shouldBeTrue()
        watchdog.isInterrupted.shouldBeFalse()

        // And: disarming, as a pause or a backoff does, forgets a hold and an interruption
        watchdog.arm(now = seconds(30))
        watchdog.gateChanged(GateChange.CLOSED, now = seconds(31))
        watchdog.disarm()
        watchdog.isHeld.shouldBeFalse()
        watchdog.isInterrupted.shouldBeFalse()
        watchdog.arm(now = seconds(32))
        watchdog.deadline shouldBe seconds(42)
    }

    @Test
    fun `an interval that isn't positive is refused, since resolution builds none for it`() {
        listOf(0L, -1L).forEach { interval ->
            withClue(interval) { shouldThrow<IllegalArgumentException> { StallWatchdog(interval) }.shouldNotBeNull() }
        }
    }
}
