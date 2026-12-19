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
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ClientSettings
import com.amplifyframework.storage.s3.client.internal.client.SdkClientCache
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.StoredSse
import com.amplifyframework.storage.s3.client.internal.store.StoredStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.SourceVolume
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import com.amplifyframework.storage.s3.client.internal.transport.isSameFile
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.testContext
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test

/**
 * The single-part upload machine rebuilt from what an earlier process saved (§5.17): Swift's ReattachMachineTests'
 * upload cases ported by name where they port, a link read as the bind, since no Android request outlives its process
 * (D50). The upload is of a 100-byte file whose record keeps its identity on a block device, so the identity rule
 * compares its size, times and inode. Every call runs in a pump task, as a coordinator runs machine code (§7 rule 4).
 */
class UploadMachineReattachTest {
    private val id = TransferId("upload-1")
    private val local = File("/data/user/0/com.example/files/photo.jpg")

    private fun nanos(seconds: Double) = (seconds * 1_000_000_000).toLong()

    // A context at [seconds] of the clock, whose retries back off by half of each bound.
    private fun at(seconds: Double) = MachineContext(nanos(seconds), EPOCH_MS, RetryPolicy(fixedRandom(0.5)))

    private val context = at(0.0)

    private fun tag(attempt: Int) = AttemptTag(id, 0, attempt)

    // The file as the record keeps it, on a block device; a test changes one field to make another file.
    private fun identity(size: Long = 100, mtimeNs: Long = 7_000, ctimeNs: Long = 7_001, inode: Long = 1) =
        SourceIdentity(size, mtimeNs, ctimeNs, inode, device = DEVICE, mode = REGULAR_FILE)

    // The engine's identity rule on app-private storage at API 36.
    private val sameFile: (SourceIdentity, SourceIdentity, File) -> Boolean =
        { stored, now, _ -> stored.isSameFile(now, 36, SourceVolume.OTHER) }

    // The record an earlier process saved, at revision 3, of the upload of [local] to `public/photo.jpg`.
    private fun record(
        status: StoredStatus = TransferStatus.IN_PROGRESS,
        stallTimeout: S3StallTimeout? = null,
        contentType: String? = "image/jpeg"
    ): TransferRecord {
        val source = identity()
        return TransferRecord(
            id = id,
            revision = 3,
            sequence = 2,
            kind = TransferKind.UPLOAD_FILE,
            status = status,
            key = KEY,
            createdAtMs = EPOCH_MS,
            updatedAtMs = EPOCH_MS + 1,
            contentType = contentType,
            metadata = mapOf("camera" to "X100"),
            sse = StoredSse.of(S3ServerSideEncryption.awsKms("alias/photos")),
            accelerate = true,
            stallTimeout = stallTimeout,
            localPath = local,
            sourceSize = source.size,
            sourceMtimeNs = source.mtimeNs,
            sourceCtimeNs = source.ctimeNs,
            sourceInode = source.inode,
            sourceDevice = source.device,
            totalBytes = source.size
        )
    }

    private fun rebuilt(record: TransferRecord = record()): UploadMachine =
        checkNotNull(UploadMachine.rebuilt(record, photos, sameFile)) { "The record should build a machine." }

    // A client's context whose stall timeout is [stallTimeout].
    private fun contextWith(stallTimeout: S3StallTimeout) = ServiceContext(
        settings = ClientSettings.validate(
            testConfiguration,
            AmplifyS3ClientOptions { progressStallTimeout = stallTimeout }
        ),
        identityIdProvider = null,
        clients = SdkClientCache(mockk(), testConfiguration.region)
    )

    private val bound = TransferEvent.Bound(testContext())

    private fun command(command: TransferCommand) = TransferEvent.Command(command)

    // Each action as a line: "inspect", "want 1", "put 1", "cancel 1", "save waiting for RESTARTED",
    // "finish completed", "finish cancelled" or "finish failed".
    private fun describe(actions: List<TransferAction>): List<String> = actions.map { action ->
        when (action) {
            is TransferAction.Inspect -> "inspect"
            is TransferAction.WantSlot -> "want ${action.tag.attempt}"
            is TransferAction.StartAttempt -> "put ${action.tag.attempt}"
            is TransferAction.CancelAttempt -> "cancel ${action.tag.attempt}"
            is TransferAction.StopAttempt -> "stop ${action.tag.attempt}"
            is TransferAction.Persist -> "save ${action.record.status.storedName} for ${action.reason}"
            is TransferAction.Finish -> "finish " + when (val outcome = action.outcome) {
                is Result.Success -> "completed"
                is Result.Failure -> if (outcome.error is AmplifyS3CancelledException) "cancelled" else "failed"
            }
            else -> action.javaClass.simpleName
        }
    }

