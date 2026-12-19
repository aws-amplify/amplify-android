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
import com.amplifyframework.storage.s3.client.AmplifyS3AccessDeniedException
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3BucketInfo
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3DownloadResult
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.errors.S3ErrorMapper
import com.amplifyframework.storage.s3.client.internal.machines.UploadMachine
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.StoredKind
import com.amplifyframework.storage.s3.client.internal.store.StoredStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.SAVED_DOWNLOAD_KEY
import com.amplifyframework.storage.s3.client.support.SAVED_OBJECT
import com.amplifyframework.storage.s3.client.support.SAVED_UPLOAD_KEY
import com.amplifyframework.storage.s3.client.support.abortsSent
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.gets
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.puts
import com.amplifyframework.storage.s3.client.support.register
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.savedDownload
import com.amplifyframework.storage.s3.client.support.savedUpload
import com.amplifyframework.storage.s3.client.support.savedUploadData
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.stagedCopy
import com.amplifyframework.storage.s3.client.support.submitUpload
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * listTransfers over reattach (§5.17, D35, D37): what a load rebuilt, kept or failed, listed through the coordinator's
 * real listing, on virtual time, a fake transport and the JVM's file inspector. A rebuilt transfer gets its handle at
 * its first listing and a new operation onto it after; a call waits for the store's load; each finished result no
 * handle got is handed out once, and its record then settled; and the results a load kept count toward one limit with
 * this process's, at the load, at a delivery and at a release. Swift's ReattachTests, ReattachDownloadTests and
 * ListTransfersTests that need an earlier launch's records are ported by name where the logic ports, without the link
 * to an earlier launch's tasks, which Android never has (D50).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReattachListingTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    @get:Rule
    val folder = TemporaryFolder()

    private val files = AtomicInteger()

    // A file of [size] bytes in the test's folder, as an app saved one to upload.
    private fun source(size: Int = 100): File =
        folder.newFile("photo-${files.incrementAndGet()}.jpg").apply { writeBytes(ByteArray(size) { it.toByte() }) }

    // An upload an earlier process saved completed, which no handle got, with its object's result fields.
    private fun completedUpload(id: String = "upload-1", created: Long = 0, local: File = source()): TransferRecord =
        savedUpload(local, id = id, created = created).copy(
            status = TransferStatus.COMPLETED,
            resultETag = "\"etag-1\"",
            resultVersionId = "version-1",
            resultSize = 100,
            resultContentType = "image/jpeg",
            resultMetadata = mapOf("camera" to "X100")
        )

    private suspend fun EngineHarness.list(): Result<List<S3Transfer>, AmplifyS3Exception> =
        coordinator.listTransfers(context)

    private fun Result<List<S3Transfer>, AmplifyS3Exception>.ids(): List<String> =
        shouldBeSuccess().data.map { it.transferId }

    private suspend fun EngineHarness.snapshot() = coordinator.snapshot()

    private fun S3Transfer.upload(): S3Operation<S3UploadResult> =
        kind.shouldBeInstanceOf<S3Transfer.Kind.Upload>().operation

    private fun S3Transfer.download(): S3Operation<S3DownloadResult> =
        kind.shouldBeInstanceOf<S3Transfer.Kind.Download>().operation

    // MARK: A rebuilt transfer, listed

    /**
     * A paused upload an earlier process saved is listed paused, with a new operation onto the handle its first listing
     * makes, and that operation's resume checks its file and sends it whole (Swift's
     * testAPausedUploadStaysPausedAndResumes, without the link to its earlier task).
     *
     * - Given: an upload saved paused, created at 5 s, of a 100-byte file
     * - When:
     *    - the transfers are listed, then the upload is resumed with the listed operation, and its result taken
     * - Then:
     *    - the list has it alone, paused, with its ID, key, bucket, file and creation, and nothing was written or sent;
     *      the resume saved it waiting at revision 4, one PutObject sent it, and its result is the object; its record
     *      then goes, and the next list is empty
     */
    @Test
    fun `a paused upload an earlier process saved is listed paused, and its listed operation resumes it`() =
        engineTest { engine ->
            // Given
            val local = source()
            engine.store.seed(savedUpload(local, status = TransferStatus.PAUSED, created = 5_000))
            engine.transport.script(PUT, putSucceeds("\"etag-2\""))

            // When
            val listed = engine.list().shouldBeSuccess().data
            advanceUntilIdle()
            val writesWhilePaused = engine.store.writes
            val callsWhilePaused = engine.transport.calls.size
            val operation = listed.single().upload()
            val stateWhileListed = operation.state
            operation.resume()
            val result = operation.result()
            advanceUntilIdle()

            // Then
            listed.single().run {
                transferId shouldBe "upload-1"
                path shouldBe KEY
                bucket shouldBe S3BucketInfo(photos.bucket, photos.region)
                localFile shouldBe local
                createdAt shouldBe Instant.fromEpochMilliseconds(EPOCH_MS + 5_000)
            }
            stateWhileListed shouldBe PAUSED
            writesWhilePaused.shouldBeEmpty()
            callsWhilePaused shouldBe 0
            result.shouldBeSuccess().data.item.eTag shouldBe "\"etag-2\""
            engine.transport.puts() shouldHaveSize 1
            engine.store.writes shouldBe
                listOf("upsert upload-1 4 waiting", "upsert upload-1 5 completed", "delete upload-1")
            engine.list().ids().shouldBeEmpty()
        }

    /**
     * A paused download an earlier process saved is listed paused, with its local file, and its listed operation's
     * resume asks for the rest after its checkpoint, as Swift's does from its resume data (Swift's
     * testAPausedDownloadResumesFromItsSavedResumeData).
     *
     * - Given: a download saved paused, pinned at 400 of 1,000 bytes
     * - When:
     *    - the transfers are listed, and the download is resumed with the listed operation
     * - Then:
     *    - it was listed paused with its local file; the resume asked for `bytes=400-` with `If-Match`; its result
     *      names the local file, which holds the object
     */
    @Test
    fun `a paused download an earlier process saved is listed paused with its file, and resumes from its checkpoint`() =
        engineTest { engine ->
            // Given
            val local = File(folder.newFolder(), "video.mp4")
            engine.store.seed(savedDownload(local, status = TransferStatus.PAUSED))
            engine.transport.script(GET, serves(partialObject(400, 999, 1_000), BYTES.copyOfRange(400, 1_000)))

            // When
            val listed = engine.list().shouldBeSuccess().data
            val operation = listed.single().download()
            val stateWhileListed = operation.state
            operation.resume()
            val result = operation.result()

            // Then
            listed.map { it.localFile } shouldBe listOf(local)
            stateWhileListed shouldBe PAUSED
            engine.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(S3ByteRange.From(400) to ETAG_1)
            result.shouldBeSuccess().data.localFile shouldBe local
            local.readBytes().contentEquals(BYTES).shouldBeTrue()
        }

    /**
     * A rebuilt upload listed again once the app let go of the operation its first listing made gets a new operation
     * onto the handle that listing made, which two lists at once agree on: a progress collector of the first operation
     * goes on to the end, and the new operation's result is the object (Swift's
     * testAHandleAProgressStreamHoldsIsListedAgain and testTwoListsAtOnceAgreeOnOneNewOperation, for a transfer an
     * earlier process saved).
     *
     * - Given: an upload saved in progress, whose rebuilt PutObject waits
     * - When:
     *    - the transfers are listed, the app collects the listed operation's progress and lets go of the operation,
     *      the transfers are listed twice at once, and the PutObject then completes
     * - Then:
     *    - both later lists have one and the same new operation, not the first, showing the upload in progress; the
     *      collector ends with the completed snapshot, and the new operation's result is the object
     */
    @Test
    fun `a rebuilt upload listed again gets a new operation onto the handle its first listing made`() =
        engineTest { engine ->
            // Given
            engine.store.seed(savedUpload(source()))
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(gate, putSucceeds("\"etag-1\"")))

            // When
            val first = engine.list().shouldBeSuccess().data.single().upload()
            val snapshots = async { first.progress.toList() }
            advanceUntilIdle()
            engine.release(TransferId("upload-1"))
            val one = async { engine.list() }
            val other = async { engine.list() }
            val relisted = one.await().shouldBeSuccess().data.single().upload()
            val again = other.await().shouldBeSuccess().data.single().upload()
            val state = relisted.state
            gate.complete(Unit)
            val result = relisted.result()

            // Then
            again shouldBeSameInstanceAs relisted
            relisted shouldNotBeSameInstanceAs first
            relisted.transferId shouldBe "upload-1"
            state shouldBe IN_PROGRESS
            snapshots.await().last().state shouldBe COMPLETED
            result.shouldBeSuccess().data.item.eTag shouldBe "\"etag-1\""
        }

    /**
     * A call binds its client's context, which binds the rebuilt transfers that waited for a client of their bucket,
     * and lists them: one waiting for a context is listed too, and runs with the listing client's (Swift's
     * testATransferFoundInTheStoreWaitsForAnOpenClient, its open half, through a list).
     *
     * - Given: an upload saved in progress, loaded by a warm start with no client of its bucket, so it waits
     * - When:
     *    - a client lists the bucket's transfers
     * - Then:
     *    - the list has the upload, and its PutObject went with the listing client's context; it completed
     */
    @Test
    fun `a call binds the rebuilt transfers that waited for a client, and lists them`() = engineTest { engine ->
        // Given
        engine.store.seed(savedUpload(source()))
        engine.transport.script(PUT, putSucceeds())
        engine.coordinator.warmStart()
        advanceUntilIdle()
        val waiting = engine.snapshot().transferContexts.getValue(TransferId("upload-1"))

        // When
        val client = testContext()
        val listed = engine.coordinator.listTransfers(client).shouldBeSuccess().data
        val result = listed.single().upload().result()

        // Then
        waiting.shouldBeNull()
        listed.map { it.transferId } shouldBe listOf("upload-1")
        engine.transportContexts.single() shouldBeSameInstanceAs client
        result.shouldBeSuccess()
    }

    /**
     * A call's bind takes one of its client's users for each rebuilt transfer it binds, as acquireForBind takes one
     * (§5.16), held until that transfer's delivery, whether or not its result is taken (PR 27's Q3).
     *
     * - Given: an upload saved in progress, loaded with no client of its bucket, so it waits, its PutObject held
     * - When:
     *    - a client lists the bucket's transfers, the PutObject then completes, and the client lists them again
     * - Then:
     *    - while it ran the upload had the client's context, and the client two users, the upload's and its
     *      PutObject's; once it completed, its result untaken, the client had none, and the upload no context; the
     *      second list handed it out, giving back nothing more, and its record went
     */
    @Test
    fun `a call's bind gives a rebuilt transfer one of its client's users, which goes back at its delivery`() =
        engineTest { engine ->
            // Given
            engine.store.seed(savedUpload(source()))
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(gate, putSucceeds()))
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // When
            val client = testContext()
            val operation = engine.coordinator.listTransfers(client).shouldBeSuccess().data.single().upload()
            advanceUntilIdle()
            val usersWhileRunning = client.userCount
            val contextWhileRunning = engine.snapshot().transferContexts[TransferId("upload-1")]
            gate.complete(Unit)
            advanceUntilIdle()
            val usersOnceDelivered = client.userCount
            val contextOnceDelivered = engine.snapshot().transferContexts[TransferId("upload-1")]
            val handedOut = engine.coordinator.listTransfers(client).shouldBeSuccess().data
            advanceUntilIdle()

            // Then
            contextWhileRunning shouldBeSameInstanceAs client
            usersWhileRunning shouldBe 2
            operation.state shouldBe COMPLETED
            usersOnceDelivered shouldBe 0
            contextOnceDelivered.shouldBeNull()
            handedOut.single().upload() shouldBeSameInstanceAs operation
            client.userCount shouldBe 0
            engine.store.writes.last() shouldBe "delete upload-1"
            engine.logger.messages.none { (_, message) -> "internal error" in message }.shouldBeTrue()
        }

    /**
     * A rebuilt upload listed while no open client can bind it holds its listed operation's resume until a client
     * binds it, and saves it only then, as a resume before the bind waits for it (PR 28's known limit 8): saved paused
     * with nothing to send, it took no context from the listing client before that client was closed.
     *
     * - Given: an upload saved paused, listed by a client that is then closed
     * - When:
     *    - the listed operation resumes it, and later another client registers
     * - Then:
     *    - the resume wrote and sent nothing, the upload still shown paused and runnable for no hold, with no context;
     *      at the bind it was saved waiting at revision 4 and sent with the new client's context, and it completed;
     *      the closed client lent it no user
     */
    @Test
    fun `a rebuilt upload listed with no open client saves its listed operation's resume only at its bind`() =
        engineTest { engine ->
            // Given
            engine.store.seed(savedUpload(source(), status = TransferStatus.PAUSED))
            engine.transport.script(PUT, putSucceeds())
            val first = testContext()
            val operation = engine.coordinator.listTransfers(first).shouldBeSuccess().data.single().upload()
            first.close()

            // When
            operation.resume()
            advanceUntilIdle()
            val writesBeforeTheBind = engine.store.writes
            val sentBeforeTheBind = engine.transport.calls.size
            val held = engine.snapshot()
            val stateBeforeTheBind = operation.state
            val next = testContext()
            engine.register(next)
            advanceUntilIdle()

            // Then
            writesBeforeTheBind.shouldBeEmpty()
            sentBeforeTheBind shouldBe 0
            held.transferContexts[TransferId("upload-1")].shouldBeNull()
            held.holdRunnable shouldBe 0
            stateBeforeTheBind shouldBe PAUSED
            engine.store.writes shouldBe listOf("upsert upload-1 4 waiting", "upsert upload-1 5 completed")
            engine.transportContexts.single() shouldBeSameInstanceAs next
            operation.result().shouldBeSuccess()
            first.userCount shouldBe 0
        }

    /**
     * A rebuilt uploadData is listed with no local file, as Swift lists one with no `localURL`: its record names its
     * staged copy, never the app's data (PR 26's note).
     *
     * - Given: an uploadData saved paused, its staged copy in the bucket's staging directory
     * - When:
     *    - the transfers are listed
     * - Then:
     *    - it is listed as an upload, paused, with its key and no local file
     */
    @Test
    fun `a rebuilt uploadData is listed with no local file`() = engineTest(directory = folder.newFolder()) { engine ->
        // Given
        engine.store.seed(savedUploadData(engine.stagedCopy("upload-1"), status = TransferStatus.PAUSED))

        // When
        val listed = engine.list().shouldBeSuccess().data

        // Then
        listed.single().run {
            transferId shouldBe "upload-1"
            path shouldBe KEY
            localFile.shouldBeNull()
            upload().state shouldBe PAUSED
        }
    }

    /**
     * The list is oldest first by creation date, whatever order the coordinator took the transfers in: an upload
     * submitted before the store was read comes after an older one the store held (Swift's
     * testTheListIsOldestFirstByStartDate).
     *
     * - Given: a store holding a paused upload created at 1 s, and an upload submitted at 5 s, whose submit reads the
     *   store
     * - When:
     *    - the transfers are listed
     * - Then:
     *    - the saved upload comes first, then the new one, each with its creation date
     */
    @Test
    fun `the list is oldest first by creation date, a saved upload before one submitted before the store was read`() =
        engineTest { engine ->
            // Given
            engine.store.seed(savedUpload(source(), status = TransferStatus.PAUSED, created = 1_000))
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            advanceTimeBy(5_000)
            val submitted = engine.submitUpload(source())
            runCurrent()

            // When
            val listed = engine.list().shouldBeSuccess().data

            // Then
            listed.map { it.transferId } shouldBe listOf("upload-1", submitted.id.value)
            listed.map { it.createdAt } shouldBe
                listOf(EPOCH_MS + 1_000, EPOCH_MS + 5_000).map { Instant.fromEpochMilliseconds(it) }
        }

    // MARK: The wait for the load

    /**
     * A store that couldn't be opened when a call first read it, as before the device's first unlock, is read again at
     * the next call, which then lists what an earlier process saved; the first call fails with the store's own text,
     * where Swift's lists this launch's transfers (D37; Swift's testAStoreThatCouldNotBeOpenedIsReadAtTheNextList).
     *
     * - Given: a store that can't be opened yet, holding a paused upload and a completed download no handle got
     * - When:
     *    - the transfers are listed, the store can then be opened, and they are listed again
     * - Then:
     *    - the first call fails with `AmplifyS3TransferException` and the list's suggestion; the second lists the
     *      upload, paused, and the download, whose result names its local file
     */
    @Test
    fun `a store that couldn't be opened is read again at the next call, which lists what it holds`() =
        engineTest(store = RecordingTransferStore(failing = { it == "open" })) { engine ->
            // Given
            val local = File(folder.newFolder(), "video.mp4")
            val download = savedDownload(local, created = 1).copy(
                status = TransferStatus.COMPLETED,
                resultETag = ETAG_1,
                resultSize = 1_000
            )
            engine.store.seed(savedUpload(source(), status = TransferStatus.PAUSED), download)

            // When
            val first = engine.list()
            engine.store.failing = { false }
            val second = engine.list().shouldBeSuccess().data

            // Then
            val error = first.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>()
            error.recoverySuggestion shouldBe STORE_LATER
            second.map { it.transferId } shouldBe listOf("upload-1", "download-1")
            second[0].upload().state shouldBe PAUSED
            val result = second[1].download().result().shouldBeSuccess().data
            result.item.eTag shouldBe ETAG_1
            result.localFile shouldBe local
        }

    /**
     * A call made while the store's load is in flight waits for that load's records to be applied, as Swift's
     * listTransfers awaits reattach, and then lists what reattach made of them; it starts no second load.
     *
     * - Given: a store holding a paused upload and a completed upload no handle got, whose load, which a warm start
     *   asked for, waits
     * - When:
     *    - the transfers are listed while the load waits, and the load then goes through
     * - Then:
     *    - while the load waited the call wasn't answered, and waited in the coordinator; then it listed both, and the
     *      store was read once
     */
    @Test
    fun `a call waits for the store's load in flight, and lists what reattach made of it`() = engineTest { engine ->
        // Given
        engine.store.seed(
            savedUpload(source(), id = "a-paused", status = TransferStatus.PAUSED, created = 1),
            completedUpload(id = "b-completed", created = 2)
        )
        val load = CompletableDeferred<Unit>()
        engine.store.holding = { line -> load.takeIf { line == "load" } }
        engine.coordinator.warmStart()
        runCurrent()

        // When
        val listing = async { engine.list() }
        runCurrent()
        val whileLoading = engine.snapshot()
        val answeredWhileLoading = listing.isCompleted
        load.complete(Unit)
        val listed = listing.await().ids()

        // Then
        whileLoading.reattach.shouldBeInstanceOf<Reattach.Loading>()
        whileLoading.waitingLists shouldHaveSize 1
        answeredWhileLoading.shouldBeFalse()
        listed shouldBe listOf("a-paused", "b-completed")
        engine.store.log.count { it == "load" } shouldBe 1
    }

    /**
     * A call whose caller is cancelled while it waits for the store's load hands out nothing: the finished transfer it
     * would have listed stays for the next call (Swift's testACancelledCallHandsOutNothing).
     *
     * - Given: a store holding a completed upload no handle got, whose load waits
     * - When:
     *    - the transfers are listed, the call is cancelled while the load waits, the load goes on, and the transfers
     *      are listed again
     * - Then:
     *    - the first call ended cancelled, and nothing was written, waits or is offered; the second lists the upload,
     *      completed, and its record then goes
     */
    @Test
    fun `a call cancelled while it waits for the store's load hands out nothing, and the next call lists the result`() =
        engineTest { engine ->
            // Given
            engine.store.seed(completedUpload())
            val load = CompletableDeferred<Unit>()
            engine.store.holding = { line -> load.takeIf { line == "load" } }

            // When
            val listing = async { engine.list() }
            runCurrent()
            listing.cancel()
            load.complete(Unit)
            advanceUntilIdle()
            val cancelled = runCatching { listing.await() }
            val afterCancel = engine.snapshot()
            val writesAfterCancel = engine.store.writes
            val listed = engine.list().shouldBeSuccess().data
            advanceUntilIdle()

            // Then
            cancelled.exceptionOrNull().shouldBeInstanceOf<CancellationException>()
            writesAfterCancel.shouldBeEmpty()
            afterCancel.waitingLists.shouldBeEmpty()
            afterCancel.listOffers.shouldBeEmpty()
            afterCancel.undelivered.map { it.id.value } shouldBe listOf("upload-1")
            listed.map { it.transferId } shouldBe listOf("upload-1")
            listed.single().upload().state shouldBe COMPLETED
            engine.store.writes shouldBe listOf("delete upload-1")
        }

    // MARK: A finished result no handle got, handed out once

    /**
     * A finished upload no handle got is listed once, its result at once, and its record then goes (Swift's
     * testAFinishedRecordNoHandleGotIsListedOnceThenDeleted).
     *
     * - Given: an upload saved completed and not delivered, with the object's ETag, version ID, size, content type and
     *   metadata
     * - When:
     *    - the transfers are listed, and listed again
     * - Then:
     *    - the first list has it, completed at every byte, its result the object from the record; the record is
     *      deleted, and the second list is empty
     */
    @Test
    fun `a finished upload no handle got is listed once, its result at once, and its record then goes`() =
        engineTest { engine ->
            // Given
            engine.store.seed(completedUpload())

            // When
            val listed = engine.list().shouldBeSuccess().data
            advanceUntilIdle()
            val again = engine.list().ids()

            // Then
            listed.map { it.transferId } shouldBe listOf("upload-1")
            val operation = listed.single().upload()
            operation.state shouldBe COMPLETED
            operation.progress.last() shouldBe S3TransferProgress(100, 100, COMPLETED)
            operation.result().shouldBeSuccess().data.item shouldBe S3Item(
                path = KEY,
                size = 100,
                eTag = "\"etag-1\"",
                contentType = "image/jpeg",
                metadata = mapOf("camera" to "X100"),
                versionId = "version-1"
            )
            engine.store.writes shouldBe listOf("delete upload-1")
            again.shouldBeEmpty()
        }

    /**
     * A failed upload no handle got is listed with the error it saved: its case, texts and S3's status and code, and
     * never a cause. A credentials provider's failure reads its suggestion without the live one's pointer to the cause
     * the store doesn't keep (PR 18's note; Swift's testAFailedRecordIsListedWithTheErrorItSaved).
     *
     * - Given: an upload saved failed with S3's 503 SlowDown, and one whose credentials provider failed, neither
     *   delivered
     * - When:
     *    - the transfers are listed
     * - Then:
     *    - both are listed failed, with the errors they saved; their records are deleted
     */
    @Test
    fun `a failed upload no handle got is listed with the error it saved`() = engineTest { engine ->
        // Given
        val slowDown = AmplifyS3ServiceException(
            "S3 could not complete the request. S3 returned HTTP 503 SlowDown.",
            "Retry the operation later.",
            statusCode = 503,
            s3ErrorCode = "SlowDown"
        )
        val credentials = S3ErrorMapper.credentials(IllegalStateException("No token."))
        engine.store.seed(
            savedUpload(source(), id = "a-upload", created = 1)
                .copy(status = TransferStatus.FAILED, lastError = StoredError.of(slowDown)),
            savedUpload(source(), id = "b-upload", created = 2)
                .copy(status = TransferStatus.FAILED, lastError = StoredError.of(credentials))
        )

        // When
        val listed = engine.list().shouldBeSuccess().data
        advanceUntilIdle()

        // Then
        listed.map { it.upload().state } shouldBe listOf(FAILED, FAILED)
        val errors = listed.map { it.upload().result().shouldBeFailure().error }
        val restored = errors[0].shouldBeInstanceOf<AmplifyS3ServiceException>()
        listOf(restored.message, restored.recoverySuggestion, restored.statusCode, restored.s3ErrorCode) shouldBe
            listOf(slowDown.message, slowDown.recoverySuggestion, 503, "SlowDown")
        val provider = errors[1].shouldBeInstanceOf<AmplifyS3CredentialsException>()
        provider.message shouldBe credentials.message
        provider.recoverySuggestion shouldBe "Check the credentials provider passed to AmplifyS3Client."
        errors.forEach { it.cause.shouldBeNull() }
        engine.store.writes shouldBe listOf("delete a-upload", "delete b-upload")
    }

    /**
     * A finished download no handle got is listed once, as a download with its local file and its result at once, and
     * its record then goes; a ranged one's final snapshot counts the bytes its record holds (Swift's
     * testAFinishedDownloadRecordIsListedOnceWithItsFile).
     *
     * - Given: a download of bytes 0 to 1,023 of a 5,000-byte object, saved completed and not delivered, and a failed
     *   download, not delivered
     * - When:
     *    - the transfers are listed, and listed again
     * - Then:
     *    - the first list has both as downloads, with their local files; the first's result names its local file and
     *      the object, and its snapshot is 1,024 of 1,024 bytes, completed; the second's fails with its saved error;
     *      both records are deleted, and the second list is empty
     */
    @Test
    fun `a finished download no handle got is listed once as a download, with its file`() = engineTest { engine ->
        // Given
        val completedFile = File(folder.newFolder(), "video.mp4")
        val failedFile = File(folder.newFolder(), "song.mp3")
        val completed = savedDownload(completedFile, created = 1).copy(
            status = TransferStatus.COMPLETED,
            range = S3ByteRange.Closed(0, 1_023),
            totalBytes = 1_024,
            resultETag = ETAG_1,
            resultVersionId = "version-1",
            resultSize = 5_000
        )
        val denied =
            AmplifyS3AccessDeniedException("Access to the object was denied.", "Check the credentials' permissions.")
        val failed = savedDownload(failedFile, id = "download-2", created = 2)
            .copy(key = "public/song.mp3", status = TransferStatus.FAILED, lastError = StoredError.of(denied))
        engine.store.seed(completed, failed)

        // When
        val listed = engine.list().shouldBeSuccess().data
        advanceUntilIdle()
        val again = engine.list().ids()

        // Then
        listed.map { it.transferId } shouldBe listOf("download-1", "download-2")
        listed.map { it.localFile } shouldBe listOf(completedFile, failedFile)
        val operation = listed[0].download()
        operation.progress.last() shouldBe S3TransferProgress(1_024, 1_024, COMPLETED)
        val result = operation.result().shouldBeSuccess().data
        result.localFile shouldBe completedFile
        listOf(result.item.path, result.item.eTag, result.item.versionId) shouldBe
            listOf(VIDEO_KEY, ETAG_1, "version-1")
        val error = listed[1].download().result().shouldBeFailure().error
        error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
        (error.message to error.recoverySuggestion) shouldBe (denied.message to denied.recoverySuggestion)
        engine.store.writes shouldBe listOf("delete download-1", "delete download-2")
        again.shouldBeEmpty()
    }

    /**
     * An upload no machine can go on from fails, is listed once as failed with its multipart upload named as to be
     * aborted, and startup cleanup sends its abort; while that fails, its record is kept, marked delivered with its
     * upload ID, for a later abort (Swift's testARecordItCannotRebuildIsListedOnceAsFailed, with a state this version
     * doesn't know in place of a part size the plan would change).
     *
     * - Given: an upload saved in a state this version doesn't know, as upload `mpu-1`, and S3 failing its abort with a
     *   403 no retry gets past
     * - When:
     *    - the transfers are listed, and listed again
     * - Then:
     *    - the first list has it, failed, with its file, its result `AmplifyS3TransferException` naming the multipart
     *      upload to abort; the store got it failed at its next revision, 4, then, after the list, delivered at 5,
     *      both with the upload ID; S3 got only the abort of `mpu-1`, and the second list is empty
     */
    @Test
    fun `a record no machine can go on from is listed once as failed, then kept delivered for its abort`() =
        engineTest { engine ->
            // Given
            val local = source()
            engine.store.seed(savedUpload(local, status = StoredStatus.of("uploading")).copy(uploadId = "mpu-1"))
            engine.transport.script(ABORT, throwing(s3Failure(403, "InvalidAccessKeyId")))

            // When
            val listed = engine.list().shouldBeSuccess().data
            advanceUntilIdle()
            val again = engine.list().ids()

            // Then
            listed.map { it.transferId } shouldBe listOf("upload-1")
            listed.map { it.localFile } shouldBe listOf(local)
            val operation = listed.single().upload()
            operation.state shouldBe FAILED
            val error = operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>()
            error.message shouldBe "The upload saved in the transfer store could not be resumed, so it was stopped, " +
                "and its multipart upload is to be aborted."
            error.recoverySuggestion shouldBe "Start the upload again."
            engine.store.upserted.map { listOf(it.revision, it.status, it.delivered, it.uploadId) } shouldBe listOf(
                listOf(4L, TransferStatus.FAILED, false, "mpu-1"),
                listOf(5L, TransferStatus.FAILED, true, "mpu-1")
            )
            engine.transport.abortsSent shouldBe listOf("mpu-1")
            again.shouldBeEmpty()
        }

    /**
     * An upload saved without its file's modification time, and a download saved without its local file, can't be
     * rebuilt: each is listed once, failed with its kind's texts and nothing underneath, and its record then goes
     * (Swift's testAnUploadOrDownloadRecordItCannotRebuildIsListedOnceThenRemoved).
     *
     * - Given: those two records, the upload the older
     * - When:
     *    - the transfers are listed, and listed again
     * - Then:
     *    - the first list has both, failed, the upload with its file and the download with none; each was saved failed
     *      at its next revision, then deleted; the second list is empty
     */
    @Test
    fun `an upload or a download no machine can go on from is listed once, failed with its kind's texts`() =
        engineTest { engine ->
            // Given
            val local = source()
            val upload = savedUpload(local, id = "a-upload", created = 1).copy(sourceMtimeNs = null)
            val download = savedDownload(File(folder.newFolder(), "video.mp4"), id = "b-download", created = 2)
                .copy(localPath = null)
            engine.store.seed(upload, download)

            // When
            val listed = engine.list().shouldBeSuccess().data
            advanceUntilIdle()
            val again = engine.list().ids()

            // Then
            listed.map { it.transferId } shouldBe listOf("a-upload", "b-download")
            listed.map { it.localFile } shouldBe listOf(local, null)
            val errors = listOf(
                listed[0].upload().result().shouldBeFailure().error,
                listed[1].download().result().shouldBeFailure().error
            )
            errors.map { it.javaClass.simpleName to (it.message to it.recoverySuggestion) } shouldBe listOf(
                "AmplifyS3TransferException" to (
                    "The upload saved in the transfer store could not be resumed, so it was stopped." to
                        "Start the upload again."
                    ),
                "AmplifyS3TransferException" to (
                    "The download saved in the transfer store could not be resumed, so it was stopped." to
                        "Start the download again."
                    )
            )
            errors.forEach { it.cause.shouldBeNull() }
            engine.store.writes shouldBe listOf(
                "upsert a-upload 4 failed",
                "upsert b-download 5 failed",
                "delete a-upload",
                "delete b-download"
            )
            again.shouldBeEmpty()
        }

    /**
     * A cancelled multipart upload no handle got, still to be aborted, is listed once; startup cleanup's abort of it
     * fails, so its record stays, marked delivered with its upload ID, for a later abort; one whose result a handle
     * already got only waits for its abort, which cleanup sends, so a list leaves it alone (Swift's
     * testACancelledMultipartUploadWhoseAbortFailsIsKeptMarkedDelivered and
     * testADeliveredRecordThatOnlyAwaitsItsAbortIsLeftToCleanup).
     *
     * - Given: a multipart upload saved cancelled with its upload ID `mpu-1`, not delivered, and one saved cancelled
     *   and delivered with `mpu-2`, whose aborts S3 fails with 403s no retry gets past
     * - When:
     *    - the transfers are listed, and listed again
     * - Then:
     *    - the first list has the undelivered one alone, cancelled; its record is written again at its next revision,
     *      delivered, with its upload ID; the other is never written; S3 got the two aborts, and the second list is
     *      empty
     */
    @Test
    fun `a cancelled multipart upload still owing its abort is listed once, then kept delivered`() =
        engineTest { engine ->
            // Given
            val cancelled = savedUpload(source(), id = "a-upload", created = 1).copy(
                status = TransferStatus.CANCELLED,
                uploadId = "mpu-1",
                partSize = 5_242_880,
                lastError = StoredError.of(UploadMachine.cancelled())
            )
            val delivered = savedUpload(source(), id = "b-upload", created = 2).copy(
                status = TransferStatus.CANCELLED,
                delivered = true,
                uploadId = "mpu-2",
                partSize = 5_242_880
            )
            engine.store.seed(cancelled, delivered)
            engine.transport.script(
                ABORT,
                throwing(s3Failure(403, "InvalidAccessKeyId")),
                throwing(s3Failure(403, "InvalidAccessKeyId"))
            )

            // When
            val listed = engine.list().shouldBeSuccess().data
            advanceUntilIdle()
            val again = engine.list().ids()

            // Then
            listed.map { it.transferId } shouldBe listOf("a-upload")
            listed.single().upload().state shouldBe CANCELLED
            listed.single().upload().result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            engine.store.upserted.map {
                listOf(it.id.value, it.revision, it.delivered, it.uploadId, it.status)
            } shouldBe
                listOf(listOf("a-upload", 4L, true, "mpu-1", TransferStatus.CANCELLED))
            engine.store.writes.none { it.contains("b-upload") }.shouldBeTrue()
            engine.transport.abortsSent shouldBe listOf("mpu-1", "mpu-2")
            again.shouldBeEmpty()
        }

    /**
     * A record of a kind this version doesn't know is never listed, as Swift's store drops such a row at its read: an
     * unfinished one is saved failed, for cleanup, and neither it nor a finished one is kept for a list (PR 28's open
     * question 1).
     *
     * - Given: a transfer of an unknown kind saved in progress, and one saved failed
     * - When:
     *    - the transfers are listed
     * - Then:
     *    - the list is empty; the unfinished one was saved failed at its next revision, and the store still holds both;
     *      nothing is kept for a list
     */
    @Test
    fun `a record of a kind this version doesn't know is never listed, and waits in the store`() =
        engineTest { engine ->
            // Given
            val stream = StoredKind.of("upload_stream")
            engine.store.seed(
                savedUpload(source(), id = "a-stream", created = 1).copy(kind = stream),
                savedUpload(source(), id = "b-stream", created = 2).copy(kind = stream, status = TransferStatus.FAILED)
            )

            // When
            val listed = engine.list().ids()
            advanceUntilIdle()

            // Then
            listed.shouldBeEmpty()
            engine.store.writes shouldBe listOf("upsert a-stream 4 failed")
            engine.store.stored.map { it.record.id.value } shouldBe listOf("a-stream", "b-stream")
            engine.snapshot().run {
                undelivered.shouldBeEmpty()
                transfers.shouldBeEmpty()
            }
        }

    /**
     * A download rebuilt from the store that finished with no handle, as no list had made it one, is listed once: its
     * first listing makes its handle, finished at once with the result it kept, which names its local file, and its
     * record then goes (ReattachDownloadTests' testADownloadFileFinishingWithNoHandleIsListedOnce, for a download an
     * earlier process saved).
     *
     * - Given: a download saved in progress, pinned at 400 of 1,000 bytes, a client registered for its bucket, and a
     *   warm start, after which it completed with no handle
     * - When:
     *    - the transfers are listed, and listed again
     * - Then:
     *    - its result was kept; the first list has it, completed at 1,000 of 1,000 bytes, its final snapshot, with its
     *      local file, which holds the object, and its result names it; the record is then deleted, nothing is kept,
     *      and the second list is empty
     */
    @Test
    fun `a rebuilt download that finished with no handle is listed once, its new handle finished with its result`() =
        engineTest { engine ->
            // Given
            val local = File(folder.newFolder(), "video.mp4")
            engine.store.seed(savedDownload(local))
            engine.register(engine.context)
            engine.transport.script(GET, serves(partialObject(400, 999, 1_000), BYTES.copyOfRange(400, 1_000)))
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val kept = engine.snapshot().keptResults.keys

            // When
            val listed = engine.list().shouldBeSuccess().data
            advanceUntilIdle()
            val again = engine.list().ids()

            // Then
            kept shouldBe setOf(TransferId("download-1"))
            listed.map { it.transferId } shouldBe listOf("download-1")
            listed.single().localFile shouldBe local
            val operation = listed.single().download()
            operation.state shouldBe COMPLETED
            operation.progress.last() shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
            operation.result().shouldBeSuccess().data.localFile shouldBe local
            local.readBytes().contentEquals(BYTES).shouldBeTrue()
            engine.store.writes.last() shouldBe "delete download-1"
            engine.snapshot().run {
                keptResults.shouldBeEmpty()
                transfers.shouldBeEmpty()
                untakenResults.shouldBeEmpty()
            }
            again.shouldBeEmpty()
        }

    /**
     * A call whose caller is cancelled once its reply is built hands out nothing it was offered, a result a load kept
     * and a rebuilt transfer's alike, and the next call hands each out once: the hand-out's two phases (§5.17), which
     * Swift has no counterpart of, since a cancelled task never drops a value a call returned.
     *
     * - Given: a completed upload no handle got, and a download rebuilt with a registered client, which completed with
     *   no handle
     * - When:
     *    - a call is made, and its caller is cancelled once its reply is built, before it resumes: a barrier queued
     *      after the call is released after the reply completes and before the caller runs again, so select's prompt
     *      cancellation ends the call (TransferListingTest pins the check for a reply select has at once); then a
     *      second call
     * - Then:
     *    - the first caller ended cancelled, without its list, and nothing was written or stays offered: the loaded
     *      result is still kept, and the rebuilt one, given its handle, still untaken; the second call lists both, and
     *      their records then go
     */
    @Test
    fun `a call cancelled once its reply is built hands out nothing, and the next call hands out each result`() =
        engineTest { engine ->
            // Given
            val local = File(folder.newFolder(), "video.mp4")
            engine.store.seed(completedUpload(created = 1), savedDownload(local, created = 2))
            engine.register(engine.context)
            engine.transport.script(GET, serves(partialObject(400, 999, 1_000), BYTES.copyOfRange(400, 1_000)))
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val writes = engine.store.writes

            // When
            var outcome: Result<List<S3Transfer>, AmplifyS3Exception>? = null
            val caller = launch(start = CoroutineStart.UNDISPATCHED) { outcome = engine.list() }
            launch(Dispatchers.Unconfined) {
                engine.coordinator.quiesce()
                caller.cancel()
            }
            advanceUntilIdle()
            val afterCancel = engine.snapshot()
            val writesAfterCancel = engine.store.writes
            val listed = engine.list().ids()
            advanceUntilIdle()

            // Then
            caller.isCancelled.shouldBeTrue()
            outcome.shouldBeNull()
            writesAfterCancel shouldBe writes
            afterCancel.listOffers.shouldBeEmpty()
            afterCancel.undelivered.map { it.id.value } shouldBe listOf("upload-1")
            afterCancel.untakenResults shouldBe listOf(TransferId("download-1"))
            listed shouldBe listOf("upload-1", "download-1")
            engine.store.writes.drop(writes.size).toSet() shouldBe setOf("delete upload-1", "delete download-1")
        }

    /**
     * Of two calls at once, the first alone gets each finished result no handle got, a result a load kept and a
     * rebuilt transfer's alike: the first reply offers it, and the second call, answered before the first settles,
     * doesn't list it, so it is handed out once (D35), as this process's results are (TransferListingTest).
     *
     * - Given: a completed upload no handle got, and a download rebuilt with a registered client, which completed with
     *   no handle
     * - When:
     *    - two calls are made at once
     * - Then:
     *    - the first lists both, and the second neither; each record is deleted once, and nothing stays kept or offered
     */
    @Test
    fun `of two calls at once, the first alone gets each finished result no handle got, and only once`() =
        engineTest { engine ->
            // Given
            val local = File(folder.newFolder(), "video.mp4")
            engine.store.seed(completedUpload(created = 1), savedDownload(local, created = 2))
            engine.register(engine.context)
            engine.transport.script(GET, serves(partialObject(400, 999, 1_000), BYTES.copyOfRange(400, 1_000)))
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val writes = engine.store.writes

            // When
            val one = async { engine.list() }
            val other = async { engine.list() }
            val lists = listOf(one.await().ids(), other.await().ids())
            advanceUntilIdle()

            // Then
            lists shouldBe listOf(listOf("upload-1", "download-1"), emptyList())
            engine.store.writes.drop(writes.size).sorted() shouldBe listOf("delete download-1", "delete upload-1")
            engine.snapshot().run {
                undelivered.shouldBeEmpty()
                untakenResults.shouldBeEmpty()
                listOffers.shouldBeEmpty()
                transfers.shouldBeEmpty()
            }
        }

    // MARK: The 1,000 cap

    /**
     * The 1,000 holds for the finished transfers a load reads: the coordinator keeps the oldest 1,000, a list hands
     * them out, and the rest stay in the store alone, undelivered, for a later process (Swift's
     * testTheCoordinatorKeepsABoundedNumberOfTheFinishedTransfersItLoads).
     *
     * - Given: a store holding one more completed upload no handle got than the limit, each created a millisecond
     *   after the one before
     * - When:
     *    - the transfers are listed
     * - Then:
     *    - the oldest 1,000 are listed, and their records deleted; the newest isn't listed, and its record is left in
     *      the store, unwritten
     */
    @Test
    fun `a list hands out the oldest 1,000 finished transfers a load read, and the rest wait in the store`() =
        engineTest(timeout = 60.seconds) { engine ->
            // Given
            val local = source()
            val limit = TransferCoordinator.UNDELIVERED_LIMIT
            val stored = (0..limit).map { index ->
                savedUpload(local, id = "done-%04d".format(index), created = index.toLong())
                    .copy(status = TransferStatus.COMPLETED, resultETag = "\"etag\"")
            }
            engine.store.seed(*stored.toTypedArray())

            // When
            val listed = engine.list().ids()
            advanceUntilIdle()

            // Then
            listed shouldHaveSize limit
            listed.last() shouldBe "done-0999"
            listed.contains("done-1000").shouldBeFalse()
            engine.store.writes shouldHaveSize limit
            engine.store.writes.none { it == "delete done-1000" }.shouldBeTrue()
            engine.store.stored.map { it.record.id.value } shouldBe listOf("done-1000")
        }

    /**
     * The results a load kept and this process's count toward one limit: once 1,000 are kept, a transfer of this
     * process that finishes with its operation gone stays in the store alone, undelivered, for a later process
     * (Swift's testTheCoordinatorKeepsABoundedNumberOfFinishedTransfers).
     *
     * - Given: a store holding as many completed uploads no handle got as the limit, and an upload of this process,
     *   whose submit loads them, whose operation the app then let go of, and which then completed
     * - When:
     *    - the transfers are listed
     * - Then:
     *    - the 1,000 saved ones are listed, and the new one is not; its completed record is kept, undelivered, and a
     *      debug note names it
     */
    @Test
    fun `the results a load kept and this process's count toward one limit, past which one waits in the store`() =
        engineTest(timeout = 60.seconds) { engine ->
            // Given
            val local = source()
            val limit = TransferCoordinator.UNDELIVERED_LIMIT
            val stored = (0 until limit).map { index ->
                savedUpload(local, id = "done-%04d".format(index), created = index.toLong())
                    .copy(status = TransferStatus.COMPLETED, resultETag = "\"etag\"")
            }
            engine.store.seed(*stored.toTypedArray())
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(gate, putSucceeds("\"etag-new\"")))
            val upload = engine.submitUpload(local)
            advanceUntilIdle()
            engine.release(upload.id)
            gate.complete(Unit)
            advanceUntilIdle()

            // When
            val listed = engine.list().ids()
            advanceUntilIdle()

            // Then
            listed shouldHaveSize limit
            listed.contains(upload.id.value).shouldBeFalse()
            engine.store.writes.none { it == "delete ${upload.id.value}" }.shouldBeTrue()
            engine.store.stored.single().record.run {
                id shouldBe upload.id
                status shouldBe TransferStatus.COMPLETED
                delivered.shouldBeFalse()
            }
            val storeOnly =
                "keeps transfer ${upload.id.value}'s result in its store only: it holds 1000 that no call has taken."
            engine.logger.messages.count { (_, message) -> message.endsWith(storeOnly) } shouldBe 1
        }

    /**
     * Past 1,000 kept, a transfer rebuilt from the store that finishes with no handle waits in the store alone, as
     * Swift's keepUndelivered leaves a result no handle got: it never had an operation, so no result() call can take
     * it, and a later process lists it.
     *
     * - Given: a store holding as many completed uploads no handle got as the limit, and an upload saved in progress,
     *   the newest, and a client registered for its bucket
     * - When:
     *    - the bucket warms up, so the upload is rebuilt and completes with no listing, and the transfers are listed
     * - Then:
     *    - neither its result nor its entry is kept, and a debug note names it; the list has the 1,000 saved ones; its
     *      record is left in the store, completed and undelivered
     */
    @Test
    fun `past 1,000 kept, a rebuilt transfer that finishes with no handle waits in the store alone`() =
        engineTest(timeout = 60.seconds) { engine ->
            // Given
            val local = source()
            val limit = TransferCoordinator.UNDELIVERED_LIMIT
            val stored = (0 until limit).map { index ->
                savedUpload(local, id = "done-%04d".format(index), created = index.toLong())
                    .copy(status = TransferStatus.COMPLETED, resultETag = "\"etag\"")
            }
            engine.store.seed(*stored.toTypedArray(), savedUpload(source(), created = limit.toLong()))
            engine.register(engine.context)
            engine.transport.script(PUT, putSucceeds("\"etag-2\""))

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val finished = engine.snapshot()
            val listed = engine.list().ids()
            advanceUntilIdle()

            // Then
            engine.transport.puts() shouldHaveSize 1
            finished.keptResults.shouldBeEmpty()
            finished.transfers.shouldBeEmpty()
            finished.undelivered shouldHaveSize limit
            listed shouldBe stored.map { it.id.value }
            engine.store.stored.single().record.run {
                id shouldBe TransferId("upload-1")
                status shouldBe TransferStatus.COMPLETED
                delivered.shouldBeFalse()
            }
            val storeOnly = "keeps transfer upload-1's result in its store only: it holds 1000 that no call has taken."
            engine.logger.messages.count { (_, message) -> message.endsWith(storeOnly) } shouldBe 1
            engine.logger.messages.none { (_, message) -> message.endsWith("upload-1's result for a list.") }
                .shouldBeTrue()
        }

    /**
     * A load counts this process's untaken results toward the 1,000 too, and so does its failure of a record it can't
     * rebuild: after a read that failed, an upload of this process finished untaken, so the next read keeps one fewer
     * of the finished records it finds, and saves the one it can't rebuild failed without keeping it (§5.17 step 3).
     *
     * - Given: a store that can't be opened yet, holding as many completed uploads no handle got as the limit and then
     *   one saved in a state this version doesn't know, all created after a new upload, which completes with no
     *   result() call, its submit's read having failed
     * - When:
     *    - the store can then be opened, the bucket warms up, and the transfers are listed
     * - Then:
     *    - the read kept the oldest 999 saved ones; the list has the new upload and those 999, 1,000 in all; the newest
     *      completed one is left in the store unwritten, and the unknown one saved failed, both undelivered
     */
    @Test
    fun `a load counts this process's untaken results toward the 1,000, as does a record it can't rebuild`() =
        engineTest(store = RecordingTransferStore(failing = { it == "open" }), timeout = 60.seconds) { engine ->
            // Given
            val local = source()
            val limit = TransferCoordinator.UNDELIVERED_LIMIT
            val stored = (1..limit).map { index ->
                savedUpload(local, id = "done-%04d".format(index), created = index.toLong())
                    .copy(status = TransferStatus.COMPLETED, resultETag = "\"etag\"")
            }
            val unknown = savedUpload(local, id = "unknown", created = limit + 1L).copy(status = StoredStatus.of("x"))
            engine.store.seed(*stored.toTypedArray(), unknown)
            engine.transport.script(PUT, putSucceeds("\"etag-new\""))
            val upload = engine.submitUpload(local)
            advanceUntilIdle()
            val afterTheFailedRead = engine.snapshot()

            // When
            engine.store.failing = { false }
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val kept = engine.snapshot().undelivered
            val listed = engine.list().ids()
            advanceUntilIdle()

            // Then
            afterTheFailedRead.reattach.shouldBeInstanceOf<Reattach.OutOfReach>()
            afterTheFailedRead.untakenResults shouldBe listOf(upload.id)
            kept.map { it.id.value } shouldBe stored.take(limit - 1).map { it.id.value }
            listed shouldBe listOf(upload.id.value) + stored.take(limit - 1).map { it.id.value }
            engine.store.stored.map { it.record.id.value to it.record.status } shouldBe
                listOf("done-1000" to TransferStatus.COMPLETED, "unknown" to TransferStatus.FAILED)
            engine.store.stored.none { it.record.delivered }.shouldBeTrue()
            engine.store.writes.none { it == "delete done-1000" || it == "delete unknown" }.shouldBeTrue()
        }

    /**
     * Past 1,000 kept in all, a result of this process the app still holds stays, as its own result() may still come,
     * until the app lets go of its operation: it then waits in the store alone, the results a load kept counting at
     * that release as at a delivery.
     *
     * - Given: a store holding as many completed uploads no handle got as the limit, and an upload of this process,
     *   whose submit loads them, which completes while the app holds its operation
     * - When:
     *    - the app lets go of the operation, and the transfers are listed
     * - Then:
     *    - the upload was kept past the 1,000 while held; once let go, it isn't, and a debug note names it; the list
     *      has the 1,000 saved ones alone, and the upload's completed record is left in the store, undelivered
     */
    @Test
    fun `past 1,000 kept, a result the app lets go of waits in the store alone, the load's results counted`() =
        engineTest(timeout = 60.seconds) { engine ->
            // Given
            val local = source()
            val limit = TransferCoordinator.UNDELIVERED_LIMIT
            val stored = (1..limit).map { index ->
                savedUpload(local, id = "done-%04d".format(index), created = index.toLong())
                    .copy(status = TransferStatus.COMPLETED, resultETag = "\"etag\"")
            }
            engine.store.seed(*stored.toTypedArray())
            engine.transport.script(PUT, putSucceeds("\"etag-new\""))
            val upload = engine.submitUpload(local)
            advanceUntilIdle()
            val whileHeld = engine.snapshot()

            // When
            engine.release(upload.id)
            // An input, so the pump polls the release.
            engine.coordinator.quiesce()
            advanceUntilIdle()
            val afterTheRelease = engine.snapshot()
            val listed = engine.list().ids()
            advanceUntilIdle()

            // Then
            whileHeld.undelivered shouldHaveSize limit
            whileHeld.untakenResults shouldBe listOf(upload.id)
            afterTheRelease.untakenResults.shouldBeEmpty()
            afterTheRelease.transfers.shouldBeEmpty()
            listed shouldBe stored.map { it.id.value }
            engine.store.stored.single().record.run {
                id shouldBe upload.id
                status shouldBe TransferStatus.COMPLETED
                delivered.shouldBeFalse()
            }
            val storeOnly =
                "keeps transfer ${upload.id.value}'s result in its store only: it holds 1000 that no call has taken."
            engine.logger.messages.count { (_, message) -> message.endsWith(storeOnly) } shouldBe 1
        }

    private companion object {
        const val KEY = SAVED_UPLOAD_KEY
        const val VIDEO_KEY = SAVED_DOWNLOAD_KEY
        val BYTES = SAVED_OBJECT
        const val STORE_LATER =
            "Call listTransfers again later, such as once the device is unlocked or after half a minute."
    }
}
