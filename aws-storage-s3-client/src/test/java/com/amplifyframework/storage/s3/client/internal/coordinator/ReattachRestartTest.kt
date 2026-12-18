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
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.PartPlan
import com.amplifyframework.storage.s3.client.internal.machines.UploadDataMachine
import com.amplifyframework.storage.s3.client.internal.machines.UploadRequest
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.StoredStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.CompletedPart
import com.amplifyframework.storage.s3.client.internal.transport.ListPartsRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.PartsPage
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.transport.stagedFileName
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.CREATE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.LIST_PARTS
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.JvmFileInspector
import com.amplifyframework.storage.s3.client.support.ProcessDeathHarness
import com.amplifyframework.storage.s3.client.support.callsOf
import com.amplifyframework.storage.s3.client.support.complete
import com.amplifyframework.storage.s3.client.support.completed
import com.amplifyframework.storage.s3.client.support.created
import com.amplifyframework.storage.s3.client.support.gets
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.part
import com.amplifyframework.storage.s3.client.support.partUploaded
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.puts
import com.amplifyframework.storage.s3.client.support.region
import com.amplifyframework.storage.s3.client.support.register
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.savedUpload
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.sparseFile
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.submitDownloadFile
import com.amplifyframework.storage.s3.client.support.submitUpload
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * Reattach across a process death, with the process-death harness (§7 rule 6) over real SQLite stores: a process is
 * killed at an input boundary, and the next resumes what it saved with a warm start (D50), which a client's
 * construction sends once PR 31 wires it (known limit 3), and no submit: §5.22's crash windows mid-PutObject, mid-part
 * of a multipart upload and mid-download; and a record no machine can go on from, failed once and listed once. A paused
 * upload and a paused uploadData are each handed from one process's client to the next one's through a list.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReattachRestartTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val mib = 1024 * 1024

    // uploadData's machine for 100 bytes to "public/notes.txt" in [photos], below a threshold of 1,000 bytes.
    private fun uploadData(id: TransferId) = UploadDataMachine(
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
            multipartUploadPartSize = PartPlan.MINIMUM_PART_SIZE
        ),
        StagingSource.Bytes(ByteArray(100) { it.toByte() }),
        watchdog = null,
        sameFile = JvmFileInspector::isSameFile
    )

    // The one record the store in [directory] holds, read between two processes.
    private suspend fun savedRecord(directory: File): TransferRecord {
        val store = sqliteStore(directory)
        val record = store.load().single().record
        store.close()
        return record
    }

    // Answers a GetObject with [response], writing [body] a MiB at a time; once [before] bytes are in, it waits until
    // cancelled, as a connection a process death ends.
    private fun servesUntilKilled(response: ObjectResponse, body: ByteArray, before: Int): Answer = {
        checkNotNull(counter).respond(response)
        checkNotNull(sink).respond(response)
        var at = 0
        while (at < before) {
            val length = minOf(mib, before - at)
            checkNotNull(sink).write(at.toLong(), body, at, length)
            checkNotNull(counter).add(length.toLong())
            at += length
            yield()
        }
        awaitCancellation()
    }

    /**
     * An upload killed mid-PutObject is sent again whole by the next process at its warm start, which a client's
     * construction sends once PR 31 wires it: rebuilt from its record, it takes that client's context, checks its file
     * and completes (§5.22, the window "mid-part, with the body sent" for a single PutObject).
     *
     * - Given: a first process whose upload of a 100-byte file saved its first record and sends its PutObject
     * - When:
     *    - the process dies there, and a second process registers a client for the bucket and warms it up
     * - Then:
     *    - the record was saved waiting at revision 1; the second process sent one PutObject of the whole file, saved
     *      the restart at 2 and the completion at 3, and keeps the result for listTransfers
     */
    @Test
    fun `an upload killed mid-PutObject is sent again whole at the next process's warm start`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val local = folder.newFile("photo.jpg").apply { writeBytes(ByteArray(100) { it.toByte() }) }
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val upload = first.submitUpload(local, key = "public/photo.jpg")
            advanceUntilIdle()

            // When
            harness.kill(first)
            val atTheKill = savedRecord(stores)
            val second = harness.start()
            second.register(second.context)
            second.transport.script(PUT, putSucceeds("\"etag-1\""))
            second.coordinator.warmStart()
            advanceUntilIdle()
            val kept = second.coordinator.snapshot().keptResults
            harness.killAll()

            // Then
            atTheKill.status shouldBe TransferStatus.WAITING
            atTheKill.revision shouldBe 1
            val put = second.transport.puts().single()
            (put.body as UploadBody.FileRegion).run { start to endInclusive } shouldBe (0L to 99L)
            val done = savedRecord(stores)
            done.id shouldBe upload.id
            done.revision shouldBe 3
            done.status shouldBe TransferStatus.COMPLETED
            done.resultETag shouldBe "\"etag-1\""
            kept.getValue(upload.id).shouldBeInstanceOf<Result.Success<*>>()
        }

    /**
     * A multipart upload killed with one part in S3 goes on in the next process from its record and that part's: its
     * parts are checked against S3's with ListParts, and only those S3 lacks are sent, from their regions of the file,
     * before the Complete names every part (§5.17 step 4, §5.22's window "mid-part").
     *
     * - Given: a first process whose upload of a sparse file of three parts, 5 MiB, 5 MiB and 100 bytes, as `mpu-1`,
     *   saved part 1's ETag and sends parts 2 and 3
     * - When:
     *    - the process dies there, and a second process registers a client for the bucket and warms it up, S3 listing
     *      part 1
     * - Then:
     *    - the record kept `mpu-1` and part 1 at revision 3; the second process lists `mpu-1`'s parts, sends parts 2
     *      and 3 alone, and completes with the three ETags, its restart, parts and end saved at revisions 4 to 7
     */
    @Test
    fun `a multipart upload killed mid-part sends only the parts S3 lacks at the next process's warm start`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val part = PartPlan.MINIMUM_PART_SIZE
            val local = sparseFile(folder.root, "video.mov", 2 * part + 100)
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(CREATE, created("mpu-1"))
            first.transport.script(
                UPLOAD_PART,
                partUploaded,
                *Array(2) {
                    waitsFor(CompletableDeferred(), partUploaded)
                }
            )
            val upload = first.submitUpload(local, key = "public/video.mov", multipartUploadThreshold = 100)
            advanceUntilIdle()

            // When
            harness.kill(first)
            val atTheKill = sqliteStore(stores).let { store -> store.load().single().also { store.close() } }
            val second = harness.start()
            second.register(second.context)
            second.transport.script(LIST_PARTS, returning(PartsPage(listOf(ListedPart(1, part, "\"etag-1\"")), null)))
            second.transport.script(UPLOAD_PART, partUploaded, partUploaded)
            second.transport.script(COMPLETE, completed())
            second.coordinator.warmStart()
            advanceUntilIdle()
            val kept = second.coordinator.snapshot().keptResults
            harness.killAll()

            // Then
            atTheKill.record.run { Triple(uploadId, partSize, revision) } shouldBe Triple("mpu-1", part, 3L)
            atTheKill.parts.map { it.number to it.eTag } shouldBe listOf(1 to "\"etag-1\"")
            second.transport.callsOf(LIST_PARTS).map { (it.request as ListPartsRequest).uploadId } shouldBe
                listOf("mpu-1")
            second.transport.callsOf(UPLOAD_PART).map {
                it.part.partNumber to it.region.start
            }.sortedBy { it.first } shouldBe
                listOf(2 to part, 3 to 2 * part)
            second.transport.callsOf(COMPLETE).single().complete.parts shouldBe
                (1..3).map { CompletedPart(it, "\"etag-$it\"") }
            val done = savedRecord(stores)
            done.id shouldBe upload.id
            done.revision shouldBe 7
            done.status shouldBe TransferStatus.COMPLETED
            kept.getValue(upload.id).shouldBeInstanceOf<Result.Success<*>>()
        }

    /**
     * An uploadData killed while paused is listed by a client of the next process, paused and with no local file, and
     * resumes from the staged copy its paused record names, which the store's load reads from the scope's staging
     * directory: rebuilt paused, it sends nothing until the listed operation's resume, which checks the copy and sends
     * it whole, and the copy goes once the upload completes (§5.22, §5.15; Swift's
     * testAnUploadDataWhoseCopyOutlivedADrainIsResumedByAnotherClient, with the process death in place of a drain).
     *
     * - Given: a first process whose uploadData of 100 bytes was staged, saved and sent, then paused
     * - When:
     *    - the process dies there; a client of a second process lists the bucket's transfers, and resumes the upload
     *      with the listed operation
     * - Then:
     *    - the paused record named the copy, with no local file; the list has the upload, paused, with its key and no
     *      local file; nothing was sent until the resume, then one PutObject of the whole copy, with the listing
     *      client's context; its result is the object, and its record and the copy are then gone
     */
    @Test
    fun `an uploadData whose copy outlived its process is listed and resumed by the next process's client`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val id = TransferId.random()
            val upload = first.submit(uploadData(id), id, persisted = true, kind = TransferKind.UPLOAD_DATA)
            advanceUntilIdle()
            upload.operation.pause()
            advanceUntilIdle()
            val copy = File(first.stagingDirectory(), id.stagedFileName())

            // When
            harness.kill(first)
            val atTheKill = savedRecord(stores)
            val second = harness.start()
            val client = testContext()
            second.transport.script(PUT, putSucceeds("\"etag-1\""))
            val listed = second.coordinator.listTransfers(client).shouldBeSuccess().data
            advanceUntilIdle()
            val sentWhilePaused = second.transport.calls.size
            val copyWhilePaused = copy.exists()
            val operation = (listed.single().kind as S3Transfer.Kind.Upload).operation
            val stateWhenListed = operation.state
            operation.resume()
            val result = operation.result()
            second.coordinator.quiesce()
            harness.killAll()
            val store = sqliteStore(stores)
            val left = store.load()
            store.close()

            // Then
            atTheKill.run {
                status shouldBe TransferStatus.PAUSED
                kind shouldBe TransferKind.UPLOAD_DATA
                stagedName shouldBe copy.name
                localPath shouldBe null
            }
            listed.single().run {
                transferId shouldBe id.value
                path shouldBe "public/notes.txt"
                localFile shouldBe null
            }
            stateWhenListed shouldBe S3TransferState.PAUSED
            sentWhilePaused shouldBe 0
            copyWhilePaused.shouldBeTrue()
            val put = second.transport.puts("public/notes.txt").single()
            (put.body as UploadBody.FileRegion).run { Triple(file, start, endInclusive) } shouldBe Triple(copy, 0L, 99L)
            second.transportContexts.single() shouldBeSameInstanceAs client
            result.shouldBeSuccess().data.item.eTag shouldBe "\"etag-1\""
            left.shouldBeEmpty()
            copy.exists().shouldBeFalse()
        }

    /**
     * A download killed mid-body, after its 8 MiB checkpoint, resumes in the next process from that checkpoint with
     * `If-Match`, at its warm start, which a client's construction sends once PR 31 wires it, with no submit: reattach
     * rebuilds it (§5.22, the window "mid-download, before a checkpoint").
     *
     * - Given: a first process killed with 12 MiB of a 20 MiB object in the partial, its checkpoint at 8 MiB
     * - When:
     *    - a second process registers a client for the bucket and warms it up
     * - Then:
     *    - it asks for `bytes=8388608-` with If-Match on the pinned ETag, and the local file holds the object, whole
     */
    @Test
    fun `a download killed mid-body resumes from its checkpoint at the next process's warm start`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val bytes = objectBytes(20 * mib)
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(GET, servesUntilKilled(wholeObject(bytes.size.toLong()), bytes, before = 12 * mib))
            first.submitDownloadFile(local)
            advanceUntilIdle()
            harness.kill(first)
            val atTheKill = savedRecord(stores)

            // When
            val second = harness.start()
            second.register(second.context)
            second.transport.script(
                GET,
                serves(partialObject(8L * mib, 20L * mib - 1, 20L * mib), bytes.copyOfRange(8 * mib, 20 * mib))
            )
            second.coordinator.warmStart()
            advanceUntilIdle()
            harness.killAll()

            // Then
            atTheKill.bytesTransferred shouldBe 8L * mib
            atTheKill.pinnedETag shouldBe ETAG_1
            second.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(S3ByteRange.From(8L * mib) to ETAG_1)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
            savedRecord(stores).status shouldBe TransferStatus.COMPLETED
        }

    /**
     * A record no machine can go on from is failed once: the process that loads it saves it failed, and a later one
     * keeps it as a finished result no handle got, with the error it saved, writing nothing, until a list of one hands
     * it out once, when its record goes (MC 26; Swift's
     * testTheFailureOfARecordItCannotRebuildIsSavedForALaterCoordinator).
     *
     * - Given: a store an earlier version left with an upload in a state this version doesn't know
     * - When:
     *    - a first process warms the bucket up and dies, a second does too, and a third lists its transfers
     * - Then:
     *    - the first saved it failed at revision 4; the second kept it, failed with the same texts, and left it at 4;
     *      the third's list has it once, failed with those texts, and the store then holds nothing
     */
    @Test
    fun `a record no machine can go on from is failed by one process and listed once by a later one`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val local = folder.newFile("photo.jpg").apply { writeBytes(ByteArray(100)) }
            val saved = savedUpload(local, status = StoredStatus.of("uploading"))
            val seeding = sqliteStore(stores)
            seeding.upsert(saved)
            seeding.close()
            val harness = ProcessDeathHarness(stores, testScheduler)

            // When
            val first = harness.start()
            first.coordinator.warmStart()
            advanceUntilIdle()
            harness.kill(first)
            val failed = savedRecord(stores)
            val second = harness.start()
            second.coordinator.warmStart()
            advanceUntilIdle()
            val kept = second.coordinator.snapshot().undelivered
            harness.kill(second)
            val keptAt = savedRecord(stores).revision
            val third = harness.start()
            val listed = third.coordinator.listTransfers(third.context).shouldBeSuccess().data
            val listedOperation = (listed.single().kind as S3Transfer.Kind.Upload).operation
            val listedError = listedOperation.result().shouldBeFailure().error
            third.coordinator.quiesce()
            harness.killAll()
            val store = sqliteStore(stores)
            val left = store.load()
            store.close()

            // Then
            failed.status shouldBe TransferStatus.FAILED
            failed.revision shouldBe 4
            failed.lastError shouldBe StoredError.of(ReattachErrors.cannotResume(saved))
            kept shouldHaveSize 1
            val error = (kept.single().outcome as Result.Failure).error
            error.shouldBeInstanceOf<AmplifyS3TransferException>()
            error.message shouldBe ReattachErrors.cannotResume(saved).message
            keptAt shouldBe 4
            listed.map { it.transferId } shouldBe listOf(saved.id.value)
            listedError.shouldBeInstanceOf<AmplifyS3TransferException>()
            (listedError.message to listedError.recoverySuggestion) shouldBe
                ReattachErrors.cannotResume(saved).run { message to recoverySuggestion }
            left.shouldBeEmpty()
            (second.transport.calls + third.transport.calls).shouldBeEmpty()
        }

    /**
     * An upload paused in a process that then dies is listed by a client of the next process, paused, with its ID, key
     * and file; that client's resume, through the listed operation, sends it whole with that client's context, and it
     * completes: the unit counterpart of the device test (Swift's
     * testAClosedClientsPausedUploadIsListedByANewClientAndCompletes, with the process death in place of a drain).
     *
     * - Given: a first process whose upload of a 100-byte file is paused while its PutObject runs, and which then dies
     * - When:
     *    - a client of a second process lists the bucket's transfers, and resumes the upload with the listed operation
     * - Then:
     *    - the record was saved paused; the list has the upload, paused, with its ID, key and file; the resume's one
     *      PutObject went with the listing client's context and sent the whole file, and the result is the object
     */
    @Test
    fun `an upload paused in a process that died is listed by the next process's client, whose resume completes it`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val local = folder.newFile("photo.jpg").apply { writeBytes(ByteArray(100) { it.toByte() }) }
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val upload = first.submitUpload(local, key = "public/photo.jpg")
            advanceUntilIdle()
            upload.operation.pause()
            advanceUntilIdle()
            first.coordinator.quiesce()
            harness.kill(first)
            val atTheKill = savedRecord(stores)

            // When
            val second = harness.start()
            val client = testContext()
            second.transport.script(PUT, putSucceeds("\"etag-1\""))
            val listed = second.coordinator.listTransfers(client).shouldBeSuccess().data
            val operation = (listed.single().kind as S3Transfer.Kind.Upload).operation
            val stateWhenListed = operation.state
            operation.resume()
            val result = operation.result()
            harness.killAll()

            // Then
            atTheKill.status shouldBe TransferStatus.PAUSED
            listed.single().run {
                transferId shouldBe upload.id.value
                path shouldBe "public/photo.jpg"
                localFile shouldBe local
            }
            stateWhenListed shouldBe S3TransferState.PAUSED
            second.transportContexts.single() shouldBeSameInstanceAs client
            val put = second.transport.puts().single()
            (put.body as UploadBody.FileRegion).run { start to endInclusive } shouldBe (0L to 99L)
            result.shouldBeSuccess().data.item.eTag shouldBe "\"etag-1\""
        }
}
