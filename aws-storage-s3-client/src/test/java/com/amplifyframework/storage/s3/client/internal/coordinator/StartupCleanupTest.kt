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
import com.amplifyframework.storage.s3.client.AmplifyS3NotFoundException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.PartPlan
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.DOWNLOAD_FILE
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.UPLOAD_DATA
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.UPLOAD_FILE
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.CANCELLED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.COMPLETED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.FAILED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.IN_PROGRESS
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.MOVING
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.PAUSED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.WAITING
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.PartsPage
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.HEAD
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.LIST_PARTS
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.abortsSent
import com.amplifyframework.storage.s3.client.support.bindWeakly
import com.amplifyframework.storage.s3.client.support.collectGarbageUntil
import com.amplifyframework.storage.s3.client.support.completed
import com.amplifyframework.storage.s3.client.support.days
import com.amplifyframework.storage.s3.client.support.earlierRecord
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.into
import com.amplifyframework.storage.s3.client.support.partUploaded
import com.amplifyframework.storage.s3.client.support.partial
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.record
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.savedMultipartUpload
import com.amplifyframework.storage.s3.client.support.savedPart
import com.amplifyframework.storage.s3.client.support.sparseFile
import com.amplifyframework.storage.s3.client.support.startCleanup
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.withSource
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * When startup cleanup runs, and its rules for what earlier launches left (§5.18, D51): the 7-day rule, results no
 * list had, finished downloads' partials and its logs. Swift's StartupCleanupTests, ported where the logic ports.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartupCleanupTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `cleanup waits for a client's context and runs once`() = engineTest { engine ->
        // Given: a result no list had for 8 days
        engine.store.seed(earlierRecord("old", status = COMPLETED, ageMs = days(8)))

        // When: a warm start reads the store, with no client's context
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then: the cleanup waits, and the result is still there
        engine.coordinator.snapshot().cleanup.phase shouldBe "Due"
        engine.store.record("old").shouldNotBeNull()

        // When: a client binds, and then another
        engine.coordinator.bind(engine.context)
        advanceUntilIdle()
        val writes = engine.store.writes
        engine.coordinator.bind(testContext())
        advanceUntilIdle()

        // Then: one run removed the result, in one write, and the second bind added nothing
        writes shouldBe listOf("delete-all old")
        engine.store.writes shouldBe writes
        engine.store.record("old").shouldBeNull()
        engine.coordinator.snapshot().cleanup.phase shouldBe "Done"
    }

    @Test
    fun `a client registered for the bucket starts it as the store is read, with no bind`() = engineTest { engine ->
        // Given: a client registered for the scope before its coordinator existed, and a result 8 days old
        engine.runtime.registry.register(engine.context, setOf(photos))
        engine.store.seed(earlierRecord("old", status = FAILED, ageMs = days(8)))

        // When: a warm start reads the store
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then: the registered context started it
        engine.store.writes shouldBe listOf("delete-all old")
    }

    @Test
    fun `a submit starts a cleanup that waits for a client's context`() = engineTest { engine ->
        // Given: a result no list had for 8 days, read by a warm start with no client's context
        engine.store.seed(earlierRecord("old", status = COMPLETED, ageMs = days(8)))
        engine.coordinator.warmStart()
        advanceUntilIdle()
        val waiting = engine.coordinator.snapshot().cleanup.phase

        // When: a transfer is submitted, which binds its client's context, with no Bind of its own
        engine.submit(engine.machine(startsAttempt = false))
        advanceUntilIdle()

        // Then: the submit started the cleanup
        waiting shouldBe "Due"
        engine.store.writes shouldBe listOf("delete-all old")
    }

    @Test
    fun `the cleanup's aborts go with the first available context, one bound here before one only registered`() =
        engineTest { engine ->
            // Given: a client registered for the scope before its coordinator existed, then a client bound here, and a
            // delivered record still to be aborted
            val registered = testContext()
            engine.runtime.registry.register(registered, setOf(photos))
            engine.coordinator.bind(engine.context)
            engine.store.seed(earlierRecord("record", status = FAILED, delivered = true, uploadId = "mpu-1"))
            engine.transport.script(ABORT, returning(Unit))

            // When: the store is read, with both contexts available
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // Then: the abort went through the bound client's transport (§5.10's order)
            engine.coordinator.snapshot().contexts shouldBe listOf(engine.context, registered)
            engine.transport.abortsSent shouldBe listOf("mpu-1")
            engine.transportContexts.single() shouldBeSameInstanceAs engine.context
            engine.store.record("record").shouldBeNull()
        }

    @Test
    fun `the cleanup keeps no client's context once its aborts are answered`() = engineTest { engine ->
        // Given: a running multipart upload saved with no part size, which reattach can't rebuild, so it fails it and
        // the run queues its abort, read by a warm start with no client's context
        val local = File(folder.newFolder(), "video.mp4").apply { writeBytes(ByteArray(10)) }
        engine.store.seed(earlierRecord("multipart", uploadId = "mpu-1").withSource(local))
        engine.transport.script(ABORT, returning(Unit))
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // When: a client the coordinator binds only weakly starts the run, which sends the abort
        val context = engine.bindWeakly()
        advanceUntilIdle()

        // Then: nothing of the cleanup's keeps that client's context from the GC; a snapshot, which holds the
        // contexts, is taken only after
        engine.store.record("multipart").shouldNotBeNull().uploadId.shouldBeNull()
        collectGarbageUntil { context.get() == null }
        engine.coordinator.snapshot().cleanup.phase shouldBe "Done"
    }

    @Test
    fun `an abort queued behind the closed gate keeps the run's context past the run, until it is answered`() =
        engineTest(gate = { RunGate(GrantState(visible = false, holdAttached = false, epoch = 0), usable) }) { engine ->
            // Given: a hidden process with no hold run, and a delivered record still to be aborted, read by a warm
            // start with no client's context
            engine.store.seed(earlierRecord("record", status = FAILED, delivered = true, uploadId = "mpu-1"))
            engine.transport.script(ABORT, returning(Unit))
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // When: a client the coordinator binds only weakly starts the run, which ends at its sweep with the abort
            // still queued (G1)
            val context = engine.bindWeakly()
            advanceUntilIdle()
            repeat(5) { System.gc() }

            // Then: the queued abort keeps that client's context, though no user of it
            engine.logger.messages.map { it.second } shouldContain
                "Transfer coordinator ${photos.hash16} deletes 0 of the 0 entries of its staging directory, which no " +
                "transfer needs."
            engine.transport.calls.shouldBeEmpty()
            (context.get() != null).shouldBeTrue()

            // When: the process becomes visible, so the abort goes
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
            advanceUntilIdle()

            // Then: once it was answered, nothing keeps the context; a snapshot is taken only after
            engine.transport.abortsSent shouldBe listOf("mpu-1")
            collectGarbageUntil { context.get() == null }
            engine.coordinator.snapshot().cleanup.queuedAborts.shouldBeEmpty()
        }

    @Test
    fun `a store that keeps its records in memory is never cleaned up`() = engineTest(
        store = RecordingTransferStore(StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE))
    ) { engine ->
        // Given: what another process left, which this one doesn't hold the lock for: a stale result, a stale upload
        // and an owed abort
        engine.store.seed(
            earlierRecord("result", status = COMPLETED, ageMs = days(30)),
            earlierRecord("upload", status = IN_PROGRESS, ageMs = days(30)),
            earlierRecord("abort", status = CANCELLED, delivered = true, uploadId = "mpu-1")
        )

        // When
        engine.startCleanup()
        advanceUntilIdle()

        // Then: nothing was written, aborted or read, and the cleanup never prepared
        engine.store.writes.shouldBeEmpty()
        engine.transport.calls.shouldBeEmpty()
        engine.store.log.count { it == "load" } shouldBe 0
        engine.coordinator.snapshot().cleanup.phase shouldBe "Idle"
    }

    @Test
    fun `a store that couldn't be read is cleaned up once a later read gives its records`() = engineTest { engine ->
        // Given: a result 8 days old, and a store whose first read fails
        engine.store.seed(earlierRecord("old", status = COMPLETED, ageMs = days(8)))
        val first = AtomicBoolean(true)
        engine.store.failing = { it == "load" && first.getAndSet(false) }

        // When: a client's warm start and bind find the store out of reach
        engine.startCleanup()
        advanceUntilIdle()

        // Then: nothing was cleaned up
        engine.coordinator.snapshot().reattach.shouldBeInstanceOf<Reattach.OutOfReach>()
        engine.store.record("old").shouldNotBeNull()

        // When: the next need reads it
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then: the bound context's cleanup ran on that read
        engine.store.log.count { it == "load" } shouldBe 2
        engine.store.writes shouldBe listOf("delete-all old")
    }

    @Test
    fun `a stale upload and download fail instead of starting over, as the store is read, with no context`() =
        engineTest { engine ->
            // Given: an upload and a download last written 7 days and a millisecond ago, which reattach would rebuild,
            // the upload's file gone since
            val directory = folder.newFolder()
            val local = File(directory, "photo.jpg").apply { writeBytes(ByteArray(10)) }
            engine.store.seed(
                earlierRecord("upload", status = IN_PROGRESS, ageMs = days(7) + 1).withSource(local),
                earlierRecord("download", kind = DOWNLOAD_FILE, status = WAITING, ageMs = days(7) + 1)
                    .into(File(directory, "a.mp4"))
            )
            local.delete()

            // When: a warm start reads the store, with no client's context
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // Then: each was written failed at its next revision, in load order, dated now and undelivered, with the
            // transfer error's texts and nothing underneath; nothing was sent
            engine.store.writes shouldBe listOf("upsert download 4 failed", "upsert upload 4 failed")
            val upload = engine.store.record("upload").shouldNotBeNull()
            upload.updatedAtMs shouldBe EPOCH_MS
            upload.delivered.shouldBeFalse()
            upload.lastError.shouldNotBeNull().toException().run {
                shouldBeInstanceOf<AmplifyS3TransferException>()
                message shouldBe "The upload had not run for more than 7 days, so it was stopped."
                recoverySuggestion shouldBe "Start the upload again."
                cause.shouldBeNull()
            }
            engine.store.record("download").shouldNotBeNull().lastError.shouldNotBeNull().toException().run {
                message shouldBe "The download had not run for more than 7 days, so it was stopped."
                recoverySuggestion shouldBe "Start the download again."
            }
            engine.transport.calls.shouldBeEmpty()
            // Not rebuilt, and kept for a list, as Swift's testAStaleUploadFailsInsteadOfStartingOver lists it.
            engine.coordinator.snapshot().run {
                transfers.shouldBeEmpty()
                undelivered.map { it.id.value } shouldBe listOf("download", "upload")
            }
        }

    @Test
    fun `a transfer is stale only past seven days, exactly seven kept`() = engineTest { engine ->
        // Given: uploads of a file as they saved it, last written 7 days less a millisecond, exactly 7 days and 7 days
        // and a millisecond ago
        val local = File(folder.newFolder(), "photo.jpg").apply { writeBytes(ByteArray(10)) }
        engine.store.seed(
            earlierRecord("younger", ageMs = days(7) - 1).withSource(local),
            earlierRecord("exact", ageMs = days(7)).withSource(local),
            earlierRecord("older", ageMs = days(7) + 1).withSource(local)
        )

        // When: the store is read, with no client's context, so no rebuilt one restarts
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then: only the oldest failed; the others were rebuilt, and wait for a client's context
        engine.store.writes shouldBe listOf("upsert older 4 failed")
        engine.store.record("exact").shouldNotBeNull().status shouldBe IN_PROGRESS
        engine.coordinator.snapshot().transfers.toSet() shouldBe setOf(TransferId("younger"), TransferId("exact"))
    }

    @Test
    fun `a paused transfer is never failed by age, nor a moving download or an upload with an upload ID`() =
        engineTest { engine ->
            // Given: 30-day-old records of a paused upload and download and of a download moving its partial onto its
            // local file, and of a running multipart upload with an upload ID saved with neither its file nor its part
            // size, which reattach can't rebuild (the two stale multipart tests below rebuild theirs)
            val directory = folder.newFolder()
            val local = File(directory, "photo.jpg").apply { writeBytes(ByteArray(10)) }
            val multipart = earlierRecord("multipart", status = IN_PROGRESS, ageMs = days(30), uploadId = "mpu-1")
            engine.store.seed(
                earlierRecord("paused-upload", status = PAUSED, ageMs = days(30)).withSource(local),
                earlierRecord("paused-download", kind = DOWNLOAD_FILE, status = PAUSED, ageMs = days(30))
                    .into(File(directory, "a.mp4")),
                earlierRecord("moving", kind = DOWNLOAD_FILE, status = MOVING, ageMs = days(30))
                    .into(File(directory, "b.mp4")),
                multipart
            )

            // When: the store is read, with no client's context
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // Then: none failed for its age: three were rebuilt, and the multipart upload failed as one reattach
            // can't resume, its upload ID kept for its abort; nothing was sent
            engine.store.writes shouldBe listOf("upsert multipart 4 failed")
            engine.store.record("multipart").shouldNotBeNull().run {
                uploadId shouldBe "mpu-1"
                lastError.shouldNotBeNull().toException().message shouldBe
                    ReattachErrors.cannotResume(multipart).message
            }
            engine.coordinator.snapshot().transfers.map { it.value }.toSet() shouldBe
                setOf("paused-upload", "paused-download", "moving")
            engine.transport.calls.shouldBeEmpty()
        }

    @Test
    fun `a stale multipart upload with an upload ID goes on after ListParts`() = engineTest { engine ->
        // Given: a multipart upload of three parts saved in progress 8 days ago as mpu-1, parts 1 and 2 stored then,
        // its file unchanged, whose S3 lists parts 1 and 2, takes part 3 and confirms the Complete
        engine.seedStaleMultipartUpload(1, 2)
        engine.transport.script(
            LIST_PARTS,
            returning(PartsPage(listOf(ListedPart(1, PART, "\"etag-1\""), ListedPart(2, PART, "\"etag-2\"")), null))
        )
        engine.transport.script(UPLOAD_PART, partUploaded)
        engine.transport.script(COMPLETE, completed())

        // When: the transfers are listed
        val listed = engine.list()
        advanceUntilIdle()

        // Then: it was listed, and completed with the Complete's ETag after ListParts and part 3 alone; nothing failed
        // it for its age, and S3 got no abort (Swift's testAStaleMultipartUploadWithAnUploadIDGoesOnAfterListParts)
        listed.single().upload().result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-mpu\""
        engine.transport.calls.map { it.operation } shouldBe listOf(LIST_PARTS, UPLOAD_PART, COMPLETE)
        engine.store.writes.filter { it.endsWith(" failed") }.shouldBeEmpty()
    }

    @Test
    fun `a stale multipart upload S3 no longer has fails as HeadObject decides`() = engineTest { engine ->
        // Given: a multipart upload saved in progress 8 days ago as mpu-1, part 1 stored then, whose ListParts gets
        // S3's 404 NoSuchUpload, and whose HeadObject gets a 404
        engine.seedStaleMultipartUpload(1)
        engine.transport.script(LIST_PARTS, throwing(s3Failure(404, "NoSuchUpload")))
        engine.transport.script(HEAD, throwing(s3Failure(404)))

        // When: the transfers are listed
        val listed = engine.list()
        advanceUntilIdle()

        // Then: it failed with not found, S3's NoSuchUpload, not for its age; S3 got ListParts and HeadObject, and no
        // abort (Swift's testAStaleMultipartUploadS3NoLongerHasFailsAsHeadObjectDecides)
        listed.single().upload().result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3NotFoundException>()
            .s3ErrorCode shouldBe "NoSuchUpload"
        engine.transport.calls.map { it.operation } shouldBe listOf(LIST_PARTS, HEAD)
    }

    @Test
    fun `a record no machine can go on from fails as reattach fails it, whatever its age`() = engineTest { engine ->
        // Given: records last written 8 days ago that this version can't rebuild: an upload saved without its file's
        // inode, an uploadData upload, and a download saved without its partial's name
        val directory = folder.newFolder()
        val local = File(directory, "photo.jpg").apply { writeBytes(ByteArray(10)) }
        val records = listOf(
            earlierRecord("upload", ageMs = days(8)).withSource(local).copy(sourceInode = null),
            earlierRecord("data", kind = UPLOAD_DATA, status = WAITING, ageMs = days(8)),
            earlierRecord("download", kind = DOWNLOAD_FILE, status = WAITING, ageMs = days(8))
                .copy(localPath = File(directory, "a.mp4"))
        )
        engine.store.seed(*records.toTypedArray())

        // When: a warm start reads the store, with no client's context
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then: each failed with reattach's texts, none as stale, as Swift's stale rule reads only rebuilt transfers
        records.forEach { record ->
            withClue(record.id.value) {
                engine.store.record(record.id.value).shouldNotBeNull().lastError.shouldNotBeNull().toException()
                    .message shouldBe ReattachErrors.cannotResume(record).message
            }
        }
        engine.logger.messages.map { it.second } shouldContain "Transfer coordinator ${photos.hash16} read 3 saved " +
            "transfers for its cleanup; 0 that had not run for more than 7 days failed."
    }

    @Test
    fun `a stale download's partial is deleted after its failed record`() = engineTest { engine ->
        // Given: a download last written 8 days ago into a folder holding its partial and another file
        val directory = folder.newFolder()
        val download = earlierRecord("download", kind = DOWNLOAD_FILE, ageMs = days(8)).into(File(directory, "a.mp4"))
        download.partial.writeBytes(ByteArray(10))
        val other = File(directory, "b.mp4").apply { writeBytes(ByteArray(10)) }
        engine.store.seed(download)
        val written = CompletableDeferred<Unit>()
        engine.store.holding = { line -> written.takeIf { line == "upsert download 4 failed" } }

        // When: the store is read, and its failed record's write is held
        engine.coordinator.warmStart()
        advanceUntilIdle()
        val heldPartial = download.partial.exists()
        written.complete(Unit)
        advanceUntilIdle()

        // Then: the partial waited for the failed record, in order with the writes, then went; the other file stays
        heldPartial.shouldBeTrue()
        engine.store.record("download").shouldNotBeNull().status shouldBe FAILED
        download.partial.exists().shouldBeFalse()
        other.exists().shouldBeTrue()
    }

    @Test
    fun `a record of a transfer taken in before the load is left to it`() = engineTest { engine ->
        // Given: a stale upload record, and its transfer, rebuilt from it and submitted before any load
        val record = earlierRecord("rebuilt", ageMs = days(30))
        engine.store.seed(record)
        val id = TransferId("rebuilt")
        val handle =
            TransferHandle<S3UploadResult>(id, EngineHarness.WAITING, engine.coordinator.control, engine.delivery)
        val machine = ScriptedMachine(id) { emptyList() }
        engine.coordinator.submit(
            TransferRequest(
                id,
                UPLOAD_FILE,
                machine,
                HandleRef.upload(handle),
                S3Operation(handle),
                engine.context,
                record
            )
        )

        // When: its submit loads the store, with its client's context bound
        advanceUntilIdle()

        // Then: the cleanup left the record alone, and the transfer runs on
        engine.store.writes.shouldBeEmpty()
        machine.events.filterIsInstance<TransferEvent.Fail>().shouldBeEmpty()
        engine.coordinator.snapshot().transfers shouldBe listOf(id)
    }

    @Test
    fun `a finished record taken in while the cleanup waits for a context is left to its transfer`() =
        engineTest { engine ->
            // Given: a failed result no list had for 8 days, read by a warm start with no client's context
            val record = earlierRecord("taken", status = FAILED, ageMs = days(8))
            engine.store.seed(record)
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // When: a transfer rebuilt from that record is submitted, which binds its client's context
            val id = TransferId("taken")
            val handle =
                TransferHandle<S3UploadResult>(id, EngineHarness.WAITING, engine.coordinator.control, engine.delivery)
            engine.coordinator.submit(
                TransferRequest(
                    id,
                    UPLOAD_FILE,
                    ScriptedMachine(id) { emptyList() },
                    HandleRef.upload(handle),
                    S3Operation(handle),
                    engine.context,
                    record
                )
            )
            advanceUntilIdle()

            // Then: the cleanup it started left the record to that transfer
            engine.coordinator.snapshot().cleanup.phase shouldBe "Done"
            engine.store.writes.shouldBeEmpty()
            engine.store.record("taken").shouldNotBeNull()
        }

    @Test
    fun `a finished record goes only once no list had it for more than seven days, in one write`() =
        engineTest { engine ->
            // Given: results no list had, last written 7 days less a millisecond, exactly 7 days, 7 days and a
            // millisecond and 30 days ago
            engine.store.seed(
                earlierRecord("younger", status = COMPLETED, ageMs = days(7) - 1),
                earlierRecord("exact", status = FAILED, ageMs = days(7)),
                earlierRecord("older", status = CANCELLED, ageMs = days(7) + 1),
                earlierRecord("oldest", status = COMPLETED, ageMs = days(30))
            )

            // When
            engine.startCleanup()
            advanceUntilIdle()

            // Then: the two older ones went in one batch, in load order, and the others stay for a list
            engine.store.writes shouldBe listOf("delete-all oldest older")
            engine.store.stored.map { it.record.id.value } shouldBe listOf("exact", "younger")
        }

    @Test
    fun `a finished record goes only once no list had it for more than seven days, before the list`() =
        engineTest { engine ->
            // Given: three completed uploads' results no handle got, created in that order, last written 7 days less a
            // millisecond, exactly 7 days, and 7 days and a millisecond ago
            val ages = listOf(days(7) - 1, days(7), days(7) + 1)
            engine.store.seed(
                *ages.mapIndexed { index, age ->
                    earlierRecord("upload-${index + 1}", status = COMPLETED, ageMs = age)
                        .copy(createdAtMs = EPOCH_MS - days(30) + index)
                }.toTypedArray()
            )

            // When: the transfers are listed
            val listed = engine.list()
            advanceUntilIdle()

            // Then: the first two are listed, completed; the third isn't, and its record was deleted first, before the
            // list deleted the other two (Swift's testAFinishedRecordGoesOnlyOnceNoListHadItForMoreThanSevenDays)
            listed.map { it.transferId } shouldBe listOf("upload-1", "upload-2")
            listed.forEach { it.upload().result().shouldBeSuccess() }
            engine.store.writes shouldBe listOf("delete-all upload-3", "delete upload-1", "delete upload-2")
        }

    @Test
    fun `a stale result leaves its list slot to a fresh one`() = engineTest(timeout = 60.seconds) { engine ->
        // Given: 1,000 completed uploads' results no handle got, last written 10 days ago, then two last written an
        // hour ago
        val limit = TransferCoordinator.UNDELIVERED_LIMIT
        val stale = (1..limit).map {
            earlierRecord(
                "stale-$it",
                status = COMPLETED,
                ageMs = days(10)
            ).copy(createdAtMs = EPOCH_MS - days(20) + it)
        }
        val recent = (1..2).map {
            earlierRecord("recent-$it", status = COMPLETED, ageMs = HOUR_MS)
                .copy(createdAtMs = EPOCH_MS - days(20) + limit + it)
        }
        engine.store.seed(*(stale + recent).toTypedArray())

        // When: the transfers are listed
        val listed = engine.list()
        advanceUntilIdle()

        // Then: the list has the two recent ones, which the stale ones took no slot from; the 1,000 went in the
        // cleanup's one write, and the two the list handed out after (Swift's testAStaleResultLeavesItsListSlotToAFreshOne)
        listed.map { it.transferId } shouldBe listOf("recent-1", "recent-2")
        engine.store.writes shouldBe listOf(
            "delete-all ${stale.joinToString(" ") { it.id.value }}",
            "delete recent-1",
            "delete recent-2"
        )
    }

    @Test
    fun `finished records past the list's limit are cleaned up too`() = engineTest(timeout = 60.seconds) { engine ->
        // Given: 1,000 completed uploads' results no handle got, then two cancelled multipart uploads' results past
        // the limit, mpu-1 last written 8 days ago and mpu-2 an hour ago, whose aborts S3 confirms
        val limit = TransferCoordinator.UNDELIVERED_LIMIT
        val kept = (1..limit).map {
            earlierRecord("kept-$it", status = COMPLETED, ageMs = days(1)).copy(createdAtMs = EPOCH_MS - days(20) + it)
        }
        val stale = earlierRecord("stale", status = CANCELLED, ageMs = days(8), uploadId = "mpu-1")
            .copy(createdAtMs = EPOCH_MS - days(20) + limit + 1)
        val recent = earlierRecord("recent", status = CANCELLED, ageMs = HOUR_MS, uploadId = "mpu-2")
            .copy(createdAtMs = EPOCH_MS - days(20) + limit + 2)
        engine.store.seed(*(kept + stale + recent).toTypedArray())
        engine.transport.script(ABORT, returning(Unit), returning(Unit))

        // When: the store is read and cleaned up
        engine.startCleanup()
        advanceUntilIdle()

        // Then: S3 got both aborts; the first record went, and the second was written at revision 4 without its
        // upload ID, still undelivered, its date kept, as a rewrite here keeps it; no other record was written, and
        // the list still keeps 1,000 (Swift's testFinishedRecordsPastTheListsLimitAreCleanedUpToo)
        engine.transport.abortsSent shouldBe listOf("mpu-1", "mpu-2")
        engine.store.writes.toSet() shouldBe setOf("delete-all stale", "upsert recent 4 cancelled")
        engine.store.record("recent").shouldNotBeNull().run {
            uploadId.shouldBeNull()
            delivered.shouldBeFalse()
            updatedAtMs shouldBe EPOCH_MS - HOUR_MS
        }
        engine.coordinator.snapshot().undelivered.size shouldBe limit
    }

    @Test
    fun `a list's bind starts a due cleanup before its hand-out, so a result stale by then goes unlisted`() =
        engineTest { engine ->
            // Given: a completed upload's result no handle got, 6 days old, read by a warm start with no client's
            // context, so it is kept and the cleanup waits
            engine.store.seed(earlierRecord("result", status = COMPLETED, ageMs = days(6)))
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val kept = engine.coordinator.snapshot().undelivered.map { it.id.value }

            // When: with the clock 2 days ahead, a client lists the transfers
            engine.clock.wallOffsetMs = days(2)
            val listed = engine.list()
            advanceUntilIdle()

            // Then: the list's bind started the cleanup, which removed the result, now 8 days old, before the list
            // could hand it out
            kept shouldBe listOf("result")
            listed.shouldBeEmpty()
            engine.store.writes shouldBe listOf("delete-all result")
            engine.coordinator.snapshot().undelivered.shouldBeEmpty()
        }

    @Test
    fun `a cancelled or failed download's partial is deleted, its local file and its result kept`() =
        engineTest { engine ->
            // Given: a download cancelled and one failed a day ago, their results not yet listed, whose partials and
            // local files are there, as a process killed between a terminal record and its partial's delete leaves
            // them (§5.15)
            val directory = folder.newFolder()
            val downloads = listOf(CANCELLED, FAILED).map { status ->
                val local = File(directory, "${status.storedName}.mp4").apply { writeBytes(ByteArray(10)) }
                earlierRecord(status.storedName, kind = DOWNLOAD_FILE, status = status, ageMs = days(1)).into(local)
            }
            downloads.forEach { it.partial.writeBytes(ByteArray(10)) }
            engine.store.seed(*downloads.toTypedArray())

            // When
            engine.startCleanup()
            advanceUntilIdle()

            // Then: each partial is gone; the local files and the records stay
            downloads.forEach { download ->
                withClue(download.status) {
                    download.partial.exists().shouldBeFalse()
                    checkNotNull(download.localPath).exists().shouldBeTrue()
                    engine.store.record(download.id.value).shouldNotBeNull().revision shouldBe 3
                }
            }
            engine.store.writes.shouldBeEmpty()
        }

    @Test
    fun `a completed download's partial name is left alone, as its rename took that file`() = engineTest { engine ->
        // Given: a download that completed a day ago, its result not yet listed, and a file at its partial's name
        val directory = folder.newFolder()
        val local = File(directory, "a.mp4").apply { writeBytes(ByteArray(10)) }
        val download = earlierRecord("download", kind = DOWNLOAD_FILE, status = COMPLETED, ageMs = days(1)).into(local)
        download.partial.writeBytes(ByteArray(10))
        engine.store.seed(download)

        // When
        engine.startCleanup()
        advanceUntilIdle()

        // Then: no delete was queued for it: a completed download has no partial to look for
        download.partial.exists().shouldBeTrue()
        local.exists().shouldBeTrue()
        engine.store.writes.shouldBeEmpty()
    }

    @Test
    fun `a partial whose name doesn't carry its transfer's ID is never deleted`() = engineTest { engine ->
        // Given: a finished download whose record names a file of the app's as its partial
        val directory = folder.newFolder()
        val photo = File(directory, "photo.jpg").apply { writeBytes(ByteArray(10)) }
        val record = earlierRecord("download", kind = DOWNLOAD_FILE, status = FAILED, ageMs = days(1))
            .copy(localPath = File(directory, "a.mp4"), partialName = "photo.jpg")
        engine.store.seed(record)

        // When
        engine.startCleanup()
        advanceUntilIdle()

        // Then: the file stays
        photo.exists().shouldBeTrue()
    }

    @Test
    fun `cleanup logs counts only, and names no key and no path`() = engineTest { engine ->
        // Given: records of a private key under a private folder: a stale upload, a stale result, a finished
        // download's partial, an upload whose file changed and an owed abort that S3 fails
        val secret = "private/us-east-1:abcd/secret.jpg"
        val directory = File(folder.root, "secret-folder").apply { mkdirs() }
        val changed = File(directory, "changed.jpg").apply { writeBytes(ByteArray(10)) }
        val staleFile = File(directory, "stale.jpg").apply { writeBytes(ByteArray(10)) }
        val download = earlierRecord("download", kind = DOWNLOAD_FILE, status = FAILED, ageMs = days(1), key = secret)
            .into(File(directory, "a.mp4"))
        download.partial.writeBytes(ByteArray(10))
        engine.store.seed(
            earlierRecord("stale", ageMs = days(8), key = secret).withSource(staleFile),
            earlierRecord("result", status = COMPLETED, ageMs = days(8), key = secret),
            earlierRecord("changed", status = PAUSED, key = secret).withSource(changed),
            earlierRecord("abort", status = FAILED, delivered = true, uploadId = "mpu-1", key = secret),
            download
        )
        changed.appendBytes(ByteArray(1))
        engine.transport.script(ABORT, throwing(s3Failure(403, "InvalidAccessKeyId")))

        // When
        engine.startCleanup()
        advanceUntilIdle()

        // Then: every line names the scope by its hash alone, counts, and gives only the upload ID
        val messages = engine.logger.messages.map { it.second }
        messages.forEach { message ->
            withClue(message) {
                message shouldNotContain secret
                message shouldNotContain "us-east-1:abcd"
                message shouldNotContain directory.path
                message shouldNotContain "secret"
            }
        }
        messages shouldContain "Transfer coordinator ${photos.hash16} read 5 saved transfers for its cleanup; 1 that " +
            "had not run for more than 7 days failed."
        messages shouldContain "Transfer coordinator ${photos.hash16} starts its cleanup: 1 finished transfers' " +
            "multipart uploads to abort, 1 finished transfers no list had for more than 7 days to remove, and 1 " +
            "uploads' local files to check."
        messages shouldContain "Transfer coordinator ${photos.hash16} found 1 unfinished uploads of its store whose " +
            "local file is missing or changed."
        engine.logger.messages.filter { it.first == LogLevel.Warn }.map { it.second } shouldBe listOf(
            "Transfer coordinator ${photos.hash16} could not abort multipart upload mpu-1, whose parts S3 keeps " +
                "until a later cleanup aborts it, for at most 7 days, or the bucket's lifecycle rule removes them."
        )
        engine.logger.causes.filterNotNull().shouldBeEmpty()
    }

    private suspend fun EngineHarness.list(): List<S3Transfer> =
        coordinator.listTransfers(context).shouldBeSuccess().data

    private fun S3Transfer.upload(): S3Operation<S3UploadResult> =
        kind.shouldBeInstanceOf<S3Transfer.Kind.Upload>().operation

    // A multipart upload of a sparse file of three parts, 5 MiB, 5 MiB and 100 bytes, saved in progress 8 days ago as
    // mpu-1, with [parts] stored then too, as a part's write dates its record (TransferTable.upsertPart).
    private fun EngineHarness.seedStaleMultipartUpload(vararg parts: Int) {
        val eightDaysAgo = EPOCH_MS - days(8)
        val local = sparseFile(folder.newFolder(), "video.mov", 2 * PART + 100)
        store.seed(savedMultipartUpload(local).copy(createdAtMs = eightDaysAgo - 1_000, updatedAtMs = eightDaysAgo))
        store.seedParts(*parts.map { savedPart(it, "\"etag-$it\"").copy(updatedAtMs = eightDaysAgo) }.toTypedArray())
    }

    private companion object {
        val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)
        val PART = PartPlan.MINIMUM_PART_SIZE

        const val HOUR_MS = 3_600_000L
    }
}
