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
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.transport.CompleteOutcome
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.transport.UploadDataErrors
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.testContext
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.lang.ref.WeakReference
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test

/**
 * uploadData's machine on its own (§5.14, §5.15): the key's resolution, the staging, the hand-off to the upload of what
 * came of it, which goes on as uploadFile's does to that key, and what it keeps of either. Swift's
 * UploadDataMachineTests ported by name where the logic ports. Every call runs in a pump task, as a coordinator runs
 * machine code (§7 rule 4).
 */
class UploadDataMachineTest {
    private val id = TransferId("upload-1")
    private val data = ByteArray(100) { (it % 251).toByte() }
    private val staged = File("/data/user/0/com.example/no_backup/amplify-s3/7854079d79d63ca3/upload-1.data")
    private val sixty = S3StallTimeout.Interval(60.seconds)

    private fun nanos(seconds: Double) = (seconds * 1_000_000_000).toLong()

    // A context at [seconds] of the clock, whose retries back off by half of each bound.
    private fun at(seconds: Double) = MachineContext(nanos(seconds), EPOCH_MS, RetryPolicy(fixedRandom(0.5)))

    private val context = at(0.0)

    private fun tag(attempt: Int) = AttemptTag(id, 0, attempt)

    // The staged copy's identity: [size] bytes, modified at [mtimeNs].
    private fun identity(size: Long = 100, mtimeNs: Long = 1_000) =
        SourceIdentity(size, mtimeNs, ctimeNs = mtimeNs + 1, inode = 7, device = 65_056, mode = REGULAR_FILE)

    private fun request(
        threshold: Long = 1_000,
        metadata: Map<String, String> = mapOf("camera" to "X100"),
        path: S3Path = S3Path.fromString(KEY)
    ) = UploadRequest(
        id = id,
        path = path,
        scope = photos,
        accelerate = false,
        contentType = "text/plain",
        metadata = metadata,
        sse = null,
        stallTimeout = null,
        multipartUploadThreshold = threshold,
        multipartUploadPartSize = PART_SIZE
    )

    // A machine of [source], whose staged copy is the same while its identity is equal.
    private fun machine(
        request: UploadRequest = request(),
        source: StagingSource = StagingSource.Bytes(data),
        watchdog: StallWatchdog? = null
    ) = UploadDataMachine(request, source, watchdog) { stored, now, _ -> stored == now }

    private fun command(command: TransferCommand) = TransferEvent.Command(command)

    private fun ended(attempt: Int, outcome: AttemptOutcome, countable: Boolean = true) =
        TransferEvent.AttemptEnded(tag(attempt), outcome, countable)

    // Each action as a line: "stage", "inspect", "resolve", "want 1", "want part 1", "put 1", "part 1", "create",
    // "complete", "stop 1", "cancel 1", "save paused for PAUSED", "abort", "finish completed", "finish cancelled" or
    // "finish failed"; any other by its class's name.
    private fun describe(actions: List<TransferAction>): List<String> = actions.map { action ->
        when (action) {
            is TransferAction.Stage -> "stage"
            is TransferAction.Inspect -> "inspect"
            is TransferAction.ResolveKey -> "resolve"
            is TransferAction.WantSlot ->
                if (action.tag.part == 0) "want ${action.tag.attempt}" else "want part ${action.tag.part}"
            is TransferAction.StartAttempt -> when (action.request) {
                is AttemptRequest.Create -> "create"
                is AttemptRequest.UploadPart -> "part ${action.tag.part}"
                is AttemptRequest.Complete -> "complete"
                else -> "put ${action.tag.attempt}"
            }
            is TransferAction.StopAttempt -> "stop ${action.tag.attempt}"
            is TransferAction.CancelAttempt -> "cancel ${action.tag.attempt}"
            is TransferAction.Persist -> "save ${action.record.status.storedName} for ${action.reason}"
            is TransferAction.AbortUpload -> "abort"
            is TransferAction.Finish -> "finish " + when (val outcome = action.outcome) {
                is Result.Success -> "completed"
                is Result.Failure -> if (outcome.error is AmplifyS3CancelledException) "cancelled" else "failed"
            }
            else -> action.javaClass.simpleName
        }
    }

    private fun UploadDataMachine.describe(event: TransferEvent, at: MachineContext = context) =
        describe(transition(event, at))

    private fun List<TransferAction>.record(): TransferRecord =
        filterIsInstance<TransferAction.Persist>().single().record

    private fun List<TransferAction>.error(): AmplifyS3Exception =
        (filterIsInstance<TransferAction.Finish>().single().outcome as Result.Failure).error

    private fun List<TransferAction>.put(): AttemptRequest.Put =
        filterIsInstance<TransferAction.StartAttempt>().single().request as AttemptRequest.Put

    // The path of the one resolve among these actions.
    private fun List<TransferAction>.resolvedPath(): S3Path =
        filterIsInstance<TransferAction.ResolveKey>().single().path

    private fun pumpTest(body: () -> Unit) = runTest(timeout = 10.seconds) {
        withContext(PumpDispatcher(StandardTestDispatcher(testScheduler))) { body() }
    }

    // A machine for 100 bytes kept in memory, its upload completed by the route [threshold] gives, and a weak reference
    // to its array, which nothing else holds.
    private fun completedFromMemory(threshold: Long): Pair<UploadDataMachine, WeakReference<ByteArray>> {
        val bytes = ByteArray(100)
        val machine = machine(request(threshold), StagingSource.Bytes(bytes))
        machine.transition(TransferEvent.Start, context)
        machine.transition(TransferEvent.Resolved(KEY), context)
        machine.transition(TransferEvent.StageSkipped, context)
        var actions = machine.transition(TransferEvent.Resolved(KEY), context)
        // Each slot granted, the upload ID's write done, and each request answered as S3 takes it.
        repeat(10) {
            if (actions.any { it is TransferAction.Finish }) return machine to WeakReference(bytes)
            val next = actions.firstNotNullOfOrNull { action ->
                when (action) {
                    is TransferAction.WantSlot -> TransferEvent.SlotGranted(action.tag)
                    is TransferAction.StartAttempt ->
                        TransferEvent.AttemptEnded(action.tag, taken(action.request), countable = true)
                    is TransferAction.Persist ->
                        TransferEvent.Saved(action.reason).takeIf { action.reason == WriteReason.UPLOAD_ID }
                    else -> null
                }
            }
            actions = machine.transition(checkNotNull(next) { "The upload stopped at ${describe(actions)}." }, context)
        }
        error("The upload didn't finish.")
    }

