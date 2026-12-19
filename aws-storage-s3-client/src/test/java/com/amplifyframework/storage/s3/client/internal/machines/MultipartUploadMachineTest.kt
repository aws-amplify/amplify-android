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

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.StoredSse
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompleteOutcome
import com.amplifyframework.storage.s3.client.internal.transport.CompleteRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompletedPart
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListPartsRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.TransportErrors
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import com.amplifyframework.storage.s3.client.support.MultipartFixture.KEY
import com.amplifyframework.storage.s3.client.support.MultipartFixture.MIB
import com.amplifyframework.storage.s3.client.support.MultipartFixture.PART_SIZE
import com.amplifyframework.storage.s3.client.support.MultipartFixture.START_MS
import com.amplifyframework.storage.s3.client.support.MultipartFixture.UPLOAD_ID
import com.amplifyframework.storage.s3.client.support.MultipartFixture.at
import com.amplifyframework.storage.s3.client.support.MultipartFixture.eTag
import com.amplifyframework.storage.s3.client.support.MultipartFixture.hexETag
import com.amplifyframework.storage.s3.client.support.MultipartFixture.id
import com.amplifyframework.storage.s3.client.support.MultipartFixture.identity
import com.amplifyframework.storage.s3.client.support.MultipartFixture.local
import com.amplifyframework.storage.s3.client.support.MultipartFixture.machine
import com.amplifyframework.storage.s3.client.support.MultipartFixture.multipartETag
import com.amplifyframework.storage.s3.client.support.MultipartFixture.nanos
import com.amplifyframework.storage.s3.client.support.MultipartFixture.scope
import com.amplifyframework.storage.s3.client.support.MultipartFixture.tag
import com.amplifyframework.storage.s3.client.support.MultipartFixture.target
import com.amplifyframework.storage.s3.client.support.answer
import com.amplifyframework.storage.s3.client.support.completedItem
import com.amplifyframework.storage.s3.client.support.create
import com.amplifyframework.storage.s3.client.support.describe
import com.amplifyframework.storage.s3.client.support.ended
import com.amplifyframework.storage.s3.client.support.failed
import com.amplifyframework.storage.s3.client.support.finishedError
import com.amplifyframework.storage.s3.client.support.give
import com.amplifyframework.storage.s3.client.support.machineTest
import com.amplifyframework.storage.s3.client.support.phaseName
import com.amplifyframework.storage.s3.client.support.records
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.startPart
import com.amplifyframework.storage.s3.client.support.upload
import com.amplifyframework.storage.s3.client.support.uploadEveryPart
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import org.junit.Test

/**
 * The multipart upload machine on its own (§5.14): what it asks of its coordinator for the Create, its parts, the
 * Complete and what decides it, given events in orders a coordinator test can't fix, with the engine's retry policy at
 * a jitter of one half. Swift's `MultipartUploadMachineTests` by name where the logic ports; part copies and presigns
 * don't (no copies, D47; no presigns, D41).
 */
class MultipartUploadMachineTest {
    private val pause = TransferEvent.Command(TransferCommand.PAUSE)
    private val resume = TransferEvent.Command(TransferCommand.RESUME)
    private val cancel = TransferEvent.Command(TransferCommand.CANCEL)
    private val resolved = TransferEvent.Resolved(KEY)
    private val savedUploadId = TransferEvent.Saved(WriteReason.UPLOAD_ID)
    private val created = AttemptOutcome.Created(UPLOAD_ID)
    private val internalError = failed(500, "InternalError")
    private val noResponse = AttemptOutcome.Failed(IOException("Connection reset"))

    // An attempt cancelled from outside, as the coordinator reports one it didn't cause (§5.5).
    private val outside = AttemptOutcome.Failed(ForeignCancellation(null))

    // The Create

    @Test
    fun `an upload resolves its key, then creates the upload`() = machineTest {
        // Given: an upload of 20 parts of 5 MiB and one of 512 bytes, with metadata and SSE-KMS with a key
        val kms = S3ServerSideEncryption.awsKms("key-1")
        val machine = machine(parts = 21, lastPart = 512, metadata = mapOf("camera" to "X100"), sse = kms)

        // When: it starts, its key resolves, and the Create returns
        val started = machine.give(TransferEvent.Start)
        val resolving = machine.give(resolved)
        val creating = machine.answer(created)

        // Then: it resolves the path, writes its first record and creates the upload with the content type, the
        // metadata and the encryption, then writes the upload ID, confirmed; its 21 parts are pending, and it asks for
        // no slot until that write is done (§5.22), waiting at 0 of the file's bytes
        describe(started) shouldBe listOf("resolve key")
        describe(resolving) shouldBe listOf("persist waiting KEY_RESOLVED", "create")
        val create = resolving.last().shouldBeInstanceOf<TransferAction.StartAttempt>()
        create.tag shouldBe tag(0, 1)
        create.request shouldBe
            AttemptRequest.Create(CreateRequest(target, "video/quicktime", mapOf("camera" to "X100"), kms))
        records(resolving).single().uploadId.shouldBeNull()
        describe(creating) shouldBe listOf("persist waiting UPLOAD_ID confirmed")
        records(creating).single().uploadId shouldBe UPLOAD_ID
        machine.parts.count shouldBe 21
        machine.parts.all.forEach { withClue(it.number) { it.state shouldBe PartState.Pending } }
        machine.want.shouldBeNull()
        machine.deadline.shouldBeNull()
        machine.progress shouldBe S3TransferProgress(0, 20 * PART_SIZE + 512, S3TransferState.WAITING)
    }

    @Test
    fun `parts start only once the upload ID's write is done`() = machineTest {
        // Given: three uploads whose Create returned, the upload ID's write not yet done
        val running = machine(parts = 2)
        running.give(TransferEvent.Start, resolved)
        running.answer(created)
        val paused = running.deepCopy() as MultipartUploadMachine
        val early = running.deepCopy() as MultipartUploadMachine

        // When: the first's write is done; the second is paused, its write is done, then it is resumed; the third is
        // due, paused and resumed, and only then is its write done
        val saved = running.give(savedUploadId)
        val pausedActions = paused.give(pause)
        val savedWhilePaused = paused.give(savedUploadId)
        val resumed = paused.give(resume)
        val earlyDue = early.give(TransferEvent.Due)
        early.give(pause)
        val earlyResumed = early.give(resume)
        val earlySaved = early.give(savedUploadId)

        // Then: no upload asks for a slot before its write is done (§5.22): the first asks for part 1's once it is;
        // the second asks for none while paused, and for part 1's once resumed; the third for none until its write
        describe(saved) shouldBe listOf("want 1.1")
        describe(pausedActions) shouldBe listOf("persist paused PAUSED")
        describe(savedWhilePaused).shouldBeEmpty()
        describe(resumed) shouldBe listOf("persist waiting RESUMED", "want 1.1")
        describe(earlyDue).shouldBeEmpty()
        describe(earlyResumed) shouldBe listOf("persist waiting RESUMED")
        describe(earlySaved) shouldBe listOf("want 1.1")
    }

    @Test
    fun `a cancel while creating aborts the upload the Create makes`() = machineTest {
        // Given: two uploads whose Creates are in flight
        val aborted = machine()
        aborted.give(TransferEvent.Start, resolved)
        val refused = aborted.deepCopy() as MultipartUploadMachine

        // When: each is cancelled; the first's Create returns mpu-1, and the second's fails
        val cancels = listOf(aborted.give(cancel), refused.give(cancel))
        val waiting = aborted.progress
        val awaited = aborted.deadline
        val createdActions = aborted.answer(created)
        val failedActions = refused.answer(internalError)

        // Then: each cancel writes its cancelled record at once, with no upload ID, and waits for the Create (T8); the
        // first writes it again with mpu-1, whose abort it owes, so a relaunch would abort it, then aborts mpu-1 and
        // finishes cancelled; the second writes it again with no upload ID, and finishes with nothing to abort and no
        // Create retried
        cancels.forEach { actions ->
            describe(actions) shouldBe listOf("persist cancelled TERMINAL")
            val record = records(actions).single()
            record.uploadId.shouldBeNull()
            record.lastError?.case shouldBe StoredError.CANCELLED
        }
        waiting.state shouldBe S3TransferState.WAITING
        awaited.shouldBeNull()
        describe(createdActions) shouldBe listOf("persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")
        val record = records(createdActions).single()
        record.uploadId shouldBe UPLOAD_ID
        record.owesAbort.shouldBeTrue()
        createdActions[1].shouldBeInstanceOf<TransferAction.AbortUpload>().request shouldBe
            AbortRequest(target, UPLOAD_ID)
        describe(failedActions) shouldBe listOf("persist cancelled TERMINAL", "finish cancelled")
        records(failedActions).single().owesAbort.shouldBeFalse()
    }

    // Parts

    @Test
    fun `a part starts only with a slot`() = machineTest {
        // Given: an upload of two parts of 5 MiB and one of 1 MiB, created: it wants a slot for part 1
        val machine = machine(parts = 3, lastPart = MIB)
        describe(machine.create()) shouldBe listOf("want 1.1")

        // When / Then: each grant sends its part, each from where the one before ends, and asks for the next part's
        // slot, one want at a time (D45); after the third it wants none
        listOf(Triple(1, 0L, PART_SIZE), Triple(2, PART_SIZE, PART_SIZE), Triple(3, 2 * PART_SIZE, MIB))
            .forEach { (part, offset, size) ->
                val actions = machine.startPart(part)
                describe(actions) shouldBe listOfNotNull("send $part.1", "want ${part + 1}.1".takeIf { part < 3 })
                val send = actions.first().shouldBeInstanceOf<TransferAction.StartAttempt>()
                val request = send.request.shouldBeInstanceOf<AttemptRequest.UploadPart>()
                request.request shouldBe PartRequest(target, UPLOAD_ID, part, size)
                val body = request.body.shouldBeInstanceOf<UploadBody.FileRegion>()
                Triple(body.file, body.start, body.endInclusive) shouldBe Triple(local, offset, offset + size - 1)
            }
        machine.want.shouldBeNull()
        machine.progress.state shouldBe S3TransferState.IN_PROGRESS
    }

    @Test
    fun `a part is sent as a region of its source, and uploadData's bytes as one of its array`() = machineTest {
        // Given: an accelerated upload of a file in two parts, and uploadData's 10 MiB and 3 bytes kept in memory
        val file = machine(parts = 2, accelerate = true)
        val data = ByteArray((2 * PART_SIZE + 3).toInt())
        val memory =
            machine(size = data.size.toLong(), source = PartSource.OfBytes(data), kind = TransferKind.UPLOAD_DATA)

        // When: each is created, and its parts' slots granted
        val fileCreate = file.give(TransferEvent.Start, resolved)
        file.answer(created)
        file.give(savedUploadId)
        val fileParts = (1..2).map { file.startPart(it).first() }
        memory.create()
        val memoryParts = (1..3).map { memory.startPart(it).first() }
        val memoryRecord = records(memory.give(pause)).single()

        // Then: the file's parts are regions of the file read in place, accelerated as its Create is stated, which the
        // transport ignores for control requests (D33); the array's parts are regions of the array, never copies, and
        // its record names no file
        val accelerated = ObjectTarget(scope, KEY, accelerate = true)
        fileCreate.last().shouldBeInstanceOf<TransferAction.StartAttempt>().request
            .shouldBeInstanceOf<AttemptRequest.Create>().request.target shouldBe accelerated
        fileParts.forEachIndexed { index, action ->
            val request = action.shouldBeInstanceOf<TransferAction.StartAttempt>().request
                .shouldBeInstanceOf<AttemptRequest.UploadPart>()
            request.request.target shouldBe accelerated
            request.body.shouldBeInstanceOf<UploadBody.FileRegion>().start shouldBe index * PART_SIZE
        }
        memoryParts.map { action ->
            val body = action.shouldBeInstanceOf<TransferAction.StartAttempt>().request
                .shouldBeInstanceOf<AttemptRequest.UploadPart>().body.shouldBeInstanceOf<UploadBody.Bytes>()
            (body.data === data) shouldBe true
            body.offset to body.size
        } shouldBe listOf(0 to PART_SIZE.toInt(), PART_SIZE.toInt() to PART_SIZE.toInt(), 2 * PART_SIZE.toInt() to 3)
        memoryRecord.kind shouldBe TransferKind.UPLOAD_DATA
        memoryRecord.localPath.shouldBeNull()
        memoryRecord.sourceSize.shouldBeNull()
        memoryRecord.totalBytes shouldBe data.size.toLong()
    }

    @Test
    fun `complete names every part by number in order`() = machineTest {
        // Given: an upload of three parts, all running
        val machine = machine(parts = 3)
        machine.create()
        (1..3).forEach { machine.startPart(it) }

        // When: S3 takes part 3, then part 1, then part 2
        val third = machine.upload(3)
        val first = machine.upload(1)
        val last = machine.upload(2)

        // Then: each writes its part's record; the last also completes parts 1, 2 and 3 of mpu-1, each with its ETag,
        // and the upload is completing, in progress, with every byte counted
        describe(third) shouldBe listOf("persist part 3")
        third.single().shouldBeInstanceOf<TransferAction.PersistPart>().part shouldBe
            PartRecord(id, 3, PART_SIZE, eTag(3), updatedAtMs = 0)
        describe(first) shouldBe listOf("persist part 1")
        describe(last) shouldBe listOf("persist part 2", "complete 1,2,3")
        val complete = last.last().shouldBeInstanceOf<TransferAction.StartAttempt>()
        complete.tag shouldBe tag(0, 2)
        complete.request shouldBe AttemptRequest.Complete(
            CompleteRequest(target, UPLOAD_ID, (1..3).map { CompletedPart(it, eTag(it)) })
        )
        machine.phaseName shouldBe "completing"
        machine.progress shouldBe S3TransferProgress(3 * PART_SIZE, 3 * PART_SIZE, S3TransferState.IN_PROGRESS)
    }

    @Test
    fun `the result comes from the Complete and the request`() = machineTest {
        // Given: an upload of a 5 MiB part and a 1 MiB one as video/quicktime, completing, with metadata the transport
        // sends otherwise (PR 19): a value outside ASCII, a padded one, and names that differ only in case
        val metadata = mapOf("camera" to "X100", "Camera" to " padded ", "city" to "Zürich")
        val machine = machine(parts = 2, lastPart = MIB, metadata = metadata)
        val resolving = machine.give(TransferEvent.Start, resolved)
        machine.answer(created)
        machine.give(savedUploadId)
        machine.uploadEveryPart()

        // When: the Complete returns "etag-object-2" and version-1
        val actions = machine.answer(AttemptOutcome.Completed(CompleteOutcome("\"etag-object-2\"", "version-1")))

        // Then: it writes a completed record with the result's fields and finishes with the item: the key, the file's
        // size, that ETag and version ID, the content type and the metadata, and no date; no abort. The Create, the
        // records and the item keep the metadata as given, as Swift's do; only the transport encodes it
        describe(actions) shouldBe listOf("persist completed TERMINAL", "finish completed")
        val item = S3Item(
            path = KEY,
            size = 6 * MIB,
            eTag = "\"etag-object-2\"",
            contentType = "video/quicktime",
            metadata = metadata,
            versionId = "version-1"
        )
        val outcome = actions.last().shouldBeInstanceOf<TransferAction.Finish>().outcome
        outcome.shouldBeInstanceOf<Result.Success<TransferValue>>().data shouldBe
            TransferValue.Upload(S3UploadResult(item))
        val record = records(actions).single()
        listOf(record.resultETag, record.resultVersionId, record.resultContentType) shouldBe
            listOf("\"etag-object-2\"", "version-1", "video/quicktime")
        record.resultSize shouldBe 6 * MIB
        record.resultMetadata shouldBe metadata
        record.owesAbort.shouldBeFalse()
        machine.progress shouldBe S3TransferProgress(6 * MIB, 6 * MIB, S3TransferState.COMPLETED)
        val create = resolving.last().shouldBeInstanceOf<TransferAction.StartAttempt>().request
        create.shouldBeInstanceOf<AttemptRequest.Create>().request.metadata shouldBe metadata
        (records(resolving) + record).forEach { it.metadata shouldBe metadata }
    }

    @Test
    fun `an empty file is uploaded as one empty part`() = machineTest {
        // Given: an upload of a file of 0 bytes, created
        val machine = machine(size = 0)
        machine.create()
        machine.parts.count shouldBe 1

        // When: its one part is sent and taken, and the Complete returns
        val sent = machine.startPart(1)
        val taken = machine.upload(1)
        val finished = machine.answer(AttemptOutcome.Completed(CompleteOutcome("\"etag-object-1\"", null)))

        // Then: the part is the file's 0 bytes at 0, the Complete names part 1, and the item has size 0
        val body = sent.single().shouldBeInstanceOf<TransferAction.StartAttempt>().request
            .shouldBeInstanceOf<AttemptRequest.UploadPart>().body
        body.length shouldBe 0
        describe(taken) shouldBe listOf("persist part 1", "complete 1")
        completedItem(finished)?.size shouldBe 0
        machine.progress shouldBe S3TransferProgress(0, 0, S3TransferState.COMPLETED)
    }

