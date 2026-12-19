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
package com.amplifyframework.storage.s3.client.internal.machines

import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3NotFoundException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.client.ClientSettings
import com.amplifyframework.storage.s3.client.internal.client.SdkClientCache
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.coordinator.rebuiltMachine
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.StoredSse
import com.amplifyframework.storage.s3.client.internal.store.StoredStatus
import com.amplifyframework.storage.s3.client.internal.store.StoredTransfer
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.CompleteOutcome
import com.amplifyframework.storage.s3.client.internal.transport.CompleteRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompletedPart
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.ListPartsRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.PartialFileSink
import com.amplifyframework.storage.s3.client.internal.transport.SourceVolume
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import com.amplifyframework.storage.s3.client.internal.transport.isSameFile
import com.amplifyframework.storage.s3.client.internal.transport.storedIdentity
import com.amplifyframework.storage.s3.client.support.MultipartFixture
import com.amplifyframework.storage.s3.client.support.MultipartFixture.KEY
import com.amplifyframework.storage.s3.client.support.MultipartFixture.PART_SIZE
import com.amplifyframework.storage.s3.client.support.MultipartFixture.START_MS
import com.amplifyframework.storage.s3.client.support.MultipartFixture.UPLOAD_ID
import com.amplifyframework.storage.s3.client.support.MultipartFixture.hexETag
import com.amplifyframework.storage.s3.client.support.MultipartFixture.multipartETag
import com.amplifyframework.storage.s3.client.support.MultipartFixture.nanos
import com.amplifyframework.storage.s3.client.support.MultipartFixture.tag
import com.amplifyframework.storage.s3.client.support.answer
import com.amplifyframework.storage.s3.client.support.completedItem
import com.amplifyframework.storage.s3.client.support.describe
import com.amplifyframework.storage.s3.client.support.ended
import com.amplifyframework.storage.s3.client.support.failed
import com.amplifyframework.storage.s3.client.support.finishedError
import com.amplifyframework.storage.s3.client.support.give
import com.amplifyframework.storage.s3.client.support.machineTest
import com.amplifyframework.storage.s3.client.support.onPump
import com.amplifyframework.storage.s3.client.support.phaseName
import com.amplifyframework.storage.s3.client.support.records
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.testContext
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import java.io.File
import java.net.SocketTimeoutException
import kotlin.time.Duration.Companion.seconds
import org.junit.Test

/**
 * The multipart upload machine rebuilt from what an earlier process saved (§5.17 step 4): Swift's
 * MultipartUploadMachineReattachTests ported by name where they port, a link read as the bind and without adopted
 * tasks, since no Android request outlives its process (D50). The upload is the fixture's of a 15 MiB file in three
 * 5 MiB parts, as upload `mpu-1`, its file checked by the engine's identity rule before each part and the Complete
 * (D47); retries draw at one half, so a transient wait is half of its bound and the check's every 10 to 20 s is 15 s.
 */
class MultipartUploadMachineReattachTest {
    private val size = 3 * PART_SIZE
    private val identity = MultipartFixture.identity(size)

    // The engine's identity rule on app-private storage at API 36: the fixture's device isn't a block device's, so
    // size and modification time decide.
    private val sameFile: (SourceIdentity, SourceIdentity, File) -> Boolean =
        { stored, now, _ -> stored.isSameFile(now, 36, SourceVolume.OTHER) }

    private val bound = TransferEvent.Bound(testContext())
    private val pause = TransferEvent.Command(TransferCommand.PAUSE)
    private val resume = TransferEvent.Command(TransferCommand.RESUME)
    private val cancel = TransferEvent.Command(TransferCommand.CANCEL)
    private val missing = TransferEvent.Fail(UploadSourceErrors.missing())

    // A ListParts that timed out, counted, and one S3 refused or no longer has the upload for.
    private val timeout = AttemptOutcome.Failed(SocketTimeoutException("timeout"))
    private val accessDenied = failed(403, "AccessDenied")
    private val noSuchUpload = failed(404, "NoSuchUpload")

    // The multipart ETag of the fixture's three parts, each stored with hexETag, quoted.
    private val partsETag = "\"${multipartETag((1..3).map(::hexETag))}\""

    // The record an earlier process saved at revision 3: the upload of the fixture's file to its key, started at the
    // test clock's 0 s.
    private fun record(
        status: StoredStatus = TransferStatus.IN_PROGRESS,
        uploadId: String? = UPLOAD_ID,
        partSize: Long? = PART_SIZE,
        stallTimeout: S3StallTimeout? = null,
        contentType: String? = "video/quicktime"
    ) = TransferRecord(
        id = MultipartFixture.id,
        revision = 3,
        sequence = 2,
        kind = TransferKind.UPLOAD_FILE,
        status = status,
        key = KEY,
        createdAtMs = START_MS,
        updatedAtMs = START_MS + 1,
        contentType = contentType,
        metadata = mapOf("camera" to "X100"),
        stallTimeout = stallTimeout,
        localPath = MultipartFixture.local,
        sourceSize = identity.size,
        sourceMtimeNs = identity.mtimeNs,
        sourceCtimeNs = identity.ctimeNs,
        sourceInode = identity.inode,
        sourceDevice = identity.device,
        totalBytes = size,
        uploadId = uploadId,
        partSize = partSize
    )

    private fun part(number: Int, eTag: String, size: Long = PART_SIZE) =
        PartRecord(MultipartFixture.id, number, size, eTag, updatedAtMs = START_MS)

    // The app's file as reattach rebuilds it: the record's identity, checked by the engine's rule.
    private fun source(record: TransferRecord) = PartSource.OfFile(
        checkNotNull(record.localPath),
        storedIdentity(
            checkNotNull(record.sourceSize),
            checkNotNull(record.sourceMtimeNs),
            checkNotNull(record.sourceCtimeNs),
            checkNotNull(record.sourceInode),
            checkNotNull(record.sourceDevice)
        ),
        sameFile
    )

    private fun rebuiltOrNull(record: TransferRecord, stored: List<PartRecord> = emptyList()) =
        MultipartUploadMachine.rebuilt(StoredTransfer(record, stored), MultipartFixture.scope, source(record))

    private fun rebuilt(record: TransferRecord = record(), stored: List<PartRecord> = emptyList()) =
        checkNotNull(rebuiltOrNull(record, stored)) { "The record should build a machine." }

    private fun rebuilt(vararg stored: PartRecord) = rebuilt(record(), stored.toList())

    // Every part stored with S3's hex ETags, its ListParts answered NoSuchUpload: it waits for HeadObject.
    private fun confirming() = rebuilt(*Array(3) { part(it + 1, hexETag(it + 1)) }).apply {
        give(bound)
        answer(noSuchUpload)
    }

    // S3's parts, each of the part size.
    private fun listed(vararg parts: Pair<Int, String>) =
        AttemptOutcome.PartsListed(parts.map { (number, eTag) -> ListedPart(number, PART_SIZE, eTag) })

    private fun etags(vararg numbers: Int) = numbers.map { it to MultipartFixture.eTag(it) }.toTypedArray()

    // An object HeadObject read, by default one the upload made with confirming()'s parts: of their multipart ETag
    // and the file's size, made as it started.
    private fun headed(
        eTag: String? = partsETag,
        size: Long? = this.size,
        lastModifiedMs: Long? = START_MS,
        versionId: String? = null
    ) = AttemptOutcome.Headed(HeadOutcome(size, eTag, lastModifiedMs, versionId))

    private fun List<TransferAction>.request(): AttemptRequest? =
        filterIsInstance<TransferAction.StartAttempt>().singleOrNull()?.request

    // A client's context whose stall timeout is [stallTimeout].
    private fun contextWith(stallTimeout: S3StallTimeout) = ServiceContext(
        settings = ClientSettings.validate(
            testConfiguration,
            AmplifyS3ClientOptions {
                progressStallTimeout =
                    stallTimeout
            }
        ),
        identityIdProvider = null,
        clients = SdkClientCache(mockk(), testConfiguration.region)
    )

    // MARK: The rebuild

    /**
     * The rebuilt machine starts from its record (Swift's testTheRebuiltMachineStartsFromItsRecord): the stored parts
     * of the plan's sizes count as S3's, its key, upload ID and start are its record's, and a record whose part size
     * gives another plan isn't one to go on from.
     *
     * - Given: the record with part 1 stored, part 2 stored at another size than the plan's, and part 3 with a blank
     *   ETag; one saved paused; and one with a 4 MiB part size, which the plan raises to 5 MiB
     * - When:
     *    - each is rebuilt
     * - Then:
     *    - the first waits for its context, with part 1 uploaded and its bytes counted, the others pending, its key,
     *      upload ID and the record's creation as its start, and the upload ID taken as saved; the paused one shows
     *      paused; the last builds none
     */
    @Test
    fun `the rebuilt machine starts from its record`() = machineTest {
        // When
        val machine = rebuilt(part(1, "\"etag-1\""), part(2, "\"etag-2\"", size = 10), part(3, " "))
        val paused = rebuilt(record(status = TransferStatus.PAUSED))

        // Then
        machine.phaseName shouldBe "reattaching"
        machine.parts.all.map { it.state } shouldBe
            listOf(PartState.Uploaded("\"etag-1\""), PartState.Pending, PartState.Pending)
        onPump { machine.progress } shouldBe S3TransferProgress(PART_SIZE, size, S3TransferState.WAITING)
        machine.view.run {
            key shouldBe KEY
            uploadId shouldBe UPLOAD_ID
            uploadIdSaved shouldBe true
            startedAtMs shouldBe START_MS
        }
        paused.phaseName shouldBe "reattaching paused"
        onPump { paused.progress.state } shouldBe S3TransferState.PAUSED
        rebuiltOrNull(record(partSize = 4 * MultipartFixture.MIB)).shouldBeNull()
    }