    // A machine for 100 bytes of its own, cancelled while its key resolves, and a weak reference to its array, which
    // nothing else holds.
    private fun cancelledWhileResolving(): Pair<UploadDataMachine, WeakReference<ByteArray>> {
        val bytes = ByteArray(100)
        val machine = machine(source = StagingSource.Bytes(bytes))
        machine.describe(TransferEvent.Start) shouldBe listOf("resolve")
        machine.transition(command(TransferCommand.CANCEL), context)
        return machine to WeakReference(bytes)
    }

    // S3's answer to [request], as it takes it.
    private fun taken(request: AttemptRequest): AttemptOutcome = when (request) {
        is AttemptRequest.Put -> AttemptOutcome.Put(PutOutcome("\"etag\"", null))
        is AttemptRequest.Create -> AttemptOutcome.Created("mpu-1")
        is AttemptRequest.UploadPart -> AttemptOutcome.UploadPart("\"etag-1\"")
        is AttemptRequest.Complete -> AttemptOutcome.Completed(CompleteOutcome("\"etag-mpu\"", null))
        else -> error("S3 has no answer to $request.")
    }

    // Runs the GC until [done], at most 20 times.
    private fun collectGarbageUntil(done: () -> Boolean) {
        repeat(20) {
            if (done()) return
            System.gc()
            Thread.sleep(10)
        }
    }

    // A machine whose key resolved, its bytes now staged.
    private fun stagingMachine(machine: UploadDataMachine = machine()): UploadDataMachine {
        machine.transition(TransferEvent.Start, context)
        machine.transition(TransferEvent.Resolved(KEY), context)
        return machine
    }

    // A machine whose staged copy's first attempt runs.
    private fun runningMachine(machine: UploadDataMachine = machine()): UploadDataMachine {
        stagingMachine(machine)
        machine.transition(TransferEvent.Staged(staged), context)
        machine.transition(TransferEvent.Inspected(identity()), context)
        machine.transition(TransferEvent.Resolved(KEY), context)
        machine.transition(TransferEvent.SlotGranted(tag(1)), context)
        return machine
    }

    // A multipart upload of a staged copy of [size] bytes over a threshold of 99, its upload ID saved, the check before
    // its first part asked.
    private fun multipartOfTheCopy(size: Long): UploadDataMachine {
        val machine = stagingMachine(machine(request(threshold = 99)))
        machine.transition(TransferEvent.Staged(staged), context)
        machine.transition(TransferEvent.Inspected(identity(size)), context)
        machine.transition(TransferEvent.Resolved(KEY), context)
        machine.transition(ended(1, AttemptOutcome.Created("mpu-1")), context)
        machine.describe(TransferEvent.Saved(WriteReason.UPLOAD_ID)) shouldBe listOf("inspect")
        return machine
    }

    // The want among these actions.
    private fun List<TransferAction>.want(): AttemptTag = filterIsInstance<TransferAction.WantSlot>().single().tag

    // MARK: The key, the staging and the hand-off

    @Test
    fun `an upload resolves its key, stages its bytes, then uploads the staged file to that key`() = pumpTest {
        // Given: a machine for 100 bytes to an identity path
        val identityPath = S3Path.fromIdentityId { "private/$it/notes.txt" }
        val machine = machine(request(path = identityPath))
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.WAITING)
        machine.wantsStaging shouldBe false