    @Test
    fun `a file too large fails as it starts`() = machineTest {
        // Given: an upload of 10,000 × 5 GiB and one byte, which no plan holds
        val machine = machine(size = 10_000 * PartPlan.MAXIMUM_PART_SIZE + 1)
        machine.parts.plan.shouldBeNull()

        // When
        val actions = machine.give(TransferEvent.Start)

        // Then: it fails with validation before its key resolves, asking for nothing else (§4.7)
        describe(actions) shouldBe listOf("finish validation")
        val error = finishedError(actions).shouldNotBeNull()
        error.message shouldBe
            "The file is too large to upload: a multipart upload holds at most 10,000 parts of 5 GiB."
        error.recoverySuggestion shouldBe "Upload a file of at most 53,687,091,200,000 bytes."
        machine.progress.state shouldBe S3TransferState.FAILED
    }

    // Retries

    @Test
    fun `each part has its own retry budget`() = machineTest {
        // Given: an upload of two parts, both running
        val machine = machine(parts = 2)
        machine.create()
        machine.startPart(1)
        machine.startPart(2)

        // When: both get a 500; after the backoff, part 1's second attempt gets a 500 and part 2's a 200; part 1's
        // third and fourth attempts get 500s
        val firsts = listOf(
            machine.give(ended(tag(1), internalError)),
            machine.give(ended(tag(2), internalError))
        )
        val bothBackingOff = machine.deadline
        val due = machine.give(TransferEvent.Due, at = 0.25)
        val regrants = listOf(machine.startPart(1, at = 0.25), machine.startPart(2, at = 0.25))
        machine.give(ended(tag(1, 2), internalError), at = 0.25)
        val part2 = machine.upload(2, at = 0.25)
        val afterSecond = machine.deadline
        machine.give(TransferEvent.Due, at = 0.75)
        machine.startPart(1, at = 0.75)
        machine.give(ended(tag(1, 3), internalError), at = 0.75)
        val afterThird = machine.deadline
        machine.give(TransferEvent.Due, at = 1.75)
        machine.startPart(1, at = 1.75)
        val actions = machine.give(ended(tag(1, 4), internalError), at = 1.75)

        // Then: each 500 asks for nothing, its part waiting without a slot, 0.25 s, then part 1 0.5 s and 1 s; each
        // retry starts its part with a new attempt; part 2's 500 never counts against part 1, whose fourth 500 fails
        // the upload with S3's status and code, and aborts mpu-1
        firsts.forEach { describe(it).shouldBeEmpty() }
        bothBackingOff shouldBe nanos(0.25)
        describe(due) shouldBe listOf("want 1.2")
        regrants.map(::describe) shouldBe listOf(listOf("send 1.2", "want 2.2"), listOf("send 2.2"))
        describe(part2) shouldBe listOf("persist part 2")
        afterSecond shouldBe nanos(0.75)
        afterThird shouldBe nanos(1.75)
        describe(actions) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish service")
        val error = finishedError(actions).shouldNotBeNull()
        error.statusCode shouldBe 500
        error.s3ErrorCode shouldBe "InternalError"
    }

    @Test
    fun `a resume starts every part's retry count again`() = machineTest {
        // Given: a one-part upload whose first three attempts each got a 500, its fourth running
        val machine = machine(parts = 1)
        machine.create()
        machine.startPart(1)
        var time = 0.0
        (1..3).forEach { attempt ->
            machine.give(ended(tag(1, attempt), internalError), at = time)
            time = checkNotNull(machine.deadline) / 1e9
            machine.give(TransferEvent.Due, at = time)
            machine.startPart(1, at = time)
        }
        val spent = machine.parts.all.single().budget

        // When: it is paused, its stopped attempt ends, it is resumed, and its next attempt gets a 500
        machine.give(pause, at = time)
        machine.give(ended(tag(1, 4), AttemptOutcome.Interrupted, countable = false), at = time)
        val resumed = machine.give(resume, at = time)
        machine.startPart(1, at = time)
        val actions = machine.give(ended(tag(1, 5), internalError), at = time)

        // Then: the 500 waits 0.25 s, as after a first failure, from a full budget, instead of failing the upload
        spent shouldBe RetryBudget(transient = 3)
        describe(resumed) shouldBe listOf("persist waiting RESUMED", "want 1.5")
        describe(actions).shouldBeEmpty()
        machine.parts.all.single().budget shouldBe RetryBudget(transient = 1)
        machine.deadline shouldBe nanos(time + 0.25)
        machine.phaseName shouldBe "uploading"
    }

    @Test
    fun `a throttled part backs off to the cap before failing the upload`() = machineTest {
        // Given: a one-part upload, created, its part running
        val machine = machine(parts = 1)
        machine.create()
        machine.startPart(1)
        val slowDown = failed(503, "SlowDown")

        // When: its first seven attempts each get S3's 503 SlowDown, each retried once its backoff is over, and its
        // eighth gets one too
        var now = 0L
        val waits = (1..7).map { attempt ->
            describe(machine.give(ended(tag(1, attempt), slowDown), at = now / 1e9)).shouldBeEmpty()
            val until = machine.parts[1]?.state.shouldBeInstanceOf<PartState.BackingOff>().until
            (until - now).also {
                now = until
                machine.give(TransferEvent.Due, at = now / 1e9)
                machine.startPart(1, at = now / 1e9)
            }
        }
        val last = machine.give(ended(tag(1, 8), slowDown), at = now / 1e9)

        // Then: throttling has a count of its own, 1 + 7: each of the first seven asks for nothing, and the part waits
        // without its slot 0.25, 0.5, 1, 2, 4, 8 and 10 s; the eighth fails the upload with S3's 503 SlowDown, and
        // aborts mpu-1
        waits shouldBe listOf(0.25, 0.5, 1.0, 2.0, 4.0, 8.0, 10.0).map(::nanos)
        describe(last) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish service")
        val error = finishedError(last).shouldNotBeNull()
        error.statusCode shouldBe 503
        error.s3ErrorCode shouldBe "SlowDown"
    }

    @Test
    fun `a running part's attempt that ends without a response is retried`() = machineTest {
        // Given: four one-part uploads, their parts running
        val (counted, uncounted, interrupted, cancelled) = List(4) {
            machine(parts = 1).also { machine ->
                machine.create()
                machine.startPart(1)
            }
        }

        // When: the first's attempts end without a response four times while each could count, and the second's six
        // times while none could, as the run gate judges (G2); the third's end interrupted four times, though the
        // machine stopped none, and the fourth's are cancelled from outside four times, neither countable; each part's
        // next attempt starts once it is due
        val countedEnds = endsWith(counted, noResponse, times = 4, countable = true)
        val uncountedEnds = endsWith(uncounted, noResponse, times = 6, countable = false)
        val interruptedEnds = endsWith(interrupted, AttemptOutcome.Interrupted, times = 4, countable = false)
        val cancelledEnds = endsWith(cancelled, outside, times = 4, countable = false)

        // Then: each end gives up its part's slot and waits; the countable ones back off 0.25, 0.5 and 1 s, spending
        // the part's budget, and the fourth fails the upload with unknown, a network problem, and aborts it; the
        // uncountable ones back off half to all of each bound, 0.375, 0.75, 1.5, 3, 6 and 12 s, and spend none of it
        // (D43); an attempt cancelled from outside, ended interrupted or not, is a transient failure whatever its
        // countability, and the fourth fails the upload with unknown (§5.5)
        listOf(countedEnds, interruptedEnds, cancelledEnds).forEach { ends ->
            ends.dropLast(1).forEach { describe(it.actions).shouldBeEmpty() }
            ends.dropLast(1).map { it.wait } shouldBe listOf(0.25, 0.5, 1.0).map(::nanos)
            describe(ends.last().actions) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish unknown")
        }
        finishedError(countedEnds.last().actions)?.message shouldBe
            "A network problem stopped the request. It may not have reached S3."
        uncountedEnds.forEach { describe(it.actions).shouldBeEmpty() }
        uncountedEnds.map { it.wait } shouldBe listOf(0.375, 0.75, 1.5, 3.0, 6.0, 12.0).map(::nanos)
        uncounted.phaseName shouldBe "uploading"
        uncounted.parts.all.single().budget shouldBe RetryBudget(uncounted = 6)
    }

    @Test
    fun `a part outlasts a ten-second network drop`() = machineTest {
        // Given: an upload of two parts, part 2 uploaded and part 1 running
        val machine = machine(parts = 2)
        machine.create()
        machine.startPart(1)
        machine.startPart(2)
        machine.upload(2)

        // When: part 1's attempts end without a response five times, none countable, as the run gate judges one the
        // network dropped under (G2), each next attempt starting once it is due; then S3 takes it
        var now = 0L
        val waits = (1..5).map { attempt ->
            if (attempt > 1) {
                machine.give(TransferEvent.Due, at = now / 1e9)
                machine.startPart(1, at = now / 1e9)
            }
            val actions = machine.give(ended(tag(1, attempt), noResponse, countable = false), at = now / 1e9)
            describe(actions).shouldBeEmpty()
            val until = machine.parts[1]?.state.shouldBeInstanceOf<PartState.BackingOff>().until
            (until - now).also { now = until }
        }
        machine.give(TransferEvent.Due, at = now / 1e9)
        machine.startPart(1, at = now / 1e9)
        val uploaded = machine.upload(1, at = now / 1e9)
        val completed =
            machine.answer(AttemptOutcome.Completed(CompleteOutcome("\"etag-object-2\"", null)), at = now / 1e9)

        // Then: each end asks for nothing, and the part waits without its slot 0.375, 0.75, 1.5, 3 and 6 s, past 10 s
        // in all, spending none of its budget; then S3 takes it and the upload completes, with nothing aborted. Where
        // Swift counts such ends, 1 + 9, these never fail the part (D43)
        waits shouldBe listOf(0.375, 0.75, 1.5, 3.0, 6.0).map(::nanos)
        (now > nanos(10.0)).shouldBeTrue()
        describe(uploaded) shouldBe listOf("persist part 1", "complete 1,2")
        describe(completed) shouldBe listOf("persist completed TERMINAL", "finish completed")
    }

    @Test
    fun `an attempt the policy retries at once asks for a slot at once`() = machineTest {
        // Given: a one-part upload whose part runs
        val machine = machine(parts = 1)
        machine.create()
        machine.startPart(1)

        // When: its attempt gets S3's ExpiredToken, which the policy retries once at once, uncounted (§5.7); then its
        // next attempt gets another
        val actions = machine.give(ended(tag(1), failed(400, "ExpiredToken")))
        val deadline = machine.deadline
        val state = machine.parts[1]?.state
        val budget = machine.parts.all.single().budget
        val granted = machine.startPart(1)
        val second = machine.give(ended(tag(1, 2), failed(400, "ExpiredToken")))

        // Then: it asks at once for a slot for its next attempt, with no backoff, and keeps the free retry as spent;
        // the second ExpiredToken is a transient failure, which waits 0.25 s
        describe(actions) shouldBe listOf("want 1.2")
        deadline.shouldBeNull()
        state shouldBe PartState.Pending
        budget shouldBe RetryBudget(expiredCredentialsRetried = true)
        describe(granted) shouldBe listOf("send 1.2")
        describe(second).shouldBeEmpty()
        machine.deadline shouldBe nanos(0.25)
        machine.parts.all.single().budget shouldBe RetryBudget(transient = 1, expiredCredentialsRetried = true)
    }

    @Test
    fun `a failed part fails the upload with its error`() = machineTest {
        // Given: an upload of two parts, both running
        val machine = machine(parts = 2)
        machine.create()
        machine.startPart(1)
        machine.startPart(2)

        // When: part 1's attempt gets S3's 403 AccessDenied, then part 2's stopped attempt ends
        val denied = machine.give(ended(tag(1), failed(403, "AccessDenied")))
        val waiting = machine.progress.state
        val ended = machine.give(ended(tag(2), AttemptOutcome.Interrupted, countable = false))

        // Then: the 403 writes the failed record at once, with mpu-1 for the abort, and stops part 2; part 2's end
        // writes the failed record again, aborts mpu-1 and finishes with access denied, S3's status and code
        describe(denied) shouldBe listOf("persist failed TERMINAL", "stop 2.1")
        val record = records(denied).single()
        record.uploadId shouldBe UPLOAD_ID
        record.lastError?.case shouldBe StoredError.ACCESS_DENIED
        record.owesAbort.shouldBeTrue()
        waiting shouldBe S3TransferState.WAITING
        describe(ended) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish access_denied")
        val error = finishedError(ended).shouldNotBeNull()
        error.statusCode shouldBe 403
        error.s3ErrorCode shouldBe "AccessDenied"
    }

    @Test
    fun `a part whose credentials provider failed ends the upload with credentials`() = machineTest {
        // Given: a one-part upload whose part runs
        val machine = machine(parts = 1)
        machine.create()
        machine.startPart(1)
        val provider = IllegalStateException("The provider has no credentials.")

        // When: its attempt fails with S3's 403, the app's credentials provider having failed in it
        val actions = machine.give(ended(tag(1), AttemptOutcome.Failed(s3Failure(403, "AccessDenied"), provider)))

        // Then: the policy sees the whole outcome, so the provider's failure is blamed first (D6): the upload fails with
        // credentials, the provider's throwable its cause, not the transport's 403, and is aborted
        describe(actions) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish credentials")
        val error = finishedError(actions).shouldBeInstanceOf<AmplifyS3CredentialsException>()
        error.cause shouldBe provider
        error.statusCode.shouldBeNull()
    }

    @Test
    fun `a part without an ETag fails the upload`() = machineTest {
        // Given: an upload whose part 1 runs, and one whose part 1's attempt a pause stopped; and a copy of each
        val machine = machine(parts = 2)
        machine.create()
        machine.startPart(1)
        val viaTransport = machine.deepCopy() as MultipartUploadMachine
        val stopped = (machine.deepCopy() as MultipartUploadMachine).also { it.give(pause) }
        val stoppedViaTransport = stopped.deepCopy() as MultipartUploadMachine

        // When: S3 takes the running part with a whitespace-only ETag, which the transport's empty check passes and the
        // machine's guard refuses; and the stopped attempt's 2xx has one too, then that upload is resumed and given its
        // slot; and, in the copies, each attempt ends as the transport fails a part answered without an ETag (PR 19)
        val actions = machine.give(ended(tag(1), AttemptOutcome.UploadPart(" ")))
        val stoppedActions = stopped.give(ended(tag(1), AttemptOutcome.UploadPart(" "), countable = false))
        val stoppedState = stopped.parts[1]?.state
        stopped.give(resume)
        val again = stopped.startPart(1)
        val missing = TransportErrors.missingPartETag()
        val failed = viaTransport.give(ended(tag(1), AttemptOutcome.Failed(missing)))
        val stoppedFailed = stoppedViaTransport.give(ended(tag(1), AttemptOutcome.Failed(missing), countable = false))

        // Then: the Complete couldn't name it, so the running part fails the upload at once with Swift's unknown
        // error, and it is aborted; the stopped attempt's 2xx doesn't count, its part is pending, and the resume's
        // slot sends it again; the transport's error does the same in both
        describe(actions) shouldBe listOf("cancel 2.1", "persist failed TERMINAL", "abort mpu-1", "finish unknown")
        val error = finishedError(actions).shouldNotBeNull()
        error.message shouldBe "S3 took a part of the upload without returning its ETag."
        error.recoverySuggestion shouldBe "Start the upload again."
        describe(stoppedActions).shouldBeEmpty()
        stoppedState shouldBe PartState.Pending
        describe(again) shouldBe listOf("send 1.2", "want 2.2")
        describe(failed) shouldBe describe(actions)
        finishedError(failed) shouldBeSameInstanceAs missing
        describe(stoppedFailed).shouldBeEmpty()
        stoppedViaTransport.parts[1]?.state shouldBe PartState.Pending
    }

    @Test
    fun `a part S3 has no upload for fails the upload with its error, and aborts it`() = machineTest {
        // Given: an upload of two parts, both running
        val machine = machine(parts = 2)
        machine.create()
        machine.startPart(1)
        machine.startPart(2)

        // When: part 1's attempt gets S3's NoSuchUpload, then part 2's stopped attempt ends
        val gone = machine.give(ended(tag(1), failed(404, "NoSuchUpload")))
        val ended = machine.give(ended(tag(2), AttemptOutcome.Interrupted, countable = false))

        // Then: it ends the upload as any part that fails for good does: the failed record keeps mpu-1, whose abort
        // it owes, and part 2 stops; part 2's end writes the record again, aborts mpu-1 and finishes with S3's not
        // found, its status and code
        describe(gone) shouldBe listOf("persist failed TERMINAL", "stop 2.1")
        val record = records(gone).single()
        record.uploadId shouldBe UPLOAD_ID
        record.owesAbort.shouldBeTrue()
        describe(ended) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish not_found")
        val error = finishedError(ended).shouldNotBeNull()
        error.s3ErrorCode shouldBe "NoSuchUpload"
        error.statusCode shouldBe 404
    }

    // Cancel and abort

    @Test
    fun `a cancel aborts once the parts' attempts have ended`() = machineTest {
        // Given: an upload of three parts: 1 and 2 running, and a slot wanted for 3
        val machine = machine(parts = 3)
        machine.create()
        machine.startPart(1)
        machine.startPart(2)

        // When: it is cancelled, then part 1's stopped attempt ends, then part 2's with a 2xx that came too late
        val cancelled = machine.give(cancel)
        val waiting = machine.progress.state
        val firstEnd = machine.give(ended(tag(1), AttemptOutcome.Interrupted, countable = false))
        val lastEnd = machine.give(ended(tag(2), AttemptOutcome.UploadPart(eTag(2)), countable = false))

        // Then: the cancel writes the cancelled record with mpu-1 at once, stops both parts and withdraws its want;
        // part 1's end asks for nothing; part 2's 2xx doesn't count once the upload ends: it writes the record again,
        // aborts mpu-1 and finishes cancelled (T6)
        describe(cancelled) shouldBe listOf("persist cancelled TERMINAL", "stop 1.1", "stop 2.1", "cancel 3.1")
        records(cancelled).single().uploadId shouldBe UPLOAD_ID
        waiting shouldBe S3TransferState.WAITING
        describe(firstEnd).shouldBeEmpty()
        describe(lastEnd) shouldBe listOf("persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")
        machine.progress.state shouldBe S3TransferState.CANCELLED
    }