    /**
     * A record without what its machine needs builds none, which reattach then fails: one of another kind, finished,
     * moving or of a status the upload doesn't know, one with an upload ID but no part size, or one with an
     * encryption this version can't send. Reattach's UPLOAD_FILE branch rebuilds a record with a part size or an
     * upload ID as a multipart upload, from the app's file it names with all its identity, and any other single-part.
     *
     * - Given: the record, and copies each missing or changing one thing
     * - When:
     *    - a machine is built from each, by the multipart factory and by reattach
     * - Then:
     *    - the record, one with no upload ID and a paused one build a multipart upload; a single-part record builds a
     *      single-part one; no copy builds one
     */
    @Test
    fun `a record without what it needs builds no machine`() = machineTest {
        // Given
        val whole = record()
        val noFactory = mapOf(
            "a download's" to whole.copy(kind = TransferKind.DOWNLOAD_FILE),
            "completed" to whole.copy(status = TransferStatus.COMPLETED),
            "failed" to whole.copy(status = TransferStatus.FAILED),
            "cancelled" to whole.copy(status = TransferStatus.CANCELLED),
            "moving" to whole.copy(status = TransferStatus.MOVING),
            "of an unknown status" to whole.copy(status = StoredStatus.of("uploading")),
            "with an upload ID but no part size" to whole.copy(partSize = null),
            "with an unknown encryption" to whole.copy(sse = StoredSse("aws:fsx", null)),
            "with SSE-S3 and a key" to whole.copy(sse = StoredSse(S3ServerSideEncryption.AES256.algorithm, "key-1"))
        )
        val noFile = mapOf(
            "without its file" to whole.copy(localPath = null),
            "with a relative path" to whole.copy(localPath = File("video.mov")),
            "without its size" to whole.copy(sourceSize = null),
            "without its modification time" to whole.copy(sourceMtimeNs = null),
            "without its status-change time" to whole.copy(sourceCtimeNs = null),
            "without its inode" to whole.copy(sourceInode = null),
            "without its device" to whole.copy(sourceDevice = null)
        )
        val reattach = { record: TransferRecord ->
            rebuiltMachine(StoredTransfer(record, emptyList()), MultipartFixture.scope, null, sameFile) {
                PartialFileSink(it)
            }
        }

        // When / Then
        rebuiltOrNull(whole).shouldNotBeNull()
        rebuiltOrNull(whole.copy(uploadId = null)).shouldNotBeNull()
        rebuiltOrNull(whole.copy(status = TransferStatus.PAUSED)).shouldNotBeNull()
        reattach(whole).shouldBeInstanceOf<MultipartUploadMachine>()
        reattach(whole.copy(uploadId = null)).shouldBeInstanceOf<MultipartUploadMachine>()
        reattach(whole.copy(uploadId = null, partSize = null)).shouldBeInstanceOf<UploadMachine>()
        noFactory.forEach { (name, copy) -> withClue(name) { rebuiltOrNull(copy).shouldBeNull() } }
        (noFactory + noFile).forEach { (name, copy) -> withClue("reattach, $name") { reattach(copy).shouldBeNull() } }
    }

    /**
     * Reattach rebuilds a multipart uploadData of the staged copy its record names in the scope's staging directory,
     * checked by the identity rule as its live route's is, and the copy is then the upload's own file, as a live one's
     * UploadMachine owns it, so it goes at the upload's delivery; its records name the copy as uploadData's. A rebuilt
     * uploadFile owns no file, the app's being the app's, and an uploadData with no copy to name builds none.
     *
     * - Given: the record of the app's file, and an uploadData's of a staged copy, each with its part size and upload
     *   ID; and an uploadData's naming no copy
     * - When:
     *    - each is rebuilt by reattach, and the uploadData's bound
     * - Then:
     *    - the first two are multipart uploads: the uploadFile owns no file, the uploadData its copy, whose restart
     *      names the copy as uploadData's with no local file, and which then checks its parts; the third builds none
     */
    @Test
    fun `reattach rebuilds a multipart uploadData of the staged copy it then owns`() = machineTest {
        // Given
        val directory = File("/data/user/0/com.example/no_backup/amplify-s3/scope")
        val copy = File(directory, "upload-1.data")
        val data = record().copy(kind = TransferKind.UPLOAD_DATA, localPath = null, stagedName = copy.name)
        val reattach = { record: TransferRecord ->
            rebuiltMachine(StoredTransfer(record, emptyList()), MultipartFixture.scope, directory, sameFile) {
                PartialFileSink(it)
            }
        }

        // When
        val file = reattach(record()).shouldBeInstanceOf<MultipartUploadMachine>()
        val staged = reattach(data).shouldBeInstanceOf<MultipartUploadMachine>()
        val restart = staged.give(bound)

        // Then
        file.ownedFile.shouldBeNull()
        staged.ownedFile shouldBe copy
        records(restart).single().run {
            kind shouldBe TransferKind.UPLOAD_DATA
            stagedName shouldBe copy.name
            localPath.shouldBeNull()
        }
        restart.request() shouldBe AttemptRequest.ListParts(ListPartsRequest(MultipartFixture.target, UPLOAD_ID))
        reattach(data.copy(stagedName = null)).shouldBeNull()
    }

    // MARK: The bind

    /**
     * With no upload ID, the earlier process was creating the upload: once bound it saves its restart, where Swift's
     * link saves nothing before the Create, and creates the upload again with its record's request, and a paused one
     * stays paused, a resume sending the Create (Swift's testWithNoUploadIDTheLinkCreatesTheUploadAgainUnlessPaused).
     * Its parts start once the new upload ID's write is done, its file checked first.
     *
     * - Given: an upload saved in progress with no upload ID, and one saved paused with none
     * - When:
     *    - each is bound; the paused one is resumed; the first's Create makes `mpu-2`, whose write is done
     * - Then:
     *    - the first saves its restart and sends the Create with the record's content type and metadata; the second
     *      asks for nothing and is paused, and its resume saves it and sends the Create; the first saves `mpu-2`, then
     *      inspects its file before part 1
     */
    @Test
    fun `with no upload ID the bind creates the upload again unless paused`() = machineTest {
        // Given
        val running = rebuilt(record(uploadId = null))
        val paused = rebuilt(record(status = TransferStatus.PAUSED, uploadId = null))

        // When
        val create = running.give(bound)
        val pausedBind = paused.give(bound)
        val pausedPhase = paused.phaseName
        val resumed = paused.give(resume)
        val created = running.answer(AttemptOutcome.Created("mpu-2"))
        val saved = running.give(TransferEvent.Saved(WriteReason.UPLOAD_ID))

        // Then
        describe(create) shouldBe listOf("persist waiting RESTARTED", "create")
        create.request() shouldBe AttemptRequest.Create(
            CreateRequest(MultipartFixture.target, "video/quicktime", mapOf("camera" to "X100"), null)
        )
        running.phaseName shouldBe "uploading"
        describe(pausedBind).shouldBeEmpty()
        pausedPhase shouldBe "paused"
        describe(resumed) shouldBe listOf("persist waiting RESUMED", "create")
        describe(created) shouldBe listOf("persist waiting UPLOAD_ID confirmed")
        describe(saved) shouldBe listOf("inspect")
    }

    /**
     * A rebuilt upload wants a client's context at once unless saved paused with no upload ID, whose bind would save
     * and send nothing: that one takes one only once a resume needs it, as Swift's takes one at its first request
     * (§5.10). One with an upload ID wants one paused too, since its bind sends ListParts, as Swift's link does, and
     * one paused since its record was saved wants one, since its bind saves it paused.
     *
     * - Given: uploads saved in progress and saved paused, each with an upload ID and without, and one saved in
     *   progress without one, then paused
     * - When:
     *    - each is asked, before its bind, whether it wants a context
     * - Then:
     *    - only the one saved paused without an upload ID doesn't
     */
    @Test
    fun `only an upload saved paused with no upload ID wants no context before its bind`() = machineTest {
        // Given
        val machines = listOf(
            rebuilt(),
            rebuilt(record(status = TransferStatus.PAUSED)),
            rebuilt(record(uploadId = null)),
            rebuilt(record(status = TransferStatus.PAUSED, uploadId = null)),
            rebuilt(record(uploadId = null)).apply { give(pause) }
        )

        // When
        val wants = machines.map { it.wantsContext }

        // Then
        wants shouldBe listOf(true, true, true, false, true)
    }

