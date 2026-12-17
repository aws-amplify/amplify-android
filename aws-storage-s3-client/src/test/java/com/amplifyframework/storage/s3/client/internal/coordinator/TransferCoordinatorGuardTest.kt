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
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.downloadRecord
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.moves
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.testPut
import com.amplifyframework.storage.s3.client.support.uploadRecord
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The per-input guard (§5.5): a bug in an input fails that input's transfer, whatever the bug throws and wherever in
 * the input it throws, and never the pump; the failed transfer's record is written failed first (T3), and its files go.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferCoordinatorGuardTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val internalError = "The transfer failed because of an internal error."

    @Test
    fun `a throwing apply fails only its transfer, writes its record failed, and the pump carries on`() =
        engineTest { engine ->
            // Given: a persisted transfer whose machine throws, with a message naming its key, at its attempt's
            // progress, and whose attempt then waits
            val secret = "private/us-east-1:abcd/secret.jpg"
            engine.transport.script(
                PUT,
                moves(40, then = waitsFor(CompletableDeferred(), putSucceeds())),
                putSucceeds()
            )
            val broken = TestTransferMachine(engine.log, persists = true, key = secret) {
                if (it is TransferEvent.Progress) error("No progress for $secret")
            }
            val failed = engine.submit(broken, persisted = true)
            runCurrent()

            // When: another transfer runs after it
            val other = engine.submit(engine.machine())
            advanceUntilIdle()

            // Then: the broken transfer failed with an internal error that names no key, after its record was
            // written failed; its attempt was cancelled; the other completed; the warning names only the class
            failed.handle.state shouldBe FAILED
            engine.store.upserted.last { it.id == failed.id }.run {
                status shouldBe TransferStatus.FAILED
                revision shouldBe 2
                lastError?.description shouldBe internalError
            }
            engine.transport.calls.first().cancelled shouldBe true
            other.handle.state shouldBe COMPLETED
            val error = failed.operation.result().shouldBeFailure().error
            error.shouldBeInstanceOf<AmplifyS3UnknownException>()
            error.message shouldBe internalError
            error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe IllegalStateException::class.java.name
            error.stackTraceToString() shouldNotContain secret
            engine.logger.messages.filter { it.first == LogLevel.Warn }.map { it.second } shouldBe listOf(
                "Transfer coordinator ${engine.coordinator.hash16} hit an internal error in transfer " +
                    "${failed.id.value}: java.lang.IllegalStateException."
            )
        }

    @Test
    fun `a throwing apply's failure reaches its handle only once its failed record is saved`() = engineTest { engine ->
        // Given: a store that holds a transfer's failed record, and a persisted transfer whose machine throws at its
        // attempt's progress
        val failedWrite = CompletableDeferred<Unit>()
        engine.store.holding = { line -> failedWrite.takeIf { line.endsWith(" 2 failed") } }
        engine.transport.script(PUT, moves(40, then = waitsFor(CompletableDeferred(), putSucceeds())))
        val broken = TestTransferMachine(engine.log, persists = true) {
            if (it is TransferEvent.Progress) error("No progress.")
        }
        val failed = engine.submit(broken, persisted = true)

        // When: the coordinator runs while the store holds that write, and again once it saves it
        advanceUntilIdle()
        val stateWhileHeld = failed.handle.state
        val pendingWhileHeld = engine.coordinator.snapshot().pendingWrites
        failedWrite.complete(Unit)
        advanceUntilIdle()

        // Then: the handle had no result while its failed record went unsaved (T3), and has the internal error since
        stateWhileHeld shouldBe IN_PROGRESS
        pendingWhileHeld shouldBe 1
        failed.handle.state shouldBe FAILED
        failed.operation.result().shouldBeFailure().error.message shouldBe internalError
    }

    @Test
    fun `an Error from a machine fails only its transfer, and a release poll that throws is only logged`() =
        engineTest { engine ->
            // Given: a transfer whose machine calls TODO() at its attempt's progress, and a coordinator whose release
            // queue throws at its next poll, after that transfer has failed
            engine.transport.script(
                PUT,
                moves(40, then = waitsFor(CompletableDeferred(), putSucceeds())),
                putSucceeds()
            )
            val broken = TestTransferMachine(engine.log) { if (it is TransferEvent.Progress) TODO("No progress yet.") }
            val failed = engine.submit(broken)
            runCurrent()
            engine.releaseQueues.single().failingPolls.set(1)

            // When: another transfer runs after them
            val other = engine.submit(engine.machine())
            advanceUntilIdle()

            // Then: the broken one failed with the internal error over the Error's class; the poll's failure was
            // logged, naming no transfer; the other completed
            failed.handle.state shouldBe FAILED
            failed.operation.result().shouldBeFailure().error.cause.shouldBeInstanceOf<RedactedCause>()
                .className shouldBe NotImplementedError::class.java.name
            engine.logger.messages.map { it.second } shouldContain
                "Transfer coordinator ${engine.coordinator.hash16} hit an internal error: java.lang.IllegalStateException."
            other.handle.state shouldBe COMPLETED
        }

    @Test
    fun `a machine that throws at an effect's result fails that transfer`() = engineTest { engine ->
        // Given: a persisted transfer whose machine throws when its attempt ends
        engine.transport.script(PUT, putSucceeds())
        val broken = TestTransferMachine(engine.log, persists = true) {
            if (it is TransferEvent.AttemptEnded) error("No end.")
        }

        // When
        val failed = engine.submit(broken, persisted = true)
        advanceUntilIdle()

        // Then: the guard failed that transfer, with its record written failed at the next revision
        failed.handle.state shouldBe FAILED
        failed.operation.result().shouldBeFailure().error.message shouldBe internalError
        engine.store.upserted.last().run {
            status shouldBe TransferStatus.FAILED
            revision shouldBe 2
        }
    }

    @Test
    fun `a submit whose machine throws before its transfer is taken in fails its own handle`() = engineTest { engine ->
        // Given: a machine whose progress throws from the start
        val id = TransferId.random()
        val machine = object : TransferMachine {
            override val progress: S3TransferProgress
                get() = error("No progress at all.")

            override val deadline: Long?
                get() = null

            override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> = emptyList()

            override fun deepCopy(): TransferMachine = this
        }

        // When
        val upload = engine.submit(machine, id)
        advanceUntilIdle()

        // Then: its own handle failed with the internal error, and the coordinator holds nothing of it
        upload.handle.state shouldBe FAILED
        upload.operation.result().shouldBeFailure().error.message shouldBe internalError
        engine.coordinator.snapshot().transfers.shouldBeEmpty()
    }

    @Test
    fun `a machine whose progress throws once it has finished still has its handle finished, persisted or not`() =
        engineTest { engine ->
            // Given: two machines that fail at their start, the persisted one writing its records first, and whose
            // progress throws from then on, as a machine with a bug in its finished state might
            val memory = FinishThenBreak(TransferId.random(), persists = false)
            val saved = FinishThenBreak(TransferId.random(), persists = true)

            // When
            val memoryUpload = engine.submit(memory, memory.id)
            val savedUpload = engine.submit(saved, saved.id, persisted = true)
            advanceUntilIdle()
            val held = engine.coordinator.snapshot().transfers

            // Then: each handle has its machine's own failure, at its last snapshot; the one that isn't persisted is
            // forgotten, and the persisted one kept for its result to be taken
            listOf(memoryUpload, savedUpload).forEach { upload ->
                upload.handle.state shouldBe FAILED
                upload.operation.result().shouldBeFailure().error.message shouldBe "It failed."
            }
            held shouldBe listOf(saved.id)
        }

    @Test
    fun `a machine that throws when told its terminal write is saved still has its handle finished`() =
        engineTest { engine ->
            // Given: a persisted machine that writes its terminal record, asking to be told once it is saved, and
            // throws when told
            val id = TransferId.random()
            val machine = ScriptedMachine(id) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(
                        TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                        TransferAction.Persist(
                            uploadRecord(id, TransferStatus.FAILED),
                            WriteReason.TERMINAL,
                            confirm = true
                        )
                    )
                    is TransferEvent.Saved -> error("No confirmation expected.")
                    else -> emptyList()
                }
            }

            // When
            val upload = engine.submit(machine, id, persisted = true)
            advanceUntilIdle()
            val writes = engine.store.writes

            // Then: the guard failed it with the internal error, writing nothing more over its terminal record
            upload.handle.state shouldBe FAILED
            upload.operation.result().shouldBeFailure().error.message shouldBe internalError
            writes shouldBe listOf("upsert ${id.value} 1 in_progress", "upsert ${id.value} 2 failed")
        }

    @Test
    fun `a machine that threw is asked nothing again, and its transfer still fails`() = engineTest { engine ->
        // Given: a machine that throws at its attempt's first progress, and whose progress throws from then on
        engine.transport.script(PUT, moves(40, then = waitsFor(CompletableDeferred(), putSucceeds())))
        val machine = BreakingMachine(TransferId.random())

        // When
        val upload = engine.submit(machine, machine.id)
        advanceUntilIdle()

        // Then: its attempt was sent; the guard failed it without reading the broken machine, at its last published
        // snapshot
        engine.transport.calls.size shouldBe 1
        upload.handle.state shouldBe FAILED
        upload.handle.snapshot shouldBe S3TransferProgress(0, 100, FAILED)
    }

    @Test
    fun `a broken transfer's files go once its failed record is saved, and before that record goes`() =
        engineTest { engine ->
            // Given: a persisted download whose record names its partial file beside its destination, and an upload
            // that owns a staged copy of its bytes; both machines throw at their first command
            val directory = Files.createTempDirectory("downloads").toFile()
            val partial = File(directory, ".a.txt.amplify-s3-test.part").apply { writeText("partial") }
            val staged = Files.createTempFile("staged", ".data").toFile()
            val download = TransferId.random()
            val downloadMachine = ScriptedMachine(download) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(
                        TransferAction.Persist(
                            downloadRecord(download, File(directory, "a.txt"), partial.name),
                            WriteReason.KEY_RESOLVED
                        )
                    )
                    is TransferEvent.Command -> error("No pause for this download.")
                    else -> emptyList()
                }
            }
            val uploadMachine =
                TestTransferMachine(engine.log, persists = true, startsAttempt = false, owned = staged) {
                    if (it is TransferEvent.Command) error("No pause for this upload.")
                }
            val downloading =
                engine.submit(downloadMachine, download, persisted = true, kind = TransferKind.DOWNLOAD_FILE)
            val uploading = engine.submit(uploadMachine, persisted = true)
            advanceUntilIdle()
            val atFailedWrite = ConcurrentLinkedQueue<Boolean>()
            val atRecordDelete = ConcurrentLinkedQueue<Boolean>()
            engine.store.holding = { line ->
                if (line == "upsert ${download.value} 2 failed") atFailedWrite += partial.exists()
                if (line == "delete ${download.value}") atRecordDelete += partial.exists()
                null
            }

            // When: both are paused, and once failed their results are taken
            downloading.operation.pause()
            uploading.operation.pause()
            advanceUntilIdle()
            val filesOnceFailed = listOf(partial.exists(), staged.exists())
            downloading.operation.result().shouldBeFailure().error.message shouldBe internalError
            uploading.operation.result().shouldBeFailure().error.message shouldBe internalError
            advanceUntilIdle()

            // Then: the download's partial was there at its failed record's write, and both files were gone by the
            // time each result was delivered, so before the download's record was deleted (§5.15)
            atFailedWrite.toList() shouldBe listOf(true)
            filesOnceFailed shouldBe listOf(false, false)
            atRecordDelete.toList() shouldBe listOf(false)
            engine.store.stored.shouldBeEmpty()
        }

    @Test
    fun `a log sink that throws loses its log, never the pump`() = engineTest(
        logger = RecordingLogger().apply { throwing = { IllegalStateException("The sink's file is closed.") } }
    ) { engine ->
        // Given: a logger whose sink throws at every log, as an app's sink writing to a closed file would; a warm
        // start, whose load logs, and a running transfer
        engine.coordinator.warmStart()
        engine.transport.script(
            PUT,
            waitsFor(CompletableDeferred(), putSucceeds()),
            moves(10, then = waitsFor(CompletableDeferred(), putSucceeds())),
            putSucceeds()
        )
        val running = engine.submit(engine.machine())
        runCurrent()

        // When: a duplicate of its ID is refused, and a machine throws, each of which logs, and then another transfer
        // runs
        val duplicate = engine.submit(engine.machine(id = running.id))
        val broken = engine.submit(TestTransferMachine(engine.log) { if (it is TransferEvent.Progress) error("No.") })
        advanceUntilIdle()
        val later = engine.submit(engine.machine())
        engine.coordinator.quiesce()
        advanceUntilIdle()

        // Then: every log was made, and lost; the pump still applied every input after them
        engine.logger.messages.map { it.second } shouldContain
            "Transfer coordinator ${engine.coordinator.hash16} refused transfer ${running.id.value}: its ID is in use."
        duplicate.handle.state shouldBe FAILED
        broken.handle.state shouldBe FAILED
        later.handle.state shouldBe COMPLETED
    }

    // Fails at its start, writing its records first when persisted; its progress throws from then on.
    private class FinishThenBreak(val id: TransferId, private val persists: Boolean) : TransferMachine {
        private var finished = false

        override val progress: S3TransferProgress
            get() {
                check(!finished) { "Its progress broke at its finish." }
                return S3TransferProgress(0, 100, S3TransferState.WAITING)
            }

        override val deadline: Long?
            get() = null

        override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
            if (finished || event != TransferEvent.Start) return emptyList()
            finished = true
            val writes = if (persists) {
                listOf(
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                    TransferAction.Persist(uploadRecord(id, TransferStatus.FAILED), WriteReason.TERMINAL)
                )
            } else {
                emptyList()
            }
            return writes + TransferAction.Finish(Result.Failure(AmplifyS3TransferException("It failed.", "Retry.")))
        }

        override fun deepCopy(): TransferMachine = this
    }

    // Throws at its attempt's first progress, and its progress throws from then on.
    private class BreakingMachine(val id: TransferId) : TransferMachine {
        private val tag = AttemptTag(id, 0, 1)
        private var broken = false

        override val progress: S3TransferProgress
            get() {
                check(!broken) { "A broken machine was asked for its progress." }
                return S3TransferProgress(0, 100, IN_PROGRESS)
            }

        override val deadline: Long?
            get() = null

        override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
            check(!broken) { "A broken machine was given an event." }
            if (event is TransferEvent.Progress) {
                broken = true
                error("Broken at its progress.")
            }
            return when (event) {
                TransferEvent.Start -> listOf(TransferAction.WantSlot(tag))
                TransferEvent.SlotGranted(tag) -> listOf(TransferAction.StartAttempt(tag, testPut()))
                else -> emptyList()
            }
        }

        override fun deepCopy(): TransferMachine = this
    }
}