    @Test
    fun `an abort waits at most 30 seconds for the stopped attempts`() = machineTest {
        // Given: an upload whose part 1 runs
        val machine = machine(parts = 2)
        machine.create()
        machine.startPart(1)

        // When: it is cancelled at 10 s, it is due at 39 s and at 40 s, then the attempt's end comes
        val cancelled = machine.give(cancel, at = 10.0)
        val bound = machine.deadline
        val early = machine.give(TransferEvent.Due, at = 39.0)
        val phase = machine.phaseName
        val due = machine.give(TransferEvent.Due, at = 40.0)
        val late = machine.give(ended(tag(1), AttemptOutcome.UploadPart(eTag(1))), at = 41.0)

        // Then: its deadline is 40 s; at 39 s it asks for nothing; at 40 s it writes the cancelled record again, aborts
        // mpu-1 and finishes cancelled (T6); the late end is absorbed (T2)
        describe(cancelled) shouldBe listOf("persist cancelled TERMINAL", "stop 1.1", "cancel 2.1")
        bound shouldBe nanos(40.0)
        describe(early).shouldBeEmpty()
        phase shouldBe "aborting"
        describe(due) shouldBe listOf("persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")
        describe(late).shouldBeEmpty()
    }

    @Test
    fun `a cancel while completing lets the Complete decide`() = machineTest {
        // Given: two uploads of two parts, completing
        val made = machine(parts = 2)
        made.create()
        made.uploadEveryPart()
        val refused = made.deepCopy() as MultipartUploadMachine

        // When: each is cancelled twice; the first's Complete returns, and the second's fails
        val cancels = listOf(made, refused).map { machine -> (1..2).map { machine.give(cancel) } }
        val phase = made.phaseName
        val state = made.progress.state
        val completed = made.answer(AttemptOutcome.Completed(CompleteOutcome("\"etag-object-2\"", null)))
        val failed = refused.answer(failed(400, "InvalidPart"))

        // Then: each first cancel writes the cancelled record at once, with mpu-1, whose abort it owes, so a relaunch
        // before the Complete returns aborts the upload; each second asks for nothing, and the upload stays
        // completing, in progress; the first completes with the object, its record written again; the second ends
        // cancelled, mpu-1 aborted
        cancels.forEach { (first, second) ->
            describe(first) shouldBe listOf("persist cancelled TERMINAL")
            val record = records(first).single()
            record.uploadId shouldBe UPLOAD_ID
            record.lastError?.case shouldBe StoredError.CANCELLED
            record.owesAbort.shouldBeTrue()
            describe(second).shouldBeEmpty()
        }
        phase shouldBe "completing cancelled"
        state shouldBe S3TransferState.IN_PROGRESS
        describe(completed) shouldBe listOf("persist completed TERMINAL", "finish completed")
        completedItem(completed)?.eTag shouldBe "\"etag-object-2\""
        describe(failed) shouldBe listOf("persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")
        records(failed).single().lastError?.case shouldBe StoredError.CANCELLED
    }

    @Test
    fun `a pause or cancel while the Complete waits to be sent again`() = machineTest {
        // Given: an upload of two parts with S3's ETags whose Complete's connection reset at 0 s, as when S3 made the
        // object but its answer was lost, so it waits until 0.375 s
        val waiting = machine(parts = 2)
        waiting.create()
        waiting.uploadEveryPart(hexETags = true)
        waiting.answer(noResponse)
        val paused = waiting.deepCopy() as MultipartUploadMachine
        val cancelled = waiting.deepCopy() as MultipartUploadMachine

        // When: afresh, it is paused at 0.1 s and resumed at 0.2 s, then due at 0.375 s; or cancelled at 0.1 s, then
        // due at 0.375 s, when the Complete it sends finds no upload and HeadObject finds the object, or, afresh, the
        // Complete fails again
        val pausedActions = paused.give(pause, at = 0.1)
        val pausedState = paused.progress.state
        val resumedActions = paused.give(resume, at = 0.2)
        val resumedPhase = paused.phaseName
        val sent = paused.give(TransferEvent.Due, at = 0.375)
        val cancelActions = cancelled.give(cancel, at = 0.1)
        val cancelledPhase = cancelled.phaseName
        val cancelledState = cancelled.progress.state
        val resent = cancelled.give(TransferEvent.Due, at = 0.375)
        val resentPhase = cancelled.phaseName
        val outcomes = listOf<(MultipartUploadMachine) -> List<TransferAction>>(
            {
                it.answer(failed(404, "NoSuchUpload"), at = 0.375)
                it.answer(AttemptOutcome.Headed(madeBy(parts = 2)), at = 0.375)
            },
            { it.answer(noResponse, at = 0.375) }
        ).map { answer -> describe(answer(cancelled.deepCopy() as MultipartUploadMachine)) }

        // Then: the pause and the resume ask for nothing (T7), and the upload keeps waiting until 0.375 s, when the
        // Complete is sent again; the cancel writes the cancelled record at once, with mpu-1, whose abort it owes, and
        // the upload keeps waiting, where Swift's ends at once: the backoff stands in for the SDK's retries of Swift's
        // Complete, which a cancel doesn't stop (D41); at 0.375 s one more Complete decides: its NoSuchUpload leaves
        // it to HeadObject, whose object completes the upload, and its failure ends it cancelled and aborted
        describe(pausedActions).shouldBeEmpty()
        pausedState shouldBe S3TransferState.WAITING
        describe(resumedActions).shouldBeEmpty()
        resumedPhase shouldBe "completing backoff"
        describe(sent) shouldBe listOf("complete 1,2")
        describe(cancelActions) shouldBe listOf("persist cancelled TERMINAL")
        val record = records(cancelActions).single()
        record.uploadId shouldBe UPLOAD_ID
        record.owesAbort.shouldBeTrue()
        cancelledPhase shouldBe "completing backoff cancelled"
        cancelledState shouldBe S3TransferState.WAITING
        describe(resent) shouldBe listOf("complete 1,2")
        resentPhase shouldBe "completing after the cancel"
        outcomes shouldBe listOf(
            listOf("persist completed TERMINAL", "finish completed"),
            listOf("persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")
        )
    }

    @Test
    fun `a cancel while the Complete runs lets one more decide if it fails as the policy retries`() = machineTest {
        // Given: an upload of two parts with S3's ETags, completing, cancelled while its Complete is in flight
        val machine = machine(parts = 2)
        machine.create()
        machine.uploadEveryPart(hexETags = true)
        val saved = machine.give(cancel)

        // When: the Complete's connection resets, as when S3 made the object but its answer was lost; another cancel
        // comes during the backoff, which then ends; then, afresh, the next Complete finds no upload and HeadObject
        // finds the object, or it fails again
        val reset = machine.answer(noResponse)
        val waitingPhase = machine.phaseName
        val wait = machine.deadline
        val again = machine.give(cancel, at = 0.1)
        val sent = machine.give(TransferEvent.Due, at = 0.375)
        val sentPhase = machine.phaseName
        val outcomes = listOf<(MultipartUploadMachine) -> List<TransferAction>>(
            {
                it.answer(failed(404, "NoSuchUpload"), at = 0.375)
                it.answer(AttemptOutcome.Headed(madeBy(parts = 2)), at = 0.375)
            },
            { it.answer(noResponse, at = 0.375) }
        ).map { answer -> describe(answer(machine.deepCopy() as MultipartUploadMachine)) }

        // Then: the cancel is saved at once; the reset asks for nothing and waits 0.375 s on the Complete's own count,
        // the cancel kept, and the later cancel asks for nothing: Swift's Complete is one SDK call whose own retries a
        // cancel doesn't stop, which D41 makes this one more Complete; it decides: S3's NoSuchUpload leaves it to
        // HeadObject, whose object completes the upload; a second failure ends it cancelled and aborted, with no more
        // retries
        describe(saved) shouldBe listOf("persist cancelled TERMINAL")
        describe(reset).shouldBeEmpty()
        waitingPhase shouldBe "completing backoff cancelled"
        wait shouldBe nanos(0.375)
        describe(again).shouldBeEmpty()
        describe(sent) shouldBe listOf("complete 1,2")
        sentPhase shouldBe "completing after the cancel"
        outcomes shouldBe listOf(
            listOf("persist completed TERMINAL", "finish completed"),
            listOf("persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")
        )
    }

    // Pause and resume

    @Test
    fun `a pause stops the parts and a resume starts them again`() = machineTest {
        // Given: an upload of three parts: 1 running with 1 MiB sent, 2 running, and a slot wanted for 3
        val machine = machine(parts = 3)
        machine.create()
        machine.startPart(1)
        machine.give(TransferEvent.Progress(tag(1), MIB))
        machine.startPart(2)

        // When: it is paused, both stopped attempts end, then it is resumed and given each slot it wants
        val paused = machine.give(pause)
        val pausedProgress = machine.progress
        val pausedDeadline = machine.deadline
        val ends = (1..2).map { machine.give(ended(tag(it), AttemptOutcome.Interrupted, countable = false)) }
        val endedDeadline = machine.deadline
        val resumed = machine.give(resume)
        val grants = (1..3).map { machine.startPart(it) }

        // Then: the pause writes a paused record, stops both parts and withdraws its want at once (D45), showing
        // paused with 1 MiB counted, due at 30 s for its stopped attempts; their ends ask for nothing, and leave no
        // deadline; the resume writes a waiting record and asks for part 1's slot, and each part starts again with a
        // new attempt; 1 MiB stays counted (T9)
        describe(paused) shouldBe listOf("persist paused PAUSED", "stop 1.1", "stop 2.1", "cancel 3.1")
        pausedProgress shouldBe S3TransferProgress(MIB, 3 * PART_SIZE, S3TransferState.PAUSED)
        pausedDeadline shouldBe nanos(30.0)
        ends.forEach { describe(it).shouldBeEmpty() }
        endedDeadline.shouldBeNull()
        describe(resumed) shouldBe listOf("persist waiting RESUMED", "want 1.2")
        grants.map(::describe) shouldBe
            listOf(listOf("send 1.2", "want 2.2"), listOf("send 2.2", "want 3.2"), listOf("send 3.2"))
        machine.progress.transferredBytes shouldBe MIB
    }

    @Test
    fun `a pause withdraws its slot want at once, and a grant that comes after it asks for nothing`() = machineTest {
        // Given: an upload of two parts, created: it wants part 1's slot
        val machine = machine(parts = 2)
        machine.create()

        // When: it is paused, the slot comes anyway, then it is resumed and its new want granted
        val paused = machine.give(pause)
        val late = machine.give(TransferEvent.SlotGranted(tag(1, 1)))
        val resumed = machine.give(resume)
        val granted = machine.startPart(1)

        // Then: a pause holds no slot (no part copies run on, MC 23): its want goes; the late grant asks for nothing,
        // so its slot lapses back (D45); no part starts until the resume's own grant
        describe(paused) shouldBe listOf("persist paused PAUSED", "cancel 1.1")
        describe(late).shouldBeEmpty()
        describe(resumed) shouldBe listOf("persist waiting RESUMED", "want 1.2")
        describe(granted) shouldBe listOf("send 1.2", "want 2.1")
    }

    @Test
    fun `a stop that outlives a resume ends with its attempt or at 30 seconds`() = machineTest {
        // Given: an upload of two parts whose part 1 ran and was paused at 0 s, its stopped attempt not yet ended
        val paused = machine(parts = 2)
        paused.create()
        paused.startPart(1)
        paused.give(pause)

        // When: afresh, it is resumed at 0 s, then the attempt reports a 2xx, or an interruption, or the upload is
        // due at 30 s; and afresh it is resumed only at 31 s
        val resumed = paused.deepCopy() as MultipartUploadMachine
        val resumedActions = resumed.give(resume)
        val stillStopping = resumed.parts[1]?.state
        val resumedDeadline = resumed.deadline
        val reported = resumed.deepCopy() as MultipartUploadMachine
        val reportedActions = reported.give(ended(tag(1), AttemptOutcome.UploadPart(eTag(1)), countable = false))
        val interrupted = resumed.deepCopy() as MultipartUploadMachine
        val interruptedActions = interrupted.give(ended(tag(1), AttemptOutcome.Interrupted, countable = false))
        val due = resumed.deepCopy() as MultipartUploadMachine
        val dueActions = due.give(TransferEvent.Due, at = 30.0)
        val late = paused.deepCopy() as MultipartUploadMachine
        val lateActions = late.give(resume, at = 31.0)

        // Then: the resume at 0 s leaves part 1 stopped until 30 s and asks for part 2's slot; its 2xx still counts;
        // the interruption and the 30 s leave part 1 pending, after part 2's want; the late resume takes the stop as
        // ended (T6) and asks for part 1's slot
        describe(resumedActions) shouldBe listOf("persist waiting RESUMED", "want 2.2")
        stillStopping shouldBe PartState.Stopping(tag(1), nanos(30.0))
        resumedDeadline shouldBe nanos(30.0)
        describe(reportedActions) shouldBe listOf("persist part 1")
        reported.parts[1]?.state shouldBe PartState.Uploaded(eTag(1))
        listOf(interruptedActions, dueActions).forEach { describe(it).shouldBeEmpty() }
        listOf(interrupted, due).forEach { machine ->
            machine.parts[1]?.state shouldBe PartState.Pending
            machine.want shouldBe tag(2, 2)
            machine.deadline.shouldBeNull()
        }
        describe(lateActions) shouldBe listOf("persist waiting RESUMED", "want 1.2")
    }

    @Test
    fun `a paused upload takes a stop as ended at 30 seconds`() = machineTest {
        // Given: an upload of two parts whose part 1 runs, paused at 0 s
        val machine = machine(parts = 2)
        machine.create()
        machine.startPart(1)
        machine.give(pause)
        val pausedDeadline = machine.deadline

        // When: it is due at 29 s and at 30 s, its stopped attempt not having reported; then it is resumed at 31 s and
        // given its slot
        val early = machine.give(TransferEvent.Due, at = 29.0)
        val earlyState = machine.parts[1]?.state
        val due = machine.give(TransferEvent.Due, at = 30.0)
        val dueState = machine.parts[1]?.state
        val dueDeadline = machine.deadline
        val duePhase = machine.phaseName
        val resumed = machine.give(resume, at = 31.0)
        val granted = machine.startPart(1, at = 31.0)

        // Then: paused, it is due at 30 s, its stopped attempt's bound; at 29 s nothing changes; at 30 s it takes the
        // stop as ended, asking for nothing: part 1 is pending, there is no deadline, and it stays paused (T6); the
        // resume asks for part 1's slot, which sends it again as attempt 2
        pausedDeadline shouldBe nanos(30.0)
        describe(early).shouldBeEmpty()
        earlyState shouldBe PartState.Stopping(tag(1), nanos(30.0))
        describe(due).shouldBeEmpty()
        dueState shouldBe PartState.Pending
        dueDeadline.shouldBeNull()
        duePhase shouldBe "paused"
        describe(resumed) shouldBe listOf("persist waiting RESUMED", "want 1.2")
        describe(granted) shouldBe listOf("send 1.2", "want 2.2")
    }

    @Test
    fun `a stopped part that finished first keeps its ETag`() = machineTest {
        // Given: an upload of two parts, both running
        val machine = machine(parts = 2)
        machine.create()
        machine.startPart(1)
        machine.startPart(2)

        // When: it is paused; part 1's stopped attempt reports a 2xx, and part 2's an interruption; it is resumed and
        // given the slot it wants
        machine.give(pause)
        val kept = machine.give(ended(tag(1), AttemptOutcome.UploadPart(eTag(1)), countable = false))
        val dropped = machine.give(ended(tag(2), AttemptOutcome.Interrupted, countable = false))
        val resumed = machine.give(resume)
        val granted = machine.startPart(2)

        // Then: part 1's 2xx writes its ETag and isn't sent again (T6, T7); part 2 starts again, and nothing more
        describe(kept) shouldBe listOf("persist part 1")
        describe(dropped).shouldBeEmpty()
        machine.parts[1]?.state shouldBe PartState.Uploaded(eTag(1))
        describe(resumed) shouldBe listOf("persist waiting RESUMED", "want 2.2")
        describe(granted) shouldBe listOf("send 2.2")
        machine.want.shouldBeNull()
    }

    @Test
    fun `a paused upload completes once S3 has every part`() = machineTest {
        // Given: an upload of two parts, part 1 uploaded and part 2 running
        val machine = machine(parts = 2)
        machine.create()
        machine.startPart(1)
        machine.upload(1)
        machine.startPart(2)
        describe(machine.give(pause)) shouldBe listOf("persist paused PAUSED", "stop 2.1")

        // When: part 2's stopped attempt reports a 2xx, then it is paused and resumed
        val actions = machine.give(ended(tag(2), AttemptOutcome.UploadPart(eTag(2)), countable = false))

        // Then: only the Complete is left, which a pause can't stop (T7): it completes, in progress, and stays so
        describe(actions) shouldBe listOf("persist part 2", "complete 1,2")
        machine.phaseName shouldBe "completing"
        machine.progress.state shouldBe S3TransferState.IN_PROGRESS
        listOf(pause, resume).forEach { command ->
            describe(machine.give(command)).shouldBeEmpty()
            machine.phaseName shouldBe "completing"
        }
    }