    /**
     * Once bound, the upload saves its restart, dated from this launch, and checks its parts against S3's with
     * ListParts; no part starts until the check is through, which then sends the parts S3 lacks, each from its region
     * of the file, the file checked first (Swift's testTheLinkAdoptsEachPendingPartsLatestTaskAndListsTheParts, with
     * no task to adopt). Swift saves the record as the check ends instead, which the restart's write did here.
     *
     * - Given: an upload with part 1 stored
     * - When:
     *    - it is bound, then granted a slot it never asked for, then S3 lists part 1, its file is found unchanged, and
     *      its slot for part 2 comes
     * - Then:
     *    - the bind saves it waiting and asks for ListParts of `mpu-1`; the slot starts nothing; the check asks to
     *      inspect the file, then wants part 2's slot, and the slot sends part 2's region and inspects the file again
     */
    @Test
    fun `the bind saves the restart and lists the parts, and no part starts before the check is through`() =
        machineTest {
            // Given
            val machine = rebuilt(part(1, "\"etag-1\""))

            // When
            val bind = machine.give(bound)
            val phase = machine.phaseName
            val stray = machine.give(TransferEvent.SlotGranted(tag(2)))
            val checked = machine.answer(listed(*etags(1)))
            val inspected = machine.give(TransferEvent.Inspected(identity))
            val sent = machine.give(TransferEvent.SlotGranted(tag(2)))

            // Then
            describe(bind) shouldBe listOf("persist waiting RESTARTED", "list parts")
            records(bind).single().run {
                uploadId shouldBe UPLOAD_ID
                partSize shouldBe PART_SIZE
            }
            bind.request() shouldBe AttemptRequest.ListParts(ListPartsRequest(MultipartFixture.target, UPLOAD_ID))
            phase shouldBe "reconciling"
            describe(stray).shouldBeEmpty()
            describe(checked) shouldBe listOf("inspect")
            describe(inspected) shouldBe listOf("want 2.1")
            describe(sent) shouldBe listOf("send 2.1", "inspect")
            val upload = sent.request().shouldBeInstanceOf<AttemptRequest.UploadPart>()
            upload.request shouldBe PartRequest(MultipartFixture.target, UPLOAD_ID, 2, PART_SIZE)
            (upload.body as UploadBody.FileRegion).run { Triple(file, start, endInclusive) } shouldBe
                Triple(MultipartFixture.local, PART_SIZE, 2 * PART_SIZE - 1)
        }

    /**
     * A paused upload lists its parts, and stays paused (Swift's testAPausedUploadAdoptsNoTaskAndStaysPaused); a
     * resume then checks the file before the part S3 lacks. One paused before its bind saves itself paused at it.
     *
     * - Given: an upload saved paused, and one saved in progress then paused before its bind
     * - When:
     *    - each is bound; S3 lists no part of the first, and it is resumed
     * - Then:
     *    - the first's bind only lists the parts, writing nothing, and shows paused; the answer leaves it paused; the
     *      resume saves it and inspects the file; the second's bind saves it paused and lists the parts
     */
    @Test
    fun `a paused upload lists its parts and stays paused`() = machineTest {
        // Given
        val machine = rebuilt(record(status = TransferStatus.PAUSED))
        val pausedBefore = rebuilt().apply { give(pause) }

        // When
        val bind = machine.give(bound)
        val pausedBind = pausedBefore.give(bound)
        val checking = machine.phaseName to onPump { machine.progress.state }
        val checked = machine.answer(listed())
        val afterCheck = machine.phaseName
        val resumed = machine.give(resume)

        // Then
        describe(bind) shouldBe listOf("list parts")
        checking shouldBe ("reconciling paused" to S3TransferState.PAUSED)
        describe(checked).shouldBeEmpty()
        afterCheck shouldBe "paused"
        describe(resumed) shouldBe listOf("persist waiting RESUMED", "inspect")
        describe(pausedBind) shouldBe listOf("persist paused PAUSED", "list parts")
        pausedBefore.phaseName shouldBe "reconciling paused"
    }

    /**
     * A paused upload is still checked: it completes if S3 has every part, its file checked first, and if S3 no
     * longer has the upload HeadObject decides, paused or not (Swift's
     * testAPausedUploadIsStillCheckedAndCanCompleteOrFail).
     *
     * - Given: an upload saved paused with every part stored, and one saved paused with part 1 stored
     * - When:
     *    - each is bound; S3 lists the first's three parts, whose file is then found unchanged; it answers the
     *      second's ListParts with NoSuchUpload, then fails its HeadObject with a 404
     * - Then:
     *    - the first inspects its file, then completes, naming its three parts, with no resume; the second confirms
     *      while paused, then fails with not found, S3's NoSuchUpload
     */
    @Test
    fun `a paused upload is still checked, and completes or fails`() = machineTest {
        // Given
        val complete = rebuilt(record(status = TransferStatus.PAUSED), (1..3).map { part(it, "\"etag-$it\"") })
        val gone = rebuilt(record(status = TransferStatus.PAUSED), listOf(part(1, "\"etag-1\"")))
        complete.give(bound)
        gone.give(bound)

        // When
        val checked = complete.answer(listed(*etags(1, 2, 3)))
        val completing = complete.give(TransferEvent.Inspected(identity))
        val confirming = gone.answer(noSuchUpload)
        val confirmingPhase = gone.phaseName
        val ended = gone.answer(failed(404))

        // Then
        describe(checked) shouldBe listOf("inspect")
        describe(completing) shouldBe listOf("complete 1,2,3")
        describe(confirming) shouldBe listOf("head object")
        confirmingPhase shouldBe "confirming paused"
        describe(ended) shouldBe listOf("persist failed TERMINAL", "finish not_found")
        finishedError(ended)?.s3ErrorCode shouldBe "NoSuchUpload"
    }

    // MARK: The check against S3's parts

    /**
     * S3's parts win for ETags the store lacks or has otherwise, and a stored part S3 lacks is sent again; a part of
     * another size isn't the plan's, one listed without its size counts, and one listed with a blank ETag, which no
     * Complete could name, is sent again (Swift's testS3sPartsWinAndAStoredPartS3LacksIsSentAgain). The Complete then
     * names S3's ETags.
     *
     * - Given: an upload with parts 1 and 2 stored, bound, and one with every part stored
     * - When:
     *    - S3 lists the first's part 1 with another ETag, part 2 at another size, and part 3 without a size; then the
     *      file is found unchanged, part 2 is sent and taken, and the file is found unchanged again; S3 lists the
     *      second's parts 1 and 3, and part 2 with a blank ETag
     * - Then:
     *    - parts 1 and 3 are saved with S3's ETags and part 2 is pending again; the upload uploads, checking its file
     *      first, and its slot is for part 2; the Complete names part 1 by S3's ETag, part 2 by its new one and part 3
     *      by S3's; the second's part 2 is pending again, and it uploads
     */
    @Test
    fun `S3's parts win, and a stored part S3 lacks is sent again`() = machineTest {
        // Given
        val machine = rebuilt(part(1, "\"etag-1\""), part(2, "\"etag-2\""))
        machine.give(bound)
        val blank = rebuilt(*Array(3) { part(it + 1, "\"etag-${it + 1}\"") }).apply { give(bound) }

        // When
        val blankChecked = blank.answer(
            AttemptOutcome.PartsListed(
                listOf(1 to "\"etag-1\"", 2 to " ", 3 to "\"etag-3\"").map { (number, eTag) ->
                    ListedPart(number, PART_SIZE, eTag)
                }
            )
        )
        val checked = machine.answer(
            AttemptOutcome.PartsListed(
                listOf(
                    ListedPart(1, PART_SIZE, "\"etag-1b\""),
                    ListedPart(2, 10, "\"etag-2\""),
                    ListedPart(3, null, "\"etag-3\"")
                )
            )
        )
        val states = machine.parts.all.map { it.state }
        val phase = machine.phaseName
        val wanted = machine.give(TransferEvent.Inspected(identity))
        machine.give(TransferEvent.SlotGranted(tag(2)))
        machine.give(ended(tag(2), AttemptOutcome.UploadPart("\"etag-2b\"")))
        val completing = machine.give(TransferEvent.Inspected(identity))

        // Then
        describe(blankChecked) shouldBe listOf("inspect")
        blank.parts[2]?.state shouldBe PartState.Pending
        blank.phaseName shouldBe "uploading"
        describe(checked) shouldBe listOf("persist part 1", "persist part 3", "inspect")
        states shouldBe listOf(PartState.Uploaded("\"etag-1b\""), PartState.Pending, PartState.Uploaded("\"etag-3\""))
        phase shouldBe "uploading"
        describe(wanted) shouldBe listOf("want 2.1")
        (completing.request() as AttemptRequest.Complete).request shouldBe CompleteRequest(
            MultipartFixture.target,
            UPLOAD_ID,
            listOf(CompletedPart(1, "\"etag-1b\""), CompletedPart(2, "\"etag-2b\""), CompletedPart(3, "\"etag-3\""))
        )
    }

