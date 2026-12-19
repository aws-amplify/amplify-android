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
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.IdentityIdProvider
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.testPart
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.uploadRecord
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** What the coordinator writes, when, and when a result reaches its handle: §5.11's write policy, T2 and T3. */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferCoordinatorWritesTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    fun `a transfer that isn't persisted writes nothing, and loads nothing`() = engineTest { engine ->
        // Given: a machine that would write at every step, submitted as a transfer that isn't persisted
        engine.transport.script(PUT, putSucceeds())

        // When
        val upload = engine.submit(engine.machine(persists = true))
        advanceUntilIdle()

        // Then: it completed, and the store was never asked anything
        upload.handle.state shouldBe COMPLETED
        engine.store.log.shouldBeEmpty()
    }

    @Test
    fun `the first persisted submit loads the store before its first write`() = engineTest { engine ->
        // Given
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), putSucceeds())

        // When: two persisted transfers are submitted
        val first = engine.submit(engine.machine(persists = true), persisted = true)
        engine.submit(engine.machine(persists = true), persisted = true)
        advanceUntilIdle()

        // Then: the store opened and loaded once, before any write, and the load found nothing
        engine.store.log.take(3) shouldBe listOf("open", "load", "upsert ${first.id.value} 1 in_progress")
        engine.store.log.count { it == "load" } shouldBe 1
        engine.coordinator.snapshot().reattach shouldBe Reattach.Done(epoch = 1, loaded = emptyList())
    }

    @Test
    fun `every record write carries its transfer's dates, sequence and next revision, and a taken one goes`() =
        engineTest { engine ->
            // Given: a persisted transfer submitted at 5 s, after another, whose attempts wait
            val second = CompletableDeferred<Unit>()
            engine.transport.script(
                PUT,
                waitsFor(CompletableDeferred(), putSucceeds()),
                waitsFor(CompletableDeferred(), putSucceeds()),
                waitsFor(second, putSucceeds())
            )
            val earlier = engine.submit(engine.machine())
            advanceTimeBy(5_000)
            val upload = engine.submit(engine.machine(persists = true), persisted = true)
            runCurrent()

            // When: it is paused at 7 s, resumed at 9 s, completes at 11 s and its result is taken
            advanceTimeBy(2_000)
            upload.operation.pause()
            runCurrent()
            advanceTimeBy(2_000)
            upload.operation.resume()
            runCurrent()
            advanceTimeBy(2_000)
            second.complete(Unit)
            advanceUntilIdle()
            upload.operation.result().shouldBeSuccess()
            advanceUntilIdle()

            // Then: four records, created at 5 s and updated when written, each the next revision with the second
            // sequence, then a delete once the result was taken
            val id = upload.id.value
            engine.store.writes shouldBe listOf(
                "upsert $id 1 in_progress",
                "upsert $id 2 paused",
                "upsert $id 3 in_progress",
                "upsert $id 4 completed",
                "delete $id"
            )
            engine.store.upserted.map {
                Triple(it.createdAtMs - EPOCH_MS, it.updatedAtMs - EPOCH_MS, it.sequence)
            } shouldBe
                listOf(
                    5_000L to 5_000L,
                    5_000L to 7_000L,
                    5_000L to 9_000L,
                    5_000L to 11_000L
                ).map { (created, updated) ->
                    Triple(created, updated, 2L)
                }
            engine.store.upserted.none { it.delivered }.shouldBeTrue()
            engine.store.stored.shouldBeEmpty()
            engine.coordinator.snapshot().transfers shouldBe listOf(earlier.id)
        }

    @Test
    fun `a result reaches its handle only once its record is saved, and a command after its finish goes nowhere`() =
        engineTest { engine ->
            // Given: a store that holds every call, and a persisted transfer that waits to start
            val saved = CompletableDeferred<Unit>()
            engine.store.holdAll(saved)
            val upload = engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)

            // When: it is cancelled, and then paused, while the store holds
            upload.operation.cancel()
            upload.operation.pause()
            runCurrent()
            val stateWhileHeld = upload.handle.state

            // Then: the machine heard the start and the cancel only (T2); the handle has no result yet, nor the store
            // anything (T3)
            engine.log.lines(upload.id) shouldBe listOf("start", "cancel")
            stateWhileHeld shouldBe WAITING
            engine.store.log.shouldBeEmpty()

            // And: once the store saves, the handle has the cancellation; the record stays until the result is taken
            saved.complete(Unit)
            advanceUntilIdle()
            upload.handle.state shouldBe CANCELLED
            engine.store.writes shouldBe
                listOf("upsert ${upload.id.value} 1 in_progress", "upsert ${upload.id.value} 2 cancelled")
            engine.store.stored.map { it.record.status } shouldBe listOf(TransferStatus.CANCELLED)
        }

    @Test
    fun `a terminal result waits for its transfer's latest write, not an earlier one`() = engineTest { engine ->
        // Given: a store that holds a transfer's second write, and a persisted transfer that waits to start
        val second = CompletableDeferred<Unit>()
        engine.store.holding = { line -> second.takeIf { line.startsWith("upsert") && line.endsWith(" 2 cancelled") } }
        val upload = engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)

        // When: it is cancelled, and the store saves its first write but holds its second
        upload.operation.cancel()
        advanceUntilIdle()
        val stateAfterFirst = upload.handle.state
        val pendingAfterFirst = engine.coordinator.snapshot().pendingWrites
        second.complete(Unit)
        advanceUntilIdle()

        // Then: after the first acknowledgement the handle had no result and one write was pending; after the second
        // it has the cancellation (T3)
        stateAfterFirst shouldBe WAITING
        pendingAfterFirst shouldBe 1
        upload.handle.state shouldBe CANCELLED
        engine.coordinator.snapshot().pendingWrites shouldBe 0
    }

    @Test
    fun `quiesce waits for a write the writer hasn't acknowledged`() = engineTest { engine ->
        // Given: a store that holds every call, and a persisted transfer that waits to start
        val saved = CompletableDeferred<Unit>()
        engine.store.holdAll(saved)
        engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)

        // When
        val quiet = async { engine.coordinator.quiesce() }
        runCurrent()
        val quietWhileHeld = quiet.isCompleted
        saved.complete(Unit)
        advanceUntilIdle()

        // Then
        quietWhileHeld.shouldBeFalse()
        quiet.isCompleted.shouldBeTrue()
    }

    @Test
    fun `quiesce and snapshot return once their coordinator halts, whatever it had done with their inputs`() =
        engineTest { engine ->
            // Given: a persisted transfer whose first write the store holds, so a barrier the pump has applied waits
            // for that write's acknowledgement
            val held = CompletableDeferred<Unit>()
            engine.store.holding = { line -> held.takeIf { line.startsWith("upsert") } }
            engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
            val quiet = launch { engine.coordinator.quiesce() }
            runCurrent()
            val quietBeforeHalt = quiet.isCompleted

            // When: a snapshot is asked for, and the coordinator halts before its pump applies it
            var stopped: IllegalStateException? = null
            val snapshot = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    engine.coordinator.snapshot()
                } catch (e: IllegalStateException) {
                    stopped = e
                }
            }
            engine.coordinator.halt()
            advanceUntilIdle()

            // Then: the barrier waited until the halt; then both returned, the snapshot with the coordinator's stop
            quietBeforeHalt.shouldBeFalse()
            quiet.isCompleted.shouldBeTrue()
            snapshot.isCompleted.shouldBeTrue()
            stopped?.message shouldBe "The coordinator has stopped."
        }

    @Test
    fun `a refused duplicate's result is its own, and leaves the first transfer's untaken record`() =
        engineTest { engine ->
            // Given: a persisted transfer that completed, its result not taken yet, so its record is kept
            engine.transport.script(PUT, putSucceeds())
            val first = engine.submit(engine.machine(persists = true), persisted = true)
            advanceUntilIdle()

            // When: a second transfer with its ID is refused, and the refused operation's result is taken
            val duplicate = engine.submit(engine.machine(persists = true, id = first.id), persisted = true)
            advanceUntilIdle()
            duplicate.operation.result().shouldBeFailure()
            advanceUntilIdle()
            val kept = engine.store.stored.map { it.record.id }
            val listed = engine.coordinator.snapshot().transfers

            // Then: the first's record and entry stayed for its own result (D35), whose taking then deletes them
            kept shouldBe listOf(first.id)
            listed shouldBe listOf(first.id)
            first.operation.result().shouldBeSuccess()
            advanceUntilIdle()
            engine.store.stored.shouldBeEmpty()
            engine.coordinator.snapshot().transfers.shouldBeEmpty()
        }

    @Test
    fun `an untaken result's record is kept for listTransfers, and only a taken one is deleted`() =
        engineTest { engine ->
            // Given: two persisted transfers that complete
            engine.transport.script(PUT, putSucceeds(), putSucceeds())
            val taken = engine.submit(engine.machine(persists = true), persisted = true)
            val untaken = engine.submit(engine.machine(persists = true), persisted = true)
            advanceUntilIdle()

            // When: only the first's result is taken, twice
            taken.operation.result().shouldBeSuccess()
            taken.operation.result().shouldBeSuccess()
            advanceUntilIdle()

            // Then: the first's record is deleted, once; the second's is kept, undelivered, and so is its entry
            engine.store.writes.count { it == "delete ${taken.id.value}" } shouldBe 1
            engine.store.stored.map { it.record.id } shouldBe listOf(untaken.id)
            engine.store.stored.single().record.delivered.shouldBeFalse()
            engine.coordinator.snapshot().transfers shouldBe listOf(untaken.id)
        }

    @Test
    fun `a taken result owing an abort no one sent is kept for cleanup, marked delivered`() = engineTest { engine ->
        // Given: a persisted multipart upload that fails with its upload ID and sends no abort, as a coordinator's
        // defect leaves one, so its abort is owed to startup cleanup
        val id = TransferId.random()
        val machine = ScriptedMachine(id) { event ->
            when (event) {
                TransferEvent.Start -> listOf(
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                    TransferAction.Persist(
                        uploadRecord(id, TransferStatus.IN_PROGRESS, "upload-1"),
                        WriteReason.UPLOAD_ID
                    ),
                    TransferAction.Persist(uploadRecord(id, TransferStatus.FAILED, "upload-1"), WriteReason.TERMINAL),
                    TransferAction.Finish(Result.Failure(AmplifyS3TransferException("It failed.", "Retry.")))
                )
                else -> emptyList()
            }
        }
        val upload = engine.submit(machine, id, persisted = true)
        advanceUntilIdle()

        // When: its result is taken
        upload.operation.result().shouldBeFailure()
        advanceUntilIdle()

        // Then: its record is rewritten delivered, at the next revision, and kept with its upload ID; with no abort
        // to wait for in this process, the transfer is let go
        engine.store.writes.last() shouldBe "upsert ${id.value} 4 failed"
        engine.store.stored.single().record.run {
            delivered.shouldBeTrue()
            uploadId shouldBe "upload-1"
        }
        engine.coordinator.snapshot().transfers.shouldBeEmpty()
    }

    @Test
    fun `an abort S3 answers with not found or AccessDenied clears it, and any other failure keeps the upload ID`() =
        engineTest { engine ->
            // Given: four persisted multipart uploads that fail with their upload IDs and abort them, S3 answering the
            // aborts with NoSuchBucket, a 404 without a code, 403 AccessDenied and 403 InvalidAccessKeyId
            engine.transport.script(
                ABORT,
                throwing(s3Failure(404, "NoSuchBucket")),
                throwing(s3Failure(404)),
                throwing(s3Failure(403, "AccessDenied")),
                throwing(s3Failure(403, "InvalidAccessKeyId"))
            )
            val ids = listOf("upload-1", "upload-2", "upload-3", "upload-4").map { uploadId ->
                val id = TransferId.random()
                val abort = AbortRequest(ObjectTarget(photos, "public/test.txt", accelerate = false), uploadId)
                val machine = ScriptedMachine(id) { event ->
                    if (event != TransferEvent.Start) return@ScriptedMachine emptyList()
                    listOf(
                        TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                        TransferAction.Persist(
                            uploadRecord(id, TransferStatus.IN_PROGRESS, uploadId),
                            WriteReason.UPLOAD_ID
                        ),
                        TransferAction.Persist(uploadRecord(id, TransferStatus.FAILED, uploadId), WriteReason.TERMINAL),
                        TransferAction.AbortUpload(abort),
                        TransferAction.Finish(Result.Failure(AmplifyS3TransferException("It failed.", "Retry.")))
                    )
                }
                engine.submit(machine, id, persisted = true)
                runCurrent()
                id
            }

            // When: the aborts end, and nothing takes the results
            advanceUntilIdle()

            // Then: S3's not found, and its AccessDenied, which a later try would meet too, as Swift's AbortAnswer
            // reads them, clear the first three, whose untaken records lose their upload IDs; the last, which new
            // credentials may get past, keeps its own, for startup cleanup; each stays for listTransfers
            val stored = engine.store.stored.associate { it.record.id to it.record }
            ids.map { stored.getValue(it).uploadId } shouldBe listOf(null, null, null, "upload-4")
            ids.map { stored.getValue(it).delivered } shouldBe listOf(false, false, false, false)
            engine.coordinator.snapshot().transfers shouldBe ids
        }

    @Test
    fun `a transfer whose key never resolved writes nothing, and its failure reaches only its handle`() =
        engineTest { engine ->
            // Given: a persisted transfer whose client's identity ID provider fails
            val machine = TestTransferMachine(
                engine.log,
                persists = true,
                resolves = S3Path.fromIdentityId { "private/$it/a.txt" }
            )

            // When
            val upload = engine.submit(
                machine,
                persisted = true,
                context = testContext(
                    IdentityIdProvider {
                        throw IOException("offline")
                    }
                )
            )
            advanceUntilIdle()

            // Then: the store loaded, as for any persisted submit, and was written nothing; the handle failed
            upload.handle.state shouldBe FAILED
            engine.store.log shouldBe listOf("open", "load")
        }

    @Test
    fun `a write the policy doesn't allow fails its transfer`() = engineTest { engine ->
        // Given: machines that each break one rule of the write policy
        val cases = mapOf<String, (TransferId) -> List<TransferAction>>(
            "a checkpoint of an upload" to { id ->
                listOf(
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.CHECKPOINT)
                )
            },
            "a pause before the key resolved" to { id ->
                listOf(TransferAction.Persist(uploadRecord(id, TransferStatus.PAUSED), WriteReason.PAUSED))
            },
            "a second first write" to { id ->
                List(2) {
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED)
                }
            },
            "a terminal reason for a record in progress" to { id ->
                listOf(
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.TERMINAL)
                )
            },
            "a write after the terminal one" to { id ->
                listOf(
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                    TransferAction.Persist(uploadRecord(id, TransferStatus.FAILED), WriteReason.TERMINAL),
                    TransferAction.Persist(uploadRecord(id, TransferStatus.PAUSED), WriteReason.PAUSED)
                )
            },
            "another transfer's record" to { _ ->
                listOf(
                    TransferAction.Persist(
                        uploadRecord(TransferId.random(), TransferStatus.IN_PROGRESS),
                        WriteReason.KEY_RESOLVED
                    )
                )
            },
            "a part before the upload ID" to { id ->
                listOf(
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                    TransferAction.PersistPart(testPart(id.value, 1))
                )
            },
            "a finish before the terminal write" to { id ->
                listOf(
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                    TransferAction.Finish(Result.Failure(AmplifyS3TransferException("It failed.", "Retry.")))
                )
            }
        )

        // When: each is submitted, persisted
        val submitted = cases.mapValues { (_, actions) ->
            val id = TransferId.random()
            val machine = ScriptedMachine(id) { if (it == TransferEvent.Start) actions(id) else emptyList() }
            engine.submit(machine, id, persisted = true)
        }
        advanceUntilIdle()

        // Then: each failed with the internal error, its policy's IllegalStateException underneath; each one with a
        // record in progress had it written failed, so no record of a finished transfer resumes
        submitted.forEach { (case, upload) ->
            withClue(case) {
                upload.handle.state shouldBe FAILED
                val error = upload.operation.result().shouldBeFailure().error
                error.shouldBeInstanceOf<AmplifyS3UnknownException>()
                error.message shouldBe "The transfer failed because of an internal error."
                error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe
                    IllegalStateException::class.java.name
                engine.store.upserted.lastOrNull { it.id == upload.id }?.isTerminal?.shouldBeTrue()
            }
        }
    }

    @Test
    fun `a part write takes the next revision and dates its transfer`() = engineTest { engine ->
        // Given: a persisted multipart upload that writes its upload ID at its start, and a part at each command,
        // which stands in for its parts' results
        val id = TransferId.random()
        val machine = ScriptedMachine(id) { event ->
            when (event) {
                TransferEvent.Start -> listOf(
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                    TransferAction.Persist(
                        uploadRecord(id, TransferStatus.IN_PROGRESS, "upload-1"),
                        WriteReason.UPLOAD_ID
                    )
                )
                is TransferEvent.Command -> listOf(
                    TransferAction.PersistPart(
                        testPart(
                            id.value,
                            event.command.ordinal + 1
                        )
                    )
                )
                else -> emptyList()
            }
        }
        val upload = engine.submit(machine, id, persisted = true)
        advanceUntilIdle()

        // When: its first part is written at 3 s, and its second at 4 s
        advanceTimeBy(3_000)
        upload.operation.pause()
        runCurrent()
        advanceTimeBy(1_000)
        upload.operation.resume()
        advanceUntilIdle()

        // Then: each part took the next revision and dated the record with its write; the parts carry those dates
        engine.store.writes shouldBe listOf(
            "upsert ${id.value} 1 in_progress",
            "upsert ${id.value} 2 in_progress",
            "part ${id.value} 1 3",
            "part ${id.value} 2 4"
        )
        val stored = engine.store.stored.single()
        stored.record.revision shouldBe 4
        stored.record.updatedAtMs shouldBe EPOCH_MS + 4_000
        stored.parts.map { it.number to it.updatedAtMs - EPOCH_MS } shouldBe listOf(1 to 3_000L, 2 to 4_000L)
    }

    @Test
    fun `a write the machine asks to confirm is confirmed once the writer is done with it, saved or not`() =
        engineTest { engine ->
            // Given: two multipart uploads that confirm their upload IDs' writes, which the store holds; the second's
            // upload ID write fails, as a full disk would
            val held = CompletableDeferred<Unit>()
            engine.store.holding = { line -> held.takeIf { line.startsWith("upsert") } }
            val ids = List(2) { TransferId.random() }
            engine.store.failing = { it == "upsert ${ids[1].value} 2 in_progress" }
            val machines = ids.map { id ->
                ScriptedMachine(id) { event ->
                    if (event == TransferEvent.Start) {
                        listOf(
                            TransferAction.Persist(
                                uploadRecord(id, TransferStatus.IN_PROGRESS),
                                WriteReason.KEY_RESOLVED
                            ),
                            TransferAction.Persist(
                                uploadRecord(id, TransferStatus.IN_PROGRESS, "upload-${id.value}"),
                                WriteReason.UPLOAD_ID,
                                confirm = true
                            )
                        )
                    } else {
                        emptyList()
                    }
                }
            }
            machines.forEach { engine.submit(it, it.id, persisted = true) }

            // When: the coordinator runs while the store holds, and again once it saves
            advanceUntilIdle()
            val heardWhileHeld = machines.map { machine -> machine.events.filterIsInstance<TransferEvent.Saved>() }
            held.complete(Unit)
            advanceUntilIdle()

            // Then: neither heard before its write was done; each heard once after, the failed one too, which now
            // runs unsaved
            heardWhileHeld shouldBe listOf(emptyList(), emptyList())
            machines.forEach { machine ->
                machine.events.filterIsInstance<TransferEvent.Saved>() shouldBe
                    listOf(TransferEvent.Saved(WriteReason.UPLOAD_ID))
            }
            engine.store.stored.map { it.record.id } shouldBe listOf(ids[0])
        }

    @Test
    fun `a transfer that isn't persisted can't ask to confirm a write`() = engineTest { engine ->
        // Given: a machine that asks to confirm its first write, submitted as a transfer that isn't persisted
        val id = TransferId.random()
        val machine = ScriptedMachine(id) { event ->
            val record = uploadRecord(id, TransferStatus.IN_PROGRESS)
            if (event == TransferEvent.Start) {
                listOf(TransferAction.Persist(record, WriteReason.KEY_RESOLVED, confirm = true))
            } else {
                emptyList()
            }
        }

        // When
        val upload = engine.submit(machine, id)
        advanceUntilIdle()

        // Then: a machine's bug, which fails it, rather than a confirmation that would never come
        upload.handle.state shouldBe FAILED
        engine.store.log.shouldBeEmpty()
    }

    @Test
    fun `a failed write leaves its transfer running unsaved, and its result still arrives`() =
        engineTest(store = RecordingTransferStore(failing = { it.endsWith(" 2 paused") })) { engine ->
            // Given: a store whose second write of the transfer fails, as a full disk would
            val resumed = CompletableDeferred<Unit>()
            engine.transport.script(
                PUT,
                waitsFor(CompletableDeferred(), putSucceeds()),
                waitsFor(resumed, putSucceeds())
            )
            val upload = engine.submit(engine.machine(persists = true), persisted = true)
            runCurrent()

            // When: it is paused, resumed and completes
            upload.operation.pause()
            runCurrent()
            upload.operation.resume()
            runCurrent()
            resumed.complete(Unit)
            advanceUntilIdle()

            // Then: the failed write deleted the record, the later writes were skipped, and the transfer completed
            upload.handle.state shouldBe COMPLETED
            val id = upload.id.value
            engine.store.writes shouldBe listOf("upsert $id 1 in_progress", "upsert $id 2 paused", "delete $id")
            engine.store.stored.shouldBeEmpty()
        }

    @Test
    fun `the file a transfer owns is deleted once its terminal record is acknowledged`() = engineTest { engine ->
        // Given: a persisted transfer that owns a file, and a store that holds its terminal write
        val owned = Files.createTempFile("staged", ".data").toFile()
        val terminal = CompletableDeferred<Unit>()
        engine.store.holding = { line -> terminal.takeIf { line.endsWith(" completed") } }
        engine.transport.script(PUT, putSucceeds())
        val upload = engine.submit(TestTransferMachine(engine.log, persists = true, owned = owned), persisted = true)

        // When: it completes while the store holds the terminal write, and then the store saves it
        advanceUntilIdle()
        val existsWhileHeld = owned.exists()
        terminal.complete(Unit)
        advanceUntilIdle()

        // Then: the file stayed until the record was saved, and then went with the delivery
        existsWhileHeld.shouldBeTrue()
        upload.handle.state shouldBe COMPLETED
        owned.exists().shouldBeFalse()
    }

    @Test
    fun `a store out of reach is asked again at the next need`() =
        engineTest(store = RecordingTransferStore(failing = { it == "open" })) { engine ->
            // Given: a store whose open fails, as one out of reach does
            engine.transport.script(PUT, putSucceeds(), putSucceeds(), putSucceeds())
            engine.submit(engine.machine(), persisted = true)
            advanceUntilIdle()
            val outOfReach = engine.coordinator.snapshot().reattach

            // When: another persisted transfer needs the store, which opens now
            engine.store.failing = { false }
            engine.submit(engine.machine(), persisted = true)
            advanceUntilIdle()

            // Then: the second need asked again, and its load came through
            outOfReach.shouldBeInstanceOf<Reattach.OutOfReach>()
            engine.store.log.count { it == "open" } shouldBe 2
            engine.coordinator.snapshot().reattach shouldBe Reattach.Done(epoch = 2, loaded = emptyList())
        }

    @Test
    fun `a store that keeps its records in memory makes the coordinator memory-only for its life`() = engineTest(
        store = RecordingTransferStore(StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE))
    ) { engine ->
        // Given
        engine.transport.script(PUT, putSucceeds(), putSucceeds())

        // When: two persisted transfers, and a warm start
        engine.submit(engine.machine(persists = true), persisted = true)
        advanceUntilIdle()
        engine.coordinator.warmStart()
        engine.submit(engine.machine(persists = true), persisted = true)
        advanceUntilIdle()

        // Then: the store was opened once and never loaded; writes still went to it, in memory
        engine.store.log.count { it == "open" } shouldBe 1
        engine.store.log.count { it == "load" } shouldBe 0
        engine.coordinator.snapshot().reattach shouldBe Reattach.Refused(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)
        engine.store.writes.count { it.startsWith("upsert") } shouldBe 4
    }

    @Test
    fun `a warm start loads the store once, whatever follows`() = engineTest { engine ->
        // Given: a store holding a transfer of an earlier launch
        val earlier = uploadRecord(TransferId.random(), TransferStatus.IN_PROGRESS).copy(revision = 3)
        engine.store.seed(earlier)
        engine.transport.script(PUT, putSucceeds())

        // When: a client's construction warms the scope up twice, and a persisted transfer follows
        engine.coordinator.warmStart()
        engine.coordinator.warmStart()
        engine.submit(engine.machine(persists = true), persisted = true)
        advanceUntilIdle()

        // Then: one load, which found the earlier transfer; its record names no file to upload, so no machine goes on
        // from it, and reattach saved it failed at its next revision (§5.17)
        engine.store.log.count { it == "load" } shouldBe 1
        engine.coordinator.snapshot().reattach shouldBe Reattach.Done(epoch = 1, loaded = listOf(earlier.id))
        engine.store.stored.first().record.revision shouldBe 4
        engine.store.stored.first().record.status shouldBe TransferStatus.FAILED
        engine.store.stored.first().record.lastError shouldBe StoredError.of(ReattachErrors.cannotResume(earlier))
    }
}