    private fun UploadMachine.describe(event: TransferEvent, at: MachineContext = context) =
        describe(transition(event, at))

    // The error a list of actions finishes with.
    private fun List<TransferAction>.error(): AmplifyS3Exception =
        filterIsInstance<TransferAction.Finish>().single().outcome.let { it as Result.Failure }.error

    // Runs [body] in a pump task, where machine code runs.
    private fun pumpTest(body: () -> Unit) = runTest(timeout = 10.seconds) {
        withContext(PumpDispatcher(StandardTestDispatcher(testScheduler))) { body() }
    }

    /**
     * A rebuilt upload waits for its client's context, then saves its restart and checks its file against its record
     * before it sends it again, whole, from byte 0, with the record's request (Swift's
     * testARebuiltUploadAdoptsItsTaskOrChecksItsFileFirst, its check half).
     *
     * - Given: an upload saved in progress
     * - When:
     *    - it is started, which only a submitted upload is, then bound, its file found as the record has it, and its
     *      slot granted, and S3 answers 200
     * - Then:
     *    - it waits, at 0 of 100 bytes, asking for nothing until bound; the bind saves it waiting for RESTARTED and
     *      inspects the file; it then wants a slot and puts the whole file with the record's request; it completes
     *      with the object from the record and the response
     */
    @Test
    fun `a rebuilt upload waits for its context, then checks its file first and sends it whole`() = pumpTest {
        // Given
        val machine = rebuilt()
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.WAITING)
        machine.phase shouldBe UploadMachine.Phase.Reattaching(paused = false)

        // When / Then: nothing before the bind; then the restart's record, and the file inspected first
        machine.describe(TransferEvent.Start) shouldBe emptyList()
        val restart = machine.transition(bound, context)
        describe(restart) shouldBe listOf("save waiting for RESTARTED", "inspect")
        restart.filterIsInstance<TransferAction.Persist>().single().record shouldBe record().copy(
            revision = 0,
            sequence = 0,
            status = TransferStatus.WAITING,
            createdAtMs = 0,
            updatedAtMs = 0
        )
        machine.describe(TransferEvent.Inspected(identity())) shouldBe listOf("want 1")
        val put = machine.transition(TransferEvent.SlotGranted(tag(1)), context)
        describe(put) shouldBe listOf("put 1")
        val request = (put.single() as TransferAction.StartAttempt).request as AttemptRequest.Put
        request.request shouldBe PutRequest(
            target = ObjectTarget(photos, KEY, accelerate = true),
            contentType = "image/jpeg",
            metadata = mapOf("camera" to "X100"),
            sse = S3ServerSideEncryption.awsKms("alias/photos"),
            contentLength = 100
        )
        (request.body as UploadBody.FileRegion).run { Triple(file, start, endInclusive) } shouldBe
            Triple(local, 0L, 99L)
        machine.progress.state shouldBe S3TransferState.IN_PROGRESS

        // When: S3 answers 200
        val ended = TransferEvent.AttemptEnded(tag(1), AttemptOutcome.Put(PutOutcome("\"etag-1\"", "v1")), true)
        val finish = machine.transition(ended, context)