    /**
     * The parts S3 lists count as sent once its answer is in, one the store lacked included, as Swift's partsListed
     * counts them: the progress shows them before any part is sent.
     *
     * - Given: a bound upload with part 1 stored, its progress counting that part
     * - When:
     *    - S3 lists parts 1 and 2
     * - Then:
     *    - part 2 is saved with S3's ETag and the file is checked before part 3; the upload shows two parts' bytes
     *      sent, waiting
     */
    @Test
    fun `the parts S3 lists count as sent at once, one the store lacked included`() = machineTest {
        // Given
        val machine = rebuilt(part(1, "\"etag-1\"")).apply { give(bound) }
        val before = onPump { machine.progress }

        // When
        val checked = machine.answer(listed(*etags(1, 2)))

        // Then
        before shouldBe S3TransferProgress(PART_SIZE, size, S3TransferState.WAITING)
        describe(checked) shouldBe listOf("persist part 2", "inspect")
        onPump { machine.progress } shouldBe S3TransferProgress(2 * PART_SIZE, size, S3TransferState.WAITING)
    }

    /**
     * A ListParts S3 refuses is a check skipped, the stored parts standing; its NoSuchUpload sends HeadObject (Swift's
     * testAFailedListPartsIsSkippedButNoSuchUploadIsConfirmed). A refusal is the one failure that skips the check.
     *
     * - Given: two bound uploads with part 1 stored
     * - When:
     *    - one's ListParts fails with S3's 403, the other's with its 404 NoSuchUpload
     * - Then:
     *    - the first uploads from its stored part, checking its file first; the second asks for the object's headers
     *      and confirms, with no abort
     */
    @Test
    fun `a ListParts S3 refuses is a check skipped, and its NoSuchUpload is confirmed`() = machineTest {
        // Given
        val refused = rebuilt(part(1, "\"etag-1\"")).apply { give(bound) }
        val gone = rebuilt(part(1, "\"etag-1\"")).apply { give(bound) }

        // When
        val skipped = refused.answer(accessDenied)
        val confirming = gone.answer(noSuchUpload)

        // Then
        describe(skipped) shouldBe listOf("inspect")
        refused.phaseName shouldBe "uploading"
        refused.parts.all.first().state shouldBe PartState.Uploaded("\"etag-1\"")
        describe(confirming) shouldBe listOf("head object")
        gone.phaseName shouldBe "confirming"
    }

    /**
     * A ListParts that fails for a reason that may pass is sent again after its backoff, and its answer then checks
     * the parts (Swift's testATransientListPartsFailureIsSentAgainAfterItsBackoff).
     *
     * - Given: two bound uploads with parts 1 and 2 stored, checking their parts
     * - When:
     *    - one's ListParts fails with S3's 503 SlowDown, the other's times out; each is given Due at its deadline,
     *      and S3 then lists parts 1 and 2
     * - Then:
     *    - each failure asks for nothing, and keeps the upload checking until 0.25 s, its backoff's end; Due there
     *      asks for ListParts again, with no deadline left; the answer starts the upload, which checks its file before
     *      part 3
     */
    @Test
    fun `a ListParts that fails for a reason that may pass is sent again after its backoff`() = machineTest {
        listOf("SlowDown" to failed(503, "SlowDown"), "a timeout" to timeout).forEach { (name, failure) ->
            withClue(name) {
                // Given
                val machine = rebuilt(part(1, "\"etag-1\""), part(2, "\"etag-2\""))
                machine.give(bound)

                // When / Then
                describe(machine.answer(failure)).shouldBeEmpty()
                machine.phaseName shouldBe "reconciling backoff"
                onPump { machine.deadline } shouldBe nanos(0.25)
                describe(machine.give(TransferEvent.Due, at = 0.25)) shouldBe listOf("list parts")
                onPump { machine.deadline }.shouldBeNull()
                describe(machine.answer(listed(*etags(1, 2)), at = 1.0)) shouldBe listOf("inspect")
                machine.phaseName shouldBe "uploading"
                describe(machine.give(TransferEvent.Inspected(identity), at = 1.0)) shouldBe listOf("want 3.1")
            }
        }
    }

    /**
     * A ListParts that keeps failing for a reason that may pass keeps the upload waiting: once its budget is spent it
     * is sent again every 10 to 20 s, and the Complete is sent only once S3 answers; a refusal still skips the check
     * (Swift's testAListPartsThatKeepsFailingForAReasonThatMayPassKeepsTheUploadWaiting).
     *
     * - Given: two bound uploads with every part stored
     * - When:
     *    - one's ListParts times out six times, two past its 1 + 3, each followed by Due at its deadline, and S3 then
     *      lists every part and the file is found unchanged; the other's gets S3's 403
     * - Then:
     *    - the first asks for nothing but ListParts again, at each deadline, after 0.25, 0.5 and 1 s, then 15 s each,
     *      waiting throughout, and for the Complete only once S3 answers and its file is checked; the second inspects
     *      its file at once, and then asks for the Complete
     */
    @Test
    fun `a ListParts that keeps failing for a reason that may pass keeps the upload waiting`() = machineTest {
        // Given
        val stored = (1..3).map { part(it, "\"etag-$it\"") }
        val machine = rebuilt(record(), stored).apply { give(bound) }
        val refused = rebuilt(record(), stored).apply { give(bound) }

        // When
        var now = 0L
        val waits = List(RetryPolicy.TRANSIENT_RETRIES + 3) {
            val asked = describe(machine.answer(timeout, at = now / 1e9))
            val deadline = checkNotNull(onPump { machine.deadline }) { "Expected ListParts' backoff" }
            val wait = deadline - now
            now = deadline
            withClue("failure ${it + 1}") {
                asked.shouldBeEmpty()
                onPump { machine.progress.state } shouldBe S3TransferState.WAITING
                describe(machine.give(TransferEvent.Due, at = now / 1e9)) shouldBe listOf("list parts")
            }
            wait
        }
        val checked = machine.answer(listed(*etags(1, 2, 3)), at = now / 1e9)
        val completing = machine.give(TransferEvent.Inspected(identity), at = now / 1e9)
        val skipped = refused.answer(accessDenied)
        val refusedCompleting = refused.give(TransferEvent.Inspected(identity))

        // Then
        waits shouldBe listOf(0.25, 0.5, 1.0, 15.0, 15.0, 15.0).map(::nanos)
        describe(checked) shouldBe listOf("inspect")
        describe(completing) shouldBe listOf("complete 1,2,3")
        describe(skipped) shouldBe listOf("inspect")
        describe(refusedCompleting) shouldBe listOf("complete 1,2,3")
    }

    /**
     * A ListParts cut from outside, ended as a foreign cancellation or interrupted though nothing stopped it, is a
     * counted failure on the check's own budget, its attempt uncountable: it is sent again within that budget, and
     * past it the check is skipped, the stored parts standing, rather than sent again for good (§5.5).
     *
     * - Given: in each of two rounds, a bound upload with parts 1 and 2 stored, checking its parts
     * - When:
     *    - its ListParts ends four times, not countable, as a foreign cancellation in one round and interrupted in the
     *      other, each of the first three ends followed by Due at its deadline
     * - Then:
     *    - each of the first three asks for nothing, keeps the upload waiting and counts on the check's budget, with
     *      backoffs of 0.25, 0.5 and 1 s, and its Due asks for ListParts again; the fourth skips the check, and the
     *      upload inspects its file before part 3, parts 1 and 2 still uploaded
     */
    @Test
    fun `a ListParts cut from outside is sent again within its budget, then the check is skipped`() = machineTest {
        listOf(
            "a foreign cancellation" to AttemptOutcome.Failed(ForeignCancellation(null)),
            "an interruption" to AttemptOutcome.Interrupted
        ).forEach { (name, outcome) ->
            withClue(name) {
                // Given
                val machine = rebuilt(part(1, "\"etag-1\""), part(2, "\"etag-2\"")).apply { give(bound) }

                // When
                var now = 0L
                val waits = List(RetryPolicy.TRANSIENT_RETRIES) { failure ->
                    val asked = describe(machine.answer(outcome, at = now / 1e9, countable = false))
                    val deadline = checkNotNull(onPump { machine.deadline }) { "Expected ListParts' backoff" }
                    val wait = deadline - now
                    now = deadline
                    withClue("failure ${failure + 1}") {
                        asked.shouldBeEmpty()
                        onPump { machine.progress.state } shouldBe S3TransferState.WAITING
                        machine.view.controlBudgets[CHECK] shouldBe RetryBudget(transient = failure + 1)
                        describe(machine.give(TransferEvent.Due, at = now / 1e9)) shouldBe listOf("list parts")
                    }
                    wait
                }
                val skipped = machine.answer(outcome, at = now / 1e9, countable = false)

                // Then
                waits shouldBe listOf(0.25, 0.5, 1.0).map(::nanos)
                describe(skipped) shouldBe listOf("inspect")
                machine.phaseName shouldBe "uploading"
                machine.parts.all.map { it.state } shouldBe
                    listOf(PartState.Uploaded("\"etag-1\""), PartState.Uploaded("\"etag-2\""), PartState.Pending)
            }
        }
    }

