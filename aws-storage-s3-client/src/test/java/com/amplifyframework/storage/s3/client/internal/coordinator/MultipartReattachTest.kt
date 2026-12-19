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
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3NotFoundException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.machines.PartPlan
import com.amplifyframework.storage.s3.client.internal.machines.TransferOutcome
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.store.StoredSse
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.CompletedPart
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListPartsRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.PartsPage
import com.amplifyframework.storage.s3.client.internal.transport.stagedFileName
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.CREATE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.HEAD
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.LIST_PARTS
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.MultipartFixture.hexETag
import com.amplifyframework.storage.s3.client.support.MultipartFixture.multipartETag
import com.amplifyframework.storage.s3.client.support.SAVED_UPLOAD_KEY
import com.amplifyframework.storage.s3.client.support.abort
import com.amplifyframework.storage.s3.client.support.aborted
import com.amplifyframework.storage.s3.client.support.abortedUploads
import com.amplifyframework.storage.s3.client.support.abortsSent
import com.amplifyframework.storage.s3.client.support.callsOf
import com.amplifyframework.storage.s3.client.support.complete
import com.amplifyframework.storage.s3.client.support.completed
import com.amplifyframework.storage.s3.client.support.create
import com.amplifyframework.storage.s3.client.support.created
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.head
import com.amplifyframework.storage.s3.client.support.part
import com.amplifyframework.storage.s3.client.support.partUploaded
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.region
import com.amplifyframework.storage.s3.client.support.register
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.savedMultipartUpload
import com.amplifyframework.storage.s3.client.support.savedPart
import com.amplifyframework.storage.s3.client.support.savedUploadData
import com.amplifyframework.storage.s3.client.support.sparseFile
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * A multipart upload an earlier process saved, reattached on a coordinator with a fake transport, virtual time and the
 * JVM's file inspector (§5.17 step 4): ListParts checks its parts once a client's context binds it, a ListParts that
 * may pass is sent again until S3 answers, and HeadObject tells whether an upload S3 no longer has completed. Swift's
 * MultipartReattachTests ported by name where they port, without a link to an earlier launch's tasks, which Android
 * never has (D50): a result is one the coordinator keeps for listTransfers, or, where a test lists as Swift's does, its
 * listed operation's, and a rebuilt upload that ends with no handle is handed out once while its abort runs. Each
 * upload is of a sparse file of three parts, 5 MiB, 5 MiB and 100 bytes, as upload `mpu-1`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MultipartReattachTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val id = TransferId("upload-1")
    private val target = ObjectTarget(photos, SAVED_UPLOAD_KEY, accelerate = false)

    // The multipart ETag of the three parts stored with hexETag, quoted.
    private val partsETag = "\"${multipartETag((1..3).map(::hexETag))}\""

    // A sparse file of three parts, as an app saved one to upload.
    private fun video(name: String = "video.mov"): File = sparseFile(folder.root, name, FILE_SIZE)

    // The three parts of [upload] stored with S3's hex ETags.
    private fun hexParts(upload: String = "upload-1", count: Int = 3) =
        (1..count).map { savedPart(it, hexETag(it), size = sizeOf(it), id = upload) }.toTypedArray()

    private fun sizeOf(part: Int) = if (part == 3) 100L else PART

    // ListParts' one page: the parts given, each of its size in the plan.
    private fun page(vararg parts: Pair<Int, String>, next: Int? = null): Answer =
        returning(PartsPage(parts.map { (number, eTag) -> ListedPart(number, sizeOf(number), eTag) }, next))

    private fun everyPart() = page(1 to "\"etag-1\"", 2 to "\"etag-2\"", 3 to "\"etag-3\"")

    // The object an upload of the hex-ETag parts makes, of the file's size, made 10 s after the record's creation.
    private fun ownObject(versionId: String? = "version-9") =
        returning(HeadOutcome(FILE_SIZE, partsETag, EPOCH_MS + 10_000, versionId))

    private suspend fun EngineHarness.kept(transfer: TransferId = id): TransferOutcome? =
        coordinator.snapshot().keptResults[transfer]

    private fun TransferOutcome?.item(): S3Item = ((this as Result.Success).data as TransferValue.Upload).result.item

    private fun TransferOutcome?.error(): AmplifyS3Exception = (this as Result.Failure).error

    private fun FakeTransport.operations() = calls.map { it.operation }

    private suspend fun EngineHarness.list(context: ServiceContext = this.context) = coordinator.listTransfers(context)

    private fun S3Transfer.upload(): S3Operation<S3UploadResult> =
        kind.shouldBeInstanceOf<S3Transfer.Kind.Upload>().operation

    // MARK: ListParts

    /**
     * The parts are checked with ListParts only once a client's context binds the upload, and S3's answer decides:
     * an ETag the store lacks is S3's, and a stored part S3 lacks is sent again, its file checked first; then the
     * upload completes with them all (Swift's testListPartsChecksThePartsOnlyOnceAClientBinds).
     *
     * - Given: an upload saved in progress with parts 1 and 3 stored, its record then at revision 5, on a coordinator
     *   no client is bound to, whose S3 lists parts 1 and 2
     * - When:
     *    - the bucket warms up, then a client registers, and part 3's new attempt is taken with `etag-3b`
     * - Then:
     *    - before the bind S3 got no call; after it, one ListParts of `mpu-1`, then part 3 alone is sent, its 100 bytes
     *      from 10 MiB; its restart, S3's ETag of part 2 and part 3's new one are saved in turn, then its end; the
     *      Complete names parts 1 and 2 by S3's ETags and part 3 by its new one, and the result is kept
     */
    @Test
    fun `ListParts checks the parts only once a client binds`() = engineTest { engine ->
        // Given
        val local = video()
        engine.store.seed(savedMultipartUpload(local))
        engine.store.seedParts(savedPart(1, "\"etag-1\""), savedPart(3, "\"etag-3\"", size = 100))
        engine.transport.script(LIST_PARTS, page(1 to "\"etag-1\"", 2 to "\"etag-2\""))
        engine.transport.script(UPLOAD_PART, returning("\"etag-3b\""))
        engine.transport.script(COMPLETE, completed())

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()
        val beforeTheBind = engine.transport.calls
        engine.register(engine.context)
        advanceUntilIdle()

        // Then
        beforeTheBind.shouldBeEmpty()
        engine.transport.callsOf(LIST_PARTS).map { it.request } shouldBe listOf(ListPartsRequest(target, "mpu-1"))
        val sent = engine.transport.callsOf(UPLOAD_PART).single()
        sent.part shouldBe PartRequest(target, "mpu-1", 3, 100)
        sent.region.run { Triple(file, start, endInclusive) } shouldBe Triple(local, 2 * PART, 2 * PART + 99)
        engine.transport.callsOf(COMPLETE).single().complete.parts shouldBe listOf(
            CompletedPart(1, "\"etag-1\""),
            CompletedPart(2, "\"etag-2\""),
            CompletedPart(3, "\"etag-3b\"")
        )
        engine.store.writes shouldBe listOf(
            "upsert upload-1 6 waiting",
            "part upload-1 2 7",
            "part upload-1 3 8",
            "upsert upload-1 9 completed"
        )
        engine.kept().item().eTag shouldBe "\"etag-mpu\""
    }

    /**
     * A ListParts that S3 refuses is a check skipped: the stored parts stand, and the upload goes on from them (Swift's
     * testAFailedListPartsLeavesTheStoredParts, whose 403 is the one failure that skips it).
     *
     * - Given: an upload saved in progress with all three parts stored, whose ListParts S3 refuses with a 403
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - the Complete names the three stored ETags, no part is sent, and the upload completes
     */
    @Test
    fun `a ListParts S3 refuses leaves the stored parts`() = engineTest { engine ->
        // Given
        engine.store.seed(savedMultipartUpload(video()))
        engine.store.seedParts(*(1..3).map { savedPart(it, "\"etag-$it\"", size = sizeOf(it)) }.toTypedArray())
        engine.transport.script(LIST_PARTS, throwing(s3Failure(403, "AccessDenied")))
        engine.transport.script(COMPLETE, completed())
        engine.register(engine.context)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.transport.callsOf(COMPLETE).single().complete.parts.map { it.eTag } shouldBe
            listOf("\"etag-1\"", "\"etag-2\"", "\"etag-3\"")
        engine.transport.callsOf(UPLOAD_PART).shouldBeEmpty()
        engine.kept().item().eTag shouldBe "\"etag-mpu\""
    }

    /**
     * ListParts follows every page, each next one after the marker S3 gave, and the parts of every page are checked
     * together (Swift's testListPartsFollowsEveryPage).
     *
     * - Given: an upload saved in progress with no part stored, whose ListParts answers parts 1 and 2 on a page with
     *   the marker 2, then part 3 on the last page
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - two ListParts were sent, the second after 2; S3's three ETags are saved, no part is sent, and the Complete
     *      names them
     */
    @Test
    fun `ListParts follows every page`() = engineTest { engine ->
        // Given
        engine.store.seed(savedMultipartUpload(video()))
        engine.transport.script(
            LIST_PARTS,
            page(1 to "\"etag-1\"", 2 to "\"etag-2\"", next = 2),
            page(3 to "\"etag-3\"")
        )
        engine.transport.script(COMPLETE, completed())
        engine.register(engine.context)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.transport.callsOf(LIST_PARTS).map { it.marker } shouldBe listOf(null, 2)
        engine.transport.callsOf(UPLOAD_PART).shouldBeEmpty()
        engine.store.writes.filter { it.startsWith("part") } shouldBe
            listOf("part upload-1 1 5", "part upload-1 2 6", "part upload-1 3 7")
        engine.transport.callsOf(COMPLETE).single().complete.parts.map { it.eTag } shouldBe
            listOf("\"etag-1\"", "\"etag-2\"", "\"etag-3\"")
    }

    /**
     * A page that repeats the marker it was asked after ends the listing, so a reply that never ends can't keep the
     * upload checking; what was read is S3's answer, as in Swift, so a stored part it lacks is sent again (Swift's
     * testListPartsStopsAtAPageThatRepeatsItsMarker: the pager's `complete` flag isn't the reconcile's).
     *
     * - Given: an upload saved in progress with parts 1 and 2 stored, whose ListParts answers part 1 on a page with the
     *   marker 1, then the same page again
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - two ListParts were sent, the second after 1; part 2, which they lack, and part 3 are sent, and the upload
     *      completes
     */
    @Test
    fun `ListParts stops at a page that repeats its marker`() = engineTest { engine ->
        // Given
        engine.store.seed(savedMultipartUpload(video()))
        engine.store.seedParts(savedPart(1, "\"etag-1\""), savedPart(2, "\"etag-2\""))
        engine.transport.script(LIST_PARTS, page(1 to "\"etag-1\"", next = 1), page(1 to "\"etag-1\"", next = 1))
        engine.transport.script(UPLOAD_PART, partUploaded, partUploaded)
        engine.transport.script(COMPLETE, completed())
        engine.register(engine.context)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.transport.callsOf(LIST_PARTS).map { it.marker } shouldBe listOf(null, 1)
        engine.transport.callsOf(UPLOAD_PART).map { it.part.partNumber }.sorted() shouldBe listOf(2, 3)
        engine.kept().item().eTag shouldBe "\"etag-mpu\""
    }

    /**
     * A paused multipart upload is checked, stays paused, and resumes with the part S3 lacks: a list shows it as an
     * upload, paused, with its key and file, and its listed operation resumes it (Swift's
     * testAPausedMultipartUploadStaysPausedAndResumes).
     *
     * - Given: an upload saved paused with parts 1 and 2 stored, whose S3 lists both
     * - When:
     *    - a client lists the transfers, then the upload is resumed with the listed operation
     * - Then:
     *    - it was listed alone, an upload of its key and file, paused; after one ListParts it wrote and sent nothing
     *      more and wasn't runnable; the resume saved it, sent part 3 alone, and its result has the file's size
     */
    @Test
    fun `a paused multipart upload is checked, stays paused, and resumes with the part S3 lacks`() =
        engineTest { engine ->
            // Given
            val local = video()
            engine.store.seed(savedMultipartUpload(local, status = TransferStatus.PAUSED))
            engine.store.seedParts(savedPart(1, "\"etag-1\""), savedPart(2, "\"etag-2\""))
            engine.transport.script(LIST_PARTS, page(1 to "\"etag-1\"", 2 to "\"etag-2\""))
            engine.transport.script(UPLOAD_PART, partUploaded)
            engine.transport.script(COMPLETE, completed())

            // When
            val listed = engine.list().shouldBeSuccess().data
            advanceUntilIdle()
            val operation = listed.single().upload()
            val stateWhilePaused = operation.state
            val whilePaused = engine.transport.operations()
            val writesWhilePaused = engine.store.writes
            val runnable = engine.coordinator.snapshot().holdRunnable
            operation.resume()
            val result = operation.result()

            // Then
            listed.single().run {
                transferId shouldBe id.value
                path shouldBe SAVED_UPLOAD_KEY
                localFile shouldBe local
            }
            stateWhilePaused shouldBe S3TransferState.PAUSED
            whilePaused shouldBe listOf(LIST_PARTS)
            writesWhilePaused.shouldBeEmpty()
            runnable shouldBe 0
            engine.store.writes.first() shouldBe "upsert upload-1 6 waiting"
            engine.transport.callsOf(UPLOAD_PART).map { it.part.partNumber } shouldBe listOf(3)
            result.shouldBeSuccess().data.item.size shouldBe FILE_SIZE
        }

    /**
     * A paused multipart upload whose parts S3 all has completes as it is checked, with no resume: listed paused, its
     * listed operation gets the result (Swift's testAPausedMultipartUploadWhosePartsS3AllHasCompletes).
     *
     * - Given: an upload saved paused with its three parts stored, whose S3 lists all three
     * - When:
     *    - a client lists the transfers
     * - Then:
     *    - ListParts, then the Complete, naming the three, and the listed operation's result is the upload's object; no
     *      part is sent
     */
    @Test
    fun `a paused multipart upload whose parts S3 all has completes`() = engineTest { engine ->
        // Given
        engine.store.seed(savedMultipartUpload(video(), status = TransferStatus.PAUSED))
        engine.store.seedParts(*(1..3).map { savedPart(it, "\"etag-$it\"", size = sizeOf(it)) }.toTypedArray())
        engine.transport.script(LIST_PARTS, everyPart())
        engine.transport.script(COMPLETE, completed())

        // When
        val listed = engine.list().shouldBeSuccess().data

        // Then
        listed.single().upload().result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-mpu\""
        engine.transport.operations() shouldBe listOf(LIST_PARTS, COMPLETE)
    }

    /**
     * A listed paused multipart upload whose parts S3 all has completes though its file is gone, as listTransfers'
     * KDoc says: the Complete needs no file, and Swift's reads none then.
     *
     * - Given: an upload saved paused with its three parts stored, whose file is gone and whose S3 lists all three
     * - When:
     *    - a client lists the transfers
     * - Then:
     *    - ListParts, then the Complete, and nothing else is sent; the listed operation's result is the Complete's
     *      object
     */
    @Test
    fun `a listed paused multipart upload whose parts S3 all has completes though its file is gone`() =
        engineTest { engine ->
            // Given
            val local = video()
            engine.store.seed(savedMultipartUpload(local, status = TransferStatus.PAUSED))
            engine.store.seedParts(*(1..3).map { savedPart(it, "\"etag-$it\"", size = sizeOf(it)) }.toTypedArray())
            engine.transport.script(LIST_PARTS, everyPart())
            engine.transport.script(COMPLETE, completed())
            check(local.delete())

            // When
            val listed = engine.list().shouldBeSuccess().data
            advanceUntilIdle()

            // Then
            engine.transport.operations() shouldBe listOf(LIST_PARTS, COMPLETE)
            listed.single().upload().result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-mpu\""
        }

    // MARK: An upload S3 no longer has

    /**
     * When S3 has no such upload, an object the upload made is taken as its result: its ETag is the one its stored
     * parts make, it has the file's size, and S3 made it after the upload started; nothing is aborted (Swift's
     * testAnUploadS3NoLongerHasCompletesIfItsObjectIsTheUploads).
     *
     * - Given: an upload saved in progress with its three parts' hex ETags, whose ListParts gets S3's 404
     *   NoSuchUpload, and whose object has their multipart ETag, the file's size and a date 10 s after its creation
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - after ListParts, one HeadObject of the key; the upload completes with the object's ETag and version ID and
     *      the record's size, content type and metadata; no abort was sent, and its restart and its end were saved
     */
    @Test
    fun `an upload S3 no longer has completes if its object is the upload's`() = engineTest { engine ->
        // Given
        engine.store.seed(savedMultipartUpload(video()))
        engine.store.seedParts(*hexParts())
        engine.transport.script(LIST_PARTS, throwing(s3Failure(404, "NoSuchUpload")))
        engine.transport.script(HEAD, ownObject())
        engine.register(engine.context)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.kept().item() shouldBe S3Item(
            path = SAVED_UPLOAD_KEY,
            size = FILE_SIZE,
            eTag = partsETag,
            contentType = "image/jpeg",
            metadata = mapOf("camera" to "X100"),
            versionId = "version-9"
        )
        engine.transport.operations() shouldBe listOf(LIST_PARTS, HEAD)
        engine.transport.callsOf(HEAD).single().head shouldBe HeadRequest(target)
        engine.store.writes shouldBe listOf("upsert upload-1 7 waiting", "upsert upload-1 8 completed")
    }

    /**
     * A ListParts that times out is sent again after its backoff; when S3 then has no such upload, HeadObject finds
     * the object of the Complete whose answer was lost, and the upload completes with it: no Complete and no abort
     * are sent (Swift's testAListPartsTimeoutIsSentAgainAndFindsALostComplete).
     *
     * - Given: an upload saved in progress with its three parts' hex ETags, whose first ListParts times out and whose
     *   next gets S3's NoSuchUpload, and whose object has the parts' multipart ETag; retries drawn at one half
     * - When:
     *    - a client registers, the bucket warms up, and the clock passes ListParts' backoff
     * - Then:
     *    - the wake sleeps until 0.25 s with one ListParts sent; then a second ListParts goes, and a HeadObject; the
     *      upload completes with the object's ETag
     */
    @Test
    fun `a ListParts timeout is sent again and finds a lost Complete`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given
            engine.store.seed(savedMultipartUpload(video()))
            engine.store.seedParts(*hexParts())
            engine.transport.script(
                LIST_PARTS,
                throwing(IOException("timeout")),
                throwing(s3Failure(404, "NoSuchUpload"))
            )
            engine.transport.script(HEAD, ownObject())
            engine.register(engine.context)

            // When
            engine.coordinator.warmStart()
            runCurrent()
            val wake = engine.coordinator.snapshot().wakeDeadline
            val first = engine.transport.operations()
            advanceTimeBy(250)
            runCurrent()

            // Then
            wake shouldBe 250_000_000L
            first shouldBe listOf(LIST_PARTS)
            engine.transport.operations() shouldBe listOf(LIST_PARTS, LIST_PARTS, HEAD)
            engine.kept().item().eTag shouldBe partsETag
        }

    /**
     * After a ListParts S3 refused, as without `s3:ListMultipartUploadParts`, a Complete that S3 answers with
     * NoSuchUpload goes to HeadObject: the upload completes if the object is its own, and fails with not found
     * otherwise; neither sends an abort (Swift's testACompletesNoSuchUploadAfterARefusedListPartsIsConfirmed).
     *
     * - Given: two uploads saved in progress with their three parts' hex ETags, whose ListParts S3 refuses and whose
     *   Complete gets NoSuchUpload; the first's object has the parts' multipart ETag, the second's another of 3 parts
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - each sends ListParts, the Complete and HeadObject; the first completes with its object's ETag, the second
     *      fails with not found, S3's NoSuchUpload; S3 got no abort
     */
    @Test
    fun `a Complete's NoSuchUpload after a refused ListParts is confirmed`() = engineTest { engine ->
        // Given
        val local = video()
        engine.store.seed(
            savedMultipartUpload(local, key = "public/upload-1.mov", created = 1),
            savedMultipartUpload(local, id = "upload-2", uploadId = "mpu-2", key = "public/upload-2.mov", created = 2)
        )
        engine.store.seedParts(*hexParts(), *hexParts("upload-2"))
        engine.transport.script(LIST_PARTS, *Array(2) { throwing(s3Failure(403, "AccessDenied")) })
        engine.transport.script(COMPLETE, *Array(2) { throwing(s3Failure(404, "NoSuchUpload")) })
        val byKey: Answer = {
            val own = (request as HeadRequest).target.key == "public/upload-1.mov"
            val eTag = if (own) partsETag else "\"0123456789abcdef0123456789abcdef-3\""
            HeadOutcome(FILE_SIZE, eTag, EPOCH_MS + 10_000, null)
        }
        engine.transport.script(HEAD, byKey, byKey)
        engine.register(engine.context)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.kept().item().eTag shouldBe partsETag
        engine.kept(TransferId("upload-2")).error().shouldBeInstanceOf<AmplifyS3NotFoundException>()
            .s3ErrorCode shouldBe "NoSuchUpload"
        engine.transport.callsOf(COMPLETE).size shouldBe 2
        engine.transport.callsOf(HEAD).size shouldBe 2
        engine.transport.abortedUploads.shouldBeEmpty()
    }

    /**
     * A relaunch without the network sends no Complete until ListParts gets through: past its budget, a ListParts that
     * gets no response is sent again every 10 to 20 s, the upload waiting meanwhile, with nothing aborted (Swift's
     * testAnOfflineRelaunchSendsNoCompleteUntilListPartsGetsThrough, here on the transient tier, as Android has no
     * connectivity one).
     *
     * - Given: an upload saved in progress with its three parts' ETags, whose ListParts gets no response 12 times and
     *   then lists every part; retries drawn at one half
     * - When:
     *    - a client registers, the bucket warms up, and the clock passes each of ListParts' backoffs
     * - Then:
     *    - the upload waits through 13 ListParts, after 0.25, 0.5 and 1 s, then 15 s each; then one Complete goes, and
     *      the upload completes; S3 got no abort
     */
    @Test
    fun `an offline relaunch sends no Complete until ListParts gets through`() =
        engineTest(random = fixedRandom(0.5), timeout = 30.seconds) { engine ->
            // Given
            engine.store.seed(savedMultipartUpload(video()))
            engine.store.seedParts(*(1..3).map { savedPart(it, "\"etag-$it\"", size = sizeOf(it)) }.toTypedArray())
            engine.transport.script(LIST_PARTS, *Array(12) { throwing(IOException("offline")) }, everyPart())
            engine.transport.script(COMPLETE, completed())
            engine.register(engine.context)

            // When
            engine.coordinator.warmStart()
            runCurrent()
            val waits = (1..12).map { sent ->
                val deadline = checkNotNull(engine.coordinator.snapshot().wakeDeadline)
                val wait = deadline - engine.clock.now()
                withClue("ListParts $sent") { engine.transport.callsOf(LIST_PARTS).size shouldBe sent }
                advanceTimeBy(wait / 1_000_000)
                runCurrent()
                wait
            }
            advanceUntilIdle()

            // Then
            waits.take(3) shouldBe listOf(250_000_000L, 500_000_000L, 1_000_000_000L)
            waits.drop(3) shouldBe List(9) { 15_000_000_000L }
            engine.transport.operations() shouldBe List(13) { LIST_PARTS } + COMPLETE
            engine.kept().item().eTag shouldBe "\"etag-mpu\""
        }

    /**
     * When S3 has no such upload and no object the upload made, the upload fails with S3's NoSuchUpload, and nothing
     * is aborted: an object of another number of parts, one of the parts' ETag dated an hour before the upload
     * started, none, a later one of the file's size with another ETag of 3 parts, as another device's, or any while a
     * part's ETag isn't stored (Swift's testAnUploadS3NoLongerHasFailsIfNoObjectIsTheUploads, 33db869e4).
     *
     * - Given: five uploads saved in progress, each whose ListParts gets NoSuchUpload, the first four with their three
     *   parts' hex ETags and the last with parts 1 and 2's; HeadObject answers each as above, the last with the
     *   ETag three parts would make
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - each fails with not found, S3's 404 NoSuchUpload, in the mapper's texts; S3 got no abort, and no record
     *      kept the upload ID at its end
     */
    @Test
    fun `an upload S3 no longer has fails if no object is the upload's`() = engineTest { engine ->
        // Given
        val local = video()
        val keys = listOf("a", "b", "c", "d", "e")
        val ids = keys.indices.map { "upload-${it + 1}" }
        engine.store.seed(
            *keys.mapIndexed { index, key ->
                savedMultipartUpload(
                    local,
                    id = ids[index],
                    uploadId = "mpu-${index + 1}",
                    key = "public/$key.mov",
                    created = index + 1L
                )
            }.toTypedArray()
        )
        engine.store.seedParts(
            *ids.flatMap {
                hexParts(
                    it,
                    count = if (it ==
                        "upload-5"
                    ) {
                        2
                    } else {
                        3
                    }
                ).toList()
            }.toTypedArray()
        )
        engine.transport.script(LIST_PARTS, *Array(5) { throwing(s3Failure(404, "NoSuchUpload")) })
        val byKey: Answer = {
            when ((request as HeadRequest).target.key) {
                "public/a.mov" -> HeadOutcome(FILE_SIZE, "\"abc-13\"", EPOCH_MS + 10_000, null)
                "public/b.mov" -> HeadOutcome(FILE_SIZE, partsETag, EPOCH_MS - 3_600_000, null)
                "public/d.mov" ->
                    HeadOutcome(FILE_SIZE, "\"0123456789abcdef0123456789abcdef-3\"", EPOCH_MS + 14_000, null)
                "public/e.mov" -> HeadOutcome(FILE_SIZE, partsETag, EPOCH_MS + 15_000, null)
                else -> throw s3Failure(404)
            }
        }
        engine.transport.script(HEAD, *Array(5) { byKey })
        engine.register(engine.context)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        ids.forEach { upload ->
            withClue(upload) {
                val error = engine.kept(TransferId(upload)).error().shouldBeInstanceOf<AmplifyS3NotFoundException>()
                error.message shouldStartWith "The multipart upload no longer exists."
                error.recoverySuggestion shouldBe "Start the upload again."
                error.statusCode shouldBe 404
                error.s3ErrorCode shouldBe "NoSuchUpload"
            }
        }
        engine.transport.abortedUploads.shouldBeEmpty()
        engine.store.upserted.filter { it.isTerminal }.map { it.uploadId } shouldBe List(5) { null }
    }

    /**
     * A paused multipart upload S3 no longer has fails as it is checked, with no resume, when S3 has no object of it
     * (Swift's testAPausedMultipartUploadS3NoLongerHasFails).
     *
     * - Given: an upload saved paused, whose ListParts gets NoSuchUpload, and whose HeadObject gets a 404
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - it fails with not found, S3's NoSuchUpload, after ListParts and HeadObject alone
     */
    @Test
    fun `a paused multipart upload S3 no longer has fails`() = engineTest { engine ->
        // Given
        engine.store.seed(savedMultipartUpload(video(), status = TransferStatus.PAUSED))
        engine.transport.script(LIST_PARTS, throwing(s3Failure(404, "NoSuchUpload")))
        engine.transport.script(HEAD, throwing(s3Failure(404)))
        engine.register(engine.context)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.kept().error().shouldBeInstanceOf<AmplifyS3NotFoundException>().s3ErrorCode shouldBe "NoSuchUpload"
        engine.transport.operations() shouldBe listOf(LIST_PARTS, HEAD)
    }

    // MARK: With no upload ID

    /**
     * A rebuilt upload with no upload ID sends CreateMultipartUpload again with its record's request: its content
     * type, metadata and server-side encryption, and its acceleration, which the transport applies to the parts alone
     * (D33), as it asked (Swift's testAnUploadWithNoUploadIDCreatesItAgainWithItsRecordsRequest).
     *
     * - Given: an SSE-KMS upload with the key `key-1`, accelerated, saved in progress with a part size and no upload ID
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - the Create asks for `key-1`, `image/jpeg` and the metadata; each of the three parts is sent to `mpu-2`, each
     *      request of the accelerated upload
     */
    @Test
    fun `an upload with no upload ID creates it again with its record's request`() = engineTest { engine ->
        // Given
        val record = savedMultipartUpload(video(), uploadId = null)
            .copy(sse = StoredSse.of(S3ServerSideEncryption.awsKms("key-1")), accelerate = true)
        engine.store.seed(record)
        engine.transport.script(CREATE, created("mpu-2"))
        engine.transport.script(UPLOAD_PART, partUploaded, partUploaded, partUploaded)
        engine.transport.script(COMPLETE, completed())
        engine.register(engine.context)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        val accelerated = ObjectTarget(photos, SAVED_UPLOAD_KEY, accelerate = true)
        engine.transport.callsOf(CREATE).single().create shouldBe CreateRequest(
            accelerated,
            "image/jpeg",
            mapOf("camera" to "X100"),
            S3ServerSideEncryption.awsKms("key-1")
        )
        val parts = engine.transport.callsOf(UPLOAD_PART).map { it.part }
        parts.map { it.partNumber }.sorted() shouldBe listOf(1, 2, 3)
        parts.forEach { it.target shouldBe accelerated }
        parts.forEach { it.uploadId shouldBe "mpu-2" }
        engine.kept().item().eTag shouldBe "\"etag-mpu\""
    }

    /**
     * A cancel of a rebuilt upload whose CreateMultipartUpload waits for a client's context ends it at once, cancelled:
     * the Create was never sent, so no upload is made or aborted (Swift's
     * testACancelWhileTheCreateWaitsForAContextEndsTheUpload). Saved paused before its Create, it took no context at
     * the list, as Swift's takes one only at its first request, so its resume waits for an open one.
     *
     * - Given: an upload saved paused with a part size and no upload ID, listed by a client that is then closed
     * - When:
     *    - it is resumed through the listed operation, which needs a context for the Create, and then cancelled
     * - Then:
     *    - after the resume it has no context and isn't runnable; after the cancel the operation's result is the
     *      cancel, its record is saved cancelled with no upload ID, no abort waits, the client lent it no user, and S3
     *      got no call
     */
    @Test
    fun `a cancel while the Create waits for a context ends the upload`() = engineTest { engine ->
        // Given
        engine.store.seed(savedMultipartUpload(video(), status = TransferStatus.PAUSED, uploadId = null))
        val client = testContext()
        val operation = engine.list(client).shouldBeSuccess().data.single().upload()
        client.close()

        // When
        operation.resume()
        advanceUntilIdle()
        val resumed = engine.coordinator.snapshot()
        operation.cancel()
        advanceUntilIdle()

        // Then
        resumed.transferContexts[id].shouldBeNull()
        resumed.holdRunnable shouldBe 0
        engine.store.writes shouldBe listOf("upsert upload-1 4 cancelled")
        engine.store.stored.single().record.uploadId.shouldBeNull()
        engine.coordinator.snapshot().abortsAwaitingContext.shouldBeEmpty()
        client.userCount shouldBe 0
        engine.transport.calls.shouldBeEmpty()
        operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
    }

    // MARK: With no client's context

    /**
     * A rebuilt upload that ends while no client's context is bound or registered keeps its abort, which waits for a
     * context once the upload has finished, and is sent once a client registers, on its own budget; its kept record
     * then loses its upload ID, undelivered, and the result is then listed once (Swift's
     * testAnAbortWaitsForAContextOnceTheUploadHasFinished, here ended by a cancel, as no task survives to fail it).
     *
     * - Given: an upload saved in progress as `mpu-1`, on a coordinator no client is bound to; S3 failing the first
     *   abort with a 500; retries drawn at one half
     * - When:
     *    - the bucket warms up, the upload is cancelled, a client registers, the clock passes the abort's backoff, and
     *      the transfers are listed twice
     * - Then:
     *    - before the client, its record is saved cancelled with the upload ID, the abort of `mpu-1` waits for a
     *      context, and S3 got no call; then the abort is sent with the client's context, again 0.25 s later, and
     *      clears; the record is rewritten without the upload ID, undelivered; the cancel is kept, and the client's
     *      users are all given back; only the first list has the upload, cancelled, and its record then goes
     */
    @Test
    fun `an abort waits for a context once the upload has finished`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given
            engine.store.seed(savedMultipartUpload(video()))
            engine.transport.script(ABORT, throwing(s3Failure(500, "InternalError")), aborted)
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val users = engine.context.userCount

            // When
            engine.coordinator.control.send(id, TransferCommand.CANCEL)
            advanceUntilIdle()
            val waiting = engine.coordinator.snapshot()
            val cancelled = engine.store.stored.single().record
            val beforeTheClient = engine.transport.calls
            engine.register(engine.context)
            runCurrent()
            val firstTry = engine.transport.abortedUploads
            advanceTimeBy(250)
            advanceUntilIdle()

            // Then
            waiting.abortsAwaitingContext shouldBe listOf("mpu-1")
            waiting.abortsInFlight.shouldBeEmpty()
            cancelled.status shouldBe TransferStatus.CANCELLED
            cancelled.uploadId shouldBe "mpu-1"
            beforeTheClient.shouldBeEmpty()
            firstTry shouldBe listOf("mpu-1")
            engine.transport.abortedUploads shouldBe listOf("mpu-1", "mpu-1")
            engine.transportContexts.toList() shouldBe listOf(engine.context)
            engine.store.upserted.last().run {
                status shouldBe TransferStatus.CANCELLED
                uploadId.shouldBeNull()
                delivered.shouldBeFalse()
            }
            val after = engine.coordinator.snapshot()
            after.abortsAwaitingContext.shouldBeEmpty()
            after.abortsInFlight.shouldBeEmpty()
            engine.kept().error().shouldBeInstanceOf<AmplifyS3CancelledException>()
            engine.context.userCount shouldBe users
            val listed = engine.list().shouldBeSuccess().data
            listed.map { it.transferId } shouldBe listOf(id.value)
            listed.single().upload().result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            engine.list().shouldBeSuccess().data.shouldBeEmpty()
            advanceUntilIdle()
            engine.store.writes.last() shouldBe "delete upload-1"
        }

    /**
     * An abort waiting for a context whose start then hits a defect gives back the user its bind took, and still
     * waits for the next bind: a bind's defect is only logged.
     *
     * - Given: an upload saved in progress as `mpu-1`, cancelled while no client's context is bound or registered, so
     *   its abort waits for one; a transport that can't be made, as an engine's bug would have it
     * - When:
     *    - a client registers, and the abort's start throws
     * - Then:
     *    - the client's users are all given back, and the abort of `mpu-1` still waits for a context, none in flight
     */
    @Test
    fun `an awaiting abort whose start hits a defect gives back its user`() = runTest(timeout = 10.seconds) {
        val broken = AtomicBoolean(false)
        val engine = EngineHarness(testScheduler, random = fixedRandom(0.5), transports = {
            check(!broken.get()) { "No transport." }
            transport
        })
        engine.running {
            // Given
            engine.store.seed(savedMultipartUpload(video()))
            engine.coordinator.warmStart()
            advanceUntilIdle()
            engine.coordinator.control.send(id, TransferCommand.CANCEL)
            advanceUntilIdle()
            val users = engine.context.userCount

            // When
            broken.set(true)
            engine.register(engine.context)
            runCurrent()
            val after = engine.coordinator.snapshot()
            broken.set(false)

            // Then
            engine.context.userCount shouldBe users
            after.abortsAwaitingContext shouldBe listOf("mpu-1")
            after.abortsInFlight.shouldBeEmpty()
        }
    }

    /**
     * An abort waiting for a context whose start hits a defect still waits, and the next abort waiting goes at that
     * bind: each abort's defect is only logged.
     *
     * - Given: two uploads saved in progress as `mpu-1` and `mpu-2`, both cancelled while no client's context is bound
     *   or registered, so both aborts wait; the next transport can't be made, as an engine's bug would have it
     * - When:
     *    - a client registers, and the first abort's start throws
     * - Then:
     *    - `mpu-1` still waits, unsent; `mpu-2` was sent with the client's context and cleared; one defect was logged,
     *      naming no transfer; the client's users all went back
     */
    @Test
    fun `an awaiting abort whose start hits a defect leaves the next one to go`() = runTest(timeout = 10.seconds) {
        val failNext = AtomicBoolean(false)
        val engine = EngineHarness(testScheduler, random = fixedRandom(0.5), transports = {
            check(!failNext.getAndSet(false)) { "No transport." }
            transport
        })
        engine.running {
            // Given
            val local = video()
            engine.store.seed(
                savedMultipartUpload(local, id = "upload-1", uploadId = "mpu-1", key = "public/a.mov", created = 1),
                savedMultipartUpload(local, id = "upload-2", uploadId = "mpu-2", key = "public/b.mov", created = 2)
            )
            engine.transport.script(ABORT, aborted)
            engine.coordinator.warmStart()
            advanceUntilIdle()
            engine.coordinator.control.send(TransferId("upload-1"), TransferCommand.CANCEL)
            engine.coordinator.control.send(TransferId("upload-2"), TransferCommand.CANCEL)
            advanceUntilIdle()
            val waiting = engine.coordinator.snapshot()
            val users = engine.context.userCount

            // When
            failNext.set(true)
            engine.register(engine.context)
            advanceUntilIdle()
            val after = engine.coordinator.snapshot()

            // Then
            waiting.abortsAwaitingContext shouldBe listOf("mpu-1", "mpu-2")
            after.abortsAwaitingContext shouldBe listOf("mpu-1")
            after.abortsInFlight.shouldBeEmpty()
            engine.transport.abortedUploads shouldBe listOf("mpu-2")
            // The first abort's transport, which threw, then the second's.
            engine.transportContexts.toList() shouldBe listOf(engine.context, engine.context)
            engine.logger.messages.count { (_, message) ->
                message.endsWith("hit an internal error: ${IllegalStateException::class.java.name}.")
            } shouldBe 1
            engine.context.userCount shouldBe users
        }
    }

    /**
     * A rebuilt upload whose own step hits a defect at its bind fails alone, and the bind goes on to the next one: the
     * pump logs the defect naming the transfer, saves its record failed, its upload ID kept for cleanup, and keeps its
     * result.
     *
     * - Given: two uploads saved in progress, `mpu-1` then `mpu-2`, each with its three parts stored, on a coordinator
     *   no client is bound to, whose next transport can't be made, as an engine's bug would have it
     * - When:
     *    - a client registers, and the first upload's ListParts throws as its bind sends it
     * - Then:
     *    - one defect was logged, naming `upload-1`, which failed with the internal error, its record saved failed
     *      with `mpu-1`, nothing of it sent or aborted; `upload-2` was checked and completed; the users all went back
     */
    @Test
    fun `a rebuilt upload whose own bind hits a defect fails alone, and the others still bind`() =
        runTest(timeout = 10.seconds) {
            val failNext = AtomicBoolean(false)
            val engine = EngineHarness(testScheduler, transports = {
                check(!failNext.getAndSet(false)) { "No transport." }
                transport
            })
            engine.running {
                // Given
                val local = video()
                val first = TransferId("upload-1")
                val second = TransferId("upload-2")
                engine.store.seed(
                    savedMultipartUpload(local, id = "upload-1", uploadId = "mpu-1", key = "public/a.mov", created = 1),
                    savedMultipartUpload(local, id = "upload-2", uploadId = "mpu-2", key = "public/b.mov", created = 2)
                )
                engine.store.seedParts(
                    *listOf("upload-1", "upload-2").flatMap { upload ->
                        (1..3).map { savedPart(it, "\"etag-$it\"", size = sizeOf(it), id = upload) }
                    }.toTypedArray()
                )
                engine.transport.script(LIST_PARTS, everyPart())
                engine.transport.script(COMPLETE, completed())
                engine.coordinator.warmStart()
                advanceUntilIdle()
                val users = engine.context.userCount

                // When
                failNext.set(true)
                engine.register(engine.context)
                advanceUntilIdle()

                // Then
                val defect = "hit an internal error in transfer upload-1: ${IllegalStateException::class.java.name}."
                engine.logger.messages.count { (_, message) -> message.endsWith(defect) } shouldBe 1
                engine.kept(first).error().message shouldBe "The transfer failed because of an internal error."
                engine.store.upserted.last { it.id == first }.run { status to uploadId } shouldBe
                    (TransferStatus.FAILED to "mpu-1")
                engine.transport.callsOf(LIST_PARTS).map { it.request } shouldBe
                    listOf(ListPartsRequest(ObjectTarget(photos, "public/b.mov", accelerate = false), "mpu-2"))
                engine.transport.abortedUploads.shouldBeEmpty()
                engine.kept(second).item().eTag shouldBe "\"etag-mpu\""
                engine.context.userCount shouldBe users
            }
        }

    // MARK: Listed while its abort runs

    /**
     * A rebuilt upload that fails with no handle, as no list had made it one, is listed once while its abort is in
     * flight: its first listing makes its handle, finished at once with the failure, and the hand-out marks its record
     * delivered with its upload ID; once the abort clears the record goes (Swift's handOutWhileAborting, and
     * ListTransfersTests' testAFailedUploadIsListedOnceWhileItsAbortIsInFlight for an upload an earlier process saved).
     *
     * - Given: an upload saved in progress as `mpu-1` with parts 1 and 2 stored, whose S3 lists both, refuses part 3
     *   with a 403 AccessDenied and holds the abort; a client registered
     * - When:
     *    - the bucket warms up, so the upload fails with no handle and sends its abort; the transfers are listed twice
     *      while S3 holds the abort, then the abort goes through, and they are listed again
     * - Then:
     *    - before the lists its failure was kept and `mpu-1`'s abort in flight; the first list has it alone, an upload of
     *      its file, failed with AccessDenied, and its record is then saved delivered with `mpu-1`; the second list is
     *      empty; once the abort clears the record is deleted, nothing is kept, and the last list is empty
     */
    @Test
    fun `a rebuilt upload that fails is listed once while its abort is in flight`() = engineTest { engine ->
        // Given
        val local = video()
        engine.store.seed(savedMultipartUpload(local))
        engine.store.seedParts(savedPart(1, "\"etag-1\""), savedPart(2, "\"etag-2\""))
        engine.transport.script(LIST_PARTS, page(1 to "\"etag-1\"", 2 to "\"etag-2\""))
        engine.transport.script(UPLOAD_PART, throwing(s3Failure(403, "AccessDenied")))
        val abort = CompletableDeferred<Unit>()
        engine.transport.script(ABORT, waitsFor(abort, aborted))
        engine.register(engine.context)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()
        val beforeTheLists = engine.coordinator.snapshot()
        val listed = engine.list().shouldBeSuccess().data
        val error = listed.single().upload().result().shouldBeFailure().error
        advanceUntilIdle()
        val marked = engine.store.stored.single().record
        val whileAborting = engine.list().shouldBeSuccess().data
        abort.complete(Unit)
        advanceUntilIdle()

        // Then
        beforeTheLists.keptResults[id].error().shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
        beforeTheLists.abortsInFlight shouldBe setOf("mpu-1")
        listed.single().run {
            transferId shouldBe id.value
            localFile shouldBe local
            upload().state shouldBe S3TransferState.FAILED
        }
        error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
        marked.run {
            status shouldBe TransferStatus.FAILED
            delivered.shouldBeTrue()
            uploadId shouldBe "mpu-1"
        }
        whileAborting.shouldBeEmpty()
        engine.store.writes.last() shouldBe "delete upload-1"
        engine.coordinator.snapshot().run {
            transfers.shouldBeEmpty()
            keptResults.shouldBeEmpty()
            untakenResults.shouldBeEmpty()
        }
        engine.list().shouldBeSuccess().data.shouldBeEmpty()
    }

    /**
     * A rebuilt upload cancelled before any client of its bucket, so that its abort waits for a context, is listed
     * once while that abort runs: the call's bind sends the abort with the call's context, and its list hands the
     * cancel out, marking the record delivered with its upload ID. Once the policy gives up on the abort, the record
     * stays so for startup cleanup's abort, and the coordinator lets the upload go, as Swift's closeRecord settles a
     * delivered one whose abort failed (Swift's handOutWhileAborting).
     *
     * - Given: an upload saved in progress as `mpu-1`, on a coordinator no client is bound to, cancelled, so its abort
     *   waits for a context; S3 holding the first abort, then failing each try with a 500; retries drawn at one half
     * - When:
     *    - a client lists the transfers, the held abort is let through, the clock passes every retry, and the client
     *      lists them again
     * - Then:
     *    - the list has the upload alone, cancelled, while the abort it sent with the client's context was in flight,
     *      and its record was saved delivered with `mpu-1`; four aborts were sent, after which the record is still
     *      cancelled and delivered with `mpu-1`; nothing is kept or aborting, the client's users all went back, and the
     *      second list is empty
     */
    @Test
    fun `a rebuilt upload whose abort its list's bind sends is listed once, then kept delivered as the abort fails`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given
            engine.store.seed(savedMultipartUpload(video()))
            val held = CompletableDeferred<Unit>()
            val failure = throwing(s3Failure(500, "InternalError"))
            engine.transport.script(ABORT, waitsFor(held, failure), failure, failure, failure)
            engine.coordinator.warmStart()
            advanceUntilIdle()
            engine.coordinator.control.send(id, TransferCommand.CANCEL)
            advanceUntilIdle()
            val waiting = engine.coordinator.snapshot().abortsAwaitingContext

            // When
            val client = testContext()
            val listed = engine.list(client).shouldBeSuccess().data
            val whileListed = engine.coordinator.snapshot()
            runCurrent()
            val marked = engine.store.stored.single().record
            held.complete(Unit)
            advanceUntilIdle()
            val again = engine.list(client).shouldBeSuccess().data

            // Then
            waiting shouldBe listOf("mpu-1")
            whileListed.abortsInFlight shouldBe setOf("mpu-1")
            whileListed.abortsAwaitingContext.shouldBeEmpty()
            listed.map { it.transferId } shouldBe listOf(id.value)
            listed.single().upload().run {
                state shouldBe S3TransferState.CANCELLED
                result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            }
            marked.run {
                status shouldBe TransferStatus.CANCELLED
                delivered.shouldBeTrue()
                uploadId shouldBe "mpu-1"
            }
            engine.transport.abortedUploads shouldBe List(4) { "mpu-1" }
            engine.transportContexts.toList() shouldBe listOf(client)
            engine.store.stored.single().record shouldBe marked
            engine.coordinator.snapshot().run {
                transfers.shouldBeEmpty()
                keptResults.shouldBeEmpty()
                untakenResults.shouldBeEmpty()
                abortsInFlight.shouldBeEmpty()
            }
            client.userCount shouldBe 0
            again.shouldBeEmpty()
        }

    // MARK: The local file and a record it can't go on from

    /**
     * A multipart upload whose file changed since it started fails with `localFile` when it checks the file before
     * the part S3 lacks, and is aborted; its kept record then loses the upload ID (Swift's
     * testAMultipartUploadWhoseFileChangedFailsWithLocalFile, by the engine inspector's identity rule).
     *
     * - Given: an upload saved in progress with parts 1 and 2 stored, whose S3 lists both, and whose file was written
     *   to since
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - it fails with `localFile`, a changed file; no part was sent, `mpu-1` is aborted, and its record ends without
     *      the upload ID
     */
    @Test
    fun `a multipart upload whose file changed fails with localFile`() = engineTest { engine ->
        // Given
        val local = video()
        engine.store.seed(savedMultipartUpload(local))
        engine.store.seedParts(savedPart(1, "\"etag-1\""), savedPart(2, "\"etag-2\""))
        Files.setLastModifiedTime(local.toPath(), FileTime.fromMillis(1_800_000_000_000))
        engine.transport.script(LIST_PARTS, page(1 to "\"etag-1\"", 2 to "\"etag-2\""))
        engine.transport.script(ABORT, aborted)
        engine.register(engine.context)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        val error = engine.kept().error().shouldBeInstanceOf<AmplifyS3LocalFileException>()
        error.message shouldBe "The file to upload changed after the upload started."
        engine.transport.callsOf(UPLOAD_PART).shouldBeEmpty()
        engine.transport.abortedUploads shouldBe listOf("mpu-1")
        engine.transport.callsOf(ABORT).single().abort.target shouldBe target
        engine.store.stored.single().record.run {
            status shouldBe TransferStatus.FAILED
            uploadId.shouldBeNull()
        }
    }

    /**
     * A multipart upload whose parts S3 all has completes as it is checked, though its file changed or is gone since it
     * started, as does a multipart uploadData whose staged copy is gone: the Complete needs no file, and Swift's reads
     * none then.
     *
     * - Given: three uploads saved in progress with their three parts stored, whose S3 lists them all: one whose file
     *   was written to since, one whose file is gone, and a multipart uploadData whose staged copy is gone
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - each completes with the Complete's ETag, after its ListParts and a Complete naming the three parts; no part
     *      was sent and nothing aborted
     */
    @Test
    fun `a multipart upload whose parts S3 all has completes though its file changed or is gone`() =
        engineTest(directory = folder.newFolder()) { engine ->
            // Given
            val changed = video("changed.mov")
            val gone = video("gone.mov")
            val directory = engine.stagingDirectory().apply { mkdirs() }
            val copy = sparseFile(directory, TransferId("upload-3").stagedFileName(), FILE_SIZE)
            engine.store.seed(
                savedMultipartUpload(changed, key = "public/a.mov", created = 1),
                savedMultipartUpload(gone, id = "upload-2", uploadId = "mpu-2", key = "public/b.mov", created = 2),
                savedUploadData(copy, id = "upload-3", created = 3)
                    .copy(key = "public/c.mov", uploadId = "mpu-3", partSize = PART)
            )
            val uploads = listOf("upload-1", "upload-2", "upload-3")
            engine.store.seedParts(
                *uploads.flatMap { upload ->
                    (1..3).map { savedPart(it, "\"etag-$it\"", size = sizeOf(it), id = upload) }
                }.toTypedArray()
            )
            Files.setLastModifiedTime(changed.toPath(), FileTime.fromMillis(1_800_000_000_000))
            check(gone.delete() && copy.delete())
            engine.transport.script(LIST_PARTS, *Array(3) { everyPart() })
            engine.transport.script(COMPLETE, *Array(3) { completed() })
            engine.register(engine.context)

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // Then
            uploads.map { engine.kept(TransferId(it)).item().eTag } shouldBe List(3) { "\"etag-mpu\"" }
            engine.transport.callsOf(LIST_PARTS).size shouldBe 3
            engine.transport.callsOf(COMPLETE).map { call -> call.complete.parts.map { it.number } } shouldBe
                List(3) { listOf(1, 2, 3) }
            engine.transport.callsOf(UPLOAD_PART).shouldBeEmpty()
            engine.transport.abortedUploads.shouldBeEmpty()
        }

    /**
     * A multipart uploadData is rebuilt of its staged copy, which it checks before the part S3 lacks with the identity
     * rule its live route passes: one changed since fails with the copy's texts and is aborted, as an app's file does,
     * and the copy, the upload's own file, goes once its record is saved (PR 26's settled item 17).
     *
     * - Given: an uploadData saved in progress as `mpu-1` of its staged copy, with parts 1 and 2 stored, whose S3 lists
     *   both, and whose copy was written to since
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - ListParts was sent, then it fails with `localFile`, the client's copy changed, and "Start the upload
     *      again."; no part was sent, `mpu-1` is aborted, its record ends failed without the upload ID, still naming
     *      the copy, and the copy is gone
     */
    @Test
    fun `a multipart uploadData whose staged copy changed fails with the copy's text, and the copy goes`() =
        engineTest(directory = folder.newFolder()) { engine ->
            // Given
            val directory = engine.stagingDirectory().apply { mkdirs() }
            val copy = sparseFile(directory, id.stagedFileName(), FILE_SIZE)
            engine.store.seed(savedUploadData(copy).copy(uploadId = "mpu-1", partSize = PART))
            engine.store.seedParts(savedPart(1, "\"etag-1\""), savedPart(2, "\"etag-2\""))
            Files.setLastModifiedTime(copy.toPath(), FileTime.fromMillis(1_800_000_000_000))
            engine.transport.script(LIST_PARTS, page(1 to "\"etag-1\"", 2 to "\"etag-2\""))
            engine.transport.script(ABORT, aborted)
            engine.register(engine.context)

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // Then
            engine.transport.callsOf(LIST_PARTS).map { it.request } shouldBe listOf(ListPartsRequest(target, "mpu-1"))
            val error = engine.kept().error().shouldBeInstanceOf<AmplifyS3LocalFileException>()
            error.message shouldBe "The client's copy of the data to upload changed after the upload started."
            error.recoverySuggestion shouldBe "Start the upload again."
            engine.transport.callsOf(UPLOAD_PART).shouldBeEmpty()
            engine.transport.abortedUploads shouldBe listOf("mpu-1")
            engine.store.stored.single().record.run {
                status shouldBe TransferStatus.FAILED
                uploadId.shouldBeNull()
                stagedName shouldBe copy.name
                localPath.shouldBeNull()
            }
            copy.exists().shouldBeFalse()
            engine.stagedFiles().shouldBeEmpty()
        }

    /**
     * A multipart upload whose part size this version would plan otherwise can't be rebuilt, so it fails: it is saved
     * failed past its parts' revisions, with its upload ID for cleanup's abort, and kept once, its multipart upload
     * named as to be aborted (Swift's testARecordItCannotRebuildIsListedOnceAsFailed, to the hand-out).
     *
     * - Given: an upload saved in progress with a 4 MiB part size, where the plan keeps 5 MiB, as `mpu-1`, with parts
     *   1 and 2 stored, its record then at revision 5
     * - When:
     *    - a client registers and the bucket warms up
     * - Then:
     *    - it is saved failed at revision 6 with the upload ID, undelivered; it is kept, failed with the multipart
     *      text; the only request is cleanup's abort of `mpu-1`, which S3 fails with a 403 not retried
     */
    @Test
    fun `a multipart record whose part size the plan wouldn't keep is saved failed and kept once`() =
        engineTest { engine ->
            // Given
            val partSize = 4 * 1_024 * 1_024L
            engine.store.seed(savedMultipartUpload(video(), partSize = partSize))
            engine.store.seedParts(
                savedPart(1, "\"etag-1\"", size = partSize),
                savedPart(2, "\"etag-2\"", size = partSize)
            )
            engine.register(engine.context)
            engine.transport.script(ABORT, throwing(s3Failure(403, "InvalidAccessKeyId")))

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // Then
            engine.store.writes shouldBe listOf("upsert upload-1 6 failed")
            engine.store.stored.single().record.run {
                uploadId shouldBe "mpu-1"
                delivered.shouldBeFalse()
            }
            val kept = engine.coordinator.snapshot().undelivered.single()
            kept.outcome.error().shouldBeInstanceOf<AmplifyS3TransferException>().message shouldBe
                "The upload saved in the transfer store could not be resumed, so it was stopped, and its multipart " +
                "upload is to be aborted."
            engine.transport.abortsSent shouldBe listOf("mpu-1")
        }

    private companion object {
        val PART = PartPlan.MINIMUM_PART_SIZE
        val FILE_SIZE = 2 * PART + 100
    }
}
