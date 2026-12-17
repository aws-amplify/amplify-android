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
package com.amplifyframework.storage.s3.client.internal

import app.cash.turbine.test
import app.cash.turbine.turbineScope
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.internal.TransferCommand.CANCEL
import com.amplifyframework.storage.s3.client.internal.TransferCommand.PAUSE
import com.amplifyframework.storage.s3.client.internal.TransferCommand.RESUME
import com.amplifyframework.storage.s3.client.support.RecordingControl
import com.amplifyframework.storage.s3.client.support.eventually
import com.amplifyframework.storage.s3.client.support.inCancelledCaller
import com.amplifyframework.storage.s3.client.support.racing
import com.amplifyframework.storage.s3.client.support.snapshot
import com.amplifyframework.storage.s3.client.support.testHandle
import com.amplifyframework.storage.s3.client.support.withThreads
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** The handle behind every S3Operation; Swift's TransferHandleTests ported where the logic ports. */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferHandleTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val stalled = AmplifyS3TransferException("The upload stalled.", "Start the upload again.")
    private val cancelled = AmplifyS3CancelledException("The transfer was cancelled.", "Start the transfer again.")
    private val completed = snapshot(COMPLETED, 100)

    @Test
    fun `exactly one of 64 racing finishes wins, and every waiter and collector gets its result`() =
        runTest(timeout = 30.seconds) {
            // Given: a handle with 8 waiting results and 2 collectors that have its first snapshot
            val handle = testHandle(StandardTestDispatcher(testScheduler))
            val waiters = List(8) { async { handle.result() } }
            val collectors = List(2) { async { handle.progress(Unit).toList() } }
            runCurrent()

            // When: 64 threads call finish at once, each with its own value and final snapshot
            val winners = withThreads(64) { threads ->
                racing(threads, 64) { index ->
                    index.takeIf { handle.finish(Result.Success(index), snapshot(COMPLETED, index.toLong())) }
                }
            }.filterNotNull()

            // Then: one call won; every waiter, a later one and the latest snapshot have its result, and each
            // collector ends with its final snapshot
            winners.size shouldBe 1
            val winner = winners.single()
            val final = snapshot(COMPLETED, winner.toLong())
            waiters.awaitAll().forEach { it shouldBeSuccess winner }
            handle.result() shouldBeSuccess winner
            handle.snapshot shouldBe final
            collectors.awaitAll().forEach { it shouldBe listOf(snapshot(WAITING), final) }
        }

    @Test
    fun `a cancelled waiter throws while the transfer and the other waiter carry on`() = runTest(timeout = 10.seconds) {
        // Given: two coroutines waiting for the result of a transfer in progress
        val control = RecordingControl()
        val handle = testHandle(StandardTestDispatcher(testScheduler), control, snapshot(IN_PROGRESS, 40))
        var thrown: Throwable? = null
        val leaving = launch {
            try {
                handle.result()
            } catch (e: CancellationException) {
                thrown = e
                throw e
            }
        }
        val staying = async { handle.result() }
        runCurrent()

        // When: one of them is cancelled
        leaving.cancelAndJoin()

        // Then: it threw CancellationException, and nothing reached the transfer
        thrown.shouldBeInstanceOf<CancellationException>()
        handle.snapshot shouldBe snapshot(IN_PROGRESS, 40)
        control.commands.shouldBeEmpty()
        control.taken.shouldBeEmpty()

        // When: the transfer then finishes
        handle.finish(Result.Success(7), completed) shouldBe true

        // Then: the other waiter gets the result, and takes it
        staying.await() shouldBeSuccess 7
        control.taken shouldBe listOf(handle.id)
    }

    @Test
    fun `a waiter cancelled after the finish, before it resumes, gets the cancellation and takes nothing`() =
        runTest(timeout = 10.seconds) {
            // Given: a waiter, on a handle whose results complete at once, on the thread that finishes it
            val control = RecordingControl()
            val handle = testHandle(UnconfinedTestDispatcher(testScheduler), control)
            var thrown: Throwable? = null
            val waiter = launch {
                try {
                    handle.result()
                } catch (e: CancellationException) {
                    thrown = e
                    throw e
                }
            }
            runCurrent()

            // When: the finish resumes the waiter through a dispatch, and the waiter is cancelled before it runs
            handle.finish(Result.Success(9), completed) shouldBe true
            waiter.cancel()
            waiter.join()

            // Then: the cancellation wins, as coroutines promise, so no result() returned the result and nothing
            // took it; the next call does
            thrown.shouldBeInstanceOf<CancellationException>()
            control.taken.shouldBeEmpty()
            handle.result() shouldBeSuccess 9
            control.taken shouldBe listOf(handle.id)
        }

    @Test
    fun `a coroutine cancelled before it waits throws at once, and nothing reaches the control`() =
        runTest(timeout = 10.seconds) {
            // Given: a transfer with no result yet
            val control = RecordingControl()
            val handle = testHandle(StandardTestDispatcher(testScheduler), control)

            // When: a cancelled coroutine asks for the result
            val outcome = inCancelledCaller { handle.result() }

            // Then
            outcome.shouldBeInstanceOf<CancellationException>()
            control.commands.shouldBeEmpty()
            control.taken.shouldBeEmpty()
        }

    @Test
    fun `a late waiter gets the stored result every time, a value or an error, and takes it once`() =
        runTest(timeout = 10.seconds) {
            // Given: one transfer that completed and one that failed
            val control = RecordingControl()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val succeeded = testHandle(dispatcher, control, snapshot(IN_PROGRESS, 90))
            val failed = testHandle(dispatcher, control, snapshot(IN_PROGRESS, 90))
            succeeded.finish(Result.Success(5), completed)
            failed.finish(Result.Failure(stalled), snapshot(FAILED, 90))
            runCurrent()

            // When / Then: each result, twice
            repeat(2) {
                succeeded.result() shouldBeSuccess 5
                failed.result() shouldBeFailure stalled
            }

            // And: each was taken once
            control.taken shouldBe listOf(succeeded.id, failed.id)
        }

    @Test
    fun `a cancelled coroutine still gets a stored result, which counts as taken`() = runTest(timeout = 10.seconds) {
        // Given: a finished transfer whose delivery lane never runs, so the result reaches no waiter through it
        val control = RecordingControl()
        val handle = testHandle(StandardTestDispatcher(TestCoroutineScheduler()), control)
        handle.finish(Result.Success(3), completed)

        // When: a cancelled coroutine that sees the terminal state asks for the result
        handle.state shouldBe COMPLETED
        val outcome = inCancelledCaller { handle.result() }

        // Then: the finish stored it, so result() returns it, which takes it
        outcome shouldBe Result.Success(3)
        control.taken shouldBe listOf(handle.id)
    }

    @Test
    fun `of five result calls one takes the result, and collecting takes nothing`() = runTest(timeout = 10.seconds) {
        // Given: a collector, and no waiter
        val control = RecordingControl()
        val handle = testHandle(StandardTestDispatcher(testScheduler), control)
        val collector = async { handle.progress(Unit).toList() }
        runCurrent()

        // When: the transfer finishes, and the collector reads to the end
        handle.finish(Result.Success(1), completed)
        collector.await() shouldBe listOf(snapshot(WAITING), completed)

        // Then: collecting took nothing (D35)
        control.taken.shouldBeEmpty()

        // When: three result() calls in coroutines of their own, then two more
        List(3) { async { handle.result() } }.awaitAll()
        handle.result()
        handle.result()

        // Then: one taken notice
        control.taken shouldBe listOf(handle.id)
    }

    @Test
    fun `a result call returns only once the control has the taken notice, even when another call sends it`() =
        runTest(timeout = 30.seconds) {
            // Given: a finished transfer whose control holds the taken notice until the test lets it go, holding the
            // first caller's
            val control = HoldingControl()
            val handle = testHandle(StandardTestDispatcher(testScheduler), control, snapshot(IN_PROGRESS, 10))
            handle.finish(Result.Success(4), completed)
            runCurrent()
            val first = thread(name = "test-first-caller") { runBlocking { handle.result() } }
            control.arrived.await()

            // When: a second caller asks for the result on a thread of its own, before the notice is let go
            val second = thread(name = "test-second-caller") {
                runBlocking { handle.result() }
                control.record("second returned")
            }
            eventually { second.state == Thread.State.WAITING || !second.isAlive }
            val parked = second.state == Thread.State.WAITING
            control.letGo()
            first.join(10_000)
            second.join(10_000)

            // Then: the second call was parked on the handle's lock, and returned only after the control had the notice
            parked.shouldBeTrue()
            control.events shouldBe listOf("taken", "second returned")
        }

    @Test
    fun `two collectors each see every snapshot and the final one, then complete`() = runTest(timeout = 10.seconds) {
        // Given: two collectors of a waiting transfer
        val handle = testHandle(StandardTestDispatcher(testScheduler))
        turbineScope {
            val first = handle.progress(Unit).testIn(backgroundScope)
            val second = handle.progress(Unit).testIn(backgroundScope)
            first.awaitItem() shouldBe snapshot(WAITING)
            second.awaitItem() shouldBe snapshot(WAITING)

            // When / Then: each snapshot reaches both before the next one is published
            val updates = listOf(
                snapshot(IN_PROGRESS, 10),
                snapshot(IN_PROGRESS, 40),
                snapshot(PAUSED, 40),
                snapshot(IN_PROGRESS, 70)
            )
            updates.forEach { update ->
                handle.publish(update)
                first.awaitItem() shouldBe update
                second.awaitItem() shouldBe update
            }

            // When / Then: the final snapshot reaches both, and both complete
            handle.finish(Result.Success(1), completed)
            first.awaitItem() shouldBe completed
            second.awaitItem() shouldBe completed
            first.awaitComplete()
            second.awaitComplete()
        }
        handle.subscriptionCount shouldBe 0
    }

    @Test
    fun `a late collector starts at the latest snapshot`() = runTest(timeout = 10.seconds) {
        // Given: a transfer that moved twice before anyone collected
        val handle = testHandle(StandardTestDispatcher(testScheduler))
        handle.publish(snapshot(IN_PROGRESS, 10))
        handle.publish(snapshot(IN_PROGRESS, 40))

        // When / Then: a collector starts at the second, then gets the next and the final one
        handle.progress(Unit).test {
            awaitItem() shouldBe snapshot(IN_PROGRESS, 40)
            handle.publish(snapshot(IN_PROGRESS, 70))
            awaitItem() shouldBe snapshot(IN_PROGRESS, 70)
            handle.finish(Result.Success(1), completed)
            awaitItem() shouldBe completed
            awaitComplete()
        }
    }

    @Test
    fun `after the terminal state, snapshots and finishes change nothing`() = runTest(timeout = 10.seconds) {
        // Given: a transfer that moved and was cancelled, then got a snapshot and a second finish
        val handle = testHandle(StandardTestDispatcher(testScheduler))
        handle.publish(snapshot(IN_PROGRESS, 40))
        val first = handle.finish(Result.Failure(cancelled), snapshot(CANCELLED, 40))
        handle.publish(snapshot(IN_PROGRESS, 90))
        val second = handle.finish(Result.Success(1), completed)

        // When / Then: two collectors each get only the final snapshot, and complete
        repeat(2) {
            handle.progress(Unit).test {
                awaitItem() shouldBe snapshot(CANCELLED, 40)
                awaitComplete()
            }
        }

        // And: only the first finish counted
        first shouldBe true
        second shouldBe false
        handle.snapshot shouldBe snapshot(CANCELLED, 40)
        handle.result() shouldBeFailure cancelled
    }

    @Test
    fun `a slow collector skips to the newest snapshot, and still gets the final one`() =
        runTest(timeout = 10.seconds) {
            // Given: a collector that waits at a gate after each snapshot, holding the first
            val handle = testHandle(StandardTestDispatcher(testScheduler))
            val received = mutableListOf<S3TransferProgress>()
            val gate = Channel<Unit>(Channel.UNLIMITED)
            val collector = launch {
                handle.progress(Unit).collect {
                    received += it
                    gate.receive()
                }
            }
            runCurrent()
            received shouldBe listOf(snapshot(WAITING))

            // When: three snapshots reach its flow while it waits, and then it goes on
            listOf(10L, 40L, 70L).forEach {
                handle.publish(snapshot(IN_PROGRESS, it))
                runCurrent()
            }
            gate.trySend(Unit)
            runCurrent()

            // Then: its next snapshot is the newest
            received shouldBe listOf(snapshot(WAITING), snapshot(IN_PROGRESS, 70))

            // When: two more and the final one arrive while it waits, and then it goes on
            listOf(80L, 90L).forEach {
                handle.publish(snapshot(IN_PROGRESS, it))
                runCurrent()
            }
            handle.finish(Result.Success(1), completed)
            runCurrent()
            gate.trySend(Unit)
            gate.trySend(Unit)
            collector.join()

            // Then: the rest was only the final snapshot, and the collection completed
            received shouldBe listOf(snapshot(WAITING), snapshot(IN_PROGRESS, 70), completed)
        }

    @Test
    fun `a collector that is cancelled, or that completes, leaves no subscription behind`() =
        runTest(timeout = 10.seconds) {
            // Given: two collectors
            val handle = testHandle(StandardTestDispatcher(testScheduler))
            val leaving = launch { handle.progress(Unit).collect { } }
            val staying = async { handle.progress(Unit).toList() }
            runCurrent()
            handle.subscriptionCount shouldBe 2

            // When / Then: one is cancelled
            leaving.cancelAndJoin()
            runCurrent()
            handle.subscriptionCount shouldBe 1

            // When / Then: the other reads to the end
            handle.finish(Result.Success(1), completed)
            staying.await()
            handle.subscriptionCount shouldBe 0
        }

    @Test
    fun `commands reach the control in call order, with the handle's ID, until the terminal state`() {
        // Given: a transfer in progress
        val control = RecordingControl()
        val handle = testHandle(StandardTestDispatcher(), control, snapshot(IN_PROGRESS, 10))
        val commands = listOf(PAUSE, PAUSE, RESUME, CANCEL, RESUME)

        // When: five commands, the finish, then three more
        commands.forEach(handle::command)
        handle.finish(Result.Failure(cancelled), snapshot(CANCELLED, 10))
        listOf(PAUSE, RESUME, CANCEL).forEach(handle::command)

        // Then: the first five, in order, and nothing after the finish
        control.commands.map { it.id to it.command } shouldBe commands.map { handle.id to it }
    }

    @Test
    fun `commands from 8 threads keep each thread's order, and none follows a racing finish`() =
        runTest(timeout = 30.seconds) {
            // Given: a transfer in progress, and 8 senders with 1,000 commands each
            val control = RecordingControl()
            val handle = testHandle(StandardTestDispatcher(testScheduler), control, snapshot(IN_PROGRESS, 10))
            control.watch(handle)
            val sequences = List(8) { sender ->
                val random = Random(sender)
                List(1_000) { TransferCommand.entries[random.nextInt(TransferCommand.entries.size)] }
            }
            val senders = arrayOfNulls<Thread>(8)
            val countAtFinish = AtomicInteger(-1)

            // When: they send at once, while a ninth thread finishes the transfer once 1,000 commands have arrived;
            // then the test sends three more
            withThreads(9) { threads ->
                racing(threads, 9) { index ->
                    if (index < 8) {
                        senders[index] = Thread.currentThread()
                        sequences[index].forEach(handle::command)
                    } else {
                        while (control.commandCount < 1_000) Thread.yield()
                        handle.finish(Result.Success(1), completed)
                        countAtFinish.set(control.commandCount)
                    }
                }
            }
            listOf(PAUSE, RESUME, CANCEL).forEach(handle::command)

            // Then: no command arrived once the state was terminal, none after the finishing thread's count, and each
            // sender's commands arrived in its own order
            control.commandCount shouldBe countAtFinish.get()
            val arrived = control.commands
            arrived.none { it.afterTerminal }.shouldBeTrue()
            arrived.map { it.id }.shouldContainOnly(handle.id)
            arrived.all { sent -> senders.any { it === sent.thread } }.shouldBeTrue()
            senders.forEachIndexed { index, sender ->
                val own = arrived.filter { it.thread === sender }.map { it.command }
                own shouldBe sequences[index].take(own.size)
            }
        }

    @Test
    fun `a command on its way holds off a finish on another thread until the control has it`() =
        runTest(timeout = 30.seconds) {
            // Given: a control that holds each command until the test lets it go, holding one thread's pause
            val control = HoldingControl()
            val handle = testHandle(StandardTestDispatcher(testScheduler), control, snapshot(IN_PROGRESS, 10))
            val sender = thread(name = "test-sender") { handle.command(PAUSE) }
            control.arrived.await()

            // When: another thread finishes the transfer, and waits for the handle, before the pause is let go
            val finisher = thread(name = "test-finisher") {
                handle.finish(Result.Success(1), completed)
                control.record("finish returned")
            }
            val waited = eventually { finisher.state == Thread.State.WAITING || !finisher.isAlive }
            control.letGo()
            sender.join(10_000)
            finisher.join(10_000)

            // Then: the finish returned only after the control had the command
            waited.shouldBeTrue()
            control.events shouldBe listOf("pause", "finish returned")
        }

    @Test
    fun `snapshots racing the finish never follow the final snapshot`() = runTest(timeout = 30.seconds) {
        // Given: 16 collectors on real threads
        val handle = testHandle(Dispatchers.Default)
        val collectors = List(16) { async(Dispatchers.Default) { handle.progress(Unit).toList() } }
        eventually { handle.subscriptionCount == 16 }.shouldBeTrue()

        // When: 8 threads publish 50 rising snapshots each, while a ninth finishes the transfer
        withThreads(9) { threads ->
            racing(threads, 9) { index ->
                if (index < 8) {
                    (1L..50L).forEach { handle.publish(snapshot(IN_PROGRESS, it)) }
                } else {
                    handle.finish(Result.Success(1), completed)
                }
            }
        }

        // Then: every collector ended with the final snapshot, which it got once
        collectors.awaitAll().forEach { received ->
            received.last() shouldBe completed
            received.count { it == completed } shouldBe 1
        }
        handle.snapshot shouldBe completed
    }

    @Test
    fun `a thousand collectors each end at the final snapshot, in order, and none stays subscribed`() =
        runTest(timeout = 60.seconds) {
            // Given: a transfer in progress, with 1,000 collectors starting on real threads
            val final = S3TransferProgress(1_000, 1_000, COMPLETED)
            val handle = testHandle(Dispatchers.Default, initial = S3TransferProgress(0, 1_000, IN_PROGRESS))
            val collectors = List(1_000) { async(Dispatchers.Default) { handle.progress(Unit).toList() } }

            // When: 99 rising snapshots are published while they start, and then the transfer finishes
            withContext(Dispatchers.Default) {
                for (bytes in 10L until 1_000L step 10) {
                    handle.publish(S3TransferProgress(bytes, 1_000, IN_PROGRESS))
                    yield()
                }
                handle.finish(Result.Success(1), final)
            }

            // Then: in every collector the bytes never fall, and it ends with the final snapshot, once
            val received = collectors.awaitAll().map { snapshots -> snapshots.map { it.transferredBytes } to snapshots }
            received.count { (bytes, _) -> bytes != bytes.sorted() } shouldBe 0
            received.count { (_, snapshots) ->
                snapshots.last() != final || snapshots.count { it.state == COMPLETED } != 1
            } shouldBe 0
            handle.subscriptionCount shouldBe 0
        }

    @Test
    fun `no app code runs on the publishing thread, and a blocking or pausing collector can't hold it up`() =
        runTest(timeout = 30.seconds) {
            // Given: an unconfined collector and an unconfined waiter, which run on whatever thread resumes them; a
            // collector that blocks its thread at its first snapshot; and one that pauses at every snapshot
            val control = RecordingControl()
            val handle = testHandle(Dispatchers.Default, control)
            val operation = S3Operation(handle)
            val appThreads = ConcurrentLinkedQueue<Thread>()
            val blockerSeen = ConcurrentLinkedQueue<S3TransferProgress>()
            val collecting = CompletableDeferred<Unit>()
            val pausing = CompletableDeferred<Unit>()
            val blocked = CompletableDeferred<Unit>()
            val unblock = CompletableDeferred<Unit>()
            // Started on a thread nothing waits on: a first snapshot it takes at once blocks that one, not the test's.
            val blocker = launch(Dispatchers.Unconfined, start = CoroutineStart.LAZY) {
                operation.progress.collect {
                    appThreads += Thread.currentThread()
                    blockerSeen += it
                    if (blocked.complete(Unit)) runBlocking { unblock.await() }
                }
            }
            val app = listOf(
                launch(Dispatchers.Unconfined) {
                    operation.progress.collect {
                        appThreads += Thread.currentThread()
                        collecting.complete(Unit)
                    }
                },
                launch(Dispatchers.Unconfined) {
                    operation.result()
                    appThreads += Thread.currentThread()
                },
                blocker,
                launch(Dispatchers.Unconfined) {
                    operation.progress.collect {
                        appThreads += Thread.currentThread()
                        operation.pause()
                        pausing.complete(Unit)
                    }
                }
            )
            try {
                thread(name = "test-app-starter", isDaemon = true) { blocker.start() }
                listOf(collecting, pausing, blocked).awaitAll()

                // When: a thread of its own publishes three snapshots and finishes, as the coordinator's pump does
                val pump = thread(name = "test-pump") {
                    listOf(10L, 20L, 30L).forEach { handle.publish(snapshot(IN_PROGRESS, it)) }
                    handle.finish(Result.Success(1), completed)
                }
                pump.join(10_000)

                // Then: it finished while the blocking collector still held its thread at its first snapshot
                pump.isAlive shouldBe false
                blockerSeen.toList() shouldBe listOf(snapshot(WAITING))
                unblock.complete(Unit)
                app.joinAll()

                // And: let go, that collector skipped to the final snapshot; no app code ran on the publishing thread,
                // and the pauses got through
                blockerSeen.toList() shouldBe listOf(snapshot(WAITING), completed)
                appThreads.shouldNotBeEmpty()
                appThreads.none { it === pump }.shouldBeTrue()
                control.commands.map { it.command }.shouldNotBeEmpty().shouldContainOnly(PAUSE)
            } finally {
                unblock.complete(Unit)
            }
        }

    @Test
    fun `the shared delivery lane, every handle's outside tests, always dispatches`() {
        // T10 rests on it: a lane that doesn't dispatch would run waiters and collectors on the coordinator's thread
        TransferDelivery.shared.dispatcher shouldBeSameInstanceAs Dispatchers.Default
        TransferDelivery.shared.dispatcher.isDispatchNeeded(EmptyCoroutineContext).shouldBeTrue()
    }

    @Test
    fun `a terminal snapshot comes only with finish, and finish needs one`() {
        // Given: a waiting transfer
        val handle = testHandle(StandardTestDispatcher())

        // When / Then: both are refused, and change nothing
        shouldThrow<IllegalArgumentException> { handle.publish(completed) }
        shouldThrow<IllegalArgumentException> { handle.finish(Result.Success(1), snapshot(IN_PROGRESS, 50)) }
        handle.snapshot shouldBe snapshot(WAITING)

        // And: a finish with a terminal snapshot still wins
        handle.finish(Result.Success(1), completed) shouldBe true
    }

    // Holds each command and taken notice inside the control, under the handle's lock, until the test lets it go.
    private class HoldingControl : TransferControl {
        val arrived = CompletableDeferred<Unit>()
        private val released = CompletableDeferred<Unit>()
        private val recorded = ConcurrentLinkedQueue<String>()

        override fun send(id: TransferId, command: TransferCommand) = hold(command.name.lowercase())

        override fun taken(id: TransferId) = hold("taken")

        private fun hold(event: String) {
            arrived.complete(Unit)
            runBlocking { released.await() }
            recorded += event
        }

        fun letGo() = released.complete(Unit)

        fun record(event: String) {
            recorded += event
        }

        val events: List<String>
            get() = recorded.toList()
    }
}