    // The stall watchdog (§5.19)

    @Test
    fun `the watchdog is armed only while a part runs`() = machineTest {
        // Given: an upload of three parts with a 60 s stall timeout, created
        val machine = machine(parts = 3, watchdog = StallWatchdog(nanos(60.0)))
        machine.create()
        val unarmed = machine.deadline

        // When: part 1 runs from 0 s, reports progress at 10 s, and S3 takes it at 20 s; part 2 runs from 30 s; the
        // upload is paused at 40 s, part 2's stopped attempt ends at 41 s, and it is resumed at 50 s; part 2 runs again
        // from 60 s; it is due at 110 s and at 120 s; then part 2's stopped attempt ends
        machine.startPart(1, at = 0.0)
        val running = machine.deadline
        machine.give(TransferEvent.Progress(tag(1), MIB), at = 10.0)
        val progressed = machine.deadline
        machine.upload(1, at = 20.0)
        val between = machine.deadline
        machine.startPart(2, at = 30.0)
        val second = machine.deadline
        machine.give(pause, at = 40.0)
        val paused = machine.deadline
        machine.give(ended(tag(2), AttemptOutcome.Interrupted, countable = false), at = 41.0)
        machine.give(resume, at = 50.0)
        val resumed = machine.deadline
        machine.startPart(2, at = 60.0)
        val again = machine.deadline
        val opens = machine.give(TransferEvent.Due, at = 110.0)
        val window = machine.deadline
        val stalled = machine.give(TransferEvent.Due, at = 120.0)
        val stoppedEnd = machine.give(ended(tag(2, 2), AttemptOutcome.Interrupted, countable = false), at = 121.0)

        // Then: no deadline until part 1 runs; then 50 s, the interval less its 10 s window, then 60 s; none once S3
        // has part 1, then 80 s; while paused, the watchdog's none, leaving part 2's stop bound, 70 s; none before
        // part 2 runs again, then 110 s; at 110 s the window opens, until 120 s; at 120 s the upload stalls: it writes
        // a failed record, stops attempt 2.2 and withdraws its want; the stopped end writes the record again, aborts
        // mpu-1 and finishes with transfer, naming 60 seconds
        unarmed.shouldBeNull()
        running shouldBe nanos(50.0)
        progressed shouldBe nanos(60.0)
        between.shouldBeNull()
        second shouldBe nanos(80.0)
        paused shouldBe nanos(70.0)
        resumed.shouldBeNull()
        again shouldBe nanos(110.0)
        describe(opens).shouldBeEmpty()
        window shouldBe nanos(120.0)
        describe(stalled) shouldBe listOf("persist failed TERMINAL", "stop 2.2", "cancel 3.2")
        describe(stoppedEnd) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish transfer")
        val error = finishedError(stoppedEnd).shouldBeInstanceOf<AmplifyS3TransferException>()
        error.message shouldBe "The upload made no progress for 60 seconds, so it was stopped."
    }

    @Test
    fun `the watchdog is disarmed while the only part waits to retry`() = machineTest {
        // Given: a one-part upload with a 60 s stall timeout, whose part runs from 0 s
        val machine = machine(parts = 1, watchdog = StallWatchdog(nanos(60.0)))
        machine.create()
        machine.startPart(1)
        val running = machine.deadline

        // When: the part gets S3's 503 SlowDown at 10 s, and is due at 10.25 s; its next attempt runs from 20 s and
        // gets S3's ExpiredToken at 30 s, which the policy retries at once; the attempt after it runs from 40 s
        machine.give(ended(tag(1), failed(503, "SlowDown")), at = 10.0)
        val backingOff = machine.deadline
        machine.give(TransferEvent.Due, at = 10.25)
        val due = machine.deadline
        machine.startPart(1, at = 20.0)
        val second = machine.deadline
        val expired = machine.give(ended(tag(1, 2), failed(400, "ExpiredToken")), at = 30.0)
        val waitingForSlot = machine.deadline
        machine.startPart(1, at = 40.0)

        // Then: the 503 disarms the watchdog, leaving the backoff's end, 10.25 s, then no deadline; the next attempt
        // arms it until 70 s; the ExpiredToken asks for a slot and disarms it; the attempt after arms it until 90 s
        running shouldBe nanos(50.0)
        backingOff shouldBe nanos(10.25)
        due.shouldBeNull()
        second shouldBe nanos(70.0)
        describe(expired) shouldBe listOf("want 1.3")
        waitingForSlot.shouldBeNull()
        machine.deadline shouldBe nanos(90.0)
    }

    @Test
    fun `the watchdog stops once every running part's body is sent`() = machineTest {
        // Given: an upload of three parts with a 60 s stall timeout, whose parts 1 and 2 run from 0 s
        val machine = machine(parts = 3, watchdog = StallWatchdog(nanos(60.0)))
        machine.create()
        machine.startPart(1)
        machine.startPart(2)

        // When: part 1 reports its whole 5 MiB at 10 s, and part 2 1 MiB at 20 s and its whole 5 MiB at 30 s; it is due
        // at 200 s; S3 takes part 1 at 210 s; part 2 reports 2 MiB at 220 s, as a body sent again does, then its whole
        // body again at 230 s; S3 takes part 2 at 240 s, and part 3 runs from 250 s
        machine.give(TransferEvent.Progress(tag(1), PART_SIZE), at = 10.0)
        val oneSent = machine.deadline
        machine.give(TransferEvent.Progress(tag(2), MIB), at = 20.0)
        val oneSending = machine.deadline
        machine.give(TransferEvent.Progress(tag(2), PART_SIZE), at = 30.0)
        val bothSent = machine.deadline
        val due = machine.give(TransferEvent.Due, at = 200.0)
        val uploaded = machine.upload(1, at = 210.0)
        val afterUpload = machine.deadline
        machine.give(TransferEvent.Progress(tag(2), 2 * MIB), at = 220.0)
        val resending = machine.deadline
        machine.give(TransferEvent.Progress(tag(2), PART_SIZE), at = 230.0)
        val resent = machine.deadline
        machine.upload(2, at = 240.0)
        machine.startPart(3, at = 250.0)

        // Then: part 1's whole body arms the watchdog until 60 s, since part 2 still sends; part 2's 1 MiB arms it
        // until 70 s, and its whole body disarms it, the engine's socket timeouts then bounding the wait for S3's
        // answers; nothing is asked at 200 s; S3 taking part 1 leaves it disarmed, though part 2's attempt runs;
        // part 2's 2 MiB arms it until 270 s, and its whole body disarms it again; part 3's attempt arms it until 300 s
        oneSent shouldBe nanos(60.0)
        oneSending shouldBe nanos(70.0)
        bothSent.shouldBeNull()
        describe(due).shouldBeEmpty()
        describe(uploaded) shouldBe listOf("persist part 1")
        afterUpload.shouldBeNull()
        resending shouldBe nanos(270.0)
        resent.shouldBeNull()
        machine.deadline shouldBe nanos(300.0)
    }

    @Test
    fun `the deadline is the earliest of the watchdog's and the backoffs`() = machineTest {
        // Given: an upload of three parts with a 60 s stall timeout, all running from 0 s
        val machine = machine(parts = 3, watchdog = StallWatchdog(nanos(60.0)))
        machine.create()
        (1..3).forEach { machine.startPart(it) }
        val slowDown = failed(503, "SlowDown")

        // When: part 1 gets S3's 503 SlowDown at 1 s and part 2 at 1.1 s; each is due at its backoff's end, and both
        // run again from 10 s; S3 takes part 3 at 20 s
        machine.give(ended(tag(1), slowDown), at = 1.0)
        machine.give(ended(tag(2), slowDown), at = 1.1)
        val bothBackingOff = machine.deadline
        machine.give(TransferEvent.Due, at = 1.25)
        val oneBackingOff = machine.deadline
        machine.give(TransferEvent.Due, at = 1.35)
        val noneBackingOff = machine.deadline
        machine.startPart(1, at = 10.0)
        machine.startPart(2, at = 10.0)
        val running = machine.deadline
        machine.upload(3, at = 20.0)

        // Then: with both backing off, the deadline is part 1's backoff's end, 1.25 s, then part 2's, 1.35 s, then the
        // watchdog's, still 50 s, as part 3 still sends; the parts running again arm it until 60 s, and S3 taking part
        // 3 while they send until 70 s
        bothBackingOff shouldBe nanos(1.25)
        oneBackingOff shouldBe nanos(1.35)
        noneBackingOff shouldBe nanos(50.0)
        running shouldBe nanos(60.0)
        machine.deadline shouldBe nanos(70.0)
    }

    @Test
    fun `a stall also ends a stop whose time is up`() = machineTest {
        // Given: an upload of three parts with a 20 s stall timeout, whose part 1 ran and was paused and resumed at 0 s,
        // its attempt not yet ended, and whose part 2 runs from 10 s
        val machine = machine(parts = 3, watchdog = StallWatchdog(nanos(20.0)))
        machine.create()
        machine.startPart(1)
        machine.give(pause, resume)
        machine.startPart(2, at = 10.0)
        val armed = machine.deadline

        // When: it is due at 20 s and at 30 s
        val opens = machine.give(TransferEvent.Due, at = 20.0)
        val window = machine.deadline
        val stalled = machine.give(TransferEvent.Due, at = 30.0)

        // Then: at 20 s the window opens, until 30 s; at 30 s the upload stalls: it takes part 1's stop as ended (T6),
        // writes a failed record, stops part 2's attempt and withdraws its want, and is aborting, with part 1 pending
        // and part 2's stop bound, 60 s, as its deadline
        armed shouldBe nanos(20.0)
        describe(opens).shouldBeEmpty()
        window shouldBe nanos(30.0)
        describe(stalled) shouldBe listOf("persist failed TERMINAL", "stop 2.2", "cancel 3.1")
        finishedError(stalled).shouldBeNull()
        machine.phaseName shouldBe "aborting"
        machine.parts[1]?.state shouldBe PartState.Pending
        machine.deadline shouldBe nanos(60.0)
    }

    @Test
    fun `a deep copy shares no watchdog with its original`() = machineTest {
        // Given: an upload of three parts with a 60 s stall timeout whose part 1 runs from 0 s, so its watchdog waits
        // until 50 s, and a deep copy of it
        val machine = machine(parts = 3, watchdog = StallWatchdog(nanos(60.0)))
        machine.create()
        machine.startPart(1)
        val copy = machine.deepCopy() as MultipartUploadMachine

        // When: the copy is due at 50 s, which opens its window, then paused
        copy.give(TransferEvent.Due, at = 50.0)
        val copyOpened = copy.view
        val whileOpen = machine.view
        copy.give(pause, at = 50.0)
        val whilePaused = machine.view

        // Then: the copy's window opens until 60 s and its pause disarms it, while the original's watchdog still
        // waits until 50 s, its window shut, and that is still the original's deadline
        copyOpened.watchdogDeadline shouldBe nanos(60.0)
        copyOpened.watchdogObserving shouldBe true
        copy.view.watchdogDeadline.shouldBeNull()
        listOf(whileOpen, whilePaused).forEach { view ->
            view.watchdogDeadline shouldBe nanos(50.0)
            view.watchdogObserving shouldBe false
        }
        machine.deadline shouldBe nanos(50.0)
    }

    // The run gate (§5.8, gate 0c)

    @Test
    fun `the closed gate holds the parts' watchdog, and a reopening or a new network arms a full interval`() =
        machineTest {
            // Given: an upload of three parts with a 60 s stall timeout whose parts 1 and 2 run from 0 s, so its
            // watchdog waits until 50 s, and which wants part 3's slot
            val machine = machine(parts = 3, watchdog = StallWatchdog(nanos(60.0)))
            machine.create()
            machine.startPart(1)
            machine.startPart(2)

            // When: the gate closes under the parts at 10 s; part 1 reports 1 MiB at 20 s, and S3 takes it at 25 s
            val closed = machine.give(TransferEvent.GateChanged(GateChange.CLOSED), at = 10.0)
            val held = machine.view
            machine.give(TransferEvent.Progress(tag(1), MIB), at = 20.0)
            val progressed = machine.deadline
            val uploaded = machine.upload(1, at = 25.0)
            val afterUpload = machine.deadline

            // Then: the closure asks for nothing and holds the watchdog, with no deadline, so neither the progress nor
            // S3's part arms it; a stall from now on is an uncounted interruption
            describe(closed).shouldBeEmpty()
            held.watchdogDeadline.shouldBeNull()
            held.watchdogHeld shouldBe true
            held.watchdogInterrupted shouldBe true
            progressed.shouldBeNull()
            describe(uploaded) shouldBe listOf("persist part 1")
            afterUpload.shouldBeNull()

            // When: the gate opens again at 30 s, the network's epoch grows at 40 s, and the grant's at 45 s
            val opened = machine.give(TransferEvent.GateChanged(GateChange.OPENED), at = 30.0)
            val reopened = machine.deadline
            val networkChanged = machine.give(TransferEvent.GateChanged(GateChange.NETWORK_CHANGED), at = 40.0)
            val newNetwork = machine.deadline
            val grantChanged = machine.give(TransferEvent.GateChanged(GateChange.GRANT_CHANGED), at = 45.0)

            // Then: none asks for anything; the reopening arms a full interval, waiting until 80 s, and the new
            // network another, until 90 s; the grant's epoch leaves it running, interrupted, and part 2's 2 MiB at 50 s
            // arms it until 100 s
            listOf(opened, networkChanged, grantChanged).forEach { describe(it).shouldBeEmpty() }
            reopened shouldBe nanos(80.0)
            newNetwork shouldBe nanos(90.0)
            machine.deadline shouldBe nanos(90.0)
            machine.view.watchdogHeld shouldBe false
            machine.view.watchdogInterrupted shouldBe true
            machine.give(TransferEvent.Progress(tag(2), 2 * MIB), at = 50.0)
            machine.deadline shouldBe nanos(100.0)
            machine.progress shouldBe
                S3TransferProgress(PART_SIZE + 2 * MIB, 3 * PART_SIZE, S3TransferState.IN_PROGRESS)
        }

    @Test
    fun `a stall after a gate change cancels the running parts, which back off uncounted, and the next start clean`() =
        machineTest {
            // Given: an upload of two parts with a 60 s stall timeout whose parts both run from 0 s; the gate closes
            // under them at 10 s and opens again at 20 s, which arms the watchdog until 70 s
            val machine = machine(parts = 2, watchdog = StallWatchdog(nanos(60.0)))
            machine.create()
            machine.startPart(1)
            machine.startPart(2)
            machine.give(TransferEvent.GateChanged(GateChange.CLOSED), at = 10.0)
            machine.give(TransferEvent.GateChanged(GateChange.OPENED), at = 20.0)

            // When: no progress comes, so the window opens at 70 s and ends at 80 s
            val opens = machine.give(TransferEvent.Due, at = 70.0)
            val stalled = machine.give(TransferEvent.Due, at = 80.0)

            // Then: the stall, of parts the gate changed under, is an uncounted interruption, not a failure (§5.19):
            // both attempts are cancelled, nothing is saved, and each part waits out an uncounted backoff, three
            // quarters of 0.5 s, not a counted one's half; the upload shows waiting, and its watchdog is disarmed
            describe(opens).shouldBeEmpty()
            describe(stalled) shouldBe listOf("cancel 1.1", "cancel 2.1")
            machine.phaseName shouldBe "uploading"
            machine.parts.all.map { it.state } shouldBe List(2) { PartState.BackingOff(nanos(80.375)) }
            machine.parts.all.map { it.budget } shouldBe List(2) { RetryBudget(uncounted = 1) }
            machine.progress.state shouldBe S3TransferState.WAITING
            machine.view.watchdogInterrupted shouldBe false
            machine.deadline shouldBe nanos(80.375)

            // When: the backoffs end at 80.375 s, so both parts are sent again, and part 1's attempt gets S3's 503 at
            // 90 s
            val due = machine.give(TransferEvent.Due, at = 80.375)
            val regrants = listOf(machine.startPart(1, at = 80.375), machine.startPart(2, at = 80.375))
            val restarted = machine.view
            machine.give(ended(tag(1, 2), failed(503)), at = 90.0)

            // Then: the next attempts start clean, armed until 130.375 s, and the 503 backs off by 0.25 s, a first
            // counted failure's: the stall spent nothing of the budget
            describe(due) shouldBe listOf("want 1.2")
            regrants.map(::describe) shouldBe listOf(listOf("send 1.2", "want 2.2"), listOf("send 2.2"))
            restarted.watchdogDeadline shouldBe nanos(130.375)
            restarted.watchdogInterrupted shouldBe false
            machine.parts[1]?.state shouldBe PartState.BackingOff(nanos(90.25))
            machine.parts[1]?.budget shouldBe RetryBudget(transient = 1, uncounted = 1)

            // When: part 1 runs again from 90.25 s, and no part makes progress for 60 s with no change of the gate
            machine.give(TransferEvent.Due, at = 90.25)
            machine.startPart(1, at = 90.25)
            val window = machine.give(TransferEvent.Due, at = 140.25)
            val failed = machine.give(TransferEvent.Due, at = 150.25)
            val ends = listOf(
                machine.give(ended(tag(1, 3), AttemptOutcome.Interrupted, countable = false), at = 151.0),
                machine.give(ended(tag(2, 2), AttemptOutcome.Interrupted, countable = false), at = 151.0)
            )

            // Then: those attempts started clean, so their stall, its window opened at 140.25 s, ends the upload: it
            // stops both and, once they end, aborts the upload and fails with transfer
            describe(window).shouldBeEmpty()
            describe(failed) shouldBe listOf("persist failed TERMINAL", "stop 1.3", "stop 2.2")
            describe(ends.last()) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish transfer")
            finishedError(ends.last()).shouldBeInstanceOf<AmplifyS3TransferException>()
        }

