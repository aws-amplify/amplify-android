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

import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.AttemptInterruption
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.socketTimeout
import com.amplifyframework.storage.s3.client.support.testGet
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The attempts the run gate leaves in doubt (spike S6). A block of the network that lasts 2 s without a break cuts
 * every attempt in flight but a Create short, as an uncounted interruption that starts its request again at the
 * reopening, and shows its transfer WAITING from the cut (§5.8 rule 2, amended for it); MultipartUploadFailureTest
 * shows a Create running on (T8). Each transfer with an attempt in flight that its machine hasn't stopped hears how
 * the gate changes under it, so an upload's watchdog fails it only for an attempt that ran wholly with the gate open
 * and no epoch change, and a stall of any other is an uncounted interruption (§5.19). Virtual time, with a jitter of
 * one half where a test says so.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInterruptionTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)
    private val held = RunGate(GrantState(visible = false, holdAttached = true, epoch = 0), usable)
    private val twenty = S3StallTimeout.Interval(20.seconds)

    private fun nanos(seconds: Double) = (seconds * 1_000_000_000).roundToLong()

    // Moves virtual time to [seconds] from the test's start, and runs what is due then.
    private fun TestScope.advanceTo(seconds: Double) {
        advanceTimeBy((seconds * 1_000).roundToLong() - currentTime)
        runCurrent()
    }

    // An answer whose call no cancel reaches for [millis], as a body read blocked inside the SDK's getObject block, or
    // a credentials provider that ignores a cancel (T10); it then fails as a socket read timeout would.
    private fun ignoresCancelFor(millis: Long): Answer = {
        withContext(NonCancellable) { delay(millis) }
        throw socketTimeout()
    }

    @Test
    fun `a block that lasts 2 s cuts the attempts in flight short, uncounted, and they start again once it ends`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a visible upload whose request has failed three times with no response, counted, as many as a
            // budget lets a request retry, after 0.25, 0.5 and 1 s at a jitter of one half; its fourth attempt is in
            // flight at 2 s
            engine.transport.script(
                PUT,
                *Array(3) { throwing(socketTimeout()) },
                waitsFor(CompletableDeferred(), putSucceeds()),
                putSucceeds()
            )
            val upload = engine.submit(engine.machine(retries = true))
            advanceTo(2.0)
            engine.transport.calls.size shouldBe 4
            upload.handle.state shouldBe IN_PROGRESS

            // When: at 2 s the network is blocked, as Data Saver or Android 15's cut after HOME blocks it, and stays so
            engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
            runCurrent()

            // Then: for just under 2 s the attempt runs on (§5.8 rule 2)
            engine.coordinator.snapshot().blockCutAt shouldBe nanos(4.0)
            advanceTo(3.999)
            engine.transport.calls[3].cancelled shouldBe false
            upload.handle.state shouldBe IN_PROGRESS

            // When: the block reaches 2 s
            advanceTo(4.0)

            // Then: the attempt was cancelled and ended cut short, uncounted, where a counted fourth failure would fail
            // the upload; the upload waits for the gate, the cut was logged at debug, and no failure with no response
            // was logged for it
            engine.transport.calls[3].cancelled shouldBe true
            upload.handle.state shouldBe WAITING
            engine.coordinator.snapshot().blockCutAt.shouldBeNull()
            val cut = "has been blocked for 2 s, so it stopped every attempt in flight but a Create, 1 in all"
            engine.logger.messages.count { (level, message) -> level == LogLevel.Debug && cut in message } shouldBe 1
            engine.logger.messages.count { (_, message) -> "got no response" in message } shouldBe 0

            // And: an hour on it still waits, having sent nothing behind the block
            advanceTo(3_604.0)
            upload.handle.state shouldBe WAITING
            engine.transport.calls.size shouldBe 4

            // When: the block ends
            engine.coordinator.network(usable.copy(epoch = 1))
            runCurrent()

            // Then: a fresh attempt started at once, and completed the upload; the upload heard the block close the
            // gate, wanted its slot again with no backoff, and, waiting for it with nothing in flight, heard nothing of
            // the reopening
            engine.transport.calls.size shouldBe 5
            upload.handle.state shouldBe COMPLETED
            engine.log.lines(upload.id) shouldBe listOf(
                "start",
                "ended 1 failed",
                "due",
                "ended 2 failed",
                "due",
                "ended 3 failed",
                "due",
                "gate closed",
                "ended 4 failed",
                "ended 5 put"
            )
        }

    @Test
    fun `a block's cut leaves the budget alone, so the fresh attempt starts at the reopening, whatever came before`() =
        engineTest(gate = { held }, random = fixedRandom(0.5)) { engine ->
            // Given: a background upload under a hold run whose request got no response five times, uncounted, after
            // backoffs of 0.375, 0.75, 1.5, 3 and 6 s at a jitter of one half, so that a sixth uncounted failure would
            // back off 12 s; its sixth attempt is in flight from 11.625 s
            engine.transport.script(
                PUT,
                *Array(5) { throwing(socketTimeout()) },
                waitsFor(CompletableDeferred(), putSucceeds()),
                putSucceeds()
            )
            val upload = engine.submit(engine.machine(retries = true))
            advanceTo(12.0)
            engine.transport.calls.size shouldBe 6
            upload.handle.state shouldBe IN_PROGRESS

            // When: at 12 s Data Saver blocks the network, which cuts the attempt short at 14 s
            engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
            advanceTo(14.0)
            engine.transport.calls[5].cancelled shouldBe true
            upload.handle.state shouldBe WAITING

            // And: Data Saver is turned off at 14.2 s, the block having lasted 2.2 s
            advanceTo(14.2)
            engine.transport.calls.size shouldBe 6
            engine.coordinator.network(usable.copy(epoch = 1))
            runCurrent()

            // Then: the fresh attempt started at the reopening, not 12 s after the cut, and completed the upload; the
            // cut backed nothing off, so no deadline came between
            engine.transport.calls.size shouldBe 7
            upload.handle.state shouldBe COMPLETED
            engine.log.lines(upload.id).takeLast(3) shouldBe listOf("gate closed", "ended 6 failed", "ended 7 put")
        }

    @Test
    fun `a block's cut comes on time though the tick of an earlier deadline comes first`() = engineTest(
        random = fixedRandom(0.5)
    ) { engine ->
        // Given: a visible upload whose request is in flight, and one whose first request S3 failed with a 500, so it
        // backs off until 0.25 s at a jitter of one half
        engine.transport.script(
            PUT,
            waitsFor(CompletableDeferred(), putSucceeds()),
            throwing(s3Failure(500)),
            putSucceeds(),
            putSucceeds()
        )
        val running = engine.submit(engine.machine(retries = true))
        val backingOff = engine.submit(engine.machine(retries = true))
        runCurrent()

        // When: the network is blocked at 0.1 s, so the wake, asleep until the backoff's end, ticks for it at 0.25 s,
        // before the cut is due
        advanceTo(0.1)
        engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
        advanceTo(0.25)
        engine.log.lines(backingOff.id) shouldBe listOf("start", "ended 1 failed", "due")

        // Then: that tick armed the wake again for the cut, which came at 2.1 s
        engine.coordinator.snapshot().wakeDeadline shouldBe nanos(2.1)
        advanceTo(2.1)
        engine.transport.calls.first().cancelled shouldBe true
        running.handle.state shouldBe WAITING

        // And: once the block ends, both complete
        engine.coordinator.network(usable.copy(epoch = 1))
        advanceTo(3.0)
        running.handle.state shouldBe COMPLETED
        backingOff.handle.state shouldBe COMPLETED
    }

    @Test
    fun `a block that breaks before 2 s leaves the attempts in flight alone`() = engineTest { engine ->
        // Given: a visible upload whose request is in flight
        val returns = CompletableDeferred<Unit>()
        engine.transport.script(PUT, waitsFor(returns, putSucceeds()))
        val upload = engine.submit(engine.machine(retries = true))
        runCurrent()

        // When: the network is blocked for 10 ms at 1 s, as in the blip when a job ends and WorkManager schedules it
        // again (spike S6), then from 1.5 s for 1.9 s: the two span 2.4 s, but neither lasts 2 s
        advanceTo(1.0)
        engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
        advanceTo(1.01)
        engine.coordinator.network(usable.copy(epoch = 1))
        advanceTo(1.5)
        engine.coordinator.network(usable.copy(blocked = true, epoch = 2))
        advanceTo(3.4)
        engine.coordinator.network(usable.copy(epoch = 2))
        advanceTo(60.0)

        // Then: the attempt ran on, uncancelled, and no cut is due
        engine.transport.calls.single().cancelled shouldBe false
        upload.handle.state shouldBe IN_PROGRESS
        engine.coordinator.snapshot().blockCutAt.shouldBeNull()

        // And: it completes
        returns.complete(Unit)
        runCurrent()
        upload.handle.state shouldBe COMPLETED
    }

    @Test
    fun `an attempt cut short whose 2xx had returned completes its transfer`() = engineTest { engine ->
        // Given: a visible upload whose request S3 has answered, though its 2xx comes back only after a cancel, as a
        // finished request's does (T7)
        val answered = CompletableDeferred<Unit>()
        val heldThroughCancel: Answer = {
            withContext(NonCancellable) { answered.await() }
            PutOutcome("\"etag\"", null)
        }
        engine.transport.script(PUT, heldThroughCancel)
        val upload = engine.submit(engine.machine(retries = true))
        runCurrent()

        // When: the network is blocked for 2 s, which cuts the attempt short, and then its 2xx comes back
        engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
        advanceTo(2.0)
        val shownAtCut = upload.handle.state
        answered.complete(Unit)
        runCurrent()

        // Then: from the cut it showed WAITING, though its effect ran on; then the 2xx won, as a stopped attempt's
        // does: the upload completed with its one request
        shownAtCut shouldBe WAITING
        upload.handle.state shouldBe COMPLETED
        engine.transport.calls.size shouldBe 1
    }

    @Test
    fun `a download cut short shows WAITING from the cut, though its body read ends only at its read timeout`() =
        engineTest { engine ->
            // Given: a visible download whose GetObject no cancel reaches for 28 s, as a body read blocked inside the
            // SDK's getObject block until its socket read timeout (spike S10)
            engine.transport.script(GET, ignoresCancelFor(28_000))
            val download = DownloadingMachine(TransferId.random())
            val submitted = engine.submit(download, download.id)
            runCurrent()
            submitted.handle.state shouldBe IN_PROGRESS

            // When: at 1 s Data Saver blocks the network mid-body, and the block lasts
            advanceTo(1.0)
            engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
            advanceTo(2.999)
            submitted.handle.state shouldBe IN_PROGRESS
            advanceTo(3.0)

            // Then: from the cut the download shows WAITING, though its machine, which hears of the cut only with its
            // attempt's end, still shows IN_PROGRESS; its read runs on, and it keeps its slot until its effect ends
            // (G10)
            submitted.handle.state shouldBe WAITING
            engine.transport.calls.single().ended shouldBe false
            download.events.filterIsInstance<TransferEvent.AttemptEnded>().shouldBeEmpty()
            engine.coordinator.snapshot().slotsInUse shouldBe 1

            // When: the read times out at 28 s
            advanceTo(28.0)

            // Then: the attempt's end reached the machine as the cut's interruption, uncounted, and freed its slot; the
            // machine waits for a slot again, behind the closed gate
            val ended = download.events.filterIsInstance<TransferEvent.AttemptEnded>().single()
            (ended.outcome as AttemptOutcome.Failed).error.shouldBeInstanceOf<AttemptInterruption>()
            ended.countable shouldBe false
            engine.coordinator.snapshot().slotsInUse shouldBe 0
            submitted.handle.state shouldBe WAITING
        }

    @Test
    fun `only a transfer with an attempt in flight hears how the gate changes under it`() = engineTest(
        random = fixedRandom(0.5)
    ) { engine ->
        // Given: a visible upload whose request is in flight, and one backing off after S3's 500, with none
        engine.transport.script(
            PUT,
            waitsFor(CompletableDeferred(), putSucceeds()),
            throwing(s3Failure(500)),
            waitsFor(CompletableDeferred(), putSucceeds())
        )
        val running = engine.submit(engine.machine())
        val backingOff = engine.submit(engine.machine(retries = true))
        runCurrent()

        // When: a hold run attaches, a gain; the app goes HOME, which grows the grant's epoch under the open gate;
        // the network loses its validation, which grows its epoch; the network is lost, which closes the gate, and
        // comes back, which opens it; and the app is visible again, a gain
        engine.coordinator.grant(GrantState(visible = true, holdAttached = true, epoch = 0))
        engine.coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))
        engine.coordinator.network(usable.copy(validated = false, epoch = 1))
        engine.coordinator.network(NetworkState(available = false, validated = false, blocked = false, epoch = 2))
        engine.coordinator.network(usable.copy(epoch = 2))
        engine.coordinator.grant(GrantState(visible = true, holdAttached = true, epoch = 1))
        runCurrent()

        // Then: the running one heard each change but the gains, in order; the one backing off heard none
        engine.log.lines(running.id) shouldBe
            listOf("start", "gate grant changed", "gate network changed", "gate closed", "gate opened")
        engine.log.lines(backingOff.id) shouldBe listOf("start", "ended 1 failed")
    }

    @Test
    fun `a reopening re-arms the watchdog of an attempt cut short that hasn't ended, and its stall cancels it`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a visible upload with a 20 s stall timeout, whose request no cancel reaches until 60 s, as in a
            // credentials provider that ignores one (T10); its watchdog is armed at 0 s
            engine.transport.script(PUT, ignoresCancelFor(60_000), putSucceeds())
            val upload = engine.submit(engine.machine(retries = true, stallTimeout = twenty))
            runCurrent()

            // When: the network is blocked from 1 s, which holds the watchdog and cuts the attempt short at 3 s, its
            // effect running on, until 4 s
            advanceTo(1.0)
            engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
            advanceTo(3.0)
            upload.handle.state shouldBe WAITING
            advanceTo(4.0)
            engine.coordinator.network(usable.copy(epoch = 1))
            runCurrent()

            // Then: the reopening reached the transfer of the attempt still cut short, and armed its watchdog a full
            // interval from 4 s, so nothing stalls before 24 s
            advanceTo(23.999)
            engine.coordinator.snapshot().attempts[upload.id] shouldBe setOf(upload.tag(1))
            engine.transport.calls.size shouldBe 1

            // When: that interval passes with the gate open
            advanceTo(24.0)

            // Then: the stall, of an attempt the gate had closed on, was an uncounted interruption: the machine
            // cancelled the stuck attempt, whose end will be stale, and backs off
            engine.coordinator.snapshot().attempts[upload.id] shouldBe emptySet()
            upload.handle.state shouldBe WAITING

            // And: a fresh attempt starts once the uncounted backoff's 0.375 s are over, and completes the upload; the
            // stuck request's end at 60 s changes nothing
            advanceTo(24.374)
            engine.transport.calls.size shouldBe 1
            advanceTo(24.375)
            engine.transport.calls.size shouldBe 2
            upload.handle.state shouldBe COMPLETED
            advanceTo(60.0)
            engine.transport.calls.first().ended shouldBe true
            engine.transport.calls.size shouldBe 2
            engine.log.lines(upload.id) shouldBe
                listOf("start", "gate closed", "gate opened", "due", "due", "due", "ended 2 put")
        }

    @Test
    fun `Data Saver's block, with no bytes behind it for 20 s, stalls no upload`() = engineTest(
        gate = { held },
        random = fixedRandom(0.5)
    ) { engine ->
        // Given: a background upload under a hold run, with a 20 s stall timeout, whose request is in flight
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), putSucceeds())
        val upload = engine.submit(engine.machine(retries = true, stallTimeout = twenty))
        runCurrent()

        // When: at 5 s Data Saver blocks the network, and WorkManager stops the hold run 6 ms later (reason 7), as on
        // the 34 image (s6-api34-datasaver-plan); no byte moves behind the block, for 100 s
        advanceTo(5.0)
        engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
        advanceTo(5.006)
        engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))

        // Then: just under 2 s into the block the attempt runs on: the hold run's stop inside it moved no cut
        advanceTo(6.999)
        engine.transport.calls.single().cancelled shouldBe false

        // When: the block reaches 2 s
        advanceTo(7.0)

        // Then: the attempt was cut short, uncounted, and the upload waits
        engine.transport.calls.single().cancelled shouldBe true
        upload.handle.state shouldBe WAITING

        // And: 20 s with no bytes, and more, stalled nothing
        advanceTo(105.0)
        upload.handle.state shouldBe WAITING
        engine.transport.calls.size shouldBe 1

        // When: Data Saver is turned off, and the hold run starts again
        engine.coordinator.network(usable.copy(epoch = 1))
        engine.coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))
        runCurrent()

        // Then: a fresh attempt started, and completed the upload
        engine.transport.calls.size shouldBe 2
        upload.handle.state shouldBe COMPLETED
    }

    @Test
    fun `a block a second before a quiet upload's window ends holds its watchdog, so the cut, not a stall, ends it`() =
        engineTest(gate = { held }, random = fixedRandom(0.5)) { engine ->
            // Given: a background upload under a hold run, with a 20 s stall timeout, whose request moves no byte, so
            // its watchdog's window, open from 10 s, ends at 20 s
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), putSucceeds())
            val upload = engine.submit(engine.machine(retries = true, stallTimeout = twenty))
            runCurrent()

            // When: at 19 s Data Saver blocks the network, and WorkManager stops the hold run 6 ms later
            advanceTo(19.0)
            engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
            advanceTo(19.006)
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))

            // Then: the closed gate holds the watchdog, so the window's end at 20 s, which would fail the upload with
            // the stall error, stalls nothing
            advanceTo(20.999)
            upload.handle.state shouldBe IN_PROGRESS
            engine.transport.calls.single().cancelled shouldBe false

            // When: the block reaches 2 s
            advanceTo(21.0)

            // Then: the cut ended the attempt, uncounted, and the upload waits for the gate
            engine.transport.calls.single().cancelled shouldBe true
            upload.handle.state shouldBe WAITING

            // When: Data Saver is turned off, and the hold run starts again
            engine.coordinator.network(usable.copy(epoch = 1))
            engine.coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))
            runCurrent()

            // Then: a fresh attempt completed it
            engine.transport.calls.size shouldBe 2
            upload.handle.state shouldBe COMPLETED
        }

    @Test
    fun `the same 20 s with the gate open, and no epoch changed, is a stall that fails the upload`() = engineTest(
        gate = { held }
    ) { engine ->
        // Given: the same background upload, under a hold run, whose request moves no byte
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
        val upload = engine.submit(engine.machine(retries = true, stallTimeout = twenty))
        runCurrent()

        // When: 20 s pass with the gate open and neither epoch changed
        advanceTo(19.999)
        upload.handle.state shouldBe IN_PROGRESS
        advanceTo(20.0)

        // Then: the upload stalled, and failed with the stall error (§5.19), its request cancelled
        val error = upload.operation.result().shouldBeFailure().error
        error.shouldBeInstanceOf<AmplifyS3TransferException>()
        error.message shouldBe "The upload made no progress for 20 seconds, so it was stopped."
        upload.handle.state shouldBe FAILED
        engine.transport.calls.single().cancelled shouldBe true
    }

    @Test
    fun `a dead connection after a thaw stalls as an uncounted interruption, and the upload starts again`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a visible upload with a 20 s stall timeout, whose request moves bytes at 1 s
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), putSucceeds())
            val upload = engine.submit(engine.machine(retries = true, stallTimeout = twenty))
            runCurrent()
            val counter = checkNotNull(engine.transport.calls.single().counter)
            advanceTo(1.0)
            counter.add(10)
            runCurrent()

            // When: at 2 s the app goes HOME with no hold run, which closes the gate but, on Android 14, blocks no
            // network, so the request runs on; it moves bytes behind the closed gate at 5 s, and then the process is
            // frozen until 100 s
            advanceTo(2.0)
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            advanceTo(5.0)
            counter.add(10)
            advanceTo(100.0)

            // Then: though no byte moved for 95 s, nothing stalled behind the closed gate: the watchdog was held
            engine.transport.calls.single().cancelled shouldBe false
            upload.handle.state shouldBe IN_PROGRESS

            // When: at the thaw the request pushes bytes into a connection that died meanwhile, and 16 ms later a hold
            // run attaches, which opens the gate; then nothing more moves, as in s6-api34-datasaver-plan's fourth
            // stall (logcat lines 5973, 6054, 6100)
            counter.add(50)
            runCurrent()
            advanceTo(100.016)
            engine.coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))
            runCurrent()

            // Then: the watchdog armed a full interval at the reopening, so nothing stalls before 120.016 s
            advanceTo(120.015)
            upload.handle.state shouldBe IN_PROGRESS

            // When: that interval passes with the gate open
            advanceTo(120.016)

            // Then: the stall, of an attempt the gate had closed on, was an uncounted interruption, not a failure: its
            // request was cancelled, and the upload waits out an uncounted backoff
            engine.transport.calls.single().cancelled shouldBe true
            upload.handle.state shouldBe WAITING

            // And: a fresh attempt starts once the uncounted backoff's 0.375 s are over, not at a counted one's
            // 0.25 s, and completes the upload
            advanceTo(120.390)
            engine.transport.calls.size shouldBe 1
            advanceTo(120.391)
            engine.transport.calls.size shouldBe 2
            upload.handle.state shouldBe COMPLETED
            engine.log.lines(upload.id) shouldBe listOf(
                "start",
                "progress 1 10",
                "gate closed",
                "progress 1 20",
                "progress 1 70",
                "gate opened",
                "due",
                "due",
                "due",
                "ended 2 put"
            )
        }

    // A download: it shows WAITING until a slot is granted, IN_PROGRESS while the GetObject it then starts runs, and
    // wants a slot again once that ends, as after a block's cut; it records every event, and checks that it runs on its
    // coordinator's pump.
    private class DownloadingMachine(val id: TransferId) : TransferMachine {
        val events = CopyOnWriteArrayList<TransferEvent>()
        private var tag = AttemptTag(id, 0, 1)
        private var state = WAITING

        override val progress: S3TransferProgress
            get() {
                PumpDispatcher.checkCurrent()
                return S3TransferProgress(0, 100, state)
            }

        override val deadline: Long?
            get() {
                PumpDispatcher.checkCurrent()
                return null
            }

        override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
            PumpDispatcher.checkCurrent()
            events += event
            return when (event) {
                TransferEvent.Start -> listOf(TransferAction.WantSlot(tag))
                TransferEvent.SlotGranted(tag) -> {
                    state = IN_PROGRESS
                    listOf(TransferAction.StartAttempt(tag, testGet()))
                }
                is TransferEvent.AttemptEnded -> {
                    state = WAITING
                    tag = tag.copy(attempt = tag.attempt + 1)
                    listOf(TransferAction.WantSlot(tag))
                }
                else -> emptyList()
            }
        }

        // Its test asks no what-if question, so its copy is itself, as ScriptedMachine's is.
        override fun deepCopy(): TransferMachine = this
    }
}