    /**
     * A pause while the parts are checked keeps ListParts' retries (Swift's
     * testAPausedCheckSendsListPartsAgainAndBoundsItsStoppedTasks, with no stopped task, since none runs while the
     * parts are checked here).
     *
     * - Given: a bound upload with parts 1 and 3 stored, checking its parts
     * - When:
     *    - it is paused, its ListParts times out, it is given Due at 0.25 s, and S3 then lists parts 1 and 3
     * - Then:
     *    - the pause saves it paused, with no deadline; the timeout's backoff ends at 0.25 s, paused; Due there asks
     *      for ListParts again, with no deadline left; the answer leaves it paused, with part 2 pending
     */
    @Test
    fun `a paused check sends ListParts again after its backoff`() = machineTest {
        // Given
        val machine = rebuilt(part(1, "\"etag-1\""), part(3, "\"etag-3\"")).apply { give(bound) }

        // When / Then
        describe(machine.give(pause)) shouldBe listOf("persist paused PAUSED")
        onPump { machine.deadline }.shouldBeNull()
        describe(machine.answer(timeout)).shouldBeEmpty()
        machine.phaseName shouldBe "reconciling backoff paused"
        onPump { machine.deadline } shouldBe nanos(0.25)
        describe(machine.give(TransferEvent.Due, at = 0.25)) shouldBe listOf("list parts")
        onPump { machine.deadline }.shouldBeNull()
        machine.phaseName shouldBe "reconciling paused"
        describe(machine.answer(listed(*etags(1, 3)), at = 1.0)).shouldBeEmpty()
        machine.phaseName shouldBe "paused"
        machine.parts[2]?.state shouldBe PartState.Pending
    }

    /**
     * A paused check sends ListParts again at once, still paused, after a block's cut, an expired token or clock skew,
     * so S3's answer leaves the upload paused with no part started.
     *
     * - Given: in each of three rounds, an upload saved paused with part 1 stored, bound, so it checks its parts paused
     * - When:
     *    - its ListParts is cut short by a block, gets S3's 400 ExpiredToken, or its 403 RequestTimeTooSkewed; then S3
     *      lists part 1
     * - Then:
     *    - the failure asks for ListParts again at once, and the upload checks paused, shown paused; the answer leaves
     *      it paused, asking for nothing, with parts 2 and 3 pending
     */
    @Test
    fun `a paused check's ListParts sent again at once is still paused`() = machineTest {
        listOf(
            Triple("a block's cut", AttemptOutcome.Failed(AttemptInterruption.blocked()), false),
            Triple("an expired token", failed(400, "ExpiredToken"), true),
            Triple("clock skew", failed(403, "RequestTimeTooSkewed"), true)
        ).forEach { (name, failure, countable) ->
            withClue(name) {
                // Given
                val machine = rebuilt(record(status = TransferStatus.PAUSED), listOf(part(1, "\"etag-1\"")))
                machine.give(bound)

                // When
                val retried = machine.answer(failure, countable = countable)
                val phase = machine.phaseName
                val state = onPump { machine.progress.state }
                val checked = machine.answer(listed(*etags(1)))

                // Then
                describe(retried) shouldBe listOf("list parts")
                phase shouldBe "reconciling paused"
                state shouldBe S3TransferState.PAUSED
                describe(checked).shouldBeEmpty()
                machine.phaseName shouldBe "paused"
                machine.parts.all.drop(1).map { it.state } shouldBe List(2) { PartState.Pending }
            }
        }
    }

    /**
     * In a rebuilt upload, a part's NoSuchUpload goes to HeadObject, as ListParts' does, since its check may have been
     * skipped: the other part's attempt is stopped, and nothing is aborted (Swift's
     * testAPartsNoSuchUploadInARebuiltUploadIsConfirmed). An upload this launch started still aborts at one.
     *
     * - Given: a bound upload with part 1 stored, whose ListParts S3 refused, running parts 2 and 3
     * - When:
     *    - part 2's attempt gets S3's 404 NoSuchUpload, part 3's stopped attempt then ends, and HeadObject finds
     *      another upload's object
     * - Then:
     *    - the 404 stops part 3's attempt and asks for the object's headers, and the upload confirms; part 3's end
     *      asks for nothing; the upload then fails with not found, S3's NoSuchUpload, with no abort
     */
    @Test
    fun `a rebuilt upload's part NoSuchUpload is confirmed with HeadObject, and nothing is aborted`() = machineTest {
        // Given
        val machine = rebuilt(part(1, "\"etag-1\"")).apply { give(bound) }
        machine.answer(accessDenied)
        machine.give(TransferEvent.Inspected(identity), TransferEvent.SlotGranted(tag(2)))
        machine.give(TransferEvent.Inspected(identity), TransferEvent.SlotGranted(tag(3)))

        // When
        val confirming = machine.give(ended(tag(2), noSuchUpload))
        val phase = machine.phaseName
        val stopped = machine.give(ended(tag(3), AttemptOutcome.Interrupted, countable = false))
        val ended = machine.answer(headed(eTag = "\"abc-3\""))

        // Then
        describe(confirming) shouldBe listOf("stop 3.1", "head object")
        phase shouldBe "confirming"
        describe(stopped).shouldBeEmpty()
        describe(ended) shouldBe listOf("persist failed TERMINAL", "finish not_found")
        finishedError(ended)?.s3ErrorCode shouldBe "NoSuchUpload"
        (confirming + stopped + ended).filterIsInstance<TransferAction.AbortUpload>().shouldBeEmpty()
    }

    /**
     * A rebuilt upload's part NoSuchUpload withdraws the next part's want of a slot, as it stops the part in flight:
     * S3 has no upload to take either part.
     *
     * - Given: a bound upload with no part stored, whose ListParts S3 refused, running parts 1 and 2, and waiting for
     *   part 3's slot
     * - When:
     *    - part 1's attempt gets S3's 404 NoSuchUpload, and part 3's slot is then granted
     * - Then:
     *    - the 404 stops part 2's attempt, withdraws part 3's want and asks for the object's headers; the grant asks
     *      for nothing
     */
    @Test
    fun `a rebuilt upload's part NoSuchUpload withdraws the slot the next part waits for`() = machineTest {
        // Given
        val machine = rebuilt().apply { give(bound) }
        machine.answer(accessDenied)
        machine.give(TransferEvent.Inspected(identity), TransferEvent.SlotGranted(tag(1)))
        machine.give(TransferEvent.Inspected(identity), TransferEvent.SlotGranted(tag(2)))
        val waiting = machine.give(TransferEvent.Inspected(identity))

        // When
        val confirming = machine.give(ended(tag(1), noSuchUpload))
        val granted = machine.give(TransferEvent.SlotGranted(tag(3)))

        // Then
        describe(waiting) shouldBe listOf("want 3.1")
        describe(confirming) shouldBe listOf("stop 2.1", "cancel 3.1", "head object")
        machine.phaseName shouldBe "confirming"
        describe(granted).shouldBeEmpty()
    }

    // MARK: An upload S3 no longer has

    /**
     * An object the upload made completes it, with that ETag and version ID; one whose ETag isn't the one its parts
     * make, or none, fails it with NoSuchUpload; neither sends an abort (Swift's
     * testHeadObjectTellsWhetherTheUploadCompleted).
     *
     * - Given: three uploads confirming, after ListParts' NoSuchUpload, with every part's ETag stored
     * - When:
     *    - their objects' ETags are the parts' multipart ETag, or end in -13, or HeadObject fails with a 404
     * - Then:
     *    - the first completes with the object and the record's request; the others fail with not found, S3's
     *      NoSuchUpload; none aborts, and no record keeps the upload ID
     */
    @Test
    fun `HeadObject tells whether the rebuilt upload completed`() = machineTest {
        // Given
        val completed = confirming()
        val other = confirming()
        val missing = confirming()

        // When
        val done = completed.answer(headed(versionId = "version-9"))
        val notIt = other.answer(headed(eTag = "\"abc-13\""))
        val failedHead = missing.answer(failed(404))

        // Then
        describe(done) shouldBe listOf("persist completed TERMINAL", "finish completed")
        completedItem(done) shouldBe S3Item(
            path = KEY,
            size = size,
            eTag = partsETag,
            contentType = "video/quicktime",
            metadata = mapOf("camera" to "X100"),
            versionId = "version-9"
        )
        listOf(notIt, failedHead).forEach { actions ->
            describe(actions) shouldBe listOf("persist failed TERMINAL", "finish not_found")
            finishedError(actions).shouldBeInstanceOf<AmplifyS3NotFoundException>().s3ErrorCode shouldBe "NoSuchUpload"
        }
        records(done + notIt + failedHead).map { it.uploadId } shouldBe listOf(null, null, null)
    }