    @Test
    fun `a stall after a gate change that comes as a part's backoff ends also asks for that part's slot`() =
        machineTest {
            // Given: an upload of three parts with a 60 s stall timeout whose parts run from 0 s; the gate closes
            // under them at 10 s and opens again at 20 s, so the watchdog's window opens at 70 s and ends at 80 s; part
            // 3 gets S3's 500 at 79.75 s, so its backoff ends at 80 s too
            val machine = machine(parts = 3, watchdog = StallWatchdog(nanos(60.0)))
            machine.create()
            (1..3).forEach { machine.startPart(it) }
            machine.give(TransferEvent.GateChanged(GateChange.CLOSED), at = 10.0)
            machine.give(TransferEvent.GateChanged(GateChange.OPENED), at = 20.0)
            machine.give(TransferEvent.Due, at = 70.0)
            machine.give(ended(tag(3), internalError), at = 79.75)

            // When: it is due at 80 s
            val stalled = machine.give(TransferEvent.Due, at = 80.0)

            // Then: the one tick takes both: parts 1 and 2 are cancelled and back off, uncounted, until 80.375 s, and
            // part 3, its backoff over, wants its slot
            describe(stalled) shouldBe listOf("cancel 1.1", "cancel 2.1", "want 3.2")
            machine.deadline shouldBe nanos(80.375)
        }

    @Test
    fun `once every running part's body is sent a gate change arms nothing, a body sent behind the hold included`() =
        machineTest {
            // Given: two uploads of two parts with a 60 s stall timeout whose parts run from 0 s: one sent both bodies
            // at 10 s; the other's gate closed at 10 s, and it sent both at 20 s, its watchdog held
            val sent = machine(parts = 2, watchdog = StallWatchdog(nanos(60.0)))
            val sentBehind = machine(parts = 2, watchdog = StallWatchdog(nanos(60.0)))
            listOf(sent, sentBehind).forEach { machine ->
                machine.create()
                machine.startPart(1)
                machine.startPart(2)
            }
            listOf(1, 2).forEach { sent.give(TransferEvent.Progress(tag(it), PART_SIZE), at = 10.0) }
            sentBehind.give(TransferEvent.GateChanged(GateChange.CLOSED), at = 10.0)
            listOf(1, 2).forEach { sentBehind.give(TransferEvent.Progress(tag(it), PART_SIZE), at = 20.0) }

            // When: at 30 s the gate closes, opens again, and the network's and the grant's epochs grow
            val changed = listOf(sent, sentBehind).map { machine ->
                GateChange.entries.flatMap { machine.give(TransferEvent.GateChanged(it), at = 30.0) } to
                    machine.deadline
            }

            // Then: neither asks or arms anything: once every running part's body is sent, the engine's socket
            // timeouts, not the watchdog, bound the wait for S3's answers (§5.19). A Due at 200 s asks nothing, and
            // S3 takes both parts at 300 s, which completes each
            changed shouldBe List(2) { emptyList<TransferAction>() to null }
            listOf(sent, sentBehind).forEach { machine ->
                describe(machine.give(TransferEvent.Due, at = 200.0)).shouldBeEmpty()
                describe(machine.upload(1, at = 300.0)) shouldBe listOf("persist part 1")
                describe(machine.upload(2, at = 300.0)) shouldBe listOf("persist part 2", "complete 1,2")
            }

            // And: an empty file's one part, whose body reports no progress, follows the gate until it ends: a closure
            // at 10 s holds its watchdog, and the reopening at 20 s arms a full interval, until 70 s
            val empty = machine(size = 0, watchdog = StallWatchdog(nanos(60.0)))
            empty.create()
            empty.startPart(1)
            empty.give(TransferEvent.GateChanged(GateChange.CLOSED), at = 10.0)
            empty.deadline.shouldBeNull()
            empty.give(TransferEvent.GateChanged(GateChange.OPENED), at = 20.0)
            empty.deadline shouldBe nanos(70.0)
        }

    @Test
    fun `a block's cut asks again at once for a part or a control request, and leaves its budget as it was`() =
        machineTest {
            // Given: a one-part upload whose part's first three attempts got S3's 500, three of the 1 + 3 attempts its
            // budget counts, and whose fourth runs
            val machine = machine(parts = 1)
            machine.create()
            machine.startPart(1)
            var now = 0.0
            (1..3).forEach { attempt ->
                machine.give(ended(tag(1, attempt), internalError), at = now)
                now = checkNotNull(machine.deadline) / 1e9
                machine.give(TransferEvent.Due, at = now)
                machine.startPart(1, at = now)
            }

            // When: the coordinator cuts its next five attempts short, the network having been blocked for 2 s, each
            // ending failed with the cut's interruption, not countable (§5.8 rule 2), and each granted its slot again
            val cut = AttemptOutcome.Failed(AttemptInterruption.blocked())
            val retried = (4..8).map { attempt ->
                val asked = describe(machine.give(ended(tag(1, attempt), cut, countable = false), at = now))
                val deadline = machine.deadline
                machine.startPart(1, at = now)
                asked to deadline
            }
            val last = machine.give(ended(tag(1, 9), internalError), at = now)

            // Then: each wants the part's slot again at once, with no backoff, for the closed gate to hold; the 500
            // after them is the budget's fourth counted failure, which fails the upload, as it would have with no cut
            retried shouldBe (5..9).map { listOf("want 1.$it") to null }
            describe(last) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish service")

            // Given: uploads whose Create, Complete, ListParts and HeadObject are in flight
            val inFlight = listOf(
                machine(parts = 2).apply { give(TransferEvent.Start, resolved) } to "create",
                machine(parts = 2).apply {
                    create()
                    uploadEveryPart()
                } to "complete 1,2",
                machine(parts = 2).apply {
                    create()
                    uploadEveryPart()
                    answer(failed(400, "InvalidPart"))
                } to "list parts",
                machine(parts = 2).apply {
                    create()
                    uploadEveryPart()
                    answer(failed(404, "NoSuchUpload"))
                } to "head object"
            )

            // When: the coordinator cuts each one's next five attempts short
            // Then: each sends its request again at once, five times, with no backoff and no budget spent
            inFlight.forEach { (control, request) ->
                withClue(request) {
                    val phase = control.phaseName
                    List(5) { describe(control.answer(cut, countable = false)) } shouldBe List(5) { listOf(request) }
                    control.phaseName shouldBe phase
                    control.deadline.shouldBeNull()
                    control.view.controlBudgets shouldBe List(4) { RetryBudget() }
                }
            }
        }

    // Progress

    @Test
    fun `progress counts every part's bytes and never decreases`() = machineTest {
        // Given: an upload of four parts of 5 MiB, all running
        val machine = machine(parts = 4)
        machine.create()
        (1..4).forEach { machine.startPart(it) }

        // When: each reports 2.5 MiB; part 1 gets a 500, and its retry reports 1 MiB; S3 takes part 2
        (1..4).forEach { machine.give(TransferEvent.Progress(tag(it), 5 * MIB / 2)) }
        val half = machine.progress
        machine.give(ended(tag(1), internalError))
        val afterFailure = machine.progress.transferredBytes
        machine.give(TransferEvent.Due, at = 0.25)
        machine.startPart(1, at = 0.25)
        machine.give(TransferEvent.Progress(tag(1, 2), MIB), at = 0.25)
        val afterRetry = machine.progress.transferredBytes
        machine.upload(2, at = 0.25)

        // Then: half of 20 MiB, in progress, with no part pending; the failure and the retry's 1 MiB leave 10 MiB
        // (T9); part 2's completion makes it 11 MiB
        half shouldBe S3TransferProgress(10 * MIB, 20 * MIB, S3TransferState.IN_PROGRESS)
        half.fractionCompleted shouldBe 0.5
        afterFailure shouldBe 10 * MIB
        afterRetry shouldBe 10 * MIB
        machine.progress.transferredBytes shouldBe 11 * MIB
    }

    @Test
    fun `a part's progress is counted within its size`() = machineTest {
        // Given: an upload of two parts of 5 MiB, both running
        val machine = machine(parts = 2)
        machine.create()
        machine.startPart(1)
        machine.startPart(2)

        // When / Then: part 1 reports 3 MiB, then 1 MiB; part 2 reports 1 MiB, then 6 MiB: 3, 3, 4, then 8 MiB of 10
        listOf(
            Triple(1, 3 * MIB, 3 * MIB),
            Triple(1, MIB, 3 * MIB),
            Triple(2, MIB, 4 * MIB),
            Triple(2, 6 * MIB, 8 * MIB)
        )
            .forEach { (part, bytes, shown) ->
                machine.give(TransferEvent.Progress(tag(part), bytes))
                withClue("part $part at $bytes") { machine.progress.transferredBytes shouldBe shown }
            }
        machine.progress.totalBytes shouldBe 10 * MIB
    }

    // Stale events and slots

    @Test
    fun `events of an earlier attempt are ignored`() = machineTest {
        // Given: an upload whose part 1 got a 500, and whose attempt 2 then runs
        val machine = machine(parts = 1)
        machine.create()
        machine.startPart(1)
        machine.give(ended(tag(1), internalError))
        machine.give(TransferEvent.Due, at = 0.25)
        machine.startPart(1, at = 0.25)
        val stale = tag(1, 1)
        val ends = listOf(
            AttemptOutcome.UploadPart(eTag(1)),
            AttemptOutcome.Interrupted,
            internalError,
            failed(403, "AccessDenied")
        )

        // When / Then: attempt 1's progress and ends, given while attempt 2 runs and again once it is stopped by a
        // pause and a resume, ask for nothing and change nothing (T5)
        fun assertIgnored(events: List<TransferEvent>) = events.forEach { event ->
            val view = machine.view
            withClue(event) {
                describe(machine.give(event, at = 0.25)).shouldBeEmpty()
                machine.view shouldBe view
            }
        }
        machine.parts[1]?.state shouldBe PartState.Running(tag(1, 2), 0)
        assertIgnored(listOf(TransferEvent.Progress(stale, MIB)) + ends.map { ended(stale, it) })
        machine.give(pause, resume, at = 0.25)
        machine.parts[1]?.state shouldBe PartState.Stopping(tag(1, 2), nanos(30.25))
        assertIgnored(ends.map { ended(stale, it) })
    }

    @Test
    fun `a slot an upload wants always starts a part`() = machineTest {
        // Given: an upload of five parts, created
        val machine = machine(parts = 5)
        machine.create()

        // When: each slot it wants is granted; then one it never asked for, and one for a part's attempt that runs
        val grants = generateSequence { machine.want }.take(10)
            .map { describe(machine.give(TransferEvent.SlotGranted(it))) }
            .toList()
        val view = machine.view
        val unwanted = listOf(tag(5, 9), tag(3, 1)).map { describe(machine.give(TransferEvent.SlotGranted(it))) }

        // Then: each wanted grant sends the next part and asks for the one after, one at a time, and after the fifth
        // it wants none; the other grants ask for nothing and change nothing, so their slots lapse back (D45)
        grants shouldBe (1..5).map { listOfNotNull("send $it.1", "want ${it + 1}.1".takeIf { _ -> it < 5 }) }
        unwanted.forEach { it.shouldBeEmpty() }
        machine.view shouldBe view
        machine.parts.all.map { it.state }.forEach { it.shouldBeInstanceOf<PartState.Running>() }
    }

    // The records

    @Test
    fun `its records hold what a relaunch needs`() = machineTest {
        // Given: an upload of a 5 MiB part and a 1 MiB one as video/quicktime with camera: X100, SSE-KMS with a key,
        // accelerated, with its own 30 s stall timeout
        val machine = machine(
            parts = 2,
            lastPart = MIB,
            metadata = mapOf("camera" to "X100"),
            accelerate = true,
            sse = S3ServerSideEncryption.awsKms("key-1"),
            stallTimeout = S3StallTimeout.Interval(30.seconds)
        )

        // When: its key resolves, the upload is created, it is paused and resumed, the upload ID's write is done, S3
        // takes both parts, and the Complete returns
        val actions = buildList {
            addAll(machine.give(TransferEvent.Start, resolved))
            addAll(machine.answer(created))
            addAll(machine.give(pause))
            addAll(machine.give(resume))
            addAll(machine.give(savedUploadId))
            (1..2).forEach { part ->
                machine.startPart(part)
                addAll(machine.upload(part))
            }
            addAll(machine.answer(AttemptOutcome.Completed(CompleteOutcome("\"etag-object-2\"", "version-1"))))
        }

        // Then: five records, each with what a relaunch needs: the key, the file and its identity, the content type,
        // the metadata, the encryption, acceleration, the stall timeout, the size and the part size; the first without
        // an upload ID and the rest with mpu-1; the last with the object's ETag and version ID; and each part's record
        val written = actions.filterIsInstance<TransferAction.Persist>()
        written.map { it.reason } shouldBe listOf(
            WriteReason.KEY_RESOLVED,
            WriteReason.UPLOAD_ID,
            WriteReason.PAUSED,
            WriteReason.RESUMED,
            WriteReason.TERMINAL
        )
        written.map { it.record.status } shouldBe listOf(
            TransferStatus.WAITING,
            TransferStatus.WAITING,
            TransferStatus.PAUSED,
            TransferStatus.WAITING,
            TransferStatus.COMPLETED
        )
        written.map { it.confirm } shouldBe listOf(false, true, false, false, false)
        val size = 6 * MIB
        written.map { it.record }.forEach { record ->
            record.id shouldBe id
            record.kind shouldBe TransferKind.UPLOAD_FILE
            record.key shouldBe KEY
            record.localPath shouldBe local
            listOf(
                record.sourceSize,
                record.sourceMtimeNs,
                record.sourceCtimeNs,
                record.sourceInode,
                record.sourceDevice
            )
                .shouldBe(identity(size).let { listOf(it.size, it.mtimeNs, it.ctimeNs, it.inode, it.device) })
            record.contentType shouldBe "video/quicktime"
            record.metadata shouldBe mapOf("camera" to "X100")
            record.sse shouldBe StoredSse("aws:kms", "key-1")
            record.accelerate.shouldBeTrue()
            record.stallTimeout shouldBe S3StallTimeout.Interval(30.seconds)
            record.totalBytes shouldBe size
            record.partSize shouldBe PART_SIZE
            record.lastError.shouldBeNull()
        }
        written.map { it.record.uploadId } shouldBe listOf(null, UPLOAD_ID, UPLOAD_ID, UPLOAD_ID, UPLOAD_ID)
        written.last().record.resultETag shouldBe "\"etag-object-2\""
        written.last().record.resultVersionId shouldBe "version-1"
        actions.filterIsInstance<TransferAction.PersistPart>().map { it.part } shouldBe listOf(
            PartRecord(id, 1, PART_SIZE, eTag(1), updatedAtMs = 0),
            PartRecord(id, 2, MIB, eTag(2), updatedAtMs = 0)
        )
    }

    // The hold (§5.9)

    @Test
    fun `a stop of the hold run asks for nothing in any phase, as its parts are sent in place`() = machineTest {
        // Given: uploads of two parts with a 60 s stall timeout in every phase: not started, resolving its key,
        // creating, backing off before the Create, uploading with part 1 at 1 MiB, uploading with part 1 backing off,
        // paused with part 1 stopped, completing, backing off before the Complete, relisting, confirming, aborting for
        // the Create, aborting for part 1's stopped attempt, and finished
        fun watched() = machine(parts = 2, watchdog = StallWatchdog(nanos(60.0)))
        fun uploading() = watched().also {
            it.create()
            it.startPart(1)
            it.give(TransferEvent.Progress(tag(1), MIB), at = 5.0)
        }
        fun completing() = watched().also {
            it.create()
            it.uploadEveryPart()
        }
        val running = uploading()
        val machines = listOf(
            watched(),
            watched().also { it.give(TransferEvent.Start) },
            watched().also { it.give(TransferEvent.Start, resolved) },
            watched().also {
                it.give(TransferEvent.Start, resolved)
                it.answer(internalError)
            },
            running,
            uploading().also { it.give(ended(tag(1), internalError), at = 6.0) },
            uploading().also { it.give(pause, at = 6.0) },
            completing(),
            completing().also { it.answer(internalError) },
            completing().also { it.answer(failed(400, "InvalidPart")) },
            completing().also { it.answer(failed(404, "NoSuchUpload")) },
            watched().also { it.give(TransferEvent.Start, resolved, cancel) },
            uploading().also { it.give(cancel, at = 6.0) },
            completing().also { it.answer(AttemptOutcome.Completed(CompleteOutcome("\"etag-object-2\"", null))) }
        )
        val before = machines.map { Triple(it.view, it.progress, it.deadline) }

        // When: WorkManager stops the hold run that kept the process (§5.9)
        val actions = machines.map { it.holdStopped() }

        // Then: none asks for a checkpoint, a record or anything else, and none changes: its parts are regions of its
        // source sent in place, each one S3 took is written as it came, and its record holds the upload ID; the
        // running part runs on, still watched from its last report
        actions.forEach { it.shouldBeEmpty() }
        machines.map { Triple(it.view, it.progress, it.deadline) } shouldBe before
        before.map { it.first.phase::class.simpleName } shouldBe listOf(
            "Idle",
            "Resolving",
            "Creating",
            "CreatingBackoff",
            "Uploading",
            "Uploading",
            "Paused",
            "Completing",
            "CompletingBackoff",
            "Relisting",
            "Confirming",
            "Aborting",
            "Aborting",
            "Finished"
        )
        running.deadline shouldBe nanos(55.0)
    }

