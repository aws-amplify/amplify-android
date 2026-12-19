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
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.IdentityIdProvider
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferControl
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.ContentRange
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.moves
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.racing
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.testGet
import com.amplifyframework.storage.s3.client.support.testPut
import com.amplifyframework.storage.s3.client.support.uploadRecord
import com.amplifyframework.storage.s3.client.support.videos
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.withThreads
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** The coordinator's inbox, pump, effects and safety nets; Swift's TransferCoordinatorTests ported where they port. */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferCoordinatorTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    fun `inputs apply in inbox order under interleaving`() = engineTest { engine ->
        // Given: a persisted transfer whose first attempt counts 40 bytes and then waits, and a second transfer whose
        // attempt waits at a gate of its own
        val second = CompletableDeferred<Unit>()
        engine.transport.script(
            PUT,
            moves(40, then = waitsFor(CompletableDeferred(), putSucceeds())),
            waitsFor(second, putSucceeds())
        )
        val first = engine.submit(engine.machine(persists = true), persisted = true)
        val other = engine.submit(engine.machine())
        runCurrent()

        // When: before the pump runs again, the first is paused, the second's attempt counts 10 bytes, the first is
        // resumed and cancelled, and the second's attempt returns
        first.operation.pause()
        checkNotNull(engine.transport.calls[1].counter).add(10)
        first.operation.resume()
        first.operation.cancel()
        second.complete(Unit)
        advanceUntilIdle()

        // Then: the machines heard every input in inbox order, the other transfer's progress between the first's
        // commands; neither of the first's two attempts reached it again (T5), and its second never sent, cancelled
        // before it started
        engine.log.interleaved(mapOf(first.id to "first", other.id to "other")) shouldBe listOf(
            "first: start",
            "other: start",
            "first: progress 1 40",
            "first: pause",
            "other: progress 1 10",
            "first: resume",
            "first: cancel",
            "other: ended 1 put"
        )
        first.handle.state shouldBe CANCELLED
        other.handle.state shouldBe COMPLETED
        engine.transport.calls.size shouldBe 2
        engine.transport.calls.first().cancelled.shouldBeTrue()
        engine.store.writes shouldBe listOf(
            "upsert ${first.id.value} 1 in_progress",
            "upsert ${first.id.value} 2 paused",
            "upsert ${first.id.value} 3 in_progress",
            "upsert ${first.id.value} 4 cancelled"
        )
    }

    @Test
    fun `commands from many threads reach the machine in the order they entered the inbox`() = engineTest { engine ->
        // Given: a running transfer, whose handle's commands are also recorded as they enter the inbox
        val order = ConcurrentLinkedQueue<TransferCommand>()
        engine.transport.script(PUT, *Array(201) { waitsFor(CompletableDeferred(), putSucceeds()) })
        val machine = engine.machine(id = TransferId.random())
        val recorded = object : TransferControl {
            override fun send(id: TransferId, command: TransferCommand) {
                order += command
                engine.coordinator.control.send(id, command)
            }

            override fun taken(id: TransferId) = engine.coordinator.control.taken(id)
        }
        val handle = TransferHandle<S3UploadResult>(machine.id, EngineHarness.WAITING, recorded, engine.delivery)
        val request =
            TransferRequest(machine.id, null, machine, HandleRef.upload(handle), S3Operation(handle), engine.context)
        engine.coordinator.submit(request)
        runCurrent()

        // When: 8 threads each send 25 pauses and resumes at once
        withThreads(8) { threads ->
            racing(threads, 8) { index ->
                repeat(25) {
                    handle.command(if ((index + it) % 2 == 0) TransferCommand.PAUSE else TransferCommand.RESUME)
                }
            }
        }
        advanceUntilIdle()

        // Then: the machine heard every command, in the order the handle's lock let them into the inbox
        val commands = engine.log.lines(machine.id).filter { it == "pause" || it == "resume" }
        commands shouldBe order.map { it.name.lowercase() }
        order.size shouldBe 200
    }

    @Test
    fun `a second submit of a transfer's ID fails its own handle, and the first carries on`() = engineTest { engine ->
        // Given: a running transfer, whose attempt waits
        val gate = CompletableDeferred<Unit>()
        engine.transport.script(PUT, waitsFor(gate, putSucceeds()))
        val first = engine.submit(engine.machine())
        runCurrent()

        // When: another transfer with its ID is submitted
        val duplicate = engine.submit(engine.machine(id = first.id))
        runCurrent()

        // Then: the second handle failed with the duplicate-ID error; the first is still in progress, and its
        // machine heard only its own start
        duplicate.handle.state shouldBe FAILED
        duplicate.operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3UnknownException>().run {
            message shouldBe "The transfer could not start because another transfer has its ID."
        }
        first.handle.state shouldBe IN_PROGRESS
        engine.log.lines(first.id) shouldBe listOf("start")

        // And: it completes
        gate.complete(Unit)
        advanceUntilIdle()
        first.handle.state shouldBe COMPLETED
    }

    @Test
    fun `an effect cancelled before it starts still reports once`() = engineTest { engine ->
        // Given: a machine that, given its slot, starts an attempt and stops it in one step, before its effect can start
        val id = TransferId.random()
        val tag = AttemptTag(id, 0, 1)
        val machine = ScriptedMachine(id) { event ->
            when (event) {
                TransferEvent.Start -> listOf(TransferAction.WantSlot(tag))
                TransferEvent.SlotGranted(tag) ->
                    listOf(TransferAction.StartAttempt(tag, testPut()), TransferAction.StopAttempt(tag))
                else -> emptyList()
            }
        }

        // When
        engine.submit(machine, id)
        advanceUntilIdle()

        // Then: the effect never sent, and reported once, its stopped attempt ending interrupted and uncounted; the
        // coordinator tracks no effect
        engine.transport.calls.shouldBeEmpty()
        machine.events.filterIsInstance<TransferEvent.AttemptEnded>() shouldBe
            listOf(TransferEvent.AttemptEnded(tag, AttemptOutcome.Interrupted, countable = false))
        engine.coordinator.snapshot().effects shouldBe 0
    }

    @Test
    fun `events of a stale attempt are dropped`() = engineTest { engine ->
        // Given: a machine that, at its first attempt's first progress, cancels it and starts a second; the first
        // attempt's call goes on past its cancel, as a body already sent would, reporting more bytes and a 2xx
        val id = TransferId.random()
        val stale = AttemptTag(id, 0, 1)
        val current = AttemptTag(id, 0, 2)
        val late = CompletableDeferred<Unit>()
        engine.transport.script(
            PUT,
            {
                checkNotNull(counter).add(10)
                withContext(NonCancellable) { late.await() }
                checkNotNull(counter).add(90)
                PutOutcome("\"stale\"", null)
            },
            moves(25, then = putSucceeds("\"current\""))
        )
        val machine = ScriptedMachine(id) { event ->
            when {
                event == TransferEvent.Start -> listOf(TransferAction.WantSlot(stale))
                event == TransferEvent.SlotGranted(stale) -> listOf(TransferAction.StartAttempt(stale, testPut()))
                event is TransferEvent.Progress && event.tag == stale ->
                    listOf(TransferAction.CancelAttempt(stale), TransferAction.WantSlot(current))
                event == TransferEvent.SlotGranted(current) -> listOf(TransferAction.StartAttempt(current, testPut()))
                else -> emptyList()
            }
        }
        engine.submit(machine, id)
        runCurrent()

        // When: the first attempt's call reports after its cancel
        late.complete(Unit)
        advanceUntilIdle()

        // Then: the machine heard the first attempt's first progress, then only the second attempt's events (T5)
        machine.events.toList() shouldBe listOf(
            TransferEvent.Start,
            TransferEvent.SlotGranted(stale),
            TransferEvent.Progress(stale, 10),
            TransferEvent.SlotGranted(current),
            TransferEvent.Progress(current, 25),
            TransferEvent.AttemptEnded(current, AttemptOutcome.Put(PutOutcome("\"current\"", null)), countable = true)
        )
    }

    @Test
    fun `a stale download attempt's late response is dropped`() = engineTest { engine ->
        // Given: a download machine that, at its first attempt's first progress, cancels it and starts a second; the
        // first attempt's call goes on past its cancel, and only then reports its response
        val id = TransferId.random()
        val stale = AttemptTag(id, 0, 1)
        val current = AttemptTag(id, 0, 2)
        val late = CompletableDeferred<Unit>()
        val response = ObjectResponse(200, "\"pin\"", null, 100, null, null, null, emptyMap())
        engine.transport.script(
            GET,
            {
                checkNotNull(counter).add(10)
                withContext(NonCancellable) { late.await() }
                checkNotNull(counter).respond(response)
                GetOutcome(response, 10)
            },
            waitsFor(CompletableDeferred(), returning(GetOutcome(response, 100)))
        )
        val machine = ScriptedMachine(id) { event ->
            when {
                event == TransferEvent.Start -> listOf(TransferAction.WantSlot(stale))
                event == TransferEvent.SlotGranted(stale) -> listOf(TransferAction.StartAttempt(stale, testGet()))
                event is TransferEvent.Progress && event.tag == stale ->
                    listOf(TransferAction.CancelAttempt(stale), TransferAction.WantSlot(current))
                event == TransferEvent.SlotGranted(current) -> listOf(TransferAction.StartAttempt(current, testGet()))
                else -> emptyList()
            }
        }
        engine.submit(machine, id)
        runCurrent()

        // When: the first attempt's response comes after its cancel
        late.complete(Unit)
        advanceUntilIdle()

        // Then: both attempts were sent, and no response reached the machine, the stale one included (T5)
        engine.transport.calls.size shouldBe 2
        machine.events.filterIsInstance<TransferEvent.AttemptStarted>().shouldBeEmpty()
    }

    @Test
    fun `a stopped attempt's result still reaches its machine, and a 2xx that returned completes a paused upload`() =
        engineTest { engine ->
            // Given: two running uploads: the first's PutObject goes on past a cancel, as one S3 already answered
            // would; the second's stops when cancelled, and its next attempt succeeds
            val answered = CompletableDeferred<Unit>()
            engine.transport.script(
                PUT,
                {
                    withContext(NonCancellable) { answered.await() }
                    PutOutcome("\"etag\"", null)
                },
                waitsFor(CompletableDeferred(), putSucceeds()),
                putSucceeds()
            )
            val answeredUpload = engine.submit(engine.machine())
            val stoppedUpload = engine.submit(engine.machine())
            runCurrent()

            // When: both are paused; then the first's 2xx comes, and the second is resumed
            answeredUpload.operation.pause()
            stoppedUpload.operation.pause()
            runCurrent()
            val pausedStates = listOf(answeredUpload.handle.state, stoppedUpload.handle.state)
            answered.complete(Unit)
            advanceUntilIdle()
            val stoppedState = stoppedUpload.handle.state
            stoppedUpload.operation.resume()
            advanceUntilIdle()

            // Then: both paused; the first then completed (T7); the second's stopped attempt ended interrupted, and
            // its next attempt completed it
            pausedStates shouldBe listOf(PAUSED, PAUSED)
            engine.log.lines(answeredUpload.id) shouldBe listOf("start", "pause", "ended 1 put")
            answeredUpload.handle.state shouldBe COMPLETED
            stoppedState shouldBe PAUSED
            engine.log.lines(stoppedUpload.id) shouldBe
                listOf("start", "pause", "ended 1 interrupted", "resume", "ended 2 put")
            stoppedUpload.handle.state shouldBe COMPLETED
        }

    @Test
    fun `finishing cancels the attempts a transfer left running`() = engineTest { engine ->
        // Given: a running transfer whose machine leaves its attempt to the coordinator when it finishes
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
        val upload = engine.submit(engine.machine(cancelsItsAttempts = false))
        runCurrent()

        // When
        upload.operation.cancel()
        advanceUntilIdle()

        // Then: its handle has the cancellation, and the coordinator cancelled the attempt's call
        upload.handle.state shouldBe CANCELLED
        engine.transport.calls.single().cancelled.shouldBeTrue()
        engine.coordinator.snapshot().effects shouldBe 0
    }

    @Test
    fun `a finish cancels its key's resolution off the pump, and lets its file changes run to their end`() =
        engineTest { engine ->
            // Given: a transfer whose key resolves with an identity ID provider that waits until cancelled, noting
            // whether its cancellation ran on the pump; at a cancel, its machine deletes a partial file and finishes
            val id = TransferId.random()
            val partial = Files.createTempFile("partial", ".part").toFile()
            val handlerOnPump = ConcurrentLinkedQueue<Boolean>()
            val provider = IdentityIdProvider {
                suspendCancellableCoroutine { waiting ->
                    waiting.invokeOnCancellation { handlerOnPump += PumpDispatcher.isCurrent }
                }
            }
            val machine = ScriptedMachine(id) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.ResolveKey(S3Path.fromIdentityId { "private/$it/a" }))
                    is TransferEvent.Command -> listOf(
                        TransferAction.DeletePartial(partial),
                        TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled))
                    )
                    else -> emptyList()
                }
            }
            val upload = engine.submit(machine, id, context = testContext(provider))
            runCurrent()

            // When
            upload.operation.cancel()
            advanceUntilIdle()

            // Then: the resolution was cancelled, its handler off the pump (T10); the partial was deleted, since file
            // changes outlive their transfer; no effect is left
            upload.handle.state shouldBe CANCELLED
            handlerOnPump.toList() shouldBe listOf(false)
            partial.exists().shouldBeFalse()
            engine.coordinator.snapshot().effects shouldBe 0
        }

    @Test
    fun `a file staged for a transfer that finished first is deleted, since no machine takes it`(): TestResult {
        // Given: staging that writes each transfer's file, then ends its last step once a gate opens
        val lastStep = CompletableDeferred<Unit>()
        val files = ConcurrentLinkedQueue<File>()
        return engineTest(
            runEffect = { request ->
                if (request is EffectRequest.Stage) {
                    val file = Files.createTempFile("staged", ".data").toFile().also { files += it }
                    lastStep.await()
                    EffectOutcome.Staged(file)
                } else {
                    perform(request)
                }
            }
        ) { engine ->
            // And: two uploads, one persisted, whose machines stage their bytes at their start, want them staged until
            // they finish, and finish at a cancel
            fun staging(persisted: Boolean) = TransferId.random().let { id ->
                fun write(status: TransferStatus, reason: WriteReason) =
                    TransferAction.Persist(uploadRecord(id, status), reason).takeIf { persisted }
                ScriptedMachine(id, stages = true) { event ->
                    when (event) {
                        TransferEvent.Start -> listOfNotNull(
                            write(TransferStatus.IN_PROGRESS, WriteReason.KEY_RESOLVED),
                            TransferAction.Stage(StagingSource.Bytes(ByteArray(4)))
                        )
                        is TransferEvent.Command -> listOfNotNull(
                            write(TransferStatus.CANCELLED, WriteReason.TERMINAL),
                            TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled))
                        )
                        else -> emptyList()
                    }
                }
            }
            val machines = listOf(staging(persisted = false), staging(persisted = true))
            val memory = engine.submit(machines[0], machines[0].id)
            val saved = engine.submit(machines[1], machines[1].id, persisted = true)
            runCurrent()

            // When: both are cancelled while the persisted one's last step runs, and that step ends before the cancel
            // of its effect, which the finish sends off the pump, lands
            memory.operation.cancel()
            saved.operation.cancel()
            lastStep.complete(Unit)
            advanceUntilIdle()

            // Then: both finished cancelled; the one that isn't persisted was told its bytes stay in memory and staged
            // nothing (G9), and the persisted one's file is gone, though its result is untaken, no machine hearing of
            // it
            memory.handle.state shouldBe CANCELLED
            saved.handle.state shouldBe CANCELLED
            machines[0].events.filter { it == TransferEvent.StageSkipped }.size shouldBe 1
            machines[1].events.filter { it == TransferEvent.StageSkipped }.shouldBeEmpty()
            machines.forEach { it.events.filterIsInstance<TransferEvent.Staged>().shouldBeEmpty() }
            files.size shouldBe 1
            files.forEach { it.exists().shouldBeFalse() }
            engine.coordinator.snapshot().effects shouldBe 0
        }
    }

    @Test
    fun `after its Finish a transfer starts nothing, its clean-up runs, and a write is its machine's bug`() =
        engineTest { engine ->
            // Given: a persisted machine that, at its start, writes its terminal record and finishes, then asks for an
            // attempt, a partial file's delete and a write
            val id = TransferId.random()
            val partial = Files.createTempFile("partial", ".part").toFile()
            val machine = ScriptedMachine(id) { event ->
                if (event == TransferEvent.Start) {
                    listOf(
                        TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                        TransferAction.Persist(uploadRecord(id, TransferStatus.CANCELLED), WriteReason.TERMINAL),
                        TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled)),
                        TransferAction.StartAttempt(AttemptTag(id, 0, 1), testPut()),
                        TransferAction.DeletePartial(partial),
                        TransferAction.Persist(uploadRecord(id, TransferStatus.PAUSED), WriteReason.PAUSED)
                    )
                } else {
                    emptyList()
                }
            }

            // When
            val upload = engine.submit(machine, id, persisted = true)
            advanceUntilIdle()

            // Then: no request went out; the partial was deleted; the late write was refused as a bug, logged, and the
            // handle kept the machine's own result
            engine.transport.calls.shouldBeEmpty()
            partial.exists().shouldBeFalse()
            engine.store.writes shouldBe listOf("upsert ${id.value} 1 in_progress", "upsert ${id.value} 2 cancelled")
            upload.handle.state shouldBe CANCELLED
            val warning = "Transfer coordinator ${engine.coordinator.hash16} hit an internal error in transfer " +
                "${id.value}: java.lang.IllegalStateException."
            engine.logger.messages.map { it.second } shouldContain warning
        }

    @Test
    fun `an attempt of another transfer, or one already running, is its machine's bug`() = engineTest { engine ->
        // Given: a machine that starts an attempt of another transfer, and one that starts its attempt twice
        val foreign = TransferId.random().let { id ->
            ScriptedMachine(id) { event ->
                if (event == TransferEvent.Start) {
                    listOf(TransferAction.StartAttempt(AttemptTag(TransferId.random(), 0, 1), testPut()))
                } else {
                    emptyList()
                }
            }
        }
        val twice = TransferId.random().let { id ->
            val tag = AttemptTag(id, 0, 1)
            ScriptedMachine(id) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.WantSlot(tag))
                    TransferEvent.SlotGranted(tag) -> List(2) { TransferAction.StartAttempt(tag, testPut()) }
                    else -> emptyList()
                }
            }
        }

        // When
        val uploads = listOf(foreign, twice).map { engine.submit(it, it.id) }
        advanceUntilIdle()

        // Then: both failed with the internal error; nothing was sent, the first of the two attempts cancelled before
        // it started, and no effect is left
        uploads.forEach { upload ->
            upload.handle.state shouldBe FAILED
            upload.operation.result().shouldBeFailure().error.message shouldBe
                "The transfer failed because of an internal error."
        }
        engine.transport.calls.shouldBeEmpty()
        engine.coordinator.snapshot().effects shouldBe 0
    }

    @Test
    fun `one abort per upload ID runs at a time, and a later one is sent once it ends`() = engineTest { engine ->
        // Given: an abort of upload-1 that waits, and machines that each abort upload-1 at their start
        val firstAbort = CompletableDeferred<Unit>()
        engine.transport.script(ABORT, waitsFor(firstAbort, returning(Unit)), returning(Unit))
        val request = AbortRequest(ObjectTarget(photos, "public/a.txt", accelerate = false), "upload-1")
        fun aborting() = ScriptedMachine { event ->
            if (event == TransferEvent.Start) listOf(TransferAction.AbortUpload(request)) else emptyList()
        }

        // When: two ask while the first abort runs, and a third once it has ended
        listOf(aborting(), aborting()).forEach { engine.submit(it, it.id) }
        runCurrent()
        val inFlight = engine.coordinator.snapshot().abortsInFlight
        firstAbort.complete(Unit)
        advanceUntilIdle()
        aborting().let { engine.submit(it, it.id) }
        advanceUntilIdle()

        // Then: the second was refused while the first ran (T4); the third was sent; none is in flight now
        inFlight shouldBe setOf("upload-1")
        engine.transport.calls.count { it.operation == ABORT } shouldBe 2
        engine.coordinator.snapshot().abortsInFlight.shouldBeEmpty()
    }

    @Test
    fun `machines run on the pump, and app code, collectors and waiters never do`() = engineTest { engine ->
        // Given: a transfer whose key comes from an identity ID provider, collected on the delivery lane and by an
        // unconfined collector, and awaited
        val seen = ConcurrentLinkedQueue<Pair<String, Boolean>>()
        val provider = IdentityIdProvider {
            seen += "provider" to PumpDispatcher.isCurrent
            "us-east-1:abcd"
        }
        val machine = TestTransferMachine(engine.log, resolves = S3Path.fromIdentityId { "private/$it/a.txt" }) {
            seen += "machine" to PumpDispatcher.isCurrent
        }
        engine.transport.script(PUT, moves(50, then = putSucceeds()))
        val upload = engine.submit(machine, context = testContext(provider))
        launch { upload.operation.progress.collect { seen += "collector" to PumpDispatcher.isCurrent } }
        launch(Dispatchers.Unconfined) {
            upload.operation.progress.collect { seen += "unconfined collector" to PumpDispatcher.isCurrent }
        }
        val waiter = async { upload.operation.result().also { seen += "waiter" to PumpDispatcher.isCurrent } }

        // When
        advanceUntilIdle()

        // Then: the transfer completed; every machine call ran on the pump, and nothing else did (T10)
        waiter.await().shouldBeSuccess()
        seen.map { it.first }.toSet() shouldContainAll
            setOf("provider", "machine", "collector", "unconfined collector", "waiter")
        seen.filter { it.first == "machine" }.all { it.second }.shouldBeTrue()
        seen.filter { it.first != "machine" }.any { it.second }.shouldBeFalse()
    }

    @Test
    fun `a key resolves in an effect with its client's provider, and the provider's failure fails the transfer`() =
        engineTest { engine ->
            // Given: two transfers whose paths come from their clients' identity ID providers, one of which fails
            engine.transport.script(PUT, putSucceeds())
            val path = S3Path.fromIdentityId { "private/$it/a.txt" }
            val resolved = engine.submit(
                TestTransferMachine(engine.log, resolves = path),
                context = testContext(IdentityIdProvider { "us-east-1:abcd" })
            )
            val refused = engine.submit(
                TestTransferMachine(engine.log, resolves = path),
                context = testContext(IdentityIdProvider { throw IOException("offline") })
            )

            // When
            advanceUntilIdle()

            // Then: the first resolved and uploaded; the second failed as its provider's failure maps
            engine.log.lines(resolved.id) shouldBe listOf("start", "resolved", "ended 1 put")
            engine.log.lines(refused.id) shouldBe listOf("start", "resolve failed")
            refused.operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CredentialsException>()
        }

    @Test
    fun `a download's response reaches its machine before its body's bytes, and progress inputs coalesce`() =
        engineTest { engine ->
            // Given: a download whose response is reported, then its body in two chunks, before the call returns
            val id = TransferId.random()
            val tag = AttemptTag(id, 0, 1)
            val response = ObjectResponse(206, "\"pin\"", null, 100, ContentRange(0, 99, 1_000), null, null, emptyMap())
            engine.transport.script(GET, {
                checkNotNull(counter).respond(response)
                checkNotNull(counter).add(64)
                checkNotNull(counter).add(36)
                GetOutcome(response, 100)
            })
            val machine = ScriptedMachine(id) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.WantSlot(tag))
                    TransferEvent.SlotGranted(tag) -> listOf(TransferAction.StartAttempt(tag, testGet()))
                    else -> emptyList()
                }
            }

            // When
            engine.submit(machine, id)
            advanceUntilIdle()

            // Then: the response first, then one progress for both chunks (G4), then the attempt's end
            machine.events.toList() shouldBe listOf(
                TransferEvent.Start,
                TransferEvent.SlotGranted(tag),
                TransferEvent.AttemptStarted(tag, response),
                TransferEvent.Progress(tag, 100),
                TransferEvent.AttemptEnded(tag, AttemptOutcome.Get(GetOutcome(response, 100)), countable = true)
            )
        }

    @Test
    fun `a transfer that isn't persisted is cancelled once its operation is released, and a persisted one runs on`() =
        engineTest { engine ->
            // Given: two running transfers, one persisted, whose attempts wait
            val savedGate = CompletableDeferred<Unit>()
            engine.transport.script(
                PUT,
                waitsFor(CompletableDeferred(), putSucceeds()),
                waitsFor(savedGate, putSucceeds())
            )
            val memory = engine.submit(engine.machine())
            val saved = engine.submit(engine.machine(persists = true), persisted = true)
            runCurrent()

            // When: the app lets go of both operations, and the coordinator applies its next input
            engine.release(memory.id)
            engine.release(saved.id)
            engine.coordinator.quiesce()
            advanceUntilIdle()

            // Then: the one that isn't persisted was cancelled, its call too, since nothing could get its result, and
            // forgotten; the persisted one runs on, to be listed (D36)
            engine.log.lines(memory.id) shouldBe listOf("start", "cancel")
            memory.handle.state shouldBe CANCELLED
            engine.transport.calls.first().cancelled.shouldBeTrue()
            engine.coordinator.snapshot().transfers shouldBe listOf(saved.id)
            saved.handle.state shouldBe IN_PROGRESS
            savedGate.complete(Unit)
            advanceUntilIdle()
            saved.handle.state shouldBe COMPLETED
        }

    @Test
    fun `a delivered transfer with no record is forgotten at once, persisted or not, as no list can show it`() =
        engineTest { engine ->
            // Given: a transfer that isn't persisted, which completes, and a persisted one whose key never resolves
            engine.transport.script(PUT, putSucceeds())
            val memory = engine.submit(engine.machine())
            val unresolved = engine.submit(
                TestTransferMachine(engine.log, persists = true, resolves = S3Path.fromIdentityId { "private/$it/a" }),
                persisted = true,
                context = testContext(IdentityIdProvider { throw IOException("offline") })
            )
            advanceUntilIdle()
            val beforeTaken = engine.coordinator.snapshot().transfers

            // When: only the persisted one's result is taken
            unresolved.operation.result().shouldBeFailure()
            advanceUntilIdle()

            // Then: both were forgotten once delivered, before any result() call, as Swift's closeRecord forgets a
            // transfer with no record; nothing was written for the persisted one, whose handle still had its failure
            memory.handle.state shouldBe COMPLETED
            beforeTaken.shouldBeEmpty()
            engine.coordinator.snapshot().transfers.shouldBeEmpty()
            engine.store.log shouldBe listOf("open", "load")
        }

    @Test
    fun `a release reaches the coordinator whose queue tracks its operation, whichever settles first`() =
        engineTest { engine ->
            // Given: a transfer that isn't persisted running in the videos scope's coordinator, and one in photos'
            val videosCoordinator = engine.runtime.registry.coordinator(videos)
            engine.transport.script(
                PUT,
                waitsFor(CompletableDeferred(), putSucceeds()),
                waitsFor(CompletableDeferred(), putSucceeds())
            )
            val photo = engine.submit(engine.machine())
            val video = engine.submit(engine.machine(), coordinator = videosCoordinator)
            runCurrent()

            // When: the video's operation is released, and the photos coordinator settles before the videos one
            engine.release(video.id)
            engine.coordinator.quiesce()
            videosCoordinator.quiesce()
            advanceUntilIdle()

            // Then: the videos coordinator, its own release queue told, cancelled it; the photo runs on
            video.handle.state shouldBe CANCELLED
            photo.handle.state shouldBe IN_PROGRESS
        }

    @Test
    fun `a coordinator runs in its own context, whoever built it`() = engineTest { engine ->
        // Given: a caller whose context sets a thread-local, which builds the scope's coordinator and submits to it
        val callers = ThreadLocal<String?>()
        val seen = ConcurrentLinkedQueue<String>()
        engine.transport.script(PUT, putSucceeds())
        val upload = withContext(callers.asContextElement("caller")) {
            engine.submit(TestTransferMachine(engine.log) { seen += callers.get() ?: "none" })
        }

        // When
        advanceUntilIdle()

        // Then: the machine never ran with the caller's thread-local, at its start, its slot or its end: the pump
        // inherited nothing of its context
        upload.handle.state shouldBe COMPLETED
        seen.toList() shouldBe listOf("none", "none", "none")
    }

    @Test
    fun `submits and registrations bind each client's context once, oldest first`() = engineTest { engine ->
        // Given: three clients' contexts
        val first = testContext()
        val second = testContext()
        val registered = testContext()
        engine.transport.script(PUT, putSucceeds(), putSucceeds(), putSucceeds())

        // When: the first submits twice and the second once; the third registers for the scope, and the first again
        engine.submit(engine.machine(), context = first)
        engine.submit(engine.machine(), context = first)
        engine.submit(engine.machine(), context = second)
        engine.runtime.registry.register(registered, setOf(engine.coordinator.scope))
        engine.runtime.registry.register(first, setOf(engine.coordinator.scope))
        advanceUntilIdle()

        // Then: each bound once, in order, and none of them twice among the contexts a rebuilt transfer may take
        val snapshot = engine.coordinator.snapshot()
        snapshot.boundContexts shouldBe listOf(first, second, registered)
        snapshot.contexts shouldBe listOf(first, second, registered)
    }

    @Test
    fun `a context registered before its coordinator was built is one a rebuilt transfer may take, after the bound`() =
        engineTest { engine ->
            // Given: a client's context registered for the scope before its coordinator exists
            val registered = testContext()
            engine.runtime.registry.register(registered, setOf(photos))

            // When: another client submits a transfer
            engine.transport.script(PUT, putSucceeds())
            engine.submit(engine.machine())
            advanceUntilIdle()

            // Then: the submitting client's context is the one bound; the registered one follows it (§5.10)
            val snapshot = engine.coordinator.snapshot()
            snapshot.boundContexts shouldBe listOf(engine.context)
            snapshot.contexts shouldBe listOf(engine.context, registered)
        }

    @Test
    fun `a halt while the pump runs stops it before its next queued input`() = engineTest { engine ->
        // Given: two running transfers; the first's machine halts its coordinator when paused, as a process death
        // landing while the pump applies a batch of inputs would
        engine.transport.script(
            PUT,
            waitsFor(CompletableDeferred(), putSucceeds()),
            waitsFor(CompletableDeferred(), putSucceeds())
        )
        val first = engine.submit(
            TestTransferMachine(engine.log) {
                if (it == TransferEvent.Command(TransferCommand.PAUSE)) engine.coordinator.halt()
            }
        )
        val second = engine.submit(engine.machine())
        runCurrent()

        // When: both are paused before the pump runs again
        first.operation.pause()
        second.operation.pause()
        advanceUntilIdle()

        // Then: the first's pause was applied; the second's, queued behind it, never was
        engine.log.lines(first.id) shouldBe listOf("start", "pause")
        engine.log.lines(second.id) shouldBe listOf("start")
    }

    @Test
    fun `an Inspect action runs the engine's own inspector, and its machine gets the identity`() {
        // Given: an engine whose inspector records what it was asked about, and a machine that inspects its source
        val asked = ConcurrentLinkedQueue<File>()
        val identity = SourceIdentity(size = 7, mtimeNs = 1, ctimeNs = 2, inode = 3, device = 65_056, mode = 0x81A4)
        val inspector = object : FileInspector {
            override fun inspect(file: File): SourceIdentity = identity.also { asked += file }

            override fun isSameFile(stored: SourceIdentity, now: SourceIdentity, file: File) = stored == now
        }
        engineTest(inspector = inspector) { engine ->
            val id = TransferId.random()
            val source = File("/data/user/0/com.example/files/a.jpg")
            val uploaded = TransferValue.Upload(S3UploadResult(S3Item("a.jpg")))
            val machine = ScriptedMachine(id) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.Inspect(source))
                    is TransferEvent.Inspected -> listOf(TransferAction.Finish(Result.Success(uploaded)))
                    else -> emptyList()
                }
            }

            // When
            val upload = engine.submit(machine, id)
            advanceUntilIdle()

            // Then: the environment's inspector ran for the source, and the machine got its identity
            asked.toList() shouldBe listOf(source)
            machine.events shouldContain TransferEvent.Inspected(identity)
            upload.handle.state shouldBe COMPLETED
        }
    }
}