        // Then
        describe(finish) shouldBe listOf("save completed for TERMINAL", "finish completed")
        val result = finish.filterIsInstance<TransferAction.Finish>().single().outcome
        result shouldBe Result.Success(
            TransferValue.Upload(
                S3UploadResult(
                    S3Item(
                        path = KEY,
                        size = 100,
                        eTag = "\"etag-1\"",
                        contentType = "image/jpeg",
                        metadata = mapOf("camera" to "X100"),
                        versionId = "v1"
                    )
                )
            )
        )
        machine.progress shouldBe S3TransferProgress(100, 100, S3TransferState.COMPLETED)
    }

    /**
     * A rebuilt uploadData goes on with the client's staged copy its record names, which it still owns: its records
     * name the copy as uploadData's, never a local file, it checks the copy and puts it whole, and a copy gone by its
     * check fails it with the copy's texts (Swift's UploadMachine(reattaching:) of a staged copy, keeping its kind).
     *
     * - Given: two rebuilt uploadData uploads saved in progress of their staged copy
     * - When:
     *    - the first is bound, its copy found as the record has it, and its slot granted; the second is bound, and
     *      its copy found missing
     * - Then:
     *    - each owns its copy; the first saves its restart naming the copy as uploadData's, inspects the copy and puts
     *      it whole; the second saves its failure, finishing with the client's missing copy's texts
     */
    @Test
    fun `a rebuilt uploadData checks and sends the staged copy it owns, which its records name`() = pumpTest {
        // Given
        val copy = File("/data/user/0/com.example/no_backup/amplify-s3/scope/upload-1.data")
        val record = record().copy(kind = TransferKind.UPLOAD_DATA, localPath = null, stagedName = copy.name)
        val machine = checkNotNull(UploadMachine.rebuilt(record, photos, sameFile, copy))
        val gone = checkNotNull(UploadMachine.rebuilt(record, photos, sameFile, copy))

        // When
        val restart = machine.transition(bound, context)
        val want = machine.transition(TransferEvent.Inspected(identity()), context)
        val put = machine.transition(TransferEvent.SlotGranted(tag(1)), context)
        gone.transition(bound, context)
        val failed = gone.transition(TransferEvent.InspectFailed(UploadSourceErrors.missing()), context)

        // Then
        machine.ownedFile shouldBe copy
        gone.ownedFile shouldBe copy
        describe(restart) shouldBe listOf("save waiting for RESTARTED", "inspect")
        restart.filterIsInstance<TransferAction.Persist>().single().record shouldBe record.copy(
            revision = 0,
            sequence = 0,
            status = TransferStatus.WAITING,
            createdAtMs = 0,
            updatedAtMs = 0
        )
        restart.filterIsInstance<TransferAction.Inspect>().single().file shouldBe copy
        describe(want) shouldBe listOf("want 1")
        val request = (put.single() as TransferAction.StartAttempt).request as AttemptRequest.Put
        (request.body as UploadBody.FileRegion).run { Triple(file, start, endInclusive) } shouldBe
            Triple(copy, 0L, 99L)
        describe(failed) shouldBe listOf("save failed for TERMINAL", "finish failed")
        failed.error().shouldBeInstanceOf<AmplifyS3LocalFileException>().run { message to recoverySuggestion } shouldBe
            ("The client's copy of the data to upload is missing." to "Start the upload again.")
        failed.filterIsInstance<TransferAction.Persist>().single().record.stagedName shouldBe copy.name
    }

    /**
     * An upload saved waiting goes on as one saved in progress does; one saved without a content type sends the
     * default, as a submitted upload without one does (D17).
     *
     * - Given: an upload saved waiting, without a content type
     * - When:
     *    - it is bound, its file found as the record has it, and its slot granted
     * - Then:
     *    - it saves its restart, inspects its file, and puts it as `application/octet-stream`
     */
    @Test
    fun `an upload saved waiting goes on, with the default content type when its record has none`() = pumpTest {
        // Given
        val machine = rebuilt(record(status = TransferStatus.WAITING, contentType = null))

        // When
        val actions = machine.transition(bound, context) +
            machine.transition(TransferEvent.Inspected(identity()), context) +
            machine.transition(TransferEvent.SlotGranted(tag(1)), context)

        // Then
        describe(actions) shouldBe listOf("save waiting for RESTARTED", "inspect", "want 1", "put 1")
        val put = actions.filterIsInstance<TransferAction.StartAttempt>().single().request as AttemptRequest.Put
        put.request.contentType shouldBe "application/octet-stream"
    }

    /**
     * A pause before the bind applies once bound, as Swift's applies after its link: the upload asks for its file's
     * check, then saves itself paused, so the check's answer is ignored, and a resume checks the file again before its
     * attempt; a pause and a resume before the bind cancel each other (Swift's
     * testAPauseBeforeAnUploadsLinkAppliesAfterIt).
     *
     * - Given: two rebuilt uploads waiting for their context
     * - When:
     *    - one is paused, then bound, its check answered, then resumed and its file found as the record has it; the
     *      other is paused and resumed, then bound
     * - Then:
     *    - the pause asks for nothing and shows paused; its bind inspects the file and saves it paused, and the answer
     *      changes nothing; the resume saves it waiting and inspects the file, then wants attempt 1's slot; the other's
     *      bind restarts it
     */
    @Test
    fun `a pause before the bind applies once bound`() = pumpTest {
        // Given
        val paused = rebuilt()
        val resumed = rebuilt()

        // When / Then
        paused.describe(command(TransferCommand.PAUSE)) shouldBe emptyList()
        paused.progress.state shouldBe S3TransferState.PAUSED
        paused.describe(bound) shouldBe listOf("inspect", "save paused for PAUSED")
        paused.phase shouldBe UploadMachine.Phase.Paused
        paused.describe(TransferEvent.Inspected(identity())) shouldBe emptyList()
        paused.describe(command(TransferCommand.RESUME)) shouldBe listOf("save waiting for RESUMED", "inspect")
        paused.describe(TransferEvent.Inspected(identity())) shouldBe listOf("want 1")
        resumed.describe(command(TransferCommand.PAUSE)) shouldBe emptyList()
        resumed.describe(command(TransferCommand.RESUME)) shouldBe emptyList()
        resumed.progress.state shouldBe S3TransferState.WAITING
        resumed.describe(bound) shouldBe listOf("save waiting for RESTARTED", "inspect")
    }

    /**
     * While its file is checked after the bind, a pause stops the upload, whose check is ignored and made again after
     * a resume, and a cancel ends it (Swift's testAPauseResumeOrCancelWhileTheFileIsChecked).
     *
     * - Given: two rebuilt uploads checking their files after their bind
     * - When:
     *    - one is paused, its check then comes back, and it is resumed and its file found as the record has it; the
     *      other is cancelled
     * - Then:
     *    - the pause saves it paused, and the check is ignored; the resume saves it waiting and checks the file again,
     *      then wants attempt 1's slot; the cancel saves it cancelled and finishes it
     */
    @Test
    fun `a pause, resume or cancel while its file is checked`() = pumpTest {
        // Given
        val paused = rebuilt().also { it.transition(bound, context) }
        val cancelled = rebuilt().also { it.transition(bound, context) }

        // When / Then
        paused.describe(command(TransferCommand.PAUSE)) shouldBe listOf("save paused for PAUSED")
        paused.describe(TransferEvent.Inspected(identity())) shouldBe emptyList()
        paused.describe(command(TransferCommand.RESUME)) shouldBe listOf("save waiting for RESUMED", "inspect")
        paused.describe(TransferEvent.Inspected(identity())) shouldBe listOf("want 1")
        cancelled.describe(command(TransferCommand.CANCEL)) shouldBe
            listOf("save cancelled for TERMINAL", "finish cancelled")
    }

    /**
     * A file of the record's size but another modification time, or of its size and times but another inode, is
     * another file than the one the upload started with, and one that is gone can't be sent: each fails with a local
     * file's error before anything is sent (Swift's testAFileOfAnotherModificationDateFailsTheUpload and
     * testAFileOfAnotherInodeNumberFailsTheUpload).
     *
     * - Given: three rebuilt uploads checking their files after their bind
     * - When:
     *    - one's file is found modified later, one's with another inode, and one's is missing
     * - Then:
     *    - each saves itself failed and finishes with `AmplifyS3LocalFileException`, naming a changed file twice and
     *      then a missing one
     */
    @Test
    fun `a file of another modification time or inode, or one that is gone, fails the upload`() = pumpTest {
        // Given
        val machines = List(3) { rebuilt().also { it.transition(bound, context) } }

        // When
        val answers = listOf(
            TransferEvent.Inspected(identity(mtimeNs = 8_000)),
            TransferEvent.Inspected(identity(inode = 2)),
            TransferEvent.InspectFailed(UploadSourceErrors.missing())
        )
        val actions = machines.zip(answers).map { (machine, answer) -> machine.transition(answer, context) }

        // Then
        actions.forEach { describe(it) shouldBe listOf("save failed for TERMINAL", "finish failed") }
        actions.map { it.error().message } shouldBe listOf(
            "The file to upload changed after the upload started.",
            "The file to upload changed after the upload started.",
            "The file to upload is missing."
        )
        actions.forEach { it.error().shouldBeInstanceOf<AmplifyS3LocalFileException>() }
        val saved = actions.first().filterIsInstance<TransferAction.Persist>().single().record
        saved.lastError shouldBe StoredError.of(UploadSourceErrors.changed())
    }

    /**
     * A rebuilt upload wants a client's context at once unless saved paused, whose bind would save and send nothing:
     * that one takes one only once a resume needs it, as Swift's takes one at its first request (§5.10). One paused
     * since its record was saved still wants one, since its bind saves it paused.
     *
     * - Given: an upload saved in progress, one saved paused, and one saved in progress and then paused
     * - When:
     *    - each is asked, before its bind, whether it wants a context
     * - Then:
     *    - only the one saved paused doesn't
     */
    @Test
    fun `only an upload saved paused wants no context before its bind`() = pumpTest {
        // Given
        val running = rebuilt()
        val saved = rebuilt(record(status = TransferStatus.PAUSED))
        val pausedSince = rebuilt().also { it.transition(command(TransferCommand.PAUSE), context) }

        // When
        val wants = listOf(running, saved, pausedSince).map { it.wantsContext }

        // Then
        wants shouldBe listOf(true, false, true)
    }

    /**
     * An upload saved paused stays paused: its bind saves nothing and inspects nothing, and a resume checks its file
     * first, as any resume does (Swift's testAPausedRebuiltUploadPausesItsTaskAgainAndChecksItsFileOnResume, its
     * no-task half).
     *
     * - Given: an upload saved paused
     * - When:
     *    - it is bound, then resumed, and its file is found as the record has it
     * - Then:
     *    - it shows paused, and its bind asks for nothing; the resume saves it waiting and inspects the file, then
     *      wants attempt 1's slot
     */
    @Test
    fun `a rebuilt paused upload stays paused and checks its file on resume`() = pumpTest {
        // Given
        val machine = rebuilt(record(status = TransferStatus.PAUSED))

        // When / Then
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.PAUSED)
        machine.describe(bound) shouldBe emptyList()
        machine.progress.state shouldBe S3TransferState.PAUSED
        machine.describe(command(TransferCommand.RESUME)) shouldBe listOf("save waiting for RESUMED", "inspect")
        machine.describe(TransferEvent.Inspected(identity())) shouldBe listOf("want 1")
    }

    /**
     * A rebuilt upload whose record has no stall timeout of its own takes that of the client whose context binds it
     * (D15), and keeps the first it takes; one whose record has its own keeps that, disabled included. The watchdog
     * watches only while an attempt runs (§5.19). The record its bind saves keeps the upload's own timeout, so a later
     * launch rebuilds it as this one did: none for the first, which inherits again (Swift's
     * testARebuiltUploadTakesItsContextsStallWatchdog).
     *
     * - Given: three uploads saved in progress: one without a stall timeout of its own, one with 90 s, one disabled
     * - When:
     *    - each is bound to a client whose stall timeout is 30 s; the first then again, to one whose is 60 s; each
     *      file is found, and each slot granted at 5 s
     * - Then:
     *    - each bind saves its record's own timeout: none, 90 s and disabled, and the second bind asks for nothing;
     *      none has a deadline until its attempt runs; then the first's is 25 s, where its 30 s window opens, the
     *      second's 85 s, and the third has none
     */
    @Test
    fun `a rebuilt upload takes its record's stall timeout, else its bound client's`() = pumpTest {
        // Given
        val ninety = S3StallTimeout.Interval(90.seconds)
        val inheriting = rebuilt(record(stallTimeout = null))
        val own = rebuilt(record(stallTimeout = ninety))
        val disabled = rebuilt(record(stallTimeout = S3StallTimeout.Disabled))
        val client = TransferEvent.Bound(contextWith(S3StallTimeout.Interval(30.seconds)))

        // When
        val machines = listOf(inheriting, own, disabled)
        val saved = machines.map { machine ->
            machine.transition(client, context).filterIsInstance<TransferAction.Persist>().single().record.stallTimeout
        }
        val sixty = TransferEvent.Bound(contextWith(S3StallTimeout.Interval(60.seconds)))
        val later = inheriting.transition(sixty, context)
        val deadlines = machines.map { machine ->
            machine.transition(TransferEvent.Inspected(identity()), context)
            val before = machine.deadline
            machine.transition(TransferEvent.SlotGranted(tag(1)), at(5.0))
            before to machine.deadline
        }

        // Then
        saved shouldBe listOf(null, ninety, S3StallTimeout.Disabled)
        later shouldBe emptyList()
        deadlines shouldBe listOf(null to nanos(25.0), null to nanos(85.0), null to null)
    }

    /**
     * An upload rebuilt paused takes its bound client's stall timeout at its bind too, though it stays paused, so the
     * attempt its resume starts is watched (D15).
     *
     * - Given: an upload saved paused, with no stall timeout of its own
     * - When:
     *    - it is bound to a client whose stall timeout is 30 s, resumed, its file found and its slot granted at 5 s;
     *      then the wake comes at 25 s and at 35 s
     * - Then:
     *    - its deadline is 25 s, where its 30 s window opens; the first wake opens it, and the second cancels the
     *      attempt and fails the upload, naming 30 seconds
     */
    @Test
    fun `an upload rebuilt paused takes its bound client's stall timeout for its resume`() = pumpTest {
        // Given
        val machine = rebuilt(record(status = TransferStatus.PAUSED))

        // When
        machine.transition(TransferEvent.Bound(contextWith(S3StallTimeout.Interval(30.seconds))), context)
        machine.transition(command(TransferCommand.RESUME), context)
        machine.transition(TransferEvent.Inspected(identity()), context)
        machine.transition(TransferEvent.SlotGranted(tag(1)), at(5.0))
        val deadline = machine.deadline
        val opened = machine.transition(TransferEvent.Due, at(25.0))
        val stalled = machine.transition(TransferEvent.Due, at(35.0))

        // Then
        deadline shouldBe nanos(25.0)
        opened shouldBe emptyList()
        describe(stalled) shouldBe listOf("cancel 1", "save failed for TERMINAL", "finish failed")
        stalled.error().message shouldBe StallWatchdog.stallError(nanos(30.0)).message
    }

    /**
     * The client's stall timeout a rebuilt upload took watches its attempt: one that makes no progress for it fails
     * with the stall's error, as a submitted upload's does.
     *
     * - Given: a rebuilt upload bound to a client whose stall timeout is 30 s, its attempt running from 0 s
     * - When:
     *    - the wake comes at 20 s, when the window opens, then at 30 s
     * - Then:
     *    - the first opens the window; the second cancels the attempt and fails the upload, naming 30 seconds
     */
    @Test
    fun `the client's stall timeout a rebuilt upload took fails an attempt that makes no progress`() = pumpTest {
        // Given
        val machine = rebuilt()
        machine.transition(TransferEvent.Bound(contextWith(S3StallTimeout.Interval(30.seconds))), context)
        machine.transition(TransferEvent.Inspected(identity()), context)
        machine.transition(TransferEvent.SlotGranted(tag(1)), context)

        // When
        val opened = machine.transition(TransferEvent.Due, at(20.0))
        val stalled = machine.transition(TransferEvent.Due, at(30.0))

        // Then
        opened shouldBe emptyList()
        describe(stalled) shouldBe listOf("cancel 1", "save failed for TERMINAL", "finish failed")
        stalled.error().shouldBeInstanceOf<AmplifyS3TransferException>()
        stalled.error().message shouldBe StallWatchdog.stallError(nanos(30.0)).message
    }

    /**
     * A rebuilt upload waiting for its context answers the run gate's changes with nothing, as it has no attempt and
     * so no watchdog running (Gate 0c), and one rebuilt paused does too; the bind then goes on as it would have, its
     * watchdog armed afresh at its attempt's start.
     *
     * - Given: a rebuilt upload with a 30 s stall timeout of its own, waiting for its context, and one rebuilt paused
     * - When:
     *    - at 5 s the gate closes, opens, and its network and its grant change; then the first is bound, its file found
     *      and its slot granted at 10 s
     * - Then:
     *    - each change asks for nothing and leaves each as it was, waiting or paused, with no deadline; the bind saves
     *      the restart and checks the file, and the attempt's deadline is 30 s, where its window opens
     */
    @Test
    fun `a rebuilt upload waiting for its context answers the gate's changes with nothing`() = pumpTest {
        // Given
        val thirty = S3StallTimeout.Interval(30.seconds)
        val waiting = rebuilt(record(stallTimeout = thirty))
        val paused = rebuilt(record(status = TransferStatus.PAUSED, stallTimeout = thirty))

        // When
        val answers = listOf(waiting, paused).flatMap { machine ->
            GateChange.entries.map { change -> machine.transition(TransferEvent.GateChanged(change), at(5.0)) }
        }
        val phases = listOf(waiting, paused).map { it.phase }
        val shown = listOf(waiting, paused).map { it.progress.state }
        val deadlines = listOf(waiting, paused).map { it.deadline }
        val bind = waiting.describe(bound, at(10.0))
        waiting.transition(TransferEvent.Inspected(identity()), at(10.0))
        waiting.transition(TransferEvent.SlotGranted(tag(1)), at(10.0))

        // Then
        answers shouldBe List(2 * GateChange.entries.size) { emptyList() }
        phases shouldBe listOf(UploadMachine.Phase.Reattaching(paused = false), UploadMachine.Phase.Paused)
        shown shouldBe listOf(S3TransferState.WAITING, S3TransferState.PAUSED)
        deadlines shouldBe listOf(null, null)
        bind shouldBe listOf("save waiting for RESTARTED", "inspect")
        waiting.deadline shouldBe nanos(30.0)
    }

    /**
     * A rebuilt upload waiting for its context ends at a cancel, or at startup cleanup's verdict, with its terminal
     * record, asking for nothing else: nothing of it runs.
     *
     * - Given: two rebuilt uploads waiting for their context
     * - When:
     *    - one is cancelled, and the other failed by cleanup
     * - Then:
     *    - each saves its terminal record and finishes, cancelled and failed
     */
    @Test
    fun `a rebuilt upload waiting for its context ends at a cancel or cleanup's verdict`() = pumpTest {
        // Given
        val cancelled = rebuilt()
        val failed = rebuilt()
        val stale = AmplifyS3TransferException("The upload was stale.", "Start the upload again.")

        // When / Then
        cancelled.describe(command(TransferCommand.CANCEL)) shouldBe
            listOf("save cancelled for TERMINAL", "finish cancelled")
        failed.describe(TransferEvent.Fail(stale)) shouldBe listOf("save failed for TERMINAL", "finish failed")
        failed.progress shouldBe S3TransferProgress(0, 100, S3TransferState.FAILED)
    }

    /**
     * A record without what its machine needs builds none, which reattach then fails: one of another kind, finished or
     * of a status the upload doesn't know, a multipart upload's, one without its file, an absolute path, any field of
     * its file's identity, or with an encryption this version can't send; an uploadData's likewise, or without the
     * staged copy its record names (Swift's testARecordWithoutWhatItNeedsBuildsNoMachine).
     *
     * - Given: an upload saved in progress, an uploadData saved in progress, and copies of each record each missing or
     *   changing one thing
     * - When:
     *    - a machine is built from each, an uploadData's of its staged copy
     * - Then:
     *    - the whole record, a paused one and the uploadData build one, the uploadData's owning its copy; no copy does
     */
    @Test
    fun `a record without what it needs builds no machine`() = pumpTest {
        // Given
        val whole = record()
        val data = whole.copy(kind = TransferKind.UPLOAD_DATA, localPath = null, stagedName = "upload-1.data")
        val staged = File("/data/user/0/com.example/no_backup/amplify-s3/scope/upload-1.data")
        val dataCopies = mapOf(
            "uploadData's without its copy" to data,
            "uploadData's of an unknown status" to data.copy(status = StoredStatus.of("staging")),
            "uploadData's with a part size" to data.copy(partSize = 5_242_880),
            "uploadData's without its size" to data.copy(sourceSize = null),
            "uploadData's with an unknown encryption" to data.copy(sse = StoredSse("aws:fsx", null))
        )
        val copies = mapOf(
            "uploadData's" to whole.copy(kind = TransferKind.UPLOAD_DATA),
            "a download's" to whole.copy(kind = TransferKind.DOWNLOAD_FILE),
            "completed" to whole.copy(status = TransferStatus.COMPLETED),
            "failed" to whole.copy(status = TransferStatus.FAILED),
            "cancelled" to whole.copy(status = TransferStatus.CANCELLED),
            "moving" to whole.copy(status = TransferStatus.MOVING),
            "of an unknown status" to whole.copy(status = StoredStatus.of("uploading")),
            "with a part size" to whole.copy(partSize = 5_242_880),
            "with an upload ID" to whole.copy(uploadId = "mpu-1"),
            "without its file" to whole.copy(localPath = null),
            "with a relative path" to whole.copy(localPath = File("photo.jpg")),
            "without its size" to whole.copy(sourceSize = null),
            "without its modification time" to whole.copy(sourceMtimeNs = null),
            "without its status-change time" to whole.copy(sourceCtimeNs = null),
            "without its inode" to whole.copy(sourceInode = null),
            "without its device" to whole.copy(sourceDevice = null),
            "with an unknown encryption" to whole.copy(sse = StoredSse("aws:fsx", null)),
            "with SSE-S3 and a key" to whole.copy(sse = StoredSse(S3ServerSideEncryption.AES256.algorithm, "key-1"))
        )

        // When / Then
        UploadMachine.rebuilt(whole, photos, sameFile).shouldNotBeNull()
        UploadMachine.rebuilt(whole.copy(status = TransferStatus.PAUSED), photos, sameFile).shouldNotBeNull()
        UploadMachine.rebuilt(data, photos, sameFile, staged).shouldNotBeNull().ownedFile shouldBe staged
        copies.forEach { (name, copy) ->
            withClue(name) { UploadMachine.rebuilt(copy, photos, sameFile).shouldBeNull() }
        }
        dataCopies.forEach { (name, record) ->
            val stagedCopy = staged.takeUnless { name == "uploadData's without its copy" }
            withClue(name) { UploadMachine.rebuilt(record, photos, sameFile, stagedCopy).shouldBeNull() }
        }
    }

    /**
     * A rebuilt upload's copy shares nothing with it, so a what-if question changes nothing (§5.14): neither the
     * watchdog it took at its bind, nor, in a copy made before its bind, the stall timeout it is still to take.
     *
     * - Given: a rebuilt upload and a copy of it made before its bind; the upload bound to a client whose stall timeout
     *   is 30 s, and a second copy made then, before its attempt
     * - When:
     *    - the second copy's file is found and its slot granted at 5 s; then the upload's, at 10 s; then the first copy
     *      is bound to a client whose stall timeout is 60 s, its file found and its slot granted at 15 s
     * - Then:
     *    - while the second copy runs, armed, the upload still checks its file, with no deadline; then the second
     *      copy's deadline is still 25 s, the upload's is 30 s, and the first copy's 65 s
     */
    @Test
    fun `a rebuilt upload's copy shares nothing with it`() = pumpTest {
        // Given
        val machine = rebuilt()
        val beforeTheBind = machine.deepCopy() as UploadMachine
        machine.transition(TransferEvent.Bound(contextWith(S3StallTimeout.Interval(30.seconds))), context)
        val copy = machine.deepCopy() as UploadMachine

        // When
        copy.transition(TransferEvent.Inspected(identity()), context)
        copy.transition(TransferEvent.SlotGranted(tag(1)), at(5.0))
        val copyAlone = copy.deadline
        val machineAlone = machine.phase to machine.deadline
        machine.transition(TransferEvent.Inspected(identity()), context)
        machine.transition(TransferEvent.SlotGranted(tag(1)), at(10.0))
        beforeTheBind.transition(TransferEvent.Bound(contextWith(S3StallTimeout.Interval(60.seconds))), context)
        beforeTheBind.transition(TransferEvent.Inspected(identity()), context)
        beforeTheBind.transition(TransferEvent.SlotGranted(tag(1)), at(15.0))

        // Then
        copyAlone shouldBe nanos(25.0)
        machineAlone shouldBe (UploadMachine.Phase.Verifying to null)
        copy.deadline shouldBe nanos(25.0)
        machine.deadline shouldBe nanos(30.0)
        beforeTheBind.deadline shouldBe nanos(65.0)
    }

    private companion object {
        const val KEY = "public/photo.jpg"

        // A regular file, mode 0100644.
        const val REGULAR_FILE = 0x81A4

        // 254:32, a block device's.
        const val DEVICE = 65_056L
    }
}