    // The Complete and what decides it (D42, MC 22)

    @Test
    fun `a Complete that fails for a network drop is sent again`() = machineTest {
        // Given: an upload of two parts, whose part 1 needed a retry, completing at 0.25 s
        val machine = machine(parts = 2)
        machine.create()
        machine.startPart(1)
        machine.give(ended(tag(1), internalError))
        machine.startPart(2)
        machine.upload(2)
        machine.give(TransferEvent.Due, at = 0.25)
        machine.startPart(1, at = 0.25)
        machine.upload(1, at = 0.25)

        // When: the Complete fails twice without a response, as after a short network drop, each sent again once its
        // backoff ends, then returns
        val first = machine.answer(noResponse, at = 0.25)
        val firstWait = machine.deadline
        val waiting = machine.progress
        val early = machine.give(TransferEvent.Due, at = 0.5)
        val second = machine.give(TransferEvent.Due, at = 0.625)
        val sentState = machine.progress.state
        machine.answer(noResponse, at = 0.625)
        val secondWait = machine.deadline
        val third = machine.give(TransferEvent.Due, at = 1.375)
        val completed = machine.answer(AttemptOutcome.Completed(CompleteOutcome("\"etag-object-2\"", null)), at = 1.4)

        // Then: each failure waits half to all of its bound, 0.375 s, then 0.75 s, on the Complete's own count, which
        // part 1's retry didn't spend, with every byte counted, waiting (MC 22); a Due before the backoff's end asks
        // for nothing, and each backoff's end sends the Complete again, in progress; it completes, and nothing is
        // aborted
        describe(first).shouldBeEmpty()
        firstWait shouldBe nanos(0.625)
        waiting shouldBe S3TransferProgress(10 * MIB, 10 * MIB, S3TransferState.WAITING)
        describe(early).shouldBeEmpty()
        describe(second) shouldBe listOf("complete 1,2")
        sentState shouldBe S3TransferState.IN_PROGRESS
        secondWait shouldBe nanos(1.375)
        describe(third) shouldBe listOf("complete 1,2")
        describe(completed) shouldBe listOf("persist completed TERMINAL", "finish completed")
        machine.view.controlBudgets[1] shouldBe RetryBudget(transient = 2)
    }

    @Test
    fun `a Complete is sent at most ten times`() = machineTest {
        // Given: two uploads of two parts, completing
        val throttled = machine(parts = 2)
        throttled.create()
        throttled.uploadEveryPart()
        val denied = throttled.deepCopy() as MultipartUploadMachine

        // When: the first's Complete gets S3's 503 SlowDown ten times, each sent again once its backoff ends; the
        // second's gets S3's 403 AccessDenied
        val failures = failTimes(throttled, failed(503, "SlowDown"), times = 10)
        val refused = denied.answer(failed(403, "AccessDenied"))

        // Then: throttling counts toward the Complete's one count, 1 + 9: the first nine ask for nothing and wait
        // 0.375, 0.75, 1.5, 3, 6, 12, 15, 15 and 15 s, half to all of each bound, each followed by the Complete again;
        // the tenth fails the upload with S3's 503 SlowDown and aborts mpu-1; the 403 does so at once
        failures.dropLast(1).map { it.wait } shouldBe
            listOf(0.375, 0.75, 1.5, 3.0, 6.0, 12.0, 15.0, 15.0, 15.0).map(::nanos)
        failures.dropLast(1).forEach {
            describe(it.actions).shouldBeEmpty()
            it.resent shouldBe listOf("complete 1,2")
        }
        describe(failures.last().actions) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish service")
        val error = finishedError(failures.last().actions).shouldNotBeNull()
        error.statusCode shouldBe 503
        error.s3ErrorCode shouldBe "SlowDown"
        describe(refused) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish access_denied")
        finishedError(refused)?.s3ErrorCode shouldBe "AccessDenied"
    }

    @Test
    fun `a Complete with NoSuchUpload is confirmed with HeadObject`() = machineTest {
        // Given: an upload of two parts with S3's ETags, completing
        val found = machine(parts = 2)
        found.create()
        found.uploadEveryPart(hexETags = true)

        // When: the Complete comes back NoSuchUpload, as when an earlier Complete's answer was lost; then, afresh,
        // HeadObject finds the object the upload made, or one whose ETag ends in -13, or fails for good
        val asked = found.answer(failed(404, "NoSuchUpload"))
        val phase = found.phaseName
        val state = found.progress.state
        val deadline = found.deadline
        val budget = found.view.controlBudgets[1]
        val other = found.deepCopy() as MultipartUploadMachine
        val refused = found.deepCopy() as MultipartUploadMachine
        val completed = found.answer(AttemptOutcome.Headed(madeBy(parts = 2)))
        val notOurs = other.answer(AttemptOutcome.Headed(madeBy(parts = 2).copy(eTag = "\"abc-13\"")))
        val unknown = refused.answer(failed(403, "AccessDenied"))

        // Then: it asks HeadObject of the key and waits, with no deadline, the Complete's budget unspent; the object
        // completes the upload with HeadObject's ETag and version ID; the other object and the failure fail it with
        // the NoSuchUpload; S3 has no such upload, so none keeps an upload ID or aborts one
        describe(asked) shouldBe listOf("head object")
        asked.single().shouldBeInstanceOf<TransferAction.StartAttempt>().request shouldBe
            AttemptRequest.Head(HeadRequest(target))
        phase shouldBe "confirming"
        state shouldBe S3TransferState.WAITING
        deadline.shouldBeNull()
        budget shouldBe RetryBudget()
        describe(completed) shouldBe listOf("persist completed TERMINAL", "finish completed")
        val item = completedItem(completed).shouldNotBeNull()
        item.eTag shouldBe madeBy(parts = 2).eTag
        item.versionId shouldBe "version-1"
        item.size shouldBe 10 * MIB
        listOf(notOurs, unknown).forEach { actions ->
            describe(actions) shouldBe listOf("persist failed TERMINAL", "finish not_found")
            finishedError(actions)?.s3ErrorCode shouldBe "NoSuchUpload"
        }
        (records(completed) + records(notOurs) + records(unknown)).forEach { it.uploadId.shouldBeNull() }
    }

    @Test
    fun `HeadObject takes only an object this upload made`() = machineTest {
        // Given: an upload of two parts with S3's ETags whose Complete came back NoSuchUpload, and one whose parts'
        // ETags aren't S3's hex; and HeadObject's objects, the upload's dated at its start
        val confirming = machine(parts = 2).also {
            it.create()
            it.uploadEveryPart(hexETags = true)
            it.answer(failed(404, "NoSuchUpload"))
        }
        val unmatched = machine(parts = 2).also {
            it.create()
            it.uploadEveryPart()
            it.answer(failed(404, "NoSuchUpload"))
        }
        val ours = checkNotNull(madeBy(parts = 2).eTag)
        val skew = MultipartUploadMachine.CLOCK_SKEW_ALLOWANCE_MS
        val rows = listOf(
            Triple("another size", madeBy(parts = 2).copy(size = 10 * MIB + 1), false),
            Triple("no size", madeBy(parts = 2).copy(size = null), false),
            Triple("an hour before", madeBy(parts = 2).copy(lastModifiedMs = START_MS - 3_600_000), false),
            Triple("15 minutes and 1 ms before", madeBy(parts = 2).copy(lastModifiedMs = START_MS - skew - 1), false),
            Triple("no date", madeBy(parts = 2).copy(lastModifiedMs = null), false),
            Triple("no ETag", madeBy(parts = 2).copy(eTag = null), false),
            Triple(
                "another ETag of 2 parts",
                madeBy(parts = 2).copy(eTag = "\"5d41402abc4b2a76b9719d911017c592-2\""),
                false
            ),
            Triple("15 minutes before", madeBy(parts = 2).copy(lastModifiedMs = START_MS - skew), true),
            Triple("10 minutes before", madeBy(parts = 2).copy(lastModifiedMs = START_MS - 600_000), true),
            Triple("in capitals", madeBy(parts = 2).copy(eTag = ours.uppercase()), true),
            Triple("unquoted", madeBy(parts = 2).copy(eTag = ours.trim('"')), true)
        )

        // When / Then: each, afresh, completes the upload only with the upload's own object, the ETag its parts make,
        // in either case and quoted or not, of its size, dated no earlier than 15 minutes before its start; a size,
        // date or ETag S3 didn't send, which the transport reads as none (PR 19), takes no object, as in Swift; the
        // other upload, whose parts' ETags make none, takes no object, even one of as many parts
        rows.forEach { (name, head, taken) ->
            val machine = confirming.deepCopy() as MultipartUploadMachine
            withClue(name) {
                describe(machine.answer(AttemptOutcome.Headed(head))).last() shouldBe
                    if (taken) "finish completed" else "finish not_found"
            }
        }
        describe(unmatched.answer(AttemptOutcome.Headed(madeBy(parts = 2).copy(eTag = "\"abc-2\"")))) shouldBe
            listOf("persist failed TERMINAL", "finish not_found")
    }

    @Test
    fun `the multipart ETag is the MD5 of its parts' digests`() {
        // Given: the MD5s of "hello" and "world" as part ETags, quoted or not, in either case
        val hello = "5d41402abc4b2a76b9719d911017c592"
        val world = "7d793037a0760186574b0282f2f435e7"
        fun parts(vararg eTags: String) = eTags.mapIndexed { index, eTag -> CompletedPart(index + 1, eTag) }

        // When / Then: both give 065947336a2f2a95ba8899f3675c3be6-2, the first alone
        // 62109206880d38a4010a98e11243924a-1, as the fixture computes it apart; an ETag of 31 or 33 digits, one with a
        // character that isn't hex, a multipart ETag or an empty one, and no parts give none
        MultipartUploadMachine.multipartETag(parts("\"$hello\"", "\"$world\"")) shouldBe
            "065947336a2f2a95ba8899f3675c3be6-2"
        MultipartUploadMachine.multipartETag(parts(hello.uppercase(), world)) shouldBe
            "065947336a2f2a95ba8899f3675c3be6-2"
        MultipartUploadMachine.multipartETag(parts(hello)) shouldBe "62109206880d38a4010a98e11243924a-1"
        multipartETag(listOf("\"$hello\"", world)) shouldBe "065947336a2f2a95ba8899f3675c3be6-2"
        listOf(hello.dropLast(1), hello + "0", "+" + hello.drop(1), "abc-2", "").forEach { eTag ->
            withClue(eTag) { MultipartUploadMachine.multipartETag(parts(eTag, world)).shouldBeNull() }
        }
        MultipartUploadMachine.multipartETag(emptyList()).shouldBeNull()
    }

    @Test
    fun `a cancel while confirming lets HeadObject decide`() = machineTest {
        // Given: uploads of two parts with S3's ETags: one whose Complete came back NoSuchUpload, and one completing
        val completing = machine(parts = 2).also {
            it.create()
            it.uploadEveryPart(hexETags = true)
        }
        val confirming = (completing.deepCopy() as MultipartUploadMachine).also {
            it.answer(failed(404, "NoSuchUpload"))
        }

        // When: the first is cancelled; the other is cancelled while completing, and its Complete then comes back
        // NoSuchUpload; for each, HeadObject finds the upload's object, or another, or fails for good; and, afresh,
        // the first is paused and resumed, then paused again before HeadObject finds the upload's object
        val cancelled = confirming.deepCopy() as MultipartUploadMachine
        val cancelActions = cancelled.give(cancel)
        val cancelledPhase = cancelled.phaseName
        val cancelledState = cancelled.progress.state
        val cancelledFirst = completing.deepCopy() as MultipartUploadMachine
        cancelledFirst.give(cancel)
        val asked = cancelledFirst.answer(failed(404, "NoSuchUpload"))
        val askedPhase = cancelledFirst.phaseName
        val outcomes = listOf(cancelled, cancelledFirst).map { machine ->
            listOf(
                AttemptOutcome.Headed(madeBy(parts = 2)),
                AttemptOutcome.Headed(madeBy(parts = 2).copy(eTag = "\"abc-13\"")),
                failed(403, "AccessDenied")
            ).map { outcome -> (machine.deepCopy() as MultipartUploadMachine).answer(outcome) }
        }
        val paused = confirming.deepCopy() as MultipartUploadMachine
        val pausedActions = paused.give(pause)
        val pausedState = paused.progress.state
        val resumedActions = paused.give(resume)
        val resumedState = paused.progress.state
        paused.give(pause)
        val completedWhilePaused = paused.answer(AttemptOutcome.Headed(madeBy(parts = 2)))

        // Then: the cancel asks for nothing, the upload waiting, and the Complete cancelled first asks for HeadObject,
        // sent after the cancel; the upload's object completes each; another object, or a failed HeadObject, ends each
        // cancelled, with no upload ID and no abort; paused, it shows paused, a resume shows it waiting again, and
        // HeadObject still decides: the object completes the paused upload
        describe(cancelActions).shouldBeEmpty()
        cancelledPhase shouldBe "confirming cancelled"
        cancelledState shouldBe S3TransferState.WAITING
        describe(asked) shouldBe listOf("head object")
        askedPhase shouldBe "confirming after the cancel"
        outcomes.forEach { (ours, other, failure) ->
            describe(ours) shouldBe listOf("persist completed TERMINAL", "finish completed")
            listOf(other, failure).forEach { actions ->
                describe(actions) shouldBe listOf("persist cancelled TERMINAL", "finish cancelled")
                records(actions).single().uploadId.shouldBeNull()
            }
        }
        describe(pausedActions).shouldBeEmpty()
        pausedState shouldBe S3TransferState.PAUSED
        describe(resumedActions).shouldBeEmpty()
        resumedState shouldBe S3TransferState.WAITING
        describe(completedWhilePaused) shouldBe listOf("persist completed TERMINAL", "finish completed")
    }

    @Test
    fun `a HeadObject sent after a cancel decides at its first failure, an uncounted one included`() = machineTest {
        // Given: uploads of two parts with S3's ETags: one cancelled while completing, whose Complete then came back
        // NoSuchUpload, so it asks HeadObject after the cancel; and one confirming, cancelled while its HeadObject runs
        val completing = machine(parts = 2).also {
            it.create()
            it.uploadEveryPart(hexETags = true)
        }
        val afterCancel = (completing.deepCopy() as MultipartUploadMachine).also {
            it.give(cancel)
            it.answer(failed(404, "NoSuchUpload"))
        }
        val inFlight = (completing.deepCopy() as MultipartUploadMachine).also {
            it.answer(failed(404, "NoSuchUpload"))
            it.give(cancel)
        }

        // When: each HeadObject gets no response from an attempt that wasn't countable (D43), as on a network that
        // drops every request; the second's is sent again at its backoff's end, and fails the same way
        val ended = afterCancel.answer(noResponse, countable = false)
        val waiting = inFlight.answer(noResponse, countable = false)
        val wait = inFlight.deadline
        val spent = inFlight.view.controlBudgets[3]
        val resent = inFlight.give(TransferEvent.Due, at = 0.375)
        val resentPhase = inFlight.phaseName
        val endedLater = inFlight.answer(noResponse, at = 0.375, countable = false)

        // Then: the HeadObject sent after the cancel ends the upload cancelled at its failure, as Swift's does, with no
        // upload ID and no abort, since S3 has no such upload; the one in flight at the cancel waits 0.375 s,
        // uncounted, and the one its backoff's end sends decides the same way, as one more Complete after a cancel
        // does: an uncounted failure never spends a budget, so it can't keep a cancelled upload going
        listOf(ended, endedLater).forEach { actions ->
            describe(actions) shouldBe listOf("persist cancelled TERMINAL", "finish cancelled")
            records(actions).single().uploadId.shouldBeNull()
        }
        describe(waiting).shouldBeEmpty()
        wait shouldBe nanos(0.375)
        spent shouldBe RetryBudget(uncounted = 1)
        describe(resent) shouldBe listOf("head object")
        resentPhase shouldBe "confirming after the cancel"
    }

    @Test
    fun `a HeadObject that fails is retried on its own budget, then the NoSuchUpload stands`() = machineTest {
        // Given: an upload whose Complete got a 500, spending some of its budget, then came back NoSuchUpload when sent
        // again at 0.375 s, asking HeadObject
        val machine = machine(parts = 2)
        machine.create()
        machine.uploadEveryPart()
        machine.answer(internalError)
        machine.give(TransferEvent.Due, at = 0.375)
        machine.answer(failed(404, "NoSuchUpload"), at = 0.375)
        val completeSpent = machine.view.controlBudgets[1]
        val denied = machine.deepCopy() as MultipartUploadMachine

        // When: HeadObject gets four 500s, each sent again once its backoff ends; and, afresh, a 500, then a 403 when
        // sent again
        val failures = failTimes(machine, internalError, times = 4, from = 0.375)
        val headSpent = machine.view.controlBudgets[3]
        val waiting = denied.answer(internalError, at = 0.375)
        val waitingPhase = denied.phaseName
        val waitingState = denied.progress.state
        denied.give(TransferEvent.Due, at = 0.625)
        val refused = denied.answer(failed(403, "AccessDenied"), at = 0.625)

        // Then: HeadObject's budget is its own, full where the Complete's was spent, and each 500 spends it: the first
        // three wait 0.25, 0.5 and 1 s, waiting, and each backoff's end asks again; whether S3 made the object isn't
        // known, so the fourth 500, and the 403, let the NoSuchUpload stand, with nothing aborted
        completeSpent shouldBe RetryBudget(transient = 1)
        headSpent shouldBe RetryBudget(transient = 4)
        failures.map { it.wait } shouldBe listOf(nanos(0.25), nanos(0.5), nanos(1.0), null)
        failures.map { it.resent } shouldBe List(3) { listOf("head object") } + listOf(emptyList())
        (failures.take(3).map { it.actions } + listOf(waiting)).forEach { describe(it).shouldBeEmpty() }
        waitingPhase shouldBe "confirming backoff"
        waitingState shouldBe S3TransferState.WAITING
        listOf(failures.last().actions, refused).forEach { actions ->
            describe(actions) shouldBe listOf("persist failed TERMINAL", "finish not_found")
            finishedError(actions)?.s3ErrorCode shouldBe "NoSuchUpload"
        }
    }