    /**
     * An object with the multipart ETag of the upload's parts is its own only if it has the file's size and S3 made
     * it no earlier than 15 minutes before the upload started; an object of as many parts whose ETag isn't the stored
     * parts' is another upload's, whenever S3 made it, and so is any object while a part's ETag isn't stored, even one
     * whose ETag is the stored parts' alone (Swift's testHeadObjectTakesOnlyAnObjectTheUploadMade, 33db869e4).
     *
     * - Given: uploads confirming, after ListParts' NoSuchUpload, started at the record's creation, with every part's
     *   ETag stored, and two with only parts 1 and 2's
     * - When:
     *    - their objects, each with the parts' multipart ETag, have another size, no size, were made an hour before
     *      the start, or have no date; two of the file's size with another ETag ending in -3 were made 10 minutes
     *      before the start or an hour after it; those with two parts stored find one of the three parts' ETag and
     *      one of the two stored parts' ETag, both made at the start; the last, with the parts' ETag, was made 10
     *      minutes before the start
     * - Then:
     *    - all but the last fail with not found, S3's NoSuchUpload; the last completes
     */
    @Test
    fun `HeadObject takes only an object the rebuilt upload made`() = machineTest {
        // Given
        val minute = 60_000L
        val objects = mapOf(
            "another size" to headed(size = size - 1),
            "no size" to headed(size = null),
            "an hour before the start" to headed(lastModifiedMs = START_MS - 60 * minute),
            "no date" to headed(lastModifiedMs = null),
            "an earlier upload's" to
                headed(eTag = "\"0123456789abcdef0123456789abcdef-3\"", lastModifiedMs = START_MS - 10 * minute),
            "another device's" to
                headed(eTag = "\"fedcba9876543210fedcba9876543210-3\"", lastModifiedMs = START_MS + 60 * minute)
        )
        val twoStored = { rebuilt(part(1, hexETag(1)), part(2, hexETag(2))).apply { give(bound) } }
        val storedPartsOnly = headed(eTag = "\"${multipartETag((1..2).map(::hexETag))}\"")

        // When / Then
        objects.forEach { (name, headedObject) ->
            withClue(name) {
                val actions = confirming().answer(headedObject)
                describe(actions) shouldBe listOf("persist failed TERMINAL", "finish not_found")
                finishedError(actions)?.s3ErrorCode shouldBe "NoSuchUpload"
            }
        }
        listOf(
            "the three parts' ETag" to headed(),
            "the stored parts' ETag" to storedPartsOnly
        ).forEach { (name, headedObject) ->
            withClue("two parts stored, $name") {
                val machine = twoStored()
                describe(machine.answer(noSuchUpload)) shouldBe listOf("head object")
                describe(machine.answer(headedObject)) shouldBe listOf("persist failed TERMINAL", "finish not_found")
            }
        }
        val skewed = confirming().answer(headed(lastModifiedMs = START_MS - 10 * minute))
        describe(skewed) shouldBe listOf("persist completed TERMINAL", "finish completed")
    }

    // MARK: Commands

    /**
     * A pause or a resume while waiting for the bind, the check or HeadObject asks for nothing but what saves it, and
     * the upload shows paused, waiting otherwise; HeadObject still decides a paused upload (Swift's
     * testAPauseAndAResumeInTheReattachPhases, Q10).
     *
     * - Given: an upload waiting for its bind, one checking its parts, and two confirming
     * - When:
     *    - each is paused and resumed, but the last, which is paused, and then finds the object the upload made
     * - Then:
     *    - waiting for the bind and confirming, neither asks for anything; checking, the pause saves it paused and the
     *      resume saves it again; each shows paused, then waiting; the last completes, paused
     */
    @Test
    fun `a pause and a resume in the reattach phases`() = machineTest {
        // Given
        val waiting = rebuilt()
        val checking = rebuilt().apply { give(bound) }
        val confirmingUpload = confirming()
        val pausedConfirming = confirming()

        // When / Then
        listOf(
            Triple(waiting, emptyList<String>(), emptyList<String>()),
            Triple(checking, listOf("persist paused PAUSED"), listOf("persist waiting RESUMED")),
            Triple(confirmingUpload, emptyList(), emptyList())
        ).forEach { (machine, paused, resumed) ->
            val phase = machine.phaseName
            withClue(phase) {
                describe(machine.give(pause)) shouldBe paused
                machine.phaseName shouldBe "$phase paused"
                onPump { machine.progress.state } shouldBe S3TransferState.PAUSED
                describe(machine.give(resume)) shouldBe resumed
                machine.phaseName shouldBe phase
                onPump { machine.progress.state } shouldBe S3TransferState.WAITING
            }
        }
        pausedConfirming.give(pause)
        describe(pausedConfirming.answer(headed())) shouldBe listOf("persist completed TERMINAL", "finish completed")
    }

    /**
     * A resume of an upload that isn't paused asks for nothing while it waits for its bind or checks its parts, as in
     * Swift, which resumes only a paused check: nothing is saved, and the check's budget isn't refilled (D42).
     *
     * - Given: an upload waiting for its bind, and one checking its parts whose ListParts has timed out once, so it
     *   waits for its backoff
     * - When:
     *    - each is resumed
     * - Then:
     *    - neither asks for anything; the second still waits for its backoff, its check's budget counting the timeout
     */
    @Test
    fun `a resume of an upload that isn't paused asks for nothing while it reattaches`() = machineTest {
        // Given
        val waiting = rebuilt()
        val checking = rebuilt().apply {
            give(bound)
            answer(timeout)
        }

        // When
        val waitingResumed = waiting.give(resume)
        val checkingResumed = checking.give(resume)

        // Then
        describe(waitingResumed).shouldBeEmpty()
        waiting.phaseName shouldBe "reattaching"
        describe(checkingResumed).shouldBeEmpty()
        checking.phaseName shouldBe "reconciling backoff"
        checking.view.controlBudgets[CHECK] shouldBe RetryBudget(transient = 1)
    }

    /**
     * A cancel while waiting for the bind aborts the upload at once, and one while checking its parts too, with the
     * ListParts in flight cancelled; one while confirming lets HeadObject decide, as a Complete decides a cancel while
     * completing, a HeadObject the policy retries sent once more, whose failure then ends it cancelled (Swift's
     * testACancelInTheReattachPhases; PR 24's rule, departure 1).
     *
     * - Given: an upload waiting for its bind, one checking its parts, and four confirming
     * - When:
     *    - each is cancelled; the confirming ones' HeadObject finds the object the upload made, another object, fails
     *      with a 403, or fails with a 500, after which Due sends one more, which fails with a 500 too
     * - Then:
     *    - the first two save themselves cancelled and finish with the abort of `mpu-1`, the second cancelling its
     *      ListParts; the cancel asks the confirming ones for nothing; the first then completes, and the others finish
     *      cancelled, none of them with an abort
     */
    @Test
    fun `a cancel in the reattach phases`() = machineTest {
        // Given
        val waiting = rebuilt()
        val checking = rebuilt().apply { give(bound) }
        val made = confirming()
        val other = confirming()
        val refused = confirming()
        val retried = confirming()

        // When
        val waitingCancel = waiting.give(cancel)
        val checkingCancel = checking.give(cancel)
        val confirmingCancels = listOf(made, other, refused, retried).map { describe(it.give(cancel)) }
        val cancelledPhase = made.phaseName
        val completed = made.answer(headed())
        val otherEnd = other.answer(headed(eTag = "\"abc-13\""))
        val refusedEnd = refused.answer(accessDenied)
        val backoff = retried.answer(failed(500, "InternalError"))
        val oneMore = retried.give(TransferEvent.Due, at = 1.0)
        val retriedEnd = retried.answer(failed(500, "InternalError"), at = 1.0)

        // Then
        describe(waitingCancel) shouldBe listOf("persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")
        describe(checkingCancel) shouldBe
            listOf("cancel 0.1", "persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")
        confirmingCancels shouldBe List(4) { emptyList() }
        cancelledPhase shouldBe "confirming cancelled"
        describe(completed) shouldBe listOf("persist completed TERMINAL", "finish completed")
        listOf(otherEnd, refusedEnd, retriedEnd).forEach { actions ->
            describe(actions) shouldBe listOf("persist cancelled TERMINAL", "finish cancelled")
        }
        describe(backoff).shouldBeEmpty()
        describe(oneMore) shouldBe listOf("head object")
    }

    // MARK: Startup cleanup

