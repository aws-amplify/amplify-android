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

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.HEAD
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.PartGates
import com.amplifyframework.storage.s3.client.support.PartsMachine
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.Submitted
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.partsMade
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.testGet
import com.amplifyframework.storage.s3.client.support.testPut
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The scope's one cap of four data-request slots and how it shares them between transfers (D45, G4); Swift's
 * PartSlotTests ported by name, where Swift caps parts only and Android caps every data request.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferSlotsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private fun EngineHarness.parts(key: String, parts: Int): Pair<PartsMachine, Submitted> {
        val machine = PartsMachine(TransferId.random(), key, parts, log)
        return machine to submit(machine, machine.id)
    }

    private suspend fun EngineHarness.slotsInUse() = coordinator.snapshot().slotsInUse

    @Test
    fun `one cap holds across two transfers and the slots even out`() = engineTest { engine ->
        // Given: an upload A of six parts, whose parts 1 to 4 run, then an upload B of three parts to the same bucket
        val gates = PartGates()
        engine.transport.script(UPLOAD_PART, *Array(9) { gates.answer })
        val (_, first) = engine.parts("a.mov", 6)
        runCurrent()
        val (_, second) = engine.parts("b.mov", 3)
        runCurrent()
        partsMade(engine.transport) shouldContainExactlyInAnyOrder (1..4).map { "a.mov" to it }
        engine.slotsInUse() shouldBe 4

        // When / Then: A's parts 1, 2, 3 and 4 complete in turn, then B's part 1; each freed slot goes to the upload
        // holding fewest, so B's parts 1 and 2 start, then A's parts 5 and 6, once A holds fewer, then B's part 3, the
        // only part left to start; four parts run after each
        val steps = listOf(
            "a.mov" to 1 to ("b.mov" to 1),
            "a.mov" to 2 to ("b.mov" to 2),
            "a.mov" to 3 to ("a.mov" to 5),
            "a.mov" to 4 to ("a.mov" to 6),
            "b.mov" to 1 to ("b.mov" to 3)
        )
        steps.forEach { (done, next) ->
            withClue("after $done") {
                gates.upload(done.first, done.second)
                runCurrent()
                partsMade(engine.transport).last() shouldBe next
                engine.slotsInUse() shouldBe 4
            }
        }

        // And: every part left uploads, and both complete, with nine parts sent and never more than four at once
        listOf("a.mov" to 5, "a.mov" to 6, "b.mov" to 2, "b.mov" to 3).forEach { gates.upload(it.first, it.second) }
        advanceUntilIdle()
        first.handle.state shouldBe COMPLETED
        second.handle.state shouldBe COMPLETED
        partsMade(engine.transport).size shouldBe 9
        engine.transport.mostConcurrent shouldBe 4
        engine.slotsInUse() shouldBe 0
    }

    @Test
    fun `between transfers holding as few slots the earliest submitted gets the slot`() = engineTest { engine ->
        // Given: an upload A of six parts, whose parts 1 to 4 run, then uploads B and C of three parts each,
        // submitted in that order, which hold no slot
        val gates = PartGates()
        engine.transport.script(UPLOAD_PART, *Array(12) { gates.answer })
        val uploads = listOf("a.mov" to 6, "b.mov" to 3, "c.mov" to 3).map { (key, parts) ->
            engine.parts(key, parts).second.also { runCurrent() }
        }
        partsMade(engine.transport) shouldContainExactlyInAnyOrder (1..4).map { "a.mov" to it }

        // When / Then: A's parts 1, 2 and 3 complete in turn: the first freed slot goes to B's part 1, since B and C
        // hold none and B came first; the second to C's part 1, which holds fewest; the third to A's part 5, since A,
        // B and C hold one each and A came first
        listOf(1 to ("b.mov" to 1), 2 to ("c.mov" to 1), 3 to ("a.mov" to 5)).forEach { (part, next) ->
            withClue("after A's part $part") {
                gates.upload("a.mov", part)
                runCurrent()
                partsMade(engine.transport).last() shouldBe next
            }
        }

        // And: each is cancelled, and ends cancelled, holding no slot
        uploads.forEach { it.operation.cancel() }
        advanceUntilIdle()
        uploads.forEach { it.handle.state shouldBe CANCELLED }
        engine.slotsInUse() shouldBe 0
    }

    @Test
    fun `a paused upload's slots go to another transfer at once, and its resume takes the slots left`() =
        engineTest { engine ->
            // Given: an upload A of four parts, whose four parts run and go on past a cancel, as parts S3 is
            // answering would, and an upload B of two parts waiting for a slot
            val gates = PartGates(holdThroughCancel = true)
            engine.transport.script(UPLOAD_PART, *Array(8) { gates.answer })
            val (aMachine, first) = engine.parts("a.mov", 4)
            runCurrent()
            val (_, second) = engine.parts("b.mov", 2)
            runCurrent()
            partsMade(engine.transport) shouldContainExactlyInAnyOrder (1..4).map { "a.mov" to it }

            // When: A is paused
            first.operation.pause()
            runCurrent()

            // Then: B's two parts run at once, while A's stopped parts are still sending, so A's slots were freed by
            // the pause itself, not by its parts' ends (MC 23)
            first.handle.state shouldBe PAUSED
            partsMade(engine.transport).drop(4) shouldContainExactlyInAnyOrder listOf("b.mov" to 1, "b.mov" to 2)
            engine.transport.calls.take(4).forEach { it.ended shouldBe false }
            engine.slotsInUse() shouldBe 2
            engine.coordinator.snapshot().slotsHeld[first.id] shouldBe 0

            // When: A is resumed
            first.operation.resume()
            runCurrent()

            // Then: A's parts 1 and 2 start as their second attempts, in the two slots left
            engine.log.lines(first.id).takeLast(2) shouldContainExactlyInAnyOrder listOf("slot 1.2", "slot 2.2")
            engine.coordinator.snapshot().attempts.getValue(first.id).filter { it.attempt == 2 }.toSet() shouldBe
                setOf(aMachine.tag(1, 2), aMachine.tag(2, 2))
            engine.slotsInUse() shouldBe 4

            // And: once every part returns, the stopped parts' ETags included (T6), both complete
            (1..4).forEach { gates.upload("a.mov", it) }
            (1..2).forEach { gates.upload("b.mov", it) }
            advanceUntilIdle()
            first.handle.state shouldBe COMPLETED
            second.handle.state shouldBe COMPLETED
        }

    @Test
    fun `at most four data requests run at once across ten transfers`() = engineTest { engine ->
        // Given: ten uploads, each one PutObject of a key of its own that waits at a gate of its own
        val gates = List(10) { CompletableDeferred<Unit>() }
        engine.transport.script(PUT, *gates.map { waitsFor(it, putSucceeds()) }.toTypedArray())
        val uploads = List(10) { index ->
            engine.submit(TestTransferMachine(engine.log, key = "public/$index.txt")).also { runCurrent() }
        }

        // When: the gates open one at a time
        engine.transport.calls.size shouldBe 4
        gates.forEach { gate ->
            gate.complete(Unit)
            runCurrent()
        }
        advanceUntilIdle()

        // Then: every upload completed, each sent in the order submitted, and never more than four ran at once (G4)
        uploads.forEach { it.handle.state shouldBe COMPLETED }
        engine.transport.calls.map { (it.request as PutRequest).target.key } shouldBe List(10) { "public/$it.txt" }
        engine.transport.mostConcurrent shouldBe 4
        engine.slotsInUse() shouldBe 0
    }

    @Test
    fun `a download keeps its slot until its attempt's effect ends, an upload's is free at once`() =
        engineTest { engine ->
            // Given: four transfers holding every slot, two downloads and two uploads, whose calls go on past a
            // cancel; and a fifth upload waiting for a slot
            val held = List(5) { CompletableDeferred<Unit>() }
            val response = ObjectResponse(200, "\"etag\"", null, 100, null, null, null, emptyMap())
            engine.transport.script(GET, *held.take(2).map { holding(it, GetOutcome(response, 100)) }.toTypedArray())
            engine.transport.script(PUT, *held.drop(2).map { holding(it, PutOutcome("\"etag\"", null)) }.toTypedArray())
            val downloads = List(2) { downloader(engine).also { runCurrent() } }
            val uploads = List(2) { engine.submit(engine.machine()).also { runCurrent() } }
            val waiting = engine.submit(engine.machine())
            runCurrent()
            engine.slotsInUse() shouldBe 4

            // When: a download is cancelled
            downloads[0].operation.cancel()
            runCurrent()

            // Then: its slot stays held while its copy loop may still write (G10), so the fifth doesn't start
            downloads[0].handle.state shouldBe CANCELLED
            engine.slotsInUse() shouldBe 4
            engine.transport.calls.size shouldBe 4

            // When: its call ends
            held[0].complete(Unit)
            runCurrent()

            // Then: the slot is free, and the fifth upload starts
            engine.transport.calls.size shouldBe 5
            engine.slotsInUse() shouldBe 4

            // When: an upload is cancelled, its call still running
            uploads[0].operation.cancel()
            runCurrent()

            // Then: its slot is free at once, though its call goes on
            uploads[0].handle.state shouldBe CANCELLED
            engine.slotsInUse() shouldBe 3
            engine.transport.calls[2].ended shouldBe false
            held.drop(1).forEach { it.complete(Unit) }
            advanceUntilIdle()
            waiting.handle.state shouldBe COMPLETED
            engine.slotsInUse() shouldBe 0
        }

    @Test
    fun `a download that is stopped, or breaks, while its request runs keeps its slot until the request ends`() =
        engineTest { engine ->
            // Given: two downloads and two uploads holding every slot, whose calls go on past a cancel, the downloads'
            // machines stopping their attempt at a pause, or throwing at it; and a fifth upload waiting for a slot
            val held = List(4) { CompletableDeferred<Unit>() }
            val response = ObjectResponse(200, "\"etag\"", null, 100, null, null, null, emptyMap())
            engine.transport.script(GET, *held.take(2).map { holding(it, GetOutcome(response, 100)) }.toTypedArray())
            engine.transport.script(
                PUT,
                *held.drop(2).map { holding(it, PutOutcome("\"etag\"", null)) }.toTypedArray(),
                waitsFor(CompletableDeferred(), putSucceeds())
            )
            val stopped = downloader(engine).also { runCurrent() }
            val broken = downloader(engine, breaksAtPause = true).also { runCurrent() }
            repeat(2) { engine.submit(engine.machine()).also { runCurrent() } }
            engine.submit(engine.machine())
            runCurrent()
            engine.slotsInUse() shouldBe 4

            try {
                // When: both downloads are paused
                stopped.operation.pause()
                broken.operation.pause()
                runCurrent()

                // Then: one stopped its attempt and the other failed, but both slots stay held while their copy loops
                // may still write (G10), so the fifth doesn't start
                broken.handle.state shouldBe FAILED
                engine.slotsInUse() shouldBe 4
                engine.transport.calls.size shouldBe 4

                // When / Then: the stopped download's call ends, and its slot goes to the fifth; then the broken one's
                // does, and its slot is free
                held[0].complete(Unit)
                runCurrent()
                engine.transport.calls.size shouldBe 5
                engine.slotsInUse() shouldBe 4
                held[1].complete(Unit)
                runCurrent()
                engine.slotsInUse() shouldBe 3
            } finally {
                // Released either way, so a failure isn't hidden by a teardown waiting on the held calls
                held.forEach { it.complete(Unit) }
            }
            advanceUntilIdle()
        }

    @Test
    fun `an upload that finishes, or breaks, while its request runs frees its slot at once`() = engineTest { engine ->
        // Given: four uploads holding every slot, whose calls go on past a cancel: one whose machine finishes at a
        // cancel, leaving its attempt to the coordinator, and one whose machine throws at a pause; and two uploads
        // waiting for a slot
        val held = List(4) { CompletableDeferred<Unit>() }
        engine.transport.script(
            PUT,
            *held.map { holding(it, PutOutcome("\"etag\"", null)) }.toTypedArray(),
            *Array(2) { waitsFor(CompletableDeferred(), putSucceeds()) }
        )
        val leaving = engine.submit(engine.machine(cancelsItsAttempts = false)).also { runCurrent() }
        val broken = engine.submit(
            TestTransferMachine(engine.log) { event ->
                if (event == TransferEvent.Command(TransferCommand.PAUSE)) error("No pause.")
            }
        ).also { runCurrent() }
        repeat(2) { engine.submit(engine.machine()).also { runCurrent() } }
        repeat(2) { engine.submit(engine.machine()) }
        runCurrent()
        engine.slotsInUse() shouldBe 4

        try {
            // When: the first is cancelled and the second paused
            leaving.operation.cancel()
            broken.operation.pause()
            runCurrent()

            // Then: both ended, and their slots went to the two waiting in the same steps, though both calls go on
            leaving.handle.state shouldBe CANCELLED
            broken.handle.state shouldBe FAILED
            engine.transport.calls.size shouldBe 6
            engine.transport.calls.take(2).forEach { it.ended shouldBe false }
            engine.slotsInUse() shouldBe 4
        } finally {
            held.forEach { it.complete(Unit) }
        }
        advanceUntilIdle()
    }

    @Test
    fun `a transfer that ends while it waits for a slot leaves no want behind`() = engineTest { engine ->
        // Given: four uploads holding every slot; two transfers waiting for one, whose machines end without giving
        // their wants up, one finishing at a cancel and the other throwing at it; and an upload submitted after them
        val holders = List(4) { CompletableDeferred<Unit>() }
        engine.transport.script(PUT, *holders.map { waitsFor(it, putSucceeds()) }.toTypedArray(), putSucceeds())
        repeat(4) { engine.submit(engine.machine()) }
        fun waiter(breaks: Boolean): Submitted {
            val id = TransferId.random()
            val machine = ScriptedMachine(id) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.WantSlot(AttemptTag(id, 0, 1)))
                    TransferEvent.Command(TransferCommand.CANCEL) -> if (breaks) {
                        error("No cancel.")
                    } else {
                        listOf(TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled)))
                    }
                    else -> emptyList()
                }
            }
            return engine.submit(machine, id)
        }
        val finished = waiter(breaks = false)
        val broken = waiter(breaks = true)
        val next = engine.submit(engine.machine())
        runCurrent()

        // When: both waiting transfers are cancelled, and then a slot frees
        finished.operation.cancel()
        broken.operation.cancel()
        runCurrent()
        holders[0].complete(Unit)
        runCurrent()

        // Then: both ended and their wants went with them, so the freed slot went to the upload after them, which
        // completed, and the pump went on
        finished.handle.state shouldBe CANCELLED
        broken.handle.state shouldBe FAILED
        engine.transport.calls.size shouldBe 5
        next.handle.state shouldBe COMPLETED
        engine.coordinator.snapshot().slotWants.values.flatten().shouldBeEmpty()
    }

    @Test
    fun `between transfers holding no slot the earliest submitted gets it, whatever order they wanted in`() =
        engineTest { engine ->
            // Given: four uploads holding every slot; then a transfer A, which wants a slot only once resumed, and an
            // upload B, submitted after A, which wants one at once
            val holders = List(4) { CompletableDeferred<Unit>() }
            engine.transport.script(
                PUT,
                *holders.map { waitsFor(it, putSucceeds()) }.toTypedArray(),
                waitsFor(CompletableDeferred(), putSucceeds())
            )
            repeat(4) { engine.submit(engine.machine()) }
            runCurrent()
            val aId = TransferId.random()
            val aTag = AttemptTag(aId, 0, 1)
            val a = ScriptedMachine(aId) { event ->
                when (event) {
                    TransferEvent.Command(TransferCommand.RESUME) -> listOf(TransferAction.WantSlot(aTag))
                    TransferEvent.SlotGranted(aTag) -> listOf(TransferAction.StartAttempt(aTag, testPut("a.txt")))
                    else -> emptyList()
                }
            }
            engine.submit(a, aId)
            val b = engine.submit(engine.machine())
            runCurrent()

            // When: A is resumed, so it wants a slot after B does, and then a slot frees
            engine.coordinator.control.send(aId, TransferCommand.RESUME)
            runCurrent()
            engine.coordinator.snapshot().run {
                slotWants[aId] shouldBe listOf(aTag)
                slotWants[b.id] shouldBe listOf(b.tag())
            }
            holders[0].complete(Unit)
            runCurrent()

            // Then: the slot went to A, submitted first, and B still waits (D45)
            engine.coordinator.snapshot().run {
                slotsHeld[aId] shouldBe 1
                slotWants[b.id] shouldBe listOf(b.tag())
            }
        }

    @Test
    fun `control requests take no slot`() = engineTest { engine ->
        // Given: four uploads holding every slot
        engine.transport.script(PUT, *Array(4) { waitsFor(CompletableDeferred(), putSucceeds()) })
        repeat(4) { engine.submit(engine.machine()) }
        runCurrent()
        engine.slotsInUse() shouldBe 4

        // When: a transfer sends a HeadObject, a control request
        engine.transport.script(HEAD, returning(HeadOutcome(100, "\"etag\"", null, null)))
        val id = TransferId.random()
        val tag = AttemptTag(id, 0, 1)
        val head = AttemptRequest.Head(HeadRequest(ObjectTarget(photos, "a.txt", accelerate = false)))
        val uploaded = TransferValue.Upload(S3UploadResult(S3Item("a.txt")))
        val machine = ScriptedMachine(id) { event ->
            when (event) {
                TransferEvent.Start -> listOf(TransferAction.StartAttempt(tag, head))
                is TransferEvent.AttemptEnded -> listOf(TransferAction.Finish(Result.Success(uploaded)))
                else -> emptyList()
            }
        }
        val control = engine.submit(machine, id)
        runCurrent()

        // Then: it ran at once, beside the four
        control.handle.state shouldBe COMPLETED
        engine.transport.calls.map { it.operation } shouldContain HEAD
        engine.slotsInUse() shouldBe 4
    }

    @Test
    fun `a data request without its slot is its machine's bug`() = engineTest { engine ->
        // Given: a machine that starts a PutObject without asking for a slot
        val id = TransferId.random()
        val machine = ScriptedMachine(id) { event ->
            if (event ==
                TransferEvent.Start
            ) {
                listOf(TransferAction.StartAttempt(AttemptTag(id, 0, 1), testPut()))
            } else {
                emptyList()
            }
        }

        // When
        val upload = engine.submit(machine, id)
        advanceUntilIdle()

        // Then: it failed with the internal error, nothing was sent, and no slot is held
        upload.handle.state shouldBe FAILED
        upload.operation.result().shouldBeFailure().error.message shouldBe
            "The transfer failed because of an internal error."
        engine.transport.calls.shouldBeEmpty()
        engine.slotsInUse() shouldBe 0
    }

    @Test
    fun `a grant its machine doesn't use lapses, and granting stops until the next input`() = engineTest { engine ->
        // Given: four uploads holding every slot; then a machine that wants a slot and ignores its grant, and an upload
        // submitted after it, both waiting for one
        val holders = List(4) { CompletableDeferred<Unit>() }
        engine.transport.script(PUT, *holders.map { waitsFor(it, putSucceeds()) }.toTypedArray(), putSucceeds())
        repeat(4) { engine.submit(engine.machine()) }
        val id = TransferId.random()
        val idle = ScriptedMachine(id) { event ->
            if (event == TransferEvent.Start) listOf(TransferAction.WantSlot(AttemptTag(id, 0, 1))) else emptyList()
        }
        engine.submit(idle, id)
        val upload = engine.submit(engine.machine())
        runCurrent()

        // When: a slot frees, an input with none after it
        holders[0].complete(Unit)
        runCurrent()

        // Then: the idle machine heard its grant and took no slot, with a debug line, and having no other want it
        // stopped that settle's granting, as Swift's does: the upload after it got none
        idle.events shouldContain TransferEvent.SlotGranted(AttemptTag(id, 0, 1))
        engine.logger.messages.map { it.second } shouldContain
            "Transfer coordinator ${engine.coordinator.hash16}: transfer ${id.value} took no slot it was granted."
        engine.transport.calls.size shouldBe 4
        upload.handle.state shouldBe WAITING

        // When: the next input comes, a barrier
        engine.coordinator.quiesce()
        advanceUntilIdle()

        // Then: its settle gave the upload the slot, the upload completed, and the idle machine holds none
        engine.transport.calls.size shouldBe 5
        upload.handle.state shouldBe COMPLETED
        engine.coordinator.snapshot().slotsHeld[id] shouldBe 0
    }

    @Test
    fun `a grant that lapses with no new want goes to the transfer's next want in the same settle`() =
        engineTest { engine ->
            // Given: a machine with two wants, the first of which it no longer needs by its grant, as a multipart
            // upload's part whose stopped attempt has returned its ETag, and which then wants nothing more
            val id = TransferId.random()
            val stale = AttemptTag(id, 1, 2)
            val live = AttemptTag(id, 2, 2)
            val machine = ScriptedMachine(id) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.WantSlot(stale), TransferAction.WantSlot(live))
                    TransferEvent.SlotGranted(live) -> listOf(TransferAction.StartAttempt(live, testPut()))
                    else -> emptyList()
                }
            }
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))

            // When: it is submitted, and no other input follows
            engine.submit(machine, id)
            runCurrent()

            // Then: the first grant lapsed, and the transfer, still first in line, had the slot for its second want in
            // the same settle and sent its request, as a Swift upload given a slot starts the part it has (D45)
            machine.events.filterIsInstance<TransferEvent.SlotGranted>() shouldBe
                listOf(TransferEvent.SlotGranted(stale), TransferEvent.SlotGranted(live))
            engine.transport.calls.size shouldBe 1
            engine.slotsInUse() shouldBe 1
        }

    @Test
    fun `a transfer that finishes in its grant's step doesn't stop the granting`() = engineTest { engine ->
        // Given: four uploads holding every slot; then a transfer that fails when it is granted a slot, as a machine
        // that finds its source changed then would, and an upload submitted after it, both waiting for one
        val holders = List(4) { CompletableDeferred<Unit>() }
        engine.transport.script(PUT, *holders.map { waitsFor(it, putSucceeds()) }.toTypedArray(), putSucceeds())
        repeat(4) { engine.submit(engine.machine()) }
        val id = TransferId.random()
        val tag = AttemptTag(id, 0, 1)
        val changed = AmplifyS3TransferException("The source changed.", "Retry the upload.")
        val failing = ScriptedMachine(id) { event ->
            when (event) {
                TransferEvent.Start -> listOf(TransferAction.WantSlot(tag))
                TransferEvent.SlotGranted(tag) -> listOf(TransferAction.Finish(Result.Failure(changed)))
                else -> emptyList()
            }
        }
        val failed = engine.submit(failing, id)
        val next = engine.submit(engine.machine())
        runCurrent()

        // When: a slot frees
        holders[0].complete(Unit)
        runCurrent()

        // Then: the transfer that failed in its grant's step took nothing, and the granting went on in the same
        // settle, as Swift's does: the upload after it got the slot with no other input, and completed
        failed.handle.state shouldBe FAILED
        engine.transport.calls.size shouldBe 5
        next.handle.state shouldBe COMPLETED
        engine.logger.messages.none { "took no slot" in it.second } shouldBe true
    }

    @Test
    fun `a machine that wants a slot again at every grant can't hold the pump`() = engineTest { engine ->
        // Given: a machine that answers each grant by wanting the slot again, never starting an attempt, and that ends
        // at a cancel
        val id = TransferId.random()
        val tag = AttemptTag(id, 0, 1)
        val greedy = ScriptedMachine(id) { event ->
            when (event) {
                TransferEvent.Start, TransferEvent.SlotGranted(tag) -> listOf(TransferAction.WantSlot(tag))
                TransferEvent.Command(TransferCommand.CANCEL) ->
                    listOf(TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled)))
                else -> emptyList()
            }
        }
        fun grants() = greedy.events.count { it is TransferEvent.SlotGranted }

        // When: it is submitted, and three inputs follow, one at a time
        engine.submit(greedy, id)
        runCurrent()
        val afterSubmit = grants()
        val perInput = List(3) {
            val before = grants()
            engine.coordinator.quiesce()
            grants() - before
        }

        // Then: each input granted it once, and the pump went on
        afterSubmit shouldBe 1
        perInput shouldBe listOf(1, 1, 1)

        // And: while it keeps wanting, an upload submitted after it gets no slot, since each grant goes to the greedy
        // machine first and lapses, as in Swift; once the greedy transfer is cancelled, the upload gets its slot and
        // completes, and every grant the greedy machine had lapsed
        engine.transport.script(PUT, putSucceeds())
        val upload = engine.submit(engine.machine())
        advanceUntilIdle()
        engine.transport.calls.shouldBeEmpty()
        upload.handle.state shouldBe WAITING
        engine.coordinator.control.send(id, TransferCommand.CANCEL)
        advanceUntilIdle()
        upload.handle.state shouldBe COMPLETED
        grants() shouldBe engine.logger.messages.count { "took no slot" in it.second }
        engine.coordinator.snapshot().slotsInUse shouldBe 0
    }

    @Test
    fun `a want given up before its grant, by a cancel or a stop, is never granted and reports nothing`() =
        engineTest { engine ->
            // Given: four uploads holding every slot, a fifth waiting for one, and a transfer whose want a pause stops
            val gates = List(4) { CompletableDeferred<Unit>() }
            engine.transport.script(PUT, *gates.map { waitsFor(it, putSucceeds()) }.toTypedArray())
            repeat(4) { engine.submit(engine.machine()) }
            val waiting = engine.submit(engine.machine())
            val stoppedId = TransferId.random()
            val stoppedTag = AttemptTag(stoppedId, 0, 1)
            val stopped = ScriptedMachine(stoppedId) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.WantSlot(stoppedTag))
                    TransferEvent.Command(TransferCommand.PAUSE) -> listOf(TransferAction.StopAttempt(stoppedTag))
                    else -> emptyList()
                }
            }
            engine.submit(stopped, stoppedId)
            runCurrent()
            engine.coordinator.snapshot().run {
                slotWants[waiting.id] shouldBe listOf(waiting.tag())
                slotWants[stoppedId] shouldBe listOf(stoppedTag)
            }

            // When: the fifth is paused, which cancels its want, and the other paused, which stops its want; then the
            // slots free up
            waiting.operation.pause()
            engine.coordinator.control.send(stoppedId, TransferCommand.PAUSE)
            runCurrent()
            gates.forEach { it.complete(Unit) }
            advanceUntilIdle()

            // Then: neither was granted or sent, and their wants are gone; the stopped one, which never started,
            // reported nothing
            waiting.handle.state shouldBe PAUSED
            engine.transport.calls.size shouldBe 4
            engine.coordinator.snapshot().run {
                slotWants[waiting.id].orEmpty().shouldBeEmpty()
                slotWants[stoppedId].orEmpty().shouldBeEmpty()
            }
            engine.log.lines(waiting.id) shouldContainExactly listOf("start", "pause")
            stopped.events.filterIsInstance<TransferEvent.SlotGranted>().shouldBeEmpty()
            stopped.events.filterIsInstance<TransferEvent.AttemptEnded>().shouldBeEmpty()
        }

    // An answer whose call goes on past a cancel, as one S3 is answering would, until [gate] opens; it returns [value].
    private fun holding(gate: CompletableDeferred<Unit>, value: Any): Answer = {
        withContext(NonCancellable) { gate.await() }
        value
    }

    // A download machine: it wants a slot, starts a GetObject with it, and ends with its attempt; a pause stops its
    // attempt, or throws if it [breaksAtPause], as a machine's bug would; a cancel cancels its attempt and ends it
    // cancelled.
    private fun downloader(engine: EngineHarness, breaksAtPause: Boolean = false): Submitted {
        val id = TransferId.random()
        val tag = AttemptTag(id, 0, 1)
        val machine = ScriptedMachine(id) { event ->
            when (event) {
                TransferEvent.Start -> listOf(TransferAction.WantSlot(tag))
                TransferEvent.SlotGranted(tag) -> listOf(TransferAction.StartAttempt(tag, testGet()))
                TransferEvent.Command(TransferCommand.PAUSE) ->
                    if (breaksAtPause) error("No pause.") else listOf(TransferAction.StopAttempt(tag))
                TransferEvent.Command(TransferCommand.CANCEL) ->
                    listOf(
                        TransferAction.CancelAttempt(tag),
                        TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled))
                    )
                else -> emptyList()
            }
        }
        return engine.submit(machine, id)
    }
}