    @Test
    fun `HeadObject dates the object from the upload's start`() = machineTest {
        // Given: an upload that starts at 0 s, its key, its Create, its parts and its Complete all an hour later, the
        // Complete coming back NoSuchUpload
        val machine = machine(parts = 2)
        machine.give(TransferEvent.Start)
        machine.give(resolved, at = 3_600.0)
        machine.answer(created, at = 3_600.0)
        machine.give(savedUploadId, at = 3_600.0)
        machine.uploadEveryPart(at = 3_600.0, hexETags = true)
        machine.answer(failed(404, "NoSuchUpload"), at = 3_600.0)

        // When: HeadObject reads the object of the upload's parts and size that S3 dated a second after the start
        val early = madeBy(parts = 2).copy(lastModifiedMs = START_MS + 1_000)
        val actions = machine.answer(AttemptOutcome.Headed(early), at = 3_600.0)

        // Then: it is taken: the rule counts from the start, not from the Create or the Complete (§5.7)
        describe(actions) shouldBe listOf("persist completed TERMINAL", "finish completed")
    }

    @Test
    fun `an InvalidPart Complete lists the parts and completes again with S3's ETags`() = machineTest {
        // Given: an upload of three parts whose Complete came back InvalidPart, as after a late write of an earlier
        // attempt replaced part 2 (§5.22)
        val machine = machine(parts = 3)
        machine.create()
        machine.uploadEveryPart()
        val listing = machine.answer(failed(400, "InvalidPart"))
        val listingState = machine.progress.state

        // When: ListParts lists every part at the plan's size, part 2 with another ETag, then the Complete returns
        val listed = machine.answer(AttemptOutcome.PartsListed(listedParts(3, late = 2)))
        val completed = machine.answer(AttemptOutcome.Completed(CompleteOutcome("\"etag-object-3\"", null)))

        // Then: it lists the upload's parts, waiting while no bytes move, writes part 2's ETag as S3 has it, and
        // completes with S3's ETags; the upload completes, and nothing is aborted
        describe(listing) shouldBe listOf("list parts")
        listing.single().shouldBeInstanceOf<TransferAction.StartAttempt>().request shouldBe
            AttemptRequest.ListParts(ListPartsRequest(target, UPLOAD_ID))
        listingState shouldBe S3TransferState.WAITING
        describe(listed) shouldBe listOf("persist part 2", "complete 1,2,3")
        listed.first().shouldBeInstanceOf<TransferAction.PersistPart>().part.eTag shouldBe "\"etag-2-late\""
        listed.last().shouldBeInstanceOf<TransferAction.StartAttempt>().request
            .shouldBeInstanceOf<AttemptRequest.Complete>().request.parts shouldBe
            listOf(CompletedPart(1, eTag(1)), CompletedPart(2, "\"etag-2-late\""), CompletedPart(3, eTag(3)))
        describe(completed) shouldBe listOf("persist completed TERMINAL", "finish completed")
    }

