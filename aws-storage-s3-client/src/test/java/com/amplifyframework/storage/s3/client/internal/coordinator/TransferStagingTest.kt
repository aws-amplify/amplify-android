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

import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.machines.UploadDataMachine
import com.amplifyframework.storage.s3.client.internal.machines.UploadRequest
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.transport.stageData
import com.amplifyframework.storage.s3.client.internal.transport.stagedFileName
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.JvmFileInspector
import com.amplifyframework.storage.s3.client.support.ProcessDeathHarness
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.uploadRecord
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * uploadData's staging in the coordinator (§5.15, G9): only the scope's lock holder stages, once its store's load says
 * it holds the file; anywhere else the machine hears its bytes stay in memory; a staging its machine no longer wants
 * stops and deletes its file; and a staged file outlives a kill while its upload is paused (§5.22).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferStagingTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val data = ByteArray(100) { (it % 251).toByte() }

    // uploadData's machine for [data] to "public/notes.txt" in [photos], below a threshold of 1,000 bytes.
    private fun uploadData(id: TransferId = TransferId.random(), bytes: ByteArray = data) = UploadDataMachine(
        UploadRequest(
            id = id,
            path = S3Path.fromString("public/notes.txt"),
            scope = photos,
            accelerate = false,
            contentType = "text/plain",
            metadata = emptyMap(),
            sse = null,
            stallTimeout = null,
            multipartUploadThreshold = 1_000,
            multipartUploadPartSize = 5L * 1_024 * 1_024
        ),
        StagingSource.Bytes(bytes),
        watchdog = null,
        sameFile = JvmFileInspector::isSameFile
    )

    // Submits [machine] as a persisted uploadData.
    private fun EngineHarness.submitData(machine: UploadDataMachine, id: TransferId) =
        submit(machine, id, persisted = true, kind = TransferKind.UPLOAD_DATA)

    // A scripted machine that stages its bytes at its start, wanting them until it finishes.
    private fun staging(id: TransferId = TransferId.random(), persisted: Boolean = true) =
        ScriptedMachine(id, stages = true) { event ->
            when (event) {
                TransferEvent.Start -> listOfNotNull(
                    TransferAction.Persist(uploadRecord(id, TransferStatus.WAITING), WriteReason.KEY_RESOLVED)
                        .takeIf { persisted },
                    TransferAction.Stage(StagingSource.Bytes(ByteArray(4)))
                )
                else -> emptyList()
            }
        }

    @Test
    fun `a persisted transfer's staging waits for the store's load, then stages once the store holds its file`() {
        // Given: a store whose open waits at a gate
        val opened = CompletableDeferred<Unit>()
        val store = RecordingTransferStore().apply { holding = { if (it == "open") opened else null } }
        return engineTest(store = store, directory = folder.root) { engine ->
            val id = TransferId.random()
            val machine = staging(id)

            // When: a transfer asks for its staging while the store opens
            engine.submit(machine, id, persisted = true)
            runCurrent()
            val whileOpening = engine.coordinator.snapshot()
            val stagedWhileOpening = engine.stagedFiles()

            // Then: nothing is staged, and nothing is asked of the volume, until the load says the store holds its
            // file
            whileOpening.effects shouldBe 0
            stagedWhileOpening.shouldBeEmpty()
            engine.stagingFiles.asked.shouldBeEmpty()

            // When: the store opens
            opened.complete(Unit)
            advanceUntilIdle()

            // Then: the bytes were staged in the transfer's own file, which the machine heard of
            val staged = machine.events.filterIsInstance<TransferEvent.Staged>().single()
            staged.file shouldBe File(engine.stagingDirectory(), id.stagedFileName())
            staged.file.length() shouldBe 4
            machine.events.filter { it == TransferEvent.StageSkipped }.shouldBeEmpty()
        }
    }

    @Test
    fun `a store kept in memory or out of reach, and a transfer that isn't persisted, stage nothing (G9)`() =
        runTest(timeout = 20.seconds) {
            // Given: three engines: a store another process holds the lock of, one that can't be opened, and one that
            // holds its file, with a transfer that isn't persisted
            val cases = listOf(
                RecordingTransferStore(StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)) to true,
                RecordingTransferStore(failing = { it == "open" }) to true,
                RecordingTransferStore() to false
            )

            cases.forEach { (store, persisted) ->
                val engine = EngineHarness(testScheduler, store = store, directory = folder.newFolder())
                val id = TransferId.random()
                val machine = staging(id, persisted)

                // When
                engine.submit(machine, id, persisted = persisted)
                advanceUntilIdle()

                // Then: its machine hears once that its bytes stay in memory, and nothing is staged
                machine.events.filter { it == TransferEvent.StageSkipped }.size shouldBe 1
                machine.events.filterIsInstance<TransferEvent.Staged>().shouldBeEmpty()
                engine.stagingDirectory().exists().shouldBeFalse()
                engine.stagingFiles.asked.shouldBeEmpty()
                engine.runtime.shutdownForTests()
            }
        }

    @Test
    fun `a staging the machine no longer wants stops before its next step, deleting its file`(): TestResult {
        // Given: staging in steps of 4 that waits before its second step, and a machine that stops wanting its bytes
        // at a pause, without finishing
        val held = CompletableDeferred<Unit>()
        val steps = mutableListOf<Long>()
        val effect: suspend (EffectRequest) -> EffectOutcome = { request ->
            if (request is EffectRequest.Stage) {
                EffectOutcome.Staged(
                    stageData(request.source, request.file(), request.files, step = 4) { written ->
                        steps += written
                        if (written == 4L) held.await()
                    }
                )
            } else {
                perform(request)
            }
        }
        return engineTest(runEffect = effect, directory = folder.root) { engine ->
            val machine = Unwanting(TransferId.random())
            engine.submit(machine, machine.id, persisted = true)
            runCurrent()
            val stagedBefore = engine.stagedFiles()

            // When: the machine stops wanting the staging
            engine.coordinator.control.send(machine.id, TransferCommand.PAUSE)
            advanceUntilIdle()

            // Then: the staging wrote its first step, then stopped before its second, its file gone; the machine heard
            // nothing of it, and nothing else of it is left
            stagedBefore shouldBe listOf(machine.id.stagedFileName())
            steps shouldBe listOf(0L, 4L)
            engine.stagedFiles().shouldBeEmpty()
            machine.heard.shouldBeEmpty()
            engine.coordinator.snapshot().effects shouldBe 0
        }
    }

    @Test
    fun `a staged file that comes back once its machine no longer wants it is deleted, unheard`(): TestResult {
        // Given: staging that writes the file, then waits before it reports
        val reported = CompletableDeferred<Unit>()
        val effect: suspend (EffectRequest) -> EffectOutcome = { request ->
            if (request is EffectRequest.Stage) {
                val file = stageData(request.source, request.file(), request.files)
                reported.await()
                EffectOutcome.Staged(file)
            } else {
                perform(request)
            }
        }
        return engineTest(runEffect = effect, directory = folder.root) { engine ->
            val machine = Unwanting(TransferId.random())
            engine.submit(machine, machine.id, persisted = true)
            runCurrent()

            // When: the machine stops wanting it, and the staging reports before the cancel of its effect lands
            engine.coordinator.control.send(machine.id, TransferCommand.PAUSE)
            reported.complete(Unit)
            advanceUntilIdle()

            // Then: the file is gone, and the machine heard nothing
            engine.stagedFiles().shouldBeEmpty()
            machine.heard.shouldBeEmpty()
        }
    }

    @Test
    fun `a machine that stages twice fails as the coordinator's bug`() = engineTest(directory = folder.root) { engine ->
        // Given: a machine that asks for its staging twice in one step
        val id = TransferId.random()
        val machine = ScriptedMachine(id, stages = true) { event ->
            if (event == TransferEvent.Start) {
                listOf(
                    TransferAction.Stage(StagingSource.Bytes(ByteArray(4))),
                    TransferAction.Stage(StagingSource.Bytes(ByteArray(4)))
                )
            } else {
                emptyList()
            }
        }

        // When
        val upload = engine.submit(machine, id, persisted = true)
        advanceUntilIdle()

        // Then: it fails with the internal error, and nothing is left staged
        upload.operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3UnknownException>()
            .message shouldBe "The transfer failed because of an internal error."
        engine.stagedFiles().shouldBeEmpty()
    }

    @Test
    fun `a second runtime in this JVM, which can't hold the scope's lock, uploads the array itself (G9)`() =
        runTest(timeout = 30.seconds) {
            // Given: a process that holds the scope's lock, and a second in the same JVM, sharing the directory
            val directory = folder.newFolder()
            val harness = ProcessDeathHarness(directory, testScheduler)
            val holder = harness.start()
            holder.coordinator.warmStart()
            advanceUntilIdle()
            val second = harness.start()
            second.transport.script(PUT, putSucceeds())
            val id = TransferId.random()

            // When: the second uploads data
            val upload = second.submitData(uploadData(id), id)
            advanceUntilIdle()
            val reattach = second.coordinator.snapshot().reattach
            harness.killAll()

            // Then: its store was refused as held in this JVM, so its PutObject sent the array, and nothing is staged
            reattach shouldBe Reattach.Refused(MemoryOnlyReason.HELD_IN_THIS_JVM)
            upload.handle.state shouldBe S3TransferState.COMPLETED
            val body = second.transport.calls.single().body.shouldBeInstanceOf<UploadBody.Bytes>()
            (body.data === data).shouldBeTrue()
            File(directory, photos.hash16.stagingDirectoryName).exists().shouldBeFalse()
        }

    @Test
    fun `a staged file survives a kill while its upload is paused, named by its paused record`() =
        runTest(timeout = 30.seconds) {
            // Given: a process whose upload of 100 bytes is staged, saved and sending
            val directory = folder.newFolder()
            val harness = ProcessDeathHarness(directory, testScheduler)
            val first = harness.start()
            first.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val id = TransferId.random()
            val upload = first.submitData(uploadData(id), id)
            advanceUntilIdle()
            val staged = File(first.stagingDirectory(), id.stagedFileName())

            // When: it is paused, and the process dies
            upload.operation.pause()
            advanceUntilIdle()
            val stateAtTheKill = upload.handle.state
            harness.kill(first)

            // Then: the staged file is still there, holding the bytes; the store's record is the paused uploadData,
            // naming the file and its identity
            stateAtTheKill shouldBe S3TransferState.PAUSED
            staged.readBytes().contentEquals(data).shouldBeTrue()
            val store = sqliteStore(directory)
            val record = store.load().single().record
            store.close()
            record.id shouldBe id
            record.kind shouldBe TransferKind.UPLOAD_DATA
            record.status shouldBe TransferStatus.PAUSED
            record.stagedName shouldBe staged.name
            record.localPath.shouldBeNull()
            record.sourceSize shouldBe 100
            record.totalBytes shouldBe 100

            // And: the next process loads it, and nothing deletes the file
            val second = harness.start()
            second.coordinator.warmStart()
            advanceUntilIdle()
            second.coordinator.snapshot().reattach shouldBe Reattach.Done(epoch = 1, loaded = listOf(id))
            harness.killAll()
            staged.exists().shouldBeTrue()
        }

    // A persisted transfer that stages its bytes at its start and stops wanting them at a pause, never finishing; it
    // records every event but its start and the pause.
    private class Unwanting(val id: TransferId) : TransferMachine {
        private var wanting = true
        val heard = CopyOnWriteArrayList<TransferEvent>()

        override val progress: S3TransferProgress
            get() = S3TransferProgress(0, 4, S3TransferState.WAITING)

        override val deadline: Long?
            get() = null

        override val wantsStaging: Boolean
            get() = wanting

        override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> = when (event) {
            TransferEvent.Start -> listOf(
                TransferAction.Persist(uploadRecord(id, TransferStatus.WAITING), WriteReason.KEY_RESOLVED),
                TransferAction.Stage(StagingSource.Bytes(ByteArray(10)))
            )
            is TransferEvent.Command -> {
                wanting = false
                emptyList()
            }
            else -> {
                heard += event
                emptyList()
            }
        }

        override fun deepCopy(): TransferMachine = this
    }
}
