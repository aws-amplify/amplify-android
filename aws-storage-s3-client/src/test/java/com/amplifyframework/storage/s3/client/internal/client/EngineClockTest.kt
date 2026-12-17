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
package com.amplifyframework.storage.s3.client.internal.client

import com.amplifyframework.storage.s3.client.internal.policy.NEVER
import com.amplifyframework.storage.s3.client.internal.policy.deadlineNanos
import com.amplifyframework.storage.s3.client.internal.policy.plusSaturating
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.SchedulerClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The engine's clocks (D52), the plan's `TransferClock`: the system's, and the tests' on virtual time, which the wake
 * sleeps on; Swift's TransferClockTests where they port.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineClockTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private fun nanos(seconds: Long) = seconds * 1_000_000_000

    @Test
    fun `the scheduler clock's sleeper wakes at its deadline`() = runTest(timeout = 10.seconds) {
        // Given: a coroutine asleep on the scheduler's clock until 10 s
        val clock = SchedulerClock(testScheduler)
        var woke = false
        launch {
            clock.sleepUntil(nanos(10))
            woke = true
        }
        runCurrent()

        // When: the clock is advanced to just before 10 s, and then to 10 s
        advanceTimeBy(10_000 - 1)
        runCurrent()
        val before = woke
        advanceTimeBy(1)
        runCurrent()

        // Then: it still slept before 10 s, and returned at 10 s
        before.shouldBeFalse()
        woke.shouldBeTrue()
        clock.now() shouldBe nanos(10)
    }

    @Test
    fun `the scheduler clock's cancelled sleeper throws CancellationException and is removed`() =
        runTest(timeout = 10.seconds) {
            // Given: a coroutine asleep on the scheduler's clock until 60 s, which records what its sleep threw
            val clock = SchedulerClock(testScheduler)
            var thrown: Throwable? = null
            val sleeper = async {
                try {
                    clock.sleepUntil(nanos(60))
                } catch (e: CancellationException) {
                    thrown = e
                    throw e
                }
            }
            runCurrent()

            // When: it is cancelled, and the scheduler then runs everything left
            sleeper.cancelAndJoin()
            advanceUntilIdle()

            // Then: the sleep itself threw CancellationException at once, and its wake-up was removed, so virtual time
            // never moved to 60 s
            thrown.shouldBeInstanceOf<CancellationException>()
            shouldThrow<CancellationException> { sleeper.await() }
            currentTime shouldBe 0
        }

    @Test
    fun `a cancelled coroutine's sleep throws at once, and a deadline that has passed returns at once`() =
        runTest(timeout = 10.seconds) {
            // Given: the scheduler's clock at 5 s
            val clock = SchedulerClock(testScheduler)
            advanceTimeBy(5_000)
            runCurrent()

            // When: a cancelled coroutine sleeps until 10 s; another, until 5 s and then 1 s, deadlines at and before
            // now; and the test until 5 s and until 1 s
            val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
                coroutineContext[Job]?.cancel()
                clock.sleepUntil(nanos(10))
                error("The cancelled sleep returned.")
            }
            val cancelledPast = launch(start = CoroutineStart.UNDISPATCHED) {
                coroutineContext[Job]?.cancel()
                clock.sleepUntil(nanos(5))
                clock.sleepUntil(nanos(1))
                error("The cancelled sleep past its deadline returned.")
            }
            clock.sleepUntil(nanos(5))
            clock.sleepUntil(nanos(1))
            runCurrent()

            // Then: the cancelled ones threw without sleeping, a deadline that had passed or not, and the test's sleeps
            // returned at once
            cancelled.isCancelled.shouldBeTrue()
            cancelledPast.isCancelled.shouldBeTrue()
            currentTime shouldBe 5_000
        }

    @Test
    fun `the scheduler clock's wall offset moves only its wall clock`() = runTest(timeout = 10.seconds) {
        // Given: the scheduler's clock 2.5 s in
        val clock = SchedulerClock(testScheduler)
        advanceTimeBy(2_500)
        runCurrent()

        // When: the wall clock is moved back an hour, as a clock change would
        val now = clock.now()
        clock.wallOffsetMs = -3_600_000

        // Then: its wall clock moved with virtual time, then back an hour; its monotonic clock didn't move
        clock.now() shouldBe now
        clock.now() shouldBe 2_500_000_000
        clock.wallNow() shouldBe EPOCH_MS + 2_500 - 3_600_000
    }

    @Test
    fun `the system clock reads nanoTime and the wall clock, and its sleeps end at their deadline or later`() =
        runTest(timeout = 10.seconds) {
            // Given: the system's clocks, on a dispatcher that delays in real time
            val clock = EngineClock.Default
            withContext(Dispatchers.Default) {
                // When: they are read, slept until a deadline that has passed, and for a millisecond
                val first = clock.now()
                clock.sleepUntil(first)
                val deadline = clock.now() + 1_000_000
                clock.sleepUntil(deadline)

                // Then: time doesn't go back, the wall clock is the system's, and the sleep ended no earlier than its
                // deadline
                clock.now() shouldBeGreaterThanOrEqual deadline
                abs(clock.wallNow() - System.currentTimeMillis()) shouldBeLessThan 1_000
            }
        }

    @Test
    fun `the system clock's sleep ends when cancelled`() = runTest(timeout = 10.seconds) {
        // Given: a sleep of a minute on the system's clock, in real time, started before the test goes on, which
        // records what it threw
        val clock = EngineClock.Default
        val thrown = AtomicReference<Throwable?>()
        val sleeper = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try {
                clock.sleepUntil(clock.now() + nanos(60))
            } catch (e: CancellationException) {
                thrown.set(e)
                throw e
            }
        }

        // When: it is cancelled
        sleeper.cancelAndJoin()

        // Then: the sleep itself threw CancellationException, long before its minute
        thrown.get().shouldBeInstanceOf<CancellationException>()
        shouldThrow<CancellationException> { sleeper.await() }
    }

    @Test
    fun `deadlines saturate, and durations convert to deadline nanoseconds`() {
        1L.plusSaturating(2) shouldBe 3
        (NEVER - 1).plusSaturating(5) shouldBe NEVER
        NEVER.plusSaturating(0) shouldBe NEVER
        1_500.milliseconds.deadlineNanos shouldBe 1_500_000_000
        Duration.ZERO.deadlineNanos shouldBe 0
        (-1).seconds.deadlineNanos shouldBe 0
        Duration.INFINITE.deadlineNanos shouldBe NEVER
    }
}