    @Test
    fun `an InvalidPart is repaired once, and only when S3 holds every part, none at another size`() = machineTest {
        // Given: uploads of three parts whose Complete came back InvalidPart, listing their parts
        fun relisting() = machine(parts = 3).also {
            it.create()
            it.uploadEveryPart()
            it.answer(failed(400, "InvalidPart"))
        }
        val listings = listOf(
            listedParts(3).dropLast(1),
            listedParts(3).map { if (it.number == 2) it.copy(size = PART_SIZE - 1) else it },
            listedParts(3).map { if (it.number == 3) it.copy(eTag = "") else it }
        )
        val unsized = listedParts(3, late = 2).map { if (it.number == 1) it else it.copy(size = null) }

        // When: ListParts lacks a part, holds one at another size, or one without an ETag; afresh, it lists parts 2
        // and 3 without their sizes, which the transport reads as none (PR 19); and, afresh, the Complete after a
        // good listing comes back InvalidPart again
        val refused = listings.map { describe(relisting().answer(AttemptOutcome.PartsListed(it))) }
        val taken = relisting().answer(AttemptOutcome.PartsListed(unsized))
        val twice = relisting()
        twice.answer(AttemptOutcome.PartsListed(listedParts(3, late = 2)))
        val second = twice.answer(failed(400, "InvalidPart"))

        // Then: none of the first three is this plan's, so the upload fails with the InvalidPart and is aborted; a
        // part listed without its size counts, as Swift's reconcile takes one, so the Complete goes again with part
        // 2's ETag as S3 has it; the second InvalidPart isn't listed again
        refused.forEach { it shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish service") }
        describe(taken) shouldBe listOf("persist part 2", "complete 1,2,3")
        taken.first().shouldBeInstanceOf<TransferAction.PersistPart>().part.eTag shouldBe "\"etag-2-late\""
        describe(second) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish service")
        finishedError(second)?.s3ErrorCode shouldBe "InvalidPart"
    }

    @Test
    fun `a ListParts that fails is retried on its own budget, then the InvalidPart stands`() = machineTest {
        // Given: three uploads whose Complete got a 500, spending some of its budget, then came back InvalidPart when
        // sent again at 0.375 s, listing their parts
        val machine = machine(parts = 2)
        machine.create()
        machine.uploadEveryPart()
        machine.answer(internalError)
        machine.give(TransferEvent.Due, at = 0.375)
        machine.answer(failed(400, "InvalidPart"), at = 0.375)
        val completeSpent = machine.view.controlBudgets[1]
        val denied = machine.deepCopy() as MultipartUploadMachine
        val gone = machine.deepCopy() as MultipartUploadMachine

        // When: ListParts gets four 500s, each sent again once its backoff ends; afresh, a 500, then a 403 when sent
        // again, as when the app's policy lacks s3:ListMultipartUploadParts; and, afresh, S3 has no such upload
        val failures = failTimes(machine, internalError, times = 4, from = 0.375)
        val listSpent = machine.view.controlBudgets[2]
        val waiting = denied.answer(internalError, at = 0.375)
        val waitingPhase = denied.phaseName
        val waitingState = denied.progress.state
        denied.give(TransferEvent.Due, at = 0.625)
        val refused = denied.answer(failed(403, "AccessDenied"), at = 0.625)
        val noUpload = gone.answer(failed(404, "NoSuchUpload"), at = 0.375)

        // Then: ListParts' budget is its own, full where the Complete's was spent, and each 500 spends it: the first
        // three wait 0.25, 0.5 and 1 s, waiting, and each backoff's end lists again; the fourth 500, and the 403, let
        // the InvalidPart stand: the upload fails with it, aborted, unless S3 no longer has the upload
        completeSpent shouldBe RetryBudget(transient = 1)
        listSpent shouldBe RetryBudget(transient = 4)
        failures.map { it.wait } shouldBe listOf(nanos(0.25), nanos(0.5), nanos(1.0), null)
        failures.map { it.resent } shouldBe List(3) { listOf("list parts") } + listOf(emptyList())
        (failures.take(3).map { it.actions } + listOf(waiting)).forEach { describe(it).shouldBeEmpty() }
        waitingPhase shouldBe "relisting backoff"
        waitingState shouldBe S3TransferState.WAITING
        listOf(failures.last().actions, refused).forEach { actions ->
            describe(actions) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish service")
            finishedError(actions)?.s3ErrorCode shouldBe "InvalidPart"
        }
        describe(noUpload) shouldBe listOf("persist failed TERMINAL", "finish service")
    }

    @Test
    fun `a cancel while relisting ends the upload at once`() = machineTest {
        // Given: an upload whose Complete came back InvalidPart, listing its parts
        val machine = machine(parts = 2)
        machine.create()
        machine.uploadEveryPart()
        machine.answer(failed(400, "InvalidPart"))

        // When
        val actions = machine.give(cancel)

        // Then: S3 refused the Complete, so the cancel ends the upload: it cancels ListParts and aborts mpu-1
        describe(actions) shouldBe listOf("cancel 0.3", "persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")
    }

    // The Create's budget

    @Test
    fun `a Create that fails transiently is retried on its own budget`() = machineTest {
        // Given: three uploads whose Create is in flight
        val machine = machine(parts = 2)
        machine.give(TransferEvent.Start, resolved)
        val denied = machine.deepCopy() as MultipartUploadMachine
        val failing = machine.deepCopy() as MultipartUploadMachine

        // When: the Create gets S3's 503 SlowDown and is sent again at the backoff's end, then returns; afresh, it
        // gets a 403; and, afresh, four 500s, each sent again once its backoff ends
        val throttled = machine.answer(failed(503, "SlowDown"))
        val waiting = machine.progress.state
        val wait = machine.deadline
        val again = machine.give(TransferEvent.Due, at = 0.25)
        val createdActions = machine.answer(created, at = 0.25)
        val deniedActions = denied.answer(failed(403, "AccessDenied"))
        val failures = failTimes(failing, internalError, times = 4)

        // Then: the throttled Create waits 0.25 s, waiting, on throttling's count, then goes again as its second
        // attempt, and the upload is created; the 403 fails it with no upload to abort; each 500 spends the Create's
        // budget, the first three waiting 0.25, 0.5 and 1 s before it goes again, and the fourth fails the upload,
        // with nothing to abort
        describe(throttled).shouldBeEmpty()
        waiting shouldBe S3TransferState.WAITING
        wait shouldBe nanos(0.25)
        describe(again) shouldBe listOf("create")
        again.single().shouldBeInstanceOf<TransferAction.StartAttempt>().tag shouldBe tag(0, 2)
        describe(createdActions) shouldBe listOf("persist waiting UPLOAD_ID confirmed")
        machine.view.controlBudgets[0] shouldBe RetryBudget(throttled = 1)
        describe(deniedActions) shouldBe listOf("persist failed TERMINAL", "finish access_denied")
        failing.view.controlBudgets[0] shouldBe RetryBudget(transient = 4)
        failures.map { it.wait } shouldBe listOf(nanos(0.25), nanos(0.5), nanos(1.0), null)
        failures.map { it.resent } shouldBe List(3) { listOf("create") } + listOf(emptyList())
        failures.take(3).forEach { describe(it.actions).shouldBeEmpty() }
        describe(failures.last().actions) shouldBe listOf("persist failed TERMINAL", "finish service")
    }

    @Test
    fun `a pause while the Create backs off or fails pauses the upload before it, and a resume refills its budget`() =
        machineTest {
            // Given: an upload whose Create got a 500 and backs off, one paused while its Create is in flight, and one
            // whose Create got a 500 at 0 s and was sent again at 0.25 s
            val backingOff = machine(parts = 2)
            backingOff.give(TransferEvent.Start, resolved)
            backingOff.answer(internalError)
            val inFlight = machine(parts = 2)
            inFlight.give(TransferEvent.Start, resolved, pause)
            val resent = machine(parts = 2)
            resent.give(TransferEvent.Start, resolved)
            resent.answer(internalError)
            resent.give(TransferEvent.Due, at = 0.25)

            // When: the first is paused and resumed, and its Create fails again; the second's Create fails, and it is
            // resumed; the third is paused and resumed while its second Create runs, which then gets a 500 at 0.25 s
            val paused = backingOff.give(pause)
            val pausedDeadline = backingOff.deadline
            val resumed = backingOff.give(resume)
            backingOff.answer(internalError)
            val failedWhilePaused = inFlight.answer(internalError)
            val pausedPhase = inFlight.phaseName
            val resumedInFlight = inFlight.give(resume)
            val pausedWhileCreating = resent.give(pause, at = 0.25)
            val resumedWhileCreating = resent.give(resume, at = 0.25)
            resent.answer(internalError, at = 0.25)

            // Then: with no Create in flight, the first is paused before it, with no deadline, and its resume sends it
            // from a full budget; the second's failure leaves it paused before its Create, which its resume sends; the
            // third's pause and resume write their records, and the resume gives the Create in flight a full budget,
            // so its 500 is that budget's first, waiting 0.25 s
            describe(paused) shouldBe listOf("persist paused PAUSED")
            pausedDeadline.shouldBeNull()
            describe(resumed) shouldBe listOf("persist waiting RESUMED", "create")
            backingOff.view.controlBudgets[0] shouldBe RetryBudget(transient = 1)
            describe(failedWhilePaused).shouldBeEmpty()
            pausedPhase shouldBe "paused"
            describe(resumedInFlight) shouldBe listOf("persist waiting RESUMED", "create")
            describe(pausedWhileCreating) shouldBe listOf("persist paused PAUSED")
            describe(resumedWhileCreating) shouldBe listOf("persist waiting RESUMED")
            resent.view.controlBudgets[0] shouldBe RetryBudget(transient = 1)
            resent.deadline shouldBe nanos(0.5)
        }

    @Test
    fun `a control request's attempt ended interrupted, unstopped, is a counted failure`() = machineTest {
        // Given: an upload whose Create is in flight, and one whose Complete is
        val creating = machine(parts = 2).also { it.give(TransferEvent.Start, resolved) }
        val completing = machine(parts = 2).also {
            it.create()
            it.uploadEveryPart()
        }

        // When: each attempt ends interrupted, though the machine stopped neither, and not countable
        val create = creating.answer(AttemptOutcome.Interrupted, countable = false)
        val complete = completing.answer(AttemptOutcome.Interrupted, countable = false)

        // Then: each was cancelled from outside, a counted transient failure (§5.5): the Create waits 0.25 s on its
        // own budget, and the Complete 0.375 s on its own count
        describe(create).shouldBeEmpty()
        creating.phaseName shouldBe "creating backoff"
        creating.deadline shouldBe nanos(0.25)
        creating.view.controlBudgets[0] shouldBe RetryBudget(transient = 1)
        describe(complete).shouldBeEmpty()
        completing.phaseName shouldBe "completing backoff"
        completing.deadline shouldBe nanos(0.375)
        completing.view.controlBudgets[1] shouldBe RetryBudget(transient = 1)
    }

    // Startup cleanup, and answers it didn't ask for

    @Test
    fun `startup cleanup's Fail ends the upload as a cancel would, but not while S3 decides`() = machineTest {
        // Given: uploads resolving, creating, uploading with part 1 running, completing, and waiting to send its
        // Complete again; the source changed
        val changed = AmplifyS3LocalFileException("The file to upload changed.", "Start the upload again.")
        val fail = TransferEvent.Fail(changed)
        val resolving = machine(parts = 2).also { it.give(TransferEvent.Start) }
        val creating = machine(parts = 2).also { it.give(TransferEvent.Start, resolved) }
        val uploading = machine(parts = 2).also {
            it.create()
            it.startPart(1)
        }
        val completing = machine(parts = 2).also {
            it.create()
            it.uploadEveryPart()
        }
        val backingOff = (completing.deepCopy() as MultipartUploadMachine).also { it.answer(internalError) }

        // When: each gets cleanup's Fail; the Create returns, and part 1's stopped attempt ends; the Complete's backoff
        // ends at 0.375 s
        val failedResolving = resolving.give(fail)
        val failedCreating = creating.give(fail)
        val afterCreate = creating.answer(created)
        val failedUploading = uploading.give(fail)
        val afterPart = uploading.give(ended(tag(1), AttemptOutcome.Interrupted, countable = false))
        val failedCompleting = completing.give(fail)
        val failedBackingOff = backingOff.give(fail)
        val resent = backingOff.give(TransferEvent.Due, at = 0.375)

        // Then: each fails with the cleanup's error as a cancel would end it, the terminal record written at once and
        // again at the finish; the Create's upload and the uploading one are aborted once their requests end; S3 has
        // taken every part of the upload completing and of the one waiting to send its Complete again, so the source's
        // change no longer matters: the Complete in flight decides, and the waiting one is sent at its backoff's end,
        // as Swift's slot 27 leaves a Complete to decide
        describe(failedResolving) shouldBe listOf("finish local_file")
        describe(failedCreating) shouldBe listOf("persist failed TERMINAL")
        describe(afterCreate) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish local_file")
        describe(failedUploading) shouldBe listOf("persist failed TERMINAL", "stop 1.1", "cancel 2.1")
        describe(afterPart) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish local_file")
        describe(failedCompleting).shouldBeEmpty()
        completing.phaseName shouldBe "completing"
        describe(failedBackingOff).shouldBeEmpty()
        describe(resent) shouldBe listOf("complete 1,2")
    }

    @Test
    fun `an answer to a request it didn't send fails the upload`() = machineTest {
        // Given: an upload whose part 1 runs, and two uploads completing
        val uploading = machine(parts = 2).also {
            it.create()
            it.startPart(1)
        }
        val completing = machine(parts = 2).also {
            it.create()
            it.uploadEveryPart()
        }
        val createdElsewhere = completing.deepCopy() as MultipartUploadMachine

        // When: part 1's attempt answers as a PutObject; one Complete answers as a GetObject, and the other with a
        // Create's upload ID
        val put = uploading.give(ended(tag(1), AttemptOutcome.Put(PutOutcome("\"etag\"", null))))
        val get = completing.answer(AttemptOutcome.Get(GetOutcome(response(), 0)))
        val create = createdElsewhere.answer(AttemptOutcome.Created("mpu-2"))

        // Then: each is the coordinator's bug, which fails the upload with unknown and aborts it; an upload ID a
        // stray answer names is aborted too (T8)
        describe(put) shouldBe listOf("cancel 2.1", "persist failed TERMINAL", "abort mpu-1", "finish unknown")
        describe(get) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish unknown")
        describe(create) shouldBe listOf("abort mpu-2", "persist failed TERMINAL", "abort mpu-1", "finish unknown")
        finishedError(put)?.message shouldBe "The upload got an answer to a request it didn't send."
    }

    @Test
    fun `a Create answered without an upload ID fails the upload`() = machineTest {
        // Given: two uploads whose Create is in flight
        val machine = machine(parts = 2)
        machine.give(TransferEvent.Start, resolved)
        val viaTransport = machine.deepCopy() as MultipartUploadMachine

        // When: S3, or an endpoint the app set, answers the Create without an upload ID: as the transport fails a
        // missing or empty one (PR 19), and, afresh, with a whitespace-only one, which the transport's empty check
        // passes and the machine's guard refuses
        val missing = TransportErrors.missingUploadId()
        val failed = viaTransport.answer(AttemptOutcome.Failed(missing))
        val actions = machine.answer(AttemptOutcome.Created(" "))

        // Then: either way the upload fails at once with Swift's unknown error, saying S3 gave no upload ID, with no
        // retry, no upload to abort and no part sent
        describe(failed) shouldBe listOf("persist failed TERMINAL", "finish unknown")
        finishedError(failed) shouldBeSameInstanceAs missing
        viaTransport.view.controlBudgets[0] shouldBe RetryBudget()
        describe(actions) shouldBe listOf("persist failed TERMINAL", "finish unknown")
        val error = finishedError(actions).shouldNotBeNull()
        error.message shouldBe "S3 created the multipart upload without returning its upload ID."
        error.recoverySuggestion shouldBe "Start the upload again."
        (records(failed) + records(actions)).forEach { it.uploadId.shouldBeNull() }
    }

    // The app's file before each part (D47)

    // An upload of [parts] parts of 5 MiB of the app's file, which it inspects before each part's want: the file is
    // still the one the route inspected while its identity is.
    private fun checkingMachine(parts: Int = 3): MultipartUploadMachine {
        val size = parts * PART_SIZE
        return machine(
            size = size,
            source = PartSource.OfFile(local, identity(size)) { stored, now, _ ->
                stored == now
            }
        )
    }

    // The inspection's answer for [checkingMachine]'s file of [parts] parts, found as the route inspected it.
    private fun found(parts: Int = 3) = TransferEvent.Inspected(identity(parts * PART_SIZE))

    @Test
    fun `an app's file is inspected before each part's want, one inspection at a time`() = machineTest {
        // Given: an upload of three parts of the app's file
        val machine = checkingMachine()

        // When: it is created; it is due while the inspection runs; the file is found as it was; part 1's slot is
        // granted, and the file is found as it was again
        val created = machine.create()
        val asked = machine.sourceCheck
        val due = machine.give(TransferEvent.Due)
        val first = machine.give(found())
        val granted = machine.startPart(1)
        val second = machine.give(found())

        // Then: once the upload ID's write is done, the file is inspected before part 1's want, and no second
        // inspection is asked while one runs; each grant starts its part and inspects the file before the next want
        describe(created) shouldBe listOf("inspect")
        asked shouldBe SourceCheck.ASKED
        describe(due).shouldBeEmpty()
        describe(first) shouldBe listOf("want 1.1")
        describe(granted) shouldBe listOf("send 1.1", "inspect")
        describe(second) shouldBe listOf("want 2.1")
        machine.sourceCheck shouldBe SourceCheck.NONE
    }

    @Test
    fun `a file that changed, or can't be inspected, before a part ends the upload and aborts it`() = machineTest {
        // Given: two uploads of three parts of the app's file, part 1 running in each
        val changed = checkingMachine()
        val missing = checkingMachine()
        listOf(changed, missing).forEach { machine ->
            machine.create()
            machine.give(found())
            machine.startPart(1)
        }

        // When: one's inspection before part 2 finds another file, and the other's fails
        val other = identity(3 * PART_SIZE).copy(mtimeNs = 9_000_000_000)
        val ending = changed.give(TransferEvent.Inspected(other))
        val failing = missing.give(TransferEvent.InspectFailed(UploadSourceErrors.missing()))

        // Then: each stops part 1 and saves its failure at once, the upload ID with it; once part 1 reports, it
        // fails with the file's localFile error and aborts mpu-1
        listOf(ending, failing).forEach { describe(it) shouldBe listOf("persist failed TERMINAL", "stop 1.1") }
        records(ending).single().uploadId shouldBe UPLOAD_ID
        val finished = changed.give(ended(tag(1), AttemptOutcome.Interrupted, countable = false))
        describe(finished) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish local_file")
        finishedError(finished).shouldNotBeNull().message shouldBe
            "The file to upload changed after the upload started."
        val gone = missing.give(ended(tag(1), AttemptOutcome.Interrupted, countable = false))
        finishedError(gone).shouldNotBeNull().message shouldBe "The file to upload is missing."
    }

    @Test
    fun `a pause makes an inspection in flight stale, and its answer asks again once resumed`() = machineTest {
        // Given: an upload of the app's file whose inspection before part 1 runs
        val machine = checkingMachine()
        machine.create()

        // When: it is paused and resumed before the answer comes, then the answer comes, then another
        val paused = machine.give(pause)
        val resumed = machine.give(resume)
        val stale = machine.give(found())
        val fresh = machine.give(found())

        // Then: the answer asked before the pause starts nothing, since the file may have changed meanwhile: it asks
        // again, and the new answer starts part 1's want
        describe(paused) shouldBe listOf("persist paused PAUSED")
        describe(resumed) shouldBe listOf("persist waiting RESUMED")
        describe(stale) shouldBe listOf("inspect")
        describe(fresh) shouldBe listOf("want 1.1")

        // And: an answer that comes while paused starts nothing, and the resume inspects the file anew
        val other = checkingMachine()
        other.create()
        other.give(pause)
        describe(other.give(found())).shouldBeEmpty()
        describe(other.give(resume)) shouldBe listOf("persist waiting RESUMED", "inspect")
    }

    @Test
    fun `a deep copy copies its inspection`() = machineTest {
        // Given: an upload of the app's file whose inspection runs, and a copy of it
        val machine = checkingMachine()
        machine.create()
        val copy = machine.deepCopy() as MultipartUploadMachine

        // When: the copy is paused
        copy.give(pause)

        // Then: only the copy's inspection is stale; the machine's answer starts part 1's want
        copy.sourceCheck shouldBe SourceCheck.STALE
        machine.sourceCheck shouldBe SourceCheck.ASKED
        describe(machine.give(found())) shouldBe listOf("want 1.1")
    }

    @Test
    fun `an inspection's answer that comes once the upload is ending starts nothing`() = machineTest {
        // Given: an upload of three parts of the app's file, part 1 running and the inspection before part 2's want
        // asked, and a copy of it then
        val machine = checkingMachine()
        machine.create()
        machine.give(found())
        val granted = machine.startPart(1)
        val copy = machine.deepCopy() as MultipartUploadMachine

        // When: each is cancelled, part 1 stopping; then the inspection finds the file gone in one and as it was in
        // the copy; then the machine's stopped part ends
        val cancelled = machine.give(cancel)
        copy.give(cancel)
        val gone = machine.give(TransferEvent.InspectFailed(UploadSourceErrors.missing()))
        val same = copy.give(found())
        val finished = machine.give(ended(tag(1), AttemptOutcome.Interrupted, countable = false))

        // Then: neither answer acts while the upload aborts, so no failed record follows the cancelled one and no part
        // is wanted; the upload ends cancelled and is aborted
        describe(granted) shouldBe listOf("send 1.1", "inspect")
        describe(cancelled) shouldBe listOf("persist cancelled TERMINAL", "stop 1.1")
        describe(gone).shouldBeEmpty()
        describe(same).shouldBeEmpty()
        describe(finished) shouldBe listOf("persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")
    }

    @Test
    fun `a part the block cut inspects the file again before it wants its slot, its budget untouched`() = machineTest {
        // Given: a one-part upload of the app's file, whose part runs
        val machine = checkingMachine(parts = 1)
        machine.create()
        machine.give(found(parts = 1))
        machine.startPart(1)

        // When: the coordinator cuts its first five attempts short, the network having been blocked for 2 s, each
        // ending failed with the cut's interruption, not countable (§5.8 rule 2); each time the file is found as it
        // was and the part's slot granted; then S3 fails the sixth with a 500
        val cut = AttemptOutcome.Failed(AttemptInterruption.blocked())
        val retried = (1..5).map { attempt ->
            val asked = describe(machine.give(ended(tag(1, attempt), cut, countable = false)))
            val deadline = machine.deadline
            val wanted = describe(machine.give(found(parts = 1)))
            machine.startPart(1)
            Triple(asked, deadline, wanted)
        }
        val failedOnce = machine.give(ended(tag(1, 6), internalError))

        // Then: each cut inspects the file again at once, with no backoff, then wants the part's slot, for the closed
        // gate to hold (D47); the 500 is a first counted failure, backing off 0.25 s at a jitter of one half, as the
        // cuts spent nothing of the part's budget
        retried shouldBe (2..6).map { Triple(listOf("inspect"), null, listOf("want 1.$it")) }
        describe(failedOnce).shouldBeEmpty()
        machine.deadline shouldBe nanos(0.25)
    }

    @Test
    fun `once S3 holds every part, the file is inspected once more, and only the same file sends the Complete`() =
        machineTest {
            // Given: three uploads of two parts of the app's file, each with part 1 uploaded and part 2 running
            fun sending() = checkingMachine(parts = 2).also { machine ->
                machine.create()
                machine.give(found(parts = 2))
                machine.startPart(1)
                machine.give(found(parts = 2))
                machine.startPart(2)
                machine.upload(1)
            }
            val same = sending()
            val changed = sending()
            val missing = sending()

            // When: S3 takes each one's part 2; the inspection then finds the file as it was, another, or none
            val last = same.upload(2)
            val checking = same.phaseName
            val state = same.progress.state
            val completing = same.give(found(parts = 2))
            changed.upload(2)
            val other = identity(2 * PART_SIZE).copy(mtimeNs = 9_000_000_000)
            val ending = changed.give(TransferEvent.Inspected(other))
            missing.upload(2)
            val gone = missing.give(TransferEvent.InspectFailed(UploadSourceErrors.missing()))

            // Then: the file is inspected before the Complete, since no request reads it after part 2's check (D47),
            // the upload showing in progress; the same file sends the Complete of both parts
            describe(last) shouldBe listOf("persist part 2", "inspect")
            checking shouldBe "checking"
            state shouldBe S3TransferState.IN_PROGRESS
            describe(completing) shouldBe listOf("complete 1,2")

            // And: a changed or missing file ends the upload with its localFile error, no Complete sent, and aborts
            // mpu-1, so no object joins two versions of the file
            listOf(ending, gone).forEach {
                describe(it) shouldBe listOf("persist failed TERMINAL", "abort mpu-1", "finish local_file")
            }
            finishedError(ending).shouldNotBeNull().message shouldBe
                "The file to upload changed after the upload started."
            finishedError(gone).shouldNotBeNull().message shouldBe "The file to upload is missing."
        }

    @Test
    fun `while the file is checked before the Complete, a pause is a no-op and a cancel ends the upload at once`() =
        machineTest {
            // Given: two uploads of one part of the app's file, which S3 holds, each inspecting the file again
            fun checking() = checkingMachine(parts = 1).also { machine ->
                machine.create()
                machine.give(found(parts = 1))
                machine.startPart(1)
                check(describe(machine.upload(1)) == listOf("persist part 1", "inspect"))
            }
            val paused = checking()
            val cancelled = checking()

            // When: one is paused and its answer comes; the other is cancelled, and its answer comes after
            val pausing = paused.give(pause)
            val completing = paused.give(found(parts = 1))
            val cancelling = cancelled.give(cancel)
            val late = cancelled.give(found(parts = 1))

            // Then: S3 holds every part, so the pause asks for nothing and the answer sends the Complete (T7); the
            // cancel, with no Complete sent, ends the upload cancelled and aborts it at once, and the late answer
            // starts nothing (T2)
            describe(pausing).shouldBeEmpty()
            describe(completing) shouldBe listOf("complete 1")
            describe(cancelling) shouldBe listOf("persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")
            describe(late).shouldBeEmpty()
        }

    @Test
    fun `it awaits a stopped part until it reports or its 30 s are over, and the control request in flight`() =
        machineTest {
            // Given: an upload of two parts whose Create is in flight
            val machine = machine(parts = 2)
            machine.give(TransferEvent.Start, resolved)

            // When / Then: it awaits the Create's attempt, and no other control attempt
            machine.awaitsStop(tag(0, 1)).shouldBeTrue()
            machine.awaitsStop(tag(0, 2)).shouldBeFalse()

            // When: both parts run, then it is paused at 0 s
            machine.answer(created)
            machine.give(savedUploadId)
            machine.startPart(1)
            machine.startPart(2)
            val running = machine.awaitsStop(tag(1))
            machine.give(pause)

            // Then: it awaits both stopped parts; part 1's until it reports, and part 2's until its 30 s are over,
            // when the coordinator may forget it (T6)
            running.shouldBeFalse()
            machine.awaitsStop(tag(1)).shouldBeTrue()
            machine.awaitsStop(tag(2)).shouldBeTrue()
            machine.give(ended(tag(1), AttemptOutcome.Interrupted, countable = false))
            machine.awaitsStop(tag(1)).shouldBeFalse()
            machine.give(TransferEvent.Due, at = 30.0)
            machine.awaitsStop(tag(2)).shouldBeFalse()
        }

    @Test
    fun `each TransferMachine member checks that it runs on its coordinator's pump`() {
        // Given: an upload, used off any pump
        val machine = machine()

        // When / Then: each member the coordinator calls throws, as a machine call off its pump is a bug (§7 rule 4)
        listOf<() -> Any?>(
            { machine.transition(TransferEvent.Start, at(0.0)) },
            { machine.progress },
            { machine.deadline },
            { machine.wantsStaging },
            { machine.ownedFile },
            { machine.holdStopped() },
            { machine.deepCopy() },
            { machine.awaitsStop(tag(1)) }
        ).forEach { call ->
            shouldThrow<IllegalStateException> { call() }.message shouldBe
                "Transfer engine code ran off its coordinator's pump."
        }
    }

    // One of [failTimes]' answers: what it asked for, how long it then waits, and what its backoff's end sent.
    private class ControlFailure(val actions: List<TransferAction>, val wait: Long?, val resent: List<String>)

    // Answers the control request in flight with [failure] [times] times from [from] seconds on, each sent again once
    // its backoff ends.
    private fun failTimes(
        machine: MultipartUploadMachine,
        failure: AttemptOutcome,
        times: Int,
        from: Double = 0.0
    ): List<ControlFailure> {
        var now = nanos(from)
        return (1..times).map {
            val actions = machine.answer(failure, at = now / 1e9)
            val deadline = machine.deadline
            val resent = deadline?.let { describe(machine.give(TransferEvent.Due, at = it / 1e9)) }
            ControlFailure(actions, deadline?.let { it - now }, resent.orEmpty()).also { now = deadline ?: now }
        }
    }

    // One of [endsWith]'s ends: what it asked for, and how long the part then waits; null once it waits no more.
    private class PartEnd(val actions: List<TransferAction>, val wait: Long?)

    // Ends a one-part upload's running attempt with [outcome] [times] times, each next attempt starting once due.
    private fun endsWith(
        machine: MultipartUploadMachine,
        outcome: AttemptOutcome,
        times: Int,
        countable: Boolean
    ): List<PartEnd> {
        var now = 0L
        return (1..times).map { attempt ->
            if (attempt > 1) {
                machine.give(TransferEvent.Due, at = now / 1e9)
                machine.startPart(1, at = now / 1e9)
            }
            val actions = machine.give(ended(tag(1, attempt), outcome, countable), at = now / 1e9)
            val until = (machine.parts[1]?.state as? PartState.BackingOff)?.until
            PartEnd(actions, until?.let { it - now }).also { now = until ?: now }
        }
    }

    // What HeadObject reads of the object an upload of [parts] parts of 5 MiB with S3's ETags made at its start: the
    // ETag those parts make, computed apart from the machine's.
    private fun madeBy(parts: Int) = HeadOutcome(
        size = parts * PART_SIZE,
        eTag = "\"${multipartETag((1..parts).map(::hexETag))}\"",
        lastModifiedMs = START_MS,
        versionId = "version-1"
    )

    // ListParts' answer for [count] parts of 5 MiB, part [late] with an ETag a late write gave it.
    private fun listedParts(count: Int, late: Int? = null) = (1..count).map { number ->
        ListedPart(number, PART_SIZE, if (number == late) "\"etag-$number-late\"" else eTag(number))
    }

    private fun response() = ObjectResponse(
        status = 200,
        eTag = null,
        versionId = null,
        contentLength = 0,
        contentRange = null,
        lastModifiedMs = null,
        contentType = null,
        metadata = emptyMap()
    )
}