        // When / Then: it asks first for the identity path's resolve, wanting no staging yet, and shows 0 of the 100
        // bytes waiting
        machine.transition(TransferEvent.Start, context).resolvedPath() shouldBeSameInstanceAs identityPath
        machine.phase shouldBe UploadDataMachine.Phase.Resolving(paused = false)
        machine.wantsStaging shouldBe false
        machine.ownedFile.shouldBeNull()
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.WAITING)

        // And: once the key resolves, it asks for the staging of its array, wanting it, still waiting
        val stage = machine.transition(TransferEvent.Resolved(IDENTITY_KEY), context)
        stage.single().shouldBeInstanceOf<TransferAction.Stage>().source.shouldBeInstanceOf<StagingSource.Bytes>()
            .data shouldBeSameInstanceAs data
        machine.wantsStaging shouldBe true
        machine.ownedFile.shouldBeNull()
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.WAITING)

        // And: once staged, the copy is inspected, owned and no longer staged
        machine.describe(TransferEvent.Staged(staged)) shouldBe listOf("inspect")
        machine.wantsStaging shouldBe false
        machine.ownedFile shouldBe staged
        machine.phase shouldBe UploadDataMachine.Phase.Uploading
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.WAITING)

        // And: the headers and size pass, and the upload resolves the key it was given as a string, which asks no
        // identity ID; the first record is uploadData's, of that key, naming the copy by its name, never as the app's
        // file, with its identity
        val check = machine.transition(TransferEvent.Inspected(identity()), context).resolvedPath()
        check.source.shouldBeInstanceOf<S3Path.Source.Literal>().path shouldBe IDENTITY_KEY
        val resolved = machine.transition(TransferEvent.Resolved(IDENTITY_KEY), context)
        describe(resolved) shouldBe listOf("save waiting for KEY_RESOLVED", "want 1")
        resolved.record().run {
            kind shouldBe TransferKind.UPLOAD_DATA
            key shouldBe IDENTITY_KEY
            stagedName shouldBe "upload-1.data"
            localPath.shouldBeNull()
            sourceSize shouldBe 100
            sourceMtimeNs shouldBe 1_000
            sourceInode shouldBe 7
            totalBytes shouldBe 100
            contentType shouldBe "text/plain"
            metadata shouldBe mapOf("camera" to "X100")
        }

        // And: its attempt is one PutObject of the whole staged copy to that key
        val put = machine.transition(TransferEvent.SlotGranted(tag(1)), context).put()
        put.request.target.key shouldBe IDENTITY_KEY
        put.request.contentLength shouldBe 100
        put.body.shouldBeInstanceOf<UploadBody.FileRegion>().run {
            file shouldBe staged
            start shouldBe 0
            endInclusive shouldBe 99
        }
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.IN_PROGRESS)
    }

    @Test
    fun `a pause while the key resolves carries over to the staging and the upload`() = pumpTest {
        // Given: a machine whose key resolves
        val paused = machine()
        paused.describe(TransferEvent.Start) shouldBe listOf("resolve")

        // When
        paused.describe(command(TransferCommand.PAUSE)).shouldBeEmpty()

        // Then: it shows paused, wanting no staging; once its key resolves it asks for the staging, still paused; once
        // staged, its copy is inspected and its key checked, then only a paused record is written
        paused.progress shouldBe S3TransferProgress(0, 100, S3TransferState.PAUSED)
        paused.wantsStaging shouldBe false
        paused.describe(TransferEvent.Resolved(KEY)) shouldBe listOf("stage")
        paused.progress.state shouldBe S3TransferState.PAUSED
        paused.wantsStaging shouldBe true
        paused.describe(TransferEvent.Staged(staged)) shouldBe listOf("inspect")
        paused.describe(TransferEvent.Inspected(identity())) shouldBe listOf("resolve")
        paused.describe(TransferEvent.Resolved(KEY)) shouldBe listOf("save paused for KEY_RESOLVED")

        // And: one paused and resumed while its key resolves shows waiting, and asks for the staging, still waiting
        val resumed = machine()
        resumed.transition(TransferEvent.Start, context)
        resumed.transition(command(TransferCommand.PAUSE), context)
        resumed.describe(command(TransferCommand.RESUME)).shouldBeEmpty()
        resumed.progress shouldBe S3TransferProgress(0, 100, S3TransferState.WAITING)
        resumed.describe(TransferEvent.Resolved(KEY)) shouldBe listOf("stage")
        resumed.progress.state shouldBe S3TransferState.WAITING
    }

    @Test
    fun `a cancel while the key resolves ends the upload at once, with nothing staged or saved`() = pumpTest {
        // Given: a machine whose key resolves, with no staging asked
        val machine = machine()
        machine.describe(TransferEvent.Start) shouldBe listOf("resolve")
        machine.phase shouldBe UploadDataMachine.Phase.Resolving(paused = false)

        // When
        val actions = machine.transition(command(TransferCommand.CANCEL), context)

        // Then: it finishes cancelled with the upload's texts and wants no staging; the key that resolves afterwards
        // asks for nothing, and it shows 0 of 100 bytes, cancelled, owning no file
        describe(actions) shouldBe listOf("finish cancelled")
        actions.error().run {
            message shouldBe "The upload was cancelled."
            recoverySuggestion shouldBe "Start the upload again."
        }
        machine.wantsStaging shouldBe false
        machine.transition(TransferEvent.Resolved(KEY), context).shouldBeEmpty()
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.CANCELLED)
        machine.ownedFile.shouldBeNull()

        // And: the machine holds the bytes no longer, though it stays
        val (kept, bytes) = cancelledWhileResolving()
        collectGarbageUntil { bytes.get() == null }
        bytes.get().shouldBeNull()
        kept.progress shouldBe S3TransferProgress(0, 100, S3TransferState.CANCELLED)
    }

    @Test
    fun `a key that can't be resolved ends the upload before the staging`() = pumpTest {
        // Given: a machine whose key resolves
        val machine = machine()
        machine.transition(TransferEvent.Start, context)
        val failure = AmplifyS3CredentialsException(
            "The identity ID provider could not provide an identity ID.",
            "Check the identityIdProvider passed to AmplifyS3Client; the cause is the error it threw."
        )

        // When: the resolve fails, as for an identity ID provider that throws
        val actions = machine.transition(TransferEvent.ResolveFailed(failure), context)

        // Then: it finishes with that error alone, staging and saving nothing, and wants no staging; the late key asks
        // for nothing, and it shows 0 of 100 bytes, failed, owning no file
        describe(actions) shouldBe listOf("finish failed")
        actions.error() shouldBeSameInstanceAs failure
        machine.wantsStaging shouldBe false
        machine.transition(TransferEvent.Resolved(KEY), context).shouldBeEmpty()
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.FAILED)
        machine.ownedFile.shouldBeNull()
    }

    @Test
    fun `a pause while the bytes are staged carries over to the upload`() = pumpTest {
        // Given: a machine paused while its bytes are staged
        val machine = stagingMachine()

        // When
        machine.describe(command(TransferCommand.PAUSE)).shouldBeEmpty()

        // Then: it shows paused and still wants the staging; the staged copy is inspected and the key checked, then
        // only a paused record is written, and a resume writes a waiting one and inspects the copy again first
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.PAUSED)
        machine.wantsStaging shouldBe true
        machine.describe(TransferEvent.Staged(staged)) shouldBe listOf("inspect")
        machine.progress.state shouldBe S3TransferState.PAUSED
        machine.describe(TransferEvent.Inspected(identity())) shouldBe listOf("resolve")
        machine.describe(TransferEvent.Resolved(KEY)) shouldBe listOf("save paused for KEY_RESOLVED")
        machine.describe(command(TransferCommand.RESUME)) shouldBe listOf("save waiting for RESUMED", "inspect")
        machine.describe(TransferEvent.Inspected(identity())) shouldBe listOf("want 1")
    }

    @Test
    fun `a pause and a resume while the bytes are staged leave it waiting`() = pumpTest {
        // Given: a machine paused and resumed while its bytes are staged
        val machine = stagingMachine()
        machine.transition(command(TransferCommand.PAUSE), context)

        // When
        machine.describe(command(TransferCommand.RESUME)).shouldBeEmpty()

        // Then: the upload of the staged copy runs at once
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.WAITING)
        machine.transition(TransferEvent.Staged(staged), context)
        machine.transition(TransferEvent.Inspected(identity()), context)
        machine.describe(TransferEvent.Resolved(KEY)) shouldBe listOf("save waiting for KEY_RESOLVED", "want 1")
    }

    @Test
    fun `a cancel while the bytes are staged ends the upload at once, with nothing saved`() = pumpTest {
        // Given: a machine whose bytes are staged
        val machine = stagingMachine()

        // When
        val actions = machine.transition(command(TransferCommand.CANCEL), context)

        // Then: it finishes cancelled with the upload's texts, no longer wants the staging, and the copy that comes
        // back asks for nothing
        describe(actions) shouldBe listOf("finish cancelled")
        actions.error().run {
            message shouldBe "The upload was cancelled."
            recoverySuggestion shouldBe "Start the upload again."
        }
        machine.wantsStaging shouldBe false
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.CANCELLED)
        machine.transition(TransferEvent.Staged(staged), context).shouldBeEmpty()
        machine.ownedFile.shouldBeNull()
    }

    @Test
    fun `a staging that fails ends the upload with its error, with nothing saved`() = pumpTest {
        // Given: a machine whose bytes are staged
        val machine = stagingMachine()

        // When: the volume has too little room for them
        val actions = machine.transition(TransferEvent.StageFailed(UploadDataErrors.noRoom()), context)

        // Then
        describe(actions) shouldBe listOf("finish failed")
        actions.error().shouldBeInstanceOf<AmplifyS3LocalFileException>().run {
            message shouldBe "The data to upload could not be written to the transfer's staging directory."
            recoverySuggestion shouldBe "Check that the device has free storage, then start the upload again."
        }
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.FAILED)
        machine.wantsStaging shouldBe false
    }

    @Test
    fun `bytes kept in memory are uploaded from the array, with no file inspected or named`() = pumpTest {
        // Given: a machine whose coordinator keeps its records in memory
        val machine = stagingMachine()

        // When: it is told the bytes stay in memory (G9)
        val skipped = machine.transition(TransferEvent.StageSkipped, context)

        // Then: there is nothing to inspect, so the key is checked at once; the record is uploadData's and names no
        // file; the PutObject sends the app's array itself; nothing is owned
        describe(skipped) shouldBe listOf("resolve")
        skipped.resolvedPath().source.shouldBeInstanceOf<S3Path.Source.Literal>().path shouldBe KEY
        machine.wantsStaging shouldBe false
        val resolved = machine.transition(TransferEvent.Resolved(KEY), context)
        resolved.record().run {
            kind shouldBe TransferKind.UPLOAD_DATA
            stagedName.shouldBeNull()
            localPath.shouldBeNull()
            sourceSize.shouldBeNull()
            totalBytes shouldBe 100
        }
        val body = machine.transition(TransferEvent.SlotGranted(tag(1)), context).put().body
        body.shouldBeInstanceOf<UploadBody.Bytes>().run {
            this.data shouldBeSameInstanceAs this@UploadDataMachineTest.data
            offset shouldBe 0
            size shouldBe 100
        }
        machine.ownedFile.shouldBeNull()
    }

    @Test
    fun `an attempt after the first sends the array again with no inspection`() = pumpTest {
        // Given: an upload from memory whose first attempt runs
        val machine = stagingMachine()
        machine.transition(TransferEvent.StageSkipped, context)
        machine.transition(TransferEvent.Resolved(KEY), context)
        machine.transition(TransferEvent.SlotGranted(tag(1)), context)

        // When: it fails with S3's 503, the backoff ends, and it is paused and resumed
        machine.transition(ended(1, AttemptOutcome.Failed(s3Failure(503))), context)
        val retry = machine.transition(TransferEvent.Due, at(1.0))
        machine.transition(command(TransferCommand.PAUSE), at(1.0))
        val resumed = machine.transition(command(TransferCommand.RESUME), at(1.0))

        // Then: each later attempt only wants its slot
        describe(retry) shouldBe listOf("want 2")
        describe(resumed) shouldBe listOf("save waiting for RESUMED", "want 3")
    }

    @Test
    fun `a multipart upload of the staged copy inspects it before each part and before the Complete`() = pumpTest {
        // Given: a machine for 5 MiB and 100 bytes, over a threshold of 99, whose copy was staged
        val size = PART_SIZE + 100
        val machine = stagingMachine(machine(request(threshold = 99)))
        machine.transition(TransferEvent.Staged(staged), context)

        // When: the copy is inspected, the key checked, and S3 creates the upload, whose ID is then saved
        machine.describe(TransferEvent.Inspected(identity(size))) shouldBe listOf("resolve")
        machine.describe(TransferEvent.Resolved(KEY)) shouldBe listOf("save waiting for KEY_RESOLVED", "create")
        val created = machine.transition(ended(1, AttemptOutcome.Created("mpu-1")), context)
        val saved = machine.describe(TransferEvent.Saved(WriteReason.UPLOAD_ID))

        // Then: its record is uploadData's, of the copy, with the part size and the upload ID; the copy stays owned
        created.record().run {
            kind shouldBe TransferKind.UPLOAD_DATA
            stagedName shouldBe "upload-1.data"
            localPath.shouldBeNull()
            uploadId shouldBe "mpu-1"
            partSize shouldBe PART_SIZE
        }
        machine.ownedFile shouldBe staged

        // And: the copy is inspected before each part's want and once S3 holds both parts, as an app's file is, so
        // each part and the Complete follow a check that found the copy unchanged
        saved shouldBe listOf("inspect")
        val first = machine.transition(TransferEvent.Inspected(identity(size)), context).want()
        first.part shouldBe 1
        machine.describe(TransferEvent.SlotGranted(first)) shouldBe listOf("part 1", "inspect")
        val second = machine.transition(TransferEvent.Inspected(identity(size)), context).want()
        second.part shouldBe 2
        machine.describe(TransferEvent.SlotGranted(second)) shouldBe listOf("part 2")
        machine.describe(TransferEvent.AttemptEnded(first, AttemptOutcome.UploadPart("\"etag-1\""), true)) shouldBe
            listOf("PersistPart")
        machine.describe(TransferEvent.AttemptEnded(second, AttemptOutcome.UploadPart("\"etag-2\""), true)) shouldBe
            listOf("PersistPart", "inspect")
        machine.describe(TransferEvent.Inspected(identity(size))) shouldBe listOf("complete")
    }

    @Test
    fun `bytes in memory over the threshold go to a multipart upload of the array`() = pumpTest {
        // Given: a machine whose threshold is 99 bytes, kept in memory
        val machine = stagingMachine(machine(request(threshold = 99)))
        machine.transition(TransferEvent.StageSkipped, context)
        machine.transition(TransferEvent.Resolved(KEY), context)
        machine.transition(ended(1, AttemptOutcome.Created("mpu-1")), context)
        val part = machine.transition(TransferEvent.Saved(WriteReason.UPLOAD_ID), context)
            .single().shouldBeInstanceOf<TransferAction.WantSlot>().tag

        // When
        val started = machine.transition(TransferEvent.SlotGranted(part), context)

        // Then: the part is the array's region, the array itself
        val body = started.single().shouldBeInstanceOf<TransferAction.StartAttempt>().request
            .shouldBeInstanceOf<AttemptRequest.UploadPart>().body.shouldBeInstanceOf<UploadBody.Bytes>()
        (body.data === data) shouldBe true
        body.offset shouldBe 0
        body.size shouldBe 100
    }

    @Test
    fun `a stream kept in memory fails unread, as it has no array to send`() = pumpTest {
        // Given: a machine for a stream that fails if anything reads it, whose key resolved
        val unread = object : InputStream() {
            override fun read(): Int = throw IOException("The stream was read.")
        }
        val machine = stagingMachine(machine(source = StagingSource.Stream(unread)))

        // When: it is told the bytes stay in memory
        val actions = machine.transition(TransferEvent.StageSkipped, context)

        // Then: it fails with transfer, its texts saying why and what to do instead, naming no API, and nothing more
        describe(actions) shouldBe listOf("finish failed")
        actions.error().shouldBeInstanceOf<AmplifyS3TransferException>().run {
            message shouldBe "The stream could not be uploaded, since this bucket's transfers are kept in memory, " +
                "which stages nothing."
            recoverySuggestion shouldBe "Read the stream into memory or into a file, then upload that instead."
        }
    }

    @Test
    fun `a pause while the bytes wait for the store carries over to an upload from memory`() = pumpTest {
        // Given: a machine paused while its coordinator's store loads, before it knows where its bytes go
        val machine = stagingMachine()
        machine.describe(command(TransferCommand.PAUSE)).shouldBeEmpty()
        machine.progress.state shouldBe S3TransferState.PAUSED

        // When: it is told the bytes stay in memory
        val skipped = machine.describe(TransferEvent.StageSkipped)

        // Then: the upload from memory starts paused: its key is checked, then only a paused record is written, and a
        // resume writes a waiting one and wants its slot
        skipped shouldBe listOf("resolve")
        machine.describe(TransferEvent.Resolved(KEY)) shouldBe listOf("save paused for KEY_RESOLVED")
        machine.progress.state shouldBe S3TransferState.PAUSED
        machine.describe(command(TransferCommand.RESUME)) shouldBe listOf("save waiting for RESUMED", "want 1")
    }

    @Test
    fun `a stream's total is unknown until its staged copy is inspected`() = pumpTest {
        // Given: a machine for a stream of 10 bytes
        val machine = machine(source = StagingSource.Stream(ByteArrayInputStream(ByteArray(10))))

        // When / Then: no total while its key resolves, while it stages or while the copy is inspected, then the copy's
        machine.transition(TransferEvent.Start, context)
        machine.progress shouldBe S3TransferProgress(0, null, S3TransferState.WAITING)
        machine.transition(TransferEvent.Resolved(KEY), context)
        machine.progress shouldBe S3TransferProgress(0, null, S3TransferState.WAITING)
        machine.transition(TransferEvent.Staged(staged), context)
        machine.progress shouldBe S3TransferProgress(0, null, S3TransferState.WAITING)
        machine.transition(TransferEvent.Inspected(identity(size = 10)), context)
        machine.progress shouldBe S3TransferProgress(0, 10, S3TransferState.WAITING)
    }

    // MARK: The staged copy's failures

    @Test
    fun `the staged copy's failures have the texts of the client's copy`() = pumpTest {
        // Given: four machines whose copies were staged, each to fail its inspection or a later one; and two multipart
        // uploads of a copy, one of two parts whose part 1 S3 took, the other of one part S3 took
        fun staging(): UploadDataMachine = stagingMachine().also {
            it.transition(TransferEvent.Staged(staged), context)
        }
        val gone = staging()
        val replaced = staging()
        val unreadable = staging()
        val changed = runningMachine()
        val refused = UploadSourceErrors.unreadable(IOException("EACCES (Permission denied): /data/user/0/a.data"))
        val twoParts = multipartOfTheCopy(PART_SIZE + 100)
        val first = twoParts.transition(TransferEvent.Inspected(identity(PART_SIZE + 100)), context).want()
        twoParts.describe(TransferEvent.SlotGranted(first)) shouldBe listOf("part 1", "inspect")
        twoParts.transition(TransferEvent.AttemptEnded(first, AttemptOutcome.UploadPart("\"etag-1\""), true), context)
        val onePart = multipartOfTheCopy(100)
        val only = onePart.transition(TransferEvent.Inspected(identity()), context).want()
        onePart.transition(TransferEvent.SlotGranted(only), context)
        onePart.describe(TransferEvent.AttemptEnded(only, AttemptOutcome.UploadPart("\"etag-1\""), true)) shouldBe
            listOf("PersistPart", "inspect")

        // When: the copy is missing, a directory is in its place, it can't be read, and it changed before a retry;
        // the check before part 2 finds it changed, and the check before the Complete finds it missing
        val goneError = gone.transition(TransferEvent.InspectFailed(UploadSourceErrors.missing()), context).error()
        val replacedError =
            replaced.transition(TransferEvent.InspectFailed(UploadSourceErrors.directory()), context).error()
        val unreadableError = unreadable.transition(TransferEvent.InspectFailed(refused), context).error()
        changed.transition(ended(1, AttemptOutcome.Failed(s3Failure(503))), context)
        changed.transition(TransferEvent.Due, at(1.0))
        val changedError = changed.transition(TransferEvent.Inspected(identity(mtimeNs = 2_000)), at(1.0)).error()
        val changedPart =
            twoParts.transition(TransferEvent.Inspected(identity(PART_SIZE + 100, mtimeNs = 2_000)), context)
        val goneBeforeComplete = onePart.transition(TransferEvent.InspectFailed(UploadSourceErrors.missing()), context)

        // Then: each names the client's copy of the data, which the app never had as a file, and suggests only
        // starting again; an unreadable copy keeps its redacted cause, and a missing one has none; each multipart
        // upload is aborted as it ends
        listOf(goneError, replacedError, goneBeforeComplete.error()).forEach {
            it.shouldBeInstanceOf<AmplifyS3LocalFileException>()
            it.message shouldBe "The client's copy of the data to upload is missing."
            it.recoverySuggestion shouldBe "Start the upload again."
            it.cause.shouldBeNull()
        }
        unreadableError.message shouldBe "The client's copy of the data to upload could not be read."
        unreadableError.recoverySuggestion shouldBe "Start the upload again."
        unreadableError.cause shouldBeSameInstanceAs refused.cause
        listOf(changedError, changedPart.error()).forEach {
            it.shouldBeInstanceOf<AmplifyS3LocalFileException>()
            it.message shouldBe "The client's copy of the data to upload changed after the upload started."
            it.recoverySuggestion shouldBe "Start the upload again."
        }
        listOf(changedPart, goneBeforeComplete).forEach { actions ->
            actions.filterIsInstance<TransferAction.AbortUpload>().single().request.uploadId shouldBe "mpu-1"
        }
        twoParts.progress.state shouldBe S3TransferState.FAILED
        onePart.progress.state shouldBe S3TransferState.FAILED
    }

    @Test
    fun `a staged copy gone before its request reads it fails with the copy's text`() = pumpTest {
        // Given: a machine whose staged copy's attempt runs
        val machine = runningMachine()

        // When: the transport finds the copy gone as it opens the body
        val actions = machine.transition(
            ended(1, AttemptOutcome.Failed(FileNotFoundException("/data/.../upload-1.data (No such file)"))),
            context
        )

        // Then: the mapper's local-file error, with the copy's text and its redacted cause
        actions.error().shouldBeInstanceOf<AmplifyS3LocalFileException>().run {
            message shouldBe "The client's copy of the data to upload is missing."
            recoverySuggestion shouldBe "Start the upload again."
            cause?.javaClass?.simpleName shouldBe "RedactedCause"
        }
    }

    @Test
    fun `a part's failures of the staged copy have the copy's texts, and the mapper's names the data`() = pumpTest {
        // Given: two multipart uploads of a staged copy over a threshold of 99 bytes, each with its one part running
        // after the check before it
        fun partRunning(): Pair<UploadDataMachine, AttemptTag> {
            val machine = multipartOfTheCopy(100)
            val part = machine.transition(TransferEvent.Inspected(identity()), context).want()
            machine.transition(TransferEvent.SlotGranted(part), context)
            return machine to part
        }
        val (gone, goneTag) = partRunning()
        val (odd, oddTag) = partRunning()

        // When: one part finds the copy gone as its body opens, and the other fails with an error no rule knows
        val missing = FileNotFoundException("/data/.../upload-1.data (No such file or directory)")
        val goneFailure = AttemptOutcome.Failed(missing)
        val goneActions = gone.transition(TransferEvent.AttemptEnded(goneTag, goneFailure, true), context)
        val oddFailure = AttemptOutcome.Failed(IllegalStateException("No."))
        val oddActions = odd.transition(TransferEvent.AttemptEnded(oddTag, oddFailure, true), context)

        // Then: each upload ends and is aborted, the first with the copy's missing text and its redacted cause, the
        // second with the mapper's text naming the data, as its single PUT's would
        goneActions.error().shouldBeInstanceOf<AmplifyS3LocalFileException>().run {
            message shouldBe "The client's copy of the data to upload is missing."
            recoverySuggestion shouldBe "Start the upload again."
            cause?.javaClass?.simpleName shouldBe "RedactedCause"
        }
        oddActions.error().shouldBeInstanceOf<AmplifyS3UnknownException>().message shouldBe
            "The client could not upload the data."
        listOf(goneActions, oddActions).forEach { actions ->
            actions.filterIsInstance<TransferAction.AbortUpload>().single().request.uploadId shouldBe "mpu-1"
        }
    }

    @Test
    fun `a failure the mapper doesn't know names the data`() = pumpTest {
        // Given: a machine whose staged copy's attempt runs
        val machine = runningMachine()

        // When: the attempt fails with an error no rule knows
        val actions = machine.transition(ended(1, AttemptOutcome.Failed(IllegalStateException("No."))), context)

        // Then: the mapper's unknown error names the data, not a file, as Swift's does
        actions.error().shouldBeInstanceOf<AmplifyS3UnknownException>().message shouldBe
            "The client could not upload the data."
    }

    @Test
    fun `S3's refusal passes through with S3's code`() = pumpTest {
        // Given: a machine whose staged copy's attempt runs
        val machine = runningMachine()

        // When: S3 answers its PutObject with a 400 it refuses
        val actions = machine.transition(ended(1, AttemptOutcome.Failed(s3Failure(400, "InvalidArgument"))), context)

        // Then: the error is S3's, as uploadFile's would be
        actions.error().shouldBeInstanceOf<AmplifyS3ServiceException>().s3ErrorCode shouldBe "InvalidArgument"
    }

    @Test
    fun `a header S3 can't take fails once the bytes are staged and the copy inspected, before its first record`() =
        pumpTest {
            // Given: a machine whose metadata name a header can't hold, whose key resolved and whose bytes were staged
            val machine = stagingMachine(machine(request(metadata = mapOf("bad:name" to "x"))))
            machine.transition(TransferEvent.Staged(staged), context)

            // When
            val actions = machine.transition(TransferEvent.Inspected(identity()), context)

            // Then: it fails with validation before checking the key again, saving nothing (§4.7)
            describe(actions) shouldBe listOf("finish failed")
            actions.error().shouldBeInstanceOf<AmplifyS3ValidationException>()
        }

    // MARK: Totality and copies

    @Test
    fun `the deadline is the upload's, and there is none while the key resolves or the bytes are staged`() = pumpTest {
        // Given: a machine with a 60 s stall timeout
        val machine = machine(watchdog = StallWatchdog.of(sixty))

        // When / Then: no deadline while its key resolves or it stages; its attempt's watchdog once the PutObject
        // runs, at 0 s
        machine.transition(TransferEvent.Start, context)
        machine.deadline.shouldBeNull()
        machine.transition(TransferEvent.Resolved(KEY), context)
        machine.deadline.shouldBeNull()
        machine.transition(TransferEvent.Staged(staged), context)
        machine.transition(TransferEvent.Inspected(identity()), context)
        machine.transition(TransferEvent.Resolved(KEY), context)
        machine.deadline.shouldBeNull()
        machine.transition(TransferEvent.SlotGranted(tag(1)), context)
        machine.deadline shouldBe nanos(50.0)
    }

    @Test
    fun `the gate's changes reach the upload once handed on, whose watchdog the closed gate holds`() = pumpTest {
        // Given: a machine with a 60 s stall timeout whose key resolves, one whose bytes are staged, and one whose staged
        // copy's PutObject runs from 0 s, its watchdog due at 50 s
        val resolving = machine(watchdog = StallWatchdog.of(sixty))
        resolving.transition(TransferEvent.Start, context)
        val staging = stagingMachine(machine(watchdog = StallWatchdog.of(sixty)))
        val running = runningMachine(machine(watchdog = StallWatchdog.of(sixty)))

        // When: the gate closes under each at 10 s, and opens again at 20 s
        val changes = listOf(GateChange.CLOSED to at(10.0), GateChange.OPENED to at(20.0))
        val beforeTheHandOff = changes.flatMap { (change, at) ->
            resolving.transition(TransferEvent.GateChanged(change), at) +
                staging.transition(TransferEvent.GateChanged(change), at)
        }
        val heldDeadline = running.transition(TransferEvent.GateChanged(GateChange.CLOSED), at(10.0)).let {
            it.shouldBeEmpty()
            running.deadline
        }
        running.transition(TransferEvent.GateChanged(GateChange.OPENED), at(20.0)).shouldBeEmpty()

        // Then: no attempt runs before the hand-off, so the changes ask nothing and arm nothing there; the upload's
        // watchdog was held while the gate was closed, and the reopening armed a full interval
        beforeTheHandOff.shouldBeEmpty()
        resolving.deadline.shouldBeNull()
        staging.deadline.shouldBeNull()
        heldDeadline.shouldBeNull()
        running.deadline shouldBe nanos(70.0)

        // When: nothing moves for that interval
        running.describe(TransferEvent.Due, at(70.0)) shouldBe emptyList()
        val stalled = running.describe(TransferEvent.Due, at(80.0))

        // Then: a stall of an attempt the gate changed under cancels it and backs off, uncounted, rather than failing
        // the upload, as uploadFile's does
        stalled shouldBe listOf("cancel 1")
        running.progress.state shouldBe S3TransferState.WAITING
    }

    @Test
    fun `a stop of the hold run asks nothing of it, before its upload or once its upload runs`() = pumpTest {
        // Given: a machine whose key resolves, one whose bytes are staged, one whose staged copy's PutObject runs, and
        // a multipart upload of the copy whose first part runs
        val resolving = machine()
        resolving.transition(TransferEvent.Start, context)
        val staging = stagingMachine()
        val running = runningMachine()
        val size = PART_SIZE + 100
        val multipart = multipartOfTheCopy(size)
        val first = multipart.transition(TransferEvent.Inspected(identity(size)), context).want()
        multipart.transition(TransferEvent.SlotGranted(first), context)

        // When / Then: none saves anything at a stop of the hold run (§5.9): it has written nothing before its upload,
        // and its upload, which the stop reaches, has nothing to checkpoint
        listOf(resolving, staging, running, multipart).forEach { it.holdStopped().shouldBeEmpty() }
        running.progress.state shouldBe S3TransferState.IN_PROGRESS
    }

    @Test
    fun `a paused multipart upload of the staged copy awaits its stopped part until that part ends`() = pumpTest {
        // Given: a multipart upload of a staged copy of 5 MiB and 100 bytes, whose first part runs
        val size = PART_SIZE + 100
        val machine = multipartOfTheCopy(size)
        val first = machine.transition(TransferEvent.Inspected(identity(size)), context).want()
        machine.transition(TransferEvent.SlotGranted(first), context)

        // When: it is paused mid-part
        val paused = machine.transition(command(TransferCommand.PAUSE), context)

        // Then: the part is stopped, and the end of its attempt is still awaited through the hand-off, as Swift's
        // UploadDataMachine passes on its stopped part task (005236739)
        paused.filterIsInstance<TransferAction.StopAttempt>().single().tag shouldBe first
        machine.awaitsStop(first) shouldBe true

        // When: the stopped part ends
        machine.transition(TransferEvent.AttemptEnded(first, AttemptOutcome.Interrupted, countable = false), context)

        // Then: it is awaited no more
        machine.awaitsStop(first) shouldBe false
        machine.progress.state shouldBe S3TransferState.PAUSED
    }

    @Test
    fun `a machine that ended before its upload began absorbs every event`() = pumpTest {
        // Given: a machine cancelled while its bytes were staged
        val machine = stagingMachine()
        machine.transition(command(TransferCommand.CANCEL), context)
        val finished = machine.progress

        // When: every event comes (T2)
        val response = ObjectResponse(200, "\"etag\"", null, 100, null, null, null, emptyMap())
        val events = listOf(
            TransferEvent.Start,
            command(TransferCommand.RESUME),
            command(TransferCommand.PAUSE),
            command(TransferCommand.CANCEL),
            TransferEvent.Bound(testContext()),
            TransferEvent.Resolved(KEY),
            TransferEvent.ResolveFailed(AmplifyS3ValidationException("No.", "No.")),
            TransferEvent.Inspected(identity()),
            TransferEvent.InspectFailed(UploadSourceErrors.missing()),
            TransferEvent.DestinationChecked,
            TransferEvent.DestinationFailed(UploadSourceErrors.missing()),
            TransferEvent.SpaceChecked(10),
            TransferEvent.Staged(staged),
            TransferEvent.StageFailed(UploadDataErrors.noRoom()),
            TransferEvent.StageSkipped,
            TransferEvent.SlotGranted(tag(1)),
            TransferEvent.AttemptStarted(tag(1), response),
            TransferEvent.Progress(tag(1), 50),
            ended(1, AttemptOutcome.Put(PutOutcome("\"etag\"", null))),
            TransferEvent.Checkpointed(tag(1), 10),
            TransferEvent.CheckpointFailed(tag(1), UploadSourceErrors.missing()),
            TransferEvent.Moved(10),
            TransferEvent.MoveFailed(UploadSourceErrors.missing()),
            TransferEvent.PartialDeleted(staged),
            TransferEvent.Saved(WriteReason.UPLOAD_ID),
            TransferEvent.GateChanged(GateChange.CLOSED),
            TransferEvent.Due,
            TransferEvent.Fail(AmplifyS3ServiceException("No.", "No."))
        )
        val actions = events.flatMap { machine.transition(it, at(100.0)) }

        // Then: none asks for anything, nor does a stop of the hold run, and its progress stays cancelled
        actions.shouldBeEmpty()
        machine.holdStopped().shouldBeEmpty()
        machine.progress shouldBe finished
        machine.deadline.shouldBeNull()
        machine.ownedFile.shouldBeNull()
        machine.wantsStaging shouldBe false
    }

    @Test
    fun `events only its upload has change nothing while the key resolves or the bytes are staged`() = pumpTest {
        // Given: a machine whose key resolves, and one whose bytes are staged
        val resolving = machine()
        resolving.transition(TransferEvent.Start, context)
        val staging = stagingMachine()
        val before = listOf(resolving.progress, staging.progress)

        // When: events of the upload come before it exists, the staging's before the key resolved, and the key's once
        // it has
        val upload = listOf(
            TransferEvent.Inspected(identity()),
            TransferEvent.SlotGranted(tag(1)),
            TransferEvent.GateChanged(GateChange.CLOSED),
            TransferEvent.GateChanged(GateChange.OPENED),
            TransferEvent.Due,
            TransferEvent.Saved(WriteReason.UPLOAD_ID)
        )
        val stagings = listOf(
            TransferEvent.Staged(staged),
            TransferEvent.StageSkipped,
            TransferEvent.StageFailed(UploadDataErrors.noRoom())
        )
        val keys = listOf(TransferEvent.Resolved(KEY), TransferEvent.ResolveFailed(UploadSourceErrors.missing()))
        val whileResolving = (upload + stagings).flatMap { resolving.transition(it, context) }
        val whileStaging = (upload + keys).flatMap { staging.transition(it, context) }

        // Then
        whileResolving.shouldBeEmpty()
        whileStaging.shouldBeEmpty()
        listOf(resolving.progress, staging.progress) shouldBe before
        resolving.phase shouldBe UploadDataMachine.Phase.Resolving(paused = false)
        staging.phase shouldBe UploadDataMachine.Phase.Staging(paused = false)
        resolving.ownedFile.shouldBeNull()
    }

    @Test
    fun `a deep copy shares no state`() = pumpTest {
        // Given: a machine whose key resolves and a copy of it, then a copy of the machine once its key resolved
        val machine = machine()
        machine.transition(TransferEvent.Start, context)
        val resolving = machine.deepCopy() as UploadDataMachine
        machine.transition(TransferEvent.Resolved(KEY), context)
        val copy = machine.deepCopy() as UploadDataMachine

        // When: the first copy is paused, the second is paused and gets its staged copy, and the machine is cancelled
        resolving.transition(command(TransferCommand.PAUSE), context)
        copy.transition(command(TransferCommand.PAUSE), context)
        copy.transition(TransferEvent.Staged(staged), context)
        machine.transition(command(TransferCommand.CANCEL), context)

        // Then: each keeps its own phase; the second copy kept the key, which its upload checks as a string; a copy of
        // the copy shares its upload's phase but not its future
        machine.phase shouldBe UploadDataMachine.Phase.Finished(S3TransferState.CANCELLED)
        resolving.phase shouldBe UploadDataMachine.Phase.Resolving(paused = true)
        copy.phase shouldBe UploadDataMachine.Phase.Uploading
        copy.ownedFile shouldBe staged
        val again = copy.deepCopy() as UploadDataMachine
        again.transition(TransferEvent.Inspected(identity()), context)
        again.progress.state shouldBe S3TransferState.PAUSED
        copy.transition(TransferEvent.Inspected(identity()), context).resolvedPath().source
            .shouldBeInstanceOf<S3Path.Source.Literal>().path shouldBe KEY
    }

    @Test
    fun `an upload from memory lets the app's array go once it ends, though its machine stays`() = pumpTest {
        // Given: uploads from memory at and over a threshold, each completed, whose arrays only weak references hold
        val (single, singleBytes) = completedFromMemory(threshold = 100)
        val (multipart, multipartBytes) = completedFromMemory(threshold = 99)

        // When: the GC runs
        collectGarbageUntil { singleBytes.get() == null && multipartBytes.get() == null }

        // Then: neither array is held, though each machine is, as the entry of a result kept for listTransfers holds
        // it, with its progress
        singleBytes.get().shouldBeNull()
        multipartBytes.get().shouldBeNull()
        single.progress shouldBe S3TransferProgress(100, 100, S3TransferState.COMPLETED)
        multipart.progress shouldBe S3TransferProgress(100, 100, S3TransferState.COMPLETED)
    }

    @Test
    fun `a copy of an upload from memory still sends the array once the upload it copies has ended`() = pumpTest {
        // Given: an upload from memory whose first attempt runs, and a copy of it
        val machine = stagingMachine()
        machine.transition(TransferEvent.StageSkipped, context)
        machine.transition(TransferEvent.Resolved(KEY), context)
        machine.transition(TransferEvent.SlotGranted(tag(1)), context)
        val copy = machine.deepCopy() as UploadDataMachine

        // When: the upload completes, and the copy's attempt fails with S3's 503 and is tried again
        machine.transition(ended(1, AttemptOutcome.Put(PutOutcome("\"etag\"", null))), context)
        copy.transition(ended(1, AttemptOutcome.Failed(s3Failure(503))), context)
        copy.transition(TransferEvent.Due, at(1.0))
        val retry = copy.transition(TransferEvent.SlotGranted(tag(2)), at(1.0)).put().body

        // Then: the copy still sends the app's array
        retry.shouldBeInstanceOf<UploadBody.Bytes>().data shouldBeSameInstanceAs data
    }

    @Test
    fun `every member runs only on its coordinator's pump`() {
        // Given: a machine, called from a test thread that isn't a pump
        val machine = machine()

        // When / Then: each member refuses
        shouldThrow<IllegalStateException> { machine.transition(TransferEvent.Start, context) }
        shouldThrow<IllegalStateException> { machine.phase }
        shouldThrow<IllegalStateException> { machine.progress }
        shouldThrow<IllegalStateException> { machine.deadline }
        shouldThrow<IllegalStateException> { machine.deepCopy() }
        shouldThrow<IllegalStateException> { machine.ownedFile }
        shouldThrow<IllegalStateException> { machine.wantsStaging }
        shouldThrow<IllegalStateException> { machine.awaitsStop(tag(1)) }
        shouldThrow<IllegalStateException> { machine.holdStopped() }
    }

    @Test
    fun `a source's text names no file and no byte`() {
        // Given: each source, with a file whose path names an identity ID
        val file = File("/data/user/0/com.example/files/us-east-1:abcd/photo.jpg")

        // When / Then: each names its kind and a count at most (D25)
        UploadSource.AppFile(file).toString() shouldBe "AppFile"
        UploadSource.StagedCopy(file).toString() shouldBe "StagedCopy"
        UploadSource.Bytes(data).toString() shouldBe "Bytes(100)"
        StagingSource.Bytes(data).toString() shouldBe "Bytes(100)"
        StagingSource.Stream(ByteArrayInputStream(data)).toString() shouldBe "Stream"
        TransferAction.Stage(StagingSource.Bytes(data)).toString() shouldBe "Stage(Bytes(100))"
    }

    private companion object {
        const val KEY = "public/notes.txt"
        const val IDENTITY_KEY = "private/us-east-1:abcd/notes.txt"
        const val PART_SIZE = 5L * 1_024 * 1_024

        // A regular file's st_mode, rw-r--r--.
        const val REGULAR_FILE = 0x81A4
    }
}
