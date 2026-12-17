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
package com.amplifyframework.storage.s3.client.internal.coordinator

import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.EngineClock
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.socketTimeout
import com.amplifyframework.storage.s3.client.support.testPut
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The coordinator's one wake (§5.19): Swift's TransferCoordinatorWakeTests, the window tests, ported by name, on
 * virtual time, plus Android's 10 s release poll, the tick's guard and a hold run's stop, and, in real time, where the
 * production wake reads a tick's time. Each upload's watchdog times its stall; its retries back off by the engine's
 * policy, with a jitter of one half where a test says so.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferWakeTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val sixty = S3StallTimeout.Interval(60.seconds)

    private fun nanos(seconds: Double) = (seconds * 1_000_000_000).toLong()

    // Moves virtual time to [seconds] from the test's start, and runs what is due then.
    private fun TestScope.advanceTo(seconds: Double) {
        advanceTimeBy((seconds * 1_000).toLong() - currentTime)
        runCurrent()
    }

    @Test
    fun `a backoff earlier than the stall deadline fires at the backoff`() = engineTest(
        random = fixedRandom(0.5)
    ) { engine ->
        // Given: an upload with a 60 s stall timeout and another without one, both running at 0 s, so the wake sleeps
        // until the first's stall deadline at 50 s
        val timedOut = CompletableDeferred<Unit>()
        engine.transport.script(
            PUT,
            waitsFor(CompletableDeferred(), putSucceeds()),
            waitsFor(timedOut, throwing(socketTimeout())),
            waitsFor(CompletableDeferred(), putSucceeds())
        )
        val stalling = engine.submit(engine.machine(stallTimeout = sixty))
        val failing = engine.submit(engine.machine(retries = true))
        runCurrent()
        engine.coordinator.snapshot().wakeDeadline shouldBe nanos(50.0)

        // When: the second upload's request times out, so it backs off for 0.25 s
        timedOut.complete(Unit)
        runCurrent()

        // Then: the wake is armed for 0.25 s
        engine.coordinator.snapshot().wakeDeadline shouldBe nanos(0.25)

        // When: the clock reaches 0.25 s
        advanceTo(0.25)

        // Then: it fired at the backoff, the second upload retried, and the wake is armed for 50 s again; there was
        // one tick, and none was stale
        engine.log.lines(failing.id) shouldBe listOf("start", "ended 1 failed", "due")
        engine.log.lines(stalling.id) shouldBe listOf("start")
        engine.transport.calls.size shouldBe 3
        engine.coordinator.snapshot().run {
            ticks shouldBe 1
            staleTicks shouldBe 0
            wakeDeadline shouldBe nanos(50.0)
        }

        // And: the wake it replaced sent nothing (SW-C3): at 50 s there is one more tick, of the wake armed again
        advanceTo(50.0)
        engine.coordinator.snapshot().run {
            ticks shouldBe 2
            staleTicks shouldBe 0
        }
        engine.log.lines(stalling.id) shouldBe listOf("start", "due")
    }

    @Test
    fun `a pause and a resume while a window is open wait a full interval`() = engineTest { engine ->
        // Given: an upload with a 60 s stall timeout, running from 0 s, whose watchdog opened its 10 s window at 50 s
        engine.transport.script(
            PUT,
            waitsFor(CompletableDeferred(), putSucceeds()),
            waitsFor(CompletableDeferred(), putSucceeds())
        )
        val upload = engine.submit(engine.machine(stallTimeout = sixty))
        runCurrent()
        advanceTo(50.0)
        engine.coordinator.snapshot().wakeDeadline shouldBe nanos(60.0)

        // When: it is paused and resumed at 55 s, and then makes no progress
        advanceTo(55.0)
        upload.operation.pause()
        upload.operation.resume()
        runCurrent()
        engine.log.lines(upload.id) shouldBe listOf("start", "due", "pause", "resume", "ended 1 interrupted")

        // Then: at 60 s the wake armed for the old window's end fires on time and finds nothing due, so it arms itself
        // for 105 s, when a new window opens
        advanceTo(60.0)
        engine.coordinator.snapshot().wakeDeadline shouldBe nanos(105.0)
        upload.handle.state shouldBe IN_PROGRESS
        advanceTo(105.0)
        engine.coordinator.snapshot().wakeDeadline shouldBe nanos(115.0)
        upload.handle.state shouldBe IN_PROGRESS

        // And: at 115 s, a full 60 s after the resume, the upload fails with the stall, and a failed final snapshot
        advanceTo(115.0)
        val error = upload.operation.result().shouldBeFailure().error
        error.shouldBeInstanceOf<AmplifyS3TransferException>()
        error.message shouldBe "The upload made no progress for 60 seconds, so it was stopped."
        upload.handle.state shouldBe FAILED
        engine.log.lines(upload.id) shouldBe
            listOf("start", "due", "pause", "resume", "ended 1 interrupted", "due", "due")
    }

    @Test
    fun `a late window tick opens another window`() = engineTest { engine ->
        // Given: an upload with a 60 s stall timeout whose watchdog opened its window at 50 s
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
        val upload = engine.submit(engine.machine(stallTimeout = sixty))
        runCurrent()
        advanceTo(50.0)
        val armed = engine.coordinator.snapshot()
        armed.wakeDeadline shouldBe nanos(60.0)

        // When: the window's tick comes at 75 s, as a frozen process's does when it thaws
        engine.coordinator.tick(armed.wakeGeneration, nanos(75.0))
        runCurrent()

        // Then: the late tick opened a window until 85 s instead of failing the upload; the wake it took the place of
        // sends nothing at 60 s
        engine.coordinator.snapshot().wakeDeadline shouldBe nanos(85.0)
        upload.handle.state shouldBe IN_PROGRESS
        advanceTo(60.0)
        engine.coordinator.snapshot().ticks shouldBe 2

        // And: the on-time tick at 85 s fails it
        advanceTo(85.0)
        upload.handle.state shouldBe FAILED
        upload.operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>()
    }

    @Test
    fun `progress moves the deadline without arming the wake again`() = engineTest { engine ->
        // Given: an upload with a 60 s stall timeout, running from 0 s, so the wake sleeps until 50 s
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
        val upload = engine.submit(engine.machine(stallTimeout = sixty))
        runCurrent()
        val generation = engine.coordinator.snapshot().wakeGeneration

        // When: the request reports progress at 10 s
        advanceTo(10.0)
        checkNotNull(engine.transport.calls.single().counter).add(10)
        runCurrent()

        // Then: the progress left the wake as it was
        engine.coordinator.snapshot().run {
            wakeGeneration shouldBe generation
            wakeDeadline shouldBe nanos(50.0)
        }

        // When: the clock reaches 50 s
        advanceTo(50.0)

        // Then: the wake found nothing due and armed itself for 60 s; the machine heard no due
        engine.coordinator.snapshot().wakeDeadline shouldBe nanos(60.0)
        engine.log.lines(upload.id) shouldBe listOf("start", "progress 1 10")
        upload.handle.snapshot shouldBe S3TransferProgress(10, 100, IN_PROGRESS)
    }

    @Test
    fun `progress that closes an open window moves the wake earlier`() = engineTest { engine ->
        // Given: an upload with a 15 s stall timeout, whose watchdog waits 5 s and then opens its 10 s window, until 15 s
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
        engine.submit(engine.machine(stallTimeout = S3StallTimeout.Interval(15.seconds)))
        runCurrent()
        advanceTo(5.0)
        val opened = engine.coordinator.snapshot()
        opened.wakeDeadline shouldBe nanos(15.0)

        // When: the request reports progress at 6 s, which closes the window and arms a full interval, waiting until 11 s
        advanceTo(6.0)
        checkNotNull(engine.transport.calls.single().counter).add(10)
        runCurrent()

        // Then: that deadline is earlier than the one the wake sleeps for, so the wake is armed again for it
        engine.coordinator.snapshot().run {
            wakeDeadline shouldBe nanos(11.0)
            wakeGeneration shouldBe opened.wakeGeneration + 1
        }
    }

    @Test
    fun `progress reads only its own transfer's deadline, so an input's cost doesn't grow with the scope`() =
        engineTest { engine ->
            // Given: 50 transfers, each with a deadline an hour away, whose machines count the reads of it: four run
            // their PutObjects, in the four slots, and the others wait for one
            val machines = List(50) { DeadlineMachine(nanos(3_600.0)) }
            engine.transport.script(PUT, *Array(4) { waitsFor(CompletableDeferred(), putSucceeds()) })
            machines.forEach { engine.submit(it, it.id) }
            runCurrent()
            val armed = engine.coordinator.snapshot()

            // When: the first transfer's request reports progress 1,000 times
            val counter = checkNotNull(engine.transport.calls.first().counter)
            repeat(1_000) {
                counter.add(1)
                runCurrent()
            }

            // Then: only its own machine's deadline was read again, once per input; the others' were read only after
            // their own steps, their start and, for the three running, their grant; the wake was left as it was
            // (MC 17 TransferCoordinator+Wake.swift:25)
            machines.first().deadlineReads shouldBe 2 + 1_000
            machines.subList(1, 4).forEach { it.deadlineReads shouldBe 2 }
            machines.drop(4).forEach { it.deadlineReads shouldBe 1 }
            engine.coordinator.snapshot().wakeGeneration shouldBe armed.wakeGeneration
        }

    @Test
    fun `a deadline a machine kept past its due does not rearm the wake`() = engineTest(
        random = fixedRandom(0.5)
    ) { engine ->
        // Given: an upload backing off until 0.25 s, whose machine ignores Due
        engine.transport.script(PUT, throwing(socketTimeout()))
        val upload = engine.submit(engine.machine(retries = true, ignoresDue = true))
        runCurrent()
        engine.coordinator.snapshot().wakeDeadline shouldBe nanos(0.25)

        // When: the clock reaches 0.25 s
        advanceTo(0.25)

        // Then: the wake ticked once and was not armed again
        engine.coordinator.snapshot().run {
            ticks shouldBe 1
            wakeDeadline.shouldBeNull()
        }

        // When: the upload gets another event, a resume while not paused
        upload.operation.resume()
        runCurrent()

        // Then: it ticked once more, and again was not armed; an hour later, it still has ticked twice
        engine.coordinator.snapshot().run {
            ticks shouldBe 2
            wakeDeadline.shouldBeNull()
        }
        advanceTo(3_600.0)
        engine.coordinator.snapshot().ticks shouldBe 2
        engine.log.lines(upload.id) shouldBe listOf("start", "ended 1 failed", "due", "resume", "due")
        engine.logger.messages.map { it.second }.filter { "kept a deadline" in it }.size shouldBe 2
    }

    @Test
    fun `a hold run's stop is no event, so a deadline a machine kept past its due still waits`() = engineTest(
        random = fixedRandom(0.5),
        holds = true
    ) { engine ->
        // Given: a persisted upload backing off until 0.25 s, whose machine ignores Due, with a hold run attached for
        // it; at 0.25 s it is given Due and keeps its deadline
        val fake = checkNotNull(engine.holds)
        engine.transport.script(PUT, throwing(socketTimeout()))
        val upload = engine.submit(engine.machine(persists = true, retries = true, ignoresDue = true), persisted = true)
        runCurrent()
        val run = fake.start()
        runCurrent()
        advanceTo(0.25)

        // When: WorkManager stops the run, so the coordinator asks each unfinished machine what to save
        fake.stop(run)
        runCurrent()

        // Then: the stop served no deadline (§5.19): still one tick and one Due, the deadline kept logged once, and the
        // wake not armed
        engine.coordinator.snapshot().run {
            ticks shouldBe 1
            wakeDeadline.shouldBeNull()
        }
        engine.log.lines(upload.id) shouldBe listOf("start", "ended 1 failed", "due")
        engine.logger.messages.map { it.second }.filter { "kept a deadline" in it }.size shouldBe 1
    }

    @Test
    fun `a stale tick is ignored`() = engineTest(random = fixedRandom(0.5)) { engine ->
        // Given: a running upload with a stall timeout, whose wake, armed for its stall deadline at 50 s, is replaced
        // by one for a second upload's backoff, until 0.25 s
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), throwing(socketTimeout()))
        val upload = engine.submit(engine.machine(stallTimeout = sixty))
        runCurrent()
        val replaced = engine.coordinator.snapshot().wakeGeneration
        val failing = engine.submit(engine.machine(retries = true))
        runCurrent()
        val armed = engine.coordinator.snapshot()
        armed.wakeGeneration shouldBe replaced + 1
        armed.wakeDeadline shouldBe nanos(0.25)

        // When: ticks of other generations arrive, long after every deadline: the replaced wake's, and one never armed
        engine.coordinator.tick(replaced, nanos(1_000.0))
        engine.coordinator.tick(armed.wakeGeneration + 1, nanos(1_000.0))
        runCurrent()

        // Then: both count as stale, no transfer hears of them, and the wake still sleeps for the backoff
        engine.coordinator.snapshot().run {
            staleTicks shouldBe 2
            wakeDeadline shouldBe nanos(0.25)
        }
        engine.log.lines(upload.id) shouldBe listOf("start")
        engine.log.lines(failing.id) shouldBe listOf("start", "ended 1 failed")
        upload.handle.state shouldBe IN_PROGRESS
    }

    @Test
    fun `a tick gives Due to every transfer whose deadline has passed, earliest first`() = engineTest(
        random = fixedRandom(0.5)
    ) { engine ->
        // Given: an upload whose request times out at 0.2 s, so it backs off until 0.45 s, and one submitted after it
        // whose request times out at once, so it backs off until 0.25 s
        val later = CompletableDeferred<Unit>()
        engine.transport.script(
            PUT,
            waitsFor(later, throwing(socketTimeout())),
            throwing(socketTimeout()),
            waitsFor(CompletableDeferred(), putSucceeds()),
            waitsFor(CompletableDeferred(), putSucceeds())
        )
        val first = engine.submit(engine.machine(retries = true))
        val second = engine.submit(engine.machine(retries = true))
        runCurrent()
        advanceTo(0.2)
        later.complete(Unit)
        runCurrent()
        val armed = engine.coordinator.snapshot()
        armed.wakeDeadline shouldBe nanos(0.25)

        // When: the wake's tick comes at 1 s, after both deadlines
        engine.coordinator.tick(armed.wakeGeneration, nanos(1.0))
        runCurrent()

        // Then: the one due first heard first, though it was submitted second, and both retried
        engine.log.interleaved(mapOf(first.id to "first", second.id to "second")).filter { it.endsWith("due") } shouldBe
            listOf("second: due", "first: due")
        engine.transport.calls.size shouldBe 4
    }

    @Test
    fun `a machine that throws at its Due fails only its transfer`() = engineTest(random = fixedRandom(0.5)) { engine ->
        // Given: an upload backing off whose machine throws when due, and another running
        val gate = CompletableDeferred<Unit>()
        engine.transport.script(PUT, throwing(socketTimeout()), waitsFor(gate, putSucceeds()))
        val broken = engine.submit(
            TestTransferMachine(engine.log, retries = true) { if (it == TransferEvent.Due) error("No deadline.") }
        )
        val other = engine.submit(engine.machine())
        runCurrent()

        // When: its backoff ends
        advanceTo(0.25)

        // Then: it failed with the internal error, and the other carries on and completes
        broken.handle.state shouldBe FAILED
        broken.operation.result().shouldBeFailure().error.message shouldBe
            "The transfer failed because of an internal error."
        other.handle.state shouldBe IN_PROGRESS
        gate.complete(Unit)
        advanceUntilIdle()
        other.handle.state shouldBe COMPLETED
    }

    @Test
    fun `a transfer that isn't persisted is polled for every 10 s, so a collected operation is found with no input`() =
        engineTest(timedReleases = true) { engine ->
            // Given: an upload that isn't persisted, whose request waits, on a release queue the GC fills
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val upload = engine.submit(engine.machine())
            runCurrent()
            engine.coordinator.snapshot().run {
                releasePollAt shouldBe nanos(10.0)
                wakeDeadline shouldBe nanos(10.0)
            }

            // When: the poll at 10 s finds nothing
            advanceTo(10.0)

            // Then: the next is armed 10 s on, and the upload runs on
            engine.coordinator.snapshot().run {
                releasePollAt shouldBe nanos(20.0)
                wakeDeadline shouldBe nanos(20.0)
                ticks shouldBe 1
            }
            upload.handle.state shouldBe IN_PROGRESS

            // When: its operation is collected at 15 s, with no input to the coordinator
            advanceTo(15.0)
            engine.release(upload.id)
            advanceTo(19.0)
            upload.handle.state shouldBe IN_PROGRESS

            // Then: the poll at 20 s found it, and cancelled it, since nothing could get its result (D36)
            advanceTo(20.0)
            upload.handle.state shouldBe CANCELLED
            engine.log.lines(upload.id) shouldBe listOf("start", "cancel")

            // And: with no such transfer left, no poll is armed, and the wake goes quiet after its last tick
            engine.coordinator.snapshot().releasePollAt.shouldBeNull()
            advanceTo(30.0)
            engine.coordinator.snapshot().wakeDeadline.shouldBeNull()
        }

    @Test
    fun `the release poll's tick arms the next poll, so the wake never sleeps for one that has passed`() =
        engineTest(timedReleases = true) { engine ->
            // Given: an upload that isn't persisted, whose request waits, on a release queue the GC fills
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            engine.submit(engine.machine())
            runCurrent()
            val armed = engine.coordinator.snapshot()
            armed.releasePollAt shouldBe nanos(10.0)

            // When: the poll's tick comes at 9 s, as a test can send one, before the wake's own sleep ends: a wake
            // armed again for the poll that has passed would show here rather than run
            advanceTo(9.0)
            engine.coordinator.tick(armed.wakeGeneration, nanos(10.0))
            runCurrent()

            // Then: the next poll is 10 s after the tick was taken, and the wake sleeps until it
            engine.coordinator.snapshot().run {
                releasePollAt shouldBe nanos(19.0)
                wakeDeadline shouldBe nanos(19.0)
            }
        }

    @Test
    fun `the production wake reads a tick's time once it runs on the default dispatcher`() = runBlocking<Unit> {
        // Given: the production wake on the system's clock, armed for 300 ms from now and asleep in its delay, which
        // the clock tells when the sleep starts; this test runs in real time
        val asleep = CompletableDeferred<Unit>()
        val clock = object : EngineClock {
            override fun now() = EngineClock.Default.now()

            override fun wallNow() = EngineClock.Default.wallNow()

            override suspend fun sleepUntil(deadline: Long) {
                asleep.complete(Unit)
                super.sleepUntil(deadline)
            }
        }
        val threads = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val holding = CountDownLatch(threads)
        val release = CountDownLatch(1)
        val wakeScope = CoroutineScope(SupervisorJob())
        try {
            val ticks = Channel<Long>(Channel.UNLIMITED)
            val wake = Wake(wakeScope, EngineDispatchers().wake, clock) { _, now -> ticks.trySend(now) }
            val deadline = clock.now() + 300_000_000
            wake.armFor(deadline)
            withTimeout(10_000) { asleep.await() }

            // When: every thread of the default dispatcher is then held by work that blocks, as an app's own work can
            // hold them, from before the deadline until 300 ms after it; the last holder starts only once the wake's
            // coroutine has left its thread for its delay
            repeat(threads) {
                launch(Dispatchers.Default) {
                    holding.countDown()
                    release.await()
                }
            }
            holding.await(10, TimeUnit.SECONDS).shouldBeTrue()
            withClue("the dispatcher was held only after the deadline, so this run can't tell; rerun it") {
                clock.now() shouldBeLessThan deadline
            }
            val whileHeld = withTimeoutOrNull((deadline - clock.now()) / 1_000_000 + 300) { ticks.receive() }
            val released = clock.now()
            release.countDown()

            // Then: the timer fired while the dispatcher was held, and the tick came, with its time read then, only
            // once the wake ran there again, as Swift's wake task reads it once it resumes on the cooperative pool
            // (§5.19): a busy dispatcher makes a tick late, which only opens another window or starts a backoff late
            whileHeld.shouldBeNull()
            val now = checkNotNull(withTimeoutOrNull(2_000) { ticks.receive() }) { "No tick once released." }
            now shouldBeGreaterThanOrEqual released
        } finally {
            release.countDown()
            wakeScope.cancel()
        }
    }

    @Test
    fun `no poll is armed for a persisted transfer`() = engineTest(timedReleases = true) { engine ->
        // Given: a persisted upload on a release queue the GC fills, which listTransfers can always hand out
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
        engine.submit(engine.machine(persists = true), persisted = true)
        runCurrent()

        // Then: nothing is polled for on a timer, and the wake sleeps for nothing
        engine.coordinator.snapshot().run {
            releasePollAt.shouldBeNull()
            wakeDeadline.shouldBeNull()
        }
    }

    // A transfer that sends one PutObject once it has a slot, whose deadline is fixed at [at], counting each read of
    // it; every call checks that it runs on its coordinator's pump (§7 rule 4).
    private class DeadlineMachine(private val at: Long) : TransferMachine {
        val id: TransferId = TransferId.random()
        private val tag = AttemptTag(id, 0, 1)
        var deadlineReads = 0

        override val progress: S3TransferProgress
            get() {
                PumpDispatcher.checkCurrent()
                return S3TransferProgress(0, 100, IN_PROGRESS)
            }

        override val deadline: Long
            get() {
                PumpDispatcher.checkCurrent()
                deadlineReads += 1
                return at
            }

        override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
            PumpDispatcher.checkCurrent()
            return when (event) {
                TransferEvent.Start -> listOf(TransferAction.WantSlot(tag))
                TransferEvent.SlotGranted(tag) -> listOf(TransferAction.StartAttempt(tag, testPut()))
                else -> emptyList()
            }
        }

        // Its only state is fixed.
        override fun deepCopy(): TransferMachine = this
    }

    @Test
    fun `a queue whose releases come with an input arms no poll`() = engineTest { engine ->
        // Given: an upload that isn't persisted, on a release queue whose releases a test makes and then sends an
        // input for
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
        engine.submit(engine.machine())
        runCurrent()

        // Then: no poll is armed, so virtual time can run to its end
        engine.coordinator.snapshot().run {
            releasePollAt.shouldBeNull()
            wakeDeadline.shouldBeNull()
        }
        advanceUntilIdle()
    }
}