    /**
     * Startup cleanup's Fail ends a rebuilt upload as a cancel would, with its error: at once while it waits for its
     * bind, with the abort of an upload it has; while it checks its parts, once S3 lists them without every part;
     * once the Create comes back, while it creates; and not while HeadObject or the Complete decides (Swift's
     * testFailEndsARebuiltUploadAsACancelWould).
     *
     * - Given: an upload waiting for its bind with `mpu-1`, one with no upload ID, one checking its parts, one creating
     *   its upload, one waiting for HeadObject, and one completing
     * - When:
     *    - each is given Fail with a missing file; then S3 lists no part for the checking one, and the Create,
     *      HeadObject and the Complete come back
     * - Then:
     *    - the first two save themselves failed and finish, the first with the abort of `mpu-1`; the checking one asks
     *      for nothing until S3's parts are listed, then saves itself failed and finishes with the abort; the creating
     *      one saves itself failed, then finishes with the abort of the upload the Create made; the last two ask for
     *      nothing, and end as HeadObject and the Complete decide
     */
    @Test
    fun `cleanup's Fail ends a rebuilt upload as a cancel would`() = machineTest {
        // Given
        val unbound = rebuilt()
        val noUpload = rebuilt(record(uploadId = null))
        val checking = rebuilt().apply { give(bound) }
        val creating = rebuilt(record(uploadId = null)).apply { give(bound) }
        val heading = confirming()
        val completing = rebuilt(*Array(3) { part(it + 1, "\"etag-${it + 1}\"") }).apply {
            give(bound)
            answer(listed(*etags(1, 2, 3)))
            give(TransferEvent.Inspected(identity))
        }
        val completingPhase = completing.phaseName

        // When / Then
        describe(unbound.give(missing)) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish local_file")
        describe(noUpload.give(missing)) shouldBe listOf("persist failed TERMINAL", "finish local_file")
        describe(checking.give(missing)).shouldBeEmpty()
        describe(checking.answer(listed())) shouldBe
            listOf("persist failed TERMINAL", "abort mpu-1", "finish local_file")
        describe(creating.give(missing)) shouldBe listOf("persist failed TERMINAL")
        describe(creating.answer(AttemptOutcome.Created("mpu-2"))) shouldBe
            listOf("persist failed TERMINAL", "abort mpu-2", "finish local_file")
        describe(heading.give(missing)).shouldBeEmpty()
        describe(heading.answer(failed(404))) shouldBe listOf("persist failed TERMINAL", "finish not_found")
        completingPhase shouldBe "completing"
        describe(completing.give(missing)).shouldBeEmpty()
        describe(completing.answer(AttemptOutcome.Completed(CompleteOutcome("\"etag-mpu\"", null)))) shouldBe
            listOf("persist completed TERMINAL", "finish completed")
    }

    /**
     * Startup cleanup's Fail leaves a rebuilt upload whose Complete waits to be sent again as it leaves one whose
     * Complete is in flight: S3 has every part, so the Complete decides (Swift's
     * testFailLeavesAnUploadWhoseCompleteWaitsToBeSentAgain).
     *
     * - Given: a rebuilt upload with every part stored, whose ListParts listed them and whose file was found
     *   unchanged, and whose Complete then got no response, so it waits to send it again
     * - When:
     *    - it is given Fail with a missing file, then Due at the backoff's end, and the Complete succeeds
     * - Then:
     *    - Fail asks for nothing and leaves it waiting; Due sends the Complete again, naming the three parts, which
     *      completes the upload
     */
    @Test
    fun `cleanup's Fail leaves a rebuilt upload whose Complete waits to be sent again`() = machineTest {
        // Given
        val machine = rebuilt(*Array(3) { part(it + 1, "\"etag-${it + 1}\"") }).apply {
            give(bound)
            answer(listed(*etags(1, 2, 3)))
            give(TransferEvent.Inspected(identity))
            answer(AttemptOutcome.Failed(SocketTimeoutException("no response")))
        }
        val retryAt = checkNotNull(onPump { machine.deadline }) / 1e9

        // When / Then
        machine.phaseName shouldBe "completing backoff"
        describe(machine.give(missing)).shouldBeEmpty()
        machine.phaseName shouldBe "completing backoff"
        describe(machine.give(TransferEvent.Due, at = retryAt)) shouldBe listOf("complete 1,2,3")
        describe(machine.answer(AttemptOutcome.Completed(CompleteOutcome("\"etag-mpu\"", null)), at = retryAt)) shouldBe
            listOf("persist completed TERMINAL", "finish completed")
    }

    /**
     * While a rebuilt upload checks its parts, startup cleanup's Fail waits for S3's answer, which decides: the upload
     * completes if S3 has every part, or, if ListParts fails otherwise, every part's ETag is stored, with no check of
     * the file it may not have; HeadObject decides if S3 has no such upload; and otherwise the upload ends with the
     * error, paused or not, with its abort (Swift's testFailWhileCheckingWaitsForS3sAnswer, d5befa530).
     *
     * - Given: five bound uploads checking their parts: one with parts 1 and 2 stored, one with every part's hex ETag
     *   stored, one with part 1 stored, one saved paused with part 1 stored, and one with all three parts stored
     * - When:
     *    - each is given Fail with a missing file; then S3 lists all three parts for the first, has no such upload for
     *      the second, whose object HeadObject finds made by the upload, lists part 1 alone for the third, and refuses
     *      the fourth's and the fifth's ListParts with its 403
     * - Then:
     *    - Fail asks for nothing; the first saves part 3 and completes the upload with all three parts; the second asks
     *      for the object's headers, then completes; the third and fourth save themselves failed and finish with
     *      `localFile` and the abort of `mpu-1`; the fifth completes with its three stored parts
     */
    @Test
    fun `cleanup's Fail while checking waits for S3's answer`() = machineTest {
        // Given
        val complete = rebuilt(part(1, "\"etag-1\""), part(2, "\"etag-2\""))
        val gone = rebuilt(*Array(3) { part(it + 1, hexETag(it + 1)) })
        val lacking = rebuilt(part(1, "\"etag-1\""))
        val paused = rebuilt(record(status = TransferStatus.PAUSED), listOf(part(1, "\"etag-1\"")))
        val stored = rebuilt(*Array(3) { part(it + 1, "\"etag-${it + 1}\"") })
        val machines = listOf(complete, gone, lacking, paused, stored)
        machines.forEach { it.give(bound) }

        // When
        val failing = machines.map { describe(it.give(missing)) }
        val everyPart = complete.answer(listed(*etags(1, 2, 3)))
        val confirming = gone.answer(noSuchUpload)
        val confirmed = gone.answer(headed())
        val lackingEnd = lacking.answer(listed(*etags(1)))
        val pausedEnd = paused.answer(accessDenied)
        val storedEnd = stored.answer(accessDenied)

        // Then
        failing shouldBe List(5) { emptyList() }
        describe(everyPart) shouldBe listOf("persist part 3", "complete 1,2,3")
        describe(confirming) shouldBe listOf("head object")
        describe(confirmed) shouldBe listOf("persist completed TERMINAL", "finish completed")
        listOf(lackingEnd, pausedEnd).forEach { actions ->
            describe(actions) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish local_file")
        }
        describe(storedEnd) shouldBe listOf("complete 1,2,3")
    }

    /**
     * Once startup cleanup has failed a rebuilt upload, a ListParts that keeps failing for a reason that may pass is
     * sent again only within its budget: a spent budget ends the upload with the cleanup's error, as a refusal would,
     * instead of sending ListParts every 10 to 20 s, since the parts S3 lacks can't be sent without the file (Swift's
     * testFailWhileCheckingEndsTheUploadOnceListPartsSpendsItsBudget, d9c01a2a2).
     *
     * - Given: a bound upload with parts 1 and 2 of three stored, whose ListParts has timed out 1 + 3 times, each
     *   followed by Due at its deadline, so its budget is spent
     * - When:
     *    - it is given Fail with a missing file, and ListParts then times out again
     * - Then:
     *    - the last wait before Fail is 15 s, past the budget; Fail asks for nothing; the timeout saves the upload
     *      failed, aborts `mpu-1` and finishes with `localFile`
     */
    @Test
    fun `cleanup's Fail while checking ends the upload once ListParts spends its budget`() = machineTest {
        // Given
        val machine = rebuilt(part(1, "\"etag-1\""), part(2, "\"etag-2\"")).apply { give(bound) }
        var now = 0L
        val waits = List(RetryPolicy.TRANSIENT_RETRIES + 1) {
            machine.answer(timeout, at = now / 1e9)
            val deadline = checkNotNull(onPump { machine.deadline })
            val wait = deadline - now
            now = deadline
            machine.give(TransferEvent.Due, at = now / 1e9)
            wait
        }

        // When
        val failing = machine.give(missing, at = now / 1e9)
        val ended = machine.answer(timeout, at = now / 1e9)

        // Then
        waits.last() shouldBe nanos(15.0)
        describe(failing).shouldBeEmpty()
        describe(ended) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish local_file")
    }

    /**
     * Once startup cleanup has failed a rebuilt upload while it checks its parts, S3's NoSuchUpload still goes to
     * HeadObject, and S3's error then replaces cleanup's, as Swift's listPartsFailed has it: with no object of the
     * upload's, the upload fails with not found, S3's NoSuchUpload, and nothing is aborted.
     *
     * - Given: a bound upload with every part's hex ETag stored, checking its parts
     * - When:
     *    - it is given Fail with a missing file; S3 then answers its ListParts with NoSuchUpload, and its HeadObject
     *      with a 404
     * - Then:
     *    - Fail asks for nothing, and NoSuchUpload for the object's headers; the 404 saves it failed and finishes it
     *      with not found, S3's NoSuchUpload, not cleanup's error, with no abort
     */
    @Test
    fun `cleanup's Fail while checking gives way to S3's NoSuchUpload`() = machineTest {
        // Given
        val machine = rebuilt(*Array(3) { part(it + 1, hexETag(it + 1)) }).apply { give(bound) }

        // When
        val failing = machine.give(missing)
        val confirming = machine.answer(noSuchUpload)
        val ended = machine.answer(failed(404))

        // Then
        describe(failing).shouldBeEmpty()
        describe(confirming) shouldBe listOf("head object")
        describe(ended) shouldBe listOf("persist failed TERMINAL", "finish not_found")
        finishedError(ended).shouldBeInstanceOf<AmplifyS3NotFoundException>().s3ErrorCode shouldBe "NoSuchUpload"
        (failing + confirming + ended).filterIsInstance<TransferAction.AbortUpload>().shouldBeEmpty()
    }

    // MARK: The file and the stall timeout

    /**
     * A rebuilt upload checks its file, by the engine inspector's identity rule, before each part S3 lacks and before
     * the Complete, as an upload this launch started does: no inspection survives its process, so the first part asks
     * again (PR 25's notes). A changed or missing file ends the upload with its abort.
     *
     * - Given: four bound uploads: two with part 1 stored, whose check finds it, and two with every part stored,
     *   whose check finds them all
     * - When:
     *    - the first's file is found with another modification time, the second's is missing, the third's has another
     *      size, and the fourth's is unchanged
     * - Then:
     *    - each check asks to inspect the file; the first three save themselves failed and finish with `localFile`
     *      and the abort of `mpu-1`, each with its file's error; the fourth sends the Complete
     */
    @Test
    fun `a rebuilt upload checks its file before each part and before the Complete`() = machineTest {
        // Given
        val beforePart = { rebuilt(part(1, "\"etag-1\"")).apply { give(bound) } }
        val beforeComplete = { rebuilt(*Array(3) { part(it + 1, "\"etag-${it + 1}\"") }).apply { give(bound) } }
        val changed = beforePart()
        val gone = beforePart()
        val grown = beforeComplete()
        val same = beforeComplete()
        val checks = listOf(
            changed.answer(listed(*etags(1))),
            gone.answer(listed(*etags(1))),
            grown.answer(listed(*etags(1, 2, 3))),
            same.answer(listed(*etags(1, 2, 3)))
        )

        // When
        val changedEnd = changed.give(TransferEvent.Inspected(identity.copy(mtimeNs = identity.mtimeNs + 1)))
        val goneEnd = gone.give(TransferEvent.InspectFailed(UploadSourceErrors.missing()))
        val grownEnd = grown.give(TransferEvent.Inspected(identity.copy(size = size + 1)))
        val sameEnd = same.give(TransferEvent.Inspected(identity))

        // Then
        checks.map(::describe) shouldBe List(4) { listOf("inspect") }
        listOf(changedEnd to "changed", goneEnd to "is missing", grownEnd to "changed").forEach { (actions, text) ->
            describe(actions) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish local_file")
            checkNotNull(finishedError(actions)?.message) shouldBe when (text) {
                "changed" -> UploadSourceErrors.changed().message
                else -> UploadSourceErrors.missing().message
            }
        }
        describe(sameEnd) shouldBe listOf("complete 1,2,3")
    }

    /**
     * A rebuilt upload takes its record's stall timeout, disabled included, else its bound client's, and keeps the
     * first it takes; the records it writes keep only its own, none for one that inherits (D15, Swift's
     * testARebuiltUploadTakesItsContextsStallWatchdog, whose upload's own isn't saved).
     *
     * - Given: uploads with part 1 stored, saved without a stall timeout, with 90 s, and disabled
     * - When:
     *    - each is bound to a client whose stall timeout is 30 s, and the first bound again to one of 60 s; each's
     *      check finds part 1, its file is found unchanged, and its slot for part 2 comes at 5 s
     * - Then:
     *    - the first's part is watched, its window opening at 25 s, the second's at 85 s, and the third's not at all;
     *      the restart's records keep no timeout, 90 s and disabled
     */
    @Test
    fun `a rebuilt upload takes its record's stall timeout, else its bound client's`() = machineTest {
        // Given
        val stored = listOf(part(1, "\"etag-1\""))
        val inherits = rebuilt(record(), stored)
        val own = rebuilt(record(stallTimeout = S3StallTimeout.Interval(90.seconds)), stored)
        val disabled = rebuilt(record(stallTimeout = S3StallTimeout.Disabled), stored)
        val client = TransferEvent.Bound(contextWith(S3StallTimeout.Interval(30.seconds)))

        // When
        val restarts = listOf(inherits, own, disabled).map { records(it.give(client)).single().stallTimeout }
        inherits.give(TransferEvent.Bound(contextWith(S3StallTimeout.Interval(60.seconds))))
        val deadlines = listOf(inherits, own, disabled).map { machine ->
            machine.answer(listed(*etags(1)))
            machine.give(TransferEvent.Inspected(identity))
            machine.give(TransferEvent.SlotGranted(tag(2)), at = 5.0)
            onPump { machine.deadline }
        }

        // Then
        restarts shouldBe listOf(null, S3StallTimeout.Interval(90.seconds), S3StallTimeout.Disabled)
        deadlines shouldBe listOf(nanos(25.0), nanos(85.0), null)
    }

    /**
     * A rebuilt upload's copy shares nothing with it and answers as it would, so a what-if question changes nothing
     * (§5.14): not the stall timeout a copy made before its bind is still to take, nor the check's budget, nor the
     * record's paused state, nor its part's NoSuchUpload, which a rebuilt upload confirms.
     *
     * - Given: a rebuilt upload with part 1 stored and its copy before its bind, and a rebuilt paused one's copy
     * - When:
     *    - the upload is bound to a client of 30 s and its ListParts times out; the copy is bound to one of 60 s, its
     *      check finds part 1, its slot for part 2 comes at 5 s, and part 2 then gets S3's NoSuchUpload; the paused
     *      one's copy is bound
     * - Then:
     *    - the upload's check budget counts the timeout and the copy's none; the copy's part is watched, its window
     *      opening at 55 s, and its NoSuchUpload asks for HeadObject; the paused copy writes nothing at its bind
     */
    @Test
    fun `a rebuilt upload's copy shares nothing with it`() = machineTest {
        // Given
        val machine = rebuilt(part(1, "\"etag-1\""))
        val copy = onPump { machine.deepCopy() } as MultipartUploadMachine
        val pausedCopy = onPump { rebuilt(record(status = TransferStatus.PAUSED)).deepCopy() } as MultipartUploadMachine

        // When
        machine.give(TransferEvent.Bound(contextWith(S3StallTimeout.Interval(30.seconds))))
        machine.answer(timeout)
        copy.give(TransferEvent.Bound(contextWith(S3StallTimeout.Interval(60.seconds))))
        copy.answer(listed(*etags(1)))
        copy.give(TransferEvent.Inspected(identity))
        copy.give(TransferEvent.SlotGranted(tag(2)), at = 5.0)
        val watched = onPump { copy.deadline }
        val gone = copy.give(ended(tag(2), noSuchUpload), at = 6.0)
        val pausedBind = pausedCopy.give(bound)

        // Then
        machine.view.controlBudgets[CHECK] shouldBe RetryBudget(transient = 1)
        copy.view.controlBudgets[CHECK] shouldBe RetryBudget()
        watched shouldBe nanos(55.0)
        describe(gone) shouldBe listOf("head object")
        describe(pausedBind) shouldBe listOf("list parts")
    }

    /**
     * The check's ListParts retries on a budget of its own, apart from the InvalidPart relist's, which a resume of a
     * paused check refills (D42); waiting for its bind or checking its parts, the gate's changes ask for nothing, and a
     * block's cut sends the ListParts again at once, its budget untouched.
     *
     * - Given: a bound upload with every part stored
     * - When:
     *    - the gate changes in every way; its ListParts is cut short by a block, then fails with a 500; it is paused
     *      and resumed, and its ListParts, sent again at 0.25 s, fails with a 500 again
     * - Then:
     *    - the gate's changes ask for nothing; the cut asks for ListParts at once; the check's budget counts the 500,
     *      the relist's nothing; the resume refills it, so the second failure counts once
     */
    @Test
    fun `the check's ListParts has a budget of its own, which a resume refills`() = machineTest {
        // Given
        val unbound = rebuilt()
        val machine = rebuilt(*Array(3) { part(it + 1, "\"etag-${it + 1}\"") }).apply { give(bound) }

        // When
        val gate = GateChange.entries.flatMap { change ->
            listOf(unbound, machine).map { describe(it.give(TransferEvent.GateChanged(change))) }
        }
        val cut = machine.answer(AttemptOutcome.Failed(AttemptInterruption.blocked()), countable = false)
        machine.answer(failed(500, "InternalError"))
        val spent = machine.view.controlBudgets
        machine.give(pause)
        machine.give(resume)
        val refilled = machine.view.controlBudgets[CHECK]
        machine.give(TransferEvent.Due, at = 0.25)
        machine.answer(failed(500, "InternalError"), at = 0.25)

        // Then
        gate shouldBe List(2 * GateChange.entries.size) { emptyList() }
        describe(cut) shouldBe listOf("list parts")
        spent[CHECK] shouldBe RetryBudget(transient = 1)
        spent[RELIST] shouldBe RetryBudget()
        refilled shouldBe RetryBudget()
        machine.view.controlBudgets[CHECK] shouldBe RetryBudget(transient = 1)
    }

    private companion object {
        // The index of the InvalidPart relist's budget, and the check's, in the view's control budgets.
        const val RELIST = 2
        const val CHECK = 4
    }
}
